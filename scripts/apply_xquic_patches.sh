#!/usr/bin/env bash
# Applies patches/xquic/*.patch and patches/lwip/*.patch to the submodules in
# third_party (idempotent). Prints "changed" when it patched xquic, so callers
# can drop a stale xquic build (lwIP is built with mqvpn, by make's own
# dependencies). mqvpn-shiro fork addition, not upstream mqvpn.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
changed=0
for lib in lwip xquic; do
    for p in "$ROOT/patches/$lib"/*.patch; do
        [ -e "$p" ] || continue
        if git -C "$ROOT/third_party/$lib" apply --reverse --check "$p" 2>/dev/null; then
            continue # already applied
        fi
        git -C "$ROOT/third_party/$lib" apply "$p"
        echo "$lib patch applied: $(basename "$p")" >&2
        [ $lib = lwip ] || changed=1
    done
done
[ $changed = 1 ] && echo changed || true
