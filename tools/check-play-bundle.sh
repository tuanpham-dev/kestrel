#!/usr/bin/env bash
# Static checks of the Google Play variant and of the standard build it must leave unchanged.
#
#   tools/check-play-bundle.sh --standard APK BASELINE_APK
#       the standard APK against the published one (the baseline, e.g. 0.2.1's): the same permission, feature, service and
#       provider lists; the same entry list but for the ALLOWED_* patterns below; the same assets/magisk files; no Google
#       Play library and no Play class in the dex files; guest tools with no share/play and an https bundle address; and no
#       change to the files the standard build keeps (git diff).
#   tools/check-play-bundle.sh --play FILE
#       a Play APK or bundle (AAB): the application ID, none of the entries the Play app leaves out (accessibility
#       service, All files access, camera permission and service type), no Magisk module, no `magisk`, `KeyCaptureService`
#       or `key_capture` in the dex strings, no "Ubuntu, Fedora or Arch" screen text, nothing of the image server's address in any file (nested .tar.zst archives and
#       .zst pack files unpacked), a signing certificate that is not the release key's (release files only), and a size report
#       against Google Play's limits. An AAB is read through bundletool (BUNDLETOOL_JAR, else a jar in
#       /srv/vm/kestrel-build/bundletool/).
# Exit status 0 when every check passed.
set -uo pipefail
# the file arguments as absolute paths before the move to the project folder
args=(); for a in "$@"; do if [ -e "$a" ]; then a=$(realpath "$a"); fi; args+=("$a"); done
set -- "${args[@]}"
cd "$(dirname "$0")/.."
root=$PWD

# --- settings
APPLICATION_ID=app.kestrel.linux.play
RELEASE_CERT_PREFIX=a74838d6          # the release key's certificate fingerprint starts so (never on a Play file)
IMAGE_SERVER='https://github.com/tuanpham-dev/kestrel-images/'
# the size limits Google Play documents (compressed download size, bytes)
LIMIT_BASE=$((500 * 1000 * 1000)); LIMIT_PACK=$((1500 * 1000 * 1000)); LIMIT_TOTAL=$((4000 * 1000 * 1000))
# entries the standard APK may have beyond or without the baseline's (extended with an exact pattern and the reason):
# the baseline is a release build, the file under test may be a debug build, and the classes and resources of code
# that changed since the baseline carry their own names
ALLOWED_ENTRY_DIFF=(
    '^classes[0-9]*\.dex$'                       # the dex files are split by size
    '^META-INF/'                                 # signing files (the debug key's, or a different release key's)
    '^res/'                                      # a release build shortens resource paths, a debug build keeps them
    '^assets/catalog-keys/'                      # a debug build adds the catalog test key
    '^assets/(guest-tools|guest-mesa)\.tar\.zst$' # the guest tools bundle changes with the tree
    '^lib/[^/]+/libkestrel_venus_(server|render|probe)\.so$' # the Venus render server and probe (standard APK only: Play's baseline predates them)
)

fails=0
ok()   { printf 'ok    %s\n' "$*"; }
fail() { printf 'FAIL  %s\n' "$*"; fails=$((fails + 1)); }
note() { printf '      %s\n' "$*"; }
die()  { echo "check-play-bundle: $*" >&2; exit 2; }

# apksigner and keytool run on Java: JAVA_HOME's when `java` is not on the path
command -v java >/dev/null || { [ -x "${JAVA_HOME:-/nonexistent}/bin/java" ] && PATH=$JAVA_HOME/bin:$PATH; }
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/sdk}}
aapt2=$(command -v aapt2 || ls "$sdk"/build-tools/*/aapt2 2>/dev/null | sort -V | tail -1)
apksigner=$(command -v apksigner || ls "$sdk"/build-tools/*/apksigner 2>/dev/null | sort -V | tail -1)
[ -n "$aapt2" ] || die "aapt2 not found (set ANDROID_HOME)"
command -v zstd >/dev/null || die "zstd is needed"
command -v strings >/dev/null || die "strings is needed (binutils)"
command -v unzip >/dev/null || die "unzip is needed"
command -v python3 >/dev/null || die "python3 is needed"
tmp=$(mktemp -d "${TMPDIR:-/tmp}/check-play.XXXXXX")
trap 'rm -rf "$tmp"' EXIT

# --- manifest lists of an APK: the permission, feature, service and provider blocks of the binary manifest, sorted, one per line
manifest_lists() { # APK
    "$aapt2" dump xmltree --file AndroidManifest.xml "$1" 2>/dev/null | python3 -I -c '
import re, sys
tags = {"uses-permission": "permission", "uses-feature": "feature", "service": "service", "provider": "provider"}
res = {v: [] for v in tags.values()}
cur = None; curind = 0; buf = []
def flush():
    global cur, buf
    if cur: res[cur].append(" | ".join(buf))
    cur = None; buf = []
for l in sys.stdin.read().splitlines():
    m = re.match(r"(\s*)E: (\S+)", l)
    if m:
        ind = len(m.group(1))
        if cur and ind <= curind: flush()
        if not cur and m.group(2) in tags and ind >= 6: cur = tags[m.group(2)]; curind = ind
    if cur:
        t = re.sub(r" \(line=\d+\)", "", l); t = re.sub(r"\(0x[0-9a-f]+\)", "", t)
        t = re.sub(r"\(Raw: [^)]*\)", "", t).strip()
        buf.append(t)
flush()
for k in sorted(res):
    for b in sorted(res[k]): print(k + ": " + b)
'
}

# --- the dex strings of an APK or AAB (every classes*.dex, at any depth)
dex_strings() { # FILE OUTFILE
    local d=$tmp/dex.$RANDOM
    mkdir -p "$d"
    unzip -q -o "$1" '*.dex' -d "$d" 2>/dev/null
    if [ -z "$(find "$d" -name '*.dex' -print -quit)" ]; then rm -rf "$d"; fail "no .dex file could be extracted from $1"; return 1; fi
    find "$d" -name '*.dex' -print0 | xargs -0 -r strings -a > "$2" 2>/dev/null
    rm -rf "$d"
    if [ ! -s "$2" ]; then fail "the dex files of $1 gave no strings"; return 1; fi
}

entries() { unzip -Z1 "$1" | sort; } # FILE: the entry names

# --- standard
check_standard() {
    local apk=$1 base=$2
    [ -f "$apk" ] || die "no file $apk"; [ -f "$base" ] || die "no file $base"
    manifest_lists "$apk" > "$tmp/m.apk"; manifest_lists "$base" > "$tmp/m.base"
    if [ ! -s "$tmp/m.apk" ]; then fail "no manifest could be read from $apk"
    elif diff -u "$tmp/m.base" "$tmp/m.apk" > "$tmp/m.diff"; then ok "permission, feature, service and provider lists equal the baseline's ($(wc -l < "$tmp/m.apk") entries)"
    else fail "manifest lists differ from the baseline's"; sed -n '1,20p' "$tmp/m.diff" | cut -c1-200 | while IFS= read -r l; do note "$l"; done; fi

    entries "$apk" > "$tmp/e.apk"; entries "$base" > "$tmp/e.base"
    local d bad=0 line pat hit
    d=$(diff "$tmp/e.base" "$tmp/e.apk" | grep -E '^[<>] ' | sed 's/^[<>] //' | sort -u)
    while IFS= read -r line; do
        [ -n "$line" ] || continue
        hit=0
        for pat in "${ALLOWED_ENTRY_DIFF[@]}"; do [[ $line =~ $pat ]] && { hit=1; break; }; done
        [ "$hit" = 1 ] || { bad=$((bad + 1)); note "entry differs from the baseline: $line"; }
    done <<<"$d"
    [ "$bad" = 0 ] && ok "entry list equals the baseline's (except the allowed patterns)" || fail "$bad entries differ from the baseline's beyond the allow list"

    local f h1 h2 bm=0
    for f in $(grep '^assets/magisk/' "$tmp/e.base"); do
        h1=$(unzip -p "$base" "$f" | sha256sum); h2=$(unzip -p "$apk" "$f" 2>/dev/null | sha256sum)
        [ "$h1" = "$h2" ] || { bm=1; note "$f differs"; }
    done
    [ -n "$(grep '^assets/magisk/' "$tmp/e.base")" ] || bm=1
    [ "$bm" = 0 ] && ok "assets/magisk files have the baseline's SHA-256" || fail "assets/magisk files differ from the baseline's (or are missing)"

    if dex_strings "$apk" "$tmp/dex.strings"; then
        if grep -q -e 'com/google/android/play' -e 'com\.google\.android\.play' -e 'app/kestrel/linux/play/' "$tmp/dex.strings"; then
            fail "the dex files name a Google Play library or a Play class"; grep -e 'com/google/android/play' -e 'app/kestrel/linux/play/' "$tmp/dex.strings" | head -3 | while IFS= read -r l; do note "$l"; done
        else ok "no com.google.android.play and no app/kestrel/linux/play/ in the dex files"; fi
    fi

    local gt=$tmp/gt; mkdir -p "$gt"
    if unzip -p "$apk" assets/guest-tools.tar.zst 2>/dev/null | zstd -dc 2>/dev/null | tar -x -C "$gt" 2>/dev/null && [ -f "$gt/VERSION" ]; then
        if [ -e "$gt/share/play" ]; then fail "the guest tools hold share/play (the Play marker)"; else ok "the guest tools have no share/play"; fi
        if grep -q '^bundle-url	https://' "$gt/share/apps-builtin/windows-apps.app"; then ok "the Windows bundle address is https"
        else fail "the Windows bundle address is not https: $(grep '^bundle-url' "$gt/share/apps-builtin/windows-apps.app")"; fi
    else fail "the guest tools archive could not be unpacked from the APK"; fi

    local p
    for p in app/gradle.lockfile THIRD-PARTY-NOTICES.md licenses/generated fastlane/metadata/android; do
        if git diff --quiet -- "$p" && git diff --cached --quiet -- "$p"; then ok "no change to $p"; else fail "$p is changed"; fi
    done
}

# --- play
pack_size_report() { # FILE: sizes per module of an AAB (compressed entry sizes), against the limits
    python3 -I - "$1" "$LIMIT_BASE" "$LIMIT_PACK" "$LIMIT_TOTAL" <<'EOF'
import sys, zipfile
f, lb, lp, lt = sys.argv[1], *map(int, sys.argv[2:5])
z = zipfile.ZipFile(f)
mods = {}
for i in z.infolist():
    top = i.filename.split("/")[0]
    if top in ("BUNDLE-METADATA", "META-INF") or "/" not in i.filename: continue
    mods[top] = mods.get(top, 0) + i.compress_size
bad = 0
for m, s in sorted(mods.items()):
    lim = lb if m == "base" else lp
    flag = "" if s <= lim else "  OVER THE LIMIT"
    if flag: bad += 1
    print("      module %-14s %12.1f MB (limit %d MB)%s" % (m, s / 1e6, lim // 10**6, flag))
tot = sum(s for m, s in mods.items() if m == "base")
print("      base module counts toward the %d MB install limit: %.1f MB" % (lt // 10**6, tot / 1e6))
sys.exit(1 if bad else 0)
EOF
}

unpack_nested() { # DIR: every .tar.zst and .zst below it unpacked in place (three passes); returns 1 and names each archive that did not unpack
    local dir=$1 f pass x bad=0
    for pass in 1 2 3; do
        while IFS= read -r -d '' f; do
            case $f in
                *.tar.zst) x=${f%.tar.zst}.unpacked; mkdir -p "$x"
                    if ! zstd -dc "$f" 2>/dev/null | tar -x -C "$x" 2>/dev/null; then   # (pipefail: either failing counts)
                        note "could not unpack ${f#$dir/}"; bad=1
                    fi
                    rm -f "$f" ;;
                *.zst) if zstd -dc "$f" 2>/dev/null > "$f.out"; then :; else note "could not unpack ${f#$dir/}"; bad=1; rm -f "$f.out"; fi
                    mv "$f" "$f.packed" ;;
            esac
        done < <(find "$dir" -type f \( -name '*.tar.zst' -o -name '*.zst' \) -print0)
    done
    return $bad
}
scan_files_for_server() { # DIR: the image server's address in any file (names, relative to DIR)
    grep -r -a -l -F "$IMAGE_SERVER" "$1" 2>/dev/null | sed "s#^$1/##"
}

check_play() {
    local file=$1 kind=apk
    [ -f "$file" ] || die "no file $file"
    case $file in *.aab) kind=aab ;; esac
    local mf=$tmp/play.manifest
    if [ "$kind" = aab ]; then
        local jar=${BUNDLETOOL_JAR:-$(ls /srv/vm/kestrel-build/bundletool/bundletool*.jar 2>/dev/null | sort -V | tail -1)}
        [ -n "$jar" ] && [ -f "$jar" ] || die "an AAB is read through bundletool: set BUNDLETOOL_JAR (see tools/build-play-bundle.sh)"
        java -jar "$jar" dump manifest --bundle="$file" > "$mf" 2>/dev/null || die "bundletool could not read the manifest of $file"
        grep -q "package=\"$APPLICATION_ID\"" "$mf" && ok "application ID $APPLICATION_ID" || fail "the application ID is not $APPLICATION_ID"
        local bad
        for bad in 'android.permission.CAMERA' 'android.permission.FOREGROUND_SERVICE_CAMERA' 'android.permission.MANAGE_EXTERNAL_STORAGE' 'android.hardware.camera' 'KeyCaptureService' 'BIND_ACCESSIBILITY_SERVICE'; do
            if grep -q "$bad" "$mf"; then fail "the manifest has $bad"; else ok "the manifest has no $bad"; fi
        done
        if grep -q 'foregroundServiceType="[^"]*camera' "$mf"; then fail "a service has the camera type"; else ok "no service has the camera type"; fi
    else
        local id
        id=$("$aapt2" dump badging "$file" 2>/dev/null | sed -n "s/^package: name='\([^']*\)'.*/\1/p")
        [ "$id" = "$APPLICATION_ID" ] && ok "application ID $APPLICATION_ID" || fail "the application ID is '$id', not $APPLICATION_ID"
        manifest_lists "$file" > "$mf"
        local bad
        for bad in 'android.permission.CAMERA"' 'android.permission.FOREGROUND_SERVICE_CAMERA' 'android.permission.MANAGE_EXTERNAL_STORAGE' 'android.hardware.camera' 'KeyCaptureService' 'BIND_ACCESSIBILITY_SERVICE'; do
            if grep -q "$bad" "$mf"; then fail "the manifest has $bad"; else ok "the manifest has no ${bad%\"}"; fi
        done
        # the camera service type is the 0x40 bit of a foregroundServiceType of any service
        if python3 -I - "$mf" <<'EOF'
import re, sys
for l in open(sys.argv[1]):
    m = re.search(r"foregroundServiceType=(0x[0-9a-f]+)", l)
    if m and int(m.group(1), 16) & 0x40: sys.exit(1)
EOF
        then ok "no service has the camera type"; else fail "a service has the camera type"; fi
    fi

    local list=$tmp/play.entries; unzip -Z1 "$file" | sort > "$list"
    if grep -E -q '(^|/)assets/magisk/' "$list"; then fail "the file holds assets/magisk"; else ok "no assets/magisk"; fi
    if grep -E -q '(^|/)res/xml/key_capture' "$list"; then fail "the file holds a key_capture resource"; else ok "no key_capture resource file"; fi

    local w
    if dex_strings "$file" "$tmp/play.dex"; then
        for w in magisk KeyCaptureService key_capture; do
            if grep -q -i -- "$w" "$tmp/play.dex"; then fail "the dex strings hold '$w'"; grep -i -- "$w" "$tmp/play.dex" | head -2 | while IFS= read -r l; do note "$(printf %s "$l" | cut -c1-160)"; done
            else ok "no '$w' in the dex strings"; fi
        done
        # words of the standard build's own screens (Home's "Add another system" line): none of them in a Play file
        if grep -q -E 'Ubuntu, Fedora or Arch' "$tmp/play.dex"; then fail "the dex strings name Ubuntu, Fedora or Arch Linux in a screen's text"
        else ok "no 'Ubuntu, Fedora or Arch' screen text in the dex strings"; fi
        if grep -q -F -- "${IMAGE_SERVER%/}" "$tmp/play.dex" || grep -q 'kestrel-images' "$tmp/play.dex"; then fail "the dex strings name the image server"; else ok "no image server address in the dex strings"; fi
    fi

    local x=$tmp/unz; mkdir -p "$x"
    local unpacked=1
    if ! unzip -q -o "$file" -d "$x" 2>/dev/null; then fail "$file could not be unzipped"; unpacked=0
    elif [ -z "$(find "$x" -type f -print -quit)" ]; then fail "unzipping $file gave no files"; unpacked=0
    elif ! unpack_nested "$x"; then fail "a nested archive could not be unpacked"; unpacked=0; fi
    local hits; hits=$(scan_files_for_server "$x")
    if [ "$unpacked" = 0 ]; then :
    elif [ -z "$hits" ]; then ok "no occurrence of the image server's address in any file (nested archives unpacked)"
    else fail "the image server's address is in: $(echo "$hits" | head -5 | tr '\n' ' ')"; fi

    # signing: a Play file is never signed with the release key; a debug file carries the debug key and is not checked
    local debuggable=0
    if [ "$kind" = apk ]; then "$aapt2" dump badging "$file" 2>/dev/null | grep -q '^application-debuggable' && debuggable=1
    else grep -q 'android:debuggable="true"' "$mf" && debuggable=1; fi
    if [ "$debuggable" = 1 ]; then note "debug file: the signing certificate is not checked"
    else
        local cert=
        if [ "$kind" = apk ] && [ -n "$apksigner" ]; then
            cert=$("$apksigner" verify --print-certs "$file" 2>/dev/null | sed -n 's/^.*certificate SHA-256 digest: //p' | head -1)
        elif command -v keytool >/dev/null; then
            cert=$(keytool -printcert -jarfile "$file" 2>/dev/null | sed -n 's/^[[:space:]]*SHA256: *//p' | head -1 | tr -d ':' | tr 'A-F' 'a-f')
        fi
        if [ -z "$cert" ]; then fail "no signing certificate could be read from the release file"
        elif [[ $cert == $RELEASE_CERT_PREFIX* ]]; then fail "the file is signed with the release key ($RELEASE_CERT_PREFIX...)"
        else ok "signing certificate $cert is not the release key's"; fi
    fi

    # sizes
    local size; size=$(stat -c %s "$file")
    printf '      %s: %s MB\n' "$(basename "$file")" "$(awk -v s="$size" 'BEGIN { printf "%.1f", s / 1e6 }')"
    if [ "$kind" = aab ]; then
        if pack_size_report "$file"; then ok "every module is inside Google Play's size limits"; else fail "a module is over Google Play's size limit"; fi
    else
        if [ "$size" -le "$LIMIT_BASE" ]; then ok "the APK is inside the base module limit ($((LIMIT_BASE / 1000000)) MB)"; else fail "the APK is over the base module limit"; fi
    fi
}

# --- main
case ${1:-} in
    --standard) [ $# = 3 ] || die "usage: --standard APK BASELINE_APK"; check_standard "$2" "$3" ;;
    --play) [ $# = 2 ] || die "usage: --play FILE"; check_play "$2" ;;
    *) die "usage: check-play-bundle.sh --standard APK BASELINE_APK | --play FILE" ;;
esac
if [ "$fails" = 0 ]; then echo "all checks passed"; exit 0; fi
echo "$fails check(s) FAILED"; exit 1
