#!/usr/bin/env bash
# Hashes the Linux system as the guest sees it: every path with its type, mode,
# owner, group, size, symlink target, content hash, and hard links (later names of a file point
# at its first name), sorted, then hashed. Run before a backup and after a restore: equal hashes
# mean the restore is exact. The mount points, runtime files, shared storage and package caches
# are left out, as the backup leaves them out. Development and test use only.
#   tools/tree-hash.sh [--list]     (--list prints the listing instead of its hash)
set -euo pipefail
cd "$(dirname "$0")/.."
MODE=${1:-}
SCRIPT='
cd /
find . -xdev \( -path ./proc -o -path ./sys -o -path ./dev -o -path "./run/*" -o -path "./tmp/*" -o -path ./sdcard \
    -o -path ./.l2s -o -name ".kestrel-*" -o -path "./var/cache/apt/archives/*.deb" -o -path "./var/cache/apt/*.bin" \) -prune \
    -o -printf "%y %m %U %G %i %n %s %p\0%l\0" | python3 -c "
import sys, hashlib, os
data = sys.stdin.buffer.read().split(b\"\0\")
items = []
names = {}
for i in range(0, len(data) - 1, 2):
    head, target = data[i].decode(\"utf-8\", \"surrogateescape\"), data[i + 1].decode(\"utf-8\", \"surrogateescape\")
    y, m, u, g, ino, nlink, size, path = head.split(\" \", 7)
    items.append((y, m, u, g, ino, int(nlink), size, path, target))
    if y == \"f\" and int(nlink) > 1:
        names.setdefault(ino, []).append(path)
# a hard-linked file: its smallest name carries the content, the others point at it
canon = {ino: min(p) for ino, p in names.items()}
out = []
for y, m, u, g, ino, nlink, size, path, target in items:
    extra = \"\"
    if y == \"l\":
        extra = \"-> \" + target
    elif y == \"f\":
        if ino in canon and canon[ino] != path:
            extra = \"= \" + canon[ino]
        else:
            h = hashlib.sha256()
            with open(path, \"rb\") as f:
                for chunk in iter(lambda: f.read(1 << 20), b\"\"):
                    h.update(chunk)
            extra = h.hexdigest()
    out.append(\" \".join([path, y, m, u, g, size if y == \"f\" else \"-\", extra]))
out.sort()
sys.stdout.write(\"\n\".join(out) + \"\n\")
"
'
if [ "$MODE" = --list ]; then
    tools/guest-run.sh "$SCRIPT"
else
    tools/guest-run.sh "$SCRIPT" | sha256sum | cut -d" " -f1
fi
