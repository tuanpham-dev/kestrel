#!/bin/sh
# Tests the Install apps window (guest/apps/kestrel-install-apps) on the PC: no tablet, no Linux system, no installer.
#   sh tools/test-install-apps-window.sh              the self-test of the model, then every scenario headless
#   sh tools/test-install-apps-window.sh NAME...      the self-test, then only these scenarios
#   sh tools/test-install-apps-window.sh --show NAME  the window on this desktop with scenario NAME, until it is closed
# A scenario is tests/fixtures/install-apps/scenarios/NAME.txt: the stub's answers (kestrel-app-stub, which stands in for
# kestrel-app) and, in lines that start with @, the steps the window runs on its own main loop (--script). An optional
# NAME.log holds the requests the stub must have got (list and watch are left out), one per line, in order. A line
# `#env NAME=VALUE` gives the window an environment variable (test switches); `#args ARG...` gives it arguments (--show ID);
# `#helper NAME` runs
# tests/fixtures/install-apps/helpers/NAME.sh beside it (real pointer and key input through xdotool; skipped without it);
# NAME.watches holds how many times `watch` must have been started. Scenarios called shot-* write screenshots and
# run twice, in Adwaita light and dark (GTK_THEME), with -light or -dark added to the pictures' names.
# Headless runs use xvfb-run with GDK_BACKEND=x11 and the cairo renderer; when GTK 4 for Python or xvfb-run is missing the
# scenarios are skipped with a message and the exit status is 77 (the self-test ran). Screenshots go to
# build/install-apps-shots/ (KESTREL_INSTALL_APPS_SHOTS names another folder). Nothing else outside the temporary folder
# is written; every child has a time-out (KESTREL_INSTALL_APPS_TIMEOUT seconds per scenario, default 90).
set -eu
here=$(cd "$(dirname "$0")" && pwd)
repo=$here/..
PROG=$repo/guest/apps/kestrel-install-apps
FIX=$repo/tests/fixtures/install-apps
SHOTS=${KESTREL_INSTALL_APPS_SHOTS:-$repo/build/install-apps-shots}
LIMIT=${KESTREL_INSTALL_APPS_TIMEOUT:-90}
T=$(mktemp -d)
trap 'rm -rf "$T"' EXIT INT TERM
export KESTREL_INSTALL_APPS_TEST=1

# the stub's answers for scenario $1 (the state folder $T/state-$1 is the stub's own)
stub_env() {
    rm -rf "$T/state-$1"
    mkdir -p "$T/state-$1"
    : > "$T/log-$1"
    KESTREL_APP_CMD=$FIX/kestrel-app-stub
    KESTREL_STUB_SCENARIO=$FIX/scenarios/$1.txt
    KESTREL_STUB_STATE=$T/state-$1
    KESTREL_STUB_LOG=$T/log-$1
    export KESTREL_APP_CMD KESTREL_STUB_SCENARIO KESTREL_STUB_STATE KESTREL_STUB_LOG
}

if [ "${1:-}" = --show ]; then
    [ $# -eq 2 ] && [ -f "$FIX/scenarios/$2.txt" ] || { echo "usage: sh tools/test-install-apps-window.sh --show NAME  (one of: $(ls "$FIX/scenarios" | sed -n 's/\.txt$//p' | tr '\n' ' '))" >&2; exit 2; }
    stub_env "$2"
    # no --script: the window stays open on the scenario's stream; no exec, so the temporary folder is removed afterwards
    rc=0
    timeout 3600 python3 -I "$PROG" || rc=$?
    exit "$rc"
fi

fail=0
ok() { echo "ok   $1"; }
bad() { echo "FAIL $1"; fail=1; }

# --- the self-test of the model (no GTK)
out=$(timeout 60 python3 -I "$PROG" --selftest 2>&1) && [ "$out" = "selftest ok" ] && ok selftest || { echo "$out"; bad selftest; }
# test mode only: the options of the test hooks are refused without it
rc=0
env -u KESTREL_INSTALL_APPS_TEST KESTREL_APP_CMD=/bin/true timeout 20 python3 -I "$PROG" > "$T/refuse.out" 2>&1 || rc=$?
[ "$rc" = 2 ] && ok refuses-test-command-without-test-mode || bad "refuses-test-command-without-test-mode (status $rc)"
rc=0
env -u KESTREL_INSTALL_APPS_TEST timeout 20 python3 -I "$PROG" --script /dev/null > "$T/refuse.out" 2>&1 || rc=$?
[ "$rc" = 2 ] && ok refuses-script-without-test-mode || bad "refuses-script-without-test-mode (status $rc)"

# --- the scenarios
if ! command -v xvfb-run > /dev/null 2>&1; then
    echo "skip scenarios: xvfb-run is not installed"
    [ "$fail" = 0 ] || exit 1
    exit 77
fi
if ! python3 -I -c 'import gi; gi.require_version("Gtk", "4.0"); from gi.repository import Gtk' > /dev/null 2>&1; then
    echo "skip scenarios: GTK 4 for Python is not installed"
    [ "$fail" = 0 ] || exit 1
    exit 77
fi
if [ $# -gt 0 ]; then names=$*; else names=$(ls "$FIX/scenarios" | sed -n 's/\.txt$//p'); fi
mkdir -p "$SHOTS"
export KESTREL_INSTALL_APPS_SHOTS=$SHOTS
# runs the window with an optional helper beside it, inside one display
cat > "$T/wrap.sh" <<'WRAP'
helper=$1
shift
"$@" &
p=$!
h=
if [ -n "$helper" ]; then sh "$helper" & h=$!; fi
rc=0
wait "$p" || rc=$?
[ -z "$h" ] || kill "$h" 2> /dev/null || true
exit "$rc"
WRAP

# One run of scenario $1 in variant $2 (plain, light or dark: the screenshot scenarios, shot-*, run in both themes).
run_scenario() {
    n=$1
    v=$2
    label=$n
    [ "$v" = plain ] || label="$n ($v)"
    stub_env "$n"
    theme=; suffix=
    case $v in light) theme=Adwaita suffix=-light ;; dark) theme=Adwaita:dark suffix=-dark ;; esac
    # `#env NAME=VALUE` lines of a scenario are environment for the window (test switches such as the size time-out)
    extra=$(sed -n 's/^#env //p' "$FIX/scenarios/$n.txt")
    # `#helper NAME` runs helpers/NAME.sh next to the window in the same display (real pointer and key input: xdotool)
    helper=$(sed -n 's/^#helper //p' "$FIX/scenarios/$n.txt")
    # `#args ARG...` lines are the window's own arguments, before --script
    wargs=$(sed -n 's/^#args //p' "$FIX/scenarios/$n.txt")
    if [ -n "$helper" ] && ! command -v xdotool > /dev/null 2>&1; then
        echo "skip scenario-$label: xdotool is not installed"
        return
    fi
    rm -rf "$T/sync-$n"
    mkdir -p "$T/sync-$n"
    rc=0
    # shellcheck disable=SC2086
    env ${theme:+GTK_THEME=$theme} KESTREL_INSTALL_APPS_SHOT_SUFFIX=$suffix KESTREL_INSTALL_APPS_SYNC=$T/sync-$n $extra \
        GDK_BACKEND=x11 GSK_RENDERER=cairo NO_AT_BRIDGE=1 GTK_A11Y=test \
        timeout "$LIMIT" xvfb-run -a -s "-screen 0 1800x1100x24" sh "$T/wrap.sh" "${helper:+$FIX/helpers/$helper.sh}" \
        python3 -I "$PROG" $wargs --script "$FIX/scenarios/$n.txt" > "$T/run-$n.out" 2>&1 || rc=$?
    if [ "$rc" != 0 ]; then
        echo "--- output of $label (status $rc)"
        grep -v -e 'Gtk-WARNING' -e 'dconf' -e 'Adwaita' "$T/run-$n.out" | head -n 30 || true
        bad "scenario-$label"
        return
    fi
    if [ -f "$FIX/scenarios/$n.watches" ]; then
        got=$(grep -c '^watch$' "$T/log-$n" || true)
        [ "$got" = "$(cat "$FIX/scenarios/$n.watches")" ] || { bad "scenario-$label (watch was started $got times, want $(cat "$FIX/scenarios/$n.watches"))"; return; }
    fi
    if [ -f "$FIX/scenarios/$n.log" ]; then
        grep -v -e '^list --full$' -e '^watch$' "$T/log-$n" > "$T/log-$n.requests" || true
        if cmp -s "$T/log-$n.requests" "$FIX/scenarios/$n.log"; then ok "scenario-$label"; else echo "requests:"; cat "$T/log-$n.requests"; bad "scenario-$label (the stub's request log differs from $n.log)"; fi
    else
        ok "scenario-$label"
    fi
}
for n in $names; do
    [ -f "$FIX/scenarios/$n.txt" ] || { bad "scenario-$n (no such scenario)"; continue; }
    case $n in
        shot-*) run_scenario "$n" light; run_scenario "$n" dark ;;
        *) run_scenario "$n" plain ;;
    esac
done
exit "$fail"
