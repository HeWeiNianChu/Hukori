#!/usr/bin/env python3
"""Versioned, event-driven admission for cooperative Hukori clients.

The build flock remains authoritative. A queue ticket never authorizes killing a
process, releasing a coordinator or adopting somebody else's build lease.
"""
from __future__ import annotations

from contextlib import contextmanager
from copy import deepcopy
import fcntl
import json
import math
import os
from pathlib import Path
import select
import time
import uuid

REVISION = '2026-11-27.1'
VERSION = 1
LIVE = {'waiting', 'granted', 'running'}


def now():
    return time.strftime('%Y-%m-%dT%H:%M:%S%z')


def load(path, default=None):
    try:
        return json.loads(Path(path).read_text())
    except FileNotFoundError:
        return {} if default is None else default


class Busy(ValueError):
    pass


class Queue:
    def __init__(self, gate):
        self.gate = gate
        self.root = gate.STATE_DIR
        self.path = self.root / 'queue.json'

    def read(self):
        state = load(self.path, {'version': VERSION, 'revision': REVISION,
                                'next_sequence': 1, 'delivery_streak': 0, 'requests': {}})
        if state.get('version') != VERSION:
            raise ValueError('Unsupported admission queue; preserve it for review')
        return state

    @contextmanager
    def transaction(self):
        self.root.mkdir(mode=0o700, parents=True, exist_ok=True)
        with os.fdopen(os.open(self.root / 'queue.lock', os.O_CREAT | os.O_RDONLY, 0o600), 'r') as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            state = self.read()
            before = json.dumps(state, sort_keys=True)
            yield state
            # No no-op writes: a waiter must not wake itself indefinitely.
            if json.dumps(state, sort_keys=True) != before:
                tmp = self.root / ('.queue-' + uuid.uuid4().hex)
                try:
                    with tmp.open('x') as stream:
                        os.chmod(tmp, 0o600)
                        json.dump(state, stream, ensure_ascii=False, indent=2)
                        stream.flush()
                        os.fsync(stream.fileno())
                    os.replace(tmp, self.path)
                finally:
                    tmp.unlink(missing_ok=True)

    def waiter_alive(self, entry):
        return entry['boot'] == self.gate.boot_id() and self.gate.alive(entry['waiter'])

    def reason(self, entry):
        if entry['status'] == 'waiting' and not self.waiter_alive(entry):
            return 'waiter_exited'  # Ineligible, NOT permission to release a grant.
        if entry['kind'] == 'claim':
            state = load(entry['repo_state'])
            active = state.get('coordinator')
            if active and active != entry.get('batch') and not (
                    self.gate.resources().enabled() and entry.get('resource_protocol') == 2 and entry['lane'] == 'test'):
                return 'coordinator_reserved'
        return None

    def ordered(self, state):
        waiting = sorted((r for r in state['requests'].values()
                          if r['status'] == 'waiting' and not self.reason(r)),
                         key=lambda r: r['sequence'])
        streak = state['delivery_streak']
        result = []
        lanes = {lane: [r for r in waiting if r['lane'] == lane] for lane in ('delivery', 'test')}
        while lanes['delivery'] or lanes['test']:
            lane = ('test' if lanes['test'] and (streak >= 2 or not lanes['delivery']) else 'delivery')
            result.append(lanes[lane].pop(0))
            streak = min(2, streak + 1) if lane == 'delivery' else 0
        return result

    def active(self, state):
        return [r for r in state['requests'].values() if r['status'] in ('granted', 'running')]

    def enqueue(self, kind, lane, *, owner, session_id=None, repo_state=None, batch=None,
                intent=None, label=None):
        if lane not in ('delivery', 'test') or kind not in ('claim', 'run', 'build'):
            raise ValueError('Invalid queue kind/lane')
        identity = self.gate.process(os.getpid())
        with self.transaction() as state:
            # One actual waiter per logical claim. Historical ready tasks never
            # create tickets; a submitted task alone cannot hold the queue head.
            if intent:
                for entry in state['requests'].values():
                    if (entry.get('intent') == intent and entry['status'] == 'waiting'
                            and self.waiter_alive(entry)):
                        raise ValueError('An active waiter already owns this intent; read its existing process')
            ticket = uuid.uuid4().hex
            entry = dict(id=ticket, version=VERSION, revision=REVISION, sequence=state['next_sequence'],
                         kind=kind, lane=lane, owner=owner, session_id=session_id, waiter=identity,
                         boot=self.gate.boot_id(), created=now(), status='waiting', label=label, resource_protocol=2)
            if repo_state:
                entry['repo_state'] = str(Path(repo_state).resolve())
            if batch:
                entry['batch'] = batch
            if intent:
                entry['intent'] = intent
            state['requests'][ticket] = entry
            state['next_sequence'] += 1
            return deepcopy(entry)

    def try_grant(self, ticket, callback, *, recover_idle=False, concurrent=False):
        """callback is nonblocking, under queue lock; None means not available.

        For claims it atomically records the coordinator reservation. For runs it
        acquires the authoritative build flock before any grant is made durable.
        """
        with self.transaction() as state:
            entry = state['requests'][ticket]
            if entry['waiter'] != self.gate.process(os.getpid()) or not self.waiter_alive(entry):
                raise ValueError('Only the registered live waiter may acquire this ticket')
            if entry['status'] not in ('waiting', 'granted'):
                raise ValueError('Queue ticket is not available for acquisition')
            claiming_reservation = entry['kind'] == 'claim' and entry['status'] == 'waiting'
            if entry['status'] == 'waiting':
                order = self.ordered(state)
                active = self.active(state)
                recoverable = (recover_idle and active and all(
                    (r['status'] == 'running' or r['kind'] in ('run', 'build')) and not self.waiter_alive(r)
                    for r in active))
                if (active and not recoverable and not concurrent) or not order or order[0]['id'] != ticket:
                    return None
            else:
                active = []
            result = callback(deepcopy(entry))
            if result is None:
                return None
            # Only the gate supplies recover_idle, and only after acquiring the
            # physical flock AND proving residual/daemon work is finished. This
            # retires queue admission, never a coordinator or acceptance record.
            for previous in active if not concurrent else []:
                previous.update(status='interrupted', finished=now(), reason='controller_exited_and_gate_proven_idle')
            entry.update(status='granted', granted=entry.get('granted', now()))
            # A claim callback returns the reservation only on first admission.
            # The validated batch controller later reuses that grant and its
            # callback returns the physical build lock, not another batch.
            if claiming_reservation:
                entry.update(batch=result['id'], reservation=result['reservation'])
                if result.get('adaptive'):
                    entry.update(status='finished', finished=now(), reason='reservation_acquired_execution_queued_separately')
            return result

    def batch_ticket(self, state_path, bid):
        """Validate actual controller lineage, not a copied CLI/environment token."""
        state_path = Path(state_path).resolve(strict=True)
        state = load(state_path)
        batch = state['batches'][bid]
        op = batch.get('operation') or {}
        if (not self.gate.reservation_active(state, bid) or op.get('boot') != self.gate.boot_id()
                or not op.get('process') or not self.gate.alive(op['process'])
                or not any(p['pid'] == op['process']['pid'] and p['start'] == op['process']['start']
                           for p in self.gate.ancestors(self.gate.process(os.getpid())))):
            raise ValueError('Batch queue reuse requires the live owning coordinator operation')
        ticket = batch.get('queue_request')
        with self.transaction() as queue:
            entry = queue['requests'].get(ticket)
            if entry and entry['status'] in ('granted', 'running'):
                if (entry.get('repo_state') != str(state_path) or entry.get('batch') != bid
                        or entry.get('reservation') != batch['reservation']
                        or entry['owner'] != batch['owner'] or entry['session_id'] != batch.get('session_id')):
                    raise ValueError('Queue reservation changed; review current batch ownership')
                if entry['status'] == 'granted':
                    entry.update(waiter=self.gate.process(os.getpid()), boot=self.gate.boot_id())
                    return deepcopy(entry)
                if self.waiter_alive(entry):
                    raise ValueError('This batch already has a running build; read its existing process')
                # A dead controller alone is not terminal evidence: its worker
                # may retain the inherited flock or work may still use a daemon.
                # Keep queue -> physical-lock order, matching normal admission.
                with self.gate.lock_stream() as lease:
                    try:
                        fcntl.flock(lease, fcntl.LOCK_EX | fcntl.LOCK_NB)
                    except BlockingIOError:
                        raise ValueError('Residual batch build holds the physical lease; keep waiting')
                    if (self.gate.remaining_processes(self.gate.read_record())
                            or self.gate.unmanaged_builds()):
                        raise ValueError('Residual build work is still active; keep its admission')
                    entry.update(status='interrupted', finished=now(),
                                 reason='controller_exited_and_gate_proven_idle')
        # A real failed/finished attempt gets a new queue position; evidence and
        # successful profiles are not overwritten. Busy retains its old grant.
        entry = self.enqueue('build', batch.get('purpose', 'delivery'), owner=batch['owner'],
                             session_id=batch.get('session_id'), repo_state=state_path, batch=bid)
        with os.fdopen(os.open(state_path.parent / 'state.lock', os.O_CREAT | os.O_RDONLY, 0o600), 'r') as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            current = load(state_path)
            owned = current['batches'][bid]
            if not self.gate.reservation_active(current, bid) or owned['reservation'] != batch['reservation']:
                # No queue lock while holding state.lock (claim uses the reverse order).
                raise ValueError('Coordinator changed while registering a build retry')
            owned.update(queue_request=entry['id'], queue_revision=REVISION)
            temporary = state_path.with_name('.state-queue-' + uuid.uuid4().hex)
            try:
                with temporary.open('x') as stream:
                    os.chmod(temporary, 0o600)
                    json.dump(current, stream, ensure_ascii=False, indent=2)
                    stream.flush()
                    os.fsync(stream.fileno())
                os.replace(temporary, state_path)
            finally:
                temporary.unlink(missing_ok=True)
        with self.transaction() as current:
            current['requests'][entry['id']]['reservation'] = batch['reservation']
        return entry

    def running(self, ticket, job):
        with self.transaction() as state:
            entry = state['requests'][ticket]
            if entry['status'] != 'granted' or entry['waiter'] != self.gate.process(os.getpid()):
                raise ValueError('Cannot start an unowned queue grant')
            entry.update(status='running', started=now(), job=job)
            state['delivery_streak'] = min(2, state['delivery_streak'] + 1) if entry['lane'] == 'delivery' else 0

    def finish(self, ticket, *, code=None, cancelled=False):
        with self.transaction() as state:
            entry = state['requests'][ticket]
            if entry['waiter'] != self.gate.process(os.getpid()):
                raise ValueError('Cannot finish another waiter\'s ticket')
            entry.update(status='cancelled' if cancelled else 'finished', finished=now(), exit_code=code)

    def cancel_waiter(self, ticket):
        # Finally/signal paths may withdraw ONLY their own ungranted intent.
        with self.transaction() as state:
            entry = state['requests'][ticket]
            if entry['status'] == 'waiting' and entry['waiter'] == self.gate.process(os.getpid()):
                entry.update(status='cancelled', finished=now(), reason='waiter_cancelled')

    def settle_batch(self, state_path, bid):
        self.release_batch(state_path, bid)
        current = load(state_path)
        batch = current['batches'][bid]
        attempt = (batch.get('attempts') or [{}])[-1]
        # A synchronous worker result is terminal evidence; an interrupted or
        # busy controller is not. This also covers isolated fake-worker tests.
        if attempt.get('finished') and attempt.get('exit_code') not in (None, self.gate.BUSY):
            with self.transaction() as state:
                entry = state['requests'].get(batch.get('queue_request'))
                if entry and entry['status'] == 'granted':
                    entry.update(status='finished', finished=now(), exit_code=attempt['exit_code'])

    def release_batch(self, state_path, bid):
        """After the existing owner/process-checked release/publication only."""
        current = load(state_path)
        batch = current['batches'][bid]
        if self.gate.reservation_active(current, bid):
            return
        if not batch.get('released_at') and batch['status'] not in ('integrated', 'test_ready', 'isolated'):
            return
        with self.transaction() as state:
            for entry in state['requests'].values():
                if (entry.get('repo_state') == str(Path(state_path).resolve()) and entry.get('batch') == bid
                        and entry['status'] == 'granted' and entry.get('reservation') == batch.get('reservation')):
                    entry.update(status='finished', finished=now(), reason='coordinator_released')

    def observe(self, extra=()):
        state = self.read()
        paths = [self.path, self.root / 'current.json', self.root / 'build.lock', *extra]
        paths += [r['repo_state'] for r in state['requests'].values() if r['status'] in LIVE and r.get('repo_state')]
        return self.gate.observe_paths(paths)

    def wait_event(self, fd, changed, identities=(), timeout=None):
        descriptors = []
        try:
            poller = select.poll()
            poller.register(fd, select.POLLIN)
            state = self.read()
            watched = list(identities)
            watched += [r['waiter'] for r in state['requests'].values()
                        if r['status'] in LIVE and self.waiter_alive(r)]
            seen = set()
            for identity in watched:
                key = (identity['pid'], identity['start'])
                if key in seen or identity['pid'] == os.getpid():
                    continue
                seen.add(key)
                try:
                    process_fd = os.pidfd_open(identity['pid'])
                except ProcessLookupError:
                    changed = True
                    continue
                descriptors.append(process_fd)
                if not self.gate.alive(identity):
                    changed = True
                poller.register(process_fd, select.POLLIN)
            if not changed:
                poller.poll(None if timeout is None else max(0, math.ceil(timeout * 1000)))
        finally:
            for descriptor in descriptors:
                os.close(descriptor)

    def summary(self, *, owner=None, session_id=None, repo_state=None):
        state = self.read()
        ordered = self.ordered(state)
        positions = {r['id']: i + 1 for i, r in enumerate(ordered)}
        rows = []
        for entry in state['requests'].values():
            if entry['status'] not in LIVE:
                continue
            rows.append({k: entry.get(k) for k in ('id', 'sequence', 'lane', 'kind', 'owner', 'session_id',
                                                  'status', 'batch', 'created', 'granted', 'started')} | {
                'position': positions.get(entry['id']), 'reason': self.reason(entry),
                'waiter_alive': self.waiter_alive(entry)})
        own = [r for r in rows if r['owner'] == owner and (not session_id or r['session_id'] == session_id)]
        legacy = []
        if repo_state:
            repo = load(repo_state)
            coord = repo.get('batches', {}).get(repo.get('coordinator'))
            if coord and not coord.get('queue_revision'):
                legacy.append({'kind': 'coordinator', 'batch': coord['id'], 'owner': coord['owner']})
        record = self.gate.read_record()
        if record and record.get('phase') != 'finished' and not record.get('queue_revision'):
            legacy.append({'kind': 'build', 'owner': record.get('owner'), 'label': record.get('label')})
        return {'version': VERSION, 'revision': REVISION, 'policy': 'delivery:2/test:1; FIFO within eligible lane',
                'delivery_streak': state['delivery_streak'], 'order': [r['id'] for r in ordered],
                'requests': rows, 'own': own, 'compatibility': 'mixed' if legacy else 'cooperative',
                'legacy_clients': legacy, 'scope': 'new clients only; old worktree entrypoints may bypass fairness'}
