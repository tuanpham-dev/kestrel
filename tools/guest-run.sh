#!/usr/bin/env bash
# Runs a command in the Kestrel app's Linux system (debug build, through run-as) with the session
# environment a desktop app gets: Wayland display, runtime dir, allocator socket, Kestrel's Mesa.
# Runs as guest root unless KESTREL_USER is set. KESTREL_DNS=PORT gives it the app's DNS proxy
# (the port the running session uses: tools/guest-run.sh finds none by itself). KESTREL_GUEST=NAME
# runs in files/NAME instead of files/guest (a test root). Development and
# test use only.
#   tools/guest-run.sh 'weston-simple-shm'
set -euo pipefail
cd "$(dirname "$0")/.."
CMD=$1
B64=$(printf '%s' "$CMD" | base64 -w0)
# as the desktop user: runuser with that user's HOME (names only, no shell syntax)
RUNAS=
if [ -n "${KESTREL_USER:-}" ]; then
    [[ $KESTREL_USER =~ ^[a-z_][a-z0-9_-]*$ ]] || { echo "bad KESTREL_USER" >&2; exit 2; }
    RUNAS="runuser -u $KESTREL_USER -- env HOME=/home/$KESTREL_USER USER=$KESTREL_USER LOGNAME=$KESTREL_USER"
fi
tools/app-sh.sh '$KESTREL_LIB/libkestrel_run.so --backend trap --rootfs $KESTREL_FILES/'"${KESTREL_GUEST:-guest}"' --state $KESTREL_FILES/state-'"${KESTREL_GUEST:-guest}"' --run $KESTREL_FILES/run --gpu '"${KESTREL_DNS:+--dns $KESTREL_DNS}"' -- /usr/bin/env -i HOME=/root PATH=/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin XDG_RUNTIME_DIR=/run/kestrel WAYLAND_DISPLAY=wayland-0 KESTREL_ALLOC_SOCKET=/run/kestrel/kestrel-alloc '"${KESTREL_ENV:-}"' /bin/sh -c "set -a; grep -v ^# /etc/kestrel/environment | grep = > /tmp/.kenv; . /tmp/.kenv; set +a; echo '"$B64"' | base64 -d | '"$RUNAS"' sh"'
