#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-only
# Copyright (C) 2026 Fede2782
#
# Top-level DroidLinux package orchestrator.
# Builds cleanly separated packages/<name>/ builders and optionally stages their
# verified outputs into app/src/main/{assets,jniLibs} for Gradle release packaging.
#
# Usage:
#   packages/build-packages.sh --milestone 1 [--stage-for-gradle]
#   packages/build-packages.sh --only rootfs,nativeguest [--stage-for-gradle]
#   packages/build-packages.sh --all [--stage-for-gradle]

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=packages/common.sh
source "${SCRIPT_DIR}/common.sh"

MILESTONE=""
ONLY_LIST=""
STAGE_FOR_GRADLE=0
APP_VERSION_CODE="${APP_VERSION_CODE:-100}"
CONTAINER_ENGINE="${CONTAINER_ENGINE:-auto}"

usage() {
    cat <<'EOF'
Usage: packages/build-packages.sh [OPTIONS]

Options:
  --milestone <N>                 Build packages belonging to milestone N (currently: 1)
  --only <a,b,...>                Build specific comma-separated package names
  --all                           Build all packages implemented in this repository
  --stage-for-gradle              Copy built outputs into app/src/main/{assets,jniLibs}
  --container-engine <engine>     Container engine for cross-arch builds: auto, podman, docker (default: auto)
  -h, --help                      Show this help text

Environment variables:
  CONTAINER_ENGINE         Container engine override: auto, podman, or docker (default: auto)
  UBUNTU_CONTAINER_IMAGE   Ubuntu 26.04 arm64 image (default: docker.io/library/ubuntu:26.04)
  APP_VERSION_CODE         Android versionCode embedded into package manifests (default: 100)
  DROIDLINUX_BUILD_CACHE   Cache directory (default: ~/.cache/droidlinux-build)
  ANDROID_NDK_HOME         Android NDK root (used when building optional PRoot fallback)
EOF
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --milestone)
            MILESTONE="${2:?--milestone requires a number}"
            shift 2
            ;;
        --only)
            ONLY_LIST="${2:?--only requires a comma-separated list}"
            shift 2
            ;;
        --all)
            MILESTONE="all"
            shift
            ;;
        --stage-for-gradle)
            STAGE_FOR_GRADLE=1
            shift
            ;;
        --container-engine)
            CONTAINER_ENGINE="${2:?--container-engine requires auto, podman, or docker}"
            shift 2
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        *)
            log_err "Unknown option: $1"
            usage >&2
            exit 2
            ;;
    esac
done

# Resolve ordered package list for the requested scope (Milestone 1 scope only).
PACKAGES=()
if [[ -n "$ONLY_LIST" ]]; then
    IFS=',' read -r -a PACKAGES <<< "$ONLY_LIST"
elif [[ "$MILESTONE" == "1" || "$MILESTONE" == "all" || -z "$MILESTONE" ]]; then
    PACKAGES=(rootfs nativeguest)
else
    log_err "Unsupported milestone '${MILESTONE}' in this repository revision (supported: 1, all)"
    exit 2
fi

export APP_VERSION_CODE
export CONTAINER_ENGINE

for pkg in "${PACKAGES[@]}"; do
    builder="${SCRIPT_DIR}/${pkg}/build.sh"
    if [[ ! -x "$builder" ]]; then
        log_err "Package builder not found or not executable: ${builder}"
        exit 1
    fi
    log_info "=== Building package: ${pkg} (APP_VERSION_CODE=${APP_VERSION_CODE}) ==="
    bash "$builder" "${DIST_ROOT}/${pkg}"
done

if [[ "$STAGE_FOR_GRADLE" == "1" ]]; then
    ASSETS_DIR="${REPO_ROOT}/app/src/main/assets"
    JNILIBS_DIR="${REPO_ROOT}/app/src/main/jniLibs/arm64-v8a"
    mkdir -p "${ASSETS_DIR}/rootfs" "${ASSETS_DIR}/nativeguest" "${JNILIBS_DIR}"

    # Stage Milestone 1 rootfs outputs if built.
    if [[ -d "${DIST_ROOT}/rootfs" ]]; then
        log_info "Staging rootfs artifacts into ${ASSETS_DIR}/rootfs/"
        cp -f "${DIST_ROOT}/rootfs/ubuntu-26.04-base-arm64.tar.zst" "${ASSETS_DIR}/rootfs/"
        cp -f "${DIST_ROOT}/rootfs/ubuntu-26.04-base-arm64.tar.zst.sha256" "${ASSETS_DIR}/rootfs/"
        cp -f "${DIST_ROOT}/rootfs/manifest.json" "${ASSETS_DIR}/rootfs/"
    fi

    # Stage Milestone 1 nativeguest hook & optional PRoot fallback if built.
    if [[ -d "${DIST_ROOT}/nativeguest" ]]; then
        log_info "Staging nativeguest artifacts into ${ASSETS_DIR}/nativeguest/"
        cp -f "${DIST_ROOT}/nativeguest/libddnatv-hook.so" "${ASSETS_DIR}/nativeguest/"
        cp -f "${DIST_ROOT}/nativeguest/manifest.json" "${ASSETS_DIR}/nativeguest/"

        if [[ -f "${DIST_ROOT}/nativeguest/libproot.so" && -f "${DIST_ROOT}/nativeguest/libproot-loader.so" ]]; then
            log_info "Staging optional PRoot fallback binaries into ${JNILIBS_DIR}/"
            verify_elf_16k "${DIST_ROOT}/nativeguest/libproot.so"
            verify_elf_16k "${DIST_ROOT}/nativeguest/libproot-loader.so"
            cp -f "${DIST_ROOT}/nativeguest/libproot.so" "${JNILIBS_DIR}/"
            cp -f "${DIST_ROOT}/nativeguest/libproot-loader.so" "${JNILIBS_DIR}/"
        fi
    fi

    log_info "Gradle staging complete."
fi
