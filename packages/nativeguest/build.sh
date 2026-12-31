#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-only
# Copyright (C) 2026 Fede2782
#
# Builds the Milestone 1 Native Userland hook (libddnatv-hook.so) with DroidLinux's
# generalized real-user identity.c (DL_USER / DL_HOME / DL_GECOS + /etc/group
# supplementary groups) and, when ANDROID_NDK_HOME is set, the optional 16 KiB-aligned
# PRoot fallback binaries (libproot.so, libproot-loader.so).

set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=packages/common.sh
source "${HERE}/../common.sh"
# shellcheck source=packages/nativeguest/sources.env
source "${HERE}/sources.env"

OUT_DIR="${1:-${DIST_ROOT}/nativeguest}"
APP_VERSION_CODE="${APP_VERSION_CODE:-100}"
CC_AARCH64="${CC_AARCH64:-aarch64-linux-gnu-gcc}"

STEP_HASH="$(compute_step_hash \
    "${HERE}/sources.env" \
    "${HERE}/build.sh" \
    "${HERE}/identity_generalized.c" \
    "version=${APP_VERSION_CODE}" \
    "ndk=${ANDROID_NDK_HOME:-none}")"

if try_restore_step_cache "nativeguest" "$STEP_HASH" "$OUT_DIR"; then
    exit 0
fi

require_cmd git
require_cmd python3

WORK_DIR="$(mktemp -d)"
trap 'rm -rf "$WORK_DIR"' EXIT
mkdir -p "$OUT_DIR"

# 1. Fetch pinned upstream DroidDeck nativeguest sources (commit verified in DROIDDECK-REFERENCES.md).
log_info "Cloning pinned DroidDeck (${DROIDDECK_COMMIT}) for tools/nativeguest..."
git clone --filter=blob:none --no-checkout "$DROIDDECK_REPO" "${WORK_DIR}/droiddeck"
git -C "${WORK_DIR}/droiddeck" sparse-checkout init --cone
git -C "${WORK_DIR}/droiddeck" sparse-checkout set tools/nativeguest tools/proot
git -C "${WORK_DIR}/droiddeck" checkout "$DROIDDECK_COMMIT"

# 2. Apply DroidLinux's generalized identity.c (real user + /etc/group supplementary groups)
#    and fix GCC 15 -Werror=unterminated-string-initialization in upstream gosys/gosys.c
#    where 8-byte char magic arrays were initialized with 8-char string literals.
cp -f "${HERE}/identity_generalized.c" "${WORK_DIR}/droiddeck/tools/nativeguest/hook/identity.c"

python3 - "${WORK_DIR}/droiddeck/tools/nativeguest/gosys/gosys.c" <<'PY'
import pathlib, sys
gosys_path = pathlib.Path(sys.argv[1])
text = gosys_path.read_text(encoding="utf-8")
replacements = [
    ('.magic = "CXGOSYS1"', ".magic = { 'C','X','G','O','S','Y','S','1' }"),
    ('.magic = "CXGOEND1"', ".magic = { 'C','X','G','O','E','N','D','1' }"),
]
for old, new in replacements:
    if old not in text:
        raise SystemExit(f"Expected magic initializer not found in {gosys_path}: {old}")
    text = text.replace(old, new, 1)
gosys_path.write_text(text, encoding="utf-8")
PY

# 3. Compile libddnatv-hook.so (arm64 glibc, 16 KiB ELF alignment).
if command -v "$CC_AARCH64" >/dev/null 2>&1; then
    log_info "Compiling libddnatv-hook.so with ${CC_AARCH64}..."
    bash "${WORK_DIR}/droiddeck/tools/nativeguest/build.sh" "${OUT_DIR}/libddnatv-hook.so" "$CC_AARCH64"
else
    ENGINE="$(detect_container_engine)"
    VOL_SUFFIX="$(container_volume_suffix)"
    log_info "${CC_AARCH64} not installed locally; compiling libddnatv-hook.so inside linux/arm64 ${ENGINE} container..."
    run_container --rm --platform linux/arm64 \
        -e HOST_UID="$(id -u)" \
        -e HOST_GID="$(id -g)" \
        -v "${WORK_DIR}/droiddeck/tools/nativeguest:/ng${VOL_SUFFIX}" \
        -v "${OUT_DIR}:/out${VOL_SUFFIX}" \
        "${UBUNTU_CONTAINER_IMAGE}" \
        bash -c 'apt-get update && apt-get install -y gcc libc6-dev binutils && bash /ng/build.sh /out/libddnatv-hook.so gcc && chown -R "${HOST_UID}:${HOST_GID}" /out 2>/dev/null || true'
fi

verify_elf_16k "${OUT_DIR}/libddnatv-hook.so"

# 4. Optionally build 16 KiB-aligned PRoot fallback when ANDROID_NDK_HOME is available.
HAS_PROOT="false"
if [[ -n "${ANDROID_NDK_HOME:-}" && -d "${ANDROID_NDK_HOME}" ]]; then
    log_info "Building optional PRoot fallback with 16 KiB ELF page alignment..."
    # Ensure 16 KiB max-page-size is enforced on PRoot link lines.
    sed -i 's|-Wl,-z,noexecstack|-Wl,-z,noexecstack -Wl,-z,max-page-size=16384|g' \
        "${WORK_DIR}/droiddeck/tools/proot/build.sh"
    NDK="${ANDROID_NDK_HOME}" bash "${WORK_DIR}/droiddeck/tools/proot/build.sh" "$OUT_DIR"
    verify_elf_16k "${OUT_DIR}/libproot.so"
    verify_elf_16k "${OUT_DIR}/libproot-loader.so"
    HAS_PROOT="true"
else
    log_warn "ANDROID_NDK_HOME not set; skipping optional PRoot fallback build."
fi

# 5. Emit verified manifest.json for AssetIntegrityChecker.
HOOK_SHA="$(file_sha256 "${OUT_DIR}/libddnatv-hook.so")"
HOOK_SIZE="$(stat -c %s "${OUT_DIR}/libddnatv-hook.so")"

python3 - "${OUT_DIR}/manifest.json" "$HOOK_SHA" "$HOOK_SIZE" "$HAS_PROOT" "$APP_VERSION_CODE" <<'PY'
import datetime, json, sys
out_path, sha, size_s, has_proot, ver_code = sys.argv[1:6]
manifest = {
    "schemaVersion": 1,
    "package": "nativeguest",
    "milestone": 1,
    "appVersionCode": int(ver_code),
    "builtAt": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
    "hook": {
        "file": "libddnatv-hook.so",
        "sha256": sha,
        "sizeBytes": int(size_s),
    },
    "prootFallbackBuilt": has_proot == "true",
}
with open(out_path, "w", encoding="utf-8") as handle:
    json.dump(manifest, handle, indent=2)
    handle.write("\n")
PY

save_step_cache "nativeguest" "$STEP_HASH" "$OUT_DIR"
log_info "Built ${OUT_DIR}/libddnatv-hook.so (${HOOK_SIZE} bytes, sha256=${HOOK_SHA})"
