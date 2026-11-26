#!/usr/bin/env bash
# Publishes Kestrel's apt source (kestrel-session, kestrel-mesa: the newest build of each in
# build/out) as the `apt` release of the image repository, in the flat repository layout apt
# reads from one directory, which is what a release's files are:
#   deb [signed-by=/usr/share/keyrings/kestrel-archive.asc] https://github.com/$REPO/releases/download/apt/ ./
# InRelease is signed with the "Kestrel archive" key (~/.config/kestrel/gnupg, tools/keys.sh).
# The release's files are replaced as a whole (old packages go). Needs gh with write access.
#   tools/publish-apt.sh [--repo OWNER/NAME]
set -euo pipefail
cd "$(dirname "$0")/.."
REPO=tuanpham-dev/kestrel-images
while [ $# -gt 0 ]; do case "$1" in --repo) REPO=$2; shift;; esac; shift; done
D=build/apt-flat
rm -rf "$D"; mkdir -p "$D"
for p in kestrel-mesa kestrel-session; do
  f=$(ls -v build/out/${p}_*_arm64.deb 2>/dev/null | tail -1)
  [ -n "$f" ] || { echo "missing build/out/${p}_*_arm64.deb" >&2; exit 1; }
  cp "$f" "$D/"
done
(cd "$D" && apt-ftparchive packages . > Packages && gzip -9kn Packages \
  && apt-ftparchive -o APT::FTPArchive::Release::Origin=Kestrel -o APT::FTPArchive::Release::Label=Kestrel \
       -o APT::FTPArchive::Release::Architectures=arm64 release . > Release)
GNUPGHOME=$HOME/.config/kestrel/gnupg gpg --batch --yes --local-user "Kestrel archive" --clearsign -o "$D/InRelease" "$D/Release"
GNUPGHOME=$HOME/.config/kestrel/gnupg gpg --batch -q --verify "$D/InRelease" 2>/dev/null || { echo "InRelease does not verify" >&2; exit 1; }
if gh release view apt --repo "$REPO" >/dev/null 2>&1; then
  # in the order that keeps the source whole for an apt reading it meanwhile: the packages first,
  # then the lists naming them, InRelease last of all; then the old files go (a package left
  # from an older build would stay listed nowhere but downloadable)
  old=$(gh release view apt --repo "$REPO" --json assets --jq '.assets[].name')
  gh release upload apt "$D"/*.deb --repo "$REPO" --clobber
  gh release upload apt "$D/Packages" "$D/Packages.gz" "$D/Release" --repo "$REPO" --clobber
  gh release upload apt "$D/InRelease" --repo "$REPO" --clobber
  for a in $old; do
    [ -e "$D/$a" ] || gh release delete-asset apt "$a" --repo "$REPO" --yes
  done
else
  gh release create apt "$D"/* --repo "$REPO" --title "Kestrel apt source" \
    --notes "Kestrel's Debian and Ubuntu packages (kestrel-session, kestrel-mesa) as a flat apt repository, signed with the Kestrel archive key. Kestrel's images use it as: deb https://github.com/$REPO/releases/download/apt/ ./"
fi
echo "apt: https://github.com/$REPO/releases/download/apt/ ($(ls "$D"/*.deb | xargs -n1 basename | tr '\n' ' '))"
