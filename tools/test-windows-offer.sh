# Sourced by tools/test-windows.sh (section "offer"): guest/open/kestrel-windows-offer, the guest tools' handler of Windows
# programs and packages, with a fake kestrel-app (a script that answers check, __bundle-file and __approx) and a fake
# Windows apps launcher; and its desktop file and default list against the bundle's own desktop file. Uses the runner's
# check, checkrc, T, GW and repo.

OF=$repo/guest/open/kestrel-windows-offer
# the decision for FILE with the launcher LAUNCHER and kestrel-app CMD: "KIND|TEXT"
offer_decide() { # FILE LAUNCHER CMD
    python3 -I -B -c 'import importlib.machinery as m, sys; sys.dont_write_bytecode = True
o = m.SourceFileLoader("o", sys.argv[1]).load_module()
k, t = o.decide(sys.argv[2], launcher=sys.argv[3], cmd=sys.argv[4])
print("%s|%s" % (k, t or ""))' "$OF" "$1" "$2" "$3"
}
# a fake kestrel-app in $T/offer/app-NAME: check prints STATE (exit 2 and nothing for "unknown"), __bundle-file prints
# "PATH SIZE", __approx prints APPROX; every call is logged
offer_app() { # NAME STATE SIZE APPROX
    f=$T/offer/app-$1
    cat > "$f" <<EOF
#!/bin/sh
echo "\$*" >> "$T/offer/app.log"
case \$1 in
    check) [ "$2" != unknown ] || { echo "kestrel-app: unknown app '\$2'" >&2; exit 2; }; echo "$2"; [ "$2" = installed ] ;;
    __bundle-file) echo "/var/cache/kestrel/windows-apps/kestrel-windows_1_arm64.tar.zst $3" ;;
    __approx) echo "$4" ;;
    *) exit 2 ;;
esac
EOF
    chmod 755 "$f"
    echo "$f"
}

test_offer() {
    rm -rf "$T/offer"
    mkdir -p "$T/offer"
    L=$T/offer/kestrel-wine
    NOL=$T/offer/no-launcher
    check "offer: selftest" "selftest ok" "python3 -I -B '$OF' --selftest"
    checkrc "offer: no file is a usage error" 2 "python3 -I -B '$OF'"
    checkrc "offer: two files are a usage error" 2 "python3 -I -B '$OF' a.exe b.exe"
    PKG="package|This Windows package format isn't supported by Windows apps. Look for an .exe or .msi download of the program."
    CANNOT="cannot|This system cannot run Windows programs yet."
    miss=$(offer_app miss missing 92600000 0)
    # the extension table: a package is refused whatever the system has, without asking kestrel-app
    printf '#!/bin/sh\necho "$*" >> "%s"\n' "$T/offer/launcher.log" > "$L"
    chmod 755 "$L"
    : > "$T/offer/app.log"
    for f in test.msix TEST.MSIX a.msixbundle b.appx c.AppxBundle d.appinstaller "/home/u/My Downloads/e.AppInstaller"; do
        check "offer: $f is a package (Windows apps installed)" "$PKG" "offer_decide '$f' '$L' '$miss'"
        check "offer: $f is a package (Windows apps missing)" "$PKG" "offer_decide '$f' '$NOL' '$miss'"
    done
    check "offer: a package asks kestrel-app nothing" "" "cat '$T/offer/app.log'"
    # Windows apps installed: the file goes to its launcher, kestrel-app is not asked
    for f in setup.exe Setup.EXE tool.msi x.msix.exe appx; do
        check "offer: $f with Windows apps installed runs" "run|" "offer_decide '$f' '$L' '$miss'"
    done
    check "offer: Windows apps installed asks kestrel-app nothing" "" "cat '$T/offer/app.log'"
    # a launcher that is not an executable file does not count
    printf 'x\n' > "$T/offer/not-exec"
    check "offer: a launcher without the executable bit is not installed" \
        "offer|Windows apps lets this system run Windows programs (92 MB download)." "offer_decide setup.exe '$T/offer/not-exec' '$miss'"
    mkdir -p "$T/offer/dir-launcher"
    check "offer: a folder at the launcher's place is not installed" \
        "offer|Windows apps lets this system run Windows programs (92 MB download)." "offer_decide setup.exe '$T/offer/dir-launcher' '$miss'"
    # missing: the offer with the download rounded up to whole megabytes
    : > "$T/offer/app.log"
    check "offer: missing gives the offer with 93 MB for 92,600,000 bytes" \
        "offer|Windows apps lets this system run Windows programs (92 MB download)." "offer_decide setup.exe '$NOL' '$miss'"
    check "offer: kestrel-app was asked for the entry and its size" "check windows-apps|__bundle-file windows-apps|__approx windows-apps" \
        "paste -s -d '|' '$T/offer/app.log'"
    check "offer: the libraries' estimate is added" \
        "offer|Windows apps lets this system run Windows programs (112 MB download)." \
        "offer_decide setup.exe '$NOL' '$(offer_app approx missing 92600000 20000000)'"
    check "offer: a size of 0 gives the line without the bracket" \
        "offer|Windows apps lets this system run Windows programs." "offer_decide setup.msi '$NOL' '$(offer_app zero missing 0 0)'"
    check "offer: a size that is not a number gives the line without the bracket" \
        "offer|Windows apps lets this system run Windows programs." "offer_decide setup.msi '$NOL' '$(offer_app bad missing x12 '')'"
    # anything but missing: this system cannot run Windows programs
    check "offer: unavailable" "$CANNOT" "offer_decide setup.exe '$NOL' '$(offer_app unav unavailable 92600000 0)'"
    check "offer: an older list without the entry (unknown id)" "$CANNOT" "offer_decide setup.exe '$NOL' '$(offer_app unk unknown 0 0)'"
    check "offer: no kestrel-app" "$CANNOT" "offer_decide setup.exe '$NOL' '$T/offer/none'"
    check "offer: installed by the list but no launcher (a damaged install)" "$CANNOT" \
        "offer_decide setup.exe '$NOL' '$(offer_app inst installed 92600000 0)'"
    # after Install: the launcher is looked for every 2 s, and opens the file once it is there
    W=$T/offer/wait.py
    cat > "$W" <<'EOF'
import importlib.machinery as m, os, sys
sys.dont_write_bytecode = True
o = m.SourceFileLoader("o", sys.argv[1]).load_module()
launcher, appear, mode = sys.argv[2], int(sys.argv[3]), sys.argv[4]
naps = []
def nap(s):
    naps.append(s)
    if len(naps) == appear:
        os.symlink(sys.argv[5], launcher)
alive = (lambda: len(naps) < 3) if mode == "ends" else (lambda: True)
o.wait_and_open("/home/u/Downloads/setup one.exe", launcher=launcher, every=2, limit=10, alive=alive, sleep=nap)
print("returned after %s" % "+".join(str(n) for n in naps))
EOF
    rm -f "$T/offer/launcher.log" "$T/offer/late"
    check "offer: the file opens once the launcher is there" "" "python3 -I -B '$W' '$OF' '$T/offer/late' 3 always '$L'"
    check "offer: the launcher got open and the file" "open /home/u/Downloads/setup one.exe" "cat '$T/offer/launcher.log'"
    rm -f "$T/offer/launcher.log" "$T/offer/late"
    check "offer: the wait ends quietly when the time is up" "returned after 2+2+2+2+2+2" \
        "python3 -I -B '$W' '$OF' '$T/offer/late' 99 always '$L'"
    check "offer: the wait ends quietly when the session ends" "returned after 2+2+2" \
        "python3 -I -B '$W' '$OF' '$T/offer/late' 99 ends '$L'"
    check "offer: nothing was opened" "" "cat '$T/offer/launcher.log' 2>/dev/null"
    # the desktop file: the bundle's Windows program types plus the package types and Kestrel's own .exe type (the tools'
    # MIME folder: with the bundle installed the handler hands such a file on to it), the default for each of them
    D=$repo/guest/open/kestrel-windows-offer.desktop
    types() { sed -n 's/^MimeType=//p' "$1" | tr ';' '\n' | sed '/^$/d' | LC_ALL=C sort; }
    want=$( { types "$GW/kestrel-windows-open.desktop"; printf '%s\n' application/msix application/msixbundle application/appx \
        application/appxbundle application/appinstaller application/x-kestrel-windows-program; } | LC_ALL=C sort -u | paste -s -d ' ' -)
    check "offer: desktop file types are the bundle's and the packages'" "$want" "types '$D' | paste -s -d ' ' -"
    check "offer: desktop file runs the tools' program" "Exec=/opt/kestrel/tools/bin/kestrel-windows-offer %f|Name=Windows apps setup|NoDisplay=true" \
        "grep -e '^Exec=' -e '^NoDisplay=' -e '^Name=' '$D' | LC_ALL=C sort | paste -s -d '|' -"
    check "offer: the default list names the handler for every one of its types" "$want" \
        "sed -n 's/=kestrel-windows-offer.desktop\$//p' '$repo/guest/open/mimeapps.list' | LC_ALL=C sort | paste -s -d ' ' -"
    check "offer: the default list keeps the link handler" "x-scheme-handler/http x-scheme-handler/https x-scheme-handler/mailto" \
        "sed -n 's/=kestrel-open.desktop\$//p' '$repo/guest/open/mimeapps.list' | paste -s -d ' ' -"
    # every package type is a type of the shared MIME database (2.4 and later), so no type of Kestrel's own is needed
    if [ -f /usr/share/mime/types ]; then
        for t in application/msix application/msixbundle application/appx application/appxbundle application/appinstaller; do
            check "offer: $t is in this computer's MIME database" "$t" "grep -xF '$t' /usr/share/mime/types"
        done
    else
        echo "skip offer: no shared MIME database on this computer"
    fi
    # .exe files get Kestrel's own type, which is no executable (Dolphin asks before opening any executable type)
    MX=$repo/guest/open/kestrel-windows-mime.xml
    check "mime: Kestrel's type is no kind of executable" "" "grep -o 'sub-class-of[^>]*' '$MX'"
    check "mime: its glob for .exe ranks above the freedesktop ones" "*.exe 90" \
        "sed -n 's/.*<glob pattern=\"\\([^\"]*\\)\" weight=\"\\([0-9]*\\)\".*/\\1 \\2/p' '$MX'"
    if command -v update-mime-database > /dev/null 2>&1 && python3 -c 'import gi' 2> /dev/null; then
        rm -rf "$T/mimeroot"; mkdir -p "$T/mimeroot/mime/packages" "$T/exe"
        cp "$MX" "$T/mimeroot/mime/packages/"
        update-mime-database "$T/mimeroot/mime" > /dev/null 2>&1
        # a real PE header (MZ, and "PE" at the offset the header names)
        python3 -c 'import sys; b = bytearray(512); b[0:2] = b"MZ"; b[0x3c] = 0x80; b[0x80:0x84] = b"PE\0\0"; open(sys.argv[1], "wb").write(b)' "$T/exe/setup.exe"
        printf '#!/bin/sh\necho hi\n' > "$T/exe/run.sh"; chmod 755 "$T/exe/run.sh"
        mtype() { XDG_DATA_HOME="$T/none" XDG_DATA_DIRS="$T/mimeroot:/usr/share" python3 -I -c 'import sys
from gi.repository import Gio
print(Gio.File.new_for_path(sys.argv[1]).query_info("standard::content-type", 0, None).get_content_type())' "$1"; }
        check "mime: an .exe is Kestrel's type" "application/x-kestrel-windows-program" "mtype '$T/exe/setup.exe'"
        check "mime: a shell script keeps its own type" "application/x-shellscript" "mtype '$T/exe/run.sh'"
        check "mime: the type is in the handler's list and the defaults" "1 1" \
            "echo \$(grep -c 'MimeType=.*application/x-kestrel-windows-program;' '$D') \$(grep -c '^application/x-kestrel-windows-program=kestrel-windows-offer.desktop' '$repo/guest/open/mimeapps.list')"
    else
        echo "skip mime: update-mime-database or python3 gi missing"
    fi
    check "offer: nothing written beside the handler" "" "ls -d '$repo/guest/open/__pycache__' 2>/dev/null"
}
