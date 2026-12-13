#!/usr/bin/env python3
"""Hukori build leases: legacy exclusivity and reviewed adaptive admission."""
from __future__ import annotations

import argparse
import ctypes
import errno
import fcntl
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import re
import select
import signal
import subprocess
import sys
import time
import uuid

STATE_DIR = Path.home() / '.local/state/hukori-build'
TOKEN_KEY = 'HUKORI_BUILD_JOB'
GRADLE_DAEMON = 'org.gradle.launcher.daemon.bootstrap.GradleDaemon'
REUSABLE_WORKERS = {'org.jetbrains.kotlin.daemon.KotlinCompileDaemon',
                    'worker.org.gradle.process.internal.worker.GradleWorkerMain'}
BUSY = 75
SOURCE_CHANGED = 76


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


_queue_spec = importlib.util.spec_from_file_location('hukori_build_queue', Path(__file__).with_name('build_queue.py'))
queue_module = importlib.util.module_from_spec(_queue_spec)
_queue_spec.loader.exec_module(queue_module)


_resource_spec = importlib.util.spec_from_file_location('hukori_build_resources', Path(__file__).with_name('build_resources.py'))
resource_module = importlib.util.module_from_spec(_resource_spec)
_resource_spec.loader.exec_module(resource_module)


def resources():
    from types import SimpleNamespace
    return resource_module.Manager(SimpleNamespace(**globals()))


def reservation_active(state, bid):
    return bool(bid and (state.get('coordinator') == bid or bid in state.get('test_coordinators', {})))


def admission_queue():
    # Resolve the module globals dynamically (also works with the runpy entry).
    from types import SimpleNamespace
    return queue_module.Queue(SimpleNamespace(**globals()))


class Cancelled(BaseException):
    def __init__(self, signum):
        self.signum = signum


def event(kind, **fields):
    print(json.dumps({'hukori_build': kind, **fields}, ensure_ascii=False), file=sys.stderr, flush=True)


def boot_id():
    return Path('/proc/sys/kernel/random/boot_id').read_text().strip()


def process(pid):
    try:
        path = Path('/proc') / str(pid)
        if path.stat().st_uid != os.getuid():
            return None
        fields = (path / 'stat').read_text().rsplit(')', 1)[1].split()
        if fields[0] == 'Z':
            return None
        return {'pid': int(pid), 'start': int(fields[19]), 'ppid': int(fields[1])}
    except (FileNotFoundError, ProcessLookupError, PermissionError):
        return None


def alive(identity):
    current = process(identity.get('pid', -1))
    return current is not None and current['start'] == identity.get('start')


def proc_env(pid):
    try:
        return dict(item.split(b'=', 1) for item in (Path('/proc') / str(pid) / 'environ').read_bytes().split(b'\0') if b'=' in item)
    except (FileNotFoundError, ProcessLookupError, PermissionError):
        return {}


def tagged_processes(record):
    if not record or record.get('boot') != boot_id() or not record.get('job'):
        return []
    token = record['job'].encode()
    result = []
    for path in Path('/proc').iterdir():
        if not path.name.isdigit():
            continue
        identity = process(int(path.name))
        if identity and proc_env(identity['pid']).get(TOKEN_KEY.encode()) == token:
            result.append(identity)
    return result


def read_legacy_record():
    try:
        value = json.loads((STATE_DIR / 'current.json').read_text())
        if not isinstance(value, dict):
            raise ValueError('Invalid Hukori build state; preserve it for inspection.')
        return value
    except FileNotFoundError:
        return {}


def read_record():
    token = os.environ.get(TOKEN_KEY)
    if token:
        record = resources().record(token)
        if record:
            return record
    return read_legacy_record()


def write_record(record):
    if record.get('protocol') == 2:
        resource_module.atomic(STATE_DIR / 'leases' / (record['job'] + '.json'), record)
        if record.get('legacy_mirror'):
            # One identity-bound mirror for old nested entrypoints; the inherited
            # shared build lock still excludes every independent legacy builder.
            resource_module.atomic(STATE_DIR / 'current.json', record)
        return
    temporary = STATE_DIR / f'.current-{os.getpid()}.json'
    temporary.write_text(json.dumps(record, ensure_ascii=False) + '\n')
    temporary.chmod(0o600)
    os.replace(temporary, STATE_DIR / 'current.json')


def public_record(record):
    return {key: record[key] for key in ('label', 'cwd', 'started', 'owner', 'phase', 'cpus', 'exit_code') if key in record}


def hukori_root(cwd):
    path = Path(cwd).resolve()
    for candidate in (path, *path.parents):
        settings = candidate / 'settings.gradle.kts'
        try:
            if re.search(r'rootProject\.name\s*=\s*[\'"]Hukori[\'"]', settings.read_text()):
                return candidate
        except (FileNotFoundError, PermissionError, NotADirectoryError):
            pass
    return None


def process_args(pid):
    try:
        return [a.decode(errors='replace') for a in (Path('/proc') / str(pid) / 'cmdline').read_bytes().split(b'\0') if a]
    except (FileNotFoundError, ProcessLookupError, PermissionError):
        return []


def ancestors(identity):
    while identity:
        yield identity
        identity = process(identity['ppid'])


def gradle_daemon(identity):
    """Read the daemon's actual request, not its fixed ~/.gradle/daemon cwd."""
    args = process_args(identity['pid'])
    if GRADLE_DAEMON not in args:
        return None
    index = args.index(GRADLE_DAEMON) + 1
    if index == len(args):
        return None
    version = args[index]
    home = proc_env(identity['pid']).get(b'GRADLE_USER_HOME', str(Path.home() / '.gradle').encode()).decode()
    log = Path(home) / 'daemon' / version / f'daemon-{identity["pid"]}.out.log'
    result = {**identity, 'kind': 'gradle_daemon', 'log': str(log), 'state': 'unknown'}
    # Idle health checks can bury the last transition arbitrarily far back.
    # Walk backwards in chunks only until the last request and state are known.
    try:
        with log.open('rb') as stream:
            end = stream.seek(0, os.SEEK_END)
            result['log_size'] = end
            suffix = b''
            transition = None
            while end:
                start = max(0, end - 65536)
                stream.seek(start)
                data = stream.read(end - start) + suffix
                lines = data.splitlines(keepends=True)
                suffix = lines.pop(0) if start else b''
                offset = start + len(data)
                for line in reversed(lines):
                    offset -= len(line)
                    if transition is None:
                        if b'[org.gradle.launcher.daemon.server.DaemonRegistryUpdater] Marking the daemon as idle' in line:
                            transition = 'idle'
                        elif any(mark in line for mark in (b'[org.gradle.launcher.daemon.server.DaemonRegistryUpdater] Marking the daemon as busy', b'[org.gradle.launcher.daemon.server.DefaultIncomingConnectionHandler] Received command: Build{')):
                            transition = 'busy'
                    if 'request_offset' not in result:
                        match = re.search(rb'\[org.gradle.launcher.daemon.server.DefaultIncomingConnectionHandler\] Received command: Build\{id=[^,]+, currentDir=(.*)\}', line)
                        if match:
                            result.update(cwd=os.fsdecode(match[1]), request_offset=offset)
                    if transition and 'request_offset' in result:
                        result['state'] = transition
                        return result
                end = start
            if transition:
                result['state'] = transition
    except OSError:
        pass  # Unknown state never grants a lease.
    return result


def gradle_daemons():
    result = []
    for path in Path('/proc').iterdir():
        if path.name.isdigit() and (identity := process(int(path.name))):
            daemon = gradle_daemon(identity)
            if daemon:
                result.append(daemon)
    return result


def daemon_for_job(daemon, record):
    """Accept a new request in this job's cwd, including a reused daemon."""
    if not daemon or daemon.get('state') != 'busy' or daemon.get('cwd') != record.get('cwd'):
        return False
    for previous in record.get('daemon_baseline', []):
        if (previous['pid'], previous['start']) == (daemon['pid'], daemon['start']):
            return daemon.get('request_offset', -1) >= previous.get('log_size', 0)
    return daemon['start'] >= record.get('owner', {}).get('start', float('inf'))


def remaining_processes(record, owned_only=False):
    """Build work holds the slot; idle Gradle/Kotlin/worker services do not."""
    if not record or record.get('boot') != boot_id():
        return []
    daemons = {d['pid']: d for d in gradle_daemons()}
    pending = {pid: d for pid, d in daemons.items() if daemon_for_job(d, record)}
    tagged = {p['pid']: p for p in tagged_processes(record)}
    if owned_only:
        # The subreaper also owns detached workers which clear their environment.
        # Such a worker cannot release the lease merely by dropping the job tag.
        for path in Path('/proc').iterdir():
            if path.name.isdigit() and (identity := process(int(path.name))) and identity['ppid'] == record['owner']['pid']:
                monitor = resource_module.load(STATE_DIR / 'monitor.json', {})
                if monitor.get('boot') == boot_id() and monitor.get('process') == identity:
                    continue
                tagged[identity['pid']] = identity
    for identity in tagged.values():
        if owned_only and not any(p['pid'] == record['owner']['pid'] or daemon_for_job(daemons.get(p['pid']), record)
                                  for p in ancestors(identity)):
            continue
        args = process_args(identity['pid'])
        daemon = daemons.get(identity['pid'])
        if daemon:
            # The initial process environment can retain an old Hukori token
            # after the same daemon starts serving a different project.
            if daemon['state'] != 'idle' and (not daemon.get('cwd') or hukori_root(daemon['cwd'])) and (
                    record.get('protocol') != 2 or daemon_for_job(daemon, record)):
                pending[identity['pid']] = daemon
        elif REUSABLE_WORKERS.intersection(args):
            # Their synchronous clients / active Gradle request are the lease.
            # These JVMs remain available for the next build after completion.
            continue
        else:
            pending[identity['pid']] = identity
    return list(pending.values())


def unmanaged_builds():
    """One read-only admission scan. Never signal or adopt these processes."""
    found = []
    parents = {p['pid'] for p in ancestors(process(os.getpid()))}
    for path in Path('/proc').iterdir():
        if not path.name.isdigit() or int(path.name) in parents:
            continue
        identity = process(int(path.name))
        if not identity:
            continue
        try:
            args = process_args(identity['pid'])
            if not args:
                continue
            daemon = gradle_daemon(identity)
            if daemon:
                if daemon['state'] != 'idle' and hukori_root(daemon.get('cwd', (path / 'cwd').resolve(strict=True))):
                    found.append(daemon)
                continue
            gradle = 'org.gradle.wrapper.GradleWrapperMain' in args or 'org.gradle.launcher.GradleMain' in args
            native = Path(args[0]).name in ('cargo', 'rustc', 'make', 'ninja', 'cc1', 'cc1plus', 'clang', 'clang++', 'clang-21', 'clang-22')
            script = any(Path(a).name in ('build_store_native.sh', 'build_sqlcipher.py', 'build_file_worker.py', 'build_native.py') for a in args[:3] if not any(c.isspace() for c in a))
            if not (gradle or native or script):
                continue
            cwd = (path / 'cwd').resolve(strict=True)
            if hukori_root(cwd):
                found.append({**identity, 'cwd': str(cwd), 'kind': 'gradle' if gradle else 'native'})
        except (OSError, IndexError):
            continue
    return found


def source_fingerprint(cwd):
    """HEAD plus input metadata; no hashing of large evidence/caches before admission."""
    root = hukori_root(cwd)
    if root is None:
        raise ValueError('This scheduler is only for Hukori workspaces.')
    def git(*args):
        return subprocess.check_output(['git', '-C', str(root), *args], stderr=subprocess.DEVNULL)
    digest = hashlib.sha256(git('rev-parse', 'HEAD'))
    tracked = git('ls-files', '-z').split(b'\0')
    extra = git('ls-files', '-z', '--others', '--exclude-standard', '--', '.', ':!:evidence', ':!:experiments', ':!:Jar', ':!:竞品', ':!:ai-sessions', ':!:catalog').split(b'\0')
    for name in sorted(set(tracked + extra + [b'local.properties', b'signing.properties'])):
        if not name:
            continue
        path = root / os.fsdecode(name)
        digest.update(name)
        try:
            stat = path.lstat()
            digest.update(repr((stat.st_mode, stat.st_size, stat.st_mtime_ns, stat.st_ctime_ns)).encode())
            if path.is_symlink():
                digest.update(os.fsencode(os.readlink(path)))
        except FileNotFoundError:
            digest.update(b'missing')
    return digest.hexdigest()


def lock_stream(create=True):
    if create:
        STATE_DIR.mkdir(mode=0o700, parents=True, exist_ok=True)
    # Read-only lock descriptors do not generate our own CLOSE_WRITE wakeups.
    return os.fdopen(os.open(STATE_DIR / 'build.lock', os.O_RDONLY | (os.O_CREAT if create else 0), 0o600), 'r')


def owns_slot():
    token = os.environ.get(TOKEN_KEY)
    if not token:
        return False
    record = read_record()
    owner = record.get('owner', {})
    if record.get('job') != token or record.get('boot') != boot_id() or not alive(owner):
        return False
    lineage = list(ancestors(process(os.getpid())))
    if not any(p['pid'] == owner['pid'] or daemon_for_job(gradle_daemon(p), record) for p in lineage):
        return False
    try:
        with ((STATE_DIR / 'leases' / (token + '.lock')).open('r') if record.get('protocol') == 2 else lock_stream(False)) as stream:
            try:
                fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
                return False
            except BlockingIOError:
                return True
    except FileNotFoundError:
        return False


def build_environment(record):
    env = os.environ.copy()
    env[TOKEN_KEY] = record['job']
    return env


def is_gradle_command(command):
    if Path(command[0]).name in ('gradlew', 'gradle'):
        return True
    if Path(command[0]).name in ('bash', 'sh') and len(command) > 1 and Path(command[1]).name == 'gradlew':
        return True
    return 'org.gradle.wrapper.GradleWrapperMain' in command or 'org.gradle.launcher.GradleMain' in command


def gradle_command(command, cwd):
    """Keep all build options intact; never stop another session's daemon."""
    if any(arg in ('--stop', '--foreground') for arg in command):
        raise ValueError('The build gate does not stop shared daemons or launch foreground servers.')
    return list(command)


def observe_paths(paths):
    """Observe files and their creation/replacement, without a timer or polling.

    A daemon may be visible in /proc before its log directory exists. Watch the
    nearest existing ancestor until the file appears; callers re-arm after each
    filesystem event. The post-registration identity check closes mkdir/rename
    races while installing watches.
    """
    libc = ctypes.CDLL(None, use_errno=True)
    notify = libc.inotify_init1(os.O_CLOEXEC | os.O_NONBLOCK)
    if notify < 0:
        raise OSError(ctypes.get_errno(), 'Cannot observe Hukori state')
    def existing(path):
        while True:
            try:
                stat = path.stat()
                return path, (stat.st_dev, stat.st_ino, stat.st_mtime_ns)
            except FileNotFoundError:
                if path == path.parent:
                    raise
                path = path.parent
    try:
        watched = []
        # MODIFY, CLOSE_WRITE, MOVED_FROM/TO, CREATE, DELETE, DELETE_SELF, MOVE_SELF.
        mask = 0x2 | 0x8 | 0x40 | 0x80 | 0x100 | 0x200 | 0x400 | 0x800
        for target in dict.fromkeys(Path(p).absolute() for p in paths):
            for requested in (target, target.parent):
                while True:
                    path, identity = existing(requested)
                    if libc.inotify_add_watch(notify, os.fsencode(path), mask) >= 0:
                        watched.append((requested, path, identity))
                        break
                    error = ctypes.get_errno()
                    if error != errno.ENOENT:
                        raise OSError(error, 'Cannot observe Hukori state; preserve existing build')
        changed = any(existing(requested) != (path, identity) for requested, path, identity in watched)
        return notify, changed
    except BaseException:
        os.close(notify)
        raise


def wait_for_process_exit(identities, recheck=None):
    """Wait for a process/log event, then recheck actual daemon ownership/state."""
    poller = select.poll()
    descriptors = []
    try:
        logs = {p['log'] for p in identities if 'log' in p}
        changed = False
        if logs:
            notify, changed = observe_paths(logs)
            descriptors.append(notify)
            poller.register(notify, select.POLLIN)
        for identity in identities:
            try:
                fd = os.pidfd_open(identity['pid'])
            except ProcessLookupError:
                continue
            if not alive(identity):
                os.close(fd)
                continue
            descriptors.append(fd)
            poller.register(fd, select.POLLIN)
        # Register first, then recheck: an idle transition during setup is not lost.
        if changed or (recheck and {(p['pid'], p['start']) for p in recheck()} != {(p['pid'], p['start']) for p in identities}):
            return
        if descriptors:
            poller.poll()
    finally:
        for fd in descriptors:
            os.close(fd)


def subreaper():
    libc = ctypes.CDLL(None, use_errno=True)
    if libc.prctl(36, 1, 0, 0, 0) != 0:  # PR_SET_CHILD_SUBREAPER
        raise OSError(ctypes.get_errno(), 'Cannot supervise build descendants')


def signal_owned(record, signum):
    owner = record.get('owner', {})
    if not alive(owner):
        return
    for identity in tagged_processes(record):
        # The tag can be copied. Only the supervisor's actual descendants are
        # owned; detached grandchildren are adopted by the Linux subreaper.
        lineage = list(ancestors(process(identity['pid'])))
        if not any(p['pid'] == owner['pid'] for p in lineage):
            continue
        # Even a newly spawned daemon may serve other builds later. Cancel its
        # client and wait for the request to settle; never kill reusable JVMs.
        if any(GRADLE_DAEMON in process_args(p['pid']) or REUSABLE_WORKERS.intersection(process_args(p['pid'])) for p in lineage):
            continue
        try:
            fd = os.pidfd_open(identity['pid'])
        except ProcessLookupError:
            continue
        try:
            if alive(identity):
                signal.pidfd_send_signal(fd, signum)
        except ProcessLookupError:
            pass
        finally:
            os.close(fd)


def reap_children(child, record, cancelling=False):
    failed = 0
    if cancelling:
        signal_owned(record, signal.SIGTERM)
    # The synchronous client is the cheapest completion event. Only inspect
    # residual work afterwards, rather than reacting to every compiler log line.
    child.wait()
    while True:
        if cancelling:
            signal_owned(record, signal.SIGTERM)
        # Reap exit events without waiting for reusable daemon JVMs to exit.
        while True:
            try:
                pid, status = os.waitpid(-1, os.WNOHANG)
            except ChildProcessError:
                break
            if not pid:
                break
            code = os.waitstatus_to_exitcode(status)
            if pid == child.pid:
                child.returncode = code
            elif code and not failed:
                failed = code
        pending = remaining_processes(record, owned_only=True)
        if not pending:
            # Catch a detached worker which exited during the /proc scan.
            while True:
                try:
                    pid, status = os.waitpid(-1, os.WNOHANG)
                except ChildProcessError:
                    break
                if not pid:
                    break
                code = os.waitstatus_to_exitcode(status)
                if code and not failed:
                    failed = code
            break
        wait_for_process_exit(pending, lambda: remaining_processes(record, owned_only=True))
    return child.returncode if child.returncode else failed


def cleanup_children(child, record):
    # Graceful cancellation, then one deadline for escalation; no polling loop.
    old_int = signal.signal(signal.SIGINT, signal.SIG_IGN)
    old_term = signal.signal(signal.SIGTERM, signal.SIG_IGN)
    def deadline(_signum, _frame):
        signal_owned(record, signal.SIGKILL)
    old_alarm = signal.signal(signal.SIGALRM, deadline)
    signal.setitimer(signal.ITIMER_REAL, 10)
    try:
        reap_children(child, record, cancelling=True)
    finally:
        signal.setitimer(signal.ITIMER_REAL, 0)
        signal.signal(signal.SIGALRM, old_alarm)
        signal.signal(signal.SIGINT, old_int)
        signal.signal(signal.SIGTERM, old_term)


def execute(args, record, lease_fd):
    record.update(cpus=sorted(os.sched_getaffinity(0)), phase='running')
    write_record(record)
    command = args.command
    if args.profile == 'gradle' or is_gradle_command(command):
        command = gradle_command(command, args.cwd)
    subreaper()
    before = source_fingerprint(args.cwd)
    event('running', **public_record(record))
    child = None
    code = 1
    try:
        # Block cancellation over spawn so the child is always known to cleanup.
        previous_mask = signal.pthread_sigmask(signal.SIG_BLOCK, {signal.SIGINT, signal.SIGTERM})
        try:
            child = subprocess.Popen(command, cwd=args.cwd, env=build_environment(record), start_new_session=True, pass_fds=(lease_fd,) if isinstance(lease_fd, int) else lease_fd,
                                     preexec_fn=lambda: signal.pthread_sigmask(signal.SIG_SETMASK, previous_mask))
        finally:
            signal.pthread_sigmask(signal.SIG_SETMASK, previous_mask)
        code = reap_children(child, record)
    except Cancelled as cancellation:
        if child:
            cleanup_children(child, record)
        code = 128 + cancellation.signum
    except BaseException:
        if child:
            cleanup_children(child, record)
        raise
    finally:
        # Detached build work and active reused-daemon requests keep the lease.
        # Idle reusable services remain alive without delaying the next build.
        changed = before != source_fingerprint(args.cwd)
        if changed and code == 0:
            code = SOURCE_CHANGED
        record.update(phase='finished', exit_code=code if code >= 0 else 128 - code, source_changed=changed)
        write_record(record)
        event('finished', **public_record(record), source_changed=changed)
    return record['exit_code']


def require_execution_checkout(cwd):
    """A released checkout cannot start fresh work, including an older queued run."""
    root = hukori_root(cwd)
    marker = subprocess.check_output(['git', '-C', str(root), 'rev-parse', '--path-format=absolute',
                                      '--git-path', 'hukori-storage.json'], text=True).strip()
    path = Path(marker)
    if not path.is_file():
        return
    value = json.loads(path.read_text())
    if not value.get('registry'):
        return
    resource = json.loads(Path(value['registry']).read_text())['resources'][value['resource']]
    if Path(resource['path']).resolve() != root or resource.get('release') or resource['status'] in ('collected', 'pooled'):
        raise ValueError('Managed execution checkout was released; use a new reviewed snapshot')


def run(args):
    if not args.command:
        raise ValueError('run requires a command after --')
    args.cwd = str(Path(args.cwd).resolve())
    if hukori_root(args.cwd) is None:
        raise ValueError('This scheduler is only for Hukori workspaces.')
    if owns_slot():
        if read_record().get('protocol') == 2 and hukori_root(args.cwd) != hukori_root(read_record()['cwd']):
            raise ValueError('An adaptive nested lease cannot write a different execution checkout')
        command = gradle_command(args.command, args.cwd) if args.profile == 'gradle' or is_gradle_command(args.command) else args.command
        os.chdir(args.cwd)
        os.execvpe(command[0], command, build_environment(read_record()))
    if resources().enabled():
        return adaptive_run(args)
    baseline = source_fingerprint(args.cwd) if args.wait else None
    queue = admission_queue()
    batch_state = getattr(args, 'batch_state', None)
    batch_id = getattr(args, 'batch_id', None)
    if bool(batch_state) != bool(batch_id):
        raise ValueError('Internal batch admission needs state and batch identity')
    session_id = current_session_id()
    entry = (queue.batch_ticket(batch_state, batch_id) if batch_state else
             queue.enqueue('run', 'test', owner=session_id or f'process-{os.getpid()}',
                           session_id=session_id, label=args.label))
    ticket = entry['id']
    stream = None
    execution_entered = False
    settled = False
    pending = []
    emitted = False

    def acquire(_entry):
        nonlocal pending
        lease = lock_stream()
        try:
            fcntl.flock(lease, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            lease.close()
            previous = read_record()
            owner = previous.get('owner')
            pending = [owner] if owner and alive(owner) else remaining_processes(previous) + unmanaged_builds()
            return None
        previous = read_record()
        pending = list({p['pid']: p for p in remaining_processes(previous) + unmanaged_builds()}.values())
        if pending:
            lease.close()
            return None
        return lease

    try:
        while stream is None:
            fd, changed = queue.observe()
            try:
                stream = queue.try_grant(ticket, acquire, recover_idle=True)
                if stream is not None:
                    break
                if not emitted:
                    event('waiting' if args.wait else 'busy', queue_request=ticket,
                          reason='fair_admission_or_existing_build', **public_record(read_record()))
                    emitted = True
                if not args.wait:
                    return BUSY
                # Include reused-daemon logs; an idle transition need not exit a PID.
                if any(p.get('log') for p in pending):
                    os.close(fd)
                    fd, changed = queue.observe([p['log'] for p in pending if p.get('log')])
                    # Registration precedes this recheck; no lost idle transition.
                    if not remaining_processes(read_record()) and not unmanaged_builds():
                        changed = True
                queue.wait_event(fd, changed, pending)
            finally:
                os.close(fd)
        require_execution_checkout(args.cwd)
        if baseline and baseline != source_fingerprint(args.cwd):
            event('source_changed', reason='workspace_changed_while_waiting', cwd=args.cwd)
            queue.finish(ticket, code=SOURCE_CHANGED)
            return SOURCE_CHANGED
        record = {'job': uuid.uuid4().hex, 'boot': boot_id(), 'owner': process(os.getpid()),
                  'daemon_baseline': gradle_daemons(), 'queue_request': ticket,
                  'queue_revision': queue_module.REVISION, 'lane': entry['lane'],
                  'label': args.label, 'cwd': args.cwd, 'started': time.strftime('%Y-%m-%dT%H:%M:%S%z'), 'phase': 'starting'}
        write_record(record)  # Durable identity precedes any compiler process.
        queue.running(ticket, record['job'])
        execution_entered = True
        code = execute(args, record, stream.fileno())
        settled = True
        queue.finish(ticket, code=code)
        return code
    finally:
        queue.cancel_waiter(ticket)
        if stream is not None:
            entry_now = queue.read()['requests'][ticket]
            if not execution_entered and entry_now['status'] == 'granted':
                # Acquired here but failed before starting a compiler, not an
                # unknown/disappearing waiter or another coordinator's grant.
                queue.finish(ticket, code=1)
            # An exceptional cleanup may be uncertain: merely close our fd so
            # an inherited lease still protects any residual owned work.
            if settled or not execution_entered:
                fcntl.flock(stream, fcntl.LOCK_UN)
            stream.close()


def adaptive_run(args):
    manager, queue = resources(), admission_queue()
    baseline = source_fingerprint(args.cwd)
    batch_state, batch_id = getattr(args, 'batch_state', None), getattr(args, 'batch_id', None)
    if bool(batch_state) != bool(batch_id):
        raise ValueError('Internal batch admission needs state and batch identity')
    attempts = 0
    while True:
        session_id = current_session_id()
        entry = (queue.batch_ticket(batch_state, batch_id) if batch_state else
                 queue.enqueue('run', getattr(args, 'lane', 'test'),
                     owner=session_id or f'process-{os.getpid()}',
                     session_id=session_id, label=args.label))
        ticket, lease, entered, settled = entry['id'], None, False, False
        emitted = None
        try:
            while lease is None:
                manager.ensure_monitor()
                fd, changed = queue.observe([manager.path, STATE_DIR / 'monitor.json'])
                try:
                    lease = queue.try_grant(ticket, lambda e: manager.try_acquire(args, e, serial=attempts > 0), concurrent=True)
                    if lease:
                        break
                    reason = manager.read().get('blocked_reason', 'fair_admission')
                    if reason != emitted:
                        event('waiting' if args.wait else 'busy', queue_request=ticket, reason=reason)
                        emitted = reason
                    if not args.wait:
                        return BUSY
                    # Re-elect only on a sampler exit/state event; no client timer loop.
                    monitor = resource_module.load(STATE_DIR / 'monitor.json', {}).get('process')
                    queue.wait_event(fd, changed, [monitor] if monitor and alive(monitor) else ())
                finally:
                    os.close(fd)
            require_execution_checkout(args.cwd)
            if baseline != source_fingerprint(args.cwd):
                code = SOURCE_CHANGED
                lease.record.update(phase='finished', exit_code=code)
                write_record(lease.record)
            else:
                queue.running(ticket, lease.record['job'])
                entered = True
                code = execute(args, lease.record, lease.filenos())
                if manager.cancel_requested(lease.record['job']):
                    code = resource_module.DEFERRED
            manager.finish(lease.record, code)
            queue.finish(ticket, code=code)
            settled = True
        finally:
            queue.cancel_waiter(ticket)
            if lease:
                if not entered and not settled:
                    lease.record.update(phase='finished', exit_code=1)
                    write_record(lease.record)
                    manager.finish(lease.record, 1)
                    queue.finish(ticket, code=1)
                lease.close()
        if code != resource_module.DEFERRED or attempts or batch_state or (lease and lease.record.get('calibration')):
            return code
        attempts += 1
        event('resource_retry', attempt=attempts, reason='requeue_once_serial_after_recovery')
        args.wait = True


def status():
    held = False
    try:
        with lock_stream(False) as stream:
            try:
                fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError:
                held = True
            record = read_record()
            remaining = [] if held else remaining_processes(record) + unmanaged_builds()
    except FileNotFoundError:
        record, remaining = {}, unmanaged_builds()
    print(json.dumps({'status': 'busy' if held or remaining else 'idle', 'lock_held': held,
                      'build': public_record(record), 'remaining_processes': remaining,
                      'queue': admission_queue().summary(), 'resources': resources().summary()}, ensure_ascii=False))
    return 0


def guard_entry(script, label):
    """Guard a Python native build entry without recursive acquisition."""
    if not owns_slot():
        raise SystemExit(main(['run', '--cwd', str(Path(script).resolve().parent.parent), '--label', label,
                               '--', sys.executable, str(Path(script).resolve()), *sys.argv[1:]]))


def main(argv=None):
    arguments = list(sys.argv[1:] if argv is None else argv)
    if arguments[:1] in (["submit"], ["batch"], ["wait"], ["report"], ["withdraw"], ["storage"]) or (arguments[:1] == ["status"] and any(a in ("--tasks", "--task") or a.startswith("--task=") for a in arguments)):
        import importlib.util
        spec = importlib.util.spec_from_file_location('hukori_build_batch', Path(__file__).with_name('build_batch.py'))
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        return module.main(arguments)
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest='operation', required=True)
    sub.add_parser('status')
    sub.add_parser('owned', help=argparse.SUPPRESS)
    resource_parser = sub.add_parser('resources')
    resource_parser.add_argument('action', choices=('status', 'enable', 'disable', 'reserve'))
    resource_parser.add_argument('--reserve-gib', type=int, help='Available memory reserve for the reserve action (minimum 1 GiB)')
    resource_parser.add_argument('--max-jobs', type=int, choices=(1, 2, 3), default=3)
    execute_parser = sub.add_parser('run')
    execute_parser.add_argument('--wait', action='store_true')
    execute_parser.add_argument('--batch-state', help=argparse.SUPPRESS)
    execute_parser.add_argument('--batch-id', help=argparse.SUPPRESS)
    execute_parser.add_argument('--lane', choices=('delivery', 'test'), default='test', help=argparse.SUPPRESS)
    execute_parser.add_argument('--cwd', default=os.getcwd())
    execute_parser.add_argument('--label', default='Hukori build')
    execute_parser.add_argument('--profile', choices=('auto', 'gradle'), default='auto')
    execute_parser.add_argument('command', nargs=argparse.REMAINDER)
    args = parser.parse_args(argv)
    if getattr(args, 'command', [])[:1] == ['--']:
        args.command.pop(0)
    def interrupted(signum, _frame):
        raise Cancelled(signum)
    old = {s: signal.signal(s, interrupted) for s in (signal.SIGINT, signal.SIGTERM)}
    try:
        if args.operation == 'resources':
            if args.action == 'reserve':
                if args.reserve_gib is None:
                    raise ValueError('resources reserve requires --reserve-gib')
                result = resources().configure_reserve(args.reserve_gib * resource_module.GIB)
            else:
                if args.reserve_gib is not None:
                    raise ValueError('--reserve-gib requires the reserve action')
                result = resources().summary() if args.action == 'status' else resources().configure(
                    enabled=args.action == 'enable', max_jobs=args.max_jobs)
            print(json.dumps(result, ensure_ascii=False, indent=2))
            return 0
        if args.operation == 'status':
            return status()
        if args.operation == 'owned':
            return 0 if owns_slot() else 1
        return run(args)
    except Cancelled as cancellation:
        event('cancelled', signal=cancellation.signum)
        return 128 + cancellation.signum
    except (OSError, ValueError, subprocess.SubprocessError, StopIteration) as error:
        event('error', message=str(error))
        return 1
    finally:
        for signum, handler in old.items():
            signal.signal(signum, handler)


if __name__ == '__main__':
    sys.exit(main())
