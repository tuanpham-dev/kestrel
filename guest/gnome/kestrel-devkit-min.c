/*
 * Preloaded into GNOME Shell's development kit viewer (mutter-devkit, GNOME Shell 50 and newer).
 *
 * A resizable viewer window asks GTK for a 480x480 minimum (mdk-monitor.c, gtk_widget_set_size_request),
 * so a desktop window smaller than that (a phone: 411 dp wide in portrait, under 480 high in landscape)
 * can't make the shell's screen follow it: the screen stays 480 wide or high, cropped by the window.
 * This drops that minimum, so the viewer, and with it the shell's screen, follows every size the
 * desktop window takes (a rotation, a resize).
 *
 * It also gives the shell's screen a refresh rate. The viewer drives the shell's screen cast and offers
 * its maximum frame rate as a range from 0/1 to 60/1 whose default is 0/1 (mdk-stream.c,
 * build_format_param); the shell makes its virtual monitor's refresh rate of the negotiated maximum
 * (meta-stream-source-virtual.c, create_mode_info), so the monitor runs at 0 Hz, and its presentation
 * feedback reports a refresh interval of 1 s / 0, which comes out as 4294967295 ns. GTK apps then wait
 * 4.3 s from one frame to the next: in a text field the first key showed at once, the next ones all
 * together seconds later. The default of that range is made its maximum (60/1) in every format the
 * viewer offers, so the monitor runs at 60 Hz.
 *
 *
 * In GNOME Shell itself it also answers for the shell not being managed by systemd. Shell 50 and newer
 * start Mutter's X11 services through systemd and ask libsystemd for their own user unit first
 * (sd_pid_get_user_unit); only -ENODATA ("not systemd managed") is taken as "nothing to do". Here (no
 * systemd, Android's cgroups) it says -ESRCH, the Shell logs "Error starting X11 services: Error
 * fetching own systemd unit: No such process" and Mutter gives up its X11 display ("Failed to init X11
 * display"): X11 apps then start but never appear, and the shell's Xwayland never answers.
 *
 * Inert elsewhere: GNOME Shell keeps it in its environment (it starts the viewer), any other program that
 * loads it (what the shell starts) takes its own entry out of LD_PRELOAD at once.
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <stdint.h>
#include <sys/types.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

static int in_viewer, keep;

/* Takes only this library's own entry out of LD_PRELOAD (root mode's libkestrel-root.so, for one,
 * stays for the children); the variable goes when nothing is left. */
static void drop_self(void)
{
    const char *cur = getenv("LD_PRELOAD");
    if (!cur)
        return;
    char out[4096];
    size_t o = 0;
    const char *p = cur;
    out[0] = 0;
    while (*p) {
        size_t n = strcspn(p, ": ");
        if (n) {
            const char *b = p, *e = p + n;
            for (const char *q = p; q < e; q++)
                if (*q == '/')
                    b = q + 1;
            int own = (size_t)(e - b) == strlen("libkestrel-devkit-min.so") &&
                      strncmp(b, "libkestrel-devkit-min.so", e - b) == 0;
            if (!own) {
                if (o + n + 2 > sizeof out)
                    return; /* too long to rewrite: leave it as it is */
                if (o)
                    out[o++] = ':';
                memcpy(out + o, p, n);
                o += n;
                out[o] = 0;
            }
        }
        p += n;
        if (*p)
            p++;
    }
    if (o)
        setenv("LD_PRELOAD", out, 1);
    else
        unsetenv("LD_PRELOAD");
}

__attribute__((constructor)) static void init(void)
{
    char exe[256];
    ssize_t n = readlink("/proc/self/exe", exe, sizeof exe - 1);
    if (n > 0) {
        exe[n] = 0;
        char *b = strrchr(exe, '/');
        const char *name = b ? b + 1 : exe;
        in_viewer = strcmp(name, "mutter-devkit") == 0;
        keep = in_viewer || strcmp(name, "gnome-shell") == 0;
    }
    if (!keep)
        drop_self();
}

void gtk_widget_set_size_request(void *widget, int width, int height)
{
    static void (*real)(void *, int, int);
    if (!real)
        real = (void (*)(void *, int, int))dlsym(RTLD_NEXT, "gtk_widget_set_size_request");
    if (in_viewer && width == 480 && height == 480)
        width = height = -1;
    if (real)
        real(widget, width, height);
}

/* libsystemd's answer for a process that no systemd unit runs: -ENODATA, for any error that says the
 * unit can't be found (-ESRCH, -ENOENT); the Shell's own caller treats that as not managed. */
int sd_pid_get_user_unit(pid_t pid, char **unit)
{
    static int (*real)(pid_t, char **);
    if (!real)
        real = (int (*)(pid_t, char **))dlsym(RTLD_NEXT, "sd_pid_get_user_unit");
    int r = real ? real(pid, unit) : -ENODATA;
    if (r == -ESRCH || r == -ENOENT)
        r = -ENODATA;
    return r;
}

/* SPA's POD layout and the few ids used here (spa/pod/pod.h, spa/utils/type.h, spa/param/format.h): a
 * stable ABI, spelled out so the library needs no PipeWire headers to build. */
struct pod { uint32_t size, type; };
enum { T_FRACTION = 11, T_OBJECT = 15, T_CHOICE = 19, OBJ_FORMAT = 0x40003, CHOICE_RANGE = 1,
       KEY_VIDEO_MAX_FRAMERATE = 0x20005 };
#define ROUND8(n) (((n) + 7u) & ~7u)

/* A Format object's maxFramerate range whose default is 0/1 gets its maximum as the default. */
static void fix_format(struct pod *p)
{
    if (!p || p->type != T_OBJECT || p->size < 8)
        return;
    uint8_t *body = (uint8_t *)(p + 1);
    if (((uint32_t *)body)[0] != OBJ_FORMAT)
        return;
    uint32_t off = 8; /* object body: type, id */
    while (off + 16 <= p->size) {
        uint32_t *prop = (uint32_t *)(body + off); /* key, flags, value pod (size, type) */
        uint32_t key = prop[0], vsize = prop[2], vtype = prop[3];
        if (off + 16 + vsize > p->size)
            return;
        if (key == KEY_VIDEO_MAX_FRAMERATE && vtype == T_CHOICE && vsize >= 8 + 8 + 3 * 8) {
            uint32_t *choice = prop + 4; /* choice type, flags, child (size, type), values */
            if (choice[0] == CHOICE_RANGE && choice[2] == 8 && choice[3] == T_FRACTION) {
                uint32_t *def = choice + 4, *max = choice + 8;
                if (def[0] == 0 && max[0] > 0) {
                    def[0] = max[0];
                    def[1] = max[1];
                }
            }
        }
        off += 16 + ROUND8(vsize);
    }
}

static void fix_params(const void **params, uint32_t n)
{
    if (!in_viewer || !params)
        return;
    for (uint32_t i = 0; i < n; i++)
        fix_format((struct pod *)params[i]);
}

int pw_stream_connect(void *stream, int direction, uint32_t target, int flags, const void **params, uint32_t n)
{
    static int (*real)(void *, int, uint32_t, int, const void **, uint32_t);
    if (!real)
        real = (int (*)(void *, int, uint32_t, int, const void **, uint32_t))dlsym(RTLD_NEXT, "pw_stream_connect");
    fix_params(params, n);
    return real ? real(stream, direction, target, flags, params, n) : -ENOSYS;
}

int pw_stream_update_params(void *stream, const void **params, uint32_t n)
{
    static int (*real)(void *, const void **, uint32_t);
    if (!real)
        real = (int (*)(void *, const void **, uint32_t))dlsym(RTLD_NEXT, "pw_stream_update_params");
    fix_params(params, n);
    return real ? real(stream, params, n) : -ENOSYS;
}
