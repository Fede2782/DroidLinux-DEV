#!/usr/bin/env bash
# Verify that every arm64-v8a ELF shared library has 16 KiB (0x4000) PT_LOAD alignment.
# Usage: tools/check_elf_16k.sh <readelf-bin> <so-file-or-dir>...
set -euo pipefail

READELF="${1:-llvm-readelf}"
shift || true

if [ "$#" -eq 0 ]; then
    echo "usage: $0 <llvm-readelf> <file-or-dir>..." >&2
    exit 1
fi

FAIL=0
COUNT=0

check_so() {
    local f="$1"
    COUNT=$((COUNT + 1))
    local failed=0
    while IFS= read -r line; do
        local align
        align="${line##* }"
        if [ "$((align))" -lt 16384 ]; then
            echo "FAIL (align $align < 16 KiB): $f" >&2
            echo "  $line" >&2
            failed=1
            FAIL=1
        fi
    done < <("$READELF" -lW "$f" | awk '$1 == "LOAD" { print $0 }')
    if [ "$failed" -eq 0 ]; then
        echo "OK (16 KiB aligned): $f"
    fi
}

for target in "$@"; do
    if [ -f "$target" ]; then
        check_so "$target"
    elif [ -d "$target" ]; then
        while IFS= read -r -d '' f; do
            check_so "$f"
        done < <(find "$target" -type f -name '*.so' -print0)
    else
        echo "Missing target: $target" >&2
        FAIL=1
    fi
done

if [ "$COUNT" -eq 0 ]; then
    echo "No .so files found to verify" >&2
    exit 1
fi

exit "$FAIL"
