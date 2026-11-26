#!/bin/sh
# Real pointer input for the scenario real-input-button (run inside the headless display by tools/test-install-apps-window.sh):
# a press on a row's Install button held longer than the long-press time (1.3 s), as a finger resting on the button does.
S=${KESTREL_INSTALL_APPS_SYNC:?}
wait_for() { # NAME
    i=0
    while [ ! -e "$S/$1" ]; do
        sleep 0.1
        i=$((i + 1))
        [ "$i" -lt 300 ] || { echo "real-input-button: no $1" >&2; exit 1; }
    done
}
i=0
wid=
while [ -z "$wid" ]; do
    wid=$(xdotool search --name '^Install apps$' 2>/dev/null | head -n 1)
    [ -n "$wid" ] && break
    sleep 0.2
    i=$((i + 1))
    [ "$i" -lt 100 ] || { echo "real-input-button: no window" >&2; exit 1; }
done
wait_for point
read -r x y < "$S/point"
xdotool mousemove --window "$wid" "$x" "$y"
sleep 0.3
xdotool mousedown 1
sleep 1.3
xdotool mouseup 1
: > "$S/click-done"
