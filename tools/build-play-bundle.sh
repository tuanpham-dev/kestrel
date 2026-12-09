#!/usr/bin/env bash
# Builds the Google Play app bundle, checks it and says how to try it on a device:
#   tools/build-play-bundle.sh
# Needs the environment of a normal build (JDK, gradle, Android SDK and NDK on the path or in the variables, see
# tools/doctor.sh), the upload key (tools/play-upload-key.sh makes it; the KESTREL_PLAY_UPLOAD_* variables replace the file
# ~/.config/kestrel/play-upload-signing.properties), the three packs' images and the Windows bundle (tools/play-packs.sh
# says what is missing) and bundletool on the build disk. Steps: the native-library import check and the third-party
# notices check (what app/build-native.sh checks), tools/play-packs.sh, gradle bundleRelease, the copy to
# /srv/vm/kestrel-build/play/kestrel-play-<versionName>-<versionCode>.aab, tools/check-play-bundle.sh --play on it.
# Raise versionCode in app/play-version.properties before every upload.
# Tests only: KESTREL_PLAY_TEST=1 (a throwaway upload key) names the file kestrel-play-TESTKEY-<versionName>-<versionCode>.aab;
# such a bundle must never be uploaded.
set -euo pipefail
cd "$(dirname "$0")/.."
OUT=/srv/vm/kestrel-build/play
BT_DIR=/srv/vm/kestrel-build/bundletool
BT_JAR=$BT_DIR/bundletool-all-1.18.3.jar
BT_SHA256=a099cfa1543f55593bc2ed16a70a7c67fe54b1747bb7301f37fdfd6d91028e29   # bundletool 1.18.3, github.com/google/bundletool
TMPD=/srv/vm/kestrel-build/tmp
die() { echo "build-play-bundle: $*" >&2; exit 1; }

export KESTREL_PLAY=1 KESTREL_PRIVATE=0

# the upload key's settings: the four variables, or else the properties file (the build reads them the same way)
props=$HOME/.config/kestrel/play-upload-signing.properties
for k in KESTREL_PLAY_UPLOAD_STORE KESTREL_PLAY_UPLOAD_STORE_PASSWORD KESTREL_PLAY_UPLOAD_KEY_ALIAS KESTREL_PLAY_UPLOAD_KEY_PASSWORD; do
  [ -n "${!k:-}" ] && continue
  { [ -f "$props" ] && grep -q "^$k=." "$props"; } ||
    die "the upload key's settings are missing ($k): run tools/play-upload-key.sh once, or set the KESTREL_PLAY_UPLOAD_* variables"
done
command -v gradle >/dev/null && command -v java >/dev/null || die "gradle and java are needed (source the build environment)"
[ -f "$BT_JAR" ] || die "bundletool is missing: $BT_JAR (1.18.3, from github.com/google/bundletool/releases)"
[ "$(sha256sum "$BT_JAR" | cut -d' ' -f1)" = "$BT_SHA256" ] || die "$BT_JAR does not match the pinned SHA-256 $BT_SHA256"
mkdir -p "$OUT" "$TMPD"
export BUNDLETOOL_JAR=$BT_JAR

echo "== checks"
tools/check-native-imports.sh
tools/gen-notices.py --check
echo "== packs"
tools/play-packs.sh

echo "== gradle bundleRelease"
# the ~800 MB bundle needs more heap than gradle.properties gives for signing it
(cd app && gradle -Dorg.gradle.jvmargs="-Xmx6g -Dfile.encoding=UTF-8" bundleRelease)

name=$(sed -n 's/^ *versionName = "\(.*\)"$/\1/p' app/build.gradle.kts | head -1)
code=$(sed -n 's/^versionCode=\([0-9]*\)$/\1/p' app/play-version.properties | head -1)
[ -n "$name" ] && [ -n "$code" ] || die "cannot read versionName from app/build.gradle.kts or versionCode from app/play-version.properties"
built=$(ls -t app/build-play/outputs/bundle/release/*.aab 2>/dev/null | head -1)
[ -n "$built" ] || die "gradle left no bundle in app/build-play/outputs/bundle/release"
aab=$OUT/kestrel-play-$name-$code.aab
[ "${KESTREL_PLAY_TEST:-}" = 1 ] && aab=$OUT/kestrel-play-TESTKEY-$name-$code.aab
cp "$built" "$aab"
echo "bundle: $aab ($(du -h "$aab" | cut -f1))"

echo "== check"
# bundletool unpacks into its temporary folder (/tmp is a small tmpfs)
TMPDIR=$TMPD JAVA_TOOL_OPTIONS="-Djava.io.tmpdir=$TMPD" tools/check-play-bundle.sh --play "$aab"

cat <<MSG

Bundle: $aab
Try it on a device with bundletool's local testing (the packs come from the device's storage, not from Play):
  java -Djava.io.tmpdir=$TMPD -jar $BT_JAR build-apks --bundle=$aab --output=${aab%.aab}.apks --local-testing --overwrite \\
       --ks=<upload keystore> --ks-key-alias=<alias>
  adb uninstall app.kestrel.linux.play      # a build signed by another key cannot be installed over it
  java -Djava.io.tmpdir=$TMPD -jar $BT_JAR install-apks --apks=${aab%.aab}.apks
(without --ks bundletool signs the test APKs with its debug key). Upload the .aab itself in Play Console, never the .apks.
MSG
