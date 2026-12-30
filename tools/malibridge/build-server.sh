#!/usr/bin/env bash
# build-server.sh <MaliBridge dir> <NDK dir> <jniLibs out dir>
# Builds MaliBridge by ASEbrahim (https://github.com/ASEbrahim/MaliBridge) server
# binaries (libvkbridge_server.so and libvkbridge_jni.so, 16 KiB aligned) from a
# temporary copy with DroidLinux/DroidDeck patches applied so external/MaliBridge stays clean.
set -euo pipefail
src=$(cd "$1" && pwd)
here=$(cd "$(dirname "$0")" && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cp -R "$src"/{common,server,scripts,third_party} "$work"
for p in "$here"/patches/*.patch; do
    [ -f "$p" ] || continue
    if command -v patch >/dev/null 2>&1; then
        patch -d "$work" -p1 --forward --silent < "$p"
    else
        (cd "$work" && git apply --whitespace=nowarn "$p")
    fi
done
if git_dir=$(git -C "$src" rev-parse --absolute-git-dir 2>/dev/null); then
    export GIT_DIR="$git_dir" GIT_WORK_TREE="$src"
fi
bash "$work/scripts/build-server-android.sh" "$2" "$3"
