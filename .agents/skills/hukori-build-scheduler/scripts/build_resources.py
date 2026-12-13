#!/usr/bin/env python3
"""Cooperative resource admission; one sampler, identity-bound leases, no OS quota claims."""
from __future__ import annotations

from contextlib import contextmanager
from copy import deepcopy
import fcntl
import hashlib
import importlib.util
import json
import math
import os
from pathlib import Path
import select
import signal
import subprocess
import sys
import time
import uuid

REVISION = '2026-11-28.2'
GIB = 1024 ** 3
MIB = 1024 ** 2
DEFERRED = 77
_calibration_spec = importlib.util.spec_from_file_location('hukori_build_calibration', Path(__file__).with_name('build_calibration.py'))
calibration = importlib.util.module_from_spec(_calibration_spec)
_calibration_spec.loader.exec_module(calibration)
DEFAULTS = {'schema': 1, 'enabled': False, 'max_jobs': 3, 'reserve_bytes': GIB,
            'sample_seconds': 2, 'stable_seconds': 30, 'recovery_seconds': 60,
            'cpu_three': 35, 'cpu_two': 60, 'memory_full_limit': 1.0,
            'io_full_limit': 5.0, 'swap_out_limit': MIB, 'peak_margin': 1.25,
            'minimum_samples': 3, 'cancel_overload': True, 'pool_budget_bytes': 30 * GIB}


def load(path, default):
    try:
        return json.loads(Path(path).read_text())
    except FileNotFoundError:
        return deepcopy(default)


def atomic(path, value):
    path = Path(path)
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    tmp = path.with_name('.' + path.name + '-' + uuid.uuid4().hex)
    try:
        with tmp.open('x') as stream:
            os.chmod(tmp, 0o600)
            json.dump(value, stream, ensure_ascii=False, sort_keys=True)
            stream.write('\n')
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(tmp, path)
    finally:
        tmp.unlink(missing_ok=True)


def lockfile(path):
    return os.fdopen(os.open(path, os.O_CREAT | os.O_RDONLY, 0o600), 'r')


def pressure(path):
    rows = {row.split()[0]: dict(x.split('=') for x in row.split()[1:])
            for row in Path(path).read_text().splitlines()}
    value = float(rows['full']['avg10'])
    if not math.isfinite(value) or value < 0:
        raise ValueError('Invalid pressure sample')
    return value


class Sampler:
    def __init__(self, proc=Path('/proc'), clock=time.monotonic):
        self.proc, self.clock, self.previous = Path(proc), clock, None

    def sample(self):
        at = self.clock()
        try:
            cpu = list(map(int, (self.proc / 'stat').read_text().splitlines()[0].split()[1:9]))
            memory = {r.split(':')[0]: int(r.split()[1]) * 1024
                      for r in (self.proc / 'meminfo').read_text().splitlines()}
            vm = {k: int(v) for k, v in (r.split() for r in (self.proc / 'vmstat').read_text().splitlines())}
            sample = {'at': at, 'valid': False, 'available_bytes': memory['MemAvailable'],
                      'total_bytes': memory['MemTotal'], 'swap_used_bytes': memory['SwapTotal'] - memory['SwapFree'],
                      'memory_full': pressure(self.proc / 'pressure/memory'),
                      'io_full': pressure(self.proc / 'pressure/io')}
            if self.previous:
                old_at, old_cpu, old_swap = self.previous
                delta = [b - a for a, b in zip(old_cpu, cpu)]
                elapsed, total = at - old_at, sum(delta)
                if elapsed > 0 and total > 0 and min(delta) >= 0 and vm['pswpout'] >= old_swap:
                    sample.update(valid=True, cpu=100 * (total - delta[3] - delta[4]) / total,
                                  iowait=100 * delta[4] / total,
                                  swap_out_rate=(vm['pswpout'] - old_swap) * os.sysconf('SC_PAGE_SIZE') / elapsed)
            self.previous = at, cpu, vm['pswpout']
            return sample
        except (OSError, ValueError, KeyError, IndexError) as error:
            self.previous = None
            return {'at': at, 'valid': False, 'error': str(error)}


def healthy(sample, policy):
    return (sample.get('valid', False)
            and sample['available_bytes'] >= policy['reserve_bytes']
            and sample['memory_full'] < policy['memory_full_limit']
            and sample['io_full'] < policy['io_full_limit']
            and sample['swap_out_rate'] < policy['swap_out_limit'])


def capacity(samples, policy, at):
    """No optimistic expansion on missing/stale/non-contiguous samples."""
    if not samples or at - samples[-1]['at'] > policy['sample_seconds'] * 3:
        return 1, 'sampling_unavailable'
    if not healthy(samples[-1], policy):
        return 1, 'resource_pressure'
    window = [s for s in samples if s['at'] >= at - policy['stable_seconds'] - policy['sample_seconds']]
    if (not window or window[-1]['at'] - window[0]['at'] < policy['stable_seconds']
            or any(not healthy(s, policy) for s in window)
            or any(b['at'] - a['at'] > policy['sample_seconds'] * 3 for a, b in zip(window, window[1:]))):
        return 1, 'stabilizing'
    cpu = sum(s['cpu'] for s in window) / len(window)
    limit = 3 if cpu <= policy['cpu_three'] else 2 if cpu <= policy['cpu_two'] else 1
    return min(policy['max_jobs'], limit), 'cpu_budget'


def admission(state, policy, key, at, *, serial=False, reusable_bytes=0):
    leases = list(state['leases'].values())
    samples = state.get('samples', [])
    limit, reason = capacity(samples, policy, at)
    sample = samples[-1] if samples else {}
    if state.get('boot') is None or not sample.get('valid') or at - sample['at'] > policy['sample_seconds'] * 3:
        return False, 'sampling_unavailable', limit, 0
    if sample['available_bytes'] < policy['reserve_bytes']:
        return False, 'memory_reserve', limit, 0
    if sample['memory_full'] >= 10 or sample['swap_out_rate'] >= 8 * MIB:
        return False, 'severe_memory_pressure', limit, 0
    recovery = state.get('recovering_since')
    if recovery is not None:
        if state.get('healthy_since') is None or at - state['healthy_since'] < policy['recovery_seconds']:
            return False, 'overload_recovery', limit, 0
    peaks = state.get('history', {}).get(key, [])
    budget = (math.ceil(max((x['peak_bytes'] for x in peaks), default=0) * policy['peak_margin'])
              if len(peaks) >= policy['minimum_samples'] else 0)
    if leases:
        if serial or any(r.get('serial') or not r.get('budget_bytes') for r in leases):
            return False, 'serial_measurement', limit, budget
        if len(peaks) < policy['minimum_samples']:
            return False, 'unmeasured_profile', limit, budget
        if len(leases) >= limit:
            return False, reason, limit, budget
        if at - state.get('last_expansion', -1e9) < policy['stable_seconds']:
            return False, 'expansion_cooldown', limit, budget
        headroom = sum(max(0, r['budget_bytes'] - r.get('rss_bytes', 0)) for r in leases)
        if sample['available_bytes'] - headroom - budget < policy['reserve_bytes']:
            return False, 'memory_budget', limit, budget
    elif budget and sample['available_bytes'] - max(0, budget - math.floor(reusable_bytes * policy['peak_margin'])) < policy['reserve_bytes']:
        return False, 'memory_budget', limit, budget
    # A new/unknown kind is explicitly measured alone; never label Lint as cheap.
    return True, 'admitted', limit, budget if len(peaks) >= policy['minimum_samples'] else 0


def profile_key(cwd, command):
    root = Path(cwd)
    digest = hashlib.sha256()
    for name in ('gradle/wrapper/gradle-wrapper.properties', 'gradle.properties', 'build.gradle.kts',
                 'settings.gradle.kts', 'gradle/libs.versions.toml', 'local.properties',
                 'buildSrc/src/main/java/HukoriNativeTask.java'):
        path = root / name
        digest.update(name.encode())
        digest.update(path.read_bytes() if path.is_file() else b'missing')
    # Credentials are hashed, never persisted as command-line metadata.
    normalized = [str(x).replace(str(root), '<workspace>') for x in command]
    digest.update(json.dumps(normalized, ensure_ascii=False).encode())
    java = Path(os.environ.get('JAVA_HOME', '/usr/lib/jvm/java-21-openjdk-amd64'))
    digest.update(str(java).encode())
    if (java / 'release').is_file():
        digest.update((java / 'release').read_bytes())
    relevant = {k: v for k, v in os.environ.items() if k in {'JAVA_TOOL_OPTIONS', 'JDK_JAVA_OPTIONS',
        'GRADLE_OPTS', 'GRADLE_USER_HOME', 'CARGO_BUILD_JOBS', 'RUSTFLAGS', 'CMAKE_BUILD_PARALLEL_LEVEL', 'MAKEFLAGS'}
        or k.startswith('ORG_GRADLE_PROJECT_')}
    digest.update(json.dumps(relevant, sort_keys=True).encode())
    return digest.hexdigest()


def needs_legacy_mirror(cwd):
    gate = Path(cwd) / '.agents/skills/hukori-build-scheduler/scripts/build_gate.py'
    return gate.is_file() and 'resource_module' not in gate.read_text()


class Lease:
    def __init__(self, record, streams):
        self.record, self.streams = record, streams

    def filenos(self):
        return tuple(s.fileno() for s in self.streams)

    def close(self):
        # Never LOCK_UN: an inherited descriptor must protect surviving work.
        for stream in reversed(self.streams):
            stream.close()


class Manager:
    def __init__(self, gate):
        self.gate, self.root = gate, gate.STATE_DIR
        self.path = self.root / 'resources.json'

    def policy(self):
        value = load(self.root / 'resources-policy.json', DEFAULTS)
        if value.get('schema') != 1 or set(value) - set(DEFAULTS):
            raise ValueError('Unsupported resource policy; preserve it for review')
        result = {**DEFAULTS, **value}
        # Old in-flight readers reject reserves below 3 GiB. Keep their policy
        # intact and apply the separately versioned reserve in updated readers.
        reserve = load(self.root / 'resources-reserve.json', None)
        if reserve is not None:
            if not isinstance(reserve, dict) or set(reserve) != {'schema', 'reserve_bytes'} or reserve['schema'] != 1:
                raise ValueError('Unsupported memory reserve policy; preserve it for review')
            result['reserve_bytes'] = reserve['reserve_bytes']
        self.validate_reserve(result['reserve_bytes'])
        if not 1 <= result['max_jobs'] <= 3:
            raise ValueError('Resource policy exceeds the reviewed concurrency/memory boundary')
        return result

    @staticmethod
    def validate_reserve(reserve_bytes):
        if type(reserve_bytes) is not int or reserve_bytes < GIB:
            raise ValueError('Reviewed memory reserve is at least 1 GiB')

    def configure_reserve(self, reserve_bytes):
        self.validate_reserve(reserve_bytes)
        with self.transaction():
            self.policy()  # Refuse to overwrite an unknown existing policy.
            atomic(self.root / 'resources-reserve.json',
                   {'schema': 1, 'reserve_bytes': reserve_bytes})
        return self.policy()

    def enabled(self):
        return self.policy()['enabled']

    def read(self):
        state = load(self.path, {'schema': 1, 'revision': REVISION, 'boot': self.gate.boot_id(),
                                 'leases': {}, 'history': {}, 'samples': []})
        if state.get('schema') != 1:
            raise ValueError('Unsupported resource state')
        return state

    @contextmanager
    def transaction(self):
        self.root.mkdir(mode=0o700, parents=True, exist_ok=True)
        with lockfile(self.root / 'resources.lock') as stream:
            fcntl.flock(stream, fcntl.LOCK_EX)
            state = self.read()
            before = json.dumps(state, sort_keys=True)
            yield state
            if json.dumps(state, sort_keys=True) != before:
                atomic(self.path, state)

    def configure(self, *, enabled, max_jobs=3, cancel_overload=True):
        # Activation is additive: existing exclusive v1 locks keep their authority.
        policy = {**DEFAULTS, 'enabled': enabled, 'max_jobs': max_jobs, 'cancel_overload': cancel_overload}
        if not 1 <= max_jobs <= 3:
            raise ValueError('Reviewed maximum is 1..3 jobs')
        with self.transaction():
            atomic(self.root / 'resources-policy.json',
                   {**policy, 'reserve_bytes': max(3 * GIB, policy['reserve_bytes'])})
            atomic(self.root / 'resources-reserve.json',
                   {'schema': 1, 'reserve_bytes': policy['reserve_bytes']})
        return policy

    def record(self, job):
        if not isinstance(job, str) or not all(c in '0123456789abcdef' for c in job) or len(job) != 32:
            return {}
        return load(self.root / 'leases' / (job + '.json'), {})

    def workspace_lock(self, cwd):
        root = self.gate.hukori_root(cwd)
        key = hashlib.sha256(str(root or Path(cwd).resolve()).encode()).hexdigest()
        path = self.root / 'workspace-locks' / (key + '.lock')
        path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
        return lockfile(path)

    def belongs(self, process, records):
        if process.get('kind') == 'gradle_daemon':
            return any(self.gate.daemon_for_job(process, r) for r in records)
        lineage = list(self.gate.ancestors(process))
        return any(any((p['pid'] == r['owner']['pid'] and p['start'] == r['owner']['start']) or
                       self.gate.daemon_for_job(self.gate.gradle_daemon(p), r)
                       for p in lineage) for r in records)

    def try_acquire(self, args, ticket, *, serial=False):
        calibration_context = calibration.context(args, ticket, self.gate)
        serial = serial or calibration_context is not None
        streams = []
        try:
            compatibility = self.gate.lock_stream()
            streams.append(compatibility)
            fcntl.flock(compatibility, fcntl.LOCK_SH | fcntl.LOCK_NB)
            workspace = self.workspace_lock(args.cwd)
            streams.append(workspace)
            fcntl.flock(workspace, fcntl.LOCK_EX | fcntl.LOCK_NB)
            mirror = needs_legacy_mirror(self.gate.hukori_root(args.cwd) or args.cwd)
            if mirror:
                compatibility_record = lockfile(self.root / 'legacy-mirror.lock')
                streams.append(compatibility_record)
                fcntl.flock(compatibility_record, fcntl.LOCK_EX | fcntl.LOCK_NB)
            with self.transaction() as state:
                if state['boot'] != self.gate.boot_id():
                    # Boot identity proves old processes ended, not that a task passed.
                    state.update(boot=self.gate.boot_id(), leases={}, samples=[])
                key = profile_key(args.cwd, args.command)
                policy, at = self.policy(), time.monotonic()
                history = state.get('history', {}).get(key, [])
                reusable = self.reusable_bytes(history) if not state['leases'] else 0
                allowed, reason, limit, budget = admission(state, policy, key, at, serial=serial,
                    reusable_bytes=reusable)
                decision = None
                if calibration_context:
                    scope = {**calibration_context['scope'], 'resource_key': key,
                             'policy_digest': calibration.digest(policy), 'history_digest': calibration.digest(history)}
                    with calibration.private_permit(calibration_context['path']) as (_, permit):
                        decision = calibration.review(self.gate.resource_module, state, policy, scope, permit, at,
                            reusable_bytes=reusable)
                    allowed, reason = decision['allowed'], decision['reason']
                    if reason in ('explicit_calibration_approval_missing', 'invalid_permit',
                                  'calibration_scope_changed', 'calibration_inputs_changed',
                                  'required_protection_missing'):
                        raise ValueError('Calibration rejected: ' + reason)
                state.update(blocked_reason=None if allowed else reason, target_jobs=limit)
                if not allowed:
                    return None
                # A resource rejection cannot grant work. Avoid repeatedly scanning
                # /proc and daemon logs on every sampler event while already blocked.
                # Once resource-eligible, recheck all live ownership under the same
                # locks before creating a lease; never reuse a stale safety decision.
                records = [self.record(j) for j in state['leases']]
                legacy = self.gate.read_legacy_record()
                pending = self.gate.remaining_processes(legacy) if legacy.get('protocol') != 2 else []
                pending = [p for p in pending if not self.belongs(p, records)]
                unmanaged = self.gate.unmanaged_builds()
                if pending or any(not self.belongs(p, records) for p in unmanaged):
                    state['blocked_reason'] = 'legacy_or_unmanaged_work'
                    return None
                if any(not self.gate.alive(r['owner']) for r in state['leases'].values()):
                    state['blocked_reason'] = 'residual_owner_review'
                    return None
                job = uuid.uuid4().hex
                lock = self.root / 'leases' / (job + '.lock')
                lock.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
                stream = lock.open('a+')
                streams.append(stream)
                fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
                calibration_receipt = None
                if decision and decision['use_permit']:
                    consumed = calibration.consume(calibration_context['path'], self.gate.resource_module,
                        state, policy, scope, at, job=job, reusable_bytes=reusable)
                    if not consumed['allowed'] or not consumed['use_permit']:
                        state['blocked_reason'] = consumed['reason']
                        return None
                    calibration_receipt = {'permit_id': consumed['permit_id'], 'scope': scope,
                        'path': str(calibration_context['path']), 'sha256': hashlib.sha256(
                            Path(calibration_context['path']).read_bytes()).hexdigest()}
                record = {'protocol': 2, 'legacy_mirror': mirror, 'job': job, 'boot': self.gate.boot_id(),
                          'owner': self.gate.process(os.getpid()), 'session_id': self.gate.current_session_id(),
                          'daemon_baseline': self.gate.gradle_daemons(), 'queue_request': ticket['id'],
                          'queue_revision': REVISION, 'lane': ticket['lane'], 'label': args.label,
                          'cwd': args.cwd, 'started': time.strftime('%Y-%m-%dT%H:%M:%S%z'),
                          'phase': 'starting', 'resource_key': key, 'overload_cancellable': True}
                if calibration_receipt:
                    record['calibration'] = calibration_receipt
                self.gate.write_record(record)
                at = time.monotonic()
                if state['leases']:
                    state['last_expansion'] = at
                state['leases'][job] = {'owner': record['owner'], 'cwd': args.cwd, 'key': key,
                    'started_at': at, 'budget_bytes': budget, 'rss_bytes': 0, 'peak_bytes': 0,
                    'serial': serial, 'measurements': 0, 'cancel_requested': None}
                if calibration_receipt:
                    state['leases'][job]['calibration'] = calibration_receipt
                if state.get('recovering_since') is not None:
                    state.pop('recovering_since', None)
                result = Lease(record, streams)
                streams = []
                return result
        except BlockingIOError:
            return None
        finally:
            for stream in reversed(streams):
                stream.close()

    def reconcile(self):
        """Retire abandoned leases only after locks AND residual work prove idle."""
        retired = []
        with self.transaction() as state:
            for job, lease in list(state['leases'].items()):
                record = self.record(job)
                if not record or self.gate.alive(lease['owner']):
                    continue
                with self.workspace_lock(lease['cwd']) as workspace, (self.root / 'leases' / (job + '.lock')).open('a+') as lock:
                    try:
                        fcntl.flock(workspace, fcntl.LOCK_EX | fcntl.LOCK_NB)
                        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
                    except BlockingIOError:
                        continue
                    if self.gate.remaining_processes(record):
                        continue
                    if any(Path(p.get('cwd', '/')).resolve() == Path(lease['cwd']).resolve()
                           for p in self.gate.unmanaged_builds()):
                        continue
                    atomic(self.root / 'resource-runs' / (job + '.json'), {
                        **lease, 'job': job, 'boot': record['boot'], 'exit_code': None,
                        'finished_at': time.monotonic(), 'status': 'interrupted',
                        'reason': 'owner_exited_locks_and_residuals_proven_idle'})
                    record.update(phase='interrupted', residuals_ended=True)
                    self.gate.write_record(record)
                    del state['leases'][job]
                    retired.append(record)
        # Queue -> resource is the admission lock order; never invert it here.
        if retired:
            with self.gate.admission_queue().transaction() as queue:
                for record in retired:
                    entry = queue['requests'].get(record.get('queue_request'))
                    if entry and entry.get('job') == record['job']:
                        entry.update(status='interrupted', reason='residuals_proven_idle')
        return retired

    def reusable_identities(self, record):
        found = [d for d in self.gate.gradle_daemons() if d.get('state') == 'idle' and d.get('cwd') == record.get('cwd')]
        for path in Path('/proc').iterdir():
            if path.name.isdigit() and (identity := self.gate.process(int(path.name))):
                if 'org.jetbrains.kotlin.daemon.KotlinCompileDaemon' in self.gate.process_args(identity['pid']):
                    found.append(identity)
        return found

    def reusable_bytes(self, history):
        """Charge incremental growth on the first serial job, not resident heaps twice."""
        recorded = {(p['pid'], p['start']) for item in history for p in item.get('reusable', [])}
        gradle, compiler = 0, 0
        for pid, start in recorded:
            identity = self.gate.process(pid)
            if not identity or identity['start'] != start:
                continue
            daemon = self.gate.gradle_daemon(identity)
            kotlin = 'org.jetbrains.kotlin.daemon.KotlinCompileDaemon' in self.gate.process_args(pid)
            if not ((daemon and daemon.get('state') == 'idle') or kotlin):
                continue
            try:
                rss = int((Path('/proc') / str(pid) / 'statm').read_text().split()[1]) * os.sysconf('SC_PAGE_SIZE')
                if daemon:
                    gradle = max(gradle, rss)  # one request reuses at most one idle Gradle JVM
                elif kotlin:
                    compiler += rss
            except (OSError, ValueError, IndexError):
                continue
        return gradle + compiler

    def finish(self, record, code):
        with self.transaction() as state:
            lease = state['leases'].get(record['job'])
            if not lease:
                return
            if record.get('phase') != 'finished':
                raise ValueError('Cannot release unconfirmed build work')
            final = {**lease, 'finished_at': time.monotonic(), 'exit_code': code,
                     'job': record['job'], 'boot': record['boot'], 'label': record['label'],
                     'wall_seconds': time.monotonic() - lease['started_at']}
            evidence = self.root / 'resource-runs' / (record['job'] + '.json')
            atomic(evidence, final)
            if code == 0 and lease['measurements'] >= 2 and not lease['cancel_requested']:
                values = state['history'].setdefault(lease['key'], [])
                values.append({'peak_bytes': lease['peak_bytes'], 'evidence': str(evidence),
                    'reusable': self.reusable_identities(record)})
                del values[:-20]
            del state['leases'][record['job']]

    def cancel_requested(self, job):
        return self.read()['leases'].get(job, {}).get('cancel_requested')

    def ensure_monitor(self):
        self.root.mkdir(mode=0o700, parents=True, exist_ok=True)
        with lockfile(self.root / 'monitor-start.lock') as stream:
            fcntl.flock(stream, fcntl.LOCK_EX)
            current = load(self.root / 'monitor.json', {})
            if current.get('boot') == self.gate.boot_id() and self.gate.alive(current.get('process') or {}):
                return
            # Pass the module location and state to the internal sampler only;
            # the public build CLI still cannot substitute its global gate root.
            launch = ("import importlib.util,sys;from pathlib import Path;"
                      "s=importlib.util.spec_from_file_location('gate',sys.argv[1]);"
                      "g=importlib.util.module_from_spec(s);s.loader.exec_module(g);"
                      "g.STATE_DIR=Path(sys.argv[2]);g.resources().monitor()")
            with (self.root / 'monitor.log').open('a') as log:
                child = subprocess.Popen([sys.executable, '-B', '-c', launch,
                    str(Path(__file__).with_name('build_gate.py')), str(self.root)],
                    stdin=subprocess.DEVNULL, stdout=log, stderr=log, start_new_session=True, cwd=self.root)
            identity = self.gate.process(child.pid)
            if identity:
                atomic(self.root / 'monitor.json', {'boot': self.gate.boot_id(), 'process': identity})

    def measure(self, records):
        """One process inventory per sample, shared across every active lease."""
        inventory, daemons = {}, []
        for path in Path('/proc').iterdir():
            if path.name.isdigit() and (identity := self.gate.process(int(path.name))):
                try:
                    rss = int((path / 'statm').read_text().split()[1]) * os.sysconf('SC_PAGE_SIZE')
                    inventory[identity['pid']] = (identity, rss)
                except (OSError, ValueError, IndexError):
                    continue
        for identity, _ in inventory.values():
            if daemon := self.gate.gradle_daemon(identity):
                daemons.append(daemon)
        result = {}
        for record in records:
            roots = {record['owner']['pid']}
            roots.update(d['pid'] for d in daemons if self.gate.daemon_for_job(d, record))
            # Detached reusable compiler JVMs may serve Gradle through sockets.
            # Count them conservatively in each active profile; never signal them.
            if len(roots) > 1:
                roots.update(pid for pid in inventory if self.gate.REUSABLE_WORKERS.intersection(self.gate.process_args(pid)))
            changed = True
            while changed:
                descendants = {pid for pid, (p, _) in inventory.items() if p['ppid'] in roots}
                changed = not descendants <= roots
                roots |= descendants
            result[record['job']] = sum(inventory[p][1] for p in roots if p in inventory)
        return result

    def update_sample(self, sample, rss):
        victim = None
        with self.transaction() as state:
            at, policy = sample['at'], self.policy()
            if state['boot'] != self.gate.boot_id():
                state.update(boot=self.gate.boot_id(), leases={}, samples=[])
            state['samples'] = [s for s in state['samples'] if s['at'] >= at - 90] + [sample]
            state['target_jobs'], state['capacity_reason'] = capacity(state['samples'], policy, at)
            if healthy(sample, policy):
                state.setdefault('healthy_since', at)
                if state.get('healthy_since') is None:
                    state['healthy_since'] = at
            else:
                state['healthy_since'] = None
            low = sample.get('valid') and sample['available_bytes'] < GIB
            thrash = (sample.get('valid') and sample['memory_full'] >= 10
                      and sample['swap_out_rate'] >= 8 * MIB)
            for name, condition in (('low_since', low), ('thrash_since', thrash)):
                if condition:
                    state.setdefault(name, at)
                else:
                    state.pop(name, None)
            severe = (at - state.get('low_since', at) >= 15 or at - state.get('thrash_since', at) >= 20)
            for job, lease in state['leases'].items():
                metrics = lease.setdefault('resources', {})
                if sample.get('valid'):
                    metrics['minimum_available_bytes'] = min(metrics.get('minimum_available_bytes', sample['available_bytes']), sample['available_bytes'])
                    for name in ('cpu', 'memory_full', 'io_full', 'swap_out_rate'):
                        metrics['maximum_' + name] = max(metrics.get('maximum_' + name, 0), sample[name])
                if job in rss:
                    lease.update(rss_bytes=rss[job], peak_bytes=max(lease['peak_bytes'], rss[job]),
                                 measurements=lease['measurements'] + 1)
            if severe and state.get('recovering_since') is None and policy['cancel_overload'] and not any(r['cancel_requested'] for r in state['leases'].values()):
                for job, lease in sorted(state['leases'].items(), key=lambda x: -x[1]['started_at']):
                    record = self.record(job)
                    if (record.get('overload_cancellable') and record.get('phase') == 'running'
                            and record.get('boot') == self.gate.boot_id() and self.gate.alive(lease['owner'])):
                        lease['cancel_requested'] = {'at': at, 'reason': 'sustained_memory_pressure', 'sample': sample}
                        state.update(recovering_since=at, healthy_since=None)
                        victim = deepcopy(lease['owner'])
                        break
        if victim:
            try:
                fd = os.pidfd_open(victim['pid'])
                try:
                    if self.gate.alive(victim):
                        signal.pidfd_send_signal(fd, signal.SIGTERM)
                finally:
                    os.close(fd)
            except ProcessLookupError:
                pass
        return victim

    def has_work(self):
        if self.read()['leases']:
            return True
        queue = load(self.root / 'queue.json', {'requests': {}})
        return any(r.get('resource_protocol') == 2 and r['kind'] in ('run', 'build') and r['status'] == 'waiting' and r.get('boot') == self.gate.boot_id()
                   and self.gate.alive(r['waiter']) for r in queue['requests'].values())

    def monitor(self):
        with lockfile(self.root / 'monitor.lock') as lock:
            try:
                fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError:
                return
            atomic(self.root / 'monitor.json', {'boot': self.gate.boot_id(), 'process': self.gate.process(os.getpid())})
            sampler = Sampler()
            try:
                while self.has_work():
                    started = time.monotonic()
                    self.reconcile()
                    records = [self.record(job) for job in self.read()['leases']]
                    self.update_sample(sampler.sample(), self.measure([r for r in records if r]))
                    # One bounded, intentional resource sampler. Client waits stay event driven.
                    select.select([], [], [], max(0, self.policy()['sample_seconds'] - (time.monotonic() - started)))
            finally:
                current = load(self.root / 'monitor.json', {})
                if current.get('process') == self.gate.process(os.getpid()):
                    atomic(self.root / 'monitor.json', {'boot': self.gate.boot_id(), 'process': None, 'stopped': time.time()})

    def summary(self):
        state, policy = self.read(), self.policy()
        samples = state.get('samples', [])
        return {'revision': REVISION, 'enabled': policy['enabled'], 'maximum': policy['max_jobs'],
                'reserve_bytes': policy['reserve_bytes'],
                'running': len(state['leases']), 'target': state.get('target_jobs', 1),
                'sample': samples[-1] if samples else None, 'blocked_reason': state.get('blocked_reason'),
                'leases': state['leases'], 'measured_profiles': len(state.get('history', {})),
                'protection': 'cooperative admission and owned cancellation; not cgroup quotas'}
