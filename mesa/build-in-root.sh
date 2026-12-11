#!/usr/bin/env bash
# Host wrapper: unpacks the arm64 Debian 13 builder root (build/mesa-builder-arm64.tar.zst,
# made by tools/make-builder.sh) and runs mesa/build-deb.sh inside it through qemu-user,
# in an unprivileged user namespace. Output goes to build/out/.
# KESTREL_MESA_FLAVOR=compat builds the compat package instead: the jammy builder root
# (tools/make-builder.sh --compat) in build/mesa-compat-root with build/mesa-compat-work,
# both on /srv/vm/kestrel-build when present (symlinked into build/).
set -euo pipefail
REPO=$(cd "$(dirname "$0")/.." && pwd)
FLAVOR=${KESTREL_MESA_FLAVOR:-current}
if [ "$FLAVOR" = compat ]; then
    ROOT=$REPO/build/mesa-compat-root
    WORKDIR=$REPO/build/mesa-compat-work
    BUILDER=$REPO/build/mesa-compat-builder-arm64.tar.zst
    # large build folders live on /srv/vm when present, symlinked into build/ (keeps /home free)
    if [ -d /srv/vm/kestrel-build ]; then
        mkdir -p "$REPO/build"
        for d in mesa-compat-root mesa-compat-work; do
            if [ -L "$REPO/build/$d" ]; then
                mkdir -p "$(readlink -f "$REPO/build/$d")"
            elif [ ! -e "$REPO/build/$d" ]; then
                mkdir -p "/srv/vm/kestrel-build/$d"
                ln -s "/srv/vm/kestrel-build/$d" "$REPO/build/$d"
            fi
        done
    fi
    FLAVORENV="KESTREL_MESA_FLAVOR=compat "
else
    ROOT=$REPO/build/mesa-root
    WORKDIR=$REPO/build/mesa-work
    BUILDER=$REPO/build/mesa-builder-arm64.tar.zst
    FLAVORENV=
fi
mkdir -p "$REPO/build/out" "$WORKDIR"

if [ ! -x "$ROOT/bin/sh" ]; then
    mkdir -p "$ROOT"
    unshare --map-auto --map-root-user tar --exclude=./dev/* --zstd -xf "$BUILDER" -C "$ROOT"
fi

exec unshare --map-auto --map-root-user --mount --pid --fork bash -c "
  set -e
  for d in proc dev sys; do mkdir -p '$ROOT'/\$d; done
  mount -t proc proc '$ROOT/proc'
  mount --rbind /dev '$ROOT/dev'
  mkdir -p '$ROOT/src' '$ROOT/work' '$ROOT/out'
  mount --bind '$REPO/mesa' '$ROOT/src'
  mount --bind '$WORKDIR' '$ROOT/work'
  mount --bind '$REPO/build/out' '$ROOT/out'
  cp /etc/resolv.conf '$ROOT/etc/resolv.conf'
  /usr/sbin/chroot '$ROOT' /usr/bin/env -i PATH=/usr/sbin:/usr/bin:/sbin:/bin HOME=/root ${FLAVORENV}\
      sh /src/build-deb.sh /work /out
"
