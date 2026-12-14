"""Build one source snapshot on an ephemeral GitHub-hosted runner."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time

from contract import DELIVERY, parts, validate

ROOT = Path(__file__).resolve().parents[2]
RESULT = ROOT / 'build/hukori-result'
REQUEST = ROOT / 'ci/hukori/request.json'
SMOKE = {'tasks': ['assembleRelease'], 'properties': {}, 'mode': 'smoke'}


def sha(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def setup(product):
    sdk = Path(os.environ['ANDROID_HOME'])
    packages = {'platforms;android-37.2': 'platforms/android-37.2/android.jar',
                'build-tools;37.0.0': 'build-tools/37.0.0/aapt2'}
    if product:
        packages.update({'ndk;30.0.16248370': 'ndk/30.0.16248370/source.properties',
                         'cmake;4.1.2': 'cmake/4.1.2/bin/cmake'})
    missing = [key for key, path in packages.items() if not (sdk / path).is_file()]
    if missing:
        subprocess.run(['sdkmanager', '--install', *missing], check=True)
    if product:
        subprocess.run(['rustup', 'target', 'add', 'aarch64-linux-android'], check=True)
        subprocess.run(['cargo', 'fetch', '--locked', '--manifest-path', 'native/lmdb/Cargo.toml',
                        '--target', 'aarch64-linux-android'], check=True)


def command(request):
    if request == SMOKE:
        return ['./gradlew', '-p', 'ci/hukori/smoke', 'assembleRelease', '--console=plain']
    args = ['./gradlew', '--init-script', 'ci/hukori/central.gradle', *request['tasks']]
    args.extend(f'-P{k}={v}' for k, v in sorted(request['properties'].items()))
    return [*args, '--console=plain', '--profile', '--no-daemon']


def collect(product, success):
    roots = [p for p in ROOT.iterdir() if p.is_dir() and not p.name.startswith('.')]
    if not product:
        roots = [ROOT / 'ci/hukori/smoke']
    files = {}
    for module in roots:
        build = module / 'build'
        paths = [*build.glob('test-results/**/*.xml'), *build.glob('reports/lint-results*.xml')]
        if success:
            paths.extend(build.glob('outputs/apk/**/*.apk'))
        if product and module.name == 'app':
            paths.extend(p for p in (ROOT / 'build/reports/profile').rglob('*') if p.is_file())
        for path in paths:
            if not path.resolve(strict=True).is_relative_to(ROOT) or not path.is_file():
                raise ValueError('Unexpected output path')
            name = path.relative_to(ROOT).as_posix()
            target = RESULT / name
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(path, target)
            files[name] = sha(target)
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
    status = 1
    try:
        setup(product)
        args = command({**request, 'tasks': tasks})
        if part == 'unit-tests':
            args.append('--continue')
        status = subprocess.call(args)
    finally:
        receipt = {'schema': 2, 'part': part, 'tasks': tasks, 'request': request, 'commit': os.environ['GITHUB_SHA'],
                   'run': int(os.environ['GITHUB_RUN_ID']), 'attempt': int(os.environ['GITHUB_RUN_ATTEMPT']),
                   'exit_code': status, 'seconds': round(time.monotonic() - start, 2),
                   'files': collect(product, status == 0)}
        (RESULT / 'receipt.json').write_text(json.dumps(receipt, sort_keys=True, indent=2) + '\n')
    return status


if __name__ == '__main__':
    sys.exit(main())
