// Injects multi-finger touch gestures into a touchscreen's /dev/input/eventN as whole protocol B
// frames, one write() per frame, paced with clock_nanosleep (sendevent cannot keep 8 ms frames).
// Built by tools/touch-inject.sh with the NDK compiler:
//   aarch64-linux-android29-clang -static -O2 touch-inject.c -o touch-inject
// Run as root on the device; the script passes the node and axis ranges from `getevent -lp`.
//
//   touch-inject NODE XMAX YMAX SCREEN_W SCREEN_H ROTATION GESTURE ARGS...
//
// ROTATION is the display rotation (0..3, Surface.ROTATION_*). Coordinates are screen pixels of
// the rotated display. Gestures (times in ms; the first frame is at 0):
//   tap X Y [MS=50]                 one finger down at 0, up at MS
//   hold X Y MS                     the same, meant for long MS
//   swipe X1 Y1 X2 Y2 MS            one finger moves in a straight line, lifts at MS
//   hold-drag X Y HOLD_MS X2 Y2 MS  still for HOLD_MS, then moves for MS
//   two-swipe X Y DX DY MS          two fingers 120 px apart (centre X,Y) move by DX,DY
//   pinch X Y D1 D2 MS              two fingers on a horizontal line, distance D1 to D2
//   three-swipe X Y DY MS [STAGGER] three fingers 120 px apart move by DY; the first two land at
//                                   0, the third at STAGGER; all lift at MS
//   three-hold X Y MS               three fingers still
//   three-tap X Y MS                the same, meant for short MS
//   lone-three X Y LONE_MS MS [JITTER]  the first finger (at X-120, Y) lands alone and moves JITTER px in 100 ms; the other two land LONE_MS later; all lift at MS
//   double-tap X Y [GAP_MS=80]      two 50 ms taps GAP_MS apart (one finger at a time; slots 0 and 1)
//   triple-tap X Y [GAP_MS=80]      three of them
// A finger's id is its slot; BTN_TOUCH is 1 while any finger is down.
// Safety: NODE has to be /dev/input/eventN with INPUT_PROP_DIRECT (a touchscreen); numbers are
// plain decimals within range; no gesture lasts longer than 30 s; every slot is released at
// start and on SIGINT, SIGTERM and SIGHUP (a finger never stays down).
#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <math.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <time.h>
#include <unistd.h>

#define STEP_MS 8
#define MAXF 6
#define GAP 120.0
static double gapv = GAP;  // finger spacing: 120 px on a screen, 2500 units on a pad
static int pad;            // a touchpad (pad mode): finger-count tool buttons are sent too
#define MAX_MS 30000.0     // longest gesture
#define MAX_COORD 100000.0 // largest accepted number
#define MAXSLOTS 16

struct finger {
    double t_down, t_hold_end, t_up;  // ms
    double t_arrive;                  // ms: the move ends here (default t_up), the finger rests there until t_up
    double x0, y0, x1, y1;            // screen px: at t_hold_end and at t_up
    int down, id;                     // state while running
    int nw;                           // a path (the `path` gesture): waypoints wx/wy reached at wt (ms); the finger starts at x0,y0 at t_down
    double wx[12], wy[12], wt[12];
};

static int fd = -1;
static int xmax, ymax, sw, sh, rot;
static struct finger F[MAXF];
static int nf;
static int cur_slot = -1, next_id = 1;
static struct input_event buf[64];
static int nbuf;

static int nslots = MAXF;
static struct input_event rel[MAXSLOTS * 2 + 5];
static size_t nrel;

// the events that lift every slot, built once so a signal handler can send them with one write()
static void build_release(void) {
    struct input_event *e = rel;
    memset(rel, 0, sizeof rel);
    for (int i = 0; i < nslots; i++) {
        e->type = EV_ABS; e->code = ABS_MT_SLOT; e->value = i; e++;
        e->type = EV_ABS; e->code = ABS_MT_TRACKING_ID; e->value = -1; e++;
    }
    e->type = EV_KEY; e->code = BTN_TOUCH; e->value = 0; e++;
    if (pad) {
        e->type = EV_KEY; e->code = BTN_TOOL_FINGER; e->value = 0; e++;
        e->type = EV_KEY; e->code = BTN_TOOL_DOUBLETAP; e->value = 0; e++;
        e->type = EV_KEY; e->code = BTN_TOOL_TRIPLETAP; e->value = 0; e++;
    }
    e->type = EV_SYN; e->code = SYN_REPORT; e->value = 0; e++;
    nrel = (size_t)(e - rel);
}

static void release_all(void) {
    if (fd >= 0 && nrel) { ssize_t n = write(fd, rel, nrel * sizeof rel[0]); (void)n; }
}

static void on_signal(int sig) {
    release_all();
    _exit(128 + sig);  // only async-signal-safe calls here
}

static void ev(int type, int code, int value) {
    struct input_event *e = &buf[nbuf++];
    memset(e, 0, sizeof *e);  // the kernel stamps injected events itself
    e->type = type; e->code = code; e->value = value;
}

static void flush(void) {
    if (nbuf == 0) return;
    ev(EV_SYN, SYN_REPORT, 0);
    ssize_t n = write(fd, buf, nbuf * sizeof buf[0]);
    if (n != (ssize_t)(nbuf * sizeof buf[0])) { perror("write"); release_all(); exit(1); }
    nbuf = 0;
}

// screen px -> raw touchscreen units for the display rotation
static void to_raw(double x, double y, int *rx, int *ry) {
    double nx, ny;  // 0..1 in the panel's natural orientation
    switch (rot) {
    case 1: nx = 1.0 - y / sh; ny = x / sw; break;
    case 2: nx = 1.0 - x / sw; ny = 1.0 - y / sh; break;
    case 3: nx = y / sh; ny = 1.0 - x / sw; break;
    default: nx = x / sw; ny = y / sh; break;
    }
    nx = nx < 0 ? 0 : nx > 1 ? 1 : nx;
    ny = ny < 0 ? 0 : ny > 1 ? 1 : ny;
    *rx = (int)lround(nx * xmax);
    *ry = (int)lround(ny * ymax);
}

static void pos(struct finger *f, double t, double *x, double *y) {
    if (f->nw > 0) {
        double px = f->x0, py = f->y0, pt = f->t_down;
        for (int i = 0; i < f->nw; i++) {
            if (t <= f->wt[i]) {
                double k = f->wt[i] > pt ? (t - pt) / (f->wt[i] - pt) : 1;
                if (k < 0) k = 0;
                *x = px + (f->wx[i] - px) * k; *y = py + (f->wy[i] - py) * k;
                return;
            }
            px = f->wx[i]; py = f->wy[i]; pt = f->wt[i];
        }
        *x = px; *y = py;
        return;
    }
    if (t <= f->t_hold_end) { *x = f->x0; *y = f->y0; return; }
    double k = f->t_arrive > f->t_hold_end ? (t - f->t_hold_end) / (f->t_arrive - f->t_hold_end) : 1;
    if (k > 1) k = 1;
    *x = f->x0 + (f->x1 - f->x0) * k;
    *y = f->y0 + (f->y1 - f->y0) * k;
}

static void slot(int i) {
    if (cur_slot != i) { ev(EV_ABS, ABS_MT_SLOT, i); cur_slot = i; }
}

// One frame at time t: lands, moves, lifts.
static void frame(double t) {
    int any_before = 0, any_after = 0;
    for (int i = 0; i < nf; i++) any_before |= F[i].down;
    for (int i = 0; i < nf; i++) {
        struct finger *f = &F[i];
        double x, y; int rx, ry;
        if (!f->down && t >= f->t_down && t < f->t_up) {
            f->down = 1; f->id = next_id++;
            pos(f, t, &x, &y); to_raw(x, y, &rx, &ry);
            slot(i);
            ev(EV_ABS, ABS_MT_TRACKING_ID, f->id);
            ev(EV_ABS, ABS_MT_POSITION_X, rx);
            ev(EV_ABS, ABS_MT_POSITION_Y, ry);
        } else if (f->down && t >= f->t_up) {
            pos(f, f->t_up, &x, &y); to_raw(x, y, &rx, &ry);
            slot(i);
            ev(EV_ABS, ABS_MT_POSITION_X, rx);
            ev(EV_ABS, ABS_MT_POSITION_Y, ry);
            ev(EV_ABS, ABS_MT_TRACKING_ID, -1);
            f->down = 0; f->t_down = 1e18;  // never again
        } else if (f->down) {
            pos(f, t, &x, &y); to_raw(x, y, &rx, &ry);
            slot(i);
            ev(EV_ABS, ABS_MT_POSITION_X, rx);
            ev(EV_ABS, ABS_MT_POSITION_Y, ry);
        }
    }
    for (int i = 0; i < nf; i++) any_after |= F[i].down;
    if (pad) {  // the finger count, as a touchpad driver reports it
        static int last_n;
        int n = 0;
        for (int i = 0; i < nf; i++) n += F[i].down;
        if (n != last_n) {
            ev(EV_KEY, BTN_TOOL_FINGER, n == 1); ev(EV_KEY, BTN_TOOL_DOUBLETAP, n == 2); ev(EV_KEY, BTN_TOOL_TRIPLETAP, n >= 3);
            last_n = n;
        }
    }
    if (!any_before && any_after) ev(EV_KEY, BTN_TOUCH, 1);
    if (any_before && !any_after) ev(EV_KEY, BTN_TOUCH, 0);
    flush();
}

static double ms_now(const struct timespec *t0) {
    struct timespec n; clock_gettime(CLOCK_MONOTONIC, &n);
    return (n.tv_sec - t0->tv_sec) * 1000.0 + (n.tv_nsec - t0->tv_nsec) / 1e6;
}

static void sleep_until(const struct timespec *t0, double ms) {
    long long ns = (long long)(ms * 1e6) + t0->tv_nsec;
    struct timespec w = { t0->tv_sec + ns / 1000000000LL, ns % 1000000000LL };
    while (clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &w, NULL) == EINTR) {}
}

static void run(void) {
    // frame times: every STEP_MS, plus each landing and lift
    double end = 0;
    for (int i = 0; i < nf; i++) if (F[i].t_up > end) end = F[i].t_up;
    struct timespec t0; clock_gettime(CLOCK_MONOTONIC, &t0);
    t0.tv_nsec += 20 * 1000000L;  // start 20 ms from now so the first frame is on time
    if (t0.tv_nsec >= 1000000000L) { t0.tv_sec++; t0.tv_nsec -= 1000000000L; }
    double t = 0;
    int first = 1;
    for (;;) {
        double next = t + STEP_MS > end ? end : (floor(t / STEP_MS) + 1) * STEP_MS;
        if (first) { next = 0; first = 0; }
        // an event time between t and next
        for (int i = 0; i < nf; i++) {
            if (F[i].down == 0 && F[i].t_down > t && F[i].t_down < next) next = F[i].t_down;
            if (F[i].down && F[i].t_up > t && F[i].t_up < next) next = F[i].t_up;
        }
        t = next;
        sleep_until(&t0, t);
        frame(t);
        if (t >= end) break;
    }
    (void)ms_now;
}

static void add(double x, double y, double t_down, double hold_end, double x1, double y1, double t_up) {
    if (nf >= MAXF) { fprintf(stderr, "too many fingers\n"); exit(2); }
    if (!(t_down >= 0 && t_down <= hold_end && hold_end <= t_up && t_up <= MAX_MS)) {
        fprintf(stderr, "times out of range (0 to %.0f ms, in order)\n", MAX_MS);
        exit(2);
    }
    struct finger *f = &F[nf++];
    memset(f, 0, sizeof *f);
    f->t_down = t_down; f->t_hold_end = hold_end; f->t_up = t_up; f->t_arrive = t_up;
    f->x0 = x; f->y0 = y; f->x1 = x1; f->y1 = y1;
}

static void usage(void) {
    fprintf(stderr, "usage: touch-inject NODE XMAX YMAX W H ROT tap|hold|swipe|hold-drag|two-swipe|pinch|"
                    "three-swipe|three-hold|three-tap ARGS...\n");
    exit(2);
}

// a whole decimal number: no trailing text, finite, within +-MAX_COORD
static double num(const char *s) {
    char *end;
    errno = 0;
    double v = strtod(s, &end);
    if (end == s || *end || errno || !isfinite(v) || fabs(v) > MAX_COORD) {
        fprintf(stderr, "bad number: %s\n", s);
        exit(2);
    }
    return v;
}

static long inum(const char *s, long lo, long hi) {
    char *end;
    errno = 0;
    long v = strtol(s, &end, 10);
    if (end == s || *end || errno || v < lo || v > hi) {
        fprintf(stderr, "bad value: %s\n", s);
        exit(2);
    }
    return v;
}

// /dev/input/event<digits> only
static int is_event_path(const char *p) {
    const char *pre = "/dev/input/event";
    size_t n = strlen(pre);
    if (strncmp(p, pre, n) || !p[n]) return 0;
    for (const char *c = p + n; *c; c++) if (*c < '0' || *c > '9') return 0;
    return 1;
}

int main(int argc, char **argv) {
    if (argc < 8) usage();
    xmax = (int)inum(argv[2], 1, 1000000); ymax = (int)inum(argv[3], 1, 1000000);
    sw = (int)inum(argv[4], 1, 100000); sh = (int)inum(argv[5], 1, 100000);
    rot = (int)inum(argv[6], 0, 3);
    const char *g = argv[7];
    if (getenv("TOUCH_INJECT_PAD")) gapv = 2500;  // set by the script's -d; the node is still checked below
    double a[40] = {0};
    int na = argc - 8;
    if (na > 40) usage();
    for (int i = 0; i < na; i++) a[i] = num(argv[8 + i]);

    if (!strcmp(g, "tap") && na >= 2) {
        double ms = na >= 3 ? a[2] : 50;
        add(a[0], a[1], 0, 0, a[0], a[1], ms);
    } else if (!strcmp(g, "hold") && na >= 3) {
        add(a[0], a[1], 0, 0, a[0], a[1], a[2]);
    } else if (!strcmp(g, "swipe") && na >= 5) {
        add(a[0], a[1], 0, 0, a[2], a[3], a[4]);
    } else if (!strcmp(g, "hold-drag") && na >= 6) {
        add(a[0], a[1], 0, a[2], a[3], a[4], a[2] + a[5]);
    } else if (!strcmp(g, "two-swipe") && na >= 5) {
        add(a[0] - gapv / 2, a[1], 0, 0, a[0] - gapv / 2 + a[2], a[1] + a[3], a[4]);
        add(a[0] + gapv / 2, a[1], 0, 0, a[0] + gapv / 2 + a[2], a[1] + a[3], a[4]);
    } else if (!strcmp(g, "two-tap") && na >= 3) {
        add(a[0] - gapv / 2, a[1], 0, 0, a[0] - gapv / 2, a[1], a[2]);
        add(a[0] + gapv / 2, a[1], 0, 0, a[0] + gapv / 2, a[1], a[2]);
    } else if (!strcmp(g, "thumb-tap") && na >= 2) {
        // a thumb rests for 1500 ms; another finger taps (60 ms) at a[2] ms (default 600), one finger gap away
        double at = na >= 3 ? a[2] : 600;
        add(a[0], a[1], 0, 0, a[0], a[1], 1500);
        add(a[0] + 3 * gapv, a[1], at, at, a[0] + 3 * gapv, a[1], at + 60);
    } else if (!strcmp(g, "tap-drag") && na >= 4) {
        // a 50 ms tap, then 100 ms later a touch near it that drags by (a[2], a[3]) over a[4] ms (default 500)
        double dur = na >= 5 ? a[4] : 500;
        add(a[0], a[1], 0, 0, a[0], a[1], 50);
        add(a[0] + gapv / 2, a[1], 150, 150, a[0] + gapv / 2 + a[2], a[1] + a[3], 150 + dur);
    } else if (!strcmp(g, "pinch") && na >= 5) {
        add(a[0] - a[2] / 2, a[1], 0, 0, a[0] - a[3] / 2, a[1], a[4]);
        add(a[0] + a[2] / 2, a[1], 0, 0, a[0] + a[3] / 2, a[1], a[4]);
    } else if (!strcmp(g, "three-swipe") && na >= 4) {
        double st = na >= 5 ? a[4] : 0;
        for (int i = 0; i < 3; i++) {
            double x = a[0] + (i - 1) * gapv, td = i == 2 ? st : 0;
            add(x, a[1], td, td, x, a[1] + a[2], a[3]);
        }
    } else if ((!strcmp(g, "three-hold") || !strcmp(g, "three-tap")) && na >= 3) {
        for (int i = 0; i < 3; i++) add(a[0] + (i - 1) * gapv, a[1], 0, 0, a[0] + (i - 1) * gapv, a[1], a[2]);
    } else if (!strcmp(g, "lone-three") && na >= 4) {
        // the first finger lands alone and moves by JITTER px (default 0) in its first 100 ms; the other two land LONE_MS later
        // (8 ms apart); all rest until MS
        double j = na >= 5 ? a[4] : 0, l = a[2];
        add(a[0] - gapv, a[1], 0, 0, a[0] - gapv + j, a[1], a[3]);
        F[0].t_arrive = 100 < a[3] ? 100 : a[3];
        add(a[0], a[1], l, l, a[0], a[1], a[3]);
        add(a[0] + gapv, a[1], l + 8, l + 8, a[0] + gapv, a[1], a[3]);
    } else if ((!strcmp(g, "double-tap") || !strcmp(g, "triple-tap")) && na >= 2) {
        double gap = na >= 3 ? a[2] : 80;
        int n = g[0] == 'd' ? 2 : 3;
        for (int i = 0; i < n; i++) add(a[0], a[1], i * (50 + gap), i * (50 + gap), a[0], a[1], i * (50 + gap) + 50);
    } else if (!strcmp(g, "multi") && na >= 6 && na % 6 == 0) {
        for (int i = 0; i + 5 < na; i += 6) {
            double x2 = a[i + 4] < 0 ? a[i] : a[i + 4], y2 = a[i + 5] < 0 ? a[i + 1] : a[i + 5];
            add(a[i], a[i + 1], a[i + 2], a[i + 2], x2, y2, a[i + 3]);
        }
    } else if (!strcmp(g, "path") && na >= 5 && (na - 2) % 3 == 0 && (na - 2) / 3 <= 12) {
        // one finger: lands at X,Y at 0 ms, passes each waypoint (x y t) at its time, lifts at the last one
        int n = (na - 2) / 3;
        add(a[0], a[1], 0, 0, a[0], a[1], a[2 + 3 * (n - 1) + 2]);
        struct finger *f = &F[nf - 1];
        f->nw = n;
        for (int i = 0; i < n; i++) { f->wx[i] = a[2 + 3 * i]; f->wy[i] = a[3 + 3 * i]; f->wt[i] = a[4 + 3 * i]; }
    } else usage();

    if (!is_event_path(argv[1])) { fprintf(stderr, "%s: not a /dev/input/eventN path\n", argv[1]); return 2; }
    fd = open(argv[1], O_WRONLY);
    if (fd < 0) { perror(argv[1]); return 1; }
    uint8_t props[INPUT_PROP_MAX / 8 + 1];
    memset(props, 0, sizeof props);
    if (ioctl(fd, EVIOCGPROP(sizeof props), props) < 0) { perror("EVIOCGPROP"); return 2; }
    if (!(props[INPUT_PROP_DIRECT / 8] & (1 << (INPUT_PROP_DIRECT % 8)))) {
        // not a touchscreen: only a touchpad (INPUT_PROP_POINTER and "touchpad" in its name) is accepted
        char name[128] = "";
        ioctl(fd, EVIOCGNAME(sizeof name - 1), name);
        if (!(props[INPUT_PROP_POINTER / 8] & (1 << (INPUT_PROP_POINTER % 8))) || !strstr(name, "touchpad")) {
            fprintf(stderr, "%s: not a touchscreen (no INPUT_PROP_DIRECT) or a touchpad\n", argv[1]);
            return 2;
        }
        pad = 1;
    }
    struct input_absinfo ai;
    if (ioctl(fd, EVIOCGABS(ABS_MT_SLOT), &ai) == 0 && ai.maximum >= 0) {
        nslots = ai.maximum + 1 > MAXSLOTS ? MAXSLOTS : ai.maximum + 1;
    }
    build_release();
    struct sigaction sa;
    memset(&sa, 0, sizeof sa);
    sa.sa_handler = on_signal;
    sigaction(SIGINT, &sa, NULL); sigaction(SIGTERM, &sa, NULL); sigaction(SIGHUP, &sa, NULL);
    release_all();  // nothing from an earlier, killed run stays down
    run();
    close(fd);
    return 0;
}
