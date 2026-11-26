#!/usr/bin/env bash
# The app catalog's serial, content check and bundle.
#   tools/catalog.sh bump  [--dir DIR]     serial + 1 and the content hash, written to DIR/SERIAL
#   tools/catalog.sh check [--dir DIR]     exit 1 with the reason when the content differs from the hash in SERIAL
#   tools/catalog.sh apphash ID [--dir DIR]  sha256 over the files of one app (its definition, the script holding its
#                                          vendor repository steps, its own script, their key files, flags.sh)
#   tools/catalog.sh build [--test] [--overlay DIR]... [--serial N] [--fault KIND] [--out DIR]
#                                          a signed bundle and description in build/catalog/ (see "build" below)
#   tools/catalog.sh log [-s SERIAL]       the app's catalog log (files/logs/catalog.log) of the connected debug build
#   tools/catalog.sh check-now [-s SERIAL] [--url URL]
#                                          debug builds: makes the app check at once; --url writes the address override file first
#                                          (an empty URL clears it; the default server is the real one, so a test sets one)
# DIR defaults to the project's catalog, guest/tools/share/apps. SERIAL: line 1 the serial, line 2 the content hash
# (sha256 over the sorted lines "sha256  path" of every file except SERIAL and, in a staged build, MANIFEST).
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

cmd_check() {
    parse_dir "$@"
    no_cr "$DIR"
    [ -f "$DIR/SERIAL" ] || die "$DIR/SERIAL is missing: run tools/catalog.sh bump"
    local n h
    n=$(serial_of "$DIR"); h=$(hash_of "$DIR")
    case $n in ''|*[!0-9]*) die "SERIAL line 1 is not a number" ;; esac
    [ "$h" = "$(content_hash "$DIR")" ] || die "the catalog changed since serial $n: run tools/catalog.sh bump"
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
# build [--test] [--overlay DIR]... [--serial N] [--fault KIND] [--out DIR]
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
STAGE=
NEWFILES=()
BUNDLE_MAX=$((5 * 1024 * 1024))

cmd_build() {
    local test=0 serial= fault= out=$root/build/catalog overlays=()
    while [ $# -gt 0 ]; do
        case $1 in
            --test) test=1; shift ;;
            --overlay) [ $# -ge 2 ] || die "--overlay needs a folder"; [ -d "$2" ] || die "no overlay folder $2"; overlays+=("$(cd "$2" && pwd)"); shift 2 ;;
            --serial) [ $# -ge 2 ] || die "--serial needs a number"; serial=$2; shift 2 ;;
            --fault) [ $# -ge 2 ] || die "--fault needs a kind"; fault=$2; shift 2 ;;
            --out) [ $# -ge 2 ] || die "--out needs a folder"; out=$2; shift 2 ;;
            *) die "build: unknown argument '$1'" ;;
        esac
    done
    if [ "$test" = 0 ] && { [ ${#overlays[@]} -gt 0 ] || [ -n "$serial" ] || [ -n "$fault" ]; }; then
        die "--overlay, --serial and --fault need --test: a catalog with them must never be signed with the real key"
    fi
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
    if [ ${#overlays[@]} -eq 0 ] && [ -z "$serial" ]; then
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
    # the staged SERIAL: the project's, or (a test catalog with an overlay or --serial) rewritten
    local n
    if [ ${#overlays[@]} -gt 0 ] || [ -n "$serial" ]; then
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
    [ $# -ge 1 ] || die "usage: catalog.sh bump|check|apphash|build|log|check-now ..."
    local c=$1; shift
    case $c in
        bump) cmd_bump "$@" ;;
        check) cmd_check "$@" ;;
        apphash) cmd_apphash "$@" ;;
        build) cmd_build "$@" ;;
        log) cmd_log "$@" ;;
        check-now) cmd_check_now "$@" ;;
        *) die "unknown command '$c'" ;;
    esac
}
if [ "${BASH_SOURCE[0]}" = "$0" ]; then main "$@"; fi
