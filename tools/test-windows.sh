#!/bin/sh
# Tests the Windows apps helpers (guest/windows/) on the PC: their pure parts, with a fake bundle whose Wine is a script
# that writes down how it was started. No Wine, no display, no network.
#   sh tools/test-windows.sh [SECTION...]     every section when none is named
# Sections (one function each, test_<name>; a helper's section stays in its own block below):
#   wine   kestrel-wine: names and keys, options and environment, the Windows folder's set-up and version files, DPI
#   apps   kestrel-windows-apps (the Windows apps window): its model, and Delete all on a folder with links out of it
#   offer  guest/open/kestrel-windows-offer (the guest tools' handler of Windows files, before and after Windows apps is installed)
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/.." && pwd)
GW=$repo/guest/windows
T=$(mktemp -d)
trap 'rm -rf "$T"' EXIT
fail=0
check() { # NAME EXPECTED COMMAND (evaluated; stdout and stderr compared)
    got=$(eval "$3" 2>&1)
    if [ "$got" = "$2" ]; then echo "ok   $1"; else printf "FAIL %s: got '%s', want '%s'\n" "$1" "$got" "$2"; fail=1; fi
}
checkrc() { # NAME EXPECTED_STATUS COMMAND
    eval "$3" >/dev/null 2>&1
    rc=$?
    if [ "$rc" = "$2" ]; then echo "ok   $1"; else echo "FAIL $1: exit status $rc, want $2"; fail=1; fi
}
TAB=$(printf '\t')

# ---------------------------------------------------------------------------------------------------------------------
# kestrel-wine
# A fake bundle in $T/kw: wine/bin/wine and wineserver append a line per start to $T/wine.log (the arguments, the working
# folder, WINEPREFIX, WINEDLLOVERRIDES, DISPLAY), a template with a .copies list, DXVK, WINE_BUILD and the settings file.
fake_bundle() { # DIR
    kw=$1
    rm -rf "$kw"
    mkdir -p "$kw/wine/bin" "$kw/wine/lib/wine/aarch64-windows" "$kw/wine/lib/wine/i386-windows" "$kw/bin" "$kw/share" \
        "$kw/dxvk/x64" "$kw/dxvk/x32"
    cat > "$kw/wine/bin/wine" <<'EOF'
#!/bin/sh
printf 'wine|%s|%s|%s|%s|%s\n' "$*" "$PWD" "${WINEPREFIX:-}" "${WINEDLLOVERRIDES:-}" "${DISPLAY-unset}" >> "$KW_TEST_LOG"
# the displays a set-up step sees
[ "$1" != wineboot ] || printf 'displays|%s|%s|%s\n' "$*" "${WAYLAND_DISPLAY-unset}" "${DISPLAY-unset}" >> "$KW_TEST_LOG"
# a registry file imported: its content beside the log
[ "$1 $2" != "regedit /S" ] || cat "$(printf '%s' "${3#Z:}" | tr '\\' /)" >> "$KW_TEST_LOG.reg"
# reg delete failing (KW_TEST_REG_DELETE=fail), and reg query finding nothing (KW_TEST_REG_GONE=1)
[ "$1 $2" != "reg delete" ] || [ -z "${KW_TEST_REG_DELETE:-}" ] || exit 1
[ "$1 $2" != "reg query" ] || [ -z "${KW_TEST_REG_GONE:-}" ] || exit 1
[ -z "${KW_TEST_FAIL:-}" ] || exit 1
# a step that hangs: KW_TEST_HANG names the Wine program (wineboot, regedit) that does not end
[ "${KW_TEST_HANG:-}" != "$1" ] || sleep 5
exit 0
EOF
    cat > "$kw/wine/bin/wineserver" <<'EOF'
#!/bin/sh
printf 'wineserver|%s\n' "$*" >> "$KW_TEST_LOG"
EOF
    # the windows of kestrel-windows-setup: a line in the log; ask and error answer KW_TEST_ASK and KW_TEST_ERR (a list:
    # the first answer, then the next, ...). The "Opening ..." banner writes "NAME|FILE" to the log's .banner file (not
    # the log, whose lines other checks count); the set-up and error windows note in .atui a banner file still there
    cat > "$kw/bin/kestrel-windows-setup" <<'EOF'
#!/bin/sh
case $1 in progress|error)
    while IFS='|' read -r _ bf; do [ ! -e "$bf" ] || echo "banner still open at $1" >> "$KW_TEST_LOG.atui"; done \
        < "$KW_TEST_LOG.banner" 2>/dev/null ;;
esac
case $1 in
    banner) printf '%s|%s\n' "$2" "$3" >> "$KW_TEST_LOG.banner" ;;
    # (and whether the start showing it named itself in setup-ui meanwhile)
    progress) m=; [ ! -s "$HOME/.config/kestrel/windows/setup-ui" ] || m=" (named)"
        printf 'ui|progress %s|%s%s\n' "$2" "$(paste -s -d ';' -)" "$m" >> "$KW_TEST_LOG" ;;
    ask) printf 'ui|ask %s\n' "$2" >> "$KW_TEST_LOG"; exit "${KW_TEST_ASK:-1}" ;;
    dotnet|dotnet-failed) printf 'ui|%s\n' "$*" >> "$KW_TEST_LOG"
        [ "$1" = dotnet ] || [ "$(grep -c '^ui|dotnet-failed' "$KW_TEST_LOG")" -le "${KW_TEST_AGAIN:-0}" ] || exit 1
        exit "${KW_TEST_DOTNET:-1}" ;;
    error)
        n=$(grep -c '^ui|error' "$KW_TEST_LOG")
        printf 'ui|error\n' >> "$KW_TEST_LOG"
        set -- ${KW_TEST_ERR:-1}; shift "$n" 2>/dev/null || set --; exit "${1:-1}" ;;
esac
EOF
    printf '#!/bin/sh\necho "manager|$*" >> "$KW_TEST_LOG"\n[ "$1" != --delete-all ] || rm -rf "$HOME/.local/share/kestrel/windows"\n' \
        > "$kw/bin/kestrel-windows-apps"
    printf '#!/bin/sh\necho "menu|$*" >> "$KW_TEST_LOG"\n' > "$kw/bin/kestrel-windows-menu"
    chmod 755 "$kw/wine/bin/wine" "$kw/wine/bin/wineserver" "$kw/bin/kestrel-windows-setup" "$kw/bin/kestrel-windows-apps" \
        "$kw/bin/kestrel-windows-menu"
    echo k32 > "$kw/wine/lib/wine/aarch64-windows/kernel32.dll"
    echo note > "$kw/wine/lib/wine/aarch64-windows/notepad.exe"
    echo d9 > "$kw/wine/lib/wine/aarch64-windows/d3d9.dll"
    echo xy > "$kw/wine/lib/wine/i386-windows/x y.dll"
    echo k32-32 > "$kw/wine/lib/wine/i386-windows/kernel32.dll"
    echo dxvk64 > "$kw/dxvk/x64/d3d9.dll"
    echo dxvk32 > "$kw/dxvk/x32/d3d9.dll"
    t=$kw/template
    mkdir -p "$t/drive_c/users/user/Documents" "$t/drive_c/users/user/Pictures/Screenshots" "$t/drive_c/users/user/Desktop" \
        "$t/drive_c/windows/system32" "$t/drive_c/windows/syswow64" "$t/drive_c/Program Files/Common Files"
    # registry values below C:\users\user as Wine writes them (backslashes doubled), and two that only look alike
    printf '%s\n' 'WINE REGISTRY Version 2' '"ProfileImagePath"="C:\\users\\user"' \
        '"Common Favorites"="C:\\users\\user\\Favorites"' > "$t/system.reg"
    printf '%s\n' 'WINE REGISTRY Version 2' '[Environment] 0' '"TEMP"="C:\\users\\user\\AppData\\Local\\Temp"' \
        '"Personal"="C:\\users\\user\\Documents"' '"Other"="C:\\users\\username\\x"' \
        '"Public"="C:\\users\\Public\\Documents"' '[Volatile Environment] 0' '"USERNAME"="user"' > "$t/user.reg"
    printf '%s\n' 'WINE REGISTRY Version 2' '"Personal"="C:\\users\\user\\Documents"' > "$t/userdef.reg"
    echo 0 > "$t/.update-timestamp"
    echo 1 > "$t/.kestrel-settings-rev"
    echo own > "$t/drive_c/windows/system32/own.dll"
    printf '%s\t%s\n' \
        "drive_c/Program Files/Common Files/x y.dll" "lib/wine/i386-windows/x y.dll" \
        "drive_c/windows/notepad.exe" "lib/wine/aarch64-windows/notepad.exe" \
        "drive_c/windows/system32/d3d9.dll" "lib/wine/aarch64-windows/d3d9.dll" \
        "drive_c/windows/system32/kernel32.dll" "lib/wine/aarch64-windows/kernel32.dll" \
        "drive_c/windows/syswow64/kernel32.dll" "lib/wine/i386-windows/kernel32.dll" \
        "drive_c/windows/syswow64/wow32.dll" "lib/wine/i386-windows/kernel32.dll" > "$t/.copies"
    echo build-a > "$kw/WINE_BUILD"
    cp "$GW/wine-services.list" "$kw/share/wine-services.list"
    printf 'REGEDIT4\n; kestrel-settings 1\n' > "$kw/share/kestrel-settings.reg"
}
# kestrel-wine as a program, in the test home
kwine() {
    env HOME="${KW_HOME:-$T/home}" USER=tester XDG_RUNTIME_DIR="$T/run" XDG_CURRENT_DESKTOP=XFCE DISPLAY=:9 KESTREL_WINE_TEST=1 \
        KESTREL_WINDOWS_ROOT="$T/kw" KESTREL_WINE_NO_UI=${KW_NO_UI-1} WAYLAND_DISPLAY=wayland-test KESTREL_SCALE_FILE="$T/scale" \
        KW_TEST_LOG="$T/wine.log" sh "$GW/kestrel-wine" "$@"
}
# a function of kestrel-wine, in the test home (the script sourced with KESTREL_WINE_LIB=1)
kfn() {
    env HOME="$T/home" USER=tester XDG_RUNTIME_DIR="$T/run" KESTREL_WINE_TEST=1 KESTREL_WINDOWS_ROOT="$T/kw" \
        KESTREL_WINE_NO_UI=1 KESTREL_SCALE_FILE="$T/scale" KW_TEST_LOG="$T/wine.log" KESTREL_WINE_LIB=1 \
        sh -c '. "$1"; shift; paths || exit 1; "$@"' sh "$GW/kestrel-wine" "$@"
}
tree_sums() { # DIR: every file, link and folder below DIR with its content (links: their target)
    (cd "$1" && find . -mindepth 1 | LC_ALL=C sort | while IFS= read -r p; do
        if [ -L "$p" ]; then echo "$p -> $(readlink "$p")"
        elif [ -d "$p" ]; then echo "$p/"
        else echo "$p $(cat "$p")"; fi
    done)
}

test_wine() {
    fake_bundle "$T/kw"
    rm -rf "$T/home" "$T/run" "$T/wine.log" "$T/wine.log.reg"
    mkdir -p "$T/home" "$T/run"
    echo 1.75 > "$T/scale"
    PFX=$T/home/.local/share/kestrel/windows
    CONF=$T/home/.config/kestrel/windows

    # nothing is touched without a home
    mkdir -p "$T/nohome"
    check "wine: no HOME refuses" "kestrel-wine: HOME is not set" \
        "cd '$T/nohome' && env -u HOME KESTREL_WINE_TEST=1 KESTREL_WINDOWS_ROOT='$T/kw' sh '$GW/kestrel-wine' installer '$T/kw/VERSION'"
    checkrc "wine: no HOME exits 1" 1 "env -u HOME KESTREL_WINE_TEST=1 KESTREL_WINDOWS_ROOT='$T/kw' sh '$GW/kestrel-wine' status"
    checkrc "wine: HOME=/ exits 1" 1 "env HOME=/ KESTREL_WINE_TEST=1 KESTREL_WINDOWS_ROOT='$T/kw' sh '$GW/kestrel-wine' dpi"
    check "wine: no HOME wrote nothing" "" "ls -A '$T/nohome'; [ ! -e '$T/wine.log' ] || echo log"
    checkrc "wine: without the bundle exits 1" 1 \
        "env HOME='$T/home' KESTREL_WINE_TEST=1 KESTREL_WINDOWS_ROOT='$T/none' sh '$GW/kestrel-wine' status"
    checkrc "wine: unknown command" 2 "kwine frobnicate"

    # program keys and paths
    mkdir -p "$PFX/drive_c"
    check "wine: path on C:" 'C:\Program Files\7-Zip\7zFM.exe' "kfn win_path '$PFX/drive_c/Program Files/7-Zip/7zFM.exe'"
    check "wine: path on Z:" 'Z:\home\me\My Game\Game.EXE' "kfn win_path '/home/me/My Game/Game.EXE'"
    check "wine: a folder named like drive_c elsewhere is Z:" 'Z:\x\drive_c\a.exe' "kfn win_path /x/drive_c/a.exe"
    check "wine: key is lower case" 'c:\program files\7-zip\7zfm.exe' "kfn lower 'C:\\Program Files\\7-Zip\\7zFM.exe'"
    if command -v python3 >/dev/null 2>&1; then
        check "wine: key lower-cases other letters" 'z:\home\über\spiel.exe' "kfn lower 'Z:\\home\\ÜBER\\Spiel.EXE'"
    fi
    check "wine: hash is the key's sha256, 16 digits" \
        "$(printf '%s' 'c:\program files\7-zip\7zfm.exe' | sha256sum | cut -c1-16)" "kfn hash_of 'c:\\program files\\7-zip\\7zfm.exe'"
    check "wine: C: back to Linux" "$PFX/drive_c/Program Files/7-Zip/7zFM.exe" "kfn unix_path 'C:\\Program Files\\7-Zip\\7zFM.exe'"
    check "wine: Z: back to Linux" "/home/me/a b/c.exe" "kfn unix_path 'Z:\\home\\me\\a b\\c.exe'"
    check "wine: another drive has no Linux path" "" "kfn unix_path 'D:\\setup.exe'"
    rm -rf "$PFX"

    # a shortcut's arguments, split as Windows splits them
    check "wine: args plain" "-a${TAB}b c${TAB}d" "kfn split_args '-a \"b c\" d' | paste -s -d '\\t' -"
    check "wine: args backslashes" 'C:\x y\|a\"b|a\\b' "kfn split_args '\"C:\\x y\\\\\" a\\\\\\\"b a\\\\b' | paste -s -d '|' -"
    check "wine: args empty quoted" "|x" "kfn split_args '\"\" x' | paste -s -d '|' -"
    check "wine: args doubled quote in quotes" 'say "hi"' "kfn split_args '\"say \"\"hi\"\"\"'"
    check "wine: args percent and tab" "100%${TAB}z" "kfn split_args '100%	z' | paste -s -d '\\t' -"

    # options and environment
    check "wine: options default" "auto dxvk auto" "kfn options_of 'c:\\a.exe'"
    mkdir -p "$CONF"
    printf 'c:\\a.exe\tenlarged\topengl\tx11\nc:\\b.exe\tbogus\t\t\nc:\\l.exe\tauto\tdxvk\tlight\tmore\n' > "$CONF/options.tsv"
    check "wine: options set (a theme it does not know is auto)" "enlarged opengl auto" "kfn options_of 'c:\\a.exe'"
    check "wine: options bad values" "auto dxvk auto" "kfn options_of 'c:\\b.exe'"
    check "wine: options other key" "auto dxvk auto" "kfn options_of 'c:\\a.ex'"
    check "wine: options light theme (a fifth field is ignored)" "auto dxvk light" "kfn options_of 'c:\\l.exe'"
    printf 'c:\\g.exe\tgame\tdxvk\nc:\\h.exe\tGame\topengl\n' > "$CONF/options.tsv"
    check "wine: options Game" "game dxvk auto" "kfn options_of 'c:\\g.exe'"
    check "wine: options a size it does not know is Automatic" "auto opengl auto" "kfn options_of 'c:\\h.exe'"
    check "wine: Layers words" "DPIUNAWARE|HIGHDPIAWARE|" \
        "{ kfn layer_word enlarged; kfn layer_word game; kfn layer_word auto; echo; } | paste -s -d '|' -"
    rm -f "$CONF/options.tsv"
    envlines() { kfn env_for "$@" | grep -v '^PATH=' | paste -s -d '|' -; }
    base="WINEPREFIX=$PFX"
    check "wine: env dxvk" "$base|WINEDLLOVERRIDES=mscoree,mshtml=;d3d8,d3d9,d3d10core,d3d11,dxgi,d3d12,d3d12core=n,b|WINEDEBUG=-all|-WINE_THEME_COLOR|-DISPLAY" \
        "envlines dxvk"
    check "wine: env opengl" "$base|WINEDLLOVERRIDES=mscoree,mshtml=;d3d8,d3d9,d3d10core,d3d11,dxgi,d3d12,d3d12core=b|WINEDEBUG=-all|-WINE_THEME_COLOR|-DISPLAY" \
        "envlines opengl"
    check "wine: env never keeps an X11 display" "$base|WINEDLLOVERRIDES=mscoree,mshtml=;d3d8,d3d9,d3d10core,d3d11,dxgi,d3d12,d3d12core=n,b|WINEDEBUG=-all|-WINE_THEME_COLOR|-DISPLAY" \
        "DISPLAY=:0 envlines dxvk"
    check "wine: env light theme" "$base|WINEDLLOVERRIDES=mscoree,mshtml=;d3d8,d3d9,d3d10core,d3d11,dxgi,d3d12,d3d12core=n,b|WINEDEBUG=-all|WINE_THEME_COLOR=Light|-DISPLAY" \
        "envlines dxvk light"
    check "wine: env applied: light theme, and none left from outside" "Light|unset" \
        "WINE_THEME_COLOR=Dark kfn sh -c '. \"$GW/kestrel-wine\"; paths; (apply_env dxvk light; echo \"\$WINE_THEME_COLOR\"); apply_env dxvk auto; echo \"\${WINE_THEME_COLOR-unset}\"' | paste -s -d '|' -"
    check "wine: env PATH has Wine first" "PATH=$T/kw/wine/bin:/usr/bin" "PATH=/usr/bin kfn env_for dxvk | grep '^PATH='"
    check "wine: env applied" "unset|$PFX|mscoree,mshtml=;d3d8,d3d9,d3d10core,d3d11,dxgi,d3d12,d3d12core=b" \
        "DISPLAY=:0 kfn sh -c '. \"$GW/kestrel-wine\"; paths; apply_env opengl; echo \"\${DISPLAY-unset}|\$WINEPREFIX|\$WINEDLLOVERRIDES\"'"

    # the .copies list: one cp per folder, renamed files one by one, nothing outside the folder
    mkdir -p "$T/cp"
    check "wine: copies applied" "$(printf '%s\n' \
        './drive_c/' './drive_c/Program Files/' './drive_c/Program Files/Common Files/' \
        './drive_c/Program Files/Common Files/x y.dll xy' './drive_c/windows/' './drive_c/windows/notepad.exe note' \
        './drive_c/windows/system32/' './drive_c/windows/system32/d3d9.dll d9' './drive_c/windows/system32/kernel32.dll k32' \
        './drive_c/windows/syswow64/' './drive_c/windows/syswow64/kernel32.dll k32-32' './drive_c/windows/syswow64/wow32.dll k32-32')" \
        "kfn copies_apply '$T/cp' '$T/kw/template/.copies' && tree_sums '$T/cp'"
    printf 'drive_c/../../evil.dll\tlib/wine/i386-windows/kernel32.dll\n' > "$T/bad.copies"
    checkrc "wine: copies refuse .." 1 "kfn copies_apply '$T/cp' '$T/bad.copies'"
    printf '/evil.dll\tlib/x.dll\n' > "$T/bad.copies"
    checkrc "wine: copies refuse an absolute path" 1 "kfn copies_apply '$T/cp' '$T/bad.copies'"

    # set-up from the template, then a start
    echo 'MZ' > "$T/setup.exe"
    : > "$T/wine.log"
    checkrc "wine: installer starts" 0 "kwine installer '$T/setup.exe'"
    check "wine: folder made" "yes" "[ -f '$PFX/system.reg' ] && [ ! -e '$PFX.kestrel-new' ] && echo yes"
    check "wine: no .copies left in the folder" "" "ls -A '$PFX' | grep copies"
    check "wine: copies in place" "k32 k32-32 xy" "cat '$PFX/drive_c/windows/system32/kernel32.dll' '$PFX/drive_c/windows/syswow64/kernel32.dll' '$PFX/drive_c/Program Files/Common Files/x y.dll' | paste -s -d ' ' -"
    check "wine: no links into the bundle" "" "find '$PFX' -type l -lname '$T/kw/*'; find '$PFX' -type f -links +1"
    check "wine: user folder renamed" "tester" "ls '$PFX/drive_c/users'"
    check "wine: user name in the registry" '"USERNAME"="tester"' "grep USERNAME '$PFX/user.reg'"
    check "wine: registry paths follow the user folder" \
        "$(printf '%s\n' '"ProfileImagePath"="C:\\users\\tester"' '"Common Favorites"="C:\\users\\tester\\Favorites"' \
            '"TEMP"="C:\\users\\tester\\AppData\\Local\\Temp"' '"Personal"="C:\\users\\tester\\Documents"' \
            '"Other"="C:\\users\\username\\x"' '"Public"="C:\\users\\Public\\Documents"' \
            '"Personal"="C:\\users\\tester\\Documents"')" \
        "grep -h users '$PFX/system.reg' '$PFX/user.reg' '$PFX/userdef.reg'"
    check "wine: no registry path names the template's user" "0" "cat '$PFX'/*.reg | grep -c 'users.*user[^n]'"
    check "wine: drives" "../drive_c /" "readlink '$PFX/dosdevices/c:' '$PFX/dosdevices/z:' | paste -s -d ' ' -"
    check "wine: home folders linked" "$T/home/Documents $T/home/Downloads $T/home/Music $T/home/Pictures $T/home/Videos" \
        "for f in Documents Downloads Music Pictures Videos; do readlink '$PFX/drive_c/users/tester/'\$f; done | paste -s -d ' ' -"
    check "wine: Desktop stays the folder's own" "dir" "[ -d '$PFX/drive_c/users/tester/Desktop' ] && [ ! -L '$PFX/drive_c/users/tester/Desktop' ] && echo dir"
    check "wine: home folders exist" "Documents Downloads Music Pictures Videos" "ls '$T/home' | paste -s -d ' ' -"
    check "wine: no update by Wine itself" "0" "cat '$PFX/.update-timestamp'"
    check "wine: version files" "build-a 1 168" "echo \$(cat '$PFX/.kestrel-wine-build' '$PFX/.kestrel-settings-rev' '$PFX/.kestrel-dpi')"
    check "wine: DXVK in place" "dxvk64 dxvk32" "echo \$(cat '$PFX/drive_c/windows/system32/d3d9.dll' '$PFX/drive_c/windows/syswow64/d3d9.dll')"
    # (each line: the command, then the start's working folder, WINEPREFIX, WINEDLLOVERRIDES, DISPLAY)
    winpath=$(printf 'Z:%s' "$T/setup.exe" | tr / '\\')
    check "wine: DPI written once, then the installer" \
        "$(printf '%s\n' "regedit /S Z:TMP" "wineserver -w" \
            "$winpath|$T|$PFX|mscoree,mshtml=;d3d8,d3d9,d3d10core,d3d11,dxgi,d3d12,d3d12core=n,b|unset")" \
        "sed -e 's/^wine|\\(regedit \\/S Z:\\).*/\\1TMP/' -e 's/^wineserver|/wineserver /' -e 's/^wine|//' '$T/wine.log' | grep -v '^menu|'"
    check "wine: DPI 168 (1.75) for the desktop and the fonts" \
        "$(printf '%s\n' '[HKEY_CURRENT_USER\Control Panel\Desktop]' '"LogPixels"=dword:000000a8' \
            '[HKEY_CURRENT_USER\Software\Wine\Fonts]' '"LogPixels"=dword:000000a8')" "grep . '$T/wine.log.reg' | grep -v REGEDIT4"
    check "wine: installer is not in recent.tsv" "" "cat '$CONF/recent.tsv' 2>/dev/null"
    touch "$PFX/drive_c/marker"
    : > "$T/wine.log"
    checkrc "wine: second start" 0 "kwine installer '$T/setup.exe'"
    check "wine: second start sets up nothing" "yes|1" "{ [ -f '$PFX/drive_c/marker' ] && echo yes; grep -c '^wine|' '$T/wine.log'; } | paste -s -d '|' -"
    check "wine: the menu's watcher starts with the program and again after it, one sync after it" "watch|sync|watch" \
        "sleep 1; grep '^menu|' '$T/wine.log' | sed 's/^menu|//' | sort -r | paste -s -d '|' - | sed 's/^watch|watch|sync\$/watch|sync|watch/'"
    check "wine: msi through msiexec" "msiexec /i Z:/x.msi" \
        ": > '$T/wine.log'; echo x > '$T/x.msi'; kwine installer '$T/x.msi'; grep '^wine|' '$T/wine.log' | cut -d'|' -f2 | sed 's|Z:.*x.msi|Z:/x.msi|'"
    check "wine: an uninstaller gets its arguments" "Z:/setup.exe --uninstall /D=C:\\a b" \
        ": > '$T/wine.log'; kwine installer '$T/setup.exe' --uninstall '/D=C:\\a b'; grep '^wine|' '$T/wine.log' | cut -d'|' -f2 | sed 's|Z:.*setup.exe|Z:/setup.exe|'"
    # a program's uninstaller inside the Windows folder starts in C:\windows (its own folder stays free to delete); an
    # installer from elsewhere in its own folder
    mkdir -p "$PFX/drive_c/Program Files/App"; echo MZ > "$PFX/drive_c/Program Files/App/unins000.exe"
    check "wine: an uninstaller in the folder starts in C:\\windows" "C:\\Program Files\\App\\unins000.exe|$PFX/drive_c/windows" \
        ": > '$T/wine.log'; kwine installer '$PFX/drive_c/Program Files/App/unins000.exe'; grep '^wine|' '$T/wine.log' | cut -d'|' -f2,3"
    check "wine: an installer from elsewhere starts in its own folder" "$T" \
        ": > '$T/wine.log'; kwine installer '$T/setup.exe'; grep '^wine|' '$T/wine.log' | cut -d'|' -f3"
    rm -rf "$PFX/drive_c/Program Files/App"

    # versions: an update when the bundle's Wine build differs, the settings when their revision is behind
    check "wine: no update when the build matches" "no" "kfn needs_update && echo yes || echo no"
    echo build-b > "$T/kw/WINE_BUILD"
    check "wine: update when the build differs" "yes" "kfn needs_update && echo yes || echo no"
    : > "$T/wine.log"
    kwine installer "$T/setup.exe" >/dev/null 2>&1
    check "wine: update runs wineboot -u once" "wineboot -u|build-b|dxvk64" \
        "{ grep -c 'wine|wineboot -u|' '$T/wine.log' | sed 's/^1\$/wineboot -u/'; cat '$PFX/.kestrel-wine-build' '$PFX/drive_c/windows/system32/d3d9.dll'; } | paste -s -d '|' -"
    rm -f "$PFX/.kestrel-wine-build"
    check "wine: a folder without a build mark is updated" "yes" "kfn needs_update && echo yes || echo no"
    echo build-b > "$PFX/.kestrel-wine-build"
    check "wine: settings current" "no" "kfn settings_behind || echo no"
    printf 'REGEDIT4\n; kestrel-settings 2\n' > "$T/kw/share/kestrel-settings.reg"
    check "wine: settings behind" "2" "kfn settings_behind"
    : > "$T/wine.log"
    kwine installer "$T/setup.exe" >/dev/null 2>&1
    check "wine: settings imported once" "1|2" \
        "{ grep -c 'regedit /S Z:.*kestrel-settings.reg' '$T/wine.log'; cat '$PFX/.kestrel-settings-rev'; } | paste -s -d '|' -"
    rm -f "$PFX/.kestrel-settings-rev"
    check "wine: no revision mark is behind" "2" "kfn settings_behind"
    echo x > "$PFX/.kestrel-settings-rev"
    check "wine: a bad revision mark is behind" "2" "kfn settings_behind"
    echo 2 > "$PFX/.kestrel-settings-rev"
    # an installer's RunOnce entry is taken out of the registry and started once; one that comes back unchanged is dropped
    RO=$T/home/.local/share/kestrel/windows
    cp "$RO/system.reg" "$T/system.reg.keep" 2>/dev/null || :
    ro_line='"{ab}"="\"C:\\ProgramData\\x y.exe\" /burn.runonce"'
    printf '%s\n' '[RunOnce]' "$ro_line" '"other"="C:\\\\a.exe"' > "$RO/system.reg"
    check "wine: an installer's RunOnce entry is taken out" 'C:\ProgramData\x y.exe|0|1' \
        "kfn runonce_take; { cat '$RO/.kestrel-runonce-pending'; grep -c burn.runonce '$RO/system.reg'; grep -c other '$RO/system.reg'; } | paste -s -d '|' -"
    check "wine: a RunOnce entry taken but not started is kept" 'C:\ProgramData\x y.exe' \
        "kfn runonce_take; cat '$RO/.kestrel-runonce-pending'"
    rm -f "$RO/.kestrel-runonce-pending"
    printf '%s\n' "$ro_line" >> "$RO/system.reg"
    check "wine: a RunOnce entry that came back is dropped" '0|0' \
        "kfn runonce_take; { wc -c < '$RO/.kestrel-runonce-pending' | tr -d ' '; grep -c burn.runonce '$RO/system.reg'; } | paste -s -d '|' -"
    check "wine: no RunOnce entry, nothing kept" 'none' "kfn runonce_take; [ -e '$RO/.kestrel-runonce' ] || echo none"
    printf '%s\n' '"cd"="\"C:\\b.exe\" /burn.clean.room /burn.runonce"' >> "$RO/system.reg"
    check "wine: a RunOnce entry of another form stays in the registry" '1' "kfn runonce_take; grep -c clean.room '$RO/system.reg'"
    rm -f "$RO/system.reg"; [ ! -f "$T/system.reg.keep" ] || mv "$T/system.reg.keep" "$RO/system.reg"
    # the real settings file: REGEDIT4 first, its revision second, TEMP and TMP as expandable strings of the user's folder
    check "wine: settings file head" "REGEDIT4|; kestrel-settings 5" "head -n 2 '$GW/kestrel-settings.reg' | paste -s -d '|' -"
    check "wine: settings file temporary folder" '"TEMP" %USERPROFILE%\AppData\Local\Temp|"TMP" %USERPROFILE%\AppData\Local\Temp' \
        "python3 -I -c 'import sys
for l in open(sys.argv[1]):
    k, _, v = l.strip().partition(\"=hex(2):\")
    if v: print(k, bytes(int(b, 16) for b in v.split(\",\")).rstrip(b\"\\0\").decode())' '$GW/kestrel-settings.reg' | paste -s -d '|' -"

    # the desktop theme's look (kestrel-wine-theme, here a stub: `reg DPI` prints LOOK and the DPI, `msstyles DPI FILE`
    # writes FILE and a log line): written with the DPI's wait when it changes, once, the theme file before the registry, and
    # nothing when the theme helper fails or prints nothing
    cat > "$T/theme-stub" <<'EOF2'
#!/bin/sh
[ -z "${KW_TEST_LOOK_FAIL:-}" ] || exit 1
case $1 in
    reg) printf 'REGEDIT4\n; dpi %s\n\n[HKEY_CURRENT_USER\\Control Panel\\Colors]\n"ActiveTitle"="%s"\n' "$2" "$KW_TEST_LOOK" ;;
    msstyles) [ -z "${KW_TEST_THEME_FAIL:-}" ] || exit 1
        mkdir -p "${3%/*}" && echo "theme $2" > "$3" && echo "theme|$2|${3#"$HOME"/}" >> "$KW_TEST_LOG" ;;
    *) exit 2 ;;
esac
EOF2
    chmod 755 "$T/theme-stub"
    look() { : > "$T/wine.log"; rm -f "$T/wine.log.reg"
        KESTREL_WINE_THEME_CMD="$T/theme-stub" KW_TEST_LOOK=$1 kwine installer "$T/setup.exe" >/dev/null 2>&1; }
    look "1 2 3"
    check "wine: the theme's look written once, with the wait" \
        "1|1|$(printf '%s|' '; dpi 168' '[HKEY_CURRENT_USER\Control Panel\Colors]' '"ActiveTitle"="1 2 3"')" \
        "{ grep -c 'regedit /S' '$T/wine.log'; grep -c '^wineserver|-w' '$T/wine.log'; grep . '$T/wine.log.reg' | grep -v REGEDIT4; } | paste -s -d '|' - | sed 's/\$/|/'"
    check "wine: the theme file written into the folder before the registry, for the DPI" \
        "theme|168|.local/share/kestrel/windows/drive_c/windows/resources/themes/kestrel/kestrel.msstyles|regedit" \
        "grep -E '^theme|regedit' '$T/wine.log' | sed 's/^wine|regedit.*/regedit/' | paste -s -d '|' -"
    check "wine: the look's mark" "16" "tr -d '\n' < '$PFX/.kestrel-look' | wc -c | tr -d ' '"
    look "1 2 3"
    check "wine: the same look is not written again" "0|0" "{ grep -c 'regedit /S' '$T/wine.log'; grep -c '^theme' '$T/wine.log'; } | paste -s -d '|' -"
    rm "$PFX/drive_c/windows/resources/themes/kestrel/kestrel.msstyles"
    look "1 2 3"
    check "wine: a missing theme file is written again" "1|1" "{ grep -c 'regedit /S' '$T/wine.log'; grep -c '^theme' '$T/wine.log'; } | paste -s -d '|' -"
    look_before=$(cat "$PFX/.kestrel-look")
    KW_TEST_THEME_FAIL=1 look "1 2 4"
    check "wine: a theme file that cannot be written writes no look, and the program starts" "0|1|same" \
        "{ grep -c 'regedit /S' '$T/wine.log'; grep -c 'setup.exe' '$T/wine.log'; [ \"\$(cat '$PFX/.kestrel-look')\" = '$look_before' ] && echo same; } | paste -s -d '|' -"
    look "4 5 6"
    check "wine: a changed look is written, the DPI not again" "1|\"ActiveTitle\"=\"4 5 6\"|0" \
        "{ grep -c 'regedit /S' '$T/wine.log'; grep ActiveTitle '$T/wine.log.reg'; grep -c LogPixels '$T/wine.log.reg'; } | paste -s -d '|' -"
    KW_TEST_LOOK_FAIL=1 look "7 8 9"
    check "wine: a failing theme helper writes nothing and the program starts" "0|1" \
        "{ grep -c 'regedit /S' '$T/wine.log'; grep -c 'setup.exe' '$T/wine.log'; } | paste -s -d '|' -"
    echo 2.5 > "$T/scale"
    look "4 5 6"
    check "wine: a changed DPI writes the DPI and the look made for it" "1|1|theme|240|240" \
        "{ grep -c LogPixels'\"=dword:000000f0' '$T/wine.log.reg' | sed 's/^2\$/1/'; grep -c ActiveTitle '$T/wine.log.reg'; grep '^theme' '$T/wine.log' | cut -d'|' -f1,2; cat '$PFX/.kestrel-dpi'; } | paste -s -d '|' -"
    echo 1.75 > "$T/scale"
    look "4 5 6"
    # the real module (guest/tools/lib/kestrel-gtk-theme.py, copied into the bundle's share/): its own checks, and the registry
    # text it makes for a dark theme read from a theme folder
    check "wine: theme helper self-test" "selftest ok" "python3 -I '$repo/guest/tools/lib/kestrel-gtk-theme.py' --selftest"
    mkdir -p "$T/themes/themes/Test-dark/gtk-3.0"
    printf '@define-color theme_bg_color #3b3e3f;\n@define-color theme_fg_color #eeeeec;\n@define-color wm_bg shade(@theme_bg_color, 0.8);\n' \
        > "$T/themes/themes/Test-dark/gtk-3.0/gtk.css"
    mkdir -p "$T/themehome/.config/gtk-3.0"
    printf '[Settings]\ngtk-theme-name=Test-dark\ngtk-font-name=Test Sans 11\n' > "$T/themehome/.config/gtk-3.0/settings.ini"
    check "wine: theme helper reads the theme folder" \
        '"ActiveTitle"="48 49 50"|"TitleText"="238 238 236"|"CaptionHeight"="-720"|"CaptionWidth"="-720"' \
        "env -i PATH=/nonexistent HOME='$T/themehome' XDG_DATA_DIRS='$T/themes' XDG_CONFIG_DIRS=/nonexistent KESTREL_THEME_FILE=/nonexistent \
            '$(command -v python3)' -I '$repo/guest/tools/lib/kestrel-gtk-theme.py' reg | grep -E '^\"(ActiveTitle|TitleText|CaptionHeight|CaptionWidth)\"' | paste -s -d '|' -"

    # Kestrel's Windows theme (guest/windows/kestrel-wine-theme, with the module above): its own checks (the theme file's
    # resources, images and INI, light and dark), and what it makes for the dark theme of the theme folder
    tenv="env -i PATH=/nonexistent HOME='$T/themehome' XDG_DATA_DIRS='$T/themes' XDG_CONFIG_DIRS=/nonexistent \
        KESTREL_THEME_FILE=/nonexistent KESTREL_GTK_THEME='$repo/guest/tools/lib/kestrel-gtk-theme.py' '$(command -v python3)' -I"
    check "wine: Windows theme self-test" "selftest ok" "$tenv '$GW/kestrel-wine-theme' --selftest"
    check "wine: Windows theme from the theme folder (dark colours, then the light variant: Adwaita)" \
        '"DllName"="C:\\windows\\resources\\themes\\kestrel\\kestrel.msstyles"|"AppsUseLightTheme"=dword:00000000|"ButtonFace"="59 62 63"|"ButtonFace"="246 245 244"|"CaptionHeight"="-510"|"CaptionWidth"="-600"' \
        "$tenv '$GW/kestrel-wine-theme' reg 240 | grep -E '^\"(DllName|AppsUseLightTheme|ButtonFace|CaptionHeight|CaptionWidth)\"' | paste -s -d '|' -"
    check "wine: Windows theme file written" "MZ|PE" \
        "$tenv '$GW/kestrel-wine-theme' msstyles 240 '$T/theme/k.msstyles' && { head -c 2 '$T/theme/k.msstyles'; echo; dd if='$T/theme/k.msstyles' bs=1 skip=64 count=2 2>/dev/null; echo; } | paste -s -d '|' -"
    checkrc "wine: Windows theme refuses a bad DPI" 2 "$tenv '$GW/kestrel-wine-theme' reg 12"

    # .NET Framework programs (kestrel-wine-dotnet, here a stub: every .exe named net*.exe is one; fetch fails
    # with KW_TEST_FETCH=fail, unpack makes the runtime's file): asked before the first one starts, added once, then started with Wine's mscoree
    check "wine: .NET helper self-test" "selftest ok" "python3 -I '$GW/kestrel-wine-dotnet' --selftest"
    cat > "$T/dotnet" <<'EOF'
#!/bin/sh
case $1 in
    version) echo 9.9 ;;
    check) case $2 in */net*.exe) exit 0 ;; esac; exit 1 ;;
    fetch) l=free; flock -n "$HOME/.config/kestrel/windows/lock" true || l=held
        printf 'fetch|%s|lock %s\n' "${3#"$HOME"/}" "$l" >> "$KW_TEST_LOG"; echo "50 Downloading"
        [ "${KW_TEST_FETCH:-}" != fail ] || { echo "The download stopped." >&2; exit 1; } ;;
    unpack) l=free; flock -n "$HOME/.config/kestrel/windows/lock" true || l=held; echo "unpack|lock $l" >> "$KW_TEST_LOG"
        mkdir -p "$2/drive_c/windows/mono/mono-2.0/bin"; : > "$2/drive_c/windows/mono/mono-2.0/bin/libmono-2.0-arm64.dll" ;;
esac
EOF
    chmod 755 "$T/dotnet"; echo MZ > "$T/netapp.exe"
    net() { : > "$T/wine.log"; KW_NO_UI='' KESTREL_WINE_NO_BANNER=1 KESTREL_WINE_DOTNET_CMD="$T/dotnet" kwine "$@" >/dev/null 2>&1; }
    # what a start did: the windows, the steps, and for Wine's programs their name and whether mscoree is off
    netlog() { grep -E '^(ui|fetch|unpack|wine)\|' "$T/wine.log" | grep -v '|regedit' | grep -v 'wine|reg query' |
        sed -E 's/^wine\|(rundll32 [^|]*|[^|]*\\([^|\\]*))\|.*\|(mscoree,)?mshtml=;.*/wine|\1|\3/; s/\|Z:[^|]*\\/|/' | paste -s -d '#' -; }
    net installer "$T/setup.exe"
    check "wine: another program is not asked about .NET" 'wine|setup.exe|mscoree,' netlog
    net installer "$T/netapp.exe"
    check "wine: .NET declined starts nothing" "ui|dotnet netapp.exe" netlog
    KW_TEST_DOTNET=0 KW_TEST_FETCH=fail net installer "$T/netapp.exe"
    check "wine: a failed .NET download says why, starts nothing" \
        "ui|dotnet netapp.exe#fetch|.cache/kestrel/dotnet|lock free#ui|progress Adding .NET support|50 Downloading#ui|dotnet-failed The download stopped." netlog
    check "wine: a failed .NET download leaves no mark" "" "ls -A '$PFX' | grep dotnet"
    KW_TEST_DOTNET=0 KW_TEST_FETCH=fail KW_TEST_AGAIN=1 net installer "$T/netapp.exe"
    check "wine: a failed .NET download tried again" "2" "grep -c '^fetch' '$T/wine.log'"
    KW_TEST_DOTNET=0 net installer "$T/netapp.exe"
    check "wine: .NET added, then the program starts with it" \
        "ui|dotnet netapp.exe#fetch|.cache/kestrel/dotnet|lock free#ui|progress Adding .NET support|50 Downloading#unpack|lock held#wine|rundll32 mscoree.dll,DllRegisterServer|#ui|progress Adding .NET support|90 Adding .NET to the Windows folder;100 Done (named)#wine|netapp.exe|" netlog
    check "wine: .NET's version noted" "9.9" "cat '$PFX/.kestrel-dotnet'"
    net installer "$T/netapp.exe"
    check "wine: .NET is asked for once" "wine|netapp.exe|" netlog
    rm "$PFX/.kestrel-dotnet"
    KW_TEST_DOTNET=0 KW_TEST_REG_GONE=1 net dotnet
    check "wine: .NET that did not register is a failure, without a mark" "ui|dotnet-failed Wine Mono could not be registered.|none|0" \
        "{ grep dotnet-failed '$T/wine.log'; [ -e '$PFX/.kestrel-dotnet' ] || echo none; grep -c 'wineserver|-k' '$T/wine.log'; } | paste -s -d '|' -"
    KW_TEST_DOTNET=0 net dotnet
    check "wine: .NET from Settings: files that are there are only registered" \
        "ui|dotnet#fetch|.cache/kestrel/dotnet|lock free#ui|progress Adding .NET support|50 Downloading#wine|rundll32 mscoree.dll,DllRegisterServer|#ui|progress Adding .NET support|90 Adding .NET to the Windows folder;100 Done (named)" netlog
    net dotnet
    check "wine: .NET from Settings when it is there does nothing" "" netlog
    rm -rf "$PFX/.kestrel-dotnet" "$PFX/drive_c/windows/mono"

    # a damaged folder: no start, the error (here on stderr: no display)
    mv "$PFX/system.reg" "$PFX/system.reg.away"
    : > "$T/wine.log"
    checkrc "wine: damaged folder exits 1" 1 "kwine installer '$T/setup.exe'"
    check "wine: damaged folder starts nothing" "0" "grep -c '^wine|' '$T/wine.log'"
    mv "$PFX/system.reg.away" "$PFX/system.reg"
    # a failing set-up leaves no half-made folder in place
    rm -rf "$T/home2"; mkdir -p "$T/home2"
    printf 'nope\tlib/wine/missing.dll\n' >> "$T/kw/template/.copies"
    checkrc "wine: failed set-up exits 1" 1 "KW_HOME='$T/home2' kwine installer '$T/setup.exe'"
    check "wine: failed set-up leaves no folder" "" "ls -A '$T/home2/.local/share/kestrel/windows' 2>/dev/null"
    fake_bundle "$T/kw"
    echo build-b > "$T/kw/WINE_BUILD"; printf 'REGEDIT4\n; kestrel-settings 2\n' > "$T/kw/share/kestrel-settings.reg"

    # the windows: progress while setting up, the error's three answers
    rm -rf "$T/home3"; mkdir -p "$T/home3"
    : > "$T/wine.log"
    KW_HOME=$T/home3 KW_NO_UI= kwine installer "$T/setup.exe" >/dev/null 2>&1
    check "wine: set-up shows progress" "ui|progress Setting up Windows apps|2 Setting up the Windows folder;20 Copying Windows files;80 Linking your folders;100 Done (named)" \
        "grep '^ui|' '$T/wine.log'"
    check "wine: the set-up window's mark is gone after it" "" "ls '$T/home3/.config/kestrel/windows/setup-ui' 2>/dev/null"
    check "wine: a ready folder shows nothing" "0" ": > '$T/wine.log'; KW_HOME='$T/home3' KW_NO_UI= kwine installer '$T/setup.exe'; grep -c '^ui|' '$T/wine.log'"
    P3=$T/home3/.local/share/kestrel/windows
    mv "$P3/system.reg" "$P3/system.reg.away"
    : > "$T/wine.log"
    checkrc "wine: error, Close" 1 "KW_HOME='$T/home3' KW_NO_UI= KW_TEST_ERR=1 kwine installer '$T/setup.exe'"
    check "wine: error, Close starts nothing" "ui|error" "cat '$T/wine.log'"
    : > "$T/wine.log"
    checkrc "wine: error, Try again, still damaged, Close" 1 "KW_HOME='$T/home3' KW_NO_UI= KW_TEST_ERR='0 1' kwine installer '$T/setup.exe'"
    check "wine: error twice" "2" "grep -c '^ui|error' '$T/wine.log'"
    : > "$T/wine.log"
    checkrc "wine: error, Delete all, set up again" 0 "KW_HOME='$T/home3' KW_NO_UI= KW_TEST_ERR=3 kwine installer '$T/setup.exe'"
    check "wine: Delete all ran, then a new folder and the start" "ui|error|manager|--delete-all|ui|progress|setup.exe" \
        "grep -o '^ui|error\\|^manager|--delete-all\\|^ui|progress\\|setup.exe' '$T/wine.log' | paste -s -d '|' -"
    check "wine: new folder" "yes" "[ -f '$P3/system.reg' ] && echo yes"

    # "Opening NAME...": for a start with windows, closed (its file removed) before the set-up window and at the end
    rm -rf "$T/home5"; mkdir -p "$T/home5"
    : > "$T/wine.log"; rm -f "$T/wine.log.banner" "$T/wine.log.atui"
    KW_HOME=$T/home5 KW_NO_UI= kwine installer "$T/setup.exe" >/dev/null 2>&1
    check "wine: the banner names the file" "setup.exe" "cut -d'|' -f1 '$T/wine.log.banner' | sort -u"
    check "wine: the banner is closed before the set-up window shows" "1" \
        "{ grep -c '^ui|progress' '$T/wine.log'; cat '$T/wine.log.atui' 2>/dev/null; } | paste -s -d '|' -"
    check "wine: the banner comes back after the set-up window, for the program's start" "2" "grep -c '^setup.exe|' '$T/wine.log.banner'"
    check "wine: the banner's files are gone at the end" "gone" "n=0; for f in \$(cut -d'|' -f2 '$T/wine.log.banner'); do [ ! -e \"\$f\" ] || n=1; done; [ \$n = 0 ] && echo gone"
    rm -f "$T/wine.log.banner"
    KW_HOME=$T/home5 KW_NO_UI= KESTREL_WINE_NO_BANNER=1 kwine installer "$T/setup.exe" >/dev/null 2>&1
    KW_HOME=$T/home5 kwine installer "$T/setup.exe" >/dev/null 2>&1
    check "wine: no banner when none is wanted, or without windows" "" "cat '$T/wine.log.banner' 2>/dev/null"

    # a set-up step that hangs is ended (Wine's processes too) and fails, so the error window follows
    : > "$T/wine.log"
    checkrc "wine: a hung step fails" 1 "(export KESTREL_WINE_STEP_WAIT=1 KW_TEST_HANG=regedit; kfn w_bounded regedit /S x)"
    check "wine: a hung step ends Wine" "1" "grep -c '^wineserver|-k' '$T/wine.log'"
    checkrc "wine: a step that ends is fine" 0 "(export KESTREL_WINE_STEP_WAIT=1; kfn w_bounded regedit /S x)"
    echo 1 > "$P3/.kestrel-settings-rev"
    : > "$T/wine.log"
    checkrc "wine: a hung settings import, error, Close" 1 \
        "(export KESTREL_WINE_STEP_WAIT=1 KW_TEST_HANG=regedit; KW_HOME='$T/home3' KW_NO_UI= KW_TEST_ERR=1 kwine installer '$T/setup.exe')"
    check "wine: a hung settings import shows the error and starts nothing" "ui|error|0" \
        "{ grep '^ui|error' '$T/wine.log'; grep -c 'setup.exe|' '$T/wine.log'; } | paste -s -d '|' -"
    echo 1 > "$P3/.kestrel-wine-build"
    : > "$T/wine.log"
    checkrc "wine: a hung folder update fails" 1 \
        "(export KESTREL_WINE_STEP_WAIT=1 KW_TEST_HANG=wineboot; KW_HOME='$T/home3' kwine installer '$T/setup.exe')"
    : > "$T/wine.log"
    checkrc "wine: the folder updated once Wine is well" 0 "KW_HOME='$T/home3' kwine installer '$T/setup.exe'"
    check "wine: the update runs without a display (Wine's own update box stays away)" "displays|wineboot -u|/nonexistent/kestrel-no-display|unset" \
        "grep '^displays|' '$T/wine.log'"

    # the lock: a start waits for another one at most the wait; with its own set-up window after 2 s, or none while the
    # holder shows one (its pid in setup-ui)
    C3=$T/home3/.config/kestrel/windows
    flock "$C3/lock" sleep 9 & lockpid=$!
    sleep 0.5
    : > "$T/wine.log"
    checkrc "wine: a lock held too long: no start" 1 \
        "(export KESTREL_WINE_LOCK_WAIT=3; KW_HOME='$T/home3' KW_NO_UI= kwine installer '$T/setup.exe')"
    check "wine: the wait shows the set-up window" "ui|progress Setting up Windows apps|5 Waiting for another start of a Windows program" \
        "grep '^ui|' '$T/wine.log'"
    echo "$lockpid" > "$C3/setup-ui"
    : > "$T/wine.log"
    checkrc "wine: a lock held too long while the holder shows its window: no start" 1 \
        "(export KESTREL_WINE_LOCK_WAIT=3; KW_HOME='$T/home3' KW_NO_UI= kwine installer '$T/setup.exe')"
    check "wine: no second set-up window while the holder shows one" "" "grep '^ui|' '$T/wine.log'"
    echo 2147483646 > "$C3/setup-ui"
    check "wine: a gone holder's window does not count" "no" "kfn sh -c '. \"\$0\"; CONF=$C3; holder_ui && echo yes || echo no' '$GW/kestrel-wine'"
    echo "$lockpid" > "$C3/setup-ui"
    check "wine: a live holder's window counts" "yes" "kfn sh -c '. \"\$0\"; CONF=$C3; holder_ui && echo yes' '$GW/kestrel-wine'"
    rm -f "$C3/setup-ui"
    checkrc "wine: a lock let go during the wait: the start goes on" 0 \
        "(export KESTREL_WINE_LOCK_WAIT=20; KW_HOME='$T/home3' kwine installer '$T/setup.exe')"
    wait "$lockpid" 2>/dev/null
    # without flock: a link holding the pid, taken in one step; a dead holder's link is taken over, a live one's is not
    mkdir -p "$CONF"
    rm -f "$CONF/lock.pid"
    check "wine: link lock taken" "yes|yes" "kfn sh -c '. \"\$0\"; paths; lock_link && [ \"\$(readlink \"\$CONF/lock.pid\")\" = \$\$ ] && echo yes; lock_drop; [ -L \"\$CONF/lock.pid\" ] || echo yes' '$GW/kestrel-wine' | paste -s -d '|' -"
    ln -s 2147483646 "$CONF/lock.pid"
    check "wine: a dead holder's link lock is taken over" "yes" "kfn lock_link && echo yes"
    rm -f "$CONF/lock.pid"; ln -s $$ "$CONF/lock.pid"
    checkrc "wine: a live holder's link lock is not" 1 "kfn lock_link"
    rm -f "$CONF/lock.pid"

    # what a Delete all that was cut off left is removed by the next set-up, never what its links name
    rm -rf "$T/home7"; mkdir -p "$T/home7/.local/share/kestrel/windows.kestrel-deleting/drive_c/ro" "$T/outside7"
    echo keep > "$T/outside7/f"
    ln -s "$T/outside7" "$T/home7/.local/share/kestrel/windows.kestrel-deleting/drive_c/out"
    echo x > "$T/home7/.local/share/kestrel/windows.kestrel-deleting/drive_c/ro/f"
    chmod 500 "$T/home7/.local/share/kestrel/windows.kestrel-deleting/drive_c/ro"
    checkrc "wine: set-up after a cut-off Delete all" 0 "KW_HOME='$T/home7' kwine installer '$T/setup.exe'"
    check "wine: the cut-off Delete all's folder gone, the link's target kept" "gone|keep|yes" \
        "{ [ -e '$T/home7/.local/share/kestrel/windows.kestrel-deleting' ] || echo gone; cat '$T/outside7/f'; [ -f '$T/home7/.local/share/kestrel/windows/system.reg' ] && echo yes; } | paste -s -d '|' -"

    # open: the question once per file, recent.tsv, run by id
    rm -rf "$T/home4"; mkdir -p "$T/home4/Games/My Game"
    C4=$T/home4/.config/kestrel/windows
    g="$T/home4/Games/My Game/Game.EXE"
    printf 'MZ game one' > "$g"
    : > "$T/wine.log"; rm -f "$T/wine.log.banner"
    checkrc "wine: open, Cancel" 0 "KW_HOME='$T/home4' KW_NO_UI= KW_TEST_ASK=1 kwine open '$g'"
    check "wine: Cancel shows no banner" "" "cat '$T/wine.log.banner' 2>/dev/null"
    check "wine: Cancel asks, starts and records nothing" "ui|ask $g|no folder|no asked" \
        "{ cat '$T/wine.log'; [ -e '$T/home4/.local/share/kestrel/windows' ] || echo no folder; [ -e '$C4/asked' ] || echo no asked; } | paste -s -d '|' -"
    : > "$T/wine.log"
    checkrc "wine: open, Run" 0 "KW_HOME='$T/home4' KW_NO_UI= KW_TEST_ASK=0 kwine open '$g'"
    check "wine: Run asks once more, then starts" "ui|ask $g|1" "{ grep '^ui|ask' '$T/wine.log'; grep -c 'Game.EXE|' '$T/wine.log'; } | paste -s -d '|' -"
    check "wine: after Run, the banner names the file" "Game.EXE" "cut -d'|' -f1 '$T/wine.log.banner' | sort -u"
    check "wine: Run is remembered" "$g${TAB}11${TAB}$(stat -c %Y "$g")${TAB}$(sha256sum < "$g" | cut -d' ' -f1)" "cat '$C4/asked'"
    : > "$T/wine.log"
    KW_HOME=$T/home4 KW_NO_UI= KW_TEST_ASK=1 kwine open "$g" >/dev/null 2>&1
    check "wine: the same file is not asked again" "0|1" "{ grep -c '^ui|ask' '$T/wine.log'; grep -c 'Game.EXE|' '$T/wine.log'; } | paste -s -d '|' -"
    winp=$(printf 'Z:%s' "$g" | tr / '\\')
    winkey=$(printf '%s' "$winp" | tr 'A-Z' 'a-z')
    h=$(printf '%s' "$winkey" | sha256sum | cut -c1-16)
    check "wine: started by its Windows path in its own folder" "$winp|$T/home4/Games/My Game" "grep 'Game.EXE|' '$T/wine.log' | cut -d'|' -f2,3"
    check "wine: recent.tsv line" "$h${TAB}$winkey${TAB}$winp${TAB}Game.EXE" "cat '$C4/recent.tsv'"
    for what in byte mtime copy; do
        cp -p "$g" "$T/g.keep"
        f=$g
        case $what in
            byte) printf 'MZ game two' > "$g"; touch -r "$T/g.keep" "$g" ;;
            mtime) touch -d '2001-01-01' "$g" ;;
            copy) f="$T/home4/Games/My Game/Copy.exe"; cp -p "$g" "$f" ;;
        esac
        : > "$T/wine.log"
        KW_HOME=$T/home4 KW_NO_UI= KW_TEST_ASK=1 kwine open "$f" >/dev/null 2>&1
        check "wine: asked again after a changed $what" "1|0" "{ grep -c '^ui|ask' '$T/wine.log'; grep -c 'xe|' '$T/wine.log'; } | paste -s -d '|' -"
        cp -p "$T/g.keep" "$g"
    done
    big=$T/home4/big.exe
    head -c 1048576 /dev/zero > "$big"; printf 'tail one' >> "$big"
    touch -d '2020-02-02' "$big"
    KW_HOME=$T/home4 KW_NO_UI= KW_TEST_ASK=0 kwine open "$big" >/dev/null 2>&1
    printf 'tail two' | dd of="$big" bs=1 seek=1048576 conv=notrunc 2>/dev/null
    touch -d '2020-02-02' "$big"
    : > "$T/wine.log"
    KW_HOME=$T/home4 KW_NO_UI= KW_TEST_ASK=1 kwine open "$big" >/dev/null 2>&1
    check "wine: a change after the first MiB is the same file" "0" "grep -c '^ui|ask' '$T/wine.log'"
    : > "$T/wine.log"
    KW_HOME=$T/home4 KW_NO_UI= KW_TEST_ASK=1 kwine open "$T/home4/Games/My Game/../My Game/Game.EXE" >/dev/null 2>&1
    check "wine: the same file by another path is the same file" "0" "grep -c '^ui|ask' '$T/wine.log'"
    : > "$T/wine.log"; rm -f "$T/wine.log.banner"
    KW_HOME=$T/home4 KW_NO_UI= kwine run "$h" -x "a b" >/dev/null 2>&1
    check "wine: run's banner names the program (recent.tsv's file name)" "Game.EXE" "cut -d'|' -f1 '$T/wine.log.banner'"
    check "wine: run by id never asks, passes the arguments" "0|$winp -x a b" \
        "{ grep -c '^ui|ask' '$T/wine.log'; grep 'Game.EXE' '$T/wine.log' | cut -d'|' -f2; } | paste -s -d '|' -"
    : > "$T/wine.log"
    KW_HOME=$T/home4 KW_NO_UI= KW_TEST_ASK=1 kwine installer "$T/home4/Games/My Game/Copy.exe" >/dev/null 2>&1
    check "wine: installer never asks" "0|1" "{ grep -c '^ui|ask' '$T/wine.log'; grep -c 'Copy.exe|' '$T/wine.log'; } | paste -s -d '|' -"
    checkrc "wine: run of an unknown id" 1 "KW_HOME='$T/home4' kwine run 0123456789abcdef"
    checkrc "wine: run of a bad id" 1 "KW_HOME='$T/home4' kwine run '../x'"
    sleep 1
    check "wine: the menu is synced after each start, then watched" "menu|sync|menu|watch" \
        "grep '^menu|' '$T/wine.log' | tail -n 2 | paste -s -d '|' -"
    # an installed program: started by its exact path with the shortcut's arguments first
    P4=$T/home4/.local/share/kestrel/windows
    mkdir -p "$P4/drive_c/Program Files/App 100%"
    printf '%s\t%s\t%s\t%s\t%s\t%s\n' fedcba9876543210 'c:\program files\app 100%\app.exe' \
        'C:\Program Files\App 100%\App.exe' '-open "C:\My Files\a b.txt" -q' App app > "$C4/programs.tsv"
    : > "$T/wine.log"
    KW_HOME=$T/home4 kwine run fedcba9876543210 extra >/dev/null 2>&1
    check "wine: run an installed program" 'C:\Program Files\App 100%\App.exe -open C:\My Files\a b.txt -q extra|'"$P4/drive_c/Program Files/App 100%" \
        "grep 'App.exe' '$T/wine.log' | cut -d'|' -f2,3"
    # an installed program's path is never listed as opened from a file
    printf 'MZ' > "$P4/drive_c/Program Files/App 100%/App.exe"
    KW_HOME=$T/home4 KW_NO_UI= KW_TEST_ASK=0 kwine open "$P4/drive_c/Program Files/App 100%/App.exe" >/dev/null 2>&1
    check "wine: an installed program is not recent" "0" "grep -c 'app.exe' '$C4/recent.tsv'"
    # newest first, at most 30
    for i in $(seq 1 32); do
        printf 'MZ%s' "$i" > "$T/home4/p$i.exe"
        KW_HOME=$T/home4 KW_NO_UI= KW_TEST_ASK=0 kwine open "$T/home4/p$i.exe" >/dev/null 2>&1
    done
    check "wine: recent keeps 30, newest first" "30|p32.exe|p3.exe" \
        "{ wc -l < '$C4/recent.tsv' | tr -d ' '; head -n 1 '$C4/recent.tsv' | cut -f4; tail -n 1 '$C4/recent.tsv' | cut -f4; } | paste -s -d '|' -"
    KW_HOME=$T/home4 KW_NO_UI= KW_TEST_ASK=0 kwine open "$T/home4/p5.exe" >/dev/null 2>&1
    check "wine: a program opened again moves to the top, once" "p5.exe|1" \
        "{ head -n 1 '$C4/recent.tsv' | cut -f4; grep -c 'p5.exe' '$C4/recent.tsv'; } | paste -s -d '|' -"
    for i in $(seq 1 505); do printf '/x/%s\t1\t1\tab\n' "$i"; done > "$C4/asked"
    KW_HOME=$T/home4 KW_NO_UI= KW_TEST_ASK=0 kwine open "$T/home4/p6.exe" >/dev/null 2>&1
    check "wine: asked keeps the newest 500" "500|/x/7|$T/home4/p6.exe" \
        "{ wc -l < '$C4/asked' | tr -d ' '; head -n 1 '$C4/asked' | cut -f1; tail -n 1 '$C4/asked' | cut -f1; } | paste -s -d '|' -"

    # the size of Windows programs: DPI from the scale or the setting
    rm -rf "$T/home5"; mkdir -p "$T/home5/.config/kestrel/windows"
    sz() { KW_HOME=$T/home5 kfn2 wanted_dpi; }
    kfn2() { env HOME="$T/home5" KESTREL_WINE_TEST=1 KESTREL_WINDOWS_ROOT="$T/kw" KESTREL_SCALE_FILE="$T/scale" KESTREL_WINE_LIB=1 \
        sh -c '. "$1"; shift; paths || exit 1; "$@"' sh "$GW/kestrel-wine" "$@"; }
    want=
    for s in 1 1.25 1.5 1.75 2 2.25 2.5 2.75 3; do
        echo "$s" > "$T/scale"; want="$want $(XDG_CURRENT_DESKTOP=XFCE sz)"
    done
    check "wine: DPI for every 25% step" " 96 120 144 168 192 216 240 264 288" "echo '$want'"
    printf '1.75\nnoise\n' > "$T/scale"
    check "wine: the scale file's first line" "168" "XDG_CURRENT_DESKTOP=XFCE sz"
    for bad in 0.5 4.5 abc '' -2; do
        printf '%s\n' "$bad" > "$T/scale"
        check "wine: scale '$bad' gives 100%" "96" "XDG_CURRENT_DESKTOP=XFCE sz"
    done
    rm -f "$T/scale"
    check "wine: no scale file gives 100%" "96" "XDG_CURRENT_DESKTOP=XFCE sz"
    echo 2.5 > "$T/scale"
    printf 'size\t150\n' > "$T/home5/.config/kestrel/windows/settings"
    check "wine: a fixed size wins over the scale" "144" "XDG_CURRENT_DESKTOP=XFCE sz"
    printf 'size follow\n' > "$T/home5/.config/kestrel/windows/settings"
    check "wine: follow" "240" "XDG_CURRENT_DESKTOP=XFCE sz"
    printf 'size 130\n' > "$T/home5/.config/kestrel/windows/settings"
    check "wine: a size off the 25% steps follows" "240" "XDG_CURRENT_DESKTOP=XFCE sz"
    rm -f "$T/home5/.config/kestrel/windows/settings"
    # KDE: kscreen-doctor -j as KDE Plasma 6.3 (Debian 13) prints it in a Kestrel session at 175%
    cat > "$T/kscreen.json" <<'EOF'
{
    "features": 255,
    "outputs": [
        {
            "clones": [
            ],
            "connected": true,
            "currentModeId": "1",
            "enabled": true,
            "followPreferredMode": false,
            "icon": "",
            "id": 1,
            "modes": [
                {
                    "id": "1",
                    "name": "2959x1848@120",
                    "refreshRate": 120,
                    "size": {
                        "height": 1848,
                        "width": 2959
                    }
                }
            ],
            "name": "WL-0",
            "pos": {
                "x": 0,
                "y": 0
            },
            "preferredModes": [
            ],
            "priority": 1,
            "replicationSource": 0,
            "rotation": 1,
            "scale": 1.75,
            "size": {
                "height": 1848,
                "width": 2959
            },
            "sizeMM": {
                "height": -1,
                "width": -1
            },
            "type": 0
        }
    ],
    "screen": {
        "currentSize": {
            "height": 1056,
            "width": 1691
        },
        "id": 0,
        "maxActiveOutputsCount": 1,
        "maxSize": {
            "height": 64000,
            "width": 64000
        },
        "minSize": {
            "height": 0,
            "width": 0
        }
    },
    "tabletModeAvailable": false,
    "tabletModeEngaged": false
}
EOF
    check "wine: KDE scale of the enabled output" "1.75" "kfn2 scale_kde < '$T/kscreen.json'"
    # the same reply with a disabled output first (its scale is not the one wanted)
    sed 's/^    "outputs": \[$/    "outputs": [ { "enabled": false, "id": 9, "scale": 1 },/' "$T/kscreen.json" > "$T/kscreen2.json"
    check "wine: KDE skips a disabled output" "1.75" "kfn2 scale_kde < '$T/kscreen2.json'"
    check "wine: KDE scale without Python" "1" "printf '%s' '{\"outputs\":[{\"scale\":1,\"enabled\":true}]}' | PATH=/nonexistent:/usr/bin:/bin kfn2 scale_kde"
    # GNOME: Mutter's GetCurrentState reply as GNOME 49 (Fedora 45) gives it in a Kestrel session at 175%
    gnome="(uint32 3, [(('Meta-0', 'MetaVendor', 'Virtual remote monitor', '0x000001'), [('2959x1848@0.000', 2959, 1848, 0.0, 1.75, [1.0, 2.75, 3.6666667461395264], {'is-current': <true>, 'is-preferred': <true>})], {'is-builtin': <false>, 'display-name': <'MetaVendor'>, 'is-for-lease': <false>, 'color-mode': <uint32 0>, 'supported-color-modes': <[uint32 0]>, 'rgb-range': <uint32 1>})], [(0, 0, 1.75, uint32 0, true, [('Meta-0', 'MetaVendor', 'Virtual remote monitor', '0x000001')], @a{sv} {})], {'layout-mode': <uint32 1>, 'supports-changing-layout-mode': <true>})"
    check "wine: GNOME scale of the primary logical monitor" "1.75" "printf '%s' \"$gnome\" | kfn2 scale_gnome"
    # the same reply with a second, non-primary logical monitor at 100% listed first
    gnome2=$(printf '%s' "$gnome" | sed "s/\], \[(0, 0, 1.75, /], [(2959, 0, 1.0, uint32 0, false, [], @a{sv} {}), (0, 0, 1.75, /")
    check "wine: GNOME primary among two" "1.75" "printf '%s' \"$gnome2\" | kfn2 scale_gnome"
    # KDE and GNOME through their tools (stand-ins on PATH); a tool that is missing, fails or names no scale: the scale file,
    # then 1
    mkdir -p "$T/sbin" "$T/sbin-none"
    for tl in kscreen-doctor gdbus; do printf '#!/bin/sh\n[ -z "$FAKE_TOOL_FAIL" ] || exit 1\ncat "$FAKE_TOOL_OUT"\n' > "$T/sbin/$tl"; chmod 755 "$T/sbin/$tl"; done
    printf '%s' "$gnome" > "$T/gnome.txt"
    for tl in sh awk head sed tr cat python3 env id; do ln -sf "$(command -v $tl)" "$T/sbin-none/$tl"; done
    tsz() { # PATH-DIR DESKTOP TOOL-OUTPUT [FAIL]
        env PATH="$1" XDG_CURRENT_DESKTOP="$2" FAKE_TOOL_OUT="$3" FAKE_TOOL_FAIL="${4:-}" HOME="$T/home5" KESTREL_WINE_TEST=1 \
            KESTREL_WINDOWS_ROOT="$T/kw" KESTREL_SCALE_FILE="$T/scale" KESTREL_WINE_LIB=1 \
            "$T/sbin-none/sh" -c '. "$1"; paths || exit 1; wanted_scale' sh "$GW/kestrel-wine"; }
    echo 2.5 > "$T/scale"
    check "wine: KDE from kscreen-doctor" "1.75" "tsz '$T/sbin:$T/sbin-none' KDE '$T/kscreen.json'"
    check "wine: GNOME from Mutter" "1.75" "tsz '$T/sbin:$T/sbin-none' GNOME '$T/gnome.txt'"
    check "wine: KDE without kscreen-doctor uses the scale file" "2.50" "tsz '$T/sbin-none' KDE '$T/kscreen.json'"
    check "wine: GNOME without gdbus uses the scale file" "2.50" "tsz '$T/sbin-none' GNOME '$T/gnome.txt'"
    check "wine: KDE tool failing uses the scale file" "2.50" "tsz '$T/sbin:$T/sbin-none' KDE '$T/kscreen.json' 1"
    check "wine: GNOME tool failing uses the scale file" "2.50" "tsz '$T/sbin:$T/sbin-none' GNOME '$T/gnome.txt' 1"
    echo '{"outputs": []}' > "$T/kscreen-none.json"
    check "wine: KDE tool naming no scale uses the scale file" "2.50" "tsz '$T/sbin:$T/sbin-none' KDE '$T/kscreen-none.json'"
    printf '{"outputs":[{"enabled":true,"scale":9}]}' > "$T/kscreen-big.json"
    check "wine: KDE scale out of range uses the scale file" "2.50" "tsz '$T/sbin:$T/sbin-none' KDE '$T/kscreen-big.json'"
    # KWin's own scale for X11 programs (kwinrc) comes first: KWin 6.8 names 1 for its screen at 175%
    mkdir -p "$T/sbin-kw"
    printf '#!/bin/sh\n[ "$*" = "--file kwinrc --group Xwayland --key Scale" ] && printf "%%s\\n" "$FAKE_KWIN_SCALE"\n' > "$T/sbin-kw/kreadconfig6"
    chmod 755 "$T/sbin-kw/kreadconfig6"
    echo '{"outputs":[{"enabled":true,"scale":1}]}' > "$T/kscreen-one.json"
    check "wine: KDE from KWin's X11 scale" "1.75" "FAKE_KWIN_SCALE=1.75 tsz '$T/sbin-kw:$T/sbin:$T/sbin-none' KDE '$T/kscreen-one.json'"
    check "wine: KDE at KWin's X11 scale 1" "1.00" "FAKE_KWIN_SCALE=1 tsz '$T/sbin-kw:$T/sbin:$T/sbin-none' KDE '$T/kscreen.json'"
    for bad in "" 0 junk; do
        check "wine: KDE with KWin's scale '$bad' uses kscreen-doctor" "1.75" "FAKE_KWIN_SCALE='$bad' tsz '$T/sbin-kw:$T/sbin:$T/sbin-none' KDE '$T/kscreen.json'"
    done
    check "wine: KDE with neither uses the scale file" "2.50" "FAKE_KWIN_SCALE= tsz '$T/sbin-kw:$T/sbin-none' KDE '$T/kscreen.json'"
    rm -f "$T/scale"
    check "wine: KDE without the tool or the scale file gives 1" "1.00" "tsz '$T/sbin-none' KDE '$T/kscreen.json'"
    check "wine: GNOME tool failing without the scale file gives 1" "1.00" "tsz '$T/sbin:$T/sbin-none' GNOME '$T/gnome.txt' 1"
    echo 2.5 > "$T/scale"

    # Size Enlarged: the registry value written once, deleted once, again after the folder is gone
    rm -rf "$T/home6"; mkdir -p "$T/home6"
    C6=$T/home6/.config/kestrel/windows P6=$T/home6/.local/share/kestrel/windows
    KW_HOME=$T/home6 kwine installer "$T/setup.exe" >/dev/null 2>&1
    mkdir -p "$P6/drive_c/Program Files/7-Zip"
    printf 'MZ' > "$P6/drive_c/Program Files/7-Zip/7zFM.exe"
    k7='c:\program files\7-zip\7zfm.exe'
    printf '%s\t%s\t%s\t%s\t%s\t%s\n' 0123456789abcdef "$k7" 'C:\Program Files\7-Zip\7zFM.exe' '' 7-Zip 7zfm > "$C6/programs.tsv"
    layer_calls() { grep -cF "reg $1 HKEY_CURRENT_USER\\Software\\Microsoft\\Windows NT\\CurrentVersion\\AppCompatFlags\\Layers /v $k7 " "$T/wine.log"; }
    : > "$T/wine.log"
    KW_HOME=$T/home6 kwine run 0123456789abcdef >/dev/null 2>&1
    check "wine: Automatic writes nothing" "0|0" "{ layer_calls add; layer_calls delete; } | paste -s -d '|' -"
    printf '%s\tenlarged\tdxvk\n' "$k7" > "$C6/options.tsv"
    : > "$T/wine.log"
    KW_HOME=$T/home6 kwine run 0123456789abcdef >/dev/null 2>&1
    check "wine: Enlarged writes the value by the full path" "1|$k7	DPIUNAWARE" "{ layer_calls add; cat '$P6/.kestrel-layers'; } | paste -s -d '|' -"
    check "wine: the value is ~ DPIUNAWARE" "1" "grep -c '/d ~ DPIUNAWARE /f' '$T/wine.log'"
    check "wine: never a name-only value" "0" "grep -c '/v 7zfm.exe' '$T/wine.log'"
    : > "$T/wine.log"
    KW_HOME=$T/home6 kwine run 0123456789abcdef >/dev/null 2>&1
    check "wine: Enlarged again writes nothing" "0|0" "{ layer_calls add; layer_calls delete; } | paste -s -d '|' -"
    printf '%s\tauto\tdxvk\n' "$k7" > "$C6/options.tsv"
    : > "$T/wine.log"
    KW_HOME=$T/home6 kwine run 0123456789abcdef >/dev/null 2>&1
    check "wine: back to Automatic deletes it once" "0|1|0" "{ layer_calls add; layer_calls delete; wc -c < '$P6/.kestrel-layers' | tr -d ' '; } | paste -s -d '|' -"
    : > "$T/wine.log"
    KW_HOME=$T/home6 kwine run 0123456789abcdef >/dev/null 2>&1
    check "wine: Automatic again changes nothing" "0|0" "{ layer_calls add; layer_calls delete; } | paste -s -d '|' -"
    printf '%s\tenlarged\tdxvk\n' "$k7" > "$C6/options.tsv"
    KW_HOME=$T/home6 kwine run 0123456789abcdef >/dev/null 2>&1
    rm -f "$P6/.kestrel-layers"
    : > "$T/wine.log"
    KW_HOME=$T/home6 kwine run 0123456789abcdef >/dev/null 2>&1
    check "wine: the list gone with the folder: written again" "1" "layer_calls add"
    # Size Game: "~ HIGHDPIAWARE" by the full path, the word kept beside it; a change of size rewrites the value once
    printf '%s\tgame\tdxvk\n' "$k7" > "$C6/options.tsv"
    : > "$T/wine.log"
    KW_HOME=$T/home6 kwine run 0123456789abcdef >/dev/null 2>&1
    check "wine: Game writes ~ HIGHDPIAWARE by the full path" "1|1|$k7	HIGHDPIAWARE" \
        "{ layer_calls add; grep -c '/d ~ HIGHDPIAWARE /f' '$T/wine.log'; cat '$P6/.kestrel-layers'; } | paste -s -d '|' -"
    : > "$T/wine.log"
    KW_HOME=$T/home6 kwine run 0123456789abcdef >/dev/null 2>&1
    check "wine: Game again writes nothing" "0|0" "{ layer_calls add; layer_calls delete; } | paste -s -d '|' -"
    printf '%s\tenlarged\tdxvk\n' "$k7" > "$C6/options.tsv"
    : > "$T/wine.log"
    KW_HOME=$T/home6 kwine run 0123456789abcdef >/dev/null 2>&1
    check "wine: Game to Enlarged rewrites the value once" "1|1|$k7	DPIUNAWARE" \
        "{ layer_calls add; grep -c '/d ~ DPIUNAWARE /f' '$T/wine.log'; cat '$P6/.kestrel-layers'; } | paste -s -d '|' -"
    printf '%s\n' "$k7" > "$P6/.kestrel-layers"
    : > "$T/wine.log"
    KW_HOME=$T/home6 kwine run 0123456789abcdef >/dev/null 2>&1
    check "wine: a list line without a word is Enlarged" "0|0" "{ layer_calls add; layer_calls delete; } | paste -s -d '|' -"
    printf '%s\tgame\tdxvk\n' "$k7" > "$C6/options.tsv"
    : > "$T/wine.log"
    KW_HOME=$T/home6 kwine run 0123456789abcdef >/dev/null 2>&1
    check "wine: from an old Enlarged line to Game" "1|$k7	HIGHDPIAWARE" "{ layer_calls add; cat '$P6/.kestrel-layers'; } | paste -s -d '|' -"
    printf '%s\tauto\tdxvk\n' "$k7" > "$C6/options.tsv"
    : > "$T/wine.log"
    KW_HOME=$T/home6 kwine run 0123456789abcdef >/dev/null 2>&1
    printf '%s\tgame\tdxvk\n' "$k7" > "$C6/options.tsv"
    KW_HOME=$T/home6 kwine run 0123456789abcdef >/dev/null 2>&1
    printf '%s\tauto\tdxvk\n' "$k7" > "$C6/options.tsv"
    : > "$T/wine.log"
    KW_HOME=$T/home6 KW_TEST_REG_DELETE=fail kwine run 0123456789abcdef >/dev/null 2>&1
    check "wine: a delete that fails keeps the line" "1|$k7	HIGHDPIAWARE" \
        "{ layer_calls delete; cat '$P6/.kestrel-layers'; } | paste -s -d '|' -"
    : > "$T/wine.log"
    KW_HOME=$T/home6 KW_TEST_REG_DELETE=fail KW_TEST_REG_GONE=1 kwine run 0123456789abcdef >/dev/null 2>&1
    check "wine: a value already missing counts as deleted" "1|0" \
        "{ layer_calls delete; wc -c < '$P6/.kestrel-layers' | tr -d ' '; } | paste -s -d '|' -"
    printf '%s\tgame\tdxvk\n' "$k7" > "$C6/options.tsv"
    KW_HOME=$T/home6 kwine run 0123456789abcdef >/dev/null 2>&1
    printf '%s\tauto\tdxvk\n' "$k7" > "$C6/options.tsv"
    : > "$T/wine.log"
    KW_HOME=$T/home6 kwine run 0123456789abcdef >/dev/null 2>&1
    check "wine: Game back to Automatic deletes it once" "0|1|0" "{ layer_calls add; layer_calls delete; wc -c < '$P6/.kestrel-layers' | tr -d ' '; } | paste -s -d '|' -"
    printf '%s\tenlarged\tdxvk\n' "$k7" > "$C6/options.tsv"
    KW_HOME=$T/home6 kwine run 0123456789abcdef >/dev/null 2>&1
    : > "$T/wine.log"
    KW_HOME=$T/home6 kwine run 0123456789abcdef >/dev/null 2>&1
    check "wine: no X11 display and no X11 values" "unset|0" \
        "{ grep '7zFM.exe|' '$T/wine.log' | tail -n 1 | cut -d'|' -f6; grep -c 'X11 Driver' '$T/wine.log'; } | paste -s -d '|' -"

    # per-start files (status, as the manager asks for it, removes the files of programs that ended): kept for a Wine
    # process of the folder and for a file in its first minute; gone for a pid that another program has now (a session
    # that ended left the file) and for a pid that no longer runs
    rd=$T/run/kestrel-windows
    rm -rf "$rd"; mkdir -p "$rd"
    cp "$(command -v sleep)" "$T/kw/wine/bin/kw-sleep"
    env WINEPREFIX="$T/home/.local/share/kestrel/windows" "$T/kw/wine/bin/kw-sleep" 30 & sf_wine=$!
    env WINEPREFIX="$T/elsewhere" "$T/kw/wine/bin/kw-sleep" 30 & sf_other=$!
    sleep 30 & sf_reused=$!
    sleep 30 & sf_young=$!
    for sf_p in $sf_wine $sf_other $sf_reused $sf_young 4194303; do echo 0123456789abcdef > "$rd/$sf_p"; done
    touch -d '2 minutes ago' "$rd/$sf_wine" "$rd/$sf_other" "$rd/$sf_reused" "$rd/4194303"
    kwine status >/dev/null 2>&1
    check "wine: per-start files of ended programs go" "$(printf '%s\n' "$sf_wine" "$sf_young" | sort | paste -s -d ' ' -)" \
        "ls '$rd' | sort | paste -s -d ' ' -"
    kill $sf_wine $sf_other $sf_reused $sf_young 2>/dev/null
    wait $sf_wine $sf_other $sf_reused $sf_young 2>/dev/null
    rm -rf "$rd" "$T/kw/wine/bin/kw-sleep"
}
# ---------------------------------------------------------------------------------------------------------------------
# apps: kestrel-windows-apps. Its model checks itself (--selftest: list, options round trip, labels, Restart to apply,
# uninstallers from registry text, running programs); here Delete all runs without a window (as the launcher's error path
# runs it) in a home whose Windows folder has links to the Linux home and out of it, with kestrel-wine replaced by a stub
# that writes down how it was called. A WINEPREFIX in the environment names a folder outside: it must be ignored.
apps_run() { # HOME ARG
    env HOME="$1" KESTREL_WINDOWS_APPS_TEST=1 KESTREL_WINE_CMD="$T/apps-wine" WINEPREFIX="$T/apps-outside/pfx" \
        python3 -I "$GW/kestrel-windows-apps" "$2"
}
test_apps() {
    check "apps: model self-test" "selftest ok" "python3 -I '$GW/kestrel-windows-apps' --selftest"
    # one list of Wine's background programs: kestrel-wine and the menu helper (and through it the manager) read the same
    svc_file=$(grep -v '^#' "$GW/wine-services.list" | LC_ALL=C sort | paste -s -d ' ' -)
    fake_bundle "$T/kw"
    check "apps: kestrel-wine's background programs are the list's" "$svc_file" \
        "kfn eval 'echo \"\$SERVICES\"' | tr ' ' '\n' | grep . | LC_ALL=C sort | paste -s -d ' ' -"
    check "apps: the menu helper's are the list's, in the sources and in a bundle" "$svc_file|$svc_file" \
        "python3 -I -B -c 'import importlib.machinery as m, sys
mod = m.SourceFileLoader(\"menu\", sys.argv[1]).load_module()
print(\" \".join(sorted(mod.SERVICES)))
print(\" \".join(sorted(mod.read_services(sys.argv[2]))))' '$GW/kestrel-windows-menu' '$T/kw/bin' | paste -s -d '|' -"
    # the manager splits an uninstaller's arguments as kestrel-wine splits a shortcut's
    for a in '/S' '--uninstall -s' '/D="C:\a b" "" x\\"y z" tail' 'a\\\\"b c" "d""e"'; do
        check "apps: arguments split alike [$a]" \
            "$(kfn split_args "$a" | paste -s -d '|' -)" \
            "python3 -I -B -c 'import importlib.machinery as m, sys
a = m.SourceFileLoader(\"a\", sys.argv[1]).load_module()
print(\"|\".join(a.windows_args(sys.argv[2])))' '$GW/kestrel-windows-apps' \"\$a\""
    done
    printf '#!/bin/sh\necho "$*" >> "%s/apps-wine.log"\n' "$T" > "$T/apps-wine"
    chmod 755 "$T/apps-wine"
    H=$T/apps-home O=$T/apps-outside
    rm -rf "$H" "$O"
    P=$H/.local/share/kestrel/windows C=$H/.config/kestrel/windows A=$H/.local/share/applications
    mkdir -p "$P/drive_c/users/tester" "$P/dosdevices" "$C" "$A/wine/Programs/Notepad++" "$H/Documents" "$O/dir/sub" "$O/pfx"
    echo keep > "$H/Documents/saved.txt"
    echo keep > "$O/file"
    echo keep > "$O/dir/sub/deep"
    echo keep > "$O/pfx/system.reg"
    # the links a Windows folder has (the drives, the home's folders), and some more: a folder and a file outside, a loop,
    # a dangling link; a folder without write permission; an interrupted set-up beside it
    ln -s ../drive_c "$P/dosdevices/c:"
    ln -s / "$P/dosdevices/z:"
    ln -s "$H/Documents" "$P/drive_c/users/tester/Documents"
    ln -s "$O/dir" "$P/drive_c/linkdir"
    ln -s "$O/file" "$P/drive_c/linkfile"
    ln -s loop "$P/drive_c/loop"
    ln -s "$O/none" "$P/drive_c/dangling"
    mkdir -p "$P/drive_c/ro/inner"
    echo x > "$P/drive_c/ro/inner/f"
    chmod 500 "$P/drive_c/ro/inner" "$P/drive_c/ro"
    mkdir -p "$P.kestrel-new/drive_c"
    ln -s "$O/dir" "$P.kestrel-new/drive_c/out"
    echo x > "$P/system.reg"
    echo 168 > "$P/.kestrel-dpi"
    echo 'c:\a.exe' > "$P/.kestrel-layers"
    for f in options.tsv asked programs.tsv recent.tsv; do echo x > "$C/$f"; done
    echo 'size 150' > "$C/settings"
    # menu entries: Kestrel's and an alias (go), Wine's of this folder (goes) and of another (stays), files that only
    # share a name with Kestrel's (stay)
    printf '[Desktop Entry]\nName=N\nExec=x\nX-Kestrel-Windows-Key=c:\\\\n.exe\n' > "$A/kestrel-windows-0123456789abcdef.desktop"
    printf '[Desktop Entry]\nName=N\nNoDisplay=true\nX-Kestrel-Windows-Alias=0123456789abcdef\n' > "$A/notepad++.desktop"
    printf '[Desktop Entry]\nName=Mine\nExec=env WINEPREFIX="%s" wine x.lnk\n' "$P" > "$A/wine/Programs/Notepad++/Notepad++.desktop"
    printf '[Desktop Entry]\nName=Other\nExec=env WINEPREFIX="%s/.wine" wine x.lnk\n' "$H" > "$A/wine/Programs/other.desktop"
    printf '[Desktop Entry]\nName=Foreign\nExec=foreign\n' > "$A/7zfm.desktop"
    printf '[Desktop Entry]\nName=Foreign\nExec=foreign\n' > "$A/kestrel-windows-ffffffffffffffff.desktop"
    : > "$T/apps-wine.log"
    checkrc "apps: Delete all exits 0" 0 "apps_run '$H' --delete-all"
    check "apps: Delete all stops the programs first" "stop" "cat '$T/apps-wine.log'"
    check "apps: the Windows folder and an interrupted set-up are gone" "" "ls -d '$P' '$P.kestrel-new' 2>/dev/null"
    check "apps: files behind links stay (Documents, outside)" "keep|keep|keep|keep" \
        "cat '$H/Documents/saved.txt' '$O/file' '$O/dir/sub/deep' '$O/pfx/system.reg' | paste -s -d '|' -"
    check "apps: the links' targets are folders still" "ok" "[ -d '$O/dir/sub' ] && [ -d '$H/Documents' ] && echo ok"
    check "apps: lists and options cleared, the size setting kept" "settings|size 150" \
        "{ ls -A '$C'; cat '$C/settings'; } | paste -s -d '|' -"
    check "apps: Kestrel's entries, the alias and this folder's Wine entries are gone; others stay" \
        "7zfm.desktop|kestrel-windows-ffffffffffffffff.desktop|wine|wine/Programs|wine/Programs/other.desktop" \
        "(cd '$A' && find . -mindepth 1 | sed 's#^\./##' | grep -v '^mimeinfo.cache$' | LC_ALL=C sort | paste -s -d '|' -)"
    checkrc "apps: Delete all again (nothing there) exits 0" 0 "apps_run '$H' --delete-all"
    # a Delete all cut off after its first step (the folder renamed): the next one finishes it, links' targets kept
    mkdir -p "$P.kestrel-deleting/drive_c/sub"
    echo x > "$P.kestrel-deleting/drive_c/sub/f"
    ln -s "$O/dir" "$P.kestrel-deleting/drive_c/out"
    chmod 500 "$P.kestrel-deleting/drive_c/sub"
    checkrc "apps: Delete all after one cut off exits 0" 0 "apps_run '$H' --delete-all"
    check "apps: what the cut-off Delete all left is gone, the link's target kept" "gone|keep" \
        "{ [ -e '$P.kestrel-deleting' ] || echo gone; cat '$O/dir/sub/deep'; } | paste -s -d '|' -"
    # a Delete all cut off before it ended leaves no Windows folder: renamed first
    mkdir -p "$P/drive_c" && echo x > "$P/system.reg"
    check "apps: the folder is renamed before anything is deleted" "rename" \
        "python3 -I -B -c 'import importlib.machinery as m, sys; sys.dont_write_bytecode = True
a = m.SourceFileLoader(\"a\", sys.argv[1]).load_module()
order = []
real_rename, real_tree = a.os.rename, a.delete_tree
a.os.rename = lambda x, y: (order.append(\"rename\"), real_rename(x, y))[1]
a.delete_tree = lambda r: (order.append(\"tree\" if a.os.path.lexists(r) else \"-\"), real_tree(r))[1]
a.stop_all = lambda *x: None
a.delete_all(a.menu.Places(sys.argv[2]))
print(order[0])' '$GW/kestrel-windows-apps' '$H' 2>&1 | tail -n 1"
    # a Windows folder that is itself a link: the link goes, never what it names
    mkdir -p "${P%/*}"
    ln -s "$O/pfx" "$P"
    checkrc "apps: a linked Windows folder exits 0" 0 "apps_run '$H' --delete-all"
    check "apps: a linked Windows folder: the link gone, its target kept" "gone|keep" \
        "{ [ -L '$P' ] || [ -e '$P' ] || echo gone; cat '$O/pfx/system.reg'; } | paste -s -d '|' -"
    # nothing is touched without a home
    checkrc "apps: no HOME exits 2" 2 "env -u HOME python3 -I '$GW/kestrel-windows-apps' --delete-all"
    checkrc "apps: HOME=/ exits 2" 2 "env HOME=/ python3 -I '$GW/kestrel-windows-apps' --delete-all"
    checkrc "apps: unknown argument" 2 "python3 -I '$GW/kestrel-windows-apps' --frobnicate"
    check "apps: nothing written beside the helpers" "" "ls -d '$GW/__pycache__/kestrel_windows_menu'* 2>/dev/null"
}
# ---------------------------------------------------------------------------------------------------------------------
# menu: kestrel-windows-menu, kestrel-windows-setup's model, kestrel-launchd's TryExec rule (their own file)
. "$here/test-windows-menu.sh"
# offer: the guest tools' handler of Windows programs and packages (its own file)
. "$here/test-windows-offer.sh"
SECTIONS="wine apps menu offer"
[ $# -gt 0 ] || set -- $SECTIONS
for s in "$@"; do
    case " $SECTIONS " in *" $s "*) "test_$s" ;; *) echo "no section $s (sections: $SECTIONS)"; fail=1 ;; esac
done
[ "$fail" = 0 ] && echo "all passed"
exit "$fail"
