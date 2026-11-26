#!/usr/bin/env bash
# Tablet dry run of the catalog's apps: for each app, on one Linux system of the device, set up
# the app's vendor source, let the package manager simulate the install, remove the source again unless it was there before, install
# nothing, and record pass or fail for the app's files (the "apphash" of tools/catalog.sh) and this distribution.
#   tools/test-catalog-device.sh [-s ADBSERIAL] [-S SYSTEM] [--all] [ID...]
#     -s ADBSERIAL  the device (adb -s); default: the only one connected
#     -S SYSTEM     the system's folder in the app's files (s-xxxxxxxxxxxx); default $KESTREL_SYSTEM. The commands run as guest root in
#                   a runtime of their own on that system's files with the app's two guest binds (tools and catalog), so the
#                   system must be running (its DNS proxy is the network); the same files, a second process. Debug builds only (run-as).
#     ID...         the apps to test; default: every app whose record for this distribution is missing or stale
#     --all         every app, stale or not
# It refuses unless the catalog the Linux uses is the project's: `kestrel-app catalog --hash` in the guest must equal line 2 of
# guest/tools/share/apps/SERIAL, and `tools/catalog.sh check` must pass. To make the device use the project's tree, serve it with
#   tools/catalog.sh build --test --serial N     (N above the device's floor; the content hash does not depend on the serial)
#   tools/serve.sh ; tools/catalog.sh check-now --url http://127.0.0.1:8090/catalog/     and wait for the switch (tools/catalog.sh log)
# (serve.sh's adb reverse makes the PC's server the device's 127.0.0.1:8090: the app refuses plain HTTP to any other address)
# Each app's run starts by refreshing the package lists (apt-get update with APT::Update::Error-Mode=any, dnf --refresh, and on Arch a
# private copy of the pacman database, so the system's own is not touched); a refresh that fails is the app's `fail: refresh: ...`.
# A guest that answers nothing, or whose catalog is no longer the project's, stops the run and writes no record. Apt's package lists
# are the one thing a run leaves changed (the system's own update would do the same).
# Records: tests/catalog-records/ID.DISTRIBUTION, one line, tab separated: apphash, UTC date, result, serial of the catalog.
# The result is `pass`, `n/a` (the app has no packages on this distribution) or `fail: STEP: detail`; only pass and n/a count as
# fresh, so a failed app is run again. The app's `installed` marker and its source's presence (and the vendor key and source files,
# the rpm keys included) must be what they were at the start, or the record fails.
set -euo pipefail
export LC_ALL=C
root=$(cd "$(dirname "$0")/.." && pwd)
CATDIR=$root/guest/tools/share/apps
REC=${KESTREL_CATALOG_RECORDS:-$root/tests/catalog-records}
ADB=${ANDROID_HOME:-$HOME/Android/sdk}/platform-tools/adb

die() { echo "test-catalog-device.sh: $*" >&2; exit 1; }

SYSTEM=${KESTREL_SYSTEM:-}
ALL=0
IDS=()
while [ $# -gt 0 ]; do
    case $1 in
        -s) [ $# -ge 2 ] || die "-s needs a device serial"; export ANDROID_SERIAL=$2; shift 2 ;;
        -S) [ $# -ge 2 ] || die "-S needs a system folder"; SYSTEM=$2; shift 2 ;;
        --all) ALL=1; shift ;;
        -*) die "unknown option '$1'" ;;
        *) IDS+=("$1"); shift ;;
    esac
done
case $SYSTEM in
    s-[0-9a-f]*|guest) ;;
    '') die "name the system with -S (a folder of the app's files: s-xxxxxxxxxxxx; 'tools/app-sh.sh \"ls -d s-*\"' lists them)" ;;
    *) die "bad system name '$SYSTEM'" ;;
esac
case $SYSTEM in *[!A-Za-z0-9-]*) die "bad system name '$SYSTEM'" ;; esac

# the app's DNS proxy port: the guest's resolver (127.0.0.53) needs it, and only a running session has one. A no-root (Burrow) session
# is a runtime process with the system's folder after -g and the port after -d; a root-mode session is a "--root-stage" process
# (runtime/launcher/root.c) with the same options as the app gave kestrel-run: --rootfs FOLDER ... --dns PORT. Either way the process
# line names files/SYSTEM and the port follows -d or --dns (read with su: the tablet is rooted; the process list is not visible to run-as)
procs=$("$ADB" shell "su -c 'ps -A -o ARGS'" 2>/dev/null | tr -d '\r' | grep -E -- "files/$SYSTEM( |\$)" | grep -E -- ' (-g |--root-stage )' || true)
dnsport=$(printf '%s\n' "$procs" | grep -oE ' (-d|--dns) [0-9]+( |$)' | head -n 1 | grep -oE '[0-9]+' || true)
case $dnsport in ''|*[!0-9]*) die "system $SYSTEM is not running (no DNS proxy): start the system from the app first; the network does not work without it" ;; esac
# the tools folder the session mounts (its --bind-ro of files/guest-tools/ID), not whichever folder is first
toolsid=$(printf '%s\n' "$procs" | grep -oE 'guest-tools/[0-9a-f]+' | head -n 1 | cut -d/ -f2 || true)
case $toolsid in ''|*[!0-9a-f]*) die "could not read which guest-tools folder the session of $SYSTEM uses" ;; esac
# a root-mode session (--root-stage) owns its files as real root: the second process must be a root one too (the app's runtime runs su
# itself, runtime/launcher/root.c), or apt cannot even lock its lists
backend=trap
case $procs in *' --root-stage '*) backend=root ;; esac

# run a command in the system as guest root, with the two guest binds the session has
guest() { # COMMAND (a shell script, any quoting)
    local b64 dns=
    b64=$(printf '%s' "$1" | base64 -w0)
    dns="--dns $dnsport"
    "$root/tools/app-sh.sh" 'T=$KESTREL_FILES/guest-tools/'"$toolsid"'; exec $KESTREL_LIB/libkestrel_run.so --backend '"$backend"' --rootfs $KESTREL_FILES/'"$SYSTEM"' --state $KESTREL_FILES/state-'"$SYSTEM"' '"$dns"' --bind-ro-guest $T:/opt/kestrel/tools --bind-ro-guest $KESTREL_FILES/catalog:/opt/kestrel/catalog -- /usr/bin/env -i HOME=/root TERM=dumb PATH=/opt/kestrel/tools/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin DEBIAN_FRONTEND=noninteractive /bin/sh -c "echo '"$b64"' | base64 -d | sh"' | tr -d '\r'
}

# the project's catalog must be the one in use
bash "$root/tools/catalog.sh" check --dir "$CATDIR" >/dev/null || die "the catalog changed since its serial: run tools/catalog.sh bump"
want=$(sed -n 2p "$CATDIR/SERIAL")
distro=$(guest 'kestrel-app __distro' 2>/dev/null | tail -n 1) || true
case $distro in debian|ubuntu|fedora|arch) ;; *) die "could not read the distribution of $SYSTEM (got '$distro'): is the system there and the app a debug build?" ;; esac
have=$(guest 'kestrel-app catalog --hash' 2>/dev/null | tail -n 1) || true
kind=$(guest 'kestrel-app catalog' 2>/dev/null | tail -n 1) || true
if [ "$have" != "$want" ]; then
    die "the catalog this Linux uses ($kind, content ${have:-unknown}) is not the project's (content $want). Serve the tree with 'tools/catalog.sh build --test --serial N' (N above the device's floor), run 'tools/catalog.sh check-now --url ...' and wait for the switch ('tools/catalog.sh log'), then run this again"
fi
serial=$(sed -n 1p "$CATDIR/SERIAL")
mkdir -p "$REC"

named=1
if [ ${#IDS[@]} -eq 0 ]; then
    named=0
    while read -r id; do [ -z "$id" ] || IDS+=("$id"); done < "$CATDIR/ORDER"
fi
for id in "${IDS[@]}"; do
    case $id in *[!a-z0-9._-]*|'') die "bad app id '$id'" ;; esac
    [ -f "$CATDIR/$id.app" ] || die "no app '$id' in the catalog"
done

# the dry run of one app, as a script for the guest; its last RESULT line is "pass", "n/a" or "fail: STEP: detail"
script() { # ID
    printf 'ID=%s\nD=%s\nWANT=%s\n' "$1" "$distro" "$want"
    cat <<'EOS'
out() { rm -rf /tmp/kdb; echo "RESULT $*"; exit 0; }
# the catalog may have switched since the check on the PC: nothing is recorded then
[ "$(kestrel-app catalog --hash 2>/dev/null | tail -n 1)" = "$WANT" ] || out "abort: the catalog this Linux uses is no longer the project's"
pk=$(kestrel-app __pkgs "$ID" 2>&1) || { case $pk in *"not available"*|*"no longer offered"*) out "n/a" ;; *) out "fail: __pkgs: $pk" ;; esac; }
st0=$(kestrel-app check "$ID" 2>/dev/null || true)
if kestrel-app __repo-present "$ID"; then pre=1; else pre=0; fi
# the files of the vendor sources, to see that a source that was there is unchanged and one that was not is gone
snap() { { find /etc/apt/sources.list.d /etc/apt/keyrings /etc/apt/trusted.gpg.d /etc/yum.repos.d /etc/pki/rpm-gpg /usr/share/keyrings -type f 2>/dev/null | sort | xargs -r sha256sum 2>/dev/null; rpm -q gpg-pubkey 2>/dev/null | sort; } | sha256sum | cut -d' ' -f1; }
s0=$(snap)
fail=
step() { # NAME COMMAND...
    n=$1; shift
    o=$("$@" 2>&1) && return 0
    fail="$n: $(echo "$o" | tail -n 3 | tr '\n\t' '  ' | cut -c1-300)"
    return 1
}
# the package lists, fresh and checked: a failed refresh is the app's failure, never a simulation on old lists
refresh() {
    case $D in
        debian|ubuntu) apt-get update -qq -o APT::Update::Error-Mode=any ;;
        arch) rm -rf /tmp/kdb && mkdir -p /tmp/kdb && cp -a /var/lib/pacman/local /tmp/kdb/ && pacman --dbpath /tmp/kdb -Sy ;;
    esac
}
sim() {
    case $D in
        debian|ubuntu) apt-get install -s $pk ;;
        fedora)
            dnf=$(command -v dnf5 || command -v dnf)
            o=$("$dnf" install --assumeno --refresh $pk 2>&1) || true
            echo "$o" | tail -n 25
            if echo "$o" | grep -qiE 'no match for argument|unable to find a match|nothing provides|^problem|cannot download|failed to download'; then return 1; fi
            echo "$o" | grep -qiE 'transaction summary|total download size|nothing to do|already installed|operation aborted' ;;
        arch) pacman --dbpath /tmp/kdb -Sp $pk ;;
    esac
}
if [ "$pre" = 0 ]; then
    step "__repo-setup" kestrel-app __repo-setup "$ID" || { kestrel-app __repo-remove "$ID" >/dev/null 2>&1; out "fail: $fail"; }
fi
step "refresh" refresh || { [ "$pre" = 1 ] || kestrel-app __repo-remove "$ID" >/dev/null 2>&1; out "fail: $fail"; }
step "simulate" sim || { [ "$pre" = 1 ] || kestrel-app __repo-remove "$ID" >/dev/null 2>&1; out "fail: $fail"; }
if [ "$pre" = 0 ]; then
    step "__repo-remove" kestrel-app __repo-remove "$ID" || out "fail: $fail"
    if kestrel-app __repo-present "$ID" >/dev/null 2>&1; then out "fail: __repo-remove: the source is still there"; fi
fi
[ "$(snap)" = "$s0" ] || out "fail: source: the files of the vendor sources are not what they were"
st1=$(kestrel-app check "$ID" 2>/dev/null || true)
[ "$st0" = "$st1" ] || out "fail: marker: the app's state was '$st0' and is now '$st1'"
out pass
EOS
}

ran=0 fresh=0 fails=0
for id in "${IDS[@]}"; do
    h=$(bash "$root/tools/catalog.sh" apphash "$id")
    f=$REC/$id.$distro
    if [ "$named" = 0 ] && [ "$ALL" = 0 ] && [ -f "$f" ] && [ "$(cut -f1 "$f")" = "$h" ]; then
        case $(cut -f3 "$f") in pass|n/a) fresh=$((fresh + 1)); continue ;; esac
    fi
    res=$(guest "$(script "$id")" 2>&1 | sed -n 's/^RESULT //p' | tail -n 1) || true
    [ -n "$res" ] || die "$id: no RESULT line from the guest (the system stopped? the app is not a debug build?): nothing recorded for it"
    case $res in abort:*) die "$id: ${res#abort: }: nothing recorded" ;; esac
    printf '%s\t%s\t%s\t%s\n' "$h" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$res" "$serial" > "$f"
    echo "$id.$distro: $res"
    ran=$((ran + 1))
    case $res in pass|n/a) ;; *) fails=$((fails + 1)) ;; esac
done
[ "$fresh" = 0 ] || echo "($fresh apps already have a fresh record for $distro)"
[ "$fails" = 0 ] || die "$fails app(s) failed"
