#!/bin/sh
# Makes the ready Windows folder the bundle ships as template/, with the Wine that is being packed:
#   windows/template.sh WINE_DIR OUT
# WINE_DIR is Wine's install tree (bin, lib, share); OUT must not exist. Called by windows/build.sh. Runs
# anywhere that Wine runs, without a display (inside the arm64 builder root that is under qemu-user).
#
# The folder is made as a user named "user" with HOME=/home/user and the computer name KESTREL, with Mono and
# Gecko off: wineboot, then the values that point Wine at the bundle's emulator modules (libarm64ecfex.dll for
# x64 programs, wowbox64.dll for x86 programs; wine.inf names xtajit64.dll and xtajit.dll, which the bundle does
# not have), a second wineboot in Wine's bootstrap mode that sets up the x86 half with them (outside that mode
# an x86 program cannot start before syswow64 holds its files), and Kestrel's registry settings
# (guest/windows/kestrel-settings.reg; its revision is kept in .kestrel-settings-rev, as the launcher does).
# Then it is normalised so that two runs give the same files: no dosdevices links (the launcher makes them per
# user, as it renames the user folder), no time stamps in the registry files, every mtime 0, and
# .update-timestamp holding 0 (wine.inf's mtime in the bundle, so Wine does not update the folder by itself at
# its first start). It fails if a file of the result names this machine's host name, user name or home folder.
set -eu

[ $# = 2 ] || { echo "usage: $0 WINE_DIR OUT" >&2; exit 2; }
WINE_DIR=$(cd "$1" && pwd)
OUT=$2
[ -e "$OUT" ] && { echo "$OUT exists" >&2; exit 1; }
HOST_NAME=KESTREL
SETTINGS=$(cd "$(dirname "$0")/.." && pwd)/guest/windows/kestrel-settings.reg
SETTINGS_REV=$(sed -n '2s/^; kestrel-settings \([0-9][0-9]*\)$/\1/p' "$SETTINGS")
[ -n "$SETTINGS_REV" ] || { echo "$SETTINGS: no revision line" >&2; exit 1; }

# A fixed host name needs a UTS namespace of its own; where one cannot be made the host's name is replaced in
# the registry files afterwards.
if [ -z "${KESTREL_TEMPLATE_UTS:-}" ] && [ "$(hostname)" != "$HOST_NAME" ] &&
        unshare --uts true 2>/dev/null; then
    KESTREL_TEMPLATE_UTS=$(hostname) exec unshare --uts sh -c \
        'hostname "$1" && shift && exec sh "$@"' sh "$HOST_NAME" "$0" "$@"
fi
BUILD_HOST=${KESTREL_TEMPLATE_UTS:-$(hostname)}
BUILD_USER=$(id -un 2>/dev/null || true)
BUILD_HOME=${HOME:-}

TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
PFX=$TMP/prefix
mkdir -p "$TMP/xdg"

wine_env() {
    env -i PATH="$WINE_DIR/bin:/usr/bin:/bin" LANG=C.UTF-8 TZ=UTC \
        HOME=/home/user USER=user LOGNAME=user WINEPREFIX="$PFX" WINEDEBUG=-all \
        XDG_CONFIG_HOME="$TMP/xdg/config" XDG_DATA_HOME="$TMP/xdg/data" XDG_CACHE_HOME="$TMP/xdg/cache" \
        WINEDLLOVERRIDES='mscoree,mshtml=;winemenubuilder.exe=d' "$@"
}

echo "template: wineboot"
wine_env "$WINE_DIR/bin/wine" wineboot -u > "$TMP/log" 2>&1 || { cat "$TMP/log" >&2; exit 1; }
wine_env "$WINE_DIR/bin/wineserver" -w
for v in 'amd64 libarm64ecfex.dll' 'x86 wowbox64.dll'; do
    wine_env "$WINE_DIR/bin/wine" reg add "HKLM\\Software\\Microsoft\\Wow64\\${v% *}" /ve /d "${v#* }" /f > "$TMP/log" 2>&1 ||
        { cat "$TMP/log" >&2; exit 1; }
done
wine_env "$WINE_DIR/bin/wineserver" -w
echo "template: wineboot with the emulator modules"
# In bootstrap mode, as during the first wineboot: only then may the x86 half start before its files exist.
wine_env WINEBOOTSTRAPMODE=1 "$WINE_DIR/bin/wine" wineboot -u > "$TMP/log" 2>&1 || { cat "$TMP/log" >&2; exit 1; }
wine_env "$WINE_DIR/bin/wineserver" -w
echo "template: Kestrel's settings, revision $SETTINGS_REV"
cp "$SETTINGS" "$TMP/settings.reg"
wine_env "$WINE_DIR/bin/wine" regedit /S "Z:$(printf '%s' "$TMP/settings.reg" | tr / '\\')" > "$TMP/log" 2>&1 ||
    { cat "$TMP/log" >&2; exit 1; }
wine_env "$WINE_DIR/bin/wineserver" -w
grep -q '^"EmulateModeset"="Y"' "$PFX/user.reg" || { echo "template: the settings were not imported" >&2; exit 1; }
echo "$SETTINGS_REV" > "$PFX/.kestrel-settings-rev"

[ -f "$PFX/system.reg" ] && [ -d "$PFX/drive_c/users/user" ] || { echo "template: no Windows folder" >&2; exit 1; }
n=$(find "$PFX/drive_c/windows/syswow64" -type f | wc -l)
[ "$n" -gt 0 ] || { echo "template: the x86 half was not set up (syswow64 is empty)" >&2; exit 1; }

echo "template: normalising"
rm -rf "$PFX/dosdevices"
echo 0 > "$PFX/.update-timestamp"
# Key lines carry their last write time ("[key] 1764460800"), the files a "#time=" line per key. Four values
# are random per run and Wine makes them again where they are missing, so every user gets their own: the
# machine's two ids (MachineGuid, MachineId) and the ids of the display adapter and devices (VideoID, written
# when a display driver starts; ContainerId, written each time a device starts).
for f in "$PFX"/*.reg; do
    sed -e '/^#time=/d' -e 's/^\(\[.*\]\) [0-9][0-9]*$/\1 0/' \
        -e '/^"MachineGuid"=/d' -e '/^"MachineId"=/d' -e '/^"VideoID"=/d' -e '/^"ContainerId"=/d' "$f" > "$f.new"
    if [ -z "${KESTREL_TEMPLATE_UTS:-}" ] && [ "$BUILD_HOST" != "$HOST_NAME" ]; then
        upper=$(printf '%s' "$BUILD_HOST" | tr '[:lower:]' '[:upper:]')
        sed -i -e "s/\"$upper\"/\"$HOST_NAME\"/g" -e "s/\"$BUILD_HOST\"/\"$HOST_NAME\"/g" "$f.new"
    fi
    mv "$f.new" "$f"
done
# Devices get their driver key (Control\Class\{class}\NNNN, named by the device's "Driver" value) in the order Wine
# happened to start them, which differs between runs: number each class's keys in the sorted order of the devices
# that name them instead, and keep the keys in that order in the file.
python3 -I - "$PFX/system.reg" <<'PY'
import re, sys
path = sys.argv[1]
text = open(path, encoding='utf-8').read()
# blocks: a key line "[name] time" and what follows it up to the next key line
parts = re.split(r'(?m)^(?=\[)', text)
head, blocks = parts[0], parts[1:]
name = lambda b: b[1:b.index('] ')] if '] ' in b.split('\n', 1)[0] else None
CLS = 'System\\\\ControlSet001\\\\Control\\\\Class\\\\'
drv = re.compile(r'(?m)^"Driver"="(\{[0-9A-Fa-f-]+\})\\\\(\d{4})"$')
refs = {}  # class (lower case) -> [(device key, old number)]
for b in blocks:
    for m in drv.finditer(b):
        refs.setdefault(m.group(1).lower(), []).append((name(b), m.group(2)))
inst = re.compile(r'^' + re.escape(CLS) + r'(\{[0-9A-Fa-f-]+\})\\\\(\d{4})$')
keys = {}  # class (lower case) -> its driver keys' numbers
for b in blocks:
    m = inst.match(name(b) or '')
    if m:
        keys.setdefault(m.group(1).lower(), set()).add(m.group(2))
renum = {}  # (class, old) -> new; only for a class whose every driver key is named by exactly one device
for cls, devs in refs.items():
    olds = [o for _, o in sorted(devs)]
    if set(olds) != keys.get(cls, set()):
        continue
    if len(set(olds)) != len(olds):
        sys.exit('template: two devices name one driver key of ' + cls)
    for i, o in enumerate(olds):
        renum[(cls, o)] = '%04d' % i
def fix_driver(b):
    return drv.sub(lambda m: '"Driver"="%s\\\\%s"' % (m.group(1), renum.get((m.group(1).lower(), m.group(2)), m.group(2))), b)
slots, moved = {}, {}
for i, b in enumerate(blocks):
    m = inst.match(name(b) or '')
    if m and (m.group(1).lower(), m.group(2)) in renum:
        new = renum[(m.group(1).lower(), m.group(2))]
        slots.setdefault(m.group(1).lower(), []).append(i)
        moved.setdefault(m.group(1).lower(), []).append((new, b.replace('\\\\' + m.group(2) + '] ', '\\\\' + new + '] ', 1)))
out = [fix_driver(b) for b in blocks]
for cls, idx in slots.items():
    for i, (_, b) in zip(idx, sorted(moved[cls])):
        out[i] = b
open(path, 'w', encoding='utf-8').write(head + ''.join(out))
PY
find "$PFX" -exec touch -h -d @0 {} +

# Nothing of this machine in the result. The user name is checked unless it is root (a word every Windows
# folder holds); the home folder unless it is / or empty.
leak=0
check() {
    [ -n "$2" ] || return 0
    if grep -r -l -a -i -F -e "$2" "$PFX" > "$TMP/hits" 2>/dev/null; then
        echo "template: $1 found in:" >&2; sed 's/^/  /' "$TMP/hits" >&2; leak=1
    fi
}
check "host name" "$BUILD_HOST"
[ "$BUILD_USER" = root ] || check "user name" "$BUILD_USER"
[ "$BUILD_HOME" = / ] || check "home folder" "$BUILD_HOME"
check "build folder" "$TMP"
[ $leak = 0 ] || exit 1

mkdir -p "$(dirname "$OUT")"
mv "$PFX" "$OUT"
echo "template: $(find "$OUT" -type f | wc -l) files in $OUT"
