#!/bin/sh
# Builds app/src/main/c into app/src/main/jniLibs with the host's clang and the NDK's sysroot,
# so it also works on an arm64 machine (the NDK's own compilers are x86-64 only).
set -e
cd "$(dirname "$0")/.."
S=${NDK_SYSROOT:-${ANDROID_HOME:-/opt/android-sdk}/ndk-sysroot-r29}
[ -d "$S/sysroot" ] || python3 tools/fetch-sysroot.py "$S"
T=aarch64-linux-android; API=29; L=$S/sysroot/usr/lib/$T/$API
OUT=app/src/main/jniLibs/arm64-v8a; mkdir -p $OUT
clang --target=$T$API --sysroot="$S/sysroot" -std=c11 -O2 -fPIC -Wall -Wextra -Werror -Wno-unused-parameter \
  -fvisibility=hidden -fstack-protector-strong -shared -nostdlib -fuse-ld=lld \
  -Wl,-z,max-page-size=16384 -Wl,-soname,libscope.so -Wl,--no-undefined -Wl,--build-id \
  -o $OUT/libscope.so "$L/crtbegin_so.o" app/src/main/c/uvcstream.c \
  -L"$L" -lc -llog "$S"/lib/clang/*/lib/linux/libclang_rt.builtins-aarch64-android.a "$L/crtend_so.o"
llvm-strip --strip-unneeded $OUT/libscope.so
ls -l $OUT/libscope.so
