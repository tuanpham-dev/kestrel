#!/bin/sh
# Tests the several-apps install of kestrel-desktopd (guest/session/bin/kestrel-desktopd) on the PC, without root and without a
# package manager: the blocks between its marker comments are extracted and run against stubs.  sh tools/test-desktopd-multi.sh
#   multi record     the record's text and its functions
#   multi classify   which failed step goes to single mode, to the whole selection, to a row
#   multi target     multi_ok (the ids of a multi:LIST)
#   multi operation  install_multi, multi_single, multi_end (with a stub pipeline and stub tools)
#   handle_multi     what a request of the multi shape is answered
#
# The tablet's checks of the test switches: with the installer started as root with KESTREL_DESKTOPD_TEST=1,
#   $work/test-break-app          ids, space separated: a package that does not exist is added to theirs
#   $work/test-unreachable-source an id: its source check cannot reach the vendor
#   $work/test-fail-deb           apt only: the path of a root-owned .deb inside $work, part of the combined run
# where $work is /run/kestrel-desktopd. A .deb whose postinst fails (its name is kestrel-test-failing) is made with:
#   d=$(mktemp -d); mkdir -p "$d/DEBIAN"
#   printf 'Package: kestrel-test-failing\nVersion: 1\nArchitecture: all\nMaintainer: test <t@example.invalid>\nDescription: fails\n' > "$d/DEBIAN/control"
#   printf '#!/bin/sh\nexit 1\n' > "$d/DEBIAN/postinst"; chmod 755 "$d/DEBIAN/postinst"
#   dpkg-deb --build "$d" kestrel-test-failing.deb       # then, as root: cp it to /run/kestrel-desktopd/test-fail.deb and
#   echo /run/kestrel-desktopd/test-fail.deb > /run/kestrel-desktopd/test-fail-deb       # remove both afterwards (and the package: dpkg --purge --force-all kestrel-test-failing)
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

run=$T/run work=$T/work LOG=$T/log status=$run/status
mkdir -p "$run" "$work"
: > "$LOG"
ORDER=$T/order            # what happened, in order (stubs write to it)
: > "$ORDER"
put_run() { # DEST TEXT
    printf '%s\n' "$2" > "$1"
    case "$1" in */multi-record) echo "record" >> "$ORDER" ;; esac
}
say() { { printf 'say %s' "$*"; [ -e "$work/.desktop-phase" ] && printf ' (phase present)' || printf ' (phase gone)'; echo; } >> "$ORDER"; put_run "$status" "$*"; }

# the catalog stub: ids a b c d ... as the list; their packages are the ids
LISTED=" gimp vlc inkscape krita google-chrome nope-not-here "
for n in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16; do LISTED="$LISTED""a$n "; done
valid_app() { case "$LISTED" in *" $1 "*) return 0 ;; esac; return 1; }
eval "$(block 'multi target')"

# ---- multi_ok
check target-ok 'ok 2' 'multi_ok gimp,vlc && echo "ok $MULTI_N"'
check target-one 'ok 1' 'multi_ok gimp && echo "ok $MULTI_N"'
check target-unknown 'no' 'multi_ok gimp,nope && echo ok || echo no'
check target-repeated 'no' 'multi_ok gimp,vlc,gimp && echo ok || echo no'
check target-empty-part 'no' 'multi_ok gimp,,vlc && echo ok || echo no'
check target-trailing-comma 'no' 'multi_ok gimp, && echo ok || echo no'
check target-path 'no' 'multi_ok ../x,gimp && echo ok || echo no'
check target-15 'ok 15' 'multi_ok a1,a2,a3,a4,a5,a6,a7,a8,a9,a10,a11,a12,a13,a14,a15 && echo "ok $MULTI_N"'
check target-16 'no' 'multi_ok a1,a2,a3,a4,a5,a6,a7,a8,a9,a10,a11,a12,a13,a14,a15,a16 && echo ok || echo no'

# ---- handle_multi: answers (stubs for what it starts)
eval "$(sed -n '/^handle_multi() {/,/^}/p' "$src")"
start_install() { echo "start $1 $2"; }
cancel_install() { echo "cancel $1"; }
size_of() { echo "size $1"; }
busy() { [ -e "$work/.desktop-phase" ]; }
busy_answer() { echo "busy-answer"; }
rm -f "$work/.desktop-phase" "$status" "$run/desktop-size"
hm() { rm -f "$status" "$run/desktop-size"; handle_multi "$@" 2>&1; cat "$status" "$run/desktop-size" 2>/dev/null; }
check hm-install 'start multi:gimp,vlc#t1 2' 'hm install multi:gimp,vlc t1'
check hm-install-unknown 'v2 failed multi:gimp,nope#t3 0 The apps could not be installed together: the request was not understood.' 'hm install multi:gimp,nope t3'
check hm-install-repeated 'v2 failed multi:gimp,gimp#t3 0 The apps could not be installed together: the request was not understood.' 'hm install multi:gimp,gimp t3'
check hm-install-one 'v2 failed multi:gimp#t4 0 The apps could not be installed together: the request was not understood.' 'hm install multi:gimp t4'
check hm-install-16 'v2 failed multi:a1,a2,a3,a4,a5,a6,a7,a8,a9,a10,a11,a12,a13,a14,a15,a16#t5 0 The apps could not be installed together: the request was not understood.' 'hm install multi:a1,a2,a3,a4,a5,a6,a7,a8,a9,a10,a11,a12,a13,a14,a15,a16 t5'
check hm-install-no-token 'refused: v2 install multi:gimp,vlc (no token)' 'hm install multi:gimp,vlc ""'
check hm-install-bad-shape 'refused: v2 install multi:Gimp,vlc' 'hm install multi:Gimp,vlc t1'
check hm-size 'size multi:gimp#s1' 'hm size multi:gimp s1'
check hm-size-unknown 'multi:gimp,nope#s2 failed' 'hm size multi:gimp,nope s2'
check hm-size-no-token 'refused: v2 size multi:gimp (no token)' 'hm size multi:gimp ""'
check hm-cancel-token 'cancel multi:gimp,vlc#c1' 'hm cancel multi:gimp,vlc c1'
check hm-cancel-no-token 'cancel multi:gimp,vlc' 'hm cancel multi:gimp,vlc ""'
check hm-status-refused 'refused: v2 status multi:gimp,vlc' 'hm status multi:gimp,vlc ""'
check hm-remove-refused 'refused: v2 remove multi:gimp,vlc' 'hm remove multi:gimp,vlc ""'
# while another operation runs, an unreadable install request leaves the running line alone
echo download > "$work/.desktop-phase"
echo 'v2 running app:krita#k 1 download 5 0 0 Downloading' > "$status"
check hm-install-busy-keeps-line 'busy-answer
v2 running app:krita#k 1 download 5 0 0 Downloading' 'handle_multi install multi:gimp,nope t3; cat "$status"'
rm -f "$work/.desktop-phase" "$status"

# ---- the record
eval "$(block 'multi record')"
REC_TOKEN=t1
rec_init gimp vlc inkscape krita
rec_state running combined
check rec-initial 'v2 multi t1 running combined
app gimp waiting
app vlc waiting
app inkscape waiting
app krita waiting' 'cat "$run/multi-record"'
rec_set gimp installed
rec_set vlc failed "A package could not be found."
rec_set inkscape installing
rec_set krita none
check rec-mixed 'v2 multi t1 running combined
app gimp installed
app vlc failed A package could not be found.
app inkscape installing
app krita none' 'cat "$run/multi-record"'
check rec-status 'failed' 'rec_status vlc'
rec_none_left
rec_all "Not enough space: these 4 apps need about 900 MB and 100 MB is free."
rec_state failed combined
check rec-final-failed 'v2 multi t1 failed combined
app gimp installed
app vlc failed A package could not be found.
app inkscape none
app krita none
all Not enough space: these 4 apps need about 900 MB and 100 MB is free.' 'cat "$run/multi-record"'
check rec-sentence-with-regex-chars 'app gimp failed a \& b \1 /x' 'REC_ALL=; rec_init gimp; rec_set gimp failed "a \& b \1 /x"; cat "$run/multi-record" | sed -n 2p'

# ---- classification: each row of the classify table, from canned text of the failed step only
eval "$(block 'multi classify')"
cl() { MODE=$1; shift; classify "$@"; }
NF_APT='E: Unable to locate package kestrel-test-no-such-package'
NF_404='E: Failed to fetch http://deb.debian.org/debian/pool/main/v/vlc/vlc_3.deb  404  Not Found [IP: 1.2.3.4 80]'
NET='Err:1 https://deb.debian.org/debian trixie InRelease
  Could not resolve host: deb.debian.org'
for mode in combined single; do
    if [ $mode = combined ]; then nf=single; else nf=notfound; fi
    check "cl-$mode-updating" all "cl $mode updating 0 download ''"
    check "cl-$mode-updating-stalled" all "cl $mode updating 1 download ''"
    check "cl-$mode-measuring" all "cl $mode measuring 0 download 'E: whatever'"
    check "cl-$mode-freespace" all "cl $mode freespace 0 download ''"
    check "cl-$mode-space" all "cl $mode space 0 download ''"
    check "cl-$mode-applist" all "cl $mode applist 0 download ''"
    check "cl-$mode-listing-notfound" $nf "cl $mode listing 0 download '$NF_APT'"
    check "cl-$mode-listing-dnf-notfound" $nf "cl $mode listing 0 download 'Error: Unable to find a match: foo'"
    check "cl-$mode-listing-pacman-notfound" $nf "cl $mode listing 0 download 'error: target not found: foo'"
    check "cl-$mode-listing-other" all "cl $mode listing 0 download 'E: Some odd failure'"
    check "cl-$mode-listing-network" all "cl $mode listing 0 download '$NET'"
    check "cl-$mode-downloading-stalled" all "cl $mode downloading 1 download ''"
    check "cl-$mode-downloading-network" all "cl $mode downloading 0 download '$NET'"
    check "cl-$mode-downloading-failed-fetch" all "cl $mode downloading 0 download 'E: Failed to fetch http://x/a.deb  Connection failed'"
    check "cl-$mode-downloading-404" $nf "cl $mode downloading 0 download '$NF_404'"
    check "cl-$mode-downloading-no-candidate" $nf "cl $mode downloading 0 download 'E: Package vlc has no installation candidate'"
    check "cl-$mode-downloading-pacman-404" $nf "cl $mode downloading 0 download \"error: failed retrieving file 'x.pkg.tar.zst' from m : The requested URL returned error: 404\""
    check "cl-$mode-downloading-diskfull" all "cl $mode downloading 0 download 'E: Write error - write (28: No space left on device)'"
    check "cl-$mode-downloading-other" all "cl $mode downloading 0 download 'E: strange'"
    check "cl-$mode-signature" all "cl $mode downloading 0 download 'W: GPG error: NO_PUBKEY 1234'"
    check "cl-$mode-unknown-step" all "cl $mode frobnicating 0 download 'whatever'"
    check "cl-$mode-installing" judge "cl $mode installing 0 install 'dpkg: error processing package vlc'"
    check "cl-$mode-install-phase" judge "cl $mode downloading 0 install ''"
    check "cl-$mode-cancel" cancel "cl $mode cancel 0 download ''"
done
# a single-mode step whose own text is clean while the whole log holds "Unable to locate package": only the step's text is judged
printf '%s\n' "$NF_APT" > "$T/biglog"
printf 'kestrel-desktopd: single mode: gimp\n' >> "$T/biglog"
off=$(wc -c < "$T/biglog")
echo 'E: some other trouble' >> "$T/biglog"
check cl-single-segment-only all 'MODE=single; classify downloading 0 download "$(tail -c +$((off + 1)) "$T/biglog")"'
check cl-single-whole-log-would-differ notfound 'MODE=single; classify downloading 0 download "$(cat "$T/biglog")"'

# ---- the operation, with a stub pipeline and stub tools
eval "$(sed -n '/^mids() /p' "$src")"
eval "$(block 'multi operation')"
# (multi_judge asks the bundle step for a failed unpack: none here; tools/test-desktopd-bundle.sh tests that)
eval "$(block 'bundle step')"
KESTREL_DESKTOPD_TEST=
PM=dnf
V=2
NAMES_apt=
app_name() { echo "$1"; }
distro_name() { echo Debian; }
test_proxy() { :; }
unlock_pacman() { :; }
prepare_repos() { :; }
pm_repair() { echo "pm_repair" >> "$ORDER"; }
cached_bytes() { echo 0; }
progress() { echo "progress $* (phase $(cat "$work/.desktop-phase" 2>/dev/null))" >> "$ORDER"; }
apt_phase() { echo "apt_phase $*" >> "$ORDER"; stalled=0; step_rc=0; log_off=0; return ${UPDATE_RC:-0}; }
app_source_check() { echo "source-check $APP" >> "$ORDER"; [ -z "$SRC_LOG" ] || printf '%s\n' "$SRC_LOG" >> "$LOG"; case " $SRC_FAIL " in *" $APP "*) return 1 ;; esac; return 0; }
failure_text() { echo "FAILURE TEXT"; }
pl_fail() { FIN=fail FIN_STEP=$1 FIN_RC=${PL_RC:-1}; FIN_TEXT=${2:-FAILURE TEXT}; }
# the apps' states: $T/state holds "ID STATE" lines
app_state() { awk -v i="$1" '$1 == i { print $2 }' "$T/state"; }
set_state() { awk -v i="$1" -v s="$2" '$1 != i { print } END { print i " " s }' "$T/state" > "$T/state.new"; mv "$T/state.new" "$T/state"; }
# kestrel-app: logs what it was asked
cat > "$T/kestrel-app" <<'EOF'
#!/bin/sh
echo "kestrel-app $*" >> "$ORDER"
exit 0
EOF
chmod 755 "$T/kestrel-app"
export ORDER
apptool() { echo "$T/kestrel-app"; }
# pipeline stub: the outcomes of its calls, one per line in $T/pipe, each "ok" | "fail STEP RC" | "cancel"; an ok marks LEFT installed.
pipeline() { # NAME
    echo "pipeline $1 LEFT=[$(echo $LEFT)] mode=$MODE phase=$(cat "$work/.desktop-phase" 2>/dev/null || echo none)" >> "$ORDER"
    set -- $(sed -n 1p "$T/pipe"); sed -i 1d "$T/pipe"
    FIN= FIN_TEXT= FIN_STEP= FIN_RC= FIN_END=0
    case "$1" in
        ok) FIN=ok; for p in $LEFT; do set_state "$p" installed; done ;;
        cancel) FIN=cancel FIN_STEP=cancel; touch "$work/.desktop-cancel-seen" ;;
        fail) FIN=fail FIN_STEP=$2 FIN_RC=$3 FIN_TEXT="FIN TEXT of $2"; case "$2" in installing) echo install > "$work/.desktop-phase" ;; esac ;;
    esac
    # a step's own log text
    printf '%s\n' "${PIPE_LOG:-}" >> "$LOG"; log_off=$(( $(wc -c < "$LOG") - $(printf '%s\n' "${PIPE_LOG:-}" | wc -c) ))
    [ -z "$PIPE_CANCEL_AFTER" ] || { [ "$PIPE_CANCEL_AFTER" != "$PIPE_N" ] || : ; }
}
multi_cancelled() { [ -e "$work/.desktop-cancel" ] || return 1; rm -f "$work/.desktop-cancel"; return 0; }
start_op() { # IDS PIPE_LINES...: runs install_multi for IDS with the stub pipeline outcomes
    ids=$1; shift
    : > "$ORDER"; : > "$LOG"; rm -f "$status" "$run/multi-record" "$work/.desktop-cancel"
    printf '%s\n' "$@" > "$T/pipe"
    echo download > "$work/.desktop-phase"
    : > "$T/state"
    for i in $(echo "$ids" | tr ',' ' '); do set_state "$i" missing; done
    for kv in $STATES; do set_state "${kv%%=*}" "${kv#*=}"; done
    install_multi "multi:$ids#t9" > /dev/null 2>&1
}
last_say() { grep '^say ' "$ORDER" | tail -n 1; }
STATES=

# combined, all well
STATES= start_op gimp,vlc ok
check op-done-status 'say v2 done multi:gimp,vlc#t9 (phase present)' 'last_say'
check op-done-record 'v2 multi t9 done combined
app gimp installed
app vlc installed' 'cat "$run/multi-record"'
check op-done-phase-removed-last 'gone' '[ -e "$work/.desktop-phase" ] && echo present || echo gone'
# the order at the end: the final record, then the final line, then the phase file
check op-order-record-before-line 'record
say v2 done multi:gimp,vlc#t9 (phase present)' 'grep -n "" "$ORDER" | grep -A0 "^[0-9]*:\(record\|say\)" | tail -n 2 | sed "s/^[0-9]*://"'
check op-pipeline-called-once 'pipeline set: LEFT=[gimp vlc] mode=combined phase=download' 'grep "^pipeline" "$ORDER"'

# one of the apps is installed already, one unavailable
STATES="vlc=installed krita=unavailable" start_op gimp,vlc,krita ok
check op-mixed-record 'v2 multi t9 done combined
app gimp installed
app vlc installed
app krita failed krita is not available on Debian.' 'cat "$run/multi-record"'
check op-mixed-pipeline-set 'pipeline set: LEFT=[gimp] mode=combined phase=download' 'grep "^pipeline" "$ORDER"'
# nothing to do but patches: no update, no pipeline
STATES="gimp=unpatched" start_op gimp,vlc
STATES="gimp=unpatched vlc=installed" start_op gimp,vlc
check op-patch-only-no-pipeline '' 'grep "^pipeline\|apt_phase" "$ORDER"'
check op-patch-only-patched 'kestrel-app __patch gimp' 'grep "^kestrel-app __patch" "$ORDER"'
check op-patch-only-record 'v2 multi t9 done combined
app gimp failed Kestrel'"'"'s options could not be applied.
app vlc installed' 'cat "$run/multi-record"'

# combined: a package cannot be found -> single mode; vlc has none, the others go on
PIPE_LOG='E: Unable to locate package kestrel-test-no-such-package'
STATES= start_op gimp,vlc,inkscape "fail listing 100" "ok" "fail listing 100" "ok"
check op-single-record 'v2 multi t9 done single
app gimp installed
app vlc failed A package could not be found.
app inkscape installed' 'cat "$run/multi-record"'
check op-single-calls 'pipeline set: LEFT=[gimp vlc inkscape] mode=combined phase=download
pipeline set: LEFT=[gimp] mode=single phase=download
pipeline set: LEFT=[vlc] mode=single phase=download
pipeline set: LEFT=[inkscape] mode=single phase=download' 'grep "^pipeline" "$ORDER"'
check op-single-log-lines 'kestrel-desktopd: single mode: gimp
kestrel-desktopd: single mode: vlc
kestrel-desktopd: single mode: inkscape' 'grep "^kestrel-desktopd: single mode" "$LOG"'
check op-single-final-line 'say v2 done multi:gimp,vlc,inkscape#t9 (phase present)' 'last_say'
# both apps broken
STATES= start_op gimp,vlc "fail listing 100" "fail listing 100" "fail listing 100"
check op-single-both-failed 'v2 multi t9 done single
app gimp failed A package could not be found.
app vlc failed A package could not be found.' 'cat "$run/multi-record"'
PIPE_LOG=
# single mode: the slot is claimed again for every app (a previous app left it as install)
PIPE_LOG='E: Unable to locate package x'
STATES= start_op gimp,vlc "fail listing 100" "fail installing 1" "ok"
check op-single-phase-rewritten 'pipeline set: LEFT=[gimp vlc] mode=combined phase=download
pipeline set: LEFT=[gimp] mode=single phase=download
pipeline set: LEFT=[vlc] mode=single phase=download' 'grep "^pipeline" "$ORDER"'
check op-single-install-failure-judged 'v2 multi t9 done single
app gimp failed The install did not finish.
app vlc installed' 'cat "$run/multi-record"'
PIPE_LOG=

# the phase file stays while the record and the final line are written, on every path
check op-phase-present-at-last-say 'say v2 done multi:gimp,vlc#t9 (phase present)' 'last_say'
# a cancel between two apps in single mode: the next app does not start, the slot is held until the final line
PIPE_LOG='E: Unable to locate package x'
cancel_between() { : > "$work/.desktop-cancel"; }
STATES= start_op gimp,vlc,inkscape "fail listing 100" "ok"
# (the stub pipeline above does not cancel by itself: send a cancel flag while the first app runs)
pipeline_real=$(type pipeline >/dev/null 2>&1; echo)
orig_pipeline() { :; }
pipeline() {
    echo "pipeline $1 LEFT=[$(echo $LEFT)] mode=$MODE phase=$(cat "$work/.desktop-phase" 2>/dev/null || echo none)" >> "$ORDER"
    set -- $(sed -n 1p "$T/pipe"); sed -i 1d "$T/pipe"
    FIN= FIN_TEXT= FIN_STEP= FIN_RC= FIN_END=0
    case "$1" in
        ok) FIN=ok; for p in $LEFT; do set_state "$p" installed; done; [ "$MODE" = single ] && [ -n "$CANCEL_AFTER_FIRST" ] && : > "$work/.desktop-cancel" ;;
        fail) FIN=fail FIN_STEP=$2 FIN_RC=$3 FIN_TEXT="FIN TEXT of $2" ;;
        cancel) FIN=cancel FIN_STEP=cancel ;;
    esac
    printf '%s\n' "${PIPE_LOG:-}" >> "$LOG"; log_off=$(( $(wc -c < "$LOG") - $(printf '%s\n' "${PIPE_LOG:-}" | wc -c) ))
}
CANCEL_AFTER_FIRST=1 STATES= start_op gimp,vlc,inkscape "fail listing 100" "ok"
check op-cancel-between-record 'v2 multi t9 cancelled single
app gimp installed
app vlc none
app inkscape none' 'cat "$run/multi-record"'
check op-cancel-between-line 'say v2 failed multi:gimp,vlc,inkscape#t9 0 Cancelled (phase present)' 'last_say'
check op-cancel-between-no-second-app 'pipeline set: LEFT=[gimp vlc inkscape] mode=combined phase=download
pipeline set: LEFT=[gimp] mode=single phase=download' 'grep "^pipeline" "$ORDER"'
check op-cancel-phase-removed-last 'gone' '[ -e "$work/.desktop-phase" ] && echo present || echo gone'
CANCEL_AFTER_FIRST=
PIPE_LOG=
# a cancel in the combined run (FIN=cancel): state cancelled, apps without a result
STATES= start_op gimp,vlc "cancel"
check op-cancel-record 'v2 multi t9 cancelled combined
app gimp none
app vlc none' 'cat "$run/multi-record"'
check op-cancel-line 'say v2 failed multi:gimp,vlc#t9 0 Cancelled (phase present)' 'last_say'
# a whole-selection failure
STATES= start_op gimp,vlc "fail space 0"
check op-whole-record 'v2 multi t9 failed combined
app gimp none
app vlc none
all FIN TEXT of space' 'cat "$run/multi-record"'
check op-whole-line 'say v2 failed multi:gimp,vlc#t9 0 FIN TEXT of space (phase present)' 'last_say'
# an install-phase failure of the combined run: one repair, then each app is judged by its files
STATES= start_op gimp,vlc "fail installing 100"
check op-install-fail-repair-once '1' 'grep -c "^pm_repair" "$ORDER"'
check op-install-fail-not-single 'pipeline set: LEFT=[gimp vlc] mode=combined phase=download' 'grep "^pipeline" "$ORDER"'
check op-install-fail-record 'v2 multi t9 done combined
app gimp failed The install did not finish.
app vlc failed The install did not finish.' 'cat "$run/multi-record"'
# the package manager finished but one app is not complete: no repair, "is not complete"
STATES= start_op gimp,vlc "fail installing 0"
check op-incomplete-no-repair '0' 'grep -c "^pm_repair" "$ORDER"'
check op-incomplete-record 'v2 multi t9 done combined
app gimp failed The package manager finished, but gimp is not complete.
app vlc failed The package manager finished, but vlc is not complete.' 'cat "$run/multi-record"'
# the entries of sources of apps that are not installed go at the end (state missing only)
STATES= start_op gimp,vlc "fail space 0"
check op-repo-remove-at-end 'kestrel-app __repo-remove gimp
kestrel-app __repo-remove vlc' 'grep "^kestrel-app __repo-remove" "$ORDER"'
# unreachable source: update succeeds, so only that app fails
SRC_FAIL=google-chrome
STATES= start_op gimp,google-chrome "ok"
check op-unreachable-record 'v2 multi t9 done combined
app gimp installed
app google-chrome failed The source could not be reached.' 'cat "$run/multi-record"'
check op-unreachable-repo-removed-before-update before 'awk "/__repo-remove google-chrome/ { if (!r) r = NR } /^apt_phase/ { if (!a) a = NR } END { print (r && r < a) ? \"before\" : \"after\" }" "$ORDER"'
SRC_FAIL=
# a signature failure of the source check is that app's row (no unreachable list), and its entry goes
SRC_FAIL=google-chrome SRC_LOG='W: GPG error: https://dl.google.com/linux/chrome/deb stable InRelease: NO_PUBKEY 4EB27DB2A3B88B8B'
STATES= start_op gimp,google-chrome "ok"
check op-signature-record 'v2 multi t9 done combined
app gimp installed
app google-chrome failed The source'"'"'s signature could not be checked.' 'cat "$run/multi-record"'
check op-signature-repo-removed 'kestrel-app __repo-remove google-chrome
kestrel-app __repo-remove google-chrome' 'grep "^kestrel-app __repo-remove" "$ORDER"'
# the same text before the check (an older line of the log) does not turn an unreachable source into a signature failure
SRC_FAIL=google-chrome SRC_LOG=
STATES= start_op gimp,google-chrome "ok"
check op-unreachable-not-signature 'v2 multi t9 done combined
app gimp installed
app google-chrome failed The source could not be reached.' 'cat "$run/multi-record"'
SRC_FAIL= SRC_LOG=
# the update fails: the whole selection, no row failure
UPDATE_RC=1
STATES= start_op gimp,google-chrome "ok"
UPDATE_RC=
check op-update-failed-record 'v2 multi t9 failed combined
app gimp none
app google-chrome none
all FAILURE TEXT' 'cat "$run/multi-record"'

# ---- packages of a set (the union of the ids' packages), the test switches
eval "$(sed -n '/^break_pkgs() {/,/^}/p;/^packages() {/,/^}/p;/^aid() /p' "$src")"
cat > "$T/kestrel-app" <<'STUB'
#!/bin/sh
case "$1" in __pkgs) case "$2" in libreoffice) echo "lo-writer lo-calc";; gimp) echo gimp;; vlc) echo "vlc gimp";; *) exit 1;; esac ;; esac
STUB
PM=apt MODE=combined KESTREL_DESKTOPD_TEST=1
rm -f "$work/test-break-app" "$work/test-fail-deb"
LEFT=" gimp vlc"
check pk-set-union 'gimp vlc' 'packages set:'
LEFT=libreoffice
check pk-set-one 'lo-writer lo-calc' 'packages set:'
LEFT=nope
check pk-set-unknown-id-fails 'rc 1' 'packages set: >/dev/null; echo rc $?'
LEFT="gimp vlc"
echo vlc > "$work/test-break-app"
check pk-break-app 'gimp vlc kestrel-test-no-such-package' 'packages set:'
echo "inkscape krita" > "$work/test-break-app"
check pk-break-app-other-id 'gimp vlc' 'packages set:'
echo gimp > "$work/test-break-app"
check pk-break-app-app 'gimp kestrel-test-no-such-package' 'packages app:gimp'
rm -f "$work/test-break-app"
touch "$work/failing.deb"; echo "$work/failing.deb" > "$work/test-fail-deb"
check pk-fail-deb-combined "gimp vlc $work/failing.deb" 'packages set:'
MODE=single
check pk-fail-deb-not-single 'gimp vlc' 'packages set:'
MODE=combined; PM=dnf
check pk-fail-deb-apt-only 'gimp vlc' 'packages set:'
PM=apt; echo "/etc/passwd" > "$work/test-fail-deb"
check pk-fail-deb-only-inside-work 'gimp vlc' 'packages set:'
KESTREL_DESKTOPD_TEST=
check pk-switches-need-test-env 'gimp vlc' 'echo /x > "$work/test-break-app"; packages set:'
rm -f "$work/test-break-app" "$work/test-fail-deb"

# ---- the real pipeline (stub package-manager steps that write canned log text), claim_slot, start_install, cancel_install, size jobs
# Each runs in a subshell: the stubs above stay out of it.
real_pipe() { # PM IDLIST SCENARIO: runs the real pipeline for set:; prints "FIN FIN_STEP classification"
    (
        PM=$1 LEFT=$2 name=set: SNAME=multi:x#t MODE=combined SEGLOG=1 PL_UPDATE=0 APP= APPNAME= V=2 KESTREL_DESKTOPD_TEST=
        eval "$(sed -n '/^# --- the pipeline:/,/^# --- end pipeline/p' "$src")"
        eval "$(sed -n '/^seg_text() /p;/^seg_file() {/,/^}/p;/^cancel_seen() {/,/^}/p' "$src")"
        eval "$(block 'multi classify')"
        : > "$LOG"; rm -f "$work/.desktop-cancel" "$work/.desktop-measure"; echo download > "$work/.desktop-phase"
        packages() { echo "gimp vlc"; }
        target_desktop() { :; }
        target_ok() { return 0; }
        progress() { :; }
        multi_installing() { :; }
        pm_repair() { :; }
        pm_download() { :; }
        pm_install() { :; }
        mark() { :; }
        speed_restore() { :; }
        measure_has() { return 1; }
        cached_bytes() { echo 0; }
        free_bytes() { echo 99999999999; }
        last_error() { echo; }
        failure_text() { echo "FT"; }
        apptool() { echo /bin/true; }
        # (no bundle in these selections: tools/test-desktopd-bundle.sh runs the pipeline with one)
        bundle_ids() { BUNDLES= BFILES= BUNDLE_SIZE=0 BUNDLE_ERR=; }
        bundle_need() { echo 0; }
        runlog() { :; }
        export_dummy=1
        log_off=0 step_rc=0 stalled=0 total_b=0 done_b=0 SELF=/bin/true
        # the steps: pm_uris (the listing) writes the canned text, apt_phase answers the others
        pm_uris() {
            log_off=$(wc -c < "$LOG"); printf '%s\n' "$LISTING" >> "$LOG"; step_rc=$LISTING_RC
            [ -z "$CANCEL_AT_LISTING" ] || : > "$work/.desktop-cancel"
            cancel_seen && return 1
            return 0
        }
        apt_phase() { # PHASE NAME CMD...
            stalled=0; step_rc=0
            case "$step" in
                measuring) echo "1000 2000" > "$work/.desktop-measure" ;;
                downloading) log_off=$(wc -c < "$LOG"); printf '%s\n' "$DOWNLOAD_TEXT" >> "$LOG"; step_rc=${DOWNLOAD_RC:-0}; return $step_rc ;;
            esac
            return 0
        }
        pipeline set:
        c=$(classify "$FIN_STEP" "$stalled" "$(cat "$work/.desktop-phase")" "$(seg_text)")
        echo "$FIN $FIN_STEP $c"
    )
}
check rp-apt-listing-notfound 'fail listing single' 'LISTING="E: Unable to locate package vlc" LISTING_RC=100 real_pipe apt "gimp vlc"'
check rp-dnf-listing-notfound 'fail listing single' 'LISTING="Error: Unable to find a match: vlc" LISTING_RC=1 real_pipe dnf "gimp vlc"'
check rp-pacman-listing-notfound 'fail listing single' 'LISTING="error: target not found: vlc" LISTING_RC=1 real_pipe pacman "gimp vlc"'
check rp-apt-listing-other 'fail listing all' 'LISTING="E: odd" LISTING_RC=100 real_pipe apt "gimp vlc"'
check rp-dnf-listing-ok 'ok  judge' 'LISTING="Transaction Summary:
Install 2 Packages" LISTING_RC=1 real_pipe dnf "gimp vlc"'
check rp-apt-download-404 'fail downloading single' 'LISTING= LISTING_RC=0 DOWNLOAD_TEXT="E: Failed to fetch http://x/vlc.deb  404  Not Found" DOWNLOAD_RC=100 real_pipe apt "gimp vlc"'
check rp-apt-clean 'ok  judge' 'LISTING= LISTING_RC=0 DOWNLOAD_TEXT= real_pipe apt "gimp vlc"'
check rp-cancel-at-listing 'cancel cancel cancel' 'CANCEL_AT_LISTING=1 LISTING= LISTING_RC=0 real_pipe apt "gimp vlc"'

# claim_slot and start_install: the record goes only when the slot is claimed
slot_test() { # SCENARIO
    (
        eval "$(sed -n '/^claim_slot() {/,/^}/p;/^kill_size() {/,/^}/p;/^start_install() {/,/^}/p;/^busy() /p' "$src")"
        aid() { AID=${1#app:}; }
        app_state() { echo "${APPSTATE:-missing}"; }
        app_name() { echo "$1"; }
        distro_name() { echo Debian; }
        progress() { :; }
        busy_answer() { echo "busy-answer $1"; }
        install_multi() { echo "multi $1" >> "$T/started"; }
        install_desktop() { echo "desktop $1" >> "$T/started"; }
        rm -f "$work/.desktop-phase" "$T/started" "$status"
        echo "v2 multi t0 done combined" > "$run/multi-record"; echo old > "$work/.multi-size-token"
        case "$1" in
            busy) echo install > "$work/.desktop-phase"; echo 'v2 running app:krita#k 1 install 5 0 0 Installing' > "$work/.desktop-line"; start_install multi:gimp,vlc#t1 2 2>/dev/null ;;
            unavailable) APPSTATE=unavailable start_install app:krita#t2 2 ;;
            claim) start_install multi:gimp,vlc#t3 2; wait ;;
        esac
        echo "record=$([ -e "$run/multi-record" ] && echo kept || echo gone) phase=$(cat "$work/.desktop-phase" 2>/dev/null || echo none) token=[$(cat "$work/.multi-size-token")] started=$(cat "$T/started" 2>/dev/null | tr '\n' ,)"
    )
}
check slot-busy-keeps-record 'busy-answer 2
record=kept phase=install token=[old] started=' 'slot_test busy'
check slot-unavailable-keeps-record 'record=kept phase=none token=[old] started=' 'slot_test unavailable'
check slot-claim-drops-record 'record=gone phase=download token=[] started=multi multi:gimp,vlc#t3,' 'slot_test claim'

# cancel_install with multi names
cancel_test() { # RUNNING_NAME PHASE TARGET
    (
        eval "$(sed -n '/^cancel_install() {/,/^}/p' "$src")"
        busy() { return 0; }
        busy_answer() { echo "busy-answer"; }
        kill_apt() { echo "kill $1"; }
        echo "$1 1 download 5 0 0 x" > "$work/.desktop-line"; echo "$2" > "$work/.desktop-phase"
        rm -f "$work/.desktop-cancel" "$work/.desktop-apt-pid"; echo 4242 > "$work/.desktop-apt-pid"
        cancel_install "$3" 2>/dev/null
        echo "cancel-flag=$([ -e "$work/.desktop-cancel" ] && echo yes || echo no)"
    )
}
check cancel-multi-token 'kill 4242
cancel-flag=yes' 'cancel_test "multi:gimp,vlc#t1" download "multi:gimp,vlc#t1"'
check cancel-multi-no-token 'kill 4242
cancel-flag=yes' 'cancel_test "multi:gimp,vlc#t1" download "multi:gimp,vlc"'
check cancel-multi-other-token 'busy-answer
cancel-flag=no' 'cancel_test "multi:gimp,vlc#t1" download "multi:gimp,vlc#t2"'
check cancel-multi-other-ids 'busy-answer
cancel-flag=no' 'cancel_test "multi:gimp,vlc#t1" download "multi:gimp,inkscape"'
check cancel-multi-install-phase 'busy-answer
cancel-flag=no' 'cancel_test "multi:gimp,vlc#t1" install "multi:gimp,vlc#t1"'

# size jobs: the newest token answers, an install that starts first leaves no answer
size_test() { # SCENARIO
    (
        eval "$(sed -n '/^kill_size() {/,/^}/p;/^size_multi() {/,/^}/p;/^claim_slot() {/,/^}/p' "$src")"
        eval "$(sed -n '/^mids() /p' "$src")"
        eval "$(block 'bundle step')"
        test_proxy() { :; }
        cat > "$T/ka" <<'EOF'
#!/bin/sh
# (no entry is a bundle)
case $1 in __bundle-*) exit 3 ;; esac
shift
sleep ${INFO_SLEEP:-0}
for i in "$@"; do echo "$i missing 1 0 $i"; done
EOF
        chmod 755 "$T/ka"
        cat > "$T/self" <<'EOF'
#!/bin/sh
[ "$1" = __runsize ] && { sleep ${MEASURE_SLEEP:-0}; echo "1000 2000"; }
EOF
        chmod 755 "$T/self"
        apptool() { echo "$T/ka"; }
        SELF=$T/self PM=apt DNF= PACMAN_OPTS=
        rm -f "$run/desktop-size" "$work"/.multi-size*
        case "$1" in
            supersede) MEASURE_SLEEP=2 size_multi multi:gimp#s5; sleep 0.5; MEASURE_SLEEP=2 size_multi multi:inkscape#s6; sleep 3.5 ;;
            claimed) INFO_SLEEP=1 size_multi multi:gimp#s7; sleep 0.3; echo install > "$work/.desktop-phase"; claim_slot install; sleep 2.5 ;;
            plain) size_multi multi:gimp#s8; sleep 1.5 ;;
        esac
        cat "$run/desktop-size" 2>/dev/null || echo "no answer"
        echo "files: $(ls -a "$work" | grep -c '^\.multi-size\.s[0-9]')"
        rm -f "$work/.desktop-phase"
    )
}
check size-plain 'multi:gimp#s8 1000 2000 0
files: 0' 'size_test plain'
check size-superseded-newest-answers 'multi:inkscape#s6 1000 2000 0
files: 0' 'size_test supersede'
check size-install-starts-first-no-answer 'no answer
files: 0' 'size_test claimed'

# ---- pm_repair (apt): dpkg --configure -a, then apt's own repair of a package left half-installed (a kestrel-mesa upgrade
# that failed under the app's read-only Mesa), after kestrel-app's exclusion of that Mesa
repair_test() { # STATE: configured (dpkg --configure -a is enough) | half (apt-get -f install repairs) | same (--reinstall repairs) | stuck
    (
        PM=apt APT_NET=-onet LOG=$T/repair.log
        : > "$LOG"; : > "$ORDER"
        rb=$T/repair-bin; rm -rf "$rb"; mkdir -p "$rb"
        echo "$1" > "$rb/state"
        [ "$1" = clean ] && : > "$rb/fixed"
        eval "$(block 'pm repair')"
        runlog() { :; }
        apptool() { echo "$rb/kestrel-app"; }
        # stubs: dpkg --audit lists the package until a step that repairs this state ran; every command is written to $ORDER
        printf '#!/bin/sh\necho "kestrel-app $*" >> "%s"\n' "$ORDER" > "$rb/kestrel-app"
        printf '#!/bin/sh\ncase "$1" in\n--audit) [ -e "%s/fixed" ] || echo "kestrel-mesa  half-installed" ;;\n--configure) echo "dpkg $*" >> "%s"; [ "$(cat "%s/state")" = configured ] && : > "%s/fixed" ;;\nesac\nexit 0\n' "$rb" "$ORDER" "$rb" "$rb" > "$rb/dpkg"
        # apt-get: "half" is repaired by -f install (a newer candidate), "same" only by --reinstall (the version it has), "stuck" never
        printf '#!/bin/sh\necho "apt-get $*" >> "%s"\ncase "$(cat "%s/state"):$*" in half:*|same:*--reinstall*) : > "%s/fixed" ;; stuck:*) exit 100 ;; esac\nexit 0\n' "$ORDER" "$rb" "$rb" > "$rb/apt-get"
        printf '#!/bin/sh\necho "ii |bash"\n[ -e "%s/fixed" ] || echo "iHR|kestrel-mesa"\n' "$rb" > "$rb/dpkg-query"
        chmod +x "$rb/kestrel-app" "$rb/dpkg" "$rb/apt-get" "$rb/dpkg-query"
        PATH=$rb:$PATH
        if pm_repair; then echo "rc 0"; else echo "rc 1"; fi
        cat "$ORDER"
    )
}
check repair-configure-enough 'rc 0
kestrel-app __mesa-dpkg
dpkg --configure -a' 'repair_test configured'
check repair-half-installed 'rc 0
kestrel-app __mesa-dpkg
dpkg --configure -a
apt-get -f install -y -q --no-install-recommends -onet -o Dpkg::Options::=--force-confold' 'repair_test half'
check repair-same-version-reinstall 'rc 0
kestrel-app __mesa-dpkg
dpkg --configure -a
apt-get -f install -y -q --no-install-recommends -onet -o Dpkg::Options::=--force-confold
apt-get install --reinstall -y -q --no-install-recommends -onet -o Dpkg::Options::=--force-confold kestrel-mesa' 'repair_test same'
check repair-stuck-fails 'rc 1
kestrel-app __mesa-dpkg
dpkg --configure -a
apt-get -f install -y -q --no-install-recommends -onet -o Dpkg::Options::=--force-confold' 'repair_test stuck'
# nothing half-finished: nothing runs
check repair-clean 'rc 0' 'repair_test clean'

echo
if [ $fail = 0 ]; then echo "all ok"; else echo "FAILED"; fi
exit $fail
