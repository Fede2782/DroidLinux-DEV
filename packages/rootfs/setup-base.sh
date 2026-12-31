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
export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin

OVERLAY_DIR="${1:?overlay directory path inside chroot}"

# 1. Stage APT policy and diversion files before running apt-get, and re-enable
#    .mo translation catalogs and manpages (ubuntu-base ships dpkg excludes that strip them).
install -D -m 0644 "${OVERLAY_DIR}/etc/apt/apt.conf.d/50droidlinux" /etc/apt/apt.conf.d/50droidlinux
install -D -m 0644 "${OVERLAY_DIR}/etc/apt/preferences.d/droidlinux" /etc/apt/preferences.d/droidlinux
if [[ -f /etc/dpkg/dpkg.cfg.d/excludes ]]; then
    sed -i \
        -e '/^# Drop all translations$/d' \
        -e '\#^path-exclude=/usr/share/locale/#d' \
        -e '\#^path-exclude=/usr/share/man/#d' \
        /etc/dpkg/dpkg.cfg.d/excludes
fi

# 2. Refresh package lists and upgrade base packages.
apt-get update
apt-get upgrade -y

# 3. Install the complete Milestone 1 Ubuntu 26.04 LTS CLI base package set:
#    - Debconf dialog/readline frontends (whiptail, dialog, perl, libterm-readline-gnu-perl, apt-utils)
#    - Interactive shell UX (bash-completion, command-not-found, man-db, less, nano, vim-tiny)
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

# Refresh command-not-found database when available (best-effort; also refreshes on apt update).
update-command-not-found >/dev/null 2>&1 || true

# 4. Generate unpacked UTF-8 locale directories (--no-archive) so BOTH Native Userland
#    (glibc LOCPATH=$DDNATV_ROOT/usr/lib/locale) and PRoot load locales cleanly with zero warnings.
sed -i 's/^# *en_US.UTF-8 UTF-8/en_US.UTF-8 UTF-8/' /etc/locale.gen
rm -f /usr/lib/locale/locale-archive
locale-gen --no-archive en_US.UTF-8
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
