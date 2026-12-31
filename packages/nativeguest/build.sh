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

# Resolve the actual Android NDK root (containing toolchains/llvm/prebuilt/...), even if
# ANDROID_NDK_HOME points to an Android SDK root or only ANDROID_HOME / ANDROID_SDK_ROOT is set.
resolve_android_ndk() {
    local candidate
    for candidate in "${ANDROID_NDK_HOME:-}" "${ANDROID_NDK_ROOT:-}"; do
        if [[ -n "$candidate" && -d "${candidate}/toolchains/llvm/prebuilt" ]]; then
            printf '%s' "$candidate"
            return 0
        fi
        if [[ -n "$candidate" && -d "${candidate}/ndk" ]]; then
            local latest
            latest="$(find "${candidate}/ndk" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)"
            if [[ -n "$latest" && -d "${latest}/toolchains/llvm/prebuilt" ]]; then
                printf '%s' "$latest"
                return 0
            fi
        fi
    done

    for candidate in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}"; do
        if [[ -n "$candidate" && -d "${candidate}/ndk" ]]; then
            local latest
            latest="$(find "${candidate}/ndk" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)"
            if [[ -n "$latest" && -d "${latest}/toolchains/llvm/prebuilt" ]]; then
                printf '%s' "$latest"
                return 0
            fi
        fi
    done
    return 1
}

RESOLVED_NDK="$(resolve_android_ndk || true)"

STEP_HASH="$(compute_step_hash \
    "${HERE}/sources.env" \
    "${HERE}/build.sh" \
    "${HERE}/identity_generalized.c" \
    "version=${APP_VERSION_CODE}" \
    "ndk=${RESOLVED_NDK:-none}")"

if try_restore_step_cache "nativeguest" "$STEP_HASH" "$OUT_DIR"; then
    exit 0
fi

require_cmd git
require_cmd python3

WORK_DIR="$(mktemp -d)"
trap 'rm -rf "$WORK_DIR"' EXIT
mkdir -p "$OUT_DIR"

# 1. Fetch pinned upstream DroidDeck nativeguest sources (commit verified in DROIDDECK-REFERENCES.md).
#    Include tools/linuxfs/preload so relative headers (guest_dns.h, named_semaphores.h) resolve.
log_info "Cloning pinned DroidDeck (${DROIDDECK_COMMIT}) for tools/nativeguest..."
git clone --filter=blob:none --no-checkout "$DROIDDECK_REPO" "${WORK_DIR}/droiddeck"
git -C "${WORK_DIR}/droiddeck" sparse-checkout init --cone
git -C "${WORK_DIR}/droiddeck" sparse-checkout set tools/nativeguest tools/proot tools/linuxfs/preload
git -C "${WORK_DIR}/droiddeck" checkout "$DROIDDECK_COMMIT"

# 2. Apply DroidLinux's generalized identity.c (real user + /etc/group supplementary groups)
#    and Ubuntu 26.04 (GCC 15 + glibc 2.43) compatibility patches:
#      a) gosys/gosys.c: fix GCC 15 -Werror=unterminated-string-initialization on char[8] magic.
#      b) build.sh: pass -U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=0 so fortify inline wrappers
#         (e.g., bits/fcntl-linux-fortify.h openat2) never clash with LD_PRELOAD interposers.
#      c) hook/files.c & hook/privileged.c: match glibc 2.43 <fcntl.h> openat2() prototype
#         (`const struct open_how *`) while remaining compatible with older glibc (< 2.43).
cp -f "${HERE}/identity_generalized.c" "${WORK_DIR}/droiddeck/tools/nativeguest/hook/identity.c"

python3 - "${WORK_DIR}/droiddeck/tools/nativeguest" <<'PY'
import pathlib, sys

ng = pathlib.Path(sys.argv[1])

def patch_exact(rel_path: str, replacements: list[tuple[str, str]]) -> None:
    target = ng / rel_path
    text = target.read_text(encoding="utf-8")
    for old, new in replacements:
        if old not in text:
            raise SystemExit(f"Expected pattern not found in {target}: {old!r}")
        text = text.replace(old, new, 1)
    target.write_text(text, encoding="utf-8")

patch_exact("gosys/gosys.c", [
    ('.magic = "CXGOSYS1"', ".magic = { 'C','X','G','O','S','Y','S','1' }"),
    ('.magic = "CXGOEND1"', ".magic = { 'C','X','G','O','E','N','D','1' }"),
])

patch_exact("build.sh", [
    ('"$cc" -std=gnu11 -shared -fPIC -O2',
     '"$cc" -std=gnu11 -shared -fPIC -O2 -U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=0'),
])

patch_exact("hook/files.c", [
    (
        "struct ddnatv_open_how {\n    uint64_t flags;\n    uint64_t mode;\n    uint64_t resolve;\n};",
        "struct ddnatv_open_how {\n    uint64_t flags;\n    uint64_t mode;\n    uint64_t resolve;\n};\n"
        "#if defined(__GLIBC__) && (__GLIBC__ > 2 || (__GLIBC__ == 2 && __GLIBC_MINOR__ >= 43))\n"
        "#define DDNATV_OPEN_HOW_ARG const struct open_how *\n"
        "#else\n"
        "#define DDNATV_OPEN_HOW_ARG struct ddnatv_open_how *\n"
        "#endif",
    ),
    (
        "static int openat2_or_reopen_memfd(int fd, const char *pathname, const struct ddnatv_open_how *how) {",
        "static int openat2_or_reopen_memfd(int fd, const char *pathname, DDNATV_OPEN_HOW_ARG how) {",
    ),
    (
        "int openat2(int dirfd, const char *pathname, struct ddnatv_open_how *how, size_t usize) {\n"
        "    static int (*orig_openat2)(int, const char *, struct ddnatv_open_how *, size_t) = NULL;\n"
        "    if (!orig_openat2) orig_openat2 = (int (*)(int, const char *, struct ddnatv_open_how *, size_t))dlsym(RTLD_NEXT, \"openat2\");",
        "int openat2(int dirfd, const char *pathname, DDNATV_OPEN_HOW_ARG how, size_t usize) {\n"
        "    static int (*orig_openat2)(int, const char *, DDNATV_OPEN_HOW_ARG, size_t) = NULL;\n"
        "    if (!orig_openat2) orig_openat2 = (int (*)(int, const char *, DDNATV_OPEN_HOW_ARG, size_t))dlsym(RTLD_NEXT, \"openat2\");",
    ),
])

patch_exact("hook/privileged.c", [
    (
        "long ret = (long)openat2((int)arg1, (const char *)arg2, (struct ddnatv_open_how *)arg3, (size_t)arg4);",
        "long ret = (long)openat2((int)arg1, (const char *)arg2, (DDNATV_OPEN_HOW_ARG)arg3, (size_t)arg4);",
    ),
])
PY

# 3. Compile libddnatv-hook.so (arm64 glibc, 16 KiB ELF alignment).
if command -v "$CC_AARCH64" >/dev/null 2>&1; then
    log_info "Compiling libddnatv-hook.so with ${CC_AARCH64}..."
    bash "${WORK_DIR}/droiddeck/tools/nativeguest/build.sh" "${OUT_DIR}/libddnatv-hook.so" "$CC_AARCH64"
else
    ENGINE="$(detect_container_engine)"
    VOL_SUFFIX="$(container_volume_suffix)"
    CHOWN_UID=""
    CHOWN_GID=""
    # Only chown inside rootful containers (e.g., standard Docker). In rootless Podman,
    # container UID 0 already maps directly to the invoking host user.
    if ! container_is_rootless "$ENGINE"; then
        CHOWN_UID="$(id -u)"
        CHOWN_GID="$(id -g)"
    fi
    safe_rm_rf "$OUT_DIR"
    mkdir -p "$OUT_DIR"
    log_info "${CC_AARCH64} not installed locally; compiling libddnatv-hook.so inside linux/arm64 ${ENGINE} container..."
    run_container --rm --platform linux/arm64 \
        -e CHOWN_UID="${CHOWN_UID}" \
        -e CHOWN_GID="${CHOWN_GID}" \
        -v "${WORK_DIR}/droiddeck/tools:/tools${VOL_SUFFIX}" \
        -v "${OUT_DIR}:/out${VOL_SUFFIX}" \
        "${UBUNTU_CONTAINER_IMAGE}" \
        bash -c 'apt-get update && apt-get install -y gcc libc6-dev binutils && bash /tools/nativeguest/build.sh /out/libddnatv-hook.so gcc && chmod -R u+rwX,go+rX /out && if [ -n "${CHOWN_UID:-}" ] && [ -n "${CHOWN_GID:-}" ]; then chown -R "${CHOWN_UID}:${CHOWN_GID}" /out; fi'
fi

verify_elf_16k "${OUT_DIR}/libddnatv-hook.so"

# 4. Optionally build 16 KiB-aligned PRoot fallback when an Android NDK toolchain is found.
HAS_PROOT="false"
if [[ -n "${RESOLVED_NDK}" && -d "${RESOLVED_NDK}/toolchains/llvm/prebuilt" ]]; then
    log_info "Building optional PRoot fallback with 16 KiB ELF page alignment (NDK=${RESOLVED_NDK})..."
    # Ensure 16 KiB max-page-size is enforced on PRoot link lines.
    sed -i 's|-Wl,-z,noexecstack|-Wl,-z,noexecstack -Wl,-z,max-page-size=16384|g' \
        "${WORK_DIR}/droiddeck/tools/proot/build.sh"
    NDK="${RESOLVED_NDK}" bash "${WORK_DIR}/droiddeck/tools/proot/build.sh" "$OUT_DIR"
    verify_elf_16k "${OUT_DIR}/libproot.so"
    verify_elf_16k "${OUT_DIR}/libproot-loader.so"
    HAS_PROOT="true"
else
    log_warn "No Android NDK toolchain found (set ANDROID_NDK_HOME=<sdk>/ndk/<version> or ANDROID_HOME=<sdk>); skipping optional PRoot fallback build."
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
