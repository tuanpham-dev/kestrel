// Root mode's game controllers. Included by root.c.
//
// On the trap backend Burrow makes the app's controller sockets look like input devices (upstream/src/pad.c). Nothing is
// trapped in root mode, so a process of the root stage makes real ones: for every socket DIR/input/event<n> that the app
// serves (PadDevice.kt) it connects as a program would, makes a uinput device of what DIR/info/event<n> says, passes the
// events on, and passes the vibration a game asks for back. The guest gets the device's node in its own /dev/input and its
// entry in udev's database (ID_INPUT_JOYSTICK is what Wine and SDL look for); its /sys is the host's, which has the rest.
//
// Chromium reads only the joystick device, /dev/input/js<n>. A kernel with joydev makes one for the uinput device, and the
// guest gets that. Android's GKI kernels have no joydev: there the node is a FIFO this process writes struct js_event to (one
// stream: programs reading it at the same time would share it), and udev finds it in the sysfs entry of a second, empty
// uinput device whose event<k>/uevent and dev are covered in the guest by ones naming js<n> (sysfs itself, as libudev
// refuses a device on any other file system).
//
// Android sees the device too and would send its buttons to the app again: the app knows it by PADS_OWN in its name.
#include <linux/input.h>
#include <linux/joystick.h>
#include <linux/uinput.h>
#include <sys/inotify.h>
#include <sys/ioctl.h>
#include <sys/un.h>

#define PADS_MAX 8
#define PADS_OWN " (Kestrel)" // PadFormat.OWN in PadState.kt
#define PADS_EFFECT 0xff01    // upstream/src/pad.c: PAD_EFFECT, PAD_FORGET, PAD_EFFECTS
#define PADS_FORGET 0xff02
#define PADS_EFFECTS 16

struct pads_info { // struct pad_info of upstream/src/pad.c
    uint16_t id[4];
    char name[80], phys[64], uniq[64];
    uint8_t prop[4], ev[4], key[96], rel[2], abs[8], msc[2], ff[16];
    uint8_t keys[96];
    uint8_t pad_[4];
    struct { int32_t value, min, max, fuzz, flat, res; } axes[64];
};
_Static_assert(sizeof(struct pads_info) == 1984, "pad_info");

struct pads_dev {
    int sock, ui;           // -1: none
    int minor, number;      // of its node event<number>, -1 before it is known
    char sys[32];           // inputK
    struct input_event in;  // an event read in part
    size_t have;
    int resync;             // the app dropped events: the whole state follows the frame
    int js_minor;           // of js<n>, -1: none
    int js_name;            // the number in that node's name
    int js_ui;              // the empty device whose sysfs entry stands for a FIFO js<n>, -1: none
    int js;                 // the FIFO's writing end while a program reads it, -1: none
};

static const char *pads_dir, *pads_root;
static struct pads_dev pads[PADS_MAX];

static int pads_bit(const uint8_t *b, int n) { return b[n / 8] >> n % 8 & 1; }

static int pads_read_info(int n, struct pads_info *in) {
    char p[PATH_MAX];
    snprintf(p, sizeof p, "%s/info/event%d", pads_dir, n);
    int fd = open(p, O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
    if (fd < 0) return -1;
    ssize_t r = read(fd, in, sizeof *in);
    close(fd);
    in->name[sizeof in->name - 1] = in->phys[sizeof in->phys - 1] = 0;
    return r == (ssize_t)sizeof *in ? 0 : -1;
}

static void pads_put(int ui, int type, int code, int value) {
    struct input_event e = { .type = (uint16_t)type, .code = (uint16_t)code, .value = value };
    if (write(ui, &e, sizeof e) < 0) warn_("controller event");
}

// Every button and axis as the app has it now (the kernel passes on only what changes)
static void pads_state(int ui, const struct pads_info *in) {
    for (int k = 0; k < 96 * 8; k++) if (pads_bit(in->key, k)) pads_put(ui, EV_KEY, k, pads_bit(in->keys, k));
    for (int a = 0; a < 64; a++) if (pads_bit(in->abs, a)) pads_put(ui, EV_ABS, a, in->axes[a].value);
    pads_put(ui, EV_SYN, SYN_REPORT, 0);
}

static void pads_text(const char *path, const char *s) {
    unlink(path);
    int fd = open(path, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC | O_NOFOLLOW, 0644);
    if (fd < 0) { warn_(path); return; }
    if (write(fd, s, strlen(s)) < 0) warn_(path);
    fchmod(fd, 0644);
    close(fd);
}

// The three names of a device in the guest: its node and its two entries in udev's database
static void pads_names(const struct pads_dev *d, char node[PATH_MAX], char ev[PATH_MAX], char in[PATH_MAX]) {
    snprintf(node, PATH_MAX, "%s/dev/input/event%d", pads_root, d->number);
    snprintf(ev, PATH_MAX, "%s/run/udev/data/c13:%d", pads_root, d->minor);
    snprintf(in, PATH_MAX, "%s/run/udev/data/+input:%s", pads_root, d->sys);
}

// An axis as joydev gives it, -32767..32767 over its range
static int16_t pads_js_value(const struct pads_info *in, int code, int value) {
    long long min = in->axes[code].min, max = in->axes[code].max;
    if (max <= min) return 0;
    long long v = (2LL * value - max - min) * 32767 / (max - min);
    return (int16_t)(v < -32767 ? -32767 : v > 32767 ? 32767 : v);
}

// joydev's number of a button or axis: its place among the codes the device has (ours are all buttons above BTN_JOYSTICK)
static int pads_js_number(const uint8_t *bits, int code) {
    int n = 0;
    for (int i = 0; i < code; i++) n += pads_bit(bits, i);
    return n;
}

static void pads_js_put(struct pads_dev *d, int type, int number, int value) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    struct js_event e = { .time = (uint32_t)(t.tv_sec * 1000 + t.tv_nsec / 1000000), .value = (int16_t)value, .type = (uint8_t)type, .number = (uint8_t)number };
    // (a full pipe is a program that does not read: it misses events)
    if (d->js >= 0 && write(d->js, &e, sizeof e) < 0 && errno != EAGAIN) { close(d->js); d->js = -1; }
}

// What a joystick device sends first: every button and axis as it is now
static void pads_js_state(int n) {
    struct pads_dev *d = &pads[n];
    struct pads_info in;
    if (d->js < 0 || pads_read_info(n, &in)) return;
    for (int k = 0, i = 0; k < 96 * 8; k++) if (pads_bit(in.key, k)) pads_js_put(d, JS_EVENT_BUTTON | JS_EVENT_INIT, i++, pads_bit(in.keys, k));
    for (int a = 0, i = 0; a < 64; a++) if (pads_bit(in.abs, a)) pads_js_put(d, JS_EVENT_AXIS | JS_EVENT_INIT, i++, pads_js_value(&in, a, in.axes[a].value));
}

static void pads_js_event(int n, const struct input_event *e) {
    struct pads_dev *d = &pads[n];
    struct pads_info in;
    if (d->js < 0 || (e->type != EV_KEY && e->type != EV_ABS) || pads_read_info(n, &in)) return;
    if (e->type == EV_KEY && e->code < 96 * 8 && pads_bit(in.key, e->code))
        pads_js_put(d, JS_EVENT_BUTTON, pads_js_number(in.key, e->code), e->value != 0);
    else if (e->type == EV_ABS && e->code < 64 && pads_bit(in.abs, e->code))
        pads_js_put(d, JS_EVENT_AXIS, pads_js_number(in.abs, e->code), pads_js_value(&in, e->code, e->value));
}

// A program opened the FIFO js<n>: the writing end (refused while nobody reads), and the state
static void pads_js_opened(int n) {
    struct pads_dev *d = &pads[n];
    if (d->sock < 0 || d->js >= 0 || d->js_ui < 0) return;
    d->js = open(fmt("%s/dev/input/js%d", pads_root, n), O_WRONLY | O_NONBLOCK | O_CLOEXEC | O_NOFOLLOW);
    pads_js_state(n);
}

// The joystick device of controller n: the kernel's own, or the FIFO and the sysfs entry udev needs for it
static void pads_js_open(int n) {
    struct pads_dev *d = &pads[n];
    char p[PATH_MAX], v[32], node[PATH_MAX], sys[32] = "";
    snprintf(p, sizeof p, "/sys/devices/virtual/input/%s", d->sys);
    int major = 0, minor = -1, number = 0;
    DIR *dir = opendir(p);
    struct dirent *e;
    while (dir && minor < 0 && (e = readdir(dir))) {
        if (sscanf(e->d_name, "js%d", &number) != 1) continue;
        snprintf(p, sizeof p, "/sys/devices/virtual/input/%s/js%d/dev", d->sys, number);
        if (read_text(p, v, sizeof v) || sscanf(v, "%d:%d", &major, &minor) != 2 || major != 13) minor = -1;
    }
    if (dir) closedir(dir);
    const char *udev = "I:1000000\nE:ID_INPUT=1\nE:ID_INPUT_JOYSTICK=1\nE:ID_BUS=usb\nV:1\n";
    if (minor >= 0) {
        // named as the kernel names it: that is the name udev gives a reader of the guest's /sys
        snprintf(node, sizeof node, "%s/dev/input/js%d", pads_root, number);
        unlink(node);
        if (mknod(node, S_IFCHR | 0666, makedev(13, minor))) { warn_(node); return; }
        d->js_name = number;
    } else {
        struct pads_info in;
        if (pads_read_info(n, &in)) return;
        int ui = d->js_ui = open("/dev/uinput", O_RDWR | O_CLOEXEC | O_NONBLOCK);
        if (ui < 0) return;
        // no keys or axes: neither Android nor a game takes it for anything
        struct uinput_setup us = { .id = { in.id[0], in.id[1], in.id[2], in.id[3] } };
        snprintf(us.name, sizeof us.name, "%.60s%s", in.name, PADS_OWN);
        if (ioctl(ui, UI_DEV_SETUP, &us) || ioctl(ui, UI_DEV_CREATE) || ioctl(ui, UI_GET_SYSNAME(sizeof sys), sys) < 0) goto fail;
        sys[sizeof sys - 1] = 0;
        char ev[32] = "";
        snprintf(p, sizeof p, "/sys/devices/virtual/input/%s", sys);
        if ((dir = opendir(p))) {
            while ((e = readdir(dir))) if (sscanf(e->d_name, "event%d", &number) == 1) snprintf(ev, sizeof ev, "event%d", number);
            closedir(dir);
        }
        if (!ev[0]) goto fail;
        minor = n;
        snprintf(node, sizeof node, "%s/dev/input/js%d", pads_root, n);
        unlink(node);
        const char *names[] = { "uevent", "dev" };
        for (int i = 0; i < 2; i++) {
            char from[PATH_MAX], to[PATH_MAX];
            snprintf(from, sizeof from, "%s/run/kestrel-js%d-%s", pads_root, n, names[i]);
            snprintf(to, sizeof to, "%s/sys/devices/virtual/input/%s/%s/%s", pads_root, sys, ev, names[i]);
            if (i == 0) snprintf(p, sizeof p, "MAJOR=13\nMINOR=%d\nDEVNAME=input/js%d\n", n, n);
            else snprintf(p, sizeof p, "13:%d\n", n);
            pads_text(from, p);
            if (mount(from, to, NULL, MS_BIND, NULL)) { warn_(to); goto fail; }
        }
        if (mkfifo(node, 0666)) { warn_(node); goto fail; }
        d->js_name = n;
    }
    chmod(node, 0666);
    d->js_minor = minor;
    snprintf(p, sizeof p, "%s/run/udev/data/c13:%d", pads_root, minor);
    pads_text(p, udev);
    return;
fail:
    // (its sysfs entry goes with it, and the mounts on it)
    ioctl(d->js_ui, UI_DEV_DESTROY); close(d->js_ui); d->js_ui = -1;
}

static void pads_js_close(int n) {
    struct pads_dev *d = &pads[n];
    if (d->js_minor >= 0) {
        unlink(fmt("%s/dev/input/js%d", pads_root, d->js_name));
        unlink(fmt("%s/run/udev/data/c13:%d", pads_root, d->js_minor));
    }
    if (d->js >= 0) close(d->js);
    if (d->js_ui >= 0) { ioctl(d->js_ui, UI_DEV_DESTROY); close(d->js_ui); }
    d->js = d->js_ui = d->js_minor = -1;
}

static void pads_close(struct pads_dev *d) {
    if (d->sock < 0) return;
    pads_js_close((int)(d - pads));
    if (d->minor >= 0) {
        char node[PATH_MAX], ev[PATH_MAX], in[PATH_MAX];
        pads_names(d, node, ev, in);
        unlink(node); unlink(ev); unlink(in);
        fprintf(stderr, "kestrel-run (root): controller %d removed\n", (int)(d - pads));
    }
    if (d->ui >= 0) { ioctl(d->ui, UI_DEV_DESTROY); close(d->ui); }
    close(d->sock);
    d->sock = d->ui = d->minor = -1;
}

// The device's event node, from sysfs (d->minor stays -1 without one)
static void pads_node(struct pads_dev *d) {
    char p[PATH_MAX], v[32];
    snprintf(p, sizeof p, "/sys/devices/virtual/input/%s", d->sys);
    int major = 0, minor = 0, number = 0;
    DIR *dir = opendir(p);
    if (!dir) return;
    struct dirent *e;
    while (d->minor < 0 && (e = readdir(dir))) {
        if (sscanf(e->d_name, "event%d", &number) != 1) continue;
        snprintf(p, sizeof p, "/sys/devices/virtual/input/%s/event%d/dev", d->sys, number);
        if (!read_text(p, v, sizeof v) && sscanf(v, "%d:%d", &major, &minor) == 2 && major == 13) { d->minor = minor; d->number = number; }
    }
    closedir(dir);
}

static void pads_open(int n) {
    struct pads_dev *d = &pads[n];
    if (d->sock >= 0) return;
    struct sockaddr_un a = { .sun_family = AF_UNIX };
    if ((size_t)snprintf(a.sun_path, sizeof a.sun_path, "%s/input/event%d", pads_dir, n) >= sizeof a.sun_path) return;
    int s = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    // refused: not listening yet (the change of its mode that follows calls us again), or gone
    if (s < 0 || connect(s, (struct sockaddr *)&a, sizeof a)) { if (s >= 0) close(s); return; }
    d->sock = s; d->ui = d->minor = -1; d->have = 0; d->resync = 0;
    struct timeval tv = { 0, 100000 };
    setsockopt(s, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof tv);

    struct pads_info in;
    if (pads_read_info(n, &in)) { warn_("controller info"); pads_close(d); return; }
    int ui = d->ui = open("/dev/uinput", O_RDWR | O_CLOEXEC | O_NONBLOCK);
    if (ui < 0) { warn_("/dev/uinput"); pads_close(d); return; }
    int bad = 0;
    for (int t = 1; t < 32; t++) if (pads_bit(in.ev, t)) bad |= ioctl(ui, UI_SET_EVBIT, t);
    for (int k = 0; k < 96 * 8; k++) if (pads_bit(in.key, k)) bad |= ioctl(ui, UI_SET_KEYBIT, k);
    int ff = pads_bit(in.ev, EV_FF) && pads_bit(in.ff, FF_RUMBLE);
    if (ff) bad |= ioctl(ui, UI_SET_FFBIT, FF_RUMBLE);
    for (int x = 0; x < 64; x++) if (pads_bit(in.abs, x)) {
        struct uinput_abs_setup as = { .code = (uint16_t)x };
        as.absinfo.value = in.axes[x].value; as.absinfo.minimum = in.axes[x].min; as.absinfo.maximum = in.axes[x].max;
        as.absinfo.fuzz = in.axes[x].fuzz; as.absinfo.flat = in.axes[x].flat; as.absinfo.resolution = in.axes[x].res;
        bad |= ioctl(ui, UI_ABS_SETUP, &as);
    }
    bad |= ioctl(ui, UI_SET_PHYS, in.phys);
    struct uinput_setup us = { .id = { in.id[0], in.id[1], in.id[2], in.id[3] }, .ff_effects_max = ff ? PADS_EFFECTS : 0 };
    snprintf(us.name, sizeof us.name, "%.60s%s", in.name, PADS_OWN);
    if (bad || ioctl(ui, UI_DEV_SETUP, &us) || ioctl(ui, UI_DEV_CREATE)) { warn_("controller device"); pads_close(d); return; }
    if (ioctl(ui, UI_GET_SYSNAME(sizeof d->sys), d->sys) < 0) { warn_("controller name"); pads_close(d); return; }
    d->sys[sizeof d->sys - 1] = 0;
    pads_node(d);
    if (d->minor < 0) { fprintf(stderr, "kestrel-run (root): no event node for %s\n", d->sys); pads_close(d); return; }

    // the node last: games look when it appears
    char node[PATH_MAX], ev[PATH_MAX], inp[PATH_MAX];
    pads_names(d, node, ev, inp);
    const char *udev = "I:1000000\nE:ID_INPUT=1\nE:ID_INPUT_JOYSTICK=1\nE:ID_BUS=usb\nV:1\n";
    pads_text(inp, udev); pads_text(ev, udev);
    pads_state(ui, &in);
    pads_js_open(n);
    unlink(node);
    if (mknod(node, S_IFCHR | 0666, makedev(13, d->minor))) { warn_(node); pads_close(d); return; }
    chmod(node, 0666);
    fprintf(stderr, "kestrel-run (root): controller %d is /dev/input/event%d\n", n, d->number);
}

static void pads_tell(struct pads_dev *d, int64_t sec, int type, int code, int32_t value) {
    struct input_event e = { .type = (uint16_t)type, .code = (uint16_t)code, .value = value };
    e.time.tv_sec = sec;
    if (send(d->sock, &e, sizeof e, MSG_NOSIGNAL) < 0) warn_("vibration");
}

// What games ask of the device: effects uploaded and erased (each waits for our answer), played and stopped
static void pads_asked(struct pads_dev *d) {
    struct input_event e;
    while (read(d->ui, &e, sizeof e) == (ssize_t)sizeof e) {
        if (e.type == EV_UINPUT && e.code == UI_FF_UPLOAD) {
            struct uinput_ff_upload u = { .request_id = (uint32_t)e.value };
            if (ioctl(d->ui, UI_BEGIN_FF_UPLOAD, &u)) continue;
            u.retval = 0;
            if (u.effect.type != FF_RUMBLE || u.effect.id < 0 || u.effect.id >= PADS_EFFECTS) u.retval = -EINVAL;
            else pads_tell(d, u.effect.replay.length, PADS_EFFECT, u.effect.id,
                           (int32_t)((uint32_t)u.effect.u.rumble.strong_magnitude << 16 | u.effect.u.rumble.weak_magnitude));
            ioctl(d->ui, UI_END_FF_UPLOAD, &u);
        } else if (e.type == EV_UINPUT && e.code == UI_FF_ERASE) {
            struct uinput_ff_erase u = { .request_id = (uint32_t)e.value };
            if (ioctl(d->ui, UI_BEGIN_FF_ERASE, &u)) continue;
            u.retval = 0;
            pads_tell(d, 0, PADS_FORGET, (int)u.effect_id, 0);
            ioctl(d->ui, UI_END_FF_ERASE, &u);
        } else if (e.type == EV_FF && e.code < PADS_EFFECTS) pads_tell(d, 0, EV_FF, e.code, e.value);
    }
}

// The app's events, to the device; -1 when the controller is gone
static int pads_events(int n) {
    struct pads_dev *d = &pads[n];
    for (;;) {
        ssize_t r = recv(d->sock, (char *)&d->in + d->have, sizeof d->in - d->have, MSG_DONTWAIT);
        if (r < 0 && errno == EINTR) continue;
        if (r < 0 && errno == EAGAIN) return 0;
        if (r <= 0) return -1;
        if ((d->have += (size_t)r) < sizeof d->in) continue;
        d->have = 0;
        if (d->in.type == EV_SYN && d->in.code == SYN_DROPPED) { d->resync = 1; continue; }
        if (d->in.type != EV_SYN && d->in.type != EV_KEY && d->in.type != EV_ABS) continue;
        pads_put(d->ui, d->in.type, d->in.code, d->in.value);
        pads_js_event(n, &d->in);
        struct pads_info in;
        if (d->resync && d->in.type == EV_SYN && !pads_read_info(n, &in)) { d->resync = 0; pads_state(d->ui, &in); pads_js_state(n); }
    }
}

// Starts the process that serves the guest at @rootfs (its /dev and /run mounted) the controllers in @dir
static void pads_start(const char *rootfs, const char *dir) {
    pads_root = rootfs; pads_dir = dir;
    // (made here, so that games can watch the folder from their start)
    mkdir(fmt("%s/dev/input", rootfs), 0755);
    mkdir(fmt("%s/run/udev", rootfs), 0755);
    mkdir(fmt("%s/run/udev/data", rootfs), 0755);
    pid_t parent = getpid(), pid = fork();
    if (pid < 0) warn_("controllers");
    if (pid != 0) return;
    prctl_pdeath();
    if (getppid() != parent) _exit(0);
    signal(SIGPIPE, SIG_IGN);
    int nul = open("/dev/null", O_RDONLY | O_CLOEXEC);
    if (nul >= 0) { dup2(nul, 0); close(nul); } // stdin is the stage's control pipe
    for (int n = 0; n < PADS_MAX; n++) pads[n].sock = pads[n].ui = pads[n].minor = pads[n].js = pads[n].js_ui = pads[n].js_minor = -1;
    int opens = inotify_init1(IN_CLOEXEC | IN_NONBLOCK); // of the FIFOs
    if (opens < 0 || inotify_add_watch(opens, fmt("%s/dev/input", rootfs), IN_OPEN) < 0) warn_("joystick devices");
    int watch = inotify_init1(IN_CLOEXEC | IN_NONBLOCK);
    if (watch < 0 || inotify_add_watch(watch, fmt("%s/input", dir), IN_CREATE | IN_ATTRIB | IN_MOVED_TO) < 0) { warn_("controllers"); _exit(1); }
    for (int n = 0; n < PADS_MAX; n++) pads_open(n);
    for (;;) {
        struct pollfd p[2 + 3 * PADS_MAX];
        p[0] = (struct pollfd){ watch, POLLIN, 0 };
        // (poll skips a negative descriptor)
        for (int n = 0; n < PADS_MAX; n++) { p[1 + 2 * n] = (struct pollfd){ pads[n].sock, POLLIN, 0 }; p[2 + 2 * n] = (struct pollfd){ pads[n].ui, POLLIN, 0 }; }
        // (no events asked of a FIFO: POLLERR when its last reader is gone)
        p[1 + 2 * PADS_MAX] = (struct pollfd){ opens, POLLIN, 0 };
        for (int n = 0; n < PADS_MAX; n++) p[2 + 2 * PADS_MAX + n] = (struct pollfd){ pads[n].js, 0, 0 };
        if (poll(p, 2 + 3 * PADS_MAX, -1) < 0) { if (errno == EINTR) continue; _exit(1); }
        for (int n = 0; n < PADS_MAX; n++) {
            if (pads[n].sock < 0) continue;
            if (p[2 + 2 * n].revents & POLLIN) pads_asked(&pads[n]);
            // (opened again at once: a controller back within the app's second keeps its socket's name,
            // and no further change of the folder follows)
            if (p[1 + 2 * n].revents && pads_events(n)) { pads_close(&pads[n]); pads_open(n); }
        }
        for (int n = 0; n < PADS_MAX; n++)
            if (pads[n].js >= 0 && pads[n].js == p[2 + 2 * PADS_MAX + n].fd && p[2 + 2 * PADS_MAX + n].revents) { close(pads[n].js); pads[n].js = -1; }
        if (p[1 + 2 * PADS_MAX].revents) {
            char b[4096] __attribute__((aligned(8)));
            ssize_t r;
            while ((r = read(opens, b, sizeof b)) > 0)
                for (char *at = b; at < b + r; ) {
                    struct inotify_event *i = (struct inotify_event *)at;
                    int n;
                    if (i->len && sscanf(i->name, "js%d", &n) == 1 && n >= 0 && n < PADS_MAX) pads_js_opened(n);
                    at += sizeof *i + i->len;
                }
        }
        if (p[0].revents) {
            char b[4096] __attribute__((aligned(8)));
            while (read(watch, b, sizeof b) > 0) {}
            for (int n = 0; n < PADS_MAX; n++) pads_open(n);
        }
    }
}
