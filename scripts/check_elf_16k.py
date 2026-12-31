#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
# Copyright (C) 2026 Fede2782

"""
Verifies that every 64-bit ARM ELF binary (`.so`) inside an APK or directory
declares PT_LOAD segment alignment >= 16 KiB (0x4000), as required on
Android 15-17 devices with 16 KiB kernel page sizes.
"""

import os
import struct
import sys
import zipfile

PAGE_16K = 0x4000
ELF_MAGIC = b"\x7fELF"
ELFCLASS64 = 2
EM_AARCH64 = 183
PT_LOAD = 1


def check_elf_bytes(label: str, data: bytes) -> list[str]:
    """Return a list of alignment failure messages for a single ELF image."""
    if len(data) < 64 or data[:4] != ELF_MAGIC:
        return []
    ei_class = data[4]
    ei_data = data[5]
    if ei_class != ELFCLASS64 or ei_data != 1:
        return []

    e_machine = struct.unpack_from("<H", data, 18)[0]
    if e_machine != EM_AARCH64:
        return []

    e_phoff = struct.unpack_from("<Q", data, 32)[0]
    e_phentsize = struct.unpack_from("<H", data, 54)[0]
    e_phnum = struct.unpack_from("<H", data, 56)[0]

    errors: list[str] = []
    for idx in range(e_phnum):
        offset = e_phoff + idx * e_phentsize
        if offset + 56 > len(data):
            errors.append(f"{label}: truncated program header {idx}")
            break
        p_type, _p_flags, _p_off, _p_vaddr, _p_paddr, _p_filesz, _p_memsz, p_align = (
            struct.unpack_from("<IIQQQQQQ", data, offset)
        )
        if p_type == PT_LOAD and p_align < PAGE_16K:
            errors.append(
                f"{label}: PT_LOAD[{idx}] p_align=0x{p_align:x} (< 0x{PAGE_16K:x})"
            )
    return errors


def inspect_target(path: str) -> tuple[int, list[str]]:
    """Inspect either an APK zip archive, a single .so file, or a directory."""
    checked = 0
    errors: list[str] = []

    if os.path.isfile(path) and zipfile.is_zipfile(path):
        with zipfile.ZipFile(path, "r") as zf:
            for name in zf.namelist():
                if not (name.startswith("lib/arm64-v8a/") and name.endswith(".so")):
                    continue
                checked += 1
                errors.extend(check_elf_bytes(f"{path}!{name}", zf.read(name)))
        return checked, errors

    if os.path.isfile(path):
        with open(path, "rb") as handle:
            checked = 1
            errors.extend(check_elf_bytes(path, handle.read()))
        return checked, errors

    for root, _dirs, files in os.walk(path):
        for fname in sorted(files):
            if not fname.endswith(".so"):
                continue
            full_path = os.path.join(root, fname)
            with open(full_path, "rb") as handle:
                checked += 1
                errors.extend(check_elf_bytes(full_path, handle.read()))
    return checked, errors


def main(argv: list[str]) -> int:
    if len(argv) < 2:
        print("usage: check_elf_16k.py <apk-or-dir-or-so> [...]", file=sys.stderr)
        return 2

    total_checked = 0
    all_errors: list[str] = []
    for target in argv[1:]:
        if not os.path.exists(target):
            print(f"error: path not found: {target}", file=sys.stderr)
            return 2
        checked, errors = inspect_target(target)
        total_checked += checked
        all_errors.extend(errors)

    if all_errors:
        for err in all_errors:
            print(f"FAIL: {err}", file=sys.stderr)
        print(
            f"16 KiB ELF check FAILED ({len(all_errors)} violation(s) across {total_checked} binaries).",
            file=sys.stderr,
        )
        return 1

    print(f"16 KiB ELF check PASSED ({total_checked} arm64-v8a binaries verified).")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
