#!/bin/sh
# Tests the app catalog on the PC: the serial and content check, the format of the files, every
# app's repository and patch steps in a fake root, and tools/test-kestrel-app.sh once per engine level.  sh tools/test-catalog.sh
#   KESTREL_CATALOG_DIR=DIR   test that catalog folder instead of the project's guest/tools/share/apps (a staged build, say)
here=$(cd "$(dirname "$0")" && pwd)
repo=$here/..
CAT=${KESTREL_CATALOG_DIR:-$repo/guest/tools/share/apps}
CAT=$(cd "$CAT" && pwd -P)
APP=$repo/guest/tools/bin/kestrel-app
T=$(mktemp -d)
trap 'rm -rf "$T"' EXIT
fail=0
ok() { echo "ok   $1"; }
bad() { echo "FAIL $1: $2"; fail=1; }
check() { # NAME EXPECTED COMMAND
    got=$(eval "$3" 2>&1)
    if [ "$got" = "$2" ]; then ok "$1"; else bad "$1" "got '$got', want '$2'"; fi
}

# --gate: the refusals of tools/publish-catalog.sh, each run in its no-upload mode on a
# scratch copy of the catalog, with a fake "published" folder, fake tablet records and the test hooks the command honours only with
# --dry-run.  sh tools/test-catalog.sh --gate      (every key here is a throwaway one made in the scratch folder; no real key is read)
if [ "${1:-}" = --gate ]; then
    PUBSH=$here/publish-catalog.sh
    S=$T/scratch RECS=$T/records PUBD=$T/published
    mkdir -p "$RECS" "$PUBD" "$T/hk" "$T/home/.config/kestrel"
    for n in catalog-signing catalog-test; do
        openssl genpkey -algorithm ed25519 -out "$T/hk/$n.key" 2>/dev/null && openssl pkey -in "$T/hk/$n.key" -pubout -out "$T/hk/$n.pub" || { bad gate-setup "no throwaway key"; echo FAILED; exit 1; }
    done
    cp "$T/hk"/*.key "$T/home/.config/kestrel/"
    export KESTREL_HOOK_KEYS=$T/hk
    # records for the catalog as it is: a pass per app and distribution it lists
    for f in "$CAT"/*.app; do
        id=$(basename "$f" .app)
        h=$(bash "$here/catalog.sh" apphash "$id" --dir "$CAT")
        for d in debian ubuntu fedora arch; do
            grep -qx "$(printf 'retired\t1')" "$f" && continue
            awk -F '\t' -v d="$d" '$1 == "pkgs." d || $1 == "pkgs" { f = 1 } END { exit f ? 0 : 1 }' "$f" || continue
            printf '%s\t2026-01-01T00:00:00Z\tpass\t1\n' "$h" > "$RECS/$id.$d"
        done
    done
    # the published catalog: the project's own, signed with the throwaway key, into $PUBD
    HOME=$T/home KESTREL_CATALOG_PUBDIR=$T/hk KESTREL_CATALOG_SRC=$CAT bash "$here/catalog.sh" build --out "$PUBD" >/dev/null 2>&1 || { bad gate-setup "could not build the published catalog"; echo FAILED; exit 1; }
    fresh() { rm -rf "$S"; cp -R "$CAT" "$S"; }
    bump() { bash "$here/catalog.sh" bump --dir "$S" >/dev/null; }
    gate() { # NAME KEYWORD [ENV=VALUE]... -- [publish arguments]: must exit 1 and say KEYWORD
        n=$1 kw=$2; shift 2
        envs=
        while [ $# -gt 0 ] && [ "$1" != -- ]; do envs="$envs $1"; shift; done
        [ $# -eq 0 ] || shift
        got=$(env KESTREL_PUBLISH_DIR="$S" KESTREL_CATALOG_RECORDS="$RECS" KESTREL_PUBLISHED_DIR="$PUBD" KESTREL_PUBLISH_LOG="$T/publish.log" \
            KESTREL_GATE_TESTS=true $envs sh -c 'exec bash "$0" --dry-run "$@"' "$PUBSH" "$@" 2>&1)
        rc=$?
        if [ $rc = 1 ] && echo "$got" | grep -q "refused: .*$kw"; then ok "gate-$n"; else bad "gate-$n" "rc $rc, want 1 and '$kw': $(echo "$got" | tail -n 2 | tr '\n' ' ')"; fi
    }
    passes() { # NAME [ENV=VALUE]... -- [publish arguments]: must exit 0
        n=$1; shift
        envs=
        while [ $# -gt 0 ] && [ "$1" != -- ]; do envs="$envs $1"; shift; done
        [ $# -eq 0 ] || shift
        if got=$(env KESTREL_PUBLISH_DIR="$S" KESTREL_CATALOG_RECORDS="$RECS" KESTREL_PUBLISHED_DIR="$PUBD" KESTREL_PUBLISH_LOG="$T/publish.log" \
            KESTREL_GATE_TESTS=true $envs sh -c 'exec bash "$0" --dry-run "$@"' "$PUBSH" "$@" 2>&1); then ok "gate-$n"; else bad "gate-$n" "$(echo "$got" | tail -n 2 | tr '\n' ' ')"; fi
    }
    # control: a bump of an unchanged catalog passes
    fresh; bump; passes control --
    # a failing PC test
    fresh; bump; gate pc-test "PC test failed" KESTREL_GATE_TESTS=false --
    # a changed app without a tablet record
    fresh; sed -i 's/^name\tVLC$/name\tVLC media player/' "$S/vlc.app"; bump; gate changed-app-no-record "vlc.debian" --
    # an edit of Chromium's script: Thunderbird (its repository is Chromium's recipe) needs a new record for Ubuntu
    fresh; echo '# edit' >> "$S/chromium.sh"; bump; gate chromium-edit-thunderbird-ubuntu "thunderbird.ubuntu" --
    # an app script that fails its fake-system removal (the real PC tests, so this one takes a minute)
    fresh; sed -i '/^recipe_debian_remove()/,/^}/{/^recipe_debian_remove()/!{/^}/!d}}' "$S/chromium.sh"; bump
    got=$(env KESTREL_PUBLISH_DIR="$S" KESTREL_CATALOG_RECORDS="$RECS" KESTREL_PUBLISHED_DIR="$PUBD" KESTREL_PUBLISH_LOG="$T/publish.log" bash "$PUBSH" --dry-run --skip-device "gate test" 2>&1)
    rc=$?
    if [ $rc = 1 ] && echo "$got" | grep -q 'refused: a PC test failed'; then ok gate-removal-fails; else bad gate-removal-fails "rc $rc: $(echo "$got" | tail -n 2 | tr '\n' ' ')"; fi
    # a serial not higher than the published one
    fresh; gate serial-not-higher "not higher" --
    # an edit without a raised serial
    fresh; sed -i 's/^line\tVideo and music player$/line\tVideo player/' "$S/vlc.app"; gate edit-without-bump "changed since" --
    # a published id missing
    fresh; grep -vx gimp "$S/ORDER" > "$S/ORDER.new"; mv "$S/ORDER.new" "$S/ORDER"; bump; gate published-id-missing "'gimp'" --
    # firefox: missing, retired, with an engine level, without its Arch packages
    fresh; grep -vx firefox "$S/ORDER" > "$S/ORDER.new"; mv "$S/ORDER.new" "$S/ORDER"; bump; gate firefox-missing "'firefox'" --
    fresh; printf 'retired\t1\n' >> "$S/firefox.app"; bump; gate firefox-retired "retired" -- --skip-device "gate test"
    fresh; printf 'needs\t2\n' >> "$S/firefox.app"; bump; gate firefox-needs "engine level" -- --skip-device "gate test"
    fresh; grep -v '^pkgs.arch' "$S/firefox.app" > "$S/f.new"; mv "$S/f.new" "$S/firefox.app"; bump; gate firefox-no-arch "arch" -- --skip-device "gate test"
    # a retired app needs no record (its record is gone here); an app that is not retired does (changed-app-no-record)
    fresh; printf 'retired\t1\n' >> "$S/vlc.app"; bump; mkdir "$T/records2"; cp "$RECS"/* "$T/records2/"; rm -f "$T"/records2/vlc.*
    passes retired-needs-no-record KESTREL_CATALOG_RECORDS="$T/records2" --
    # the published release: bundles with no description, a bundle at or above the new serial, and the recovery flag for both
    rm -rf "$T/pub2" "$T/pub3"; mkdir "$T/pub2" "$T/pub3"
    cp "$PUBD"/catalog-1-*.zip "$T/pub2/"; cp "$PUBD"/* "$T/pub3/"; cp "$PUBD"/catalog-1-*.zip "$T/pub3/catalog-1-99999.zip"
    fresh; bump; gate bundles-without-description "no catalog-1.txt" KESTREL_PUBLISHED_DIR="$T/pub2" --
    passes bundles-without-description-recover KESTREL_PUBLISHED_DIR="$T/pub2" -- --recover
    gate leftover-bundle-above-serial "not higher than catalog-1-99999.zip" KESTREL_PUBLISHED_DIR="$T/pub3" --
    # a bundle padded over 5 MB
    fresh; head -c 6291456 /dev/urandom > "$S/pad.bin"; bump; gate bundle-over-5MB "5 MB" --
    # a catalog signed with the test key
    fresh; bump; gate test-key-signature "test key" KESTREL_PUBLISH_BUILD_EXTRA=--test --
    # the key and release pairs
    fresh; bump; gate test-key-to-catalog-release "test key" -- --test-key --dir "$S"
    fresh; bump; gate real-key-to-test-release "release is 'catalog'" -- --release catalog-test
    fresh; bump; gate test-key-to-other-release "catalog-test" -- --test-key --dir "$S" --release other
    # with the skip flag and a reason, a changed description line passes and the log holds the reason
    fresh; sed -i 's/^line\tVideo and music player$/line\tVideo player/' "$S/vlc.app"; bump
    passes skip-device-text-change -- --skip-device "text-only change of a line"
    if grep -q 'text-only change of a line' "$T/publish.log" 2>/dev/null; then ok gate-publish-log-reason; else bad gate-publish-log-reason "the log has no reason"; fi
    echo
    if [ $fail = 0 ]; then echo "all ok"; else echo "FAILED"; fi
    exit $fail
fi

# (a) the serial and the content hash
if out=$(bash "$here/catalog.sh" check --dir "$CAT" 2>&1); then ok "serial: $out"; else bad catalog-check "$out"; fi

# (b) format
ids=$(cat "$CAT/ORDER")
# an id is a plain name: the loops below split ORDER by words, so a space or a glob character would be read as several ids
b=$(grep -vE '^[a-z0-9][a-z0-9._-]*$' "$CAT/ORDER" | head -n 1)
check order-ids-plain '' 'echo "$b"'
b=
for id in $ids; do [ -f "$CAT/$id.app" ] || b="$b $id"; done
check order-has-file '' 'echo $b'
# the apps of one category sit together in ORDER (a new app goes next to its category's apps, not at the end); the categories are the
# app's AppCatalog.CATEGORIES, and an entry with another category (or none) is exempt
b=
last= seen=" "
for id in $ids; do
    [ -f "$CAT/$id.app" ] || continue
    cat=$(awk -F '\t' '$1 == "category" { v = $2 } END { print v }' "$CAT/$id.app")
    case $cat in internet|office|graphics|media|development) ;; *) continue ;; esac
    if [ "$cat" != "$last" ]; then
        case $seen in *" $cat "*) b="$b $id($cat)" ;; esac
        seen="$seen$cat "; last=$cat
    fi
done
check order-groups-categories '' 'echo $b'
b=$(awk -F '\t' '
    /^#/ || NF == 0 { next }
    { k = $1; d = ""; if (k ~ /\./) { d = k; sub(/^[^.]*\./, "", d); sub(/\..*/, "", k) } }
    k !~ /^(name|line|source|letter|icon|category|needs|retired|launchers|cmds|installed|patched|pkgs|repo|patch|approx)$/ { print FILENAME ": unknown key " $1; next }
    d != "" && d !~ /^(debian|ubuntu|fedora|arch)$/ { print FILENAME ": unknown distribution in " $1; next }
    d != "" && k ~ /^(name|line|source|letter|icon|category|needs|retired|cmds)$/ { print FILENAME ": " $1 " has no distribution"; next }
    d == "" && k ~ /^(pkgs|repo|patch|approx)$/ { print FILENAME ": " $1 " needs a distribution"; next }
    NF != 2 || $2 == "" { print FILENAME ": bad line for " $1 }' "$CAT"/*.app)
check app-keys '' 'echo "$b"'
# the recipes: RECIPES holds recipe, script, keys (tab separated); every repo.* value is one of them
recipes=$(awk -F '\t' '/^#/ || NF == 0 { next } { print $1 }' "$CAT/RECIPES" 2>/dev/null)
b=
for f in "$CAT"/*.app; do
    for r in $(awk -F '\t' '$1 ~ /^repo\./ { print $2 }' "$f"); do
        echo "$recipes" | grep -qxF "$r" || b="$b $(basename "$f"):$r"
    done
done
check repo-in-recipes '' 'echo $b'
b=
while IFS="$(printf '\t')" read -r r s k; do
    case $r in ''|'#'*) continue ;; esac
    [ -f "$CAT/$s.sh" ] || b="$b $s.sh"
    for kf in $k; do [ -f "$CAT/$kf" ] || b="$b $kf"; done
done < "$CAT/RECIPES"
check recipes-files-exist '' 'echo $b'
# a script that mentions a keys/NAME file that no RECIPES line of that script declares
b=
for sh in "$CAT"/*.sh; do
    n=$(basename "$sh" .sh)
    [ "$n" = flags ] && continue
    declared=$(awk -F '\t' -v s="$n" '/^#/ { next } $2 == s { print $3 }' "$CAT/RECIPES" | tr ' ' '\n')
    for kf in $(grep -o 'keys/[A-Za-z0-9._-]*' "$sh" | sort -u); do
        echo "$declared" | grep -qxF "$kf" || b="$b $n.sh:$kf"
    done
done
check script-keys-declared '' 'echo $b'
b=
for id in $ids; do
    ic=$(awk -F '\t' '$1 == "icon" { print $2 }' "$CAT/$id.app")
    [ -f "$CAT/$ic" ] || b="$b $id:$ic"
done
check icons-exist '' 'echo $b'
check no-file-over-1MB '' 'find "$CAT" -type f -size +1048576c'

# (c) every app that has a repository or a patch: set up, patch, unpatch, remove, per distribution it lists; no file of its record
# (/var/lib/kestrel/apps/ID.*) is left
export KESTREL_DESKTOPD_TEST=1
for id in $ids; do
    for d in debian ubuntu fedora arch; do
        has=$(awk -F '\t' -v d="$d" '$1 == "pkgs." d || $1 == "pkgs" { f = 1 } END { print f + 0 }' "$CAT/$id.app")
        [ "$has" = 1 ] || continue
        rp=$(awk -F '\t' -v k="repo.$d" '$1 == k { print $2 }' "$CAT/$id.app")
        pt=$(awk -F '\t' -v k="patch.$d" '$1 == k { print $2 }' "$CAT/$id.app")
        [ -n "$rp$pt" ] || continue
        R=$T/root-$id-$d
        rm -rf "$R"
        mkdir -p "$R/etc" "$R/run/kestrel-desktopd" "$R/usr/share/applications"
        printf 'ID=%s\n' "$([ $d = arch ] && echo archarm || echo $d)" > "$R/etc/os-release"
        : > "$R/run/kestrel-desktopd/test-no-key-refresh"
        inst=$(awk -F '\t' -v d="$d" '$1 == "installed." d || $1 == "installed" { print $2; exit }' "$CAT/$id.app" | cut -d' ' -f1)
        [ -z "$inst" ] || { mkdir -p "$R$(dirname "$inst")"; echo fake > "$R$inst"; }
        run() { KESTREL_APP_TEST=1 KESTREL_APP_CAT=$CAT KESTREL_APP_ROOT=$R sh "$APP" "$@"; }
        out=$({
            [ -z "$rp" ] || run __repo-setup "$id" || echo "step __repo-setup failed"
            [ -z "$pt" ] || run __patch "$id" || echo "step __patch failed"
            [ -z "$pt" ] || run __unpatch "$id" || echo "step __unpatch failed"
            [ -z "$rp" ] || run __repo-remove "$id" || echo "step __repo-remove failed"
        } 2>&1)
        left=$(ls "$R/var/lib/kestrel/apps/$id".* 2>/dev/null)
        if [ -n "$left" ]; then bad "steps-$id-$d" "record left: $left"
        elif echo "$out" | grep -q '^step '; then bad "steps-$id-$d" "$(echo "$out" | grep '^step ' | head -n 1)"
        else ok "steps-$id-$d"; fi
        rm -rf "$R"
    done
done

# (d) kestrel-app once per engine level, from 1 to the highest "needs" of the catalog (at most the current level)
cur=$(sed -n 1p "$repo/guest/tools/CATALOG_ENGINE")
top=$(cat "$CAT"/*.app | awk -F '\t' '$1 == "needs" && $2 ~ /^[0-9]+$/ && $2 + 0 > m { m = $2 + 0 } END { print m + 0 }')
[ "$top" -ge 1 ] || top=1
if [ "$top" -gt "$cur" ]; then bad "engine-level" "an entry needs level $top, guest/tools/CATALOG_ENGINE is $cur"; top=$cur; fi
L=1
while [ "$L" -le "$top" ]; do
    if [ "$L" = "$cur" ]; then prog=$APP; else prog=$repo/tests/engines/$L/kestrel-app; fi
    if [ ! -f "$prog" ]; then
        bad "engine-$L" "tests/engines/$L/kestrel-app is missing (see tests/engines/README)"
    elif KESTREL_CATALOG_APP=$prog KESTREL_CATALOG_DIR=$CAT KESTREL_CATALOG_LEVEL=$L sh "$here/test-kestrel-app.sh" > "$T/engine-$L.log" 2>&1; then
        ok "engine-$L: test-kestrel-app.sh passes"
    else
        bad "engine-$L" "test-kestrel-app.sh failed: $(grep -m3 '^FAIL' "$T/engine-$L.log" | tr '\n' ' ')"
    fi
    L=$((L + 1))
done

echo
if [ $fail = 0 ]; then echo "all ok"; else echo "FAILED"; fi
exit $fail
