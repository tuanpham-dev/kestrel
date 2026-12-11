#!/usr/bin/env bash
# Creates build/mesa-builder-arm64.tar.zst: an arm64 Debian 13 root with Mesa's build
# dependencies, used by mesa/build-in-root.sh. Needs mmdebstrap, qemu-user-static with
# binfmt, and unprivileged user namespaces.
#
# --compat creates build/mesa-compat-builder-arm64.tar.zst instead: an arm64 Ubuntu 22.04
# (jammy, glibc 2.35) root for the compat Mesa build (KESTREL_MESA_FLAVOR=compat). Differences
# from the Debian root: jammy-updates for gcc-12, pip meson and built-from-tarball
# wayland-protocols/glslang at build time (mesa/build-deb.sh), and clang-14 (gcc 11 and 12
# cannot compile all of Mesa 26.2.7). The archive keyring comes from Ubuntu's keyring package
# (this computer has no ubuntu-keyring), sha256-pinned below.
set -euo pipefail
REPO=$(cd "$(dirname "$0")/.." && pwd)
if [ $# -gt 1 ]; then echo "usage: $0 [--compat]" >&2; exit 2; fi
case "${1:-}" in
    ""|--compat) ;;
    *) echo "usage: $0 [--compat]" >&2; exit 2 ;;
esac
mkdir -p "$REPO/build"
if [ "${1:-}" = "--compat" ]; then
    KEYRING_DEB_SHA256=fec10bd81d9ce809a5c11c6227a367611dd0e2589afebb41d46aefb350be8f40
    KEYRING_DEB=ubuntu-keyring_2026.08.18_all.deb
    # under /tmp, not build/: a keyring file on this computer's /home does not survive
    # mmdebstrap's copy into the chroot (signature verification then misses the key)
    KEYROOT=$(mktemp -d "${TMPDIR:-/tmp}/kestrel-keyring.XXXXXXXX")
    chmod 755 "$KEYROOT"  # mmdebstrap cannot use a keyring under a 700 directory (falls back to a host path)
    trap 'rm -rf "$KEYROOT"' EXIT
    curl -fsSL --retry 3 -o "$KEYROOT/$KEYRING_DEB" \
        "https://ports.ubuntu.com/ubuntu-ports/pool/main/u/ubuntu-keyring/$KEYRING_DEB"
    echo "$KEYRING_DEB_SHA256  $KEYROOT/$KEYRING_DEB" | sha256sum -c -
    dpkg-deb -x "$KEYROOT/$KEYRING_DEB" "$KEYROOT/x"
    KEYRING=$KEYROOT/x/usr/share/keyrings/ubuntu-archive-keyring.gpg
    PKGS=(
      ca-certificates curl xz-utils patch gcc g++ gcc-12 g++-12 clang-14 ninja-build pkg-config bison flex
      cmake python3-pip python3-setuptools python3-wheel python3-mako python3-yaml python3-packaging
      libdrm-dev libexpat1-dev zlib1g-dev libzstd-dev libelf-dev libglvnd-dev
      libx11-dev libx11-xcb-dev libxext-dev libxfixes-dev libxrandr-dev libxxf86vm-dev libxshmfence-dev
      libxcb1-dev libxcb-dri3-dev libxcb-present-dev libxcb-randr0-dev libxcb-shm0-dev libxcb-sync-dev
      libxcb-xfixes0-dev libxcb-glx0-dev libwayland-dev libwayland-egl-backend-dev
      libva-dev dpkg-dev vulkan-tools mesa-utils
    )
    mmdebstrap --mode=unshare --arch=arm64 --variant=apt --components=main,universe \
      --setup-hook='echo "deb http://ports.ubuntu.com/ubuntu-ports jammy-updates main universe" > "$1/etc/apt/sources.list.d/jammy-updates.list"' \
      --keyring="$KEYRING" \
      --include="$(IFS=,; echo "${PKGS[*]}")" \
      jammy "$REPO/build/mesa-compat-builder-arm64.tar.zst" http://ports.ubuntu.com/ubuntu-ports
    exit 0
fi
PKGS=(
  ca-certificates curl xz-utils patch gcc g++ meson ninja-build pkg-config bison flex
  glslang-tools python3-mako python3-yaml python3-packaging
  libdrm-dev libexpat1-dev zlib1g-dev libzstd-dev libelf-dev libglvnd-dev
  libx11-dev libx11-xcb-dev libxext-dev libxfixes-dev libxrandr-dev libxxf86vm-dev libxshmfence-dev
  libxcb1-dev libxcb-dri3-dev libxcb-present-dev libxcb-randr0-dev libxcb-shm0-dev libxcb-sync-dev
  libxcb-xfixes0-dev libxcb-glx0-dev libwayland-dev libwayland-egl-backend-dev wayland-protocols
  libva-dev dpkg-dev vulkan-tools mesa-utils
)
mmdebstrap --mode=unshare --arch=arm64 --variant=apt --include="$(IFS=,; echo "${PKGS[*]}")" \
  trixie "$REPO/build/mesa-builder-arm64.tar.zst" http://deb.debian.org/debian
