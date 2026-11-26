#!/usr/bin/env bash
# Builds a Fedora image for Kestrel into rootfs/out/<name>/, in the same signed format as
# rootfs/build.sh: the app installs it like the Debian one, with no change to the app or runtime.
#   rootfs/build-fedora.sh [--release 45] [--name NAME] [--fresh]
#
# From Fedora's aarch64 container base image (its CHECKSUM file signed with Fedora's keys,
# fetched over HTTPS from fedoraproject.org), customised in an aarch64 chroot (qemu through
# binfmt_misc with the F flag) in an unprivileged user namespace:
#   - dnf installs what Kestrel's parts load: no desktop and no display manager; every desktop,
#     XFCE included, and the app set are installed by Finish install (kestrel-desktopd)
#   - the desktop user kestrel (uid/gid 70000), root locked
#   - Kestrel's session files from the kestrel-session package (the Debian-only parts left out,
#     libraries in /usr/lib64, /usr/sbin merged into /usr/bin as Fedora does)
#   - Kestrel's Mesa (Turnip on KGSL, Zink) from the kestrel-mesa package, under /opt as on Debian
#     (built on Debian 13; Fedora's libraries are the same sonames and newer)
set -euo pipefail
# the base steps' version: a change to them (not only to the package list) rebuilds the cached base
export BASE_RECIPE=2
umask 022
cd "$(dirname "$0")/.."
export PATH="$PATH:/usr/sbin:/sbin"
REL=45; NAME=; FRESH=0
while [ $# -gt 0 ]; do case "$1" in --release) REL=$2; shift;; --name) NAME=$2; shift;; --fresh) FRESH=1;; esac; shift; done
NAME=${NAME:-fedora$REL-base-$(date +%Y%m%d)}
OUT=rootfs/out/$NAME; WORK=build/rootfs-$NAME; DL=build/fedora
PACKAGES="xorg-x11-server-Xwayland
  pipewire pipewire-pulseaudio wireplumber dbus-daemon dejavu-sans-fonts google-noto-sans-fonts python3 python3-gobject gtk4 gtk4-layer-shell
  libxkbcommon-x11 xcb-imdkit libva sudo xdg-utils libnotify xdg-desktop-portal vulkan-loader vulkan-tools mesa-demos
  libglvnd-egl libglvnd-glx libglvnd-gles elfutils-libelf libxshmfence libdrm passwd shadow-utils procps-ng iproute iputils which less nano
  glibc-langpack-en"
DEB=$(ls build/out/kestrel-session_*_arm64.deb 2>/dev/null | sort -V | tail -1 || true)
MESA_DEB=$(find repo/out -name 'kestrel-mesa_*_arm64.deb' 2>/dev/null | sort -V | tail -1 || true)
[ -n "$DEB" ] || { echo "build kestrel-session first (guest/kestrel-session/build-deb.sh)" >&2; exit 1; }
grep -q '^flags:.*F' /proc/sys/fs/binfmt_misc/qemu-aarch64 2>/dev/null || { echo "needs qemu-user-static with binfmt (F flag) for aarch64" >&2; exit 1; }

# the container image, trusted through its CHECKSUM file's signature (Fedora's keys over HTTPS)
mkdir -p "$DL"
BASE=https://dl.fedoraproject.org/pub/fedora/linux/releases/$REL/Container/aarch64/images
LIST=$(curl -sSfL "$BASE/")
IMG=$(grep -oE "Fedora-Container-Base-Generic-$REL-[0-9.]+\.aarch64\.oci\.tar\.xz" <<<"$LIST" | grep -v Minimal | sort -u | tail -1)
SUMS=$(grep -oE "Fedora-Container-$REL-[0-9.]+-aarch64-CHECKSUM" <<<"$LIST" | sort -u | tail -1)
[ -n "$IMG" ] && [ -n "$SUMS" ] || { echo "no Fedora $REL container image found" >&2; exit 1; }
G=$(mktemp -d); trap 'gpgconf --homedir "$G" --kill all 2>/dev/null; rm -rf "$G"' EXIT
curl -sSfL -o "$G/fedora.gpg" https://fedoraproject.org/fedora.gpg
gpg --homedir "$G" -q --import "$G/fedora.gpg" 2>/dev/null
curl -sSfL -o "$DL/$SUMS" "$BASE/$SUMS"
# the checksum comes from the signed text only (gpg's output), never from lines around it
gpg --homedir "$G" -q --status-fd 3 --output "$DL/$SUMS.signed" --yes --decrypt "$DL/$SUMS" 3>"$DL/$SUMS.status" 2>/dev/null || true
grep -q "^\[GNUPG:\] GOODSIG" "$DL/$SUMS.status" || { echo "$SUMS: no good signature by a Fedora key" >&2; exit 1; }
WANT=$(grep -E "^SHA256 \($IMG\)" "$DL/$SUMS.signed" | awk '{print $NF}')
[ -n "$WANT" ] || { echo "$IMG: not in the signed $SUMS" >&2; exit 1; }
if ! { [ -f "$DL/$IMG" ] && [ "$(sha256sum "$DL/$IMG" | cut -d' ' -f1)" = "$WANT" ]; }; then
  curl -sSfL -o "$DL/$IMG.new" "$BASE/$IMG"
  [ "$(sha256sum "$DL/$IMG.new" | cut -d' ' -f1)" = "$WANT" ] || { rm -f "$DL/$IMG.new"; echo "$IMG: checksum mismatch" >&2; exit 1; }
  mv "$DL/$IMG.new" "$DL/$IMG"
fi

rm -rf "$OUT"
if [ "$FRESH" = 1 ] || [ ! -f "$WORK/.base-done" ] || [ "$(cat "$WORK/.base-done" 2>/dev/null)" != "$BASE_RECIPE $PACKAGES" ]; then
  [ -d "$WORK" ] && unshare --map-auto --map-root-user rm -rf "$WORK"
fi
mkdir -p "$OUT" "$WORK/root" "$WORK/oci"
# the image's layers, in order (OCI layout: index -> manifest -> layer blobs)
if [ ! -f "$WORK/.base-done" ]; then
  rm -rf "$WORK/oci"; mkdir -p "$WORK/oci"
  tar -xJf "$DL/$IMG" -C "$WORK/oci"
  python3 -I - "$WORK/oci" > "$WORK/layers" <<'EOF'
import json, os, sys
d = sys.argv[1]
blob = lambda h: os.path.join(d, "blobs", *h.split(":"))
idx = json.load(open(os.path.join(d, "index.json")))
m = json.load(open(blob(idx["manifests"][0]["digest"])))
if "manifests" in m:  # an index of platforms
    m = json.load(open(blob(m["manifests"][0]["digest"])))
for l in m["layers"]:
    print(blob(l["digest"]))
EOF
fi
rm -rf "$WORK/deb" "$WORK/mesa"; mkdir -p "$WORK/deb" "$WORK/mesa"
dpkg-deb -x "$DEB" "$WORK/deb"
[ -n "$MESA_DEB" ] && dpkg-deb -x "$MESA_DEB" "$WORK/mesa"
D=$WORK/deb
# what only fits Debian (as rootfs/build-arch.sh), and the desktop installer (apt)
rm -rf "$D/etc/apt" "$D/etc/gdb" "$D/usr/bin/systemctl" "$D/usr/bin/journalctl" "$D/usr/bin/strace" \
  "$D/usr/libexec/kestrel/systemctl.py" "$D/usr/libexec/kestrel/kestrel-units" "$D/etc/kestrel/services/15-kestrel-units" \
  "$D/usr/libexec/kestrel/kestrel-desktopd" "$D/etc/kestrel/services/54-kestrel-desktopd"
mkdir -p "$D/usr/bin"; mv "$D/usr/sbin/"* "$D/usr/bin/"; rmdir "$D/usr/sbin"
mkdir -p "$D/usr/lib64/dri" "$D/usr/lib64/kestrel"
mv "$D/usr/lib/aarch64-linux-gnu/dri/kestrel_drv_video.so" "$D/usr/lib64/dri/"
mv "$D/usr/lib/aarch64-linux-gnu/kestrel/"* "$D/usr/lib64/kestrel/"
rm -rf "$D/usr/lib/aarch64-linux-gnu"
sed -i "s#/usr/lib/aarch64-linux-gnu/kestrel/#/usr/lib64/kestrel/#" "$D/etc/kestrel/environment.root"

unshare --map-auto --map-root-user --mount --pid --fork bash -euo pipefail -c '
R=$1; DEBDIR=$2; MESADIR=$3; PACKAGES=$4; LAYERS=$5
BASE_DONE=$(dirname "$R")/.base-done
if [ ! -f "$BASE_DONE" ]; then
  while read -r l; do tar --numeric-owner -xpf "$l" -C "$R"; done < "$LAYERS"
fi
mkdir -p "$R/proc" "$R/dev" "$R/tmp" "$R/run" && mkdir -p "$R/opt/kestrel/tools"   # the mount point of the guest tools the app binds read-only
mount -t proc proc "$R/proc"; mount --rbind /dev "$R/dev"; mount -t tmpfs tmpfs "$R/tmp"; mount -t tmpfs tmpfs "$R/run"
rm -f "$R/etc/resolv.conf"; cp /etc/resolv.conf "$R/etc/resolv.conf"
ch() { chroot "$R" /usr/bin/env -i PATH=/usr/bin:/usr/sbin HOME=/root LANG=C.UTF-8 "$@"; }
if [ ! -f "$BASE_DONE" ]; then
  # the container image is the release-day one: updates first
  ch dnf -y -q --refresh upgrade
  ch dnf -y -q --setopt=install_weak_deps=False --setopt=tsflags=nodocs install $PACKAGES
  ch dnf -y -q clean all
  printf "%s %s" "$BASE_RECIPE" "$PACKAGES" > "$BASE_DONE"
fi
ch getent group kestrel >/dev/null || ch groupadd -g 70000 kestrel
ch getent passwd kestrel >/dev/null || ch useradd -m -u 70000 -g 70000 -s /bin/bash -G audio,video kestrel
ch passwd -l root >/dev/null
# files an earlier run copied that this package no longer has (the base is cached) go first
L=$(dirname "$R")/kestrel-files
(cd "$DEBDIR" && find . ! -type d | sed "s#^\./##; s#^usr/lib/aarch64-linux-gnu/dri/#usr/lib/dri/#; s#^usr/lib/aarch64-linux-gnu/kestrel/#usr/lib/kestrel/#") | sort > "$L.new"
[ -f "$L" ] && comm -23 "$L" "$L.new" | while IFS= read -r f; do rm -f "$R/$f"; done
mv "$L.new" "$L"
cp -a "$DEBDIR/." "$R/"
[ -d "$MESADIR/opt" ] && cp -a "$MESADIR/opt" "$MESADIR/usr" "$R/"
[ -d "$MESADIR/opt" ] || {
  # no Kestrel Mesa: Fedora'"'"'s own, in software
  sed -i "/^LD_LIBRARY_PATH=\/opt\/kestrel/d; /^VK_DRIVER_FILES=/d; /^MESA_LOADER_DRIVER_OVERRIDE=/d; /^GALLIUM_DRIVER=/d; /^__GLX_VENDOR_LIBRARY_NAME=/d; /^__EGL_VENDOR_LIBRARY_FILENAMES=/d; /^KESTREL_ALLOC_SOCKET=/d" "$R/etc/kestrel/environment"
  printf "GALLIUM_DRIVER=llvmpipe\nLIBGL_ALWAYS_SOFTWARE=1\n" >> "$R/etc/kestrel/environment"
}
# Fedora builds xfdesktop without Wayland (it exits at once): the wallpaper comes from swaybg on
# a layer-shell surface instead (no desktop icons); the XFCE set in desktop-sets.tsv installs swaybg
printf "%s\n" "# Desktop background: Fedora'"'"'s xfdesktop has no Wayland support, so swaybg draws the wallpaper" "desktop=xfce" \
  "exec=exec swaybg -m fill -i /usr/share/backgrounds/xfce/xfce-shapes.svg" > "$R/etc/kestrel/services/51-xfdesktop"
# rtkit cannot run here; its D-Bus activation made xdg-desktop-portal (and every GTK app asking
# it) wait 25 s per call. A service file earlier in the bus'"'"'s search path fails it at once.
mkdir -p "$R/usr/local/share/dbus-1/system-services"
printf "[D-BUS Service]\nName=org.freedesktop.RealtimeKit1\nExec=/bin/false\nUser=root\n" > "$R/usr/local/share/dbus-1/system-services/org.freedesktop.RealtimeKit1.service"
echo kestrel > "$R/etc/hostname"
printf "127.0.0.1\tlocalhost\n127.0.1.1\tkestrel\n::1\tlocalhost\n" > "$R/etc/hosts"
rm -f "$R/etc/resolv.conf"; echo "nameserver 127.0.0.53" > "$R/etc/resolv.conf"
: > "$R/etc/machine-id"
echo "LANG=C.UTF-8" > "$R/etc/locale.conf"
echo "kestrel ALL=(ALL) NOPASSWD: ALL" > "$R/etc/sudoers.d/kestrel"; chmod 440 "$R/etc/sudoers.d/kestrel"
# GTK 3'"'"'s input method list (the Wayland one is how Linux apps reach Android'"'"'s keyboard)
ch sh -c "command -v gtk-query-immodules-3.0-64 >/dev/null && gtk-query-immodules-3.0-64 --update-cache" || true
# every Kestrel program finds its libraries
if ch sh -c "LD_LIBRARY_PATH=/opt/kestrel/mesa/lib/aarch64-linux-gnu ldd /usr/libexec/kestrel/kestrel-xim /usr/lib64/kestrel/*.so /usr/lib64/dri/kestrel_drv_video.so /usr/bin/kestrel-init \$(ls /opt/kestrel/mesa/lib/aarch64-linux-gnu/*.so 2>/dev/null) 2>&1" | grep "not found"; then
  echo "Kestrel programs miss libraries on Fedora" >&2; exit 1
fi
if find "$R" -xdev \( \( -uid +999 -uid -20000 \) -o \( -gid +999 -gid -20000 \) \) -print -quit | grep -q .; then
  echo "files owned by ids 1000-19999 left" >&2; exit 1
fi
umount -l "$R/dev" "$R/proc" "$R/tmp" "$R/run"
' _ "$WORK/root" "$WORK/deb" "$WORK/mesa" "$PACKAGES" "$WORK/layers"

# pack and sign as rootfs/build.sh does
unshare --map-auto --map-root-user bash -o pipefail -c "tar -C '$WORK/root' --exclude='./dev/*' --exclude='./proc/*' --exclude='./sys/*' --exclude='./tmp/*' --exclude='./run/*' --hard-dereference --numeric-owner --sort=name -cf - . | zstd -T0 -19 -q -f -o '$WORK/rootfs.tar.zst'"
split -b 64M -d -a 3 --additional-suffix=.tar.zst.part "$WORK/rootfs.tar.zst" "$OUT/chunk-"
UNPACKED=$(zstd -dc "$WORK/rootfs.tar.zst" | wc -c)
DISTRO_ID=fedora-$REL python3 -I - "$OUT" "$NAME" "$WORK/rootfs.tar.zst" "$UNPACKED" <<'EOF'
import hashlib, json, os, sys, time
out, name, whole, unpacked = sys.argv[1:5]
def sha(p):
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for b in iter(lambda: f.read(1 << 20), b""): h.update(b)
    return h.hexdigest()
chunks = [{"file": f, "size": os.path.getsize(os.path.join(out, f)), "sha256": sha(os.path.join(out, f))}
          for f in sorted(os.listdir(out)) if f.endswith(".part")]
m = {"format": 1, "name": name, "distro": os.environ["DISTRO_ID"], "arch": "arm64", "desktop": "none",
     "created": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()), "compression": "zstd", "archive": "tar",
     "size": os.path.getsize(whole), "sha256": sha(whole), "unpacked_size": int(unpacked), "chunks": chunks}
with open(os.path.join(out, "manifest.json"), "w") as f: json.dump(m, f, indent=1); f.write("\n")
print(f"{len(chunks)} chunks, {m['size'] / 1e6:.0f} MB compressed")
EOF
openssl pkeyutl -sign -rawin -inkey "$HOME/.config/kestrel/image-signing.key" -in "$OUT/manifest.json" -out "$OUT/manifest.sig"
openssl pkeyutl -verify -rawin -pubin -inkey rootfs/keys/image-signing.pub -in "$OUT/manifest.json" -sigfile "$OUT/manifest.sig"
echo "image: $OUT"
