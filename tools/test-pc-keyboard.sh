#!/usr/bin/env bash
# Device helpers for the PC keyboard's checks. Debug build installed; Keyboard
# controlled through the debug broadcast receiver, keys tapped by their rectangles from `state`.
#   tools/test-pc-keyboard.sh SERIAL kind pc|android      the Keyboard setting
#   tools/test-pc-keyboard.sh SERIAL open                 opens the keyboard by hand (focused window)
#   tools/test-pc-keyboard.sh SERIAL hide                 hides it
#   tools/test-pc-keyboard.sh SERIAL state                state lines: policy state, layout, held keys, modifiers, delay, `key CODE X Y W H`
#   tools/test-pc-keyboard.sh SERIAL tap CODE...          taps each key (evdev code; 0 is Fn) in turn
#   tools/test-pc-keyboard.sh SERIAL dtap CODE            double-taps the key (two touches 120 ms apart, for locking a modifier or Fn)
#   tools/test-pc-keyboard.sh SERIAL chord MOD KEY N      holds MOD (a modifier) while KEY is tapped N times (up to 4), e.g. chord 56 15 3 for Alt+Tab three times
#   tools/test-pc-keyboard.sh SERIAL hold CODE... MS      holds all the keys at once (fingers land 60 ms apart, lift in order 150 ms apart)
#   tools/test-pc-keyboard.sh SERIAL hold-drag CODE X1 Y1 X2 Y2 MS
#                                                         holds the key and drags a second finger from X1,Y1 to X2,Y2
#   tools/test-pc-keyboard.sh SERIAL strip NAME           taps a strip button (paste, layout, name, see, edit, add, undo, reset, android, bubble, hide)
#   tools/test-pc-keyboard.sh SERIAL bubble-tap           taps the bubble
#   tools/test-pc-keyboard.sh SERIAL bubble-drag X Y      drags the bubble to X,Y (screen pixels, its centre)
#   tools/test-pc-keyboard.sh SERIAL see on|off           See-through (the setting)
#   tools/test-pc-keyboard.sh SERIAL kbdlayout full|game  the strip's Layout (the setting)
#   tools/test-pc-keyboard.sh SERIAL clip TEXT            puts TEXT on Android's clipboard
#   tools/test-pc-keyboard.sh SERIAL height s|m|l         the keyboard height setting
#   tools/test-pc-keyboard.sh SERIAL split on|off         the split setting
#   tools/test-pc-keyboard.sh SERIAL pad-tap ID           taps a gamepad control (Game layout; ids as in `state`: stick dpad_up a b l1 r2 select start combo look ...)
#   tools/test-pc-keyboard.sh SERIAL pad-hold ID... MS    holds the controls at once for MS ms
#   tools/test-pc-keyboard.sh SERIAL pad-drag ID DX DY MS drags a finger from the control's centre by DX,DY pixels over MS ms (stick, look area)
#   tools/test-pc-keyboard.sh SERIAL pad-path ID DX1 DY1 MS1 [DX2 DY2 MS2 ...]  one finger from the control's centre through the offsets, each reached at its time (needs root: touch-inject `path`)
#   tools/test-pc-keyboard.sh SERIAL pad-move ID DX DY   Edit mode: drags the control by DX,DY pixels (600 ms), as a finger would to move it
#   tools/test-pc-keyboard.sh SERIAL pad-long ID [MS]     presses and holds a control (default 700 ms: Edit mode's long press opens the sheet)
#   tools/test-pc-keyboard.sh SERIAL pad-select ID        Edit mode: taps a control (selects it, or its group)
#   tools/test-pc-keyboard.sh SERIAL pad-resize DX DY     Edit mode: drags the selection's handle by DX,DY pixels (700 ms)
#   tools/test-pc-keyboard.sh SERIAL pad-bar assign|remove  Edit mode: taps a button of the selection's action bar
#   tools/test-pc-keyboard.sh SERIAL card-tap KEY         taps a row or button of the open card (`row KEY ...` in `state`: button stick look dpad diamond row cancel; n2..n6 horizontal vertical back add)
#   tools/test-pc-keyboard.sh SERIAL pad-add KIND [N h|v] Edit mode: Add, then KIND (button stick look dpad diamond row; a row with N keys, horizontal or vertical)
#   tools/test-pc-keyboard.sh SERIAL name-type TEXT       types TEXT (letters, digits, space, hyphen) on the open name card's own keyboard
#   tools/test-pc-keyboard.sh SERIAL layout-new NAME gamepad|controller|copy|blank  the layout list's New layout (opens the list from the name pill if needed)
#   tools/test-pc-keyboard.sh SERIAL layout-use NAME      makes the layout NAME current from the list (opens it from the name pill if needed)
#   tools/test-pc-keyboard.sh SERIAL pad-reset            removes the saved Game layouts (one layout "Gamepad" with the defaults, as a fresh install)
#   tools/test-pc-keyboard.sh SERIAL pad-v1 FILE          FILE's text becomes the old v1 store (pc_kbd_pad) and is migrated as on the upgrade
#   tools/test-pc-keyboard.sh SERIAL pads-raw FILE        FILE's text becomes the saved named layouts (pc_kbd_pads) and is read again
#   tools/test-pc-keyboard.sh SERIAL keylog               starts `wev` in the guest (Wayland) and prints its key lines (Ctrl-C ends); KEYLOG_MATCH=REGEX picks other lines (e.g. 'key:|state:|button:|down:|up:' for pointer and touch). With several systems: ANDROID_SERIAL=SERIAL KESTREL_GUEST=<system dir> KESTREL_USER=<user> first (as tools/guest-run.sh)
# Several fingers go through tools/touch-inject.sh `multi` when the device has root, else through
# tools/inject/Inject.java run with app_process (built and pushed here). All fingers of one
# gesture land in one Android window. Follows the session's touch rules: claim the device first,
# never gradle connected* tasks.
set -euo pipefail
cd "$(dirname "$0")/.."
A=${ANDROID_HOME:-$HOME/Android/sdk}/platform-tools/adb
[ $# -ge 2 ] || { sed -n '2,48p' "$0" >&2; exit 2; }
SERIAL=$1; CMD=$2; shift 2
[[ $SERIAL =~ ^[A-Za-z0-9._:-]+$ ]] || { echo "bad serial: $SERIAL" >&2; exit 2; }
adb() { "$A" -s "$SERIAL" "$@"; }
num() { [[ $1 =~ ^-?[0-9]+$ ]] || { echo "bad number: $1" >&2; exit 2; }; }
BCAST="am broadcast -n app.kestrel.linux/.dev.KeyboardDebugReceiver"

# the keyboard's state: the dump of this request only (its nonce is on every line), the lines after `state[N] `
state() {
  local n="$$$RANDOM$RANDOM" i out since
  # only the log since the request is read (the whole buffer takes seconds over Wi-Fi, longer than the Game strip's fold)
  since=$(adb shell date +%m-%d\\ %H:%M:%S.000 | tr -d '\r')
  adb shell "$BCAST --ez state true --es nonce $n" >/dev/null
  for i in 1 2 3 4 5 6 7 8 9 10; do
    sleep 0.2
    out=$(adb logcat -d -T "$since" -s kestrel-keys:I | tr -d '\r' | sed -n "s/.*kestrel-keys: state\[$n\] //p")
    if printf '%s\n' "$out" | grep -qx end; then printf '%s\n' "$out" | grep -vx -e begin -e end; return 0; fi
  done
  echo "no state dump (is the debug build running and its window focused?)" >&2
  return 1
}

# key centre in screen pixels
centre() {
  state | awk -v c="$1" '$1 == "key" && $2 == c { printf "%d %d\n", $3 + $5 / 2, $4 + $6 / 2; found = 1; exit } END { if (!found) exit 1 }'
}

# a gamepad control's centre in screen pixels, from the `pad <id> x y w h hold on|off shape group <label...>` lines (the label is the rest of the line)
padcentre() {
  state | awk -v c="$1" '$1 == "pad" && $2 == c { printf "%d %d\n", $3 + $5 / 2, $4 + $6 / 2; found = 1; exit } END { if (!found) exit 1 }'
}

# a file's text as one argument for the receiver: line breaks as \n; only the characters the stores use
oneline() {
  [ -f "$1" ] || { echo "no file $1" >&2; exit 2; }
  local t; t=$(awk 'BEGIN { ORS = "\\n" } { print }' "$1")
  t=${t%\\n}
  [[ $t =~ ^[A-Za-z0-9\ ._,|%@\\-]*$ ]] || { echo "unexpected characters in $1" >&2; exit 2; }
  printf '%s' "$t"
}

HAVE_ROOT=
adb shell 'su -c id' 2>/dev/null | grep -q 'uid=0' && HAVE_ROOT=1

# fingers: six numbers each, X Y DOWN UP X2 Y2
multi() {
  if [ -n "$HAVE_ROOT" ]; then tools/touch-inject.sh -s "$SERIAL" multi "$@"; return; fi
  local jar=build/inject.jar
  if [ ! -f "$jar" ] || [ tools/inject/Inject.java -nt "$jar" ]; then
    local sdk=${ANDROID_HOME:-$HOME/Android/sdk}
    local bt; bt=$(ls -d "$sdk"/build-tools/* | sort -V | tail -1)
    local pl; pl=$(ls -d "$sdk"/platforms/android-* | sort -V | head -1)
    mkdir -p build/inject-classes
    local jh=${JAVA_HOME:-$HOME/opt/jdk-21.0.13+9}
    "$jh/bin/javac" --release 8 -cp "$pl/android.jar" -d build/inject-classes tools/inject/Inject.java 2>&1 | grep -v 'warning\|^Note' || true
    rm -rf build/inject-dex; mkdir -p build/inject-dex
    JAVA_HOME=$jh PATH=$jh/bin:$PATH "$bt/d8" --min-api 24 --output build/inject-dex --lib "$pl/android.jar" build/inject-classes/*.class
    rm -f build/inject.jar; (cd build/inject-dex && zip -q ../inject.jar classes.dex)
  fi
  adb push -q "$jar" /data/local/tmp/inject.jar
  adb shell "CLASSPATH=/data/local/tmp/inject.jar app_process /system/bin Inject $*"
}

case $CMD in
  kind) [ $# -eq 1 ] && [[ $1 =~ ^(pc|android)$ ]] || { echo "kind pc|android" >&2; exit 2; }
        adb shell "$BCAST --es kind $1" >/dev/null ;;
  open) adb shell "$BCAST --es open hand" >/dev/null ;;
  hide) adb shell "$BCAST --es open hide" >/dev/null ;;
  state) state ;;
  tap)
    [ $# -ge 1 ] || { echo "tap CODE..." >&2; exit 2; }
    for c in "$@"; do
      num "$c"
      read -r X Y < <(centre "$c") || { echo "no key $c on screen" >&2; exit 1; }
      tools/touch-inject.sh -s "$SERIAL" tap "$X" "$Y" 40
      sleep 0.12
    done ;;
  dtap)
    [ $# -eq 1 ] || { echo "dtap CODE" >&2; exit 2; }
    num "$1"
    read -r X Y < <(centre "$1") || { echo "no key $1 on screen" >&2; exit 1; }
    multi "$X" "$Y" 0 40 -1 -1 "$X" "$Y" 120 160 -1 -1 ;;
  chord)
    [ $# -eq 3 ] || { echo "chord MOD KEY N" >&2; exit 2; }
    for n in "$@"; do num "$n"; done
    [ "$3" -ge 1 ] && [ "$3" -le 4 ] || { echo "N is 1 to 4" >&2; exit 2; }
    ST=$(state) || exit 1
    X=; Y=; KX=; KY=
    read -r X Y < <(printf '%s\n' "$ST" | awk -v c="$1" '$1 == "key" && $2 == c { printf "%d %d\n", $3 + $5 / 2, $4 + $6 / 2; exit }') || true
    read -r KX KY < <(printf '%s\n' "$ST" | awk -v c="$2" '$1 == "key" && $2 == c { printf "%d %d\n", $3 + $5 / 2, $4 + $6 / 2; exit }') || true
    [ -n "$X" ] && [ -n "$KX" ] || { echo "no key $1 or $2 on screen" >&2; exit 1; }
    ARGS=("$X" "$Y" 0 $((300 + $3 * ${CHORD_STEP:-350})) -1 -1)
    for ((i = 0; i < $3; i++)); do ARGS+=("$KX" "$KY" $((200 + i * ${CHORD_STEP:-350})) $((260 + i * ${CHORD_STEP:-350})) -1 -1); done
    multi "${ARGS[@]}" ;;
  hold)
    [ $# -ge 2 ] || { echo "hold CODE... MS" >&2; exit 2; }
    MS=${*: -1}; num "$MS"
    CODES=("${@:1:$#-1}")
    ST=$(state) || exit 1
    ARGS=(); i=0
    for c in "${CODES[@]}"; do
      num "$c"
      X=; Y=
      read -r X Y < <(printf '%s\n' "$ST" | awk -v c="$c" '$1 == "key" && $2 == c { printf "%d %d\n", $3 + $5 / 2, $4 + $6 / 2; exit }') || true
      [ -n "${X:-}" ] || { echo "no key $c on screen" >&2; exit 1; }
      ARGS+=("$X" "$Y" $((i * 60)) $((MS + i * 150)) -1 -1)
      i=$((i + 1))
    done
    multi "${ARGS[@]}" ;;
  hold-drag)
    [ $# -eq 6 ] || { echo "hold-drag CODE X1 Y1 X2 Y2 MS" >&2; exit 2; }
    for n in "$@"; do num "$n"; done
    read -r X Y < <(centre "$1") || { echo "no key $1 on screen" >&2; exit 1; }
    multi "$X" "$Y" 0 "$(($6 + 100))" -1 -1 "$2" "$3" 100 "$6" "$4" "$5" ;;
  strip)
    [ $# -eq 1 ] && [[ $1 =~ ^(paste|layout|name|see|edit|add|undo|reset|android|bubble|hide)$ ]] || { echo "strip paste|layout|name|see|edit|add|undo|reset|android|bubble|hide" >&2; exit 2; }
    read -r X Y < <(state | awk -v n="$1" '$1 == "strip" && $2 == n { printf "%d %d\n", $3 + $5 / 2, $4 + $6 / 2; found = 1; exit } END { if (!found) exit 1 }') || { echo "no strip button $1 on screen" >&2; exit 1; }
    tools/touch-inject.sh -s "$SERIAL" tap "$X" "$Y" 40 ;;
  bubble-tap)
    read -r X Y < <(state | awk '$1 == "bubble" { printf "%d %d\n", $2 + $4 / 2, $3 + $5 / 2; found = 1; exit } END { if (!found) exit 1 }') || { echo "no bubble on screen" >&2; exit 1; }
    tools/touch-inject.sh -s "$SERIAL" tap "$X" "$Y" 40 ;;
  bubble-drag)
    [ $# -eq 2 ] || { echo "bubble-drag X Y" >&2; exit 2; }
    num "$1"; num "$2"
    read -r X Y < <(state | awk '$1 == "bubble" { printf "%d %d\n", $2 + $4 / 2, $3 + $5 / 2; found = 1; exit } END { if (!found) exit 1 }') || { echo "no bubble on screen" >&2; exit 1; }
    tools/touch-inject.sh -s "$SERIAL" swipe "$X" "$Y" "$1" "$2" 500 ;;
  see) [ $# -eq 1 ] && [[ $1 =~ ^(on|off)$ ]] || { echo "see on|off" >&2; exit 2; }
       adb shell "$BCAST --ez see $([ "$1" = on ] && echo true || echo false)" >/dev/null ;;
  kbdlayout) [ $# -eq 1 ] && [[ $1 =~ ^(full|game)$ ]] || { echo "kbdlayout full|game" >&2; exit 2; }
       adb shell "$BCAST --es kbdlayout $1" >/dev/null ;;
  height) [ $# -eq 1 ] && [[ $1 =~ ^[sml]$ ]] || { echo "height s|m|l" >&2; exit 2; }
       adb shell "$BCAST --es height $1" >/dev/null ;;
  split) [ $# -eq 1 ] && [[ $1 =~ ^(on|off)$ ]] || { echo "split on|off" >&2; exit 2; }
       adb shell "$BCAST --ez split $([ "$1" = on ] && echo true || echo false)" >/dev/null ;;
  clip) [ $# -eq 1 ] && [[ $1 =~ ^[A-Za-z0-9\ ._-]+$ ]] || { echo "clip TEXT (letters, digits, space . _ -)" >&2; exit 2; }
       adb shell "$BCAST --es clip '$1'" >/dev/null ;;
  pad-tap|pad-long)
    [ $# -ge 1 ] && [[ $1 =~ ^[a-z0-9_]+$ ]] || { echo "$CMD ID" >&2; exit 2; }
    read -r X Y < <(padcentre "$1") || { echo "no control $1 on screen" >&2; exit 1; }
    MS=40; [ "$CMD" = pad-long ] && MS=${2:-700}; num "$MS"
    tools/touch-inject.sh -s "$SERIAL" tap "$X" "$Y" "$MS" ;;
  pad-hold)
    [ $# -ge 2 ] || { echo "pad-hold ID... MS" >&2; exit 2; }
    MS=${*: -1}; num "$MS"
    ST=$(state) || exit 1
    ARGS=(); i=0
    for c in "${@:1:$#-1}"; do
      [[ $c =~ ^[a-z0-9_]+$ ]] || { echo "bad id: $c" >&2; exit 2; }
      X=; Y=
      read -r X Y < <(printf '%s\n' "$ST" | awk -v c="$c" '$1 == "pad" && $2 == c { printf "%d %d\n", $3 + $5 / 2, $4 + $6 / 2; exit }') || true
      [ -n "${X:-}" ] || { echo "no control $c on screen" >&2; exit 1; }
      ARGS+=("$X" "$Y" $((i * 60)) $((MS + i * 150)) -1 -1)
      i=$((i + 1))
    done
    multi "${ARGS[@]}" ;;
  pad-drag)
    [ $# -eq 4 ] && [[ $1 =~ ^[a-z0-9_]+$ ]] || { echo "pad-drag ID DX DY MS" >&2; exit 2; }
    num "$2"; num "$3"; num "$4"
    read -r X Y < <(padcentre "$1") || { echo "no control $1 on screen" >&2; exit 1; }
    multi "$X" "$Y" 0 "$4" "$((X + $2))" "$((Y + $3))" ;;
  pad-path)
    [ $# -ge 4 ] && [ $(( ($# - 1) % 3 )) -eq 0 ] && [[ $1 =~ ^[a-z0-9_]+$ ]] || { echo "pad-path ID DX1 DY1 MS1 [DX2 DY2 MS2 ...]" >&2; exit 2; }
    read -r X Y < <(padcentre "$1") || { echo "no control $1 on screen" >&2; exit 1; }
    shift
    ARGS=("$X" "$Y")
    while [ $# -ge 3 ]; do num "$1"; num "$2"; num "$3"; ARGS+=("$((X + $1))" "$((Y + $2))" "$3"); shift 3; done
    tools/touch-inject.sh -s "$SERIAL" path "${ARGS[@]}" ;;
  pad-move)
    [ $# -eq 3 ] && [[ $1 =~ ^[a-z0-9_]+$ ]] || { echo "pad-move ID DX DY" >&2; exit 2; }
    num "$2"; num "$3"
    state | grep -q '^edit on' || { echo "not in Edit mode (strip edit first)" >&2; exit 1; }
    read -r X Y < <(padcentre "$1") || { echo "no control $1 on screen" >&2; exit 1; }
    multi "$X" "$Y" 0 600 "$((X + $2))" "$((Y + $3))" ;;
  pad-select)
    [ $# -eq 1 ] && [[ $1 =~ ^[a-z0-9_]+$ ]] || { echo "pad-select ID" >&2; exit 2; }
    ST=$(state) || exit 1
    printf '%s\n' "$ST" | grep -q '^edit on' || { echo "not in Edit mode (strip edit first)" >&2; exit 1; }
    read -r X Y < <(printf '%s\n' "$ST" | awk -v c="$1" '$1 == "pad" && $2 == c { printf "%d %d\n", $3 + $5 / 2, $4 + $6 / 2; found = 1; exit } END { if (!found) exit 1 }') || { echo "no control $1 on screen" >&2; exit 1; }
    tools/touch-inject.sh -s "$SERIAL" tap "$X" "$Y" 40 ;;
  pad-resize)
    [ $# -eq 2 ] || { echo "pad-resize DX DY" >&2; exit 2; }
    num "$1"; num "$2"
    read -r X Y < <(state | awk '$1 == "handle" { printf "%d %d\n", $2 + $4 / 2, $3 + $5 / 2; found = 1; exit } END { if (!found) exit 1 }') || { echo "no selection handle on screen (pad-select first)" >&2; exit 1; }
    multi "$X" "$Y" 0 700 "$((X + $1))" "$((Y + $2))" ;;
  pad-bar)
    [ $# -eq 1 ] && [[ $1 =~ ^(assign|remove)$ ]] || { echo "pad-bar assign|remove" >&2; exit 2; }
    read -r X Y < <(state | awk -v n="$1" '$1 == "bar" && $2 == n { printf "%d %d\n", $3 + $5 / 2, $4 + $6 / 2; found = 1; exit } END { if (!found) exit 1 }') || { echo "no bar button $1 on screen" >&2; exit 1; }
    tools/touch-inject.sh -s "$SERIAL" tap "$X" "$Y" 40 ;;
  card-tap)
    [ $# -eq 1 ] && [[ $1 =~ ^[a-z0-9_]+$ ]] || { echo "card-tap KEY" >&2; exit 2; }
    read -r X Y < <(state | awk -v n="$1" '$1 == "row" && $2 == n { printf "%d %d\n", $3 + $5 / 2, $4 + $6 / 2; found = 1; exit } END { if (!found) exit 1 }') || { echo "no card row $1 on screen" >&2; exit 1; }
    tools/touch-inject.sh -s "$SERIAL" tap "$X" "$Y" 40 ;;
  pad-add)
    [ $# -ge 1 ] && [[ $1 =~ ^(button|stick|look|dpad|diamond|row)$ ]] || { echo "pad-add button|stick|look|dpad|diamond|row [N h|v]" >&2; exit 2; }
    KIND=$1; N=${2:-4}; DIR=${3:-h}
    num "$N"; [[ $DIR =~ ^[hv]$ ]] || { echo "direction h or v" >&2; exit 2; }
    "$0" "$SERIAL" strip add
    sleep 0.4
    "$0" "$SERIAL" card-tap "$KIND"
    if [ "$KIND" = row ]; then
      sleep 0.4; "$0" "$SERIAL" card-tap "n$N"
      sleep 0.4; "$0" "$SERIAL" card-tap "$([ "$DIR" = v ] && echo vertical || echo horizontal)"
      sleep 0.4; "$0" "$SERIAL" card-tap add
    fi ;;
  name-type)
    [ $# -eq 1 ] && [[ $1 =~ ^[A-Za-z0-9\ -]+$ ]] || { echo "name-type TEXT (letters, digits, space, hyphen)" >&2; exit 2; }
    ST=$(state) || exit 1
    printf '%s\n' "$ST" | grep -q '^card name' || { echo "no name card open" >&2; exit 1; }
    # the card's keys do not move while typing: their places are read once
    pickxy() { printf '%s\n' "$ST" | awk -v c="$1" '$1 == "pick" && $2 == c { printf "%d %d\n", $3 + $5 / 2, $4 + $6 / 2; found = 1; exit } END { if (!found) exit 1 }'; }
    ROWS=(qwertyuiop asdfghjkl zxcvbnm); BASES=(16 30 44)
    T=$1
    for ((i = 0; i < ${#T}; i++)); do
      ch=${T:i:1}; lc=${ch,,}; code=; up=
      [[ $ch =~ [A-Z] ]] && up=1
      case $ch in
        ' ') code=57 ;;
        -) code=12 ;;
        0) code=11 ;;
        [1-9]) code=$((ch + 1)) ;;
        *) for r in 0 1 2; do p=${ROWS[r]%%"$lc"*}; [ "$p" != "${ROWS[r]}" ] && { code=$((BASES[r] + ${#p})); break; }; done ;;
      esac
      [ -n "$code" ] || { echo "cannot type $ch" >&2; exit 1; }
      if [ -n "$up" ]; then read -r X Y < <(pickxy 42) || { echo "no Shift key" >&2; exit 1; }; tools/touch-inject.sh -s "$SERIAL" tap "$X" "$Y" 40; sleep 0.15; fi
      read -r X Y < <(pickxy "$code") || { echo "no key $code on the card" >&2; exit 1; }
      tools/touch-inject.sh -s "$SERIAL" tap "$X" "$Y" 40
      sleep 0.15
    done ;;
  layout-new|layout-use)
    if [ "$CMD" = layout-new ]; then
      [ $# -eq 2 ] && [[ $2 =~ ^(gamepad|controller|copy|blank)$ ]] || { echo "layout-new NAME gamepad|controller|copy|blank" >&2; exit 2; }
    else [ $# -eq 1 ] || { echo "layout-use NAME" >&2; exit 2; }; fi
    [[ $1 =~ ^[A-Za-z0-9\ -]+$ ]] || { echo "NAME: letters, digits, space, hyphen" >&2; exit 2; }
    state | grep -q '^card list' || { "$0" "$SERIAL" strip name; sleep 0.6; }
    state | grep -q '^card list' || { echo "the layout list did not open (is the strip down?)" >&2; exit 1; }
    if [ "$CMD" = layout-new ]; then
      "$0" "$SERIAL" card-tap new; sleep 0.6
      "$0" "$SERIAL" name-type "$1"
      # Keys and mouse is chosen already, so only a choice that is not can fail the command
      if ! "$0" "$SERIAL" card-tap "start_$2" 2>/dev/null; then
        [ "$2" = gamepad ] || { echo "layout-new: the start choice start_$2 cannot be tapped" >&2; exit 1; }
      fi
      sleep 0.4
      "$0" "$SERIAL" card-tap save
    else
      I=$(state | awk -v n="$1" '$1 == "layoutrow" { name = $5; for (k = 6; k <= NF; k++) name = name " " $k; if (name == n) { print $2; exit } }')
      [ -n "$I" ] || { echo "no layout $1 in the list" >&2; exit 1; }
      "$0" "$SERIAL" card-tap "use$I"
    fi ;;
  pad-reset)
    adb shell "$BCAST --ez padreset true" >/dev/null ;;
  pad-v1|pads-raw)
    [ $# -eq 1 ] || { echo "$CMD FILE" >&2; exit 2; }
    T=$(oneline "$1")
    EXTRA=padv1; [ "$CMD" = pads-raw ] && EXTRA=padsraw
    adb shell "$BCAST --es $EXTRA '$T'" >/dev/null ;;
  keylog)
    # on a device with several systems name the guest: KESTREL_GUEST=<guest id> KESTREL_USER=<user> (see tools/guest-run.sh)
    tools/guest-run.sh 'command -v wev >/dev/null || { echo "install wev in the guest first: apt-get install -y wev" >&2; exit 1; }; exec stdbuf -oL wev' | grep --line-buffered -E "${KEYLOG_MATCH:-key:|state:|sym:}" ;;
  *) echo "unknown command: $CMD" >&2; exit 2 ;;
esac
