#!/usr/bin/env bash
# Applies patches/xquic/*.patch to the third_party/xquic submodule (idempotent).
# Prints "changed" when it applied something, so callers can drop a stale
# xquic build. Private fork addition (ShiroCookie), not upstream mqvpn.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
X="$ROOT/third_party/xquic"
changed=0
for p in "$ROOT"/patches/xquic/*.patch; do
    [ -e "$p" ] || continue
    if git -C "$X" apply --reverse --check "$p" 2>/dev/null; then
        continue # already applied
    fi
    git -C "$X" apply "$p"
    echo "xquic patch applied: $(basename "$p")" >&2
    changed=1
done
[ $changed = 1 ] && echo changed || true
