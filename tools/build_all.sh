#!/usr/bin/env bash
# DroidLinux - Deterministic all-in-one build pipeline (Stages 1..6) with
# content-addressed local stage caching and GPL-3.0 Corresponding Source emission.
#
# Usage:
#   tools/build_all.sh [--smoke] [--variant debug|release] [--gpl-source]
#
# Copyright (C) 2026 DroidLinux Contributors
# Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).

set -euo pipefail

REPO_ROOT=$(CDPATH= cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
CACHE_DIR=${DROIDLINUX_BUILD_CACHE:-"${HOME}/.cache/droidlinux-build"}
SMOKE=0
VARIANT=debug
EMIT_GPL_SOURCE=0

while [[ $# -gt 0 ]]; do
  case "$1" in
    --smoke) SMOKE=1; shift ;;
    --variant) VARIANT=${2:?missing variant}; shift 2 ;;
    --gpl-source) EMIT_GPL_SOURCE=1; shift ;;
    *) echo "Unknown option: $1" >&2; exit 2 ;;
  esac
done

case "$VARIANT" in
  debug) GRADLE_TASK="assembleDebug"; TEST_TASK="testDebugUnitTest" ;;
  release) GRADLE_TASK="assembleRelease"; TEST_TASK="testReleaseUnitTest" ;;
  *) echo "Variant must be debug or release" >&2; exit 2 ;;
esac

export APP_VERSION_CODE=${APP_VERSION_CODE:-$(sed -n 's/.*versionCode = \([0-9][0-9]*\).*/\1/p' "$REPO_ROOT/app/build.gradle.kts" | head -n 1)}
export APP_VERSION_NAME=${APP_VERSION_NAME:-$(sed -n 's/.*versionName = "\([^"]*\)".*/\1/p' "$REPO_ROOT/app/build.gradle.kts" | head -n 1)}
PYTHON_BIN=${PYTHON_BIN:-$(command -v python3 || command -v python3.11 || echo python3)}
export PYTHON_BIN

mkdir -p "$CACHE_DIR/steps"

hash_cmd() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum
  else
    shasum -a 256
  fi
}

inputs_hash() {
  local label=$1; shift
  (
    cd "$REPO_ROOT"
    printf '%s\n%s\n%s\n' "$label" "$APP_VERSION_CODE" "$APP_VERSION_NAME"
    find "$@" -type f ! -name '*.pyc' 2>/dev/null | LC_ALL=C sort | while IFS= read -r f; do
      hash_cmd < "$f"
      printf ' %s\n' "$f"
    done
  ) | hash_cmd | cut -d' ' -f1
}

restore_step() {
  local stage=$1 hash=$2 dest=$3
  local stored="$CACHE_DIR/steps/$stage/$hash"
  [[ -f "$stored/.complete" ]] || return 1
  mkdir -p "$dest"
  (cd "$stored" && tar -cf - --exclude .complete .) | tar -xf - -C "$dest"
  echo "[$stage] cache hit ($hash)"
}

save_step() {
  local stage=$1 hash=$2 src=$3
  local stored="$CACHE_DIR/steps/$stage/$hash"
  mkdir -p "$CACHE_DIR/steps/$stage"
  local part
  part=$(mktemp -d "${stored}.part.XXXXXX")
  (cd "$src" && tar -cf - .) | tar -xf - -C "$part"
  touch "$part/.complete"
  if [[ -e "$stored" ]]; then rm -rf "$part"; else mv "$part" "$stored" || rm -rf "$part"; fi
  echo "[$stage] cached ($hash)"
}

STAGE_WORK=$(mktemp -d "${TMPDIR:-/tmp}/droidlinux-pipeline.XXXXXX")
trap 'rm -rf "$STAGE_WORK"' EXIT

# --- Stage 1: Custom Ubuntu 26.04 arm64 .deb repository ---
STAGE1_OUT="$STAGE_WORK/apt-repo"
STAGE1_MODE=$([[ "$SMOKE" -eq 1 ]] && echo "meta" || echo "full")
STAGE1_HASH=$(inputs_hash "stage1-$STAGE1_MODE" \
  tools/ubuntu/build-debs.sh \
  tools/ubuntu/apt \
  tools/ubuntu/patches \
  tools/ubuntu/overlay-runtime \
  tools/linuxfs/overlay \
  tools/camera \
  tools/mali-xwayland)

if ! restore_step "stage1-$STAGE1_MODE" "$STAGE1_HASH" "$STAGE1_OUT"; then
  mkdir -p "$STAGE1_OUT"
  if [[ "$SMOKE" -eq 1 ]]; then
    "$REPO_ROOT/tools/ubuntu/build-debs.sh" --meta-only "$STAGE1_OUT"
  elif command -v docker >/dev/null 2>&1; then
    docker run --rm --platform linux/arm64 \
      -e APP_VERSION_CODE="$APP_VERSION_CODE" \
      -e APP_VERSION_NAME="$APP_VERSION_NAME" \
      -e DROIDLINUX_IN_UBUNTU_CONTAINER=1 \
      -v "$REPO_ROOT:/src:ro" \
      -v "$STAGE1_OUT:/out" \
      ubuntu:26.04 /src/tools/ubuntu/build-debs.sh /out
  else
    echo "Docker unavailable; falling back to --meta-only Stage 1 build." >&2
    "$REPO_ROOT/tools/ubuntu/build-debs.sh" --meta-only "$STAGE1_OUT"
  fi
  save_step "stage1-$STAGE1_MODE" "$STAGE1_HASH" "$STAGE1_OUT"
fi

# --- Stage 4 (Full mode only): Ubuntu 26.04 + KDE Plasma 6 rootfs ---
if [[ "$SMOKE" -eq 0 && "${DROIDLINUX_BUILD_ROOTFS:-0}" == "1" ]]; then
  STAGE4_OUT="$STAGE_WORK/rootfs"
  STAGE4_HASH=$(inputs_hash "stage4-rootfs-$STAGE1_HASH" \
    tools/ubuntu/build.sh \
    tools/ubuntu/base.env \
    tools/ubuntu/packages-runtime.txt \
    tools/ubuntu/packages-desktop.txt \
    tools/ubuntu/mozilla.asc \
    tools/ubuntu/proc)
  if ! restore_step "stage4-rootfs" "$STAGE4_HASH" "$STAGE4_OUT"; then
    mkdir -p "$STAGE4_OUT"
    docker run --rm --privileged --platform linux/arm64 \
      -v "$REPO_ROOT:/src:ro" \
      -v "$STAGE1_OUT:/apt-repo:ro" \
      -v "$STAGE4_OUT:/out" \
      ubuntu:26.04 /src/tools/ubuntu/build.sh /apt-repo /out
    save_step "stage4-rootfs" "$STAGE4_HASH" "$STAGE4_OUT"
  fi
  mkdir -p "$REPO_ROOT/app/src/main/assets/rootfs"
  cp -f "$STAGE4_OUT/ubuntu-26.04-kde-arm64.tar.zst"* "$REPO_ROOT/app/src/main/assets/rootfs/"
fi

# --- Stage 5: Stage local APT repo into app/src/main/assets/apt-repo ---
if [[ "${DROIDLINUX_STAGE_APT_ASSETS:-0}" == "1" ]]; then
  rm -rf "$REPO_ROOT/app/src/main/assets/apt-repo"
  mkdir -p "$REPO_ROOT/app/src/main/assets/apt-repo"
  cp -a "$STAGE1_OUT/." "$REPO_ROOT/app/src/main/assets/apt-repo/"
fi

# --- Stage 6: Gradle Assemble, Unit Tests, APK Asset/16 KiB Validation ---
echo "== Running Gradle :app:$GRADLE_TASK :app:$TEST_TASK =="
(cd "$REPO_ROOT" && ./gradlew ":app:$GRADLE_TASK" ":app:$TEST_TASK" --no-daemon)

APK_PATH=$(find "$REPO_ROOT/app/build/outputs/apk/$VARIANT" -name '*.apk' | head -n 1)
if [[ -n "$APK_PATH" ]]; then
  "$PYTHON_BIN" "$REPO_ROOT/tools/check_apk_assets.py" "$APK_PATH" --apt-repo-dir "$STAGE1_OUT"
fi

if [[ "$EMIT_GPL_SOURCE" -eq 1 ]]; then
  mkdir -p "$REPO_ROOT/dist"
  SRC_TAR="$REPO_ROOT/dist/DroidLinux-${APP_VERSION_NAME}-source.tar.xz"
  echo "== Generating GPL-3.0 Corresponding Source archive: $SRC_TAR =="
  (cd "$REPO_ROOT" && git archive --format=tar --prefix="DroidLinux-${APP_VERSION_NAME}/" HEAD | xz -T0 -c > "$SRC_TAR")
  ls -lh "$SRC_TAR"
fi
