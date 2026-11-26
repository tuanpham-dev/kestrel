#!/usr/bin/env bash
# Publishes the newest image of each distribution in rootfs/out as GitHub releases of the image
# repository, then the installer's list as the `index` release:
#   https://github.com/$REPO/releases/download/index/index-2.json
# The images have no desktop: the app installs the chosen desktop and apps after creating the
# system. Their list is index-2.json, read only by the app build that does this; the existing
# index.json (the last XFCE images, read by released apps) is left exactly as it is.
# A release per image, named after it (its manifest, signature and chunks); an image already
# published is left as it is. Needs gh, logged in with write access to $REPO.
#   tools/publish-images.sh [--repo OWNER/NAME] [--index-only]
# --index-only regenerates and uploads just index-2.json (no image checks or uploads).
set -euo pipefail
cd "$(dirname "$0")/.."
REPO=tuanpham-dev/kestrel-images
ONLY=0
while [ $# -gt 0 ]; do case "$1" in --repo) REPO=$2; shift;; --index-only) ONLY=1;; esac; shift; done
URL="https://github.com/$REPO/releases/download/{name}/"
INDEX=$(mktemp -d)
python3 -I tools/image-index.py rootfs/out --v2 --url "$URL" > "$INDEX/index-2.json"
for name in $([ "$ONLY" = 1 ] || python3 -I -c 'import json,sys; [print(e["name"]) for e in json.load(open(sys.argv[1]))]' "$INDEX/index-2.json"); do
  d=rootfs/out/$name
  # only a signed, complete image goes out
  openssl pkeyutl -verify -rawin -pubin -inkey rootfs/keys/image-signing.pub -in "$d/manifest.json" -sigfile "$d/manifest.sig" >/dev/null
  if gh release view "$name" --repo "$REPO" >/dev/null 2>&1; then echo "$name: already published"; continue; fi
  distro=$(python3 -I -c 'import json,sys; print(json.load(open(sys.argv[1]))["distro"])' "$d/manifest.json")
  gh release create "$name" --repo "$REPO" --title "$name" --notes "Kestrel image: $distro without a desktop. Create it from Kestrel's app, which then installs the desktop and apps you choose; the manifest is signed with Kestrel's image key." \
    "$d/manifest.json" "$d/manifest.sig" "$d"/chunk-*.part
  echo "$name: published"
done
# the list: one release that is replaced in place
if gh release view index --repo "$REPO" >/dev/null 2>&1; then
  gh release upload index "$INDEX/index-2.json" --repo "$REPO" --clobber
else
  gh release create index "$INDEX/index-2.json" --repo "$REPO" --title "Image index" --notes "The lists of images Kestrel's installer offers: index.json (the last XFCE images, for released apps) and index-2.json (images without a desktop)."
fi
rm -rf "$INDEX"
echo "index: https://github.com/$REPO/releases/download/index/index-2.json"
