#!/bin/sh
# Tests the application-menu cache rebuild of guest/session/bin/kestrel-plasma (the block between "# --- menu cache" and
# "# --- end menu cache") on the PC, with a fake kbuildsycoca6 that writes down the menu prefix it was given.
#   sh tools/test-plasma-menu.sh
set -u
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/.." && pwd)
T=$(mktemp -d)
trap 'rm -rf "$T"' EXIT
fail=0
check() { # NAME EXPECTED ACTUAL
    if [ "$3" = "$2" ]; then echo "ok   $1"; else printf "FAIL %s: got '%s', want '%s'\n" "$1" "$3" "$2"; fail=1; fi
}
# the block alone, with the tools folder moved into the test folder
sed -n '/^# --- menu cache$/,/^# --- end menu cache$/p' "$repo/guest/session/bin/kestrel-plasma" |
    sed "s#/opt/kestrel/tools/#$T/tools/#g" > "$T/block.sh"
check "the block is there" 1 "$(grep -c kbuildsycoca6 "$T/block.sh" | awk '{ print ($1 > 0) }')"
mkdir -p "$T/bin" "$T/tools" "$T/home"
cat > "$T/bin/kbuildsycoca6" <<EOF
#!/bin/sh
echo "prefix=\${XDG_MENU_PREFIX-unset} \$*" >> "$T/calls"
exit \${FAKE_RC:-0}
EOF
chmod 755 "$T/bin/kbuildsycoca6"
run() { env -u XDG_MENU_PREFIX PATH="$T/bin:$PATH" HOME="$T/home" "$@" sh "$T/block.sh" 2>&1; }
echo one > "$T/tools/MANIFEST"
run
check "a new tools bundle rebuilds with Plasma's menu prefix" "prefix=plasma- --noincremental" "$(cat "$T/calls")"
check "the rebuild is recorded" "$(cksum < "$T/tools/MANIFEST" | cut -d' ' -f1,2)" "$(cat "$T/home/.config/kestrel/plasma-tools-menu")"
: > "$T/calls"
run
check "the same bundle does not rebuild" "" "$(cat "$T/calls")"
echo two > "$T/tools/MANIFEST"
run XDG_MENU_PREFIX=other-
check "a prefix the session already has is kept" "prefix=other- --noincremental" "$(cat "$T/calls")"
: > "$T/calls"
echo three > "$T/tools/MANIFEST"
out=$(run FAKE_RC=1)
check "a failed rebuild says so" "kestrel-plasma: kbuildsycoca6 failed" "$out"
check "a failed rebuild leaves the old mark" "$(echo two | cksum | cut -d' ' -f1,2)" "$(cat "$T/home/.config/kestrel/plasma-tools-menu")"
[ "$fail" = 0 ] && echo "all passed"
exit "$fail"
