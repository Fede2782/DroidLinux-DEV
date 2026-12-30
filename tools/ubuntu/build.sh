#!/usr/bin/env bash
# DroidLinux - Stage 4: Build Ubuntu 26.04 LTS (arm64) + KDE Plasma 6 Wayland Rootfs
# packed as ubuntu-26.04-kde-arm64.tar.zst (+ .sha256 + .packages.txt).
#
# Runs inside a pinned ubuntu:26.04 (linux/arm64) container.
# Copyright (C) 2026 DroidLinux Contributors
# Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).

set -euo pipefail

APT_REPO_DIR=${1:?usage: build.sh <stage1-apt-repo-dir> <out-dir>}
OUT_DIR=${2:?usage: build.sh <stage1-apt-repo-dir> <out-dir>}
REPO_ROOT=$(CDPATH= cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)
UBUNTU_DIR="$REPO_ROOT/tools/ubuntu"

. "$UBUNTU_DIR/base.env"

mkdir -p "$OUT_DIR"
if ! command -v curl >/dev/null 2>&1 || ! command -v zstd >/dev/null 2>&1; then
  export DEBIAN_FRONTEND=noninteractive
  apt-get update
  apt-get install -y --no-install-recommends curl ca-certificates zstd tar coreutils
fi

WORK_DIR=$(mktemp -d "${TMPDIR:-/tmp}/droidlinux-rootfs.XXXXXX")
ROOTFS="$WORK_DIR/rootfs"

unmount_chroot() {
  for m in dev/pts dev proc sys; do
    if mountpoint -q "$ROOTFS/$m" 2>/dev/null; then
      umount "$ROOTFS/$m" 2>/dev/null || umount -l "$ROOTFS/$m" 2>/dev/null || true
    fi
  done
}

cleanup() {
  unmount_chroot
  rm -rf "$WORK_DIR"
}
trap cleanup EXIT

BASE_TAR="$WORK_DIR/ubuntu-base.tar.gz"
mkdir -p "$ROOTFS"

echo "== Downloading Ubuntu ${UBUNTU_RELEASE} base arm64 tarball =="
curl -fsSL --retry 6 --retry-delay 5 --retry-all-errors -o "$BASE_TAR" "$UBUNTU_BASE_URL"
echo "${UBUNTU_BASE_SHA256}  ${BASE_TAR}" | sha256sum -c -

echo "== Extracting Ubuntu base =="
tar --numeric-owner -xzf "$BASE_TAR" -C "$ROOTFS"

# Prevent service postinsts from attempting to start systemd daemons inside chroot
mkdir -p "$ROOTFS/usr/sbin"
printf '#!/bin/sh\nexit 101\n' > "$ROOTFS/usr/sbin/policy-rc.d"
chmod 0755 "$ROOTFS/usr/sbin/policy-rc.d"

# Install APT configuration, priority 1001 pins, and Mozilla Firefox repository key
install -D -m 0644 "$UBUNTU_DIR/apt/apt.conf.d/50droidlinux" "$ROOTFS/etc/apt/apt.conf.d/50droidlinux"
install -D -m 0644 "$UBUNTU_DIR/apt/preferences.d/droidlinux" "$ROOTFS/etc/apt/preferences.d/droidlinux"
install -D -m 0644 "$UBUNTU_DIR/apt/preferences.d/droidlinux-built" "$ROOTFS/etc/apt/preferences.d/droidlinux-built"
install -D -m 0644 "$UBUNTU_DIR/apt/sources.list.d/droidlinux.list" "$ROOTFS/etc/apt/sources.list.d/droidlinux.list"
install -D -m 0644 "$UBUNTU_DIR/mozilla.asc" "$ROOTFS/etc/apt/keyrings/packages.mozilla.org.asc"

# Stage local custom APT pool into /var/lib/droidlinux/apt
mkdir -p "$ROOTFS/var/lib/droidlinux/apt"
cp -a "$APT_REPO_DIR/." "$ROOTFS/var/lib/droidlinux/apt/"

# Synthetic /proc files and APT state hooks for unrooted Android compatibility
mkdir -p "$ROOTFS/usr/share/droidlinux/proc" "$ROOTFS/usr/share/droidlinux/apt"
cp -f "$UBUNTU_DIR/proc/"* "$ROOTFS/usr/share/droidlinux/proc/"
cp -f "$UBUNTU_DIR/overlay-runtime/usr/share/droidlinux/apt/"* "$ROOTFS/usr/share/droidlinux/apt/"
chmod 0755 "$ROOTFS/usr/share/droidlinux/apt/remember" "$ROOTFS/usr/share/droidlinux/apt/restore"

read_pkg_list() {
  grep -vE '^\s*(#|$)' "$1" | tr '\n' ' '
}

RUNTIME_PKGS=$(read_pkg_list "$UBUNTU_DIR/packages-runtime.txt")
DESKTOP_PKGS=$(read_pkg_list "$UBUNTU_DIR/packages-desktop.txt")

cp /etc/resolv.conf "$ROOTFS/etc/resolv.conf" 2>/dev/null || true

# Bind-mount kernel virtual filesystems for chroot dpkg/postinst execution
for m in dev dev/pts proc sys; do
  mkdir -p "$ROOTFS/$m"
  mount --bind "/$m" "$ROOTFS/$m"
done

echo "== Installing Ubuntu 26.04 + KDE Plasma 6 Wayland packages in chroot =="
chroot "$ROOTFS" /usr/bin/env -i \
  PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
  DEBIAN_FRONTEND=noninteractive \
  DROIDLINUX_APT_RESTORING=1 \
  LANG=C.UTF-8 \
  LC_ALL=C.UTF-8 \
  /bin/bash -euo pipefail -c "
    echo 'man-db man-db/auto-update boolean false' | debconf-set-selections
    apt-get update
    apt-get full-upgrade -y
    # Install ca-certificates before enabling HTTPS Mozilla APT source
    apt-get install -y --no-install-recommends ca-certificates gnupg
    apt-get install -y $RUNTIME_PKGS

    cat > /etc/apt/sources.list.d/mozilla.sources <<'MOZ'
Types: deb
URIs: https://packages.mozilla.org/apt
Suites: mozilla
Components: main
Signed-By: /etc/apt/keyrings/packages.mozilla.org.asc
MOZ
    cat > /etc/apt/preferences.d/mozilla <<'MOZPIN'
Package: firefox*
Pin: origin packages.mozilla.org
Pin-Priority: 1000
MOZPIN

    apt-get update
    apt-get install -y $DESKTOP_PKGS
    apt-get install -y droidlinux-runtime droidlinux-desktop
    if apt-cache show droidlinux-camera >/dev/null 2>&1; then
      apt-get install -y droidlinux-camera
    fi

    # Hold installed +droidlinux custom packages so apt upgrade respects local pins
    held=()
    for deb in /var/lib/droidlinux/apt/*.deb; do
      [ -f \"\$deb\" ] || continue
      name=\$(dpkg-deb -f \"\$deb\" Package)
      if dpkg-query -W -f '\${Status}' \"\$name\" 2>/dev/null | grep -q ' ok installed'; then
        held+=(\"\$name\")
      fi
    done
    if [ \${#held[@]} -gt 0 ]; then
      apt-mark hold \"\${held[@]}\" >/dev/null
    fi

    locale-gen en_US.UTF-8 || true
    apt-mark showmanual | LC_ALL=C sort > /usr/share/droidlinux/apt/system-manual.txt
    : > /usr/share/droidlinux/apt/system-sources.txt
    for f in /etc/apt/sources.list /etc/apt/sources.list.d/* /etc/apt/keyrings/* /etc/apt/trusted.gpg.d/* /usr/share/keyrings/*; do
      [ -f \"\$f\" ] || continue
      printf '%s %s\n' \"\$f\" \"\$(sha256sum \"\$f\" | cut -d' ' -f1)\" >> /usr/share/droidlinux/apt/system-sources.txt
    done
    dpkg-query -W -f='\${Package}\t\${Version}\n' > /usr/share/droidlinux/packages.txt
    apt-get autoremove -y
    apt-get clean
    rm -rf /var/lib/apt/lists/* /var/cache/apt/*.bin /var/log/apt/* /var/log/dpkg.log /etc/ssh/ssh_host_* /tmp/*
    rm -f /etc/machine-id /var/lib/dbus/machine-id
    : > /etc/machine-id
  "

unmount_chroot
printf '# DroidLinux configures DNS at launch.\nnameserver 127.0.0.1\n' > "$ROOTFS/etc/resolv.conf"

cp "$ROOTFS/usr/share/droidlinux/packages.txt" "$OUT_DIR/ubuntu-26.04-kde-arm64.packages.txt"

ARCHIVE="$OUT_DIR/ubuntu-26.04-kde-arm64.tar.zst"
echo "== Packing $ARCHIVE =="
tar --numeric-owner -C "$ROOTFS" -cf - . | zstd -19 -T0 -o "$ARCHIVE"
(cd "$OUT_DIR" && sha256sum "$(basename "$ARCHIVE")" > "$(basename "$ARCHIVE").sha256")
ls -lh "$ARCHIVE" "${ARCHIVE}.sha256"
