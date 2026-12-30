#!/usr/bin/env bash
# DroidLinux - Container runtime detection & Fedora/SELinux-safe Podman/Docker helpers.
# Works seamlessly with rootless Podman on Fedora (SELinux enforcing) and Docker.
#
# Copyright (C) 2026 DroidLinux Contributors
# Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).

# Fully qualified image name (required by Fedora Podman without unqualified-search-registries)
DROIDLINUX_UBUNTU_IMAGE=${DROIDLINUX_UBUNTU_IMAGE:-docker.io/library/ubuntu:26.04}

detect_container_engine() {
  if [[ -n "${DROIDLINUX_CONTAINER_ENGINE:-}" ]]; then
    if command -v "$DROIDLINUX_CONTAINER_ENGINE" >/dev/null 2>&1; then
      printf '%s\n' "$DROIDLINUX_CONTAINER_ENGINE"
      return 0
    fi
    echo "Requested DROIDLINUX_CONTAINER_ENGINE=$DROIDLINUX_CONTAINER_ENGINE not found in PATH" >&2
    return 1
  fi
  # Prefer Podman on Fedora / rootless Linux hosts, fall back to Docker
  if command -v podman >/dev/null 2>&1; then
    printf 'podman\n'
    return 0
  fi
  if command -v docker >/dev/null 2>&1; then
    printf 'docker\n'
    return 0
  fi
  return 1
}

check_arm64_emulation() {
  local arch
  arch=$(uname -m)
  if [[ "$arch" == "aarch64" || "$arch" == "arm64" ]]; then
    return 0
  fi
  if compgen -G "/proc/sys/fs/binfmt_misc/*aarch64*" >/dev/null 2>&1 || \
     compgen -G "/proc/sys/fs/binfmt_misc/*arm64*" >/dev/null 2>&1; then
    return 0
  fi
  cat >&2 <<'EOF'
ERROR: Host architecture is not arm64 and no QEMU aarch64 binfmt_misc handler is registered.
On Fedora, install QEMU user-static emulation for arm64 containers:
  sudo dnf install -y podman qemu-user-static-aarch64
  sudo systemctl restart systemd-binfmt
EOF
  return 1
}

# Runs an arm64 Ubuntu 26.04 container cleanly under both rootless Fedora Podman and Docker.
# Usage: run_arm64_container <needs_chroot: 0|1> <extra args...> -- <command...>
run_arm64_container() {
  local needs_chroot=$1
  shift
  local engine
  engine=$(detect_container_engine) || {
    echo "ERROR: Neither podman nor docker is installed." >&2
    return 1
  }
  check_arm64_emulation || return 1

  local -a args=(run --rm --platform linux/arm64)

  if [[ "$engine" == "podman" ]]; then
    # Disable SELinux container label confinement so read-only host Git trees and writable
    # temp output dirs never hit SELinux Permission Denied or relabel the user's workspace.
    args+=(--security-opt label=disable)
    if [[ "$needs_chroot" -eq 1 ]]; then
      # Works in rootless Podman on Fedora (user namespace root can chroot + mknod/chown in tmpfs/dir)
      args+=(
        --user 0:0
        --security-opt seccomp=unconfined
        --cap-add=SYS_CHROOT
        --cap-add=MKNOD
        --cap-add=SETUID
        --cap-add=SETGID
        --cap-add=DAC_OVERRIDE
        --cap-add=CHOWN
        --cap-add=FOWNER
      )
    fi
  else
    if [[ "$needs_chroot" -eq 1 ]]; then
      args+=(--privileged)
    fi
  fi

  local -a extra_flags=()
  while [[ $# -gt 0 && "$1" != "--" ]]; do
    extra_flags+=("$1")
    shift
  done
  if [[ "${1:-}" == "--" ]]; then
    shift
  fi

  "$engine" "${args[@]}" "${extra_flags[@]}" "$DROIDLINUX_UBUNTU_IMAGE" "$@"
}
