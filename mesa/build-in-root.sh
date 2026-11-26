#!/usr/bin/env bash
# Host wrapper: unpacks the arm64 Debian 13 builder root (build/mesa-builder-arm64.tar.zst,
# made by tools/make-builder.sh) and runs mesa/build-deb.sh inside it through qemu-user,
# in an unprivileged user namespace. Output goes to build/out/.
set -euo pipefail
REPO=$(cd "$(dirname "$0")/.." && pwd)
ROOT=$REPO/build/mesa-root
mkdir -p "$REPO/build/out" "$REPO/build/mesa-work"

if [ ! -x "$ROOT/bin/sh" ]; then
    mkdir -p "$ROOT"
    unshare --map-auto --map-root-user tar --exclude=./dev/* --zstd -xf "$REPO/build/mesa-builder-arm64.tar.zst" -C "$ROOT"
fi

exec unshare --map-auto --map-root-user --mount --pid --fork bash -c "
  set -e
  for d in proc dev sys; do mkdir -p '$ROOT'/\$d; done
  mount -t proc proc '$ROOT/proc'
  mount --rbind /dev '$ROOT/dev'
  mkdir -p '$ROOT/src' '$ROOT/work' '$ROOT/out'
  mount --bind '$REPO/mesa' '$ROOT/src'
  mount --bind '$REPO/build/mesa-work' '$ROOT/work'
  mount --bind '$REPO/build/out' '$ROOT/out'
  cp /etc/resolv.conf '$ROOT/etc/resolv.conf'
  /usr/sbin/chroot '$ROOT' /usr/bin/env -i PATH=/usr/sbin:/usr/bin:/sbin:/bin HOME=/root \
      sh /src/build-deb.sh /work /out
"
