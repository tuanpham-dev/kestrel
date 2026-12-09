#!/bin/sh
# Tests kestrel-app (guest/tools/bin/kestrel-app) and its catalog (guest/tools/share/apps) on the PC, in a fake
# root: no package manager, no network.  sh tools/test-kestrel-app.sh
#   KESTREL_APP_TEST=1            switches on the test variables (kestrel-app ignores them otherwise)
#   KESTREL_APP_ROOT=DIR          prefixes every system path (markers, /etc, /var/lib/kestrel, /usr/local)
#   KESTREL_APP_FAKE_PM=DIR       the package manager's dry runs and queries are files of DIR
# Fixtures: tests/fixtures/apps/ (state/ is a fake root with its expected states; the dry-run outputs of apt,
# dnf and pacman were captured once from real systems).
here=$(cd "$(dirname "$0")" && pwd)
repo=$here/..
#   KESTREL_CATALOG_APP=FILE      the kestrel-app under test (default: the project's); tools/test-catalog.sh runs the engines
#   KESTREL_CATALOG_DIR=DIR       the catalog under test (default: the project's guest/tools/share/apps)
#   KESTREL_CATALOG_LEVEL=N       the program under test is a copy that has engine level N
APP=${KESTREL_CATALOG_APP:-$repo/guest/tools/bin/kestrel-app}
CAT=${KESTREL_CATALOG_DIR:-$repo/guest/tools/share/apps}
FIX=$repo/tests/fixtures/apps
OVL=$repo/tests/fixtures/catalog
T=$(mktemp -d)
sleeperpid=
bsleepers=
trap '[ -z "$sleeperpid" ] || kill "$sleeperpid" 2>/dev/null; [ -z "$bsleepers" ] || kill $bsleepers 2>/dev/null; rm -rf "$T"' EXIT
CAT=$(cd "$CAT" && pwd -P)
# the front end asks pgrep whether kestrel-desktopd runs: here only this run's own fake installers (under $T) count, so that a
# second run of the tests at the same time (tools/test-catalog.sh runs this script too) is never taken for the installer
realpgrep=$(command -v pgrep || true)
if [ -n "$realpgrep" ]; then
    mkdir -p "$T/bin"
    printf '#!/bin/sh\nexec %s -f "(^|/)sh %s/[^ ]*kestrel-desktopd( |\\$)"\n' "$realpgrep" "$T" > "$T/bin/pgrep"
    chmod +x "$T/bin/pgrep"
    PATH=$T/bin:$PATH
    export PATH
fi
OWNCAT=$(cd "$repo/guest/tools/share/apps" && pwd -P)
if [ -n "${KESTREL_CATALOG_LEVEL:-}" ]; then
    mkdir -p "$T/engine/bin" "$T/engine/share"
    cp "$repo/guest/session/share/desktop-sets.tsv" "$T/engine/share/desktop-sets.tsv"
    cp "$APP" "$T/engine/bin/kestrel-app"
    echo "$KESTREL_CATALOG_LEVEL" > "$T/engine/CATALOG_ENGINE"
    APP=$T/engine/bin/kestrel-app
fi
fail=0
check() { # NAME EXPECTED COMMAND (evaluated; stdout and stderr compared)
    got=$(eval "$3" 2>&1)
    if [ "$got" = "$2" ]; then echo "ok   $1"; else echo "FAIL $1: got '$got', want '$2'"; fail=1; fi
}
checkrc() { # NAME EXPECTED_STATUS COMMAND
    eval "$3" >/dev/null 2>&1
    rc=$?
    if [ "$rc" = "$2" ]; then echo "ok   $1"; else echo "FAIL $1: exit status $rc, want $2"; fail=1; fi
}
app() { KESTREL_APP_TEST=1 KESTREL_APP_CAT=${APPCAT:-$CAT} KESTREL_APP_ROOT=$ROOT KESTREL_APP_FAKE_PM=${FAKE:-} sh "$APP" "$@"; }
# a copy of the catalog under test with an overlay of tests/fixtures/catalog laid over it (ORDER.add lines are appended to ORDER)
overlay() { # NAME OVERLAY: prints the copy's folder
    rm -rf "$T/cat-$1"
    cp -R "$CAT" "$T/cat-$1"
    for of in "$OVL/$2"/*; do
        case ${of##*/} in ORDER.add) grep -vxF -f "$T/cat-$1/ORDER" "$of" >> "$T/cat-$1/ORDER" || true ;; *) cp -R "$of" "$T/cat-$1/" ;; esac
    done
    echo "$T/cat-$1"
}
newroot() { # NAME DISTRO-ID: a fake root (os-release, no key refresh over the network)
    ROOT=$T/$1
    rm -rf "$ROOT"
    mkdir -p "$ROOT/etc" "$ROOT/run/kestrel-desktopd" "$ROOT/usr/share/applications"
    printf 'ID=%s\n' "$2" > "$ROOT/etc/os-release"
    : > "$ROOT/run/kestrel-desktopd/test-no-key-refresh"
}
touchf() { mkdir -p "$(dirname "$1")"; echo "${2:-fake}" > "$1"; }
export KESTREL_DESKTOPD_TEST=1

# --- the catalog
ids=$(cat "$CAT/ORDER")
# the ids of the project's own catalog that this one has: the format rules below are the project's; a test catalog's added entries
# (an unknown key or category on purpose) are checked by tools/test-catalog.sh
own_ids=$(grep -xF -f "$OWNCAT/ORDER" "$CAT/ORDER" || true)
# whether the catalog under test retires ID on DISTRO (a retired entry is hidden and refused where it is not installed)
retired_in() { awk -F '\t' -v d="$2" '$1 == "retired" || $1 == "retired." d { f = 1 } END { exit !f }' "$CAT/$1.app"; }
check order-not-empty-has-firefox yes 'echo "$ids" | grep -qxF firefox && echo yes'
bad=
for id in $ids; do [ -f "$CAT/$id.app" ] || bad="$bad $id"; done
check order-has-file '' 'echo $bad'
bad=
for f in "$CAT"/*.app; do b=$(basename "$f" .app); grep -qxF "$b" "$CAT/ORDER" || bad="$bad $b"; done
check file-in-order '' 'echo $bad'
# only known keys: name line source letter icon category needs retired launchers cmds installed patched pkgs repo patch approx,
# and a bundle's bundle-version bundle-file bundle-size bundle-unpacked bundle-sha256 bundle-url and about
# (launchers, installed, patched, pkgs, repo, patch and approx per distribution; needs, retired, the bundle keys and about for all of them)
bad=$(awk -F '\t' '
    /^#/ || NF == 0 { next }
    { k = $1; d = ""; if (k ~ /\./) { d = k; sub(/^[^.]*\./, "", d); sub(/\..*/, "", k) } }
    k !~ /^(name|line|source|letter|icon|category|needs|retired|launchers|cmds|installed|patched|pkgs|repo|patch|approx|bundle-version|bundle-file|bundle-size|bundle-unpacked|bundle-sha256|bundle-url|about)$/ { print FILENAME ": unknown key " $1; next }
    d != "" && d !~ /^(debian|ubuntu|fedora|arch)$/ { print FILENAME ": unknown distribution in " $1; next }
    d != "" && k ~ /^(name|line|source|letter|icon|category|needs|retired|cmds|bundle-version|bundle-file|bundle-size|bundle-unpacked|bundle-sha256|bundle-url|about)$/ { print FILENAME ": " $1 " has no distribution" ; next }
    d == "" && k ~ /^(pkgs|repo|patch|approx)$/ { print FILENAME ": " $1 " needs a distribution"; next }
    NF != 2 || $2 == "" { print FILENAME ": bad line for " $1 }' $(for id in $own_ids; do echo "$CAT/$id.app"; done))
check only-known-keys '' 'echo "$bad"'
bad=
for id in $ids; do
    for k in name line letter installed launchers; do
        awk -F '\t' -v k="$k" '$1 == k || index($1, k ".") == 1 { f = 1 } END { exit !f }' "$CAT/$id.app" || bad="$bad $id:$k"
    done
done
check required-keys '' 'echo $bad'
# every app has one known category (the Install apps filter)
bad=
for id in $own_ids; do
    c=$(awk -F '\t' '$1 == "category" { print $2 }' "$CAT/$id.app")
    case $c in internet|office|graphics|media|development|system) ;; *) bad="$bad $id:$c" ;; esac
done
check categories-valid '' 'echo $bad'
# every app has an icon: a PNG under icons/ of at most 50 KB, a line in icons/SOURCES, and nothing else in the folder
bad=
for id in $ids; do
    ic=$(awk -F '\t' '$1 == "icon" { print $2 }' "$CAT/$id.app")
    case $ic in icons/*.png) ;; *) bad="$bad $id:icon-key"; continue ;; esac
    [ -f "$CAT/$ic" ] || { bad="$bad $id:missing"; continue; }
    [ "$(head -c 8 "$CAT/$ic" | od -An -tx1 | tr -d ' \n')" = 89504e470d0a1a0a ] || bad="$bad $id:not-png"
    [ "$(wc -c < "$CAT/$ic")" -le 51200 ] || bad="$bad $id:over-50KB"
    # (a line for the file: a test entry may borrow another app's icon, so the line need not carry its own id)
    awk -F '\t' -v f="$ic" '$2 == f { ok = 1 } END { exit !ok }' "$CAT/icons/SOURCES" || bad="$bad $id:no-SOURCES-line"
done
for f in "$CAT"/icons/*.png; do grep -q "icon	icons/$(basename "$f")$" "$CAT"/*.app || bad="$bad unused:$(basename "$f")"; done
check icons-complete '' 'echo $bad'
# the patch recipes name a hook file that has the functions they need
bad=
for id in $ids; do
    for p in $(awk -F '\t' '$1 ~ /^patch/ { print $2 }' "$CAT/$id.app" | sed 's/ .*//' | sort -u); do
        [ -f "$CAT/$id.sh" ] || bad="$bad $id.sh"
    done
done
check patch-hooks '' 'echo $bad'
# an id that is not a catalog name is refused, whatever it looks like
ROOT=$T/none
for bad in '../x' 'a/b' '..' '' 'nope' 'GIMP' 'gimp;id' 'gimp.app'; do
    checkrc "refuse-id-[$bad]" 2 'app check "$bad"'
    checkrc "refuse-id-pkgs-[$bad]" 2 'app __pkgs "$bad"'
    checkrc "refuse-id-plan-[$bad]" 2 'app __plan-remove "$bad"'
done
check usage-status 2 'app frob >/dev/null 2>&1; echo $?'

# --- the catalog folder, RECIPES, needs, retired, catalog
if [ -z "${KESTREL_CATALOG_LEVEL:-}" ] && [ "$CAT" = "$OWNCAT" ] && [ -z "${KESTREL_CATALOG_APP:-}" ]; then
    check catalog-built-in "built-in $(sed -n 1p "$CAT/SERIAL")" 'ROOT=$T/none; app catalog'
else
    check catalog-kind '1' 'ROOT=$T/none; app catalog | grep -cE "^(built-in|downloaded) [0-9]+$"'
fi
check catalog-hash "$(sed -n 2p "$CAT/SERIAL")" 'ROOT=$T/none; app catalog --hash'
# a RECIPES line that names a missing script fails
c=$(overlay recipes levels)
sed 's/^debian\tchromium\t/debian\tnosuchscript\t/' "$CAT/RECIPES" > "$c/RECIPES"
newroot rc-missing ubuntu
APPCAT=$c
checkrc recipes-missing-script-fails 1 'app __repo-setup thunderbird'
check recipes-missing-script-says 'kestrel-app: nosuchscript.sh is missing' 'app __repo-setup thunderbird'
check recipes-unknown-recipe-says "kestrel-app: unknown repository recipe 'debian'" 'sed "/^debian\t/d" "$CAT/RECIPES" > "$c/RECIPES"; app __repo-setup thunderbird'
APPCAT=
# an entry that needs a higher engine level is neither listed nor valid; one with an unknown key is ignored there
c=$(overlay levels levels)
APPCAT=$c
newroot lv debian
# (the kestrel-* entries the catalog under test has besides this overlay's come first in ORDER, then the overlay's two that this engine level can list)
others=$(grep '^kestrel-' "$CAT/ORDER" | grep -vxF -f "$OVL/levels/ORDER.add" | tr '\n' ' ')
check level-listed-ones "${others}kestrel-unknown kestrel-games" 'app list | awk -F "\t" "/^kestrel-/ { print \$1 }" | tr "\n" " " | sed "s/ \$//"'
checkrc level-99-refused 2 'app check kestrel-needs'
checkrc level-99-pkgs-refused 2 'app __pkgs kestrel-needs'
check level-ok-pkgs sl 'app __pkgs kestrel-unknown'
APPCAT=
# the same entry at a higher engine level is there (the engine level is the program's, not the catalog's)
if [ -z "${KESTREL_CATALOG_LEVEL:-}" ]; then
    mkdir -p "$T/engine99/bin" "$T/engine99/share"; cp "$repo/guest/session/share/desktop-sets.tsv" "$T/engine99/share/"; cp "$APP" "$T/engine99/bin/kestrel-app"; echo 99 > "$T/engine99/CATALOG_ENGINE"
    check level-99-engine-lists "$(echo "${others}kestrel-games kestrel-needs kestrel-unknown" | tr ' ' '\n' | sort | tr '\n' ' ' | sed 's/ $//')" 'KESTREL_APP_TEST=1 KESTREL_APP_CAT=$c KESTREL_APP_ROOT=$ROOT sh "$T/engine99/bin/kestrel-app" list | awk -F "\t" "/^kestrel-/ { print \$1 }" | sort | tr "\n" " " | sed "s/ \$//"'
fi
# a retired entry is listed only while its marker file is there; it is never installed or offered again
c=$(overlay retired retired)
APPCAT=$c
newroot rt debian
check retired-hidden '0' 'app list | grep -c "^vlc"'
check retired-pkgs-refused 'kestrel-app: vlc is no longer offered' 'app __pkgs vlc'
checkrc retired-pkgs-status 1 'app __pkgs vlc'
touchf "$ROOT/usr/share/applications/vlc.desktop"
check retired-installed-listed 'vlc	installed	VLC' 'app list | grep "^vlc"'
check retired-installed-pkgs 'vlc' 'app __pkgs vlc'
check retired-installed-install-refused 'kestrel-app: vlc is no longer offered' 'app install vlc'
check retired-installed-multi-refused 'kestrel-app: vlc is no longer offered' 'app install gimp vlc'
check retired-others-listed '1' 'app list | grep -c "^gimp"'
APPCAT=
# the installed case with an app that is commonly installed (Firefox, retired by the overlay): hidden until installed, then listed
# as installed with its packages (for Remove), and still refused for a new install
c=$(overlay retired-installed retired-installed)
APPCAT=$c
newroot rti debian
check retired-firefox-hidden '0' 'app list | grep -c "^firefox"'
touchf "$ROOT/usr/lib/firefox-esr/firefox-esr"
check retired-firefox-installed-listed 'firefox	installed	Firefox' 'app list | grep "^firefox"'
check retired-firefox-installed-pkgs 'firefox-esr' 'app __pkgs firefox'
check retired-firefox-install-refused 'kestrel-app: firefox is no longer offered' 'app install firefox'
APPCAT=
# rule parity with the app (AppCatalogTest reads the same files): needs, retired per distribution, exact ORDER lines, untrimmed fields
# (the fixture is what engine level 1 lists: a copy of the program under test at level 1 reads it)
PAR=$repo/tests/fixtures/catalog-parity
APPCAT=$PAR/catalog
mkdir -p "$T/engine1p/bin" "$T/engine1p/share"; cp "$repo/guest/session/share/desktop-sets.tsv" "$T/engine1p/share/"; cp "$APP" "$T/engine1p/bin/kestrel-app"; echo 1 > "$T/engine1p/CATALOG_ENGINE"
for d in debian fedora; do
    newroot par-$d $d
    check parity-$d "$(cat "$PAR/expected.$d")" 'KESTREL_APP_TEST=1 KESTREL_APP_CAT=$APPCAT KESTREL_APP_ROOT=$ROOT sh "$T/engine1p/bin/kestrel-app" list | cut -f1,3'
done
APPCAT=
# the catalog pin (KESTREL_APP_CATALOG) of kestrel-desktopd: only a physical store/N folder with an ORDER file counts; in test mode
# the two allowed paths are under the fake root, so the real checks run
if [ -z "${KESTREL_CATALOG_LEVEL:-}" ]; then   # (a copy at another level has no catalog of its own to fall back to)
newroot pin debian
ROOT=$(cd "$ROOT" && pwd -P)
mkdir -p "$ROOT/opt/kestrel/catalog/store/7" "$ROOT/opt/kestrel/catalog/store/7x" "$ROOT/var/log/kestrel"
cp "$CAT/ORDER" "$ROOT/opt/kestrel/catalog/store/7/ORDER"; echo 7 > "$ROOT/opt/kestrel/catalog/store/7/SERIAL"
cp "$CAT/ORDER" "$ROOT/opt/kestrel/catalog/store/7x/ORDER"
ln -s 7 "$ROOT/opt/kestrel/catalog/store/8"
pinapp() { KESTREL_APP_TEST=1 KESTREL_APP_ROOT=$ROOT KESTREL_APP_CATALOG=$1 sh "$APP" catalog; }
S=$ROOT/opt/kestrel/catalog/store
check pin-accepted 'downloaded 7' 'pinapp "$S/7"'
: > "$ROOT/var/log/kestrel/desktop-install.log"
for bad in "$S/7x" "$S/7/../7" "$S/8" "$S/7/" "$ROOT/tmp"; do
    : > "$ROOT/var/log/kestrel/desktop-install.log"
    check "pin-ignored $bad" 'built-in' 'pinapp "$bad" | cut -d" " -f1'
    check "pin-ignored-logged $bad" '1' 'grep -c "is not a catalog folder" "$ROOT/var/log/kestrel/desktop-install.log"'
done
fi

# --- packages of the catalog equal this table (debian|ubuntu|fedora|arch; - = none)
g1() { # ID DEBIAN UBUNTU FEDORA ARCH
    i=$1; shift
    # a catalog under test (a downloaded one) may not have the app
    echo "$ids" | grep -qxF "$i" || return 0
    for d in debian ubuntu fedora arch; do
        want=$1; shift
        newroot g1-$d $( [ $d = arch ] && echo archarm || echo $d )
        [ "$want" = - ] && want="ERR"
        retired_in "$i" "$d" && want="ERR" # (the catalog under test retires it: refused where it is not installed)
        got=$(app __pkgs "$i" 2>/dev/null) || got=ERR
        if [ "$got" = "$want" ]; then :; else echo "FAIL g1 $i on $d: got '$got', want '$want'"; fail=1; fi
    done
}
lo='libreoffice-writer libreoffice-calc libreoffice-impress'
g1 firefox firefox-esr firefox firefox firefox
g1 chromium chromium chromium chromium chromium
g1 google-chrome google-chrome-stable google-chrome-stable google-chrome-stable -
g1 vscode code code code -
g1 libreoffice "$lo libreoffice-gtk3" "$lo libreoffice-gtk3" "$lo" libreoffice-fresh
g1 thunderbird thunderbird thunderbird thunderbird thunderbird
g1 gimp gimp gimp gimp gimp
g1 inkscape inkscape inkscape inkscape inkscape
g1 krita krita krita krita krita
g1 blender blender blender blender -
g1 vlc vlc vlc vlc vlc
g1 kdenlive kdenlive kdenlive kdenlive kdenlive
g1 obs-studio obs-studio obs-studio obs-studio -
g1 audacity audacity audacity audacity audacity
g1 qbittorrent qbittorrent qbittorrent qbittorrent qbittorrent
echo "ok   g1-packages"

# --- list, check, __pkgs
ROOT=$FIX/state/root
# (the fixture's states for the project's apps, and "missing" for what a test catalog adds: the fixture root holds nothing of those)
want_states=$(for id in $ids; do
    st=$(awk -F '\t' -v i="$id" '$1 == i { print $2; f = 1 } END { if (!f) print "missing" }' "$FIX/state/expected.tsv")
    # (the fixture root is a Debian: a retired entry that is not installed there is not listed)
    if [ "$st" = missing ] && retired_in "$id" debian; then continue; fi
    # (and an entry that needs a higher engine level than the program under test has is not listed at all)
    n=$(awk -F '\t' '$1 == "needs" { print $2 }' "$CAT/$id.app")
    if [ -n "$n" ] && [ "$n" -gt "${KESTREL_CATALOG_LEVEL:-$(cat "$repo/guest/tools/CATALOG_ENGINE")}" ]; then continue; fi
    printf '%s\t%s\n' "$id" "$st"
done)
check list-state-fixture "$want_states" 'app list | cut -f1,2'
check list-names 'Firefox' 'app list | sed -n 1p | cut -f3'
check list-lines "$(echo "$want_states" | wc -l)" 'echo $(app list | wc -l)'
check check-installed-symlink 'installed' 'app check gimp'
checkrc check-installed-status 0 'app check gimp'
check check-broken-symlink 'missing' 'app check inkscape'
checkrc check-missing-status 1 'app check inkscape'
check check-unpatched 'unpatched' 'app check vscode'
checkrc check-unpatched-status 1 'app check vscode'
check pkgs-debian 'firefox-esr' 'app __pkgs firefox'
# list --full (the Install apps window's reader): the first three fields are list's, line for line; the engine levels older
# than the command have no such option
if [ -z "${KESTREL_CATALOG_LEVEL:-}" ] || [ "$KESTREL_CATALOG_LEVEL" = "$(cat "$repo/guest/tools/CATALOG_ENGINE")" ]; then
check listfull-first-three "$(app list)" 'app list --full | cut -f1,2,3'
check listfull-eight-fields '' 'app list --full | awk -F "\t" "NF != 8 { print }"'
check listfull-gimp "gimp	installed	GIMP	graphics	$CAT/icons/gimp.png	Photo editor		" 'app list --full | grep "^gimp	"'
checkrc listfull-bad-argument 2 'app list --fulll'
checkrc listfull-two-arguments 2 'app list --full x'
newroot lf1 debian
touchf "$ROOT/usr/share/applications/gimp.desktop"
rm -rf "$T/cat-lf"; cp -R "$CAT" "$T/cat-lf"; sed 's|^icon\t.*|icon\ticons/none.png|' "$CAT/gimp.app" > "$T/cat-lf/gimp.app"
check listfull-no-icon-file "gimp	installed	GIMP	graphics		Photo editor		" 'APPCAT=$T/cat-lf app list --full | grep "^gimp	"'
check listfull-debian-no-suffix '0' 'app list --full | cut -f6 | grep -c "Also updates" || true'
# the last field is the "about" key, empty when the entry has none
rm -rf "$T/cat-ab"; cp -R "$CAT" "$T/cat-ab"; printf 'about\tA longer text, with commas.\n' >> "$T/cat-ab/gimp.app"
check listfull-about "A longer text, with commas." 'APPCAT=$T/cat-ab app list --full | grep "^gimp	" | cut -f7'
check listfull-about-empty "" 'APPCAT=$T/cat-ab app list --full | grep "^inkscape	" | cut -f7'
# the last field is a bundle's download size, empty for other entries
check listfull-bundle-size-empty "" 'app list --full | grep "^gimp	" | cut -f8'
newroot lf2 archarm
check listfull-arch-suffix "gimp	missing	GIMP	graphics	$CAT/icons/gimp.png	Photo editor · Also updates the system		" 'app list --full | grep "^gimp	"'
check listfull-arch-every-line '0' 'app list --full | cut -f6 | grep -vc " · Also updates the system\$" || true'
check list-arch-plain-unchanged "$(app list | cut -f1,3 | sed -n 1p)" 'app list | cut -f1,3 | sed -n 1p'
ROOT=$FIX/state/root
fi
check distro-debian debian 'app __distro'
newroot arm archarm
check distro-archarm arch 'app __distro'
newroot arm2 ubuntu; printf 'ID=ubuntu\nID_LIKE=debian\n' > "$ROOT/etc/os-release"
check distro-ubuntu ubuntu 'app __distro'
newroot arch1 archarm
check unavailable-arch unavailable 'app check google-chrome'
check unavailable-pkgs-error 'google-chrome is not available on arch' 'app __pkgs google-chrome'
touchf "$ROOT/opt/google/chrome/chrome"
check installed-wins-over-unavailable unpatched 'app check google-chrome'
newroot fedora1 fedora
check fedora-line 'Firefox installed' 'touchf "$ROOT/usr/lib64/firefox/firefox"; echo $(app list | sed -n 1p | cut -f3 | tr -d "\n") $(app check firefox)'

# --- repository recipes and keys
# key_refresh with fixture keys: the same primary key with a later expiry is accepted, another key refused,
# no gpg keeps the shipped key
if command -v gpg >/dev/null 2>&1; then
    H=$T/gh; mkdir -m 700 "$H"
    gpg --homedir "$H" -q --batch --passphrase '' --quick-generate-key 'Vendor <v@example.org>' ed25519 sign 1y 2>/dev/null
    FP=$(gpg --homedir "$H" --list-keys --with-colons 2>/dev/null | awk -F: '$1 == "fpr" { print $10; exit }')
    mkdir -p "$T/keys"
    gpg --homedir "$H" --armor --export "$FP" > "$T/keys/shipped.asc"
    gpg --homedir "$H" -q --batch --passphrase '' --quick-set-expire "$FP" 2y 2>/dev/null
    gpg --homedir "$H" --armor --export "$FP" > "$T/keys/renewed.asc"
    H2=$T/gh2; mkdir -m 700 "$H2"
    gpg --homedir "$H2" -q --batch --passphrase '' --quick-generate-key 'Other <o@example.org>' ed25519 sign 1y 2>/dev/null
    gpg --homedir "$H2" --armor --export > "$T/keys/other.asc"
    eval "$(sed -n '/^# --- files and keys/,/^# --- end key refresh/p' "$APP")"
    TEST=1 R=$T/kr GPG=gpg
    mkdir -p "$R"
    kr() { # DOWNLOAD [GPG]: key_refresh over a shipped key; prints a verdict
        GPG=${2:-gpg}
        cp "$T/keys/shipped.asc" "$T/keys/dest.asc"
        key_refresh "$T/keys/shipped.asc" "file://$1" "$T/keys/dest.asc"
        if cmp -s "$T/keys/dest.asc" "$1"; then echo accepted
        elif cmp -s "$T/keys/dest.asc" "$T/keys/shipped.asc"; then echo kept
        else echo changed; fi
    }
    check key-refresh-renewed accepted 'kr "$T/keys/renewed.asc"'
    check key-refresh-other-key kept 'kr "$T/keys/other.asc"'
    check key-refresh-no-gpg kept 'kr "$T/keys/renewed.asc" no-such-gpg-program'
    check key-refresh-no-download kept 'kr "$T/keys/missing.asc"'
    GPG=gpg
    gpg --dearmor < "$T/keys/shipped.asc" > "$T/keys/shipped.gpg"
    cp "$T/keys/shipped.gpg" "$T/keys/dest.gpg"
    key_refresh "$T/keys/shipped.gpg" "file://$T/keys/renewed.asc" "$T/keys/dest.gpg"
    gpg --dearmor < "$T/keys/renewed.asc" > "$T/keys/renewed.gpg"
    check key-refresh-binary-form 'binary' 'cmp -s "$T/keys/dest.gpg" "$T/keys/renewed.gpg" && echo binary'
    # the test switch: no refresh at all
    mkdir -p "$R/run/kestrel-desktopd"; : > "$R/run/kestrel-desktopd/test-no-key-refresh"
    check key-refresh-switch kept 'kr "$T/keys/renewed.asc"'
    TEST= R=
else
    skipped=$((skipped + 1)); echo "SKIP key_refresh cases: no gpg"
fi

putkey() { echo "$1" > "$ROOT$2"; }
# VS Code on Debian: the entry and key at the package's own paths, debconf's switch, one record; remove leaves nothing of Microsoft's
newroot deb1 debian
check vscode-debian-setup-status 0 'app __repo-setup vscode; echo $?'
check vscode-debian-entry 'URIs: https://packages.microsoft.com/repos/code' 'grep ^URIs "$ROOT/etc/apt/sources.list.d/vscode.sources"'
check vscode-debian-key-is-shipped yes 'cmp -s "$ROOT/usr/share/keyrings/microsoft.gpg" "$CAT/keys/microsoft.gpg" && echo yes'
check vscode-debian-debconf 'code code/add-microsoft-repo boolean false' 'cat "$ROOT/debconf-selections"'
check vscode-debian-record '/usr/share/keyrings/microsoft.gpg
/etc/apt/sources.list.d/vscode.sources' 'sort -r "$ROOT/var/lib/kestrel/apps/vscode.repo"'
check vscode-debian-idempotent same 'a=$(find "$ROOT/etc" "$ROOT/usr" "$ROOT/var" -type f | sort | xargs cat | md5sum); app __repo-setup vscode; b=$(find "$ROOT/etc" "$ROOT/usr" "$ROOT/var" -type f | sort | xargs cat | md5sum); [ "$a" = "$b" ] && echo same'
check vscode-debian-remove-status 0 'app __repo-remove vscode; echo $?'
check vscode-debian-remove-clean '' 'grep -rl microsoft "$ROOT/etc/apt" "$ROOT/usr/share/keyrings" "$ROOT/var/lib/kestrel" 2>/dev/null; true'
check vscode-debian-no-record-left no 'ls "$ROOT/var/lib/kestrel/apps/vscode.repo" >/dev/null 2>&1 && echo yes || echo no'
check vscode-debian-debconf-purged 'purge code' 'tail -n 1 "$ROOT/debconf-selections"'
# the package already deleted the entry (Debian's postrm): remove tolerates it
newroot deb2 debian
app __repo-setup vscode; rm -f "$ROOT/etc/apt/sources.list.d/vscode.sources" "$ROOT/usr/share/keyrings/microsoft.gpg"
checkrc vscode-remove-tolerates-deleted 0 'app __repo-remove vscode'
# a hand-written Microsoft entry and no record: setup writes nothing, remove leaves it as it was
newroot deb3 debian
mkdir -p "$ROOT/etc/apt/sources.list.d"
printf 'deb [signed-by=/usr/share/keyrings/ms.gpg] https://packages.microsoft.com/repos/code stable main\n' > "$ROOT/etc/apt/sources.list.d/mine.list"
cp "$ROOT/etc/apt/sources.list.d/mine.list" "$T/mine.before"
app __repo-setup vscode; app __repo-remove vscode
check own-entry-unchanged same 'cmp -s "$ROOT/etc/apt/sources.list.d/mine.list" "$T/mine.before" && echo same'
check own-entry-alone 'mine.list' 'ls "$ROOT/etc/apt/sources.list.d"'
check own-entry-no-record no 'ls "$ROOT/var/lib/kestrel/apps/vscode.repo" >/dev/null 2>&1 && echo yes || echo no'
# Chrome on Debian: the vendor's own file and key, the defaults file
newroot deb4 ubuntu
app __repo-setup google-chrome
check chrome-apt-entry 'URIs: https://dl.google.com/linux/chrome-stable/deb/' 'grep ^URIs "$ROOT/etc/apt/sources.list.d/google-chrome.sources"'
check chrome-apt-signed-by 'Signed-By: /usr/share/keyrings/google-chrome.gpg' 'grep ^Signed-By "$ROOT/etc/apt/sources.list.d/google-chrome.sources"'
check chrome-apt-defaults 'repo_add_once="false"' 'cat "$ROOT/etc/default/google-chrome"'
check chrome-apt-one-source '1' 'echo $(grep -l "dl.google.com" "$ROOT"/etc/apt/sources.list.d/* | wc -l)'
app __repo-remove google-chrome
check chrome-apt-remove-clean '' 'find "$ROOT/etc" "$ROOT/usr/share/keyrings" "$ROOT/var/lib/kestrel" -type f | grep -v os-release | grep -v "/run/"; true'
# a defaults file somebody else wrote stays
newroot deb5 debian
touchf "$ROOT/etc/default/google-chrome" 'repo_add_once="true"'
app __repo-setup google-chrome; app __repo-remove google-chrome
check chrome-defaults-not-ours 'repo_add_once="true"' 'cat "$ROOT/etc/default/google-chrome"'
# Fedora: VS Code's repository (the rpm adds none) and Chrome's, with the key copy and skip_if_unavailable
newroot fed1 fedora
app __repo-setup vscode; app __repo-setup google-chrome
check vscode-fedora-repo 'packages.microsoft.com/yumrepos/vscode' 'sed -n "s/^baseurl=//p" "$ROOT/etc/yum.repos.d/vscode.repo" | sed "s|https://||"'
check vscode-fedora-gpgcheck 'gpgcheck=1 gpgkey=file:///etc/pki/rpm-gpg/kestrel-microsoft.asc skip_if_unavailable=1' 'echo $(grep -E "^(gpgcheck|skip_if_unavailable|gpgkey)=" "$ROOT/etc/yum.repos.d/vscode.repo" | sort | tr "\n" " ")'
check chrome-fedora-repo 'baseurl=https://dl.google.com/linux/chrome/rpm/stable/aarch64' 'grep ^baseurl "$ROOT/etc/yum.repos.d/google-chrome.repo"'
check fedora-keys 'yes yes' 'echo $(cmp -s "$ROOT/etc/pki/rpm-gpg/kestrel-microsoft.asc" "$CAT/keys/microsoft.asc" && echo yes) $(cmp -s "$ROOT/etc/pki/rpm-gpg/kestrel-google.asc" "$CAT/keys/google.asc" && echo yes)'
app __repo-remove vscode; app __repo-remove google-chrome
check fedora-remove-clean '' 'find "$ROOT/etc" "$ROOT/var/lib/kestrel" -type f | grep -v os-release; true'
# Arch has no vendor repositories and no recipe
newroot arch2 archarm
check arch-no-repo-vscode 0 'app __repo-setup vscode; echo $?'
# a test-keep-key key is not overwritten
newroot deb6 debian
mkdir -p "$ROOT/usr/share/keyrings"; echo wrong > "$ROOT/usr/share/keyrings/microsoft.gpg"
: > "$ROOT/run/kestrel-desktopd/test-keep-key"
app __repo-setup vscode
check keep-key wrong 'cat "$ROOT/usr/share/keyrings/microsoft.gpg"'
# without the switch a key somebody else put there (another fingerprint, on no record) is never overwritten: the setup fails
rm -f "$ROOT/run/kestrel-desktopd/test-keep-key"
# (without gpg the fingerprints cannot be compared: the key is left alone and the setup goes on)
checkrc key-unrecorded-different-fails $(command -v gpg >/dev/null 2>&1 && echo 1 || echo 0) 'app __repo-setup vscode'
check key-unrecorded-different-kept wrong 'cat "$ROOT/usr/share/keyrings/microsoft.gpg"'
# a key Kestrel wrote (recorded) is replaced by the shipped one
newroot deb6b debian
app __repo-setup vscode; echo wrong > "$ROOT/usr/share/keyrings/microsoft.gpg"; app __repo-setup vscode
check key-recorded-replaced yes 'cmp -s "$ROOT/usr/share/keyrings/microsoft.gpg" "$CAT/keys/microsoft.gpg" && echo yes'
# Ubuntu: Chromium and Thunderbird share Debian's repository; the last one removed deletes it
newroot ub1 ubuntu
app __repo-setup chromium; app __repo-setup thunderbird
check debian-entry-two-stanzas 2 'echo $(grep -c ^Types "$ROOT/etc/apt/sources.list.d/debian-chromium.sources")'
check debian-entry-suites 'Suites: trixie Suites: trixie-security' 'echo $(grep ^Suites "$ROOT/etc/apt/sources.list.d/debian-chromium.sources" | tr "\n" " ")'
check debian-pin-thunderbird '1001' 'awk "/^Package: thunderbird/ { f = 1 } f && /^Pin-Priority/ { print \$2; exit }" "$ROOT/etc/apt/preferences.d/debian-chromium"'
check debian-key-shipped yes 'cmp -s "$ROOT/etc/apt/keyrings/kestrel-debian-archive.asc" "$CAT/keys/debian-archive.asc" && echo yes'
check debian-two-records '3 3' 'echo $(wc -l < "$ROOT/var/lib/kestrel/apps/chromium.repo") $(wc -l < "$ROOT/var/lib/kestrel/apps/thunderbird.repo")'
app __repo-remove chromium
check debian-entry-stays yes 'test -f "$ROOT/etc/apt/sources.list.d/debian-chromium.sources" && test -f "$ROOT/etc/apt/preferences.d/debian-chromium" && echo yes'
check debian-record-chromium-gone no 'ls "$ROOT/var/lib/kestrel/apps/chromium.repo" >/dev/null 2>&1 && echo yes || echo no'
app __repo-remove thunderbird
check debian-entry-gone '' 'find "$ROOT/etc/apt" -type f | grep -i debian; true'
# the user's own file of that name is left alone
newroot ub2 ubuntu
mkdir -p "$ROOT/etc/apt/sources.list.d"; echo mine > "$ROOT/etc/apt/sources.list.d/debian-chromium.sources"
app __repo-setup chromium; app __repo-remove chromium
check debian-entry-user-file mine 'cat "$ROOT/etc/apt/sources.list.d/debian-chromium.sources"'
# Mozilla (Ubuntu): __setup writes the pins and the entry, no network, no record; remove keeps them
newroot ub3 ubuntu
app __setup
check mozilla-setup-files 'mozilla.sources kestrel-no-snapd mozilla' 'echo $(ls "$ROOT/etc/apt/sources.list.d") $(ls "$ROOT/etc/apt/preferences.d" | tr "\n" " " | sed "s/ *$//")'
check mozilla-key-shipped yes 'cmp -s "$ROOT/etc/apt/keyrings/packages.mozilla.org.asc" "$CAT/keys/mozilla.asc" && echo yes'
app __repo-setup firefox; app __repo-remove firefox
check mozilla-remove-keeps yes 'test -f "$ROOT/etc/apt/sources.list.d/mozilla.sources" && test ! -e "$ROOT/var/lib/kestrel/apps/firefox.repo" && echo yes'
newroot deb7 debian
app __setup
check setup-debian-nothing '' 'find "$ROOT/etc/apt" 2>/dev/null; true'
# Kestrel's Mesa: while the app's Mesa is mounted at /opt/kestrel/mesa, dpkg skips the kestrel-mesa package's files there (an
# upgrade of the package under the read-only mount left dpkg broken); without the mount the file goes again
mesamount() { # yes|no: the fake root's mount table, with or without the app's Mesa
    mkdir -p "$ROOT/proc/self"
    { echo '20 1 259:32 / / rw - f2fs /dev/root rw'
      [ "$1" = yes ] && echo '35 20 259:32 /data/app.kestrel.linux/files/guest-mesa/db5d /opt/kestrel/mesa ro,nosuid - f2fs /dev/block/userdata ro'
      echo '36 20 259:32 /data/app.kestrel.linux/files/guest-tools/0b9d /opt/kestrel/tools ro - f2fs /dev/block/userdata ro'; } > "$ROOT/proc/self/mountinfo"
}
mesacfg() { if [ -f "$ROOT/etc/dpkg/dpkg.cfg.d/kestrel-mesa-mount" ]; then grep -v '^#' "$ROOT/etc/dpkg/dpkg.cfg.d/kestrel-mesa-mount"; else echo none; fi; }
newroot deb8 debian
mkdir -p "$ROOT/etc/dpkg/dpkg.cfg.d"
mesamount yes
app __setup
check mesa-dpkg-setup-mounted 'path-exclude=/opt/kestrel/mesa/*' 'mesacfg'
check mesa-dpkg-no-temp '' 'ls -A "$ROOT/etc/dpkg/dpkg.cfg.d" | grep -vx kestrel-mesa-mount; true'
app __mesa-dpkg
check mesa-dpkg-again-same 'path-exclude=/opt/kestrel/mesa/*' 'mesacfg'
mesamount no
app __mesa-dpkg
check mesa-dpkg-unmounted-removed none 'mesacfg'
# the person's own file of that name stays, mount or not
echo 'path-exclude=/usr/share/doc/*' > "$ROOT/etc/dpkg/dpkg.cfg.d/kestrel-mesa-mount"
app __mesa-dpkg
check mesa-dpkg-own-file-kept 'path-exclude=/usr/share/doc/*' 'mesacfg'
rm -f "$ROOT/etc/dpkg/dpkg.cfg.d/kestrel-mesa-mount"
# /opt/kestrel/mesa-old or a path below it is not the mount
printf '35 20 259:32 /x /opt/kestrel/mesa-old ro - f2fs /dev/b ro\n35 20 259:32 /x /opt/kestrel/mesa/lib ro - f2fs /dev/b ro\n' > "$ROOT/proc/self/mountinfo"
app __mesa-dpkg
check mesa-dpkg-other-path none 'mesacfg'
newroot ub9 ubuntu
mkdir -p "$ROOT/etc/dpkg/dpkg.cfg.d"
mesamount yes
app __setup
check mesa-dpkg-ubuntu 'path-exclude=/opt/kestrel/mesa/*' 'mesacfg'
# no dpkg configuration folder (Fedora, Arch): nothing is written
newroot fed9 fedora
mesamount yes
app __mesa-dpkg
check mesa-dpkg-fedora-nothing '' 'find "$ROOT/etc" -path "*dpkg*"; true'

# --- patches
# flags.sh: the chromium options are those of the session package's file (the sandbox rule apart)
cmp_flags() {
    a=$(sh -c '. "$1"; kestrel_flags chromium' sh "$CAT/flags.sh" | tr ' ' '\n' | grep -v -- --no-sandbox | sort)
    b=$(CHROMIUM_FLAGS= sh -c '. "$1"; echo $CHROMIUM_FLAGS' sh "$repo/guest/session/chromium/kestrel-wayland" | tr ' ' '\n' | grep -v '^$' | grep -v -- --no-sandbox | sort)
    [ -n "$a" ] && [ "$a" = "$b" ] && echo same || echo different
}
# (a catalog under test with its own flags.sh, the options overlay, adds one option to chromium and chrome: it then differs from the session file)
OPT=; want_same=same
if ! cmp -s "$CAT/flags.sh" "$OWNCAT/flags.sh"; then OPT=' --kestrel-test-option'; want_same=different; fi
check flags-equal-session-file "$want_same" 'cmp_flags'
check flags-chrome "--ozone-platform=wayland --enable-wayland-ime --wayland-text-input-version=3$OPT" 'sh -c ". \"$CAT/flags.sh\"; kestrel_flags chrome"'
check flags-electron '--ozone-platform=wayland --enable-wayland-ime --wayland-text-input-version=3' 'sh -c ". \"$CAT/flags.sh\"; kestrel_flags electron"'
# Chromium on Debian: kestrel-apps in /etc/chromium.d, a marker, idempotent; unpatch removes both
newroot p1 debian
touchf "$ROOT/usr/bin/chromium"
check chromium-unpatched unpatched 'app check chromium'
app __patch chromium
check chromium-debian-file 'yes' 'grep -q "kestrel_flags chromium" "$ROOT/etc/chromium.d/kestrel-apps" && echo yes'
check chromium-debian-marker 'blocknew /etc/chromium.d/kestrel-apps' 'cat "$ROOT/var/lib/kestrel/apps/chromium.patched"'
check chromium-patched installed 'app check chromium'
check chromium-debian-idempotent same 'a=$(cat "$ROOT/etc/chromium.d/kestrel-apps" "$ROOT/var/lib/kestrel/apps/chromium.patched" | md5sum); app __patch chromium; b=$(cat "$ROOT/etc/chromium.d/kestrel-apps" "$ROOT/var/lib/kestrel/apps/chromium.patched" | md5sum); [ "$a" = "$b" ] && echo same'
check chromium-debian-one-block 1 'echo $(grep -c "^# kestrel-begin" "$ROOT/etc/chromium.d/kestrel-apps")'
# the options file is shell: starts with Kestrel's options in a shell with the bundle's flags.sh
check chromium-debian-runs 'yes' 'sed "s|/opt/kestrel/tools/share/apps|$CAT|g" "$ROOT/etc/chromium.d/kestrel-apps" > "$T/ka.sh"; case $(CHROMIUM_FLAGS=--x sh -c ". \"$T/ka.sh\"; echo \$CHROMIUM_FLAGS") in "--x --ozone-platform=wayland"*) echo yes;; esac'
# the session package's kestrel-wayland reads the catalog's flags.sh at every launch (a catalog's options reach the next start)
check session-file-reads-flags 'yes' 'sed "s|/opt/kestrel/tools/share/apps|$CAT|g" "$repo/guest/session/chromium/kestrel-wayland" > "$T/kw.sh"; a=$(CHROMIUM_FLAGS=--x sh -c ". \"$T/kw.sh\"; echo \$CHROMIUM_FLAGS"); b=$(CHROMIUM_FLAGS=--x sh -c ". \"$CAT/flags.sh\"; echo \"\$CHROMIUM_FLAGS \$(kestrel_flags chromium)\""); [ "$a" = "$b" ] && echo yes'
# the session package's kestrel-wayland appears: kestrel-apps goes at the next refresh, options apply once
touchf "$ROOT/etc/chromium.d/kestrel-wayland" 'export CHROMIUM_FLAGS=x'
app __refresh
check chromium-refresh-drops-kestrel-apps '' 'ls "$ROOT/etc/chromium.d"| grep -v kestrel-wayland; ls "$ROOT/var/lib/kestrel/apps/chromium.patched" 2>/dev/null; true'
check chromium-wayland-is-patch installed 'app check chromium'
app __patch chromium
check chromium-debian-writes-nothing 'kestrel-wayland' 'ls "$ROOT/etc/chromium.d"'
app __unpatch chromium
check unpatch-keeps-session-file yes 'test -f "$ROOT/etc/chromium.d/kestrel-wayland" && echo yes'
# __unpatch removes what __patch wrote
newroot p1b debian
touchf "$ROOT/usr/bin/chromium"; app __patch chromium; app __unpatch chromium
check chromium-debian-unpatch '' 'find "$ROOT/etc" "$ROOT/var" -type f | grep -v os-release; true'
# Fedora: a block in chromium.conf (other content kept) and the helper's mode, restored by unpatch
newroot p2 fedora
touchf "$ROOT/usr/share/applications/chromium-browser.desktop"
mkdir -p "$ROOT/etc/chromium" "$ROOT/usr/lib64/chromium-browser"
printf '# vendor\nCHROMIUM_FLAGS=""\n' > "$ROOT/etc/chromium/chromium.conf"
touchf "$ROOT/usr/lib64/chromium-browser/chrome-sandbox"; chmod 755 "$ROOT/usr/lib64/chromium-browser/chrome-sandbox"
app __patch chromium
check chromium-fedora-block 'yes' 'grep -q "CHROMIUM_FLAGS=.*kestrel_flags" "$ROOT/etc/chromium/chromium.conf" && head -n 1 "$ROOT/etc/chromium/chromium.conf" | grep -q "^# vendor" && echo yes'
check chromium-fedora-mode 4755 'stat -c %a "$ROOT/usr/lib64/chromium-browser/chrome-sandbox"'
check chromium-fedora-marker 'block /etc/chromium/chromium.conf mode 0755 /usr/lib64/chromium-browser/chrome-sandbox' 'echo $(cat "$ROOT/var/lib/kestrel/apps/chromium.patched")'
app __patch chromium
check chromium-fedora-marker-stable 'block /etc/chromium/chromium.conf mode 0755 /usr/lib64/chromium-browser/chrome-sandbox' 'echo $(cat "$ROOT/var/lib/kestrel/apps/chromium.patched")'
check chromium-fedora-one-block 1 'echo $(grep -c "^# kestrel-begin" "$ROOT/etc/chromium/chromium.conf")'
chmod 755 "$ROOT/usr/lib64/chromium-browser/chrome-sandbox"   # a package update resets it
app __refresh
check chromium-fedora-refresh-mode 4755 'stat -c %a "$ROOT/usr/lib64/chromium-browser/chrome-sandbox"'
app __unpatch chromium
check chromium-fedora-unpatch-mode 755 'stat -c %a "$ROOT/usr/lib64/chromium-browser/chrome-sandbox"'
check chromium-fedora-unpatch-block '# vendor CHROMIUM_FLAGS=""' 'echo $(cat "$ROOT/etc/chromium/chromium.conf")'
# rpm keeps the edited config of a removed package as chromium.conf.rpmsave: the block goes from it too
app __patch chromium
mv "$ROOT/etc/chromium/chromium.conf" "$ROOT/etc/chromium/chromium.conf.rpmsave"
app __unpatch chromium
check chromium-fedora-unpatch-rpmsave 'no' 'grep -rq kestrel-begin "$ROOT/etc/chromium" && echo yes || echo no'
# Arch: a static block of three flags in /etc/chromium-flags.conf, created when missing
newroot p3 archarm
touchf "$ROOT/usr/bin/chromium"
app __patch chromium
ARCHOPT=; if grep -q kestrel-test-option "$CAT/chromium.sh"; then ARCHOPT=' --kestrel-test-option'; fi
check chromium-arch-block "# kestrel-begin --ozone-platform=wayland --enable-wayland-ime --wayland-text-input-version=3$ARCHOPT # kestrel-end" 'echo $(cat "$ROOT/etc/chromium-flags.conf")'
check chromium-arch-marker 'blocknew /etc/chromium-flags.conf' 'cat "$ROOT/var/lib/kestrel/apps/chromium.patched"'
check chromium-arch-installed installed 'app check chromium'
app __patch chromium
check chromium-arch-idempotent 1 'echo $(grep -c "^# kestrel-begin" "$ROOT/etc/chromium-flags.conf")'
app __unpatch chromium
check chromium-arch-unpatch-deletes-file no 'ls "$ROOT/etc/chromium-flags.conf" >/dev/null 2>&1 && echo yes || echo no'
# Arch with a flags file of the user's: the block is added at the end and only it goes
newroot p3b archarm
touchf "$ROOT/usr/bin/chromium"; printf -- '--force-dark-mode\n' > "$ROOT/etc/chromium-flags.conf"
app __patch chromium
check chromium-arch-keeps-user-flags '--force-dark-mode' 'head -n 1 "$ROOT/etc/chromium-flags.conf"'
app __unpatch chromium
check chromium-arch-user-flags-restored '--force-dark-mode' 'cat "$ROOT/etc/chromium-flags.conf"'
# Chrome and VS Code: wrappers and shadow launchers
newroot p4 debian
touchf "$ROOT/opt/google/chrome/chrome"
printf '[Desktop Entry]\nName=Google Chrome\nExec=/usr/bin/google-chrome-stable %%U\n[Desktop Action new-window]\nExec=/usr/bin/google-chrome-stable\n' > "$ROOT/usr/share/applications/google-chrome.desktop"
touchf "$ROOT/usr/share/code/code"
printf '[Desktop Entry]\nExec=/usr/share/code/code --no-sandbox %%F\n' > "$ROOT/usr/share/applications/code.desktop"
printf '[Desktop Entry]\nExec=/usr/share/code/code --open-url %%U\n' > "$ROOT/usr/share/applications/code-url-handler.desktop"
check chrome-unpatched unpatched 'app check google-chrome'
app __patch google-chrome; app __patch vscode
check chrome-wrappers 'code google-chrome google-chrome-stable' 'echo $(ls "$ROOT/usr/local/bin" | sort)'
check chrome-wrapper-exec 'exec /opt/google/chrome/google-chrome $flags "$@"' 'tail -n 1 "$ROOT/usr/local/bin/google-chrome-stable"'
check chrome-wrapper-kind 'flags=$(kestrel_flags chrome)' 'sed -n "s/^ *\(flags=\$(.*\)/\1/p" "$ROOT/usr/local/bin/google-chrome-stable"'
check code-wrapper-exec 'exec /usr/share/code/bin/code $flags "$@"' 'tail -n 1 "$ROOT/usr/local/bin/code"'
check code-wrapper-kind 'flags=$(kestrel_flags electron)' 'sed -n "s/^ *\(flags=\$(.*\)/\1/p" "$ROOT/usr/local/bin/code"'
check chrome-wrapper-executable yes 'test -x "$ROOT/usr/local/bin/code" && echo yes'
check chrome-launchers 'code.desktop code-url-handler.desktop google-chrome.desktop' 'echo $(ls "$ROOT/usr/local/share/applications" | sort)'
check chrome-launcher-exec 'Exec=/usr/local/bin/google-chrome-stable %U Exec=/usr/local/bin/google-chrome-stable' 'echo $(grep ^Exec "$ROOT/usr/local/share/applications/google-chrome.desktop")'
check code-launcher-exec 'Exec=/usr/local/bin/code --open-url %U' 'grep ^Exec "$ROOT/usr/local/share/applications/code-url-handler.desktop"'
check chrome-vendor-launcher-untouched 'Exec=/usr/bin/google-chrome-stable %U' 'grep ^Exec "$ROOT/usr/share/applications/google-chrome.desktop" | head -n 1'
check chrome-patched installed 'app check google-chrome'
# a wrapper runs: it passes Kestrel's options in front of the arguments
mkdir -p "$T/fakeopt/opt/kestrel/tools/share/apps"
printf '#!/bin/sh\necho "$@"\n' > "$T/fake-chrome"; chmod 755 "$T/fake-chrome"
sed "s|exec /opt/google/chrome/google-chrome|exec $T/fake-chrome|; s|/opt/kestrel/tools/share/apps|$CAT|g" "$ROOT/usr/local/bin/google-chrome-stable" > "$T/wrap.sh"
check chrome-wrapper-runs "--ozone-platform=wayland --enable-wayland-ime --wayland-text-input-version=3$OPT https://example.org" 'sh "$T/wrap.sh" https://example.org'
a=$(cat "$ROOT/usr/local/bin/code" "$ROOT/var/lib/kestrel/apps/vscode.patched" | md5sum)
app __patch vscode
check wrapper-idempotent same 'b=$(cat "$ROOT/usr/local/bin/code" "$ROOT/var/lib/kestrel/apps/vscode.patched" | md5sum); [ "$a" = "$b" ] && echo same'
# refresh: an app whose binary is gone loses its files; one still there is patched again
rm -f "$ROOT/usr/share/code/code"
app __refresh
check refresh-drops-vscode 'google-chrome google-chrome-stable' 'echo $(ls "$ROOT/usr/local/bin" | sort)'
check refresh-drops-vscode-launchers 'google-chrome.desktop' 'ls "$ROOT/usr/local/share/applications"'
check refresh-drops-marker no 'ls "$ROOT/var/lib/kestrel/apps/vscode.patched" >/dev/null 2>&1 && echo yes || echo no'
rm -f "$ROOT/usr/local/bin/google-chrome"
app __refresh
check refresh-repatches-chrome yes 'test -x "$ROOT/usr/local/bin/google-chrome" && echo yes'
# VS Code from Microsoft's package names its launchers com.microsoft.VSCode*.desktop (Debian's names are code*): both
# get a shadow launcher that starts the wrapper, and the marker lists exactly those and the wrapper
newroot p4b fedora
touchf "$ROOT/usr/share/code/code"
printf '[Desktop Entry]\nExec=/usr/share/code/code --no-sandbox %%F\n' > "$ROOT/usr/share/applications/com.microsoft.VSCode.desktop"
printf '[Desktop Entry]\nExec=/usr/share/code/code --open-url %%U\n' > "$ROOT/usr/share/applications/com.microsoft.VSCode.UrlHandler.desktop"
app __patch vscode
check vscode-ms-launchers 'com.microsoft.VSCode.desktop com.microsoft.VSCode.UrlHandler.desktop' 'echo $(ls "$ROOT/usr/local/share/applications" | sort)'
check vscode-ms-launcher-exec 'Exec=/usr/local/bin/code --no-sandbox %F' 'grep ^Exec "$ROOT/usr/local/share/applications/com.microsoft.VSCode.desktop"'
check vscode-ms-urlhandler-exec 'Exec=/usr/local/bin/code --open-url %U' 'grep ^Exec "$ROOT/usr/local/share/applications/com.microsoft.VSCode.UrlHandler.desktop"'
check vscode-ms-marker '/usr/local/bin/code /usr/local/share/applications/com.microsoft.VSCode.desktop /usr/local/share/applications/com.microsoft.VSCode.UrlHandler.desktop' 'echo $(sort "$ROOT/var/lib/kestrel/apps/vscode.patched")'
# refresh: a .repo record whose app is missing is removed (an install cut off by a stop); one whose app is there stays
newroot p5 debian
app __repo-setup vscode; app __repo-setup google-chrome
touchf "$ROOT/opt/google/chrome/chrome"
app __refresh
check refresh-repo-missing-app 'google-chrome.repo' 'ls "$ROOT/var/lib/kestrel/apps"'
check refresh-repo-clean 'google-chrome.sources' 'ls "$ROOT/etc/apt/sources.list.d"'
# a patch needs the app installed and refuses an app without one
newroot p6 debian
checkrc patch-not-installed 1 'app __patch vscode'
touchf "$ROOT/usr/bin/vlc"; touchf "$ROOT/usr/share/applications/vlc.desktop"
checkrc patch-none 1 'app __patch vlc'
# unpatch never deletes outside its folders
newroot p7 debian
mkdir -p "$ROOT/var/lib/kestrel/apps" "$ROOT/home"; echo keep > "$ROOT/home/file"
printf '/home/file\n/etc/../home/file\n' > "$ROOT/var/lib/kestrel/apps/vscode.patched"
app __unpatch vscode
check unpatch-outside-folders keep 'cat "$ROOT/home/file"'

# --- removal plans: the package manager's answers are the captured files
fake() { # PM-FILE... : a fake package-manager directory
    FAKE=$T/fake.$$; rm -rf "$FAKE"; mkdir -p "$FAKE"
}
plan() { app __plan-remove "$1"; }
# apt: vlc alone; the unrelated auto-removable package (figlet) is not in the plan, its own orphans are
newroot r1 debian; fake
echo vlc > "$FAKE/installed"
cp "$FIX/apt-remove-vlc.txt" "$FAKE/apt-remove"
cp "$FIX/apt-remove-vlc-autoremove.txt" "$FAKE/apt-autoremove-remove"
cp "$FIX/apt-remove-autoremove-unrelated.txt" "$FAKE/apt-autoremove"
pout=$(plan vlc)
check apt-vlc-ok-line 'ok vlc' 'echo "$pout" | cut -d" " -f1,2'
check apt-vlc-orphans 'vlc-plugin-qt libqt5core5t64' 'for n in vlc-plugin-qt libqt5core5t64; do echo "$pout" | tr " " "\n" | grep -qx $n && printf "%s " $n; done | sed "s/ $//"'
check apt-vlc-no-unrelated no 'echo "$pout" | tr " " "\n" | grep -qx figlet && echo yes || echo no'
check apt-vlc-count 27 'echo $(echo "$pout" | wc -w | awk "{print \$1 - 1}")'
# apt: a dependent package refuses the removal and is named
cp "$FIX/apt-remove-vlc-dependent.txt" "$FAKE/apt-remove"
cp "$FIX/apt-remove-vlc-autoremove-dependent.txt" "$FAKE/apt-autoremove-remove"
cp "$FIX/apt-remove-autoremove-dependent.txt" "$FAKE/apt-autoremove"
check apt-vlc-dependent 'refused kdep-test' 'plan vlc'
# apt: LibreOffice (four packages); nothing orphaned that was orphaned before
newroot r2 debian; fake
printf 'libreoffice-writer\nlibreoffice-calc\nlibreoffice-impress\n' > "$FAKE/installed"
grep '^Remv libreoffice-\(writer\|calc\|impress\) ' "$FIX/apt-remove-libreoffice.txt" > "$FAKE/apt-remove"
cp "$FIX/apt-remove-libreoffice.txt" "$FAKE/apt-autoremove-remove"
printf 'Reading package lists...\n' > "$FAKE/apt-autoremove"
pout=$(plan libreoffice)
check apt-libreoffice-ok-line 'ok libreoffice-writer libreoffice-calc libreoffice-impress' 'echo "$pout" | cut -d" " -f1-4'
check apt-libreoffice-count 75 'echo $(echo "$pout" | wc -w | awk "{print \$1 - 1}")'
# apt: not installed
newroot r2b debian; fake; : > "$FAKE/installed"
checkrc plan-not-installed 1 'plan vlc'
check plan-not-installed-message 'kestrel-app: vlc is not installed' 'plan vlc'
# apt: a package of Kestrel's desktop sets among the orphans: only the app's own packages go
newroot r3 debian; fake
echo vlc > "$FAKE/installed"
cp "$FIX/apt-remove-vlc.txt" "$FAKE/apt-remove"
cp "$FIX/apt-remove-vlc-autoremove.txt" "$FAKE/apt-autoremove-remove"
cp "$FIX/apt-remove-autoremove-unrelated.txt" "$FAKE/apt-autoremove"
printf 'debian\tall\tminimal\tfirefox-esr vlc-bin\n' > "$T/sets.tsv"
check guard-drops-orphans 'ok vlc' 'KESTREL_APP_SETS=$T/sets.tsv plan vlc'
printf 'debian\tall\tminimal\t@thunderbird vlc-bin\n' > "$T/sets2.tsv"
check guard-expands-at-names 'ok vlc' 'KESTREL_APP_SETS=$T/sets2.tsv plan vlc'
printf 'debian\tall\tminimal\t@thunderbird vlc-bin-\n' > "$T/sets3.tsv"
check guard-ignores-removals-and-others 'ok' 'KESTREL_APP_SETS=$T/sets3.tsv plan vlc | cut -d" " -f1'
printf 'debian\tall\tminimal\tvlc\n' > "$T/sets4.tsv"
check guard-skips-the-app-itself 'ok' 'KESTREL_APP_SETS=$T/sets4.tsv plan vlc | cut -d" " -f1'
check guard-kestrel-star 'ok vlc' 'sed "s/^Remv vlc-bin/Remv kestrel-thing/" "$FIX/apt-remove-vlc-autoremove.txt" > "$FAKE/apt-autoremove-remove"; plan vlc'
cp "$FIX/apt-remove-vlc-autoremove.txt" "$FAKE/apt-autoremove-remove"
# apt: the last check refuses when the simulation removes more
cp "$FIX/apt-remove-vlc.txt" "$FAKE/apt-remove"
{ sed -n 's/^Remv \([^ ]*\) .*/Remv \1 [1]/p' "$FIX/apt-remove-vlc-autoremove.txt" | grep -v figlet; echo 'Remv surprise [1]'; } > "$FAKE/apt-final"
check final-check-refuses 'refused surprise' 'plan vlc'
# dnf
newroot r4 fedora; fake
echo vlc > "$FAKE/installed"
cp "$FIX/dnf-remove-vlc.txt" "$FAKE/dnf-remove"
pout=$(plan vlc)
check dnf-vlc-ok 'ok vlc' 'echo "$pout" | cut -d" " -f1,2'
check dnf-vlc-orphans yes 'echo "$pout" | tr " " "\n" | grep -qx vlc-libs && echo yes'
check dnf-vlc-count 48 'echo $(echo "$pout" | wc -w | awk "{print \$1 - 1}")'
cp "$FIX/dnf-remove-vlc-dependent.txt" "$FAKE/dnf-remove"
check dnf-vlc-case-two 'ok vlc' 'plan vlc | cut -d" " -f1,2'
cp "$FIX/dnf-remove-vlc-cli.txt" "$FAKE/dnf-remove"
check dnf-dependents-refuse 'refused vlc vlc-gui-ncurses vlc-cli' 'plan vlc'
newroot r4b fedora; fake
printf 'libreoffice-writer\nlibreoffice-calc\nlibreoffice-impress\n' > "$FAKE/installed"
cp "$FIX/dnf-remove-libreoffice.txt" "$FAKE/dnf-remove"
check dnf-libreoffice 'ok libreoffice-writer libreoffice-calc libreoffice-impress' 'plan libreoffice | cut -d" " -f1-4'
# pacman
newroot r5 archarm; fake
echo vlc > "$FAKE/installed"
cp "$FIX/pacman-remove-vlc-print-format.txt" "$FAKE/pacman-remove"
pout=$(plan vlc)
check pacman-vlc-ok 'ok vlc' 'echo "$pout" | cut -d" " -f1,2'
check pacman-vlc-orphans yes 'echo "$pout" | tr " " "\n" | grep -qx qt5-base && echo yes'
check pacman-vlc-count 48 'echo $(echo "$pout" | wc -w | awk "{print \$1 - 1}")'
cp "$FIX/pacman-remove-vlc.txt" "$FAKE/pacman-remove"
check pacman-vlc-plain-format 'ok vlc' 'plan vlc | cut -d" " -f1,2'
cp "$FIX/pacman-remove-vlc-cli-dependent.txt" "$FAKE/pacman-remove"
check pacman-dependent-refuses 'refused vlc-gui-qt' 'plan vlc'
cp "$FIX/pacman-remove-vlc-cli-dependent-plain.txt" "$FAKE/pacman-remove"
check pacman-dependent-refuses-plain 'refused vlc-gui-qt' 'plan vlc'
newroot r5b archarm; fake
echo libreoffice-fresh > "$FAKE/installed"
cp "$FIX/pacman-remove-libreoffice.txt" "$FAKE/pacman-remove"
check pacman-libreoffice 'ok libreoffice-fresh' 'plan libreoffice | cut -d" " -f1,2'
# a failed dry run is not a refusal
newroot r6 debian; fake
echo vlc > "$FAKE/installed"
checkrc plan-dry-run-fails 1 'plan vlc'
FAKE=

# --- regressions
# the apt plan refuses what it cannot read as plain removals
newroot f1 debian; fake
echo vlc > "$FAKE/installed"
cp "$FIX/apt-remove-vlc-autoremove.txt" "$FAKE/apt-autoremove-remove"
cp "$FIX/apt-remove-autoremove-unrelated.txt" "$FAKE/apt-autoremove"
cp "$FIX/apt-remove-vlc-purge.txt" "$FAKE/apt-remove"
check f1-apt-purg-refuses 'refused vlc-config' 'plan vlc'
cp "$FIX/apt-remove-vlc-inst.txt" "$FAKE/apt-remove"
check f1-apt-inst-refuses 'refused libnew' 'plan vlc'
printf 'Reading package lists...\nRemv other [1]\n' > "$FAKE/apt-remove"
check f1-apt-remove-without-P-refuses 'refused other vlc' 'plan vlc'
printf 'libreoffice-writer\nlibreoffice-gtk3\n' > "$FAKE/installed"
grep '^Remv libreoffice-writer ' "$FIX/apt-remove-libreoffice.txt" > "$FAKE/apt-remove"
check f1-apt-P-not-in-remv-refuses 'refused libreoffice-gtk3' 'plan libreoffice'
# a failed or odd autoremove dry run: only the app's own packages go
echo vlc > "$FAKE/installed"; cp "$FIX/apt-remove-vlc.txt" "$FAKE/apt-remove"
echo 100 > "$FAKE/apt-autoremove-remove.rc"
check f1-apt-autoremove-fails-only-P 'ok vlc' 'plan vlc'
rm -f "$FAKE/apt-autoremove-remove.rc"
echo 100 > "$FAKE/apt-autoremove.rc"
check f1-apt-plain-autoremove-fails-only-P 'ok vlc' 'plan vlc'
rm -f "$FAKE/apt-autoremove.rc"
{ cat "$FIX/apt-remove-vlc-autoremove.txt"; echo 'Inst libnew (1 x)'; } > "$FAKE/apt-autoremove-remove"
check f1-apt-autoremove-with-inst-only-P 'ok vlc' 'plan vlc'
# dnf: a section the parser does not know refuses (rows count whatever their section)
newroot f1b fedora; fake; echo vlc > "$FAKE/installed"
cp "$FIX/dnf-remove-vlc-unknown-section.txt" "$FAKE/dnf-remove"
check f1-dnf-unknown-section-refuses 'refused newpkg' 'plan vlc'
printf 'Package Arch Version Repository Size\nRemoving:\n vlc aarch64 1 fedora 1 KiB\n vlc-extra aarch64 1 fedora 1 KiB\n\nTransaction Summary:\n Removing: 2 packages\n' > "$FAKE/dnf-remove"
check f1-dnf-removing-rows-not-P-refuse 'refused vlc-extra' 'plan vlc'
printf 'Removing:\n vlc aarch64 1 fedora 1 KiB\n' > "$FAKE/dnf-remove"
checkrc f1-dnf-no-summary-fails 1 'plan vlc'
cp "$FIX/dnf-remove-vlc.txt" "$FAKE/dnf-remove"
awk '/^Transaction Summary:/ { print "Installing:"; print " x aarch64 1 fedora 1 KiB"; print "" } { print }' "$FIX/dnf-remove-vlc.txt" > "$FAKE/dnf-final"
check f1-dnf-final-extra-refuses 'refused x' 'plan vlc'
rm -f "$FAKE/dnf-final"
# a missing sets file, or one without this distribution's lines, plans nothing
newroot f1c debian; fake; echo vlc > "$FAKE/installed"
cp "$FIX/apt-remove-vlc.txt" "$FAKE/apt-remove"; cp "$FIX/apt-remove-vlc-autoremove.txt" "$FAKE/apt-autoremove-remove"; cp "$FIX/apt-remove-autoremove-unrelated.txt" "$FAKE/apt-autoremove"
checkrc f1-no-sets-file-fails 1 'KESTREL_APP_SETS=$T/nowhere.tsv plan vlc'
check f1-no-sets-file-message "kestrel-app: Kestrel's desktop sets are missing, so a removal cannot be planned" 'KESTREL_APP_SETS=$T/nowhere.tsv plan vlc'
printf 'fedora\tall\tminimal\tfirefox\n' > "$T/other.tsv"
checkrc f1-sets-without-distro-fails 1 'KESTREL_APP_SETS=$T/other.tsv plan vlc'

# the files of the old kestrel-browser (Ubuntu) are adopted, so Thunderbird's pin and trixie-security arrive
newroot f2 ubuntu
mkdir -p "$ROOT/etc/apt/sources.list.d" "$ROOT/etc/apt/preferences.d"
cp "$FIX/old-debian-chromium.sources" "$ROOT/etc/apt/sources.list.d/debian-chromium.sources"
cp "$FIX/old-debian-chromium.pref" "$ROOT/etc/apt/preferences.d/debian-chromium"
app __repo-setup thunderbird
check f2-security-stanza 'Suites: trixie Suites: trixie-security' 'echo $(grep ^Suites "$ROOT/etc/apt/sources.list.d/debian-chromium.sources" | tr "\n" " ")'
check f2-thunderbird-pin 1001 'awk "/^Package: thunderbird/ { f = 1 } f && /^Pin-Priority/ { print \$2; exit }" "$ROOT/etc/apt/preferences.d/debian-chromium"'
check f2-adopted-recorded yes 'grep -qx /etc/apt/preferences.d/debian-chromium "$ROOT/var/lib/kestrel/apps/thunderbird.repo" && echo yes'
app __repo-remove thunderbird
check f2-adopted-removed '' 'find "$ROOT/etc/apt" -type f | grep -i debian; true'
# Chromium was installed by the old tool: Thunderbird's removal keeps the entry, Chromium's takes it
newroot f2c ubuntu
mkdir -p "$ROOT/etc/apt/sources.list.d" "$ROOT/etc/apt/preferences.d"
cp "$FIX/old-debian-chromium.sources" "$ROOT/etc/apt/sources.list.d/debian-chromium.sources"
cp "$FIX/old-debian-chromium.pref" "$ROOT/etc/apt/preferences.d/debian-chromium"
touchf "$ROOT/usr/bin/chromium"
app __repo-setup thunderbird; app __repo-remove thunderbird
check f2-installed-chromium-keeps-entry yes 'test -f "$ROOT/etc/apt/sources.list.d/debian-chromium.sources" && test -f "$ROOT/etc/apt/preferences.d/debian-chromium" && echo yes'
app __repo-remove chromium
check f2-chromium-removal-takes-entry '' 'find "$ROOT/etc/apt" -type f | grep -i debian; true'
# another content under the old name is a person's file: left alone
newroot f2b ubuntu
mkdir -p "$ROOT/etc/apt/preferences.d"; echo 'Package: x' > "$ROOT/etc/apt/preferences.d/debian-chromium"
app __repo-setup thunderbird; app __repo-remove thunderbird
check f2-other-content-stays 'Package: x' 'cat "$ROOT/etc/apt/preferences.d/debian-chromium"'

# an entry of Google's that Kestrel did not write: left alone, the defaults switch is still written
newroot f3 debian
mkdir -p "$ROOT/etc/apt/sources.list.d"
printf 'deb [signed-by=/x.gpg] https://dl.google.com/linux/chrome/deb/ stable main\n' > "$ROOT/etc/apt/sources.list.d/mine.list"
app __repo-setup google-chrome
check f3-defaults-written 'repo_add_once="false"' 'cat "$ROOT/etc/default/google-chrome"'
check f3-no-repo-record no 'ls "$ROOT/var/lib/kestrel/apps/google-chrome.repo" >/dev/null 2>&1 && echo yes || echo no'
check f3-entry-not-written 'mine.list' 'ls "$ROOT/etc/apt/sources.list.d"'
app __repo-remove google-chrome
check f3-remove-takes-only-the-switch 'mine.list' 'ls "$ROOT/etc/apt/sources.list.d"'
check f3-switch-removed no 'ls "$ROOT/etc/default/google-chrome" >/dev/null 2>&1 && echo yes || echo no'
newroot f3b debian
mkdir -p "$ROOT/etc/apt/sources.list.d" "$ROOT/etc/default"
printf 'deb https://dl.google.com/linux/chrome/deb/ stable main\n' > "$ROOT/etc/apt/sources.list.d/mine.list"; echo 'repo_add_once="true"' > "$ROOT/etc/default/google-chrome"
app __repo-setup google-chrome
check f3-existing-defaults-untouched 'repo_add_once="true"' 'cat "$ROOT/etc/default/google-chrome"'

# block_put and block_drop
# a file without a final newline gets one before the block (Arch's flags file)
newroot f4a archarm
touchf "$ROOT/usr/bin/chromium"; printf -- '--foo' > "$ROOT/etc/chromium-flags.conf"
app __patch chromium
check f4-newline-added '--foo # kestrel-begin' 'echo $(head -n 2 "$ROOT/etc/chromium-flags.conf")'
app __unpatch chromium
check f4-newline-unpatch '--foo' 'cat "$ROOT/etc/chromium-flags.conf"'
# a begin without an end is refused: patch fails, the file is as it was, unpatch leaves it too
newroot f4b archarm
touchf "$ROOT/usr/bin/chromium"; printf -- '--keep1\n# kestrel-begin\n--keep2 (half written by a person)\n' > "$ROOT/etc/chromium-flags.conf"
cp "$ROOT/etc/chromium-flags.conf" "$T/f4b.before"
checkrc f4-unfinished-block-refused 1 'app __patch chromium'
check f4-unfinished-block-untouched same 'cmp -s "$ROOT/etc/chromium-flags.conf" "$T/f4b.before" && echo same'
check f4-unfinished-no-marker no 'ls "$ROOT/var/lib/kestrel/apps/chromium.patched" >/dev/null 2>&1 && echo yes || echo no'
mkdir -p "$ROOT/var/lib/kestrel/apps"; echo 'block /etc/chromium-flags.conf' > "$ROOT/var/lib/kestrel/apps/chromium.patched"
app __unpatch chromium
check f4-unfinished-unpatch-untouched same 'cmp -s "$ROOT/etc/chromium-flags.conf" "$T/f4b.before" && echo same'
# an end before its begin is no block either
newroot f4c archarm
touchf "$ROOT/usr/bin/chromium"; printf -- '# kestrel-end\n# kestrel-begin\n# kestrel-end\n' > "$ROOT/etc/chromium-flags.conf"
checkrc f4-end-before-begin-refused 1 'app __patch chromium'
# no temporary file stays in /etc/chromium.d, and none has a name the directory's readers pick up
newroot f4d debian
touchf "$ROOT/usr/bin/chromium"
app __patch chromium; app __patch chromium
check f4-chromium-d-only-the-file 'kestrel-apps' 'ls -A "$ROOT/etc/chromium.d"'
app __unpatch chromium
check f4-chromium-d-empty-after-unpatch '' 'ls -A "$ROOT/etc/chromium.d"'

# Remove takes the vendor's own entry (name and content exact), with its key, even with no record
newroot f5 debian
mkdir -p "$ROOT/etc/apt/sources.list.d" "$ROOT/usr/share/keyrings"
sh -c 'CAT=$1; . "$CAT/vscode.sh"; microsoft_apt_entry' sh "$CAT" > "$ROOT/etc/apt/sources.list.d/vscode.sources"
cp "$CAT/keys/microsoft.gpg" "$ROOT/usr/share/keyrings/microsoft.gpg"
app __repo-remove vscode
check f5-vscode-own-entry-removed '' 'find "$ROOT/etc/apt" "$ROOT/usr/share/keyrings" -type f; true'
# Chrome as its package leaves it: entry, key, defaults with the second line
newroot f5b debian
mkdir -p "$ROOT/etc/apt/sources.list.d" "$ROOT/usr/share/keyrings" "$ROOT/etc/default"
sh -c 'CAT=$1; . "$CAT/google-chrome.sh"; google_apt_entry' sh "$CAT" > "$ROOT/etc/apt/sources.list.d/google-chrome.sources"
cp "$CAT/keys/google-chrome.gpg" "$ROOT/usr/share/keyrings/google-chrome.gpg"
printf 'repo_add_once="false"\nrepo_reenable_on_distupgrade="true"\n' > "$ROOT/etc/default/google-chrome"
app __repo-remove google-chrome
check f5-chrome-own-entry-removed '' 'find "$ROOT/etc" "$ROOT/usr/share/keyrings" -type f | grep -v "os-release\|/run/"; true'
# any other content stays
newroot f5c debian
mkdir -p "$ROOT/etc/apt/sources.list.d"; printf 'Types: deb\nURIs: https://packages.microsoft.com/repos/code\nSuites: stable\nComponents: main\n' > "$ROOT/etc/apt/sources.list.d/vscode.sources"
app __repo-remove vscode
check f5-edited-entry-stays 'vscode.sources' 'ls "$ROOT/etc/apt/sources.list.d"'
# Fedora: Microsoft's documented repo file
newroot f5d fedora
mkdir -p "$ROOT/etc/yum.repos.d"
sh -c 'CAT=$1; . "$CAT/vscode.sh"; microsoft_dnf_vendor_entry' sh "$CAT" > "$ROOT/etc/yum.repos.d/vscode.repo"
app __repo-remove vscode
check f5-fedora-vendor-file-removed '' 'ls "$ROOT/etc/yum.repos.d"'

# install, remove and patch go to the installer's pipe (a fake installer answers); the terminal front end
# and its fixes: tokens, phases, cancel, waits
newroot f6 debian
mkdir -p "$ROOT/run/kestrel" "$T/fakeinst"
for f in /usr/share/applications/gimp.desktop /usr/share/applications/vlc.desktop /usr/bin/audacity /usr/bin/krita /usr/share/code/code /usr/bin/kdenlive /usr/bin/qbittorrent /usr/bin/thunderbird /usr/bin/obs /usr/share/applications/libreoffice-writer.desktop; do touchf "$ROOT$f"; done
checkrc f6-no-installer 1 'app install gimp'
check f6-no-installer-message 'Start Linux from Kestrel first.' 'app install gimp'
check f6-unknown-id "kestrel-app: unknown app 'nope'" 'app install nope'
# the checks that need no installer: what the files say comes first
check f6-remove-not-installed 'Blender is not installed.' 'app remove -y blender'
check f6-patch-nothing 'GIMP has nothing to patch.' 'app patch gimp'
check f6-patch-not-installed 'Blender is not installed.' 'app patch blender'
newroot f6a arch
check f6-install-unavailable 'Google Chrome is not available on Arch Linux.' 'app install google-chrome'
newroot f6 debian
for f in /usr/share/applications/gimp.desktop /usr/share/applications/vlc.desktop /usr/bin/audacity /usr/bin/krita /usr/share/code/code /usr/bin/kdenlive /usr/bin/qbittorrent /usr/bin/thunderbird /usr/bin/obs /usr/share/applications/libreoffice-writer.desktop; do touchf "$ROOT$f"; done
mkdir -p "$ROOT/run/kestrel"
cat > "$T/fakeinst/kestrel-desktopd" <<'FAKE'
#!/bin/sh
# a fake installer: answers the requests of the front end's tests (run = $1); a target of a request with a token is app:ID#TOKEN
run=$1
mkfifo "$run/desktop-request"
exec 3<>"$run/desktop-request"
tab=$(printf '\t')
say() { t=$(mktemp "$run/.s.XXXXXX"); printf '%s\n' "$*" > "$t"; mv -f "$t" "$run/desktop-status"; }
plan() { printf '%s\n' "$*" > "$run/.p"; mv -f "$run/.p" "$run/app-plan"; }
rec() { printf '%s\n' "$1" > "$run/.r"; mv -f "$run/.r" "$run/multi-record"; }
while read -r line <&3; do
    echo "$line" >> "$run/requests"
    [ "$line" = quit ] && exit 0
    set -- $line
    verb=${2:-} t=${3:-} tok=${4:-}
    id=${t#app:}
    n=$t${tok:+#$tok}
    case $verb:$id in
        install:gimp)
            say "v2 running $n download 10 1 10 Downloading (1 s)"; sleep 2
            say "v2 running $n install 50 10 10 Installing (2 s)${tab}Unpacking gimp"; sleep 2
            say "v2 done $n" ;;
        install:inkscape) say "v2 done app:gimp"; sleep 1; say "v2 running $n install 5 1 1 Installing"; sleep 3; say "v2 done $n" ;;
        install:krita) say "v2 failed $n 0 The download did not finish. Details: /var/log/kestrel/desktop-install.log" ;;
        install:vlc) say "v2 running app:gimp download 10 1 10 Downloading" ;;
        install:google-chrome) say "v2 running app:gimp download 10 1 10 Downloading" ;; # (the busy case's app when the catalog under test retires VLC)
        install:blender) say "v2 running app:blender remove 50 0 0 Removing" ;;
        install:kdenlive) say "v2 running app:kdenlive patch 0 0 0 Applying" ;;
        install:obs-studio) say "v2 running app:obs-studio remove 50 0 0 Removing (1 s)" ;;
        install:qbittorrent) say "v2 done app:qbittorrent" ;;
        install:thunderbird) say "v2 running $n download 1 0 0 Downloading" ;;
        install:audacity) say "v2 running $n download 10 1 10 Downloading (1 s)" ;;
        install:libreoffice) say "v2 running $n install 50 10 10 Installing (1 s)" ;;
        install:multi:gimp,vlc)
            say "v2 running $n download 10 1 10 Downloading (1 s)"; sleep 3
            rec "v2 multi $tok done combined
app gimp installed
app vlc installed"
            say "v2 done $n" ;;
        install:multi:gimp,krita)
            rec "v2 multi $tok done single
app gimp installed
app krita failed A package could not be found."
            say "v2 done $n" ;;
        install:multi:vlc,audacity)
            rec "v2 multi $tok failed combined
app vlc none
app audacity none
all No internet connection: the download stopped at 0 MB."
            say "v2 failed $n 0 No internet connection: the download stopped at 0 MB." ;;
        install:multi:gimp,inkscape)
            rec "v2 multi othertoken done combined
app gimp installed
app inkscape installed"
            say "v2 done $n" ;;
        install:multi:krita,audacity) rm -f "$run/multi-record"; say "v2 done $n" ;;
        install:multi:thunderbird,qbittorrent) say "v2 running multi:gimp,vlc,krita#zzz download 1 0 0 Downloading" ;;
        install:multi:blender,kdenlive)
            say "v2 running $n download 10 1 10 Downloading (1 s)"; sleep 3
            rec "v2 multi $tok cancelled combined
app blender none
app kdenlive none"
            say "v2 failed $n 0 Cancelled" ;;
        cancel:multi:blender,kdenlive) : ;;
        plan-remove:gimp) plan "$n ok 3" ;;
        plan-remove:vlc) plan "$n refused kdep-test" ;;
        plan-remove:audacity) say "v2 done app:gimp"; plan "$n failed" ;;
        plan-remove:obs-studio) say "v2 running app:gimp download 10 1 10 Downloading"; plan "$n failed" ;;
        plan-remove:krita) plan "app:krita#stale ok 9"; sleep 2; plan "$n refused foo" ;;
        remove:gimp) say "v2 running $n remove 50 0 0 Removing (1 s)"; sleep 3; say "v2 done $n" ;;
        patch:vscode) say "v2 done $n" ;;
        cancel:audacity) say "v2 failed $n 0 Cancelled" ;;
    esac
done
FAKE
sh "$T/fakeinst/kestrel-desktopd" "$ROOT/run/kestrel" &
fakepid=$!
for i in 1 2 3 4 5 6 7 8 9 10; do [ -p "$ROOT/run/kestrel/desktop-request" ] && break; sleep 0.2; done
check f6-install-progress 'download 10% Downloading (1 s)
install 50% Installing (2 s)  Unpacking gimp
GIMP: done.' 'app install gimp'
# every request carries a token, the front end deletes nothing
check f6-request-token 'v2 install app:gimp k' 'sed -n 1p "$ROOT/run/kestrel/requests" | sed "s/k[0-9]*\$/k/"'
check f6-install-other-done-ignored 'install 5% Installing
Inkscape: done.' 'app install inkscape'
check f6-install-failed 'The download did not finish. Details: /var/log/kestrel/desktop-install.log' 'app install krita'
checkrc f6-install-failed-status 1 'app install krita'
busyapp=vlc; retired_in vlc debian && busyapp=google-chrome # (the fake answers it as it does VLC)
check f6-install-busy 'GIMP is being installed. Wait until it is done.' 'app install $busyapp'
# a line of the same app without our token is another operation, worded by its phase
check f6-busy-same-app-remove 'OBS Studio is being removed. Wait until it is done.' 'app install obs-studio'
check f6-busy-other-removing 'Blender is being removed. Wait until it is done.' 'app install blender'
check f6-busy-patching "Kestrel's options are being applied to Kdenlive. Wait until that is done." 'app install kdenlive'
# no line of ours: 30 s rule (3 s here); a line that stays: the idle rule (3 s here)
check f6-first-line-timeout "Linux's installer did not answer." 'KESTREL_APP_FIRST=3 app install qbittorrent'
check f6-idle-timeout "download 1% Downloading
Linux's installer stopped answering." 'KESTREL_APP_IDLE=3 app install thunderbird'
check f6-remove-yes 'remove 50% Removing (1 s)
GIMP: done.' 'app remove -y gimp'
check f6-remove-prompt-no 'Remove GIMP? [y/N] ' 'echo n | app remove gimp'
check f6-remove-prompt-yes 'Remove GIMP? [y/N] remove 50% Removing (1 s)
GIMP: done.' 'echo y | app remove gimp'
check f6-remove-refused 'VLC was not removed: kdep-test would be removed with it.' 'app remove -y vlc'
check f6-remove-unchecked 'The removal could not be checked.' 'app remove -y audacity'
check f6-remove-stale-plan-ignored 'Krita was not removed: foo would be removed with it.' 'app remove -y krita'
check f6-patch 'VS Code: done.' 'app patch vscode'
# several names
check m-unknown "nope is not in Kestrel's list." 'app install gimp nope'
check m-unknown-first "../x is not in Kestrel's list." 'app install ../x gimp'
newroot f6m arch
check m-unavailable 'Google Chrome is not available on Arch Linux.' 'app install gimp google-chrome'
ROOT=$T/f6
check m-no-caps 'Restart Linux from Kestrel to install several apps at once.' 'app install thunderbird qbittorrent'
checkrc m-no-caps-status 1 'app install thunderbird qbittorrent'
echo 'v2 other' > "$ROOT/run/kestrel/desktop-caps"
check m-caps-without-multi-line 'Restart Linux from Kestrel to install several apps at once.' 'app install thunderbird qbittorrent'
echo 'v2 multi' > "$ROOT/run/kestrel/desktop-caps"
: > "$ROOT/run/kestrel/requests"
if ! retired_in vlc debian; then # (the multi cases install VLC: a catalog that retires it has no second app to install in the fake)
check m-done 'download 10% Downloading (1 s)
GIMP: installed.
VLC: installed.' 'app install gimp vlc'
checkrc m-done-status 0 'app install gimp vlc'
check m-request 'v2 install multi:gimp,vlc k' 'sed -n 1p "$ROOT/run/kestrel/requests" | sed "s/k[0-9]*\$/k/"'
check m-repeated-dropped 'v2 install multi:gimp,vlc k' 'app install gimp vlc gimp >/dev/null; tail -n 1 "$ROOT/run/kestrel/requests" | sed "s/k[0-9]*\$/k/"'
fi
check m-one-after-dedup 'GIMP: done.' 'app install gimp gimp | tail -n 1'
check m-failed-row 'GIMP: installed.
Krita: failed. A package could not be found.' 'app install gimp krita'
checkrc m-failed-row-status 1 'app install gimp krita'
if ! retired_in vlc debian; then
check m-whole-failure 'No internet connection: the download stopped at 0 MB.' 'app install vlc audacity'
checkrc m-whole-failure-status 1 'app install vlc audacity'
fi
check m-record-other-token 'The result is not known: check with kestrel-app list.' 'app install gimp inkscape'
checkrc m-record-other-token-status 1 'app install gimp inkscape'
check m-record-missing 'The result is not known: check with kestrel-app list.' 'app install krita audacity'
check m-busy '3 apps are being installed. Wait until it is done.' 'app install thunderbird qbittorrent'
# Ctrl-C cancels a download with the request's own token; later it says it cannot, and a second one ends the wait
if command -v python3 >/dev/null 2>&1; then
    intwrap() { # SECONDS COUNT ARGS...: the program with SIGINT at its default (a background job ignores it), then COUNT interrupts
        python3 -I - "$@" <<'PY'
import os, signal, subprocess, sys, time
secs, count = float(sys.argv[1]), int(sys.argv[2])
env = dict(os.environ)
def pre():
    signal.signal(signal.SIGINT, signal.SIG_DFL)
p = subprocess.Popen(sys.argv[3:], preexec_fn=pre, env=env)
time.sleep(secs)
for _ in range(count):
    p.send_signal(signal.SIGINT)
    time.sleep(1.5)
p.wait()
sys.exit(p.returncode)
PY
    }
    : > "$ROOT/run/kestrel/requests"
    check f6-ctrl-c-cancel 'download 10% Downloading (1 s)
Cancelling...
Cancelled' 'intwrap 3 1 env KESTREL_APP_TEST=1 KESTREL_APP_CAT=$CAT KESTREL_APP_ROOT=$ROOT sh "$APP" install audacity'
    check f6-ctrl-c-cancel-token 'v2 cancel app:audacity k' 'grep "^v2 cancel" "$ROOT/run/kestrel/requests" | sed "s/k[0-9]*\$/k/"'
    : > "$ROOT/run/kestrel/requests"
    check m-ctrl-c-cancel 'download 10% Downloading (1 s)
Cancelling...
Cancelled' 'intwrap 1.5 1 env KESTREL_APP_TEST=1 KESTREL_APP_CAT=$CAT KESTREL_APP_ROOT=$ROOT sh "$APP" install blender kdenlive'
    check m-ctrl-c-cancel-token 'v2 cancel multi:blender,kdenlive k' 'grep "^v2 cancel" "$ROOT/run/kestrel/requests" | sed "s/k[0-9]*\$/k/"'
    : > "$ROOT/run/kestrel/requests"
    check f6-ctrl-c-twice 'install 50% Installing (1 s)
It cannot be cancelled now. Press Ctrl-C again to stop waiting; it goes on in Linux.
Stopped waiting. LibreOffice goes on in Linux.' 'intwrap 3 2 env KESTREL_APP_TEST=1 KESTREL_APP_CAT=$CAT KESTREL_APP_ROOT=$ROOT sh "$APP" install libreoffice'
    check f6-ctrl-c-no-cancel-sent '0' 'grep -c "^v2 cancel" "$ROOT/run/kestrel/requests" || true'
else
    skipped=$((skipped + 1)); echo "SKIP f6 ctrl-c: no python3"
fi
# --- the commands of the Install apps window: size, plan-remove, watch, cancel. Copies of an older engine level
# do not have them, so these run only when the program under test is the current level.
if [ -z "${KESTREL_CATALOG_LEVEL:-}" ] || [ "$KESTREL_CATALOG_LEVEL" = "$(cat "$repo/guest/tools/CATALOG_ENGINE")" ]; then
# a process that looks like the installer to the front end's "is it running" test (sh .../kestrel-desktopd)
mkdir -p "$T/sleeper"
# (a shell that has the name the test looks for, with a sleep that goes when it is stopped)
printf '#!/bin/sh\ntrap '"'"'kill $c 2>/dev/null; exit 0'"'"' TERM\nsleep 600 &\nc=$!\nwait\n' > "$T/sleeper/kestrel-desktopd"
sh "$T/sleeper/kestrel-desktopd" &
sleeperpid=$!
cat > "$T/sleeper/sizeinst" <<'FAKE'
#!/bin/sh
# a fake installer that answers "v2 size" (run = $1); a target of a request with a token is TARGET#TOKEN
run=$1
mkfifo "$run/desktop-request"
exec 3<>"$run/desktop-request"
put() { t=$(mktemp "$run/.s.XXXXXX"); printf '%s\n' "$*" > "$t"; mv -f "$t" "$run/desktop-size"; }
while read -r line <&3; do
    echo "$line" >> "$run/requests"
    [ "$line" = quit ] && exit 0
    set -- $line
    verb=${2:-} t=${3:-} tok=${4:-}
    # the open Windows programs: 3, answered with the token (an older installer: without it; a busy one: not at all)
    if [ "$verb" = status ] && [ "$t" = windows ]; then
        st=$(mktemp "$run/.t.XXXXXX")
        if [ -e "$run/windows-old" ]; then echo "v2 state windows 3" > "$st"; mv -f "$st" "$run/desktop-status"
        elif [ -e "$run/windows-silent" ]; then rm -f "$st"
        else echo "v2 state windows#$tok 3" > "$st"; mv -f "$st" "$run/desktop-status"; fi
        continue
    fi
    [ "$verb" = size ] || continue
    n=$t#$tok
    echo "$t" >> "$run/seen-$(echo "$t" | tr ':,' '__')"
    cnt=$(wc -l < "$run/seen-$(echo "$t" | tr ':,' '__')" | tr -d ' ')
    case $t in
        multi:gimp,vlc) sleep 1; put "$n 1000000 5000000 0" ;;
        multi:inkscape,krita) put "$n 2000000 8000000 500000" ;;
        multi:blender,kdenlive) put "$n failed" ;;
        multi:audacity,thunderbird) if [ "$cnt" = 1 ]; then put "$t#other 1 1 0"; else put "$n 3000 4000 0"; fi ;;
        multi:qbittorrent,obs-studio) put "$t#other$cnt 1 1 0" ;;
        multi:libreoffice,gimp) put "app:gimp#zzz 1 2"; sleep 2; put "$n 9000 9500 0" ;;
        multi:vlc,gimp) : ;;
        multi:vlc,krita) sleep 3; put "$t#other 1 1 0" ;;
        multi:thunderbird,gimp)
            if [ "$cnt" = 1 ]; then echo "$tok" > "$run/prevtok"; put "$t#other 1 1 0"
            else put "$t#$(cat "$run/prevtok") 5 5 0"; sleep 1; put "$n 4000 4500 0"; fi ;;
        multi:firefox) put "$n 300 400 0" ;;
        app:inkscape) put "$n 700 800" ;;
        app:krita) put "$n failed" ;;
    esac
done
FAKE
newroot sz debian
ROOT=$T/sz
mkdir -p "$ROOT/run/kestrel"
sh "$T/sleeper/sizeinst" "$ROOT/run/kestrel" &
szpid=$!
for i in 1 2 3 4 5 6 7 8 9 10; do [ -p "$ROOT/run/kestrel/desktop-request" ] && break; sleep 0.2; done
echo 'v2 multi' > "$ROOT/run/kestrel/desktop-caps"
printf 'multi:gimp,vlc#oldtoken 1 2 0\n' > "$ROOT/run/kestrel/desktop-size"
check size-exact '1000000 5000000 exact' 'app size gimp vlc'
# running-windows: the installer's count, by this request's token; an answer without it or none at all is not a count
check windows-count-no-caps 'Restart Linux from Kestrel to count Windows programs.' 'app running-windows'
printf 'v2 multi\nv2 bundle\n' > "$ROOT/run/kestrel/desktop-caps"
check windows-count 3 'app running-windows'
: > "$ROOT/run/kestrel/windows-old"
checkrc windows-count-old-installer 1 'KESTREL_APP_WINDOWS_WAIT=1 app running-windows'
rm -f "$ROOT/run/kestrel/windows-old"; : > "$ROOT/run/kestrel/windows-silent"
checkrc windows-count-no-answer 1 'KESTREL_APP_WINDOWS_WAIT=1 app running-windows'
rm -f "$ROOT/run/kestrel/windows-silent"
echo 'v2 multi' > "$ROOT/run/kestrel/desktop-caps"
check size-one-request '1' 'grep -c "^v2 size" "$ROOT/run/kestrel/requests"'
check size-request 'v2 size multi:gimp,vlc k' 'sed -n 1p "$ROOT/run/kestrel/requests" | sed "s/k[0-9]*\$/k/"'
check size-about '2500000 8000000 about' 'app size inkscape krita'
check size-failed 'The size could not be worked out.' 'app size blender kdenlive'
checkrc size-failed-status 1 'app size blender kdenlive'
check size-one-app-multi-installer '300 400 exact' 'app size firefox'
check size-displaced-then-answered '3000 4000 exact' 'app size audacity thunderbird'
check size-displaced-resent-once '2' 'wc -l < "$ROOT/run/kestrel/seen-multi_audacity_thunderbird" | tr -d " "'
check size-displaced-twice 'The size could not be worked out.' 'app size qbittorrent obs-studio'
check size-displaced-twice-requests '2' 'wc -l < "$ROOT/run/kestrel/seen-multi_qbittorrent_obs-studio" | tr -d " "'
check size-late-old-token-ignored '4000 4500 exact' 'app size thunderbird gimp'
check size-resent-fresh-token '2' 'grep "^v2 size multi:thunderbird,gimp " "$ROOT/run/kestrel/requests" | cut -d" " -f4 | sort -u | wc -l | tr -d " "'
check size-foreign-app-answer-ignored '9000 9500 exact' 'app size libreoffice gimp'
check size-foreign-app-answer-no-resend '1' 'wc -l < "$ROOT/run/kestrel/seen-multi_libreoffice_gimp" | tr -d " "'
check size-timeout 'The size could not be worked out.' 'KESTREL_APP_SIZE_WAIT=2 app size vlc gimp'
# the program that started it is gone: it ends within two rounds and sends no second request
rm -f "$ROOT/run/kestrel/seen-multi_vlc_krita"
( KESTREL_APP_TEST=1 KESTREL_APP_CAT=$CAT KESTREL_APP_ROOT=$ROOT sh "$APP" size vlc krita >/dev/null 2>&1 & echo $! > "$T/orphan.pid"
  # (the parent leaves once the request is sent)
  wi=0; while [ ! -e "$ROOT/run/kestrel/seen-multi_vlc_krita" ] && [ "$wi" -lt 50 ]; do sleep 0.1; wi=$((wi + 1)); done )
orph=$(cat "$T/orphan.pid")
i=0; while kill -0 "$orph" 2>/dev/null && [ "$i" -lt 8 ]; do sleep 0.5; i=$((i + 1)); done
if kill -0 "$orph" 2>/dev/null; then kill "$orph" 2>/dev/null; echo "FAIL size-orphan-ends: still running after 4 s"; fail=1; else echo "ok   size-orphan-ends"; fi
sleep 3
check size-orphan-one-request '1' 'wc -l < "$ROOT/run/kestrel/seen-multi_vlc_krita" | tr -d " "'
check size-unknown "nope is not in Kestrel's list." 'app size gimp nope'
check size-no-ids-usage 'usage' 'app size 2>&1 | grep -o usage | head -n 1'
check size-repeated 'GIMP is listed twice.' 'app size gimp gimp'
check size-16 'At most 15 apps at a time.' 'app size $(cat "$CAT/ORDER") gimp'
rm -rf "$T/cat-sz"; cp -R "$CAT" "$T/cat-sz"; printf 'retired\t1\n' >> "$T/cat-sz/gimp.app"
check size-retired 'kestrel-app: gimp is no longer offered' 'APPCAT=$T/cat-sz app size gimp'
newroot szarch archarm
check size-unavailable 'Google Chrome is not available on Arch Linux.' 'app size google-chrome'
# an installer from before "v2 multi": one app is measured through the single-app request, several are refused at once
ROOT=$T/sz
rm -f "$ROOT/run/kestrel/desktop-caps"
check size-old-installer-one '700 800 exact' 'app size inkscape'
check size-old-installer-request 'v2 size app:inkscape k' 'tail -n 1 "$ROOT/run/kestrel/requests" | sed "s/k[0-9]*\$/k/"'
check size-old-installer-failed 'The size could not be worked out.' 'app size krita'
check size-old-installer-several 'Restart Linux from Kestrel to install several apps at once.' 'app size inkscape krita'
echo 'v2 multi' > "$ROOT/run/kestrel/desktop-caps"
newroot sznone debian
check size-no-installer 'Start Linux from Kestrel first.' 'app size gimp'
checkrc size-no-installer-status 1 'app size gimp'
ROOT=$T/sz
echo quit > "$ROOT/run/kestrel/desktop-request"
wait "$szpid" 2>/dev/null || true
# plan-remove (the fake installer of the front end's tests is still running: ROOT is its root, f6)
ROOT=$T/f6
if [ -p "$ROOT/run/kestrel/desktop-request" ]; then
    check planremove-ok 'ok 3' 'app plan-remove gimp'
    checkrc planremove-ok-status 0 'app plan-remove gimp'
    check planremove-request 'v2 plan-remove app:gimp k' 'grep "^v2 plan-remove app:gimp" "$ROOT/run/kestrel/requests" | tail -n 1 | sed "s/k[0-9]*\$/k/"'
    check planremove-refused 'refused kdep-test' 'app plan-remove vlc'
    checkrc planremove-refused-status 1 'app plan-remove vlc'
    check planremove-not-installed 'Inkscape is not installed.' 'app plan-remove inkscape'
    check planremove-unknown "kestrel-app: unknown app 'nope'" 'app plan-remove nope'
    check planremove-no-answer 'The removal could not be checked.' 'app plan-remove audacity'
    check planremove-busy 'GIMP is being installed. Wait until it is done.' 'app plan-remove obs-studio'
else
    echo "FAIL planremove: the fake installer's pipe of the f6 root is missing"; fail=1
fi
newroot pr1 debian
touchf "$ROOT/usr/share/applications/gimp.desktop"
mkdir -p "$ROOT/run/kestrel"
check planremove-no-installer 'Start Linux from Kestrel first.' 'app plan-remove gimp'
checkrc planremove-no-installer-status 1 'app plan-remove gimp'

# watch
wcat=$(sed -n 1p "$CAT/SERIAL" 2>/dev/null || true); case $wcat in ''|*[!0-9]*) wcat=0 ;; esac
wcat="$wcat	$(sed -n 2p "$CAT/SERIAL" 2>/dev/null || true)"
watchcase() { # CASE: the fixture's files in a fake run folder, one round; the installer's pipe is there unless the case is "gone"
    newroot w-$1 debian
    mkdir -p "$ROOT/run/kestrel"
    [ "$1" = gone ] || mkfifo "$ROOT/run/kestrel/desktop-request"
    [ ! -f "$FIX/watch/$1/status" ] || cp "$FIX/watch/$1/status" "$ROOT/run/kestrel/desktop-status"
    [ ! -f "$FIX/watch/$1/record" ] || cp "$FIX/watch/$1/record" "$ROOT/run/kestrel/multi-record"
    [ ! -f "$FIX/watch/$1/caps" ] || cp "$FIX/watch/$1/caps" "$ROOT/run/kestrel/desktop-caps"
    KESTREL_APP_WATCH_ONCE=1 app watch
}
for wc in idle nostatus download install-activity remove failed selection selection-failed desktop old-installer patch gone; do
    want=$(sed "s|@CATALOG@|$wcat|" "$FIX/watch/$wc/expected")
    check watch-$wc "$want" "watchcase $wc"
done
check watch-first-line-distro 'distro	debian	Debian' 'watchcase download | sed -n 1p'
checkrc watch-no-writes 0 'newroot w-nw debian; mkdir -p "$ROOT/run/kestrel"; mkfifo "$ROOT/run/kestrel/desktop-request"; KESTREL_APP_WATCH_ONCE=1 app watch >/dev/null; [ "$(ls -A "$ROOT/run/kestrel" | tr "\n" " ")" = "desktop-request " ]'
# two rounds: only what changed is printed; a text that only counts seconds is no change
newroot w2 debian
mkdir -p "$ROOT/run/kestrel"
mkfifo "$ROOT/run/kestrel/desktop-request"
echo 'v2 multi' > "$ROOT/run/kestrel/desktop-caps"
printf 'v2 running app:gimp#k1 download 10 1 10 Downloading (1 s)\n' > "$ROOT/run/kestrel/desktop-status"
waitfor() { # FILE PATTERN: up to 5 s for the pattern to be in the file
    wi=0
    while [ "$wi" -lt 50 ]; do grep -q "$2" "$1" 2>/dev/null && return 0; sleep 0.1; wi=$((wi + 1)); done
    return 1
}
setfile() { printf '%s\n' "$2" > "$1.new"; mv "$1.new" "$1"; }
KESTREL_APP_TEST=1 KESTREL_APP_CAT=$CAT KESTREL_APP_ROOT=$ROOT KESTREL_APP_WATCH_TICK=0.3 sh "$APP" watch > "$T/w2.out" &
w2pid=$!
waitfor "$T/w2.out" 'Downloading (1 s)'
setfile "$ROOT/run/kestrel/desktop-status" 'v2 running app:gimp#k1 download 10 1 10 Downloading (2 s)'
sleep 0.8
setfile "$ROOT/run/kestrel/desktop-status" 'v2 running app:gimp#k1 install 60 10 10 Installing (1 s)'
waitfor "$T/w2.out" 'Installing (1 s)'
sleep 0.8
kill "$w2pid" 2>/dev/null || true
wait "$w2pid" 2>/dev/null || true
check watch-two-rounds-only-changes "distro	debian	Debian
caps	multi
catalog	$wcat
running	app:gimp	install	download	10	1	10	Downloading (1 s)	
running	app:gimp	install	install	60	10	10	Installing (1 s)	" 'cat "$T/w2.out"'
# two operations that end in the same line (the tokens differ) each print; a 7-field running line has an empty text
newroot w4 debian
mkdir -p "$ROOT/run/kestrel"
mkfifo "$ROOT/run/kestrel/desktop-request"
echo 'v2 multi' > "$ROOT/run/kestrel/desktop-caps"
printf 'v2 done app:gimp#t1\n' > "$ROOT/run/kestrel/desktop-status"
KESTREL_APP_TEST=1 KESTREL_APP_CAT=$CAT KESTREL_APP_ROOT=$ROOT KESTREL_APP_WATCH_TICK=0.2 sh "$APP" watch > "$T/w4.out" &
w4pid=$!
waitfor "$T/w4.out" '^done'
setfile "$ROOT/run/kestrel/desktop-status" 'v2 done app:gimp#t2'
sleep 1
kill "$w4pid" 2>/dev/null || true
wait "$w4pid" 2>/dev/null || true
check watch-two-done-same-line '2' 'grep -c "^done	app:gimp\$" "$T/w4.out"'
check watch-token-not-printed '0' 'grep -c "#t" "$T/w4.out" || true'
newroot w5 debian
mkdir -p "$ROOT/run/kestrel"
mkfifo "$ROOT/run/kestrel/desktop-request"
printf 'v2 running app:gimp#k1 download 10 1 10\n' > "$ROOT/run/kestrel/desktop-status"
check watch-running-seven-fields "running	app:gimp	install	download	10	1	10		" 'KESTREL_APP_WATCH_ONCE=1 app watch | grep "^running"'
# a tick that is no positive number runs at 1 s: a change is not seen within 0.5 s but within 2.5 s, and the command stays up
for wt in 0 . 1.2.3 0.0; do
    newroot w6 debian
    mkdir -p "$ROOT/run/kestrel"
    mkfifo "$ROOT/run/kestrel/desktop-request"
    printf 'v2 idle\n' > "$ROOT/run/kestrel/desktop-status"
    KESTREL_APP_TEST=1 KESTREL_APP_CAT=$CAT KESTREL_APP_ROOT=$ROOT KESTREL_APP_WATCH_TICK=$wt sh "$APP" watch > "$T/w6.out" &
    w6pid=$!
    waitfor "$T/w6.out" '^idle'
    setfile "$ROOT/run/kestrel/desktop-status" 'v2 done app:gimp#z'
    sleep 0.5
    early=$(grep -c '^done' "$T/w6.out" || true)
    sleep 2
    late=$(grep -c '^done' "$T/w6.out" || true)
    alive=no; kill -0 "$w6pid" 2>/dev/null && alive=yes
    kill "$w6pid" 2>/dev/null || true
    wait "$w6pid" 2>/dev/null || true
    check "watch-tick-$wt-is-1" "early 0 late 1 alive yes" 'echo "early $early late $late alive $alive"'
done
# the catalog folder is resolved again every round: a program in a copy of the tools folder whose share/apps link is switched
mkdir -p "$T/sw/bin" "$T/sw/catA" "$T/sw/catB"
cp "$APP" "$T/sw/bin/kestrel-app"
cp -R "$CAT/." "$T/sw/catA/"; cp -R "$CAT/." "$T/sw/catB/"
sed -i '1s/.*/4001/;2s/.*/aaaa/' "$T/sw/catA/SERIAL"; sed -i '1s/.*/4002/;2s/.*/bbbb/' "$T/sw/catB/SERIAL"
mkdir -p "$T/sw/share"; ln -s ../catA "$T/sw/share/apps"
newroot w7 debian
mkdir -p "$ROOT/run/kestrel"
mkfifo "$ROOT/run/kestrel/desktop-request"
printf 'v2 idle\n' > "$ROOT/run/kestrel/desktop-status"
KESTREL_APP_TEST=1 KESTREL_APP_ROOT=$ROOT KESTREL_APP_WATCH_TICK=0.2 sh "$T/sw/bin/kestrel-app" watch > "$T/w7.out" &
w7pid=$!
waitfor "$T/w7.out" '^catalog'
ln -s ../catB "$T/sw/share/apps.new"; mv -T "$T/sw/share/apps.new" "$T/sw/share/apps"
waitfor "$T/w7.out" 'catalog	4002'
kill "$w7pid" 2>/dev/null || true
wait "$w7pid" 2>/dev/null || true
check watch-catalog-switch "catalog	4001	aaaa
catalog	4002	bbbb" 'grep "^catalog" "$T/w7.out"'
# the reader has gone: the command ends by itself
w_start=$(date +%s)
KESTREL_APP_TEST=1 KESTREL_APP_CAT=$CAT KESTREL_APP_ROOT=$ROOT KESTREL_APP_WATCH_TICK=0.1 timeout 20 sh "$APP" watch | head -n 1 > "$T/w3.out"
w_end=$(date +%s)
check watch-reader-gone-first-line 'distro	debian	Debian' 'cat "$T/w3.out"'
check watch-reader-gone-ends-quickly yes '[ $((w_end - w_start)) -lt 5 ] && echo yes || echo "no: $((w_end - w_start)) s"'

# cancel: the request line written to a test pipe is what the installer is sent
cancelcase() { # STATUS-LINE: prints the request that reached the pipe, or the refusal
    newroot cn debian
    mkdir -p "$ROOT/run/kestrel"
    mkfifo "$ROOT/run/kestrel/desktop-request"
    [ -z "$1" ] || printf '%s\n' "$1" > "$ROOT/run/kestrel/desktop-status"
    cat "$ROOT/run/kestrel/desktop-request" > "$T/cancel.req" &
    cpid=$!
    app cancel
    crc=$?
    if [ "$crc" = 0 ]; then wait "$cpid"; cat "$T/cancel.req"; else kill "$cpid" 2>/dev/null || true; wait "$cpid" 2>/dev/null || true; echo "status $crc"; fi
}
check cancel-app 'v2 cancel app:gimp' 'cancelcase "v2 running app:gimp#k1 download 10 1 10 Downloading"'
check cancel-selection 'v2 cancel multi:gimp,vlc' 'cancelcase "v2 running multi:gimp,vlc#k2 download 10 1 10 Downloading"'
check cancel-install-phase 'Nothing is being downloaded.
status 1' 'cancelcase "v2 running app:gimp#k1 install 50 1 10 Installing" 2>&1'
check cancel-idle 'Nothing is being downloaded.
status 1' 'cancelcase "v2 idle" 2>&1'
check cancel-desktop-download 'Nothing is being downloaded.
status 1' 'cancelcase "v2 running plasma:full download 10 1 10 Downloading" 2>&1'
check cancel-no-status-file 'Nothing is being downloaded.
status 1' 'cancelcase "" 2>&1'
kill "$sleeperpid" 2>/dev/null || true
wait "$sleeperpid" 2>/dev/null || true
fi
ROOT=$T/f6

echo quit > "$ROOT/run/kestrel/desktop-request"
wait "$fakepid" 2>/dev/null
check f6-browser-wrapper 'Start Linux from Kestrel first.' 'KESTREL_APP_TEST=1 KESTREL_APP_ROOT=$ROOT sh "$repo/guest/tools/bin/kestrel-browser" firefox'

# keys
# a key that a source which stays names is not deleted
newroot f7 debian
app __repo-setup vscode
mkdir -p "$ROOT/etc/apt/sources.list.d"
printf 'Types: deb\nURIs: https://example.org/other\nSuites: stable\nComponents: main\nSigned-By: /usr/share/keyrings/microsoft.gpg\n' > "$ROOT/etc/apt/sources.list.d/other.sources"
app __repo-remove vscode
check f7-key-named-by-other-source-stays yes 'test -f "$ROOT/usr/share/keyrings/microsoft.gpg" && test ! -e "$ROOT/etc/apt/sources.list.d/vscode.sources" && echo yes'
# no cmp is ever called (Fedora has none): a cmp that fails loudly stands in front of the real one
mkdir -p "$T/stubs"; printf '#!/bin/sh\necho called >> "%s/cmp-called"\nexit 127\n' "$T" > "$T/stubs/cmp"; chmod 755 "$T/stubs/cmp"
newroot f7b debian
touchf "$ROOT/usr/bin/chromium"
PATH=$T/stubs:$PATH app __repo-setup vscode; PATH=$T/stubs:$PATH app __patch chromium; PATH=$T/stubs:$PATH app __patch chromium; PATH=$T/stubs:$PATH app __refresh
check f7-no-cmp-needed no 'ls "$T/cmp-called" >/dev/null 2>&1 && echo yes || echo no'
check f7-without-cmp-idempotent 1 'echo $(grep -c "^# kestrel-begin" "$ROOT/etc/chromium.d/kestrel-apps")'

# patch markers
newroot f8 debian
touchf "$ROOT/usr/share/code/code"
printf '[Desktop Entry]\nExec=/usr/share/code/code %%F\n' > "$ROOT/usr/share/applications/code.desktop"
mkdir -p "$ROOT/var/lib/kestrel/apps" "$ROOT/usr/local/bin"
touchf "$ROOT/usr/local/bin/gone-cmd"
printf '/usr/local/bin/gone-cmd\n/usr/local/bin/code\n' > "$ROOT/var/lib/kestrel/apps/vscode.patched"
app __patch vscode
check f8-stale-path-deleted no 'ls "$ROOT/usr/local/bin/gone-cmd" >/dev/null 2>&1 && echo yes || echo no'
check f8-marker-is-current '/usr/local/bin/code /usr/local/share/applications/code.desktop' 'echo $(cat "$ROOT/var/lib/kestrel/apps/vscode.patched")'
# a person's own file of the wrapper's name is never overwritten, and not claimed
newroot f8b debian
touchf "$ROOT/usr/share/code/code"
mkdir -p "$ROOT/usr/local/bin"; printf '#!/bin/sh\necho mine\n' > "$ROOT/usr/local/bin/code"
app __patch vscode
check f8-own-wrapper-kept '#!/bin/sh echo mine' 'echo $(cat "$ROOT/usr/local/bin/code")'
check f8-own-wrapper-not-in-marker no 'grep -q /usr/local/bin/code "$ROOT/var/lib/kestrel/apps/vscode.patched" 2>/dev/null && echo yes || echo no'
app __unpatch vscode
check f8-own-wrapper-survives-unpatch '#!/bin/sh echo mine' 'echo $(cat "$ROOT/usr/local/bin/code")'
# Kestrel's own wrapper (its header) is rewritten
newroot f8c debian
touchf "$ROOT/usr/share/code/code"
app __patch vscode
check f8-kestrel-wrapper-header '# Kestrel: vscode' 'sed -n 2p "$ROOT/usr/local/bin/code" | cut -c1-17'
app __patch vscode
check f8-kestrel-wrapper-rewritten yes 'test -x "$ROOT/usr/local/bin/code" && echo yes'

# the marker's mode line, the helper's original mode, the rpm key names
newroot f9 fedora
touchf "$ROOT/usr/share/applications/chromium-browser.desktop"
mkdir -p "$ROOT/usr/lib64/chromium-browser" "$ROOT/etc/chromium" "$ROOT/var/lib/kestrel/apps" "$ROOT/home"
touchf "$ROOT/usr/lib64/chromium-browser/chrome-sandbox"; chmod 755 "$ROOT/usr/lib64/chromium-browser/chrome-sandbox"
touchf "$ROOT/other"; chmod 644 "$ROOT/other"
printf 'mode 0777 /other\nmode 0777 /usr/lib64/other\nmode 0xyz /usr/lib64/chromium-browser/chrome-sandbox\nmode 4755 /usr/lib64/chromium-browser/chrome-sandbox\n' > "$ROOT/var/lib/kestrel/apps/chromium.patched"
app __unpatch chromium
check f9-mode-only-for-the-helper 644 'stat -c %a "$ROOT/other"'
check f9-mode-restores-the-helper 4755 'stat -c %a "$ROOT/usr/lib64/chromium-browser/chrome-sandbox"'
# the original mode the marker holds stays across repeated patches, whatever it was
newroot f9b fedora
touchf "$ROOT/usr/share/applications/chromium-browser.desktop"
mkdir -p "$ROOT/usr/lib64/chromium-browser" "$ROOT/etc/chromium"
touchf "$ROOT/usr/lib64/chromium-browser/chrome-sandbox"; chmod 755 "$ROOT/usr/lib64/chromium-browser/chrome-sandbox"
app __patch chromium
sed -i 's/^mode 0755/mode 0750/' "$ROOT/var/lib/kestrel/apps/chromium.patched"
app __patch chromium; app __patch chromium
check f9-original-mode-kept 'mode 0750 /usr/lib64/chromium-browser/chrome-sandbox' 'grep ^mode "$ROOT/var/lib/kestrel/apps/chromium.patched"'
app __unpatch chromium
check f9-original-mode-restored 750 'stat -c %a "$ROOT/usr/lib64/chromium-browser/chrome-sandbox"'
# a helper with another mode than the package's 0755 is not touched
newroot f9c fedora
touchf "$ROOT/usr/share/applications/chromium-browser.desktop"
mkdir -p "$ROOT/usr/lib64/chromium-browser" "$ROOT/etc/chromium"
touchf "$ROOT/usr/lib64/chromium-browser/chrome-sandbox"; chmod 700 "$ROOT/usr/lib64/chromium-browser/chrome-sandbox"
app __patch chromium
check f9-other-mode-untouched 700 'stat -c %a "$ROOT/usr/lib64/chromium-browser/chrome-sandbox"'
# rpm key names (Fedora 45: gpg-pubkey-<fingerprint>-<time>; before: the last 8 digits), through a stand-in rpm
cat > "$T/rpm-stub" <<'STUB'
#!/bin/sh
case $1 in
    -qa) printf '%s\n' gpg-pubkey-4f50a6114cd5c6976a7f1179655a4b02f577861e-6888bc98 gpg-pubkey-bc528686b50d79e339d3721ceb3e94adbe1229cf-5631588c gpg-pubkey-be1229cf-5631588c gpg-pubkey-d38b4796-aa ;;
    -e) echo "$2" >> "$RPM_LOG" ;;
esac
STUB
chmod 755 "$T/rpm-stub"
newroot f9d fedora
app __repo-setup vscode
: > "$T/rpm.log"
RPM_LOG=$T/rpm.log KESTREL_APP_RPM=$T/rpm-stub app __repo-remove vscode
check f9-rpm-key-names 'gpg-pubkey-bc528686b50d79e339d3721ceb3e94adbe1229cf-5631588c gpg-pubkey-be1229cf-5631588c' 'echo $(cat "$T/rpm.log")'
newroot f9e fedora
app __repo-setup google-chrome
: > "$T/rpm.log"
RPM_LOG=$T/rpm.log KESTREL_APP_RPM=$T/rpm-stub app __repo-remove google-chrome
check f9-rpm-key-google 'gpg-pubkey-d38b4796-aa' 'echo $(cat "$T/rpm.log")'

# the shipped keys have the vendors' published fingerprints (and Mozilla's, Debian 13's)
if command -v gpg >/dev/null 2>&1; then
    fpr() { gpg --show-keys --with-colons "$1" 2>/dev/null | awk -F: '$1 == "pub" { p = 1; next } $1 == "fpr" && p { print $10; p = 0 }' | sort | tr '\n' ' '; }
    check f10-microsoft-asc 'BC528686B50D79E339D3721CEB3E94ADBE1229CF ' 'fpr "$CAT/keys/microsoft.asc"'
    check f10-microsoft-gpg 'BC528686B50D79E339D3721CEB3E94ADBE1229CF ' 'fpr "$CAT/keys/microsoft.gpg"'
    check f10-google-asc 'EB4C1BFD4F042F6DDDCCEC917721F63BD38B4796 ' 'fpr "$CAT/keys/google.asc"'
    check f10-google-gpg 'EB4C1BFD4F042F6DDDCCEC917721F63BD38B4796 ' 'fpr "$CAT/keys/google-chrome.gpg"'
    check f10-mozilla '35BAA0B33E9EB396F59CA838C0BA5CE6DC6315A3 ' 'fpr "$CAT/keys/mozilla.asc"'
    check f10-debian-archive '04B54C3CDCA79751B16BC6B5225629DF75B188BD 41587F7DB8C774BCCF131416762F67A0B2C39DE4 5E04A1E3223A19A20706E20F9904613D4CCE68C6 ' 'fpr "$CAT/keys/debian-archive.asc"'
else
    skipped=$((skipped + 1)); echo "SKIP f10 fingerprints: no gpg"
fi

# --- approximate sizes and "is the source here"
bad=
for id in $ids; do
    for d in debian ubuntu fedora arch; do
        r=$(awk -F '\t' -v k="repo.$d" '$1 == k { print $2 }' "$CAT/$id.app")
        a=$(awk -F '\t' -v k="approx.$d" '$1 == k { print $2 }' "$CAT/$id.app")
        if [ -n "$r" ] && [ "$r" != mozilla ]; then
            # (an entry a test catalog adds may lack a size that is still to be measured: only the project's own entries must have one)
            case $a in '') grep -qx "$id" "$OWNCAT/ORDER" || continue ;; esac
            case $a in ''|*[!0-9]*) bad="$bad $id.$d:no-approx"; continue ;; esac
            [ "$a" -ge 1 ] && [ "$a" -le 2000 ] || bad="$bad $id.$d:range"
        elif [ -n "$a" ]; then bad="$bad $id.$d:approx-without-repo"; fi
    done
done
check approx-every-repo-app '' 'echo $bad'
newroot t52 debian
check approx-bytes 142000000 'app __approx google-chrome'
check approx-absent 0 'app __approx gimp'
newroot t52u ubuntu
check approx-ubuntu-chromium 117000000 'app __approx chromium'
check sizeinfo-two 'google-chrome missing 0 142000000 google-chrome-stable
gimp missing 1 0 gimp' 'app __sizeinfo google-chrome gimp'
check sizeinfo-unavailable 'google-chrome unavailable 1 0' 'newroot t52a archarm; app __sizeinfo google-chrome'
checkrc sizeinfo-unknown 2 'app __sizeinfo gimp nope'
# __repo-present: the entry file of each recipe, with and without
newroot t52b debian
checkrc present-google-without 1 'app __repo-present google-chrome'
touchf "$ROOT/etc/apt/sources.list.d/google-chrome.sources"
checkrc present-google-with 0 'app __repo-present google-chrome'
check sizeinfo-present 'google-chrome missing 1 142000000 google-chrome-stable' 'app __sizeinfo google-chrome'
checkrc present-vscode-without 1 'app __repo-present vscode'
touchf "$ROOT/etc/apt/sources.list.d/vscode.list"
checkrc present-vscode-vendor-name 0 'app __repo-present vscode'
checkrc present-no-repo 0 'app __repo-present gimp'
checkrc present-debian-no-repo-here 0 'app __repo-present chromium'
newroot t52c ubuntu
checkrc present-debian-recipe-without 1 'app __repo-present thunderbird'
touchf "$ROOT/etc/apt/sources.list.d/debian-chromium.sources"
checkrc present-debian-recipe-with 0 'app __repo-present thunderbird'
checkrc present-debian-recipe-chromium 0 'app __repo-present chromium'
checkrc present-mozilla 0 'app __repo-present firefox'
newroot t52d fedora
checkrc present-fedora-chrome-without 1 'app __repo-present google-chrome'
touchf "$ROOT/etc/yum.repos.d/google-chrome.repo"
checkrc present-fedora-chrome-with 0 'app __repo-present google-chrome'
checkrc present-fedora-vscode-without 1 'app __repo-present vscode'

# --- bundle entries (engine level 2): states, value checks, fetch, unpack, remove, running programs
if [ "${KESTREL_CATALOG_LEVEL:-$(cat "$repo/guest/tools/CATALOG_ENGINE")}" -ge 2 ]; then
B=$T/bundle
mkdir -p "$B/srv"
# a small bundle: DIR VERSION [share files...]; the files go to $B/srv/NAME
mkb() { # NAME VERSION SHARE-FILE...
    bn=$1 bv=$2; shift 2
    rm -rf "$B/tree-$bn"; mkdir -p "$B/tree-$bn/wine/bin" "$B/tree-$bn/share"
    echo "$bv" > "$B/tree-$bn/VERSION"
    # (the stub wineserver logs its calls; with KESTREL_TEST_SPAWN=1 a Windows program starts just as it is asked to stop, and must be
    # ended all the same)
    cat > "$B/tree-$bn/wine/bin/wineserver" <<'WS'
#!/bin/sh
r=${0%/opt/*}
echo "$WINEPREFIX $*" >> "$r/wineserver.log"
if [ "${KESTREL_TEST_SPAWN:-}" = 1 ]; then
    sleep 300 >/dev/null 2>&1 &
    p=$!
    mkdir -p "$r/proc/$p"; ln -s /opt/kestrel-windows/wine/bin/wine "$r/proc/$p/exe"
    printf 'late.exe\000' > "$r/proc/$p/cmdline"; printf 'Uid:\t%s\n' "$(id -u)" > "$r/proc/$p/status"
    echo "$p" > "$r/spawned"
fi
WS
    chmod 755 "$B/tree-$bn/wine/bin/wineserver"
    for sf in "$@"; do
        case $sf in
            kestrel-windows-open.desktop) printf '[Desktop Entry]\nName=Open\nExec=x %%f\nMimeType=application/x-ms-dos-executable;application/x-msi;application/x-msdownload;\n' > "$B/tree-$bn/share/$sf" ;;
            *) echo "$sf" > "$B/tree-$bn/share/$sf" ;;
        esac
    done
    (cd "$B/tree-$bn" && tar -cf - .) | zstd -q -c > "$B/srv/$bn"
}
# the entry in a copy of the catalog: name, packages, and the bundle values of FILE (KEY=VALUE arguments override one key)
bcat() { # FILE VERSION [KEY=VALUE]...
    bf=$1 bv=$2; shift 2
    rm -rf "$T/cat-bd"; cp -R "$CAT" "$T/cat-bd"
    grep -qxF windows-apps "$T/cat-bd/ORDER" || echo windows-apps >> "$T/cat-bd/ORDER"
    {
        printf 'name\tWindows apps\nline\tRun Windows programs\nletter\tW\nicon\ticons/gimp.png\nneeds\t2\n'
        printf 'pkgs.debian\tlibx11-6 zstd\ninstalled\t/opt/kestrel-windows/VERSION\nlaunchers\tapp.kestrel.WindowsApps\n'
        printf 'bundle-version\t%s\nbundle-file\t%s\nbundle-size\t%s\nbundle-unpacked\t%s\nbundle-sha256\t%s\nbundle-url\tfile://%s\nabout\tSlower without root.\n' \
            "$bv" "$bf" "$(stat -c %s "$B/srv/$bf")" 5000 "$(sha256sum "$B/srv/$bf" | cut -d' ' -f1)" "$B/srv"
    } > "$T/cat-bd/windows-apps.app"
    for kv in "$@"; do
        k=${kv%%=*} v=${kv#*=}
        awk -F '\t' -v k="$k" -v v="$v" 'BEGIN { OFS = "\t" } $1 == k { $2 = v } { print }' "$T/cat-bd/windows-apps.app" > "$T/cat-bd/w.new" && mv "$T/cat-bd/w.new" "$T/cat-bd/windows-apps.app"
    done
    APPCAT=$T/cat-bd
}
mkb b1 11.16-k1
bcat b1 11.16-k1
newroot bd1 debian
mkdir -p "$ROOT/var/log/kestrel"
# states: absent, the same version, an older catalog, a newer catalog; no packages on this distribution
check bundle-state-missing missing 'app check windows-apps'
mkdir -p "$ROOT/opt/kestrel-windows"; echo 11.16-k1 > "$ROOT/opt/kestrel-windows/VERSION"
check bundle-state-installed installed 'app check windows-apps'
echo 11.16-k2 > "$ROOT/opt/kestrel-windows/VERSION"
check bundle-state-catalog-older installed 'app check windows-apps'
echo 11.16-k0 > "$ROOT/opt/kestrel-windows/VERSION"
check bundle-state-update update 'app check windows-apps'
checkrc bundle-state-update-status 1 'app check windows-apps'
check bundle-list-update 'windows-apps	update	Windows apps' 'app list | grep "^windows-apps	"'
check bundle-listfull-size "update	$(stat -c %s "$B/srv/b1")" 'app list --full | grep "^windows-apps	" | cut -f2,8'
check bundle-patch-update 'Windows apps has nothing to patch.' 'app patch windows-apps'
newroot bd0 fedora
check bundle-state-unavailable unavailable 'app check windows-apps'
# the version order: the shared table of pairs (A, B, A against B), A as the catalog's and B as the installed version
VT=$repo/tests/fixtures/bundle-versions.tsv
check bundle-versions-table yes '[ -s "$VT" ] && echo yes'
newroot bdv debian
mkdir -p "$ROOT/opt/kestrel-windows"
bad=
while IFS="$(printf '\t')" read -r va vb vw; do
    case $va in ''|'#'*) continue ;; esac
    bcat b1 "$va"
    echo "$vb" > "$ROOT/opt/kestrel-windows/VERSION"
    got=$(app check windows-apps 2>&1)
    case $vw in newer) want=update ;; older|equal) want=installed ;; *) want="bad row" ;; esac
    [ "$got" = "$want" ] || bad="$bad [$va $vb $vw: $got]"
done < "$VT"
check bundle-versions-order '' 'echo "$bad"'
# every value is checked before a step uses it
newroot bd2 debian
for kv in 'bundle-file=a/b.tar.zst' 'bundle-file=..' 'bundle-file=a b' 'bundle-version=1_2' 'bundle-version=1/2' \
          'bundle-sha256=abc' "bundle-sha256=$(printf '%064d' 0 | sed 's/0$/g/')" "bundle-sha256=$(printf 'A%063d' 0)" \
          'bundle-size=12k' 'bundle-size=' 'bundle-size=012' 'bundle-size=00' 'bundle-unpacked=-1' 'bundle-unpacked=0100' 'bundle-url=http://example.com/w' 'bundle-url=ftp://x/y' \
          'bundle-url=https:/x' 'bundle-url=http://127.0.0.2/w' 'bundle-url=http://127.0.0.1.example.com/w' 'installed=/usr/share/x/VERSION' 'installed=/opt/kestrel-x/../etc/VERSION'; do
    bcat b1 11.16-k1 "$kv"
    checkrc "bundle-value-refused-[$kv]" 1 'app __bundle-need windows-apps'
    checkrc "bundle-value-refused-fetch-[$kv]" 1 'app __bundle-fetch windows-apps'
done
bcat b1 11.16-k1 'bundle-url=https://example.com/w'
check bundle-value-https-ok "$(( $(stat -c %s "$B/srv/b1") + 5000 ))" 'app __bundle-need windows-apps'
bcat b1 11.16-k1 'bundle-url=http://127.0.0.1:8090/windows'
check bundle-value-loopback "$(( $(stat -c %s "$B/srv/b1") + 5000 ))" 'app __bundle-need windows-apps'
bcat b1 11.16-k1
mkdir -p "$ROOT/opt/kestrel-windows"
check bundle-need-installed "$(( $(stat -c %s "$B/srv/b1") + 5000 ))" 'app __bundle-need windows-apps'
check bundle-sizeinfo "windows-apps installed 1 $(stat -c %s "$B/srv/b1") libx11-6 zstd" 'echo 11.16-k1 > "$ROOT/opt/kestrel-windows/VERSION"; app __sizeinfo windows-apps'
check bundle-plan-remove ok 'app __plan-remove windows-apps'
# fetch: a hash that is not the file's leaves nothing behind
newroot bd3 debian
mkdir -p "$ROOT/var/log/kestrel"
bcat b1 11.16-k1 "bundle-sha256=$(printf '%064d' 1)"
check bundle-fetch-mismatch "The download did not match Kestrel's list." 'app __bundle-fetch windows-apps'
check bundle-fetch-mismatch-nothing-left '' 'ls -A "$ROOT/var/cache/kestrel/windows-apps"'
# a cut download keeps its part, and the next fetch continues it
bcat b1 11.16-k1
checkrc bundle-fetch-cut 1 'KESTREL_APP_FETCH_STOP=100 app __bundle-fetch windows-apps'
check bundle-fetch-cut-part 100 'stat -c %s "$ROOT/var/cache/kestrel/windows-apps/b1.part"'
checkrc bundle-fetch-resume 0 'app __bundle-fetch windows-apps'
check bundle-fetch-resumed-file "$(sha256sum < "$B/srv/b1")" 'sha256sum < "$ROOT/var/cache/kestrel/windows-apps/b1"'
check bundle-fetch-resumed-no-part '0' 'ls "$ROOT/var/cache/kestrel/windows-apps" | grep -c part'
# a part whose first bytes are wrong fails the check and is deleted
printf 'XXXX' > "$ROOT/var/cache/kestrel/windows-apps/b1.part"; rm -f "$ROOT/var/cache/kestrel/windows-apps/b1"
checkrc bundle-fetch-bad-part 1 'app __bundle-fetch windows-apps'
check bundle-fetch-bad-part-deleted '' 'ls -A "$ROOT/var/cache/kestrel/windows-apps"'
# a complete file that matches is used again (the source is not read)
app __bundle-fetch windows-apps >/dev/null 2>&1
bcat b1 11.16-k1 "bundle-url=file://$B/none"
checkrc bundle-fetch-reuse 0 'app __bundle-fetch windows-apps'
# a pack:windows bundle (the Google Play variant: its tools carry share/play): asked of the app on the to-host pipe, its progress
# in the status file (shown as the part file's size), the file handed over in run/packs (read-only to the guest: the app is told
# with packdone when the file is copied or the request ended, and empties it), checked against the catalog
PK=$T/pk
rm -rf "$PK"; mkdir -p "$PK/bin" "$PK/share"
cp "$APP" "$PK/bin/kestrel-app"; cp "$repo/guest/tools/CATALOG_ENGINE" "$PK/" 2>/dev/null || true
cp "$repo/guest/session/share/desktop-sets.tsv" "$PK/share/" 2>/dev/null || true
app_pk() { KESTREL_APP_TEST=1 KESTREL_APP_CAT=${APPCAT:-$CAT} KESTREL_APP_ROOT=$ROOT KESTREL_APP_IDLE=${PKIDLE:-20} sh "$PK/bin/kestrel-app" "$@"; }
# the app's side, played here: waits for the request, then writes the status lines of the script $2 (lines of: sleep, status text, or "file")
fakeapp() { # SCRIPT-FILE
    (
        i=0
        while ! grep -q "^pack	windows$" "$ROOT/run/kestrel/to-host" 2>/dev/null; do i=$((i + 1)); [ $i -lt 100 ] || exit 1; sleep 0.1; done
        mkdir -p "$ROOT/run/kestrel/packs"
        while IFS= read -r l; do
            case $l in
                file) cp "$B/srv/b1" "$ROOT/run/kestrel/packs/b1" ;;
                sleep*) sleep "${l#sleep }" ;;
                *) printf '%s\n' "$l" > "$ROOT/run/kestrel/packs/windows.status" ;;
            esac
        done < "$1"
    ) &
    fakepid=$!
}
bcat b1 11.16-k1 'bundle-url=pack:windows'
newroot pk1 debian
mkdir -p "$ROOT/var/log/kestrel" "$ROOT/run/kestrel"
checkrc pack-refused-without-marker 1 'app __bundle-fetch windows-apps'
check pack-refused-without-marker-text 'kestrel-app: windows-apps: bundle-url must start with https://' 'app __bundle-fetch windows-apps'
: > "$PK/share/play"
bsz=$(stat -c %s "$B/srv/b1")
printf 'progress 10 %s\nsleep 1\nwaiting Waiting for Wi-Fi\nsleep 1\nneeds-foreground\nsleep 1\nprogress %s %s\nfile\nready b1\n' "$bsz" "$bsz" "$bsz" > "$T/pk.script"
fakeapp "$T/pk.script"
checkrc pack-fetch 0 'app_pk __bundle-fetch windows-apps'
wait "$fakepid" 2>/dev/null || true
check pack-fetch-file "$(sha256sum < "$B/srv/b1")" 'sha256sum < "$ROOT/var/cache/kestrel/windows-apps/b1"'
# (the test's stand-in for the pipe is a file each line replaces: what is left is the last line)
check pack-done-line 'packdone	windows' 'cat "$ROOT/run/kestrel/to-host"'
# the app says it failed: that sentence is the error, nothing is kept
newroot pk2 debian
mkdir -p "$ROOT/var/log/kestrel" "$ROOT/run/kestrel"
printf 'progress 5 %s\nerror No connection to Google Play. Check the network and try again.\n' "$bsz" > "$T/pk.script"
fakeapp "$T/pk.script"
check pack-error-text 'No connection to Google Play. Check the network and try again.' 'app_pk __bundle-fetch windows-apps'
wait "$fakepid" 2>/dev/null || true
check pack-error-nothing-left '' 'ls -A "$ROOT/var/cache/kestrel/windows-apps"'
check pack-error-done-line 'packdone	windows' 'cat "$ROOT/run/kestrel/to-host"'
# another file than the catalog's, or one that does not match its hash, is refused
newroot pk3 debian
mkdir -p "$ROOT/var/log/kestrel" "$ROOT/run/kestrel"
printf 'file\nready other\n' > "$T/pk.script"
fakeapp "$T/pk.script"
check pack-other-file 'The app handed over another file than Kestrel'"'"'s list names.' 'app_pk __bundle-fetch windows-apps'
wait "$fakepid" 2>/dev/null || true
bcat b1 11.16-k1 'bundle-url=pack:windows' "bundle-sha256=$(printf '%064d' 1)"
newroot pk4 debian
mkdir -p "$ROOT/var/log/kestrel" "$ROOT/run/kestrel"
printf 'file\nready b1\n' > "$T/pk.script"
fakeapp "$T/pk.script"
check pack-wrong-hash "The download did not match Kestrel's list." 'app_pk __bundle-fetch windows-apps'
wait "$fakepid" 2>/dev/null || true
# a link where the file should be is not followed
bcat b1 11.16-k1 'bundle-url=pack:windows'
newroot pk5 debian
mkdir -p "$ROOT/var/log/kestrel" "$ROOT/run/kestrel/packs"
printf 'secret' > "$T/outside"
( i=0; while ! grep -q "^pack	windows$" "$ROOT/run/kestrel/to-host" 2>/dev/null; do i=$((i + 1)); [ $i -lt 100 ] || exit 1; sleep 0.1; done
  ln -s "$T/outside" "$ROOT/run/kestrel/packs/b1"; echo 'ready b1' > "$ROOT/run/kestrel/packs/windows.status" ) &
fakepid=$!
check pack-link-refused 'The bundle was not handed over.' 'app_pk __bundle-fetch windows-apps'
wait "$fakepid" 2>/dev/null || true
# silence ends the wait
newroot pk6 debian
mkdir -p "$ROOT/var/log/kestrel" "$ROOT/run/kestrel"
check pack-silence 'The app did not hand over the bundle in time.' 'PKIDLE=2 app_pk __bundle-fetch windows-apps'
# only the windows pack
bcat b1 11.16-k1 'bundle-url=pack:debian_xfce'
checkrc pack-other-name-refused 1 'app_pk __bundle-fetch windows-apps'
bcat b1 11.16-k1
# unpack: the folder, the share files the bundle has (the absent ones are skipped with a log line), the MIME defaults
bcat b1 11.16-k1
mkb b1 11.16-k1 kestrel-windows-open.desktop app.kestrel.WindowsApps.desktop
bcat b1 11.16-k1
app __bundle-fetch windows-apps >/dev/null 2>&1
mkdir -p "$ROOT/usr/local/share/applications"
printf '[Added Associations]\nx/y=a.desktop\n[Default Applications]\napplication/x-msi=other.desktop\n' > "$ROOT/usr/local/share/applications/mimeapps.list"
echo mine > "$ROOT/usr/local/share/applications/mine.desktop"
checkrc bundle-unpack 0 'app __bundle-unpack windows-apps'
check bundle-unpack-version 11.16-k1 'cat "$ROOT/opt/kestrel-windows/VERSION"'
check bundle-unpack-state installed 'app check windows-apps'
check bundle-unpack-cache-gone '' 'ls -A "$ROOT/var/cache/kestrel/windows-apps"'
check bundle-unpack-share 'app.kestrel.WindowsApps.desktop kestrel-windows-open.desktop mimeapps.list mine.desktop' 'echo $(ls "$ROOT/usr/local/share/applications")'
check bundle-unpack-skipped '3' 'grep -c "the bundle has no share/" "$ROOT/var/log/kestrel/desktop-install.log"'
check bundle-unpack-no-new-old '' 'ls -d "$ROOT"/opt/kestrel-windows.* 2>/dev/null'
check bundle-mime-added '[Added Associations]
x/y=a.desktop
[Default Applications]
application/x-ms-dos-executable=kestrel-windows-open.desktop
application/x-msdownload=kestrel-windows-open.desktop
application/x-msi=other.desktop' 'cat "$ROOT/usr/local/share/applications/mimeapps.list"'
check bundle-mime-record 'application/x-ms-dos-executable=kestrel-windows-open.desktop
application/x-msdownload=kestrel-windows-open.desktop' 'cat "$ROOT/var/lib/kestrel/apps/windows-apps.mime"'
# an update: the newer bundle replaces the folder; the MIME lines are not added twice
mkb b2 11.16-k2 kestrel-windows-open.desktop app.kestrel.WindowsApps.desktop
bcat b2 11.16-k2
check bundle-update-state update 'app check windows-apps'
check bundle-update-need "$(( $(stat -c %s "$B/srv/b2") + 5000 ))" 'app __bundle-need windows-apps'
checkrc bundle-update-fetch 0 'app __bundle-fetch windows-apps'
checkrc bundle-update-unpack 0 'app __bundle-unpack windows-apps'
check bundle-update-version '11.16-k2 installed' 'echo $(cat "$ROOT/opt/kestrel-windows/VERSION") $(app check windows-apps)'
check bundle-update-mime-once '1' 'grep -c "^application/x-msdownload=" "$ROOT/usr/local/share/applications/mimeapps.list"'
check bundle-update-record-once '2' 'wc -l < "$ROOT/var/lib/kestrel/apps/windows-apps.mime" | tr -d " "'
# a failed unpack keeps the installed bundle: a version other than the catalog's, a name with "..", a damaged file
mkb b3 11.16-k9
python3 -I - "$B/srv/b4" <<'PY'
import io, sys, tarfile
buf = io.BytesIO()
with tarfile.open(fileobj=buf, mode="w") as t:
    for name, data in (("VERSION", b"11.16-k3\n"), ("../evil", b"x")):
        ti = tarfile.TarInfo(name); ti.size = len(data); t.addfile(ti, io.BytesIO(data))
open(sys.argv[1] + ".tar", "wb").write(buf.getvalue())
PY
zstd -q -c "$B/srv/b4.tar" > "$B/srv/b4"; rm -f "$B/srv/b4.tar"
head -c 3000 /dev/urandom > "$B/srv/b5"
# links that point out of the folder: an absolute target, a target through "..", a hard link through ".."
python3 -I - "$B/srv" <<'PY'
import io, sys, tarfile
for name, kind, target in (("b6", tarfile.SYMTYPE, "/etc/passwd"), ("b7", tarfile.SYMTYPE, "../../../etc"), ("b8", tarfile.LNKTYPE, "../x")):
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w", format=tarfile.GNU_FORMAT) as t:
        ti = tarfile.TarInfo("VERSION"); d = b"11.16-k3\n"; ti.size = len(d); t.addfile(ti, io.BytesIO(d))
        ti = tarfile.TarInfo("wine/link"); ti.type = kind; ti.linkname = target; t.addfile(ti)
    open(sys.argv[1] + "/" + name + ".tar", "wb").write(buf.getvalue())
PY
for bk in b6 b7 b8; do zstd -q -c "$B/srv/$bk.tar" > "$B/srv/$bk"; rm -f "$B/srv/$bk.tar"; done
for bk in b3 b4 b5 b6 b7 b8; do
    bcat "$bk" 11.16-k3
    app __bundle-fetch windows-apps >/dev/null 2>&1
    checkrc "bundle-unpack-fails-$bk" 1 'app __bundle-unpack windows-apps'
    check "bundle-unpack-fails-keeps-$bk" '11.16-k2' 'cat "$ROOT/opt/kestrel-windows/VERSION"'
    check "bundle-unpack-fails-no-new-$bk" '' 'ls -d "$ROOT"/opt/kestrel-windows.* 2>/dev/null; ls "$ROOT/evil" 2>/dev/null'
done
check bundle-unpack-link-says 'Windows apps was not unpacked: it holds wine/link -> /etc/passwd.' 'bcat b6 11.16-k3; app __bundle-fetch windows-apps; app __bundle-unpack windows-apps'
check bundle-unpack-fails-says-version "Windows apps was not unpacked: its version is '11.16-k9', Kestrel's list says 11.16-k4." 'bcat b3 11.16-k4; app __bundle-fetch windows-apps; app __bundle-unpack windows-apps'
# never the same version again, never an older one (the download is allowed, the unpack refuses)
mkb b2 11.16-k2 kestrel-windows-open.desktop app.kestrel.WindowsApps.desktop
bcat b2 11.16-k2
app __bundle-fetch windows-apps >/dev/null 2>&1
check bundle-same-version-refused 'Windows apps 11.16-k2 is installed; Kestrel'"'"'s list names 11.16-k2, which is not newer.' 'app __bundle-unpack windows-apps'
mkb b1 11.16-k1
bcat b1 11.16-k1
app __bundle-fetch windows-apps >/dev/null 2>&1
check bundle-older-refused 'Windows apps 11.16-k2 is installed; Kestrel'"'"'s list names 11.16-k1, which is not newer.' 'app __bundle-unpack windows-apps'
check bundle-older-keeps '11.16-k2 installed' 'echo $(cat "$ROOT/opt/kestrel-windows/VERSION") $(app check windows-apps)'
check bundle-cli-install-installed 'Windows apps is installed and up to date.' 'app install windows-apps'
# the cache holds the current file only; a resume the server refuses starts once more from byte 0
mkdir -p "$ROOT/var/cache/kestrel/windows-apps"; echo old > "$ROOT/var/cache/kestrel/windows-apps/kestrel-windows_1-k1.tar.zst"; echo p > "$ROOT/var/cache/kestrel/windows-apps/x.part"
rm -f "$ROOT/var/cache/kestrel/windows-apps/b1"; head -c 100 "$B/srv/b1" > "$ROOT/var/cache/kestrel/windows-apps/b1.part"
checkrc bundle-fetch-noresume-restarts 0 'KESTREL_APP_FETCH_NORESUME=1 app __bundle-fetch windows-apps'
check bundle-fetch-cache-only-current 'b1' 'ls -A "$ROOT/var/cache/kestrel/windows-apps"'
head -c 100 "$B/srv/b1" > "$ROOT/var/cache/kestrel/windows-apps/b1.part"; rm -f "$ROOT/var/cache/kestrel/windows-apps/b1"
check bundle-fetch-cut-keeps-part 'b1.part' 'KESTREL_APP_FETCH_STOP=200 app __bundle-fetch windows-apps 2>/dev/null; ls -A "$ROOT/var/cache/kestrel/windows-apps"'
mkb b2 11.16-k2 kestrel-windows-open.desktop app.kestrel.WindowsApps.desktop
# running programs: the caller's processes below the bundle's wine/ folder, without Wine's service programs; stop ends them all
bcat b2 11.16-k2
newproc() { # PID PROGRAM [PREFIX]
    mkdir -p "$ROOT/proc/$1"
    ln -sfn /opt/kestrel-windows/wine/bin/wine "$ROOT/proc/$1/exe"
    printf '%s\000-x\000' "$2" > "$ROOT/proc/$1/cmdline"
    printf 'Name:\twine\nUid:\t%s\t%s\t%s\t%s\n' "${4:-$(id -u)}" "${4:-$(id -u)}" "${4:-$(id -u)}" "${4:-$(id -u)}" > "$ROOT/proc/$1/status"
    printf 'HOME=/home/u\000WINEPREFIX=%s\000' "${3:-/home/u/.local/share/kestrel/windows}" > "$ROOT/proc/$1/environ"
}
sleep 300 & bp1=$!
sleep 300 & bp2=$!
sleep 300 & bp3=$!
bsleepers="$bp1 $bp2 $bp3"
newproc "$bp1" 'C:\Program Files\Notepad++\notepad++.exe'
newproc "$bp2" 'C:\windows\system32\services.exe'
newproc "$bp3" '/opt/kestrel-windows/wine/bin/wineserver'
mkdir -p "$ROOT/proc/1"; ln -sfn /usr/bin/other "$ROOT/proc/1/exe"
check bundle-running '1' 'app __bundle-running windows-apps'
check bundle-running-all-bundles '1' 'app __bundle-running'
check bundle-running-other-user '0' 'KESTREL_APP_UID=99999 app __bundle-running windows-apps'
check bundle-running-root '1' 'KESTREL_APP_UID=0 app __bundle-running windows-apps'
# updaters that installers leave behind are no open programs (the copy of the list here, and the bundle's own list)
sleep 300 & bp4=$!
bsleepers="$bsleepers $bp4"
newproc "$bp4" 'C:\Program Files (x86)\Microsoft\EdgeUpdate\MicrosoftEdgeUpdate.exe'
check bundle-running-updater-not-counted '1' 'app __bundle-running windows-apps'
mkdir -p "$ROOT/opt/kestrel-windows/share"; grep -v '^#' "$repo/guest/windows/wine-services.list" > "$ROOT/opt/kestrel-windows/share/wine-services.list"
check bundle-running-updater-not-counted-list '1' 'app __bundle-running windows-apps'
rm -f "$ROOT/opt/kestrel-windows/share/wine-services.list"
checkrc bundle-running-not-a-bundle 3 'app __bundle-running gimp'
# the bundle's own list names the services when it has one (here: notepad++.exe too)
mkdir -p "$ROOT/opt/kestrel-windows/share"; printf '# x\nnotepad++.exe\nservices.exe\nwineserver\nmicrosoftedgeupdate.exe\n' > "$ROOT/opt/kestrel-windows/share/wine-services.list"
check bundle-running-bundle-list '0' 'app __bundle-running windows-apps'
rm -f "$ROOT/opt/kestrel-windows/share/wine-services.list"
# a launcher starting a program counts until its program runs (setting up the folder, waiting for another start); its program is
# then counted once; the menu watcher and other scripts are no program
newscript() { # PID INTERPRETER ARG... (the process's parent is NS_PP, else 1)
    nsp=$1 nsi=$2; shift 2
    mkdir -p "$ROOT/proc/$nsp"; ln -sfn "$nsi" "$ROOT/proc/$nsp/exe"
    : > "$ROOT/proc/$nsp/cmdline"
    for nsa in "$nsi" "$@"; do printf '%s\000' "$nsa" >> "$ROOT/proc/$nsp/cmdline"; done
    printf 'Name:\tx\nUid:\t%s\nPPid:\t%s\n' "$(id -u)" "${NS_PP:-1}" > "$ROOT/proc/$nsp/status"
}
sleep 300 & bl1=$!
sleep 300 & bl2=$!
sleep 300 & bl3=$!
sleep 300 & bl4=$!
sleep 300 & bl5=$!
bsleepers="$bsleepers $bl1 $bl2 $bl3 $bl4 $bl5"
newscript "$bl1" /usr/bin/dash /opt/kestrel-windows/bin/kestrel-wine run 87168f59ee31df11
# (a subshell of the launcher: the same command line, the launcher its parent)
NS_PP=$bl1 newscript "$bl5" /usr/bin/dash /opt/kestrel-windows/bin/kestrel-wine run 87168f59ee31df11
newscript "$bl2" /usr/bin/python3.13 /opt/kestrel-windows/bin/kestrel-windows-setup progress
newscript "$bl3" /usr/bin/python3.13 /opt/kestrel-windows/bin/kestrel-windows-menu watch
newscript "$bl4" /usr/bin/dash /opt/other/bin/kestrel-wine run 87168f59ee31df11
check bundle-running-starting '2' 'app __bundle-running windows-apps'
printf 'Name:\twine\nUid:\t%s\nPPid:\t%s\n' "$(id -u)" "$bl5" > "$ROOT/proc/$bp1/status"
check bundle-running-started-once '1' 'app __bundle-running windows-apps'
check bundle-running-starting-other-user '0' 'KESTREL_APP_UID=99999 app __bundle-running windows-apps'
checkrc bundle-need-not-a-bundle 3 'app __bundle-need gimp'
checkrc bundle-fetch-not-a-bundle 3 'app __bundle-fetch gimp'
check bundle-file "/var/cache/kestrel/windows-apps/b2 $(stat -c %s "$B/srv/b2")" 'app __bundle-file windows-apps'
rm -f "$ROOT/wineserver.log" "$ROOT/spawned"
checkrc bundle-stop 0 'KESTREL_TEST_SPAWN=1 app __bundle-stop windows-apps'
check bundle-stop-wineserver '/home/u/.local/share/kestrel/windows -k' 'cat "$ROOT/wineserver.log"'
check bundle-stop-killed '' 'for p in $bp1 $bp2 $bp3 $bp4 $bl1 $bl2 $bl5; do kill -0 $p 2>/dev/null && echo $p; done'
check bundle-stop-keeps-others "$bl3 $bl4" 'echo $(for p in $bl3 $bl4; do kill -0 $p 2>/dev/null && echo $p; done)'
kill $bl3 $bl4 2>/dev/null || true
check bundle-stop-killed-late-one '' 'p=$(cat "$ROOT/spawned" 2>/dev/null); [ -n "$p" ] || echo none; [ -z "$p" ] || ! kill -0 "$p" 2>/dev/null || echo "$p alive"'
wait $bsleepers 2>/dev/null; bsleepers=
rm -rf "$ROOT"/proc/[0-9]*
# remove: the folder, the share files, exactly the recorded MIME lines and the record; a home and other files stay
mkdir -p "$ROOT/home/u/.local/share/kestrel/windows"; echo x > "$ROOT/home/u/.local/share/kestrel/windows/system.reg"
mkdir -p "$ROOT/var/cache/kestrel/windows-apps"; echo p > "$ROOT/var/cache/kestrel/windows-apps/b2.part"
checkrc bundle-remove 0 'app __bundle-remove windows-apps'
check bundle-remove-state missing 'app check windows-apps'
check bundle-remove-cache '' 'ls -A "$ROOT/var/cache/kestrel"'
check bundle-remove-folder '' 'ls -d "$ROOT"/opt/kestrel-windows* 2>/dev/null'
check bundle-remove-share 'mimeapps.list mine.desktop' 'echo $(ls "$ROOT/usr/local/share/applications")'
check bundle-remove-mime '[Added Associations]
x/y=a.desktop
[Default Applications]
application/x-msi=other.desktop' 'cat "$ROOT/usr/local/share/applications/mimeapps.list"'
check bundle-remove-record '' 'ls "$ROOT/var/lib/kestrel/apps/" 2>/dev/null'
check bundle-remove-home-kept x 'cat "$ROOT/home/u/.local/share/kestrel/windows/system.reg"'
# the menus are told after an install or a removal: their root files and the merged folder get a new time (no new content)
mkdir -p "$ROOT/etc/xdg/menus/applications-merged"; printf '<Menu/>\n' > "$ROOT/etc/xdg/menus/xfce-applications.menu"
touch -d '2001-01-01' "$ROOT/etc/xdg/menus/xfce-applications.menu" "$ROOT/etc/xdg/menus/applications-merged"
app __bundle-remove windows-apps >/dev/null 2>&1
check bundle-menu-not-poked-in-tests '2001' 'date -r "$ROOT/etc/xdg/menus/xfce-applications.menu" +%Y'
KESTREL_APP_MENU_POKE=1 KESTREL_APP_MENU_DELAY=0 app __bundle-remove windows-apps >/dev/null 2>&1
check bundle-menu-poked "$(date +%Y) $(date +%Y) <Menu/>" 'echo $(date -r "$ROOT/etc/xdg/menus/xfce-applications.menu" +%Y) $(date -r "$ROOT/etc/xdg/menus/applications-merged" +%Y) $(cat "$ROOT/etc/xdg/menus/xfce-applications.menu")'
check bundle-menu-poke-makes-nothing 'applications-merged xfce-applications.menu' 'echo $(ls "$ROOT/etc/xdg/menus")'
# an installed bundle whose download values the list no longer accepts: running, stop and remove need only its folder
mkdir -p "$ROOT/opt/kestrel-windows"; echo 11.16-k2 > "$ROOT/opt/kestrel-windows/VERSION"
bcat b2 11.16-k2 'bundle-url=ftp://x/y' 'bundle-sha256=bad'
checkrc bundle-bad-values-fetch-refused 1 'app __bundle-fetch windows-apps'
check bundle-bad-values-running 0 'app __bundle-running windows-apps'
checkrc bundle-bad-values-stop 0 'app __bundle-stop windows-apps'
checkrc bundle-bad-values-remove 0 'app __bundle-remove windows-apps'
check bundle-bad-values-removed missing 'app check windows-apps'
# a mimeapps.list without the section gets one
newroot bd4 debian
mkb b1 11.16-k1 kestrel-windows-open.desktop
bcat b1 11.16-k1
app __bundle-fetch windows-apps >/dev/null 2>&1
app __bundle-unpack windows-apps >/dev/null 2>&1
check bundle-mime-new-file '[Default Applications]
application/x-ms-dos-executable=kestrel-windows-open.desktop
application/x-msi=kestrel-windows-open.desktop
application/x-msdownload=kestrel-windows-open.desktop' 'cat "$ROOT/usr/local/share/applications/mimeapps.list"'
app __bundle-remove windows-apps >/dev/null 2>&1
check bundle-mime-new-file-removed '[Default Applications]' 'cat "$ROOT/usr/local/share/applications/mimeapps.list"'
# a tar that cannot make folders (as on a system without root where tar asks openat2() with RESOLVE_BENEATH): Python unpacks
# it with the same rules; FTAR_HIDE=1 also lists nothing, so only Python's own check of each member stands
mkdir -p "$T/ftar"
cat > "$T/ftar/tar" <<FT
#!/bin/sh
case \$1 in
    -x*) cat > /dev/null; echo "tar: wine/bin: Cannot mkdir: \${FTAR_ERR:-Function not implemented}" >&2; exit 2 ;;
    -t*) if [ "\${FTAR_HIDE:-}" = 1 ]; then cat > /dev/null; exit 0; fi ;;
esac
exec $(command -v tar) "\$@"
FT
chmod 755 "$T/ftar/tar"
ftapp() { (PATH=$T/ftar:$PATH; export PATH; umask 022; app "$@"); }
fthide() { (FTAR_HIDE=1; export FTAR_HIDE; ftapp "$@"); }
python3 -I - "$B/srv/b9.tar" <<'PY'
import io, sys, tarfile
with tarfile.open(sys.argv[1], mode="w", format=tarfile.GNU_FORMAT) as t:
    def add(name, kind=tarfile.REGTYPE, mode=0o644, data=b"", link="", uid=1234):
        ti = tarfile.TarInfo(name); ti.type = kind; ti.mode = mode; ti.uid = ti.gid = uid; ti.uname = ti.gname = "nobody"
        ti.linkname = link; ti.size = len(data); ti.mtime = 1700000000
        t.addfile(ti, io.BytesIO(data) if data else None)
    add(".", tarfile.DIRTYPE, 0o755)
    add("VERSION", data=b"11.16-k5\n")
    add("wine", tarfile.DIRTYPE, 0o755)
    add("wine/bin", tarfile.DIRTYPE, 0o777)
    add("wine/bin/wine", mode=0o4777, data=b"#!/bin/sh\n")
    add("wine/bin/wine64", tarfile.SYMTYPE, link="wine")
    add("wine/lib/a/b/c", tarfile.DIRTYPE, 0o755)
    add("wine/lib/a/b/c/x.so", mode=0o666, data=b"so")
    add("wine/lib/a/b/y.so", tarfile.LNKTYPE, link="wine/lib/a/b/c/x.so")
PY
zstd -q -c "$B/srv/b9.tar" > "$B/srv/b9"; rm -f "$B/srv/b9.tar"
newroot bd5 debian
mkdir -p "$ROOT/var/log/kestrel"
bcat b9 11.16-k5
ftapp __bundle-fetch windows-apps >/dev/null 2>&1
checkrc bundle-py-unpack 0 'ftapp __bundle-unpack windows-apps'
check bundle-py-unpack-state '11.16-k5 installed' 'echo $(cat "$ROOT/opt/kestrel-windows/VERSION") $(app check windows-apps)'
check bundle-py-unpack-logged 1 'grep -c "windows-apps: tar could not unpack (tar: wine/bin: Cannot mkdir: Function not implemented); unpacking with Python" "$ROOT/var/log/kestrel/desktop-install.log"'
check bundle-py-unpack-modes '755 755 755 644 644' 'cd "$ROOT/opt/kestrel-windows" && stat -c %a wine wine/bin wine/bin/wine wine/lib/a/b/c/x.so wine/lib/a/b/y.so | paste -s -d " " -'
check bundle-py-unpack-links 'wine 2' 'cd "$ROOT/opt/kestrel-windows" && echo $(readlink wine/bin/wine64) $(stat -c %h wine/lib/a/b/y.so)'
check bundle-py-unpack-owner "$(id -u)" 'stat -c %u "$ROOT/opt/kestrel-windows/wine/lib/a/b/c/x.so"'
check bundle-py-unpack-mtime 1700000000 'stat -c %Y "$ROOT/opt/kestrel-windows/wine/lib/a/b/c/x.so"'
check bundle-py-unpack-no-new-old '' 'ls -d "$ROOT"/opt/kestrel-windows.* 2>/dev/null'
# Python's own check of each member (the listing shows nothing): a name with "..", links out of the folder
for bk in b4 b6 b7 b8; do
    bcat "$bk" 11.16-k6
    ftapp __bundle-fetch windows-apps >/dev/null 2>&1
    checkrc "bundle-py-refuses-$bk" 1 'fthide __bundle-unpack windows-apps'
    check "bundle-py-refuses-keeps-$bk" '11.16-k5' 'cat "$ROOT/opt/kestrel-windows/VERSION"'
    check "bundle-py-refuses-no-new-$bk" '' 'ls -d "$ROOT"/opt/kestrel-windows.* "$ROOT/evil" "$ROOT/opt/evil" 2>/dev/null'
done
check bundle-py-refuses-says 'windows-apps: python3: refused: wine/link -> /etc/passwd' 'grep -o "windows-apps: python3: refused: [^ ]* -> [^ ]*" "$ROOT/var/log/kestrel/desktop-install.log" | head -n 1'
# a damaged file fails in both
bcat b5 11.16-k6
ftapp __bundle-fetch windows-apps >/dev/null 2>&1
checkrc bundle-py-damaged 1 'fthide __bundle-unpack windows-apps'
check bundle-py-damaged-keeps '11.16-k5' 'cat "$ROOT/opt/kestrel-windows/VERSION"'
# tar failing for any other reason: no second try
bcat b9 11.16-k6
ftapp __bundle-fetch windows-apps >/dev/null 2>&1
BLOG=$ROOT/var/log/kestrel/desktop-install.log
: > "$BLOG"
checkrc bundle-py-other-error 1 '(FTAR_ERR="Permission denied"; export FTAR_ERR; ftapp __bundle-unpack windows-apps)'
check bundle-py-other-error-no-python 0 'grep -c "unpacking with Python" "$BLOG"'
check bundle-py-other-error-logged 1 'grep -c "windows-apps: tar: wine/bin: Cannot mkdir: Permission denied" "$BLOG"'
check bundle-py-other-error-keeps '11.16-k5' 'cat "$ROOT/opt/kestrel-windows/VERSION"'
# devices and pipes are refused by the listing check and by Python's
python3 -I - "$B/srv" <<'PY'
import io, sys, tarfile
for name, kind in (("b10", tarfile.FIFOTYPE), ("b11", tarfile.CHRTYPE)):
    with tarfile.open(sys.argv[1] + "/" + name + ".tar", mode="w", format=tarfile.GNU_FORMAT) as t:
        ti = tarfile.TarInfo("VERSION"); d = b"11.16-k6\n"; ti.size = len(d); t.addfile(ti, io.BytesIO(d))
        ti = tarfile.TarInfo("wine/dev"); ti.type = kind; ti.devmajor = 1; ti.devminor = 3; t.addfile(ti)
PY
for bk in b10 b11; do
    zstd -q -c "$B/srv/$bk.tar" > "$B/srv/$bk"; rm -f "$B/srv/$bk.tar"
    bcat "$bk" 11.16-k6
    ftapp __bundle-fetch windows-apps >/dev/null 2>&1
    check "bundle-special-refused-$bk" 'Windows apps was not unpacked: it holds wine/dev (a device or pipe).' 'app __bundle-unpack windows-apps'
    : > "$BLOG"
    checkrc "bundle-py-special-refused-$bk" 1 'fthide __bundle-unpack windows-apps'
    check "bundle-py-special-says-$bk" 1 'grep -c "windows-apps: python3: refused: wine/dev (a device or pipe)" "$BLOG"'
    check "bundle-special-keeps-$bk" '11.16-k5' 'cat "$ROOT/opt/kestrel-windows/VERSION"'
done
# Wine's service programs: the copy here is the bundle's list
check bundle-services-copy-matches "$(grep -v '^#' "$repo/guest/windows/wine-services.list" | sort | paste -s -d ' ' -)" \
    'sed -n "s/^BUNDLE_SERVICES=.\(.*\).$/\1/p" "$APP" | tr " " "\n" | grep . | sort | paste -s -d " " -'
APPCAT=
fi

# Chrome and Chromium: the system title bar choice (guest/tools/bin/kestrel-chrome-prefs) and when kestrel-launchd asks for it.
# Fedora's layout: the profile is ~/.config/chromium (the program is /usr/lib64/chromium-browser/chromium-browser, named
# "chromium-browser" in the process list); a profile made by an earlier start has no choice yet.
CP=$repo/guest/tools/bin/kestrel-chrome-prefs
cpval() { python3 -I -c 'import json,sys; print(str(json.load(open(sys.argv[1]))["browser"]["custom_chrome_frame"]).lower())' "$1"; }
mkdir -p "$T/cp/fedora/chromium/Default"
printf '{"browser":{"window_placement":{"left":10}},"profile":{"name":"Person 1"}}' > "$T/cp/fedora/chromium/Default/Preferences"
check chrome-prefs-fedora-profile-set 'false' \
    'XDG_CONFIG_HOME=$T/cp/fedora sh "$CP"; cpval "$T/cp/fedora/chromium/Default/Preferences"'
check chrome-prefs-fedora-keeps-other-values 'Person 1 10' \
    'python3 -I -c "import json,sys; d=json.load(open(sys.argv[1])); print(d[\"profile\"][\"name\"], d[\"browser\"][\"window_placement\"][\"left\"])" "$T/cp/fedora/chromium/Default/Preferences"'
mkdir -p "$T/cp/chosen/chromium/Default"
printf '{"browser":{"custom_chrome_frame":true}}' > "$T/cp/chosen/chromium/Default/Preferences"
check chrome-prefs-keeps-a-later-choice 'true' \
    'XDG_CONFIG_HOME=$T/cp/chosen sh "$CP"; cpval "$T/cp/chosen/chromium/Default/Preferences"'
# A Chromium that has never run has no Preferences: Chromium's first run builds the profile from its initial preferences and
# drops a file it did not write, so the helper also leaves the "First Run" mark (Chromium keeps the file as it is then);
# Chrome and a profile that exists get no mark
mkdir -p "$T/cp/fresh/chromium" "$T/cp/fresh/google-chrome"
check chrome-prefs-first-start-choice-set 'false' \
    'XDG_CONFIG_HOME=$T/cp/fresh sh "$CP"; cpval "$T/cp/fresh/chromium/Default/Preferences"'
check chrome-prefs-first-start-has-first-run-mark 1 \
    '[ -f "$T/cp/fresh/chromium/First Run" ] && echo 1 || echo 0'
check chrome-prefs-chrome-gets-no-first-run-mark 0 \
    '[ -e "$T/cp/fresh/google-chrome/First Run" ] && echo 1 || echo 0'
check chrome-prefs-existing-profile-gets-no-first-run-mark 0 \
    '[ -e "$T/cp/fedora/chromium/First Run" ] && echo 1 || echo 0'
# "Running" is told per profile, by the live process its SingletonLock names: Chrome open does not hold Chromium back, and
# Chromium open on its own profile does (the helper would race with the file it rewrites on exit); a lock left by a process
# that is gone does not count
mkdir -p "$T/cp/run/chromium/Default" "$T/cp/run/google-chrome/Default"
printf '{"profile":{"name":"A"}}' > "$T/cp/run/chromium/Default/Preferences"
printf '{"profile":{"name":"B"}}' > "$T/cp/run/google-chrome/Default/Preferences"
sleep 60 & cp_live=$!
ln -s "host-$cp_live" "$T/cp/run/google-chrome/SingletonLock"
check chrome-prefs-other-browser-running-does-not-hold-chromium-back 'true false' \
    'XDG_CONFIG_HOME=$T/cp/run sh "$CP"; cpset() { python3 -I -c "import json,sys; print(\"custom_chrome_frame\" in json.load(open(sys.argv[1])).get(\"browser\", {}))" "$1"; }; echo $(cpset "$T/cp/run/chromium/Default/Preferences" | tr A-Z a-z) $(cpset "$T/cp/run/google-chrome/Default/Preferences" | tr A-Z a-z)'
rm -f "$T/cp/run/google-chrome/SingletonLock"
mkdir -p "$T/cp/run2/chromium/Default"
printf '{"profile":{"name":"A"}}' > "$T/cp/run2/chromium/Default/Preferences"
ln -s "host-$cp_live" "$T/cp/run2/chromium/SingletonLock"
check chrome-prefs-browser-running-on-the-profile-is-left-alone 'False' \
    'XDG_CONFIG_HOME=$T/cp/run2 sh "$CP"; python3 -I -c "import json,sys; print(\"custom_chrome_frame\" in json.load(open(sys.argv[1])).get(\"browser\", {}))" "$T/cp/run2/chromium/Default/Preferences"'
kill "$cp_live" 2>/dev/null; wait "$cp_live" 2>/dev/null || true
check chrome-prefs-a-lock-of-a-gone-process-does-not-count 'false' \
    'XDG_CONFIG_HOME=$T/cp/run2 sh "$CP"; cpval "$T/cp/run2/chromium/Default/Preferences"'
# kestrel-launchd runs the helper before it starts a Chrome or Chromium (one installed after the session began has no choice
# yet), on XFCE only and for no other program
cp_block=$(sed -n '/^chrome_prefs() {/,/^}/p' "$repo/guest/session/bin/kestrel-launchd")
printf '#!/bin/sh\necho ran >> "%s/cp/ran"\n' "$T" > "$T/cp/helper"
chmod +x "$T/cp/helper"
cp_launch() { # DESKTOP COMMAND: how often the helper ran for that start
    rm -f "$T/cp/ran"
    XDG_CURRENT_DESKTOP=$1 sh -c "$cp_block"'
chrome_prefs_bin=$1; chrome_prefs "$2"' sh "$T/cp/helper" "$2"
    if [ -f "$T/cp/ran" ]; then wc -l < "$T/cp/ran" | tr -d ' '; else echo 0; fi
}
check launchd-chrome-prefs-fedora-chromium 1 'cp_launch XFCE "chromium-browser"'
check launchd-chrome-prefs-chrome 1 'cp_launch XFCE "/usr/bin/google-chrome-stable"'
check launchd-chrome-prefs-other-program 0 'cp_launch XFCE "mousepad"'
check launchd-chrome-prefs-not-on-kde 0 'cp_launch KDE "chromium-browser"'

echo
if [ -n "${skipped:-}" ]; then echo "SKIPPED: $skipped group(s) of cases need gpg, which is not installed here (key_refresh, shipped key fingerprints)"; fi
if [ $fail = 0 ]; then echo "all ok${skipped:+ (with $skipped group(s) skipped)}"; else echo "FAILED"; fi
exit $fail
