#!/bin/sh
# Host test of the XFCE desktop's start (guest/session/bin/kestrel-desktop-bg, services/51-xfdesktop) and of the start-time
# repair of an old image's override (services/06-kestrel-setup): with a fake ldd and a fake X socket the right program is
# chosen (xfdesktop on Wayland when it links the layer-shell library, on X11 when it does not, the wallpaper program with no
# xfdesktop or no X server); the setup step removes the old swaybg-only override and keeps a different one; the bundle's
# 51-xfdesktop runs the helper and a system's own file of that name still replaces it; xfdesktop exiting at once with an
# error is followed by the wallpaper program.
#   sh tools/test-desktop-bg.sh
set -u
here=$(cd "$(dirname "$0")/.." && pwd)
bg=$here/guest/session/bin/kestrel-desktop-bg
T=$(mktemp -d)
trap 'rm -rf "$T"' EXIT
fail=0
check() { # NAME EXPECTED GOT
    if [ "$2" = "$3" ]; then echo "ok   $1"; else echo "FAIL $1"; echo "  got:  $3"; echo "  want: $2"; fail=1; fi
}
[ -f "$bg" ] || { echo "FAIL the helper is missing: $bg"; exit 1; }

mkdir -p "$T/bin" "$T/x11"
for p in sh grep sleep cat; do ln -s "$(command -v $p)" "$T/bin/$p"; done
# xfdesktop (a stub) and ldd: $T/libs is what ldd prints
printf '#!/bin/sh\nexit 0\n' > "$T/bin/xfdesktop"; chmod +x "$T/bin/xfdesktop"
printf '#!/bin/sh\ncat "%s/libs"\n' "$T" > "$T/bin/ldd"; chmod +x "$T/bin/ldd"
pick() { PATH=$T/bin KESTREL_DESKTOP_BG_PRINT=1 DISPLAY=:7 /bin/sh "$bg" 2>&1; }

# the helper looks at /tmp/.X11-unix/X<n>: display 7 is used, its socket is made when the case needs one
sock=/tmp/.X11-unix/X7
[ -e "$sock" ] && { echo "SKIP: $sock exists on this machine"; exit 0; }
mkdir -p /tmp/.X11-unix 2>/dev/null
cleanup_sock() { rm -f "$sock"; }
trap 'cleanup_sock; rm -rf "$T"' EXIT
mksock() { python3 -I -c 'import socket,sys; s=socket.socket(socket.AF_UNIX); s.bind(sys.argv[1])' "$sock"; }

printf '\tlibgtk-layer-shell.so.0 => /usr/lib/libgtk-layer-shell.so.0\n\tlibgtk-3.so.0 => /usr/lib/libgtk-3.so.0\n' > "$T/libs"
check "layer-shell linked: xfdesktop on Wayland" wayland "$(pick)"
printf '\tlibgtk-3.so.0 => /usr/lib/libgtk-3.so.0\n' > "$T/libs"
check "no layer-shell, no X server: the wallpaper program" wallpaper "$(pick)"
mksock
check "no layer-shell, X server there: xfdesktop on X11" x11 "$(pick)"
check "layer-shell linked wins over an X server" wayland "$(printf '\tlibgtk-layer-shell.so.0 => x\n' > "$T/libs"; pick)"
rm -f "$T/bin/xfdesktop"
check "no xfdesktop: the wallpaper program" wallpaper "$(pick)"

# xfdesktop that cannot run: an error exit at once is followed by the wallpaper program; a clean exit and a stop are not
for p in date kill; do command -v $p >/dev/null 2>&1 && ln -sf "$(command -v $p)" "$T/bin/$p"; done
printf '#!/bin/sh\necho "$*" >> "%s/swaybg-ran"\n' "$T" > "$T/bin/swaybg"; chmod +x "$T/bin/swaybg"
runbg() { # XFDESKTOP-BODY: runs the helper for real with that xfdesktop, prints what swaybg was started with
    rm -f "$T/swaybg-ran"
    printf '#!/bin/sh\n%s\n' "$1" > "$T/bin/xfdesktop"; chmod +x "$T/bin/xfdesktop"
    PATH=$T/bin DISPLAY=:7 /bin/sh "$bg" >/dev/null 2>&1; echo "rc=$?"
    cat "$T/swaybg-ran" 2>/dev/null
}
check "x11: xfdesktop exits with an error at once: swaybg draws the wallpaper" "rc=0
-m fill -i /usr/share/backgrounds/xfce/xfce-shapes.svg" "$(runbg 'exit 1')"
printf '\tlibgtk-layer-shell.so.0 => x\n' > "$T/libs"
check "wayland: xfdesktop exits with an error at once: swaybg draws the wallpaper" "rc=0
-m fill -i /usr/share/backgrounds/xfce/xfce-shapes.svg" "$(runbg 'exit 3')"
check "xfdesktop exits cleanly: no swaybg, the status is passed on" "rc=0" "$(runbg 'exit 0')"
# an early start can fail once: xfdesktop is tried again, and swaybg only follows when it keeps failing, with log lines
runlog() { # XFDESKTOP-BODY: like runbg, also prints the helper's stderr
    rm -f "$T/swaybg-ran" "$T/n"
    printf '#!/bin/sh\n%s\n' "$1" > "$T/bin/xfdesktop"; chmod +x "$T/bin/xfdesktop"
    PATH=$T/bin DISPLAY=:7 /bin/sh "$bg" 2>&1 >/dev/null; echo "rc=$?"
    cat "$T/swaybg-ran" 2>/dev/null
}
once="n=\$(cat '$T/n' 2>/dev/null || echo 0); echo \$((n + 1)) > '$T/n'; [ \$n -ge 1 ] || exit 1"
out=$(runlog "$once")
check "xfdesktop fails once, then runs: no swaybg" "kestrel-desktop-bg: xfdesktop (wayland) exited with status 1 right after its start (try 1 of 3)
rc=0" "$out"
out=$(runlog 'exit 1')
check "xfdesktop always fails: three tries logged, then swaybg" "3 swaybg" "$(echo "$out" | grep -c 'right after its start') $(echo "$out" | grep -q 'falling back to swaybg' && echo "$out" | grep -q -- '-m fill' && echo swaybg)"
# stopped by init within the first seconds: not a failure to start
rm -f "$T/swaybg-ran"; printf '#!/bin/sh\nexec sleep 30\n' > "$T/bin/xfdesktop"
PATH=$T/bin DISPLAY=:7 /bin/sh "$bg" >/dev/null 2>&1 & bgpid=$!
sleep 0.5; kill "$bgpid"; wait "$bgpid" 2>/dev/null
check "a stop from init does not start swaybg" none "$([ -e "$T/swaybg-ran" ] && echo ran || echo none)"
cleanup_sock

# the service file and the bundle's list
svc=$here/guest/session/services/51-xfdesktop
check "51-xfdesktop runs the helper" 1 "$(grep -c '^exec=.*kestrel-desktop-bg' "$svc")"
check "51-xfdesktop is on the OVERRIDABLE list (a person's own file replaces it)" 1 "$(sed -n '/OVERRIDABLE"/p' "$here/tools/build-guest-tools.sh" | grep -c '51-xfdesktop')"
check "the image no longer writes the override" 0 "$(grep -c 'services/51-xfdesktop' "$here/rootfs/build-fedora.sh")"

# the start-time repair: `kestrel-desktop-bg --repair DIR`, as 06-kestrel-setup runs it (without DIR on /etc/kestrel/services)
check "06-kestrel-setup runs the repair" 1 "$(grep -c '^exec=.*kestrel-desktop-bg --repair' "$here/guest/session/services/06-kestrel-setup")"
step="/bin/sh $bg --repair $T/svc"
# init reads an exec= line into a 1024-byte buffer: a longer one is cut and the service dies on a syntax error
check "06-kestrel-setup's exec line fits init's buffer" ok "$(awk '/^exec=/ { if (length($0) - 5 > 1023) bad = 1 } END { print bad ? "too long" : "ok" }' "$here/guest/session/services/06-kestrel-setup")"
mkdir -p "$T/svc"
old=$T/svc/51-xfdesktop
printf '%s\n' "# Desktop background: Fedora's xfdesktop has no Wayland support, so swaybg draws the wallpaper" "desktop=xfce" \
    "exec=exec swaybg -m fill -i /usr/share/backgrounds/xfce/xfce-shapes.svg" > "$old"
$step
check "the image's old override is removed" gone "$([ -e "$old" ] && echo there || echo gone)"
printf '%s\n' "desktop=xfce" "exec=exec my-own-desktop" > "$old"
$step
check "a different file is kept" there "$([ -e "$old" ] && echo there || echo gone)"
printf '%s\n' "# Desktop background: Fedora's xfdesktop has no Wayland support, so swaybg draws the wallpaper" "desktop=xfce" \
    "exec=exec swaybg -m fill -i /usr/share/backgrounds/xfce/xfce-shapes.svg" "# user added" > "$old"
$step
check "the image's text with a line added is kept" there "$([ -e "$old" ] && echo there || echo gone)"
rm -f "$old"; out=$($step 2>&1)
check "no file: nothing happens" "" "$out"
exit $fail
