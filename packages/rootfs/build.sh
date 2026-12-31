#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-only
# Copyright (C) 2026 Fede2782
#
# Builds the Milestone 1 minimal Ubuntu 26.04 LTS (arm64) CLI base rootfs archive:
#   - packages/dist/rootfs/ubuntu-26.04-base-arm64.tar.zst
#   - packages/dist/rootfs/ubuntu-26.04-base-arm64.tar.zst.sha256
#   - packages/dist/rootfs/ubuntu-26.04-base-arm64.packages.txt
#   - packages/dist/rootfs/manifest.json
#
# Runs natively on arm64 Linux hosts or inside an arm64 Docker container on x86_64
# hosts with qemu-user-static / tonistiigi/binfmt enabled.

set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=packages/common.sh
source "${HERE}/../common.sh"
# shellcheck source=packages/rootfs/base.env
source "${HERE}/base.env"

OUT_DIR="${1:-${DIST_ROOT}/rootfs}"
APP_VERSION_CODE="${APP_VERSION_CODE:-100}"
ARCHIVE_NAME="ubuntu-26.04-base-arm64.tar.zst"

# 1. Check content-addressed step cache before doing any work.
STEP_HASH="$(compute_step_hash \
    "${HERE}/base.env" \
    "${HERE}/build.sh" \
    "${HERE}/setup-base.sh" \
    "${HERE}/overlay/etc/apt/apt.conf.d/50droidlinux" \
    "${HERE}/overlay/etc/apt/preferences.d/droidlinux" \
    "${HERE}/overlay/usr/local/bin/sudo" \
    "${HERE}/overlay/usr/local/bin/droidlinux-root" \
    "${HERE}/overlay/usr/local/bin/droidlinux-authcheck" \
    "version=${APP_VERSION_CODE}")"

if try_restore_step_cache "rootfs" "$STEP_HASH" "$OUT_DIR"; then
    exit 0
fi

# 2. If running on non-arm64 host, re-exec cleanly inside an arm64 Docker container.
if [[ "$(uname -m)" != "aarch64" && "${DROIDLINUX_IN_DOCKER:-0}" != "1" ]]; then
    require_cmd docker
    log_info "Host architecture is $(uname -m); launching linux/arm64 Docker builder for Ubuntu 26.04 rootfs..."
    mkdir -p "$OUT_DIR"
    docker run --rm --privileged --platform linux/arm64 \
        -e DROIDLINUX_IN_DOCKER=1 \
        -e APP_VERSION_CODE="${APP_VERSION_CODE}" \
        -v "${REPO_ROOT}:/src" \
        -w /src \
        ubuntu:26.04 \
        bash -c "apt-get update && apt-get install -y curl gpgv ubuntu-keyring tar zstd python3 && bash /src/packages/rootfs/build.sh /src/packages/dist/rootfs"
    save_step_cache "rootfs" "$STEP_HASH" "$OUT_DIR"
    exit 0
fi

require_cmd curl
require_cmd gpgv
require_cmd tar
require_cmd zstd
require_cmd python3

WORK_DIR="$(mktemp -d)"
ROOT_DIR="${WORK_DIR}/root"
cleanup() {
    for mount_pt in dev/pts dev proc sys; do
        umount "${ROOT_DIR}/${mount_pt}" 2>/dev/null || true
    done
    rm -rf "$WORK_DIR"
}
trap cleanup EXIT

mkdir -p "$ROOT_DIR" "$OUT_DIR"

# 3. Fetch Ubuntu 26.04.1 base tarball and verify both GPG signature and pinned SHA-256.
BASE_TAR="${BUILD_CACHE_ROOT}/downloads/$(basename "$UBUNTU_BASE_URL")"
mkdir -p "$(dirname "$BASE_TAR")"

curl -fsSL --proto '=https' --proto-redir '=https' --retry 5 --retry-delay 3 \
    -o "${WORK_DIR}/SHA256SUMS" "${UBUNTU_BASE_URL%/*}/SHA256SUMS"
curl -fsSL --proto '=https' --proto-redir '=https' --retry 5 --retry-delay 3 \
    -o "${WORK_DIR}/SHA256SUMS.gpg" "${UBUNTU_BASE_URL%/*}/SHA256SUMS.gpg"

gpgv --status-fd 1 --keyring /usr/share/keyrings/ubuntu-archive-keyring.gpg \
    "${WORK_DIR}/SHA256SUMS.gpg" "${WORK_DIR}/SHA256SUMS" 2>/dev/null \
    | grep -Eq "^\[GNUPG:\] VALIDSIG .* ${UBUNTU_CDIMAGE_KEY}$" \
    || { log_err "GPG verification failed for Ubuntu 26.04 SHA256SUMS"; exit 1; }

grep -q "^${UBUNTU_BASE_SHA256} \*${UBUNTU_BASE_URL##*/}$" "${WORK_DIR}/SHA256SUMS" \
    || { log_err "Pinned SHA-256 not found in signed Ubuntu SHA256SUMS"; exit 1; }

fetch_verified "$UBUNTU_BASE_URL" "$BASE_TAR" "$UBUNTU_BASE_SHA256"

# 4. Extract base rootfs and run chroot setup-base.sh.
log_info "Extracting Ubuntu ${UBUNTU_RELEASE} arm64 base image..."
tar -xzf "$BASE_TAR" -C "$ROOT_DIR" --numeric-owner
cp /etc/resolv.conf "${ROOT_DIR}/etc/resolv.conf"
for mount_pt in dev dev/pts proc sys; do
    mount --bind "/${mount_pt}" "${ROOT_DIR}/${mount_pt}"
done

mkdir -p "${ROOT_DIR}/tmp/dl-setup"
cp -a "${HERE}/overlay" "${ROOT_DIR}/tmp/dl-setup/overlay"
cp -f "${HERE}/setup-base.sh" "${ROOT_DIR}/tmp/dl-setup/setup-base.sh"

log_info "Provisioning Milestone 1 CLI base packages + ubuntu-pro-client..."
chroot "$ROOT_DIR" /bin/bash /tmp/dl-setup/setup-base.sh /tmp/dl-setup/overlay

# 5. Unmount virtual filesystems, record installed package list, and seal resolv.conf placeholder.
for mount_pt in dev/pts dev proc sys; do
    umount "${ROOT_DIR}/${mount_pt}"
done
rm -rf "${ROOT_DIR}/tmp/dl-setup"
printf '# Managed dynamically by DroidLinux LinuxNetworkLinkComponent.\nnameserver 127.0.0.1\n' > "${ROOT_DIR}/etc/resolv.conf"

chroot "$ROOT_DIR" dpkg-query -W -f='${Package} ${Version}\n' > "${OUT_DIR}/ubuntu-26.04-base-arm64.packages.txt"

# 6. Compress into deterministic zstd tar archive and emit SHA-256 + manifest.json.
log_info "Compressing ${ARCHIVE_NAME}..."
tar -C "$ROOT_DIR" --numeric-owner -cf - . \
    | zstd -q -19 -T0 -o "${OUT_DIR}/${ARCHIVE_NAME}"

ARCHIVE_SHA="$(file_sha256 "${OUT_DIR}/${ARCHIVE_NAME}")"
ARCHIVE_SIZE="$(stat -c %s "${OUT_DIR}/${ARCHIVE_NAME}")"
printf '%s  %s\n' "$ARCHIVE_SHA" "$ARCHIVE_NAME" > "${OUT_DIR}/${ARCHIVE_NAME}.sha256"

python3 - "${OUT_DIR}/manifest.json" "$ARCHIVE_NAME" "$ARCHIVE_SHA" "$ARCHIVE_SIZE" "$UBUNTU_RELEASE" "$APP_VERSION_CODE" <<'PY'
import datetime, json, sys
out_path, archive, sha, size_s, release, ver_code = sys.argv[1:7]
manifest = {
    "schemaVersion": 1,
    "package": "rootfs",
    "milestone": 1,
    "distro": f"ubuntu-{release}-arm64",
    "profile": "cli-base",
    "appVersionCode": int(ver_code),
    "builtAt": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
    "archive": archive,
    "sha256": sha,
    "sizeBytes": int(size_s),
    "includesUbuntuProClient": True,
}
with open(out_path, "w", encoding="utf-8") as handle:
    json.dump(manifest, handle, indent=2)
    handle.write("\n")
PY

save_step_cache "rootfs" "$STEP_HASH" "$OUT_DIR"
log_info "Built ${OUT_DIR}/${ARCHIVE_NAME} (${ARCHIVE_SIZE} bytes, sha256=${ARCHIVE_SHA})"
