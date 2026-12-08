#!/usr/bin/env bash
# Host test of guest/gnome/kestrel-devkit-min.c's sd_pid_get_user_unit: in GNOME Shell, "no unit found"
# (-ESRCH, what libsystemd says here) must read as -ENODATA ("not systemd managed"), or the Shell 50+
# fails its X11 services and Mutter's X11 display (X11 apps never appear). Elsewhere it stays inert.
# And its stream formats: in the viewer (mutter-devkit) the maxFramerate range's default 0/1 becomes its
# maximum, in pw_stream_connect and pw_stream_update_params, in each format the viewer builds (size fixed
# or a range, with or without modifiers), the rest of the format unchanged; in any other program nothing
# changes. Needs PipeWire's SPA headers (/usr/include/spa-0.2); without them that part is skipped.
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
if LD_PRELOAD="$D/min.so" "$D/gnome-shell" >/dev/null; then echo "pass: -ESRCH becomes -ENODATA in gnome-shell"; else echo "FAIL: -ESRCH becomes -ENODATA in gnome-shell"; exit 1; fi

# the frame-rate default, with formats built by SPA's own builder as mdk-stream.c builds them
if [ ! -r /usr/include/spa-0.2/spa/pod/builder.h ]; then
    echo "skip: frame rate (no SPA headers in /usr/include/spa-0.2)"
    exit 0
fi
cat > "$D/pw.c" <<'C'
#include <stdint.h>
#include <spa/pod/iter.h>
#include <spa/param/format.h>
/* stand-ins for libpipewire: each records the maxFramerate default of every param it is given */
uint32_t seen[16][2]; int n_seen;
static void rec(const struct spa_pod **p, uint32_t n) {
    for (uint32_t i = 0; i < n && n_seen < 16; i++) {
        const struct spa_pod_prop *pr = spa_pod_find_prop(p[i], NULL, SPA_FORMAT_VIDEO_maxFramerate);
        uint32_t k, c; const struct spa_fraction *v = SPA_POD_BODY_CONST(spa_pod_get_values(&pr->value, &k, &c));
        seen[n_seen][0] = v[0].num; seen[n_seen][1] = v[2].num; n_seen++;
    }
}
int pw_stream_connect(void *s, int d, uint32_t t, int f, const struct spa_pod **p, uint32_t n) { (void)s; (void)d; (void)t; (void)f; rec(p, n); return 0; }
int pw_stream_update_params(void *s, const struct spa_pod **p, uint32_t n) { (void)s; rec(p, n); return 0; }
C
cat > "$D/v.c" <<'C'
#include <stdio.h>
#include <string.h>
#include <spa/pod/builder.h>
#include <spa/pod/iter.h>
#include <spa/param/format.h>
#include <spa/param/video/raw.h>
extern uint32_t seen[16][2]; extern int n_seen;
int pw_stream_connect(void *, int, uint32_t, int, const struct spa_pod **, uint32_t);
int pw_stream_update_params(void *, const struct spa_pod **, uint32_t);
static struct spa_pod *build(struct spa_pod_builder *b, int resizable, int modifiers) {
    struct spa_pod_frame f; struct spa_fraction mn = SPA_FRACTION(0, 1), mx = SPA_FRACTION(60, 1);
    spa_pod_builder_push_object(b, &f, SPA_TYPE_OBJECT_Format, SPA_PARAM_EnumFormat);
    spa_pod_builder_add(b, SPA_FORMAT_mediaType, SPA_POD_Id(SPA_MEDIA_TYPE_video), 0);
    spa_pod_builder_add(b, SPA_FORMAT_mediaSubtype, SPA_POD_Id(SPA_MEDIA_SUBTYPE_raw), 0);
    spa_pod_builder_add(b, SPA_FORMAT_VIDEO_format, SPA_POD_Id(SPA_VIDEO_FORMAT_BGRx), 0);
    if (modifiers) {
        struct spa_pod_frame m;
        spa_pod_builder_prop(b, SPA_FORMAT_VIDEO_modifier, SPA_POD_PROP_FLAG_MANDATORY | SPA_POD_PROP_FLAG_DONT_FIXATE);
        spa_pod_builder_push_choice(b, &m, SPA_CHOICE_Enum, 0);
        spa_pod_builder_long(b, 0); spa_pod_builder_long(b, 0); spa_pod_builder_long(b, 0x0100000000000001);
        spa_pod_builder_pop(b, &m);
    }
    struct spa_rectangle r = SPA_RECTANGLE(1691, 1056), r1 = SPA_RECTANGLE(1, 1), r2 = SPA_RECTANGLE(INT32_MAX, INT32_MAX);
    if (resizable)
        spa_pod_builder_add(b, SPA_FORMAT_VIDEO_size, SPA_POD_Rectangle(&r), SPA_FORMAT_VIDEO_framerate, SPA_POD_Fraction(&SPA_FRACTION(0, 1)),
                            SPA_FORMAT_VIDEO_maxFramerate, SPA_POD_CHOICE_RANGE_Fraction(&mn, &mn, &mx), 0);
    else
        spa_pod_builder_add(b, SPA_FORMAT_VIDEO_size, SPA_POD_CHOICE_RANGE_Rectangle(&r1, &r1, &r2), SPA_FORMAT_VIDEO_framerate,
                            SPA_POD_Fraction(&SPA_FRACTION(0, 1)), SPA_FORMAT_VIDEO_maxFramerate, SPA_POD_CHOICE_RANGE_Fraction(&mn, &mn, &mx), 0);
    return spa_pod_builder_pop(b, &f);
}
int main(int argc, char **argv) {
    (void)argc;
    uint32_t want = strstr(argv[0], "mutter-devkit") ? 60 : 0;
    uint8_t buf[4][1024]; const struct spa_pod *p[4];
    for (int i = 0; i < 4; i++) { struct spa_pod_builder b = SPA_POD_BUILDER_INIT(buf[i], sizeof buf[i]); p[i] = build(&b, i & 1, i >> 1); }
    pw_stream_connect(NULL, 0, 0, 0, p, 2);
    pw_stream_update_params(NULL, p + 2, 2);
    int ok = n_seen == 4;
    for (int i = 0; i < n_seen; i++) ok &= seen[i][0] == want && seen[i][1] == 60;
    /* the rest of each format is as it was built: its framerate stays 0/1 */
    for (int i = 0; i < 4; i++) {
        struct spa_fraction fr; const struct spa_pod_prop *pr = spa_pod_find_prop(p[i], NULL, SPA_FORMAT_VIDEO_framerate);
        ok &= pr && spa_pod_get_fraction(&pr->value, &fr) == 0 && fr.num == 0 && fr.denom == 1;
    }
    printf("%s: default %u (want %u) in %d formats\n", argv[0], n_seen ? seen[0][0] : 99, want, n_seen);
    return !ok;
}
C
gcc -O2 -Wall -Werror -I/usr/include/spa-0.2 -shared -fPIC -o "$D/libpw.so" "$D/pw.c"
gcc -O2 -Wall -Werror -I/usr/include/spa-0.2 -o "$D/mutter-devkit" "$D/v.c" -L"$D" -lpw -Wl,-rpath,"$D"
cp "$D/mutter-devkit" "$D/other-viewer"
if LD_PRELOAD="$D/min.so" "$D/mutter-devkit" >/dev/null; then echo "pass: the viewer's maxFramerate default 0/1 becomes 60/1 (connect and update, 4 formats)"; else echo "FAIL: the viewer's maxFramerate default 0/1 becomes 60/1 (connect and update, 4 formats)"; exit 1; fi
if LD_PRELOAD="$D/min.so" "$D/other-viewer" >/dev/null; then echo "pass: another program's formats stay as they are"; else echo "FAIL: another program's formats stay as they are"; exit 1; fi
