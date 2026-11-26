// kestrel-xim: the X Input Method server of Kestrel's X display. X11 apps (xterm,
// Tk, Motif, Java...) know nothing of Wayland's text-input, so Kestrel cannot tell when one wants
// text; through XIM they say when a text area gains or loses focus, and where its cursor is.
//
// As the input method it also has the composing job Xlib gives up to a protocol IM: dead keys
// and the Compose key go through libxkbcommon's compose tables (the locale's), the result is
// committed to the app; every other key goes back to the app unchanged.
//
// It reports to the Kestrel app on /run/kestrel/to-host:
//   xim<TAB>in | xim<TAB>out             a text area gained / lost focus
//   xim<TAB>spot<TAB>x<TAB>y             its cursor, in X root coordinates
// which opens or closes Android's on-screen keyboard (what is typed there reaches the app as
// key presses) and keeps the cursor above it. Only input contexts that show text where the user
// types (PreeditPosition, PreeditCallbacks: xterm, Tk, Java text fields) count: games and other
// apps that open a context with no text area (PreeditNothing/None) do not pop the keyboard.
// Apps find it through XMODIFIERS=@im=kestrel (/etc/kestrel/environment).
#include <errno.h>
#include <fcntl.h>
#include <locale.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <xcb/xcb.h>
#include <xcb/xkb.h>
#include <xcb-imdkit/encoding.h>
#include <xcb-imdkit/imdkit.h>
#include <xkbcommon/xkbcommon.h>
#include <xkbcommon/xkbcommon-compose.h>
#include <xkbcommon/xkbcommon-x11.h>

static xcb_connection_t *conn;
static xcb_window_t root;
static xcb_im_input_context_t *focused;
static struct xkb_context *xkb;
static struct xkb_keymap *keymap;
static struct xkb_state *kstate;
static struct xkb_compose_table *ctable;
static int32_t kbd_device = -1;
static uint8_t xkb_event_base;
static int last_x = -1, last_y = -1;

// One line to the app (non-blocking: never wait on the app)
static void tell(const char *line) {
    fprintf(stderr, "kestrel-xim: %s", line); // its log (/var/log/kestrel/56-kestrel-xim.log)
    const char *dir = getenv("XDG_RUNTIME_DIR");
    char path[256];
    snprintf(path, sizeof path, "%s/to-host", dir ? dir : "/run/kestrel");
    int fd = open(path, O_WRONLY | O_NONBLOCK | O_CLOEXEC);
    if (fd < 0) return;
    if (write(fd, line, strlen(line)) < 0) { /* the app is not listening: nothing to do */ }
    close(fd);
}

static int shows_text(xcb_im_input_context_t *ic) {
    uint32_t style = xcb_im_input_context_get_input_style(ic);
    return (style & (XCB_IM_PreeditPosition | XCB_IM_PreeditCallbacks)) != 0;
}

// The text cursor of @ic in root coordinates, told to the app when it moved
static void report_spot(xcb_im_input_context_t *ic) {
    if (!(xcb_im_input_context_get_input_style(ic) & XCB_IM_PreeditPosition)) return;
    const xcb_im_preedit_attr_t *pa = xcb_im_input_context_get_preedit_attr(ic);
    xcb_window_t w = xcb_im_input_context_get_focus_window(ic);
    if (!w) w = xcb_im_input_context_get_client_window(ic);
    if (!pa || !w) return;
    xcb_translate_coordinates_reply_t *r = xcb_translate_coordinates_reply(conn,
        xcb_translate_coordinates(conn, w, root, pa->spot_location.x, pa->spot_location.y), NULL);
    if (!r) return;
    int x = r->dst_x, y = r->dst_y;
    free(r);
    if (x == last_x && y == last_y) return;
    last_x = x, last_y = y;
    char line[64];
    snprintf(line, sizeof line, "xim\tspot\t%d\t%d\n", x, y);
    tell(line);
}

// The keyboard's keymap (again after a layout change)
static void load_keymap(void) {
    struct xkb_keymap *k = xkb_x11_keymap_new_from_device(xkb, conn, kbd_device, XKB_KEYMAP_COMPILE_NO_FLAGS);
    if (!k) return;
    struct xkb_state *s = xkb_x11_state_new_from_device(k, conn, kbd_device);
    if (!s) { xkb_keymap_unref(k); return; }
    if (kstate) xkb_state_unref(kstate);
    if (keymap) xkb_keymap_unref(keymap);
    keymap = k, kstate = s;
}

// Per-context compose state (each text area composes on its own)
static struct xkb_compose_state *compose_of(xcb_im_input_context_t *ic) {
    struct xkb_compose_state *c = xcb_im_input_context_get_data(ic);
    if (!c && ctable) {
        c = xkb_compose_state_new(ctable, XKB_COMPOSE_STATE_NO_FLAGS);
        xcb_im_input_context_set_data(ic, c, (xcb_im_free_function)xkb_compose_state_unref);
    }
    return c;
}

// A key the app forwarded: composed or given back
static void key(xcb_im_t *im, xcb_im_input_context_t *ic, xcb_key_press_event_t *ev) {
    struct xkb_compose_state *c = compose_of(ic);
    int press = (ev->response_type & 0x7f) == XCB_KEY_PRESS;
    if (!c || !kstate || !press) { xcb_im_forward_event(im, ic, ev); return; }
    // the event's own modifiers and group (the server's state may already be ahead)
    xkb_state_update_mask(kstate, ev->state & 0xff, 0, 0, 0, 0, (ev->state >> 13) & 3);
    xkb_keysym_t sym = xkb_state_key_get_one_sym(kstate, ev->detail);
    if (xkb_compose_state_feed(c, sym) != XKB_COMPOSE_FEED_ACCEPTED) { xcb_im_forward_event(im, ic, ev); return; }
    switch (xkb_compose_state_get_status(c)) {
    case XKB_COMPOSE_NOTHING:
        xcb_im_forward_event(im, ic, ev); // not part of a sequence
        break;
    case XKB_COMPOSE_COMPOSING:
        break; // swallowed: more keys to come
    case XKB_COMPOSE_COMPOSED: {
        char utf8[64];
        int n = xkb_compose_state_get_utf8(c, utf8, sizeof utf8);
        xkb_keysym_t out = xkb_compose_state_get_one_sym(c);
        size_t clen = 0;
        char *ct = n > 0 ? xcb_utf8_to_compound_text(utf8, n, &clen) : NULL;
        if (ct) {
            xcb_im_commit_string(im, ic, XCB_XIM_LOOKUP_BOTH, ct, clen, out);
            free(ct);
        }
        xkb_compose_state_reset(c);
        break;
    }
    case XKB_COMPOSE_CANCELLED:
        xkb_compose_state_reset(c);
        break;
    }
}

static void callback(xcb_im_t *im, xcb_im_client_t *client, xcb_im_input_context_t *ic,
                     const xcb_im_packet_header_fr_t *hdr, void *frame, void *arg, void *user) {
    (void)client; (void)frame; (void)user;
    switch (hdr->major_opcode) {
    case XCB_XIM_FORWARD_EVENT:
        key(im, ic, (xcb_key_press_event_t *)arg);
        break;
    case XCB_XIM_SET_IC_FOCUS:
        fprintf(stderr, "kestrel-xim: focus, style 0x%x\n", xcb_im_input_context_get_input_style(ic));
        if (shows_text(ic)) {
            if (focused != ic) { focused = ic; last_x = last_y = -1; tell("xim\tin\n"); report_spot(ic); }
        } else if (focused) {
            // focus went to something with no text area (a game, a canvas)
            focused = NULL;
            tell("xim\tout\n");
        }
        break;
    case XCB_XIM_SET_IC_VALUES: // the cursor moved
        if (focused == ic) report_spot(ic);
        break;
    case XCB_XIM_UNSET_IC_FOCUS:
    case XCB_XIM_DESTROY_IC:
    case XCB_XIM_RESET_IC: {
        // a half-typed compose sequence does not carry over
        struct xkb_compose_state *c = xcb_im_input_context_get_data(ic);
        if (c) xkb_compose_state_reset(c);
        if (hdr->major_opcode != XCB_XIM_RESET_IC && focused == ic) { focused = NULL; tell("xim\tout\n"); }
        break;
    }
    default:
        break;
    }
}

int main(void) {
    setlocale(LC_ALL, "");
    xcb_compound_text_init();
    int screen = 0;
    // Kestrel starts Xwayland when the first X11 app needs it: wait for it, however long
    for (;;) {
        conn = xcb_connect(NULL, &screen);
        if (!xcb_connection_has_error(conn)) break;
        xcb_disconnect(conn);
        conn = NULL;
        sleep(2);
    }
    const xcb_setup_t *setup = xcb_get_setup(conn);
    xcb_screen_iterator_t it = xcb_setup_roots_iterator(setup);
    for (int i = 0; i < screen; i++) xcb_screen_next(&it);
    root = it.data->root;

    // keymap and compose table (the locale's: LANG from the session)
    xkb = xkb_context_new(XKB_CONTEXT_NO_FLAGS);
    if (xkb && xkb_x11_setup_xkb_extension(conn, XKB_X11_MIN_MAJOR_XKB_VERSION, XKB_X11_MIN_MINOR_XKB_VERSION,
                                           XKB_X11_SETUP_XKB_EXTENSION_NO_FLAGS, NULL, NULL, &xkb_event_base, NULL)) {
        kbd_device = xkb_x11_get_core_keyboard_device_id(conn);
        load_keymap();
        const char *loc = setlocale(LC_CTYPE, NULL);
        ctable = xkb_compose_table_new_from_locale(xkb, loc ? loc : "C", XKB_COMPOSE_COMPILE_NO_FLAGS);
        if (!ctable) ctable = xkb_compose_table_new_from_locale(xkb, "C", XKB_COMPOSE_COMPILE_NO_FLAGS);
        // a layout change: the keymap again
        uint16_t events = XCB_XKB_EVENT_TYPE_NEW_KEYBOARD_NOTIFY | XCB_XKB_EVENT_TYPE_MAP_NOTIFY;
        xcb_xkb_select_events(conn, kbd_device, events, 0, events, 0, 0, NULL);
    }
    if (!kstate || !ctable) fprintf(stderr, "kestrel-xim: no keymap or compose table: keys are not composed\n");

    xcb_window_t w = xcb_generate_id(conn);
    xcb_create_window(conn, XCB_COPY_FROM_PARENT, w, root, 0, 0, 1, 1, 0,
                      XCB_WINDOW_CLASS_INPUT_ONLY, XCB_COPY_FROM_PARENT, 0, NULL);
    uint32_t style_list[] = {
        XCB_IM_PreeditPosition | XCB_IM_StatusArea, XCB_IM_PreeditPosition | XCB_IM_StatusNothing,
        XCB_IM_PreeditPosition | XCB_IM_StatusNone, XCB_IM_PreeditCallbacks | XCB_IM_StatusNothing,
        XCB_IM_PreeditCallbacks | XCB_IM_StatusCallbacks, XCB_IM_PreeditCallbacks | XCB_IM_StatusNone,
        XCB_IM_PreeditNothing | XCB_IM_StatusNothing,
        XCB_IM_PreeditNothing | XCB_IM_StatusNone, XCB_IM_PreeditNone | XCB_IM_StatusNone,
    };
    xcb_im_styles_t styles = { sizeof style_list / sizeof style_list[0], style_list };
    xcb_im_encoding_t enc[] = { "COMPOUND_TEXT" };
    xcb_im_encodings_t encodings = { 1, enc };
    xcb_im_trigger_keys_t keys = { 0, NULL };
    xcb_im_t *im = xcb_im_create(conn, screen, w, "kestrel", XCB_IM_ALL_LOCALES, &styles, &keys, &keys,
                                 &encodings, XCB_EVENT_MASK_KEY_PRESS | XCB_EVENT_MASK_KEY_RELEASE, callback, NULL);
    if (im && getenv("KESTREL_XIM_DEBUG")) xcb_im_set_log_handler(im, (void (*)(const char *, ...))printf);
    if (!im || !xcb_im_open_im(im)) { fprintf(stderr, "kestrel-xim: cannot become the input method\n"); return 1; }
    fprintf(stderr, "kestrel-xim: the input method of %s\n", getenv("DISPLAY") ? getenv("DISPLAY") : "?");
    xcb_flush(conn);
    xcb_generic_event_t *ev;
    while ((ev = xcb_wait_for_event(conn))) {
        if (kbd_device >= 0 && (ev->response_type & 0x7f) == xkb_event_base) load_keymap();
        xcb_im_filter_event(im, ev);
        free(ev);
        xcb_flush(conn);
    }
    // the display went away (session stop): kestrel-init restarts us if it comes back
    if (focused) tell("xim\tout\n");
    xcb_im_close_im(im);
    xcb_im_destroy(im);
    return 0;
}
