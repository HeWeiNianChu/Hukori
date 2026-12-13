#!/usr/bin/env python3
"""Pinned SQLCipher Android builds. Build dependencies, not toolchain installers."""
import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tarfile
import urllib.request
from hukori_build import guard_entry

SOURCES = {
    'sqlcipher-android-4.20.0': ('sqlcipher/sqlcipher-android', 'refs/tags/v4.20.0', '42bdf33a81a88c144aa1470cfe31e3eb993e334e893a4d0a2921c8c57f2e6aae'),
    'sqlcipher-4.20.0': ('sqlcipher/sqlcipher', 'refs/tags/v4.20.0', '38705f51b61ac0636a5fd064f9a77fafabc7227b2aa2513f1b14c8bb1102affc'),
    'openssl-openssl-3.5.9': ('openssl/openssl', 'refs/tags/openssl-3.5.9', '796831ec533bf41998eaaee9d632d921b8a69f57394fa4086ff01a941113d26d'),
    'libtomcrypt-476a9579ae94f32b9ea9e2747bfb04b302370259': ('sqlcipher/libtomcrypt', '476a9579ae94f32b9ea9e2747bfb04b302370259', 'd4c18f3ad1acb4c13ebde0f0956e792465f0c9cbd5d4862a327e5f0926f523fb'),
}
TARGETS = {'arm64-v8a': 'android-arm64', 'armeabi-v7a': 'android-arm', 'x86': 'android-x86', 'x86_64': 'android-x86_64'}

def sha(path):
    with open(path, 'rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()

def run(args, cwd, env=None):
    subprocess.run(list(map(str, args)), cwd=cwd, env=env, check=True)

def main():
    guard_entry(__file__, 'Hukori SQLCipher')
    p=argparse.ArgumentParser()
    p.add_argument('--provider', required=True, choices=['ltc','openssl'])
    p.add_argument('--work', type=Path, required=True)
    p.add_argument('--source-cache', type=Path)
    p.add_argument('--abis', default='arm64-v8a', help='Android ABI list; additional targets require explicit selection')
    p.add_argument('--ndk', type=Path, default=Path(os.environ.get('ANDROID_HOME',str(Path.home()/'Android/Sdk')))/'ndk/30.0.16248370')
    p.add_argument('--jobs', type=int, default=4)
    a=p.parse_args();a.work=a.work.resolve();a.work.mkdir(parents=True,exist_ok=True)
    with open(a.work/'build.lock','w') as lock:
        fcntl.flock(lock,fcntl.LOCK_EX)
        build(a)

def build(a):
    abi_list=a.abis.split(',')
    if not abi_list or len(set(abi_list)) != len(abi_list) or any(abi not in TARGETS for abi in abi_list):
        raise ValueError('--abis must contain unique supported Android ABIs')
    cache=(a.source_cache or a.work/'sources').resolve();cache.mkdir(parents=True,exist_ok=True)
    for name,(repo,ref,digest) in SOURCES.items():
        archive=cache/(name+'.tar.gz')
        if not archive.exists():
            temporary=archive.with_suffix('.download')
            url=f'https://codeload.github.com/{repo}/tar.gz/{ref}'
            with urllib.request.urlopen(url,timeout=60) as response,open(temporary,'wb') as out:
                shutil.copyfileobj(response,out)
            if sha(temporary)!=digest:raise RuntimeError('Source checksum mismatch: '+name)
            temporary.replace(archive)
        if sha(archive)!=digest:raise RuntimeError('Source checksum mismatch: '+name)
        if not (cache/name).exists():
            with tarfile.open(archive) as tar:tar.extractall(cache,filter='data')
    android=cache/'sqlcipher-android-4.20.0';core=cache/'sqlcipher-4.20.0'
    if not (core/'sqlite3.c').exists():
        run(['./configure','--with-tempstore=yes','--disable-tcl'],core)
        run(['make',f'-j{a.jobs}','sqlite3.c'],core)
    project=a.work/'native'
    if not project.exists():
        shutil.copytree(android/'sqlcipher/src/main/jni',project)
        shutil.copytree(cache/'libtomcrypt-476a9579ae94f32b9ea9e2747bfb04b302370259',project/'libtomcrypt/src',dirs_exist_ok=True)
        for f in ['sqlite3.c','sqlite3.h']:shutil.copy2(core/f,project/'sqlcipher'/f)
    mk=(project/'sqlcipher/Android.mk').read_text()
    flags=re.findall(r'-D[A-Za-z0-9_=]+',mk.split('else',1)[1].split('endif',1)[0])
    flags=[f.replace('SQLCIPHER_CRYPTO_LIBTOMCRYPT','SQLCIPHER_CRYPTO_OPENSSL') if a.provider=='openssl' else f for f in flags]
    env=os.environ.copy();env['ANDROID_NDK_ROOT']=str(a.ndk)
    env['PATH']=str(a.ndk/'toolchains/llvm/prebuilt/linux-x86_64/bin')+os.pathsep+env['PATH']
    env['SQLCIPHER_CFLAGS']=' '.join(flags)
    for abi in abi_list:
        if abi not in TARGETS:raise ValueError(abi)
        if a.provider=='openssl':
            crypto=a.work/'openssl'/abi;crypto.mkdir(parents=True,exist_ok=True)
            if not (crypto/'Makefile').exists():
                run([cache/'openssl-openssl-3.5.9/Configure',TARGETS[abi],'no-shared','no-tests','no-apps','no-module','-D__ANDROID_API__=26','-fPIC'],crypto,env)
            run(['make',f'-j{a.jobs}','build_generated','libcrypto.a'],crypto,env)
            libs=project/'sqlcipher/android-libs';(libs/abi).mkdir(parents=True,exist_ok=True)
            shutil.copy2(crypto/'libcrypto.a',libs/abi/'libcrypto.a')
            shutil.copytree(cache/'openssl-openssl-3.5.9/include',libs/'include'/abi,dirs_exist_ok=True)
            shutil.copytree(crypto/'include',libs/'include'/abi,dirs_exist_ok=True)
        output=a.work/a.provider
        run([a.ndk/'ndk-build','NDK_PROJECT_PATH=null',f'APP_BUILD_SCRIPT={project}/Android.mk',f'NDK_APPLICATION_MK={project}/Application.mk',f'APP_ABI={abi}','APP_PLATFORM=android-26','APP_OPTIM=release','NDK_DEBUG=0',f'NDK_OUT={output}/obj',f'NDK_LIBS_OUT={output}/jni',f'-j{a.jobs}'],project,env)
    output=a.work/a.provider
    report={'provider':a.provider,'sqlcipher':'4.20.0','openssl':'3.5.9' if a.provider=='openssl' else None,'ndk':a.ndk.name,'api':26,'flags':flags,'sources':{k:v[2] for k,v in SOURCES.items()},'libraries':{abi:sha(output/'jni'/abi/'libsqlcipher.so') for abi in abi_list}}
    (output/'build.json').write_text(json.dumps(report,indent=2)+'\n')
    notices=output/'notices';notices.mkdir(exist_ok=True)
    for name,source in [('SQLCipher-LICENSE',core/'LICENSE.md'),('LibTomCrypt-LICENSE',cache/'libtomcrypt-476a9579ae94f32b9ea9e2747bfb04b302370259/LICENSE'),('OpenSSL-LICENSE',cache/'openssl-openssl-3.5.9/LICENSE.txt')]:
        if source.exists():shutil.copy2(source,notices/name)
    print(json.dumps(report,indent=2))
if __name__=='__main__':main()
