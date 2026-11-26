#!/usr/bin/env bash
# Host test of guest/gnome/kestrel-devkit-min.c's sd_pid_get_user_unit: in GNOME Shell, "no unit found"
# (-ESRCH, what libsystemd says here) must read as -ENODATA ("not systemd managed"), or the Shell 50+
# fails its X11 services and Mutter's X11 display (X11 apps never appear). Elsewhere it stays inert.
#   tools/test-devkit-min.sh
set -euo pipefail
cd "$(dirname "$0")/.."
D=$(mktemp -d); trap 'rm -rf "$D"' EXIT
cat > "$D/sd.c" <<'C'
#include <errno.h>
#include <sys/types.h>
int sd_pid_get_user_unit(pid_t p, char **u) { (void)p; (void)u; return -ESRCH; }
C
cat > "$D/t.c" <<'C'
#include <errno.h>
#include <stdio.h>
#include <sys/types.h>
int sd_pid_get_user_unit(pid_t, char **);
int main(void) { char *u; int r = sd_pid_get_user_unit(1, &u); printf("%d\n", r); return r == -ENODATA ? 0 : 1; }
C
gcc -O2 -Wall -Werror -shared -fPIC -o "$D/libsd.so" "$D/sd.c"
gcc -O2 -Wall -Werror -shared -fPIC -o "$D/min.so" guest/gnome/kestrel-devkit-min.c -ldl
# the program is called gnome-shell (the library keeps itself only there)
gcc -O2 -Wall -Werror -o "$D/gnome-shell" "$D/t.c" -L"$D" -lsd -Wl,-rpath,"$D"
LD_PRELOAD="$D/min.so" "$D/gnome-shell" >/dev/null && echo "pass: -ESRCH becomes -ENODATA in gnome-shell"
