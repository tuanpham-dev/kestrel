#!/usr/bin/env bash
# Publishes the app catalog: gate, build, sign, verify, upload.
#   tools/publish-catalog.sh [--dry-run] [--skip-device "REASON"] [--repo OWNER/NAME] [--release TAG] [--test-key --dir DIR] [--recover]
# Defaults: --repo tuanpham-dev/kestrel-images, --release catalog. Needs gh, logged in with write access to the repository (not with --dry-run).
# Without --test-key the release must be `catalog`, the catalog is the project's and it is signed with the real catalog key.
# --test-key signs with the test key, takes the catalog from --dir, verifies with rootfs/keys/catalog-test.pub and is refused for the
# release `catalog` and to any release not named catalog-test*: nothing signed with the real key goes to another release, nothing
# signed with the test key goes to the real one.
# The gate, in this order; the first failure ends the run with "refused: CAUSE" and exit 1:
#   1. tools/catalog.sh check (the serial matches the content)           2. sh tools/test-catalog.sh on that catalog
#   3. tests/catalog-records/: every app and every distribution it lists has a `pass` for its current apphash; --skip-device
#      "REASON" skips this and appends date, serial and reason to build/catalog/publish.log (text- or icon-only changes)
#   4. the published catalog: "nothing published" is decided from the release's asset list (the GitHub API; 404 means no release at
#      all), never from a failed download. Refused when a catalog-1-N.zip with N >= this serial is there, or bundles are there with
#      no catalog-1.txt (--recover waives both, to finish an interrupted publish). When catalog-1.txt is there (and its bundle,
#      verified with the public key): the serial is higher, no published id is
#      missing, and every id desktop installs use (@ID in guest/session/share/desktop-sets.tsv) is present, not retired, has no
#      engine level, lists the distributions desktop-sets.tsv needs and every one the published catalog listed
#   5. catalog.sh build (bundle at most 5 MB), the description is not signed with the test key (real mode) and verifies with the
#      public key of the mode
# Then, unless --dry-run: create the release if missing (public, not "latest"), upload the zip (no --clobber; an asset of that name
# with another digest is refused, the same digest is skipped), upload catalog-1.txt with --clobber, append to the publish log,
# print "published", then delete catalog-1-*.zip assets other than the three newest serials (a failure there only warns). Assets of
# other format numbers are never touched.
# The publish log (tests/catalog-records/publish.log, tracked): date, serial, release, what the gate relied on (records, or the
# --skip-device reason), after a successful upload only. A dry run writes it only when KESTREL_PUBLISH_LOG is set, tagged dry-run.
# Test hooks, honoured only with --dry-run: KESTREL_PUBLISHED_DIR (a folder with catalog-1.txt and its bundle, standing for the
# release), KESTREL_GATE_TESTS (a command run instead of test-catalog.sh), KESTREL_CATALOG_RECORDS (the records folder),
# KESTREL_PUBLISH_DIR (the catalog folder in real mode), KESTREL_PUBLISH_BUILD_EXTRA (extra arguments for catalog.sh build),
# KESTREL_PUBLISH_LOG (the publish log). With any hook set the run signs and verifies with throwaway keys only (made in its temp
# folder, or the folder KESTREL_HOOK_KEYS names: catalog-signing.key/.pub and catalog-test.key/.pub), never the real or test key.
# `sh tools/test-catalog.sh --gate` runs every refusal through them.
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
REPO=tuanpham-dev/kestrel-images
RELEASE=catalog
DRY=0 SKIP= TESTKEY=0 DIR= RECOVER=0

die() { echo "publish-catalog.sh: $*" >&2; exit 1; }
refuse() { echo "publish-catalog.sh: refused: $*" >&2; exit 1; }

while [ $# -gt 0 ]; do
    case $1 in
        --dry-run) DRY=1; shift ;;
        --skip-device) [ $# -ge 2 ] && [ -n "$2" ] || die "--skip-device needs a reason"; SKIP=$2; shift 2 ;;
        --repo) [ $# -ge 2 ] || die "--repo needs OWNER/NAME"; REPO=$2; shift 2 ;;
        --release) [ $# -ge 2 ] || die "--release needs a tag"; RELEASE=$2; shift 2 ;;
        --test-key) TESTKEY=1; shift ;;
        --recover) RECOVER=1; shift ;;
        --dir) [ $# -ge 2 ] || die "--dir needs a folder"; DIR=$2; shift 2 ;;
        *) die "unknown argument '$1'" ;;
    esac
done
case $REPO in */*) ;; *) die "--repo is OWNER/NAME" ;; esac
case $REPO$RELEASE in *[!A-Za-z0-9._/-]*) die "bad characters in --repo or --release" ;; esac

CATSRC=$root/guest/tools/share/apps
GATE_TESTS= RECORDS=$root/tests/catalog-records PUBDIR= EXTRA= PUBLOG=$root/tests/catalog-records/publish.log HOOKS=0
KEYS=$root/rootfs/keys
if [ "$DRY" = 1 ]; then
    GATE_TESTS=${KESTREL_GATE_TESTS:-}
    RECORDS=${KESTREL_CATALOG_RECORDS:-$RECORDS}
    PUBDIR=${KESTREL_PUBLISHED_DIR:-}
    [ -z "${KESTREL_PUBLISH_DIR:-}" ] || CATSRC=$KESTREL_PUBLISH_DIR
    EXTRA=${KESTREL_PUBLISH_BUILD_EXTRA:-}
    PUBLOG=${KESTREL_PUBLISH_LOG:-$PUBLOG}
    for h in KESTREL_GATE_TESTS KESTREL_CATALOG_RECORDS KESTREL_PUBLISHED_DIR KESTREL_PUBLISH_DIR KESTREL_PUBLISH_BUILD_EXTRA KESTREL_PUBLISH_LOG; do
        [ -z "$(printenv "$h" || true)" ] || HOOKS=1
    done
fi
if [ "$TESTKEY" = 1 ]; then
    case $RELEASE in catalog-test*) ;; *) refuse "a catalog signed with the test key goes only to a release named catalog-test* (got '$RELEASE'; never 'catalog')" ;; esac
    [ -n "$DIR" ] || die "--test-key needs --dir (the catalog folder to publish)"
    [ -d "$DIR" ] || die "no catalog folder $DIR"
    CATSRC=$(cd "$DIR" && pwd)
    PUB=$KEYS/catalog-test.pub
else
    [ "$RELEASE" = catalog ] || refuse "without --test-key the release is 'catalog' (got '$RELEASE')"
    [ -z "$DIR" ] || die "--dir is for --test-key only: the real catalog is the project's"
    PUB=$KEYS/catalog-signing.pub
fi
CATSRC=$(cd "$CATSRC" && pwd)
export KESTREL_CATALOG_SRC=$CATSRC

T=$(mktemp -d)
trap 'rm -rf "$T"' EXIT
# hooks never see a real key: catalog.sh reads its private keys from $HOME/.config/kestrel and its public ones from
# KESTREL_CATALOG_PUBDIR, both pointed at a folder of throwaway keys
if [ "$HOOKS" = 1 ]; then
    HK=${KESTREL_HOOK_KEYS:-$T/hookkeys}
    if [ -z "${KESTREL_HOOK_KEYS:-}" ]; then
        mkdir -p "$HK"
        for n in catalog-signing catalog-test; do
            openssl genpkey -algorithm ed25519 -out "$HK/$n.key" 2>/dev/null
            openssl pkey -in "$HK/$n.key" -pubout -out "$HK/$n.pub"
        done
    fi
    mkdir -p "$T/home/.config/kestrel"
    cp "$HK"/catalog-signing.key "$HK"/catalog-test.key "$T/home/.config/kestrel/"
    export HOME=$T/home KESTREL_CATALOG_PUBDIR=$HK
    KEYS=$HK
    PUB=$KEYS/$(basename "$PUB")
fi
[ -f "$PUB" ] || die "$PUB is missing: run tools/keys.sh"

# --- 1. the serial matches the content
out=$(bash "$root/tools/catalog.sh" check --dir "$CATSRC" 2>&1) || refuse "$out"
serial=$(sed -n 1p "$CATSRC/SERIAL")
echo "catalog: $out"

# --- 2. PC tests
if [ -n "$GATE_TESTS" ]; then
    sh -c "$GATE_TESTS" > "$T/tests.log" 2>&1 || refuse "a PC test failed ($GATE_TESTS): $(tail -n 3 "$T/tests.log" | tr '\n' ' ')"
else
    KESTREL_CATALOG_DIR=$CATSRC sh "$root/tools/test-catalog.sh" > "$T/tests.log" 2>&1 \
        || refuse "a PC test failed (tools/test-catalog.sh): $(grep -m3 '^FAIL' "$T/tests.log" | tr '\n' ' ')"
fi
echo "PC tests: ok"

# --- the catalog's files, read by one small program (stdlib only)
cat > "$T/cat.py" <<'PY'
import os, re, sys
DISTROS = ("debian", "ubuntu", "fedora", "arch")

def order(d):
    return [l.rstrip("\n") for l in open(os.path.join(d, "ORDER")) if l.strip() and not l.startswith("#")]

def keys(d, i):
    out = []
    for l in open(os.path.join(d, i + ".app")):
        if l.startswith("#") or not l.strip():
            continue
        p = l.rstrip("\n").split("\t")
        if len(p) >= 2:
            out.append((p[0], p[1]))
    return out

def listed(d, i):
    s = set()
    if ("retired", "1") in keys(d, i):
        return s  # a retired app is not offered, so it needs no record
    for k, v in keys(d, i):
        if v == "":
            continue
        if k == "pkgs":
            s.update(DISTROS)
        elif k.startswith("pkgs.") and k[5:] in DISTROS:
            s.add(k[5:])
    return s

def required(tsv):
    r = {}
    for l in open(tsv):
        if l.startswith("#") or not l.strip():
            continue
        p = l.rstrip("\n").split("\t")
        if len(p) < 4:
            continue
        for t in p[3].split():
            if t.startswith("@"):
                r.setdefault(t[1:], set()).add(p[0])
    return r

cmd = sys.argv[1]
if cmd == "listed":
    d = sys.argv[2]
    for i in order(d):
        for dist in sorted(listed(d, i)):
            print(i, dist)
elif cmd == "gate":
    new, pub, tsv = sys.argv[2:5]
    errs = []
    ids = order(new)
    for i in ids:
        if not os.path.isfile(os.path.join(new, i + ".app")):
            errs.append("ORDER names '%s', which has no .app file" % i)
    if pub:
        pids = order(pub)
        for i in pids:
            if i not in ids:
                errs.append("the published catalog has '%s' and this one does not (an id must never go missing)" % i)
    for i, dists in sorted(required(tsv).items()):
        if i not in ids or not os.path.isfile(os.path.join(new, i + ".app")):
            errs.append("the id '%s', which desktop installs use, is missing" % i)
            continue
        for k, v in keys(new, i):
            base = k.split(".")[0]
            if base == "retired":
                errs.append("the id '%s', which desktop installs use, is retired" % i)
            if base == "needs":
                errs.append("the id '%s', which desktop installs use, names an engine level" % i)
        have = listed(new, i)
        want = set(dists)
        if pub and i in pids:
            want |= listed(pub, i)
        for dist in sorted(want - have):
            errs.append("the id '%s' has no packages for %s (desktop installs or the published catalog have them)" % (i, dist))
    for e in dict.fromkeys(errs):
        print(e)
    sys.exit(1 if errs else 0)
elif cmd == "serial-of":
    print(open(os.path.join(sys.argv[2], "SERIAL")).readline().strip())
PY
py() { python3 -I "$T/cat.py" "$@"; }

# --- 3. the tablet's records
if [ -n "$SKIP" ]; then
    echo "records: skipped (--skip-device: $SKIP); noted in the publish log after the upload"
else
    missing=()
    py listed "$CATSRC" > "$T/listed" || refuse "could not list the apps and distributions of the catalog"
    [ -s "$T/listed" ] || refuse "the catalog lists no app and distribution (nothing to check the records of)"
    while read -r id dist; do
        [ -n "$id" ] || continue
        h=$(bash "$root/tools/catalog.sh" apphash "$id" --dir "$CATSRC") || refuse "could not hash the files of $id"
        f=$RECORDS/$id.$dist
        if [ ! -f "$f" ]; then missing+=("$id.$dist: no record"); continue; fi
        [ "$(cut -f1 "$f")" = "$h" ] || { missing+=("$id.$dist: the record is for other files than the app's current ones"); continue; }
        [ "$(cut -f3 "$f")" = pass ] || missing+=("$id.$dist: the record says '$(cut -f3 "$f")'")
    done < "$T/listed"
    if [ ${#missing[@]} -gt 0 ]; then
        refuse "the tablet records do not cover the catalog: ${missing[0]}$(printf '; %s' "${missing[@]:1:7}")$([ ${#missing[@]} -gt 8 ] && echo "; and $((${#missing[@]} - 8)) more") (run tools/test-catalog-device.sh on a running system of each distribution)"
    fi
    echo "records: every app and distribution has a pass for its current files"
fi

# --- 4. the published catalog
verify_desc() { # FILE PUBKEY OUTDIR: checks catalog-1.txt's signature, leaves OUTDIR/body
    local f=$1 pk=$2 o=$3
    mkdir -p "$o"
    sed -n 1p "$f" | base64 -d > "$o/sig" 2>/dev/null || return 1
    sed -n '2,$p' "$f" > "$o/body"
    openssl pkeyutl -verify -pubin -inkey "$pk" -rawin -in "$o/body" -sigfile "$o/sig" >/dev/null 2>&1
}
PUBTREE=
fetch() { # URL FILE: the file or a refusal (the asset list said it is there, so a 404 or any other answer is an error)
    local code
    code=$(curl -sSL --connect-timeout 15 --max-time 120 -o "$2" -w '%{http_code}' "$1") || die "could not fetch $1"
    [ "$code" = 200 ] || refuse "fetching $1 gave HTTP $code, though the release lists it"
}
# the release's asset names, one per line, in $T/assets: from the GitHub API (public; 404 = no such release), or the hook's folder
release_exists=1
if [ -n "$PUBDIR" ]; then
    ( cd "$PUBDIR" && ls -1 ) > "$T/assets" 2>/dev/null || : > "$T/assets"
else
    code=$(curl -sSL --connect-timeout 15 --max-time 60 -o "$T/release.json" -w '%{http_code}' \
        -H 'Accept: application/vnd.github+json' "https://api.github.com/repos/$REPO/releases/tags/$RELEASE") || die "could not read the asset list of $REPO release $RELEASE"
    case $code in
        200) python3 -I -c 'import json, sys
for a in json.load(open(sys.argv[1]))["assets"]:
    print(a["name"])' "$T/release.json" > "$T/assets" || die "could not read the asset list of $REPO release $RELEASE" ;;
        404) release_exists=0; : > "$T/assets" ;;
        *) die "the asset list of $REPO release $RELEASE gave HTTP $code" ;;
    esac
fi
have_published=0
grep -qxF catalog-1.txt "$T/assets" && have_published=1
bundles=$(grep -E '^catalog-1-[0-9]+\.zip$' "$T/assets" | sed -E 's/^catalog-1-([0-9]+)\.zip$/\1/' | sort -n || true)
if [ "$RECOVER" = 0 ]; then
    [ "$have_published" = 1 ] || [ -z "$bundles" ] || refuse "the release has bundles but no catalog-1.txt (an interrupted or damaged publish); look at it, then --recover"
    for n in $bundles; do
        [ "$((10#$n))" -lt "$serial" ] || refuse "the serial $serial is not higher than catalog-1-$n.zip, which the release already has (--recover if it is a leftover of an interrupted publish)"
    done
fi
if [ "$have_published" = 1 ]; then
    if [ -n "$PUBDIR" ]; then cp "$PUBDIR/catalog-1.txt" "$T/pub.txt"
    else fetch "https://github.com/$REPO/releases/download/$RELEASE/catalog-1.txt" "$T/pub.txt"; fi
    verify_desc "$T/pub.txt" "$PUB" "$T/pubd" || refuse "the published catalog-1.txt does not verify with $(basename "$PUB")"
    python3 -I - "$T/pubd/body" > "$T/pubfields" <<'PY' || refuse "the published catalog-1.txt has no readable serial, bundle, size and sha256"
import json, sys
d = json.load(open(sys.argv[1]))
print(d["serial"], d["bundle"], d["size"], d["sha256"])
PY
    read -r pserial pbundle psize psha < "$T/pubfields"
    case $pserial in ''|*[!0-9]*) refuse "the published serial '$pserial' is not a number" ;; esac
    case $pbundle in catalog-1-[0-9]*.zip) ;; *) refuse "the published description names a bundle '$pbundle'" ;; esac
    if [ -n "$PUBDIR" ]; then cp "$PUBDIR/$pbundle" "$T/pub.zip" 2>/dev/null || refuse "the published bundle $pbundle is not there"
    else fetch "https://github.com/$REPO/releases/download/$RELEASE/$pbundle" "$T/pub.zip" || refuse "the published bundle $pbundle is not there"; fi
    [ "$(sha256sum "$T/pub.zip" | cut -d' ' -f1)" = "$psha" ] || refuse "the published bundle does not match its description"
    mkdir "$T/pubtree"
    python3 -I - "$T/pub.zip" "$T/pubtree" <<'PY'
import os, sys, zipfile
z, dest = sys.argv[1:3]
with zipfile.ZipFile(z) as f:
    for n in f.namelist():
        if n.startswith("/") or ".." in n.split("/") or n.endswith("/"):
            sys.exit("bad name in the published bundle: " + n)
        p = os.path.join(dest, n)
        os.makedirs(os.path.dirname(p), exist_ok=True)
        open(p, "wb").write(f.read(n))
PY
    PUBTREE=$T/pubtree
    [ "$serial" -gt "$pserial" ] || refuse "the serial $serial is not higher than the published one ($pserial)"
    echo "published: serial $pserial, this one $serial"
else
    echo "published: nothing at $RELEASE yet"
fi
if ! errs=$(py gate "$CATSRC" "$PUBTREE" "$root/guest/session/share/desktop-sets.tsv" 2>&1); then
    refuse "$(echo "$errs" | head -n 6 | tr '\n' ';')"
fi
echo "ids: nothing missing, the ids desktop installs use are fine"

# --- 5. build, sign, verify
B=$T/build
buildargs=(build --out "$B")
[ "$TESTKEY" = 0 ] || buildargs+=(--test)
# shellcheck disable=SC2206
buildargs+=($EXTRA)
bash "$root/tools/catalog.sh" "${buildargs[@]}" > "$T/build.log" 2>&1 || refuse "the build failed: $(tail -n 2 "$T/build.log" | tr '\n' ' ')"
tail -n 1 "$T/build.log"
zip=$(ls "$B"/catalog-1-*.zip)
zipname=$(basename "$zip")
if [ "$TESTKEY" = 0 ]; then
    if verify_desc "$B/catalog-1.txt" "$KEYS/catalog-test.pub" "$T/testv"; then refuse "the catalog is signed with the test key"; fi
fi
verify_desc "$B/catalog-1.txt" "$PUB" "$T/realv" || refuse "the description just made does not verify with $(basename "$PUB")"
[ "$(stat -c %s "$zip")" -le $((5 * 1024 * 1024)) ] || refuse "the bundle is over 5 MB"
echo "signature: verifies with $(basename "$PUB")"

# --- upload
if [ "$DRY" = 1 ]; then
    echo "dry run: would upload $zipname and catalog-1.txt to $REPO release $RELEASE, then keep the three newest bundles"
    if [ -n "${KESTREL_PUBLISH_LOG:-}" ]; then
        printf '%s\tserial %s\t%s\t%s\tdry-run\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$serial" "$RELEASE" "${SKIP:-records}" >> "$PUBLOG"
    fi
    exit 0
fi
command -v gh >/dev/null || die "gh is not installed"
gh auth status >/dev/null 2>&1 || die "gh is not logged in"
if [ "$release_exists" = 0 ]; then
    gh release create "$RELEASE" --repo "$REPO" --latest=false --title "App catalog" \
        --notes "Kestrel's Install apps catalog: catalog-1.txt (signed description) and catalog-1-SERIAL.zip bundles. Read by Kestrel's app, which checks the signature." >/dev/null
fi
# the bundle: never replaced. An asset of this name with another digest is refused; the same one (an interrupted run) is kept
if grep -qxF "$zipname" "$T/assets"; then
    mkdir -p "$T/have"
    gh release download "$RELEASE" --repo "$REPO" --pattern "$zipname" --dir "$T/have" --clobber >/dev/null || die "could not read the existing $zipname"
    [ "$(sha256sum "$T/have/$zipname" | cut -d' ' -f1)" = "$(sha256sum "$zip" | cut -d' ' -f1)" ] \
        || refuse "the release has $zipname with other content than this build (the same serial must not be published twice with different files)"
    echo "$zipname is already there with the same content"
else
    gh release upload "$RELEASE" "$zip" --repo "$REPO" >/dev/null
fi
gh release upload "$RELEASE" "$B/catalog-1.txt" --repo "$REPO" --clobber >/dev/null
echo "published: https://github.com/$REPO/releases/tag/$RELEASE (serial $serial)"
printf '%s\tserial %s\t%s\t%s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$serial" "$RELEASE" "${SKIP:-records}" >> "$PUBLOG" || echo "warning: could not write $PUBLOG" >&2
# the three newest bundles stay (a device holding the previous description still downloads the bundle it names); a failure here
# leaves old bundles behind and does not undo the publish
if ! list=$(gh release view "$RELEASE" --repo "$REPO" --json assets -q '.assets[].name'); then
    echo "warning: could not list the assets to prune old bundles" >&2
    exit 0
fi
old=$(echo "$list" | grep -E '^catalog-1-[0-9]+\.zip$' | sed -E 's/^catalog-1-([0-9]+)\.zip$/\1 &/' | sort -rn | tail -n +4 | cut -d' ' -f2 || true)
for a in $old; do
    if gh release delete-asset "$RELEASE" "$a" --repo "$REPO" --yes >/dev/null; then echo "pruned $a"; else echo "warning: could not delete $a" >&2; fi
done
