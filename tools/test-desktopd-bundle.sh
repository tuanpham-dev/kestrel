#!/bin/sh
# Tests the bundle step of kestrel-desktopd (guest/session/bin/kestrel-desktopd) on the PC, without root and without a package
# manager: the block between its "bundle step" marker comments runs inside the real pipeline, apt_phase and remove_app, against a
# stub kestrel-app (a bundle entry "windows-apps", a package entry "gimp") and a stub for the program's own "__run" steps.
#   sh tools/test-desktopd-bundle.sh
# Covered: the bundle's space in the free-space measure, the download's progress lines, a cancel during the download (the part
# stays and the next install continues it), a download that does not match, an unpack that fails (the old bundle stays), an update
# from an older version, the removal, the order of a selection's steps, the running-programs answer and the caps line.
here=$(cd "$(dirname "$0")" && pwd)
src=$here/../guest/session/bin/kestrel-desktopd
T=$(mktemp -d)
trap 'rm -rf "$T"' EXIT
fail=0
check() { # NAME EXPECTED COMMAND (evaluated)
    got=$(eval "$3" 2>&1)
    if [ "$got" = "$2" ]; then echo "ok   $1"; else echo "FAIL $1"; echo "  got:  $(printf '%s' "$got" | sed ':a;N;$!ba;s/\n/\\n/g')"; echo "  want: $(printf '%s' "$2" | sed ':a;N;$!ba;s/\n/\\n/g')"; fail=1; fi
}
block() { sed -n "/^# --- $1 (tools/,/^# --- end $1/p" "$src"; }
fn() { sed -n "/^$1() {/,/^}/p" "$src"; }

run=$T/run work=$T/work LOG=$T/log status=$run/status SYS=$T/sys SRV=$T/srv CACHE=$T/cache ORDER=$T/order
mkdir -p "$run" "$work" "$SYS" "$SRV" "$CACHE"
# the bundle: 3,000,000 bytes, 50,000,000 unpacked; the catalog's version is NEWVER, the installed one $SYS/VERSION
SIZE=3000000 UNP=50000000 NEWVER=11.16-k2
head -c "$SIZE" /dev/urandom > "$SRV/w.tar.zst"
export SIZE UNP NEWVER SYS SRV CACHE ORDER

# the stub kestrel-app. Switches: CHUNK (bytes written per step of the download, every 0.4 s), FETCH_BAD=1 (the file does not match),
# UNPACK_FAIL=1, RUNNING (open Windows programs), and $SYS/gimp (gimp is installed)
cat > "$T/ka" <<'EOF'
#!/bin/sh
cmd=$1 id=${2:-}
echo "ka $cmd $id" >> "$ORDER"
case $cmd in
    __bundle-file) [ "$id" = windows-apps ] || exit 3; [ "${BAD_VALUES:-}" != 1 ] || exit 1; echo "$CACHE/w.tar.zst $SIZE" ;;
    __bundle-need) [ "$id" = windows-apps ] || exit 3; echo $((SIZE + UNP)) ;;
    __bundle-fetch)
        p=$CACHE/w.tar.zst.part
        [ -e "$CACHE/w.tar.zst" ] && exit 0
        have=$(stat -c %s "$p" 2>/dev/null || echo 0)
        echo "fetch from byte $have" >> "$ORDER"
        while [ "$have" -lt "$SIZE" ]; do
            n=${CHUNK:-$SIZE}
            tail -c +$((have + 1)) "$SRV/w.tar.zst" | head -c "$n" >> "$p"
            have=$(stat -c %s "$p")
            [ "$have" -ge "$SIZE" ] || sleep 0.4
        done
        if [ "${FETCH_BAD:-}" = 1 ]; then rm -f "$p"; echo "The download did not match Kestrel's list." >&2; exit 1; fi
        mv "$p" "$CACHE/w.tar.zst" ;;
    __bundle-unpack)
        if [ "${UNPACK_FAIL:-}" = 1 ]; then echo "zstd is missing" >&2; exit 1; fi
        echo "$NEWVER" > "$SYS/VERSION"; rm -f "$CACHE/w.tar.zst" ;;
    __bundle-remove) rm -f "$SYS/VERSION" ;;
    __bundle-running) [ -z "$id" ] || [ "$id" = windows-apps ] || exit 3; echo "${RUNNING:-0}" ;;
    check)
        case $id in
            windows-apps)
                if [ ! -e "$SYS/VERSION" ]; then echo missing
                elif [ "$(cat "$SYS/VERSION")" != "$NEWVER" ]; then echo update
                else echo installed; fi ;;
            *) if [ -e "$SYS/$id" ]; then echo installed; else echo missing; fi ;;
        esac ;;
    __patch|__pkgs|__plan-remove) ;;
esac
EOF
chmod 755 "$T/ka"
# the program's own steps (apt_phase runs pm_* functions through "SELF __run"): the package manager's are logged, the bundle's go to
# the stub kestrel-app
cat > "$T/self" <<'EOF'
#!/bin/sh
shift
case $1 in
    pm_measure) echo "0 2000" ;;
    pm_download) echo "run pm_download" >> "$ORDER" ;;
    pm_install) echo "run pm_install" >> "$ORDER"; for i in $PKG_IDS; do : > "$SYS/$i"; done ;;
    pm_bundle_fetch) exec "$(dirname "$0")/ka" __bundle-fetch "$2" ;;
    pm_bundle_unpack) exec "$(dirname "$0")/ka" __bundle-unpack "$2" ;;
    pm_bundle_remove) exec "$(dirname "$0")/ka" __bundle-remove "$2" ;;
esac
EOF
chmod 755 "$T/self"

# what the pipeline needs around it: the real pipeline, apt_phase, the bundle block, target_ok and the multi operation's judge
eval "$(block 'bundle step')"
eval "$(sed -n '/^# --- the pipeline:/,/^# --- end pipeline/p' "$src")"
eval "$(fn apt_phase; fn kill_apt; fn alive_bytes; fn target_ok; fn cancel_seen; fn seg_file; fn remove_app)"
eval "$(sed -n '/^aid() /p' "$src")"
eval "$(block 'multi record')"
eval "$(sed -n '/^multi_judge() {/,/^}/p' "$src")"
SELF=$T/self PM=dnf NL='
'
export ORDER
apptool() { echo "$T/ka"; }
app_state() { "$T/ka" check "$1" 2>/dev/null; }
app_name() { case $1 in windows-apps) echo "Windows apps" ;; *) echo "$1" ;; esac; }
pkg_cached_bytes() { echo 0; }
progress() { echo "progress ${SNAME:-$1} $2 $3 $done_b/$total_b $4" >> "$T/progress"; }
packages() { echo "packages: $(echo ${PKLEFT:-$LEFT})" >> "$ORDER"; echo "libx11-6 zstd"; }
pm_uris() { total_b=0; return 0; }
listing_bad() { return 1; }
target_desktop() { :; }
multi_installing() { :; }
pm_repair() { :; }
mark() { :; }
speed_restore() { :; }
measure_has() { return 1; }
free_bytes() { echo "${FREE:-99999999999}"; }
last_error() { echo; }
failure_text() { echo "FT"; }
unlock_pacman() { :; }
pm_activity() { :; }
runlog() { :; }
put_run() { printf '%s\n' "$2" > "$1"; }
say() { put_run "$status" "$*"; }
finish() { echo "finish $1 $2 $done_b ${3:-}" >> "$ORDER"; }
# one install through the pipeline: prints "FIN FIN_STEP done_b FIN_TEXT"
pipe() { # NAME [LEFT]
    : > "$LOG"; : > "$ORDER"; : > "$T/progress"
    rm -f "$work/.desktop-cancel"; echo download > "$work/.desktop-phase"
    name=$1 LEFT=${2:-} APP= APPNAME= SNAME= MODE= SEGLOG=0 PL_UPDATE=0 V=2 log_off=0 step_rc= stalled=0 total_b=0 done_b=0 STALL=90 METRIC=
    case $1 in app:*) aid "$1"; APP=$AID; APPNAME=$(app_name "$APP") ;; set:) SNAME=multi:x#t MODE=combined SEGLOG=1 ;; esac
    pipeline "$name"
    echo "$FIN $FIN_STEP $done_b $FIN_TEXT"
}
reset() { rm -f "$SYS"/* "$CACHE"/*; CHUNK= FETCH_BAD= UNPACK_FAIL= FREE= PKG_IDS=; export CHUNK FETCH_BAD UNPACK_FAIL PKG_IDS; }

# ---- a new install: the space measure counts the bundle; too little space stops before any download
reset
FREE=10000000
check need-in-measure "fail space 0 Not enough space: this needs about 50 MB and 9 MB is free. Free 42 MB more and try again." 'pipe app:windows-apps'
check need-in-measure-nothing-fetched '' 'grep -E "__bundle-fetch|pm_download" "$ORDER"'
FREE=60000000
check need-in-measure-enough 'ok' 'pipe app:windows-apps | cut -d" " -f1'
# (an update needs the same: the installed folder is on disk already)
echo 11.16-k1 > "$SYS/VERSION"; FREE=60000000
check need-update-same 'ok' 'pipe app:windows-apps | cut -d" " -f1'
echo 11.16-k1 > "$SYS/VERSION"; FREE=50000000
check need-update-short 'fail space' 'pipe app:windows-apps | cut -d" " -f1,2'

# ---- the download: progress lines from the part file, in the download phase, then the unpack after the package step
reset
CHUNK=300000
check install-ok "ok  $SIZE " 'pipe app:windows-apps'
check install-order 'ka __bundle-file windows-apps
run pm_download
ka __bundle-fetch windows-apps
run pm_install
ka __bundle-unpack windows-apps' 'grep -E "^(run|ka __bundle-(file|fetch|unpack|remove))" "$ORDER" | grep -v "__bundle-need"'
check install-version "$NEWVER" 'cat "$SYS/VERSION"'
# the download's lines: the total holds the bundle, the bytes grow, all in the download phase
check progress-total "$SIZE" 'grep " download " "$T/progress" | tail -n 1 | cut -d" " -f5 | sed "s#.*/##"'
check progress-grows yes 'n=$(grep " download " "$T/progress" | cut -d" " -f5 | sort -un | awk -F/ "\$1 > 0 && \$1 < $SIZE" | wc -l); [ "$n" -ge 2 ] && echo yes || echo "only $n"'
check progress-fetch-line 'progress app:windows-apps download' 'grep "Downloading Windows apps\$" "$T/progress" | cut -d" " -f1-3'
check progress-unpack-in-install-phase "progress app:windows-apps install 100 $SIZE/$SIZE Unpacking Windows apps" 'grep "Unpacking" "$T/progress"'

# ---- a cancel during the download leaves the part; the next install continues it
reset
CHUNK=300000
# (the cancel comes once the bundle's part has bytes)
( i=0; while [ "$(stat -c %s "$CACHE/w.tar.zst.part" 2>/dev/null || echo 0)" -lt 300000 ] && [ $i -lt 200 ]; do sleep 0.1; i=$((i + 1)); done; : > "$work/.desktop-cancel" ) &
check cancel-fin 'cancel cancel' 'pipe app:windows-apps 2>/dev/null | cut -d" " -f1,2'
wait
check cancel-part-kept yes 'p=$(stat -c %s "$CACHE/w.tar.zst.part" 2>/dev/null || echo 0); [ "$p" -gt 0 ] && [ "$p" -lt "$SIZE" ] && echo yes || echo "part $p"'
check cancel-not-installed missing '"$T/ka" check windows-apps'
part=$(stat -c %s "$CACHE/w.tar.zst.part" 2>/dev/null || echo 0)
CHUNK=1000000
check resume-ok ok 'pipe app:windows-apps | cut -d" " -f1'
check resume-from-part "fetch from byte $part" 'grep "^fetch from" "$ORDER"'
check resume-installed "$NEWVER" 'cat "$SYS/VERSION"'

# ---- a download that does not match: the install fails with the list's sentence, nothing is unpacked
reset
FETCH_BAD=1
check hash-fails "fail downloading 0 The download did not match Kestrel's list. Details: $LOG" 'pipe app:windows-apps'
check hash-no-unpack '' 'grep -E "__bundle-unpack|pm_install" "$ORDER"'
check hash-nothing-left '' 'ls -A "$CACHE"'

# ---- an unpack that fails: "v2 failed app:ID 0 SENTENCE", the old bundle stays (the entry can be updated again)
reset
echo 11.16-k1 > "$SYS/VERSION"
UNPACK_FAIL=1
check unpack-fails "fail installing 0 zstd is missing. Details: $LOG" 'pipe app:windows-apps'
check unpack-fails-keeps-old '11.16-k1 update' 'echo $(cat "$SYS/VERSION") $("$T/ka" check windows-apps)'

# ---- an update from an older version: the same steps (the package step finds nothing to do)
reset
echo 11.16-k1 > "$SYS/VERSION"
check update-state update '"$T/ka" check windows-apps'
check update-ok ok 'pipe app:windows-apps | cut -d" " -f1'
check update-version "$NEWVER installed" 'echo $(cat "$SYS/VERSION") $("$T/ka" check windows-apps)'
# (the update fetches and unpacks the bundle only: no package-manager step, so Arch's -Su never runs for it)
check update-no-package-step 'ka __bundle-fetch windows-apps
ka __bundle-unpack windows-apps' 'grep -E "^(run|ka __bundle-(fetch|unpack))" "$ORDER"'
# an installed, up-to-date bundle is never fetched or unpacked again
check reinstall-ok 'ok' 'pipe app:windows-apps | cut -d" " -f1'
check reinstall-no-bundle-step '' 'grep -E "^ka __bundle-(fetch|unpack)" "$ORDER"'
check reinstall-same-version "$NEWVER" 'cat "$SYS/VERSION"'
# a selection with an update and an app to install: the package step is the app's alone
reset
echo 11.16-k1 > "$SYS/VERSION"
PKG_IDS=gimp
check multi-update-ok ok 'pipe set: "gimp windows-apps" | cut -d" " -f1'
check multi-update-packages-of-gimp-only 'gimp' 'sed -n "s/^packages: //p" "$ORDER"'

# ---- a selection: one measure, one download of the packages then the bundle, one package step, then the bundle's unpack
reset
PKG_IDS=gimp
FREE=60000000
check multi-ok ok 'pipe set: "gimp windows-apps" | cut -d" " -f1'
check multi-order 'run pm_download
ka __bundle-fetch windows-apps
run pm_install
ka __bundle-unpack windows-apps' 'grep -E "^(run|ka __bundle-(fetch|unpack))" "$ORDER"'
check multi-need-once '1' 'grep -c "^ka __bundle-need" "$ORDER"'
check multi-states 'installed installed' 'echo $("$T/ka" check gimp) $("$T/ka" check windows-apps)'
# a selection whose bundle fails to unpack: the packages' apps are installed, the bundle's row says why
reset
PKG_IDS=gimp UNPACK_FAIL=1
REC_TOKEN=t REC_STATE=running REC_MODE=combined REC_ALL=
check multi-unpack-fails "fail installing
app gimp installed
app windows-apps failed zstd is missing. Details: $LOG" 'rec_init gimp windows-apps; pipe set: "gimp windows-apps" > "$T/pout"; cut -d" " -f1,2 "$T/pout"; for i in gimp windows-apps; do multi_judge "$i" 1; done; sed 1d "$run/multi-record"'

# a selection whose bundle download fails: the other apps are installed, the bundle's row says why
reset
PKG_IDS=gimp FETCH_BAD=1
check multi-fetch-fails "fail installing
app gimp installed
app windows-apps failed The download did not match Kestrel's list. Details: $LOG" 'rec_init gimp windows-apps; pipe set: "gimp windows-apps" > "$T/pout"; cut -d" " -f1,2 "$T/pout"; for i in gimp windows-apps; do multi_judge "$i" 1; done; sed 1d "$run/multi-record"'
check multi-fetch-fails-installed-gimp 'run pm_install' 'grep "^run pm_install" "$ORDER"'
check multi-fetch-fails-no-unpack '' 'grep "^ka __bundle-unpack" "$ORDER"'

# ---- the removal: the bundle, no package, the end state is missing
reset
echo "$NEWVER" > "$SYS/VERSION"
: > "$LOG"; : > "$ORDER"
check remove-finish "finish ok app:windows-apps#r1 0 " 'remove_app app:windows-apps#r1; grep "^finish" "$ORDER"'
check remove-steps 'ka __bundle-running windows-apps
ka __bundle-remove windows-apps' 'grep -E "^ka (__bundle-(file|remove|running)|__plan-remove)" "$ORDER"'
check remove-state missing '"$T/ka" check windows-apps'
# a bundle whose download values the list no longer accepts is removed all the same (removing needs only its folder)
echo "$NEWVER" > "$SYS/VERSION"
: > "$LOG"; : > "$ORDER"
BAD_VALUES=1; export BAD_VALUES
check remove-bad-values "finish ok app:windows-apps#r2 0 " 'remove_app app:windows-apps#r2; grep "^finish" "$ORDER"'
check remove-bad-values-state missing '"$T/ka" check windows-apps'
BAD_VALUES=; export BAD_VALUES
# a package app is still removed by its plan
: > "$ORDER"
check remove-package-app-planned 'ka __plan-remove gimp' 'remove_app app:gimp >/dev/null 2>&1; grep "^ka __plan-remove" "$ORDER"'

# ---- the open Windows programs: "v2 status windows [TOKEN]" answers "v2 state windows[#TOKEN] N"
eval "$(fn handle_v2)"
valid_target() { return 1; }
RUNNING=2
export RUNNING
check status-windows 'v2 state windows#t1 2' 'rm -f "$status"; handle_v2 "v2 status windows t1"; cat "$status"'
check status-windows-no-token 'v2 state windows 2' 'rm -f "$status"; handle_v2 "v2 status windows"; cat "$status"'
check status-windows-only-status 'refused: v2 remove windows' 'rm -f "$status"; handle_v2 "v2 remove windows" 2>&1; cat "$status" 2>/dev/null'
RUNNING=junk
check status-windows-not-a-number 'v2 state windows 0' 'rm -f "$status"; handle_v2 "v2 status windows"; cat "$status"'

# ---- the caps file announces the bundle step (both lines the program writes)
check caps-bundle 2 'grep -c "^v2 bundle\"\$" "$src"'

# ---- kestrel-launchd: an XFCE icon theme that is not installed is replaced by the installed default; an installed one stays
LD=$here/../guest/session/bin/kestrel-launchd
I=$T/icons; mkdir -p "$I/elementary-xfce" "$I/elementary-xfce-dark" "$I/Adwaita" "$I/Papirus"
SB=$T/stubbin; mkdir -p "$SB"
# xfconf-query stub: prints $CUR (none when empty) or, with -s, what is set; gsettings stub: what is set
printf '#!/bin/sh\ncase "$*" in *" -s "*) eval "echo xfconf \\${$#}" ;; *) [ -n "$CUR" ] && echo "$CUR" ;; esac\nexit 0\n' > "$SB/xfconf-query"
printf '#!/bin/sh\necho "gsettings $4"\n' > "$SB/gsettings"
chmod +x "$SB/xfconf-query" "$SB/gsettings"
icon_case() { # CURRENT DARK DIRS... : prints what was set (xfconf and gsettings), or nothing
    c=$1 dk=$2; shift 2
    ( CUR=$c; export CUR; PATH=$SB:$PATH; ICON_DIRS="$*"; dark=$dk
      eval "$(sed -n '/^icon_theme_repair() {/,/^}/p' "$LD")"
      icon_theme_repair 2>/dev/null ) | tr '\n' ' '
}
check icon-theme-missing-gets-default 'xfconf elementary-xfce gsettings elementary-xfce ' 'icon_case Tango 0 "$I"'
check icon-theme-missing-dark-gets-dark 'xfconf elementary-xfce-dark gsettings elementary-xfce-dark ' 'icon_case Tango 1 "$I"'
check icon-theme-empty-gets-default 'xfconf elementary-xfce gsettings elementary-xfce ' 'icon_case "" 0 "$I"'
check icon-theme-installed-stays '' 'icon_case Papirus 0 "$I"'
check icon-theme-installed-default-stays '' 'icon_case Adwaita 1 "$I"'
mkdir -p "$T/icons2/Adwaita"
check icon-theme-falls-back-to-adwaita 'xfconf Adwaita gsettings Adwaita ' 'icon_case Tango 0 "$T/icons2"'
check icon-theme-none-installed '' 'icon_case Tango 0 "$T/nothing"'
check icon-theme-launchd-calls-it-on-xfce 1 'grep -c "XFCE \] && icon_theme_repair" "$LD"'

# an XFCE icon theme change seen by the session's watcher asks the launcher (its FIFO) to write the
# GTK settings again: X11 GTK apps read the icon theme only from there
RT=$T/rt; mkdir -p "$RT"; mkfifo "$RT/launch"
printf '#!/bin/sh\ncase "$*" in *" -m"*) echo "set: /Gtk/CursorThemeName"; echo "set: /Net/IconThemeName" ;; esac\nexit 0\n' > "$SB/xfconf-query"
icons_case() {
    ( cat "$RT/launch" > "$T/got" & r=$!
      ( PATH=$SB:$PATH; XDG_CURRENT_DESKTOP=XFCE; XDG_RUNTIME_DIR=$RT; export XDG_CURRENT_DESKTOP XDG_RUNTIME_DIR
        eval "$(sed -n "/^cursor_src=\$(cat <<'CURSOR_EOF'/,/^CURSOR_EOF/{/CURSOR_EOF/d;p}" "$LD")"
        cursor_watch $$ ) 2>/dev/null
      sleep 0.3; kill $r 2>/dev/null; wait $r 2>/dev/null )
    tr '\n' ' ' < "$T/got"
}
check icons-change-asks-the-launcher '!icons ' 'icons_case'
check icons-launcher-writes-the-settings 1 'grep -c "^        '"'"'!icons'"'"') gtk_settings;" "$LD"'

echo
if [ $fail = 0 ]; then echo "all ok"; else echo "FAILED"; fi
exit $fail
