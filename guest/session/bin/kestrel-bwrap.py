#!/usr/bin/python3 -I
# bubblewrap's command line on Kestrel's runtime (appcompat; started by kestrel-bwrap, the sh file beside it): Flatpak runs every app,
# and its ldconfig and triggers, through bwrap, whose first step is clone(CLONE_NEWUSER |
# CLONE_NEWNS | CLONE_NEWPID). Android kernels give apps no user namespaces, and Burrow answers
# CLONE_NEWPID with EINVAL ("bwrap: Creating new namespace failed"), so no Flatpak app starts.
#
# This program builds the same file tree with the calls Burrow emulates for bwrap-style sandboxes
# (runtime/upstream README, "Mounts"): unshare(CLONE_NEWNS) lets the process mount, a bind mount
# becomes a binding of the process and its children, then chroot() into the new root. The tree is
# built in a child; the parent waits for it, reports its pid and exit status as bwrap does
# (--info-fd, --json-status-fd) and removes the tree's directory afterwards.
#
# Not a sandbox: there are no namespaces (the app sees every process, the network, the same ids)
# and read-only binds are writable. What the sandbox is for on Kestrel is the file tree Flatpak
# apps expect (/usr from the runtime, /app, /.flatpak-info for the portals). The seccomp filter
# Flatpak passes (--seccomp, --add-seccomp-fd) is installed: Burrow runs guest filters.
#
# Flatpak finds it through FLATPAK_BWRAP (the session environment); /usr/bin/bwrap stays the
# distribution's. Needs python3 in the system (Debian and Ubuntu desktops have it).
#
# The trees live in /tmp/.kestrel-bwrap/UID/: PID (the root), PID.tN (--tmpfs folders), PID.fN
# (--bind-data files) and PID.lock, which this program holds locked (flock) from before the tree is
# made until it ends, and which the sandbox's program inherits, so the lock is free only when
# neither is left. The tree goes when the sandbox ends (also when it was killed: the signal is passed
# on and the tree removed after it); a tree whose lock is free (this program was killed with
# SIGKILL, or the system stopped) is removed by the next start. No binding outlives its process
# (they are the runtime's, per process), so what is removed is only the tree's own folders.
#
# An app's first start (FLATPAK_ID, the app id, in its environment) shows one notification, once per
# app: Flatpak apps get no GPU on Kestrel (their runtime's own Mesa has no driver for Kestrel's
# GPU path) and the system's package is faster. ~/.local/state/kestrel/flatpak-notice/ID says it
# was shown; without a notification service (gdbus or notify-send, a session bus) nothing is shown
# and it is tried again at the next start.
import ctypes, fcntl, os, shutil, signal, stat, sys

# nothing is imported after chroot() in the sandbox's process: the modules are the old root's

libc = ctypes.CDLL(None, use_errno=True)
CLONE_NEWNS, CLONE_NEWUSER = 0x20000, 0x10000000
MS_BIND, MS_REC = 4096, 16384
PR_SET_PDEATHSIG, PR_SET_NO_NEW_PRIVS, PR_SET_SECCOMP = 1, 38, 22
SECCOMP_MODE_FILTER = 2


def die(msg):
    sys.stderr.write("bwrap: %s\n" % msg)
    sys.exit(1)


def check(r, what):
    if r != 0:
        e = ctypes.get_errno()
        die("%s: %s" % (what, os.strerror(e)))


def read_fd(fd):
    out = b""
    while True:
        b = os.read(fd, 65536)
        if not b:
            return out
        out += b


# -- arguments --------------------------------------------------------------------------------

def args_from_fd(fd):
    """--args FD: NUL-separated arguments read from FD, which take its place."""
    data = read_fd(fd)
    os.close(fd)
    parts = data.split(b"\0")
    if parts and parts[-1] == b"":
        parts.pop()  # each argument ends with a NUL; empty values stay
    return [os.fsdecode(x) for x in parts]


NARGS = {  # option: how many values follow it
    "--share-net": 0, "--unshare-all": 0, "--unshare-user": 0, "--unshare-user-try": 0, "--unshare-ipc": 0,
    "--unshare-pid": 0, "--unshare-net": 0, "--unshare-uts": 0, "--unshare-cgroup": 0, "--unshare-cgroup-try": 0,
    "--disable-userns": 0, "--assert-userns-disabled": 0, "--clearenv": 0, "--new-session": 0,
    "--die-with-parent": 0, "--as-pid-1": 0, "--not-a-security-boundary": 0,
    "--userns": 1, "--userns2": 1, "--pidns": 1, "--uid": 1, "--gid": 1, "--hostname": 1, "--chdir": 1,
    "--unsetenv": 1, "--lock-file": 1, "--sync-fd": 1, "--remount-ro": 1, "--exec-label": 1, "--file-label": 1,
    "--proc": 1, "--dev": 1, "--tmpfs": 1, "--mqueue": 1, "--dir": 1, "--seccomp": 1, "--add-seccomp-fd": 1,
    "--block-fd": 1, "--userns-block-fd": 1, "--info-fd": 1, "--json-status-fd": 1, "--cap-add": 1,
    "--cap-drop": 1, "--perms": 1, "--size": 1, "--level-prefix": 0,
    "--setenv": 2, "--bind": 2, "--bind-try": 2, "--dev-bind": 2, "--dev-bind-try": 2, "--ro-bind": 2,
    "--ro-bind-try": 2, "--bind-fd": 2, "--ro-bind-fd": 2, "--file": 2, "--bind-data": 2, "--ro-bind-data": 2,
    "--symlink": 2, "--chmod": 2,
}

args = sys.argv[1:]
ops = []          # file tree operations, in order: (option, values, perms)
env = dict(os.environ)
opt = {"chdir": None, "seccomp": [], "info": None, "status": None, "block": None, "die": False,
       "session": False, "sync": None}
perms = None
i = 0
while i < len(args):
    a = args[i]
    if not a.startswith("--"):
        break
    if a == "--":
        i += 1
        break
    if a == "--args" or a.startswith("--args="):
        # only bwrap's own options: the command's --args (xdg-dbus-proxy's) stays its own
        fd = int(a[7:]) if a.startswith("--args=") else int(args[i + 1])
        args[i:i + (1 if a.startswith("--args=") else 2)] = args_from_fd(fd)
        continue
    if a.startswith("--overlay") or a in ("--tmp-overlay", "--ro-overlay"):
        die("%s is not supported on Kestrel" % a)
    if a not in NARGS:
        die("Unknown option %s" % a)
    n = NARGS[a]
    v = args[i + 1:i + 1 + n]
    if len(v) != n:
        die("%s takes %d arguments" % (a, n))
    i += 1 + n
    if a == "--clearenv":
        env = {k: env[k] for k in ("PWD",) if k in env}
    elif a == "--setenv":
        env[v[0]] = v[1]
    elif a == "--unsetenv":
        env.pop(v[0], None)
    elif a == "--chdir":
        opt["chdir"] = v[0]
    elif a in ("--seccomp", "--add-seccomp-fd"):
        opt["seccomp"].append(int(v[0]))
    elif a == "--info-fd":
        opt["info"] = int(v[0])
    elif a == "--json-status-fd":
        opt["status"] = int(v[0])
    elif a == "--block-fd":
        opt["block"] = int(v[0])
    elif a == "--sync-fd":
        opt["sync"] = int(v[0])
    elif a == "--die-with-parent":
        opt["die"] = True
    elif a == "--new-session":
        opt["session"] = True
    elif a == "--perms":
        perms = int(v[0], 8)
    elif a in ("--bind", "--bind-try", "--dev-bind", "--dev-bind-try", "--ro-bind", "--ro-bind-try",
               "--bind-fd", "--ro-bind-fd", "--proc", "--dev", "--tmpfs", "--mqueue", "--dir", "--file",
               "--bind-data", "--ro-bind-data", "--symlink", "--chmod", "--remount-ro"):
        ops.append((a, v, perms))
        perms = None
    # the rest (namespaces, ids, capabilities, labels, sizes, hostname, lock files) has no effect here
command = args[i:]
if not command:
    die("No command specified")

# -- the tree ---------------------------------------------------------------------------------

TOP = "/tmp/.kestrel-bwrap"


def own_dir(path, mode):
    """@path as a real directory of this user (not a link someone else put in /tmp)."""
    try:
        os.mkdir(path, mode)
    except FileExistsError:
        pass
    except OSError as e:
        die("Can't make %s: %s" % (path, e.strerror))
    st = os.lstat(path)
    if not stat.S_ISDIR(st.st_mode) or (st.st_uid != os.getuid() and path != TOP):
        die("%s is not a directory of this user" % path)
    # the umask took bits off the shared one (and the first version's was 0711)
    if st.st_uid == os.getuid() and stat.S_IMODE(st.st_mode) != mode:
        os.chmod(path, mode)


def rmtree(p):
    """Removes @p, whatever the modes in it (--perms, --chmod, the app's own)."""
    def again(func, path, _):
        try:
            os.chmod(os.path.dirname(path), 0o700)
            if os.path.isdir(path) and not os.path.islink(path):
                os.chmod(path, 0o700)
                shutil.rmtree(path, ignore_errors=True)
            else:
                os.unlink(path)
        except OSError:
            pass
    if os.path.isdir(p) and not os.path.islink(p):
        if sys.version_info >= (3, 12):
            shutil.rmtree(p, onexc=again)
        else:
            shutil.rmtree(p, onerror=again)
    else:
        try:
            os.unlink(p)
        except OSError:
            pass


def lock_free(path):
    """Whether no process holds @path's lock (its sandbox is gone)."""
    try:
        fd = os.open(path, os.O_RDWR | os.O_NOFOLLOW | os.O_CLOEXEC)
    except FileNotFoundError:
        return True
    except OSError:
        return False
    try:
        fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        return True
    except OSError:
        return False
    finally:
        os.close(fd)


def clean_stale():
    """Removes the trees of sandboxes that are gone (their lock is free)."""
    groups = {}
    for name in os.listdir(base):
        if name.startswith(".") and name.endswith(".lock"):  # a lock not yet renamed (see take_lock)
            if lock_free(base + "/" + name):
                rmtree(base + "/" + name)
            continue
        pid = name.split(".", 1)[0]
        if pid.isdigit() and int(pid) != os.getpid():
            groups.setdefault(pid, []).append(name)
    for pid, names in groups.items():
        lock = "%s/%s.lock" % (base, pid)
        if not lock_free(lock):
            continue
        for name in sorted(names, key=lambda n: n.endswith(".lock")):  # the lock last
            rmtree(base + "/" + name)


def take_lock():
    """PID.lock, locked, made under another name and renamed: a cleaner never sees it unlocked."""
    tmp = "%s/.%d.lock" % (base, os.getpid())
    fd = os.open(tmp, os.O_RDWR | os.O_CREAT | os.O_TRUNC | os.O_NOFOLLOW, 0o600)
    fcntl.flock(fd, fcntl.LOCK_EX)
    os.rename(tmp, "%s/%d.lock" % (base, os.getpid()))
    os.set_inheritable(fd, True)  # the sandbox's program keeps it while it runs
    return fd


own_dir(TOP, 0o1777)
base = "%s/%d" % (TOP, os.getuid())
own_dir(base, 0o700)
clean_stale()
lock_fd = take_lock()
root = "%s/%d" % (base, os.getpid())
counter = [0]


def fresh_dir(mode=0o755):
    counter[0] += 1
    d = "%s.t%d" % (root, counter[0])
    os.mkdir(d, mode)
    return d


def inside(dest):
    return root + "/" + dest.lstrip("/")


def ensure_parent(path):
    os.makedirs(os.path.dirname(path), mode=0o755, exist_ok=True)


def mount_point(path, directory):
    """Creates what a bind mount needs at @path: a directory, or an empty file for a file."""
    ensure_parent(path)
    if os.path.lexists(path):
        return
    if directory:
        os.mkdir(path, 0o755)
    else:
        open(path, "a").close()


bound = []  # destinations of the bindings made so far


def below_bind(dest):
    d = "/" + dest.strip("/")
    return any(d == b or d.startswith(b.rstrip("/") + "/") for b in ("/" + x.strip("/") for x in bound))


def bind(src, dest, try_=False):
    try:
        st = os.stat(src)
    except OSError:
        if try_:
            return
        die("Can't find source path %s: No such file or directory" % src)
    path = inside(dest)
    mount_point(path, stat.S_ISDIR(st.st_mode))
    check(libc.mount(os.fsencode(src), os.fsencode(path), None, MS_BIND | MS_REC, None), "Can't bind mount %s on %s" % (src, dest))
    bound.append(dest)


def fd_source(fd):
    # Burrow shows /proc/self/fd links as guest paths
    return os.readlink("/proc/self/fd/%d" % fd)


def build():
    check(libc.unshare(CLONE_NEWNS | CLONE_NEWUSER), "unshare")
    os.mkdir(root, 0o755)
    for a, v, p in ops:
        if a in ("--bind", "--dev-bind", "--ro-bind", "--bind-try", "--dev-bind-try", "--ro-bind-try"):
            bind(v[0], v[1], a.endswith("-try"))
        elif a in ("--bind-fd", "--ro-bind-fd"):
            fd = int(v[0])
            bind(fd_source(fd), v[1])
            os.close(fd)
        elif a == "--proc":
            bind("/proc", v[0])
        elif a == "--dev":
            bind("/dev", v[0])
        elif a == "--tmpfs":
            path = inside(v[0])
            if not below_bind(v[0]):
                # in the tree's own directory, which is new and empty: a directory is enough, and the
                # relative links Flatpak puts in it (/run/user/UID/wayland-0 -> ../../flatpak/...)
                # resolve in the tree
                if os.path.isdir(path) and not os.path.islink(path):
                    shutil.rmtree(path)
                os.makedirs(path, mode=0o755, exist_ok=True)
                os.chmod(path, p if p is not None else 0o755)
                continue
            d = fresh_dir(p if p is not None else 0o755)
            mount_point(path, True)
            check(libc.mount(os.fsencode(d), os.fsencode(path), None, MS_BIND, None), "Can't mount tmpfs on %s" % v[0])
            bound.append(v[0])
        elif a == "--mqueue":
            os.makedirs(inside(v[0]), exist_ok=True)
        elif a == "--dir":
            path = inside(v[0])
            os.makedirs(path, mode=0o755, exist_ok=True)
            if p is not None:
                os.chmod(path, p)
        elif a in ("--file", "--bind-data", "--ro-bind-data"):
            fd = int(v[0])
            data = read_fd(fd)
            os.close(fd)
            if a == "--file":
                path = inside(v[1])
                ensure_parent(path)
            else:  # the data in a file of its own, bound at the destination
                counter[0] += 1
                path = "%s.f%d" % (root, counter[0])
            with open(path, "wb") as f:
                f.write(data)
            os.chmod(path, p if p is not None else 0o666 & ~0o022)
            if a != "--file":
                dest = inside(v[1])
                mount_point(dest, False)
                check(libc.mount(os.fsencode(path), os.fsencode(dest), None, MS_BIND, None), "Can't bind %s" % v[1])
                bound.append(v[1])
        elif a == "--symlink":
            path = inside(v[1])
            ensure_parent(path)
            target = v[0]
            if not target.startswith("/") and ".." in target.split("/") and below_bind(v[1]):
                # Burrow follows ".." in a link below a binding on the host side: the same place, absolute
                target = os.path.normpath(os.path.join(os.path.dirname(v[1]), target))
            if os.path.islink(path) and os.readlink(path) in (v[0], target):
                continue
            os.symlink(target, path)
        elif a == "--chmod":
            os.chmod(inside(v[1]), int(v[0], 8))
        # --remount-ro: read-only binds are not made read-only
    old_cwd = os.getcwd()
    check(libc.chroot(os.fsencode(root)), "chroot")
    for d in ([opt["chdir"]] if opt["chdir"] else []) + [old_cwd, env.get("HOME", "/"), "/"]:
        try:
            os.chdir(d)
            break
        except OSError:
            if d == opt["chdir"]:
                die("Can't chdir to %s" % d)


def install_filters():
    if not opt["seccomp"]:
        return
    check(libc.prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0), "prctl(PR_SET_NO_NEW_PRIVS)")

    class SockFprog(ctypes.Structure):
        _fields_ = [("len", ctypes.c_ushort), ("filter", ctypes.c_void_p)]
    for fd in opt["seccomp"]:
        prog = read_fd(fd)
        os.close(fd)
        if len(prog) == 0 or len(prog) % 8:
            die("Invalid seccomp data, must be multiple of 8")
        buf = ctypes.create_string_buffer(prog, len(prog))
        fprog = SockFprog(len(prog) // 8, ctypes.cast(buf, ctypes.c_void_p))
        check(libc.prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, ctypes.byref(fprog), 0, 0), "Unable to apply seccomp filter")


def remove_tree():
    mine = str(os.getpid())
    for name in os.listdir(base):
        if name == mine or (name.startswith(mine + ".") and name != mine + ".lock"):
            rmtree(base + "/" + name)
    rmtree("%s/%s.lock" % (base, mine))  # still locked by this process: no cleaner takes it meanwhile


# -- the notice --------------------------------------------------------------------------------

NOTICE = ("Flatpak apps run without the GPU on Kestrel. The system's own package (apt/dnf) is faster.")


def app_name(app):
    """The Name= of the app's exported menu entry, else its id."""
    home = os.environ.get("HOME", "")
    data = os.environ.get("XDG_DATA_HOME") or home + "/.local/share"
    for d in (data + "/flatpak/exports/share/applications", "/var/lib/flatpak/exports/share/applications"):
        try:
            with open("%s/%s.desktop" % (d, app), encoding="utf-8", errors="replace") as f:
                in_entry = False
                for line in f:
                    line = line.strip()
                    if line.startswith("["):
                        in_entry = line == "[Desktop Entry]"
                    elif in_entry and line.startswith("Name="):
                        return line[5:].strip() or app
        except OSError:
            continue
    return app


def outer_env():
    """The session's environment for the notification: Flatpak starts bwrap with an empty one
    (the sandbox's comes as --setenv), so what is missing is the user's own (home, session bus)."""
    import pwd
    e = dict(os.environ)
    uid = os.getuid()
    try:
        e.setdefault("HOME", pwd.getpwuid(uid).pw_dir)
    except KeyError:
        pass
    e.setdefault("PATH", "/usr/local/bin:/usr/bin:/bin:/opt/kestrel/tools/bin")
    run = e.get("XDG_RUNTIME_DIR") or "/run/user/%d" % uid
    e.setdefault("XDG_RUNTIME_DIR", run)
    if "DBUS_SESSION_BUS_ADDRESS" not in e and os.path.exists(run + "/bus"):
        e["DBUS_SESSION_BUS_ADDRESS"] = "unix:path=%s/bus" % run
    return e


def notice(app):
    """Once per app, in a process of its own: the app's start does not wait for it."""
    if not app or "/" in app or app.startswith(".") or len(app) > 255:
        return
    os.environ.update(outer_env())
    home = os.environ.get("HOME", "")
    state = (os.environ.get("XDG_STATE_HOME") or home + "/.local/state") + "/kestrel/flatpak-notice"
    mark = state + "/" + app
    if not home or os.path.lexists(mark):
        return
    try:
        first = os.fork()
        if first != 0:
            os.waitpid(first, 0)  # it ends at once, leaving its child to send the notification
            return
    except OSError:
        return
    try:
        for s_ in FORWARDED:
            signal.signal(s_, signal.SIG_DFL)
        os.setsid()
        if os.fork() != 0:
            os._exit(0)
        # the sandbox's descriptors (the info, status and sync fds Flatpak reads to the end, the lock) are not held
        null = os.open("/dev/null", os.O_RDWR)
        for fd in (0, 1, 2):
            os.dup2(null, fd)
        os.closerange(3, 65536)
        import subprocess
        null = subprocess.DEVNULL
        name = app_name(app)
        summary = "%s is a Flatpak app" % name
        calls = []
        if shutil.which("gdbus"):
            calls.append(["gdbus", "call", "--session", "--dest", "org.freedesktop.Notifications",
                          "--object-path", "/org/freedesktop/Notifications", "--method",
                          "org.freedesktop.Notifications.Notify", "Kestrel", "0", "", summary, NOTICE, "[]", "{}", "-1"])
        if shutil.which("notify-send"):
            calls.append(["notify-send", "--app-name=Kestrel", summary, NOTICE])
        for c in calls:
            try:
                if subprocess.run(c, timeout=10, stdin=null, stdout=null, stderr=null, env=os.environ).returncode == 0:
                    os.makedirs(state, mode=0o700, exist_ok=True)
                    open(mark, "w").close()
                    break
            except (OSError, subprocess.SubprocessError):
                continue
    except Exception:
        pass
    os._exit(0)


if opt["die"]:
    libc.prctl(PR_SET_PDEATHSIG, signal.SIGKILL, 0, 0, 0)
child = [0]  # the sandbox's pid, once forked


def forward(n, _):
    # passed on to the sandbox; the tree is removed once it has ended (below)
    if child[0] > 0:
        try:
            os.kill(child[0], n)
        except OSError:
            pass
    else:  # before the fork: nothing runs yet
        remove_tree()
        os._exit(128 + n)


FORWARDED = (signal.SIGTERM, signal.SIGINT, signal.SIGHUP, signal.SIGQUIT, signal.SIGUSR1, signal.SIGUSR2)
for s_ in FORWARDED:
    signal.signal(s_, forward)
try:
    pid = os.fork()
except OSError as e:
    remove_tree()
    die("fork: %s" % e.strerror)
if pid == 0:
    for s_ in FORWARDED:
        signal.signal(s_, signal.SIG_DFL)
    try:
        if opt["die"]:
            libc.prctl(PR_SET_PDEATHSIG, signal.SIGKILL, 0, 0, 0)
        if opt["session"]:
            os.setsid()
        build()
        if opt["block"] is not None:
            os.read(opt["block"], 1)
            os.close(opt["block"])
        install_filters()
    except SystemExit:
        os._exit(1)
    except Exception as e:  # a tree that cannot be built ends like bwrap's
        sys.stderr.write("bwrap: %s\n" % e)
        os._exit(1)
    prog = command[0]
    if "/" not in prog:
        for d in env.get("PATH", "/usr/bin:/bin").split(":"):
            if d and os.access(d + "/" + prog, os.X_OK):
                prog = d + "/" + prog
                break
    try:
        os.execve(prog, command, env)
    except OSError as e:
        sys.stderr.write("bwrap: execvp %s: %s\n" % (command[0], e.strerror))
        os._exit(1)
child[0] = pid
code = 1
try:
    for fd in (opt["info"], opt["status"]):
        if fd is not None:
            os.write(fd, ('{ "child-pid": %d }\n' % pid).encode())
    if opt["info"] is not None:
        os.close(opt["info"])
    # an app's start, not Flatpak's own helpers (ldconfig, triggers, xdg-dbus-proxy) run the same way
    if env.get("FLATPAK_ID") and os.path.basename(command[0]) not in ("xdg-dbus-proxy", "ldconfig"):
        notice(env["FLATPAK_ID"])
    while True:
        try:
            _, status = os.waitpid(pid, 0)
            break
        except ChildProcessError:
            status = 1 << 8
            break
        except InterruptedError:
            continue
    code = os.waitstatus_to_exitcode(status)
    code = 128 - code if code < 0 else code
    if opt["status"] is not None:
        os.write(opt["status"], ('{ "exit-code": %d }\n' % code).encode())
finally:
    remove_tree()
sys.exit(code)
