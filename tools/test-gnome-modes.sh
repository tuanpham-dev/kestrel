#!/bin/sh
# Host test of GNOME Shell 48's rotation (guest/session/bin/kestrel-gnome, kestrel-gnome-modes) with a fake gnome-shell
# and a fake gdbus: run nested, the Shell starts with both orientations as monitor modes and the follower switches the
# monitor when the size file turns; a size that is not a mode changes nothing; the devkit Shell (50 and newer) is untouched.
#   sh tools/test-gnome-modes.sh
set -eu
here=$(cd "$(dirname "$0")/.." && pwd)
D=$(mktemp -d)
pids=
cleanup() { for p in $pids; do kill -- "-$p" 2>/dev/null || true; done; rm -rf "$D"; }
trap cleanup EXIT INT TERM
mkdir -p "$D/bin" "$D/run" "$D/home"
sed "s#/run/kestrel/output#$D/output#g" "$here/guest/session/bin/kestrel-gnome" > "$D/kestrel-gnome"
cp "$here/guest/session/bin/kestrel-gnome-modes" "$D/kestrel-gnome-modes"
chmod +x "$D/kestrel-gnome" "$D/kestrel-gnome-modes"
# the Shell: --help says which kinds it knows; run, it notes the modes it was given and stays until told to stop
cat > "$D/bin/gnome-shell" <<'SH'
#!/bin/sh
if [ "$1" = --help ]; then cat "$FAKE/help"; exit 0; fi
echo "$MUTTER_DEBUG_DUMMY_MODE_SPECS" > "$FAKE/specs"
echo "$*" > "$FAKE/args"
while [ ! -e "$FAKE/stop" ]; do sleep 0.1; done
SH
# Mutter's display configuration: one monitor with the two modes, the current one in $FAKE/current
cat > "$D/bin/gdbus" <<'SH'
#!/bin/sh
case " $* " in
*GetCurrentState*)
    # the Shell is not on the bus yet while $FAKE/busdown exists
    [ -e "$FAKE/busdown" ] && { echo "Error: name not provided" >&2; exit 1; }
    # like Mutter, only the current mode is advertised (the other orientation is under 800x480)
    s=$(cat "$FAKE/current"); w=${s%x*}; h=${s#*x}
    m="('${s}@60.000', $w, $h, 60.0, 1.0, [1.0], {'is-current': <true>, 'is-preferred': <true>})"
    # $FAKE/listed: the other orientation is advertised too (not current), with the scales in $FAKE/scales
    [ -e "$FAKE/listed" ] && m="$m, ('851x393@60.000', 851, 393, 60.0, 1.0, [$(cat "$FAKE/scales")], {})"
    echo "(uint32 7, [(('LVDS1', 'MetaProducts Inc.', 'MetaMonitor', '0xC0FFEE-1'), [$m], {'is-builtin': <true>})], [($(cat "$FAKE/logical" 2>/dev/null || echo "0, 0, 1.0, uint32 0"), true, [('LVDS1', 'MetaProducts Inc.', 'MetaMonitor', '0xC0FFEE-1')], @a{sv} {})], {'layout-mode': <uint32 1>})"
    ;;
*ApplyMonitorsConfig*)
    echo "$*" >> "$FAKE/applied"
    # $FAKE/only1: any scale but 1.0 is refused
    [ -e "$FAKE/only1" ] && ! echo "$*" | grep -q ", 1.0, uint32" && { echo "Error: invalid scale" >&2; exit 1; }
    mode=$(echo "$*" | sed -n "s/.*'LVDS1', '\([0-9]*x[0-9]*\)@.*/\1/p")
    # a mode the monitor was started with is accepted, any other refused
    case ":$(cat "$FAKE/specs"):" in *":$mode:"*) echo "$mode" > "$FAKE/current"; echo "()" ;; *) echo "Error: invalid mode" >&2; exit 1 ;; esac
    ;;
esac
SH
for t in gsettings dbus-update-activation-environment; do printf '#!/bin/sh\nexit 0\n' > "$D/bin/$t"; done
chmod +x "$D/bin/"*
fail=0
ok() { echo "ok   $1"; }
bad() { echo "FAIL $1"; fail=1; }
waitfor() { i=0; while ! eval "$1" 2>/dev/null; do i=$((i + 1)); [ $i -gt 100 ] && return 1; sleep 0.1; done; }
# FAKE_HELP SIZE: starts kestrel-gnome as the desktop does, in a process group of its own
start() {
    rm -rf "$D/f"; mkdir -p "$D/f"; export FAKE="$D/f"
    printf '%s\n' "$1" > "$D/f/help"; printf '%s\n' "$2" > "$D/output"
    set -- "$1" "$2"; echo "$(echo "$2" | tr ' ' x)" > "$D/f/current"
    KESTREL_OUTPUT_FILE="$D/output" HOME="$D/home" XDG_RUNTIME_DIR="$D/run" XDG_DATA_HOME="$D/home/.local/share" PATH="${EXTRA_PATH:+$EXTRA_PATH:}$D/bin:$PATH" \
        setsid sh "$D/kestrel-gnome" >/dev/null 2>&1 &
    pid=$!; pids="$pids $pid"
    waitfor "[ -s $D/f/specs ]"
}
stop() { : > "$D/f/stop"; sleep 0.5; kill -- "-$pid" 2>/dev/null || true; }

# 1: the nested Shell gets both orientations, its own first, and follows a rotation
start "--nested --wayland" "393 851"
[ "$(cat $D/f/specs)" = "393x851:851x393" ] && ok "nested: modes are the window's size and the other orientation" || bad "nested modes: $(cat $D/f/specs)"
sleep 1
[ ! -e "$D/f/applied" ] && ok "nested: no switch while the monitor has the window's size" || bad "switched at start"
printf '851 393\n' > "$D/output"
waitfor "grep -q \"'851x393@60.000'\" $D/f/applied" && ok "rotation to landscape: ApplyMonitorsConfig with the 851x393 mode (temporary method)" || bad "no switch to landscape"
grep -q "ApplyMonitorsConfig 7 1 " "$D/f/applied" && ok "uses the state's serial and the temporary method" || bad "serial/method: $(cat $D/f/applied 2>/dev/null)"
printf '393 851\n' > "$D/output"
waitfor "[ \"\$(cat $D/f/current)\" = 393x851 ]" && ok "rotation back: portrait mode again" || bad "no switch back"
n=$(wc -l < "$D/f/applied")
printf '1000 700\n' > "$D/output"; sleep 4
[ "$(cat $D/f/current)" = 393x851 ] && ok "a size that is not a mode changes nothing" || bad "switched to an unknown size"
m=$(( $(wc -l < "$D/f/applied") - n ))
[ "$m" -ge 1 ] && [ "$m" -le 8 ] && ok "and is tried a few times only ($m)" || bad "tries for an unknown size: $m"
printf '851 393\n' > "$D/output"
waitfor "[ \"\$(cat $D/f/current)\" = 851x393 ]" && ok "the next rotation still switches" || bad "no switch after an unknown size"
stop

# 1b: a rotation while the Shell is not on the bus yet is applied when it appears (nothing is counted before)
start "--nested --wayland" "393 851"
: > "$D/f/busdown"
printf '851 393\n' > "$D/output"
sleep 5
[ ! -e "$D/f/applied" ] && [ "$(cat $D/f/current)" = 393x851 ] && ok "no bus yet: nothing applied" || bad "applied without a bus"
rm -f "$D/f/busdown"
waitfor "[ \"\$(cat $D/f/current)\" = 851x393 ]" && ok "the Shell appears after more than 8 tries' time: the rotation is applied" || bad "rotation during startup lost"
stop

# 1c: the logical monitor's position, scale and transform are kept as the state has them
start "--nested --wayland" "393 851"
printf '5, 7, 2.0, uint32 1' > "$D/f/logical"
printf '851 393\n' > "$D/output"
waitfor "grep -q \"(5, 7, 2.0, uint32 1, true, \[('LVDS1', '851x393@60.000'\" $D/f/applied" && ok "scale and transform come from the state" || bad "config: $(cat $D/f/applied 2>/dev/null)"
stop

# 1d: the target mode lists its scales: the kept scale is replaced by the nearest supported one
start "--nested --wayland" "393 851"
printf '5, 7, 2.0, uint32 1' > "$D/f/logical"; printf '1.0, 1.5' > "$D/f/scales"; : > "$D/f/listed"
printf '851 393\n' > "$D/output"
waitfor "grep -q \"(5, 7, 1.5, uint32 1, true, \[('LVDS1', '851x393@60.000'\" $D/f/applied" && ok "an unsupported kept scale becomes the nearest supported one" || bad "scale: $(cat $D/f/applied 2>/dev/null)"
[ "$(wc -l < "$D/f/applied")" = 1 ] && ok "and is applied once" || bad "applied: $(cat $D/f/applied)"
stop
start "--nested --wayland" "393 851"
printf '0, 0, 1.5, uint32 0' > "$D/f/logical"; printf '1.0, 1.5, 2.0' > "$D/f/scales"; : > "$D/f/listed"
printf '851 393\n' > "$D/output"
waitfor "grep -q \"(0, 0, 1.5, uint32 0, true, \[('LVDS1', '851x393@60.000'\" $D/f/applied" && ok "a supported kept scale stays" || bad "scale kept: $(cat $D/f/applied 2>/dev/null)"
stop

# 1e: a configuration Mutter refuses is tried once more with scale 1.0
start "--nested --wayland" "393 851"
printf '0, 0, 2.0, uint32 0' > "$D/f/logical"; : > "$D/f/only1"
printf '851 393\n' > "$D/output"
waitfor "[ \"\$(cat $D/f/current)\" = 851x393 ]" && ok "refused with the kept scale: the retry with 1.0 succeeds" || bad "no retry: $(cat $D/f/applied 2>/dev/null)"
[ "$(wc -l < "$D/f/applied")" = 2 ] && grep -q ", 2.0, uint32" "$D/f/applied" && tail -1 "$D/f/applied" | grep -q ", 1.0, uint32" && ok "two calls: the kept scale, then 1.0" || bad "calls: $(cat $D/f/applied)"
stop

# 4: GNOME's X authority is looked at every 2 s until it is known, then ever less often (not forever every 2 s), and a
# new one (a restarted X server) is still picked up and looked at closely again. The sleeps are shortened here; their
# arguments (whole seconds) are logged.
X=/tmp/.X11-unix/X9
if [ -e "$X" ]; then echo "SKIP: $X exists on this machine"
else
    mkdir -p "$D/fast" /tmp/.X11-unix 2>/dev/null
    printf '#!/bin/sh\ncase "$1" in *[!0-9]*) ;; *) echo "$1" >> "$FAKE/sleeps" ;; esac\nexec /bin/sleep 0.03\n' > "$D/fast/sleep"
    chmod +x "$D/fast/sleep"
    trap 'rm -f "$X"; cleanup' EXIT
    EXTRA_PATH="$D/fast" start "--nested --wayland" "393 851"
    python3 -I -c 'import socket,sys; s=socket.socket(socket.AF_UNIX); s.bind(sys.argv[1])' "$D/run/gnome-0"
    python3 -I -c 'import socket,sys; s=socket.socket(socket.AF_UNIX); s.bind(sys.argv[1])' "$X"
    : > "$D/run/.mutter-Xwaylandauth.one"
    waitfor "grep -q XAUTHORITY=.*one $D/run/nested-env" && ok "the authority is written once known" || bad "no authority: $(cat $D/run/nested-env 2>/dev/null)"
    waitfor "[ \"\$(sort -n $D/f/sleeps | tail -1)\" -ge 10 ]" && ok "the look slows down once the authority is known (max $(sort -n $D/f/sleeps | tail -1) s)" || bad "still every 2 s: $(tr '\n' ' ' < $D/f/sleeps)"
    [ "$(sort -n $D/f/sleeps | tail -1)" -le 30 ] && ok "and stays under 30 s" || bad "too slow"
    n=$(wc -l < "$D/f/sleeps"); sleep 0.2; : > "$D/run/.mutter-Xwaylandauth.two"
    waitfor "grep -q XAUTHORITY=.*two $D/run/nested-env" && ok "a restarted X server's authority is still picked up" || bad "new authority missed"
    tail -n +$((n + 1)) "$D/f/sleeps" | grep -qx 2 && ok "and the look is close again" || bad "not reset: $(tr '\n' ' ' < $D/f/sleeps)"
    stop
    rm -f "$X"
fi

# 2: a square window has one mode
start "--nested --wayland" "600 600"
[ "$(cat $D/f/specs)" = "600x600" ] && ok "square: one mode" || bad "square: $(cat $D/f/specs)"
stop

# 3: the devkit Shell (50 and newer): one size, no follower
start "--devkit --devkit-args --wayland" "393 851"
[ "$(cat $D/f/specs)" = "393x851" ] && ok "devkit: one mode, as before" || bad "devkit: $(cat $D/f/specs)"
printf '851 393\n' > "$D/output"; sleep 1.5
[ ! -e "$D/f/applied" ] && ok "devkit: no switch" || bad "devkit switched"
stop
[ $fail = 0 ] && echo "all ok" || { echo FAILED; exit 1; }
