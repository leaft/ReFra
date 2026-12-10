#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail

ndk="$1"
abi="$2"
output="$3"
cd "$(dirname "$0")"

case "$abi" in
    arm64-v8a) arch=arm64; triple=aarch64-linux-android ;;
    armeabi-v7a) arch=arm; triple=armv7a-linux-androideabi; export GOARM=7 ;;
    x86_64) arch=amd64; triple=x86_64-linux-android ;;
    x86) arch=386; triple=i686-linux-android ;;
    *) echo "Unsupported Android ABI: $abi" >&2; exit 1 ;;
esac

compilers=("$ndk"/toolchains/llvm/prebuilt/*/bin/"${triple}29-clang")
compiler="${compilers[0]}"
if [[ ! -x "$compiler" && -f "$compiler.cmd" ]]; then
    compiler="$compiler.cmd"
fi
if [[ ! -f "$compiler" ]]; then
    echo "Android NDK clang not found: $compiler" >&2
    exit 1
fi

mkdir -p "$output/$abi"
GOOS=android GOARCH="$arch" CGO_ENABLED=1 CC="\"$compiler\"" \
    "${REFRA_GO:-go}" build -mod=readonly -trimpath -buildmode=c-shared \
    -ldflags="-s -w -extldflags=-Wl,-z,max-page-size=16384" \
    -o "$output/$abi/librefra_rclone.so" .
# c-shared also generates a C header, which the APK does not use.
rm "$output/$abi/librefra_rclone.h"
