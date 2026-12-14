"""Build one source snapshot on an ephemeral GitHub-hosted runner."""
from contextlib import suppress
import hashlib
import json
import os
from pathlib import Path
import shutil
import signal
import subprocess
import sys
import time

from contract import DELIVERY, parts, validate

ROOT = Path(__file__).resolve().parents[2]
RESULT = ROOT / 'build/hukori-result'
REQUEST = ROOT / 'ci/hukori/request.json'
SMOKE = {'tasks': ['assembleRelease'], 'properties': {}, 'mode': 'smoke'}
UNIT_TIMEOUT = 25 * 60
BUILD_TIMEOUT = 45 * 60


def sha(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def run_command(args, deadline):
    """All setup commands and Gradle share one wall-clock budget per job."""
    if time.monotonic() >= deadline:
        raise subprocess.TimeoutExpired(args, 0)
    process = subprocess.Popen(args, start_new_session=True)
    try:
        return process.wait(timeout=max(0, deadline - time.monotonic()))
    except subprocess.TimeoutExpired:
        # Only signal the new session we own. A wrapper can exit before its workers.
        with suppress(ProcessLookupError):
            os.killpg(process.pid, signal.SIGTERM)
        with suppress(subprocess.TimeoutExpired):
            process.wait(timeout=15)
        with suppress(ProcessLookupError):
            os.killpg(process.pid, signal.SIGKILL)
        with suppress(subprocess.TimeoutExpired):
            process.wait(timeout=5)
        raise


def setup(product, deadline):
    def install(args):
        status = run_command(args, deadline)
        if status:
            raise subprocess.CalledProcessError(status, args)

    sdk = Path(os.environ['ANDROID_HOME'])
    packages = {'platforms;android-37.2': 'platforms/android-37.2/android.jar',
                'build-tools;37.0.0': 'build-tools/37.0.0/aapt2'}
    if product:
        packages.update({'ndk;30.0.16248370': 'ndk/30.0.16248370/source.properties',
                         'cmake;4.1.2': 'cmake/4.1.2/bin/cmake'})
    missing = [key for key, path in packages.items() if not (sdk / path).is_file()]
    if missing:
        install(['sdkmanager', '--install', *missing])
    if product:
        install(['rustup', 'target', 'add', 'aarch64-linux-android'])
        install(['cargo', 'fetch', '--locked', '--manifest-path', 'native/lmdb/Cargo.toml',
                 '--target', 'aarch64-linux-android'])


def command(request):
    args = ['./gradlew', '--console=plain', '--no-daemon', '--stacktrace',
            '-Dorg.gradle.internal.http.connectionTimeout=60000',
            '-Dorg.gradle.internal.http.socketTimeout=120000']
    if request == SMOKE:
        return [*args, '-p', 'ci/hukori/smoke', 'assembleRelease']
    args.extend(['--init-script', 'ci/hukori/central.gradle', '--profile', *request['tasks']])
    args.extend(f'-P{k}={v}' for k, v in sorted(request['properties'].items()))
    return args


def report_robolectric_cache(phase):
    cache = Path.home() / '.m2/repository/org/robolectric'
    jars = list(cache.rglob('android-all-instrumented-*.jar'))
    print(f'Robolectric instrumented jars {phase}: {len(jars)}', flush=True)


def collect(product, success):
    roots = [p for p in ROOT.iterdir() if p.is_dir() and not p.name.startswith('.')]
    if not product:
        roots = [ROOT / 'ci/hukori/smoke']
    files = {}
    for module in roots:
        build = module / 'build'
        paths = [*build.glob('test-results/**/TEST-*.xml'), *build.glob('reports/lint-results*.xml')]
        if success:
            paths.extend(build.glob('outputs/apk/**/*.apk'))
        if product and module.name == 'app':
            paths.extend(p for p in (ROOT / 'build/reports/profile').rglob('*') if p.is_file())
        for path in paths:
            name = path.relative_to(ROOT).as_posix()
            target = RESULT / name
            try:
                if not path.resolve(strict=True).is_relative_to(ROOT) or not path.is_file():
                    raise ValueError('Unexpected output path')
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(path, target)
                files[name] = sha(target)
            except (OSError, ValueError):
                if success:
                    raise
                # A disappearing or incomplete report must not bury the original failure.
                target.unlink(missing_ok=True)
                print(f'::warning::Could not preserve {name}', flush=True)
    return files


def main():
    os.chdir(ROOT)
    if (ROOT / 'signing.properties').exists() or (ROOT / 'local.properties').exists():
        raise ValueError('Unexpected private build configuration')
    matrix = sys.argv[1:] == ['--matrix']
    # The plan job only checks out ci/hukori. Inspect the commit tree without
    # fetching app blobs, and still require a complete checkout to compile.
    product = (ROOT / 'app/build.gradle.kts').is_file()
    if matrix:
        product = bool(subprocess.check_output(['git', 'ls-tree', '--name-only', 'HEAD', 'app/build.gradle.kts']))
    request = json.loads(REQUEST.read_text()) if REQUEST.exists() else (DELIVERY if product else SMOKE)
    if product:
        validate(request)
    if product != (request != SMOKE):
        raise ValueError('Build request and source tree do not match')
    if subprocess.check_output(['git', 'rev-parse', 'HEAD'], text=True).strip() != os.environ['GITHUB_SHA']:
        raise ValueError('Checkout differs from the requested revision')
    plan = parts(request)
    if matrix:
        print(json.dumps(list(plan)))
        return 0
    part = os.environ['HUKORI_PART']
    tasks = plan[part]
    RESULT.mkdir(parents=True)
    start = time.monotonic()
    budget = UNIT_TIMEOUT if part == 'unit-tests' else BUILD_TIMEOUT
    deadline = start + budget
    status = 1
    try:
        if part == 'unit-tests':
            report_robolectric_cache('before')
        setup(product, deadline)
        args = command({**request, 'tasks': tasks})
        if part == 'unit-tests':
            args.append('--continue')
        status = run_command(args, deadline)
    except subprocess.TimeoutExpired as error:
        status = 124
        print(f'::error::{part} exceeded {budget}s during {error.cmd[0]}', flush=True)
    finally:
        receipt = {'schema': 2, 'part': part, 'tasks': tasks, 'request': request, 'commit': os.environ['GITHUB_SHA'],
                   'run': int(os.environ['GITHUB_RUN_ID']), 'attempt': int(os.environ['GITHUB_RUN_ATTEMPT']),
                   'exit_code': status, 'seconds': round(time.monotonic() - start, 2),
                   'files': collect(product, status == 0)}
        (RESULT / 'receipt.json').write_text(json.dumps(receipt, sort_keys=True, indent=2) + '\n')
        if part == 'unit-tests':
            report_robolectric_cache('after')
    return status


if __name__ == '__main__':
    sys.exit(main())
