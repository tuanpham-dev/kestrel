#!/usr/bin/env bash
# Builds the Kestrel Linux image (Debian 13 arm64, or Ubuntu 26.04 LTS with --distro ubuntu; Kestrel's
# session base and Kestrel packages, no desktop and no display manager) into rootfs/out/<name>/:
#   chunk-000.tar.zst.part, chunk-001..., manifest.json, manifest.sig (Ed25519, tools/keys.sh)
# The chunks concatenated are one zstd-compressed tar (numeric owners, hard links resolved).
#   rootfs/build.sh [--distro debian|ubuntu] [--name NAME] [--desktop xfce [--set minimal|full]] [--play]
# Without --desktop, every desktop and the app set are installed by Finish install (kestrel-desktopd).
# --desktop xfce (Debian only) installs at build time what Finish install installs for XFCE: that row's packages
# of guest/session/share/desktop-sets.tsv (--set full adds the Full row), the "all" row and the Touch shell's row.
# The manifest then says "desktop": "xfce", "apps": "minimal" or "full" and "touch": true.
# --play (the images of the Google Play build) removes the Kestrel apt source from the image and fails when the
# image server's address is left anywhere in the tree; the manifest says "play": true, and tools/image-index.py
# lists such images only with --play. The build and output folders can be moved to a larger disk:
# KESTREL_BUILD_DIR (default build) holds the work folder; rootfs/out may be a link.
# Ubuntu uses the same Kestrel packages (built on Debian 13; Ubuntu 26.04's libraries are newer) and
# Ubuntu's archive key from Debian's ubuntu-keyring package (downloaded, not installed).
# The image's Kestrel apt source is kestrel-session's own (the flat repository published by
# tools/publish-apt.sh); the build itself takes the packages from repo/out on a local port.
set -euo pipefail
cd "$(dirname "$0")/.."
DISTRO=debian; NAME=; DESKTOP=none; SET=full; PLAY=0
while [ $# -gt 0 ]; do case "$1" in --distro) DISTRO=$2; shift;; --name) NAME=$2; shift;; --desktop) DESKTOP=$2; shift;; --set) SET=$2; shift;; --play) PLAY=1;; esac; shift; done
case "$DESKTOP" in none|xfce) ;; *) echo "--desktop takes xfce" >&2; exit 2 ;; esac
case "$SET" in minimal|full) ;; *) echo "--set takes minimal or full" >&2; exit 2 ;; esac
[ "$DESKTOP" = none ] || [ "$DISTRO" = debian ] || { echo "--desktop is for Debian only" >&2; exit 2; }
KIND=base; [ "$DESKTOP" = none ] || KIND=$DESKTOP; [ "$PLAY" = 0 ] || KIND=$KIND-play
IMAGE_SERVER_ID=kestrel-images
case "$DISTRO" in
  debian)
    SUITE=trixie; DISTRO_ID=debian-13-trixie; NAME=${NAME:-debian13-$KIND-$(date +%Y%m%d)}
    MIRRORS=("deb http://deb.debian.org/debian trixie main" "deb http://deb.debian.org/debian trixie-updates main" "deb http://deb.debian.org/debian-security trixie-security main")
    KEYRING_OPT=() ;;
  ubuntu)
    SUITE=resolute; DISTRO_ID=ubuntu-26.04-resolute; NAME=${NAME:-ubuntu2604-$KIND-$(date +%Y%m%d)}
    U=http://ports.ubuntu.com/ubuntu-ports
    MIRRORS=("deb $U resolute main universe" "deb $U resolute-updates main universe" "deb $U resolute-security main universe")
    KR=build/ubuntu/kr/usr/share/keyrings/ubuntu-archive-keyring.gpg
    if [ ! -f "$KR" ]; then
      mkdir -p build/ubuntu; (cd build/ubuntu && rm -f ubuntu-keyring_*.deb && apt-get download ubuntu-keyring >/dev/null && dpkg-deb -x ubuntu-keyring_*.deb kr)
    fi
    KEYRING_OPT=(--keyring=KR) ;;   # copied below where the build user can read it
  *) echo "unknown distro $DISTRO" >&2; exit 2 ;;
esac
OUT=rootfs/out/$NAME; WORK=${KESTREL_BUILD_DIR:-build}/rootfs-$NAME
rm -rf "$OUT"; [ -d "$WORK" ] && unshare --map-auto --map-root-user rm -rf "$WORK"   # owned by subordinate ids
mkdir -p "$OUT" "$WORK"
# mmdebstrap builds in $TMPDIR as a subordinate user, which cannot enter a 0700 home directory,
# and /tmp may be a small tmpfs: use a private directory under /var/tmp, removed afterwards.
BUILD_TMP=$(mktemp -d /var/tmp/kestrel-rootfs.XXXXXX); chmod 755 "$BUILD_TMP"; export TMPDIR=$BUILD_TMP
if [ "${KEYRING_OPT[*]}" = --keyring=KR ]; then
  install -m 644 "$KR" "$BUILD_TMP/archive-keyring.gpg"; KEYRING_OPT=(--keyring="$BUILD_TMP/archive-keyring.gpg")
fi
repo/build.sh >/dev/null   # the newest Kestrel packages in build/out

# the Kestrel apt source, served to mmdebstrap on a free local port for the build
PORT=$(python3 -I -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1])')
python3 -I -m http.server "$PORT" --bind 127.0.0.1 --directory repo/out >/dev/null 2>&1 &
SERVER=$!; trap 'kill $SERVER 2>/dev/null; rm -rf "$BUILD_TMP" 2>/dev/null || unshare --map-auto --map-root-user rm -rf "$BUILD_TMP"' EXIT
sleep 1

# the Kestrel source for the build, deb822 with the archive key inline in Signed-By
{ printf 'Types: deb\nURIs: http://127.0.0.1:%s/\nSuites: trixie\nComponents: main\nSigned-By:\n' "$PORT"
  sed -e 's/^$/./' -e 's/^/ /' repo/keys/kestrel-archive.asc; } > "$WORK/kestrel-build.sources"

PKGS=(
  # the X input method's library (kestrel-xim)
  libxcb-imdkit1 libxkbcommon-x11-0
  # screen sharing
  xdg-desktop-portal-wlr
  # the touch shell and hardware video: small, so the image has them from the start
  libgtk4-layer-shell0 gir1.2-gtk4layershell-1.0 gir1.2-gtk-4.0 python3-gi libva2
  # base system
  ca-certificates locales sudo curl wget nano less procps psmisc iproute2 iputils-ping xz-utils zstd
  file bash-completion gnupg lsb-release man-db unzip
  # session
  dbus dbus-user-session pipewire pipewire-pulse wireplumber xdg-user-dirs
  # what every desktop and Linux app needs, none of the desktops themselves (guest/session/share/desktop-sets.tsv)
  xwayland fonts-dejavu fonts-noto-core xdg-utils libnotify-bin xdg-desktop-portal
  # Kestrel
  kestrel-mesa kestrel-session
)
# the desktop's packages, as Finish install would install them (kestrel-desktopd `packages`): the desktop's minimal
# row, its full row with --set full, the "all" rows and the Touch shell's row; "@ID" is an app of Kestrel's list
# (its Debian packages), a name ending in "-" is a removal and has no place in an image
if [ "$DESKTOP" != none ]; then
  ROWS="$DESKTOP minimal|all minimal|touch minimal"; [ "$SET" != full ] || ROWS="$ROWS|$DESKTOP full|all full"
  while IFS= read -r t; do
    case $t in
      @*) a=$(awk -F '\t' '$1 == "pkgs.debian" { print $2 }' "guest/tools/share/apps/${t#@}.app"); [ -n "$a" ] || { echo "no Debian packages for $t" >&2; exit 1; }
          PKGS+=($a) ;;
      *-) ;;
      *) PKGS+=("$t") ;;
    esac
  done < <(IFS='|' read -ra RR <<< "$ROWS"; for r in "${RR[@]}"; do set -- $r; awk -F '\t' -v d="$DISTRO" -v k="$1" -v s="$2" '$1 == d && $2 == k && $3 == s { print $4 }' guest/session/share/desktop-sets.tsv; done | tr ' ' '\n' | awk 'NF && !s[$0]++')
fi
# no recommended packages: kestrel-session recommends XFCE's panel, desktop and settings, which are not part of this image
mmdebstrap --mode=unshare --arch=arm64 --variant=apt "${KEYRING_OPT[@]}" \
  --aptopt='APT::Sandbox::User "root"' --aptopt='APT::Install-Recommends "false"' \
  --include="$(IFS=,; echo "${PKGS[*]}")" \
  --setup-hook='mkdir -p "$1/usr/share/keyrings"' \
  --setup-hook="copy-in repo/keys/kestrel-archive.asc /usr/share/keyrings/" \
  --customize-hook='chown 0:0 "$1/usr/share/keyrings/kestrel-archive.asc"; chmod 644 "$1/usr/share/keyrings/kestrel-archive.asc"' \
  --customize-hook='echo kestrel > "$1/etc/hostname"' \
  --customize-hook='printf "127.0.0.1\tlocalhost\n127.0.1.1\tkestrel\n::1\tlocalhost ip6-localhost ip6-loopback\n" > "$1/etc/hosts"' \
  --customize-hook='echo "nameserver 127.0.0.53" > "$1/etc/resolv.conf"' \
  --customize-hook=': > "$1/etc/machine-id"' \
  --customize-hook='echo "LANG=C.UTF-8" > "$1/etc/default/locale"' \
  --customize-hook='rm -f "$1"/etc/apt/sources.list.d/0*kestrel-build.sources' \
  --customize-hook='[ "'$PLAY'" = 0 ] || rm -f "$1/etc/apt/sources.list.d/kestrel.sources"' \
  --customize-hook='chroot "$1" apt-get clean' \
  "$SUITE" "$BUILD_TMP/rootfs.tar" \
  "${MIRRORS[@]}" \
  "$WORK/kestrel-build.sources"   # deb822 with the key inline: the build user cannot read files in $HOME

# resolve hard links (the app's installer cannot create them) and recompress
mv "$BUILD_TMP/rootfs.tar" "$WORK/rootfs.tar"
mkdir "$WORK/root"
unshare --map-auto --map-root-user sh -ec "tar -C '$WORK/root' --exclude='./dev/*' -xf '$WORK/rootfs.tar' && rm -f '$WORK/rootfs.tar' && \
  sed -i '/127.0.0.1:$PORT/d' '$WORK/root/etc/apt/sources.list' 2>/dev/null || true; \
  rm -f '$WORK/root/etc/apt/sources.list.d/'0*kestrel-build.sources '$WORK/root/etc/apt/apt.conf.d/99mmdebstrap'; \
  if grep -rqs '127.0.0.1:$PORT' '$WORK/root/etc/apt' || [ -e '$WORK/root/etc/apt/apt.conf.d/99mmdebstrap' ]; then echo 'build-time apt settings left in the image' >&2; exit 1; fi; \
  if [ '$PLAY' = 1 ] && { [ -e '$WORK/root/etc/apt/sources.list.d/kestrel.sources' ] || grep -rl -a -F '$IMAGE_SERVER_ID' '$WORK/root' | head -3 | grep .; }; then echo 'the image server is named in the Play image (files above)' >&2; exit 1; fi; \
  tar -C '$WORK/root' --hard-dereference --numeric-owner --sort=name -cf - . | zstd -T0 -19 -q -o '$WORK/rootfs.tar.zst'"
rm -f "$WORK/rootfs.tar"; unshare --map-auto --map-root-user rm -rf "$WORK/root"   # the tree is in the archive now
split -b 64M -d -a 3 --additional-suffix=.tar.zst.part "$WORK/rootfs.tar.zst" "$OUT/chunk-"

UNPACKED=$(zstd -dc "$WORK/rootfs.tar.zst" | wc -c)
DISTRO_ID=$DISTRO_ID DESKTOP=$DESKTOP SET=$SET PLAY=$PLAY python3 -I - "$OUT" "$NAME" "$WORK/rootfs.tar.zst" "$UNPACKED" <<'EOF'
import hashlib, json, os, sys, time
out, name, whole, unpacked = sys.argv[1:5]
def sha(p):
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for b in iter(lambda: f.read(1 << 20), b""): h.update(b)
    return h.hexdigest()
chunks = [{"file": f, "size": os.path.getsize(os.path.join(out, f)), "sha256": sha(os.path.join(out, f))}
          for f in sorted(os.listdir(out)) if f.endswith(".part")]
m = {"format": 1, "name": name, "distro": os.environ["DISTRO_ID"], "arch": "arm64", "desktop": os.environ["DESKTOP"],
     "created": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()), "compression": "zstd", "archive": "tar",
     "size": os.path.getsize(whole), "sha256": sha(whole), "unpacked_size": int(unpacked), "chunks": chunks}
if os.environ["DESKTOP"] != "none": m.update({"apps": os.environ["SET"], "touch": True})
if os.environ["PLAY"] == "1": m["play"] = True
with open(os.path.join(out, "manifest.json"), "w") as f: json.dump(m, f, indent=1); f.write("\n")
print(f"{len(chunks)} chunks, {m['size'] / 1e6:.0f} MB compressed")
EOF
openssl pkeyutl -sign -rawin -inkey "$HOME/.config/kestrel/image-signing.key" -in "$OUT/manifest.json" -out "$OUT/manifest.sig"
openssl pkeyutl -verify -rawin -pubin -inkey rootfs/keys/image-signing.pub -in "$OUT/manifest.json" -sigfile "$OUT/manifest.sig"
echo "unpacked: $((UNPACKED / 1000000)) MB"
echo "image: $OUT"
