#!/usr/bin/env bash
# Runs a command in the running session as the desktop user, with the environment of the
# desktop's panel (Wayland display, runtime directory, Mesa and session variables), so it shows
# on the desktop like an app started from the menu. Root mode only (tools/guest-root.sh).
# Development and test use only.   tools/guest-app.sh 'mpv --hwdec=vaapi /tmp/v.webm'
set -euo pipefail
cd "$(dirname "$0")/.."
B64=$(printf '%s' "$1" | base64 -w0)
exec tools/guest-root.sh "P=\$(pidof -s xfce4-panel || pidof -s plasmashell || pidof -s gnome-shell); U=\$(stat -c %U /proc/\$P); exec python3 -c 'import os,sys,base64,pwd; e=dict(l.split(\"=\",1) for l in open(\"/proc/%s/environ\"%sys.argv[1]).read().split(\"\\0\") if \"=\" in l); u=pwd.getpwnam(sys.argv[2]); os.setgid(u.pw_gid); os.initgroups(u.pw_name,u.pw_gid); os.setuid(u.pw_uid); os.chdir(u.pw_dir); os.execve(\"/bin/sh\",[\"sh\",\"-c\",base64.b64decode(sys.argv[3]).decode()],e)' \$P \$U $B64"
