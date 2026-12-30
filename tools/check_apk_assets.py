#!/usr/bin/env python3
"""
DroidLinux - APK asset, APT repository manifest, noCompress, and 16 KiB ELF validator.

Verifies:
  1. Required GPL-3.0 / upstream attribution assets exist inside the APK.
  2. Every .so inside lib/arm64-v8a/ has 16 KiB (0x4000) PT_LOAD alignment and
     links only against Bionic/Android libs (no glibc libc.so.6).
  3. Any bundled .zst, .tzst, or .deb entries are stored uncompressed (ZIP_STORED).
  4. APT repository manifest.json, Packages, Release, and .deb SHA-256 hashes match
     (either inside the APK's assets/apt-repo/ or via --apt-repo-dir).

Copyright (C) 2026 DroidLinux Contributors
Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
"""

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile


REQUIRED_ASSETS = [
    "assets/NOTICE",
    "assets/LICENSES/GPL-3.0.txt",
    "assets/LICENSES/MaliBridge-NOTICE.txt",
    "assets/LICENSES/cortex-Apache-2.0.txt",
    "assets/LICENSES/directaudio-LGPL-2.1.txt",
    "assets/wayland/keymap.xkb",
]

NOCOMPRESS_EXTS = (".zst", ".tzst", ".deb")


def find_readelf(explicit: str | None) -> str:
    if explicit and os.path.isfile(explicit):
        return explicit
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or ""
    if sdk:
        ndk_root = os.path.join(sdk, "ndk")
        if os.path.isdir(ndk_root):
            for entry in sorted(os.listdir(ndk_root), reverse=True):
                cand = os.path.join(
                    ndk_root, entry, "toolchains", "llvm", "prebuilt",
                    "linux-x86_64", "bin", "llvm-readelf"
                )
                if os.path.isfile(cand):
                    return cand
    for tool in ("llvm-readelf", "readelf"):
        found = shutil.which(tool)
        if found:
            return found
    raise FileNotFoundError("Could not locate llvm-readelf or readelf")


def check_elf_16k_and_bionic(readelf: str, so_path: str, label: str) -> list[str]:
    errors = []
    ph = subprocess.check_output([readelf, "-lW", so_path], text=True, stderr=subprocess.STDOUT)
    load_count = 0
    for line in ph.splitlines():
        parts = line.split()
        if parts and parts[0] == "LOAD":
            load_count += 1
            align_str = parts[-1]
            align = int(align_str, 0)
            if align < 0x4000:
                errors.append(f"{label}: PT_LOAD alignment {align_str} < 0x4000 (16 KiB)")
    if load_count == 0:
        errors.append(f"{label}: no PT_LOAD segments found")

    dyn = subprocess.check_output([readelf, "-dW", so_path], text=True, stderr=subprocess.STDOUT)
    if re.search(r"\(NEEDED\).*\[libc\.so\.6\]", dyn):
        errors.append(f"{label}: unexpected glibc dependency (libc.so.6) in Android jniLibs")
    return errors


def validate_apt_repo_dir(repo_dir: str) -> list[str]:
    errors = []
    for req in ("manifest.json", "Packages", "Release"):
        p = os.path.join(repo_dir, req)
        if not os.path.isfile(p):
            errors.append(f"APT repo missing {req} in {repo_dir}")
    manifest_path = os.path.join(repo_dir, "manifest.json")
    if not os.path.isfile(manifest_path):
        return errors

    with open(manifest_path, "r", encoding="utf-8") as f:
        manifest = json.load(f)
    if manifest.get("schemaVersion") != 1:
        errors.append(f"Unexpected APT manifest schemaVersion: {manifest.get('schemaVersion')}")
    pkgs = manifest.get("packages", [])
    if not pkgs:
        errors.append("APT manifest lists 0 packages")
    for entry in pkgs:
        fn = entry["filename"]
        deb_path = os.path.join(repo_dir, fn)
        if not os.path.isfile(deb_path):
            errors.append(f"APT manifest references missing file: {fn}")
            continue
        actual_sha = hashlib.sha256(open(deb_path, "rb").read()).hexdigest()
        if actual_sha != entry["sha256"]:
            errors.append(f"SHA-256 mismatch for {fn}: expected {entry['sha256']}, got {actual_sha}")
    return errors


def main() -> int:
    ap = argparse.ArgumentParser(description="Validate DroidLinux APK assets & 16 KiB ELF alignment")
    ap.add_argument("apk", help="Path to built APK")
    ap.add_argument("--readelf", default=None, help="Path to llvm-readelf")
    ap.add_argument("--apt-repo-dir", default=None, help="Optional staged APT repo directory to verify")
    args = ap.parse_args()

    errors: list[str] = []
    readelf = find_readelf(args.readelf)

    with zipfile.ZipFile(args.apk, "r") as zf:
        names = set(zf.namelist())
        for asset in REQUIRED_ASSETS:
            if asset not in names:
                errors.append(f"APK missing required asset: {asset}")

        # Verify noCompress on .zst / .tzst / .deb
        for info in zf.infolist():
            if info.filename.endswith(NOCOMPRESS_EXTS) and info.compress_type != zipfile.ZIP_STORED:
                errors.append(f"{info.filename}: must be ZIP_STORED (noCompress), got compress_type={info.compress_type}")

        # Verify 16 KiB ELF alignment & Bionic-only linkage on every arm64-v8a .so
        so_entries = sorted(n for n in names if n.startswith("lib/arm64-v8a/") and n.endswith(".so"))
        if not so_entries:
            errors.append("APK contains no lib/arm64-v8a/*.so libraries")

        with tempfile.TemporaryDirectory(prefix="dl-apk-check-") as td:
            for entry in so_entries:
                out_so = os.path.join(td, os.path.basename(entry))
                with zf.open(entry) as src, open(out_so, "wb") as dst:
                    shutil.copyfileobj(src, dst)
                errors.extend(check_elf_16k_and_bionic(readelf, out_so, entry))

            # If assets/apt-repo/manifest.json is bundled inside the APK, verify it too
            if "assets/apt-repo/manifest.json" in names:
                apt_tmp = os.path.join(td, "apt-repo")
                os.makedirs(apt_tmp, exist_ok=True)
                for n in names:
                    if n.startswith("assets/apt-repo/") and not n.endswith("/"):
                        rel = n[len("assets/apt-repo/"):]
                        dest = os.path.join(apt_tmp, rel)
                        os.makedirs(os.path.dirname(dest), exist_ok=True)
                        with zf.open(n) as src, open(dest, "wb") as dst:
                            shutil.copyfileobj(src, dst)
                errors.extend(validate_apt_repo_dir(apt_tmp))

    if args.apt_repo_dir:
        errors.extend(validate_apt_repo_dir(args.apt_repo_dir))

    if errors:
        print("APK asset validation FAILED:", file=sys.stderr)
        for err in errors:
            print(f"  - {err}", file=sys.stderr)
        return 1

    print(f"OK: {os.path.basename(args.apk)} passed ({len(so_entries)} arm64-v8a .so libraries verified 16 KiB aligned)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
