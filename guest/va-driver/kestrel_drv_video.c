/*
 * Kestrel's VA-API driver: hardware video decoding through Android's MediaCodec.
 *
 * Each decoding context connects to the app's video service (KESTREL_VIDEO_SOCKET, wire format in
 * protocols/video-socket.md) and sends every picture's whole bitstream; Android decodes it and
 * sends the picture back as an NV12 dma-buf, which becomes the VA surface's memory. Exported
 * surfaces (vaExportSurfaceHandle, DRM PRIME 2) are those dma-bufs; vaDeriveImage / vaGetImage map
 * them. Android keeps its own reference pictures, so the guest's surfaces only carry output.
 *
 * VP9 hidden frames (show_frame = 0) produce no picture; a client shows one later through
 * show_existing_frame, which never reaches the driver (FFmpeg reuses the surface). So right after
 * a hidden frame, the driver asks Android to show it (a one-byte show_existing_frame header for a
 * slot the frame was stored in) and keeps that picture as the surface's content.
 *
 * Codecs: VP9 profile 0; H.264 (constrained baseline, main, high) and HEVC Main, whose parameter
 * sets are rebuilt from VA's picture parameters (VA never passes the stream's own; HEVC slice
 * headers get their reference sets written in); AV1 profile 0, whose sequence and frame headers
 * are rebuilt, each frame held until the next shows which reference slots it refreshed. Built in the guest by tools/build-va.sh; installed by kestrel-session as
 * /usr/lib/aarch64-linux-gnu/dri/kestrel_drv_video.so (LIBVA_DRIVER_NAME=kestrel).
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/dma-buf.h>
#include <poll.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#include <va/va.h>
#include <va/va_backend.h>
#include <va/va_dec_av1.h>
#include <va/va_dec_hevc.h>
#include <va/va_dec_vp9.h>
#include <va/va_drmcommon.h>

#define KVID_MAGIC 0x4449564bu
#define KVID_VERSION 1
enum { M_OPEN = 1, M_DECODE = 2, M_RELEASE = 3, M_FLUSH = 4, M_OPENED = 101, M_FRAME = 102, M_ERROR = 103, M_FLUSHED = 104, M_EVICTED = 105 };
enum { CODEC_VP9 = 1, CODEC_AV1 = 2, CODEC_H264 = 3, CODEC_HEVC = 4 };

#define ALLOC_MAGIC 0x41584e44u
#define DRM_FMT_R8 0x20203852u
#define DRM_FMT_GR88 0x38385247u
#define DRM_FMT_NV12 0x3231564eu
#define DRM_FMT_ABGR8888 0x34324241u

#define MAX_DIM 8192
#define MAX_CONTEXTS 32
#define SYNC_TIMEOUT_MS 1000
#define NUDGE_AFTER_MS 20
#define MAX_NUDGES 8
#define H264_EOS_AFTER_MS 300

/* Object ids: the kind in the top bits, so a stale or wrong id never aliases another kind. */
#define ID_CONFIG 0x10000000u
#define ID_CONTEXT 0x20000000u
#define ID_SURFACE 0x30000000u
#define ID_BUFFER 0x40000000u
#define ID_IMAGE 0x50000000u
#define ID_KIND 0xf0000000u
#define ID_INDEX 0x0fffffffu

static int debug;
/* testing: every AV1 frame takes the held path (KESTREL_VA_AV1_HOLD=1) */
static int av1_hold_all;
#define LOG(...) do { if (debug) { fprintf(stderr, "kestrel-va: " __VA_ARGS__); fputc('\n', stderr); } } while (0)

struct config {
    int used;
    VAProfile profile;
    VAEntrypoint entrypoint;
};

struct surface {
    int used;
    unsigned width, height;
    VAContextID context;
    uint32_t gen;      /* bumped by every picture decoded into it */
    int pending;       /* a picture was sent and its frame has not come back */
    int fd;            /* the current picture's dma-buf, or -1 */
    uint64_t tag;      /* the picture the fd belongs to (to release it) */
    uint32_t fourcc, offsets[2], pitches[2], fw, fh;
    uint64_t size;
    int av1_hidden_key; /* AV1: a hidden key frame, shown (and stored everywhere) when the stream shows it */
};

struct buffer {
    int used;
    VABufferType type;
    unsigned size, num;
    void *data;
    /* an image buffer mapping a surface's dma-buf (vaDeriveImage) */
    VASurfaceID derived;
    void *map;
    size_t map_len;
    int map_fd;
};

struct image {
    int used;
    VAImage img;
    VASurfaceID derived; /* VA_INVALID_ID for a plain image */
};

struct context {
    int used;
    VAConfigID config;
    int codec;
    unsigned width, height;
    int sock;
    int dead;
    int keyed; /* a key frame was sent: every reference slot holds a picture */
    int need_idr; /* after an end of stream: only an IDR picture starts again */
    uint64_t pictures; /* pictures sent so far (a stalled wait looks whether any came) */
    uint64_t waits, waited_ms, long_waits; /* debug statistics */
    /* pictures to give back to Android, sent by whoever next holds the write lock */
    uint64_t rel[64];
    unsigned n_rel;
    /* the picture being assembled */
    VASurfaceID target;
    VADecPictureParameterBufferVP9 vp9;
    VAPictureParameterBufferH264 h264;
    VAIQMatrixBufferH264 iq;
    int have_iq;
    VAProfile profile;
    /* H.264 slices of the picture, waiting for their data buffer */
    VASliceParameterBufferH264 *slices;
    /* HEVC: the picture's parameters and scaling lists */
    VAPictureParameterBufferHEVC hevc;
    VAIQMatrixBufferHEVC hiq;
    int have_hiq;
    VASliceParameterBufferHEVC *hslices;
    unsigned n_hslices, cap_hslices;
    /* AV1: the picture's parameters and tiles; Android's reference slots as the driver keeps them
     * (which surface each holds, its order hint and global motion: not the stream's slots, which
     * the driver cannot see, but the same pictures under other numbers) */
    VADecPictureParameterBufferAV1 av1;
    VASliceParameterBufferAV1 *aslices;
    unsigned n_aslices, cap_aslices;
    VASurfaceID dslot[8], dslot_out[8]; /* the surface, and the one its picture is shown in */
    int dslot_hint[8];
    int32_t dslot_gm[8][7][6];
    /* a frame held until the next one shows which pictures it replaced (only when every Android
     * slot holds a different live picture): its surface (slot identity) and the surface its
     * picture is shown in (another one with film grain) */
    struct { int valid; VADecPictureParameterBufferAV1 pic; uint8_t *tg; size_t tg_len; VASurfaceID surf, out; uint64_t tag; int shown; } pend;
    unsigned n_slices, cap_slices;
    /* the picture's first slice: NAL type, slice type, and its header's override flag */
    int first_nal, first_type, first_override, first_seen, first_l0, first_l1, first_pps;
    /* parameter sets last sent, so they go again only when they change */
    uint8_t sent_ps[2048];
    size_t sent_ps_len;
    /* PPS default reference counts, learnt from a slice that does not override them */
    int ref_defaults_known, ref_l0, ref_l1;
    VASurfaceID prev_target;
    int prev_field;
    int have_pic;
    uint8_t *bits;
    size_t bits_len, bits_cap;
};

struct driver {
    pthread_mutex_t lock;
    struct config *configs; unsigned n_configs;
    /* fixed slots. Per slot, initialised once and never cleared: "rd" serialises reading the
     * session's socket, "wr" writing to it and the picture being assembled (lock order: rd before
     * wr, and never a blocking rd while holding wr); "gen" changes whenever the slot's context is
     * made or destroyed, so a thread that waited for a lock can tell its context went away. */
    struct context contexts[MAX_CONTEXTS]; unsigned n_contexts;
    pthread_mutex_t rd[MAX_CONTEXTS], wr[MAX_CONTEXTS];
    uint32_t slot_gen[MAX_CONTEXTS];
    struct surface *surfaces; unsigned n_surfaces;
    struct buffer *buffers; unsigned n_buffers;
    struct image *images; unsigned n_images;
    char video_path[108], alloc_path[108];
    /* black pictures for surfaces nothing was decoded into, one per size */
    struct black { unsigned w, h; int fd, sock; uint32_t pitch; uint64_t size; } blacks[8];
    unsigned n_blacks;
};

#define DRV(ctx) ((struct driver *)(ctx)->pDriverData)

/* ---- object tables ---- */

#define TABLE_GET(T, field, n, kind)                                                     \
    static T *get_##field(struct driver *d, unsigned id) {                               \
        if ((id & ID_KIND) != kind || (id & ID_INDEX) >= d->n) return NULL;              \
        T *o = &d->field[id & ID_INDEX];                                                  \
        return o->used ? o : NULL;                                                        \
    }                                                                                     \
    static int new_##field(struct driver *d, unsigned *id) {                             \
        for (unsigned i = 0; i < d->n; i++)                                               \
            if (!d->field[i].used) { memset(&d->field[i], 0, sizeof(T)); d->field[i].used = 1; *id = kind | i; return 0; } \
        unsigned nn = d->n ? d->n * 2 : 16;                                               \
        if (nn > ID_INDEX) return -1;                                                     \
        T *p = realloc(d->field, nn * sizeof(T));                                         \
        if (!p) return -1;                                                                \
        memset(p + d->n, 0, (nn - d->n) * sizeof(T));                                     \
        d->field = p;                                                                     \
        unsigned i = d->n; d->n = nn;                                                     \
        d->field[i].used = 1; *id = kind | i; return 0;                                   \
    }

TABLE_GET(struct config, configs, n_configs, ID_CONFIG)
static struct context *get_contexts(struct driver *d, unsigned id) {
    if ((id & ID_KIND) != ID_CONTEXT || (id & ID_INDEX) >= MAX_CONTEXTS) return NULL;
    struct context *c = &d->contexts[id & ID_INDEX];
    return c->used ? c : NULL;
}
static int new_contexts(struct driver *d, unsigned *id) {
    for (unsigned i = 0; i < MAX_CONTEXTS; i++)
        if (!d->contexts[i].used) {
            memset(&d->contexts[i], 0, sizeof d->contexts[i]);
            d->contexts[i].used = 1;
            d->slot_gen[i]++;
            if (i >= d->n_contexts) d->n_contexts = i + 1;
            *id = ID_CONTEXT | i;
            return 0;
        }
    return -1;
}
TABLE_GET(struct surface, surfaces, n_surfaces, ID_SURFACE)
TABLE_GET(struct buffer, buffers, n_buffers, ID_BUFFER)
TABLE_GET(struct image, images, n_images, ID_IMAGE)

/* ---- socket helpers ---- */

static int write_all(int fd, const void *p, size_t n) {
    const uint8_t *b = p;
    while (n) {
        ssize_t w = send(fd, b, n, MSG_NOSIGNAL);
        if (w < 0 && errno == EINTR) continue;
        if (w <= 0) return -1;
        b += w; n -= w;
    }
    return 0;
}

static int read_all(int fd, void *p, size_t n, int timeout_ms) {
    uint8_t *b = p;
    while (n) {
        struct pollfd pf = { fd, POLLIN, 0 };
        int r = poll(&pf, 1, timeout_ms);
        if (r < 0 && errno == EINTR) continue;
        if (r <= 0) return -1;
        ssize_t got = read(fd, b, n);
        if (got < 0 && errno == EINTR) continue;
        if (got <= 0) return -1;
        b += got; n -= got;
    }
    return 0;
}

/* One message as one sendmsg (continued on a short write), so messages never interleave. */
static int send_msg(int fd, uint32_t type, const void *a, size_t alen, const void *b, size_t blen) {
    uint32_t h[2] = { type, (uint32_t)(alen + blen) };
    struct iovec iov[3] = { { h, 8 }, { (void *)a, alen }, { (void *)b, blen } };
    int n = 3, i = 0;
    while (i < n) {
        struct msghdr m = { .msg_iov = iov + i, .msg_iovlen = n - i };
        ssize_t w = sendmsg(fd, &m, MSG_NOSIGNAL);
        if (w < 0 && errno == EINTR) continue;
        if (w < 0) return -1;
        while (i < n && (size_t)w >= iov[i].iov_len) { w -= iov[i].iov_len; i++; }
        if (i < n) { iov[i].iov_base = (uint8_t *)iov[i].iov_base + w; iov[i].iov_len -= w; }
    }
    return 0;
}

/* Reads one message header, with the fd it may carry; returns 0 or -1 (closed, timed out). */
static int recv_header(int fd, uint32_t h[2], int *passed, int timeout_ms) {
    *passed = -1;
    struct pollfd pf = { fd, POLLIN, 0 };
    int r;
    do r = poll(&pf, 1, timeout_ms); while (r < 0 && errno == EINTR);
    if (r <= 0) return -1;
    char control[CMSG_SPACE(sizeof(int) * 4)];
    struct iovec iov = { h, 8 };
    struct msghdr m = { .msg_iov = &iov, .msg_iovlen = 1, .msg_control = control, .msg_controllen = sizeof control };
    ssize_t n;
    do n = recvmsg(fd, &m, MSG_CMSG_CLOEXEC); while (n < 0 && errno == EINTR);
    if (n <= 0) return -1;
    for (struct cmsghdr *c = CMSG_FIRSTHDR(&m); c; c = CMSG_NXTHDR(&m, c))
        if (c->cmsg_level == SOL_SOCKET && c->cmsg_type == SCM_RIGHTS) {
            int nfd = (c->cmsg_len - CMSG_LEN(0)) / sizeof(int);
            for (int i = 0; i < nfd; i++) {
                int x;
                memcpy(&x, CMSG_DATA(c) + i * sizeof(int), sizeof x);
                if (*passed < 0) *passed = x; else close(x);
            }
        }
    if (n < 8 && read_all(fd, (uint8_t *)h + n, 8 - n, timeout_ms)) {
        if (*passed >= 0) close(*passed);
        return -1;
    }
    return 0;
}

static int connect_unix(const char *path) {
    int s = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (s < 0) return -1;
    struct sockaddr_un a = { .sun_family = AF_UNIX };
    snprintf(a.sun_path, sizeof a.sun_path, "%s", path);
    if (connect(s, (struct sockaddr *)&a, sizeof a) < 0) { close(s); return -1; }
    return s;
}

static int64_t now_ms(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000 + t.tv_nsec / 1000000;
}

/* ---- contexts held across locks ---- */

struct cref { struct context *c; unsigned slot; uint32_t gen; };

/* Takes the slot's lock m (d->rd or d->wr) for context id; fails if the context is gone by then.
 * Called without d->lock. */
static int cref_lock(struct driver *d, unsigned id, pthread_mutex_t *locks, struct cref *r) {
    pthread_mutex_lock(&d->lock);
    struct context *c = get_contexts(d, id);
    if (!c) { pthread_mutex_unlock(&d->lock); return -1; }
    r->c = c; r->slot = id & ID_INDEX; r->gen = d->slot_gen[r->slot];
    pthread_mutex_unlock(&d->lock);
    pthread_mutex_lock(&locks[r->slot]);
    pthread_mutex_lock(&d->lock);
    int ok = r->c->used && d->slot_gen[r->slot] == r->gen;
    pthread_mutex_unlock(&d->lock);
    if (!ok) { pthread_mutex_unlock(&locks[r->slot]); return -1; }
    return 0;
}

/* ---- frames from the app ---- */

/* The surface's picture goes back to Android: queued (driver lock held), sent with the write lock. */
static void release_picture(struct context *c, struct surface *s) {
    if (s->fd >= 0) {
        close(s->fd);
        s->fd = -1;
        /* a full queue drops it: Android takes pictures back by itself when a client holds many */
        if (c && s->tag && c->n_rel < sizeof c->rel / sizeof c->rel[0]) c->rel[c->n_rel++] = s->tag;
    }
    s->tag = 0;
}

/* Sends the queued releases (the slot's write lock held, not the driver lock). */
static void flush_releases(struct driver *d, struct context *c) {
    uint64_t rel[64];
    pthread_mutex_lock(&d->lock);
    unsigned n = c->n_rel;
    memcpy(rel, c->rel, n * sizeof rel[0]);
    c->n_rel = 0;
    pthread_mutex_unlock(&d->lock);
    for (unsigned i = 0; i < n && !c->dead; i++)
        if (send_msg(c->sock, M_RELEASE, &rel[i], 8, NULL, 0)) c->dead = 1;
}

/* Handles one message from the app (the slot's read lock held). 0, or -1 on nothing in time or a
 * session gone (c->dead). */
static int handle_one(struct driver *d, struct context *c, int timeout_ms) {
    uint32_t h[2];
    int fd;
    if (recv_header(c->sock, h, &fd, timeout_ms)) return -1;
    uint8_t p[256];
    if (h[1] > sizeof p || read_all(c->sock, p, h[1], 1000)) {
        LOG("bad message %u (%u bytes)", h[0], h[1]);
        if (fd >= 0) close(fd);
        c->dead = 1;
        return -1;
    }
    if (h[0] == M_FRAME && h[1] >= 48 && fd >= 0) {
        uint64_t tag; uint32_t v[8]; uint64_t size;
        memcpy(&tag, p, 8); memcpy(v, p + 8, 32); memcpy(&size, p + 40, 8);
        pthread_mutex_lock(&d->lock);
        struct surface *s = get_surfaces(d, (uint32_t)(tag >> 32));
        if (s && s->gen == (uint32_t)tag && s->pending && s->context == (unsigned)(ID_CONTEXT | (c - d->contexts))) {
            release_picture(c, s);
            s->fd = fd; s->tag = tag; s->pending = 0;
            s->fw = v[0]; s->fh = v[1]; s->fourcc = v[2];
            s->offsets[0] = v[3]; s->offsets[1] = v[4]; s->pitches[0] = v[5]; s->pitches[1] = v[6];
            s->size = size;
            fd = -1;
        }
        if (fd >= 0) { /* stale: its surface moved on */
            close(fd);
            if (c->n_rel < sizeof c->rel / sizeof c->rel[0]) c->rel[c->n_rel++] = tag;
        }
        pthread_mutex_unlock(&d->lock);
        return 0;
    }
    if (fd >= 0) close(fd);
    if (h[0] == M_EVICTED && h[1] >= 8) {
        /* Android took the picture back (the oldest held): the surface shows black from now on */
        uint64_t tag;
        memcpy(&tag, p, 8);
        pthread_mutex_lock(&d->lock);
        struct surface *s = get_surfaces(d, (uint32_t)(tag >> 32));
        if (s && s->tag == tag && s->fd >= 0) { close(s->fd); s->fd = -1; s->tag = 0; LOG("surface %#x: picture %u taken back", (uint32_t)(tag >> 32), (uint32_t)tag); }
        pthread_mutex_unlock(&d->lock);
        return 0;
    }
    if (h[0] == M_ERROR) {
        LOG("decoder error");
        c->dead = 1;
        return -1;
    }
    return 0;
}

static void drain(struct driver *d, struct context *c) {
    while (!c->dead && handle_one(d, c, 0) == 0) {}
}

/* ---- black picture (surfaces never decoded into) ---- */

static struct black *get_black(struct driver *d, unsigned w, unsigned h) {
    for (unsigned i = 0; i < d->n_blacks; i++)
        if (d->blacks[i].w == w && d->blacks[i].h == h) return &d->blacks[i];
    if (d->n_blacks == sizeof d->blacks / sizeof d->blacks[0]) {
        /* the oldest size goes (exported copies stay valid: the importer holds the dma-buf) */
        close(d->blacks[0].fd); close(d->blacks[0].sock);
        memmove(d->blacks, d->blacks + 1, sizeof d->blacks - sizeof d->blacks[0]);
        d->n_blacks--;
    }
    int s = connect_unix(d->alloc_path);
    if (s < 0) return NULL;
    struct timeval tv = { 2, 0 };
    setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv);
    setsockopt(s, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof tv);
    /* an RGBA buffer a quarter as wide holds the NV12 bytes; rows for both planes */
    uint32_t req[5] = { ALLOC_MAGIC, 1, (w + 3) / 4, h + (h + 1) / 2, DRM_FMT_ABGR8888 };
    uint8_t rep[16];
    int fd;
    if (write_all(s, req, sizeof req)) { close(s); return NULL; }
    /* the reply is not framed like video messages: status, stride, size, fd */
    struct iovec iov = { rep, 16 };
    char control[CMSG_SPACE(sizeof(int))];
    struct msghdr m = { .msg_iov = &iov, .msg_iovlen = 1, .msg_control = control, .msg_controllen = sizeof control };
    if (recvmsg(s, &m, MSG_CMSG_CLOEXEC | MSG_WAITALL) != 16) { close(s); return NULL; }
    struct cmsghdr *cm = CMSG_FIRSTHDR(&m);
    int32_t st; uint32_t stride; uint64_t size;
    memcpy(&st, rep, 4); memcpy(&stride, rep + 4, 4); memcpy(&size, rep + 8, 8);
    if (st || !cm || cm->cmsg_level != SOL_SOCKET || cm->cmsg_type != SCM_RIGHTS) { close(s); return NULL; }
    memcpy(&fd, CMSG_DATA(cm), sizeof fd);
    uint8_t *map = mmap(NULL, size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (map != MAP_FAILED) {
        struct dma_buf_sync sy = { DMA_BUF_SYNC_START | DMA_BUF_SYNC_WRITE };
        ioctl(fd, DMA_BUF_IOCTL_SYNC, &sy);
        size_t ybytes = (size_t)stride * h;
        memset(map, 16, ybytes < size ? ybytes : size);
        if (ybytes < size) memset(map + ybytes, 128, size - ybytes);
        sy.flags = DMA_BUF_SYNC_END | DMA_BUF_SYNC_WRITE;
        ioctl(fd, DMA_BUF_IOCTL_SYNC, &sy);
        munmap(map, size);
    }
    struct black *b = &d->blacks[d->n_blacks++];
    *b = (struct black){ w, h, fd, s, stride, size };
    return b;
}

/* What the driver sends for an AV1 picture: temporal units, and the output's tag. */
struct av1_msg { uint8_t *b; size_t len, cap; uint64_t tag; };
static void av1_show_key(struct driver *d, struct context *c, int slot, struct av1_msg *m);
static int av1_guess_refresh(struct context *c);
static void av1_flush_pending(struct driver *d, struct context *c, int refresh, struct av1_msg *m);
static void av1_show_existing(uint8_t **buf, size_t *len, size_t *cap, int slot);
static void av1_send(struct context *c, struct av1_msg *m, int n);
static int av1_emit(struct context *c, const VADecPictureParameterBufferAV1 *p, const uint8_t *tg, size_t tg_len,
                    VASurfaceID surf, VASurfaceID out, int refresh, uint8_t **buf, size_t *len, size_t *cap);
static void av1_after_emit(struct driver *d, VASurfaceID out, uint64_t tag, int r, struct av1_msg *m);

/* Waits for the surface's picture (the driver lock NOT held). The read lock is held while
 * waiting, never the write lock, so other threads go on sending pictures meanwhile. */
static VAStatus wait_surface(struct driver *d, VASurfaceID id) {
    pthread_mutex_lock(&d->lock);
    struct surface *s = get_surfaces(d, id);
    if (!s) { pthread_mutex_unlock(&d->lock); return VA_STATUS_ERROR_INVALID_SURFACE; }
    unsigned cid = s->pending ? s->context : VA_INVALID_ID;
    pthread_mutex_unlock(&d->lock);
    struct cref r;
    if (cid == VA_INVALID_ID || cref_lock(d, cid, d->rd, &r)) return VA_STATUS_SUCCESS;
    struct context *c = r.c;
    pthread_mutex_lock(&d->lock);
    uint64_t pictures = c->pictures;
    s = get_surfaces(d, id);
    int av1_now = c->codec == CODEC_AV1 && ((c->pend.valid && !c->pend.shown && c->pend.out == id) || (s && s->av1_hidden_key && s->pending));
    pthread_mutex_unlock(&d->lock);
    if (av1_now) {
        /* built and sent under the write lock, so no other picture goes in between */
        struct av1_msg m[2] = { { 0 } };
        pthread_mutex_lock(&d->wr[r.slot]);
        pthread_mutex_lock(&d->lock);
        s = get_surfaces(d, id);
        if (c->pend.valid && !c->pend.shown && c->pend.out == id) {
            if (c->pend.pic.pic_info_fields.bits.frame_type != 0 /* not a key frame */) {
                /* the player wants the held frame before the next one came: decoded now into no
                 * slot, shown; decoded again (no picture) into its slot once the next frame tells */
                VADecPictureParameterBufferAV1 now = c->pend.pic;
                now.pic_info_fields.bits.show_frame = 1;
                int r = c->pend.tg ? av1_emit(c, &now, c->pend.tg, c->pend.tg_len, c->pend.surf, c->pend.out, 0, &m[0].b, &m[0].len, &m[0].cap) : -1;
                av1_after_emit(d, c->pend.out, c->pend.tag, r, &m[0]);
                c->pend.shown = 1;
            } else {
                /* a hidden key frame: showing it stores it everywhere, so it goes into a slot now */
                int g = av1_guess_refresh(c);
                av1_flush_pending(d, c, g, &m[0]);
                LOG("AV1: hidden key frame wanted before the next frame, slot guessed %#x", g);
            }
        }
        /* the player wants a hidden key frame now, so the stream shows it now. Showing it fills
         * every slot, so a frame still held goes first: into no slot (none survives the key) */
        if (s && s->av1_hidden_key && s->pending && c->pend.valid) {
            if (c->pend.shown) { free(c->pend.tg); c->pend.tg = NULL; c->pend.valid = 0; }
            else av1_flush_pending(d, c, 0, &m[0]);
        }
        if (s && s->av1_hidden_key && s->pending) {
            for (int k = 0; k < 8; k++)
                if (c->dslot[k] && c->dslot_out[k] == id) { av1_show_key(d, c, k, &m[1]); break; }
            s->av1_hidden_key = 0;
        }
        pthread_mutex_unlock(&d->lock);
        av1_send(c, m, 2);
        pthread_mutex_unlock(&d->wr[r.slot]);
    }
    int64_t start = now_ms(), until = start + SYNC_TIMEOUT_MS;
    int nudges = 0;
    for (;;) {
        pthread_mutex_lock(&d->lock);
        s = get_surfaces(d, id);
        int pending = s && s->pending;
        pthread_mutex_unlock(&d->lock);
        if (!pending || c->dead) break;
        int left = (int)(until - now_ms());
        if (left <= 0) {
            LOG("surface %#x: no picture in time", id);
            break;
        }
        int step = left < NUDGE_AFTER_MS ? left : NUDGE_AFTER_MS;
        if (handle_one(d, c, step) == 0 || c->dead) continue;
        /* nothing for a while: the decoder holds pictures back until more input comes (end of
         * stream, a paused client); push them out. Only when no other thread sent a picture
         * meanwhile (that would have pushed them out as well). */
        pthread_mutex_lock(&d->lock);
        int idle = c->pictures == pictures;
        pictures = c->pictures;
        int keyed = c->keyed;
        pthread_mutex_unlock(&d->lock);
        if (!idle || !keyed) continue;
        if (c->codec == CODEC_VP9 && nudges < MAX_NUDGES) {
            uint8_t show = 0x88; /* show_existing_frame of slot 0, shown to nobody (tag 0) */
            uint64_t h2[2] = { 0, 0 };
            pthread_mutex_lock(&d->wr[r.slot]);
            if (!c->dead && send_msg(c->sock, M_DECODE, h2, 16, &show, 1)) c->dead = 1;
            pthread_mutex_unlock(&d->wr[r.slot]);
            nudges++;
        } else if (c->codec == CODEC_H264 && nudges == 0 && now_ms() - start > H264_EOS_AFTER_MS) {
            /* an end of stream: the decoder hands out the pictures it keeps for reordering.
             * After it, pictures start again at an IDR picture (with the parameter sets). */
            static const uint8_t eos[5] = { 0, 0, 0, 1, 0x0b };
            uint64_t h2[2] = { 0, 0 };
            pthread_mutex_lock(&d->wr[r.slot]);
            if (!c->dead && send_msg(c->sock, M_DECODE, h2, 16, eos, sizeof eos)) c->dead = 1;
            pthread_mutex_lock(&d->lock);
            c->keyed = 0;
            c->need_idr = 1;
            c->sent_ps_len = 0;
            pthread_mutex_unlock(&d->lock);
            pthread_mutex_unlock(&d->wr[r.slot]);
            nudges++;
        }
    }
    pthread_mutex_lock(&d->lock);
    s = get_surfaces(d, id);
    if (s && s->pending) s->pending = 0; /* given up on: shows the black picture */
    int64_t took = now_ms() - start;
    c->waits++; c->waited_ms += took; if (took > 4) c->long_waits++;
    pthread_mutex_unlock(&d->lock);
    pthread_mutex_unlock(&d->rd[r.slot]);
    return VA_STATUS_SUCCESS;
}

/* The surface's memory: its picture, or a black picture. Driver lock held. */
static int surface_layout(struct driver *d, struct surface *s, int *fd, uint32_t *fourcc, uint32_t off[2], uint32_t pitch[2], uint64_t *size) {
    if (s->fd >= 0) {
        *fd = s->fd; *fourcc = s->fourcc; off[0] = s->offsets[0]; off[1] = s->offsets[1];
        pitch[0] = s->pitches[0]; pitch[1] = s->pitches[1]; *size = s->size;
        return 0;
    }
    LOG("surface %#x: no picture (gen %u pending %d), black", (unsigned)(s - d->surfaces) | ID_SURFACE, s->gen, s->pending);
    struct black *b = get_black(d, s->width, s->height);
    if (!b) return -1;
    *fd = b->fd; *fourcc = DRM_FMT_NV12; off[0] = 0; off[1] = b->pitch * s->height;
    pitch[0] = pitch[1] = b->pitch; *size = b->size;
    return 0;
}

/* ---- VA entry points ---- */

static VAStatus k_Terminate(VADriverContextP ctx) {
    struct driver *d = DRV(ctx);
    for (unsigned i = 0; i < d->n_surfaces; i++)
        if (d->surfaces[i].used && d->surfaces[i].fd >= 0) close(d->surfaces[i].fd);
    for (unsigned i = 0; i < d->n_contexts; i++) {
        struct context *c = &d->contexts[i];
        if (!c->used) continue;
        close(c->sock);
        free(c->bits);
        free(c->slices);
        free(c->hslices);
        free(c->aslices);
        free(c->pend.tg);
    }
    for (unsigned i = 0; i < MAX_CONTEXTS; i++) { pthread_mutex_destroy(&d->rd[i]); pthread_mutex_destroy(&d->wr[i]); }
    for (unsigned i = 0; i < d->n_blacks; i++) { close(d->blacks[i].fd); close(d->blacks[i].sock); }
    for (unsigned i = 0; i < d->n_buffers; i++)
        if (d->buffers[i].used) free(d->buffers[i].data);
    free(d->configs); free(d->surfaces); free(d->buffers); free(d->images);
    pthread_mutex_destroy(&d->lock);
    free(d);
    ctx->pDriverData = NULL;
    return VA_STATUS_SUCCESS;
}

static const VAProfile profiles[] = { VAProfileVP9Profile0, VAProfileH264ConstrainedBaseline, VAProfileH264Main, VAProfileH264High, VAProfileHEVCMain, VAProfileAV1Profile0 };
#define N_PROFILES (sizeof profiles / sizeof profiles[0])

static int codec_of(VAProfile p) {
    switch (p) {
    case VAProfileVP9Profile0: return CODEC_VP9;
    case VAProfileH264ConstrainedBaseline:
    case VAProfileH264Main:
    case VAProfileH264High: return CODEC_H264;
    case VAProfileHEVCMain: return CODEC_HEVC;
    case VAProfileAV1Profile0: return CODEC_AV1;
    default: return 0;
    }
}

static VAStatus k_QueryConfigProfiles(VADriverContextP ctx, VAProfile *list, int *num) {
    (void)ctx;
    for (unsigned i = 0; i < N_PROFILES; i++) list[i] = profiles[i];
    *num = N_PROFILES;
    return VA_STATUS_SUCCESS;
}

static VAStatus k_QueryConfigEntrypoints(VADriverContextP ctx, VAProfile p, VAEntrypoint *list, int *num) {
    (void)ctx;
    if (!codec_of(p)) return VA_STATUS_ERROR_UNSUPPORTED_PROFILE;
    list[0] = VAEntrypointVLD;
    *num = 1;
    return VA_STATUS_SUCCESS;
}

static VAStatus k_GetConfigAttributes(VADriverContextP ctx, VAProfile p, VAEntrypoint e, VAConfigAttrib *a, int n) {
    (void)ctx;
    if (!codec_of(p)) return VA_STATUS_ERROR_UNSUPPORTED_PROFILE;
    if (e != VAEntrypointVLD) return VA_STATUS_ERROR_UNSUPPORTED_ENTRYPOINT;
    for (int i = 0; i < n; i++) {
        switch (a[i].type) {
        case VAConfigAttribRTFormat: a[i].value = VA_RT_FORMAT_YUV420; break;
        case VAConfigAttribMaxPictureWidth: a[i].value = MAX_DIM; break;
        case VAConfigAttribMaxPictureHeight: a[i].value = MAX_DIM; break;
        default: a[i].value = VA_ATTRIB_NOT_SUPPORTED;
        }
    }
    return VA_STATUS_SUCCESS;
}

static VAStatus k_CreateConfig(VADriverContextP ctx, VAProfile p, VAEntrypoint e, VAConfigAttrib *a, int n, VAConfigID *id) {
    struct driver *d = DRV(ctx);
    if (!codec_of(p)) return VA_STATUS_ERROR_UNSUPPORTED_PROFILE;
    if (e != VAEntrypointVLD) return VA_STATUS_ERROR_UNSUPPORTED_ENTRYPOINT;
    for (int i = 0; i < n; i++)
        if (a[i].type == VAConfigAttribRTFormat && !(a[i].value & VA_RT_FORMAT_YUV420)) return VA_STATUS_ERROR_UNSUPPORTED_RT_FORMAT;
    pthread_mutex_lock(&d->lock);
    unsigned nid;
    int r = new_configs(d, &nid);
    if (!r) { struct config *c = get_configs(d, nid); c->profile = p; c->entrypoint = e; *id = nid; }
    pthread_mutex_unlock(&d->lock);
    return r ? VA_STATUS_ERROR_ALLOCATION_FAILED : VA_STATUS_SUCCESS;
}

static VAStatus k_DestroyConfig(VADriverContextP ctx, VAConfigID id) {
    struct driver *d = DRV(ctx);
    pthread_mutex_lock(&d->lock);
    struct config *c = get_configs(d, id);
    if (c) c->used = 0;
    pthread_mutex_unlock(&d->lock);
    return c ? VA_STATUS_SUCCESS : VA_STATUS_ERROR_INVALID_CONFIG;
}

static VAStatus k_QueryConfigAttributes(VADriverContextP ctx, VAConfigID id, VAProfile *p, VAEntrypoint *e, VAConfigAttrib *a, int *n) {
    struct driver *d = DRV(ctx);
    pthread_mutex_lock(&d->lock);
    struct config *c = get_configs(d, id);
    if (c) {
        *p = c->profile; *e = c->entrypoint;
        a[0].type = VAConfigAttribRTFormat; a[0].value = VA_RT_FORMAT_YUV420;
        *n = 1;
    }
    pthread_mutex_unlock(&d->lock);
    return c ? VA_STATUS_SUCCESS : VA_STATUS_ERROR_INVALID_CONFIG;
}

static VAStatus k_CreateSurfaces2(VADriverContextP ctx, unsigned format, unsigned w, unsigned h, VASurfaceID *out, unsigned num, VASurfaceAttrib *attr, unsigned nattr) {
    struct driver *d = DRV(ctx);
    if (format != VA_RT_FORMAT_YUV420) return VA_STATUS_ERROR_UNSUPPORTED_RT_FORMAT;
    if (!w || !h || w > MAX_DIM || h > MAX_DIM) return VA_STATUS_ERROR_RESOLUTION_NOT_SUPPORTED;
    for (unsigned i = 0; i < nattr; i++) {
        if (attr[i].type == VASurfaceAttribPixelFormat && attr[i].value.value.i != VA_FOURCC_NV12) return VA_STATUS_ERROR_UNSUPPORTED_RT_FORMAT;
        /* surfaces over the client's own memory cannot be decoded into */
        if (attr[i].type == VASurfaceAttribMemoryType && attr[i].value.value.i != VA_SURFACE_ATTRIB_MEM_TYPE_VA) return VA_STATUS_ERROR_UNSUPPORTED_MEMORY_TYPE;
    }
    pthread_mutex_lock(&d->lock);
    for (unsigned i = 0; i < num; i++) {
        unsigned id;
        if (new_surfaces(d, &id)) {
            for (unsigned j = 0; j < i; j++) get_surfaces(d, out[j])->used = 0;
            pthread_mutex_unlock(&d->lock);
            return VA_STATUS_ERROR_ALLOCATION_FAILED;
        }
        struct surface *s = get_surfaces(d, id);
        s->width = w; s->height = h; s->fd = -1; s->context = VA_INVALID_ID;
        out[i] = id;
    }
    pthread_mutex_unlock(&d->lock);
    return VA_STATUS_SUCCESS;
}

static VAStatus k_CreateSurfaces(VADriverContextP ctx, int w, int h, int format, int num, VASurfaceID *out) {
    return k_CreateSurfaces2(ctx, format, w, h, out, num, NULL, 0);
}

static VAStatus k_DestroySurfaces(VADriverContextP ctx, VASurfaceID *list, int num) {
    struct driver *d = DRV(ctx);
    pthread_mutex_lock(&d->lock);
    for (int i = 0; i < num; i++) {
        struct surface *s = get_surfaces(d, list[i]);
        if (!s) continue;
        release_picture(get_contexts(d, s->context), s);
        s->used = 0;
    }
    pthread_mutex_unlock(&d->lock);
    return VA_STATUS_SUCCESS;
}

static VAStatus k_CreateContext(VADriverContextP ctx, VAConfigID config, int w, int h, int flag, VASurfaceID *targets, int ntargets, VAContextID *out) {
    (void)flag; (void)targets;
    struct driver *d = DRV(ctx);
    pthread_mutex_lock(&d->lock);
    struct config *cf = get_configs(d, config);
    int codec = cf ? codec_of(cf->profile) : 0;
    pthread_mutex_unlock(&d->lock);
    if (!cf) return VA_STATUS_ERROR_INVALID_CONFIG;
    if (w <= 0 || h <= 0 || w > MAX_DIM || h > MAX_DIM) return VA_STATUS_ERROR_RESOLUTION_NOT_SUPPORTED;
    /* every surface the client made for this size may hold a picture at once (FFmpeg passes no
     * render targets; its pool is made beforehand) */
    unsigned held = ntargets > 0 ? (unsigned)ntargets : 0;
    if (!held) {
        pthread_mutex_lock(&d->lock);
        for (unsigned i = 0; i < d->n_surfaces; i++)
            if (d->surfaces[i].used && d->surfaces[i].context == VA_INVALID_ID && d->surfaces[i].width == (unsigned)w && d->surfaces[i].height == (unsigned)h) held++;
        pthread_mutex_unlock(&d->lock);
    }
    /* H.264 pictures come out in decode order: one shown after later ones stays out longer */
    unsigned least = codec == CODEC_VP9 ? 16 : 24;
    if (held < least) held = least;
    int s = connect_unix(d->video_path);
    if (s < 0) { LOG("cannot reach %s: %s", d->video_path, strerror(errno)); return VA_STATUS_ERROR_HW_BUSY; }
    uint32_t open[6] = { KVID_MAGIC, KVID_VERSION, codec, w, h, held };
    uint32_t h2[2]; int fd; int32_t rep[2] = { -1, 0 };
    uint8_t extra[64];
    int bad = send_msg(s, M_OPEN, open, sizeof open, NULL, 0) || recv_header(s, h2, &fd, 5000);
    if (!bad && fd >= 0) close(fd);
    bad = bad || h2[0] != M_OPENED || h2[1] < 8 || h2[1] > 8 + sizeof extra || read_all(s, rep, 8, 5000)
              || (h2[1] > 8 && read_all(s, extra, h2[1] - 8, 5000)) || rep[0];
    if (bad) {
        LOG("decoder for codec %d %dx%d refused (%d)", codec, w, h, rep[0]);
        close(s);
        return VA_STATUS_ERROR_HW_BUSY;
    }
    pthread_mutex_lock(&d->lock);
    unsigned id;
    if (new_contexts(d, &id)) { pthread_mutex_unlock(&d->lock); close(s); return VA_STATUS_ERROR_ALLOCATION_FAILED; }
    struct context *c = get_contexts(d, id);
    c->config = config; c->codec = codec; c->width = w; c->height = h; c->sock = s;
    c->profile = cf->profile; c->prev_target = VA_INVALID_ID;
    c->target = VA_INVALID_ID;
    *out = id;
    pthread_mutex_unlock(&d->lock);
    LOG("context %#x: codec %d %dx%d, %u pictures held at most (%d)", id, codec, w, h, held, rep[1]);
    return VA_STATUS_SUCCESS;
}

static VAStatus k_DestroyContext(VADriverContextP ctx, VAContextID id) {
    struct driver *d = DRV(ctx);
    struct cref r;
    /* both locks: nobody reads or writes the session meanwhile, and a thread waiting for one
     * sees the slot's generation changed */
    if (cref_lock(d, id, d->rd, &r)) return VA_STATUS_ERROR_INVALID_CONTEXT;
    pthread_mutex_lock(&d->wr[r.slot]);
    pthread_mutex_lock(&d->lock);
    struct context *c = r.c;
    if (!c->used || d->slot_gen[r.slot] != r.gen) {
        pthread_mutex_unlock(&d->lock);
        pthread_mutex_unlock(&d->wr[r.slot]);
        pthread_mutex_unlock(&d->rd[r.slot]);
        return VA_STATUS_ERROR_INVALID_CONTEXT;
    }
    /* the app releases every image the session holds when it closes; surfaces keep none */
    for (unsigned i = 0; i < d->n_surfaces; i++) {
        struct surface *s = &d->surfaces[i];
        if (s->used && s->context == id) {
            if (s->fd >= 0) { close(s->fd); s->fd = -1; }
            s->tag = 0; s->pending = 0; s->context = VA_INVALID_ID;
        }
    }
    LOG("context %#x closed: %llu waits, %llu ms waiting, %llu over 4 ms", id, (unsigned long long)c->waits, (unsigned long long)c->waited_ms, (unsigned long long)c->long_waits);
    close(c->sock);
    c->sock = -1;
    c->dead = 1;
    free(c->bits); c->bits = NULL;
    free(c->slices); c->slices = NULL;
    free(c->hslices); c->hslices = NULL;
    free(c->aslices); c->aslices = NULL;
    free(c->pend.tg); c->pend.tg = NULL; c->pend.valid = 0;
    c->used = 0;
    d->slot_gen[r.slot]++;
    pthread_mutex_unlock(&d->lock);
    pthread_mutex_unlock(&d->wr[r.slot]);
    pthread_mutex_unlock(&d->rd[r.slot]);
    return VA_STATUS_SUCCESS;
}

static VAStatus k_CreateBuffer(VADriverContextP ctx, VAContextID context, VABufferType type, unsigned size, unsigned num, void *data, VABufferID *out) {
    (void)context;
    struct driver *d = DRV(ctx);
    if ((uint64_t)size * num > (64u << 20)) return VA_STATUS_ERROR_ALLOCATION_FAILED;
    size_t total = (size_t)size * num;
    void *p = malloc(total ? total : 1);
    if (!p) return VA_STATUS_ERROR_ALLOCATION_FAILED;
    if (data) memcpy(p, data, (size_t)size * num);
    pthread_mutex_lock(&d->lock);
    unsigned id;
    if (new_buffers(d, &id)) { pthread_mutex_unlock(&d->lock); free(p); return VA_STATUS_ERROR_ALLOCATION_FAILED; }
    struct buffer *b = get_buffers(d, id);
    b->type = type; b->size = size; b->num = num; b->data = p; b->derived = VA_INVALID_ID; b->map_fd = -1;
    *out = id;
    pthread_mutex_unlock(&d->lock);
    return VA_STATUS_SUCCESS;
}

static VAStatus k_BufferSetNumElements(VADriverContextP ctx, VABufferID id, unsigned num) {
    struct driver *d = DRV(ctx);
    pthread_mutex_lock(&d->lock);
    struct buffer *b = get_buffers(d, id);
    VAStatus st = VA_STATUS_ERROR_INVALID_BUFFER;
    if (b && num <= b->num) { b->num = num; st = VA_STATUS_SUCCESS; }
    pthread_mutex_unlock(&d->lock);
    return st;
}

static VAStatus k_MapBuffer(VADriverContextP ctx, VABufferID id, void **out) {
    struct driver *d = DRV(ctx);
    pthread_mutex_lock(&d->lock);
    struct buffer *b = get_buffers(d, id);
    VAStatus st = VA_STATUS_ERROR_INVALID_BUFFER;
    if (b && b->derived != VA_INVALID_ID) {
        /* a derived image: map the surface's dma-buf */
        struct surface *s = get_surfaces(d, b->derived);
        int fd; uint32_t fourcc, off[2], pitch[2]; uint64_t size;
        /* the layout now (the picture may have changed since the image was derived): never
         * shorter than what the image says it holds; the shared black picture read-only */
        if (s && !b->map && !surface_layout(d, s, &fd, &fourcc, off, pitch, &size) && size >= b->size) {
            /* only a picture of the surface's own (never the shared black one) */
            void *m = s->fd >= 0 ? mmap(NULL, size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0) : MAP_FAILED;
            if (m == MAP_FAILED && s->fd >= 0) m = mmap(NULL, size, PROT_READ, MAP_SHARED, fd, 0);
            if (m != MAP_FAILED) {
                b->map = m; b->map_len = size; b->map_fd = dup(fd);
                struct dma_buf_sync sy = { DMA_BUF_SYNC_START | DMA_BUF_SYNC_READ };
                ioctl(b->map_fd, DMA_BUF_IOCTL_SYNC, &sy);
            }
        }
        LOG("map image of surface %#x: %p, %zu bytes (image %u)", b->derived, b->map, b->map_len, b->size);
        if (b->map) { *out = b->map; st = VA_STATUS_SUCCESS; } else st = VA_STATUS_ERROR_OPERATION_FAILED;
    } else if (b) {
        *out = b->data;
        st = VA_STATUS_SUCCESS;
    }
    pthread_mutex_unlock(&d->lock);
    return st;
}

static void unmap_derived(struct buffer *b) {
    if (!b->map) return;
    struct dma_buf_sync sy = { DMA_BUF_SYNC_END | DMA_BUF_SYNC_READ };
    ioctl(b->map_fd, DMA_BUF_IOCTL_SYNC, &sy);
    munmap(b->map, b->map_len);
    close(b->map_fd);
    b->map = NULL; b->map_fd = -1;
}

static VAStatus k_UnmapBuffer(VADriverContextP ctx, VABufferID id) {
    struct driver *d = DRV(ctx);
    pthread_mutex_lock(&d->lock);
    struct buffer *b = get_buffers(d, id);
    if (b) unmap_derived(b);
    pthread_mutex_unlock(&d->lock);
    return b ? VA_STATUS_SUCCESS : VA_STATUS_ERROR_INVALID_BUFFER;
}

static VAStatus k_DestroyBuffer(VADriverContextP ctx, VABufferID id) {
    struct driver *d = DRV(ctx);
    pthread_mutex_lock(&d->lock);
    struct buffer *b = get_buffers(d, id);
    if (b) { unmap_derived(b); free(b->data); b->used = 0; }
    pthread_mutex_unlock(&d->lock);
    return b ? VA_STATUS_SUCCESS : VA_STATUS_ERROR_INVALID_BUFFER;
}

static VAStatus k_BufferInfo(VADriverContextP ctx, VABufferID id, VABufferType *type, unsigned *size, unsigned *num) {
    struct driver *d = DRV(ctx);
    pthread_mutex_lock(&d->lock);
    struct buffer *b = get_buffers(d, id);
    if (b) { *type = b->type; *size = b->size; *num = b->num; }
    pthread_mutex_unlock(&d->lock);
    return b ? VA_STATUS_SUCCESS : VA_STATUS_ERROR_INVALID_BUFFER;
}

static VAStatus k_BeginPicture(VADriverContextP ctx, VAContextID context, VASurfaceID target) {
    struct driver *d = DRV(ctx);
    pthread_mutex_lock(&d->lock);
    struct context *c = get_contexts(d, context);
    struct surface *s = get_surfaces(d, target);
    if (c && s) { c->target = target; c->have_pic = 0; c->bits_len = 0; c->n_slices = 0; c->n_hslices = 0; c->n_aslices = 0; c->first_seen = 0; }
    pthread_mutex_unlock(&d->lock);
    if (!c) return VA_STATUS_ERROR_INVALID_CONTEXT;
    return s ? VA_STATUS_SUCCESS : VA_STATUS_ERROR_INVALID_SURFACE;
}

static int append_bits(struct context *c, const void *p, size_t n) {
    if (c->bits_len + n > c->bits_cap) {
        size_t cap = c->bits_cap ? c->bits_cap : 1 << 20;
        while (cap < c->bits_len + n) cap *= 2;
        if (cap > (32u << 20)) return -1;
        uint8_t *nb = realloc(c->bits, cap);
        if (!nb) return -1;
        c->bits = nb; c->bits_cap = cap;
    }
    memcpy(c->bits + c->bits_len, p, n);
    c->bits_len += n;
    return 0;
}


/* ---- H.264: parameter sets rebuilt from VA's picture parameters ----
 * VA hands the driver slices and decoded syntax values, never the stream's SPS/PPS; Android's
 * decoder needs them, so they are written again from those values (and resent when they change). */

struct bw { uint8_t b[1024]; size_t bit; int full; };
static void bw_u(struct bw *w, unsigned n, uint32_t v) {
    for (int i = (int)n - 1; i >= 0; i--) {
        if (w->bit >= sizeof w->b * 8) { w->full = 1; return; }
        if ((v >> i) & 1) w->b[w->bit >> 3] |= 0x80 >> (w->bit & 7);
        w->bit++;
    }
}
static void bw_ue(struct bw *w, uint32_t v) {
    uint32_t x = v + 1;
    int len = 0;
    while ((x >> len) > 1) len++;
    bw_u(w, len, 0);
    bw_u(w, len + 1, x);
}
static void bw_se(struct bw *w, int32_t v) { bw_ue(w, v > 0 ? 2 * (uint32_t)v - 1 : (uint32_t)(-2 * (int64_t)v)); }
static void bw_trailing(struct bw *w) { bw_u(w, 1, 1); while (w->bit & 7) bw_u(w, 1, 0); }

/* One NAL unit (start code, header, payload with emulation prevention) appended to out. */
static size_t nal_out(uint8_t *out, size_t cap, uint8_t header, const struct bw *w) {
    size_t n = 0, bytes = (w->bit + 7) / 8;
    int zeros = 0;
    if (cap < 5) return 0;
    out[n++] = 0; out[n++] = 0; out[n++] = 0; out[n++] = 1; out[n++] = header;
    for (size_t i = 0; i < bytes && n + 2 < cap; i++) {
        if (zeros >= 2 && w->b[i] <= 3) { out[n++] = 3; zeros = 0; }
        out[n++] = w->b[i];
        zeros = w->b[i] ? 0 : zeros + 1;
    }
    return n;
}

static const uint8_t zigzag4[16] = { 0, 1, 4, 8, 5, 2, 3, 6, 9, 12, 13, 10, 7, 11, 14, 15 };
static const uint8_t zigzag8[64] = {
    0, 1, 8, 16, 9, 2, 3, 10, 17, 24, 32, 25, 18, 11, 4, 5, 12, 19, 26, 33, 40, 48, 41, 34, 27, 20, 13, 6, 7, 14, 21, 28,
    35, 42, 49, 56, 57, 50, 43, 36, 29, 22, 15, 23, 30, 37, 44, 51, 58, 59, 52, 45, 38, 31, 39, 46, 53, 60, 61, 54, 47, 55, 62, 63 };

static void bw_scaling_list(struct bw *w, const uint8_t *raster, const uint8_t *zz, int n) {
    int last = 8;
    for (int i = 0; i < n; i++) {
        int v = raster[zz[i]];
        int delta = v - last;
        if (delta > 127) delta -= 256;
        if (delta < -128) delta += 256;
        bw_se(w, delta);
        last = v;
    }
}

/* SPS + PPS for the current picture into out; returns the length. */
static size_t h264_param_sets(struct context *c, uint8_t *out, size_t cap) {
    const VAPictureParameterBufferH264 *p = &c->h264;
    struct bw w = { 0 };
    int profile = c->profile == VAProfileH264High ? 100 : c->profile == VAProfileH264Main ? 77 : 66;
    unsigned mbw = p->picture_width_in_mbs_minus1 + 1, mbh = p->picture_height_in_mbs_minus1 + 1;
    int frame_only = p->seq_fields.bits.frame_mbs_only_flag;
    bw_u(&w, 8, profile);
    bw_u(&w, 8, profile == 66 ? 0x40 : 0); /* constraint_set1 for constrained baseline */
    bw_u(&w, 8, 51);                       /* level: the largest, the decoder sizes for the stream */
    bw_ue(&w, 0);
    if (profile == 100) {
        bw_ue(&w, p->seq_fields.bits.chroma_format_idc);
        if (p->seq_fields.bits.chroma_format_idc == 3) bw_u(&w, 1, p->seq_fields.bits.residual_colour_transform_flag);
        bw_ue(&w, p->bit_depth_luma_minus8);
        bw_ue(&w, p->bit_depth_chroma_minus8);
        bw_u(&w, 1, 0); /* qpprime_y_zero_transform_bypass */
        bw_u(&w, 1, 0); /* scaling lists: in the PPS */
    }
    bw_ue(&w, p->seq_fields.bits.log2_max_frame_num_minus4);
    bw_ue(&w, p->seq_fields.bits.pic_order_cnt_type);
    if (p->seq_fields.bits.pic_order_cnt_type == 0) bw_ue(&w, p->seq_fields.bits.log2_max_pic_order_cnt_lsb_minus4);
    else if (p->seq_fields.bits.pic_order_cnt_type == 1) {
        /* VA does not pass type 1's offsets: rare in practice (assumed zero) */
        bw_u(&w, 1, p->seq_fields.bits.delta_pic_order_always_zero_flag);
        bw_se(&w, 0); bw_se(&w, 0); bw_ue(&w, 0);
    }
    bw_ue(&w, p->num_ref_frames);
    bw_u(&w, 1, p->seq_fields.bits.gaps_in_frame_num_value_allowed_flag);
    bw_ue(&w, mbw - 1);
    bw_ue(&w, (frame_only ? mbh : mbh / 2) - 1);
    bw_u(&w, 1, frame_only);
    if (!frame_only) bw_u(&w, 1, p->seq_fields.bits.mb_adaptive_frame_field_flag);
    bw_u(&w, 1, p->seq_fields.bits.direct_8x8_inference_flag);
    bw_u(&w, 1, 0); /* cropping: the surfaces are the coded size */
    /* VUI: only the reordering bound, so the decoder hands pictures out as early as it can */
    bw_u(&w, 1, 1);
    bw_u(&w, 1, 0); bw_u(&w, 1, 0); bw_u(&w, 1, 0); bw_u(&w, 1, 0); bw_u(&w, 1, 0); /* aspect, overscan, signal, chroma loc, timing */
    bw_u(&w, 1, 0); bw_u(&w, 1, 0); bw_u(&w, 1, 0);                               /* nal hrd, vcl hrd, pic struct */
    bw_u(&w, 1, 1);  /* bitstream_restriction */
    bw_u(&w, 1, 1); bw_ue(&w, 2); bw_ue(&w, 1); bw_ue(&w, 16); bw_ue(&w, 16);
    bw_ue(&w, p->num_ref_frames); /* max_num_reorder_frames */
    bw_ue(&w, p->num_ref_frames ? p->num_ref_frames : 1); /* max_dec_frame_buffering */
    bw_trailing(&w);
    if (w.full) return 0;
    size_t n = nal_out(out, cap, 0x67, &w);

    struct bw q = { 0 };
    bw_ue(&q, c->first_pps); bw_ue(&q, 0); /* the slices' own PPS id; SPS 0 */
    bw_u(&q, 1, p->pic_fields.bits.entropy_coding_mode_flag);
    bw_u(&q, 1, p->pic_fields.bits.pic_order_present_flag);
    bw_ue(&q, 0); /* slice groups: none (VA has no FMO) */
    bw_ue(&q, c->ref_l0);
    bw_ue(&q, c->ref_l1);
    bw_u(&q, 1, p->pic_fields.bits.weighted_pred_flag);
    bw_u(&q, 2, p->pic_fields.bits.weighted_bipred_idc);
    bw_se(&q, p->pic_init_qp_minus26);
    bw_se(&q, p->pic_init_qs_minus26);
    bw_se(&q, p->chroma_qp_index_offset);
    bw_u(&q, 1, p->pic_fields.bits.deblocking_filter_control_present_flag);
    bw_u(&q, 1, p->pic_fields.bits.constrained_intra_pred_flag);
    bw_u(&q, 1, p->pic_fields.bits.redundant_pic_cnt_present_flag);
    int flat = 1;
    if (c->have_iq) {
        for (int i = 0; i < 6 && flat; i++) for (int j = 0; j < 16; j++) if (c->iq.ScalingList4x4[i][j] != 16) { flat = 0; break; }
        for (int i = 0; i < 2 && flat; i++) for (int j = 0; j < 64; j++) if (c->iq.ScalingList8x8[i][j] != 16) { flat = 0; break; }
    }
    if (profile == 100 && (p->pic_fields.bits.transform_8x8_mode_flag || !flat || p->second_chroma_qp_index_offset != p->chroma_qp_index_offset)) {
        bw_u(&q, 1, p->pic_fields.bits.transform_8x8_mode_flag);
        bw_u(&q, 1, !flat);
        if (!flat) {
            for (int i = 0; i < 6; i++) { bw_u(&q, 1, 1); bw_scaling_list(&q, c->iq.ScalingList4x4[i], zigzag4, 16); }
            if (p->pic_fields.bits.transform_8x8_mode_flag)
                for (int i = 0; i < 2; i++) { bw_u(&q, 1, 1); bw_scaling_list(&q, c->iq.ScalingList8x8[i], zigzag8, 64); }
        }
        bw_se(&q, p->second_chroma_qp_index_offset);
    }
    bw_trailing(&q);
    if (q.full) return 0;
    size_t m = nal_out(out + n, cap - n, 0x68, &q);
    /* both whole, or the picture fails */
    if (!m || m >= cap - n - 2) return 0;
    return n + m;
}

/* A bit reader over a NAL payload that skips emulation-prevention bytes. */
struct br { const uint8_t *b; size_t n, i; int bit, zeros; };
static int br_bit(struct br *r) {
    if (r->i >= r->n) return 0;
    if (r->bit == 0) {
        if (r->zeros >= 2 && r->b[r->i] == 3) { r->i++; r->zeros = 0; if (r->i >= r->n) return 0; }
    }
    int v = (r->b[r->i] >> (7 - r->bit)) & 1;
    if (++r->bit == 8) { r->zeros = r->b[r->i] ? 0 : r->zeros + 1; r->bit = 0; r->i++; }
    return v;
}
static uint32_t br_u(struct br *r, int n) { uint32_t v = 0; while (n--) v = (v << 1) | br_bit(r); return v; }
static uint32_t br_ue(struct br *r) { int z = 0; while (!br_bit(r) && z < 32) z++; return z >= 32 ? 0 : ((1u << z) - 1) + br_u(r, z); }

/* The first slice's header up to num_ref_idx_active_override_flag (7.3.3). */
static void h264_first_slice(struct context *c, const uint8_t *nal, size_t n) {
    const VAPictureParameterBufferH264 *p = &c->h264;
    c->first_nal = nal[0] & 0x1f;
    struct br r = { nal + 1, n - 1, 0, 0, 0 };
    br_ue(&r);                 /* first_mb_in_slice */
    int type = br_ue(&r) % 5;  /* 0 P, 1 B, 2 I, 3 SP, 4 SI */
    c->first_type = type;
    c->first_pps = br_ue(&r) & 0xff; /* pps id */
    br_u(&r, p->seq_fields.bits.log2_max_frame_num_minus4 + 4);
    int field = 0;
    if (!p->seq_fields.bits.frame_mbs_only_flag) { field = br_bit(&r); if (field) br_bit(&r); }
    if (c->first_nal == 5) br_ue(&r);
    if (p->seq_fields.bits.pic_order_cnt_type == 0) {
        br_u(&r, p->seq_fields.bits.log2_max_pic_order_cnt_lsb_minus4 + 4);
        if (p->pic_fields.bits.pic_order_present_flag && !field) br_ue(&r);
    } else if (p->seq_fields.bits.pic_order_cnt_type == 1 && !p->seq_fields.bits.delta_pic_order_always_zero_flag) {
        br_ue(&r);
        if (p->pic_fields.bits.pic_order_present_flag && !field) br_ue(&r);
    }
    if (p->pic_fields.bits.redundant_pic_cnt_present_flag) br_ue(&r);
    if (type == 1) br_bit(&r);
    c->first_override = (type == 0 || type == 1 || type == 3) ? br_bit(&r) : 0;
}


/* ---- HEVC: parameter sets rebuilt, slice headers given their reference sets explicitly ----
 * VA passes slices and decoded syntax values, never the stream's VPS/SPS/PPS, and not the SPS's
 * reference picture sets the slice headers point to. So the SPS is written with no sets, and each
 * slice header is rewritten to carry its set explicitly, worked out from the decoded picture
 * buffer VA lists (every reference picture with its POC and whether this picture uses it). The
 * rest of the header is copied bit for bit and the slice data byte for byte. */

/* An RBSP view of a NAL unit: emulation prevention removed, each byte's position in the NAL. */
struct rbsp { uint8_t *b; uint32_t *raw; size_t n; };
static int rbsp_of(const uint8_t *nal, size_t n, struct rbsp *r) {
    r->b = malloc(n ? n : 1); r->raw = malloc((n ? n : 1) * sizeof *r->raw); r->n = 0;
    if (!r->b || !r->raw) { free(r->b); free(r->raw); return -1; }
    int zeros = 0;
    for (size_t i = 0; i < n; i++) {
        if (zeros >= 2 && nal[i] == 3) { zeros = 0; continue; }
        r->raw[r->n] = (uint32_t)i;
        r->b[r->n++] = nal[i];
        zeros = nal[i] ? 0 : zeros + 1;
    }
    return 0;
}
static void rbsp_free(struct rbsp *r) { free(r->b); free(r->raw); }

struct rb { const uint8_t *b; size_t n, bit; };
static uint32_t rb_u(struct rb *r, int n) {
    uint32_t v = 0;
    while (n-- > 0) { v = (v << 1) | (r->bit < r->n * 8 ? (r->b[r->bit >> 3] >> (7 - (r->bit & 7))) & 1 : 0); r->bit++; }
    return v;
}
static uint32_t rb_ue(struct rb *r) { int z = 0; while (!rb_u(r, 1) && z < 32) z++; return z >= 32 ? 0 : ((1u << z) - 1) + rb_u(r, z); }
static int ceil_log2(uint32_t x) { int k = 0; while ((1u << k) < x) k++; return k; }

static void bw_copy(struct bw *w, const struct rb *src, size_t from, size_t to) {
    struct rb r = *src; r.bit = from;
    while (r.bit < to) { int n = to - r.bit > 24 ? 24 : (int)(to - r.bit); bw_u(w, n, rb_u(&r, n)); }
}

/* The slice's PPS id (its header, before anything that needs the parameter sets). */
static int hevc_pps_id(const uint8_t *nal, size_t n) {
    struct rbsp r;
    if (rbsp_of(nal, n, &r)) return 0;
    struct rb b = { r.b, r.n, 16 };
    int type = (r.b[0] >> 1) & 0x3f;
    rb_u(&b, 1);
    if (type >= 16 && type <= 23) rb_u(&b, 1);
    int id = (int)rb_ue(&b);
    rbsp_free(&r);
    return id & 63;
}

/* Writes bytes with emulation prevention, continuing a NAL unit already in out (z: zeros so far). */
static size_t ep_out(uint8_t *out, size_t at, size_t cap, const uint8_t *b, size_t n, int *z) {
    for (size_t i = 0; i < n && at + 2 < cap; i++) {
        if (*z >= 2 && b[i] <= 3) { out[at++] = 3; *z = 0; }
        out[at++] = b[i];
        *z = b[i] ? 0 : *z + 1;
    }
    return at;
}

/* One slice NAL with its reference set written explicitly; the length, or -1. */
static long hevc_rewrite_slice(struct context *c, const uint8_t *nal, size_t n, const VASliceParameterBufferHEVC *sp, uint8_t *out, size_t cap) {
    const VAPictureParameterBufferHEVC *p = &c->hevc;
    int type = (nal[0] >> 1) & 0x3f;
    static const uint8_t sc[4] = { 0, 0, 0, 1 };
    if (cap < n + 4) return -1;
    /* IDR pictures have no reference set; dependent slice segments no header of their own */
    if (type == 19 || type == 20 || sp->LongSliceFlags.fields.dependent_slice_segment_flag) {
        memcpy(out, sc, 4); memcpy(out + 4, nal, n);
        return (long)(n + 4);
    }
    struct rbsp r;
    if (rbsp_of(nal, n, &r)) return -1;
    long ret = -1;
    struct rb b = { r.b, r.n, 16 };
    int first = rb_u(&b, 1);
    if (type >= 16 && type <= 23) rb_u(&b, 1);
    rb_ue(&b);
    int ctb_log2 = p->log2_min_luma_coding_block_size_minus3 + 3 + p->log2_diff_max_min_luma_coding_block_size;
    uint32_t ctbs = ((p->pic_width_in_luma_samples + (1u << ctb_log2) - 1) >> ctb_log2) * ((p->pic_height_in_luma_samples + (1u << ctb_log2) - 1) >> ctb_log2);
    if (!first) {
        if (p->slice_parsing_fields.bits.dependent_slice_segments_enabled_flag) rb_u(&b, 1);
        rb_u(&b, ceil_log2(ctbs));
    }
    rb_u(&b, p->num_extra_slice_header_bits);
    rb_ue(&b); /* slice_type */
    if (p->slice_parsing_fields.bits.output_flag_present_flag) rb_u(&b, 1);
    if (p->pic_fields.bits.separate_colour_plane_flag) rb_u(&b, 2);
    rb_u(&b, p->log2_max_pic_order_cnt_lsb_minus4 + 4);
    size_t rps_start = b.bit;
    if (!rb_u(&b, 1)) b.bit += p->st_rps_bits;
    else if (p->num_short_term_ref_pic_sets > 1) rb_u(&b, ceil_log2(p->num_short_term_ref_pic_sets));
    /* long-term pictures: kept as they are, unless they name the SPS's list (not passed by VA) */
    uint32_t lt[33][4]; int n_lt = 0;
    if (p->slice_parsing_fields.bits.long_term_ref_pics_present_flag) {
        uint32_t nsps = p->num_long_term_ref_pic_sps > 0 ? rb_ue(&b) : 0;
        uint32_t npics = rb_ue(&b);
        if (nsps > 0 || npics > 32) goto done;
        for (uint32_t i = 0; i < npics; i++) {
            lt[n_lt][0] = rb_u(&b, p->log2_max_pic_order_cnt_lsb_minus4 + 4);
            lt[n_lt][1] = rb_u(&b, 1);
            lt[n_lt][2] = rb_u(&b, 1);
            lt[n_lt][3] = lt[n_lt][2] ? rb_ue(&b) : 0;
            n_lt++;
        }
    }
    size_t after = b.bit;
    /* the header ends with byte_alignment(): its 1 bit is the last set bit before the data */
    size_t data = sp->slice_data_byte_offset;
    if (data == 0 || data > r.n) goto done;
    size_t one = data * 8;
    while (one > after && !((r.b[(one - 1) >> 3] >> (7 - ((one - 1) & 7))) & 1)) one--;
    if (one <= after) goto done;
    one--; /* the alignment bit itself */

    struct bw *w = calloc(1, sizeof *w);
    if (!w) goto done;
    bw_copy(w, &b, 0, rps_start);
    bw_u(w, 1, 0); /* short_term_ref_pic_set_sps_flag: the set follows */
    /* the set from the decoded picture buffer: before (nearest first), after (nearest first) */
    int32_t cur = p->CurrPic.pic_order_cnt, neg[16], pos[16];
    int un[16], up[16], nn = 0, np = 0;
    for (int i = 0; i < 15; i++) {
        const VAPictureHEVC *f = &p->ReferenceFrames[i];
        if (f->flags & (VA_PICTURE_HEVC_INVALID | VA_PICTURE_HEVC_LONG_TERM_REFERENCE) || f->picture_id == VA_INVALID_SURFACE) continue;
        int32_t d = f->pic_order_cnt - cur;
        if (d < 0 && nn < 16) { neg[nn] = d; un[nn++] = !!(f->flags & VA_PICTURE_HEVC_RPS_ST_CURR_BEFORE); }
        else if (d > 0 && np < 16) { pos[np] = d; up[np++] = !!(f->flags & VA_PICTURE_HEVC_RPS_ST_CURR_AFTER); }
    }
    for (int i = 1; i < nn; i++) for (int j = i; j > 0 && neg[j] > neg[j - 1]; j--) { int32_t t = neg[j]; neg[j] = neg[j - 1]; neg[j - 1] = t; int u = un[j]; un[j] = un[j - 1]; un[j - 1] = u; }
    for (int i = 1; i < np; i++) for (int j = i; j > 0 && pos[j] < pos[j - 1]; j--) { int32_t t = pos[j]; pos[j] = pos[j - 1]; pos[j - 1] = t; int u = up[j]; up[j] = up[j - 1]; up[j - 1] = u; }
    bw_ue(w, nn); bw_ue(w, np);
    int32_t prev = 0;
    for (int i = 0; i < nn; i++) { bw_ue(w, (uint32_t)(prev - neg[i] - 1)); bw_u(w, 1, un[i]); prev = neg[i]; }
    prev = 0;
    for (int i = 0; i < np; i++) { bw_ue(w, (uint32_t)(pos[i] - prev - 1)); bw_u(w, 1, up[i]); prev = pos[i]; }
    if (p->slice_parsing_fields.bits.long_term_ref_pics_present_flag) {
        /* (the SPS has no long-term list: num_long_term_sps is absent) */
        bw_ue(w, n_lt);
        for (int i = 0; i < n_lt; i++) {
            bw_u(w, p->log2_max_pic_order_cnt_lsb_minus4 + 4, lt[i][0]); bw_u(w, 1, lt[i][1]); bw_u(w, 1, lt[i][2]);
            if (lt[i][2]) bw_ue(w, lt[i][3]);
        }
    }
    bw_copy(w, &b, after, one);
    bw_trailing(w);
    if (w->full) { free(w); goto done; }
    /* the new header (escaped), then the original slice data exactly as it was (its entry point
     * offsets count its own emulation prevention bytes) */
    size_t at = 4; int z = 0;
    memcpy(out, sc, 4);
    at = ep_out(out, at, cap, w->b, w->bit / 8, &z);
    free(w);
    size_t raw_data = data < r.n ? r.raw[data] : n;
    if (raw_data < n && z >= 2 && nal[raw_data] <= 3 && at < cap) out[at++] = 3;
    if (at + (n - raw_data) > cap) goto done;
    memcpy(out + at, nal + raw_data, n - raw_data);
    ret = (long)(at + n - raw_data);
done:
    rbsp_free(&r);
    return ret;
}

static void hevc_ptl(struct bw *w) {
    bw_u(w, 2, 0); bw_u(w, 1, 0); bw_u(w, 5, 1);     /* profile space, tier, Main */
    bw_u(w, 32, 0x60000000);                          /* compatible with Main and Main 10 */
    bw_u(w, 1, 1); bw_u(w, 1, 0); bw_u(w, 1, 0); bw_u(w, 1, 1); /* progressive, frame only */
    bw_u(w, 22, 0); bw_u(w, 22, 0);                   /* 44 reserved bits */
    bw_u(w, 8, 186);                                  /* level 6.2: the decoder sizes for the stream */
}

static size_t hevc_nal(uint8_t *out, size_t cap, int type, struct bw *w) {
    static const uint8_t sc[4] = { 0, 0, 0, 1 };
    if (cap < 8 || w->full) return 0;
    memcpy(out, sc, 4);
    out[4] = (uint8_t)(type << 1); out[5] = 1;
    int z = 0;
    size_t at = ep_out(out, 6, cap, w->b, w->bit / 8, &z);
    return at >= cap - 2 ? 0 : at;
}

static void hevc_scaling_list(struct bw *w, const VAIQMatrixBufferHEVC *q) {
    uint8_t diag4[16], diag8[64];
    for (int blk = 4; blk <= 8; blk *= 2) {
        uint8_t *sc = blk == 4 ? diag4 : diag8;
        int i = 0, x = 0, y = 0;
        while (i < blk * blk) {
            while (y >= 0) { if (x < blk && y < blk) sc[i++] = (uint8_t)(y * blk + x); y--; x++; }
            y = x; x = 0;
        }
    }
    for (int size = 0; size < 4; size++)
        for (int m = 0; m < 6; m += size == 3 ? 3 : 1) {
            const uint8_t *list = size == 0 ? q->ScalingList4x4[m] : size == 1 ? q->ScalingList8x8[m] : size == 2 ? q->ScalingList16x16[m] : q->ScalingList32x32[m / 3];
            const uint8_t *scan = size == 0 ? diag4 : diag8;
            int coefs = size == 0 ? 16 : 64, next = 8;
            bw_u(w, 1, 1); /* explicit list */
            if (size > 1) {
                int dc = size == 2 ? q->ScalingListDC16x16[m] : q->ScalingListDC32x32[m / 3];
                bw_se(w, dc - 8);
                next = dc;
            }
            for (int i = 0; i < coefs; i++) {
                int v = list[scan[i]], d = v - next;
                if (d > 127) d -= 256;
                if (d < -128) d += 256;
                bw_se(w, d);
                next = v;
            }
        }
}

/* VPS, SPS and PPS for the current picture; the length, or 0. */
static size_t hevc_param_sets(struct context *c, uint8_t *out, size_t cap) {
    const VAPictureParameterBufferHEVC *p = &c->hevc;
    size_t n = 0, k;
    struct bw *w = calloc(1, sizeof *w);
    if (!w) return 0;
    /* VPS */
    bw_u(w, 4, 0); bw_u(w, 1, 1); bw_u(w, 1, 1); bw_u(w, 6, 0); bw_u(w, 3, 0); bw_u(w, 1, 1); bw_u(w, 16, 0xffff);
    hevc_ptl(w);
    bw_u(w, 1, 1); bw_ue(w, p->sps_max_dec_pic_buffering_minus1); bw_ue(w, p->sps_max_dec_pic_buffering_minus1); bw_ue(w, 0);
    bw_u(w, 6, 0); bw_ue(w, 0); bw_u(w, 1, 0); bw_u(w, 1, 0);
    bw_trailing(w);
    if (!(k = hevc_nal(out, cap, 32, w))) goto fail;
    n += k;
    /* SPS: no reference picture sets (each slice header carries its own) */
    memset(w, 0, sizeof *w);
    bw_u(w, 4, 0); bw_u(w, 3, 0); bw_u(w, 1, 1);
    hevc_ptl(w);
    bw_ue(w, 0);
    bw_ue(w, p->pic_fields.bits.chroma_format_idc);
    if (p->pic_fields.bits.chroma_format_idc == 3) bw_u(w, 1, p->pic_fields.bits.separate_colour_plane_flag);
    bw_ue(w, p->pic_width_in_luma_samples); bw_ue(w, p->pic_height_in_luma_samples);
    bw_u(w, 1, 0); /* conformance window: the surfaces are the coded size */
    bw_ue(w, p->bit_depth_luma_minus8); bw_ue(w, p->bit_depth_chroma_minus8);
    bw_ue(w, p->log2_max_pic_order_cnt_lsb_minus4);
    bw_u(w, 1, 1); bw_ue(w, p->sps_max_dec_pic_buffering_minus1); bw_ue(w, p->sps_max_dec_pic_buffering_minus1); bw_ue(w, 0);
    bw_ue(w, p->log2_min_luma_coding_block_size_minus3); bw_ue(w, p->log2_diff_max_min_luma_coding_block_size);
    bw_ue(w, p->log2_min_transform_block_size_minus2); bw_ue(w, p->log2_diff_max_min_transform_block_size);
    bw_ue(w, p->max_transform_hierarchy_depth_inter); bw_ue(w, p->max_transform_hierarchy_depth_intra);
    bw_u(w, 1, p->pic_fields.bits.scaling_list_enabled_flag);
    if (p->pic_fields.bits.scaling_list_enabled_flag) {
        bw_u(w, 1, c->have_hiq);
        if (c->have_hiq) hevc_scaling_list(w, &c->hiq);
    }
    bw_u(w, 1, p->pic_fields.bits.amp_enabled_flag);
    bw_u(w, 1, p->slice_parsing_fields.bits.sample_adaptive_offset_enabled_flag);
    bw_u(w, 1, p->pic_fields.bits.pcm_enabled_flag);
    if (p->pic_fields.bits.pcm_enabled_flag) {
        bw_u(w, 4, p->pcm_sample_bit_depth_luma_minus1); bw_u(w, 4, p->pcm_sample_bit_depth_chroma_minus1);
        bw_ue(w, p->log2_min_pcm_luma_coding_block_size_minus3); bw_ue(w, p->log2_diff_max_min_pcm_luma_coding_block_size);
        bw_u(w, 1, p->pic_fields.bits.pcm_loop_filter_disabled_flag);
    }
    bw_ue(w, 0); /* num_short_term_ref_pic_sets */
    bw_u(w, 1, p->slice_parsing_fields.bits.long_term_ref_pics_present_flag);
    if (p->slice_parsing_fields.bits.long_term_ref_pics_present_flag) bw_ue(w, 0);
    bw_u(w, 1, p->slice_parsing_fields.bits.sps_temporal_mvp_enabled_flag);
    bw_u(w, 1, p->pic_fields.bits.strong_intra_smoothing_enabled_flag);
    bw_u(w, 1, 0); bw_u(w, 1, 0); /* no VUI, no extensions */
    bw_trailing(w);
    if (!(k = hevc_nal(out + n, cap - n, 33, w))) goto fail;
    n += k;
    /* PPS, with the slices' own id */
    memset(w, 0, sizeof *w);
    bw_ue(w, c->first_pps); bw_ue(w, 0);
    bw_u(w, 1, p->slice_parsing_fields.bits.dependent_slice_segments_enabled_flag);
    bw_u(w, 1, p->slice_parsing_fields.bits.output_flag_present_flag);
    bw_u(w, 3, p->num_extra_slice_header_bits);
    bw_u(w, 1, p->pic_fields.bits.sign_data_hiding_enabled_flag);
    bw_u(w, 1, p->slice_parsing_fields.bits.cabac_init_present_flag);
    bw_ue(w, p->num_ref_idx_l0_default_active_minus1); bw_ue(w, p->num_ref_idx_l1_default_active_minus1);
    bw_se(w, p->init_qp_minus26);
    bw_u(w, 1, p->pic_fields.bits.constrained_intra_pred_flag);
    bw_u(w, 1, p->pic_fields.bits.transform_skip_enabled_flag);
    bw_u(w, 1, p->pic_fields.bits.cu_qp_delta_enabled_flag);
    if (p->pic_fields.bits.cu_qp_delta_enabled_flag) bw_ue(w, p->diff_cu_qp_delta_depth);
    bw_se(w, p->pps_cb_qp_offset); bw_se(w, p->pps_cr_qp_offset);
    bw_u(w, 1, p->slice_parsing_fields.bits.pps_slice_chroma_qp_offsets_present_flag);
    bw_u(w, 1, p->pic_fields.bits.weighted_pred_flag); bw_u(w, 1, p->pic_fields.bits.weighted_bipred_flag);
    bw_u(w, 1, p->pic_fields.bits.transquant_bypass_enabled_flag);
    bw_u(w, 1, p->pic_fields.bits.tiles_enabled_flag);
    bw_u(w, 1, p->pic_fields.bits.entropy_coding_sync_enabled_flag);
    if (p->pic_fields.bits.tiles_enabled_flag) {
        bw_ue(w, p->num_tile_columns_minus1); bw_ue(w, p->num_tile_rows_minus1);
        bw_u(w, 1, 0); /* explicit sizes (VA gives them) */
        for (int i = 0; i < p->num_tile_columns_minus1 && i < 19; i++) bw_ue(w, p->column_width_minus1[i]);
        for (int i = 0; i < p->num_tile_rows_minus1 && i < 21; i++) bw_ue(w, p->row_height_minus1[i]);
        bw_u(w, 1, p->pic_fields.bits.loop_filter_across_tiles_enabled_flag);
    }
    bw_u(w, 1, p->pic_fields.bits.pps_loop_filter_across_slices_enabled_flag);
    bw_u(w, 1, 1); /* deblocking control present */
    bw_u(w, 1, p->slice_parsing_fields.bits.deblocking_filter_override_enabled_flag);
    bw_u(w, 1, p->slice_parsing_fields.bits.pps_disable_deblocking_filter_flag);
    if (!p->slice_parsing_fields.bits.pps_disable_deblocking_filter_flag) { bw_se(w, p->pps_beta_offset_div2); bw_se(w, p->pps_tc_offset_div2); }
    bw_u(w, 1, 0); /* scaling lists: the SPS's */
    bw_u(w, 1, p->slice_parsing_fields.bits.lists_modification_present_flag);
    bw_ue(w, p->log2_parallel_merge_level_minus2);
    bw_u(w, 1, p->slice_parsing_fields.bits.slice_segment_header_extension_present_flag);
    bw_u(w, 1, 0);
    bw_trailing(w);
    if (!(k = hevc_nal(out + n, cap - n, 34, w))) goto fail;
    n += k;
    free(w);
    return n;
fail:
    free(w);
    return 0;
}


/* ---- AV1: sequence and frame headers rebuilt from VA's parameters ----
 * VA passes tile data and decoded header values, not the OBUs. The driver writes a sequence
 * header (a superset of the stream's tools: superres, restoration and warped motion on, the frame
 * header then says per frame) and a frame header per picture. VA does not pass
 * refresh_frame_flags, so the driver keeps Android's eight reference slots itself: each frame
 * names the slots holding the pictures it refers to (VA lists them) and is stored in a slot no
 * longer needed. Hidden frames are shown right after decoding (their picture is then the
 * surface's), except hidden key frames: showing one stores it in every slot, so that waits until
 * the stream shows it (the player asks for the surface, or the next frame's slots hold it). */

enum { AV1_KEY = 0, AV1_INTER = 1, AV1_INTRA_ONLY = 2, AV1_SWITCH = 3 };
enum { OBU_SEQ = 1, OBU_TD = 2, OBU_FH = 3, OBU_TG = 4 };

static int av1_tile_log2(int blk, int target) { int k = 0; while ((blk << k) < target) k++; return k; }

struct av1_tiles { int sb_cols, sb_rows, sb_log2, cols_log2, rows_log2, min_log2_cols, max_log2_cols, max_log2_rows, min_log2_tiles, max_w_sb; };
static void av1_tile_geometry(const VADecPictureParameterBufferAV1 *p, struct av1_tiles *t) {
    int w = p->frame_width_minus1 + 1, h = p->frame_height_minus1 + 1;
    if (p->pic_info_fields.bits.use_superres && p->superres_scale_denominator > 8)
        w = (w * 8 + p->superres_scale_denominator / 2) / p->superres_scale_denominator;
    int mi_cols = 2 * ((w + 7) >> 3), mi_rows = 2 * ((h + 7) >> 3);
    int big = p->seq_info_fields.fields.use_128x128_superblock;
    t->sb_cols = big ? (mi_cols + 31) >> 5 : (mi_cols + 15) >> 4;
    t->sb_rows = big ? (mi_rows + 31) >> 5 : (mi_rows + 15) >> 4;
    t->sb_log2 = big ? 7 : 6;
    t->max_w_sb = 4096 >> t->sb_log2;
    int max_area_sb = (4096 * 2304) >> (2 * t->sb_log2);
    t->min_log2_cols = av1_tile_log2(t->max_w_sb, t->sb_cols);
    t->max_log2_cols = av1_tile_log2(1, t->sb_cols < 64 ? t->sb_cols : 64);
    t->max_log2_rows = av1_tile_log2(1, t->sb_rows < 64 ? t->sb_rows : 64);
    t->min_log2_tiles = av1_tile_log2(max_area_sb, t->sb_rows * t->sb_cols);
    if (t->min_log2_tiles < t->min_log2_cols) t->min_log2_tiles = t->min_log2_cols;
    t->cols_log2 = av1_tile_log2(1, p->tile_cols);
    t->rows_log2 = av1_tile_log2(1, p->tile_rows);
}

static void obu_out(uint8_t **buf, size_t *len, size_t *cap, int type, const uint8_t *payload, size_t n) {
    size_t need = *len + n + 16;
    if (need > *cap) { size_t nc = need * 2; uint8_t *nb = realloc(*buf, nc); if (!nb) return; *buf = nb; *cap = nc; }
    uint8_t *o = *buf + *len;
    *o++ = (uint8_t)(type << 3 | 2); /* has_size_field */
    size_t v = n;
    do { uint8_t byte = v & 0x7f; v >>= 7; *o++ = byte | (v ? 0x80 : 0); } while (v);
    memcpy(o, payload, n);
    *len = (size_t)(o - *buf) + n;
}

/* One tile group as an OBU: its header, then each tile's data (where VA's tile parameters put it
 * in this buffer, whatever else the client left around it) with a 4-byte tile size field before
 * every tile but the group's last. */
static int av1_tile_group(struct context *c, const uint8_t *data, size_t len) {
    const VADecPictureParameterBufferAV1 *p = &c->av1;
    if (!c->n_aslices) return 0;
    struct av1_tiles t;
    av1_tile_geometry(p, &t);
    int cols = p->tile_cols ? p->tile_cols : 1, rows = p->tile_rows ? p->tile_rows : 1, n_tiles = cols * rows;
    int first = c->aslices[0].tile_row * cols + c->aslices[0].tile_column;
    const VASliceParameterBufferAV1 *last = &c->aslices[c->n_aslices - 1];
    int end = last->tile_row * cols + last->tile_column;
    if (end - first + 1 != (int)c->n_aslices) return -1;
    struct bw w = { 0 };
    if (n_tiles > 1) {
        bw_u(&w, 1, 1);
        bw_u(&w, t.cols_log2 + t.rows_log2, first);
        bw_u(&w, t.cols_log2 + t.rows_log2, end);
    }
    while (w.bit & 7) bw_u(&w, 1, 0); /* byte_alignment */
    size_t hdr = w.bit / 8, total = hdr;
    for (unsigned k = 0; k < c->n_aslices; k++) {
        const VASliceParameterBufferAV1 *a = &c->aslices[k];
        if (!a->slice_data_size || a->slice_data_offset > len || a->slice_data_size > len - a->slice_data_offset) return -1;
        total += a->slice_data_size + (k + 1 < c->n_aslices ? 4 : 0);
    }
    uint8_t *payload = malloc(total);
    if (!payload) return -1;
    memcpy(payload, w.b, hdr);
    size_t o = hdr;
    for (unsigned k = 0; k < c->n_aslices; k++) {
        const VASliceParameterBufferAV1 *a = &c->aslices[k];
        if (k + 1 < c->n_aslices) {
            uint32_t v = a->slice_data_size - 1; /* tile_size_minus_1, le(4) */
            for (int b = 0; b < 4; b++) payload[o++] = (uint8_t)(v >> (8 * b));
        }
        memcpy(payload + o, data + a->slice_data_offset, a->slice_data_size); o += a->slice_data_size;
    }
    uint8_t *buf = NULL; size_t blen = 0, bcap = 0;
    obu_out(&buf, &blen, &bcap, OBU_TG, payload, total);
    free(payload);
    int r = buf ? append_bits(c, buf, blen) : -1;
    free(buf);
    return r;
}

static size_t av1_seq_header(struct context *c, const VADecPictureParameterBufferAV1 *p, uint8_t *out, size_t cap) {
    struct bw w = { 0 };
    int wb = ceil_log2(c->width) ? ceil_log2(c->width) : 1, hb = ceil_log2(c->height) ? ceil_log2(c->height) : 1;
    if ((1u << wb) < c->width) wb++;
    if ((1u << hb) < c->height) hb++;
    bw_u(&w, 3, p->profile); bw_u(&w, 1, 0); bw_u(&w, 1, 0);        /* still picture, reduced header */
    bw_u(&w, 1, 0); bw_u(&w, 1, 0); bw_u(&w, 5, 0);                 /* timing, display delay, 1 operating point */
    bw_u(&w, 12, 0); bw_u(&w, 5, 19); bw_u(&w, 1, 0);               /* idc 0, level 6.3, main tier */
    bw_u(&w, 4, wb - 1); bw_u(&w, 4, hb - 1);
    bw_u(&w, wb, c->width - 1); bw_u(&w, hb, c->height - 1);
    bw_u(&w, 1, 0);                                                 /* no frame ids */
    const typeof(p->seq_info_fields.fields) *f = &p->seq_info_fields.fields;
    bw_u(&w, 1, f->use_128x128_superblock); bw_u(&w, 1, f->enable_filter_intra); bw_u(&w, 1, f->enable_intra_edge_filter);
    bw_u(&w, 1, f->enable_interintra_compound); bw_u(&w, 1, f->enable_masked_compound);
    bw_u(&w, 1, 1);                                                 /* warped motion: per frame */
    bw_u(&w, 1, f->enable_dual_filter); bw_u(&w, 1, f->enable_order_hint);
    if (f->enable_order_hint) { bw_u(&w, 1, f->enable_jnt_comp); bw_u(&w, 1, 1); } /* ref frame mvs: per frame */
    bw_u(&w, 1, 1);                                                 /* screen content tools: per frame */
    bw_u(&w, 1, 1);                                                 /* integer mv: per frame */
    if (f->enable_order_hint) bw_u(&w, 3, p->order_hint_bits_minus_1);
    bw_u(&w, 1, 1); bw_u(&w, 1, f->enable_cdef); bw_u(&w, 1, 1);    /* superres, cdef, restoration */
    /* colour: 8 bit, 4:2:0 or mono, separate U/V quantizer deltas (the frame says them all) */
    bw_u(&w, 1, 0); bw_u(&w, 1, f->mono_chrome); bw_u(&w, 1, 0);
    bw_u(&w, 1, f->color_range);
    if (!f->mono_chrome) { bw_u(&w, 2, 0); bw_u(&w, 1, 1); }
    bw_u(&w, 1, f->film_grain_params_present);
    bw_trailing(&w);
    uint8_t *buf = NULL; size_t blen = 0, bcap = 0;
    obu_out(&buf, &blen, &bcap, OBU_SEQ, w.b, w.bit / 8);
    if (!buf || blen > cap) { free(buf); return 0; }
    memcpy(out, buf, blen); free(buf);
    return blen;
}

static int av1_rel(const VADecPictureParameterBufferAV1 *p, int a, int b) {
    if (!p->seq_info_fields.fields.enable_order_hint) return 0;
    int bits = p->order_hint_bits_minus_1 + 1, d = a - b, m = 1 << (bits - 1);
    return (d & (m - 1)) - (d & m);
}

static void bw_su(struct bw *w, int bits, int v) { bw_u(w, bits, (uint32_t)v & ((1u << bits) - 1)); }
static void bw_ns(struct bw *w, uint32_t n, uint32_t v) {
    int wbits = 0; while ((1u << (wbits + 1)) <= n) wbits++; wbits++;
    uint32_t m = (1u << wbits) - n;
    if (v < m) { bw_u(w, wbits - 1, v); return; }
    uint32_t t = v + m;
    bw_u(w, wbits - 1, t >> 1); bw_u(w, 1, t & 1);
}
static int recenter(int r, int x) { return x > 2 * r ? x : x >= r ? (x - r) << 1 : ((r - x) << 1) - 1; }
static void bw_subexp(struct bw *w, int num, int v) {
    int i = 0, mk = 0, k = 3;
    for (;;) {
        int b2 = i ? k + i - 1 : k, a = 1 << b2;
        if (num <= mk + 3 * a) { bw_ns(w, num - mk, v - mk); return; }
        if (v >= mk + a) { bw_u(w, 1, 1); i++; mk += a; }
        else { bw_u(w, 1, 0); bw_u(w, b2, v - mk); return; }
    }
}
static void bw_signed_subexp_ref(struct bw *w, int low, int high, int r, int v) {
    int mx = high - low, rr = r - low, x = v - low;
    int enc = (rr << 1) <= mx ? recenter(rr, x) : recenter(mx - 1 - rr, mx - 1 - x);
    bw_subexp(w, mx, enc);
}

/* The frame header of the current picture with refresh_frame_flags `refresh` and the slots `ref`
 * (Android's) for its seven references. */
static int av1_frame_header(struct context *c, const VADecPictureParameterBufferAV1 *p, struct bw *w, int refresh, const int ref[7]) {
    const typeof(p->seq_info_fields.fields) *sq = &p->seq_info_fields.fields;
    const typeof(p->pic_info_fields.bits) *pi = &p->pic_info_fields.bits;
    int type = pi->frame_type, show = pi->show_frame, intra = type == AV1_KEY || type == AV1_INTRA_ONLY;
    int planes = sq->mono_chrome ? 1 : 3, ohb = sq->enable_order_hint ? p->order_hint_bits_minus_1 + 1 : 0;
    int wb = ceil_log2(c->width) ? ceil_log2(c->width) : 1, hb = ceil_log2(c->height) ? ceil_log2(c->height) : 1;
    if ((1u << wb) < c->width) wb++;
    if ((1u << hb) < c->height) hb++;
    bw_u(w, 1, 0);
    bw_u(w, 2, type); bw_u(w, 1, show);
    if (!show) bw_u(w, 1, pi->showable_frame);
    int er = pi->error_resilient_mode;
    if (type == AV1_SWITCH || (type == AV1_KEY && show)) er = 1; else bw_u(w, 1, er);
    bw_u(w, 1, pi->disable_cdf_update);
    bw_u(w, 1, pi->allow_screen_content_tools);
    int force_int = pi->force_integer_mv;
    if (pi->allow_screen_content_tools) bw_u(w, 1, force_int); else force_int = 0;
    if (intra) force_int = 1;
    if (type != AV1_SWITCH) bw_u(w, 1, 1); /* frame_size_override_flag: sizes written */
    bw_u(w, ohb, p->order_hint);
    int primary = (intra || er) ? 7 : p->primary_ref_frame;
    if (!(intra || er)) bw_u(w, 3, primary);
    if (!(type == AV1_SWITCH || (type == AV1_KEY && show))) bw_u(w, 8, refresh); else refresh = 0xff;
    if ((!intra || refresh != 0xff) && er && sq->enable_order_hint)
        for (int i = 0; i < 8; i++) bw_u(w, ohb, c->dslot[i] ? c->dslot_hint[i] : 0);
    int up_w = p->frame_width_minus1 + 1, fw = up_w;
    int superres = pi->use_superres && p->superres_scale_denominator > 8;
    if (superres) fw = (up_w * 8 + p->superres_scale_denominator / 2) / p->superres_scale_denominator;
#define FRAME_SIZE() do { bw_u(w, wb, p->frame_width_minus1); bw_u(w, hb, p->frame_height_minus1); \
        bw_u(w, 1, superres); if (superres) bw_u(w, 3, p->superres_scale_denominator - 9); bw_u(w, 1, 0); } while (0)
    int allow_hp = 0;
    if (intra) {
        FRAME_SIZE();
        if (pi->allow_screen_content_tools && up_w == fw) bw_u(w, 1, pi->allow_intrabc);
    } else {
        if (sq->enable_order_hint) bw_u(w, 1, 0); /* frame_refs_short_signaling */
        for (int i = 0; i < 7; i++) bw_u(w, 3, ref[i]);
        if (!er) for (int i = 0; i < 7; i++) bw_u(w, 1, 0); /* found_ref: sizes written */
        FRAME_SIZE();
        if (!force_int) { allow_hp = pi->allow_high_precision_mv; bw_u(w, 1, allow_hp); }
        bw_u(w, 1, p->interp_filter == 4);
        if (p->interp_filter != 4) bw_u(w, 2, p->interp_filter);
        bw_u(w, 1, pi->is_motion_mode_switchable);
        if (!(er || !sq->enable_order_hint)) bw_u(w, 1, pi->use_ref_frame_mvs);
    }
#undef FRAME_SIZE
    if (!pi->disable_cdf_update) bw_u(w, 1, pi->disable_frame_end_update_cdf);
    /* tile_info */
    struct av1_tiles t;
    av1_tile_geometry(p, &t);
    bw_u(w, 1, pi->uniform_tile_spacing_flag);
    if (pi->uniform_tile_spacing_flag) {
        int target = t.cols_log2;
        for (int l = t.min_log2_cols; l < t.max_log2_cols; l++) { if (l < target) bw_u(w, 1, 1); else { bw_u(w, 1, 0); break; } }
        int min_rows = t.min_log2_tiles - t.cols_log2; if (min_rows < 0) min_rows = 0;
        target = t.rows_log2;
        for (int l = min_rows; l < t.max_log2_rows; l++) { if (l < target) bw_u(w, 1, 1); else { bw_u(w, 1, 0); break; } }
    } else {
        int widest = 0, start = 0;
        /* VA lists 63 sizes: a 64th tile takes what is left */
        for (int i = 0; i < p->tile_cols && i < 64; i++) {
            int maxw = t.sb_cols - start < t.max_w_sb ? t.sb_cols - start : t.max_w_sb;
            int sz = i < 63 ? p->width_in_sbs_minus_1[i] + 1 : t.sb_cols - start;
            bw_ns(w, maxw, sz - 1);
            if (sz > widest) widest = sz;
            start += sz;
        }
        int area = t.min_log2_tiles > 0 ? (t.sb_rows * t.sb_cols) >> (t.min_log2_tiles + 1) : t.sb_rows * t.sb_cols;
        int maxh = widest ? area / widest : 1; if (maxh < 1) maxh = 1;
        start = 0;
        for (int i = 0; i < p->tile_rows && i < 64; i++) {
            int mh = t.sb_rows - start < maxh ? t.sb_rows - start : maxh;
            int sz = i < 63 ? p->height_in_sbs_minus_1[i] + 1 : t.sb_rows - start;
            bw_ns(w, mh, sz - 1);
            start += sz;
        }
    }
    if (t.cols_log2 || t.rows_log2) {
        bw_u(w, t.cols_log2 + t.rows_log2, p->context_update_tile_id);
        bw_u(w, 2, 3); /* tile_size_bytes_minus_1: the driver writes 4-byte fields */
    }
    /* quantization */
    bw_u(w, 8, p->base_qindex);
#define DELTA_Q(v) do { bw_u(w, 1, (v) != 0); if (v) bw_su(w, 7, v); } while (0)
    DELTA_Q(p->y_dc_delta_q);
    if (planes > 1) {
        int diff = p->u_dc_delta_q != p->v_dc_delta_q || p->u_ac_delta_q != p->v_ac_delta_q;
        bw_u(w, 1, diff);
        DELTA_Q(p->u_dc_delta_q); DELTA_Q(p->u_ac_delta_q);
        if (diff) { DELTA_Q(p->v_dc_delta_q); DELTA_Q(p->v_ac_delta_q); }
    }
#undef DELTA_Q
    bw_u(w, 1, p->qmatrix_fields.bits.using_qmatrix);
    if (p->qmatrix_fields.bits.using_qmatrix) {
        bw_u(w, 4, p->qmatrix_fields.bits.qm_y); bw_u(w, 4, p->qmatrix_fields.bits.qm_u);
        if (planes > 1) bw_u(w, 4, p->qmatrix_fields.bits.qm_v);
    }
    /* segmentation */
    static const int seg_bits[8] = { 8, 6, 6, 6, 6, 3, 0, 0 }, seg_signed[8] = { 1, 1, 1, 1, 1, 0, 0, 0 };
    const VASegmentationStructAV1 *sg = &p->seg_info;
    int seg_on = sg->segment_info_fields.bits.enabled;
    bw_u(w, 1, seg_on);
    if (seg_on) {
        int upd = 1;
        if (primary != 7) {
            bw_u(w, 1, sg->segment_info_fields.bits.update_map);
            if (sg->segment_info_fields.bits.update_map) bw_u(w, 1, sg->segment_info_fields.bits.temporal_update);
            upd = sg->segment_info_fields.bits.update_data;
            bw_u(w, 1, upd);
        }
        if (upd)
            for (int i = 0; i < 8; i++)
                for (int j = 0; j < 8; j++) {
                    int on = (sg->feature_mask[i] >> j) & 1;
                    bw_u(w, 1, on);
                    if (on) { if (seg_signed[j]) bw_su(w, 1 + seg_bits[j], sg->feature_data[i][j]); else bw_u(w, seg_bits[j], (uint32_t)sg->feature_data[i][j]); }
                }
    }
    /* delta q / lf */
    const typeof(p->mode_control_fields.bits) *mc = &p->mode_control_fields.bits;
    int dq = 0;
    if (p->base_qindex > 0) { dq = mc->delta_q_present_flag; bw_u(w, 1, dq); }
    if (dq) {
        bw_u(w, 2, mc->log2_delta_q_res);
        if (!pi->allow_intrabc) {
            bw_u(w, 1, mc->delta_lf_present_flag);
            if (mc->delta_lf_present_flag) { bw_u(w, 2, mc->log2_delta_lf_res); bw_u(w, 1, mc->delta_lf_multi); }
        }
    }
    int lossless = 1;
    for (int i = 0; i < 8 && lossless; i++) {
        int q = p->base_qindex;
        if (seg_on && (sg->feature_mask[i] & 1)) { q += sg->feature_data[i][0]; q = q < 0 ? 0 : q > 255 ? 255 : q; }
        if (!(q == 0 && !p->y_dc_delta_q && !p->u_dc_delta_q && !p->u_ac_delta_q && !p->v_dc_delta_q && !p->v_ac_delta_q)) lossless = 0;
    }
    int all_lossless = lossless && fw == up_w;
    /* loop filter */
    if (!lossless && !pi->allow_intrabc) {
        bw_u(w, 6, p->filter_level[0]); bw_u(w, 6, p->filter_level[1]);
        if (planes > 1 && (p->filter_level[0] || p->filter_level[1])) { bw_u(w, 6, p->filter_level_u); bw_u(w, 6, p->filter_level_v); }
        bw_u(w, 3, p->loop_filter_info_fields.bits.sharpness_level);
        bw_u(w, 1, p->loop_filter_info_fields.bits.mode_ref_delta_enabled);
        if (p->loop_filter_info_fields.bits.mode_ref_delta_enabled) {
            bw_u(w, 1, p->loop_filter_info_fields.bits.mode_ref_delta_update);
            if (p->loop_filter_info_fields.bits.mode_ref_delta_update) {
                for (int i = 0; i < 8; i++) { bw_u(w, 1, 1); bw_su(w, 7, p->ref_deltas[i]); }
                for (int i = 0; i < 2; i++) { bw_u(w, 1, 1); bw_su(w, 7, p->mode_deltas[i]); }
            }
        }
    }
    /* cdef */
    if (!lossless && !pi->allow_intrabc && sq->enable_cdef) {
        bw_u(w, 2, p->cdef_damping_minus_3); bw_u(w, 2, p->cdef_bits);
        for (int i = 0; i < (1 << p->cdef_bits); i++) {
            bw_u(w, 4, p->cdef_y_strengths[i] >> 2); bw_u(w, 2, p->cdef_y_strengths[i] & 3);
            if (planes > 1) { bw_u(w, 4, p->cdef_uv_strengths[i] >> 2); bw_u(w, 2, p->cdef_uv_strengths[i] & 3); }
        }
    }
    /* loop restoration (FrameRestorationType back to lr_type) */
    if (!all_lossless && !pi->allow_intrabc) {
        static const int to_lr_type[4] = { 0, 2, 3, 1 };
        int frt[3] = { p->loop_restoration_fields.bits.yframe_restoration_type, p->loop_restoration_fields.bits.cbframe_restoration_type, p->loop_restoration_fields.bits.crframe_restoration_type };
        int uses = 0, uses_chroma = 0;
        for (int i = 0; i < planes; i++) { bw_u(w, 2, to_lr_type[frt[i] & 3]); if (frt[i]) { uses = 1; if (i) uses_chroma = 1; } }
        if (uses) {
            int sh = p->loop_restoration_fields.bits.lr_unit_shift;
            if (sq->use_128x128_superblock) bw_u(w, 1, sh > 1);
            else { bw_u(w, 1, sh > 0); if (sh > 0) bw_u(w, 1, sh > 1); }
            if (sq->subsampling_x && sq->subsampling_y && uses_chroma) bw_u(w, 1, p->loop_restoration_fields.bits.lr_uv_shift);
        }
    }
    if (!lossless) bw_u(w, 1, mc->tx_mode == 2);
    if (!intra) bw_u(w, 1, mc->reference_select);
    /* skip mode: allowed or not follows from the references' order hints */
    if (!intra && mc->reference_select && sq->enable_order_hint) {
        int fwd = -1, bwd = -1, fh = 0, bh = 0;
        for (int i = 0; i < 7; i++) {
            int h = c->dslot_hint[ref[i]];
            if (av1_rel(p, h, p->order_hint) < 0) { if (fwd < 0 || av1_rel(p, h, fh) > 0) { fwd = i; fh = h; } }
            else if (av1_rel(p, h, p->order_hint) > 0) { if (bwd < 0 || av1_rel(p, h, bh) < 0) { bwd = i; bh = h; } }
        }
        int allowed = 0;
        if (fwd >= 0 && bwd >= 0) allowed = 1;
        else if (fwd >= 0) {
            int sec = -1, sh2 = 0;
            for (int i = 0; i < 7; i++) {
                int h = c->dslot_hint[ref[i]];
                if (av1_rel(p, h, fh) < 0 && (sec < 0 || av1_rel(p, h, sh2) > 0)) { sec = i; sh2 = h; }
            }
            allowed = sec >= 0;
        }
        if (allowed) bw_u(w, 1, mc->skip_mode_present);
    }
    if (!(intra || er)) bw_u(w, 1, pi->allow_warped_motion);
    bw_u(w, 1, mc->reduced_tx_set_used);
    /* global motion, against the primary reference's saved parameters */
    if (!intra) {
        for (int r = 0; r < 7; r++) {
            const VAWarpedMotionParamsAV1 *gm = &p->wm[r];
            int gtype = gm->wmtype;
            bw_u(w, 1, gtype != 0);
            if (gtype) { bw_u(w, 1, gtype == 2); if (gtype != 2) bw_u(w, 1, gtype == 1); }
            int32_t prev[6] = { 0, 0, 1 << 16, 0, 0, 1 << 16 };
            if (!(er || primary == 7)) memcpy(prev, c->dslot_gm[ref[primary]][r], sizeof prev);
            int idxs[6], ni = 0;
            if (gtype >= 2) { idxs[ni++] = 2; idxs[ni++] = 3; if (gtype == 3) { idxs[ni++] = 4; idxs[ni++] = 5; } }
            if (gtype >= 1) { idxs[ni++] = 0; idxs[ni++] = 1; }
            for (int k = 0; k < ni; k++) {
                int idx = idxs[k], abs_bits = 12, prec_bits = 15;
                if (idx < 2) {
                    if (gtype == 1) { abs_bits = 9 - !allow_hp; prec_bits = 3 - !allow_hp; }
                    else { abs_bits = 12; prec_bits = 6; }
                }
                int prec_diff = 16 - prec_bits, round = (idx % 3) == 2 ? (1 << 16) : 0, sub = (idx % 3) == 2 ? (1 << prec_bits) : 0, mx = 1 << abs_bits;
                int rr = (prev[idx] >> prec_diff) - sub;
                int val = (gm->wmmat[idx] - round) >> prec_diff;
                if (val < -mx) val = -mx;
                if (val > mx) val = mx;
                bw_signed_subexp_ref(w, -mx, mx + 1, rr, val);
            }
        }
    }
    /* film grain */
    if (sq->film_grain_params_present && (show || pi->showable_frame)) {
        const VAFilmGrainStructAV1 *g = &p->film_grain_info;
        const typeof(g->film_grain_info_fields.bits) *gb = &g->film_grain_info_fields.bits;
        bw_u(w, 1, gb->apply_grain);
        if (gb->apply_grain) {
            bw_u(w, 16, g->grain_seed);
            if (type == AV1_INTER) bw_u(w, 1, 1);
            bw_u(w, 4, g->num_y_points);
            for (int i = 0; i < g->num_y_points && i < 14; i++) { bw_u(w, 8, g->point_y_value[i]); bw_u(w, 8, g->point_y_scaling[i]); }
            int csfl = 0;
            if (!sq->mono_chrome) { csfl = gb->chroma_scaling_from_luma; bw_u(w, 1, csfl); }
            int ncb = 0, ncr = 0;
            if (!(sq->mono_chrome || csfl || (sq->subsampling_x && sq->subsampling_y && !g->num_y_points))) {
                ncb = g->num_cb_points; bw_u(w, 4, ncb);
                for (int i = 0; i < ncb && i < 10; i++) { bw_u(w, 8, g->point_cb_value[i]); bw_u(w, 8, g->point_cb_scaling[i]); }
                ncr = g->num_cr_points; bw_u(w, 4, ncr);
                for (int i = 0; i < ncr && i < 10; i++) { bw_u(w, 8, g->point_cr_value[i]); bw_u(w, 8, g->point_cr_scaling[i]); }
            }
            bw_u(w, 2, gb->grain_scaling_minus_8);
            bw_u(w, 2, gb->ar_coeff_lag);
            int lag = gb->ar_coeff_lag, npl = 2 * lag * (lag + 1), npc = npl;
            if (g->num_y_points) { npc = npl + 1; for (int i = 0; i < npl; i++) bw_u(w, 8, (uint8_t)(g->ar_coeffs_y[i] + 128)); }
            if (csfl || ncb) for (int i = 0; i < npc; i++) bw_u(w, 8, (uint8_t)(g->ar_coeffs_cb[i] + 128));
            if (csfl || ncr) for (int i = 0; i < npc; i++) bw_u(w, 8, (uint8_t)(g->ar_coeffs_cr[i] + 128));
            bw_u(w, 2, gb->ar_coeff_shift_minus_6);
            bw_u(w, 2, gb->grain_scale_shift);
            if (ncb) { bw_u(w, 8, g->cb_mult); bw_u(w, 8, g->cb_luma_mult); bw_u(w, 9, g->cb_offset); }
            if (ncr) { bw_u(w, 8, g->cr_mult); bw_u(w, 8, g->cr_luma_mult); bw_u(w, 9, g->cr_offset); }
            bw_u(w, 1, gb->overlap_flag);
            bw_u(w, 1, gb->clip_to_restricted_range);
        }
    }
    bw_trailing(w);
    return w->full ? -1 : 0;
}

/* Stores surface `s` (the current picture's values) in the slots of `mask`. */
static void av1_store(struct context *c, const VADecPictureParameterBufferAV1 *p, VASurfaceID s, VASurfaceID out, int mask) {
    for (int i = 0; i < 8; i++)
        if (mask & (1 << i)) {
            c->dslot[i] = s; c->dslot_out[i] = out;
            /* film grain: a display surface reused for a new picture no longer names an older
             * reference's picture */
            for (int j = 0; j < 8; j++) if (!(mask & (1 << j)) && c->dslot_out[j] == out && c->dslot[j] != s) c->dslot_out[j] = c->dslot[j];
            c->dslot_hint[i] = p->order_hint;
            for (int r = 0; r < 7; r++) for (int k = 0; k < 6; k++) c->dslot_gm[i][r][k] = p->wm[r].wmtype ? p->wm[r].wmmat[k] : (k == 2 || k == 5 ? 1 << 16 : 0);
        }
}

/* Android's slots a frame may overwrite, given the pictures the stream still holds (`map`, VA's
 * ref_frame_map): those whose picture the stream no longer holds, and second copies. */
static int av1_free_slots(const struct context *c, const VASurfaceID map[8]) {
    int m = 0;
    for (int k = 0; k < 8; k++) {
        VASurfaceID x = c->dslot[k];
        int live = 0;
        for (int i = 0; i < 8 && x; i++) if (map[i] == x) live = 1;
        if (!live) { m |= 1 << k; continue; }
        for (int j = 0; j < k; j++) if (c->dslot[j] == x) { m |= 1 << k; break; }
    }
    return m;
}

static int lowest_bit(int m) { int k = 0; while (k < 8 && !(m & (1 << k))) k++; return k; }

/* A frame's temporal unit, stored in Android's slots `refresh` (a shown key frame and a switch
 * frame: all): its references are the Android slots holding the pictures VA names. Appended to
 * buf. Driver lock held. 0: its picture comes out (hidden frames are shown at once from their
 * slot), 1: a hidden key frame (shown when the stream shows it), 2: no picture comes out (a
 * hidden frame the stream can never show), -1: failed. */
static int av1_emit(struct context *c, const VADecPictureParameterBufferAV1 *p, const uint8_t *tg, size_t tg_len,
                    VASurfaceID surf, VASurfaceID out, int refresh, uint8_t **buf, size_t *len, size_t *cap) {
    int type = p->pic_info_fields.bits.frame_type, show = p->pic_info_fields.bits.show_frame;
    if (type == AV1_SWITCH || (type == AV1_KEY && show)) refresh = 0xff;
    int ref[7];
    for (int j = 0; j < 7; j++) {
        VASurfaceID x = p->ref_frame_map[p->ref_frame_idx[j] & 7];
        int k = 0;
        while (k < 8 && !(x != VA_INVALID_SURFACE && c->dslot[k] == x)) k++;
        if (k == 8 && type != AV1_KEY && type != AV1_INTRA_ONLY) LOG("AV1: reference %d (stream slot %d, surface %#x) of frame %d not in Android's slots: %#x %#x %#x %#x %#x %#x %#x %#x", j, p->ref_frame_idx[j], x, p->order_hint, c->dslot[0], c->dslot[1], c->dslot[2], c->dslot[3], c->dslot[4], c->dslot[5], c->dslot[6], c->dslot[7]);
        ref[j] = k < 8 ? k : 0;
    }
    struct bw *w = calloc(1, sizeof *w);
    if (!w || av1_frame_header(c, p, w, refresh, ref)) { free(w); return -1; }
    size_t need = *len + tg_len + 1024;
    if (need > *cap) { uint8_t *nb = realloc(*buf, need); if (!nb) { free(w); return -1; } *buf = nb; *cap = need; }
    (*buf)[(*len)++] = OBU_TD << 3 | 2; (*buf)[(*len)++] = 0;
    if (type == AV1_KEY) {
        uint8_t sh[256];
        size_t n = av1_seq_header(c, p, sh, sizeof sh);
        if (n) { memcpy(*buf + *len, sh, n); *len += n; }
    }
    obu_out(buf, len, cap, OBU_FH, w->b, w->bit / 8);
    free(w);
    if (*len + tg_len > *cap) { uint8_t *nb = realloc(*buf, *len + tg_len + 64); if (!nb) return -1; *buf = nb; *cap = *len + tg_len + 64; }
    memcpy(*buf + *len, tg, tg_len); *len += tg_len;
    av1_store(c, p, surf, out, refresh);
    if (show) return 0;
    if (type == AV1_KEY) return refresh ? 1 : 2;
    /* hidden: shown at once from its slot (a frame the stream may show later must be showable) */
    if (!refresh || !p->pic_info_fields.bits.showable_frame) return 2;
    av1_show_existing(buf, len, cap, lowest_bit(refresh));
    return 0;
}

/* A slot for the held frame without knowing the next one (a player wants its picture first, and
 * every slot holds a different live picture): the oldest one the frame does not refer to. */
static int av1_guess_refresh(struct context *c) {
    const VADecPictureParameterBufferAV1 *p = &c->pend.pic;
    int inref[8] = { 0 }, intra = p->pic_info_fields.bits.frame_type == AV1_KEY || p->pic_info_fields.bits.frame_type == AV1_INTRA_ONLY;
    for (int j = 0; j < 7 && !intra; j++) {
        VASurfaceID x = p->ref_frame_map[p->ref_frame_idx[j] & 7];
        for (int k = 0; k < 8; k++) if (c->dslot[k] == x) inref[k] = 1;
    }
    int v = -1;
    for (int k = 0; k < 8; k++) if (!inref[k] && (v < 0 || av1_rel(p, c->dslot_hint[k], c->dslot_hint[v]) < 0)) v = k;
    return 1 << (v < 0 ? 0 : v);
}

/* The surface's state after a frame was emitted into it (r from av1_emit). */
static void av1_after_emit(struct driver *d, VASurfaceID out, uint64_t tag, int r, struct av1_msg *m) {
    struct surface *s = get_surfaces(d, out);
    int live = s && (uint32_t)tag == s->gen;
    m->tag = r == 0 && live ? tag : 0;
    if (!live) return;
    if (r == 1) s->av1_hidden_key = 1;
    if (r < 0 || r == 2) s->pending = 0; /* no picture will come: never wait for one */
}

/* Sends the held frame now into m, stored in `refresh` (driver lock held). */
static void av1_flush_pending(struct driver *d, struct context *c, int refresh, struct av1_msg *m) {
    if (!c->pend.valid) return;
    int r = c->pend.tg ? av1_emit(c, &c->pend.pic, c->pend.tg, c->pend.tg_len, c->pend.surf, c->pend.out, refresh, &m->b, &m->len, &m->cap) : -1;
    if (c->pend.shown) m->tag = 0; /* its picture came out already */
    else av1_after_emit(d, c->pend.out, c->pend.tag, r, m);
    free(c->pend.tg); c->pend.tg = NULL;
    c->pend.valid = 0;
}

/* A show_existing_frame header for slot `slot` (a temporal unit of its own, or after a frame). */
static void av1_show_existing(uint8_t **buf, size_t *len, size_t *cap, int slot) {
    struct bw w = { 0 };
    bw_u(&w, 1, 1); bw_u(&w, 3, slot);
    bw_trailing(&w);
    obu_out(buf, len, cap, OBU_FH, w.b, w.bit / 8);
}

/* The stream showed hidden key frame in Android slot `slot`: a temporal unit showing it (its own
 * message, tagged for its surface), which also stores it in every slot; the slots follow. Driver
 * lock held. */
static void av1_show_key(struct driver *d, struct context *c, int slot, struct av1_msg *m) {
    static const uint8_t td[2] = { OBU_TD << 3 | 2, 0 };
    if (m->len + 2 > m->cap) { uint8_t *nb = realloc(m->b, m->len + 64); if (!nb) return; m->b = nb; m->cap = m->len + 64; }
    memcpy(m->b + m->len, td, 2); m->len += 2;
    av1_show_existing(&m->b, &m->len, &m->cap, slot);
    for (int i = 0; i < 8; i++) if (i != slot) {
        c->dslot[i] = c->dslot[slot]; c->dslot_out[i] = c->dslot_out[slot]; c->dslot_hint[i] = c->dslot_hint[slot];
        memcpy(c->dslot_gm[i], c->dslot_gm[slot], sizeof c->dslot_gm[i]);
    }
    struct surface *hs = get_surfaces(d, c->dslot_out[slot]);
    if (hs) { m->tag = ((uint64_t)c->dslot_out[slot] << 32) | hs->gen; hs->av1_hidden_key = 0; }
}

/* Sends the messages in order (the context's write lock held), and frees them. */
static void av1_send(struct context *c, struct av1_msg *m, int n) {
    for (int i = 0; i < n; i++) {
        if (m[i].b && !c->dead) {
            uint64_t h[2] = { m[i].tag, 0 };
            if (send_msg(c->sock, M_DECODE, h, 16, m[i].b, m[i].len)) c->dead = 1;
        }
        free(m[i].b); m[i].b = NULL;
    }
}

static VAStatus k_RenderPicture(VADriverContextP ctx, VAContextID context, VABufferID *bufs, int num) {
    struct driver *d = DRV(ctx);
    VAStatus st = VA_STATUS_SUCCESS;
    pthread_mutex_lock(&d->lock);
    struct context *c = get_contexts(d, context);
    if (!c) { pthread_mutex_unlock(&d->lock); return VA_STATUS_ERROR_INVALID_CONTEXT; }
    for (int i = 0; i < num && st == VA_STATUS_SUCCESS; i++) {
        struct buffer *b = get_buffers(d, bufs[i]);
        if (!b) { st = VA_STATUS_ERROR_INVALID_BUFFER; break; }
        size_t len = (size_t)b->size * b->num;
        switch (b->type) {
        case VAPictureParameterBufferType:
            if (c->codec == CODEC_VP9 && len >= sizeof c->vp9) { memcpy(&c->vp9, b->data, sizeof c->vp9); c->have_pic = 1; }
            if (c->codec == CODEC_H264 && len >= sizeof c->h264) { memcpy(&c->h264, b->data, sizeof c->h264); c->have_pic = 1; }
            if (c->codec == CODEC_HEVC && len >= sizeof c->hevc) { memcpy(&c->hevc, b->data, sizeof c->hevc); c->have_pic = 1; }
            if (c->codec == CODEC_AV1 && len >= sizeof c->av1) { memcpy(&c->av1, b->data, sizeof c->av1); c->have_pic = 1; }
            break;
        case VAIQMatrixBufferType:
            if (c->codec == CODEC_H264 && len >= sizeof c->iq) { memcpy(&c->iq, b->data, sizeof c->iq); c->have_iq = 1; }
            if (c->codec == CODEC_HEVC && len >= sizeof c->hiq) { memcpy(&c->hiq, b->data, sizeof c->hiq); c->have_hiq = 1; }
            break;
        case VASliceParameterBufferType:
            if (c->codec == CODEC_AV1) {
                unsigned n = b->num;
                if (b->size < sizeof(VASliceParameterBufferAV1)) break;
                if (c->n_aslices + n > c->cap_aslices) {
                    unsigned cap = (c->n_aslices + n) * 2;
                    VASliceParameterBufferAV1 *ns = realloc(c->aslices, cap * sizeof *ns);
                    if (!ns) { st = VA_STATUS_ERROR_ALLOCATION_FAILED; break; }
                    c->aslices = ns; c->cap_aslices = cap;
                }
                for (unsigned k = 0; k < n; k++)
                    memcpy(&c->aslices[c->n_aslices++], (uint8_t *)b->data + (size_t)k * b->size, sizeof(VASliceParameterBufferAV1));
            }
            if (c->codec == CODEC_HEVC) {
                unsigned n = b->num;
                if (b->size < sizeof(VASliceParameterBufferHEVC)) break;
                if (c->n_hslices + n > c->cap_hslices) {
                    unsigned cap = (c->n_hslices + n) * 2;
                    VASliceParameterBufferHEVC *ns = realloc(c->hslices, cap * sizeof *ns);
                    if (!ns) { st = VA_STATUS_ERROR_ALLOCATION_FAILED; break; }
                    c->hslices = ns; c->cap_hslices = cap;
                }
                for (unsigned k = 0; k < n; k++)
                    memcpy(&c->hslices[c->n_hslices++], (uint8_t *)b->data + (size_t)k * b->size, sizeof(VASliceParameterBufferHEVC));
            }
            if (c->codec == CODEC_H264) {
                unsigned n = b->num;
                if (b->size < sizeof(VASliceParameterBufferH264)) break;
                if (c->n_slices + n > c->cap_slices) {
                    unsigned cap = (c->n_slices + n) * 2;
                    VASliceParameterBufferH264 *ns = realloc(c->slices, cap * sizeof *ns);
                    if (!ns) { st = VA_STATUS_ERROR_ALLOCATION_FAILED; break; }
                    c->slices = ns; c->cap_slices = cap;
                }
                for (unsigned k = 0; k < n; k++)
                    memcpy(&c->slices[c->n_slices++], (uint8_t *)b->data + (size_t)k * b->size, sizeof(VASliceParameterBufferH264));
            }
            break;
        case VASliceDataBufferType:
            if (c->codec == CODEC_AV1) {
                if (av1_tile_group(c, b->data, len)) st = VA_STATUS_ERROR_ALLOCATION_FAILED;
                c->n_aslices = 0;
                c->first_seen = 1;
            } else if (c->codec == CODEC_HEVC) {
                for (unsigned k = 0; k < c->n_hslices && st == VA_STATUS_SUCCESS; k++) {
                    VASliceParameterBufferHEVC *sp = &c->hslices[k];
                    if ((size_t)sp->slice_data_offset + sp->slice_data_size > len || sp->slice_data_size < 3) continue;
                    const uint8_t *nal = (const uint8_t *)b->data + sp->slice_data_offset;
                    if (!c->first_seen) {
                        c->first_seen = 1;
                        c->first_nal = (nal[0] >> 1) & 0x3f;
                        c->first_pps = hevc_pps_id(nal, sp->slice_data_size);
                    }
                    size_t cap = sp->slice_data_size + 4096;
                    uint8_t *tmp = malloc(cap);
                    long n2 = tmp ? hevc_rewrite_slice(c, nal, sp->slice_data_size, sp, tmp, cap) : -1;
                    if (n2 < 0) { LOG("HEVC slice not rewritable"); free(tmp); st = VA_STATUS_ERROR_UNSUPPORTED_PROFILE; break; }
                    if (append_bits(c, tmp, (size_t)n2)) st = VA_STATUS_ERROR_ALLOCATION_FAILED;
                    free(tmp);
                }
                c->n_hslices = 0;
            } else if (c->codec == CODEC_H264) {
                /* each slice's NAL unit (header byte on), as Annex B */
                for (unsigned k = 0; k < c->n_slices && st == VA_STATUS_SUCCESS; k++) {
                    VASliceParameterBufferH264 *sp = &c->slices[k];
                    if ((size_t)sp->slice_data_offset + sp->slice_data_size > len || !sp->slice_data_size) continue;
                    const uint8_t *nal = (const uint8_t *)b->data + sp->slice_data_offset;
                    if (!c->first_seen) {
                        h264_first_slice(c, nal, sp->slice_data_size);
                        c->first_seen = 1;
                        c->first_l0 = sp->num_ref_idx_l0_active_minus1;
                        c->first_l1 = sp->num_ref_idx_l1_active_minus1;
                    }
                    static const uint8_t sc[4] = { 0, 0, 0, 1 };
                    if (append_bits(c, sc, 4) || append_bits(c, nal, sp->slice_data_size)) st = VA_STATUS_ERROR_ALLOCATION_FAILED;
                }
                c->n_slices = 0;
            } else if (append_bits(c, b->data, len)) st = VA_STATUS_ERROR_ALLOCATION_FAILED;
            break;
        default: /* slice parameters, probabilities: Android parses the bitstream itself */
            break;
        }
    }
    pthread_mutex_unlock(&d->lock);
    return st;
}

/* VP9: the refresh_frame_flags of a non-key frame (profile 0), read from its uncompressed header. */
static int vp9_refresh_flags(const uint8_t *b, size_t n, const VADecPictureParameterBufferVP9 *p) {
    size_t bit = 0;
#define BIT() (bit < n * 8 ? (b[bit >> 3] >> (7 - (bit & 7))) & 1 : 0); bit++
    unsigned v = 0;
    /* frame_marker(2) profile_low(1) profile_high(1) show_existing(1) frame_type(1) show_frame(1) error_resilient(1) */
    bit = 8;
    if (p->pic_fields.bits.frame_type == 0) return 0xff;
    int intra_only = 0;
    if (!p->pic_fields.bits.show_frame) { intra_only = BIT(); }
    if (!p->pic_fields.bits.error_resilient_mode) { bit += 2; }
    if (intra_only) bit += 24; /* sync code; profile 0 has no colour config here */
    for (int i = 0; i < 8; i++) { int x = BIT(); v = (v << 1) | x; }
#undef BIT
    return (int)v;
}

static VAStatus k_EndPicture(VADriverContextP ctx, VAContextID context) {
    struct driver *d = DRV(ctx);
    struct cref r;
    if (cref_lock(d, context, d->wr, &r)) return VA_STATUS_ERROR_INVALID_CONTEXT;
    struct context *c = r.c;
    VAStatus ret = VA_STATUS_SUCCESS;
    uint8_t *ps = NULL;
    size_t ps_len = 0;
    uint64_t tag = 0;
    int send = 0, hidden = 0, slot = -1, second_field = 0;
    /* AV1: the held frame, a hidden key frame the stream showed, this frame */
    struct av1_msg am[3] = { { 0 } };
    int av1 = 0;
    VASurfaceID out_id = c->target;

    pthread_mutex_lock(&d->lock);
    struct surface *s = get_surfaces(d, c->target);
    if (!s || !c->have_pic || !c->bits_len || ((c->codec == CODEC_H264 || c->codec == CODEC_HEVC) && !c->first_seen)) {
        ret = VA_STATUS_ERROR_INVALID_PARAMETER;
        goto unlock;
    }
    hidden = c->codec == CODEC_VP9 && !c->vp9.pic_fields.bits.show_frame;
    if (c->codec == CODEC_VP9 && c->vp9.pic_fields.bits.frame_type == 0) c->keyed = 1;
    if (c->codec == CODEC_H264) {
        /* a start: an IDR picture, or an I picture unless the decoder was told the stream ended */
        if (c->first_nal == 5) { c->keyed = 1; c->need_idr = 0; }
        else if (!c->need_idr && (c->first_type == 2 || c->first_type == 4)) c->keyed = 1;
        /* the PPS defaults are what a slice without its own count uses */
        if ((c->first_type == 0 || c->first_type == 1 || c->first_type == 3) && !c->first_override) {
            c->ref_l0 = c->first_l0;
            if (c->first_type == 1) c->ref_l1 = c->first_l1;
            c->ref_defaults_known = 1;
        } else if (!c->ref_defaults_known) {
            c->ref_l0 = c->first_l0; c->ref_l1 = c->first_l1;
        }
        /* the second field of a picture goes into the same surface and output */
        int field = c->h264.pic_fields.bits.field_pic_flag;
        second_field = field && c->prev_field && c->prev_target == c->target;
        c->prev_field = second_field ? 0 : field;
        c->prev_target = c->target;
        if (c->keyed) {
            uint8_t tmp[2048];
            size_t n = h264_param_sets(c, tmp, sizeof tmp);
            if (!n) { ret = VA_STATUS_ERROR_INVALID_PARAMETER; goto unlock; }
            if (n != c->sent_ps_len || memcmp(tmp, c->sent_ps, n)) {
                ps = malloc(n + c->bits_len);
                if (!ps) { ret = VA_STATUS_ERROR_ALLOCATION_FAILED; goto unlock; }
                memcpy(ps, tmp, n); memcpy(ps + n, c->bits, c->bits_len);
                ps_len = n + c->bits_len;
                memcpy(c->sent_ps, tmp, n); c->sent_ps_len = n;
            }
        }
    }
    if (c->codec == CODEC_AV1) {
        const VADecPictureParameterBufferAV1 *p = &c->av1;
        int type = p->pic_info_fields.bits.frame_type;
        if (p->profile != 0 || p->bit_depth_idx != 0) { ret = VA_STATUS_ERROR_UNSUPPORTED_PROFILE; goto unlock; }
        /* film grain: the client shows another surface (the grain is Android's to add); the
         * render target stays the reference */
        if (p->film_grain_info.film_grain_info_fields.bits.apply_grain && p->current_display_picture != VA_INVALID_SURFACE
            && p->current_display_picture != c->target) {
            struct surface *os = get_surfaces(d, p->current_display_picture);
            if (os) {
                release_picture(c, s); s->gen++; s->pending = 0; s->av1_hidden_key = 0;
                out_id = p->current_display_picture; s = os;
            }
        }
        if (type == AV1_KEY && !c->keyed) { c->keyed = 1; memset(c->dslot, 0, sizeof c->dslot); memset(c->dslot_out, 0, sizeof c->dslot_out); }
        if (c->keyed) {
            /* the held frame: this frame's slots show which pictures it replaced */
            if (c->pend.valid) {
                /* stored nowhere when the stream did not keep it (a frame nothing refers to),
                 * except before a shown key frame (VA lists no slots for it; all are free) */
                int kept = type == AV1_KEY && p->pic_info_fields.bits.show_frame;
                for (int i = 0; i < 8; i++) if (p->ref_frame_map[i] == c->pend.surf) kept = 1;
                int fr = av1_free_slots(c, p->ref_frame_map);
                if (c->pend.shown && (!kept || (type == AV1_KEY && p->pic_info_fields.bits.show_frame))) {
                    /* its picture came out already and no slot needs it: not decoded again */
                    free(c->pend.tg); c->pend.tg = NULL; c->pend.valid = 0;
                } else
                    av1_flush_pending(d, c, !kept ? 0 : fr ? 1 << lowest_bit(fr) : av1_guess_refresh(c), &am[0]);
            }
            /* a hidden key frame the stream has shown since (every stream slot holds it now) */
            for (int k = 0; k < 8; k++) {
                struct surface *hs = c->dslot[k] ? get_surfaces(d, c->dslot_out[k]) : NULL;
                if (!hs || !hs->av1_hidden_key) continue;
                int all = 1;
                for (int i = 0; i < 8; i++) if (p->ref_frame_map[i] != c->dslot[k]) all = 0;
                if (!all) continue;
                av1_show_key(d, c, k, &am[1]);
                break;
            }
            av1 = 1;
        }
    }
    if (c->codec == CODEC_HEVC) {
        /* an IRAP picture starts (IDR, CRA, BLA) */
        if (c->first_nal >= 16 && c->first_nal <= 23) c->keyed = 1;
        if (c->keyed) {
            uint8_t tmp[4096];
            size_t n = hevc_param_sets(c, tmp, sizeof tmp);
            if (!n) { ret = VA_STATUS_ERROR_INVALID_PARAMETER; goto unlock; }
            if (n != c->sent_ps_len || memcmp(tmp, c->sent_ps, n)) {
                ps = malloc(n + c->bits_len);
                if (!ps) { ret = VA_STATUS_ERROR_ALLOCATION_FAILED; goto unlock; }
                memcpy(ps, tmp, n); memcpy(ps + n, c->bits, c->bits_len);
                ps_len = n + c->bits_len;
                if (n <= sizeof c->sent_ps) { memcpy(c->sent_ps, tmp, n); c->sent_ps_len = n; }
                else c->sent_ps_len = 0;
            }
        }
    }
    if (!c->keyed) {
        /* a context opened mid-stream (a player reopening its decoder), or after an end of
         * stream: Android's decoder would fail on pictures that refer to ones it never saw, so
         * none go until a key picture; the surface shows black meanwhile */
        if (c->codec == CODEC_H264 || c->codec == CODEC_HEVC) c->sent_ps_len = 0;
        c->prev_field = 0;
        if (!second_field) { release_picture(c, s); s->gen++; s->context = context; s->pending = 0; }
        goto unlock;
    }
    send = 1;
    if (second_field) {
        /* no output of its own: the first field's surface keeps its pending picture */
        hidden = 1;
        goto unlock;
    }
    /* the surface's previous picture goes back to Android */
    release_picture(c, s);
    s->gen++;
    s->context = context;
    s->av1_hidden_key = 0;
    tag = ((uint64_t)out_id << 32) | s->gen;
    if (hidden) {
        int flags = vp9_refresh_flags(c->bits, c->bits_len, &c->vp9);
        for (int i = 0; i < 8; i++) if (flags & (1 << i)) { slot = i; break; }
        LOG("surface %#x: hidden frame, refresh %#x", c->target, flags);
    }
    s->pending = !hidden || slot >= 0;
    if (av1) {
        const VADecPictureParameterBufferAV1 *p = &c->av1;
        int type = p->pic_info_fields.bits.frame_type, all = type == AV1_SWITCH || (type == AV1_KEY && p->pic_info_fields.bits.show_frame);
        int fr = av1_hold_all ? 0 : av1_free_slots(c, p->ref_frame_map);
        send = 0;
        s->pending = 1;
        if (all || fr) {
            /* into a slot whose picture the stream no longer holds: sent now */
            int r = av1_emit(c, p, c->bits, c->bits_len, c->target, out_id, all ? 0xff : 1 << lowest_bit(fr), &am[2].b, &am[2].len, &am[2].cap);
            av1_after_emit(d, out_id, tag, r, &am[2]);
        } else {
            /* every slot holds a different live picture: held until the next frame shows which
             * one this replaced (or until the player wants it) */
            c->pend.tg = malloc(c->bits_len ? c->bits_len : 1);
            if (!c->pend.tg) { s->pending = 0; ret = VA_STATUS_ERROR_ALLOCATION_FAILED; goto unlock; }
            memcpy(c->pend.tg, c->bits, c->bits_len);
            c->pend.valid = 1; c->pend.shown = 0;
            memcpy(&c->pend.pic, &c->av1, sizeof c->pend.pic);
            c->pend.tg_len = c->bits_len;
            c->pend.surf = c->target;
            c->pend.out = out_id;
            c->pend.tag = tag;
        }
        for (int i = 0; i < 3; i++) if (am[i].b) { c->pictures++; break; }
    }
unlock:
    if (send) c->pictures++;
    pthread_mutex_unlock(&d->lock);

    flush_releases(d, c);
    av1_send(c, am, 3);
    if (send && !c->dead) {
        uint64_t hdr[2] = { hidden ? 0 : tag, 0 };
        int fail = send_msg(c->sock, M_DECODE, hdr, 16, ps ? ps : c->bits, ps ? ps_len : c->bits_len);
        if (!fail && slot >= 0) {
            /* show_existing_frame for the slot just written: frame_marker 10, profile 0, show_existing 1 */
            uint8_t show = 0x88 | slot;
            uint64_t h2[2] = { tag, 0 };
            fail = send_msg(c->sock, M_DECODE, h2, 16, &show, 1);
        }
        if (fail) c->dead = 1;
    }
    free(ps);
    /* pictures already back are taken in now (the reader may be waiting elsewhere: then later) */
    if (!c->dead && pthread_mutex_trylock(&d->rd[r.slot]) == 0) {
        drain(d, c);
        pthread_mutex_unlock(&d->rd[r.slot]);
    }
    if (c->dead && ret == VA_STATUS_SUCCESS && (send || av1)) {
        pthread_mutex_lock(&d->lock);
        s = tag ? get_surfaces(d, tag >> 32) : NULL;
        if (s) s->pending = 0;
        pthread_mutex_unlock(&d->lock);
        ret = VA_STATUS_ERROR_DECODING_ERROR;
    }
    pthread_mutex_unlock(&d->wr[r.slot]);
    return ret;
}

static VAStatus k_SyncSurface(VADriverContextP ctx, VASurfaceID id) {
    return wait_surface(DRV(ctx), id);
}

static VAStatus k_SyncSurface2(VADriverContextP ctx, VASurfaceID id, uint64_t timeout_ns) {
    (void)timeout_ns;
    return wait_surface(DRV(ctx), id);
}

static VAStatus k_QuerySurfaceStatus(VADriverContextP ctx, VASurfaceID id, VASurfaceStatus *status) {
    struct driver *d = DRV(ctx);
    pthread_mutex_lock(&d->lock);
    struct surface *s = get_surfaces(d, id);
    unsigned cid = s && s->pending ? s->context : VA_INVALID_ID;
    struct context *c = cid != VA_INVALID_ID ? get_contexts(d, cid) : NULL;
    uint32_t gen = c ? d->slot_gen[cid & ID_INDEX] : 0;
    pthread_mutex_unlock(&d->lock);
    if (!s) return VA_STATUS_ERROR_INVALID_SURFACE;
    if (c && pthread_mutex_trylock(&d->rd[cid & ID_INDEX]) == 0) {
        pthread_mutex_lock(&d->lock);
        int ok = c->used && d->slot_gen[cid & ID_INDEX] == gen;
        pthread_mutex_unlock(&d->lock);
        if (ok) drain(d, c);
        pthread_mutex_unlock(&d->rd[cid & ID_INDEX]);
    }
    pthread_mutex_lock(&d->lock);
    s = get_surfaces(d, id);
    *status = s && s->pending ? VASurfaceRendering : VASurfaceReady;
    pthread_mutex_unlock(&d->lock);
    return VA_STATUS_SUCCESS;
}

static VAStatus k_QuerySurfaceError(VADriverContextP ctx, VASurfaceID id, VAStatus err, void **info) {
    (void)ctx; (void)id; (void)err; *info = NULL;
    return VA_STATUS_ERROR_UNIMPLEMENTED;
}

static VAStatus k_QuerySurfaceAttributes(VADriverContextP ctx, VAConfigID config, VASurfaceAttrib *list, unsigned *num) {
    struct driver *d = DRV(ctx);
    pthread_mutex_lock(&d->lock);
    struct config *c = get_configs(d, config);
    pthread_mutex_unlock(&d->lock);
    if (!c) return VA_STATUS_ERROR_INVALID_CONFIG;
    VASurfaceAttrib a[6];
    unsigned n = 0;
    a[n++] = (VASurfaceAttrib){ VASurfaceAttribPixelFormat, VA_SURFACE_ATTRIB_GETTABLE | VA_SURFACE_ATTRIB_SETTABLE, { VAGenericValueTypeInteger, { .i = VA_FOURCC_NV12 } } };
    a[n++] = (VASurfaceAttrib){ VASurfaceAttribMinWidth, VA_SURFACE_ATTRIB_GETTABLE, { VAGenericValueTypeInteger, { .i = 16 } } };
    a[n++] = (VASurfaceAttrib){ VASurfaceAttribMinHeight, VA_SURFACE_ATTRIB_GETTABLE, { VAGenericValueTypeInteger, { .i = 16 } } };
    a[n++] = (VASurfaceAttrib){ VASurfaceAttribMaxWidth, VA_SURFACE_ATTRIB_GETTABLE, { VAGenericValueTypeInteger, { .i = MAX_DIM } } };
    a[n++] = (VASurfaceAttrib){ VASurfaceAttribMaxHeight, VA_SURFACE_ATTRIB_GETTABLE, { VAGenericValueTypeInteger, { .i = MAX_DIM } } };
    a[n++] = (VASurfaceAttrib){ VASurfaceAttribMemoryType, VA_SURFACE_ATTRIB_GETTABLE | VA_SURFACE_ATTRIB_SETTABLE, { VAGenericValueTypeInteger, { .i = VA_SURFACE_ATTRIB_MEM_TYPE_VA } } };
    if (!list) { *num = n; return VA_STATUS_SUCCESS; }
    if (*num < n) { *num = n; return VA_STATUS_ERROR_MAX_NUM_EXCEEDED; }
    memcpy(list, a, n * sizeof a[0]);
    *num = n;
    return VA_STATUS_SUCCESS;
}

static VAStatus k_ExportSurfaceHandle(VADriverContextP ctx, VASurfaceID id, uint32_t mem_type, uint32_t flags, void *out) {
    struct driver *d = DRV(ctx);
    if (mem_type != VA_SURFACE_ATTRIB_MEM_TYPE_DRM_PRIME_2) return VA_STATUS_ERROR_UNSUPPORTED_MEMORY_TYPE;
    VAStatus st = wait_surface(d, id);
    if (st) return st;
    pthread_mutex_lock(&d->lock);
    struct surface *s = get_surfaces(d, id);
    int fd; uint32_t fourcc, off[2], pitch[2]; uint64_t size;
    if (!s || surface_layout(d, s, &fd, &fourcc, off, pitch, &size)) { pthread_mutex_unlock(&d->lock); return s ? VA_STATUS_ERROR_OPERATION_FAILED : VA_STATUS_ERROR_INVALID_SURFACE; }
    int nfd = fcntl(fd, F_DUPFD_CLOEXEC, 0);
    unsigned w = s->width, h = s->height;
    pthread_mutex_unlock(&d->lock);
    if (nfd < 0) return VA_STATUS_ERROR_ALLOCATION_FAILED;
    VADRMPRIMESurfaceDescriptor *desc = out;
    memset(desc, 0, sizeof *desc);
    desc->fourcc = VA_FOURCC_NV12;
    desc->width = w;
    desc->height = h;
    desc->num_objects = 1;
    desc->objects[0].fd = nfd;
    desc->objects[0].size = (uint32_t)size;
    desc->objects[0].drm_format_modifier = 0; /* linear */
    if (flags & VA_EXPORT_SURFACE_SEPARATE_LAYERS) {
        desc->num_layers = 2;
        desc->layers[0] = (typeof(desc->layers[0])){ DRM_FMT_R8, 1, { 0 }, { off[0] }, { pitch[0] } };
        desc->layers[1] = (typeof(desc->layers[1])){ DRM_FMT_GR88, 1, { 0 }, { off[1] }, { pitch[1] } };
    } else {
        desc->num_layers = 1;
        desc->layers[0] = (typeof(desc->layers[0])){ DRM_FMT_NV12, 2, { 0, 0 }, { off[0], off[1] }, { pitch[0], pitch[1] } };
    }
    (void)fourcc;
    return VA_STATUS_SUCCESS;
}

/* ---- images ---- */

static VAStatus k_QueryImageFormats(VADriverContextP ctx, VAImageFormat *list, int *num) {
    (void)ctx;
    list[0] = (VAImageFormat){ .fourcc = VA_FOURCC_NV12, .byte_order = VA_LSB_FIRST, .bits_per_pixel = 12 };
    *num = 1;
    return VA_STATUS_SUCCESS;
}

static VAStatus new_image(struct driver *d, VAImageFormat *f, int w, int h, VASurfaceID derived, uint32_t pitch, uint32_t uv, uint64_t size, VAImage *out) {
    unsigned iid, bid;
    if (new_images(d, &iid)) return VA_STATUS_ERROR_ALLOCATION_FAILED;
    if (new_buffers(d, &bid)) { get_images(d, iid)->used = 0; return VA_STATUS_ERROR_ALLOCATION_FAILED; }
    struct buffer *b = get_buffers(d, bid);
    b->type = VAImageBufferType; b->size = (unsigned)size; b->num = 1; b->derived = derived; b->map_fd = -1;
    if (derived == VA_INVALID_ID) {
        b->data = calloc(1, size);
        if (!b->data) { b->used = 0; get_images(d, iid)->used = 0; return VA_STATUS_ERROR_ALLOCATION_FAILED; }
    }
    struct image *im = get_images(d, iid);
    im->derived = derived;
    VAImage *v = &im->img;
    memset(v, 0, sizeof *v);
    v->image_id = iid; v->format = *f; v->buf = bid; v->width = w; v->height = h; v->data_size = (unsigned)size;
    v->num_planes = 2; v->pitches[0] = v->pitches[1] = pitch; v->offsets[0] = 0; v->offsets[1] = uv;
    *out = *v;
    return VA_STATUS_SUCCESS;
}

static VAStatus k_CreateImage(VADriverContextP ctx, VAImageFormat *f, int w, int h, VAImage *out) {
    struct driver *d = DRV(ctx);
    if (f->fourcc != VA_FOURCC_NV12) return VA_STATUS_ERROR_INVALID_IMAGE_FORMAT;
    if (w <= 0 || h <= 0 || w > MAX_DIM || h > MAX_DIM) return VA_STATUS_ERROR_RESOLUTION_NOT_SUPPORTED;
    uint32_t pitch = (w + 63) & ~63u, rows = (h + 1) & ~1u;
    pthread_mutex_lock(&d->lock);
    VAStatus st = new_image(d, f, w, h, VA_INVALID_ID, pitch, pitch * rows, (uint64_t)pitch * rows * 3 / 2, out);
    pthread_mutex_unlock(&d->lock);
    return st;
}

static VAStatus k_DeriveImage(VADriverContextP ctx, VASurfaceID id, VAImage *out) {
    struct driver *d = DRV(ctx);
    VAStatus st = wait_surface(d, id);
    if (st) return st;
    pthread_mutex_lock(&d->lock);
    struct surface *s = get_surfaces(d, id);
    int fd; uint32_t fourcc, off[2], pitch[2]; uint64_t size;
    if (!s || surface_layout(d, s, &fd, &fourcc, off, pitch, &size)) { pthread_mutex_unlock(&d->lock); return s ? VA_STATUS_ERROR_OPERATION_FAILED : VA_STATUS_ERROR_INVALID_SURFACE; }
    /* a surface with no picture of its own has none to map (FFmpeg then copies with vaGetImage;
     * writing into a surface is not supported: Android decodes into them) */
    if (s->fd < 0) { pthread_mutex_unlock(&d->lock); return VA_STATUS_ERROR_OPERATION_FAILED; }
    VAImageFormat f = { .fourcc = VA_FOURCC_NV12, .byte_order = VA_LSB_FIRST, .bits_per_pixel = 12 };
    st = new_image(d, &f, s->width, s->height, id, pitch[0], off[1], size, out);
    pthread_mutex_unlock(&d->lock);
    return st;
}

static VAStatus k_DestroyImage(VADriverContextP ctx, VAImageID id) {
    struct driver *d = DRV(ctx);
    pthread_mutex_lock(&d->lock);
    struct image *im = get_images(d, id);
    if (im) {
        struct buffer *b = get_buffers(d, im->img.buf);
        if (b) { unmap_derived(b); free(b->data); b->used = 0; }
        im->used = 0;
    }
    pthread_mutex_unlock(&d->lock);
    return im ? VA_STATUS_SUCCESS : VA_STATUS_ERROR_INVALID_IMAGE;
}

static VAStatus k_SetImagePalette(VADriverContextP ctx, VAImageID id, unsigned char *p) {
    (void)ctx; (void)id; (void)p;
    return VA_STATUS_ERROR_UNIMPLEMENTED;
}

static VAStatus k_GetImage(VADriverContextP ctx, VASurfaceID id, int x, int y, unsigned w, unsigned h, VAImageID image) {
    struct driver *d = DRV(ctx);
    VAStatus st = wait_surface(d, id);
    if (st) return st;
    pthread_mutex_lock(&d->lock);
    struct surface *s = get_surfaces(d, id);
    struct image *im = get_images(d, image);
    struct buffer *b = im ? get_buffers(d, im->img.buf) : NULL;
    int fd; uint32_t fourcc, off[2], pitch[2]; uint64_t size;
    if (!s) st = VA_STATUS_ERROR_INVALID_SURFACE;
    else if (!im || !b || !b->data) st = VA_STATUS_ERROR_INVALID_IMAGE;
    else if (x < 0 || y < 0 || x + w > im->img.width || y + h > im->img.height || x + w > s->width || y + h > s->height) st = VA_STATUS_ERROR_INVALID_PARAMETER;
    else if (surface_layout(d, s, &fd, &fourcc, off, pitch, &size)) st = VA_STATUS_ERROR_OPERATION_FAILED;
    else {
        uint8_t *m = mmap(NULL, size, PROT_READ, MAP_SHARED, fd, 0);
        if (m == MAP_FAILED) st = VA_STATUS_ERROR_OPERATION_FAILED;
        else {
            struct dma_buf_sync sy = { DMA_BUF_SYNC_START | DMA_BUF_SYNC_READ };
            ioctl(fd, DMA_BUF_IOCTL_SYNC, &sy);
            uint8_t *dst = b->data;
            for (unsigned r = 0; r < h; r++) {
                size_t so = off[0] + (size_t)(y + r) * pitch[0] + x;
                if (so + w <= size) memcpy(dst + im->img.offsets[0] + (size_t)(y + r) * im->img.pitches[0] + x, m + so, w);
            }
            for (unsigned r = 0; r < (h + 1) / 2; r++) {
                size_t so = off[1] + (size_t)(y / 2 + r) * pitch[1] + (x & ~1);
                size_t n = (w + 1) & ~1u;
                if (so + n <= size) memcpy(dst + im->img.offsets[1] + (size_t)(y / 2 + r) * im->img.pitches[1] + (x & ~1), m + so, n);
            }
            sy.flags = DMA_BUF_SYNC_END | DMA_BUF_SYNC_READ;
            ioctl(fd, DMA_BUF_IOCTL_SYNC, &sy);
            munmap(m, size);
        }
    }
    pthread_mutex_unlock(&d->lock);
    return st;
}

static VAStatus k_PutImage(VADriverContextP ctx, VASurfaceID s, VAImageID i, int sx, int sy, unsigned sw, unsigned sh, int dx, int dy, unsigned dw, unsigned dh) {
    (void)ctx; (void)s; (void)i; (void)sx; (void)sy; (void)sw; (void)sh; (void)dx; (void)dy; (void)dw; (void)dh;
    return VA_STATUS_ERROR_UNIMPLEMENTED;
}

/* ---- the rest: not supported ---- */

static VAStatus k_PutSurface(VADriverContextP ctx, VASurfaceID s, void *draw, short a, short b, unsigned short c, unsigned short d2, short e, short f, unsigned short g, unsigned short h, VARectangle *cl, unsigned ncl, unsigned flags) {
    (void)ctx; (void)s; (void)draw; (void)a; (void)b; (void)c; (void)d2; (void)e; (void)f; (void)g; (void)h; (void)cl; (void)ncl; (void)flags;
    return VA_STATUS_ERROR_UNIMPLEMENTED;
}
static VAStatus k_QuerySubpictureFormats(VADriverContextP ctx, VAImageFormat *l, unsigned *flags, unsigned *num) {
    (void)ctx; (void)l; (void)flags; *num = 0; return VA_STATUS_SUCCESS;
}
static VAStatus k_CreateSubpicture(VADriverContextP ctx, VAImageID i, VASubpictureID *s) { (void)ctx; (void)i; (void)s; return VA_STATUS_ERROR_UNIMPLEMENTED; }
static VAStatus k_DestroySubpicture(VADriverContextP ctx, VASubpictureID s) { (void)ctx; (void)s; return VA_STATUS_ERROR_UNIMPLEMENTED; }
static VAStatus k_SetSubpictureImage(VADriverContextP ctx, VASubpictureID s, VAImageID i) { (void)ctx; (void)s; (void)i; return VA_STATUS_ERROR_UNIMPLEMENTED; }
static VAStatus k_SetSubpictureChromakey(VADriverContextP ctx, VASubpictureID s, unsigned a, unsigned b, unsigned c) { (void)ctx; (void)s; (void)a; (void)b; (void)c; return VA_STATUS_ERROR_UNIMPLEMENTED; }
static VAStatus k_SetSubpictureGlobalAlpha(VADriverContextP ctx, VASubpictureID s, float a) { (void)ctx; (void)s; (void)a; return VA_STATUS_ERROR_UNIMPLEMENTED; }
static VAStatus k_AssociateSubpicture(VADriverContextP ctx, VASubpictureID s, VASurfaceID *l, int n, short a, short b, unsigned short c, unsigned short e, short f, short g, unsigned short h, unsigned short i, unsigned flags) {
    (void)ctx; (void)s; (void)l; (void)n; (void)a; (void)b; (void)c; (void)e; (void)f; (void)g; (void)h; (void)i; (void)flags; return VA_STATUS_ERROR_UNIMPLEMENTED;
}
static VAStatus k_DeassociateSubpicture(VADriverContextP ctx, VASubpictureID s, VASurfaceID *l, int n) { (void)ctx; (void)s; (void)l; (void)n; return VA_STATUS_ERROR_UNIMPLEMENTED; }
static VAStatus k_QueryDisplayAttributes(VADriverContextP ctx, VADisplayAttribute *l, int *n) { (void)ctx; (void)l; *n = 0; return VA_STATUS_SUCCESS; }
static VAStatus k_GetDisplayAttributes(VADriverContextP ctx, VADisplayAttribute *l, int n) { (void)ctx; (void)l; (void)n; return VA_STATUS_ERROR_UNIMPLEMENTED; }
static VAStatus k_SetDisplayAttributes(VADriverContextP ctx, VADisplayAttribute *l, int n) { (void)ctx; (void)l; (void)n; return VA_STATUS_ERROR_UNIMPLEMENTED; }

VAStatus __vaDriverInit_1_0(VADriverContextP ctx);
__attribute__((visibility("default"))) VAStatus __vaDriverInit_1_0(VADriverContextP ctx) {
    debug = getenv("KESTREL_VA_DEBUG") != NULL;
    av1_hold_all = getenv("KESTREL_VA_AV1_HOLD") != NULL;
    struct driver *d = calloc(1, sizeof *d);
    if (!d) return VA_STATUS_ERROR_ALLOCATION_FAILED;
    pthread_mutex_init(&d->lock, NULL);
    for (unsigned i = 0; i < MAX_CONTEXTS; i++) { pthread_mutex_init(&d->rd[i], NULL); pthread_mutex_init(&d->wr[i], NULL); }
    const char *v = getenv("KESTREL_VIDEO_SOCKET");
    snprintf(d->video_path, sizeof d->video_path, "%s", v && *v ? v : "/run/kestrel/kestrel-video");
    const char *a = getenv("KESTREL_ALLOC_SOCKET");
    snprintf(d->alloc_path, sizeof d->alloc_path, "%s", a && *a ? a : "/run/kestrel/kestrel-alloc");
    if (access(d->video_path, F_OK) != 0) {
        LOG("no video service at %s", d->video_path);
        free(d);
        return VA_STATUS_ERROR_HW_BUSY;
    }
    ctx->pDriverData = d;
    ctx->version_major = VA_MAJOR_VERSION;
    ctx->version_minor = VA_MINOR_VERSION;
    ctx->max_profiles = N_PROFILES;
    ctx->max_entrypoints = 1;
    ctx->max_attributes = 4;
    ctx->max_image_formats = 1;
    ctx->max_subpic_formats = 1;
    ctx->max_display_attributes = 1;
    ctx->str_vendor = "Kestrel MediaCodec video bridge 1.0";

    struct VADriverVTable *t = ctx->vtable;
    t->vaTerminate = k_Terminate;
    t->vaQueryConfigProfiles = k_QueryConfigProfiles;
    t->vaQueryConfigEntrypoints = k_QueryConfigEntrypoints;
    t->vaGetConfigAttributes = k_GetConfigAttributes;
    t->vaCreateConfig = k_CreateConfig;
    t->vaDestroyConfig = k_DestroyConfig;
    t->vaQueryConfigAttributes = k_QueryConfigAttributes;
    t->vaCreateSurfaces = k_CreateSurfaces;
    t->vaCreateSurfaces2 = k_CreateSurfaces2;
    t->vaDestroySurfaces = k_DestroySurfaces;
    t->vaCreateContext = k_CreateContext;
    t->vaDestroyContext = k_DestroyContext;
    t->vaCreateBuffer = k_CreateBuffer;
    t->vaBufferSetNumElements = k_BufferSetNumElements;
    t->vaMapBuffer = k_MapBuffer;
    t->vaUnmapBuffer = k_UnmapBuffer;
    t->vaDestroyBuffer = k_DestroyBuffer;
    t->vaBufferInfo = k_BufferInfo;
    t->vaBeginPicture = k_BeginPicture;
    t->vaRenderPicture = k_RenderPicture;
    t->vaEndPicture = k_EndPicture;
    t->vaSyncSurface = k_SyncSurface;
    t->vaSyncSurface2 = k_SyncSurface2;
    t->vaQuerySurfaceStatus = k_QuerySurfaceStatus;
    t->vaQuerySurfaceError = k_QuerySurfaceError;
    t->vaQuerySurfaceAttributes = k_QuerySurfaceAttributes;
    t->vaExportSurfaceHandle = k_ExportSurfaceHandle;
    t->vaPutSurface = k_PutSurface;
    t->vaQueryImageFormats = k_QueryImageFormats;
    t->vaCreateImage = k_CreateImage;
    t->vaDeriveImage = k_DeriveImage;
    t->vaDestroyImage = k_DestroyImage;
    t->vaSetImagePalette = k_SetImagePalette;
    t->vaGetImage = k_GetImage;
    t->vaPutImage = k_PutImage;
    t->vaQuerySubpictureFormats = k_QuerySubpictureFormats;
    t->vaCreateSubpicture = k_CreateSubpicture;
    t->vaDestroySubpicture = k_DestroySubpicture;
    t->vaSetSubpictureImage = k_SetSubpictureImage;
    t->vaSetSubpictureChromakey = k_SetSubpictureChromakey;
    t->vaSetSubpictureGlobalAlpha = k_SetSubpictureGlobalAlpha;
    t->vaAssociateSubpicture = k_AssociateSubpicture;
    t->vaDeassociateSubpicture = k_DeassociateSubpicture;
    t->vaQueryDisplayAttributes = k_QueryDisplayAttributes;
    t->vaGetDisplayAttributes = k_GetDisplayAttributes;
    t->vaSetDisplayAttributes = k_SetDisplayAttributes;
    LOG("ready (%s)", d->video_path);
    return VA_STATUS_SUCCESS;
}
