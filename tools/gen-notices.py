#!/usr/bin/env python3
"""Writes Kestrel's third-party notices and the licences page's data from one list.

    tools/gen-notices.py            # writes THIRD-PARTY-NOTICES.md and licenses/generated/
    tools/gen-notices.py --check    # regenerates into a temporary folder; fails when the committed files differ
    tools/gen-notices.py --extra private/licenses/components.tsv --cargo private/share --out private/licenses/generated
    tools/gen-notices.py --play     # only the Google Play variant's extra components: licenses/play/generated/

Input: licenses/components.tsv (the hand-kept components no lock file shows) and every Rust crate used to build the
compositor's library, from `cargo metadata --locked --all-features --filter-platform aarch64-linux-android` of
compositor/ (reachable from the package through other than dev-dependencies). It needs compositor/prepare-smithay.sh to
have run (cargo reads the patched Smithay folder). A crate's texts are its own LICENSE*, LICENCE*, COPYING*, COPYRIGHT*,
NOTICE* and UNLICENSE* files from its package folder and from a LICENSES/, LICENSE/ or license/ folder one level down; a
crate that ships no licence text gets the copyright line of its project, licenses/texts/crates/<name>.txt (required),
and the standard text of each licence its licence field names, from licenses/texts/spdx/<id>.txt, and is listed by
name ("no licence file shipped"). A path crate must be one of the build's own (own-crates.txt beside the components
list, by name: left out) or have a hand-kept row of the same id (Smithay); any other fails.

Output: THIRD-PARTY-NOTICES.md (the hand-kept part, then the crates, then which text applies to which component) and
licenses/generated/, which the app packs as assets/licenses/: index.tsv (the components in the APK: id, name,
version, licence, source, text files), texts/ (each distinct text once, named by its sha256) and LICENSE.txt (a copy
of the tree's LICENSE: Kestrel's own licence, the page's first row).

Both writing and --check compare the hand-kept versions with the pins the build uses (PINS below: the build scripts'
tags, mesa/version.sh and mesa/package.lock, compositor/Cargo.toml and prepare-smithay.sh, rust-toolchain.toml and the
rustc it selects, the NDK of app/build.gradle.kts and the scripts, the runtime submodule's commit) and fail on a
mismatch. They also read app/gradle.lockfile (Gradle dependency locking of releaseRuntimeClasspath, the libraries the
APK packs) and fail when an artifact there has no row with id group:name and that version, or when a dependency of
app/build.gradle.kts (implementation, api, runtimeOnly with "group:name:version") is not in the lockfile.

--play: the Google Play variant's own libraries: licenses/play/components.tsv's rows, which must cover every artifact of
app/gradle-play.lockfile that licenses/components.tsv does not (and nothing the lock file lacks), into
licenses/play/generated/ (index.tsv and texts/; the Play build packs them as assets/licenses-extra/). The plain run and
--check cover it as well as the standard files; the standard files are not changed by it.

--extra TSV --cargo DIR --out DIR: the private build's own components: TSV's rows and the crates of DIR that the
compositor does not link, into DIR's index and texts only (no notices file). Python 3 standard library only.
"""
import hashlib, json, os, re, shutil, subprocess, sys, tempfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
TARGET = "aarch64-linux-android"
COLUMNS = ["id", "name", "version", "licence", "source", "apk", "texts"]
LICENCE_FILES = ("LICENSE", "LICENCE", "COPYING", "COPYRIGHT", "NOTICE", "UNLICENSE")
# the files that hold a licence's text (a COPYRIGHT or NOTICE file alone names holders, not the terms)
LICENCE_TEXTS = ("LICENSE", "LICENCE", "COPYING", "UNLICENSE")
# folders one level down that hold a crate's licence files
LICENCE_DIRS = ("LICENSES", "LICENSE", "LICENCES", "LICENCE")
LOCKFILE = os.path.join("app", "gradle.lockfile")
PLAY_LOCKFILE = os.path.join("app", "gradle-play.lockfile")
PLAY_TSV = os.path.join(ROOT, "licenses", "play", "components.tsv")
PLAY_OUT = os.path.join(ROOT, "licenses", "play", "generated")
LOCKED_CONF = "releaseRuntimeClasspath"
GRADLE_DEP = re.compile(r'^\s*(?:implementation|api|runtimeOnly)\("([^":]+):([^":]+):([^":"]+)"\)')


class Fail(Exception):
    pass


def rel(p):
    return os.path.relpath(p, ROOT)


def read_tsv(path):
    """The rows of a components list; text paths become absolute (relative to the list's folder)."""
    rows = []
    base = os.path.dirname(os.path.abspath(path))
    with open(path, encoding="utf-8") as f:
        for n, line in enumerate(f, 1):
            line = line.rstrip("\n")
            if not line.strip() or line.startswith("#"):
                continue
            cols = line.split("\t")
            if len(cols) != len(COLUMNS):
                raise Fail(f"{rel(path)}:{n}: {len(cols)} columns, want {len(COLUMNS)} ({', '.join(COLUMNS)})")
            r = dict(zip(COLUMNS, cols))
            if r["apk"] not in ("yes", "no"):
                raise Fail(f"{rel(path)}:{n}: apk is '{r['apk']}', want yes or no")
            if not r["id"] or not r["name"] or not r["licence"] or not r["texts"]:
                raise Fail(f"{rel(path)}:{n}: id, name, licence and texts must not be empty")
            r["files"] = []
            for t in r["texts"].split(","):
                p = os.path.normpath(os.path.join(base, t.strip()))
                if not os.path.isfile(p):
                    raise Fail(f"{rel(path)}:{n}: text {t} not found")
                r["files"].append(p)
            rows.append(r)
    ids = [r["id"] for r in rows]
    dup = sorted({i for i in ids if ids.count(i) > 1})
    if dup:
        raise Fail(f"{rel(path)}: ids listed twice: {', '.join(dup)}")
    return rows


def title(name, version):
    """The name as the page and the notices show it: {version} puts the version in, else it follows the name."""
    if "{version}" in name:
        return name.replace("{version}", version)
    return f"{name} {version}" if version else name


def spdx_ids(expr):
    return [t for t in re.split(r"[\s()/]+", expr) if t and t not in ("OR", "AND", "WITH")]


def own_crates(tsv):
    """The build's own path crates, by name: own-crates.txt beside the components list (one name a line, # comments)."""
    p = os.path.join(os.path.dirname(os.path.abspath(tsv)), "own-crates.txt")
    if not os.path.isfile(p):
        raise Fail(f"{rel(p)} is missing (the names of the build's own path crates)")
    with open(p, encoding="utf-8") as f:
        return {l.strip() for l in f if l.strip() and not l.startswith("#")}


def licence_files(folder):
    """A crate's own licence files: in its package folder and one level down in a LICENSES/ (or license/) folder."""
    found = []
    for f in os.listdir(folder):
        p = os.path.join(folder, f)
        if os.path.isfile(p) and f.upper().startswith(LICENCE_FILES):
            found.append(p)
        elif os.path.isdir(p) and f.upper() in LICENCE_DIRS:
            found += [os.path.join(p, g) for g in os.listdir(p) if os.path.isfile(os.path.join(p, g))]
    return sorted(found)


def crates(cargo_dir, hand_ids, own):
    """The crates used to build cargo_dir's package, sorted: dicts with name, version, licence, source, files, fallback."""
    try:
        out = subprocess.run(["cargo", "metadata", "--format-version", "1", "--locked", "--all-features",
                              "--filter-platform", TARGET], cwd=cargo_dir, check=True, capture_output=True, text=True).stdout
    except FileNotFoundError:
        raise Fail("cargo not found")
    except subprocess.CalledProcessError as e:
        raise Fail(f"cargo metadata in {rel(cargo_dir)} failed (did compositor/prepare-smithay.sh run?):\n{e.stderr.strip()}")
    meta = json.loads(out)
    pkgs = {p["id"]: p for p in meta["packages"]}
    nodes = {n["id"]: n for n in meta["resolve"]["nodes"]}
    root = meta["resolve"]["root"]
    seen, stack = set(), [root]
    while stack:
        i = stack.pop()
        if i in seen:
            continue
        seen.add(i)
        for d in nodes[i]["deps"]:
            if any(k["kind"] != "dev" for k in d["dep_kinds"]):
                stack.append(d["pkg"])
    spdx = os.path.join(ROOT, "licenses", "texts", "spdx")
    result = []
    for i in seen - {root}:
        p = pkgs[i]
        if p["source"] is None:
            # a path crate: the build's own code (allow-listed by name), or one with a hand-kept row (Smithay)
            if p["name"] in own or p["name"] in hand_ids:
                continue
            raise Fail(f"path crate {p['name']} ({p.get('license') or 'no licence field'}) is neither one of the build's own "
                       f"(own-crates.txt) nor a hand-kept row with id {p['name']}")
        folder = os.path.dirname(p["manifest_path"])
        files = licence_files(folder)
        licence = p.get("license") or ""
        fallback = False
        if not any(os.path.basename(f).upper().startswith(LICENCE_TEXTS) for f in files):
            note = os.path.join(ROOT, "licenses", "texts", "crates", f"{p['name']}.txt")
            if not os.path.isfile(note):
                raise Fail(f"crate {p['name']} {p['version']} ships no licence text: put its project's copyright line "
                           f"into {rel(note)}")
            std = [os.path.join(spdx, f"{s}.txt") for s in spdx_ids(licence) if os.path.isfile(os.path.join(spdx, f"{s}.txt"))]
            if not std:
                raise Fail(f"crate {p['name']} {p['version']} ({licence or 'no licence field'}) ships no licence text "
                           f"and licenses/texts/spdx has none of its licences")
            files = files + [note] + std
            fallback = True
        result.append({"id": f"{p['name']}@{p['version']}", "name": p["name"], "version": p["version"],
                       "licence": licence, "source": p.get("repository") or f"https://crates.io/crates/{p['name']}",
                       "files": files, "fallback": fallback})
    result.sort(key=lambda c: (c["name"], c["version"]))
    return result


class Texts:
    """Each distinct text once, named by its sha256, with the components it applies to."""

    def __init__(self):
        self.data, self.users = {}, {}

    def add(self, path, user):
        with open(path, "rb") as f:
            b = f.read()
        name = hashlib.sha256(b).hexdigest() + ".txt"
        self.data[name] = b
        self.users.setdefault(name, [])
        if user not in self.users[name]:
            self.users[name].append(user)
        return name


def write_out(out, entries, texts, licence=None):
    """index.tsv and texts/ of the components in the APK; [licence]: Kestrel's own LICENSE, copied as LICENSE.txt."""
    os.makedirs(os.path.join(out, "texts"), exist_ok=True)
    with open(os.path.join(out, "index.tsv"), "w", encoding="utf-8", newline="\n") as f:
        f.write("# Generated by tools/gen-notices.py: id, name, version, licence, source, texts (in texts/)\n")
        for e in entries:
            f.write("\t".join([e["id"], e["name"], e["version"], e["licence"], e["source"], ",".join(e["names"])]) + "\n")
    used = {n for e in entries for n in e["names"]}
    for n in sorted(used):
        with open(os.path.join(out, "texts", n), "wb") as f:
            f.write(texts.data[n])
    if licence:
        shutil.copyfile(licence, os.path.join(out, "LICENSE.txt"))


def link(path):
    return f"[{os.path.basename(path)}]({path})"


def notices(hand, crate_list, hand_names, texts, fallback):
    L = ["# Third-party notices", "",
         "Kestrel is free software under the GNU General Public License, version 3 or (at your option) any later version",
         "(`LICENSE`). It contains, or packs into its APK, the third-party components below. This file and the app's",
         "licences page (Settings, About, Open-source licences) are generated from one list by `tools/gen-notices.py`:",
         "the hand-kept part from `licenses/components.tsv`, the crates from the Rust crates used to build the",
         "compositor's library (`compositor/Cargo.lock`). The texts of the components in the APK are in",
         "`licenses/generated/texts/`, each distinct text once, named by its sha256; the app shows the same files.", "",
         "## Hand-kept components", "",
         "| Component | Version | Licence | Source | In the APK | Licence texts |",
         "|---|---|---|---|---|---|"]
    for r in hand:
        files = ", ".join(link(p) for p in hand_names[r["id"]])
        L.append(f"| {title(r['name'], r['version'])} | {r['version'] or '-'} | {r['licence']} | {r['source']} | {r['apk']} | {files} |")
    L += ["", "## Rust crates", "",
          "Every crate used to build `libkestrel_compositor.so` (target `aarch64-linux-android`, build and normal",
          "dependencies, all features).", "",
          "| Crate | Version | Licence | Source | In the APK | Licence texts |",
          "|---|---|---|---|---|---|"]
    for c in crate_list:
        files = ", ".join(link(f"licenses/generated/texts/{n}") for n in c["names"])
        L.append(f"| {c['name']} | {c['version']} | {c['licence']} | {c['source']} | yes | {files} |")
    if fallback:
        L += ["", "### No licence file shipped", "",
              "These crates' packages hold no licence text; their project's copyright line (`licenses/texts/crates/`) and the",
              "standard text of each licence their licence field names (`licenses/texts/spdx/`) are used:", ""]
        L += [f"- {c['name']} {c['version']} ({c['licence']})" for c in fallback]
    L += ["", "## Licence texts", "", "Which components each text in `licenses/generated/texts/` applies to.", "",
          "| Text | First line | Components |", "|---|---|---|"]
    for n in sorted(texts.users):
        first = next((l.strip() for l in texts.data[n].decode("utf-8", "replace").splitlines() if l.strip()), "")
        first = first.replace("|", "\\|")[:80]
        L.append(f"| {link('licenses/generated/texts/' + n)} | {first} | {', '.join(texts.users[n])} |")
    return "\n".join(L) + "\n"


def read_lock(lockfile):
    """The (group:name, version) pairs of the locked releaseRuntimeClasspath in [lockfile]."""
    locked = set()
    try:
        with open(os.path.join(ROOT, lockfile), encoding="utf-8") as f:
            for n, line in enumerate(f, 1):
                line = line.strip()
                if not line or line.startswith("#") or line.startswith("empty="):
                    continue
                coord, _, confs = line.partition("=")
                parts = coord.split(":")
                if len(parts) != 3:
                    raise Fail(f"{lockfile}:{n}: not group:name:version=configurations")
                if LOCKED_CONF in confs.split(","):
                    locked.add((f"{parts[0]}:{parts[1]}", parts[2]))
    except FileNotFoundError:
        raise Fail(f"{lockfile} is missing (cd app && gradle dependencies --configuration {LOCKED_CONF} --write-locks)")
    if not locked:
        raise Fail(f"{lockfile} locks nothing for {LOCKED_CONF}")
    return locked


def check_gradle(hand):
    """Every artifact of the locked releaseRuntimeClasspath (app/gradle.lockfile) has a row of that version, and every
    dependency of app/build.gradle.kts is in the lockfile (a dependency added without --write-locks fails here too)."""
    rows = {(r["id"], r["version"]) for r in hand}
    locked = read_lock(LOCKFILE)
    missing = sorted(f"{i}:{v}" for i, v in locked - rows)
    if missing:
        raise Fail(f"{LOCKFILE}: artifacts the APK packs without a row in licenses/components.tsv (id group:name, that "
                   "version): " + ", ".join(missing))
    unlocked = []
    with open(os.path.join(ROOT, "app", "build.gradle.kts"), encoding="utf-8") as f:
        for line in f:
            m = GRADLE_DEP.match(line)
            if m and (f"{m.group(1)}:{m.group(2)}", m.group(3)) not in locked:
                unlocked.append(f"{m.group(1)}:{m.group(2)}:{m.group(3)}")
    if unlocked:
        raise Fail(f"app/build.gradle.kts dependencies not in {LOCKFILE} for {LOCKED_CONF} (cd app && gradle dependencies "
                   f"--configuration {LOCKED_CONF} --write-locks): " + ", ".join(unlocked))


def grab(path, pattern, what):
    """Group 1 of the first line of ROOT/path that matches pattern."""
    try:
        with open(os.path.join(ROOT, path), encoding="utf-8") as f:
            for line in f:
                m = re.search(pattern, line)
                if m:
                    return m.group(1)
    except FileNotFoundError:
        raise Fail(f"{path} is missing (it pins {what})")
    raise Fail(f"{path}: no line pins {what} (/{pattern}/)")


def run(args, what):
    try:
        return subprocess.run(args, cwd=ROOT, check=True, capture_output=True, text=True).stdout.strip()
    except (FileNotFoundError, subprocess.CalledProcessError) as e:
        raise Fail(f"{' '.join(args)} failed (it gives {what}): {getattr(e, 'stderr', '') or e}")


def burrow_commit():
    """The runtime submodule's commit: the checked-out one (what is built and committed), else the tree's gitlink."""
    sub = os.path.join(ROOT, "runtime", "upstream")
    if os.path.exists(os.path.join(sub, ".git")):
        return run(["git", "-C", sub, "rev-parse", "HEAD"], "Burrow's commit")
    out = run(["git", "ls-tree", "HEAD", "runtime/upstream"], "Burrow's commit").split()
    if len(out) < 3:
        raise Fail("runtime/upstream: no submodule commit")
    return out[2]


def ndk_in_use():
    """The NDK the native build uses when ANDROID_NDK_HOME names one (else the scripts' default, checked above)."""
    home = os.environ.get("ANDROID_NDK_HOME")
    if not home:
        return ndk_major("app/build-native.sh", r"^NDK=.*/ndk/(\d+)\.")
    return ndk_major(os.path.join(home, "source.properties"), r"^Pkg\.Revision\s*=\s*(\d+)\.")


def ndk_major(path, pattern):
    return "r" + grab(path, pattern, "the NDK")


# The hand-kept versions and where the build pins them: id -> [(where, function giving the pinned value)]. A row's version
# must equal each pinned value, or be a prefix of seven or more characters of a commit.
PINS = {
    "burrow": [("runtime/upstream (submodule commit)", burrow_commit)],
    "mesa": [("mesa/version.sh MESA_VERSION", lambda: grab("mesa/version.sh", r"^MESA_VERSION=(\S+)", "Mesa's version")),
             ("mesa/package.lock MESA_DEB", lambda: grab("mesa/package.lock", r"^MESA_DEB=kestrel-mesa_([^-_]+)-", "the Mesa package"))],
    "smithay": [("compositor/Cargo.toml rev", lambda: grab("compositor/Cargo.toml", r'^smithay\s*=.*\brev\s*=\s*"([0-9a-f]+)"', "Smithay")),
                ("compositor/prepare-smithay.sh REV", lambda: grab("compositor/prepare-smithay.sh", r"^REV=([0-9a-f]+)", "Smithay"))],
    "libxkbcommon": [("tools/build-xkbcommon.sh TAG", lambda: grab("tools/build-xkbcommon.sh", r"^TAG=xkbcommon-(\S+)", "libxkbcommon"))],
    "zstd": [("app/build-native.sh clone-pinned tag", lambda: grab("app/build-native.sh", r"clone-pinned\.sh \S+ https://github\.com/facebook/zstd\.git v(\S+)", "zstd"))],
    "rust-std": [("rust-toolchain.toml channel", lambda: grab("rust-toolchain.toml", r'^channel\s*=\s*"([^"]+)"', "the Rust toolchain")),
                 ("rustc --version (in the tree)", lambda: re.match(r"rustc (\S+)", run(["rustc", "--version"], "the Rust version")).group(1))],
    "bionic": [("app/build.gradle.kts ndkVersion", lambda: ndk_major("app/build.gradle.kts", r'ndkVersion\s*=\s*"(\d+)\.')),
               ("app/build-native.sh NDK", lambda: ndk_major("app/build-native.sh", r"^NDK=.*/ndk/(\d+)\.")),
               ("tools/build-xkbcommon.sh NDK", lambda: ndk_major("tools/build-xkbcommon.sh", r"^NDK=.*/ndk/(\d+)\.")),
               ("$ANDROID_NDK_HOME/source.properties", ndk_in_use)],
    "wycheproof": [("app/src/test/resources/wycheproof/NOTICE commit",
                    lambda: grab("app/src/test/resources/wycheproof/NOTICE", r"\(commit ([0-9a-f]+)", "the Wycheproof vectors"))],
    # the private build's own (private/licenses/components.tsv)
    "opus": [("private/build-native.sh clone-pinned tag", lambda: grab("private/build-native.sh", r"clone-pinned\.sh \S+ https://github\.com/xiph/opus\.git v(\S+)", "Opus"))],
}


def check_pins(hand):
    """Fails when a hand-kept version differs from where the build pins it."""
    bad = []
    for r in hand:
        for where, get in PINS.get(r["id"], []):
            want = get()
            v = r["version"]
            if not (v == want or (len(v) >= 7 and re.fullmatch(r"[0-9a-f]{40}", want) and want.startswith(v))):
                bad.append(f"{r['id']} is {v or '(none)'} but {where} pins {want}")
    if bad:
        raise Fail("hand-kept versions differ from the build's pins (fix the row in the components list): " + "; ".join(bad))


def generate(dest_notices, dest_out, extra, cargo_dir):
    """Writes the outputs to dest_notices (None: not written) and dest_out; returns a summary line."""
    main_tsv = os.path.join(ROOT, "licenses", "components.tsv")
    main = read_tsv(main_tsv)
    main_ids = {r["id"] for r in main}
    own = own_crates(main_tsv)
    compositor = os.path.join(ROOT, "compositor")
    if extra:
        hand = read_tsv(extra)
        check_pins(hand)
        own_all = own | own_crates(extra)
        public = {(c["name"], c["version"]) for c in crates(compositor, main_ids, own)}
        crate_list = [c for c in crates(cargo_dir, main_ids | {r["id"] for r in hand}, own_all) if (c["name"], c["version"]) not in public]
    else:
        hand = main
        check_pins(hand)
        check_gradle(hand)
        crate_list = crates(cargo_dir, main_ids, own)
    texts = Texts()
    hand_names, entries = {}, []
    for r in hand:
        t = title(r["name"], r["version"])
        names = [texts.add(p, t) if r["apk"] == "yes" else None for p in r["files"]]
        # the notices file links a text in the APK by its generated name, one outside the APK where it is kept
        hand_names[r["id"]] = [f"licenses/generated/texts/{n}" if n else rel(p) for n, p in zip(names, r["files"])]
        if r["apk"] == "yes":
            entries.append({**r, "names": names})
    for c in crate_list:
        c["names"] = [texts.add(p, f"{c['name']} {c['version']}") for p in c["files"]]
        entries.append(c)
    fallback = [c for c in crate_list if c["fallback"]]
    if os.path.isdir(dest_out):
        shutil.rmtree(dest_out)
    write_out(dest_out, entries, texts, None if extra else os.path.join(ROOT, "LICENSE"))
    if dest_notices:
        with open(dest_notices, "w", encoding="utf-8", newline="\n") as f:
            f.write(notices(hand, crate_list, hand_names, texts, fallback))
    s = (f"{len(hand)} hand-kept ({sum(r['apk'] == 'yes' for r in hand)} in the APK), {len(crate_list)} crates, "
         f"{len(entries)} components in the APK, {len({n for e in entries for n in e['names']})} texts")
    if fallback:
        s += "; no licence file shipped: " + ", ".join(f"{c['name']} {c['version']}" for c in fallback)
    return s


def generate_play(dest_out):
    """licenses/play/generated/: the Play variant's own components. Fails when app/gradle-play.lockfile holds an artifact
    that neither the main list nor the Play list has a row for, or the Play list has a row the lock file lacks."""
    main = {(r["id"], r["version"]) for r in read_tsv(os.path.join(ROOT, "licenses", "components.tsv"))}
    rows = read_tsv(PLAY_TSV)
    have = {(r["id"], r["version"]) for r in rows}
    locked = read_lock(PLAY_LOCKFILE)
    missing = sorted(f"{i}:{v}" for i, v in locked - main - have)
    if missing:
        raise Fail(f"{PLAY_LOCKFILE}: artifacts the Play APK packs without a row in licenses/play/components.tsv or "
                   "licenses/components.tsv (id group:name, that version): " + ", ".join(missing))
    stale = sorted(f"{i}:{v}" for i, v in have - locked)
    if stale:
        raise Fail("licenses/play/components.tsv has rows that are not in " + PLAY_LOCKFILE + ": " + ", ".join(stale))
    texts = Texts()
    entries = []
    for r in rows:
        t = title(r["name"], r["version"])
        names = [texts.add(p, t) for p in r["files"]]
        entries.append({**r, "names": names})
    if os.path.isdir(dest_out):
        shutil.rmtree(dest_out)
    write_out(dest_out, entries, texts, None)
    return f"Play variant: {len(entries)} components, {len({n for e in entries for n in e['names']})} texts"


def same_tree(a, b):
    def files(d):
        out = {}
        for base, _, names in os.walk(d):
            for n in names:
                p = os.path.join(base, n)
                with open(p, "rb") as f:
                    out[os.path.relpath(p, d)] = f.read()
        return out
    fa, fb = files(a), files(b)
    return sorted(k for k in set(fa) | set(fb) if fa.get(k) != fb.get(k))


def main(argv):
    check, extra, cargo_dir, out, play = False, None, None, None, False
    args = list(argv)
    while args:
        a = args.pop(0)
        if a == "--check":
            check = True
        elif a == "--play":
            play = True
        elif a in ("--extra", "--cargo", "--out") and args:
            v = os.path.abspath(args.pop(0))
            if a == "--extra": extra = v
            elif a == "--cargo": cargo_dir = v
            else: out = v
        else:
            print(__doc__.strip().split("\n\n")[1], file=sys.stderr)
            return 2
    if extra and not (cargo_dir and out):
        print("gen-notices: --extra needs --cargo and --out", file=sys.stderr)
        return 2
    if play and (extra or cargo_dir or out):
        print("gen-notices: --play takes no --extra, --cargo or --out", file=sys.stderr)
        return 2
    cargo_dir = cargo_dir or os.path.join(ROOT, "compositor")
    out = out or os.path.join(ROOT, "licenses", "generated")
    notices_file = None if extra else os.path.join(ROOT, "THIRD-PARTY-NOTICES.md")
    try:
        # the Play variant's files come with the standard ones (not with the private edition's --extra run)
        with_play = not extra
        if play:
            if not check:
                print("gen-notices: " + generate_play(PLAY_OUT))
                return 0
            with tempfile.TemporaryDirectory() as tmp:
                summary = generate_play(os.path.join(tmp, "out"))
                diff = [f"{rel(PLAY_OUT)}/{p}" for p in same_tree(os.path.join(tmp, "out"), PLAY_OUT if os.path.isdir(PLAY_OUT) else tmp + "/none")]
                if diff:
                    print("gen-notices --check --play: out of date (run tools/gen-notices.py --play): " + ", ".join(diff[:10]), file=sys.stderr)
                    return 1
                print("gen-notices --check --play: up to date: " + summary)
                return 0
        if not check:
            print("gen-notices: " + generate(notices_file, out, extra, cargo_dir))
            if with_play:
                print("gen-notices: " + generate_play(PLAY_OUT))
            return 0
        if with_play:
            with tempfile.TemporaryDirectory() as ptmp:
                generate_play(os.path.join(ptmp, "out"))
                pdiff = [f"{rel(PLAY_OUT)}/{p}" for p in same_tree(os.path.join(ptmp, "out"), PLAY_OUT if os.path.isdir(PLAY_OUT) else ptmp + "/none")]
            if pdiff:
                print("gen-notices --check: out of date (run tools/gen-notices.py --play): " + ", ".join(pdiff[:10]), file=sys.stderr)
                return 1
        with tempfile.TemporaryDirectory() as tmp:
            tn = os.path.join(tmp, "notices.md") if notices_file else None
            summary = generate(tn, os.path.join(tmp, "out"), extra, cargo_dir)
            diff = []
            if tn:
                with open(tn, "rb") as f:
                    want = f.read()
                try:
                    with open(notices_file, "rb") as f:
                        if f.read() != want: diff.append(rel(notices_file))
                except FileNotFoundError:
                    diff.append(rel(notices_file))
            diff += [f"{rel(out)}/{p}" for p in same_tree(os.path.join(tmp, "out"), out if os.path.isdir(out) else tmp + "/none")]
            if diff:
                print("gen-notices --check: out of date (run tools/gen-notices.py" +
                      (f" --extra {rel(extra)} --cargo {rel(cargo_dir)} --out {rel(out)}" if extra else "") + "): " +
                      ", ".join(diff[:10]) + (f" and {len(diff) - 10} more" if len(diff) > 10 else ""), file=sys.stderr)
                return 1
            print("gen-notices --check: up to date: " + summary)
            return 0
    except Fail as e:
        print(f"gen-notices: {e}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
