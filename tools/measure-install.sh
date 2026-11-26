#!/usr/bin/env bash
# Measures the desktop install of a Debian or Ubuntu system. One base state (the system as the
# wizard leaves it after "Stopped after the download": archives present, nothing installed) is replayed for every run,
# so the "before" and the "after" figures start from the same files. Debug builds only (run-as), unrooted devices too.
#
#   tools/measure-install.sh arm --serial S                      # then create a Debian 13 system in the wizard; the next
#                                                                # system's /etc/kestrel/measure gets "stop-after-download"
#   tools/measure-install.sh base --serial S --system ID --out DIR
#   tools/measure-install.sh run --serial S [--base device|FILE] --runs 3 --label before|after --out DIR [--keep] [--max-wait SEC]
#   tools/measure-install.sh report DIR
#
# base: waits for the stopped install of system ID (a system the wizard made, Linux stopped), checks the archives, sets
#   /etc/kestrel/measure to "no-update times", saves dpkg-query -W and the archive list, and tars the system with the runtime
#   (the way Backup.kt does, but the package archives stay in) to DIR/base-<device>.backup (+ .sha256).
# run: per run restores the base into files/measure/root (a scratch system, not listed by the app), starts kestrel-init
#   on it the way the app's session does (without a desktop window), sends "v2 install xfce" to kestrel-desktopd's request
#   pipe, samples `ps` every 5 s, and pulls the logs when "mark install-end" is in the install log. Label "before" diverts
#   gtk-update-icon-cache and gtk4-update-icon-cache to tools/measure-icon-cache-shim in that system; "after" leaves the
#   diversion to the product. The command is resumable: it stops with status 75 after --max-wait (default 540 s) and
#   carries on when called again with the same arguments.
# report: tables for every device and label found in DIR (python3 -I).
set -euo pipefail
cd "$(dirname "$0")/.."
A=${ANDROID_HOME:-$HOME/Android/sdk}/platform-tools/adb
PKG=${KESTREL_PKG:-app.kestrel.linux}
cmd=${1:-}; shift || true
SERIAL= SYSTEM= OUT= BASE= RUNS=3 LABEL= KEEP=0 MAXWAIT=540
while [ $# -gt 0 ]; do
    case $1 in
        --serial) SERIAL=$2; shift 2 ;; --system) SYSTEM=$2; shift 2 ;; --out) OUT=$2; shift 2 ;;
        --base) BASE=$2; shift 2 ;; --runs) RUNS=$2; shift 2 ;; --label) LABEL=$2; shift 2 ;;
        --keep) KEEP=1; shift ;; --max-wait) MAXWAIT=$2; shift 2 ;;
        *) [ "$cmd" = report ] && [ -z "$OUT" ] && { OUT=$1; shift; continue; }; echo "unknown argument $1" >&2; exit 2 ;;
    esac
done
adb() { "$A" -s "$SERIAL" "$@"; }
sh_app() { ANDROID_SERIAL=$SERIAL tools/app-sh.sh "$1"; }
# runs a script file on the device as the app (in the background when $2 is bg); the script travels base64-encoded
put_script() { # NAME FILE
    local b64; b64=$(base64 -w0 "$2")
    sh_app "mkdir -p measure; echo $b64 | base64 -d > measure/$1; chmod 755 measure/$1"
}
device_tag() { adb shell getprop ro.product.model | tr -d '\r' | tr -c 'A-Za-z0-9\n' '_'; }
# the guest command in a root: grun ROOT STATE 'sh text'
GRUN='L=$KESTREL_LIB/libkestrel_run.so; grun() { $L --backend trap --rootfs "$1" --state "$2" -- /usr/bin/env -i HOME=/root PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin LC_ALL=C.UTF-8 /bin/sh -c "$3"; }'

case $cmd in
arm)
    [ -n "$SERIAL" ] || { echo "--serial needed" >&2; exit 2; }
    before=$(sh_app 'ls -d s-* | tr "\n" " "')
    cat > "${TMPDIR:-/tmp}/measure-watch.sh" <<E
skip=" $before "
i=0
while [ \$i -lt 9000 ]; do
  for d in s-*; do
    case "\$skip" in *" \${d%-new} "*) continue ;; esac
    [ -d \$d/etc ] || continue
    mkdir -p \$d/etc/kestrel
    [ -e \$d/etc/kestrel/measure ] || { echo stop-after-download > \$d/etc/kestrel/measure; echo "wrote \$d \$(date +%s)" >> measure/arm.log; }
  done
  i=\$((i+1)); sleep 0.2
done
E
    put_script watch.sh "${TMPDIR:-/tmp}/measure-watch.sh"
    sh_app 'pkill -f measure/watch.sh; rm -f measure/arm.log; (nohup sh measure/watch.sh >/dev/null 2>&1 &); echo armed'
    echo "armed: create the Debian 13 system in the wizard now; the watcher ends itself after 30 minutes (arm.log in files/measure)"
    ;;
base)
    [ -n "$SERIAL" ] && [ -n "$SYSTEM" ] && [ -n "$OUT" ] || { echo "--serial, --system and --out needed" >&2; exit 2; }
    mkdir -p "$OUT"; tag=$(device_tag)
    sh_app 'pkill -f measure/watch.sh; true'
    for i in $(seq 1 60); do
        sh_app "grep -q 'Stopped after the download' $SYSTEM/var/log/kestrel/desktop-install.log 2>/dev/null || grep -q 'mark download-end .* 0' $SYSTEM/var/log/kestrel/desktop-install.log" && break
        sleep 10
    done
    sh_app "grep -q 'mark download-end .* 0' $SYSTEM/var/log/kestrel/desktop-install.log" || { echo "the system has no finished download" >&2; exit 1; }
    n=$(sh_app "ls $SYSTEM/var/cache/apt/archives/*.deb | wc -l" | tr -d '\r')
    [ "$n" -gt 10 ] || { echo "only $n archives" >&2; exit 1; }
    ! sh_app "[ -e $SYSTEM/usr/bin/xfce4-session ]" || { echo "xfce is installed already" >&2; exit 1; }
    sh_app "echo 'no-update times' > $SYSTEM/etc/kestrel/measure; mkdir -p measure"
    sh_app "$GRUN"'
grun $KESTREL_FILES/'"$SYSTEM"' $KESTREL_FILES/state-'"$SYSTEM"' "dpkg-query -W" > measure/base-dpkg-query.txt
ls '"$SYSTEM"'/var/cache/apt/archives > measure/base-archives.txt
rm -f measure/base.tar.zst
grun_tar() { $L --backend trap --rootfs $KESTREL_FILES/'"$SYSTEM"' --state $KESTREL_FILES/state-'"$SYSTEM"' -- /usr/bin/env -i PATH=/usr/sbin:/usr/bin:/sbin:/bin LC_ALL=C.UTF-8 /bin/tar -C / -cpf - --numeric-owner --exclude=./proc --exclude=./sys --exclude=./dev --exclude=./run --exclude=./tmp --exclude=./sdcard --exclude=./.l2s "--exclude=./.kestrel-*" .; }
grun_tar | $KESTREL_LIB/libzstd_cli.so -c -q -3 -T0 > measure/base.tar.zst
ls -l measure/base.tar.zst; sha256sum measure/base.tar.zst'
    cp /dev/null "$OUT/.touch"; rm -f "$OUT/.touch"
    for f in base-dpkg-query.txt base-archives.txt; do adb exec-out "run-as $PKG cat files/measure/$f" > "$OUT/$f.$tag"; done
    # the backup stays on the device (a 500 MB stream over wireless adb drops the connection); its sha256 is recorded here
    sh_app 'sha256sum measure/base.tar.zst > measure/base.tar.zst.sha256'
    sh_app 'cat measure/base.tar.zst.sha256' | tr -d '\r' | tee "$OUT/base-$tag.backup.sha256"
    ;;
run)
    [ -n "$SERIAL" ] && [ -n "$LABEL" ] && [ -n "$OUT" ] || { echo "--serial, --label and --out needed" >&2; exit 2; }
    case $LABEL in before|after) ;; *) echo "label before or after" >&2; exit 2 ;; esac
    tag=$(device_tag); D="$OUT/$LABEL-$tag"; mkdir -p "$D"
    # the base backup lives on the device (made by `base`); --base FILE pushes a copy from the PC when the device has none
    have=$(sh_app 'sha256sum measure/base.tar.zst 2>/dev/null' | cut -d' ' -f1 | tr -d '\r')
    if [ -n "$BASE" ] && [ "$BASE" != device ]; then
        want=$(cut -d' ' -f1 "$BASE.sha256")
        if [ "$want" != "$have" ]; then
            adb push "$BASE" /data/local/tmp/measure-base.tar.zst >/dev/null
            adb shell "cat /data/local/tmp/measure-base.tar.zst | run-as $PKG sh -c 'mkdir -p files/measure; cat > files/measure/base.tar.zst'"
            adb shell rm -f /data/local/tmp/measure-base.tar.zst
            have=$(sh_app 'sha256sum measure/base.tar.zst' | cut -d' ' -f1 | tr -d '\r'); [ "$want" = "$have" ] || { echo "base differs" >&2; exit 1; }
        fi
    fi
    [ -n "$have" ] || { echo "no base on the device" >&2; exit 1; }
    echo "base sha256 $have" > "$D/base.sha256"
    cat > "${TMPDIR:-/tmp}/measure-run.sh" <<'E'
# device side of one run: measure-run.sh N LABEL KEEP
N=$1 LABEL=$2 KEEP=$3
M=$KESTREL_FILES/measure; O=$M/out-$N; R=$M/root; S=$M/state; RUN=$M/run
L=$KESTREL_LIB/libkestrel_run.so
rm -rf $O; mkdir -p $O
ph() { echo "$1 $(date +%s)" >> $O/phase; }
grun() { $L --backend trap --rootfs $R --state $S -- /usr/bin/env -i HOME=/root PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin LC_ALL=C.UTF-8 /bin/sh -c "$1"; }
wipe() { chmod -R u+rwX $1 2>/dev/null; rm -rf $1; }
pkill -f 'measure/samples' 2>/dev/null
for p in $(ls /proc 2>/dev/null | grep '^[0-9]*$'); do :; done
wipe $R; wipe $S; wipe $RUN
mkdir -p $R $S $RUN
ph restore
$KESTREL_LIB/libzstd_cli.so -dc -q $M/base.tar.zst | $L --backend trap --rootfs $R --state $S --bind $KESTREL_LIB/libkestrel_untar.so:/.kestrel-untar -- /.kestrel-untar > $O/untar.log 2>&1
rm -f $R/.kestrel-untar
for d in proc dev sys run tmp; do mkdir -p $R/$d; done; chmod 1777 $R/tmp
mkdir -p $R/var/log/kestrel; rm -f $R/var/log/kestrel/icon-cache-times.log $R/var/log/kestrel/desktop-install.log
if [ "$LABEL" = before ]; then
    for n in gtk-update-icon-cache gtk4-update-icon-cache; do
        grun "dpkg-divert --local --rename --divert /usr/bin/$n.real --add /usr/bin/$n" >> $O/divert.log 2>&1
        cp $M/shim $R/usr/bin/$n; chmod 755 $R/usr/bin/$n
    done
fi
TOOLS=$KESTREL_FILES/guest-tools/$(ls -t $KESTREL_FILES/guest-tools | head -1)
ph start-init
$L --backend trap --rootfs $R --state $S --run $RUN --bind-ro-guest $TOOLS:/opt/kestrel/tools --bind-ro-guest $KESTREL_FILES/catalog:/opt/kestrel/catalog -- \
    /usr/bin/env -i HOME=/root PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin KESTREL_GPU=off KESTREL_BACKEND=trap KESTREL_SESSION=measure$N LANG=C.UTF-8 \
    /opt/kestrel/tools/sbin/kestrel-init > $O/init.log 2>&1 &
INIT=$!
i=0; while [ $i -lt 240 ] && ! { [ -p $RUN/desktop-request ] && [ -e $RUN/desktop-caps ]; }; do i=$((i+1)); sleep 1; done
ph init-ready
( while :; do echo "T $(date +%s)"; ps -A -o PID,PPID,TIME,ARGS; sleep 5; done ) > $O/samples.txt 2>&1 &
SAMP=$!
sleep 5
( echo "v2 install xfce" > $RUN/desktop-request ) &
ph requested
LOGF=$R/var/log/kestrel/desktop-install.log
i=0; while [ $i -lt 1500 ]; do
    grep -q 'mark install-end' $LOGF 2>/dev/null && break
    case "$(cat $RUN/desktop-status 2>/dev/null)" in *failed*) break ;; esac
    i=$((i+1)); sleep 2
done
ph install-finished
sleep 20
kill $SAMP 2>/dev/null
cp $LOGF $O/desktop-install.log 2>/dev/null
cp $R/var/log/kestrel/icon-cache-times.log $O/ 2>/dev/null
cp $R/var/log/dpkg.log $O/dpkg.log 2>/dev/null
cp $R/var/log/apt/term.log $O/term.log 2>/dev/null
cp $RUN/desktop-status $O/desktop-status 2>/dev/null
kill -TERM $INIT 2>/dev/null
j=0; while [ $j -lt 60 ] && kill -0 $INIT 2>/dev/null; do j=$((j+1)); sleep 1; done
kill -KILL $INIT 2>/dev/null
grun "dpkg-query -W" > $O/dpkg-query.txt 2>/dev/null
[ "$KEEP" = 1 ] || { wipe $R; wipe $S; wipe $RUN; }
ph done
E
    put_script run.sh "${TMPDIR:-/tmp}/measure-run.sh"
    put_script shim tools/measure-icon-cache-shim
    wait_battery() {
        for i in $(seq 1 60); do
            b=$(adb shell dumpsys battery | tr -d '\r')
            t=$(echo "$b" | awk '/temperature:/ {print $2}'); ac=$(echo "$b" | awk '/AC powered|USB powered|Wireless powered/ && $NF == "true" {print "y"}' | head -1)
            { [ -n "$ac" ] || [ "${MEASURE_NO_POWER:-0}" = 1 ]; } && [ "${t:-999}" -lt 350 ] && return 0
            echo "waiting: battery ${t:-?}/10 C, powered '${ac:-no}'"; sleep 30
        done
        echo "battery conditions not met" >&2; return 1
    }
    deadline=$(( $(date +%s) + MAXWAIT ))
    for n in $(seq 1 "$RUNS"); do
        [ -e "$D/run-$n/done" ] && continue
        ph=$(sh_app "tail -n 1 measure/out-$n/phase 2>/dev/null; true" | tr -d '\r')
        case "$ph" in
        done*) ;;
        '')
            adb shell input keyevent KEYCODE_WAKEUP
            wait_battery
            temp=$(adb shell dumpsys battery | awk '/temperature:/ {print $2}' | tr -d '\r')
            echo "$LABEL run $n starts, battery $temp/10 C"
            echo "battery_temp_x10 $temp" > "$D/run-$n.start"
            echo "battery_level $(adb shell dumpsys battery | awk '/level:/ {print $2}' | tr -d '\r') powered_${ac:-no}" >> "$D/run-$n.start"
            sh_app "pkill -f measure/run.sh; (nohup sh measure/run.sh $n $LABEL $KEEP >measure/run-$n.out 2>&1 &); echo started" ;;
        esac
        while :; do
            ph=$(sh_app "tail -n 1 measure/out-$n/phase 2>/dev/null; true" | tr -d '\r')
            case "$ph" in done*) break ;; esac
            if [ "$(date +%s)" -gt "$deadline" ]; then echo "run $n still going ($ph): call again to continue"; exit 75; fi
            sleep 15
        done
        mkdir -p "$D/run-$n"
        for f in desktop-install.log icon-cache-times.log dpkg.log term.log dpkg-query.txt samples.txt phase init.log untar.log desktop-status; do
            adb exec-out "run-as $PKG cat files/measure/out-$n/$f" > "$D/run-$n/$f" 2>/dev/null || true
        done
        temp=$(adb shell dumpsys battery | awk '/temperature:/ {print $2}' | tr -d '\r')
        echo "battery_temp_x10_end $temp" >> "$D/run-$n.start"
        [ -s "$D/run-$n/desktop-install.log" ] || { echo "run $n produced no log" >&2; }
        touch "$D/run-$n/done"
        echo "run $n pulled: $(grep -h 'mark install' "$D/run-$n/desktop-install.log" | tr '\n' ' ')"
        # a run that downloaded something is invalid
        if awk '/mark install-begin/ {f=1} f && /^Get:/ {n++} END {exit n ? 0 : 1}' "$D/run-$n/desktop-install.log"; then echo "run $n INVALID: it downloaded" >&2; touch "$D/run-$n/invalid"; fi
    done
    ;;
report)
    [ -d "$OUT" ] || { echo "report DIR" >&2; exit 2; }
    exec python3 -I - "$OUT" <<'PY'
import os, re, sys, statistics, collections, datetime
root = sys.argv[1]

def rd(p):
    try:
        with open(p, errors='replace') as f: return f.read()
    except OSError: return ''

def marks(text):
    m = {}
    for l in text.splitlines():
        r = re.search(r'kestrel-desktopd: mark (\S+) (\d+) ?(\S*)', l)
        if r: m[r.group(1)] = (int(r.group(2)), r.group(3))
    return m

def icon_calls(text, t0, t1):
    begin, calls = {}, []
    for l in text.splitlines():
        p = l.split(None, 3)
        if len(p) < 3: continue
        try: ts = float(p[0])
        except ValueError: continue
        if p[1] == 'begin': begin[p[2]] = (ts, p[3] if len(p) > 3 else '')
        elif p[1] == 'end' and p[2] in begin:
            b, a = begin.pop(p[2])
            if t0 - 1 <= b <= t1 + 1: calls.append((ts - b, a))
    return calls

def dpkg_steps(text):
    lines = text.splitlines()
    st = max([i for i, l in enumerate(lines) if ' startup archives unpack' in l] or [0])
    prev = None; ctx = ('other', ''); acc = collections.Counter()
    for l in lines[st:]:
        p = l.split()
        if len(p) < 4: continue
        try: t = datetime.datetime.strptime(p[0] + ' ' + p[1], '%Y-%m-%d %H:%M:%S').timestamp()
        except ValueError: continue
        if prev is not None: acc[ctx] += t - prev
        prev = t
        v = p[2]
        if v in ('install', 'upgrade'): ctx = ('unpack', p[3])
        elif v == 'configure': ctx = ('configure', p[3])
        elif v == 'trigproc': ctx = ('trigger', p[3])
    return acc

def secs(s):
    d = 0
    if '-' in s:
        d, s = s.split('-', 1); d = int(d)
    v = 0
    for x in s.split(':'): v = v * 60 + int(float(x))
    return d * 86400 + v

INTERP = {'sh', 'dash', 'bash', 'perl', 'python3', 'python', 'env', 'busybox'}
def cpu_by_name(text):
    best = {}
    for l in text.splitlines():
        p = l.split(None, 3)
        if len(p) < 4 or not p[0].isdigit() or not re.match(r'^[\d:-]+$', p[2]): continue
        toks = p[3].split()
        n = os.path.basename(toks[0]).rstrip(':')
        if n in INTERP and len(toks) > 1:
            for t in toks[1:]:
                if not t.startswith('-'):
                    n = os.path.basename(t); break
        n = re.sub(r'\.real$', '', n)
        if n == 'kestrel-icon-cache': n = 'gtk-update-icon-cache'
        key = (p[0], n)
        try: best[key] = max(best.get(key, 0), secs(p[2]))
        except ValueError: pass
    acc = collections.Counter()
    for (pid, n), v in best.items(): acc[n] += v
    return acc

def med(v): return statistics.median(v) if v else float('nan')
def rng(v): return '%.0f-%.0f' % (min(v), max(v)) if v else '-'

dirs = sorted(d for d in os.listdir(root) if os.path.isdir(os.path.join(root, d)) and re.match(r'(before|after)-', d))
if not dirs:
    print('no runs in', root); sys.exit(1)
sets = {}
for d in dirs:
    dev = d.split('-', 1)[1]
    for r in sorted(os.listdir(os.path.join(root, d))):
        q = os.path.join(root, d, r, 'dpkg-query.txt')
        if r.startswith('run-') and os.path.isfile(q) and not os.path.exists(os.path.join(root, d, r, 'invalid')):
            sets.setdefault(dev, {})[(d, r)] = set(rd(q).split('\n')) - {''}
bad = False
for dev, m in sets.items():
    items = list(m.items()); base = items[0]
    for k, v in items[1:]:
        if v != base[1]:
            bad = True
            print('REFUSED: package lists differ on %s: %s vs %s' % (dev, base[0], k))
            for x in sorted(v ^ base[1])[:20]: print('   ', x)
if bad: sys.exit(1)

for d in dirs:
    label, dev = d.split('-', 1)
    runs = [r for r in sorted(os.listdir(os.path.join(root, d))) if r.startswith('run-') and os.path.isdir(os.path.join(root, d, r))]
    print('\n=== %s  %s  (%d runs) ===' % (dev, label, len(runs)))
    stages, icons, ncalls = [], [], []
    stepacc = collections.defaultdict(list); cpuacc = collections.defaultdict(list)
    for r in runs:
        p = os.path.join(root, d, r)
        if os.path.exists(os.path.join(p, 'invalid')):
            print('%s: INVALID (downloaded) - skipped' % r); continue
        m = marks(rd(os.path.join(p, 'desktop-install.log')))
        if 'install-begin' not in m or 'install-end' not in m:
            print('%s: no install marks (status: %s)' % (r, rd(os.path.join(p, 'desktop-status')).strip()[:80])); continue
        t0, t1 = m['install-begin'][0], m['install-end'][0]
        st = t1 - t0; stages.append(st)
        calls = icon_calls(rd(os.path.join(p, 'icon-cache-times.log')), t0, t1)
        ic = sum(c[0] for c in calls); icons.append(ic); ncalls.append(len(calls))
        for k, v in dpkg_steps(rd(os.path.join(p, 'dpkg.log'))).items(): stepacc[k].append(v)
        for k, v in cpu_by_name(rd(os.path.join(p, 'samples.txt'))).items(): cpuacc[k].append(v)
        temp = rd(os.path.join(root, d, r + '.start')).split()
        print('%s: install stage %.0f s (exit %s), icon-cache work %.1f s in %d calls, battery %s/10 C at start' % (r, st, m['install-end'][1], ic, len(calls), temp[1] if len(temp) > 1 else '?'))
    if not stages: continue
    print('install stage    median %.0f s   min-max %s s' % (med(stages), rng(stages)))
    print('icon-cache work  median %.1f s   min-max %s s   calls median %.0f' % (med(icons), rng(icons), med(ncalls)))
    print('download: outside every figure (the base holds the archives; marks bound it only in the base creation)')
    print('slowest packages / triggers (median seconds over runs, dpkg.log, 1 s resolution):')
    for (kind, name), v in sorted(stepacc.items(), key=lambda kv: -med(kv[1]))[:10]:
        print('   %6.0f s  %-9s %s' % (med(v), kind, name))
    print('CPU seconds by program (median over runs, rough: ps samples every 5 s):')
    for n, v in sorted(cpuacc.items(), key=lambda kv: -med(kv[1]))[:12]:
        print('   %6.0f s  %s' % (med(v), n))
PY
    ;;
*) sed -n '2,25p' "$0"; exit 2 ;;
esac
