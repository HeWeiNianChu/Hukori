#!/usr/bin/env python3
"""Describe complete native inputs without compiling or emitting signing secrets.

The builder consumes only this explicit environment. Unknown Cargo configuration
or compiler overrides disable both output caching and up-to-date reuse, rather
than reuse a possibly stale native binary. NDK/Rust toolchain contents and pinned
Cargo source contents are Gradle file inputs; no mutable target is shared.
"""
import argparse
import json
import os
from pathlib import Path
import subprocess
import sys
import tomllib

ROOT = Path(__file__).resolve().parents[1]
NDK_VERSION = '30.0.16248370'
ENV_KEYS = ('PATH', 'HOME', 'LANG', 'LC_ALL', 'TZ', 'TMPDIR', 'CARGO_HOME', 'RUSTUP_HOME',
            'RUSTUP_TOOLCHAIN', 'CARGO_BUILD_JOBS', 'MAKEFLAGS', 'MFLAGS', 'NUM_JOBS',
            'RUSTFLAGS', 'CARGO_ENCODED_RUSTFLAGS', 'CARGO_BUILD_RUSTFLAGS', 'RUSTC_WRAPPER',
            'RUSTC_WORKSPACE_WRAPPER', 'CARGO_BUILD_RUSTC_WRAPPER', 'CARGO_BUILD_RUSTC_WORKSPACE_WRAPPER',
            'CFLAGS', 'CPPFLAGS', 'CXXFLAGS', 'LDFLAGS', 'ARFLAGS', 'CC', 'CXX', 'AR', 'RANLIB')
ABI_TARGETS = {'arm64-v8a': ('aarch64-linux-android', 'aarch64-linux-android'),
               'armeabi-v7a': ('armv7-linux-androideabi', 'armv7a-linux-androideabi'),
               'x86': ('i686-linux-android', 'i686-linux-android'),
               'x86_64': ('x86_64-linux-android', 'x86_64-linux-android')}


def android_abis(value='arm64-v8a'):
    values = value.split(',')
    if not values or len(values) != len(set(values)) or any(v not in ABI_TARGETS for v in values):
        raise ValueError('Invalid Android ABI list; default is arm64-v8a only')
    return values


def configuration(kind, environ=None, root=ROOT):
    environ = os.environ if environ is None else environ
    environment = {k: environ[k] for k in ENV_KEYS if k in environ}
    # Do not inherit unrelated CARGO_*/compiler search paths silently. Forward
    # them for compatibility, but conservatively disable output-cache reuse.
    extras = {k: v for k, v in environ.items() if k.startswith(('CARGO_', 'RUST', 'CC_', 'AR_', 'CFLAGS_', 'CPPFLAGS_', 'CXXFLAGS_'))
              or k in ('CPATH', 'C_INCLUDE_PATH', 'CPLUS_INCLUDE_PATH', 'LIBRARY_PATH', 'COMPILER_PATH', 'SDKROOT', 'LD_LIBRARY_PATH')}
    # Offline compilation has no use for registry credentials; never serialize them.
    if any('TOKEN' in k or 'PASSWORD' in k or 'SECRET' in k or 'CREDENTIAL' in k for k in extras):
        extras = {k: v for k, v in extras.items() if not any(s in k for s in ('TOKEN', 'PASSWORD', 'SECRET', 'CREDENTIAL'))}
    environment.update(extras)
    if environ.get('CARGO_TARGET_DIR'):
        raise ValueError('Shared CARGO_TARGET_DIR is not allowed; each native task owns its Cargo local state')
    sdk = Path(environ.get('ANDROID_HOME', environ.get('ANDROID_SDK_ROOT', str(Path.home() / 'Android/Sdk'))))
    ndk = Path(environ.get('ANDROID_NDK_HOME', str(sdk / 'ndk' / NDK_VERSION))).resolve()
    tool_inputs = [str(ndk / 'source.properties'), str(ndk / 'toolchains/llvm/prebuilt/linux-x86_64'), str(Path(sys.executable).resolve())]
    identity = {'ndk': str(ndk), 'python': sys.version, 'platform': sys.platform, 'machine': os.uname().machine, 'api': '26', 'page_size': '16384'}
    safe = not any(environment.get(k) for k in extras if k not in ('RUSTUP_HOME', 'RUSTUP_TOOLCHAIN', 'CARGO_HOME', 'CARGO_BUILD_JOBS'))
    safe = safe and not any(environment.get(k) for k in ('CFLAGS', 'CPPFLAGS', 'CXXFLAGS', 'LDFLAGS', 'ARFLAGS', 'CC', 'CXX', 'AR', 'RANLIB'))
    cargo = rustc = ''
    if kind == 'lmdb':
        sysroot = Path(subprocess.check_output(['rustc', '--print', 'sysroot'], text=True, env=environment).strip()).resolve()
        cargo, rustc = str(sysroot / 'bin/cargo'), str(sysroot / 'bin/rustc')
        # Includes the host build-script toolchain, target stdlib and LLVM driver.
        tool_inputs.extend([str(sysroot / 'bin'), str(sysroot / 'lib')])
        identity['rustc'] = subprocess.check_output([rustc, '-vV'], text=True, env=environment).strip()
        identity['cargo'] = subprocess.check_output([cargo, '-V'], text=True, env=environment).strip()
        cargo_home = Path(environ.get('CARGO_HOME', str(Path.home() / '.cargo')))
        configs = {cargo_home / name for name in ('config', 'config.toml')}
        for parent in (root / 'native/lmdb', root / 'native', root, *root.parents):
            configs.update(parent / '.cargo' / name for name in ('config', 'config.toml'))
        for path in sorted(configs):
            if path.is_file():
                tool_inputs.append(str(path))
                config = tomllib.loads(path.read_text())
                # Registry/source/net config affects offline resolution and is a
                # file input. Custom build/target/env/include sections are not
                # assumed portable; their build still runs, without output reuse.
                safe = safe and set(config) <= {'net', 'source', 'registries', 'registry', 'target'}
                host = next((line[6:] for line in identity['rustc'].splitlines() if line.startswith('host: ')), '')
                android_targets = {value[0] for value in ABI_TARGETS.values()}
                for target, options in config.get('target', {}).items():
                    # Exact unrelated target settings (e.g. Windows) are not
                    # consumed here. Android linker/ar are explicitly replaced
                    # by the pinned NDK in the original and current builders.
                    if target.startswith('cfg(') or target == host:
                        safe = safe and not options
                    elif target in android_targets:
                        safe = safe and set(options) <= {'linker', 'ar'}
                for source in config.get('source', {}).values():
                    for field in ('directory', 'local-registry'):
                        if source.get(field):
                            # Cargo resolves config paths from the parent of .cargo,
                            # including files outside the current checkout.
                            tool_inputs.append(str((path.parent.parent / source[field]).resolve()))
        lock = tomllib.loads((root / 'native/lmdb/Cargo.lock').read_text())
        for package in lock['package']:
            source = package.get('source', '')
            if source and not source.startswith('registry+'):
                # Git/path overrides are not modelled by registry source trees.
                # Keep compiling, but never publish/reuse an incomplete cache key.
                safe = False
            if source.startswith('registry+'):
                sources = list((cargo_home / 'registry/src').glob('*/' + package['name'] + '-' + package['version']))
                if not sources:
                    # Cargo may be able to use a configured offline vendor. Do
                    # not promise a hit when all consumed source identity is unknown.
                    safe = False
                tool_inputs.extend(str(p) for p in sources)
    return {'python': str(Path(sys.executable).resolve()), 'ndk': str(ndk), 'cargo': cargo, 'rustc': rustc,
            'identity': identity, 'environment': environment, 'tool_inputs': sorted(set(tool_inputs)), 'cache_safe': bool(safe)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--kind', choices=('lmdb', 'file-worker'), required=True)
    args = parser.parse_args()
    print(json.dumps(configuration(args.kind), sort_keys=True))


if __name__ == '__main__':
    main()
