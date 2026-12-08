# Sourced by tools/test-windows.sh (section "menu"): the menu helper (guest/windows/kestrel-windows-menu) with Wine's own
# entries and shortcuts kept in tests/fixtures/windows/, the small windows' model (kestrel-windows-setup --selftest) and the
# TryExec rule and Exec handling of guest/session/bin/kestrel-launchd. Uses the runner's check, checkrc, T, GW, repo,
# fake_bundle and kwine.
#
# Fixtures: *.lnk are Start-menu shortcuts written by Wine (Notepad++ 8.9.9.1, 7-Zip 26.06 and its help file, one with
# arguments, one whose target has letters outside Windows-1252); *.desktop are the entries Wine's menu builder wrote for
# them, with the home folder renamed to /home/user. make-link.py writes small shortcuts for the cases no installer makes.

FX=$repo/tests/fixtures/windows
WP_SM='C:\ProgramData\Microsoft\Windows\Start Menu\Programs'

# a home with a Windows folder in $1: drive_c, dosdevices/c: and z:
menu_home() { # DIR
    rm -rf "$1"
    mkdir -p "$1/.local/share/kestrel/windows/drive_c/ProgramData/Microsoft/Windows/Start Menu/Programs" \
        "$1/.local/share/kestrel/windows/dosdevices" "$1/.local/share/applications/wine/Programs"
    ln -s ../drive_c "$1/.local/share/kestrel/windows/dosdevices/c:"
    ln -s / "$1/.local/share/kestrel/windows/dosdevices/z:"
}
# FILE under drive_c named by a C: path; content "exe"
menu_file() { # HOME WINPATH
    mf_p=$1/.local/share/kestrel/windows/drive_c/$(printf '%s' "${2#C:\\}" | tr '\\' /)
    mkdir -p "$(dirname "$mf_p")" && echo exe > "$mf_p"
}
# a fixture shortcut into the Start menu at WINPATH (C:\ProgramData\...\NAME.lnk)
menu_link() { # HOME FIXTURE WINPATH
    ml_p=$1/.local/share/kestrel/windows/drive_c/$(printf '%s' "${3#C:\\}" | tr '\\' /)
    mkdir -p "$(dirname "$ml_p")" && cp "$2" "$ml_p"
}
# a fixture entry of Wine's, its WINEPREFIX made this home's, at applications/wine/REL
menu_entry() { # HOME FIXTURE REL
    me_p=$1/.local/share/applications/wine/$3
    mkdir -p "$(dirname "$me_p")"
    sed "s#/home/user/#$1/#g" "$2" > "$me_p"
}
# an entry as Wine writes one (Exec through env and the shortcut's Windows path, each backslash written four times)
menu_wine_entry() { # HOME REL NAME LNK_WINPATH
    mw_p=$1/.local/share/applications/wine/$2
    mkdir -p "$(dirname "$mw_p")"
    mw_l=$(printf '%s' "$4" | sed 's/\\/\\\\\\\\/g')
    printf '[Desktop Entry]\nName=%s\nExec=env "WINEPREFIX=%s" wine "%s"\nType=Application\nStartupNotify=true\nIcon=1234_x.0\n' \
        "$3" "$1/.local/share/kestrel/windows" "$mw_l" > "$mw_p"
}
menu() { # HOME ARGS...: kestrel-windows-menu with that home
    mn_h=$1; shift
    env -u WINEPREFIX HOME="$mn_h" XDG_DATA_DIRS="$mn_h/xdg-data" python3 -I "$GW/kestrel-windows-menu" "$@"
}
# a value of a desktop file
dval() { sed -n "s/^$2=//p" "$1" | head -n 1; }
hash16() { printf '%s' "$1" | sha256sum | cut -c1-16; }

test_menu() {
    check "setup: model self-test" "selftest ok" "python3 -I '$GW/kestrel-windows-setup' --selftest"
    checkrc "setup: no mode" 2 "python3 -I '$GW/kestrel-windows-setup'"
    checkrc "setup: ask needs a file" 2 "python3 -I '$GW/kestrel-windows-setup' ask"
    checkrc "setup: ask without a display answers Cancel" 1 \
        "env -u DISPLAY -u WAYLAND_DISPLAY python3 -I '$GW/kestrel-windows-setup' ask /x.exe"
    checkrc "setup: progress without a display reads its input and ends well" 0 \
        "printf '10 a\n50 b\n' | env -u DISPLAY -u WAYLAND_DISPLAY python3 -I '$GW/kestrel-windows-setup' progress"

    # --- the shortcut reader on Wine's own shortcuts
    rl() { python3 -I "$GW/kestrel-windows-menu" read-link "$FX/$1" | sed -n "s/^$2$(printf '\t')//p"; }
    check "link: Notepad++ target" 'C:\Program Files\Notepad++\notepad++.exe' "rl npp.lnk target"
    check "link: Notepad++ working folder" 'C:\Program Files\Notepad++' "rl npp.lnk working"
    check "link: Notepad++ no arguments" '' "rl npp.lnk arguments"
    check "link: 7-Zip File Manager (x86)" 'C:\Program Files (x86)\7-Zip\7zFM.exe' "rl 7zfm.lnk target"
    check "link: 7-Zip help" 'C:\Program Files (x86)\7-Zip\7-zip.chm' "rl 7zip-help.lnk target"
    check "link: arguments" '-multiInst -nosession "C:\users\Public\a b%c.txt"' "rl npp-args.lnk arguments"
    check "link: letters outside Windows-1252 from the item id list" 'C:\Program Files\Tëst 日本\prögram.exe' "rl non-ascii.lnk target"
    # the item id list names the same path as the link info in every shortcut Wine wrote
    idl() { python3 -I -B -c 'import importlib.machinery as m, struct, sys
mod = m.SourceFileLoader("menu", sys.argv[1]).load_module()
d = open(sys.argv[2], "rb").read()
n = struct.unpack_from("<H", d, 76)[0]
print(mod.id_list_path(d[78:78 + n]))' "$GW/kestrel-windows-menu" "$FX/$1"; }
    for f in npp 7zfm 7zip-help npp-args non-ascii; do
        check "link: item id list of $f.lnk" "$(rl $f.lnk target)" "idl $f.lnk"
    done
    # --- and on written ones: UTF-16 path, item id list skipped, 8-bit only, relative path only, damaged files
    L=$T/links; rm -rf "$L"; mkdir -p "$L"
    mk() { python3 -I "$FX/make-link.py" "$@"; }
    mk "$L/w.lnk" 'C:\Program Files\日本 é\x.exe' --args '-a "b c"' --workdir 'C:\W' --icon 'C:\x.ico,0' --id-list
    check "link: UTF-16 path after an item id list" 'C:\Program Files\日本 é\x.exe|-a "b c"|C:\W|C:\x.ico,0' \
        "python3 -I '$GW/kestrel-windows-menu' read-link '$L/w.lnk' | cut -f2 | paste -s -d '|' -"
    mk "$L/a.lnk" 'C:\Program Files\Spiel ä\s.exe' --ansi --args 'x y'
    check "link: 8-bit path and strings" 'C:\Program Files\Spiel ä\s.exe|x y' \
        "python3 -I '$GW/kestrel-windows-menu' read-link '$L/a.lnk' | cut -f2 | sed -n '1,2p' | paste -s -d '|' -"
    mk "$L/r.lnk" 'C:\x.exe' --no-info --relative '..\App\r.exe'
    mk "$L/q.lnk" 'C:\Program Files\日本\q.exe' --ansi
    check "link: an 8-bit path that lost letters and no item id list" 'C:\Program Files\??\q.exe' \
        "python3 -I '$GW/kestrel-windows-menu' read-link '$L/q.lnk' | sed -n 's/^target\t//p'"
    check "link: no link info, no target" '' "python3 -I '$GW/kestrel-windows-menu' read-link '$L/r.lnk' | sed -n 's/^target\t//p'"
    for n in 20 76 80 100; do
        mk "$L/c$n.lnk" 'C:\Program Files\Some App\long-name.exe' --args abc --cut $n
        checkrc "link: cut at $n bytes is refused" 1 "python3 -I '$GW/kestrel-windows-menu' read-link '$L/c$n.lnk'"
    done
    printf 'not a link at all, but long enough to have a header of seventy six bytes or more in it.....\n' > "$L/t.lnk"
    checkrc "link: a text file is refused" 1 "python3 -I '$GW/kestrel-windows-menu' read-link '$L/t.lnk'"

    # --- sync: entries from Wine's entries
    H=$T/menu1; menu_home "$H"
    A=$H/.local/share/applications
    menu_file "$H" 'C:\Program Files\Notepad++\notepad++.exe'
    menu_file "$H" 'C:\Program Files (x86)\7-Zip\7zFM.exe'
    menu_file "$H" 'C:\Program Files (x86)\7-Zip\7-zip.chm'
    menu_file "$H" 'C:\Program Files\Tëst 日本\prögram.exe'
    menu_link "$H" "$FX/npp.lnk" "$WP_SM\\Notepad++.lnk"
    menu_link "$H" "$FX/7zfm.lnk" "$WP_SM\\7-Zip\\7-Zip File Manager.lnk"
    menu_link "$H" "$FX/7zip-help.lnk" "$WP_SM\\7-Zip\\7-Zip Help.lnk"
    menu_link "$H" "$FX/npp-args.lnk" "$WP_SM\\Kestrel Test\\Notepad++ with options.lnk"
    menu_link "$H" "$FX/non-ascii.lnk" "$WP_SM\\Kestrel Test\\Prögram 日本.lnk"
    menu_entry "$H" "$FX/npp.desktop" "Programs/Notepad++.desktop"
    menu_entry "$H" "$FX/7zfm.desktop" "Programs/7-Zip/7-Zip File Manager.desktop"
    menu_entry "$H" "$FX/7zip-help.desktop" "Programs/7-Zip/7-Zip Help.desktop"
    menu_entry "$H" "$FX/non-ascii.desktop" "Programs/Kestrel Test/Prögram 日本.desktop"
    # file associations as Wine writes them: this folder's (chm, txt), another folder's (msp, txt), one without a folder
    wext() { # EXT PREFIX
        printf '[Desktop Entry]\nType=Application\nName=X\nMimeType=application/x-wine-extension-%s;\nExec=env WINEPREFIX="%s" wine start /ProgIDOpen %sfile %%f\nNoDisplay=true\n' \
            "$1" "$2" "$1" > "$A/wine-extension-$1.desktop"
    }
    wext chm "$H/.local/share/kestrel/windows"
    wext txt "$H/.local/share/kestrel/windows"
    wext msp "$H/.wine"; mv "$A/wine-extension-msp.desktop" "$A/wine-extension-msp-other.desktop"
    wext txt "$H/.wine"; mv "$A/wine-extension-txt.desktop" "$A/wine-extension-txt-other.desktop"
    wext txt "$H/.local/share/kestrel/windows"
    printf '[Desktop Entry]\nType=Application\nName=X\nExec=x\n' > "$A/wine-extension-bad.desktop"
    mkdir -p "$H/.local/share/mime/packages"
    for e in chm txt msp; do echo '<mime-info/>' > "$H/.local/share/mime/packages/x-wine-extension-$e.xml"; done
    echo '<mime-info/>' > "$H/.local/share/mime/packages/other.xml"
    printf '[Desktop Entry]\nType=Application\nName=Mine\nExec=mine\n' > "$A/mine.desktop"
    menu "$H" sync 2> "$T/menu1.err"
    check "sync: exits 0" 0 "echo $?"
    kn=$(hash16 'c:\program files\notepad++\notepad++.exe'); k7=$(hash16 'c:\program files (x86)\7-zip\7zfm.exe')
    E=$A/kestrel-windows-$kn.desktop
    check "sync: Notepad++ entry" "Notepad++|7ABC_notepad++.0|/opt/kestrel-windows/bin/kestrel-wine run $kn|/opt/kestrel-windows/bin/kestrel-wine|X-Kestrel-Windows;|notepad++.exe" \
        "for k in Name Icon Exec TryExec Categories StartupWMClass; do dval '$E' \$k; done | paste -s -d '|' -"
    check "sync: the key in the entry" 'c:\\program files\\notepad++\\notepad++.exe' "dval '$E' X-Kestrel-Windows-Key"
    check "sync: 7-Zip File Manager entry" "7-Zip File Manager|2775_7zFM.0|7zfm.exe" \
        "for k in Name Icon StartupWMClass; do dval '$A/kestrel-windows-$k7.desktop' \$k; done | paste -s -d '|' -"
    kj=$(hash16 'c:\program files\tëst 日本\prögram.exe')
    check "sync: only these three entries" "$(printf '%s\n' kestrel-windows-$k7.desktop kestrel-windows-$kn.desktop kestrel-windows-$kj.desktop | sort | paste -s -d ' ' -)" \
        "cd '$A' && ls kestrel-windows-*.desktop | sort | paste -s -d ' ' -"
    check "sync: a target with letters outside Windows-1252" "Prögram 日本|prögram.exe|c:\\\\program files\\\\tëst 日本\\\\prögram.exe|/opt/kestrel-windows/bin/kestrel-wine run $kj" \
        "for k in Name StartupWMClass X-Kestrel-Windows-Key Exec; do dval '$A/kestrel-windows-$kj.desktop' \$k; done | paste -s -d '|' -"
    check "sync: its alias" "$kj" "dval '$A/prögram.exe.desktop' X-Kestrel-Windows-Alias"
    check "sync: programs.tsv" "$k7	c:\\program files (x86)\\7-zip\\7zfm.exe	C:\\Program Files (x86)\\7-Zip\\7zFM.exe		7-Zip File Manager	2775_7zFM.0
$kn	c:\\program files\\notepad++\\notepad++.exe	C:\\Program Files\\Notepad++\\notepad++.exe		Notepad++	7ABC_notepad++.0
$kj	c:\\program files\\tëst 日本\\prögram.exe	C:\\Program Files\\Tëst 日本\\prögram.exe		Prögram 日本	" \
        "cat '$H/.config/kestrel/windows/programs.tsv'"
    check "sync: Wine's entries hidden, kept" "true|true|true|true" \
        "for f in 'Notepad++' '7-Zip/7-Zip File Manager' '7-Zip/7-Zip Help' 'Kestrel Test/Prögram 日本'; do dval \"$A/wine/Programs/\$f.desktop\" NoDisplay; done | paste -s -d '|' -"
    check "sync: Wine's entry otherwise unchanged" "$(sed "s#/home/user/#$H/#g" "$FX/npp.desktop"; echo NoDisplay=true)" \
        "cat '$A/wine/Programs/Notepad++.desktop'"
    check "sync: aliases for XFCE's task list" "Notepad++|true|$kn|/opt/kestrel-windows/bin/kestrel-wine run $kn|7zfm.exe" \
        "{ dval '$A/notepad++.exe.desktop' Name; dval '$A/notepad++.exe.desktop' NoDisplay; dval '$A/notepad++.exe.desktop' X-Kestrel-Windows-Alias; dval '$A/notepad++.exe.desktop' Exec; dval '$A/7zfm.exe.desktop' StartupWMClass; } | paste -s -d '|' -"
    check "sync: an alias is in no menu" "" "dval '$A/notepad++.exe.desktop' Categories"
    check "sync: help link has no entry and no log line" "0" "grep -c 'Help' '$T/menu1.err'"
    check "sync: no log lines for these shortcuts" "0" "grep -c . '$T/menu1.err'"
    check "sync: this folder's file associations deleted; another folder's, a shared type and other files kept" \
        "no|no|no|yes|yes|yes|yes|yes|yes|yes" \
        "for f in applications/wine-extension-chm.desktop applications/wine-extension-txt.desktop mime/packages/x-wine-extension-chm.xml mime/packages/x-wine-extension-txt.xml applications/wine-extension-msp-other.desktop applications/wine-extension-txt-other.desktop mime/packages/x-wine-extension-msp.xml applications/wine-extension-bad.desktop mime/packages/other.xml applications/mine.desktop; do [ -e '$H/.local/share/'\$f ] && echo yes || echo no; done | paste -s -d '|' -"
    # Wine's menu files (as Wine 11 wrote them for Notepad++ and 7-Zip) are deleted; other files there, and a wine-*.menu
    # whose content is not Wine's kind, are kept
    MG=$H/.config/menus/applications-merged
    mkdir -p "$MG"
    cp "$FX/wine-menu-npp.menu" "$MG/wine-Programs-Notepad++.menu"
    cp "$FX/wine-menu-7zfm.menu" "$MG/wine-Programs-7-Zip-7-Zip File Manager.menu"
    sed 's#<Filename>wine-Programs-Notepad++.desktop#<Filename>mine.desktop#' "$FX/wine-menu-npp.menu" > "$MG/wine-other-entry.menu"
    sed 's#<Name>wine-Programs</Name>#<Name>Office</Name>#' "$FX/wine-menu-npp.menu" > "$MG/wine-other-folder.menu"
    sed 's#  </Menu>#  <Layout/></Menu>#' "$FX/wine-menu-npp.menu" > "$MG/wine-more.menu"
    cp "$FX/wine-menu-npp.menu" "$MG/mine.menu"
    # another Wine folder's entry named by a menu file (kept), an entry that is gone (deleted)
    printf '[Desktop Entry]\nName=Other\nExec=env WINEPREFIX="%s/.wine" wine x.lnk\n' "$H" > "$A/wine/Programs/other.desktop"
    sed 's#wine-Programs-Notepad++.desktop#wine-Programs-other.desktop#' "$FX/wine-menu-npp.menu" > "$MG/wine-Programs-other.menu"
    sed 's#wine-Programs-Notepad++.desktop#wine-Programs-gone.desktop#' "$FX/wine-menu-npp.menu" > "$MG/wine-Programs-gone.menu"
    cp "$FX/wine-menu-npp.menu" "$T/wine-target.menu"; ln -sf "$T/wine-target.menu" "$MG/wine-link.menu"
    menu "$H" sync 2>/dev/null
    check "sync: this folder's Wine menu files deleted, others kept" "mine.menu wine-link.menu wine-more.menu wine-other-entry.menu wine-other-folder.menu wine-Programs-other.menu" \
        "cd '$MG' && ls | sort | paste -s -d ' ' -"
    check "sync: a linked menu file's target kept" "yes" "[ -f '$T/wine-target.menu' ] && echo yes"
    # .desktop files Wine wrote into the Windows Desktop folder: deleted when the shortcut they stand for is gone (the Public
    # one their Exec names, else the .lnk of the same name beside them); a Wine file whose shortcut is there, another Wine
    # folder's and a file that is not Wine's kind are kept
    DK=$H/.local/share/kestrel/windows/drive_c/users/tester/Desktop
    PD=$H/.local/share/kestrel/windows/drive_c/users/Public/Desktop
    mkdir -p "$DK" "$PD"
    wd() { # FILE PREFIX EXEC-ARG [EXTRA-LINE]
        printf '[Desktop Entry]\nName=%s\nExec=env "WINEPREFIX=%s" wine "%s"\nType=Application\nStartupNotify=true\nIcon=1_a.0\nStartupWMClass=a.exe\n%s' \
            "$(basename "$1" .desktop)" "$2" "$3" "${4:-}" > "$1"; }
    WPX=$H/.local/share/kestrel/windows
    wd "$DK/Gone.desktop" "$WPX" 'C:\\\\users\\\\Public\\\\Desktop\\\\Gone.lnk'
    wd "$DK/Kept.desktop" "$WPX" 'C:\\\\users\\\\Public\\\\Desktop\\\\Kept.lnk'; echo lnk > "$PD/Kept.lnk"
    wd "$DK/UserGone.desktop" "$WPX" 'C:\\\\Program Files\\\\A\\\\a.exe'
    wd "$DK/UserKept.desktop" "$WPX" 'C:\\\\Program Files\\\\A\\\\a.exe'; echo lnk > "$DK/UserKept.lnk"
    wd "$DK/Other.desktop" "$H/.wine" 'C:\\\\users\\\\Public\\\\Desktop\\\\Other.lnk'
    wd "$DK/Mine.desktop" "$WPX" 'C:\\\\users\\\\Public\\\\Desktop\\\\Mine.lnk' 'X-Mine=1\n'
    menu "$H" sync 2>/dev/null
    check "sync: Wine's Desktop files whose shortcut is gone deleted, the others kept" \
        "Kept.desktop Mine.desktop Other.desktop UserKept.desktop UserKept.lnk" "cd '$DK' && ls | sort | paste -s -d ' ' -"
    check "sync: Public's shortcut untouched" "Kept.lnk" "ls '$PD'"
    rm -rf "$DK" "$PD"
    rm -f "$A/wine/Programs/other.desktop"
    rm -rf "$H/.config/menus"; rm -f "$T/wine-target.menu"
    menu "$H" sync 2>/dev/null
    check "sync: no menus folder is fine" "0" "menu '$H' sync >/dev/null 2>&1; echo \$?"
    before=$(cd "$A" && ls -l --time-style=+%s.%N kestrel-windows-*.desktop *.exe.desktop | md5sum)
    menu "$H" sync 2>/dev/null
    check "sync: a second run writes nothing" "$before" "cd '$A' && ls -l --time-style=+%s.%N kestrel-windows-*.desktop *.exe.desktop | md5sum"

    # two shortcuts to one program: the one without arguments gives name and arguments, whichever entry is newer, on
    # every sync; Wine's entries keep their times when hidden
    menu_entry "$H" "$FX/npp-args.desktop" "Programs/Kestrel Test/Notepad++ with options.desktop"
    touch -d '2030-01-01' "$A/wine/Programs/Kestrel Test/Notepad++ with options.desktop"
    menu "$H" sync 2>/dev/null
    check "sync: two shortcuts to one program: the one without arguments wins" "Notepad++	" \
        "awk -F '\t' -v h=$kn '\$1 == h { print \$5 \"\t\" \$4 }' '$H/.config/kestrel/windows/programs.tsv'"
    check "sync: a hidden Wine entry keeps its time" "2030-01-01|true" \
        "{ date -r '$A/wine/Programs/Kestrel Test/Notepad++ with options.desktop' +%F; dval '$A/wine/Programs/Kestrel Test/Notepad++ with options.desktop' NoDisplay; } | paste -s -d '|' -"
    touch -d '2031-01-01' "$A/wine/Programs/Notepad++.desktop"
    menu "$H" sync 2>/dev/null
    check "sync: the choice does not follow the entries' times" "Notepad++	" \
        "awk -F '\t' -v h=$kn '\$1 == h { print \$5 \"\t\" \$4 }' '$H/.config/kestrel/windows/programs.tsv'"
    # both with arguments: the first by the entry's path
    mv "$A/wine/Programs/Notepad++.desktop" "$T/npp-plain.desktop"
    menu_entry "$H" "$FX/npp-args.desktop" "Programs/Kestrel Test/A copy.desktop"
    sed -i 's/^Name=.*/Name=A copy/' "$A/wine/Programs/Kestrel Test/A copy.desktop"
    menu "$H" sync 2>/dev/null
    check "sync: both with arguments: the first by path" "A copy" \
        "awk -F '\t' -v h=$kn '\$1 == h { print \$5 }' '$H/.config/kestrel/windows/programs.tsv'"
    rm "$A/wine/Programs/Kestrel Test/A copy.desktop"
    mv "$T/npp-plain.desktop" "$A/wine/Programs/Notepad++.desktop"
    rm "$A/wine/Programs/Kestrel Test/Notepad++ with options.desktop"
    sed -i 's/^Name=Notepad++$/Name=Notepad++ (edited)/' "$A/wine/Programs/Notepad++.desktop"
    menu "$H" sync 2>/dev/null
    check "sync: a changed name reaches the entry and the alias" "Notepad++ (edited)|Notepad++ (edited)" \
        "{ dval '$E' Name; dval '$A/notepad++.exe.desktop' Name; } | paste -s -d '|' -"

    # a program named as a Linux app of the system is "NAME (Windows)" in the menu (its line and its alias keep the name);
    # a hidden Linux entry, a Wine entry and Kestrel's own entries are no clash
    mkdir -p "$H/xdg-data/applications"
    printf '[Desktop Entry]\nType=Application\nName=notepad++ (edited)\nExec=npp\n' > "$H/xdg-data/applications/npp-linux.desktop"
    menu "$H" sync 2>/dev/null
    check "sync: a name clash with a Linux app adds (Windows)" "Notepad++ (edited) (Windows)|Notepad++ (edited)|Notepad++ (edited)" \
        "{ dval '$E' Name; dval '$A/notepad++.exe.desktop' Name; awk -F '\t' -v h=$kn '\$1 == h { print \$5 }' '$H/.config/kestrel/windows/programs.tsv'; } | paste -s -d '|' -"
    printf 'NoDisplay=true\n' >> "$H/xdg-data/applications/npp-linux.desktop"
    menu "$H" sync 2>/dev/null
    check "sync: a hidden Linux entry is no clash" "Notepad++ (edited)" "dval '$E' Name"
    rm -rf "$H/xdg-data"

    # deletes: the Wine entry gone (an uninstaller), the target gone
    rm "$A/wine/Programs/7-Zip/7-Zip File Manager.desktop"
    menu "$H" sync 2>/dev/null
    check "sync: Wine's entry gone: entry, alias and line gone" "no|no|0" \
        "{ [ -e '$A/kestrel-windows-$k7.desktop' ] && echo yes || echo no; [ -e '$A/7zfm.exe.desktop' ] && echo yes || echo no; grep -c 7zfm '$H/.config/kestrel/windows/programs.tsv'; } | paste -s -d '|' -"
    rm "$H/.local/share/kestrel/windows/drive_c/Program Files/Notepad++/notepad++.exe"
    menu "$H" sync 2> "$T/menu1.err"
    check "sync: target gone: entry and alias gone, one log line" "no|no|1" \
        "{ [ -e '$E' ] && echo yes || echo no; [ -e '$A/notepad++.exe.desktop' ] && echo yes || echo no; grep -c 'Notepad++.desktop: the shortcut names no existing .exe' '$T/menu1.err'; } | paste -s -d '|' -"
    check "sync: Wine's own entries stay" "yes" "[ -e '$A/wine/Programs/Notepad++.desktop' ] && echo yes"
    check "sync: the user's own entry stays" "yes" "[ -e '$A/mine.desktop' ] && echo yes"

    # --- aliases: two programs with one .exe name
    H=$T/menu2; menu_home "$H"; A=$H/.local/share/applications
    mk() { python3 -I "$FX/make-link.py" "$@"; }
    for n in One Two; do
        menu_file "$H" "C:\\Program Files\\$n\\game.exe"
        mk "$H/.local/share/kestrel/windows/drive_c/ProgramData/Microsoft/Windows/Start Menu/Programs/$n.lnk" "C:\\Program Files\\$n\\game.exe"
        menu_wine_entry "$H" "Programs/$n.desktop" "$n" "$WP_SM\\$n.lnk"
    done
    h1=$(hash16 'c:\program files\one\game.exe'); h2=$(hash16 'c:\program files\two\game.exe')
    touch -d '2030-01-01' "$A/wine/Programs/One.desktop"; touch -d '2031-01-01' "$A/wine/Programs/Two.desktop"
    menu "$H" sync 2>/dev/null
    check "alias: both programs have entries" "yes|yes" \
        "for h in $h1 $h2; do [ -e '$A/kestrel-windows-'\$h.desktop ] && echo yes; done | paste -s -d '|' -"
    check "alias: the newest Wine entry owns game.exe" "$h2|Two" \
        "{ dval '$A/game.exe.desktop' X-Kestrel-Windows-Alias; dval '$A/game.exe.desktop' Name; } | paste -s -d '|' -"
    touch -d '2032-01-01' "$A/wine/Programs/One.desktop"
    menu "$H" sync 2>/dev/null
    check "alias: a reinstall makes the other the owner" "$h1" "dval '$A/game.exe.desktop' X-Kestrel-Windows-Alias"
    rm "$A/wine/Programs/One.desktop"
    menu "$H" sync 2>/dev/null
    check "alias: its program gone: re-pointed to the one left" "$h2|Two" \
        "{ dval '$A/game.exe.desktop' X-Kestrel-Windows-Alias; dval '$A/game.exe.desktop' Name; } | paste -s -d '|' -"
    rm "$A/wine/Programs/Two.desktop"
    menu "$H" sync 2>/dev/null
    check "alias: the last one gone: deleted" "no" "[ -e '$A/game.exe.desktop' ] && echo yes || echo no"
    menu_wine_entry "$H" "Programs/Two.desktop" "Two" "$WP_SM\\Two.lnk"
    printf '[Desktop Entry]\nType=Application\nName=Someone else\nExec=other\n' > "$A/game.exe.desktop"
    menu "$H" sync 2>/dev/null
    check "alias: a file of that name without the alias line is left alone" "Someone else|other" \
        "{ dval '$A/game.exe.desktop' Name; dval '$A/game.exe.desktop' Exec; } | paste -s -d '|' -"
    check "alias: the program still has its entry" "yes" "[ -e '$A/kestrel-windows-$h2.desktop' ] && echo yes"

    # --- skip rules and other Windows folders
    H=$T/menu3; menu_home "$H"; A=$H/.local/share/applications
    for p in 'App\unins000.exe' 'App\Uninstall App.exe' 'App\app.exe' 'App\readme.txt' 'App\site.url' 'App\help.chm'; do
        menu_file "$H" "C:\\Program Files\\$p"
    done
    i=0
    for p in 'App\unins000.exe|Uninstall App' 'App\Uninstall App.exe|Remove' 'App\app.exe|Uninstall the app' \
             'App\readme.txt|Read me' 'App\site.url|Web site' 'App\help.chm|Help' 'App\app.exe|App'; do
        i=$((i + 1))
        mk "$H/.local/share/kestrel/windows/drive_c/ProgramData/Microsoft/Windows/Start Menu/Programs/l$i.lnk" "C:\\Program Files\\${p%|*}"
        menu_wine_entry "$H" "Programs/l$i.desktop" "${p#*|}" "$WP_SM\\l$i.lnk"
    done
    sed "s#WINEPREFIX=[^\"]*#WINEPREFIX=$T/elsewhere#" "$A/wine/Programs/l7.desktop" > "$A/wine/Programs/other.desktop"
    menu "$H" sync 2>/dev/null
    check "skip: only the program itself has an entry" "App" "cat '$A'/kestrel-windows-*.desktop | sed -n 's/^Name=//p'"
    check "skip: another Windows folder's entry is not touched" "" "dval '$A/wine/Programs/other.desktop' NoDisplay"

    # --- a Windows path with spaces, a percent sign and quotes, through programs.tsv and kestrel-wine run
    fake_bundle "$T/kw"
    echo MZ > "$T/menu-setup.exe"
    KW_HOME=$T/menu4 kwine installer "$T/menu-setup.exe" > "$T/menu4.out" 2>&1 || sed 's/^/    kestrel-wine: /' "$T/menu4.out"
    H=$T/menu4; A=$H/.local/share/applications
    mkdir -p "$A/wine/Programs" "$H/.local/share/kestrel/windows/drive_c/ProgramData/Microsoft/Windows/Start Menu/Programs"
    wp="C:\\Program Files\\My %Game's\\it's 100%.exe"
    menu_file "$H" "$wp"
    mk "$H/.local/share/kestrel/windows/drive_c/ProgramData/Microsoft/Windows/Start Menu/Programs/100% Game's.lnk" "$wp" \
        --args '-level "a b" 50%'
    menu_wine_entry "$H" "Programs/100% Game's.desktop" "100% Game's" "$WP_SM\\100% Game's.lnk"
    sed -i 's/%/%%/g; s/^Name=100%% /Name=100% /' "$A/wine/Programs/100% Game's.desktop"
    menu "$H" sync 2>/dev/null
    hg=$(hash16 "c:\\program files\\my %game's\\it's 100%.exe")
    check "path: programs.tsv keeps the path and arguments" "$wp|-level \"a b\" 50%" \
        "awk -F '\t' -v h=$hg '\$1 == h { print \$3 \"|\" \$4 }' '$H/.config/kestrel/windows/programs.tsv'"
    check "path: the Exec line names only the id" "/opt/kestrel-windows/bin/kestrel-wine run $hg" "dval '$A/kestrel-windows-$hg.desktop' Exec"
    : > "$T/wine.log"
    KW_HOME=$H kwine run "$hg" > "$T/menu4.out" 2>&1 || sed 's/^/    kestrel-wine: /' "$T/menu4.out"
    check "path: kestrel-wine run starts exactly that path with the arguments" "$wp -level a b 50%" \
        "grep '^wine|' '$T/wine.log' | tail -n 1 | cut -d'|' -f2"
    # kestrel-launchd's own handling of the generated Exec line (the block that reads the entry and drops field codes)
    blk=$(sed -n '/^    entry() {/,/^    cmd=\$(entry Exec/p' "$repo/guest/session/bin/kestrel-launchd")
    launchd_cmd() { # DESKTOPFILE: the command kestrel-launchd would run, or its message
        f=$1 id=x sh -c "for _ in 1; do $blk
echo \"\$cmd\"; done" 2>&1
    }
    # TryExec: the entry names /opt/kestrel-windows, absent on the PC; a copy names a real program of the test
    check "launchd: TryExec of a removed bundle: no such app" "no such app: x" "launchd_cmd '$A/kestrel-windows-$hg.desktop'"
    mkdir -p "$T/bin"; printf '#!/bin/sh\n' > "$T/bin/kw"; chmod 755 "$T/bin/kw"
    sed "s#^TryExec=.*#TryExec=$T/bin/kw#" "$A/kestrel-windows-$hg.desktop" > "$T/e1.desktop"
    check "launchd: TryExec present: the generated Exec line comes out unchanged" "/opt/kestrel-windows/bin/kestrel-wine run $hg" "launchd_cmd '$T/e1.desktop'"
    chmod 644 "$T/bin/kw"
    check "launchd: TryExec not executable: no such app" "no such app: x" "launchd_cmd '$T/e1.desktop'"
    sed "s#^TryExec=.*#TryExec=kestrel-wine#" "$A/kestrel-windows-$hg.desktop" > "$T/e2.desktop"
    check "launchd: TryExec without a path is not checked" "/opt/kestrel-windows/bin/kestrel-wine run $hg" "launchd_cmd '$T/e2.desktop'"
    grep -v '^TryExec=' "$A/kestrel-windows-$hg.desktop" > "$T/e3.desktop"
    check "launchd: no TryExec" "/opt/kestrel-windows/bin/kestrel-wine run $hg" "launchd_cmd '$T/e3.desktop'"

    # the nested desktop's environment (nested_env): what the file of GNOME's shell names reaches the started app
    nfn=$(sed -n '/^nested_env() {/,/^}/p' "$repo/guest/session/bin/kestrel-launchd")
    NR=$T/nested-run; mkdir -p "$NR"
    nested_vars() { # [NESTED-SHELL]: the four variables the app would get, from the env file in $NR (the host's own are cleared first)
        env -u DISPLAY -u WAYLAND_DISPLAY -u XAUTHORITY -u DBUS_SESSION_BUS_ADDRESS XDG_RUNTIME_DIR="$NR" KESTREL_NESTED_SHELL="$1" KESTREL_NESTED_WAYLAND=gnome-0 \
            sh -c "$nfn
nested_env && echo \"rc=0 \$WAYLAND_DISPLAY|\$DISPLAY|\$XAUTHORITY|\$DBUS_SESSION_BUS_ADDRESS\"" 2>&1
    }
    printf 'WAYLAND_DISPLAY=gnome-0\nDISPLAY=:1\nXAUTHORITY=/run/user/1000/.mutter-Xwaylandauth.AB12Z3\nDBUS_SESSION_BUS_ADDRESS=unix:path=/run/user/1000/bus\n' > "$NR/nested-env"
    check "nested env: the display, the X authority and the session bus are exported" \
        "rc=0 gnome-0|:1|/run/user/1000/.mutter-Xwaylandauth.AB12Z3|unix:path=/run/user/1000/bus" "nested_vars gnome-shell"
    printf 'WAYLAND_DISPLAY=gnome-0\nDISPLAY=:1\nXAUTHORITY=/run/user/1000/a b;rm\nDBUS_SESSION_BUS_ADDRESS=unix:path=/x;touch /y\n' > "$NR/nested-env"
    check "nested env: values with unsafe characters are dropped" "rc=0 gnome-0|:1||" "nested_vars gnome-shell"
    printf 'WAYLAND_DISPLAY=gnome-0\nDISPLAY=:1\nXAUTHORITY=relative/auth\n' > "$NR/nested-env"
    check "nested env: an authority that is not an absolute path is dropped" "rc=0 gnome-0|:1||" "nested_vars gnome-shell"
    printf 'WAYLAND_DISPLAY=gnome-0\nDISPLAY=:1\n' > "$NR/nested-env"
    check "nested env: a file without authority or bus leaves those unset" "rc=0 gnome-0|:1||" "nested_vars gnome-shell"
    check "nested env: no nested shell, nothing changes" "rc=0 |||" "nested_vars ''"

    # --- watch: an uninstaller that runs from a temporary copy ends after kestrel-wine's sync
    W=$T/menu5; menu_home "$W"; WA=$W/.local/share/applications
    menu_file "$W" 'C:\Program Files\Late\late.exe'
    mk "$W/.local/share/kestrel/windows/drive_c/ProgramData/Microsoft/Windows/Start Menu/Programs/Late.lnk" 'C:\Program Files\Late\late.exe'
    menu "$W" sync 2>/dev/null
    hl=$(hash16 'c:\program files\late\late.exe')
    check "watch: before, no entry (no Wine entry yet)" "no" "[ -e '$WA/kestrel-windows-$hl.desktop' ] && echo yes || echo no"
    # the watcher with a fake clock: at the 2nd poll Wine's entry appears (the installer's late copy), the program runs
    # for 4 polls, then none runs; the log is the polls and the entry's presence at each
    wpy() { HOME=$W python3 -I -B -c 'import importlib.machinery as m, os, sys
mod = m.SourceFileLoader("menu", sys.argv[1]).load_module()
places = mod.Places(os.environ["HOME"])
step = [0]
def sleep(_):
    step[0] += 1
    if step[0] == 2:
        os.system(sys.argv[2])
def running():
    return step[0] <= 4
clock = lambda: step[0]
print(mod.watch(places, seconds=int(sys.argv[3]), running=running, clock=clock, sleep=sleep), step[0])' "$GW/kestrel-windows-menu" "$1" "$2"; }
    mw=$(printf '%s' "$WP_SM\\Late.lnk")
    check "watch: ends two polls after the program, exit 0" "0 6" \
        "wpy \"sh -c '. $repo/tools/test-windows-menu.sh; menu_wine_entry \\\"$W\\\" Programs/Late.desktop Late \\\"$mw\\\"'\" 100 2>/dev/null"
    check "watch: the late entry is synced" "Late|/opt/kestrel-windows/bin/kestrel-wine run $hl" \
        "{ dval '$WA/kestrel-windows-$hl.desktop' Name; dval '$WA/kestrel-windows-$hl.desktop' Exec; } | paste -s -d '|' -"
    rm "$WA/wine/Programs/Late.desktop" "$W/.local/share/kestrel/windows/drive_c/Program Files/Late/late.exe"
    check "watch: the time limit ends it, with a last sync" "0 3" "wpy true 3 2>/dev/null"
    check "watch: the gone program's entry is deleted" "no" "[ -e '$WA/kestrel-windows-$hl.desktop' ] && echo yes || echo no"
    exec 7>"$W/.config/kestrel/windows/watch.lock"
    flock -n 7
    check "watch: a second watcher exits at once" "0 0" "wpy true 100 2>/dev/null"
    exec 7>&-
    checkrc "watch: a bad time" 2 "menu '$W' watch soon"
    # which processes count as a running Windows program
    PR=$T/proc; rm -rf "$PR"
    fakep() { mkdir -p "$PR/$1"; printf '%s\0' "$2" > "$PR/$1/cmdline"; printf 'A=1\0WINEPREFIX=%s\0' "$3" > "$PR/$1/environ"; }
    run_check() { HOME=$W python3 -I -B -c 'import importlib.machinery as m, os, sys
mod = m.SourceFileLoader("menu", sys.argv[1]).load_module()
print(mod.programs_running(mod.Places(os.environ["HOME"]), proc=sys.argv[2]))' "$GW/kestrel-windows-menu" "$PR"; }
    fakep 101 'C:\windows\system32\services.exe' "$W/.local/share/kestrel/windows"
    fakep 102 'C:\windows\system32\explorer.exe' "$W/.local/share/kestrel/windows"
    fakep 103 '/bin/sh' "$W/.local/share/kestrel/windows"
    fakep 104 'C:\Program Files\Other\other.exe' "$T/another-folder"
    check "running: Wine's services, a shell and another folder's program do not count" "False" "run_check"
    fakep 105 'C:\users\u\Temp\~nsu.tmp\Un.exe' "$W/.local/share/kestrel/windows"
    check "running: an uninstaller's temporary copy counts" "True" "run_check"
    # Wine's menu builder is one of its background programs, but the watcher waits for it (it writes the entries late)
    rm -rf "$PR/105"
    fakep 106 'C:\windows\system32\winemenubuilder.exe' "$W/.local/share/kestrel/windows"
    check "running: the menu builder is no open program" "False" "run_check"
    check "running: the watcher waits for the menu builder" "True" "HOME=$W python3 -I -B -c 'import importlib.machinery as m, os, sys
mod = m.SourceFileLoader(\"menu\", sys.argv[1]).load_module()
print(mod.programs_running(mod.Places(os.environ[\"HOME\"]), proc=sys.argv[2], also=mod.MENU_WRITERS))' '$GW/kestrel-windows-menu' '$PR'"

    # --- list and forget
    C=$H/.config/kestrel/windows
    printf 'aaaa000011112222\tz:\\tmp\\x.exe\tZ:\\tmp\\x.exe\tx.exe\nbbbb000011112222\tz:\\tmp\\y.exe\tZ:\\tmp\\y.exe\ty.exe\n' > "$C/recent.tsv"
    printf 'z:\\tmp\\x.exe\tenlarged\tdxvk\twayland\nz:\\tmp\\y.exe\tauto\topengl\twayland\n' > "$C/options.tsv"
    check "list: installed, then opened from files" "installed $hg|file aaaa000011112222|file bbbb000011112222" \
        "menu '$H' list | cut -f1,2 | tr '\t' ' ' | paste -s -d '|' -"
    check "list: the installed line's fields" "installed	$hg	c:\\program files\\my %game's\\it's 100%.exe	$wp	-level \"a b\" 50%	100% Game's	1234_x.0" \
        "menu '$H' list | head -n 1"
    checkrc "forget: an unknown id" 1 "menu '$H' forget cccc000011112222"
    checkrc "forget: a bad id" 2 "menu '$H' forget 'a;b'"
    menu "$H" forget aaaa000011112222
    check "forget: the line and its options go, the rest stays" "bbbb000011112222|z:\\tmp\\y.exe" \
        "{ cut -f1 '$C/recent.tsv'; cut -f1 '$C/options.tsv'; } | paste -s -d '|' -"

    # --- the manager's own entry sits in the "Windows apps" submenu only (a second category would list it twice)
    check "manager entry: one category, the submenu's" "X-Kestrel-Windows;" \
        "sed -n 's/^Categories=//p' '$GW/app.kestrel.WindowsApps.desktop'"
    check "submenu: takes the category" "X-Kestrel-Windows" \
        "sed -n 's#.*<Category>\\(.*\\)</Category>.*#\\1#p' '$GW/kestrel-windows.menu'"

    # every icon Kestrel ships as SVG is recognised as one: image loaders tell the type by "<svg" in the first 256 bytes
    # (shared-mime-info's rule), so a long comment before the tag turns the file into plain XML and the icon into a placeholder
    b=
    for f in "$repo"/guest/*/*.svg "$repo"/guest/*/*/*.svg; do
        [ -f "$f" ] || continue
        head -c 256 "$f" | grep -q '<svg' || b="$b ${f#$repo/}"
    done
    check "icons: every SVG has its tag in the first 256 bytes" "" "echo $b"

    # --- nothing without a home
    checkrc "no HOME: exit 2" 2 "env -u HOME python3 -I '$GW/kestrel-windows-menu' sync"
    checkrc "relative HOME: exit 2" 2 "env HOME=rel python3 -I '$GW/kestrel-windows-menu' sync"
    check "no HOME: nothing written" "" "cd '$T' && env -u HOME python3 -I '$GW/kestrel-windows-menu' sync 2>/dev/null; ls -d '$T'/.config '$T'/.local 2>/dev/null"
}
