#!/usr/bin/env bash
# Host wrapper: runs windows/build.sh inside an arm64 Debian 13 builder root through qemu-user, in an unprivileged
# user namespace (the pattern of mesa/build-in-root.sh). Needs mmdebstrap, qemu-user-static with binfmt, and
# unprivileged user namespaces.
#   windows/build-in-root.sh WORK OUT
# WORK keeps sources and object files, so running the same command again resumes an interrupted build. OUT gets
# the bundle. Inside the root they are always /work and /out, so no host path reaches the build.
#
# The builder root is made on first use from the package list below and kept as a tarball beside it:
#   KESTREL_WINDOWS_BUILDER  the tarball (default build/windows-builder-arm64.tar.zst)
#   KESTREL_WINDOWS_ROOT     the unpacked root (default build/windows-root)
# On an x86_64 host the root also holds the amd64 C and C++ runtimes, so the x86_64 build of the pinned
# llvm-mingw release runs natively there; the PE half of the build (most of it) then does not go through
# qemu-user. The arm64 half (Wine's Unix side, its build tools, make, cmake, meson) runs as arm64 code.
set -euo pipefail
[ $# = 2 ] || { echo "usage: $0 WORK OUT" >&2; exit 2; }
REPO=$(cd "$(dirname "$0")/.." && pwd)
mkdir -p "$1" "$2"
WORK=$(cd "$1" && pwd)
OUT=$(cd "$2" && pwd)
BUILDER=${KESTREL_WINDOWS_BUILDER:-$REPO/build/windows-builder-arm64.tar.zst}
ROOT=${KESTREL_WINDOWS_ROOT:-$REPO/build/windows-root}

HOST_ARCH=$(uname -m)
JOBS=${JOBS:-$(nproc)}
LLVM_MINGW_HOST=aarch64
ARCHS=arm64
PKGS=(
  ca-certificates curl git xz-utils zstd patch make gcc g++ flex bison gettext pkg-config perl python3
  cmake ninja-build meson glslang-tools file
  libfreetype-dev libfontconfig-dev libwayland-dev wayland-protocols libxkbcommon-dev libxkbregistry-dev
  libvulkan-dev libegl-dev libgl-dev libpulse-dev libgnutls28-dev libdbus-1-dev libudev-dev libunwind-dev
  libgstreamer1.0-dev libgstreamer-plugins-base1.0-dev
  libx11-dev libxext-dev libxrandr-dev libxi-dev libxcursor-dev libxfixes-dev libxinerama-dev
  libxcomposite-dev libxrender-dev libxxf86vm-dev
)
if [ "$HOST_ARCH" = x86_64 ]; then
  LLVM_MINGW_HOST=x86_64
  ARCHS=arm64,amd64
  PKGS+=(libc6:amd64 libstdc++6:amd64 libgcc-s1:amd64 zlib1g:amd64 libzstd1:amd64)
fi

if [ ! -f "$BUILDER" ]; then
  mkdir -p "$(dirname "$BUILDER")"
  mmdebstrap --mode=unshare --architectures="$ARCHS" --variant=apt \
    --include="$(IFS=,; echo "${PKGS[*]}")" \
    trixie "${BUILDER%.tar.zst}.part.tar.zst" http://deb.debian.org/debian
  mv "${BUILDER%.tar.zst}.part.tar.zst" "$BUILDER"
fi
if [ ! -x "$ROOT/bin/sh" ]; then
  mkdir -p "$ROOT"
  unshare --map-auto --map-root-user tar --exclude=./dev/* --zstd -xf "$BUILDER" -C "$ROOT"
fi

exec unshare --map-auto --map-root-user --mount --pid --fork bash -c "
  set -e
  for d in proc dev sys src work out; do mkdir -p '$ROOT'/\$d; done
  mount -t proc proc '$ROOT/proc'
  mount --rbind /dev '$ROOT/dev'
  mount --bind '$REPO' '$ROOT/src'
  mount -o remount,bind,ro '$ROOT/src'
  mount --bind '$WORK' '$ROOT/work'
  mount --bind '$OUT' '$ROOT/out'
  cp /etc/resolv.conf '$ROOT/etc/resolv.conf'
  /usr/sbin/chroot '$ROOT' /usr/bin/env -i PATH=/usr/sbin:/usr/bin:/sbin:/bin HOME=/root LANG=C.UTF-8 \
      LLVM_MINGW_HOST=$LLVM_MINGW_HOST JOBS=$JOBS \
      sh /src/windows/build.sh /work /out
"
