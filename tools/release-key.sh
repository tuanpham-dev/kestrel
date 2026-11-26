#!/usr/bin/env bash
# Creates the release signing key and the file the app's gradle build reads it from:
#   ~/.config/kestrel/release.jks                      RSA 4096, alias kestrel, valid 10000 days (PKCS12)
#   ~/.config/kestrel/release-signing.properties       KESTREL_RELEASE_STORE, KESTREL_RELEASE_STORE_PASSWORD,
#                                                      KESTREL_RELEASE_KEY_ALIAS, KESTREL_RELEASE_KEY_PASSWORD (mode 600)
# The password is random and is written only to the properties file. Refuses to overwrite either file: an app update
# must be signed with the same key, so keep a copy of both somewhere safe. The certificate's name is "CN=Kestrel"
# unless KESTREL_RELEASE_DNAME gives another.
# (tools/keys.sh is separate on purpose: it re-exports the tracked public keys of the catalog and image keys.)
set -euo pipefail
D=$HOME/.config/kestrel
STORE=$D/release.jks
PROPS=$D/release-signing.properties
for f in "$STORE" "$PROPS"; do
  [ -e "$f" ] && { echo "release-key: $f already exists; not overwriting it" >&2; exit 1; }
done
command -v keytool >/dev/null || { echo "release-key: keytool not found (it comes with the JDK: add \$JAVA_HOME/bin to PATH)" >&2; exit 1; }
mkdir -p "$D"; chmod 700 "$D"
umask 077
KESTREL_RELEASE_PW=$(head -c 32 /dev/urandom | base64 | tr -d '/+=\n')
export KESTREL_RELEASE_PW
keytool -genkeypair -keyalg RSA -keysize 4096 -validity 10000 -alias kestrel -storetype PKCS12 \
  -keystore "$STORE" -storepass:env KESTREL_RELEASE_PW -keypass:env KESTREL_RELEASE_PW \
  -dname "${KESTREL_RELEASE_DNAME:-CN=Kestrel}" >/dev/null
{
  echo "KESTREL_RELEASE_STORE=$STORE"
  echo "KESTREL_RELEASE_STORE_PASSWORD=$KESTREL_RELEASE_PW"
  echo "KESTREL_RELEASE_KEY_ALIAS=kestrel"
  echo "KESTREL_RELEASE_KEY_PASSWORD=$KESTREL_RELEASE_PW"
} > "$PROPS"
chmod 600 "$PROPS" "$STORE"
echo "release key: $STORE (alias kestrel), settings: $PROPS; keep a copy of both"
keytool -list -v -keystore "$STORE" -storepass:env KESTREL_RELEASE_PW -alias kestrel | grep -E 'SHA256:' | head -1
