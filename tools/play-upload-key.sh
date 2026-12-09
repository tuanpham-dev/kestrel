#!/usr/bin/env bash
# Creates the Google Play upload key and the file the Play build reads it from:
#   ~/.config/kestrel/play-upload.jks                    RSA 4096, alias kestrel-upload, valid 10000 days (PKCS12)
#   ~/.config/kestrel/play-upload-signing.properties     KESTREL_PLAY_UPLOAD_STORE, KESTREL_PLAY_UPLOAD_STORE_PASSWORD,
#                                                        KESTREL_PLAY_UPLOAD_KEY_ALIAS, KESTREL_PLAY_UPLOAD_KEY_PASSWORD (mode 600)
# The owner types the password (twice, not echoed); keytool is handed it through the environment, never on a command line.
# It is a different key from the release key (tools/release-key.sh): Play signs the app users receive with its own app
# signing key, and this one only proves that an upload comes from you. Refuses to overwrite either file. Keep a copy of the
# whole folder (~/.config/kestrel) somewhere safe: losing the upload key means asking Google to reset it. The certificate's
# name is "CN=Kestrel Play upload" unless KESTREL_PLAY_UPLOAD_DNAME gives another.
#   tools/play-upload-key.sh
# (Tests only: KESTREL_PLAY_UPLOAD_TEST_PASSWORD supplies the password instead of the prompt.)
set -euo pipefail
D=$HOME/.config/kestrel
STORE=$D/play-upload.jks
PROPS=$D/play-upload-signing.properties
ALIAS=kestrel-upload
for f in "$STORE" "$PROPS"; do
  [ -e "$f" ] && { echo "play-upload-key: $f already exists; not overwriting it" >&2; exit 1; }
done
command -v keytool >/dev/null || { echo "play-upload-key: keytool not found (it comes with the JDK: add \$JAVA_HOME/bin to PATH)" >&2; exit 1; }

if [ -n "${KESTREL_PLAY_UPLOAD_TEST_PASSWORD:-}" ]; then
  pw=$KESTREL_PLAY_UPLOAD_TEST_PASSWORD
else
  [ -t 0 ] || { echo "play-upload-key: run it in a terminal: it asks for the password" >&2; exit 1; }
  read -rsp "Upload key password (at least 8 characters): " pw; echo >&2
  read -rsp "Again: " pw2; echo >&2
  [ "$pw" = "$pw2" ] || { echo "play-upload-key: the two passwords differ" >&2; exit 1; }
  unset pw2
fi
[ "${#pw}" -ge 8 ] || { echo "play-upload-key: the password needs at least 8 characters" >&2; exit 1; }
case "$pw" in
  *[![:graph:]]*) echo "play-upload-key: use printable characters without spaces in the password" >&2; exit 1 ;;
esac

mkdir -p "$D"; chmod 700 "$D"
umask 077
KESTREL_PLAY_UPLOAD_PW=$pw
export KESTREL_PLAY_UPLOAD_PW
unset pw
keytool -genkeypair -keyalg RSA -keysize 4096 -validity 10000 -alias "$ALIAS" -storetype PKCS12 \
  -keystore "$STORE" -storepass:env KESTREL_PLAY_UPLOAD_PW -keypass:env KESTREL_PLAY_UPLOAD_PW \
  -dname "${KESTREL_PLAY_UPLOAD_DNAME:-CN=Kestrel Play upload}" >/dev/null
# a .properties value treats a backslash as an escape
esc=${KESTREL_PLAY_UPLOAD_PW//\\/\\\\}
{
  echo "KESTREL_PLAY_UPLOAD_STORE=$STORE"
  echo "KESTREL_PLAY_UPLOAD_STORE_PASSWORD=$esc"
  echo "KESTREL_PLAY_UPLOAD_KEY_ALIAS=$ALIAS"
  echo "KESTREL_PLAY_UPLOAD_KEY_PASSWORD=$esc"
} > "$PROPS"
chmod 600 "$PROPS" "$STORE"
echo "Play upload key: $STORE (alias $ALIAS), settings: $PROPS"
keytool -list -v -keystore "$STORE" -storepass:env KESTREL_PLAY_UPLOAD_PW -alias "$ALIAS" | grep -E 'SHA256:' | head -1
echo "Back up the whole folder $D now (the key file and the settings file, on media that is not this computer):"
echo "the upload key cannot be recreated; Google has to reset it if it is lost."
