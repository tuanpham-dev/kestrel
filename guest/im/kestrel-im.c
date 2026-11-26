// kestrel-im: the input method of nested Wayland desktops (KDE Plasma's KWin; without it the
// keyboard never appeared in KDE). Apps inside KWin talk text-input to KWin, not to Kestrel, so
// Kestrel cannot tell when one wants text. KWin hands text-input to the input method it was told
// to start (kwinrc [Wayland] InputMethod, set by kestrel-plasma); this is that program. It binds
// zwp_input_method_v1 on KWin's socket and reports to the Kestrel app on /run/kestrel/to-host as
// kestrel-xim does for X11 apps:
//   xim<TAB>in | xim<TAB>out        a text field gained / lost focus
// which opens or closes Android's on-screen keyboard; what is typed there reaches KWin (and the
// app) as key presses through Kestrel's own seat, so nothing is committed from here.
//
// The text cursor (caret): zwp_input_method_v1 has no cursor event, but KWin puts the input panel's
// overlay surface just below the text cursor of the focused field (its text-input cursor rectangle).
// So this keeps a 1 px transparent overlay panel; KWin's helper script (kestrel-helper) reads that
// window's place and reports it as the caret to Kestrel (nested file: `spot`). KWin places an
// overlay panel only when its surface changes size or input region, so every context update (an
// edit moves the caret) flips the surface between 1x1 and 1x2.
//
// `kestrel-im tell in|out` only sends that line: GNOME Shell's extension (kestrel-keyboard@kestrel)
// runs it when the Shell's input method asks for an on-screen keyboard or puts it away, and
// `kestrel-im tell spot X Y` for where its text cursor is.
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <sys/mman.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <wayland-client.h>
#include "input-method-unstable-v1-client-protocol.h"

static struct zwp_input_method_v1 *im;
static struct wl_compositor *comp;
static struct wl_shm *shm;
static struct zwp_input_panel_v1 *panel;
static struct wl_surface *spot_surface;
static struct wl_buffer *spot_buf[2];   // 1x1 and 1x2, transparent
static int spot_flip;

// A transparent 1 px overlay panel; null when the compositor offers no input panel
static void spot_create(void) {
    if (!comp || !shm || !panel) return;
    int fd = memfd_create("kestrel-im", MFD_CLOEXEC);
    if (fd < 0 || ftruncate(fd, 8) < 0) { if (fd >= 0) close(fd); return; }
    struct wl_shm_pool *pool = wl_shm_create_pool(shm, fd, 8);
    close(fd);
    spot_buf[0] = wl_shm_pool_create_buffer(pool, 0, 1, 1, 4, WL_SHM_FORMAT_ARGB8888);
    spot_buf[1] = wl_shm_pool_create_buffer(pool, 0, 1, 2, 4, WL_SHM_FORMAT_ARGB8888);
    wl_shm_pool_destroy(pool);
    spot_surface = wl_compositor_create_surface(comp);
    // no clicks: an empty input region
    struct wl_region *none = wl_compositor_create_region(comp);
    wl_surface_set_input_region(spot_surface, none);
    wl_region_destroy(none);
    struct zwp_input_panel_surface_v1 *ps = zwp_input_panel_v1_get_input_panel_surface(panel, spot_surface);
    zwp_input_panel_surface_v1_set_overlay_panel(ps);
    wl_surface_attach(spot_surface, spot_buf[0], 0, 0);
    wl_surface_commit(spot_surface);
}

// Makes KWin place the panel again, below the field's current text cursor
static void spot_refresh(void) {
    if (!spot_surface) return;
    spot_flip ^= 1;
    wl_surface_attach(spot_surface, spot_buf[spot_flip], 0, 0);
    wl_surface_damage(spot_surface, 0, 0, 1, 2);
    wl_surface_commit(spot_surface);
}
// The context KWin activated last: a field has the focus while it is set. (Not a count: KWin may
// activate a new context for the same field, after an edit or when the focus returns, without
// deactivating the earlier one first; a count then never got back to 0 and Android's keyboard
// stayed open after the focus left the field.)
static struct zwp_input_method_context_v1 *current;
static volatile sig_atomic_t active;

// One line to the app (non-blocking: never wait on the app)
static void tell(const char *line) {
    fprintf(stderr, "kestrel-im: %s", line);
    int fd = open("/run/kestrel/to-host", O_WRONLY | O_NONBLOCK | O_CLOEXEC);
    if (fd < 0) return;
    if (write(fd, line, strlen(line)) < 0) { /* the app is not listening: nothing to do */ }
    close(fd);
}

// A context's details: not needed (the keyboard types keys, and Android has its own layout)
static void ctx_surrounding(void *d, struct zwp_input_method_context_v1 *c, const char *t, uint32_t cur, uint32_t anc) { spot_refresh(); }
static void ctx_reset(void *d, struct zwp_input_method_context_v1 *c) {}
static void ctx_content_type(void *d, struct zwp_input_method_context_v1 *c, uint32_t hint, uint32_t purpose) {}
static void ctx_invoke_action(void *d, struct zwp_input_method_context_v1 *c, uint32_t button, uint32_t index) {}
static void ctx_commit_state(void *d, struct zwp_input_method_context_v1 *c, uint32_t serial) { spot_refresh(); }
static void ctx_language(void *d, struct zwp_input_method_context_v1 *c, const char *lang) {}

static const struct zwp_input_method_context_v1_listener ctx_listener = {
    .surrounding_text = ctx_surrounding,
    .reset = ctx_reset,
    .content_type = ctx_content_type,
    .invoke_action = ctx_invoke_action,
    .commit_state = ctx_commit_state,
    .preferred_language = ctx_language,
};

// KWin activates a context when a text field gets the focus, deactivates it when it loses it.
// Each activation is told to the app again: after the person closed the keyboard by hand, the
// next activation (the field focused again) opens it again.
static void im_activate(void *d, struct zwp_input_method_v1 *m, struct zwp_input_method_context_v1 *c) {
    zwp_input_method_context_v1_add_listener(c, &ctx_listener, NULL);
    // an earlier context is replaced as the current one; it is destroyed when KWin deactivates it
    current = c;
    active = 1;
    spot_refresh();
    tell("xim\tin\n");
}

static void im_deactivate(void *d, struct zwp_input_method_v1 *m, struct zwp_input_method_context_v1 *c) {
    zwp_input_method_context_v1_destroy(c);
    // the deactivation of a context that was already replaced says nothing about the field now focused
    if (c != current) return;
    current = NULL;
    active = 0;
    tell("xim\tout\n");
}

static const struct zwp_input_method_v1_listener im_listener = {
    .activate = im_activate,
    .deactivate = im_deactivate,
};

static void global(void *d, struct wl_registry *r, uint32_t name, const char *iface, uint32_t version) {
    if (strcmp(iface, wl_compositor_interface.name) == 0) comp = wl_registry_bind(r, name, &wl_compositor_interface, 1);
    else if (strcmp(iface, wl_shm_interface.name) == 0) shm = wl_registry_bind(r, name, &wl_shm_interface, 1);
    else if (strcmp(iface, zwp_input_panel_v1_interface.name) == 0) panel = wl_registry_bind(r, name, &zwp_input_panel_v1_interface, 1);
    if (!im && strcmp(iface, zwp_input_method_v1_interface.name) == 0) {
        im = wl_registry_bind(r, name, &zwp_input_method_v1_interface, 1);
        zwp_input_method_v1_add_listener(im, &im_listener, NULL);
    }
}

static void global_remove(void *d, struct wl_registry *r, uint32_t name) {}

static const struct wl_registry_listener registry_listener = { .global = global, .global_remove = global_remove };

// KWin stops its input method with SIGTERM (Plasma's virtual keyboard setting changed): a field
// still focused must not leave Android's keyboard wanted. (open, write and _exit are
// async-signal-safe; tell() logs with stdio, so the line is written directly here.)
static void stopped(int sig) {
    if (active) {
        int fd = open("/run/kestrel/to-host", O_WRONLY | O_NONBLOCK | O_CLOEXEC);
        if (fd >= 0) { if (write(fd, "xim\tout\n", 8) < 0) { /* nothing to do */ } close(fd); }
    }
    _exit(0);
}

int main(int argc, char **argv) {
    // the app closing the FIFO between open and write must not kill this (KWin would count a crash)
    signal(SIGPIPE, SIG_IGN);
    // `tell spot X Y`: the text cursor's position (logical px in the nested desktop's output), for the
    // GNOME extension; Kestrel keeps the cursor above Android's keyboard
    if (argc == 5 && strcmp(argv[1], "tell") == 0 && strcmp(argv[2], "spot") == 0) {
        char line[64];
        snprintf(line, sizeof line, "xim\tspot\t%d\t%d\n", atoi(argv[3]), atoi(argv[4]));
        tell(line);
        return 0;
    }
    if (argc == 3 && strcmp(argv[1], "tell") == 0) {
        if (strcmp(argv[2], "in") == 0) tell("xim\tin\n");
        else if (strcmp(argv[2], "out") == 0) tell("xim\tout\n");
        else return 2;
        return 0;
    }
    signal(SIGTERM, stopped);
    signal(SIGINT, stopped);
    struct wl_display *dpy = wl_display_connect(NULL);
    if (!dpy) { fprintf(stderr, "kestrel-im: no Wayland display\n"); return 1; }
    struct wl_registry *reg = wl_display_get_registry(dpy);
    wl_registry_add_listener(reg, &registry_listener, NULL);
    wl_display_roundtrip(dpy);
    if (!im) { fprintf(stderr, "kestrel-im: the compositor offers no input method interface\n"); return 1; }
    spot_create();
    // While a field has the focus, the panel is nudged every 120 ms too: GTK does not tell KWin's input
    // method about every cursor move (no surrounding text change), and KWin places the panel only when
    // asked. (The standard prepare_read / poll / read_events loop.)
    for (;;) {
        while (wl_display_prepare_read(dpy) != 0) {
            if (wl_display_dispatch_pending(dpy) < 0) goto gone;
        }
        if (wl_display_flush(dpy) < 0 && errno != EAGAIN) { wl_display_cancel_read(dpy); break; }
        struct pollfd pfd = { .fd = wl_display_get_fd(dpy), .events = POLLIN };
        int n = poll(&pfd, 1, active ? 120 : -1);
        if (n > 0) {
            if (wl_display_read_events(dpy) < 0) break;
        } else {
            wl_display_cancel_read(dpy);
        }
        if (wl_display_dispatch_pending(dpy) < 0) break;
        if (n == 0 && active) spot_refresh();
    }
gone:
    // KWin went away (the session ends): no text field has the focus any more
    if (active) tell("xim\tout\n");
    return 0;
}
