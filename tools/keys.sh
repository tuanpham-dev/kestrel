#!/usr/bin/env bash
# Creates Kestrel's signing keys once, outside the repository, and exports the public halves.
#   ~/.config/kestrel/image-signing.key   Ed25519 (openssl) - signs image manifests
#   ~/.config/kestrel/gnupg/              OpenPGP key "Kestrel archive" - signs the apt source
#   ~/.config/kestrel/catalog-signing.key  Ed25519 - signs the app catalog (tools/catalog.sh build)
#   ~/.config/kestrel/catalog-test.key     Ed25519 - signs test catalogs (catalog.sh build --test); debug builds only
# Public keys: rootfs/keys/catalog-signing.pub, rootfs/keys/catalog-test.pub, rootfs/keys/image-signing.pub, repo/keys/kestrel-archive.asc (committed).
set -euo pipefail
cd "$(dirname "$0")/.."
K=$HOME/.config/kestrel; mkdir -p "$K"; chmod 700 "$K"
if [ ! -f "$K/image-signing.key" ]; then
  openssl genpkey -algorithm ed25519 -out "$K/image-signing.key"; chmod 600 "$K/image-signing.key"
fi
openssl pkey -in "$K/image-signing.key" -pubout -out rootfs/keys/image-signing.pub
for n in catalog-signing catalog-test; do
  if [ ! -f "$K/$n.key" ]; then
    openssl genpkey -algorithm ed25519 -out "$K/$n.key"; chmod 600 "$K/$n.key"
  fi
  openssl pkey -in "$K/$n.key" -pubout -out rootfs/keys/$n.pub
done
export GNUPGHOME=$K/gnupg; mkdir -p "$GNUPGHOME"; chmod 700 "$GNUPGHOME"
if ! gpg --batch --list-secret-keys "Kestrel archive" >/dev/null 2>&1; then
  gpg --batch --pinentry-mode loopback --passphrase '' --quick-gen-key "Kestrel archive <archive@kestrel.invalid>" ed25519 sign never
fi
gpg --batch --armor --export "Kestrel archive" > repo/keys/kestrel-archive.asc
echo "keys ready: $(openssl pkey -pubin -in rootfs/keys/image-signing.pub -outform DER | sha256sum | cut -c1-16) (image), $(gpg --batch --with-colons --list-keys 'Kestrel archive' | awk -F: '/^fpr/{print $10; exit}') (archive), $(openssl pkey -pubin -in rootfs/keys/catalog-signing.pub -outform DER | sha256sum | cut -c1-16) (catalog), $(openssl pkey -pubin -in rootfs/keys/catalog-test.pub -outform DER | sha256sum | cut -c1-16) (catalog test)"
