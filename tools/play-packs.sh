#!/usr/bin/env bash
# Fills the three asset packs of the Google Play variant and writes the image list its wizard reads.
#   tools/play-packs.sh [--xfce DIR] [--base DIR] [--windows FILE] [--key PUBLIC_KEY_PEM]
#
# DIR is a Play image folder (rootfs/build.sh --play: manifest.json, manifest.sig, chunks); by default the newest
# "play": true image of rootfs/out with a desktop (xfce) and without one (base). FILE is the Windows bundle the
# catalog entry guest/tools/share/apps/windows-apps.app names (default: build/windows/<bundle-file>). Every image's
# signature is checked against the image-signing key (app/src/main/assets/image-signing.pub, or --key) and every chunk's
# size and SHA-256 against its manifest; the bundle's size and SHA-256 against the catalog entry. Nothing is copied
# when a check fails. The packs' files go to app/packs/<name>/src/main/assets (links to /srv/vm/kestrel-build/play/packs), each in a folder named like the pack
# and app/src/play/assets/play-images.json lists the two images with "url": "pack:<name>".
set -euo pipefail
cd "$(dirname "$0")/.."
xfce=""; base=""; win=""; key=app/src/main/assets/image-signing.pub
while [ $# -gt 0 ]; do
  case "$1" in
    --xfce) xfce=$2; shift 2 ;;
    --base) base=$2; shift 2 ;;
    --windows) win=$2; shift 2 ;;
    --key) key=$2; shift 2 ;;
    *) echo "usage: tools/play-packs.sh [--xfce DIR] [--base DIR] [--windows FILE] [--key PEM]" >&2; exit 2 ;;
  esac
done
[ -f "$key" ] || { echo "play-packs: the image-signing key $key is missing" >&2; exit 1; }
command -v openssl >/dev/null || { echo "play-packs: openssl is needed" >&2; exit 1; }

# the newest "play": true image of rootfs/out, with (xfce) or without (none) a desktop
newest() {
  python3 -I - "$1" <<'PY'
import json, os, sys
want = sys.argv[1]
best = None
for d in sorted(os.listdir("rootfs/out")):
    p = os.path.join("rootfs/out", d)
    f = os.path.join(p, "manifest.json")
    if os.path.islink(p) or not os.path.isfile(f):
        continue
    m = json.load(open(f))
    if m.get("play") is True and m.get("distro", "").startswith("debian") and m.get("desktop") == want:
        if best is None or m["created"] > best[1]:
            best = (p, m["created"])
print(best[0] if best else "")
PY
}
[ -n "$xfce" ] || xfce=$(newest xfce)
[ -n "$base" ] || base=$(newest none)
[ -d "$xfce" ] || { echo "play-packs: no Play XFCE image (rootfs/build.sh --desktop xfce --set full --play)" >&2; exit 1; }
[ -d "$base" ] || { echo "play-packs: no Play base image (rootfs/build.sh --play)" >&2; exit 1; }
catalog=guest/tools/share/apps/windows-apps.app
field() { awk -F'\t' -v k="$1" '$1 == k { print $2 }' "$catalog"; }
bfile=$(field bundle-file); bsize=$(field bundle-size); bsha=$(field bundle-sha256)
[ -n "$win" ] || win=build/windows/$bfile
[ -f "$win" ] || { echo "play-packs: the Windows bundle $win is missing" >&2; exit 1; }

# ---- checks, before anything is copied
check_image() {
  local dir=$1 want_desktop=$2
  [ -f "$dir/manifest.json" ] && [ -f "$dir/manifest.sig" ] || { echo "play-packs: $dir has no manifest.json and manifest.sig" >&2; exit 1; }
  openssl pkeyutl -verify -pubin -inkey "$key" -rawin -in "$dir/manifest.json" -sigfile "$dir/manifest.sig" >/dev/null 2>&1 ||
    { echo "play-packs: $dir: the manifest's signature does not match the image-signing key" >&2; exit 1; }
  python3 -I - "$dir" "$want_desktop" <<'PY'
import hashlib, json, os, sys
d, desktop = sys.argv[1:3]
m = json.load(open(os.path.join(d, "manifest.json")))
def bad(msg): sys.exit(f"play-packs: {d}: {msg}")
if m.get("play") is not True: bad('the manifest does not say "play": true')
if m.get("arch") != "arm64": bad("not an arm64 image")
if m.get("desktop") != desktop: bad(f'the manifest says desktop {m.get("desktop")!r}, wanted {desktop!r}')
total = 0
for c in m["chunks"]:
    f = c["file"]
    if "/" in f or f in (".", ".."): bad(f"bad chunk name {f}")
    p = os.path.join(d, f)
    if not os.path.isfile(p) or os.path.getsize(p) != c["size"]: bad(f"{f}: missing or the wrong size")
    h = hashlib.sha256()
    with open(p, "rb") as fh:
        for b in iter(lambda: fh.read(1 << 20), b""): h.update(b)
    if h.hexdigest() != c["sha256"]: bad(f"{f}: checksum mismatch")
    total += c["size"]
if total != m["size"]: bad(f"the chunks add up to {total}, the manifest says {m['size']}")
# a pack is limited to 1.5 GB (compressed): leave the library's own overhead out of the way
if total > 1_470_000_000: bad(f"{total} bytes: over Play's per-pack limit with its margin")
PY
}
check_image "$xfce" xfce
check_image "$base" none
sz=$(stat -c %s "$win"); sha=$(sha256sum "$win" | cut -d' ' -f1)
[ "$sz" = "$bsize" ] || { echo "play-packs: $win is $sz bytes, the catalog says $bsize" >&2; exit 1; }
[ "$sha" = "$bsha" ] || { echo "play-packs: $win: SHA-256 $sha, the catalog says $bsha" >&2; exit 1; }
[ "$(basename "$win")" = "$bfile" ] || { echo "play-packs: the bundle file must be named $bfile" >&2; exit 1; }

# ---- fill the packs
fill() {
  local name=$1; shift
  # the files sit in a folder named like the pack: a bundle refuses two packs that hold different files at one path
  local root=app/packs/$name/src/main/assets dest=app/packs/$name/src/main/assets/$name
  [ -d "$root" ] || { echo "play-packs: $root is missing (a link to /srv/vm/kestrel-build/play/packs/$name)" >&2; exit 1; }
  find "$root/" -mindepth 1 -delete
  mkdir "$dest"
  cp --reflink=auto -- "$@" "$dest/"
  echo "pack $name: $(du -sh --apparent-size "$dest/" | cut -f1) in $(ls "$dest" | wc -l) files"
}
fill debian_xfce "$xfce"/manifest.json "$xfce"/manifest.sig "$xfce"/chunk-*
fill debian_base "$base"/manifest.json "$base"/manifest.sig "$base"/chunk-*
fill windows "$win"

# ---- the list the Play wizard reads (the shape ImageIndex.parse reads); the base image carries the desktop sets
tmp=$(mktemp -d "${TMPDIR:-/tmp}/play-packs.XXXXXX"); trap 'rm -rf "$tmp"' EXIT
# (image-index.py reads manifests only, and skips links: a folder with a copy of each manifest does)
mkdir -p "$tmp/x/$(basename "$xfce")" "$tmp/b/$(basename "$base")"
cp "$xfce/manifest.json" "$tmp/x/$(basename "$xfce")/"
cp "$base/manifest.json" "$tmp/b/$(basename "$base")/"
python3 -I tools/image-index.py "$tmp/x" --play > "$tmp/x.json"
python3 -I tools/image-index.py "$tmp/b" --play --v2 > "$tmp/b.json"
mkdir -p app/src/play/assets
python3 -I - "$tmp/x.json" "$tmp/b.json" > app/src/play/assets/play-images.json <<'PY'
import json, sys
x, b = (json.load(open(p)) for p in sys.argv[1:3])
out = []
for e, pack in ((x[0], "debian_xfce"), (b[0], "debian_base")):
    e = dict(e); e.pop("dir", None); e.pop("name", None)
    e["url"] = "pack:" + pack
    if pack == "debian_xfce":
        # the desktop and its apps are in the image: nothing to install, nothing to choose
        e["desktops"] = {}; e.pop("desktopSets", None)
    out.append(e)
json.dump(out, sys.stdout, indent=1); print()
PY
echo "wrote app/src/play/assets/play-images.json"
