#!/usr/bin/env bash
# Builds an Arch Linux ARM image for Kestrel (the second distro) into rootfs/out/<name>/,
# in the same format as rootfs/build.sh (chunks, manifest.json, manifest.sig): the app installs it
# like the Debian one, with no change to the app or the runtime.
#   rootfs/build-arch.sh [--name NAME] [--packages "pkg ..."]
#
# From the official aarch64 tarball (GPG signature checked), customised in an aarch64 chroot (qemu
# through binfmt_misc with the F flag, so nothing is copied in) inside an unprivileged user
# namespace:
#   - system upgraded with a keyring of the build's own, which is NOT shipped (its master key
#     would be every install's); each install makes its own at first start
#     (/etc/kestrel/services/05-pacman-keyring); no desktop and no display manager: every
#     desktop, XFCE included, and the app set are installed by Finish install (kestrel-desktopd)
#   - the image's default user "alarm" (uid 1000) removed: root mode's converter refuses owner ids
#     1000-19999; the desktop user is kestrel, uid/gid 70000, as on Debian
#   - Kestrel's session files from the kestrel-session package (build-deb.sh), without what only
#     fits Debian: apt's pin, the root mode service manager (systemctl/journalctl wrappers over
#     Debian's systemd), the strace wrapper; library paths moved to Arch's /usr/lib
#   - Kestrel's Mesa is Debian-built: the session runs on Arch's own Mesa (llvmpipe), see
#     /etc/kestrel/environment below
set -euo pipefail
# the base steps' version: a change to them (not only to the package list) rebuilds the cached base
export BASE_RECIPE=2
umask 022
cd "$(dirname "$0")/.."
export PATH="$PATH:/usr/sbin:/sbin"
NAME=archlinuxarm-base-$(date +%Y%m%d)
# xcb-imdkit, libxkbcommon-x11: kestrel-xim (the X11 keyboard); libva: Kestrel's video driver; libdisplay-info: Kestrel's Mesa (the XFCE group pulled it in before)
PACKAGES="xorg-xwayland pipewire pipewire-pulse wireplumber ttf-dejavu noto-fonts xdg-utils libnotify xdg-desktop-portal python sudo xcb-imdkit libxkbcommon-x11 libva vulkan-icd-loader vulkan-tools mesa-utils libglvnd libdisplay-info"
while [ $# -gt 0 ]; do case "$1" in --name) NAME=$2; shift;; --packages) PACKAGES=$2; shift;; --fresh) FRESH=1;; esac; shift; done
OUT=rootfs/out/$NAME; WORK=build/rootfs-$NAME; DL=build/arch
TARBALL=$DL/ArchLinuxARM-aarch64-latest.tar.gz
DEB=$(ls build/out/kestrel-session_*_arm64.deb 2>/dev/null | sort -V | tail -1 || true)
# Kestrel's Mesa as an Arch package (mesa/arch/build.sh); without it the session draws in software
MESA_PKG=$(ls build/out/kestrel-mesa-*-aarch64.pkg.tar.* 2>/dev/null | sort -V | tail -1 || true)
[ -n "$DEB" ] || { echo "build kestrel-session first (guest/kestrel-session/build-deb.sh)" >&2; exit 1; }
grep -q '^flags:.*F' /proc/sys/fs/binfmt_misc/qemu-aarch64 2>/dev/null || { echo "needs qemu-user-static with binfmt (F flag) for aarch64" >&2; exit 1; }

mkdir -p "$DL"
# The download servers' HTTPS names do not match their certificates, so the tarball comes over
# HTTP and is trusted by its signature: Arch Linux ARM's build key, fetched over HTTPS from a
# keyserver by its full fingerprint.
ALARM_KEY=68B3537F39A313B3E574D06777193F152BDBE6A6
BASE=http://os.archlinuxarm.org/os/ArchLinuxARM-aarch64-latest.tar.gz
G=$(mktemp -d); trap 'gpgconf --homedir "$G" --kill all 2>/dev/null; rm -rf "$G"' EXIT
gpg --homedir "$G" -q --keyserver hkps://keyserver.ubuntu.com --recv-keys "$ALARM_KEY" 2>"$G/recv.log" \
  || { echo "cannot fetch Arch Linux ARM's key:" >&2; cat "$G/recv.log" >&2; exit 1; }
verified() { # a good signature by that key, not revoked or expired
    local st; st=$(gpg --homedir "$G" -q --status-fd 1 --verify "$1.sig" "$1" 2>/dev/null) || return 1
    grep -q "VALIDSIG $ALARM_KEY" <<<"$st" && grep -q "^\[GNUPG:\] GOODSIG" <<<"$st" && ! grep -qE "REVKEYSIG|EXPKEYSIG|KEYREVOKED" <<<"$st"
}
# downloaded under temporary names, kept only once verified (a new upstream "latest", or a cut
# download, never leaves a file that fails every later build)
curl -sSfL -o "$TARBALL.sig.new" "$BASE.sig"
mv "$TARBALL.sig.new" "$TARBALL.sig"
if ! { [ -f "$TARBALL" ] && verified "$TARBALL"; }; then
  curl -sSfL -o "$TARBALL.new" "$BASE"
  cp "$TARBALL.sig" "$TARBALL.new.sig"
  verified "$TARBALL.new" || { rm -f "$TARBALL.new" "$TARBALL.new.sig"; echo "$BASE: signature not valid for Arch Linux ARM's key" >&2; exit 1; }
  mv "$TARBALL.new" "$TARBALL"; rm -f "$TARBALL.new.sig"
fi

# the downloaded and upgraded base is kept between runs (pacman under qemu is the slow part);
# --fresh starts from the tarball again
rm -rf "$OUT"
# the kept base must have been made with the same package list
if [ "${FRESH:-0}" = 1 ] || [ ! -f "$WORK/.base-done" ] || [ "$(cat "$WORK/.base-done" 2>/dev/null)" != "$BASE_RECIPE $PACKAGES" ]; then
  [ -d "$WORK" ] && unshare --map-auto --map-root-user rm -rf "$WORK"
fi
mkdir -p "$OUT" "$WORK/root"
[ -d "$WORK/deb" ] && rm -rf "$WORK/deb"
mkdir -p "$WORK/deb"
dpkg-deb -x "$DEB" "$WORK/deb"
# Arch merged /usr/sbin into /usr/bin (a symlink): the package's sbin files go there
if [ -d "$WORK/deb/usr/sbin" ]; then mkdir -p "$WORK/deb/usr/bin"; mv "$WORK/deb/usr/sbin/"* "$WORK/deb/usr/bin/"; rmdir "$WORK/deb/usr/sbin"; fi
# what only fits Debian, left out of the copy: apt's pin, gdb's config, the root mode service
# manager (systemctl/journalctl wrappers over Debian's diverted systemd: Arch keeps its own), the
# strace wrapper, Firefox ESR's prefs, the desktop installer (apt)
D=$WORK/deb
rm -rf "$D/etc/apt" "$D/etc/gdb" "$D/usr/bin/systemctl" "$D/usr/bin/journalctl" "$D/usr/bin/strace" "$D/usr/lib/firefox-esr" \
  "$D/usr/libexec/kestrel/systemctl.py" "$D/usr/libexec/kestrel/kestrel-units" "$D/etc/kestrel/services/15-kestrel-units" \
  "$D/usr/libexec/kestrel/kestrel-desktopd" "$D/etc/kestrel/services/54-kestrel-desktopd"
# Arch's own: the keyring made at first start
install -D -m 644 guest/arch/05-pacman-keyring "$D/etc/kestrel/services/05-pacman-keyring"

# everything that needs root ids happens in one user namespace (map-auto: subordinate ids too)
unshare --map-auto --map-root-user --mount --pid --fork bash -euo pipefail -c '
R=$1; DEBDIR=$2; TARBALL=$3; PACKAGES=$4; MESA_PKG=$5
BASE_DONE=$(dirname "$R")/.base-done
# numeric owners: never mapped through the build host'"'"'s user names
[ -f "$BASE_DONE" ] || tar --numeric-owner -xpzf "$TARBALL" -C "$R"
# what pacman and its hooks need in the chroot
mount -t proc proc "$R/proc"
mount --rbind /dev "$R/dev"
mount -t tmpfs tmpfs "$R/tmp"
mount -t tmpfs tmpfs "$R/run"
rm -f "$R/etc/resolv.conf"; cp /etc/resolv.conf "$R/etc/resolv.conf"
sed -i "s/^CheckSpace/#CheckSpace/" "$R/etc/pacman.conf"
# pacman 7 downloads as user alpm under Landlock: neither works in this user namespace (build only)
sed -i "/^\[options\]/a DisableSandbox" "$R/etc/pacman.conf"
ch() { chroot "$R" /usr/bin/env -i PATH=/usr/bin:/usr/sbin HOME=/root LANG=C.UTF-8 "$@"; }
if [ ! -f "$BASE_DONE" ]; then
[ -d "$R/etc/pacman.d/gnupg" ] || { ch pacman-key --init; ch pacman-key --populate archlinuxarm; }
# no kernel, firmware or boot loader (the Android kernel runs Linux here): out before the upgrade
for p in linux-aarch64 uboot-tools; do ch pacman -Q "$p" >/dev/null 2>&1 && ch pacman -Rdd --noconfirm "$p" >/dev/null; done
ch sh -c "pacman -Qq | grep ^linux-firmware | xargs -r pacman -Rdd --noconfirm >/dev/null" || true
rm -rf "$R/boot/"*
ch pacman -Syu --noconfirm --needed $PACKAGES
ch pacman -Scc --noconfirm >/dev/null
printf "%s %s" "$BASE_RECIPE" "$PACKAGES" > "$BASE_DONE"
fi
# the image default user (uid 1000) out; the desktop user in, as Debian (70000)
ch getent passwd alarm >/dev/null && ch userdel -r alarm
ch getent group alarm >/dev/null && ch groupdel alarm
! ch getent passwd alarm >/dev/null
# root locked, as on Debian (the tarball'"'"'s root password is the well-known "root")
ch passwd -l root >/dev/null
ch getent group kestrel >/dev/null || ch groupadd -g 70000 kestrel
ch getent passwd kestrel >/dev/null || ch useradd -m -u 70000 -g 70000 -s /bin/bash -G audio,video kestrel
# Kestrel session files, Debian-only parts left out, libraries where Arch looks for them (the
# systemctl/journalctl wrappers are over Debian'"'"'s diverted systemd: Arch keeps its own)
# files an earlier run copied that this package no longer has (the base is cached) go first
L=$(dirname "$R")/kestrel-files
(cd "$DEBDIR" && find . ! -type d | sed "s#^\./##; s#^usr/lib/aarch64-linux-gnu/dri/#usr/lib/dri/#; s#^usr/lib/aarch64-linux-gnu/kestrel/#usr/lib/kestrel/#") | sort > "$L.new"
[ -f "$L" ] && comm -23 "$L" "$L.new" | while IFS= read -r f; do rm -f "$R/$f"; done
mv "$L.new" "$L"
cp -a "$DEBDIR/." "$R/"
mkdir -p "$R/usr/lib/dri" "$R/usr/lib/kestrel"
# the mount point of the guest tools the app binds read-only
mkdir -p "$R/opt/kestrel/tools"
mv "$R/usr/lib/aarch64-linux-gnu/dri/kestrel_drv_video.so" "$R/usr/lib/dri/"
mv "$R/usr/lib/aarch64-linux-gnu/kestrel/"* "$R/usr/lib/kestrel/"
rm -rf "$R/usr/lib/aarch64-linux-gnu"
sed -i "s#/usr/lib/aarch64-linux-gnu/kestrel/#/usr/lib/kestrel/#" "$R/etc/kestrel/environment.root"
if [ -n "$MESA_PKG" ]; then
  # Kestrel'"'"'s Mesa (Turnip on KGSL, Zink), packaged for Arch: the GPU as on Debian, with
  # Arch'"'"'s library directory
  cp "$MESA_PKG" "$R/tmp/"
  ch pacman -U --noconfirm "/tmp/$(basename "$MESA_PKG")" >/dev/null
  sed -i "s#^LD_LIBRARY_PATH=/opt/kestrel/mesa/lib/aarch64-linux-gnu#LD_LIBRARY_PATH=/opt/kestrel/mesa/lib#" "$R/etc/kestrel/environment"
else
  # without it: Arch'"'"'s own Mesa, in software
  sed -i "/^LD_LIBRARY_PATH=\/opt\/kestrel/d; /^VK_DRIVER_FILES=/d; /^MESA_LOADER_DRIVER_OVERRIDE=/d; /^GALLIUM_DRIVER=/d; /^__GLX_VENDOR_LIBRARY_NAME=/d; /^__EGL_VENDOR_LIBRARY_FILENAMES=/d; /^KESTREL_ALLOC_SOCKET=/d" "$R/etc/kestrel/environment"
  printf "# Arch Linux ARM: Arch'"'"'s Mesa, software rendering\nGALLIUM_DRIVER=llvmpipe\nLIBGL_ALWAYS_SOFTWARE=1\n" >> "$R/etc/kestrel/environment"
fi
echo kestrel > "$R/etc/hostname"
printf "127.0.0.1\tlocalhost\n127.0.1.1\tkestrel\n::1\tlocalhost\n" > "$R/etc/hosts"
rm -f "$R/etc/resolv.conf"; echo "nameserver 127.0.0.53" > "$R/etc/resolv.conf"
: > "$R/etc/machine-id"
echo "LANG=C.UTF-8" > "$R/etc/locale.conf"
echo "kestrel ALL=(ALL) NOPASSWD: ALL" > "$R/etc/sudoers.d/kestrel"; chmod 440 "$R/etc/sudoers.d/kestrel"
# pacman 7'"'"'s download sandbox stays off: it needs Landlock and a switch to the alpm user, which
# Android'"'"'s kernel and the runtime do not give (pacman -Sy failed in the installed system)
sed -i "s/^#CheckSpace/CheckSpace/" "$R/etc/pacman.conf"
# a pacman hold on Mesa (so a later Kestrel build of it is not replaced by Arch'"'"'s): ready, commented
grep -q "^# Kestrel: hold" "$R/etc/pacman.conf" || sed -i "/^#IgnorePkg/a # Kestrel: hold Arch Mesa once kestrel-mesa is installed (uncomment the next line)\n#IgnorePkg   = mesa vulkan-freedreno" "$R/etc/pacman.conf"
# every Kestrel program finds its libraries
if ch sh -c "LD_LIBRARY_PATH=/opt/kestrel/mesa/lib ldd /usr/libexec/kestrel/kestrel-xim /usr/lib/kestrel/*.so /usr/lib/dri/kestrel_drv_video.so /usr/bin/kestrel-init \$(ls /opt/kestrel/mesa/lib/*.so 2>/dev/null) 2>&1" | grep "not found"; then
  echo "Kestrel programs miss libraries on Arch" >&2; exit 1
fi
# no owner ids root mode refuses (1000-19999)
if find "$R" -xdev \( \( -uid +999 -uid -20000 \) -o \( -gid +999 -gid -20000 \) \) -print -quit | grep -q .; then
  echo "files owned by ids 1000-19999 left" >&2; exit 1
fi
# the build'"'"'s keyring stays behind (each install makes its own)
rm -rf "$R/etc/pacman.d/gnupg"
umount -l "$R/dev" "$R/proc" "$R/tmp" "$R/run"
' _ "$WORK/root" "$WORK/deb" "$TARBALL" "$PACKAGES" "${MESA_PKG:+$(realpath "$MESA_PKG")}"

# pack and sign exactly as rootfs/build.sh does
unshare --map-auto --map-root-user bash -o pipefail -c "tar -C '$WORK/root' --exclude='./dev/*' --exclude='./proc/*' --exclude='./sys/*' --exclude='./tmp/*' --exclude='./run/*' --hard-dereference --numeric-owner --sort=name -cf - . | zstd -T0 -19 -q -f -o '$WORK/rootfs.tar.zst'"
split -b 64M -d -a 3 --additional-suffix=.tar.zst.part "$WORK/rootfs.tar.zst" "$OUT/chunk-"
UNPACKED=$(zstd -dc "$WORK/rootfs.tar.zst" | wc -c)
python3 -I - "$OUT" "$NAME" "$WORK/rootfs.tar.zst" "$UNPACKED" <<'EOF'
import hashlib, json, os, sys, time
out, name, whole, unpacked = sys.argv[1:5]
def sha(p):
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for b in iter(lambda: f.read(1 << 20), b""): h.update(b)
    return h.hexdigest()
chunks = [{"file": f, "size": os.path.getsize(os.path.join(out, f)), "sha256": sha(os.path.join(out, f))}
          for f in sorted(os.listdir(out)) if f.endswith(".part")]
m = {"format": 1, "name": name, "distro": "archlinuxarm", "arch": "arm64", "desktop": "none",
     "created": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()), "compression": "zstd", "archive": "tar",
     "size": os.path.getsize(whole), "sha256": sha(whole), "unpacked_size": int(unpacked), "chunks": chunks}
with open(os.path.join(out, "manifest.json"), "w") as f: json.dump(m, f, indent=1); f.write("\n")
print(f"{len(chunks)} chunks, {m['size'] / 1e6:.0f} MB compressed")
EOF
openssl pkeyutl -sign -rawin -inkey "$HOME/.config/kestrel/image-signing.key" -in "$OUT/manifest.json" -out "$OUT/manifest.sig"
openssl pkeyutl -verify -rawin -pubin -inkey rootfs/keys/image-signing.pub -in "$OUT/manifest.json" -sigfile "$OUT/manifest.sig"
echo "image: $OUT"
