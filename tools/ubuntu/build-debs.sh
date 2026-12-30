#!/usr/bin/env bash
# DroidLinux - Stage 1: Build custom Ubuntu 26.04 LTS arm64 .deb packages
# (+droidlinux<APP_VERSION_CODE>) and generate local APT repository metadata + manifest.json.
#
# Packages built:
#   - Custom Mesa (PanVK-kbase Valhall JM + Zink + Mali Xwayland patches)
#   - Custom KWin (4 nested-Wayland patches)
#   - Custom Xwayland (Mali DRI3 explicit sync/redraw patch)
#   - droidlinux-mali-compat (VkLayer_droidlinux_mali_compat)
#   - droidlinux-camera (droidlinux-camd PipeWire Video/Source + libv4l2_droidlinux.so)
#   - droidlinux-runtime & droidlinux-desktop (Protected: yes, dpkg-divert)
#
# Usage:
#   tools/ubuntu/build-debs.sh [--meta-only] [--upstream-cache <dir>] <out-apt-repo-dir>
#
# Copyright (C) 2026 DroidLinux Contributors
# Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).

set -euo pipefail

META_ONLY=0
UPSTREAM_CACHE_DIR=""
while [[ $# -gt 0 ]]; do
  case "$1" in
    --meta-only) META_ONLY=1; shift ;;
    --upstream-cache) UPSTREAM_CACHE_DIR=${2:?missing dir for --upstream-cache}; shift 2 ;;
    -*) echo "Unknown option: $1" >&2; exit 2 ;;
    *) break ;;
  esac
done

OUT_DIR=${1:?usage: build-debs.sh [--meta-only] [--upstream-cache <dir>] <out-apt-repo-dir>}
REPO_ROOT=$(CDPATH= cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)
export APP_VERSION_CODE=${APP_VERSION_CODE:-1}
export APP_VERSION_NAME=${APP_VERSION_NAME:-0.1.0}
export DEBFULLNAME=${DEBFULLNAME:-"DroidLinux Contributors"}
export DEBEMAIL=${DEBEMAIL:-"noreply@droidlinux.org"}
export LANG=C.UTF-8
MESA_VERSION=${MESA_VERSION:-"unbuilt-meta-only"}
KWIN_VERSION=${KWIN_VERSION:-"unbuilt-meta-only"}

mkdir -p "$OUT_DIR"
WORK_DIR=$(mktemp -d "${TMPDIR:-/tmp}/droidlinux-debs.XXXXXX")
trap 'rm -rf "$WORK_DIR"' EXIT

copy_regular_files() {
  local src_dir=$1 dst_dir=$2
  mkdir -p "$dst_dir"
  local f
  for f in "$src_dir"/*; do
    [[ -f "$f" ]] || continue
    case "$(basename "$f")" in
      *.pyc|*.pyo) continue ;;
    esac
    cp -f "$f" "$dst_dir/"
  done
}

build_meta_deb() {
  local pkg=$1
  local ver=$2
  local desc=$3
  local protected=$4
  local preinst=$5
  local postinst=$6
  local postrm=$7
  local stage="$WORK_DIR/$pkg"

  mkdir -p "$stage/DEBIAN"
  cat > "$stage/DEBIAN/control" <<EOF
Package: $pkg
Version: $ver
Architecture: arm64
Maintainer: DroidLinux Contributors <noreply@droidlinux.org>
Priority: required
Section: metapackages
${protected:+Protected: yes
}Description: $desc
 Built for DroidLinux $APP_VERSION_NAME (versionCode $APP_VERSION_CODE).
EOF

  if [[ -n "$preinst" ]]; then
    printf '%s\n' "$preinst" > "$stage/DEBIAN/preinst"
    chmod 0755 "$stage/DEBIAN/preinst"
  fi
  if [[ -n "$postinst" ]]; then
    printf '%s\n' "$postinst" > "$stage/DEBIAN/postinst"
    chmod 0755 "$stage/DEBIAN/postinst"
  fi
  if [[ -n "$postrm" ]]; then
    printf '%s\n' "$postrm" > "$stage/DEBIAN/postrm"
    chmod 0755 "$stage/DEBIAN/postrm"
  fi

  if [[ "$pkg" == "droidlinux-runtime" ]]; then
    mkdir -p "$stage/usr/local/bin" "$stage/etc/polkit-1/rules.d" \
             "$stage/etc/apt/apt.conf.d" "$stage/etc/apt/preferences.d" \
             "$stage/etc/apt/sources.list.d" "$stage/etc/pulse/client.conf.d" \
             "$stage/usr/share/droidlinux/apt"
    copy_regular_files "$REPO_ROOT/tools/linuxfs/overlay/usr/local/bin" "$stage/usr/local/bin"
    copy_regular_files "$REPO_ROOT/tools/linuxfs/overlay/etc/polkit-1/rules.d" "$stage/etc/polkit-1/rules.d"
    copy_regular_files "$REPO_ROOT/tools/linuxfs/overlay/etc/pulse/client.conf.d" "$stage/etc/pulse/client.conf.d"
    cp -f "$REPO_ROOT/tools/ubuntu/apt/apt.conf.d/50droidlinux" "$stage/etc/apt/apt.conf.d/"
    cp -f "$REPO_ROOT/tools/ubuntu/apt/preferences.d/droidlinux" "$stage/etc/apt/preferences.d/"
    cp -f "$REPO_ROOT/tools/ubuntu/apt/preferences.d/droidlinux-built" "$stage/etc/apt/preferences.d/"
    cp -f "$REPO_ROOT/tools/ubuntu/apt/sources.list.d/droidlinux.list" "$stage/etc/apt/sources.list.d/"
    copy_regular_files "$REPO_ROOT/tools/ubuntu/overlay-runtime/usr/share/droidlinux/apt" "$stage/usr/share/droidlinux/apt"
    chmod 0755 "$stage/usr/share/droidlinux/apt/remember" "$stage/usr/share/droidlinux/apt/restore"
  fi

  if command -v dpkg-deb >/dev/null 2>&1; then
    dpkg-deb --root-owner-group --build "$stage" "$OUT_DIR/${pkg}_${ver}_arm64.deb" >/dev/null
  else
    # Fallback pure-Python ar/tar .deb builder for minimal hosts without dpkg-deb
    "${PYTHON_BIN:-python3}" - "$stage" "$OUT_DIR/${pkg}_${ver}_arm64.deb" <<'PY'
import io, os, sys, tarfile

stage, out_deb = sys.argv[1], sys.argv[2]

def make_tar_gz(root, exclude_debian=False):
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w:gz") as tf:
        for dirpath, dirnames, filenames in os.walk(root):
            dirnames.sort()
            filenames.sort()
            rel_dir = os.path.relpath(dirpath, root)
            if exclude_debian and (rel_dir == "DEBIAN" or rel_dir.startswith("DEBIAN/")):
                continue
            for name in filenames:
                full = os.path.join(dirpath, name)
                arc = "./" + os.path.relpath(full, root).lstrip("./")
                ti = tf.gettarinfo(full, arcname=arc)
                ti.uid = ti.gid = 0
                ti.uname = ti.gname = "root"
                with open(full, "rb") as f:
                    tf.addfile(ti, f)
    return buf.getvalue()

control_tar = make_tar_gz(os.path.join(stage, "DEBIAN"), exclude_debian=False)
data_tar = make_tar_gz(stage, exclude_debian=True)

def ar_member(name, data):
    hdr = f"{name:<16}{0:<12}{0:<6}{0:<6}{100644:<8}{len(data):<10}`\n".encode("ascii")
    pad = b"\n" if len(data) % 2 == 1 else b""
    return hdr + data + pad

with open(out_deb, "wb") as f:
    f.write(b"!<arch>\n")
    f.write(ar_member("debian-binary", b"2.0\n"))
    f.write(ar_member("control.tar.gz", control_tar))
    f.write(ar_member("data.tar.gz", data_tar))
PY
  fi
}

RUNTIME_PREINST='#!/bin/sh
set -e
if [ "$1" = "install" ] || [ "$1" = "upgrade" ]; then
  for bin in /usr/bin/sudo /usr/bin/pkexec; do
    dpkg-divert --package droidlinux-runtime --add --rename --divert "${bin}.distrib" "$bin" || true
  done
fi'

RUNTIME_POSTINST='#!/bin/sh
set -e
if [ "$1" = "configure" ]; then
  for name in sudo pkexec; do
    if [ -x "/usr/local/bin/$name" ]; then
      ln -sf "/usr/local/bin/$name" "/usr/bin/$name"
    fi
  done
fi'

RUNTIME_POSTRM='#!/bin/sh
set -e
if [ "$1" = "remove" ] || [ "$1" = "purge" ]; then
  for bin in /usr/bin/sudo /usr/bin/pkexec; do
    [ -L "$bin" ] && rm -f "$bin"
    dpkg-divert --package droidlinux-runtime --remove --rename --divert "${bin}.distrib" "$bin" || true
  done
fi'

build_meta_deb "droidlinux-runtime" "1.0+droidlinux${APP_VERSION_CODE}" \
  "DroidLinux unrooted runtime hooks, sudo/pkexec wrappers, and APT pinning" \
  "yes" "$RUNTIME_PREINST" "$RUNTIME_POSTINST" "$RUNTIME_POSTRM"

build_meta_deb "droidlinux-desktop" "1.0+droidlinux${APP_VERSION_CODE}" \
  "DroidLinux KDE Plasma 6 Wayland desktop environment metapackage" \
  "yes" "" "" ""

apply_patch_strict() {
  local pkg_label=$1
  local patch_file=$2
  echo "  applying patch: $(basename "$patch_file") -> $pkg_label"
  if patch -p1 --dry-run --batch --forward < "$patch_file" >/dev/null 2>&1; then
    patch -p1 --batch --forward < "$patch_file"
    return 0
  fi
  if patch -p1 --dry-run --batch --reverse < "$patch_file" >/dev/null 2>&1; then
    echo "ERROR: Patch $(basename "$patch_file") appears ALREADY APPLIED in upstream $pkg_label." >&2
    echo "       Remove or guard this patch in tools/ubuntu/build-debs.sh rather than skipping silently." >&2
    return 1
  fi
  echo "ERROR: Patch $(basename "$patch_file") FAILED TO APPLY cleanly to $pkg_label!" >&2
  patch -p1 --dry-run --batch --forward < "$patch_file" >&2 || true
  return 1
}

if [[ "$META_ONLY" -eq 0 ]]; then
  echo "== Full source .deb builds (Mesa PanVK-kbase/Zink, KWin, Xwayland, Camera) =="
  if [[ -f /.dockerenv ]] || [[ -f /run/.containerenv ]] || [[ "${DROIDLINUX_IN_UBUNTU_CONTAINER:-0}" == "1" ]]; then
    export DEBIAN_FRONTEND=noninteractive
    export DEB_BUILD_OPTIONS="nocheck noddebs parallel=$(nproc)"

    # Determine which heavy upstream packages (mesa, kwin, xwayland) need rebuilding vs cache reuse
    NEED_UPSTREAM=()
    for src_pkg in mesa kwin xwayland; do
      if [[ -n "$UPSTREAM_CACHE_DIR" && -f "$UPSTREAM_CACHE_DIR/$src_pkg/.complete" ]] && \
         compgen -G "$UPSTREAM_CACHE_DIR/$src_pkg/*.deb" >/dev/null; then
        cached_count=$(find "$UPSTREAM_CACHE_DIR/$src_pkg" -maxdepth 1 -name '*.deb' | wc -l)
        echo "== Reusing cached $src_pkg .debs ($cached_count package(s)) from $UPSTREAM_CACHE_DIR/$src_pkg =="
        cp -f "$UPSTREAM_CACHE_DIR/$src_pkg/"*.deb "$OUT_DIR/"
      else
        NEED_UPSTREAM+=("$src_pkg")
      fi
    done

    # Enable deb-src only when we actually need to build an upstream source package
    if [[ ${#NEED_UPSTREAM[@]} -gt 0 && -f /etc/apt/sources.list.d/ubuntu.sources ]]; then
      sed -i 's/^Types: deb$/Types: deb deb-src/' /etc/apt/sources.list.d/ubuntu.sources
    fi
    apt-get update
    BASE_BUILD_PKGS=(build-essential ca-certificates dpkg-dev pkg-config python3 libpipewire-0.3-dev libspa-0.2-dev)
    if [[ ${#NEED_UPSTREAM[@]} -gt 0 ]]; then
      BASE_BUILD_PKGS+=(devscripts debhelper equivs fakeroot patch quilt)
    fi
    apt-get install -y --no-install-recommends "${BASE_BUILD_PKGS[@]}"

    # Copy read-only /src tools into writable container scratch before running make
    SRC_WORK="$WORK_DIR/src-tools"
    mkdir -p "$SRC_WORK/app/src/main/cpp" "$SRC_WORK/tools"
    cp -a "$REPO_ROOT/app/src/main/cpp/camera" "$SRC_WORK/app/src/main/cpp/"
    cp -a "$REPO_ROOT/tools/camera" "$SRC_WORK/tools/"

    make -C "$SRC_WORK/tools/camera/droidlinux-camd"
    make -C "$SRC_WORK/tools/camera/v4l2-shim"
    CAM_STAGE="$WORK_DIR/droidlinux-camera"
    mkdir -p "$CAM_STAGE/DEBIAN" "$CAM_STAGE/usr/local/bin" "$CAM_STAGE/usr/local/lib"
    cp "$SRC_WORK/tools/camera/droidlinux-camd/droidlinux-camd" "$CAM_STAGE/usr/local/bin/"
    cp "$SRC_WORK/tools/camera/v4l2-shim/libv4l2_droidlinux.so" "$CAM_STAGE/usr/local/lib/"
    cat > "$CAM_STAGE/DEBIAN/control" <<EOF
Package: droidlinux-camera
Version: 1.0+droidlinux${APP_VERSION_CODE}
Architecture: arm64
Maintainer: DroidLinux Contributors <noreply@droidlinux.org>
Section: video
Description: DroidLinux PipeWire virtual camera daemon and V4L2 preload shim
EOF
    dpkg-deb --root-owner-group --build "$CAM_STAGE" "$OUT_DIR/droidlinux-camera_1.0+droidlinux${APP_VERSION_CODE}_arm64.deb"

    # Build any uncached Mesa, KWin, and Xwayland source packages with strict patch verification
    for src_pkg in "${NEED_UPSTREAM[@]}"; do
      if ! apt-cache showsrc "$src_pkg" >/dev/null 2>&1; then
        echo "ERROR: deb-src entry for '$src_pkg' is missing; cannot build patched $src_pkg." >&2
        exit 1
      fi
      echo "== Building patched $src_pkg (+droidlinux${APP_VERSION_CODE}) =="
      PKG_WORK="$WORK_DIR/src-$src_pkg"
      mkdir -p "$PKG_WORK"
      (
        cd "$PKG_WORK"
        apt-get source "$src_pkg"
        SRC_DIR=$(find . -maxdepth 1 -mindepth 1 -type d | head -n 1)
        [[ -n "$SRC_DIR" ]] || { echo "ERROR: Failed to locate unpacked source dir for $src_pkg" >&2; exit 1; }
        cd "$SRC_DIR"
        case "$src_pkg" in
          mesa)
            # Apply DroidLinux Ubuntu Mesa Zink/PanVK-kbase patches strictly (no silent || true)
            for p in "$REPO_ROOT/tools/ubuntu/patches/mesa/"*.patch; do
              [[ -f "$p" ]] || continue
              apply_patch_strict "$src_pkg ($SRC_DIR)" "$p"
            done
            ;;
          kwin)
            for p in "$REPO_ROOT/tools/ubuntu/patches/kwin/"*.patch; do
              [[ -f "$p" ]] || continue
              apply_patch_strict "$src_pkg ($SRC_DIR)" "$p"
            done
            ;;
          xwayland)
            for p in "$REPO_ROOT/tools/mali-xwayland/"xwayland-*.patch; do
              [[ -f "$p" ]] || continue
              apply_patch_strict "$src_pkg ($SRC_DIR)" "$p"
            done
            ;;
        esac
        dch --local "+droidlinux${APP_VERSION_CODE}" --distribution resolute --force-distribution \
          "DroidLinux ${APP_VERSION_NAME} build ${APP_VERSION_CODE}"
        apt-get build-dep -y ./
        dpkg-buildpackage -b -uc -us -j"$(nproc)"
        if [[ -n "$UPSTREAM_CACHE_DIR" ]]; then
          rm -rf "$UPSTREAM_CACHE_DIR/$src_pkg"
          mkdir -p "$UPSTREAM_CACHE_DIR/$src_pkg"
        fi
        built_count=0
        for deb in ../*.deb; do
          [[ -f "$deb" ]] || continue
          case "$(basename "$deb")" in
            *-dbgsym_*) continue ;;
          esac
          cp -f "$deb" "$OUT_DIR/"
          if [[ -n "$UPSTREAM_CACHE_DIR" ]]; then
            cp -f "$deb" "$UPSTREAM_CACHE_DIR/$src_pkg/"
          fi
          built_count=$((built_count + 1))
        done
        if [[ "$built_count" -eq 0 ]]; then
          echo "ERROR: No .deb packages produced for $src_pkg" >&2
          exit 1
        fi
        if [[ -n "$UPSTREAM_CACHE_DIR" ]]; then
          touch "$UPSTREAM_CACHE_DIR/$src_pkg/.complete"
        fi
      )
    done
  else
    echo "ERROR: Full .deb build requires an ubuntu:26.04 arm64 container; run via tools/build_all.sh or pass --meta-only." >&2
    exit 1
  fi
fi

# Generate APT Packages, Release, and manifest.json deterministically
"${PYTHON_BIN:-python3}" - "$OUT_DIR" "$APP_VERSION_CODE" "$APP_VERSION_NAME" "$MESA_VERSION" "$KWIN_VERSION" <<'PY'
import datetime, glob, hashlib, io, json, os, shutil, subprocess, sys, tarfile

out_dir, ver_code, ver_name, mesa_ver, kwin_ver = sys.argv[1:6]
debs = sorted(glob.glob(os.path.join(out_dir, "*.deb")))
packages_stanzas = []
manifest_entries = []

def extract_control(deb_path):
    if shutil.which("dpkg-deb"):
        return subprocess.check_output(["dpkg-deb", "--field", deb_path], text=True).strip()
    with open(deb_path, "rb") as f:
        magic = f.read(8)
        if magic != b"!<arch>\n":
            raise ValueError(f"Not an ar archive: {deb_path}")
        while True:
            hdr = f.read(60)
            if len(hdr) < 60:
                break
            name = hdr[:16].decode("ascii", "replace").strip().rstrip("/")
            size = int(hdr[48:58].decode("ascii").strip())
            data = f.read(size)
            if size % 2 == 1:
                f.read(1)
            if name.startswith("control.tar"):
                if name.endswith(".zst"):
                    data = subprocess.check_output(["zstd", "-dc"], input=data)
                    mode = "r:"
                elif name.endswith(".gz"):
                    mode = "r:gz"
                elif name.endswith(".xz"):
                    mode = "r:xz"
                else:
                    mode = "r:*"
                with tarfile.open(fileobj=io.BytesIO(data), mode=mode) as tf:
                    for m in tf.getmembers():
                        if m.name in ("./control", "control"):
                            return tf.extractfile(m).read().decode("utf-8").strip()
    raise ValueError(f"No control file inside {deb_path}")

for deb in debs:
    rel = os.path.basename(deb)
    raw = open(deb, "rb").read()
    sha256 = hashlib.sha256(raw).hexdigest()
    md5 = hashlib.md5(raw).hexdigest()
    ctrl = extract_control(deb)
    pkg_name = pkg_ver = ""
    for line in ctrl.splitlines():
        if line.startswith("Package: "): pkg_name = line.split(": ", 1)[1].strip()
        if line.startswith("Version: "): pkg_ver = line.split(": ", 1)[1].strip()
    stanza = f"{ctrl}\nFilename: ./{rel}\nSize: {len(raw)}\nMD5sum: {md5}\nSHA256: {sha256}\n"
    packages_stanzas.append(stanza)
    manifest_entries.append({
        "package": pkg_name,
        "version": pkg_ver,
        "filename": rel,
        "size": len(raw),
        "sha256": sha256,
    })

packages_txt = "\n".join(packages_stanzas) + ("\n" if packages_stanzas else "")
with open(os.path.join(out_dir, "Packages"), "w", encoding="utf-8") as f:
    f.write(packages_txt)

pkg_bytes = packages_txt.encode("utf-8")
now = datetime.datetime.now(datetime.timezone.utc).strftime("%a, %d %b %Y %H:%M:%S UTC")
release_txt = (
    f"Origin: DroidLinux\n"
    f"Label: DroidLinux Local APT Repository\n"
    f"Suite: resolute\n"
    f"Codename: resolute\n"
    f"Date: {now}\n"
    f"Architectures: arm64\n"
    f"Components: main\n"
    f"Description: DroidLinux bundled custom Mesa, KWin, Xwayland, camera, and runtime packages\n"
    f"SHA256:\n"
    f" {hashlib.sha256(pkg_bytes).hexdigest()} {len(pkg_bytes):16d} Packages\n"
)
with open(os.path.join(out_dir, "Release"), "w", encoding="utf-8") as f:
    f.write(release_txt)

# Read actual built Mesa/KWin versions from generated .deb metadata instead of hardcoding
detected_mesa = next(
    (e["version"] for e in manifest_entries if e["package"] in ("mesa-vulkan-drivers", "libgl1-mesa-dri", "mesa-libgallium")),
    mesa_ver,
)
detected_kwin = next(
    (e["version"] for e in manifest_entries if e["package"] in ("kwin-wayland", "kwin-common")),
    kwin_ver,
)

manifest = {
    "schemaVersion": 1,
    "appVersionCode": int(ver_code),
    "appVersionName": ver_name,
    "mesaVersion": detected_mesa,
    "kwinVersion": detected_kwin,
    "generatedAtUtc": datetime.datetime.now(datetime.timezone.utc).isoformat(),
    "packages": manifest_entries,
}
with open(os.path.join(out_dir, "manifest.json"), "w", encoding="utf-8") as f:
    json.dump(manifest, f, indent=2)
    f.write("\n")

print(f"Generated local APT repo in {out_dir}: {len(manifest_entries)} .deb package(s)")
PY
