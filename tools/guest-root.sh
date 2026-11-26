#!/usr/bin/env bash
# Runs a command in the running root mode session, as guest root: in its mount and UTS
# namespaces, its cgroup and its SELinux domain, so what it starts (services, apps) belongs to the
# session like everything else there. The root mode counterpart of tools/guest-run.sh.
# KESTREL_USER=NAME runs it as that guest user. Development and test use only.
#   tools/guest-root.sh 'systemctl status postgresql'
set -euo pipefail
A=${ADB:-$HOME/Android/sdk/platform-tools/adb}
CMD=$1
B64=$(printf '%s' "$CMD" | base64 -w0)
RUNAS=
if [ -n "${KESTREL_USER:-}" ]; then
    [[ $KESTREL_USER =~ ^[a-z_][a-z0-9_-]*$ ]] || { echo "bad KESTREL_USER" >&2; exit 2; }
    RUNAS="runuser -u $KESTREL_USER -- env HOME=/home/$KESTREL_USER USER=$KESTREL_USER LOGNAME=$KESTREL_USER"
fi
INIT=$($A shell su -c "'pidof kestrel-init'" | tr -d '\r' | awk '{print $1}')
[ -n "$INIT" ] || { echo "no root mode session running" >&2; exit 1; }
CG=$($A shell su -c "'grep -o \"kestrel/[0-9]*\" /proc/$INIT/cgroup'" | tr -d '\r')
CTX=$($A shell su -c "'cat /proc/$INIT/attr/current'" | tr -d '\0\r')
$A shell su -Z "$CTX" -c "'echo \$\$ > /sys/fs/cgroup/$CG/cgroup.procs; exec /data/adb/magisk/busybox nsenter -t $INIT -m -u -- chroot /proc/$INIT/root /usr/bin/env -i HOME=/root TERM=dumb PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin LD_PRELOAD=/usr/lib/aarch64-linux-gnu/kestrel/libkestrel-root.so /bin/sh -c \"echo $B64 | base64 -d | $RUNAS sh\"'"
