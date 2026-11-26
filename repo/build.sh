#!/usr/bin/env bash
# Builds Kestrel's signed apt source into repo/out/ from the .deb files in build/out/.
#   deb [signed-by=/usr/share/keyrings/kestrel-archive.asc] <URL> trixie main
# Release is signed with the "Kestrel archive" key (~/.config/kestrel/gnupg, tools/keys.sh).
set -euo pipefail
cd "$(dirname "$0")/.."
O=repo/out; rm -rf "$O"; mkdir -p "$O/pool/main" "$O/dists/trixie/main/binary-arm64"
# the newest build of each Kestrel package (only these names are published and signed)
PACKAGES="kestrel-mesa kestrel-session"
for p in $PACKAGES; do
  f=$(ls -v build/out/${p}_*_arm64.deb 2>/dev/null | tail -1)
  [ -n "$f" ] || { echo "missing build/out/${p}_*_arm64.deb" >&2; exit 1; }
  cp "$f" "$O/pool/main/"
done
(cd "$O" && apt-ftparchive packages pool/main > dists/trixie/main/binary-arm64/Packages)
gzip -9kn "$O/dists/trixie/main/binary-arm64/Packages"
apt-ftparchive -o APT::FTPArchive::Release::Origin=Kestrel -o APT::FTPArchive::Release::Label=Kestrel \
  -o APT::FTPArchive::Release::Suite=trixie -o APT::FTPArchive::Release::Codename=trixie \
  -o APT::FTPArchive::Release::Architectures=arm64 -o APT::FTPArchive::Release::Components=main \
  -o APT::FTPArchive::Release::ValidTime=2592000 \
  release "$O/dists/trixie" > "$O/dists/trixie/Release"
export GNUPGHOME=$HOME/.config/kestrel/gnupg
gpg --batch --yes --local-user "Kestrel archive" --clearsign -o "$O/dists/trixie/InRelease" "$O/dists/trixie/Release"
cp repo/keys/kestrel-archive.asc "$O/kestrel-archive.asc"
echo "repo: $(ls $O/pool/main | tr '\n' ' ')"
