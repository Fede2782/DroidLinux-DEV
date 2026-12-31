#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-only
# Copyright (C) 2026 Fede2782
#
# Runs inside the Ubuntu 26.04 LTS arm64 chroot to install the clean Milestone 1
# CLI base package set (including ubuntu-pro-client for esm-infra & esm-apps),
# configure locales/tzdata, and install DroidLinux sudo/root wrappers.

set -euo pipefail

export DEBIAN_FRONTEND=noninteractive
export LANG=C.UTF-8
export LC_ALL=C.UTF-8
export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/usr/games:/usr/local/games

OVERLAY_DIR="${1:?overlay directory path inside chroot}"

# 1. Stage APT policy and diversion files before running apt-get, remove ubuntu-base's
#    dpkg excludes (which strip manpages & .mo translations), and undo Ubuntu's `man`
#    unminimize stub diversion so `man` works out of the box without running `unminimize`.
install -D -m 0644 "${OVERLAY_DIR}/etc/apt/apt.conf.d/50droidlinux" /etc/apt/apt.conf.d/50droidlinux
install -D -m 0644 "${OVERLAY_DIR}/etc/apt/preferences.d/droidlinux" /etc/apt/preferences.d/droidlinux
rm -f /etc/dpkg/dpkg.cfg.d/excludes
if dpkg-divert --list /usr/bin/man | grep -q '/usr/bin/man'; then
    rm -f /usr/bin/man
    dpkg-divert --quiet --remove --rename /usr/bin/man
fi

# 2. Refresh package lists, upgrade base packages, and switch Ubuntu 26.04 coreutils
#    from Rust uutils to GNU coreutils so ls/cp/mv/rm/date use full Ubuntu language packs.
apt-get update
apt-get upgrade -y
if apt-cache show coreutils-from-gnu >/dev/null 2>&1; then
    apt-get install -y --allow-remove-essential coreutils-from-gnu coreutils-from-uutils-
fi

# 3. Install the complete Milestone 1 Ubuntu 26.04 LTS CLI base package set:
#    - Debconf dialog/readline frontends (whiptail, dialog, perl, libterm-readline-gnu-perl, apt-utils)
#    - Interactive shell UX (bash-completion, command-not-found, man-db, manpages, less, nano, vim-tiny)
#    - Essential networking, VCS, archives & diagnostics (git, openssh-client, wget, curl, rsync,
#      dnsutils, net-tools, iproute2, iputils-ping, htop, tree, jq, zip, unzip, bzip2, patch, lsof)
#    - Ubuntu Pro & localization (ubuntu-pro-client, language-selector-common, locales, tzdata)
apt-get install -y \
    apt \
    apt-utils \
    bash \
    bash-completion \
    bzip2 \
    ca-certificates \
    command-not-found \
    coreutils \
    curl \
    dbus \
    dialog \
    diffutils \
    dnsutils \
    dpkg \
    file \
    findutils \
    git \
    gnupg \
    gnupg-agent \
    grep \
    gzip \
    htop \
    iproute2 \
    iputils-ping \
    jq \
    language-selector-common \
    less \
    libterm-readline-gnu-perl \
    locales \
    login \
    lsof \
    man-db \
    manpages \
    nano \
    net-tools \
    openssh-client \
    passwd \
    patch \
    perl \
    procps \
    psmisc \
    python3 \
    rsync \
    sed \
    sudo \
    tar \
    tree \
    tzdata \
    ubuntu-keyring \
    ubuntu-pro-client \
    unzip \
    util-linux \
    vim-tiny \
    wget \
    whiptail \
    xz-utils \
    zip \
    zstd

# Restore manpages & .mo translation catalogs for core packages pre-installed in ubuntu-base
# before /etc/dpkg/dpkg.cfg.d/excludes was removed (avoids needing `unminimize`).
reinstall_base=()
for pkg in apt bash diffutils dpkg findutils grep gzip login passwd sed tar util-linux; do
    if dpkg-query -W -f='${Status}\n' "$pkg" 2>/dev/null | grep -q "install ok installed"; then
        reinstall_base+=("$pkg")
    fi
done
if [[ ${#reinstall_base[@]} -gt 0 ]]; then
    apt-get install -y --reinstall "${reinstall_base[@]}"
fi

# Refresh manpage index and command-not-found database when available (best-effort).
mandb -q >/dev/null 2>&1 || true
update-command-not-found >/dev/null 2>&1 || true

# 4. Wrap /usr/sbin/locale-gen so future apt upgrades / language-pack installs ALWAYS
#    compile unpacked /usr/lib/locale/<loc>.utf8/ directories (--no-archive), which glibc
#    LOCPATH in Native Userland requires (and PRoot also supports cleanly).
if [[ -x /usr/sbin/locale-gen ]] && ! dpkg-divert --list /usr/sbin/locale-gen | grep -q '/usr/sbin/locale-gen'; then
    dpkg-divert --local --rename --divert /usr/sbin/locale-gen.real --add /usr/sbin/locale-gen
    cat > /usr/sbin/locale-gen <<'EOF'
#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-only
# Copyright (C) 2026 Fede2782
rm -f /usr/lib/locale/locale-archive
for arg in "$@"; do
    if [ "$arg" = "--no-archive" ]; then
        exec /usr/sbin/locale-gen.real "$@"
    fi
done
exec /usr/sbin/locale-gen.real --no-archive "$@"
EOF
    chmod 0755 /usr/sbin/locale-gen
fi

sed -i 's/^# *en_US.UTF-8 UTF-8/en_US.UTF-8 UTF-8/' /etc/locale.gen
rm -f /usr/lib/locale/locale-archive
localedef --no-archive -i en_US -f UTF-8 en_US.UTF-8
locale-gen --no-archive
update-locale LANG=en_US.UTF-8

# 5. Install DroidLinux policy directory and elevation wrappers.
mkdir -p /etc/droidlinux /run/droidlinux-sudo
chmod 0755 /etc/droidlinux
chmod 0700 /run/droidlinux-sudo

cat > /etc/droidlinux/sudo-policy <<'EOF'
# SPDX-License-Identifier: GPL-3.0-only
# Managed by DroidLinux Settings & Setup Wizard.
require_password=1
EOF
chmod 0644 /etc/droidlinux/sudo-policy

install -D -m 0755 "${OVERLAY_DIR}/usr/local/bin/sudo" /usr/local/bin/sudo
ln -sf /usr/local/bin/sudo /usr/local/bin/sudoedit
install -D -m 0755 "${OVERLAY_DIR}/usr/local/bin/droidlinux-root" /usr/local/bin/droidlinux-root
install -D -m 0755 "${OVERLAY_DIR}/usr/local/bin/droidlinux-authcheck" /usr/local/bin/droidlinux-authcheck

# Ensure standard hardware/desktop groups exist so UserProvisioner can join the user to them.
for grp in sudo adm audio video render input plugdev netdev users cdrom dip; do
    getent group "$grp" >/dev/null 2>&1 || groupadd "$grp"
done

# 6. Clean APT caches to minimize compressed rootfs size.
apt-get autoremove -y
apt-get clean
rm -rf /var/lib/apt/lists/* /tmp/* /var/tmp/*
