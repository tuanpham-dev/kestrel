#!/usr/bin/env bash
# Injects touch gestures into a device for checkpoints. Coordinates are screen pixels.
#   tools/touch-inject.sh [-s SERIAL] [-d] GESTURE ARGS...
#     -d  inject into the hardware touchpad (Book Cover) instead of the touchscreen; coordinates are raw pad
#         units (X 0..15999, Y 0..25599 on the Book Cover), fingers 2500 units apart; gestures: tap, hold,
#         swipe, two-tap X Y MS, two-swipe, three-tap, three-swipe. Needs root.
#     tap X Y [MS]                      (default 50)
#     two-tap X Y MS                    two fingers, still, meant for short MS
#     thumb-tap X Y [AT_MS]             a thumb rests 1500 ms, another finger taps 60 ms at AT_MS (default 600)
#     tap-drag X Y DX DY [MS]           a 50 ms tap, then 100 ms later a touch that moves by DX,DY over MS (default 500)
#     hold X Y MS
#     swipe X1 Y1 X2 Y2 MS
#     hold-drag X Y HOLD_MS X2 Y2 MS
#     two-swipe X Y DX DY MS            two fingers 120 px apart, centred on X,Y
#     pinch X Y D1 D2 MS                two fingers, distance D1 to D2
#     three-swipe X Y DY MS [STAGGER_MS]  first two fingers land together, the third STAGGER_MS later
#     multi X Y DOWN UP X2 Y2 [...]    independent fingers (up to six, six numbers each): a finger lands at X,Y DOWN ms after the
#                                       start, lifts at UP ms, and moves to X2,Y2 meanwhile (X2 or Y2 = -1: stays); needs root
#     path X Y X1 Y1 T1 [X2 Y2 T2 ...]  one finger: lands at X,Y, passes each waypoint at T ms from the start (up to 12), lifts at the last; needs root
#     three-hold X Y MS
#     three-tap X Y MS
#     lone-three X Y LONE_MS MS [JITTER]  first finger (X-120, Y) lands alone, moves JITTER px; two more land LONE_MS later
#     double-tap X Y [GAP_MS]           (and triple-tap) taps 50 ms long, GAP_MS apart (default 80)
# One finger goes through the same root path when root is present (kernel events with real
# timing); without root it goes through `input` (one JVM start per call). Several fingers need
# root: tools/touch-inject.c, built with the NDK and run as root on the touchscreen's event node,
# one write() per 8 ms protocol B frame; without root they print `unsupported without root` and
# exit 3. INPUT=1 forces `input` for one finger. The device is required: -s or
# ANDROID_SERIAL. The gesture name and every argument are checked here before anything reaches a
# shell on the device: arguments must be whole integers.
set -euo pipefail
cd "$(dirname "$0")/.."
A=${ANDROID_HOME:-$HOME/Android/sdk}/platform-tools/adb
SERIAL=${ANDROID_SERIAL:-}
PAD=
while getopts s:d o; do case $o in s) SERIAL=$OPTARG ;; d) PAD=1 ;; *) exit 2 ;; esac; done
: "${SERIAL:?set ANDROID_SERIAL to the device (adb devices)}"
shift $((OPTIND - 1))
[ $# -ge 1 ] || { sed -n '2,22p' "$0" >&2; exit 2; }
G=$1; shift
adb() { "$A" -s "$SERIAL" "$@"; }

# gesture -> minimum and maximum number of arguments
case $G in
  tap)          MIN=2 MAX=3 ;;
  hold)         MIN=3 MAX=3 ;;
  swipe)        MIN=5 MAX=5 ;;
  hold-drag)    MIN=6 MAX=6 ;;
  two-swipe)    MIN=5 MAX=5 ;;
  pinch)        MIN=5 MAX=5 ;;
  multi)        MIN=6 MAX=36 ;;
  path)         MIN=5 MAX=38 ;;
  three-swipe)  MIN=4 MAX=5 ;;
  three-hold)   MIN=3 MAX=3 ;;
  three-tap)    MIN=3 MAX=3 ;;
  lone-three)   MIN=4 MAX=5 ;;
  two-tap)      MIN=3 MAX=3 ;;
  thumb-tap)    MIN=2 MAX=3 ;;
  tap-drag)     MIN=4 MAX=5 ;;
  double-tap|triple-tap) MIN=2 MAX=3 ;;
  *) echo "unknown gesture: $G" >&2; exit 2 ;;
esac
[ $# -ge "$MIN" ] && [ $# -le "$MAX" ] || { echo "$G takes $MIN to $MAX arguments" >&2; exit 2; }
for x in "$@"; do
  [[ $x =~ ^-?[0-9]+$ ]] || { echo "bad argument (whole numbers only): $x" >&2; exit 2; }
done
[[ $SERIAL =~ ^[A-Za-z0-9._:-]+$ ]] || { echo "bad serial: $SERIAL" >&2; exit 2; }

HAVE_ROOT=
adb shell 'su -c id' 2>/dev/null | grep -q 'uid=0' && HAVE_ROOT=1

# one finger without root (or INPUT=1): `input`, one JVM start per call
if [ -z "$PAD" ] && { [ -z "$HAVE_ROOT" ] || [ -n "${INPUT:-}" ]; }; then
  case $G in
    tap)   adb shell input swipe "$1" "$2" "$1" "$2" "${3:-50}"; exit 0 ;;
    hold)  adb shell input swipe "$1" "$2" "$1" "$2" "$3"; exit 0 ;;
    swipe) adb shell input swipe "$1" "$2" "$3" "$4" "$5"; exit 0 ;;
  esac
fi

# the rest needs root
if [ -z "$HAVE_ROOT" ]; then
  echo "unsupported without root" >&2; exit 3
fi

NDK=${ANDROID_NDK_HOME:-$HOME/Android/sdk/ndk/30.0.16248370}
CC=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android29-clang
BIN=build/touch-inject
if [ ! -x "$BIN" ] || [ tools/touch-inject.c -nt "$BIN" ]; then
  mkdir -p build
  "$CC" -static -O2 -Wall -o "$BIN" tools/touch-inject.c -lm
fi
# push when the device's copy differs
SUM=$(sha256sum "$BIN" | cut -c1-16)
if [ "$(adb shell 'cat /data/local/tmp/touch-inject.sum 2>/dev/null' | tr -d '\r')" != "$SUM" ]; then
  adb push -q "$BIN" /data/local/tmp/touch-inject
  adb shell "chmod 755 /data/local/tmp/touch-inject; echo $SUM > /data/local/tmp/touch-inject.sum"
fi

# with -d the touchpad: the node named like *touchpad* with INPUT_PROP_POINTER; its axis maxima
if [ -n "$PAD" ]; then
  INFO=$(adb shell 'su -c "getevent -lp"' | tr -d '\r' | awk '
    /^add device/ { if (node != "" && mt && pad) { print node, xmax, ymax; done=1; exit } node=$4; mt=0; pad=0 }
    /name:.*touchpad/ { pad=1 }
    /ABS_MT_POSITION_X/ { mt=1; for (i=1;i<=NF;i++) if ($i=="max") { xmax=$(i+1); sub(/,/,"",xmax) } }
    /ABS_MT_POSITION_Y/ { for (i=1;i<=NF;i++) if ($i=="max") { ymax=$(i+1); sub(/,/,"",ymax) } }
    END { if (!done && node != "" && mt && pad) print node, xmax, ymax }' | head -1)
  [ -n "$INFO" ] || { echo "no touchpad found (is the Book Cover attached?)" >&2; exit 1; }
  read -r NODE XMAX YMAX <<<"$INFO"
  adb shell "su -c 'TOUCH_INJECT_PAD=1 /data/local/tmp/touch-inject $NODE $XMAX $YMAX $((XMAX + 1)) $((YMAX + 1)) 0 $G $*'"
  exit
fi

# the touchscreen: the direct-input device with multi-touch axes; its axis maxima
INFO=$(adb shell 'su -c "getevent -lp"' | tr -d '\r' | awk '
  /^add device/ { if (node != "" && mt && direct) { print node, xmax, ymax; exit } node=$4; mt=0; direct=0 }
  /ABS_MT_POSITION_X/ { mt=1; for (i=1;i<=NF;i++) if ($i=="max") { xmax=$(i+1); sub(/,/,"",xmax) } }
  /ABS_MT_POSITION_Y/ { for (i=1;i<=NF;i++) if ($i=="max") { ymax=$(i+1); sub(/,/,"",ymax) } }
  /INPUT_PROP_DIRECT/ { direct=1 }
  END { if (node != "" && mt && direct) print node, xmax, ymax }' | head -1)
[ -n "$INFO" ] || { echo "no touchscreen found" >&2; exit 1; }
read -r NODE XMAX YMAX <<<"$INFO"

# screen size in the current rotation, and the rotation
SZ=$(adb shell wm size | tr -d '\r' | awk '/Override/ {s=$3} /Physical/ && !s {s=$3} END {print s}')
W=${SZ%x*}; H=${SZ#*x}
ROT=$(adb shell dumpsys display | tr -d '\r' | sed -n 's/.*mCurrentOrientation=\([0-9]\).*/\1/p' | head -1)
ROT=${ROT:-0}
if [ $((ROT % 2)) -eq 1 ]; then T=$W; W=$H; H=$T; fi

adb shell "su -c '/data/local/tmp/touch-inject $NODE $XMAX $YMAX $W $H $ROT $G $*'"
