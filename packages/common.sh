#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-only
# Copyright (C) 2026 Fede2782
#
# Shared helper library for DroidLinux modular packages/<name>/build.sh scripts:
#   - Deterministic logging & error reporting
#   - Content-addressed step caching under ${DROIDLINUX_BUILD_CACHE:-$HOME/.cache/droidlinux-build}
#   - SHA-256 verification and JSON manifest generation
#   - 16 KiB ELF alignment verification for Android arm64-v8a binaries
#   - glibc symbol version verification for Ubuntu 26.04 arm64 guest libraries

set -euo pipefail

PACKAGES_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${PACKAGES_ROOT}/.." && pwd)"
DIST_ROOT="${PACKAGES_ROOT}/dist"
BUILD_CACHE_ROOT="${DROIDLINUX_BUILD_CACHE:-${HOME}/.cache/droidlinux-build}"

log_info() {
    printf '[droidlinux-pkg] %s\n' "$*"
}

log_warn() {
    printf '[droidlinux-pkg] WARN: %s\n' "$*" >&2
}

log_err() {
    printf '[droidlinux-pkg] ERROR: %s\n' "$*" >&2
}

require_cmd() {
    local cmd="$1"
    if ! command -v "$cmd" >/dev/null 2>&1; then
        log_err "Required host tool not found in PATH: ${cmd}"
        return 1
    fi
}

# Compute SHA-256 hex digest of a file (portable Linux sha256sum / shasum fallback).
file_sha256() {
    local target="$1"
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum "$target" | awk '{print $1}'
    else
        shasum -a 256 "$target" | awk '{print $1}'
    fi
}

verify_sha256() {
    local target="$1"
    local expected="$2"
    local actual
    actual="$(file_sha256 "$target")"
    if [[ "$actual" != "$expected" ]]; then
        log_err "SHA-256 mismatch for ${target}: expected ${expected}, got ${actual}"
        return 1
    fi
}

# Hash a list of input files/strings to compute a content-addressed step cache key.
compute_step_hash() {
    local inputs_file
    inputs_file="$(mktemp)"
    for item in "$@"; do
        if [[ -f "$item" ]]; then
            printf 'FILE %s %s\n' "$item" "$(file_sha256 "$item")" >> "$inputs_file"
        else
            printf 'VAL %s\n' "$item" >> "$inputs_file"
        fi
    done
    local digest
    digest="$(file_sha256 "$inputs_file" | cut -c1-16)"
    rm -f "$inputs_file"
    printf '%s' "$digest"
}

step_cache_dir() {
    local pkg_name="$1"
    local step_hash="$2"
    printf '%s/steps/%s/%s' "$BUILD_CACHE_ROOT" "$pkg_name" "$step_hash"
}

# Remove a directory tree cleanly; on rootless Podman hosts, automatically fall back
# to `podman unshare rm -rf` (no root required) if a prior build left subuid-owned files.
safe_rm_rf() {
    local target="$1"
    [[ -e "$target" || -L "$target" ]] || return 0
    if rm -rf "$target" 2>/dev/null; then
        return 0
    fi
    if command -v podman >/dev/null 2>&1; then
        podman unshare rm -rf "$target"
        return $?
    fi
    rm -rf "$target"
}

# Restore a package output directory from the content-addressed cache if complete.
try_restore_step_cache() {
    local pkg_name="$1"
    local step_hash="$2"
    local out_dir="$3"
    local cache_dir
    cache_dir="$(step_cache_dir "$pkg_name" "$step_hash")"

    if [[ -f "${cache_dir}/.complete" ]]; then
        log_info "${pkg_name}: cache hit (${step_hash}) -> restoring ${out_dir}"
        safe_rm_rf "$out_dir"
        mkdir -p "$out_dir"
        cp -a "${cache_dir}/out/." "$out_dir/"
        chmod -R u+rwX "$out_dir" 2>/dev/null || true
        return 0
    fi
    return 1
}

# Save a completed package output directory into the content-addressed cache.
save_step_cache() {
    local pkg_name="$1"
    local step_hash="$2"
    local out_dir="$3"
    local cache_dir
    cache_dir="$(step_cache_dir "$pkg_name" "$step_hash")"

    safe_rm_rf "$cache_dir"
    mkdir -p "${cache_dir}/out"
    cp -a "${out_dir}/." "${cache_dir}/out/"
    chmod -R u+rwX "${cache_dir}/out" 2>/dev/null || true
    date -u +"%Y-%m-%dT%H:%M:%SZ" > "${cache_dir}/.complete"
    log_info "${pkg_name}: saved step cache (${step_hash})"
}

# Verify every arm64-v8a Android ELF binary in the given path has >= 16 KiB PT_LOAD alignment.
verify_elf_16k() {
    local target="$1"
    python3 "${REPO_ROOT}/scripts/check_elf_16k.py" "$target"
}

# Fully-qualified Ubuntu 26.04 container image (avoids Podman short-name prompts on Fedora/RHEL/Arch).
UBUNTU_CONTAINER_IMAGE="${UBUNTU_CONTAINER_IMAGE:-docker.io/library/ubuntu:26.04}"

# Detect the host container engine to use for cross-arch arm64 package builds.
# Respects CONTAINER_ENGINE (auto|podman|docker). In auto mode, selects a working
# podman or docker CLI automatically so hosts with either engine build out of the box.
detect_container_engine() {
    local requested="${CONTAINER_ENGINE:-auto}"

    case "$requested" in
        podman|docker)
            if ! command -v "$requested" >/dev/null 2>&1; then
                log_err "Requested container engine '${requested}' was not found in PATH."
                return 1
            fi
            printf '%s' "$requested"
            return 0
            ;;
        auto|"")
            if command -v podman >/dev/null 2>&1 && podman info >/dev/null 2>&1; then
                printf 'podman'
                return 0
            fi
            if command -v docker >/dev/null 2>&1 && docker info >/dev/null 2>&1; then
                printf 'docker'
                return 0
            fi
            # Fallback to whichever binary is installed even if daemon/info needs sudo or init.
            if command -v podman >/dev/null 2>&1; then
                printf 'podman'
                return 0
            fi
            if command -v docker >/dev/null 2>&1; then
                printf 'docker'
                return 0
            fi
            log_err "Neither 'podman' nor 'docker' was found in PATH. Install Podman or Docker (or run natively on arm64 Linux)."
            return 1
            ;;
        *)
            log_err "Invalid CONTAINER_ENGINE='${requested}' (expected: auto, podman, or docker)."
            return 1
            ;;
    esac
}

# Return optional bind-mount suffix (e.g., ':z' on SELinux-enforcing hosts for Podman/Docker).
container_volume_suffix() {
    if [[ -n "${CONTAINER_VOL_OPTS:-}" ]]; then
        printf ':%s' "${CONTAINER_VOL_OPTS#:}"
        return 0
    fi
    if [[ -r /sys/fs/selinux/enforce ]] && [[ "$(cat /sys/fs/selinux/enforce 2>/dev/null || echo 0)" == "1" ]]; then
        printf ':z'
        return 0
    fi
    printf ''
}

# Return 0 if the container engine runs rootless (container UID 0 already maps to
# the invoking host user, so chowning to host UID inside the container would map
# files to an inaccessible subuid!), or 1 for rootful daemons like standard Docker.
container_is_rootless() {
    local engine="$1"
    if [[ "$engine" == "podman" ]]; then
        local rootless
        rootless="$(podman info --format '{{.Host.Security.Rootless}}' 2>/dev/null || echo true)"
        [[ "$rootless" == "true" ]]
        return $?
    fi
    if [[ "$engine" == "docker" ]]; then
        docker info --format '{{.SecurityOptions}}' 2>/dev/null | grep -qi 'rootless'
        return $?
    fi
    return 1
}

# Run a container command using the active host engine (Podman or Docker).
run_container() {
    local engine
    engine="$(detect_container_engine)"
    log_info "Container engine: ${engine}"
    "$engine" run "$@"
}

# Download a URL with retries into an output file and verify its SHA-256.
fetch_verified() {
    local url="$1"
    local dest="$2"
    local expected_sha="$3"

    if [[ -f "$dest" ]] && [[ "$(file_sha256 "$dest")" == "$expected_sha" ]]; then
        return 0
    fi

    mkdir -p "$(dirname "$dest")"
    local tmp="${dest}.part"
    curl -fsSL --proto '=https' --proto-redir '=https' \
        --connect-timeout 20 --max-time 600 \
        --retry 5 --retry-delay 3 --retry-all-errors \
        -o "$tmp" "$url"
    verify_sha256 "$tmp" "$expected_sha"
    mv -f "$tmp" "$dest"
}
