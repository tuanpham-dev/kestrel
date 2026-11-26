/*
 * Preloaded into GNOME Shell's development kit viewer (mutter-devkit, GNOME Shell 50 and newer).
 *
 * A resizable viewer window asks GTK for a 480x480 minimum (mdk-monitor.c, gtk_widget_set_size_request),
 * so a desktop window smaller than that (a phone: 411 dp wide in portrait, under 480 high in landscape)
 * can't make the shell's screen follow it: the screen stays 480 wide or high, cropped by the window.
 * This drops that minimum, so the viewer, and with it the shell's screen, follows every size the
 * desktop window takes (a rotation, a resize).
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
