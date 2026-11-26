#!/bin/sh
# Tests the postponed-install pieces on the PC (temp directory as KESTREL_ROOT, no root needed):
# kestrel-icon-cache (the icon-cache wrapper), kestrel-postponed (the job runner) and the stub speed_setup writes.
# Runs: sh tools/test-postponed.sh
here=$(cd "$(dirname "$0")/.." && pwd)
WRAP="$here/guest/session/bin/kestrel-icon-cache"
RUNNER="$here/guest/session/bin/kestrel-postponed"
T=$(mktemp -d)
trap 'chmod -R u+rwx "$T" 2>/dev/null; rm -rf "$T"' EXIT
fail=0
ok() { echo "ok   $1"; }
bad() { echo "FAIL $1${2:+: $2}"; fail=1; }
check() { # NAME  (test result in $?)
    if [ "$2" = 0 ]; then ok "$1"; else bad "$1" "$3"; fi
}

# ---------------------------------------------------------------- icon-cache wrapper
newroot() { # -> sets R: a fresh root with fake .real programs recording their arguments
    R=$T/root$$.$n; n=$((n + 1)); rm -rf "$R"
    mkdir -p "$R/usr/bin" "$R/usr/share/icons" "$R/etc/kestrel" "$R/var/log/kestrel"
    for p in gtk-update-icon-cache gtk4-update-icon-cache; do
        printf '#!/bin/sh\necho %s "$@" >> "%s/calls"\n' "$p" "$R" > "$R/usr/bin/$p.real"
        chmod +x "$R/usr/bin/$p.real"
    done
    : > "$R/calls"
}
n=0
theme() { # NAME [INHERITS]  makes a theme without a cache
    mkdir -p "$R/usr/share/icons/$1"
    { echo "[Icon Theme]"; echo "Name=$1"; [ -n "$2" ] && echo "Inherits=$2"; } > "$R/usr/share/icons/$1/index.theme"
}
wrap() { # NAME ARGS...   runs the wrapper as <NAME>, from a package script
    nm=$1; shift
    DPKG_MAINTSCRIPT_PACKAGE=pkg KESTREL_ROOT=$R KESTREL_ICON_CACHE_NAME=$nm sh "$WRAP" "$@"
}
wrap_user() { # NAME ARGS...   the same from a shell (no dpkg variables)
    nm=$1; shift
    env -u DPKG_MAINTSCRIPT_PACKAGE -u DPKG_RUNNING_VERSION KESTREL_ROOT=$R KESTREL_ICON_CACHE_NAME=$nm sh "$WRAP" "$@"
}
calls() { wc -l < "$R/calls" | tr -d ' '; }

newroot; theme elementary-xfce "hicolor"; theme other; theme hicolor
printf 'elementary-xfce\n' > "$R/etc/kestrel/icon-cache-themes"
wrap gtk4-update-icon-cache --force --quiet "$R/usr/share/icons/elementary-xfce"; test "$(calls)" = 1; check "listed theme runs the real program" $?
wrap gtk4-update-icon-cache --force --quiet "$R/usr/share/icons/hicolor"; test "$(calls)" = 2; check "hicolor always runs" $?
wrap gtk4-update-icon-cache --force --quiet "$R/usr/share/icons/other"; rc=$?
test "$rc" = 0 -a "$(calls)" = 2; check "unlisted theme: exit 0, real program not run" $?
grep -q 'skipped gtk4-update-icon-cache for other' "$R/var/log/kestrel/icon-cache.log" && test "$(wc -l < "$R/var/log/kestrel/icon-cache.log" | tr -d ' ')" = 1; check "unlisted theme: one line in icon-cache.log" $?
out=$(wrap gtk4-update-icon-cache -f -q "$R/usr/share/icons/other" 2>&1); test -z "$out"; check "unlisted theme: no output" $?

newroot; theme child "parent"; theme parent "grand, hicolor"; theme grand; theme unrelated
printf '# comment\n\nchild  # trailing\n' > "$R/etc/kestrel/icon-cache-themes"
wrap gtk4-update-icon-cache -f "$R/usr/share/icons/parent"; wrap gtk4-update-icon-cache -f "$R/usr/share/icons/grand"
test "$(calls)" = 2; check "parent and grandparent through Inherits run" $?
wrap gtk4-update-icon-cache -f "$R/usr/share/icons/unrelated"; test "$(calls)" = 2; check "unrelated theme skipped (comments in the list ok)" $?

newroot; theme a "b"; theme b "a"; theme c
echo a > "$R/etc/kestrel/icon-cache-themes"
wrap gtk4-update-icon-cache -f "$R/usr/share/icons/b"; wrap gtk4-update-icon-cache -f "$R/usr/share/icons/c"
test "$(calls)" = 1; check "Inherits loop ends" $?

newroot; theme other
wrap gtk4-update-icon-cache -f "$R/usr/share/icons/other"; test "$(calls)" = 1; check "missing list: real program runs" $?
echo none > "$R/etc/kestrel/icon-cache-themes"
KESTREL_ROOT=$R KESTREL_ICON_CACHE_ALL=1 KESTREL_ICON_CACHE_NAME=gtk4-update-icon-cache sh "$WRAP" -f "$R/usr/share/icons/other"
test "$(calls)" = 2; check "KESTREL_ICON_CACHE_ALL=1 runs the real program" $?
wrap gtk4-update-icon-cache -f; test "$(calls)" = 3; check "no directory argument: real program" $?
chmod 000 "$R/etc/kestrel/icon-cache-themes"
if [ "$(id -u)" != 0 ]; then
    wrap gtk4-update-icon-cache -f "$R/usr/share/icons/other"; test "$(calls)" = 4; check "unreadable list: real program" $?
fi
chmod 644 "$R/etc/kestrel/icon-cache-themes"

newroot; theme "my theme"; theme listed
echo listed > "$R/etc/kestrel/icon-cache-themes"
wrap gtk4-update-icon-cache --force --quiet "$R/usr/share/icons/my theme"; rc=$?
test "$rc" = 0 -a "$(calls)" = 0; check "directory with spaces (skipped)" $?
echo "my theme" > "$R/etc/kestrel/icon-cache-themes"
wrap gtk4-update-icon-cache --force --quiet "$R/usr/share/icons/my theme"; grep -q "my theme" "$R/calls"; check "directory with spaces (listed, arguments kept)" $?
echo listed > "$R/etc/kestrel/icon-cache-themes"
wrap gtk4-update-icon-cache -f -t "$R/usr/share/icons/listed"; grep -q -- "-f -t $R/usr/share/icons/listed" "$R/calls"; check "-f -t DIR arguments passed as given" $?

# only package-script calls for themes without a cache under /usr/share/icons are filtered
newroot; theme other; theme Adwaita; echo listed > "$R/etc/kestrel/icon-cache-themes"
wrap_user gtk4-update-icon-cache -f "$R/usr/share/icons/other"; test "$(calls)" = 1; check "not from a package script: real program runs" $?
DPKG_RUNNING_VERSION=1.22 KESTREL_ROOT=$R KESTREL_ICON_CACHE_NAME=gtk4-update-icon-cache sh "$WRAP" -f "$R/usr/share/icons/other"; test "$(calls)" = 1; check "DPKG_RUNNING_VERSION alone counts as a package script" $?
wrap gtk4-update-icon-cache --validate "$R/usr/share/icons/other"; test "$(calls)" = 2; check "--validate always runs the real program" $?
wrap gtk4-update-icon-cache -v "$R/usr/share/icons/other"; test "$(calls)" = 3; check "-v always runs the real program" $?
wrap gtk4-update-icon-cache -f "$R/usr/share/icons/Adwaita"; test "$(calls)" = 4; check "Adwaita is allowed beside hicolor" $?
mkdir -p "$R/opt/x/other" "$R/usr/share/icons/other/sub"
wrap gtk4-update-icon-cache -f "$R/opt/x/other"; test "$(calls)" = 5; check "a directory outside /usr/share/icons: real program runs" $?
wrap gtk4-update-icon-cache -f "$R/usr/share/icons/other/sub"; test "$(calls)" = 6; check "a directory deeper than /usr/share/icons/NAME: real program runs" $?
ln -s "$R/opt/x/other" "$R/usr/share/icons/linked"
wrap gtk4-update-icon-cache -f "$R/usr/share/icons/linked"; test "$(calls)" = 7; check "a link to a directory elsewhere: resolved, real program runs" $?
echo old > "$R/usr/share/icons/other/icon-theme.cache"
wrap gtk4-update-icon-cache -f "$R/usr/share/icons/other"; test "$(calls)" = 8 -a -e "$R/usr/share/icons/other/icon-theme.cache"; check "an existing cache: real program runs, cache not deleted" $?

# a missing .real: exit 0, logged under times
newroot; theme other; echo listed > "$R/etc/kestrel/icon-cache-themes"; rm -f "$R/usr/bin/gtk4-update-icon-cache.real"
echo times > "$R/etc/kestrel/measure"
wrap gtk4-update-icon-cache -f "$R/usr/share/icons/listed"; rc=$?
test "$rc" = 0 && grep -q 'missing' "$R/var/log/kestrel/icon-cache-times.log"; check "missing .real: exit 0, logged under times" $?

# the link-target check: only the other diverted name leads to its .real
newroot; theme listed; echo listed > "$R/etc/kestrel/icon-cache-themes"
rm -f "$R/usr/bin/gtk-update-icon-cache.real"; ln -s elsewhere "$R/usr/bin/gtk-update-icon-cache.real"
wrap gtk-update-icon-cache -f "$R/usr/share/icons/listed"; test "$(calls)" = 0; check "link to another name: not followed to a .real of that name" $?

# times log with and without the switch
newroot; theme listed; theme other; echo listed > "$R/etc/kestrel/icon-cache-themes"
wrap gtk4-update-icon-cache -f "$R/usr/share/icons/listed"; wrap gtk4-update-icon-cache -f "$R/usr/share/icons/other"
test ! -e "$R/var/log/kestrel/icon-cache-times.log"; check "no times log without the switch" $?
echo "no-update times" > "$R/etc/kestrel/measure"
wrap gtk4-update-icon-cache -f "$R/usr/share/icons/listed"; wrap gtk4-update-icon-cache -f "$R/usr/share/icons/other"
L=$R/var/log/kestrel/icon-cache-times.log
test "$(grep -c ' begin ' "$L")" = 2 -a "$(grep -c ' end ' "$L")" = 2 && grep -q ' end [0-9]* 0$' "$L"; check "times log: begin and end for a run call and a skipped call" $?

# Debian 13 layout: gtk-update-icon-cache -> gtk4-update-icon-cache, so its .real is a link to the other name
newroot; theme listed; echo listed > "$R/etc/kestrel/icon-cache-themes"
rm -f "$R/usr/bin/gtk-update-icon-cache.real"; ln -s gtk4-update-icon-cache "$R/usr/bin/gtk-update-icon-cache.real"
echo times > "$R/etc/kestrel/measure"
wrap gtk-update-icon-cache -f "$R/usr/share/icons/listed"
test "$(calls)" = 1 && grep -q '^gtk4-update-icon-cache ' "$R/calls" && test "$(grep -c ' begin ' "$R/var/log/kestrel/icon-cache-times.log")" = 1; check "Debian 13 link layout: one run of the real program, one line pair" $?
# two separate programs: each has its own .real
newroot; theme listed; echo listed > "$R/etc/kestrel/icon-cache-themes"
wrap gtk-update-icon-cache -f "$R/usr/share/icons/listed"; wrap gtk4-update-icon-cache -f "$R/usr/share/icons/listed"
test "$(grep -c '^gtk-update-icon-cache ' "$R/calls")" = 1 -a "$(grep -c '^gtk4-update-icon-cache ' "$R/calls")" = 1; check "two separate programs: each runs its own .real" $?

# ---------------------------------------------------------------- the stub speed_setup writes
# the stub's text is taken from kestrel-desktopd (between <<'STUB' and STUB); its absolute paths move into a temp root
DESKTOPD="$here/guest/session/bin/kestrel-desktopd"
stub_run() { # NAME ARGS...  (R holds the root)
    sed -n "/<<'STUB'/,/^STUB\$/p" "$DESKTOPD" | sed '1d;$d' |
        sed -e "s#/opt/kestrel/tools/libexec/#$R/opt/kestrel/tools/libexec/#" -e "s#/usr/libexec/kestrel/#$R/usr/libexec/kestrel/#" -e "s#/usr/bin/#$R/usr/bin/#" > "$R/stub"
    nm=$1; shift
    mkdir -p "$R/bin"; cp "$R/stub" "$R/bin/$nm"; chmod +x "$R/bin/$nm"
    "$R/bin/$nm" "$@"
}
newstub() {
    R=$T/stub$$.$n; n=$((n + 1)); rm -rf "$R"; mkdir -p "$R/usr/bin" "$R/opt/kestrel/tools/libexec" "$R/usr/libexec/kestrel"
    printf '#!/bin/sh\necho "$KESTREL_ICON_CACHE_NAME $*" >> "%s/who"\n' "$R" > "$R/who.sh"
    printf '#!/bin/sh\necho "real $*" >> "%s/who"\n' "$R" > "$R/usr/bin/gtk4-update-icon-cache.real"
    chmod +x "$R/who.sh" "$R/usr/bin/gtk4-update-icon-cache.real"
}
newstub; cp "$R/who.sh" "$R/opt/kestrel/tools/libexec/kestrel-icon-cache"; cp "$R/who.sh" "$R/usr/libexec/kestrel/kestrel-icon-cache"
stub_run gtk4-update-icon-cache -f DIR; grep -q '^gtk4-update-icon-cache -f DIR' "$R/who" && test "$(wc -l < "$R/who" | tr -d ' ')" = 1; check "stub: the bundle's wrapper first, called with the diverted name" $?
newstub; cp "$R/who.sh" "$R/usr/libexec/kestrel/kestrel-icon-cache"
stub_run gtk4-update-icon-cache -f DIR; grep -q '^gtk4-update-icon-cache -f DIR' "$R/who"; check "stub: the system's own wrapper when the bundle has none" $?
newstub
stub_run gtk4-update-icon-cache --force "a dir"; grep -q '^real --force a dir' "$R/who"; check "stub: the real program (.real) when no wrapper exists" $?

# ---------------------------------------------------------------- speed_setup and speed_restore
# the functions are taken from kestrel-desktopd; their absolute paths move into a temp root
newsetup() {
    R=$T/setup$$.$n; n=$((n + 1)); rm -rf "$R"; mkdir -p "$R/bin" "$R/var/lib/man-db" "$R/usr/bin"
    printf '#!/bin/sh\ncat >> "%s/debconf"\n' "$R" > "$R/bin/debconf-set-selections"
    printf '#!/bin/sh\nexit 0\n' > "$R/bin/dpkg-divert"
    chmod +x "$R/bin/debconf-set-selections" "$R/bin/dpkg-divert"
    : > "$R/var/lib/man-db/auto-update"
    printf '#!/bin/sh\n' > "$R/kestrel-icon-cache"; chmod +x "$R/kestrel-icon-cache"
    {
        echo 'LOG=$R/log; SELF=$R/kestrel-desktopd; DISTRO=debian'
        echo 'packages_missing() { echo 1; }'
        sed -n '/^speed_theme()/,/^}/p;/^SP_DEBCONF=/,/^}/p;/^speed_restore()/,/^}/p' "$DESKTOPD" |
            sed -e "s#/etc/kestrel#\$R/etc/kestrel#g" -e "s#/var/lib/#\$R/var/lib/#g" -e "s#/usr/local/libexec#\$R/usr/local/libexec#g" -e "s#/usr/bin/#\$R/usr/bin/#g"
    } > "$R/fns.sh"
}
setup_run() { (export R; PATH="$R/bin:$PATH"; . "$R/fns.sh"; "$@"); }
newsetup
setup_run speed_setup xfce
test -f "$R/var/lib/kestrel/postponed/mandb.todo" -a ! -e "$R/var/lib/man-db/auto-update" && grep -q 'auto-update boolean false' "$R/debconf"; check "speed_setup: todo written, flag removed, debconf false" $?
mv "$R/var/lib/kestrel/postponed/mandb.todo" "$R/var/lib/kestrel/postponed/mandb.done"
setup_run speed_setup xfce
test -f "$R/var/lib/kestrel/postponed/mandb.todo" -a ! -e "$R/var/lib/kestrel/postponed/mandb.done"; check "second speed_setup after .done: .done removed, .todo written again" $?
: > "$R/debconf"; setup_run sh -c '. "$R/fns.sh"; SP_DEBCONF=1; speed_restore'
grep -q 'auto-update boolean true' "$R/debconf"; check "speed_restore sets debconf back to true" $?
: > "$R/debconf"; setup_run sh -c '. "$R/fns.sh"; speed_restore'
test ! -s "$R/debconf"; check "speed_restore does nothing when speed_setup did not run" $?


# ---------------------------------------------------------------- the runner
newrun() { # -> R with a job directory and fake programs in $R/bin (put first in PATH)
    R=$T/run$$.$n; n=$((n + 1)); rm -rf "$R"
    mkdir -p "$R/var/lib/kestrel/postponed" "$R/bin" "$R/var/log/kestrel" "$R/run" "$R/var/lib/man-db"
    printf '#!/bin/sh\necho mandb "$@" >> "%s/jobs"\nexit ${FAKE_MANDB_RC:-0}\n' "$R" > "$R/bin/mandb"
    chmod +x "$R/bin/mandb"
}
runner() { KESTREL_POSTPONED_POLL=0.2 KESTREL_POSTPONED_QUIET=2 KESTREL_ROOT=$R PATH="$R/bin:$PATH" sh "$RUNNER" "$@"; }
P() { echo "$R/var/lib/kestrel/postponed/$1"; }

newrun; echo mandb > "$(P mandb.todo)"
runner; rc=$?
test $rc = 0 -a -f "$(P mandb.done)" -a ! -e "$(P mandb.todo)" && grep -q 'mandb -q' "$R/jobs"; check "job runs as 'mandb -q' and is marked done" $?
grep -q 'mandb: end status 0' "$R/var/log/kestrel/postponed.log"; check "log has start, end and duration" $?
grep -q 'mandb: start' "$R/var/log/kestrel/postponed.log"; check "log has start" $?
rm -f "$R/jobs"; runner; test ! -e "$R/jobs"; check "a done job does not run again" $?

newrun; echo mandb > "$(P mandb.todo)"
FAKE_MANDB_RC=3 runner; test -f "$(P mandb.todo)" -a ! -e "$(P mandb.done)"; check "a failing job stays .todo" $?
grep -q 'status 3' "$R/var/log/kestrel/postponed.log"; check "failing job logged with its status" $?

newrun; echo rm-everything > "$(P evil.todo)"; echo mandb > "$(P zz.todo)"
runner; test -f "$(P evil.todo)" -a -f "$(P zz.done)"; check "unknown job name skipped, later job still runs" $?
grep -q "unknown job 'rm-everything'" "$R/var/log/kestrel/postponed.log"; check "unknown job logged" $?

newrun; test -d "$R" && rm -rf "$R/var/lib/kestrel/postponed"; runner; test $? = 0; check "no job directory: exit 0" $?

# a second instance exits at once while the first holds the lock
newrun; echo mandb > "$(P mandb.todo)"
printf '#!/bin/sh\nsleep 2\necho mandb "$@" >> "%s/jobs"\n' "$R" > "$R/bin/mandb"
runner & first=$!
sleep 0.5
t0=$(date +%s); runner; t1=$(date +%s)
test $((t1 - t0)) -lt 2 -a ! -e "$R/jobs"; check "second instance exits at once while the lock is held" $?
wait $first; test -f "$(P mandb.done)" && test "$(wc -l < "$R/jobs" | tr -d ' ')" = 1; check "first instance finished the job once" $?

# a leftover lock file (no holder) does not block
newrun; echo mandb > "$(P mandb.todo)"; echo 99999 > "$R/run/kestrel-postponed.lock"; echo 99999 > "$R/run/kestrel-postponed.lock.pid"
runner; test -f "$(P mandb.done)"; check "leftover lock file does not block" $?

# ionice refusing: the job still runs
newrun; echo mandb > "$(P mandb.todo)"
printf '#!/bin/sh\nexit 1\n' > "$R/bin/ionice"; chmod +x "$R/bin/ionice"
runner; test -f "$(P mandb.done)"; check "ionice failing: falls back, job runs" $?
newrun; echo mandb > "$(P mandb.todo)"
printf '#!/bin/sh\necho ionice "$@" >> "%s/ion"\nif [ "$1" = -c ] && [ "$3" = true ]; then exit 0; fi\nshift 2; exec "$@"\n' "$R" > "$R/bin/ionice"; chmod +x "$R/bin/ionice"
runner; grep -q 'ionice -c 3' "$R/ion" && test -f "$(P mandb.done)"; check "ionice working: used for the job" $?

# a kill in the middle leaves .todo
newrun; echo mandb > "$(P mandb.todo)"
printf '#!/bin/sh\necho $$ > "%s/mpid"\nexec sleep 5\n' "$R" > "$R/bin/mandb"
runner & pid=$!
sleep 0.5
kill -TERM $pid 2>/dev/null; kill -TERM "$(cat "$R/mpid")" 2>/dev/null; wait $pid 2>/dev/null; sleep 0.3
test -f "$(P mandb.todo)" -a ! -e "$(P mandb.done)"; check "a kill in the middle leaves .todo" $?
printf '#!/bin/sh\nexit 0\n' > "$R/bin/mandb"; runner; test -f "$(P mandb.done)"; check "after the kill the job runs again" $?

# V.F4: the job waits while a package operation runs or is pending
busy_phase() { mkdir -p "$R/run/kestrel-desktopd"; echo install > "$R/run/kestrel-desktopd/.desktop-phase"; }
newrun; echo mandb > "$(P mandb.todo)"; busy_phase
runner & pid=$!
sleep 1.5
test ! -e "$R/jobs" -a -f "$(P mandb.todo)"; check "install running (phase file) when the job is due: the job waits" $?
rm -f "$R/run/kestrel-desktopd/.desktop-phase"
wait $pid; test -f "$(P mandb.done)" -a -e "$R/jobs"; check "the job runs after the install ends" $?
grep -q 'waiting: a package operation is running' "$R/var/log/kestrel/postponed.log"; check "waiting is logged" $?

newrun; echo mandb > "$(P mandb.todo)"; mkdir -p "$R/proc/4242"; echo dpkg > "$R/proc/4242/comm"
runner & pid=$!
sleep 1.5
test ! -e "$R/jobs"; check "a dpkg process running: the job waits" $?
rm -rf "$R/proc/4242"; wait $pid; test -f "$(P mandb.done)"; check "the job runs when dpkg is gone" $?

if command -v flock >/dev/null 2>&1; then
    newrun; echo mandb > "$(P mandb.todo)"; mkdir -p "$R/var/lib/dpkg"; : > "$R/var/lib/dpkg/lock-frontend"
    flock "$R/var/lib/dpkg/lock-frontend" sleep 3 & holder=$!
    sleep 0.3
    runner & pid=$!
    sleep 1.5
    test ! -e "$R/jobs"; check "the dpkg lock held: the job waits" $?
    wait $holder; wait $pid; test -f "$(P mandb.done)"; check "the job runs when the lock is free" $?
fi

# an install that starts while the index is built: the flag comes back only after it ends
newrun; echo mandb > "$(P mandb.todo)"
printf '#!/bin/sh\nmkdir -p "%s/run/kestrel-desktopd"; echo install > "%s/run/kestrel-desktopd/.desktop-phase"\n(sleep 1.5; rm -f "%s/run/kestrel-desktopd/.desktop-phase") >/dev/null 2>&1 &\n' "$R" "$R" "$R" > "$R/bin/mandb"
runner; test -f "$R/var/lib/man-db/auto-update" -a -f "$(P mandb.done)"; check "an install starting mid-job: waits, then restores the flag" $?
grep -q 'waiting to restore the index flag' "$R/var/log/kestrel/postponed.log"; check "the wait before the flag is logged" $?

# the runner leaves debconf to kestrel-desktopd
! grep -v '^ *#' "$RUNNER" | grep -q debconf; check "runner does not touch debconf" $?
# the runner never calls the package managers
! grep -v '^#' "$RUNNER" | grep -v '# names only$' | grep -Eq '(^|[^a-z-])(dpkg|apt|apt-get|dnf|pacman)([^a-z-]|$)'; check "runner never calls dpkg, apt, dnf or pacman" $?

# the service file
svc="$here/guest/session/services/70-kestrel-postponed"
grep -q '^user=root$' "$svc" && grep -q '^restart=no$' "$svc" && grep -q 'sleep 30' "$svc" && grep -q 'kestrel-postponed' "$svc"; check "service file keys" $?

[ "$fail" = 0 ] && echo "all passed"
exit $fail
