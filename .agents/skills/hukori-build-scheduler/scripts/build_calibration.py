"""Explicit single-use serial calibration; default resource rules remain unchanged."""
from __future__ import annotations

from contextlib import contextmanager
from copy import deepcopy
import fcntl
import hashlib
import json
import os
from pathlib import Path
import stat

FIELDS = ('session_id', 'task', 'batch', 'generation', 'snapshot', 'request',
          'profile', 'resource_key', 'command_digest', 'input_digest', 'policy_digest', 'history_digest')
GIB = 1024 ** 3


def current_session_id(env=None):
    """Return the active agent session ID (Codex or Antigravity)."""
    source = os.environ if env is None else env
    if 'CODEX_THREAD_ID' in source:
        return source.get('CODEX_THREAD_ID') or None
    return (
        source.get('ANTIGRAVITY_CONVERSATION_ID')
        or source.get('ANTIGRAVITY_ROOT_CONVERSATION_ID')
        or None
    )


def digest(value):
    return hashlib.sha256(json.dumps(value, sort_keys=True, separators=(',', ':')).encode()).hexdigest()


def review(resources, state, policy, scope, permit, now, *, reusable_bytes=0):
    """No state mutation. A permit only handles the known-profile memory deficit."""
    baseline = resources.admission(state, policy, scope['resource_key'], now,
                                   serial=True, reusable_bytes=reusable_bytes)
    allowed, reason, limit, budget = baseline
    result = {'allowed': allowed, 'reason': reason, 'budget_bytes': budget,
              'use_permit': False, 'serial': True, 'observed_limit': limit}
    if allowed or reason != 'memory_budget':
        return result
    if not permit or permit.get('status') != 'approved':
        return {**result, 'reason': 'explicit_calibration_approval_missing'}
    if permit.get('schema') != 1 or permit.get('maximum_executions') != 1:
        return {**result, 'reason': 'invalid_permit'}
    approval = permit.get('approval', {})
    if not (approval.get('by') == 'user' and approval.get('session_id') == scope['session_id']
            and isinstance(approval.get('source'), str) and approval['source'].strip()
            and isinstance(approval.get('text'), str) and approval['text'].strip()):
        return {**result, 'reason': 'explicit_calibration_approval_missing'}
    if any(permit.get('scope', {}).get(key) != scope.get(key) or scope.get(key) is None for key in FIELDS):
        return {**result, 'reason': 'calibration_scope_changed'}
    if not isinstance(permit.get('id'), str) or not permit['id']:
        return {**result, 'reason': 'invalid_permit'}
    if state.get('leases'):
        return {**result, 'reason': 'calibration_requires_exclusive_execution'}
    if policy.get('reserve_bytes', 0) < GIB or not policy.get('cancel_overload'):
        return {**result, 'reason': 'required_protection_missing'}
    # The normal reserve is independently configurable (currently 1 GiB).
    # An explicitly approved calibration still requires a full healthy window
    # with at least 3 GiB available, without changing the shared policy/digest.
    calibration_policy = {**policy, 'reserve_bytes': max(3 * GIB, policy['reserve_bytes'])}
    if digest(policy) != scope['policy_digest'] or digest(state.get('history', {}).get(scope['resource_key'], [])) != scope['history_digest']:
        return {**result, 'reason': 'calibration_inputs_changed'}
    window = [s for s in state.get('samples', [])
              if s['at'] >= now - policy['stable_seconds'] - policy['sample_seconds']]
    if (not window or now - window[-1]['at'] > policy['sample_seconds'] * 3
            or window[-1]['at'] - window[0]['at'] < policy['stable_seconds']
            or any(not resources.healthy(s, calibration_policy) for s in window)
            or any(b['at'] - a['at'] > policy['sample_seconds'] * 3 for a, b in zip(window, window[1:]))):
        return {**result, 'reason': 'calibration_requires_healthy_window'}
    # Keep the original measured budget visible. Only this approved admission
    # decision is exceptional; old measurements and future decisions stay intact.
    return {**result, 'allowed': True, 'reason': 'approved_single_serial_calibration',
            'use_permit': True, 'permit_id': permit['id']}


@contextmanager
def private_permit(path):
    """Durable one-use state in a regular owner-only file; fail closed on ambiguity."""
    path = Path(path)
    fd = os.open(path, os.O_RDWR | os.O_NOFOLLOW | os.O_CLOEXEC)
    with os.fdopen(fd, 'r+') as stream:
        fcntl.flock(stream, fcntl.LOCK_EX)
        info = os.fstat(stream.fileno())
        if not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid() or info.st_mode & 0o077:
            raise ValueError('Permit must be an owner-only regular file')
        if info.st_size > 32768:
            raise ValueError('Permit input exceeds budget')
        value = json.load(stream)
        yield stream, value


def consume(path, resources, state, policy, scope, now, *, job, reusable_bytes=0):
    """Only an already approved exact-scope permit can be consumed, once.

    Invocation belongs under the unchanged scheduler resource transaction.
    A crash or failed launch after consumption does not refund the permit.
    This function never starts work or grants a queue position.
    """
    with private_permit(path) as (stream, permit):
        decision = review(resources, state, policy, scope, permit, now, reusable_bytes=reusable_bytes)
        if not decision['allowed'] or not decision['use_permit']:
            return decision
        if not isinstance(job, str) or not job:
            raise ValueError('A concrete owned job identity is required')
        consumed = deepcopy(permit)
        consumed.update(status='consumed', consumption={'job': job, 'session_id': scope['session_id'],
                                                       'at_monotonic': now, 'decision': decision})
        stream.seek(0)
        json.dump(consumed, stream, ensure_ascii=False, sort_keys=True)
        stream.write('\n')
        stream.truncate()
        stream.flush()
        os.fsync(stream.fileno())
        return decision


def context(args, ticket, gate):
    """Bind opt-in only to the executing batch profile, never an unrelated run."""
    permit_path = os.environ.get('HUKORI_BUILD_CALIBRATION_PERMIT')
    if not permit_path:
        return None
    job_path = os.environ.get('HUKORI_BUILD_PROFILE_JOB')
    if not job_path:
        raise ValueError('Calibration requires a concrete batch profile job')
    path = Path(job_path)
    if not path.is_absolute() or path.resolve(strict=True) != path:
        raise ValueError('Calibration job path must be absolute and not redirected')
    job = json.loads(path.read_text())
    if not job.get('profile_lease') or len(job.get('profiles', [])) != 1 or len(job.get('requests', [])) != 1:
        raise ValueError('Calibration is limited to one owned request and one profile')
    request, profile = job['requests'][0], job['profiles'][0]
    session = current_session_id()
    if not session or any(row.get('owner') != session or row.get('session_id') != session for row in (job, request, ticket)):
        raise ValueError('Calibration owner/session differs from the actual waiter')
    if str(Path(args.cwd).resolve()) != job['worktree'] or job['purpose'] != ticket['lane']:
        raise ValueError('Calibration execution directory or purpose changed')
    if path.name != 'job.json' or str(path.parent) != job['output']:
        raise ValueError('Calibration must use the executing profile job')
    # Discover the exact registered output by its own archive ancestry. A caller
    # cannot substitute a job from an old attempt or another repository.
    output = path.parent.parent
    generation = output.parent
    batch_dir = generation.parent
    repo_root = batch_dir.parent.parent
    if (batch_dir.name != job['batch'] or generation.name != 'generation-' + str(job['generation'])
            or repo_root.parent != gate.STATE_DIR / 'repos'):
        raise ValueError('Calibration job is outside the registered batch archive')
    shared = json.loads((repo_root / 'state.json').read_text())
    registered = shared['batches'][job['batch']]
    current = shared['requests'][request['id']]
    if (shared['tasks'].get(request['task']) != request['id'] or registered.get('output') != str(output)
            or registered.get('generation') != job['generation'] or registered.get('snapshot') != job['snapshot']
            or registered.get('requests') != [request['id']] or current.get('cancel_requested')
            or current.get('batch') != job['batch'] or current.get('status') != 'frozen'
            or registered.get('status') not in ('waiting', 'building')
            or any(row.get('owner') != session or row.get('session_id') != session for row in (registered, current))):
        raise ValueError('Calibration no longer matches the current owned batch attempt')
    outer_job = json.loads((output / 'job.json').read_text())
    for key in ('snapshot', 'generation', 'inputs', 'requests', 'owner', 'session_id'):
        if outer_job.get(key) != job.get(key):
            raise ValueError('Calibration profile job differs from its frozen batch inputs')
    if profile not in outer_job['profiles']:
        raise ValueError('Calibration profile is not part of the frozen batch')
    return {'path': permit_path, 'scope': {'session_id': session, 'task': request['task'],
        'batch': job['batch'], 'generation': job['generation'], 'snapshot': job['snapshot'],
        'request': request['id'], 'profile': profile['key'], 'input_digest': digest(job['inputs']),
        'command_digest': digest([str(x).replace(str(args.cwd), '<workspace>') for x in args.command])}}
