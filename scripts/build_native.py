#!/usr/bin/env python3
"""Build selected Android native outputs (ARM64 by default), under the gate."""
import argparse
import concurrent.futures
import os
from pathlib import Path
import shutil
import subprocess
from hukori_native_inputs import ROOT, ABI_TARGETS, android_abis, configuration


def build(args):
    abis = android_abis(args.abis)
    if args.api != 26:
        raise ValueError('Hukori native targets retain API 26')
    ndk = Path(args.ndk)
    llvm = ndk / 'toolchains/llvm/prebuilt/linux-x86_64/bin'
    output = Path(args.output).resolve()
    root = ROOT.resolve()
    if not output.is_relative_to(root / ('core-store' if args.kind == 'lmdb' else 'core-files') / 'build'):
        raise ValueError('Native output must be owned by its module build directory')
    output.mkdir(parents=True, exist_ok=True)
    if args.kind == 'file-worker':
        def worker(abi):
            compiler = ABI_TARGETS[abi][1]
            destination = output / 'hukori-files' / abi / 'worker'
            destination.parent.mkdir(parents=True, exist_ok=True)
            subprocess.run([str(llvm / f'{compiler}{args.api}-clang++'), '-std=c++17', '-D_FILE_OFFSET_BITS=64',
                            '-O2', '-Wall', '-Wextra', '-Werror', '-fPIE', '-pie', '-static-libstdc++', '-pthread',
                            '-Wl,-z,max-page-size=16384', f'-ffile-prefix-map={root}=.',
                            str(root / 'core-files/src/main/cpp/file_worker.cpp'), '-o', str(destination)], check=True)
        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
            list(pool.map(worker, abis))
        selected = output / 'hukori-files'
    else:
        target_dir = Path(args.cargo_target).resolve()
        if not target_dir.is_relative_to(root / 'core-store/build'):
            raise ValueError('Cargo target must be local state owned by core-store/build')
        for abi in abis:
            target, compiler = ABI_TARGETS[abi]
            compiler_path = str(llvm / f'{compiler}{args.api}-clang')
            target_env = target.replace('-', '_')
            env = dict(os.environ, RUSTC=args.rustc, CARGO_TARGET_DIR=str(target_dir))
            env.update({f'CC_{target_env}': compiler_path, f'AR_{target_env}': str(llvm / 'llvm-ar'),
                        f'CARGO_TARGET_{target_env.upper()}_LINKER': compiler_path})
            # Remap only the checkout path, preserving any explicitly consumed
            # user flags; strip final JNI output just like the original builder.
            if not args.portable_paths:
                pass  # Preserve unknown Cargo target/build rustflags; output reuse is disabled.
            elif env.get('CARGO_ENCODED_RUSTFLAGS'):
                env['CARGO_ENCODED_RUSTFLAGS'] += '\x1f--remap-path-prefix=' + str(root) + '=.'
            else:
                env['RUSTFLAGS'] = (env.get('RUSTFLAGS', '') + ' --remap-path-prefix=' + str(root) + '=.').strip()
            env[f'CFLAGS_{target_env}'] = (env.get(f'CFLAGS_{target_env}', '') + f' -ffile-prefix-map={root}=.').strip()
            subprocess.run([args.cargo, 'build', '--manifest-path', str(root / 'native/lmdb/Cargo.toml'),
                            '--release', '--target', target, '--locked', '--offline'], cwd=root / 'native/lmdb', env=env, check=True)
            destination = output / abi / 'libhukori_lmdb.so'
            destination.parent.mkdir(parents=True, exist_ok=True)
            subprocess.run([compiler_path, '-shared', '-O3', '-fPIC', '-Wl,-z,max-page-size=16384',
                            f'-ffile-prefix-map={root}=.', str(root / 'native/lmdb/jni.c'),
                            str(target_dir / target / 'release/libhukori_lmdb.a'), '-ldl', '-lm', '-llog',
                            '-o', str(destination)], check=True)
            subprocess.run([str(llvm / 'llvm-strip'), '--strip-unneeded', str(destination)], check=True)
        selected = output
    # Only these task-owned ABI directories are retired after a successful build.
    # Unknown files, shared Cargo targets and user data are never cleaned.
    for abi in ABI_TARGETS:
        stale = selected / abi
        if abi not in abis and stale.is_dir():
            expected = 'worker' if args.kind == 'file-worker' else 'libhukori_lmdb.so'
            if stale.is_symlink() or any(p.name != expected or p.is_symlink() or not p.is_file() for p in stale.iterdir()):
                raise ValueError('Unknown content in old task ABI output; preserved: ' + str(stale))
            shutil.rmtree(stale)


def main():
    from hukori_build import guard_entry
    guard_entry(__file__, 'Hukori Android native')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--kind', choices=('lmdb', 'file-worker'), required=True)
    parser.add_argument('--abis', default='arm64-v8a')
    parser.add_argument('--api', type=int, default=26)
    parser.add_argument('--portable-paths', action='store_true')
    parser.add_argument('--ndk')
    parser.add_argument('--output', required=True)
    parser.add_argument('--cargo-target', default=str(ROOT / 'core-store/build/native/cargo'))
    parser.add_argument('--cargo')
    parser.add_argument('--rustc')
    args = parser.parse_args()
    try:
        android_abis(args.abis)
    except ValueError as error:
        parser.error(str(error))
    if not args.ndk or (args.kind == 'lmdb' and (not args.cargo or not args.rustc)):
        config = configuration(args.kind)
        args.ndk = args.ndk or config['ndk']
        args.cargo = args.cargo or config['cargo']
        args.rustc = args.rustc or config['rustc']
    build(args)


if __name__ == '__main__':
    main()
