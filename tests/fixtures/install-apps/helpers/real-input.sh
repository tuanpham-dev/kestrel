#!/bin/sh
# Real pointer and key input for the scenario real-input (run inside the headless display by
# tools/test-install-apps-window.sh, next to the window). The scenario's steps write files into $KESTREL_INSTALL_APPS_SYNC
# (`write-point`, `mark`) and wait for the files this script makes. A long press on a row, then Enter and Escape through the
# toolkit's own key path (the shortcut controllers), as xdotool sends them (XTEST).
S=${KESTREL_INSTALL_APPS_SYNC:?}
wait_for() { # NAME
    i=0
    while [ ! -e "$S/$1" ]; do
        sleep 0.1
        i=$((i + 1))
        [ "$i" -lt 300 ] || { echo "real-input: no $1" >&2; exit 1; }
    done
}
i=0
wid=
while [ -z "$wid" ]; do
    wid=$(xdotool search --name '^Install apps$' 2>/dev/null | head -n 1)
    [ -n "$wid" ] && break
    sleep 0.2
    i=$((i + 1))
    [ "$i" -lt 100 ] || { echo "real-input: no window" >&2; exit 1; }
done
wait_for point
read -r x y < "$S/point"
xdotool mousemove --window "$wid" "$x" "$y"
sleep 0.3
xdotool mousedown 1
sleep 1.3
xdotool mouseup 1
: > "$S/long-done"
wait_for key-enter
xdotool key Return
: > "$S/enter-done"
wait_for key-escape
xdotool key Escape
: > "$S/escape-done"
