#!/usr/bin/env bash
# CPU use of each thread of the Kestrel app over N seconds (default 10), % of one core.
#   tools/thread-cpu.sh [seconds]
set -euo pipefail
A=${ADB:-$HOME/Android/sdk/platform-tools/adb}
N=${1:-10}
$A shell su -c "'
P=\$(pidof app.kestrel.linux)
snap() { for t in /proc/\$P/task/*; do echo \$(basename \$t) \$(cut -d\" \" -f14,15 \$t/stat 2>/dev/null) \$(cat \$t/comm 2>/dev/null); done; }
snap > /data/local/tmp/cpu1; sleep $N; snap > /data/local/tmp/cpu2
awk -v n=$N \"NR==FNR {a[\\\$1]=\\\$2+\\\$3; next} (\\\$1 in a) {d=\\\$2+\\\$3-a[\\\$1]; if (d>0) printf \\\"%6.1f%%  %s\\\\n\\\", d*100/(n*100), \\\$4}\" /data/local/tmp/cpu1 /data/local/tmp/cpu2 | sort -rn | head -12
rm -f /data/local/tmp/cpu1 /data/local/tmp/cpu2
'"
