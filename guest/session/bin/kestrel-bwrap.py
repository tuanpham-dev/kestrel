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
# Flatpak apps draw on Kestrel's GPU: the launcher places the Mesa tree that fits the app's runtime
# (measured at each start, never by the runtime's name) plus the allocator/video sockets and the video
# driver into the app's tree, outside /usr and /app, and sets the graphics environment itself. Root mode
# has no user namespaces on this kernel, so the launcher re-execs through a file-capped helper first;
# bind sources that arrive as host paths are translated by the exact rootfs prefix in session-mode.
# A session that draws through the Venus render server (session-mode driver=venus) gets the same tree plus
# the render server's socket and the Venus Vulkan manifest instead of the allocator and Turnip; its missing
# prerequisites mean software for that app, never Turnip.
# Everything it adds can fail independently: that start then falls back to software drawing. An app whose
# runtime fits neither Mesa tree draws in software and its first start shows one notification, once per
# app. ~/.local/state/kestrel/flatpak-notice/ID says it was shown; without a notification service
# (gdbus or notify-send, a session bus) nothing is shown and it is tried again at the next start.
import ctypes, fcntl, hashlib, os, pwd, shutil, signal, stat, struct, sys, time

# nothing is imported after chroot() in the sandbox's process: the modules are the old root's

libc = ctypes.CDLL(None, use_errno=True)

# Python 3.14+ loads ctypes._layout lazily, at the first ctypes.Structure subclass definition;
# the sandbox child must not need it after chroot(), where the host stdlib is unreachable.
# Load it here where it exists, define every structure used after chroot at module level, and
# warm the buffer helpers install_filters() calls in the child.
try:
    import ctypes._layout
except Exception:
    pass


class _CapHdr(ctypes.Structure):
    _fields_ = [("version", ctypes.c_uint), ("pid", ctypes.c_int)]


class _CapData(ctypes.Structure):
    _fields_ = [("effective", ctypes.c_uint), ("permitted", ctypes.c_uint),
                ("inheritable", ctypes.c_uint)]


class _SockFprog(ctypes.Structure):
    _fields_ = [("len", ctypes.c_ushort), ("filter", ctypes.c_void_p)]


_ctypes_warm = ctypes.create_string_buffer(8)
ctypes.cast(_ctypes_warm, ctypes.c_void_p)
del _ctypes_warm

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
    src = _translate(src)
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
    # Burrow shows /proc/self/fd links as guest paths; without it (root mode) the link can be a
    # host path, translated by _translate like every other bind source
    return _translate(os.readlink("/proc/self/fd/%d" % fd))


# -- runtime fit --------------------------------------------------------------------------------
# Does a shipped Mesa tree's FLATPAK-NEEDS fit inside a Flatpak runtime? The tree is chosen by
# measurement at each start (libraries present, symbols exported, versions defined), never by the
# runtime's name; the answer per runtime deploy folder is cached under the user's own cache folder.

MESA = "/opt/kestrel/mesa"
TOOLS_LIB = "/opt/kestrel/tools/lib"
RUN = "/run/kestrel"


def elf_exports(path):
    """(defined dynamic symbol names, version definition names) of an ELF64 little-endian file,
    or None when it cannot be read or parsed. Only the section headers are walked."""
    try:
        with open(path, "rb") as f:
            data = f.read()
    except OSError:
        return None
    try:
        if len(data) < 64 or data[:4] != b"\x7fELF" or data[4] != 2 or data[5] != 1:
            return None
        (e_shoff,) = struct.unpack_from("<Q", data, 0x28)
        (e_shentsize,) = struct.unpack_from("<H", data, 0x3A)
        (e_shnum,) = struct.unpack_from("<H", data, 0x3C)
        if e_shoff == 0 or e_shnum == 0 or e_shentsize < 64:
            return None
        secs = []
        for i in range(e_shnum):
            off = e_shoff + i * e_shentsize
            if off + 64 > len(data):
                return None
            secs.append(struct.unpack_from("<IIQQQQIIQQ", data, off))

        def _str(tab, off):
            end = data.index(b"\0", tab + off)
            return data[tab + off:end].decode("utf-8", "replace")

        defined, versions = set(), set()
        for (sh_name, sh_type, sh_flags, sh_addr, sh_offset, sh_size,
             sh_link, sh_info, sh_align, sh_entsize) in secs:
            if sh_type == 11 and sh_entsize >= 24:  # SHT_DYNSYM
                strtab = secs[sh_link][4]
                for j in range(sh_size // 24):
                    st_name, _info, _other, st_shndx = struct.unpack_from("<IBBH", data, sh_offset + j * 24)
                    if st_shndx != 0 and st_name:
                        defined.add(_str(strtab, st_name))
            elif sh_type == 0x6FFFFFFD:  # SHT_GNU_verdef
                strtab = secs[sh_link][4]
                pos, end = sh_offset, sh_offset + sh_size
                while pos + 20 <= end:
                    _v, _f, _n, cnt, _h, aux, nxt = struct.unpack_from("<HHHHIII", data, pos)
                    if aux == 0 or cnt == 0:
                        break
                    (vn_off,) = struct.unpack_from("<I", data, pos + aux)
                    versions.add(_str(strtab, vn_off))
                    if nxt == 0:
                        break
                    pos += nxt
        return defined, versions
    except (struct.error, IndexError, OverflowError, ValueError):
        return None


def read_needs(path):
    """The parsed FLATPAK-NEEDS at path (libs, syms, vers), or None when unreadable or malformed."""
    try:
        lines = open(path, encoding="utf-8", errors="replace").read().splitlines()
    except OSError:
        return None
    libs, syms, vers = [], set(), []
    for line in lines:
        p = line.split(" ")
        if len(p) == 2 and p[0] == "lib":
            libs.append(p[1])
        elif len(p) == 2 and p[0] == "sym":
            syms.add(p[1])
        elif len(p) == 3 and p[0] == "ver":
            vers.append((p[1], p[2]))
        elif line:
            return None
    return libs, syms, vers


def fits(needs, libdirs):
    """(True, None) when the runtime in libdirs provides everything needs asks for, else
    (False, reason): 'lib SONAME' absent, 'ver SONAME VERSION' not defined by SONAME,
    'sym NAME' exported by no needed library, or 'error:SONAME' for an unreadable library
    (the caller classes that as an error, never a fit)."""
    libs, syms, vers = needs
    exports = {}
    for soname in libs:
        if _HOOKS.get("hide-lib") == soname:  # test hook: treated as absent (cache bypassed by the caller)
            return (False, "lib " + soname)
        for d in libdirs:
            p = os.path.join(d, soname)
            if os.path.exists(p):
                ex = elf_exports(p)
                if ex is None:
                    return (False, "error:" + soname)
                exports[soname] = ex
                break
        else:
            return (False, "lib " + soname)
    for soname, ver in vers:
        if soname not in exports or ver not in exports[soname][1]:
            return (False, "ver %s %s" % (soname, ver))
    have = set()
    for names, _v in exports.values():
        have |= names
    for s in sorted(syms):
        if s not in have:
            return (False, "sym " + s)
    return (True, None)


def _fit_cache_key(runtime_files, libdirs, sonames):
    h = hashlib.sha256()
    h.update(os.path.realpath(runtime_files).encode())
    try:
        h.update(str(os.stat(runtime_files).st_mtime_ns).encode())
        for d in libdirs:  # a repaired library (even in place) must not hit a stale class
            h.update(str(os.stat(d).st_mtime_ns).encode() if os.path.exists(d) else b"missing")
        for soname in sonames:
            found = soname + ":missing"
            for d in libdirs:
                p = os.path.join(d, soname)
                if os.path.exists(p):
                    st = os.stat(p)
                    found = "%s:%d:%d" % (soname, st.st_mtime_ns, st.st_size)
                    break
            h.update(found.encode())
    except OSError:
        return None
    try:
        with open(MESA + "/MANIFEST", "rb") as f:
            h.update(f.read())
    except OSError:
        return None
    return h.hexdigest()


def runtime_class(runtime_files):
    """'current', 'compat', 'neither' or 'error', plus the reason (None when current fits): the
    first tree that fits wins; 'error' (unreadable needs or library) is never cached."""
    libdirs = [os.path.join(runtime_files, "lib/aarch64-linux-gnu"), os.path.join(runtime_files, "lib")]
    cur = read_needs(MESA + "/FLATPAK-NEEDS")
    if cur is None:
        return ("error", "current-needs")
    comp = read_needs(MESA + "/compat/FLATPAK-NEEDS")  # only an error if cur does not fit (below)
    sonames = list(dict.fromkeys(cur[0] + (comp[0] if comp else [])))
    try:
        home = pwd.getpwuid(os.getuid()).pw_dir
    except KeyError:
        home = None
    key = _fit_cache_key(runtime_files, libdirs, sonames) if home else None
    cache = os.path.join(home, ".cache/kestrel/flatpak-fit", key) if key and not _HOOKS.get("hide-lib") else None
    if cache:
        try:
            parts = open(cache).read().split(" ", 1)
            if parts[0].strip() in ("current", "compat", "neither"):
                return (parts[0].strip(), parts[1].strip() if len(parts) > 1 and parts[1].strip() != "-" else None)
        except (OSError, UnicodeDecodeError):
            pass
    ok, why = fits(cur, libdirs)
    if ok:
        result = ("current", None)
    else:
        if why.startswith("error:"):
            return ("error", why)
        if comp is None:
            return ("error", "compat-needs")
        ok2, why2 = fits(comp, libdirs)
        if ok2:
            result = ("compat", why)
        elif why2.startswith("error:"):
            return ("error", why2)
        else:
            result = ("neither", why2)
    if cache:
        try:
            os.makedirs(os.path.dirname(cache), mode=0o700, exist_ok=True)
            tmp = cache + ".tmp%d" % os.getpid()
            with open(tmp, "w") as f:
                f.write(result[0] + " " + (result[1] or "-") + "\n")
            os.rename(tmp, cache)
        except OSError:
            pass
    return result


# -- the plan for one start ---------------------------------------------------------------------
# gpu_plan() decides GPU-or-software for this start from the session state files, the app's own
# environment and the runtime fit (above); env_gpu()/env_software() build the exact environments;
# try_bind() places the trees and sockets with every failure falling back, never stopping the start.
# In root mode the launcher first re-execs through the file-capped helper (installed onto the rootfs
# by the root stage): this kernel has no user namespaces, so the mount phase needs real capabilities,
# which the helper lends via ambient caps while uid, domain and fds stay the session's.

VENUS_ICD = "/share/vulkan/icd.d/virtio_icd.aarch64.json"  # the Venus Vulkan driver's manifest in a tree
VA_NODE = "/dev/dri/renderD128"  # the video entry's render node in Venus sessions (the dma-heap device, kestrel-run's va_bindings)
SOCK_DIR = RUN  # both sockets' names inside the tree (no Flatpak entry sits at or above RUN)
_HELPER = "/usr/local/libexec/kestrel-bwrap-cap"
_HOOKS = {}       # KESTREL_FLATPAK_TEST hooks, parsed in main(): hide-lib:SONAME, fail-mount, no-video
_PLAN = None      # this start's gpu_plan result (set in main, read by the child in build())
_PLAN_MS = 0
_BIND_MS = 0
_ROOTFS_PREFIX = ""  # the system's host rootfs path from session-mode (root-mode translation)


def _read_session_mode():
    """session-mode parsed as {gpu, backend, rootfs}; missing or malformed gives what it could."""
    out = {}
    try:
        for line in open(RUN + "/session-mode", encoding="utf-8", errors="replace").read().splitlines():
            if "=" in line:
                k, v = line.split("=", 1)
                out[k.strip()] = v.strip()
    except OSError:
        pass
    return out


def _translate(p):
    """A bind source in guest paths: strips exactly the session-mode rootfs prefix in root mode;
    anything else is unchanged. Android names one data dir two ways, /data/user/0/<pkg> and
    /data/data/<pkg>, and Flatpak's fd readlinks arrive in the /data/data form, so both exact
    prefixes (and the /data/<pkg> spelling) are candidates."""
    pref = _ROOTFS_PREFIX
    if not pref:
        return p
    cands = [pref]
    for base in ("/data/user/0/", "/data/data/"):
        if pref.startswith(base):
            tail = pref[len(base):]
            cands += ["/data/user/0/" + tail, "/data/data/" + tail, "/data/" + tail]
            break
    for cand in cands:
        if p == cand:
            return "/"
        if p.startswith(cand + "/"):
            return p[len(cand):]
    return p


def _is_socket(path):
    try:
        return stat.S_ISSOCK(os.stat(path).st_mode)
    except OSError:
        return False


def gpu_plan(ops, env, command):
    """The plan for one start: mode, tree, video, root, notify, reason. First match wins."""
    sm = _read_session_mode()
    root = sm.get("backend") == "root"

    def software(reason, notify=False, cls="software"):
        return {"mode": "software", "tree": None, "video": False, "root": root,
                "notify": notify, "cls": cls, "reason": reason, "driver": "software"}

    base = os.path.basename(command[0]) if command else ""
    if not env.get("FLATPAK_ID") or base in ("xdg-dbus-proxy", "ldconfig"):
        return software("helper" if env.get("FLATPAK_ID") else "no-id")
    if sm.get("gpu") != "on":
        return software("session-software")
    try:
        if open(RUN + "/flatpak-gpu", encoding="utf-8", errors="replace").read().strip() == "off":
            return software("switch-off")
    except OSError:
        pass
    if env.get("KESTREL_FLATPAK_GPU") == "0":
        return software("app-opt-out")
    # the recorded driver: absent is the legacy Turnip reading; anything but turnip/venus is software
    driver = sm.get("driver", "turnip")
    if driver not in ("turnip", "venus"):
        return software("driver-unknown")
    venus = driver == "venus"
    # the session's own Venus self-test failed (kestrel-init fell back to software): so do Flatpak apps
    if venus and os.path.exists(RUN + "/venus-selftest-failed"):
        return software("venus-selftest-failed")
    if not os.path.exists(MESA + "/FLATPAK-NEEDS"):
        return software("tree-or-socket-missing")
    # Venus draws through the render server's socket (the allocator is only the video driver's, below);
    # Turnip through the allocator
    if not _is_socket(RUN + ("/venus-vtest" if venus else "/kestrel-alloc")):
        return software("tree-or-socket-missing")
    runtime_files = None
    for a, v, _p in ops:
        if len(v) == 2 and v[1] == "/usr":
            if a in ("--bind-fd", "--ro-bind-fd"):
                try:
                    runtime_files = fd_source(int(v[0]))
                except (ValueError, OSError):
                    runtime_files = None
            elif a in ("--bind", "--ro-bind", "--bind-try", "--ro-bind-try", "--dev-bind", "--dev-bind-try"):
                runtime_files = _translate(v[0])
            if runtime_files:
                break
    if not runtime_files:
        return software("no-runtime")
    cls, why = runtime_class(runtime_files)
    if cls == "error":
        return software("fit-error:" + str(why), cls="error")
    if cls == "neither":
        return software("neither:" + str(why), notify=True, cls="neither")
    tree = MESA if cls == "current" else MESA + "/compat"
    if cls == "compat" and not os.path.exists(tree + "/FLATPAK-NEEDS"):
        return software("compat-missing")
    if venus and not os.path.isfile(tree + VENUS_ICD):
        return software("venus-manifest-missing")  # never Turnip: a Venus session has no kgsl to reach
    libdirs = (os.path.join(runtime_files, "lib/aarch64-linux-gnu"), os.path.join(runtime_files, "lib"))
    video = (os.path.isfile(TOOLS_LIB + "/dri/kestrel_drv_video.so")
             and _is_socket(RUN + "/kestrel-video")
             and (not venus or (_is_socket(RUN + "/kestrel-alloc")  # the video driver's allocator
                                and os.path.exists(VA_NODE)))  # libva opens the display node
             and not _HOOKS.get("no-video")
             and any(os.path.exists(os.path.join(d, "libva.so.2")) for d in libdirs))
    return {"mode": "gpu", "tree": tree, "video": video, "root": root, "notify": False,
            "cls": cls, "reason": why if why else "-", "driver": driver}


def _strip_paths(value, prefixes):
    # exact folder or below it only (a sibling like /opt/kestrel/mesa2 is the app's own entry)
    return [p for p in (value or "").split(":")
            if p and not any(p == k or p.startswith(k + "/") for k in prefixes)]


def env_software(env):
    """The software environment: Kestrel's folders and variables out, the app's own kept."""
    e = dict(env)
    e.pop("KESTREL_BWRAP_CAPPED", None)  # the launcher's own guard var never reaches the app
    for k in ("VTEST_SOCKET_NAME", "VN_PERF", "VK_DRIVER_FILES", "__EGL_VENDOR_LIBRARY_FILENAMES", "DRIRC_CONFIGDIR",
              "__GLX_VENDOR_LIBRARY_NAME", "MESA_LOADER_DRIVER_OVERRIDE", "KESTREL_ALLOC_SOCKET",
              "LIBVA_DRIVER_NAME", "LIBVA_DRIVERS_PATH", "KESTREL_VIDEO_SOCKET", "MESA_VK_WSI_DEBUG"):
        e.pop(k, None)
    e["GALLIUM_DRIVER"] = "llvmpipe"
    e["LIBGL_ALWAYS_SOFTWARE"] = "1"
    paths = _strip_paths(e.get("LD_LIBRARY_PATH"), (MESA,))
    if paths:
        e["LD_LIBRARY_PATH"] = ":".join(paths)
    else:
        e.pop("LD_LIBRARY_PATH", None)
    if e.get("LD_PRELOAD"):
        keep = [p for p in e["LD_PRELOAD"].split(":") if p and os.path.basename(p) != "libkestrel-root.so"]
        if keep:
            e["LD_PRELOAD"] = ":".join(keep)
        else:
            e.pop("LD_PRELOAD", None)
    return e


def env_gpu(env, plan):
    """The GPU environment for this start's plan: the chosen tree first, then the app's own."""
    e = dict(env)
    e.pop("KESTREL_BWRAP_CAPPED", None)  # the launcher's own guard var never reaches the app
    tree = plan["tree"]
    keep = _strip_paths(e.get("LD_LIBRARY_PATH"), (MESA,))
    e["LD_LIBRARY_PATH"] = ":".join([tree + "/lib/aarch64-linux-gnu", tree + "/lib"] + keep)
    venus = plan.get("driver") == "venus"
    e["VK_DRIVER_FILES"] = tree + (VENUS_ICD if venus else "/share/vulkan/icd.d/freedreno_icd.aarch64.json")
    e["__EGL_VENDOR_LIBRARY_FILENAMES"] = tree + "/share/glvnd/egl_vendor.d/50_kestrel.json"
    e["DRIRC_CONFIGDIR"] = tree + "/share/drirc.d"
    e["__GLX_VENDOR_LIBRARY_NAME"] = "kestrel"
    e["MESA_LOADER_DRIVER_OVERRIDE"] = "zink"
    e["GALLIUM_DRIVER"] = "zink"
    e.pop("LIBGL_ALWAYS_SOFTWARE", None)
    if venus:
        # the render server's socket, no allocator for drawing, no render node (the Venus device has none)
        e["VTEST_SOCKET_NAME"] = SOCK_DIR + "/venus-vtest"
        e["VN_PERF"] = "no_fence_feedback"
        e["MESA_VK_WSI_DEBUG"] = "sw"  # no linux-dmabuf global in a Venus session: Vulkan WSI presents through shm
        e.pop("KESTREL_ALLOC_SOCKET", None)
        e.pop("KWIN_RENDER_NODES", None)
    else:
        e["KESTREL_ALLOC_SOCKET"] = SOCK_DIR + "/kestrel-alloc"
    if plan["video"]:
        e["LIBVA_DRIVER_NAME"] = "kestrel"
        e["LIBVA_DRIVERS_PATH"] = TOOLS_LIB + "/dri"
        e["KESTREL_VIDEO_SOCKET"] = SOCK_DIR + "/kestrel-video"
    else:
        for k in ("LIBVA_DRIVER_NAME", "LIBVA_DRIVERS_PATH", "KESTREL_VIDEO_SOCKET", "MESA_VK_WSI_DEBUG"):
            e.pop(k, None)
    if plan["root"]:
        pre = TOOLS_LIB + "/libkestrel-root.so"
        rest = [p for p in e.get("LD_PRELOAD", "").split(":") if p and p != pre]
        e["LD_PRELOAD"] = ":".join([pre] + rest)
    return e


def try_bind(src, dest):
    """Binds src at dest in the tree, or False (never raises, never ends the process)."""
    try:
        if _HOOKS.get("fail-mount") and src in (MESA, MESA + "/compat"):
            return False
        src = _translate(src)
        st = os.stat(src)
    except OSError:
        return False
    if dest in ("/usr", "/app") or dest.startswith(("/usr/", "/app/")):
        return False
    path = inside(dest)
    try:
        if below_bind(dest):
            return os.path.samefile(path, src)
        cur = root
        for part in path[len(root) + 1:].split("/"):
            cur = cur + "/" + part
            if os.path.islink(cur):
                return False
        mount_point(path, stat.S_ISDIR(st.st_mode))
        if libc.mount(os.fsencode(src), os.fsencode(path), None, MS_BIND | MS_REC, None) != 0:
            return False
    except OSError:
        return False
    bound.append(dest)
    return True


def _helper_argv(sm, argv):
    """[helper, *bwrap-args] when this start must re-exec through the capped helper (root
    backend, guard var unset), else None — the guard makes a cap-less helper fail safe."""
    if sm.get("backend") == "root" and not os.environ.get("KESTREL_BWRAP_CAPPED"):
        return [_HELPER] + list(argv)
    return None


def _rootfs_prefix(sm):
    """The host rootfs path bind sources are translated by, root mode only (trap mode's Burrow
    already hands guest paths, and translation must never apply there)."""
    return sm.get("rootfs", "").rstrip("/") if sm.get("backend") == "root" else ""


def _drop_caps():
    """Drops every capability gained through the helper (ambient, then the sets) and sets
    no_new_privs, so the app command inherits none of the helper's privilege. Callable before
    seccomp filters are installed; failures are reported on stderr, never raised."""
    failed = []
    try:
        if libc.prctl(47, 4, 0, 0, 0) != 0:  # PR_CAP_AMBIENT, PR_CAP_AMBIENT_CLEAR_ALL
            failed.append("ambient")
    except Exception:
        failed.append("ambient")
    try:
        hdr = _CapHdr(0x20080522, 0)  # _LINUX_CAPABILITY_VERSION_3
        data = (_CapData * 2)()
        # SYS_capset is 91 in the asm-generic table (arm64 guests; 126 would be sched_get_priority_min)
        if libc.syscall(91, ctypes.byref(hdr), ctypes.byref(data)) != 0:
            failed.append("capset")
    except Exception:
        failed.append("capset")
    try:
        if libc.prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0:
            failed.append("no_new_privs")
    except Exception:
        failed.append("no_new_privs")
    if failed:
        sys.stderr.write("kestrel-bwrap: could not drop capabilities (%s)\n" % ",".join(failed))
    # ambient or set failures mean the app could inherit privilege: fail closed (the caller exits the start)
    return not any(f in failed for f in ("ambient", "capset"))


def build():
    _r = libc.unshare(CLONE_NEWNS | CLONE_NEWUSER)
    if _r != 0:
        # no user namespaces on this kernel (root mode): the helper's ambient caps carry the mount ns alone
        _r = libc.unshare(CLONE_NEWNS)
    check(_r, "unshare")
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
    # GPU placement, after Flatpak's own operations: the chosen Mesa tree and the sockets beside
    # the runtime and the app, never inside them. Any failure here falls back to software in this
    # child (the environment below is what execve runs with); the start itself never fails for it.
    global env, _BIND_MS
    _bt0 = time.monotonic()
    if _PLAN and _PLAN["mode"] == "gpu" and _PLAN.get("driver") == "venus":
        # Venus: the tree and the render server's socket are the prerequisites (either failing is
        # software for this app, never Turnip); the allocator socket and the tools library serve only
        # the video driver, so their failure drops only the video variables. Root mode needs the tools
        # library for its preload, so there it stays a prerequisite.
        ok = try_bind(_PLAN["tree"], _PLAN["tree"]) and try_bind(RUN + "/venus-vtest", SOCK_DIR + "/venus-vtest")
        tok = True
        if ok and (_PLAN["video"] or _PLAN["root"]):
            tok = try_bind(TOOLS_LIB, TOOLS_LIB)
        vok = ok and tok and _PLAN["video"]
        if vok:  # the video group: the allocator, the video socket and the VA display node (same path in the app)
            vok = try_bind(RUN + "/kestrel-alloc", SOCK_DIR + "/kestrel-alloc") \
                and try_bind(RUN + "/kestrel-video", SOCK_DIR + "/kestrel-video") \
                and try_bind(VA_NODE, VA_NODE)
        if not ok or (_PLAN["root"] and not tok):
            env = env_software(env)
            _PLAN["video"] = False
            _PLAN["reason"] = "bind-failed"
        elif _PLAN["video"] and not vok:
            for _k in ("LIBVA_DRIVER_NAME", "LIBVA_DRIVERS_PATH", "KESTREL_VIDEO_SOCKET", "MESA_VK_WSI_DEBUG"):
                env.pop(_k, None)
            _PLAN["video"] = False
            _PLAN["reason"] = "video-bind-failed"
    elif _PLAN and _PLAN["mode"] == "gpu":
        ok = try_bind(_PLAN["tree"], _PLAN["tree"]) and try_bind(RUN + "/kestrel-alloc", SOCK_DIR + "/kestrel-alloc")
        tok = True
        if ok and (_PLAN["video"] or _PLAN["root"]):
            tok = try_bind(TOOLS_LIB, TOOLS_LIB)
        if ok and tok and _PLAN["video"]:
            if not try_bind(RUN + "/kestrel-video", SOCK_DIR + "/kestrel-video"):
                for _k in ("LIBVA_DRIVER_NAME", "LIBVA_DRIVERS_PATH", "KESTREL_VIDEO_SOCKET", "MESA_VK_WSI_DEBUG"):
                    env.pop(_k, None)
        if not ok or (_PLAN["root"] and not tok):
            env = env_software(env)
            _PLAN["video"] = False
            _PLAN["reason"] = "bind-failed"  # the debug line names why the start fell back
        elif _PLAN["video"] and not tok:
            for _k in ("LIBVA_DRIVER_NAME", "LIBVA_DRIVERS_PATH", "KESTREL_VIDEO_SOCKET", "MESA_VK_WSI_DEBUG"):
                env.pop(_k, None)
            _PLAN["video"] = False
            _PLAN["reason"] = "video-bind-failed"
    _BIND_MS = int((time.monotonic() - _bt0) * 1000)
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

    for fd in opt["seccomp"]:
        prog = read_fd(fd)
        os.close(fd)
        if len(prog) == 0 or len(prog) % 8:
            die("Invalid seccomp data, must be multiple of 8")
        buf = ctypes.create_string_buffer(prog, len(prog))
        fprog = _SockFprog(len(prog) // 8, ctypes.cast(buf, ctypes.c_void_p))
        check(libc.prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, ctypes.byref(fprog), 0, 0), "Unable to apply seccomp filter")


def remove_tree():
    mine = str(os.getpid())
    for name in os.listdir(base):
        if name == mine or (name.startswith(mine + ".") and name != mine + ".lock"):
            rmtree(base + "/" + name)
    rmtree("%s/%s.lock" % (base, mine))  # still locked by this process: no cleaner takes it meanwhile


# -- the notice --------------------------------------------------------------------------------

NOTICE = ("Its Flatpak runtime is too old for the GPU on Kestrel, or lacks a library the GPU driver "
          "needs, so it draws in software. A newer version of the app, or the system's own package, is faster.")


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
        summary = "%s cannot use the GPU" % name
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


FORWARDED = (signal.SIGTERM, signal.SIGINT, signal.SIGHUP, signal.SIGQUIT, signal.SIGUSR1, signal.SIGUSR2)


def main():
    global args, base, child, command, counter, env, lock_fd, opt, ops, perms, root
    global _HOOKS, _PLAN, _PLAN_MS, _ROOTFS_PREFIX

    # before parsing: Flatpak passes its options as --args FD, and parsing reads and closes that fd;
    # the root-mode helper re-exec must therefore happen first, with the fd still open in the child
    _sm = _read_session_mode()
    _ROOTFS_PREFIX = _rootfs_prefix(_sm)
    _ha = _helper_argv(_sm, sys.argv[1:])
    if _ha:
        try:
            os.execv(_ha[0], _ha)
        except OSError:
            pass  # no helper installed: the start then fails at unshare, as it did before the helper existed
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


    own_dir(TOP, 0o1777)
    base = "%s/%d" % (TOP, os.getuid())
    own_dir(base, 0o700)
    clean_stale()
    lock_fd = take_lock()
    root = "%s/%d" % (base, os.getpid())
    counter = [0]
    for _t in env.get("KESTREL_FLATPAK_TEST", "").split(","):
        if _t.startswith("hide-lib:"):
            _HOOKS["hide-lib"] = _t[len("hide-lib:"):]
        elif _t in ("fail-mount", "no-video"):
            _HOOKS[_t] = True
    _t0 = time.monotonic()
    try:
        _PLAN = gpu_plan(ops, env, command)
    except Exception:
        # a plan failure must never stop the app from starting: software drawing instead
        _PLAN = {"mode": "software", "tree": None, "video": False, "root": _sm.get("backend") == "root",
                 "notify": False, "cls": "software", "reason": "plan-error", "driver": "software"}
    _PLAN_MS = int((time.monotonic() - _t0) * 1000)
    env = env_gpu(env, _PLAN) if _PLAN["mode"] == "gpu" else env_software(env)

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
            if os.environ.get("KESTREL_BWRAP_CAPPED") and not _drop_caps():
                raise SystemExit(1)  # before seccomp: the filter could block the capset/prctl calls
            install_filters()
        except SystemExit:
            os._exit(1)
        except Exception as e:  # a tree that cannot be built ends like bwrap's
            sys.stderr.write("bwrap: %s\n" % e)
            os._exit(1)
        if env.get("KESTREL_FLATPAK_DEBUG") == "1" and _PLAN:
            sys.stderr.write("kestrel-bwrap: class=%s driver=%s tree=%s video=%s reason=%s added_ms=%d helper=%s\n" % (
                _PLAN["cls"], _PLAN.get("driver", "software"), _PLAN["tree"], _PLAN["video"], _PLAN["reason"],
                _PLAN_MS + _BIND_MS, "on" if os.environ.get("KESTREL_BWRAP_CAPPED") else "off"))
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
    # the sandbox has its own credential copy: the waiting parent needs none of the helper's
    # capabilities, and the notification it starts next must not inherit them either
    if os.environ.get("KESTREL_BWRAP_CAPPED"):
        _drop_caps()
    code = 1
    try:
        for fd in (opt["info"], opt["status"]):
            if fd is not None:
                os.write(fd, ('{ "child-pid": %d }\n' % pid).encode())
        if opt["info"] is not None:
            os.close(opt["info"])
        # an app's start, not Flatpak's own helpers (ldconfig, triggers, xdg-dbus-proxy) run the same way
        if _PLAN and _PLAN["notify"]:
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


if __name__ == "__main__":
    main()
