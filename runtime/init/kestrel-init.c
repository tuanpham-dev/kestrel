// kestrel-init: the first process of a Kestrel guest session.
//
// Starts the services described in /etc/kestrel/services/ and then the desktop user's
// ~/.config/kestrel/services/, each set in name order; restarts the ones that exit (backoff
// 1 s, doubling to 30 s; gives up after 5 failures within 60 s); reaps every orphaned process;
// on SIGTERM or SIGINT stops the services one at a time in reverse start order (SIGTERM to the
// service's process group, SIGKILL after 3 s) and exits. SIGHUP and SIGPIPE are ignored.
//
// Kestrel's guest tools come from the app, mounted read-only at /opt/kestrel/tools (the bundle of
// tools/build-guest-tools.sh). Its services/ are the base set; a system's own /etc/kestrel/services
// entry is added when the bundle has none of that name, or replaces the bundle's when the name is
// listed in the bundle's services/OVERRIDABLE. Environment files are read from the bundle's etc/
// first, then /etc/kestrel. Without the bundle, /etc/kestrel is all there is.
//
// A service file is "key=value" lines:
//   exec=COMMAND ARGS...      run through /bin/sh -c (required)
//   user=root|desktop         default desktop (from /etc/kestrel/desktop-user, uid default 70000)
//   restart=always|no         default always
//   wait=PATH                 start the next service only once PATH exists (a socket), at most 10 s
//   env=NAME=VALUE            extra environment (repeatable)
//   desktop=NAME[,NAME...]    only when the session's desktop is one of these (default: always);
//                             NAME+shell: that desktop, and only with the Touch shell on
//   shell=on|off              only when the Touch shell is on (or off) for this session (default: always)
//   stop_timeout=SECONDS      SIGKILL this long after SIGTERM at stop (default 3, at most 120)
// The desktop is the first word of /etc/kestrel/desktop (xfce, plasma, gnome; default xfce;
// none, which starts no desktop services, when the chosen one's start program is missing). The old values plasma-apps, gnome-apps and
// touch mean plasma, gnome and xfce with the Touch shell on; KESTREL_TOUCH_SHELL=on is the switch.
// Its /etc/kestrel/environment.NAME, if any, is loaded after /etc/kestrel/environment. For the
// names the bundle's environment files set, the bundle wins over the system's; the system's own
// overrides go in /etc/kestrel/environment.local, loaded last.
// $XDG_RUNTIME_DIR in wait= is the session's runtime directory.
//
// Environment: services do not inherit kestrel-init's environment. They get PATH, LANG and the
// LC_* / TZ / TERM values kestrel-init was started with, then /etc/kestrel/environment
// (NAME=VALUE lines), then their own env= lines. Desktop services also get HOME, USER,
// LOGNAME, SHELL, XDG_RUNTIME_DIR=/run/user/<uid> and DBUS_SESSION_BUS_ADDRESS.
// The runtime directory itself is /run/kestrel (the app binds its socket directory there);
// /run/user/<uid> is a symlink to it.
// Logs: kestrel-init's on stderr; each service's in /var/log/kestrel/<name>.log (moved to
// <name>.log.1 when larger than 1 MB at start).
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <grp.h>
#include <pwd.h>
#include <signal.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#define MAXSVC 64
#define MAXENV 32
#define MAXBASE 128
#define DEFAULT_PATH "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
#define RUNDIR "/run/kestrel"
#define TOOLS "/opt/kestrel/tools"

struct svc {
    char name[96];
    char exec[1024];
    int desktop, restart;
    int shell;            // -1 any, 0 only with the Touch shell off, 1 only with it on
    int stop_timeout;     // seconds
    char wait[256];
    char *env[MAXENV];
    int nenv;
    pid_t pid;            // running leader, 0 if not running
    double fails[5];      // times of the last failures
    int nfails;
    double backoff;       // seconds before the next restart
    double restart_at;    // when to restart, 0 if not scheduled
    double started;       // when it last started (a long run resets the backoff)
    int dead;
    int held;             // a shell=off service kept back while the Touch shell runs: started if the shell keeps failing
};

static struct svc svcs[MAXSVC];
static int nsvc;
static uid_t duid = 70000;
static gid_t dgid = 70000;
static char dhome[256] = "/home/kestrel", duser[64] = "kestrel", xdg[64];
static char *base_env[MAXBASE];
static int nbase;

static double now(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec + t.tv_nsec / 1e9; }

static void logf_(const char *fmt, ...) {
    char t[32];
    time_t w = time(0);
    strftime(t, sizeof t, "%H:%M:%S", localtime(&w));
    fprintf(stderr, "kestrel-init %s ", t);
    va_list ap;
    va_start(ap, fmt);
    vfprintf(stderr, fmt, ap);
    va_end(ap);
    fputc('\n', stderr);
}

static char *trim(char *s) {
    while (*s == ' ' || *s == '\t') s++;
    char *e = s + strlen(s);
    while (e > s && (e[-1] == '\n' || e[-1] == '\r' || e[-1] == ' ' || e[-1] == '\t')) *--e = 0;
    return s;
}

// NAME=VALUE replaces an earlier NAME; -NAME removes it.
static void add_base(const char *kv) {
    int remove = kv[0] == '-';
    const char *k = remove ? kv + 1 : kv;
    size_t n = strcspn(k, "=");
    for (int i = 0; i < nbase; i++)
        if (!strncmp(base_env[i], k, n) && base_env[i][n] == '=') {
            free(base_env[i]);
            base_env[i] = base_env[--nbase];
            break;
        }
    if (!remove && nbase < MAXBASE) base_env[nbase++] = strdup(kv);
}

// The names the bundle's environment files set (or remove): the system's files leave them alone.
static char *bundle_keys[MAXBASE * 2];
static int nbundle_keys;

static int bundle_sets(const char *kv) {
    if (*kv == '-') kv++;
    size_t n = strcspn(kv, "=");
    for (int i = 0; i < nbundle_keys; i++)
        if (!strncmp(bundle_keys[i], kv, n) && bundle_keys[i][n] == 0) return 1;
    return 0;
}

// @kind: 0 a system file (skips the names the bundle sets), 1 a bundle file (records its names),
// 2 /etc/kestrel/environment.local (the system's own overrides, whatever the bundle sets).
static void load_env_file(const char *path, int kind) {
    FILE *f = fopen(path, "r");
    if (!f) return;
    char line[1024];
    while (fgets(line, sizeof line, f)) {
        char *l = trim(line);
        if (!*l || *l == '#' || !(strchr(l, '=') || *l == '-')) continue;
        if (kind == 0 && bundle_sets(l)) continue;
        if (kind == 1 && !bundle_sets(l) && nbundle_keys < MAXBASE * 2) {
            const char *k = *l == '-' ? l + 1 : l;
            bundle_keys[nbundle_keys++] = strndup(k, strcspn(k, "="));
        }
        add_base(l);
    }
    fclose(f);
}

// The bundle's etc/NAME first, then the system's /etc/kestrel/NAME: the bundle's values win for the
// names it sets; the system's file is for the rest (its overrides go in environment.local).
static void load_env_named(const char *name) {
    char p[160];
    snprintf(p, sizeof p, TOOLS "/etc/%s", name);
    load_env_file(p, 1);
    snprintf(p, sizeof p, "/etc/kestrel/%s", name);
    load_env_file(p, 0);
}

static char desktop_name[32] = "xfce";
static int shell_on;      // the Touch shell runs this session (KESTREL_TOUCH_SHELL, or a legacy desktop value)

// Runs the desktop installer's check helper: 1 when desktop NAME (xfce, plasma, gnome, touch) is installed,
// 0 when not, -1 when the helper is missing.
static int desktop_installed(const char *name) {
    const char *helper = access(TOOLS "/libexec/kestrel-desktopd", X_OK) == 0 ? TOOLS "/libexec/kestrel-desktopd"
                       : access("/usr/libexec/kestrel/kestrel-desktopd", X_OK) == 0 ? "/usr/libexec/kestrel/kestrel-desktopd" : 0;
    if (!helper) return -1;
    pid_t p = fork();
    if (p < 0) return -1;
    if (p == 0) {
        int nul = open("/dev/null", O_RDWR);
        if (nul >= 0) dup2(nul, 1), dup2(nul, 2);
        // XFCE counts as installed by what the session starts: the panel and the desktop only with the shell off
        setenv("KESTREL_TOUCH_SHELL", shell_on ? "on" : "off", 1);
        execl(helper, helper, "check", name, (char *) 0);
        _exit(127);
    }
    int status;
    if (waitpid(p, &status, 0) < 0) return -1;
    return WIFEXITED(status) && WEXITSTATUS(status) == 0;
}

static void load_desktop_name(void) {
    FILE *f = fopen("/etc/kestrel/desktop", "r");
    char n[32];
    if (f) {
        if (fscanf(f, "%31s", n) == 1 && strspn(n, "abcdefghijklmnopqrstuvwxyz0123456789-") == strlen(n)) strcpy(desktop_name, n);
        fclose(f);
    }
    // the app starts this session on XFCE whatever the system's choice (a software session of a Plasma that needs the GPU);
    // the file stays as it is, so the next session follows it again. Only this init reads it: a system with no tools
    // bundle (the app then starts the system's own, older kestrel-init) cannot be told, and that start has no GPU
    // guard; the app's tools bundle is mounted in every start of a current build, so it is the old-image case only
    const char *ov = getenv("KESTREL_DESKTOP");
    if (ov && !strcmp(ov, "xfce")) strcpy(desktop_name, "xfce");
    // the app says whether the Touch shell is on; the legacy desktop values imply it (an app from
    // before the switch wrote them) and name the base desktop: plasma-apps is plasma with the
    // shell, gnome-apps gnome with it, touch xfce with it
    const char *sw = getenv("KESTREL_TOUCH_SHELL");
    shell_on = sw && !strcmp(sw, "on");
    if (!strcmp(desktop_name, "plasma-apps")) strcpy(desktop_name, "plasma"), shell_on = 1;
    else if (!strcmp(desktop_name, "gnome-apps")) strcpy(desktop_name, "gnome"), shell_on = 1;
    else if (!strcmp(desktop_name, "touch")) strcpy(desktop_name, "xfce"), shell_on = 1;
    // the Touch shell and all it loads: without them the desktop starts without the shell
    if (shell_on && desktop_installed("touch") == 0) {
        logf_("Touch shell: its libraries are not installed, starting without it");
        shell_on = 0;
    }
    // a desktop that cannot start (not installed yet: Finish install has not run, or removed since): no desktop
    // session at all. Its services stay off, the rest of the session (D-Bus, audio, the app's helpers
    // and the desktop installer) runs, and the app says "No desktop is installed". Never another desktop.
    // (with the shell on, plasma and gnome only supply their apps in Kestrel's own windows; the same packages)
    if (desktop_installed(desktop_name) == 0) {
        logf_("desktop %s is not installed: starting no desktop", desktop_name);
        strcpy(desktop_name, "none");
        shell_on = 0;
    }
}

// The app reads what the session decided: "desktop NAME", "none" (no desktop that can start) or
// "failed REASON" (the session cannot run a desktop); replaced whenever it changes.
static char state_now[256];
static void write_state(const char *fmt, ...) {
    char line[256];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(line, sizeof line, fmt, ap);
    va_end(ap);
    if (!strcmp(line, state_now)) return;
    snprintf(state_now, sizeof state_now, "%s", line);
    const char *tmp = RUNDIR "/.session-state.tmp";
    FILE *f = fopen(tmp, "w");
    if (!f) { logf_("session-state: %s", strerror(errno)); return; }
    fprintf(f, "%s\n", line);
    fclose(f);
    if (chmod(tmp, 0644) || chown(tmp, duid, dgid) || rename(tmp, RUNDIR "/session-state")) logf_("session-state: %s", strerror(errno));
}

// True when the comma-separated list names the session's desktop; NAME+shell only with the shell on.
static int desktop_listed(const char *list) {
    size_t n = strlen(desktop_name);
    for (const char *p = list; *p;) {
        while (*p == ',' || *p == ' ') p++;
        size_t len = strcspn(p, ", ");
        if (len == n && !strncmp(p, desktop_name, n)) return 1;
        if (len == n + 6 && !strncmp(p, desktop_name, n) && !strncmp(p + n, "+shell", 6) && shell_on) return 1;
        p += len;
    }
    return 0;
}

// The environment every service starts from: PATH, locale and terminal from our own,
// then /etc/kestrel/environment and the desktop's environment.NAME; with KESTREL_GPU=off (no usable GPU, or the user's setting)
// /etc/kestrel/environment.software on top (llvmpipe instead of Kestrel's Mesa); with KESTREL_GPU=venus
// /etc/kestrel/environment.venus (Zink on the Venus driver instead of Turnip).
static const char *gpu_mode; // KESTREL_GPU as this session runs it: the app's value, "off" after a failed Venus self-test
static void load_base_env(void) {
    add_base("PATH=" DEFAULT_PATH);
    extern char **environ;
    for (char **e = environ; *e; e++)
        if (!strncmp(*e, "LANG=", 5) || !strncmp(*e, "LC_", 3) || !strncmp(*e, "TZ=", 3) || !strncmp(*e, "TERM=", 5))
            add_base(*e);
    load_env_named("environment");
    char denv[96];
    // plasma and gnome with the shell on are the apps-only modes: their own environment files
    snprintf(denv, sizeof denv, shell_on && (!strcmp(desktop_name, "plasma") || !strcmp(desktop_name, "gnome")) ? "environment.%s-apps" : "environment.%s", desktop_name);
    load_env_named(denv);
    // what the app says about this session (look, theme, system name); the shell switch as decided here
    for (char **e = environ; *e; e++)
        if (!strncmp(*e, "KESTREL_SHELL_LOOK=", 19) || !strncmp(*e, "KESTREL_THEME=", 14) || !strncmp(*e, "KESTREL_SYSTEM_NAME=", 20) ||
            !strncmp(*e, "KESTREL_SESSION=", 16))
            add_base(*e);
    add_base(shell_on ? "KESTREL_TOUCH_SHELL=on" : "KESTREL_TOUCH_SHELL=off");
    // root mode: what the trap runtime did for programs, a preloaded library does
    const char *backend = getenv("KESTREL_BACKEND");
    if (backend && !strcmp(backend, "root")) load_env_named("environment.root");
    const char *gpu = gpu_mode;
    // the Venus overlay comes after the desktop's file (which names KWIN_RENDER_NODES) and the root preload file
    if (gpu && !strcmp(gpu, "venus")) {
        load_env_named("environment.venus");
        logf_("GPU Venus: drawing through the render server");
    }
    if (gpu && !strcmp(gpu, "off")) {
        load_env_named("environment.software");
        logf_("GPU off: software rendering");
    }
    load_env_file("/etc/kestrel/environment.local", 2);
}

// Adopts an existing system's account: a system that never ran Set up (no account-done marker)
// gets its sudo rule and desktop-user file from `kestrel-account --adopt`, which keeps the name and
// the password state. Runs once: the marker is its last write. A failure is logged and the session goes on.
static void adopt_account(void) {
    const char *tool = TOOLS "/bin/kestrel-account";
    if (access("/etc/kestrel/account-done", F_OK) == 0 || access(tool, X_OK) != 0) return;
    logf_("account: not set up yet, adopting it (kestrel-account --adopt)");
    pid_t p = fork();
    if (p < 0) { logf_("account: fork: %s", strerror(errno)); return; }
    if (p == 0) {
        int nul = open("/dev/null", O_RDONLY);
        if (nul >= 0) dup2(nul, 0);
        execl(tool, tool, "--adopt", (char *) 0);
        _exit(127);
    }
    int status;
    if (waitpid(p, &status, 0) < 0) { logf_("account: wait: %s", strerror(errno)); return; }
    if (WIFEXITED(status) && WEXITSTATUS(status) == 0) logf_("account: adopted");
    else logf_("account: kestrel-account --adopt failed (status 0x%x); continuing", (unsigned) status);
}

static char user_failure[160]; // set when the desktop user is not in /etc/passwd

static void load_desktop_user(void) {
    FILE *f = fopen("/etc/kestrel/desktop-user", "r");
    char name[64] = "kestrel";
    if (f) { if (fscanf(f, "%63s", name) != 1) strcpy(name, "kestrel"); fclose(f); }
    struct passwd *pw = getpwnam(name);
    // the user was renamed: whoever has uid 70000 is the desktop user
    if (!pw && (pw = getpwuid(70000)) != 0) logf_("desktop user %s not found: using %s (70000)", name, pw->pw_name);
    if (pw) {
        duid = pw->pw_uid, dgid = pw->pw_gid;
        snprintf(dhome, sizeof dhome, "%s", pw->pw_dir);
        snprintf(duser, sizeof duser, "%s", pw->pw_name);
    } else {
        logf_("desktop user %s not found; using uid %u", name, (unsigned) duid);
        snprintf(user_failure, sizeof user_failure, "The desktop user %s is missing from /etc/passwd.", name);
    }
    snprintf(xdg, sizeof xdg, "/run/user/%u", (unsigned) duid);
}

// The desktop user's home must be theirs. An image unpacked without ownership (or a copy
// restored as root) leaves it root's, and the desktop then cannot save anything: give the tree
// back to the user once, logged.
static void fix_home(void) {
    struct stat st;
    if (!dhome[0] || stat(dhome, &st) || st.st_uid == duid) return;
    logf_("%s belongs to uid %u, not %s (%u): fixing ownership", dhome, (unsigned) st.st_uid, duser, (unsigned) duid);
    char ids[64];
    snprintf(ids, sizeof ids, "%u:%u", (unsigned) duid, (unsigned) dgid);
    pid_t p = fork();
    if (p == 0) {
        execlp("chown", "chown", "-R", ids, dhome, (char *) 0);
        _exit(127);
    }
    int status;
    if (p > 0) waitpid(p, &status, 0);
    chmod(dhome, 0750);
}

// systemd's package hooks (Arch) leave /run/systemd/seats and sessions behind, which makes GNOME
// Shell expect a running logind (it dies at start asking org.freedesktop.login1). Kestrel has no
// systemd, so they go at each session start, before any service starts.
static void clear_dir(const char *dir) {
    DIR *d = opendir(dir);
    if (d) {
        struct dirent *e;
        while ((e = readdir(d))) {
            if (!strcmp(e->d_name, ".") || !strcmp(e->d_name, "..")) continue;
            char p[512];
            snprintf(p, sizeof p, "%s/%s", dir, e->d_name);
            unlink(p);
        }
        closedir(d);
    }
    rmdir(dir);
}

static void drop_logind_leftovers(void) {
    struct stat st;
    // a real systemd (root mode's /run/systemd/system is the units service's, not one)
    const char *backend = getenv("KESTREL_BACKEND");
    if (!stat("/run/systemd/system", &st) && !(backend && !strcmp(backend, "root"))) return;
    clear_dir("/run/systemd/seats");
    clear_dir("/run/systemd/sessions");
}

static int cmp_names(const struct dirent **a, const struct dirent **b) { return strcmp((*a)->d_name, (*b)->d_name); }

// The shell= key a system's own copy of a bundle service (OVERRIDABLE) gets when it has none: the
// bundle's (Fedora's swaybg and an old copy of xfdesktop must not run under the Touch shell, which
// has the desktop's background to itself). -1 when the bundle's file has no such key.
static int inherited_shell = -1;

static int bundle_shell_key(const char *name) {
    char path[768], line[400];
    snprintf(path, sizeof path, TOOLS "/services/%s", name);
    FILE *f = fopen(path, "r");
    if (!f) return -1;
    int r = -1;
    while (fgets(line, sizeof line, f)) {
        char *l = trim(line);
        if (strncmp(l, "shell=", 6) == 0) r = !strcmp(trim(l + 6), "on");
    }
    fclose(f);
    return r;
}

// Reads the service file @path (named @d) into the table.
static void load_file(const char *path, const char *d, int force_desktop) {
    if (nsvc >= MAXSVC) return;
    FILE *f = fopen(path, "r");
    if (!f) return;
    struct svc *s = &svcs[nsvc];
    memset(s, 0, sizeof *s);
    snprintf(s->name, sizeof s->name, "%s%s", force_desktop ? "user-" : "", d);
    s->desktop = 1, s->restart = 1, s->backoff = 1, s->stop_timeout = 3, s->shell = inherited_shell;
    int wanted = 1;
    char line[1200];
    while (fgets(line, sizeof line, f)) {
        char *l = trim(line);
        if (!*l || *l == '#') continue;
        char *eq = strchr(l, '=');
        if (!eq) continue;
        *eq = 0;
        char *k = trim(l), *v = trim(eq + 1);
        if (!strcmp(k, "exec")) snprintf(s->exec, sizeof s->exec, "%s", v);
        else if (!strcmp(k, "user")) s->desktop = force_desktop || strcmp(v, "root") != 0;
        else if (!strcmp(k, "restart")) s->restart = strcmp(v, "no") != 0;
        else if (!strcmp(k, "wait")) snprintf(s->wait, sizeof s->wait, "%s", v);
        else if (!strcmp(k, "stop_timeout")) { int t = atoi(v); s->stop_timeout = t < 1 ? 1 : t > 120 ? 120 : t; }
        else if (!strcmp(k, "env") && s->nenv < MAXENV) s->env[s->nenv++] = strdup(v);
        else if (!strcmp(k, "desktop")) wanted = desktop_listed(v);
        else if (!strcmp(k, "shell")) s->shell = !strcmp(v, "on");
    }
    fclose(f);
    if (s->shell >= 0 && s->shell != shell_on) {
        // a service for the shell-off desktop (XFCE's panel) is kept back, not dropped: the shell failing
        // for good starts it (fallback_to_desktop)
        if (wanted && s->shell == 0 && shell_on) s->held = 1;
        else wanted = 0;
    }
    if (!wanted) { for (int e = 0; e < s->nenv; e++) free(s->env[e]); }
    else if (s->exec[0]) nsvc++;
    else logf_("%s: no exec=, ignored", path);
}

static void load_dir(const char *dir, int force_desktop) {
    struct dirent **list;
    int n = scandir(dir, &list, 0, cmp_names);
    if (n < 0) return;
    for (int i = 0; i < n; i++) {
        const char *d = list[i]->d_name;
        if (d[0] != '.') {
            char path[768];
            snprintf(path, sizeof path, "%s/%s", dir, d);
            load_file(path, d, force_desktop);
        }
        free(list[i]);
    }
    free(list);
}

// Whether the line-per-name file @list names @name.
static int listed_in(const char *list, const char *name) {
    FILE *f = fopen(list, "r");
    if (!f) return 0;
    char line[160];
    int found = 0;
    while (!found && fgets(line, sizeof line, f)) found = !strcmp(trim(line), name);
    fclose(f);
    return found;
}

// The system's services: the bundle's are the base; /etc/kestrel/services adds names the bundle
// lacks and replaces the ones in the bundle's OVERRIDABLE. Started in name order.
static void load_services(void) {
    struct dirent **tools = 0, **etc = 0;
    int nt = scandir(TOOLS "/services", &tools, 0, cmp_names), ne = scandir("/etc/kestrel/services", &etc, 0, cmp_names);
    int i = 0, j = 0;
    while ((nt > 0 && i < nt) || (ne > 0 && j < ne)) {
        const char *a = i < nt && nt > 0 ? tools[i]->d_name : 0, *b = j < ne && ne > 0 ? etc[j]->d_name : 0;
        int c = !a ? 1 : !b ? -1 : strcmp(a, b);
        const char *name = c <= 0 ? a : b;
        char path[768];
        if (name[0] != '.' && strcmp(name, "OVERRIDABLE") != 0) {
            // a file the old kestrel-session package installed is Kestrel's own stale copy, not the
            // system's choice: the bundle's wins, and one the bundle no longer has is not started
            char etc_path[512];
            snprintf(etc_path, sizeof etc_path, "/etc/kestrel/services/%s", name);
            int packaged = c >= 0 && listed_in("/var/lib/dpkg/info/kestrel-session.list", etc_path);
            const char *dir = TOOLS "/services";
            if (!packaged && (c > 0 || (c == 0 && listed_in(TOOLS "/services/OVERRIDABLE", name)))) dir = "/etc/kestrel/services";
            if (!(packaged && c > 0)) {
                snprintf(path, sizeof path, "%s/%s", dir, name);
                inherited_shell = (c == 0 && dir[0] == '/' && dir[1] == 'e') ? bundle_shell_key(name) : -1;
                load_file(path, name, 0);
                inherited_shell = -1;
            }
        }
        if (c <= 0) i++;
        if (c >= 0) j++;
    }
    for (i = 0; i < nt; i++) free(tools[i]);
    for (j = 0; j < ne; j++) free(etc[j]);
    free(tools), free(etc);
}

static void wait_path(const struct svc *s, char *out, size_t size) {
    const char *w = s->wait, *v = "$XDG_RUNTIME_DIR";
    if (!strncmp(w, v, strlen(v))) snprintf(out, size, "%s%s", RUNDIR, w + strlen(v));
    else snprintf(out, size, "%s", w);
}

static void rotate_log(const char *path) {
    struct stat st;
    if (stat(path, &st) == 0 && st.st_size > (1 << 20)) {
        char old[300];
        snprintf(old, sizeof old, "%s.1", path);
        rename(path, old);
    }
}

static int start(struct svc *s) {
    if (s->desktop) drop_logind_leftovers();
    pid_t pid = fork();
    if (pid < 0) { logf_("%s: fork: %s", s->name, strerror(errno)); return -1; }
    if (pid == 0) {
        setsid(); // its own process group: stopped as a whole
        sigset_t none;
        sigemptyset(&none);
        for (int sig = 1; sig < 32; sig++) signal(sig, SIG_DFL);
        sigprocmask(SIG_SETMASK, &none, 0);
        mkdir("/var/log/kestrel", 0755);
        char logp[256];
        snprintf(logp, sizeof logp, "/var/log/kestrel/%s.log", s->name);
        rotate_log(logp);
        int fd = open(logp, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0644);
        if (fd >= 0) { dup2(fd, 1); dup2(fd, 2); }
        int nul = open("/dev/null", O_RDONLY);
        if (nul >= 0) dup2(nul, 0);
        clearenv();
        for (int i = 0; i < nbase; i++) putenv(base_env[i]);
        if (s->desktop) {
            char bus[128];
            snprintf(bus, sizeof bus, "unix:path=%s/bus", xdg);
            setenv("HOME", dhome, 1), setenv("USER", duser, 1), setenv("LOGNAME", duser, 1);
            setenv("SHELL", "/bin/bash", 1), setenv("XDG_RUNTIME_DIR", xdg, 1);
            setenv("DBUS_SESSION_BUS_ADDRESS", bus, 1);
            if (chdir(dhome)) { /* stay in / */ }
            if (initgroups(duser, dgid) || setgid(dgid) || setuid(duid)) {
                fprintf(stderr, "kestrel-init: cannot switch to %s: %s\n", duser, strerror(errno));
                _exit(126);
            }
        } else {
            setenv("HOME", "/root", 1), setenv("USER", "root", 1), setenv("LOGNAME", "root", 1);
            if (chdir("/")) { /* nothing */ }
        }
        for (int i = 0; i < s->nenv; i++) putenv(s->env[i]);
        execl("/bin/sh", "sh", "-c", s->exec, (char *) 0);
        _exit(127);
    }
    s->pid = pid;
    s->started = now();
    s->restart_at = 0;
    logf_("started %s (pid %d)", s->name, pid);
    return 0;
}

static struct svc *by_pid(pid_t pid) {
    for (int i = 0; i < nsvc; i++) if (svcs[i].pid == pid) return &svcs[i];
    return 0;
}

static int fallback_pending; // the Touch shell failed for good (set by reap)

static void reap(int stopping) {
    int status;
    pid_t pid;
    while ((pid = waitpid(-1, &status, WNOHANG)) > 0) {
        struct svc *s = by_pid(pid);
        if (!s) continue; // an orphan adopted by us: reaped
        s->pid = 0;
        if (WIFEXITED(status)) logf_("%s exited with status %d", s->name, WEXITSTATUS(status));
        else logf_("%s killed by signal %d", s->name, WTERMSIG(status));
        kill(-pid, SIGTERM); // what the leader left behind in its group
        if (stopping || !s->restart) continue;
        double t = now();
        // it ran a while: this is a new failure, not the next of a crash loop (otherwise every crash of
        // a long session doubles the wait, up to 30 s with no shell on screen)
        if (s->started > 0 && t - s->started >= 60) s->backoff = 1;
        if (s->nfails == 5) memmove(s->fails, s->fails + 1, 4 * sizeof(double)), s->nfails = 4;
        s->fails[s->nfails++] = t;
        if (s->nfails == 5 && t - s->fails[0] < 60) {
            logf_("%s failed 5 times within a minute: not restarted", s->name);
            s->dead = 1;
            if (s->shell == 1) fallback_pending = 1;
            continue;
        }
        s->restart_at = t + s->backoff;
        s->backoff = s->backoff * 2 > 30 ? 30 : s->backoff * 2;
    }
}

// The Touch shell failed five times within a minute: the services kept back for the shell-off desktop
// (panel, desktop icons) start now, so the person is not left with a blank screen.
static void fallback_to_desktop(void) {
    fallback_pending = 0;
    for (int i = 0; i < nsvc; i++) {
        struct svc *s = &svcs[i];
        if (!s->held) continue;
        s->held = 0;
        logf_("the Touch shell keeps failing: starting %s instead", s->name);
        start(s);
    }
}

static void stop_all(void) {
    for (int i = nsvc - 1; i >= 0; i--) {
        struct svc *s = &svcs[i];
        if (s->pid <= 0) continue;
        pid_t pid = s->pid;
        logf_("stopping %s", s->name);
        kill(-pid, SIGTERM);
        for (int t = 0; t < s->stop_timeout * 10 && s->pid > 0; t++) { usleep(100000); reap(1); }
        if (s->pid > 0) { logf_("killing %s", s->name); kill(-pid, SIGKILL); usleep(100000); reap(1); }
        kill(-pid, SIGKILL); // stragglers of the group
    }
    reap(1);
}

// The Venus self-test (the bundle's kestrel-venus-selftest, run as the desktop user with the session's Venus environment):
// surfaceless EGL on Zink over the render server, one clear and readback. The host's probe cannot see a failure at
// the vtest or driver level, so the first guest-side proof is this one. Bounded; true when it passed. A missing program
// (a bundle without it) counts as a pass: nothing to judge by. On failure @reason holds one line.
#define SELFTEST_SECONDS 6
static int venus_selftest(char *reason, size_t n) {
    const char *prog = TOOLS "/libexec/kestrel-venus-selftest";
    if (access(prog, X_OK) != 0) { logf_("Venus self-test: %s is missing, skipped", prog); return 1; }
    int pfd[2];
    if (pipe(pfd)) { snprintf(reason, n, "self-test pipe: %s", strerror(errno)); return 0; }
    pid_t pid = fork();
    if (pid < 0) { close(pfd[0]); close(pfd[1]); snprintf(reason, n, "self-test fork: %s", strerror(errno)); return 0; }
    if (pid == 0) {
        setsid();
        sigset_t none;
        sigemptyset(&none);
        for (int sig = 1; sig < 32; sig++) signal(sig, SIG_DFL);
        sigprocmask(SIG_SETMASK, &none, 0);
        dup2(pfd[1], 1), dup2(pfd[1], 2);
        close(pfd[0]), close(pfd[1]);
        int nul = open("/dev/null", O_RDONLY);
        if (nul >= 0) dup2(nul, 0);
        clearenv();
        for (int i = 0; i < nbase; i++) putenv(base_env[i]);
        setenv("HOME", dhome, 1), setenv("USER", duser, 1), setenv("LOGNAME", duser, 1);
        if (chdir(dhome)) { /* stay in / */ }
        if (initgroups(duser, dgid) || setgid(dgid) || setuid(duid)) _exit(126);
        execl(prog, prog, (char *) 0);
        _exit(127);
    }
    close(pfd[1]);
    fcntl(pfd[0], F_SETFL, O_NONBLOCK);
    char out[512];
    size_t len = 0;
    int status = 0, done = 0;
    double t0 = now();
    while (!done) {
        ssize_t r = read(pfd[0], out + len, sizeof out - 1 - len);
        if (r > 0) len += (size_t) r;
        pid_t w = waitpid(pid, &status, WNOHANG);
        if (w == pid) { done = 1; break; }
        if (now() - t0 > SELFTEST_SECONDS) break;
        usleep(20000);
    }
    if (!done) {
        kill(-pid, SIGKILL);
        waitpid(pid, &status, 0);
    }
    for (ssize_t r; len < sizeof out - 1 && (r = read(pfd[0], out + len, sizeof out - 1 - len)) > 0; ) len += (size_t) r;
    close(pfd[0]);
    out[len] = 0;
    for (char *p = out; *p; p++) if (*p == '\r') *p = ' ';
    char *nl = strchr(out, '\n');
    if (nl) *nl = 0;
    if (!done) { snprintf(reason, n, "self-test timed out after %d s", SELFTEST_SECONDS); return 0; }
    if (WIFEXITED(status) && WEXITSTATUS(status) == 0 && !strncmp(out, "ok", 2)) {
        logf_("Venus self-test: %s (%.1f s)", out, now() - t0);
        return 1;
    }
    if (WIFSIGNALED(status)) snprintf(reason, n, "self-test killed by signal %d", WTERMSIG(status));
    else if (out[0]) snprintf(reason, n, "%s", out);
    else snprintf(reason, n, "self-test exited with status %d", WEXITSTATUS(status));
    return 0;
}

// Venus session start: run the self-test; on failure write run/venus-selftest-failed (one line, the reason: the app
// reads it and stops using Venus until the next try) and load the software environment for this session instead.
static void venus_gate(void) {
    unlink(RUNDIR "/venus-selftest-failed"); // a stale marker of an earlier session
    char reason[256] = "";
    if (venus_selftest(reason, sizeof reason)) return;
    logf_("Venus self-test failed: %s: this session renders in software", reason);
    char tmp[] = RUNDIR "/.venus-selftest-failed.tmp";
    FILE *f = fopen(tmp, "w");
    if (f) {
        fprintf(f, "%s\n", reason);
        fclose(f);
        if (chmod(tmp, 0644) || rename(tmp, RUNDIR "/venus-selftest-failed")) logf_("venus-selftest-failed: %s", strerror(errno));
    } else logf_("venus-selftest-failed: %s", strerror(errno));
    for (int i = 0; i < nbase; i++) free(base_env[i]);
    nbase = 0;
    for (int i = 0; i < nbundle_keys; i++) free(bundle_keys[i]);
    nbundle_keys = 0;
    gpu_mode = "off";
    load_base_env();
}

int main(void) {
    prctl(PR_SET_CHILD_SUBREAPER, 1); // orphans of the guest come to us
    signal(SIGHUP, SIG_IGN), signal(SIGPIPE, SIG_IGN);
    sigset_t events;
    sigemptyset(&events);
    sigaddset(&events, SIGCHLD), sigaddset(&events, SIGTERM), sigaddset(&events, SIGINT);
    sigprocmask(SIG_BLOCK, &events, 0); // received only through sigtimedwait below

    adopt_account();
    load_desktop_user();
    load_desktop_name();
    // without the desktop user no desktop can run (its services would only fail): like "none"
    if (user_failure[0]) strcpy(desktop_name, "none"), shell_on = 0;
    gpu_mode = getenv("KESTREL_GPU");
    load_base_env();
    if (gpu_mode && !strcmp(gpu_mode, "venus") && !user_failure[0]) venus_gate();
    fix_home();
    mkdir(RUNDIR, 0700);
    if (chown(RUNDIR, duid, dgid)) logf_("chown %s: %s", RUNDIR, strerror(errno));
    chmod(RUNDIR, 0700);
    if (user_failure[0]) write_state("failed %s", user_failure);
    else if (!strcmp(desktop_name, "none")) write_state("none");
    else write_state("desktop %s", desktop_name);
    mkdir("/run/user", 0755);
    unlink(xdg);
    if (symlink(RUNDIR, xdg)) logf_("symlink %s: %s", xdg, strerror(errno));
    mkdir("/run/dbus", 0755);
    drop_logind_leftovers();
    load_services();
    char userdir[384];
    snprintf(userdir, sizeof userdir, "%s/.config/kestrel/services", dhome);
    load_dir(userdir, 1);
    logf_("desktop %s: %d services, desktop user %s (%u), runtime dir %s -> %s", desktop_name, nsvc, duser, (unsigned) duid, xdg, RUNDIR);

    int next = 0;            // next service to start
    double waiting_since = 0; // >0 while waiting for svcs[next-1].wait
    for (;;) {
        // start services in order; a wait= holds the next start, not the loop
        while (next < nsvc && waiting_since == 0) {
            struct svc *s = &svcs[next++];
            if (s->held) continue;
            if (start(s) == 0 && s->wait[0]) waiting_since = now();
        }
        if (waiting_since > 0) {
            char w[512];
            wait_path(&svcs[next - 1], w, sizeof w);
            if (access(w, F_OK) == 0) waiting_since = 0;
            else if (now() - waiting_since > 10) { logf_("%s: %s did not appear within 10 s", svcs[next - 1].name, w); waiting_since = 0; }
        }
        if (fallback_pending) fallback_to_desktop();
        // restarts that are due
        double t = now(), soonest = 1;
        for (int i = 0; i < nsvc; i++) {
            struct svc *s = &svcs[i];
            if (s->restart_at > 0 && !s->dead && s->pid == 0) {
                if (s->restart_at <= t) start(s);
                else if (s->restart_at - t < soonest) soonest = s->restart_at - t;
            }
        }
        if (waiting_since > 0 && soonest > 0.1) soonest = 0.1;
        struct timespec ts = {(time_t) soonest, (long) ((soonest - (time_t) soonest) * 1e9)};
        siginfo_t info;
        int sig = sigtimedwait(&events, &info, &ts);
        if (sig == SIGTERM || sig == SIGINT) break;
        reap(0);
    }
    logf_("stopping");
    stop_all();
    logf_("stopped");
    return 0;
}
