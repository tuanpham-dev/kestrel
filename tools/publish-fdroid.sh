#!/usr/bin/env bash
# Adds a release to Kestrel's own F-Droid repository and publishes it (https://tuanpham-dev.github.io/kestrel-fdroid/repo).
#   tools/publish-fdroid.sh vX.Y.Z
# Takes the release's kestrel-release.apk from GitHub, the store metadata from fastlane/metadata/android, rebuilds and signs the
# repository index with fdroidserver, and replaces the single commit of tuanpham-dev/kestrel-fdroid with the repo folder
# (so its history never grows with old APKs; fdroidserver keeps the newest versions, archive_older in the config).
# Needs: fdroidserver (FDROID, default the virtualenv below), the repository's config and signing key in
# ~/.config/kestrel/fdroid (config.yml, keystore.p12; never published), JAVA_HOME, ANDROID_HOME, gh with write access.
#   FDROID_WORK  working folder (default /srv/vm/kestrel-build/fdroid): repo/, metadata/, a link to the config
set -euo pipefail
cd "$(dirname "$0")/.."
TAG=${1:?usage: tools/publish-fdroid.sh vX.Y.Z}
W=${FDROID_WORK:-/srv/vm/kestrel-build/fdroid}
FDROID=${FDROID:-/srv/vm/kestrel-build/fdroid-venv/bin/fdroid}
CONF=$HOME/.config/kestrel/fdroid
REPO=tuanpham-dev/kestrel-fdroid
[ -f "$CONF/config.yml" ] && [ -f "$CONF/keystore.p12" ] || { echo "no repository config or key in $CONF" >&2; exit 1; }
[ -x "$FDROID" ] || { echo "fdroidserver not found at $FDROID" >&2; exit 1; }
: "${JAVA_HOME:?set JAVA_HOME}" "${ANDROID_HOME:?set ANDROID_HOME}"
export PATH="$JAVA_HOME/bin:$PATH"

mkdir -p "$W/repo" "$W/metadata/app.kestrel.linux"
[ -e "$W/config.yml" ] || ln -s "$CONF/config.yml" "$W/config.yml"
# the store metadata as the app's localized metadata; the repo icon kept outside repo/icons (fdroid update clears it)
rm -rf "$W/metadata/app.kestrel.linux/en-US"
cp -r fastlane/metadata/android/en-US "$W/metadata/app.kestrel.linux/en-US"
cp fastlane/metadata/android/en-US/images/icon.png "$W/repo-icon.png"

# the release's APK, named by its version code
tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
gh release download "$TAG" -R tuanpham-dev/kestrel -p kestrel-release.apk -p kestrel-release.apk.sha256 -D "$tmp"
(cd "$tmp" && sha256sum -c kestrel-release.apk.sha256)
aapt2=$(ls -d "$ANDROID_HOME"/build-tools/*/aapt2 | sort -V | tail -n 1)
code=$("$aapt2" dump badging "$tmp/kestrel-release.apk" | sed -n "s/.*versionCode='\([0-9]*\)'.*/\1/p" | head -n 1)
[ -n "$code" ] || { echo "no versionCode in the APK" >&2; exit 1; }
cp "$tmp/kestrel-release.apk" "$W/repo/app.kestrel.linux_$code.apk"

(cd "$W" && "$FDROID" update)

# what is published: the repo folder without fdroidserver's run logs (they hold this computer's paths)
pub="$tmp/publish"; mkdir -p "$pub"
cp -r "$W/repo" "$pub/repo"; rm -rf "$pub/repo/status"
touch "$pub/.nojekyll"
fp=$(keytool -list -v -keystore "$CONF/keystore.p12" -storepass "$(sed -n 's/^keystorepass: *//p' "$CONF/config.yml" | tr -d "'\"")" 2>/dev/null \
    | sed -n 's/.*SHA256: *//p' | head -n 1 | tr -d ':')
cat > "$pub/README.md" <<EOF
# Kestrel F-Droid repository

Kestrel's own F-Droid repository: the [Kestrel](https://github.com/tuanpham-dev/kestrel) app, a full Linux desktop on
Android without root, signed by its developer. This branch is generated from Kestrel's releases and is replaced with
each update.

Add it in F-Droid, Neo Store, Droid-ify or any other F-Droid client:

    https://tuanpham-dev.github.io/kestrel-fdroid/repo?fingerprint=$fp

Repository signing key fingerprint (SHA-256): \`$fp\`
EOF
printf '%s\n' '<!doctype html><meta charset="utf-8"><title>Kestrel F-Droid repository</title><meta http-equiv="refresh" content="0; url=repo/index.html"><a href="repo/index.html">Kestrel F-Droid repository</a>' > "$pub/index.html"
if [ -x private/tools/leak-check.sh ]; then
    # the APK's own matches (Mesa's game list, PGP key lines) are expected; everything else must be clean
    out=$(private/tools/leak-check.sh tree "$pub" 2>&1 || true)
    bad=$(printf '%s\n' "$out" | grep -E '^(personal|share|plan|keys) ' | grep -v '\.apk/' | grep -v 'index\.html:.*[0-9A-F][0-9A-F] [0-9A-F][0-9A-F] ' | grep -v 'entry\.jar/META-INF' || true)
    [ -z "$bad" ] || { printf '%s\n' "$bad" >&2; echo "leak check failed; nothing published" >&2; exit 1; }
fi

git -C "$pub" init -q -b main
git -C "$pub" add -A
git -C "$pub" -c user.name="$(git config user.name)" -c user.email="$(git config user.email)" commit -q -m "F-Droid repository: Kestrel ${TAG#v}"
git -C "$pub" push -q -f "https://github.com/$REPO.git" main
echo "published $TAG (versionCode $code) to https://tuanpham-dev.github.io/kestrel-fdroid/repo"
