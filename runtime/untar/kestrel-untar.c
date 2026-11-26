// kestrel-untar: extracts a tar stream (stdin) into the current root, for the installer.
//
// It runs as guest root under Burrow inside the new root filesystem, so the calls that Android
// would refuse or lose are emulated exactly as at run time: fchownat records the owner in the
// owner store (user.kestrel.own), linkat makes Burrow's hard-link chains, fchmodat keeps set-id
// bits. Static, no libc beyond syscall wrappers, so it runs before the rootfs has any libraries.
//
//   zstd -dc chunks... | kestrel-untar [--progress] [-C DIR]
//
// Formats: ustar, GNU long names/links (L, K), pax extended headers (x: path, linkpath, size,
// uid, gid, mtime; g ignored). Types: files, hard links, symlinks, directories, FIFOs; device
// nodes are skipped (Android forbids mknod; /dev comes from the host). Paths are relative to /;
// entries with ".." components are refused. Directory owners/modes/times are applied at the end,
// deepest first, so read-only directories can still be filled. Exit status 0 on success.
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <unistd.h>

#define BLOCK 512

static unsigned char inbuf[1 << 20];
static size_t inpos, inlen;
static unsigned long long total_in;
static int progress;

static void report(size_t k) {
    if (progress && (total_in & ((64u << 20) - 1)) < k) fprintf(stdout, "progress %llu\n", total_in), fflush(stdout);
}

static int fill(void) {
    if (inpos < inlen) return 1;
    ssize_t n;
    do n = read(0, inbuf, sizeof inbuf); while (n < 0 && errno == EINTR);
    if (n <= 0) return 0;
    inpos = 0, inlen = (size_t) n;
    return 1;
}

// Reads exactly n bytes into dst (or discards them when dst is NULL); 0 at end of input.
static int get(void *dst, size_t n) {
    unsigned char *d = dst;
    while (n) {
        if (!fill()) return 0;
        size_t k = inlen - inpos < n ? inlen - inpos : n;
        if (d) memcpy(d, inbuf + inpos, k), d += k;
        inpos += k, n -= k, total_in += k;
        report(k);
    }
    return 1;
}

static unsigned long long num(const char *f, size_t len) {
    if ((unsigned char) f[0] & 0x80) { // base-256
        unsigned long long v = (unsigned char) f[0] & 0x7f;
        for (size_t i = 1; i < len; i++) v = (v << 8) | (unsigned char) f[i];
        return v;
    }
    unsigned long long v = 0;
    size_t i = 0;
    while (i < len && (f[i] == ' ' || f[i] == 0)) i++;
    for (; i < len && f[i] >= '0' && f[i] <= '7'; i++) v = v * 8 + (unsigned) (f[i] - '0');
    return v;
}

static int bad_path(const char *p) {
    for (const char *s = p; *s;) {
        const char *e = strchr(s, '/');
        size_t n = e ? (size_t) (e - s) : strlen(s);
        if (n == 2 && s[0] == '.' && s[1] == '.') return 1;
        if (!e) break;
        s = e + 1;
    }
    return 0;
}

// "./usr/bin/" -> "usr/bin" (relative to the guest root, which is our cwd "/")
static void clean(char *p) {
    char *s = p;
    while (*s == '/' || (s[0] == '.' && s[1] == '/')) s += *s == '/' ? 1 : 2;
    memmove(p, s, strlen(s) + 1);
    size_t n = strlen(p);
    while (n > 1 && p[n - 1] == '/') p[--n] = 0;
}

struct dirfix { char *path; unsigned mode; unsigned uid, gid; long long mtime; };
static struct dirfix *dirs;
static size_t ndirs, capdirs;

static void meta(const char *path, unsigned mode, unsigned uid, unsigned gid, long long mtime, int symlink) {
    // owner first: chown clears set-id bits
    if (fchownat(AT_FDCWD, path, uid, gid, AT_SYMLINK_NOFOLLOW) && errno != ENOENT)
        fprintf(stderr, "kestrel-untar: chown %s: %s\n", path, strerror(errno));
    if (!symlink && fchmodat(AT_FDCWD, path, mode & 07777, 0))
        fprintf(stderr, "kestrel-untar: chmod %s: %s\n", path, strerror(errno));
    struct timespec ts[2] = {{mtime, 0}, {mtime, 0}};
    utimensat(AT_FDCWD, path, ts, AT_SYMLINK_NOFOLLOW);
}

// True when a directory on the way to `path` is a symlink: the entry would land wherever the
// link points (outside the root, or over another file). Archives that need this are refused.
static int parent_through_symlink(const char *path) {
    char buf[4096];
    snprintf(buf, sizeof buf, "%s", path);
    for (char *s = strchr(buf, '/'); s; s = strchr(s + 1, '/')) {
        *s = 0;
        struct stat st;
        int link = !lstat(buf, &st) && S_ISLNK(st.st_mode);
        *s = '/';
        if (link) return 1;
    }
    return 0;
}

static int mkparents(char *path) {
    for (char *s = strchr(path, '/'); s; s = strchr(s + 1, '/')) {
        *s = 0;
        if (mkdir(path, 0755) && errno != EEXIST) { *s = '/'; return -1; }
        *s = '/';
    }
    return 0;
}

static int cmp_depth(const void *a, const void *b) {
    const struct dirfix *x = a, *y = b;
    size_t lx = strlen(x->path), ly = strlen(y->path);
    return lx < ly ? 1 : lx > ly ? -1 : 0;
}

// pax "len key=value\n" records
static void pax(char *rec, size_t n, char **path, char **link, unsigned long long *size, int *has_size, unsigned *uid, unsigned *gid, long long *mtime) {
    size_t i = 0;
    while (i < n) {
        char *end;
        unsigned long len = strtoul(rec + i, &end, 10);
        if (!len || i + len > n || *end != ' ') break;
        char *kv = end + 1, *last = rec + i + len - 1; // last is '\n'
        *last = 0;
        char *eq = strchr(kv, '=');
        if (eq) {
            *eq = 0;
            char *v = eq + 1;
            if (!strcmp(kv, "path")) free(*path), *path = strdup(v);
            else if (!strcmp(kv, "linkpath")) free(*link), *link = strdup(v);
            else if (!strcmp(kv, "size")) *size = strtoull(v, 0, 10), *has_size = 1;
            else if (!strcmp(kv, "uid")) *uid = (unsigned) strtoul(v, 0, 10);
            else if (!strcmp(kv, "gid")) *gid = (unsigned) strtoul(v, 0, 10);
            else if (!strcmp(kv, "mtime")) *mtime = strtoll(v, 0, 10);
        }
        i += len;
    }
}

#define MAX_META (1 << 20) // pax and GNU long-name records
static char *read_data(unsigned long long size) {
    if (size > MAX_META) { fprintf(stderr, "kestrel-untar: %llu-byte metadata record refused\n", size); return 0; }
    char *b = malloc(size + 1);
    if (!b || !get(b, size) || !get(0, (BLOCK - size % BLOCK) % BLOCK)) { free(b); return 0; }
    b[size] = 0;
    return b;
}

int main(int argc, char **argv) {
    const char *root = "/";
    for (int i = 1; i < argc; i++) {
        if (!strcmp(argv[i], "--progress")) progress = 1;
        else if (!strcmp(argv[i], "-C") && i + 1 < argc) root = argv[++i];
    }
    if (chdir(root)) { fprintf(stderr, "kestrel-untar: %s: %s\n", root, strerror(errno)); return 2; }
    umask(0);
    char *long_name = 0, *long_link = 0, *pax_path = 0, *pax_link = 0;
    unsigned long long pax_size = 0;
    int pax_has_size = 0, zeros = 0, errors = 0, ended = 0;
    unsigned pax_uid = (unsigned) -1, pax_gid = (unsigned) -1;
    long long pax_mtime = -1;
    unsigned long entries = 0;
    unsigned char h[BLOCK];
    for (;;) {
        if (!get(h, BLOCK)) break;
        int empty = 1;
        for (int i = 0; i < BLOCK; i++) if (h[i]) { empty = 0; break; }
        if (empty) { if (++zeros == 2) { ended = 1; break; } continue; }
        zeros = 0;
        unsigned sum = 0;
        for (int i = 0; i < BLOCK; i++) sum += (i >= 148 && i < 156) ? ' ' : h[i];
        if (sum != num((char *) h + 148, 8)) { fprintf(stderr, "kestrel-untar: bad header checksum\n"); return 3; }
        char type = (char) h[156];
        unsigned long long size = num((char *) h + 124, 12);
        if (type == 'L' || type == 'K' || type == 'x' || type == 'g') {
            char *d = read_data(size);
            if (!d) { fprintf(stderr, "kestrel-untar: truncated\n"); return 3; }
            if (type == 'L') free(long_name), long_name = d;
            else if (type == 'K') free(long_link), long_link = d;
            else { if (type == 'x') pax(d, size, &pax_path, &pax_link, &pax_size, &pax_has_size, &pax_uid, &pax_gid, &pax_mtime); free(d); }
            continue;
        }
        char name[4096], link[4096];
        int nl, ll;
        if (pax_path) nl = snprintf(name, sizeof name, "%s", pax_path);
        else if (long_name) nl = snprintf(name, sizeof name, "%s", long_name);
        else if (h[345]) nl = snprintf(name, sizeof name, "%.155s/%.100s", (char *) h + 345, (char *) h);
        else nl = snprintf(name, sizeof name, "%.100s", (char *) h);
        if (pax_link) ll = snprintf(link, sizeof link, "%s", pax_link);
        else if (long_link) ll = snprintf(link, sizeof link, "%s", long_link);
        else ll = snprintf(link, sizeof link, "%.100s", (char *) h + 157);
        if (nl < 0 || nl >= (int) sizeof name || ll < 0 || ll >= (int) sizeof link) {
            fprintf(stderr, "kestrel-untar: name too long\n");
            return 3;
        }
        if (pax_has_size) size = pax_size;
        unsigned mode = (unsigned) num((char *) h + 100, 8);
        unsigned uid = pax_uid != (unsigned) -1 ? pax_uid : (unsigned) num((char *) h + 108, 8);
        unsigned gid = pax_gid != (unsigned) -1 ? pax_gid : (unsigned) num((char *) h + 116, 8);
        long long mtime = pax_mtime >= 0 ? pax_mtime : (long long) num((char *) h + 136, 12);
        free(long_name), free(long_link), free(pax_path), free(pax_link);
        long_name = long_link = pax_path = pax_link = 0;
        pax_has_size = 0, pax_uid = pax_gid = (unsigned) -1, pax_mtime = -1;
        unsigned long long pad = (BLOCK - size % BLOCK) % BLOCK;

        clean(name);
        if (!*name || !strcmp(name, ".")) {
            // the root itself: its owner and mode are applied at the end with the other directories
            if (type == '5') {
                if (ndirs == capdirs) capdirs = capdirs ? capdirs * 2 : 1024, dirs = realloc(dirs, capdirs * sizeof *dirs);
                dirs[ndirs++] = (struct dirfix){strdup("."), mode, uid, gid, mtime};
            }
            get(0, size + pad);
            continue;
        }
        if (bad_path(name) || (type == '1' && bad_path(link)) || parent_through_symlink(name) || (type == '1' && parent_through_symlink(link))) {
            fprintf(stderr, "kestrel-untar: refusing %s\n", name);
            get(0, size + pad), errors++;
            continue;
        }
        mkparents(name);
        entries++;
        switch (type) {
        case '0': case '\0': case '7': {
            unlink(name);
            int fd = open(name, O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW | O_CLOEXEC, 0600);
            if (fd < 0) { fprintf(stderr, "kestrel-untar: %s: %s\n", name, strerror(errno)); get(0, size + pad); errors++; break; }
            unsigned long long left = size;
            while (left) {
                if (!fill()) { fprintf(stderr, "kestrel-untar: truncated in %s\n", name); return 3; }
                size_t k = inlen - inpos < left ? inlen - inpos : left;
                for (size_t off = 0; off < k;) {
                    ssize_t w = write(fd, inbuf + inpos + off, k - off);
                    if (w < 0) { if (errno == EINTR) continue; fprintf(stderr, "kestrel-untar: write %s: %s\n", name, strerror(errno)); return 4; }
                    off += (size_t) w;
                }
                inpos += k, left -= k, total_in += k;
                report(k);
            }
            close(fd);
            get(0, pad);
            meta(name, mode, uid, gid, mtime, 0);
            break;
        }
        case '1': {
            clean(link);
            unlink(name);
            if (linkat(AT_FDCWD, link, AT_FDCWD, name, 0)) { fprintf(stderr, "kestrel-untar: link %s -> %s: %s\n", name, link, strerror(errno)); errors++; }
            get(0, size + pad);
            break;
        }
        case '2':
            unlink(name);
            if (symlink(link, name)) { fprintf(stderr, "kestrel-untar: symlink %s: %s\n", name, strerror(errno)); errors++; }
            else meta(name, mode, uid, gid, mtime, 1);
            get(0, size + pad);
            break;
        case '5': {
            struct stat ds;
            if (mkdir(name, 0700) && errno != EEXIST) { fprintf(stderr, "kestrel-untar: mkdir %s: %s\n", name, strerror(errno)); errors++; }
            // already there: only a real directory (a symlink there would have chmod follow it)
            else if (lstat(name, &ds) || !S_ISDIR(ds.st_mode)) { fprintf(stderr, "kestrel-untar: %s exists and is not a directory\n", name); errors++; }
            else {
                chmod(name, 0700); // stay writable until the end
                if (ndirs == capdirs) capdirs = capdirs ? capdirs * 2 : 1024, dirs = realloc(dirs, capdirs * sizeof *dirs);
                dirs[ndirs++] = (struct dirfix){strdup(name), mode, uid, gid, mtime};
            }
            get(0, size + pad);
            break;
        }
        case '6':
            unlink(name);
            if (mkfifo(name, 0600)) errors++;
            else meta(name, mode, uid, gid, mtime, 0);
            get(0, size + pad);
            break;
        case '3': case '4': // devices: the runtime provides /dev
            get(0, size + pad);
            break;
        default: // e.g. 'S' (old GNU sparse): skipping it would lose a file silently
            fprintf(stderr, "kestrel-untar: %s: unsupported entry type '%c'\n", name, type);
            errors++;
            get(0, size + pad);
            break;
        }
    }
    // a stream cut at a block boundary looks complete otherwise
    if (!ended) { fprintf(stderr, "kestrel-untar: the archive ends without its end marker (cut short?)\n"); errors++; }
    qsort(dirs, ndirs, sizeof *dirs, cmp_depth);
    for (size_t i = 0; i < ndirs; i++) meta(dirs[i].path, dirs[i].mode, dirs[i].uid, dirs[i].gid, dirs[i].mtime, 0);
    fprintf(stdout, "done %lu entries %llu bytes %d errors\n", entries, total_in, errors);
    return errors ? 1 : 0;
}
