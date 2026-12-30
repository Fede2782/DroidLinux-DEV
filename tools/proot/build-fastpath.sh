#!/usr/bin/env bash
# Builds libddfastpath.so (optional PRoot fast-path preload library, 16 KiB aligned).
# Adapted from DroidDeck tools/proot/fastpath/ (GPL-3.0).
# usage: tools/proot/build-fastpath.sh <output.so> [compiler, default aarch64-linux-gnu-gcc]
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
out=${1:?output path}
cc=${2:-aarch64-linux-gnu-gcc}
"$cc" -std=gnu11 -U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=0 -shared -fPIC -O2 -Wall -Wno-unused-function \
    -Wl,-z,max-page-size=16384 \
    -I"$here/fastpath" \
    -o "$out" "$here/fastpath/fastpath.c" -ldl -lpthread
"${cc%gcc}strip" --strip-unneeded "$out"
