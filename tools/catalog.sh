#!/usr/bin/env bash
# The app catalog's serial, content check and bundle.
#   tools/catalog.sh bump  [--dir DIR]     serial + 1 and the content hash, written to DIR/SERIAL
#   tools/catalog.sh rehash [--dir DIR]    the content hash written to DIR/SERIAL again, the serial kept (a staged copy changed for the
#                                          Google Play variant: tools/build-guest-tools.sh)
#   tools/catalog.sh check [--play] [--dir DIR]  exit 1 with the reason when the content differs from the hash in SERIAL
#   tools/catalog.sh apphash ID [--dir DIR]  sha256 over the files of one app (its definition, the script holding its
#                                          vendor repository steps, its own script, their key files, flags.sh)
#   tools/catalog.sh build [--test] [--overlay DIR]... [--serial N] [--fault KIND] [--bundle-file FILE [--bundle-version V]] [--out DIR]
#                                          a signed bundle and description in build/catalog/ (see "build" below)
#   tools/catalog.sh log [-s SERIAL]       the app's catalog log (files/logs/catalog.log) of the connected debug build
#   tools/catalog.sh check-now [-s SERIAL] [--url URL]
#                                          debug builds: makes the app check at once; --url writes the address override file first
#                                          (an empty URL clears it; the default server is the real one, so a test sets one)
# DIR defaults to the project's catalog, guest/tools/share/apps. SERIAL: line 1 the serial, line 2 the content hash
# (sha256 over the sorted lines "sha256  path" of every file except SERIAL and, in a staged build, MANIFEST).
# check and build also check the values of an entry that carries a bundle (bundle-version, bundle-file, bundle-size,
# bundle-unpacked, bundle-sha256, bundle-url, all six or none; see bundle_check), and build without --test refuses bundle values
# that differ from windows/package.lock (the file tools/publish-windows.sh uploads).
set -euo pipefail
export LC_ALL=C
root=$(cd "$(dirname "$0")/.." && pwd)
# (KESTREL_CATALOG_SRC: build from another folder, a scratch copy of the catalog: tools/publish-catalog.sh does)
CATDIR=${KESTREL_CATALOG_SRC:-$root/guest/tools/share/apps}

die() { echo "catalog.sh: $*" >&2; exit 1; }

content_hash() { # DIR: the content hash of a catalog folder
    (cd "$1" && find . -type f ! -path ./SERIAL ! -path ./MANIFEST -print0 | sort -z | xargs -0 -r sha256sum | sed 's# \./# #' | sort -k2 | sha256sum | cut -d' ' -f1)
}

# the lines "sha256  path" of the given files (paths relative to DIR), sorted and unique
files_hash() { # DIR FILE...
    local d=$1 f; shift
    # (every file is checked before the pipeline: a die inside it would only end its subshell)
    for f in "$@"; do [ -f "$d/$f" ] || die "$f is missing from $d"; done
    (cd "$d" && printf '%s\n' "$@" | sort -u | xargs -d '\n' sha256sum | sha256sum | cut -d' ' -f1)
}

# --- bundle values
BUNDLE_KEYS="bundle-version bundle-file bundle-size bundle-unpacked bundle-sha256 bundle-url"
LOCK=${KESTREL_WINDOWS_LOCK:-$root/windows/package.lock}   # (the override: the tests of tools/test-catalog.sh)
app_value() { # FILE KEY: the value of an undotted key (empty when absent)
    awk -F '\t' -v k="$2" '/^#/ { next } $1 == k { v = $2 } END { print v }' "$1"
}
# the values of every entry that carries a bundle: the six keys together, none per distribution, each of the form kestrel-app
# accepts (a file name without "/", a version of letters, digits, "." and "-", 64 hex digits, numbers without a leading zero, an
# https address; a test catalog may also name this computer, http://127.0.0.1), the entry's installed path is its folder's VERSION,
# and it needs engine level 2 or higher
bundle_check() { # DIR [test]
    local f k v n id
    for f in "$1"/*.app; do
        [ -f "$f" ] || continue
        id=$(basename "$f" .app)
        if awk -F '\t' '/^#/ { next } $1 ~ /^(bundle-(version|file|size|unpacked|sha256|url)|about)\./ { f = 1 } END { exit !f }' "$f"; then
            die "$id.app: the bundle keys and about are the same on every distribution (no .<distribution>)"
        fi
        n=0
        for k in $BUNDLE_KEYS; do [ -z "$(app_value "$f" "$k")" ] || n=$((n + 1)); done
        [ "$n" = 0 ] && continue
        [ "$n" = 6 ] || die "$id.app: a bundle needs all of $BUNDLE_KEYS"
        v=$(app_value "$f" bundle-file)
        [[ $v =~ ^[A-Za-z0-9._-]+$ && $v != . && $v != .. ]] || die "$id.app: bundle-file '$v' is not a plain file name"
        v=$(app_value "$f" bundle-version)
        [[ $v =~ ^[0-9A-Za-z.-]+$ ]] || die "$id.app: bundle-version '$v' has other characters than letters, digits, . and -"
        v=$(app_value "$f" bundle-sha256)
        [[ $v =~ ^[0-9a-f]{64}$ ]] || die "$id.app: bundle-sha256 is not 64 hex digits (lower case)"
        # (no leading zero: the shell reads such a number as octal)
        for k in bundle-size bundle-unpacked; do
            v=$(app_value "$f" "$k")
            [[ $v =~ ^(0|[1-9][0-9]*)$ ]] || die "$id.app: $k '$v' is not a number"
        done
        # engine level 1 decides by "needs" alone whether it lists an entry: a bundle must never reach a program that cannot install it
        v=$(app_value "$f" needs)
        [[ $v =~ ^[1-9][0-9]*$ ]] && [ "$v" -ge 2 ] || die "$id.app: a bundle entry needs \"needs 2\" or higher, not '$v'"
        v=$(app_value "$f" bundle-url)
        if [[ $v =~ ^https://[^/]+ ]]; then :
        elif [ "${2:-}" = play ] && [[ $v =~ ^pack:[A-Za-z0-9_]+$ ]]; then :
        elif [ "${2:-}" = test ] && [[ $v =~ ^http://127\.0\.0\.1(:[0-9]+)?(/|$) ]]; then :
        else die "$id.app: bundle-url '$v' must start with https://"; fi
        v=$(app_value "$f" installed)
        [[ $v =~ ^/opt/kestrel-[a-z0-9-]+/VERSION$ ]] || die "$id.app: a bundle's installed path must be /opt/kestrel-NAME/VERSION, not '$v'"
    done
}
# the bundle values equal windows/package.lock's (a catalog that is published names exactly the published file)
bundle_lock() { # DIR
    local f v want k
    for f in "$1"/*.app; do
        [ -f "$f" ] || continue
        [ -n "$(app_value "$f" bundle-file)" ] || continue
        [ -f "$LOCK" ] || die "$LOCK is missing"
        # (the lock is shell assignments of plain values: read, never run)
        for k in "bundle-file WINDOWS_BUNDLE" "bundle-version WINDOWS_BUNDLE_VERSION" "bundle-sha256 WINDOWS_BUNDLE_SHA256" \
                 "bundle-size WINDOWS_BUNDLE_SIZE" "bundle-unpacked WINDOWS_BUNDLE_UNPACKED" "bundle-url WINDOWS_BUNDLE_URL"; do
            set -- $k
            v=$(app_value "$f" "$1")
            want=$(sed -n "s/^$2=//p" "$LOCK" | head -n 1)
            [ "$v" = "$want" ] || die "$(basename "$f"): $1 is '$v', windows/package.lock says '$want'"
        done
    done
}
# --- end bundle values

serial_of() { sed -n 1p "$1/SERIAL"; }
hash_of() { sed -n 2p "$1/SERIAL"; }

# the files of one app, one per line (relative to DIR)
app_files() { # DIR ID
    local d=$1 id=$2 r s keys
    [ -f "$d/$id.app" ] || die "no app '$id' in $d"
    echo "$id.app"
    [ -f "$d/flags.sh" ] && echo flags.sh
    # RECIPES: recipe, script, keys; used for the app's repo.* values and for the script of its own name
    local recipes
    recipes=$(awk -F '\t' -v id="$id" '
        FILENAME == ARGV[1] { if ($0 !~ /^#/ && $1 != "") { split($1, a, "."); if (a[1] == "repo") r[$2] = 1 } next }
        /^#/ || NF < 2 { next }
        r[$1] || $2 == id { print $2 "\t" $3 }' "$d/$id.app" "$d/RECIPES")
    [ -z "$recipes" ] || while IFS=$'\t' read -r s keys; do
        echo "$s.sh"
        for k in $keys; do echo "$k"; done
    done <<<"$recipes"
    [ ! -f "$d/$id.sh" ] || echo "$id.sh"
}

parse_dir() { # sets DIR and REST from the arguments
    DIR=$CATDIR; REST=()
    while [ $# -gt 0 ]; do
        case $1 in
            --dir) [ $# -ge 2 ] || die "--dir needs a folder"; DIR=$(cd "$2" && pwd); shift 2 ;;
            *) REST+=("$1"); shift ;;
        esac
    done
    [ -d "$DIR" ] || die "no catalog folder $DIR"
}

# The guest reads ORDER, ID.app and RECIPES with grep -x and awk, which keep a carriage return as part of the line; the app now does too.
# A CR byte is refused here so no published catalog depends on how a reader treats it.
no_cr() { # DIR
    local f
    for f in "$1"/ORDER "$1"/*.app "$1"/RECIPES; do
        [ -f "$f" ] || continue
        if LC_ALL=C grep -q "$(printf '\r')" "$f"; then die "${f#"$1"/} has a carriage return (CR) byte: use line feeds only"; fi
    done
}

cmd_bump() {
    parse_dir "$@"
    no_cr "$DIR"
    local n=0
    [ ! -f "$DIR/SERIAL" ] || n=$(serial_of "$DIR")
    case $n in ''|*[!0-9]*) die "SERIAL line 1 is not a number" ;; esac
    n=$((n + 1))
    printf '%s\n%s\n' "$n" "$(content_hash "$DIR")" > "$DIR/SERIAL"
    echo "serial $n, content $(hash_of "$DIR" | cut -c1-12)"
}

cmd_rehash() {
    parse_dir "$@"
    [ -f "$DIR/SERIAL" ] || die "$DIR/SERIAL is missing"
    local n
    n=$(serial_of "$DIR")
    case $n in ''|*[!0-9]*) die "SERIAL line 1 is not a number" ;; esac
    printf '%s\n%s\n' "$n" "$(content_hash "$DIR")" > "$DIR/SERIAL"
    echo "serial $n, content $(hash_of "$DIR" | cut -c1-12)"
}

cmd_check() {
    local kind=
    if [ "${1:-}" = --play ]; then kind=play; shift; fi
    parse_dir "$@"
    no_cr "$DIR"
    [ -f "$DIR/SERIAL" ] || die "$DIR/SERIAL is missing: run tools/catalog.sh bump"
    local n h
    n=$(serial_of "$DIR"); h=$(hash_of "$DIR")
    case $n in ''|*[!0-9]*) die "SERIAL line 1 is not a number" ;; esac
    [ "$h" = "$(content_hash "$DIR")" ] || die "the catalog changed since serial $n: run tools/catalog.sh bump"
    bundle_check "$DIR" $kind
    echo "serial $n, content matches"
}

cmd_apphash() {
    parse_dir "$@"
    [ ${#REST[@]} -eq 1 ] || die "usage: apphash ID [--dir DIR]"
    local files
    files=$(app_files "$DIR" "${REST[0]}")
    mapfile -t arr <<<"$files"
    files_hash "$DIR" "${arr[@]}"
}

# --- build
# build [--test] [--overlay DIR]... [--serial N] [--fault KIND] [--bundle-file FILE [--bundle-version V]] [--out DIR]
#   Stages a copy of the catalog (plus overlays: every file of DIR laid over it, DIR/ORDER.add appended to ORDER), writes MANIFEST,
#   makes catalog-1-SERIAL.zip and catalog-1.txt (line 1 the base64 Ed25519 signature, the rest the JSON it signs), signs with the
#   catalog key (the test key with --test), verifies with the matching public key. Default --out build/catalog/.
#   --overlay, --serial and --fault are for test catalogs and refused without --test. With an overlay or --serial the staged SERIAL
#   is rewritten (the serial, and the hash of the staged content); without them the project's own SERIAL must match its content.
#   --fault KIND makes one deliberately bad test catalog:
#     signature  one byte of the signature changed        (openssl pkeyutl -verify fails)
#     format     "format": 2, correctly signed            (the app reads format 1 only)
#     extra-file a file in the zip that MANIFEST lacks    (signature and zip hash are right)
#     byte       one byte of the zip changed after signing (its sha256 differs from the description's)
#     big        padded to 6 MB, correctly signed         (over the 5 MB limit; this script's own size check is skipped)
#   --bundle-file FILE (test catalogs only): every bundle entry names FILE, with FILE's real size and sha256, fetched from
#   http://127.0.0.1:8090/windows (tools/serve.sh serves build/windows there); --bundle-version V sets its bundle-version too (the
#   version inside FILE). Without --test, the bundle values must equal windows/package.lock's.
STAGE=
NEWFILES=()
BUNDLE_MAX=$((5 * 1024 * 1024))

cmd_build() {
    local test=0 serial= fault= out=$root/build/catalog overlays=() bfile= bver=
    while [ $# -gt 0 ]; do
        case $1 in
            --test) test=1; shift ;;
            --overlay) [ $# -ge 2 ] || die "--overlay needs a folder"; [ -d "$2" ] || die "no overlay folder $2"; overlays+=("$(cd "$2" && pwd)"); shift 2 ;;
            --serial) [ $# -ge 2 ] || die "--serial needs a number"; serial=$2; shift 2 ;;
            --fault) [ $# -ge 2 ] || die "--fault needs a kind"; fault=$2; shift 2 ;;
            --bundle-file) [ $# -ge 2 ] || die "--bundle-file needs a file"; [ -f "$2" ] || die "no file $2"; bfile=$(cd "$(dirname "$2")" && pwd)/$(basename "$2"); shift 2 ;;
            --bundle-version) [ $# -ge 2 ] || die "--bundle-version needs a version"; bver=$2; shift 2 ;;
            --out) [ $# -ge 2 ] || die "--out needs a folder"; out=$2; shift 2 ;;
            *) die "build: unknown argument '$1'" ;;
        esac
    done
    if [ "$test" = 0 ] && { [ ${#overlays[@]} -gt 0 ] || [ -n "$serial" ] || [ -n "$fault" ] || [ -n "$bfile" ] || [ -n "$bver" ]; }; then
        die "--overlay, --serial, --fault and --bundle-file need --test: a catalog with them must never be signed with the real key"
    fi
    [ -z "$bver" ] || [ -n "$bfile" ] || die "--bundle-version needs --bundle-file"
    case $serial in ''|[0-9]*) ;; *) die "--serial must be a number" ;; esac
    case $serial in *[!0-9]*) die "--serial must be a number" ;; esac
    # (a leading zero is not octal)
    [ -z "$serial" ] || serial=$((10#$serial))
    case $fault in ''|signature|format|extra-file|byte|big) ;; *) die "unknown fault '$fault' (signature, format, extra-file, byte, big)" ;; esac
    local keyname=catalog-signing pubname=catalog-signing
    [ "$test" = 0 ] || { keyname=catalog-test; pubname=catalog-test; }
    local key=$HOME/.config/kestrel/$keyname.key pub=${KESTREL_CATALOG_PUBDIR:-$root/rootfs/keys}/$pubname.pub  # (the override: the gate tests of publish-catalog.sh, with throwaway keys)
    [ -f "$key" ] || die "$key is missing: run tools/keys.sh"
    [ -f "$pub" ] || die "$pub is missing: run tools/keys.sh"

    local stage
    stage=$(mktemp -d)
    STAGE=$stage
    # (the half-written copies in the output folder go too when a step fails between them)
    trap 'rm -rf "$STAGE"; rm -f "${NEWFILES[@]}"' EXIT
    mkdir "$stage/tree"
    if [ ${#overlays[@]} -eq 0 ] && [ -z "$serial" ] && [ -z "$bfile" ]; then
        cmd_check --dir "$CATDIR" >/dev/null
    fi
    cp -R "$CATDIR/." "$stage/tree/"
    local o f
    for o in ${overlays[@]+"${overlays[@]}"}; do
        for f in "$o"/* "$o"/.[!.]*; do
            [ -e "$f" ] || [ -L "$f" ] || continue
            case ${f##*/} in
                ORDER.add|RECIPES.add) n=${f##*/}; cat "$f" >> "$stage/tree/${n%.add}" ;;
                *) cp -R "$f" "$stage/tree/" ;;
            esac
        done
    done
    # names and kinds: no links, no odd characters, only files and folders
    [ -z "$(find "$stage/tree" -type l -print -quit)" ] || die "the catalog holds a link: $(cd "$stage/tree" && find . -type l -print -quit)"
    [ -z "$(find "$stage/tree" ! -type f ! -type d -print -quit)" ] || die "the catalog holds something that is not a file or a folder"
    local badname
    badname=$(cd "$stage/tree" && find . -mindepth 1 | sed 's#^\./##' | grep -v '^[A-Za-z0-9._/-]*$' | head -n 1 || true)
    [ -z "$badname" ] || die "a name outside [A-Za-z0-9._/-]: $badname"
    if find "$stage/tree" -name '..' -o -name '.*' | grep -q .; then die "a name starting with a dot or '..' in the catalog"; fi
    rm -f "$stage/tree/MANIFEST"
    # a test bundle: its real size and sha256, served by tools/serve.sh
    if [ -n "$bfile" ]; then
        local af bsz bsha bn
        bn=$(basename "$bfile")
        bsz=$(stat -L -c %s "$bfile"); bsha=$(sha256sum "$bfile" | cut -d' ' -f1)
        for af in "$stage/tree"/*.app; do
            [ -n "$(app_value "$af" bundle-file)" ] || continue
            awk -F '\t' -v OFS='\t' -v f="$bn" -v z="$bsz" -v h="$bsha" -v v="$bver" '
                /^#/ { print; next }
                $1 == "bundle-file" { $2 = f } $1 == "bundle-size" { $2 = z } $1 == "bundle-sha256" { $2 = h }
                $1 == "bundle-url" { $2 = "http://127.0.0.1:8090/windows" } $1 == "bundle-version" && v != "" { $2 = v }
                { print }' "$af" > "$af.new" && mv "$af.new" "$af"
        done
    fi
    # the bundle values: their form always, and (a catalog for the real key) the lock's values
    if [ "$test" = 1 ]; then bundle_check "$stage/tree" test; else bundle_check "$stage/tree"; bundle_lock "$stage/tree"; fi
    # the staged SERIAL: the project's, or (a test catalog with an overlay, --serial or --bundle-file) rewritten
    local n
    if [ ${#overlays[@]} -gt 0 ] || [ -n "$serial" ] || [ -n "$bfile" ]; then
        n=${serial:-$(serial_of "$CATDIR")}
        printf '%s\n%s\n' "$n" "$(content_hash "$stage/tree")" > "$stage/tree/SERIAL"
    else
        n=$(serial_of "$stage/tree")
    fi
    # the fault "extra-file" and "big" change the zip, not the tree's hash
    if [ "$fault" = big ]; then head -c $((6 * 1024 * 1024)) /dev/zero > "$stage/tree/pad.bin"; fi
    (cd "$stage/tree" && find . -type f ! -name MANIFEST | sed 's#^\./##' | sort | xargs -d '\n' sha256sum) > "$stage/MANIFEST"
    cp "$stage/MANIFEST" "$stage/tree/MANIFEST"
    mkdir -p "$out"
    local zipname=catalog-1-$n.zip
    NEWFILES=("$out/$zipname.new" "$out/catalog-1.txt.new")
    python3 -I - "$stage/tree" "$stage/$zipname" "$fault" <<'PY'
import os, sys, zipfile
tree, dest, fault = sys.argv[1:4]
names = []
for d, dirs, files in os.walk(tree):
    for f in files:
        names.append(os.path.relpath(os.path.join(d, f), tree))
if fault == "extra-file":
    names.append("EXTRA")
names.sort()
with zipfile.ZipFile(dest, "w") as z:
    for name in names:
        zi = zipfile.ZipInfo(name, (1980, 1, 1, 0, 0, 0))
        zi.create_system = 3
        zi.external_attr = 0o644 << 16
        zi.compress_type = zipfile.ZIP_STORED if name == "pad.bin" else zipfile.ZIP_DEFLATED
        data = b"not in the manifest\n" if name == "EXTRA" else open(os.path.join(tree, name), "rb").read()
        z.writestr(zi, data, compresslevel=9) if zi.compress_type != zipfile.ZIP_STORED else z.writestr(zi, data)
PY
    local size
    size=$(stat -c %s "$stage/$zipname")
    if [ "$fault" != big ] && [ "$size" -gt "$BUNDLE_MAX" ]; then die "the bundle is $size bytes, over the 5 MB limit"; fi
    local zsha msha
    zsha=$(sha256sum "$stage/$zipname" | cut -d' ' -f1)
    msha=$(sha256sum "$stage/MANIFEST" | cut -d' ' -f1)
    local fmt=1
    [ "$fault" != format ] || fmt=2
    local date
    date=$(date -u -d "@${SOURCE_DATE_EPOCH:-$(date +%s)}" +%Y-%m-%dT%H:%M:%SZ)
    python3 -I - "$stage/body" "$fmt" "$n" "$date" "$zipname" "$size" "$zsha" "$msha" <<'PY'
import json, sys
body, fmt, serial, date, bundle, size, sha, manifest = sys.argv[1:9]
d = {"kind": "kestrel-app-catalog", "format": int(fmt), "serial": int(serial), "date": date, "bundle": bundle,
     "size": int(size), "sha256": sha, "manifest": manifest}
open(body, "w", newline="\n").write(json.dumps(d, indent=2) + "\n")
PY
    openssl pkeyutl -sign -inkey "$key" -rawin -in "$stage/body" -out "$stage/sig"
    if [ "$fault" = signature ]; then
        python3 -I - "$stage/sig" <<'PY'
import sys
b = bytearray(open(sys.argv[1], "rb").read()); b[0] ^= 1; open(sys.argv[1], "wb").write(b)
PY
    fi
    if [ "$fault" = byte ]; then
        python3 -I - "$stage/$zipname" <<'PY'
import sys
p = sys.argv[1]; b = bytearray(open(p, "rb").read()); b[len(b) // 2] ^= 1; open(p, "wb").write(b)
PY
    fi
    if [ -z "$fault" ]; then
        openssl pkeyutl -verify -pubin -inkey "$pub" -rawin -in "$stage/body" -sigfile "$stage/sig" >/dev/null || die "the signature just made does not verify with $pub"
    fi
    { base64 -w0 "$stage/sig"; echo; cat "$stage/body"; } > "$stage/catalog-1.txt"
    cp "$stage/$zipname" "$out/$zipname.new" && mv -f "$out/$zipname.new" "$out/$zipname"
    cp "$stage/catalog-1.txt" "$out/catalog-1.txt.new" && mv -f "$out/catalog-1.txt.new" "$out/catalog-1.txt"
    echo "built $out/$zipname ($size bytes) and catalog-1.txt: serial $n, format $fmt, signed with the $([ "$test" = 1 ] && echo test || echo catalog) key${fault:+, fault $fault}"
}
# --- end build

# --- device commands (debug builds only: run-as and the debug receiver)
ADB=${ANDROID_HOME:-$HOME/Android/sdk}/platform-tools/adb
PKG=${KESTREL_PKG:-app.kestrel.linux}

adb_args() { # sets DEV (the adb -s arguments) and REST from the arguments: -s SERIAL, --url URL
    DEV=(); REST=(); URL=; HAVE_URL=0
    while [ $# -gt 0 ]; do
        case $1 in
            -s) [ $# -ge 2 ] || die "-s needs a device serial"; DEV=(-s "$2"); shift 2 ;;
            --url) [ $# -ge 2 ] || die "--url needs an address"; URL=$2; HAVE_URL=1; shift 2 ;;
            *) REST+=("$1"); shift ;;
        esac
    done
}

cmd_log() {
    adb_args "$@"
    [ ${#REST[@]} -eq 0 ] || die "usage: log [-s SERIAL]"
    "$ADB" ${DEV[@]+"${DEV[@]}"} shell run-as "$PKG" cat files/logs/catalog.log
}

cmd_check_now() {
    adb_args "$@"
    [ ${#REST[@]} -eq 0 ] || die "usage: check-now [-s SERIAL] [--url URL]"
    case $URL in *[!A-Za-z0-9:/._-]*) die "the address may hold only letters, digits and : / . _ -" ;; esac
    local a=(shell am broadcast -a app.kestrel.linux.dev.CATALOG -n "$PKG/app.kestrel.linux.dev.CatalogDebugReceiver" --ez check true)
    # The receiver is exported and takes nothing from the broadcast: the address override is a file in the app's files, written here
    # through run-as (an empty address removes it), and the broadcast only makes the app read it and check.
    if [ "$HAVE_URL" = 1 ]; then
        if [ -n "$URL" ]; then
            printf '%s' "$URL" | "$ADB" ${DEV[@]+"${DEV[@]}"} shell run-as "$PKG" sh -c "'cat > files/debug-catalog-url'"
        else
            "$ADB" ${DEV[@]+"${DEV[@]}"} shell run-as "$PKG" rm -f files/debug-catalog-url
        fi
    fi
    "$ADB" ${DEV[@]+"${DEV[@]}"} "${a[@]}"
}
# --- end device commands

main() {
    [ $# -ge 1 ] || die "usage: catalog.sh bump|rehash|check|apphash|build|log|check-now ..."
    local c=$1; shift
    case $c in
        bump) cmd_bump "$@" ;;
        rehash) cmd_rehash "$@" ;;
        check) cmd_check "$@" ;;
        apphash) cmd_apphash "$@" ;;
        build) cmd_build "$@" ;;
        log) cmd_log "$@" ;;
        check-now) cmd_check_now "$@" ;;
        *) die "unknown command '$c'" ;;
    esac
}
if [ "${BASH_SOURCE[0]}" = "$0" ]; then main "$@"; fi
