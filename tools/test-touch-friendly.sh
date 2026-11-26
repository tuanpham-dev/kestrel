#!/usr/bin/env bash
# The touch-friendly switch changes nothing but its own blocks and
# the two GSettings keys, and takes them all back. Runs in the Kestrel app's running Linux system (debug
# build, tools/guest-run.sh), the way the session's own processes run; the system must be running, with its launch FIFO.
#   tools/test-touch-friendly.sh [SYSTEM]       SYSTEM is the system's directory name, default guest
# Environment: ANDROID_SERIAL (the device, required), KESTREL_TF_USER (the desktop user whose HOME the session uses, default kestrel),
# KESTREL_TF_OUT (directory for the screenshots, default a new directory under /tmp), TF_NO_SHOTS=1 (skip
# Thunar and the screenshots). Prints the screenshot directory. Exit 0 on pass.
#
# Round 1: a scrollbar rule written by hand into ~/.config/gtk-3.0/gtk.css, drag-threshold 8, overlay-scrolling
#   unset. Checksums of ~/.config (not dconf/user), a dump of the desktop's settings (dconf dump, or gsettings for
#   the two schemas; xfconf on XFCE). `!touch on`: only the two gtk.css files differ, by exactly the marked block;
#   the dump differs only in overlay-scrolling=false and drag-threshold=16. A second hand rule, `!touch off`: both
#   rules present, no block, every other checksum and the dump as at the start, overlay-scrolling unset again.
# Round 2: `on`, drag-threshold 12 by hand, `off`: 12 stays, overlay-scrolling unset.
# Round 2 (also): a second `on` while 12 is set by hand leaves 12 and the state file records it as changed.
# Round 3: `on` twice leaves one block per file; `off` restores the same state.
# Round 4: gtk.css fixtures: no trailing newline (same checksum after on, off), a symbolic link (still a link, target
#   edited and restored), a begin line without end and an end before begin (byte for byte unchanged by on and off),
#   an empty gtk.css (not deleted by off).
# Round 5: kestrel-launchd is killed while the switch is on; the init restarts it and the switch is still on
#   (one block per file, both keys, settings.ini keys), then `off` restores everything.
# The originals (the user's own values) are captured after a `!touch off`, so a switch left on does not hide them.
# Thunar (a long directory, so it shows a scrollbar) is started before `on`, with `on`, and after `off`, a
# screenshot each (adb screencap): shots 1 and 3 must match, shot 2 differs by the wider scrollbar.
# Afterwards the user's own gtk-3.0/gtk.css and the two keys are put back, and the switch is left as found.
here=$(cd "$(dirname "$0")" && pwd)
cd "$here/.."
SYS=${1:-guest}
[[ $SYS =~ ^[A-Za-z0-9._-]+$ ]] || { echo "bad system name" >&2; exit 2; }
USR=${KESTREL_TF_USER:-kestrel}
[[ $USR =~ ^[a-z_][a-z0-9_-]*$ ]] || { echo "bad user name" >&2; exit 2; }
export ANDROID_SERIAL=${ANDROID_SERIAL:?set ANDROID_SERIAL to the device (adb devices)}
ADB=${ANDROID_HOME:-$HOME/Android/sdk}/platform-tools/adb
OUT=${KESTREL_TF_OUT:-$(mktemp -d /tmp/kestrel-touch-friendly.XXXXXX)}
mkdir -p "$OUT"
[ "$SYS" = guest ] || export KESTREL_GUEST=$SYS
echo "system: $SYS; screenshots: $OUT"

# remote library, run in the guest as the desktop user
LIB=$(cat <<'EOF'
S1=org.gnome.desktop.interface; N1=overlay-scrolling
S2=org.gnome.desktop.peripherals.mouse; N2=drag-threshold
D=/tmp/tf-test
mkdir -p $D
ok() { echo "ok   $1"; }
bad() { echo "FAIL $1"; }
# unset, or "value TEXT"
ustate() {
    if command -v dconf >/dev/null 2>&1; then
        v=$(dconf read "/$(echo "$1" | tr . /)/$2" </dev/null)
        if [ -z "$v" ]; then echo unset; else echo "value $(gsettings get "$1" "$2" </dev/null)"; fi
    else
        u=$(python3 -c 'import sys
from gi.repository import Gio
print("unset" if Gio.Settings.new(sys.argv[1]).get_user_value(sys.argv[2]) is None else "value")' "$1" "$2" </dev/null)
        if [ "$u" = unset ]; then echo unset; else echo "value $(gsettings get "$1" "$2" </dev/null)"; fi
    fi
}
# "/path/key=value" lines
dump_settings() {
    if command -v dconf >/dev/null 2>&1; then
        dconf dump / </dev/null | awk '/^\[/ { s = substr($0, 2, length($0) - 2); next } /=/ { print "/" s "/" $0 }'
    else
        for s in $S1 $S2; do
            gsettings list-recursively $s </dev/null | while read -r sc k v; do echo "/$(echo "$sc" | tr . /)/$k=$v"; done
        done
    fi | sort
}
dump_xfconf() {
    command -v xfconf-query >/dev/null 2>&1 && [ "$XDG_CURRENT_DESKTOP" = XFCE ] || return 0
    for c in $(xfconf-query -l </dev/null | tail -n +2); do xfconf-query -c "$c" -lv </dev/null | sed "s#^#$c #" | tr -s ' '; done | sort
}
snap() { # NAME
    # the settings databases are compared by their dumps, not their bytes: dconf's file and, on XFCE, xfconf's channel files
    x=; [ -n "$(dump_xfconf | head -1)" ] && x=1
    (cd "$HOME" && find .config -type f ! -path '*/dconf/user' ${x:+! -path '*/xfconf/xfce-perchannel-xml/*'} -exec sha256sum {} + | sort -k2) > $D/$1.sums
    dump_settings > $D/$1.dump
    dump_xfconf > $D/$1.xfconf
    for v in 3 4; do
        if [ -f "$HOME/.config/gtk-$v.0/gtk.css" ]; then cp "$HOME/.config/gtk-$v.0/gtk.css" $D/$1.gtk$v; else rm -f $D/$1.gtk$v; fi
    done
    ustate $S1 $N1 > $D/$1.u1; ustate $S2 $N2 > $D/$1.u2
}
changed_paths() { diff $D/$1.sums $D/$2.sums | sed -n 's/^[<>] [0-9a-f]\{64\}  //p' | sort -u; }
BEGIN='^/\* kestrel touch-friendly: begin\( nl\)\? \*/$'
END='^/\* kestrel touch-friendly: end \*/$'
# NAME_BEFORE NAME_AFTER: the switch went on
check_on() {
    c=$(changed_paths $1 $2)
    [ "$c" = ".config/gtk-3.0/gtk.css
.config/gtk-4.0/gtk.css" ] && ok "on: only the two gtk.css files changed" || { bad "on: changed files: $c"; }
    for v in 3 4; do
        old=$D/$1.gtk$v; new=$D/$2.gtk$v
        [ -f "$old" ] || : > $D/empty$v; [ -f "$old" ] || old=$D/empty$v
        if [ "$(grep -c "$BEGIN" $new)" = 1 ] && [ "$(grep -c "$END" $new)" = 1 ]; then
            sed "\\#$BEGIN#,\\#$END#d" $new > $D/rest$v
            cmp -s $D/rest$v $old && ok "on: gtk-$v.0/gtk.css is the old file plus one marked block" || bad "on: gtk-$v.0/gtk.css differs outside its block"
        else
            bad "on: gtk-$v.0/gtk.css has no single marked block"
        fi
    done
    grep -v -e "^/org/gnome/desktop/interface/overlay-scrolling=" -e "^/org/gnome/desktop/peripherals/mouse/drag-threshold=" $D/$1.dump > $D/exp.dump
    echo '/org/gnome/desktop/interface/overlay-scrolling=false' >> $D/exp.dump
    echo '/org/gnome/desktop/peripherals/mouse/drag-threshold=16' >> $D/exp.dump
    sort $D/exp.dump | cmp -s - $D/$2.dump && ok "on: settings dump differs only in overlay-scrolling=false, drag-threshold=16" || { bad "on: settings dump"; diff $D/$1.dump $D/$2.dump; }
    # XFCE's settings daemon takes both values from the settings.ini into its xsettings channel
    if [ -s $D/$1.xfconf ]; then
        grep -v -e '^xsettings /Gtk/OverlayScrolling ' -e '^xsettings /Net/DndDragThreshold ' $D/$1.xfconf > $D/exp.xfconf
        echo 'xsettings /Gtk/OverlayScrolling false' >> $D/exp.xfconf
        echo 'xsettings /Net/DndDragThreshold 16' >> $D/exp.xfconf
        sort $D/exp.xfconf | cmp -s - $D/$2.xfconf && ok "on: xfconf dump differs only in xsettings OverlayScrolling=false, DndDragThreshold=16" || { bad "on: xfconf dump"; diff $D/$1.xfconf $D/$2.xfconf; }
    fi
}
# NAME_START NAME_AFTER: the switch went off after a second hand rule was appended to gtk-3.0/gtk.css
check_off() {
    c=$(changed_paths $1 $2)
    [ "$c" = ".config/gtk-3.0/gtk.css" ] && ok "off: only gtk-3.0/gtk.css differs from the start (the second rule)" || bad "off: changed files: $c"
    { cat $D/$1.gtk3; echo '/* hand 2 */ scrollbar { min-height: 21px; }'; } | cmp -s - $D/$2.gtk3 && ok "off: gtk-3.0/gtk.css holds both hand rules, nothing else" || bad "off: gtk-3.0/gtk.css content"
    if grep -q 'kestrel touch-friendly' $D/$2.gtk3 2>/dev/null || [ -f $D/$2.gtk4 ]; then bad "off: a marked block or a gtk-4.0/gtk.css is left"; else ok "off: no marked block, no gtk-4.0/gtk.css"; fi
    cmp -s $D/$1.dump $D/$2.dump && ok "off: settings dump identical to the start" || { bad "off: settings dump"; diff $D/$1.dump $D/$2.dump; }
    cmp -s $D/$1.xfconf $D/$2.xfconf && ok "off: xfconf dump identical to the start" || bad "off: xfconf dump"
    cmp -s $D/$1.u1 $D/$2.u1 && ok "off: overlay-scrolling is $(cat $D/$2.u1) as at the start" || bad "off: overlay-scrolling $(cat $D/$1.u1) -> $(cat $D/$2.u1)"
    cmp -s $D/$1.u2 $D/$2.u2 && ok "off: drag-threshold is $(cat $D/$2.u2) as at the start" || bad "off: drag-threshold $(cat $D/$1.u2) -> $(cat $D/$2.u2)"
}
# the launchd's work after a control line: wait until the files settle
settled() { # on|off
    i=0
    while [ $i -lt 40 ]; do
        n=0
        for v in 3 4; do grep -q "$END" "$HOME/.config/gtk-$v.0/gtk.css" 2>/dev/null && n=$((n + 1)); done
        if [ "$1" = on ] && [ $n = 2 ] && [ -f "$HOME/.local/state/kestrel/touch-friendly.prev" ]; then sleep 1; return 0; fi
        if [ "$1" = off ] && [ $n = 0 ] && [ ! -f "$HOME/.local/state/kestrel/touch-friendly.prev" ]; then sleep 1; return 0; fi
        sleep 0.5; i=$((i + 1))
    done
    return 1
}
EOF
)
LIB=${LIB//__USR__/$USR}

# gr: as guest root. gu: the library and the commands run as a session app: the session bus is reachable only
# from the session's own processes, so the script is started through the launch FIFO (a .desktop entry of
# ours, like any app the app launches), with the session's environment; its output comes back through a file.
HOMEDIR=/home/$USR
gr() { tools/guest-run.sh "$1"; }
gu() {
    local b i
    b=$(printf '%s\n%s\n' "$LIB" "$1" | base64 -w0)
    gr "echo $b | base64 -d > /tmp/tf-cmd.sh; rm -f /tmp/tf-out /tmp/tf-done; echo tf-run > /run/kestrel/launch" >/dev/null
    for i in $(seq 1 120); do
        gr 'test -f /tmp/tf-done' 2>/dev/null && break
        sleep 0.5
    done
    gr 'cat /tmp/tf-out'
}
FAILS=0
chk() { # run in the guest, print its lines, count the FAIL ones
    local out n
    out=$(gu "$1")
    printf '%s\n' "$out"
    n=$(printf '%s\n' "$out" | grep -c '^FAIL')
    FAILS=$((FAILS + n))
}
send() { # on|off
    gr "echo '!touch $1' > /run/kestrel/launch"
    gu "settled $1 && echo SETTLED" | grep -q '^SETTLED' || { echo "FAIL !touch $1 did not settle"; FAILS=$((FAILS + 1)); }
}

gr "mkdir -p $HOMEDIR/.local/share/applications
printf '[Desktop Entry]\nType=Application\nName=tf-run\nExec=sh -c \"sh /tmp/tf-cmd.sh > /tmp/tf-out 2>&1 < /dev/null; : > /tmp/tf-done\"\n' > $HOMEDIR/.local/share/applications/tf-run.desktop
printf '[Desktop Entry]\nType=Application\nName=tf-thunar\nExec=thunar /usr/bin\n' > $HOMEDIR/.local/share/applications/tf-thunar.desktop" || exit 1
# where the files of the system stand now: whether the switch was on, then off, then the user's own values
gu '[ -f $HOME/.local/state/kestrel/touch-friendly.prev ] && echo on > $D/orig.sw || echo off > $D/orig.sw' >/dev/null
gr "echo '!touch off' > /run/kestrel/launch"
gu 'settled off && echo SETTLED' | grep -q '^SETTLED' || echo "(switch off did not settle)"
gu 'ustate $S1 $N1 > $D/orig.u1; ustate $S2 $N2 > $D/orig.u2
rm -f $D/orig.gtk3; [ -f $HOME/.config/gtk-3.0/gtk.css ] && cp -p $HOME/.config/gtk-3.0/gtk.css $D/orig.gtk3
echo "found: switch $(cat $D/orig.sw), overlay-scrolling $(cat $D/orig.u1), drag-threshold $(cat $D/orig.u2)"'
gu 'cat $D/orig.sw' | grep -q . || { echo "FAIL cannot run commands in the session"; exit 1; }

restore() { # the user's own state back
    gu 'v=$(cat $D/orig.sw)
for k in "$S1 $N1 u1" "$S2 $N2 u2"; do
    set -- $k
    o=$(cat $D/orig.$3)
    case "$o" in
        unset) gsettings reset $1 $2 </dev/null ;;
        value*) gsettings set $1 $2 "${o#value }" </dev/null ;;
    esac
done
rm -f $HOME/.config/gtk-3.0/gtk.css
[ -f $D/orig.gtk3 ] && cp -p $D/orig.gtk3 $HOME/.config/gtk-3.0/gtk.css
rmdir $HOME/.config/gtk-3.0 2>/dev/null
echo "restored: overlay-scrolling $(ustate $S1 $N1), drag-threshold $(ustate $S2 $N2)"'
    if [ "$(gu 'cat $D/orig.sw' | tail -1)" = on ]; then send on; fi
    gu 'rm -rf $D' >/dev/null
    gr "rm -f $HOMEDIR/.local/share/applications/tf-run.desktop $HOMEDIR/.local/share/applications/tf-thunar.desktop /tmp/tf-cmd.sh /tmp/tf-out /tmp/tf-done"
}

thunar_shot() { # N
    [ -z "${TF_NO_SHOTS:-}" ] || return 0
    gu 'thunar -q; sleep 2' >/dev/null
    gr 'echo tf-thunar > /run/kestrel/launch'; sleep 8
    "$ADB" exec-out screencap -p > "$OUT/thunar-$1.png"
    "$ADB" exec-out screencap > "$OUT/thunar-$1.raw"
    gu 'thunar -q; sleep 1' >/dev/null
}

# ---- start: the switch is off (above), then the fixtures
gu 'mkdir -p $HOME/.config/gtk-3.0
printf "%s\n" "/* hand 1 */ scrollbar slider { min-width: 20px; }" > $HOME/.config/gtk-3.0/gtk.css
gsettings set $S2 $N2 8 </dev/null; gsettings reset $S1 $N1 </dev/null
thunar -q 2>/dev/null; sleep 1'
thunar_shot 1
gu 'snap s0' >/dev/null

echo "== round 1"
send on
chk 'snap s1; check_on s0 s1'
gu 'echo "/* hand 2 */ scrollbar { min-height: 21px; }" >> $HOME/.config/gtk-3.0/gtk.css'
send off
chk 'snap s2; check_off s0 s2'

echo "== round 2: drag-threshold changed by hand while on"
send on
gu 'gsettings set $S2 $N2 12 </dev/null'
# a second on (a session start with the switch already on) leaves the person's 12 and notes it
gr "echo '!touch on' > /run/kestrel/launch"; sleep 3
chk '[ "$(gsettings get $S2 $N2 </dev/null)" = 12 ] && ok "round 2: a second on leaves drag-threshold at 12" || bad "round 2: a second on made drag-threshold $(gsettings get $S2 $N2 </dev/null)"
grep -qx "$S2 $N2 changed" $HOME/.local/state/kestrel/touch-friendly.prev && ok "round 2: the state file notes drag-threshold as changed" || bad "round 2: no changed line"'
send off
chk 'snap s3
[ "$(gsettings get $S2 $N2 </dev/null)" = 12 ] && ok "round 2: drag-threshold stays 12" || bad "round 2: drag-threshold is $(gsettings get $S2 $N2 </dev/null)"
[ "$(cat $D/s3.u1)" = unset ] && ok "round 2: overlay-scrolling is unset" || bad "round 2: overlay-scrolling is $(cat $D/s3.u1)"
cmp -s $D/s2.gtk3 $D/s3.gtk3 && [ ! -f $D/s3.gtk4 ] && ok "round 2: css files as before" || bad "round 2: css files"'

echo "== round 3: on twice, off"
gu 'gsettings set $S2 $N2 8 </dev/null; snap r0'
send on
gr "echo '!touch on' > /run/kestrel/launch"; sleep 3
chk 'snap r1
for v in 3 4; do [ "$(grep -c "$BEGIN" $D/r1.gtk$v)" = 1 ] && ok "round 3: one block in gtk-$v.0/gtk.css after two ons" || bad "round 3: blocks in gtk-$v.0/gtk.css: $(grep -c "$BEGIN" $D/r1.gtk$v)"; done'
send off
chk 'snap r2
for e in sums dump xfconf u1 u2 gtk3; do cmp -s $D/r0.$e $D/r2.$e && ok "round 3: $e as before the first on" || bad "round 3: $e differs"; done
[ ! -f $D/r2.gtk4 ] && ok "round 3: no gtk-4.0/gtk.css" || bad "round 3: gtk-4.0/gtk.css left"'
send on
thunar_shot 2
send off
thunar_shot 3

# the files the switch edits, in states a person's own files may be in
settled_any() { # on|off: the state file appears or goes, then the css work is given time
    gu "i=0; while [ \$i -lt 40 ]; do if [ $1 = on ]; then [ -f \$HOME/.local/state/kestrel/touch-friendly.prev ] && break; else [ -f \$HOME/.local/state/kestrel/touch-friendly.prev ] || break; fi; sleep 0.5; i=\$((i + 1)); done; sleep 2; echo SETTLED" | grep -q '^SETTLED'
}
echo "== round 4: gtk.css fixtures"
gu 'rm -f $HOME/.config/gtk-3.0/gtk.css $HOME/.config/gtk-4.0/gtk.css; mkdir -p $HOME/.config/gtk-3.0
# no trailing newline
printf "%s" "/* hand */ scrollbar { min-height: 9px; }" > $HOME/.config/gtk-3.0/gtk.css; sha256sum < $HOME/.config/gtk-3.0/gtk.css > $D/nonl.sum'
send on
chk 'grep -q "begin nl" $HOME/.config/gtk-3.0/gtk.css && ok "fixture no newline: the block records the newline it added" || bad "fixture no newline: begin line"'
send off
chk '[ "$(sha256sum < $HOME/.config/gtk-3.0/gtk.css)" = "$(cat $D/nonl.sum)" ] && ok "fixture no newline: same checksum after on and off" || bad "fixture no newline: checksum changed"
[ ! -f $HOME/.config/gtk-4.0/gtk.css ] && ok "fixture no newline: no gtk-4.0/gtk.css left" || bad "fixture no newline: gtk-4.0/gtk.css left"'
gu 'rm -f $HOME/.config/gtk-3.0/gtk.css; rm -rf $HOME/.kestrel-tf-dot; mkdir -p $HOME/.kestrel-tf-dot
printf "%s\n" "/* linked */ scrollbar { min-height: 9px; }" > $HOME/.kestrel-tf-dot/g.css
ln -s $HOME/.kestrel-tf-dot/g.css $HOME/.config/gtk-3.0/gtk.css; sha256sum < $HOME/.kestrel-tf-dot/g.css > $D/link.sum'
send on
chk '[ -L $HOME/.config/gtk-3.0/gtk.css ] && grep -q "touch-friendly: begin" $HOME/.kestrel-tf-dot/g.css && ok "fixture symlink: still a link, the target has the block" || bad "fixture symlink: on"'
send off
chk '[ -L $HOME/.config/gtk-3.0/gtk.css ] && [ "$(sha256sum < $HOME/.kestrel-tf-dot/g.css)" = "$(cat $D/link.sum)" ] && ok "fixture symlink: still a link, target as before" || bad "fixture symlink: off"'
for fx in begin-only reversed empty; do
    gu "rm -f \$HOME/.config/gtk-3.0/gtk.css
case $fx in
    begin-only) printf '%s\n' 'x { }' '/* kestrel touch-friendly: begin */' 'y { }' > \$HOME/.config/gtk-3.0/gtk.css ;;
    reversed) printf '%s\n' '/* kestrel touch-friendly: end */' 'x { }' '/* kestrel touch-friendly: begin */' > \$HOME/.config/gtk-3.0/gtk.css ;;
    empty) : > \$HOME/.config/gtk-3.0/gtk.css ;;
esac
sha256sum < \$HOME/.config/gtk-3.0/gtk.css > \$D/fx.sum" >/dev/null
    if [ $fx = empty ]; then
        # off with no block of ours must not delete a file of the person's, empty or not
        gr "echo '!touch off' > /run/kestrel/launch"; sleep 3
        chk '[ -f $HOME/.config/gtk-3.0/gtk.css ] && ! grep -q . $HOME/.config/gtk-3.0/gtk.css && ok "fixture empty: an empty gtk.css is not deleted by off" || bad "fixture empty: gtk.css was deleted or changed by off"'
        continue
    fi
    gr "echo '!touch on' > /run/kestrel/launch"; settled_any on
    chk '[ "$(sha256sum < $HOME/.config/gtk-3.0/gtk.css)" = "$(cat $D/fx.sum)" ] && ok "fixture '$fx': unchanged by on" || bad "fixture '$fx': changed by on"'
    gr "echo '!touch off' > /run/kestrel/launch"; settled_any off
    chk '[ "$(sha256sum < $HOME/.config/gtk-3.0/gtk.css)" = "$(cat $D/fx.sum)" ] && ok "fixture '$fx': unchanged by off" || bad "fixture '$fx': changed by off"'
done
gu 'rm -rf $HOME/.kestrel-tf-dot $HOME/.config/gtk-3.0/gtk.css $HOME/.config/gtk-4.0/gtk.css'

echo "== round 5: kestrel-launchd restarts while the switch is on"
# a restart runs the script's own start-up (the window-mode buttons are set again): one restart with the switch off
# first, so that the state compared against is the one a restart leaves
restart_launchd() {
    local old new i
    old=$(gr "pgrep -f '[k]estrel-launchd' | head -1" | tr -d '\r\n ')
    gr "pkill -TERM -f '[k]estrel-launchd'"
    new=
    for i in $(seq 1 40); do
        new=$(gr "pgrep -f '[k]estrel-launchd' | head -1" | tr -d '\r\n ')
        [ -n "$new" ] && [ "$new" != "$old" ] && break
        new=; sleep 1
    done
    [ -n "$new" ] && echo "ok   launchd restarted ($old -> $new)" || { echo "FAIL launchd did not restart"; FAILS=$((FAILS + 1)); }
    sleep 4
}
restart_launchd
gu 'snap q0'
send on
restart_launchd
chk 'for v in 3 4; do [ "$(grep -c "$BEGIN" $HOME/.config/gtk-$v.0/gtk.css)" = 1 ] && ok "restart: one block in gtk-$v.0/gtk.css" || bad "restart: gtk-$v.0/gtk.css"; done
[ "$(gsettings get $S1 $N1 </dev/null)" = false ] && [ "$(gsettings get $S2 $N2 </dev/null)" = 16 ] && ok "restart: both keys still ours" || bad "restart: keys"
[ "$(grep -c "^# applied" $HOME/.local/state/kestrel/touch-friendly.prev)" = 1 ] && ok "restart: state file kept, one applied line" || bad "restart: state file"
grep -q "gtk-overlay-scrolling=false" /run/kestrel/config/gtk-3.0/settings.ini && grep -q "gtk-dnd-drag-threshold=16" /run/kestrel/config/gtk-4.0/settings.ini && ok "restart: settings.ini keys written again" || bad "restart: settings.ini"
[ "$(cat /run/kestrel/touch)" = 1 ] && ok "restart: the switch was taken back up from /run/kestrel/touch" || bad "restart: /run/kestrel/touch"'
send off
chk 'snap q1
for e in sums dump xfconf u1 u2; do cmp -s $D/q0.$e $D/q1.$e && ok "round 5: $e as before the restart round" || { bad "round 5: $e differs"; diff $D/q0.$e $D/q1.$e | head -8; }; done'

if [ -z "${TF_NO_SHOTS:-}" ]; then
    python3 - "$OUT" <<'PY' || FAILS=$((FAILS + 1))
import sys
d = sys.argv[1]
def load(n):
    b = open(f"{d}/thunar-{n}.raw", "rb").read()
    w, h = int.from_bytes(b[0:4], "little"), int.from_bytes(b[4:8], "little")
    return w, h, b[12:]
def diff(a, b):
    w, h, pa = a; _, _, pb = b
    n = 0
    for y in range(0, h, 2):
        ra, rb = pa[y*w*4:(y+1)*w*4], pb[y*w*4:(y+1)*w*4]
        if ra != rb:
            n += sum(1 for x in range(0, w*4, 4) if ra[x:x+4] != rb[x:x+4])
    return n / (w * (h // 2)) * 100
s = [load(i) for i in (1, 2, 3)]
d13, d12 = diff(s[0], s[2]), diff(s[0], s[1])
print(f"screenshots: shot 1 vs 3 differ in {d13:.3f}% of pixels, shot 1 vs 2 in {d12:.3f}%")
if d12 <= 0:
    print("FAIL the screenshot with the switch on does not differ from the one before (d12 = 0): nothing was measured")
    sys.exit(1)
if d13 > d12 / 3:
    print("FAIL the first and third screenshots (before on, after off) do not match closely")
    sys.exit(1)
print("ok   Thunar before on and after off look the same; with on it differs")
PY
fi

restore | tail -3
echo "screenshots in $OUT"
if [ $FAILS -eq 0 ]; then echo "PASS"; exit 0; fi
echo "$FAILS check(s) failed"
exit 1
