#!/usr/bin/python3
# The desktop theme's look for Kestrel's GTK 4 windows and for Windows programs' title bars: the colours of the current GTK 3
# theme (GTK_THEME, else XFCE's /Net/ThemeName, else GNOME's gtk-theme setting, else GTK's settings.ini; light or dark), read
# from the theme's own gtk.css (its colours, its header bar and its plain button), and the desktop's font.
#
#   python3 kestrel-gtk-theme.py css     the GTK 4 style sheet of Kestrel's windows: the theme's colours on the window,
#                                        buttons, toggles, chips, lists and dim text (GTK 4 cannot read a GTK 3 theme), one
#                                        selection blue, and the windows' sizes (title bar, buttons, chips, thin scrollbars)
#   python3 kestrel-gtk-theme.py reg     the registry file (REGEDIT4) that gives Wine's title bars the theme's colours and
#                                        title font, and sizes that make the minimise, maximise and close buttons 46 logical
#                                        pixels (twips: Wine scales them with the DPI, so they keep their size at every scale)
#   python3 kestrel-gtk-theme.py show    the theme found and its colours, for a person
#   python3 kestrel-gtk-theme.py --selftest
#
# Kestrel's windows load it as a module and keep its style sheet on their display with Live, which reloads it when
# the theme or the light/dark choice changes while a window is open: Install apps and the Windows-file handler from the
# guest tools (lib/), the Windows apps windows from the bundle's own copy (share/), which kestrel-wine also runs for `reg`
# (written when no Windows program runs, as the DPI is). A theme whose colours cannot be read falls back to GTK's own Adwaita
# colours, light or dark. Python 3 standard library only; Live uses the GTK modules a window passes to it.

import colorsys
import os
import re
import subprocess
import sys

# the sizes of Wine's title bar, in twips (1/1440 inch; 15 twips are one pixel at 96 DPI): Wine draws the caption buttons 2
# pixels smaller than the caption, so a 48 px caption has 46 px buttons; tool windows (small caption) get 46 px
CAPTION_PX = 48
SMALL_CAPTION_PX = 46
BORDER_PX = 1
# the sizes of Kestrel's GTK 4 windows, in logical pixels, whole widgets (border included)
TITLE_BAR = 34  # the title bar
TITLE_BUTTON = (40, 30)  # its minimise, maximise and close buttons (width, height)
BUTTON = 36  # a button, a toggle, a segment of a choice, a drop-down
CHIP = 28  # a category chip (rounded)
TOUCH = 44  # a row of a drop-down's list
SCROLL_THUMB = 6  # the scrollbar's thumb (its width; no trough)
# the user's own gtk.css (GTK's USER priority, 800, where Kestrel's touch-friendly mode writes 40 px title buttons and a
# 14 px scrollbar) is under this priority: Kestrel's windows keep the sizes above
PRIORITY = 810

# GTK's built-in Adwaita (GTK 3), the fallback
ADWAITA = {
    False: {"bg": "#f6f5f4", "fg": "#2e3436", "base": "#ffffff", "selected_bg": "#3584e4", "selected_fg": "#ffffff",
            "borders": "#cdc7c2", "title_bg": "#ebebeb", "title_fg": "#2e3436", "unfocused_title_fg": "#929595",
            "error": "#cc0000"},
    True: {"bg": "#353535", "fg": "#eeeeec", "base": "#2d2d2d", "selected_bg": "#15539e", "selected_fg": "#ffffff",
           "borders": "#1b1b1b", "title_bg": "#2d2d2d", "title_fg": "#eeeeec", "unfocused_title_fg": "#919190",
           "error": "#cc0000"},
}
NAMED = {"white": (255, 255, 255, 1.0), "black": (0, 0, 0, 1.0), "transparent": (0, 0, 0, 0.0)}


# ---- colours ----
def clamp(v, lo=0.0, hi=1.0):
    return max(lo, min(hi, v))


def hexrgb(c):
    """(r, g, b[, a]) as #rrggbb."""
    return "#%02x%02x%02x" % tuple(int(round(clamp(x / 255.0) * 255)) for x in c[:3])


def over(c, bg):
    """C with its alpha laid over the opaque BG: an opaque (r, g, b, 1)."""
    a = c[3] if len(c) > 3 else 1.0
    return tuple(c[i] * a + bg[i] * (1 - a) for i in range(3)) + (1.0,)


def shade(c, f):
    """GTK's shade(): lightness and saturation times F, in HLS."""
    h, l, s = colorsys.rgb_to_hls(*(x / 255.0 for x in c[:3]))
    r, g, b = colorsys.hls_to_rgb(h, clamp(l * f), clamp(s * f))
    return (r * 255, g * 255, b * 255, c[3] if len(c) > 3 else 1.0)


def mix(a, b, f):
    """GTK's mix(): A to B by F."""
    return tuple(a[i] + (b[i] - a[i]) * f for i in range(4))


def luminance(c):
    def lin(x):
        x /= 255.0
        return x / 12.92 if x <= 0.03928 else ((x + 0.055) / 1.055) ** 2.4
    return 0.2126 * lin(c[0]) + 0.7152 * lin(c[1]) + 0.0722 * lin(c[2])


def contrast(a, b):
    la, lb = luminance(a), luminance(b)
    return (max(la, lb) + 0.05) / (min(la, lb) + 0.05)


def toward(c, bg, want, darker=None):
    """C moved away from BG (darker on a light BG, lighter on a dark one) until their contrast is at least WANT."""
    if darker is None:
        darker = luminance(bg) > 0.18
    end = (0, 0, 0, 1.0) if darker else (255, 255, 255, 1.0)
    c = tuple(c[:3]) + (1.0,)
    for i in range(21):
        t = mix(c, end, i / 20.0)
        if contrast(t, bg) >= want:
            return t
    return end


class Parser:
    """The @define-color values of a GTK 3 style sheet, resolved: hex, rgb()/rgba(), names, @references, shade(), alpha(),
    mix(), lighter(), darker(). A value it cannot read is left out."""

    def __init__(self, text):
        self.raw = {}
        for m in re.finditer(r"@define-color\s+([A-Za-z0-9_-]+)\s+([^;]+);", re.sub(r"/\*.*?\*/", "", text, flags=re.S)):
            self.raw[m.group(1)] = m.group(2).strip()
        self.done = {}

    def get(self, name, depth=0):
        if name in self.done:
            return self.done[name]
        if name not in self.raw or depth > 20:
            return None
        try:
            v, rest = self.expr(self.raw[name], depth)
            v = v if not rest.strip() else None
        except (ValueError, IndexError):
            v = None
        self.done[name] = v
        return v

    def expr(self, s, depth):
        s = s.lstrip()
        m = re.match(r"#([0-9A-Fa-f]{8}|[0-9A-Fa-f]{6}|[0-9A-Fa-f]{3})\b", s)
        if m:
            h = m.group(1)
            if len(h) == 3:
                h = "".join(ch * 2 for ch in h)
            a = int(h[6:8], 16) / 255.0 if len(h) == 8 else 1.0
            return (int(h[0:2], 16), int(h[2:4], 16), int(h[4:6], 16), a), s[m.end():]
        m = re.match(r"@([A-Za-z0-9_-]+)", s)
        if m:
            v = self.get(m.group(1), depth + 1)
            if v is None:
                raise ValueError(m.group(1))
            return v, s[m.end():]
        m = re.match(r"([a-z]+)\s*\(", s)
        if m:
            fn, s = m.group(1), s[m.end():]
            args = []
            while True:
                s = s.lstrip()
                if re.match(r"[-+]?[0-9.]+%?\s*[,)]", s):
                    n = re.match(r"([-+]?[0-9.]+)(%?)", s)
                    args.append(float(n.group(1)) * (2.55 if n.group(2) else 1))
                    s = s[n.end():]
                else:
                    v, s = self.expr(s, depth)
                    args.append(v)
                s = s.lstrip()
                if s[:1] == ",":
                    s = s[1:]
                    continue
                if s[:1] == ")":
                    s = s[1:]
                    break
                raise ValueError(s)
            return self.call(fn, args), s
        m = re.match(r"[A-Za-z]+", s)
        if m and m.group(0).lower() in NAMED:
            return NAMED[m.group(0).lower()], s[m.end():]
        raise ValueError(s)

    @staticmethod
    def call(fn, a):
        if fn in ("rgb", "rgba") and len(a) in (3, 4) and all(isinstance(x, float) for x in a):
            return (a[0], a[1], a[2], a[3] if len(a) == 4 else 1.0)
        if fn == "shade" and len(a) == 2:
            return shade(a[0], a[1])
        if fn == "alpha" and len(a) == 2:
            return tuple(a[0][:3]) + ((a[0][3] if len(a[0]) > 3 else 1.0) * a[1],)
        if fn == "mix" and len(a) == 3:
            return mix(a[0], a[1], a[2])
        if fn == "lighter" and len(a) == 1:
            return shade(a[0], 1.3)
        if fn == "darker" and len(a) == 1:
            return shade(a[0], 0.7)
        raise ValueError(fn)


def css_rules(text):
    """The rules of a flat style sheet as (selectors, {property: value}); comments and nested blocks are dropped."""
    text = re.sub(r"/\*.*?\*/", "", text, flags=re.S)
    out = []
    for m in re.finditer(r"([^{}]+)\{([^{}]*)\}", text):
        sels = [x.strip() for x in m.group(1).split(",")]
        props = {}
        for decl in m.group(2).split(";"):
            k, sep, v = decl.partition(":")
            if sep and k.strip():
                props[k.strip()] = v.strip()
        out.append((sels, props))
    return out


def rule_value(rules, selector, *props):
    """The value of the first of PROPS in the last rule naming SELECTOR exactly (as the cascade would have it)."""
    for sels, body in reversed(rules):
        if selector in sels:
            for pr in props:
                if pr in body:
                    return body[pr]
    return None


def split_args(s):
    """The top-level comma-separated parts of S."""
    parts, depth, cur = [], 0, ""
    for ch in s:
        if ch == "(":
            depth += 1
        elif ch == ")":
            depth -= 1
        if ch == "," and depth == 0:
            parts.append(cur.strip())
            cur = ""
        else:
            cur += ch
    if cur.strip():
        parts.append(cur.strip())
    return parts


def first_colour(parser, value):
    """The first colour of a CSS value ("#343637 linear-gradient(...)", "shade(#cecece, 0.9)"), or None."""
    if not value:
        return None
    try:
        return parser.expr(value, 0)[0]
    except (ValueError, IndexError):
        return None


def gradient_stops(parser, value):
    """The colours of a linear-gradient() value, top to bottom, or None."""
    m = re.search(r"linear-gradient\((.*)\)", value or "")
    if not m:
        return None
    parts = split_args(m.group(1))
    if parts and parts[0].startswith("to "):
        parts = parts[1:]
    stops = []
    for part in parts:
        c = first_colour(parser, re.sub(r"\s+[0-9.]+(%|px)?$", "", part))
        if c is None:
            return None
        stops.append(c)
    return stops or None


# ---- the theme ----
def run(argv):
    try:
        return subprocess.run(argv, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=5,
                              check=False).stdout.decode("utf-8", "replace").strip()
    except (OSError, subprocess.SubprocessError):
        return ""


def ini_value(path, key):
    try:
        with open(path, encoding="utf-8", errors="replace") as f:
            for line in f:
                k, _, v = line.partition("=")
                if k.strip() == key:
                    return v.strip()
    except OSError:
        pass
    return ""


def config_dirs():
    home = os.environ.get("HOME", "")
    first = os.environ.get("XDG_CONFIG_HOME") or (os.path.join(home, ".config") if home else "")
    rest = (os.environ.get("XDG_CONFIG_DIRS") or "/etc/xdg").split(":")
    return [d for d in [first] + rest if d]


def desktop_settings():
    """(theme name, dark preference, font): XFCE's settings, else GNOME's, else GTK's settings.ini; empty when unknown."""
    # GTK_THEME (NAME or NAME:dark) wins, as in GTK itself
    name, _, variant = os.environ.get("GTK_THEME", "").partition(":")
    font = ""
    if not name and "XFCE" in os.environ.get("XDG_CURRENT_DESKTOP", "").upper():
        name = run(["xfconf-query", "-c", "xsettings", "-p", "/Net/ThemeName"])
        font = run(["xfconf-query", "-c", "xsettings", "-p", "/Gtk/FontName"])
    if not name:
        name = run(["gsettings", "get", "org.gnome.desktop.interface", "gtk-theme"]).strip("'")
    if not font:
        font = run(["gsettings", "get", "org.gnome.desktop.interface", "font-name"]).strip("'")
    for d in config_dirs():
        f = os.path.join(d, "gtk-3.0", "settings.ini")
        name = name or ini_value(f, "gtk-theme-name")
        font = font or ini_value(f, "gtk-font-name")
    scheme = run(["gsettings", "get", "org.gnome.desktop.interface", "color-scheme"]).strip("'")
    try:
        with open(os.environ.get("KESTREL_THEME_FILE", "/run/kestrel/theme"), encoding="utf-8") as f:
            kestrel = f.read().strip()
    except OSError:
        kestrel = ""
    if os.environ.get("GTK_THEME"):
        prefer_dark = variant == "dark"  # (GTK_THEME names the variant itself)
    else:
        prefer_dark = scheme == "prefer-dark" or (not scheme and kestrel == "dark")
    return name, prefer_dark, font


def theme_dirs():
    home = os.environ.get("HOME", "")
    dirs = []
    if home:
        dirs += [os.path.join(home, ".themes"), os.path.join(home, ".local", "share", "themes")]
    data = os.environ.get("XDG_DATA_DIRS") or "/usr/local/share:/usr/share"
    dirs += [os.path.join(d, "themes") for d in data.split(":") if d]
    if "/usr/share/themes" not in dirs:
        dirs.append("/usr/share/themes")
    return dirs


def name_is_dark(name):
    return bool(re.search(r"[-_ ]dark($|[-_ ])", name, re.I)) or name.lower().endswith("dark")


def theme_css(name, dark):
    """The GTK 3 style sheet of theme NAME: gtk-dark.css when dark is wanted and the name is not a dark one, else gtk.css."""
    if not name or "/" in name or name.startswith("."):
        return None
    for d in theme_dirs():
        base = os.path.join(d, name, "gtk-3.0")
        files = (["gtk-dark.css"] if dark and not name_is_dark(name) else []) + ["gtk.css"]
        for f in files:
            p = os.path.join(base, f)
            if os.path.isfile(p):
                return p
    return None


class Look:
    """The colours (opaque (r, g, b, 1) tuples) and the font of the desktop's theme."""

    def __init__(self, name="", prefer_dark=False, font="", css_path=None, css_text=None):
        self.name = name
        self.dark = name_is_dark(name) or prefer_dark
        self.font = font
        if css_text is None and css_path is None:
            css_path = theme_css(name, self.dark)
        if css_text is None and css_path:
            try:
                with open(css_path, encoding="utf-8", errors="replace") as f:
                    css_text = f.read()
            except OSError:
                css_text = None
        self.source = css_path or ("text" if css_text else "")
        p = Parser(css_text or "")
        bg = p.get("theme_bg_color")
        fg = p.get("theme_fg_color")
        if bg is not None and fg is not None:
            # the theme's own dark or light, by its colours (a theme's name may say nothing)
            self.dark = luminance(over(bg, (255, 255, 255))) < 0.18
        fb = {k: Parser("@define-color x %s;" % v).get("x") for k, v in ADWAITA[self.dark].items()}
        if bg is None or fg is None:
            bg, fg = fb["bg"], fb["fg"]
            p = Parser("")
            self.source = "adwaita"
        white = (255, 255, 255)
        self.bg = over(bg, white)
        self.fg = over(fg, self.bg)

        def pick(*names, default):
            for n in names:
                v = p.get(n)
                if v is not None:
                    return over(v, self.bg)
            return default

        self.base = pick("theme_base_color", default=fb["base"] if self.source == "adwaita" else self.bg)
        self.selected_bg = pick("theme_selected_bg_color", "selected_bg_color", default=fb["selected_bg"])
        self.selected_fg = pick("theme_selected_fg_color", "selected_fg_color", default=fb["selected_fg"])
        self.borders = pick("borders", "border_color", default=over(mix(self.fg, self.bg, 0.75), self.bg))
        self.title_bg = pick("wm_bg", "headerbar_bg_color", "theme_titlebar_bg_color", default=self.bg)
        self.title_fg = pick("wm_title", "headerbar_fg_color", "theme_titlebar_fg_color", default=self.fg)
        self.unfocused_title_bg = pick("wm_unfocused_bg", "theme_unfocused_bg_color", default=self.title_bg)
        self.unfocused_title_fg = pick("wm_unfocused_title", "theme_unfocused_fg_color",
                                       default=over(mix(self.title_fg, self.title_bg, 0.45), self.title_bg))
        if self.unfocused_title_fg[:3] == self.title_fg[:3]:
            self.unfocused_title_fg = over(mix(self.title_fg, self.unfocused_title_bg, 0.45), self.unfocused_title_bg)
        self.error = pick("error_color", "error_bg_color", default=fb["error"])
        if self.source == "adwaita":
            self.borders, self.title_bg, self.title_fg = fb["borders"], fb["title_bg"], fb["title_fg"]
            self.unfocused_title_bg, self.unfocused_title_fg = fb["title_bg"], fb["unfocused_title_fg"]
        # what the theme's own rules draw: the title bar (headerbar), and a plain button (its gradient, border, corners)
        rules = css_rules(css_text or "") if self.source != "adwaita" else []
        hb = first_colour(p, rule_value(rules, "headerbar", "background", "background-color"))
        if hb is not None:
            self.title_bg = over(hb, self.bg)
            hbu = first_colour(p, rule_value(rules, "headerbar:backdrop", "background-color", "background"))
            self.unfocused_title_bg = over(hbu, self.bg) if hbu is not None else self.title_bg
            # the title as a header bar writes it (window managers' wm_title is for their own frames)
            hf = first_colour(p, rule_value(rules, "headerbar .title", "color") or rule_value(rules, "headerbar", "color"))
            self.title_fg = over(hf, self.title_bg) if hf is not None else self.fg
        # readable titles: 4.5:1, and 3:1 for the title of a window in the background
        if contrast(self.title_fg, self.title_bg) < 4.5:
            self.title_fg = toward(self.title_fg, self.title_bg, 4.5)
        if contrast(self.unfocused_title_fg, self.unfocused_title_bg) < 3.0:
            self.unfocused_title_fg = toward(self.unfocused_title_fg, self.unfocused_title_bg, 3.0)
        stops = gradient_stops(p, rule_value(rules, "button", "background-image"))
        face = first_colour(p, rule_value(rules, "button", "background-color"))
        self.button_stops = [over(c, self.bg) for c in stops] if stops else ([over(face, self.bg)] if face else None)
        hover = gradient_stops(p, rule_value(rules, "button:hover", "background-image"))
        self.button_hover_stops = [over(c, self.bg) for c in hover] if hover else None
        bd = first_colour(p, rule_value(rules, "button", "border-color", "border-top-color"))
        self.button_border = over(bd, self.bg) if bd is not None else None
        rad = re.match(r"\s*([0-9.]+)px", rule_value(rules, "button", "border-radius") or "")
        self.button_radius = min(12, int(float(rad.group(1)) + 0.5)) if rad else 4

    # the font: (family, points, bold) from a Pango description ("Sans Bold 10")
    def font_parts(self):
        words = self.font.split()
        pts = 10.0
        if words and re.match(r"^[0-9.]+$", words[-1]):
            pts = float(words.pop())
        styles = {"bold", "regular", "normal", "italic", "oblique", "light", "medium", "semibold", "book", "condensed",
                  "semi-bold", "ultra-bold", "heavy", "thin", "black"}
        bold = False
        while words and words[-1].lower() in styles:
            bold |= words.pop().lower() in ("bold", "semibold", "semi-bold", "ultra-bold", "heavy", "black")
        return " ".join(words) or "Sans", pts, bold


def current(name=None, prefer_dark=None):
    """The desktop's look; NAME and PREFER_DARK, when given, are the theme GTK itself uses (a window's Gtk.Settings), so the
    colours match the title bar GTK draws."""
    dname, dprefer, font = desktop_settings()
    if name:
        return Look(name, bool(prefer_dark), font)
    return Look(dname, dprefer, font)


# ---- Wine's registry ----
def rgb_words(c):
    return "%d %d %d" % tuple(int(round(clamp(x / 255.0) * 255)) for x in c[:3])


def logfont_hex(face, points, bold):
    """A LOGFONTW as regedit's hex: a positive height is points to Wine; the face as Wine knows it."""
    import struct
    face = face[:31]
    data = struct.pack("<5i8B", int(round(points)), 0, 0, 0, 700 if bold else 400, 0, 0, 0, 1, 0, 0, 0, 0)
    data += face.encode("utf-16-le") + b"\0" * (64 - 2 * len(face))
    return ",".join("%02x" % b for b in data)


def font_face(family):
    """The family fontconfig gives for FAMILY ("Sans" is an alias Wine does not know); Tahoma (Wine's own) without one."""
    real = run(["fc-match", "-f", "%{family[0]}", family]) if family else ""
    return real or "Tahoma"


def reg_text(look, face=None):
    """REGEDIT4 text: the title bars' colours and font, and the sizes of title bars and borders."""
    family, pts, _ = look.font_parts()
    face = face if face is not None else font_face(family)
    c = {
        "ActiveTitle": look.title_bg, "GradientActiveTitle": look.title_bg, "TitleText": look.title_fg,
        "InactiveTitle": look.unfocused_title_bg, "GradientInactiveTitle": look.unfocused_title_bg,
        "InactiveTitleText": look.unfocused_title_fg,
        "ActiveBorder": look.title_bg, "InactiveBorder": look.unfocused_title_bg,
    }
    out = ["REGEDIT4", "", "[HKEY_CURRENT_USER\\Control Panel\\Colors]"]
    out += ['"%s"="%s"' % (k, rgb_words(v)) for k, v in c.items()]
    out += ["", "[HKEY_CURRENT_USER\\Control Panel\\Desktop\\WindowMetrics]"]
    for k, px in (("CaptionHeight", CAPTION_PX), ("CaptionWidth", CAPTION_PX), ("SmCaptionHeight", SMALL_CAPTION_PX),
                  ("SmCaptionWidth", SMALL_CAPTION_PX), ("BorderWidth", BORDER_PX)):
        out.append('"%s"="%d"' % (k, -15 * px))
    out.append('"CaptionFont"=hex:' + logfont_hex(face, pts, True))
    out.append('"SmCaptionFont"=hex:' + logfont_hex(face, pts, False))
    return "\n".join(out) + "\n"


# ---- GTK 4 ----
def selection_blue(look):
    """The one selection colour of Kestrel's windows (chosen chips and segments, the main button, a chosen row): the theme's
    selection colour with its lightness moved (hue and saturation kept) to 4.6:1 against white text, so a light and a dark
    theme of one family give the same blue and white text on it is always readable."""
    white = (255, 255, 255, 1.0)
    hh, ll, ss = colorsys.rgb_to_hls(*(x / 255.0 for x in look.selected_bg[:3]))

    def at(lv):
        r, g, b = colorsys.hls_to_rgb(hh, lv, ss)
        return (round(r * 255), round(g * 255), round(b * 255), 1.0)
    lo, hi = 0.0, 1.0  # the lightest lightness that still passes: contrast with white falls as lightness rises
    for _ in range(30):
        mid = (lo + hi) / 2
        lo, hi = (mid, hi) if contrast(at(mid), white) >= 4.6 else (lo, mid)
    return at(lo)


def css_text(look, extra=""):
    """The style sheet of Kestrel's GTK 4 windows (added at PRIORITY, over the user's gtk.css), the theme's colours and the
    windows' sizes:
      the title bar TITLE_BAR high, its window buttons TITLE_BUTTON, flat; the theme's own title bar colours stay
      buttons BUTTON high in the theme's own look (its gradient, border and corners); the main button (suggested-action) in
        the selection blue with white text; chosen toggles and segments (.linked) the blue fill, white text, normal weight
      .kestrel-chip: a rounded chip CHIP high, its border quiet, chosen = the blue fill, normal weight
      .kestrel-flat: a button without a face (a row's open/close arrow); .kestrel-quiet-danger: a text button in the danger
        colour on the window's colour; .kestrel-icon-button: a square-ish button with an icon
      .dim-label: dim text at 4.5:1; .kestrel-small: smaller text; .kestrel-section: a small bold dim heading;
        .kestrel-warn: text in a warning orange at 4.5:1; .kestrel-heading: a dialog's heading
      .kestrel-bar: a footer in the title bar's colour with a line above it
      every scrollbar thin (SCROLL_THUMB) and without a trough, in lists and drop-downs alike; a drop-down's rows TOUCH
        high with a gap before the chosen row's tick mark
    EXTRA (a window's own rules) is added at the end."""
    bg, fg = look.bg, look.fg
    light = not look.dark
    white, black = (255, 255, 255, 1.0), (0, 0, 0, 1.0)
    # buttons as the theme draws them (its gradient, border and corners), else made from the window's colour
    stops = look.button_stops or ([shade(bg, 1.08), shade(bg, 1.02)] if light else [shade(bg, 1.22), shade(bg, 1.12)])
    if len(stops) == 1:
        stops = stops * 2
    button_bg = mix(stops[0], stops[-1], 0.5)
    hstops = look.button_hover_stops or [shade(c, 1.06 if light else 1.12) for c in stops]
    if len(hstops) == 1:
        hstops = hstops * 2
    active = shade(bg, 0.9) if light else shade(bg, 0.85)
    border = look.button_border or look.borders
    radius = look.button_radius
    # the selection blue: white text on it at 4.5:1; a chosen segment or chip also gets an edge two pixels wide (its border and
    # a line inside it) at 3.5:1 against a button and the window, so it stands out by more than its colour (in a dark theme the
    # edge is a lighter blue: a blue dark enough for white text is close to dark grey)
    blue = selection_blue(look)
    blue_low = shade(blue, 0.9)
    blue_edge = shade(blue, 0.78)
    # (the aims are a little over the minimums, which then hold after the colours are rounded to #rrggbb)
    if contrast(blue_edge, button_bg) < 3.0:
        blue_edge = toward(blue, button_bg, 3.1, darker=light)
    chosen_edge = blue
    for back in (button_bg, bg):
        if contrast(chosen_edge, back) < 3.6:
            chosen_edge = toward(chosen_edge, back, 3.6, darker=light)
    dim = over(mix(fg, bg, 0.35), bg)
    if contrast(dim, bg) < 4.6:
        dim = toward(dim, bg, 4.6)
    # warnings ("Restart to apply"): an orange at 4.5:1 on the window
    warn = toward((0xf0, 0xb3, 0x5a, 1.0) if look.dark else (0x8a, 0x5a, 0x00, 1.0), bg, 4.6)
    error = look.error
    error_fg = white if contrast(white, error) >= 4.5 else black
    danger = toward(error, bg, 4.6)  # danger as text on the window (a quiet button)
    chip_edge = toward(over(mix(fg, bg, 0.62), bg), bg, 3.1)  # an unchosen chip's outline: 3:1 on the window
    # text in a window in the background (the theme dims it): at 4.5:1 on the window and on a button; the dim colour when that
    # holds, else the text colour
    backdrop_fg = dim if min(contrast(dim, bg), contrast(dim, button_bg)) >= 4.6 else fg
    sep = over(mix(look.borders, bg, 0.3), bg)
    tb_w, tb_h = TITLE_BUTTON
    h = hexrgb

    def grad(cs):
        return "linear-gradient(to bottom, %s)" % ", ".join(h(c) for c in cs)
    return """
window, window.background, dialog, popover > contents {{ background-color: {bg}; color: {fg}; }}
.dim-label, label.dim-label {{ opacity: 1; color: {dim}; }}
.kestrel-small {{ font-size: 0.9em; }}
.kestrel-section {{ font-size: 0.9em; font-weight: bold; color: {dim}; }}
.kestrel-warn {{ color: {warn}; }}
.kestrel-heading {{ font-weight: bold; font-size: 1.15em; }}

headerbar {{ min-height: {tbar_in}px; padding: 2px 4px 1px 10px; margin: 0; border-style: solid; border-width: 0 0 1px 0; }}
headerbar .title {{ font-weight: bold; }}
headerbar windowcontrols {{ margin: 0; padding: 0; }}
headerbar windowcontrols > button, headerbar button.titlebutton {{
  min-width: {tb_w}px; min-height: {tb_h}px; padding: 0; margin: 0; border: none; border-radius: {r}px;
  background: none; box-shadow: none; outline-offset: -2px; }}
headerbar windowcontrols > button > image, headerbar button.titlebutton > image {{
  background: none; box-shadow: none; padding: 0; margin: 0; min-width: 16px; min-height: 16px; }}
headerbar windowcontrols > button:hover {{ background: none; background-color: alpha(currentColor, 0.12); }}
headerbar windowcontrols > button:active {{ background: none; background-color: alpha(currentColor, 0.2); }}
headerbar windowcontrols > image.icon {{ -gtk-icon-size: 18px; margin: 0 6px 0 0; }}

button, dropdown > button, button.toggle {{
  background-image: {grad}; background-color: {bbg}; color: {fg};
  border: 1px solid {border}; border-radius: {r}px; box-shadow: none; text-shadow: none; outline-color: {blue};
  min-height: {btn_in}px; padding: 0 12px; font-weight: normal; }}
button:hover {{ background-image: {hgrad}; }}
button:active {{ background-image: none; background-color: {active}; }}
button:checked, button.toggle:checked {{ background-image: none; background-color: {blue}; color: #ffffff;
  border-color: {chosen_edge}; box-shadow: inset 0 0 0 1px {chosen_edge}; font-weight: normal; }}
button label, button:backdrop label, button:checked label, button.suggested-action label,
  button.destructive-action label {{ color: inherit; }}
window:backdrop, window.background:backdrop, dialog:backdrop, button:backdrop {{ color: {backdrop_fg}; }}
button:checked:backdrop, button.toggle:checked:backdrop, button.suggested-action:backdrop {{ color: #ffffff;
  background-color: {blue}; }}
button.destructive-action:backdrop {{ color: {error_fg}; }}
button.kestrel-quiet-danger:backdrop {{ color: {danger}; }}
button:disabled {{ opacity: 0.55; }}
button.suggested-action {{ background-image: linear-gradient(to bottom, {blue}, {blue_low}); background-color: {blue};
  color: #ffffff; border-color: {blue_edge}; }}
button.suggested-action:hover {{ background-image: none; background-color: {blue}; }}
button.suggested-action:active {{ background-image: none; background-color: {blue_low}; }}
button.destructive-action {{ background-image: none; background-color: {error}; color: {error_fg}; border-color: {error}; }}
button.kestrel-quiet-danger {{ background-image: none; background-color: transparent; color: {danger}; border-color: {border}; }}
button.kestrel-quiet-danger:hover {{ background-color: alpha(currentColor, 0.08); }}
button.kestrel-flat, button.kestrel-flat:hover, button.kestrel-flat:backdrop {{ background: none; border-color: transparent;
  box-shadow: none; color: {dim}; padding: 0; min-width: 24px; }}
button.kestrel-flat:active {{ background-color: alpha(currentColor, 0.15); }}
button.kestrel-icon-button {{ padding: 0; min-width: 38px; }}
button.kestrel-chip {{ min-height: {chip_in}px; padding: 0 12px; border-radius: {chip_r}px; font-size: 0.9em;
  background-image: none; background-color: transparent; border-color: {chip_edge}; }}
button.kestrel-chip:hover, button.kestrel-chip:backdrop {{ background-color: transparent; border-color: {chip_edge}; }}
button.kestrel-chip:active {{ background-color: alpha(currentColor, 0.12); }}
button.kestrel-chip:checked, button.kestrel-chip:checked:backdrop {{ background-color: {blue}; color: #ffffff;
  border-color: {chosen_edge}; }}
.linked > button {{ border-radius: 0; margin-left: -1px; }}
.linked > button:first-child {{ border-top-left-radius: {r}px; border-bottom-left-radius: {r}px; margin-left: 0; }}
.linked > button:last-child {{ border-top-right-radius: {r}px; border-bottom-right-radius: {r}px; }}
.linked.vertical > button {{ margin-left: 0; margin-top: -1px; }}
.linked.vertical > button:first-child {{ border-radius: {r}px {r}px 0 0; margin-top: 0; }}
.linked.vertical > button:last-child {{ border-radius: 0 0 {r}px {r}px; }}
.kestrel-bar {{ background-color: {title_bg}; border-top: 1px solid {sep}; }}

popover listview > row, popover list > row, dropdown popover row {{ min-height: {touch}px; padding: 0 12px; }}
popover listview > row:selected, popover list > row:selected {{ background-color: {blue}; color: #ffffff; }}
dropdown popover row image, popover listview > row box > image {{ margin-left: 12px; }}
separator {{ background-color: {sep}; }}
progressbar > trough > progress {{ background-color: {blue}; border-color: {blue}; }}
scrollbar, scrollbar > range > trough {{ background: none; border: none; box-shadow: none; }}
scrollbar {{ padding: 4px 3px; }}
scrollbar slider {{ min-width: {thumb}px; min-height: 40px; margin: 0; border: none; border-radius: {thumb_r}px;
  background-color: alpha(currentColor, 0.28); }}
scrollbar.horizontal slider {{ min-width: 40px; min-height: {thumb}px; }}
scrollbar slider:hover {{ background-color: alpha(currentColor, 0.45); }}
scrollbar slider:active {{ background-color: alpha(currentColor, 0.6); }}
""".format(bg=h(bg), fg=h(fg), dim=h(dim), warn=h(warn), grad=grad(stops), hgrad=grad(hstops), bbg=h(button_bg),
           border=h(border), r=radius, backdrop_fg=h(backdrop_fg), blue=h(blue), blue_low=h(blue_low), blue_edge=h(blue_edge),
           chosen_edge=h(chosen_edge), active=h(active), error=h(error), error_fg=h(error_fg), danger=h(danger),
           chip_edge=h(chip_edge), chip_r=CHIP // 2, title_bg=h(look.title_bg), sep=h(sep), touch=TOUCH,
           tbar_in=TITLE_BAR - 4, tb_w=tb_w, tb_h=tb_h, btn_in=BUTTON - 2, chip_in=CHIP - 2, thumb=SCROLL_THUMB,
           thumb_r=SCROLL_THUMB // 2) + extra


class Live:
    """The style sheet on a GTK 4 display, kept in step with the theme: reloaded when GTK's theme or dark preference changes
    (Gtk.Settings, which follows XFCE's and GNOME's settings while a window is open) and when Kestrel's own light or dark
    file changes (KESTREL_THEME_FILE, /run/kestrel/theme, written when Android switches). The colours come from the theme GTK
    itself uses (GTK_THEME when set, as in GTK), so they always match the title bar GTK draws.

        live = Live(Gtk, Gio, GLib, display, extra=WINDOW_CSS)   (extra: the window's own rules, str)

    The GTK modules are passed in: this module imports nothing of GTK."""

    def __init__(self, Gtk, Gio, GLib, display, extra="", on_change=None):
        self.Gtk, self.GLib = Gtk, GLib
        self.extra = extra
        self.on_change = on_change
        self.text = None
        self.timers = []
        self.provider = Gtk.CssProvider()
        Gtk.StyleContext.add_provider_for_display(display, self.provider, PRIORITY)
        self.settings = Gtk.Settings.get_for_display(display)
        for prop in ("gtk-theme-name", "gtk-application-prefer-dark-theme", "gtk-interface-color-scheme"):
            if self.settings.find_property(prop) is not None:
                self.settings.connect("notify::" + prop, self.changed)
        self.monitor = None
        try:
            f = Gio.File.new_for_path(os.environ.get("KESTREL_THEME_FILE", "/run/kestrel/theme"))
            self.monitor = f.monitor_file(Gio.FileMonitorFlags.NONE, None)
            self.monitor.connect("changed", self.changed)
        except Exception:  # (no file monitor: GTK's own notice still reloads)
            self.monitor = None
        self.reload()

    def gtk_theme(self):
        """(name, prefer dark) of the theme GTK uses."""
        env = os.environ.get("GTK_THEME", "")
        if env:
            name, _, variant = env.partition(":")
            return name, variant == "dark"
        name = self.settings.get_property("gtk-theme-name") or ""
        dark = bool(self.settings.get_property("gtk-application-prefer-dark-theme"))
        if self.settings.find_property("gtk-interface-color-scheme") is not None:
            try:
                dark = dark or int(self.settings.get_property("gtk-interface-color-scheme")) == 2  # GTK_INTERFACE_COLOR_SCHEME_DARK
            except (TypeError, ValueError):
                pass
        return name, dark

    def changed(self, *a):
        """A change: reload soon, and once more a moment later (the desktop's settings arrive one after another)."""
        for t in self.timers:
            self.GLib.source_remove(t)
        self.timers = [self.GLib.timeout_add(150, self.timer), self.GLib.timeout_add(1500, self.timer)]

    def timer(self):
        self.timers = self.timers[1:]
        self.reload()
        return False

    def reload(self):
        """Load the style sheet when it differs from the loaded one; True when it changed."""
        try:
            name, dark = self.gtk_theme()
            text = css_text(current(name, dark), self.extra)
        except Exception as e:  # (a theme it cannot read: what is loaded stays)
            print("kestrel-gtk-theme: the theme could not be read: %s" % e, file=sys.stderr)
            return False
        if text == self.text:
            return False
        self.text = text
        if hasattr(self.provider, "load_from_string"):
            self.provider.load_from_string(text)
        else:
            self.provider.load_from_data(text.encode(), -1)
        if self.on_change is not None:
            self.on_change()
        return True


# ---- checks ----
def selftest():
    def eq(what, a, b):
        if a != b:
            print("selftest FAILED: %s: %r != %r" % (what, a, b), file=sys.stderr)
            sys.exit(1)
    p = Parser("""/* a comment @define-color no #000; */
@define-color a #102030; @define-color b @a; @define-color c rgba(255, 0, 0, 0.5);
@define-color d shade(#808080, 1.5); @define-color e mix(#000000, #ffffff, 0.5); @define-color f alpha(@a, 0.25);
@define-color g #abc; @define-color h white; @define-color loop @loop; @define-color bad foo(1);
@define-color i lighter(@g); @define-color j rgb(10%, 20%, 30%);""")
    eq("hex", p.get("a"), (16, 32, 48, 1.0))
    eq("ref", p.get("b"), (16, 32, 48, 1.0))
    eq("rgba", p.get("c"), (255.0, 0.0, 0.0, 0.5))
    eq("shade", hexrgb(p.get("d")), "#c0c0c0")
    eq("mix", hexrgb(p.get("e")), "#808080")
    eq("alpha", p.get("f")[3], 0.25)
    eq("short hex", p.get("g")[:3], (0xaa, 0xbb, 0xcc))
    eq("name", p.get("h"), (255, 255, 255, 1.0))
    eq("loop", p.get("loop"), None)
    eq("unknown fn", p.get("bad"), None)
    eq("missing", p.get("nothing"), None)
    eq("lighter", p.get("i") is not None, True)
    eq("percent", hexrgb(p.get("j")), "#1a334c")
    eq("over", hexrgb(over((0, 0, 0, 0.5), (255, 255, 255))), "#808080")
    eq("contrast b/w", round(contrast((0, 0, 0), (255, 255, 255)), 1), 21.0)
    eq("toward", contrast(toward((200, 200, 200, 1), (230, 230, 230, 1), 3.0), (230, 230, 230, 1)) >= 3.0, True)
    eq("toward dark", contrast(toward((70, 70, 70, 1), (50, 50, 50, 1), 4.5), (50, 50, 50, 1)) >= 4.5, True)
    # a light theme, a dark one, an unreadable one (Adwaita), a name that says dark with no file
    light = Look("T", False, "Sans 10", css_text="@define-color theme_bg_color #cecece; @define-color theme_fg_color #212121;"
                 "@define-color theme_selected_bg_color #398ee7; @define-color borders #a1a1a1;")
    eq("light", (light.dark, hexrgb(light.title_bg), hexrgb(light.title_fg)), (False, "#cecece", "#212121"))
    eq("light unfocused title differs", light.unfocused_title_fg != light.title_fg, True)
    dark = Look("T-dark", False, "Noto Sans Bold 11", css_text="@define-color theme_bg_color #3b3e3f;"
                "@define-color theme_fg_color #eeeeee; @define-color wm_bg #2f3233; @define-color wm_title #ffffff;")
    eq("dark", (dark.dark, hexrgb(dark.title_bg), hexrgb(dark.title_fg)), (True, "#2f3233", "#ffffff"))
    eq("dark by colours", Look("Plain", False, "", css_text="@define-color theme_bg_color #222;"
                                "@define-color theme_fg_color #fff;").dark, True)
    eq("adwaita light", (Look("Missing", False, "", css_text="").source, hexrgb(Look("Missing", False, "", css_text="").bg)),
       ("adwaita", "#f6f5f4"))
    eq("adwaita dark by name", hexrgb(Look("Missing-dark", False, "", css_text="").bg), "#353535")
    eq("adwaita dark by preference", hexrgb(Look("Adwaita", True, "", css_text="").bg), "#353535")
    # the theme's own rules (as Greybird-dark writes them): title bar and button
    gb = Look("G-dark", False, "", css_text="""@define-color theme_bg_color #3b3e3f; @define-color theme_fg_color #eeeeec;
@define-color borders #1d1f1f; @keyframes x { from { color: red; } }
.titlebar:not(headerbar), headerbar { padding: 0 5px; background: #343637 linear-gradient(to top, #2c2e2f, #313434 2px, #343637 3px); }
.titlebar:backdrop:not(headerbar), headerbar:backdrop { background-color: #3b3e3f; background-image: none; }
button.titlebutton, button { border: 1px solid; border-radius: 3px; border-top-color: shade(#3b3e3f, 0.8);
  background-image: linear-gradient(to bottom, #36393a, #313434 60%, #2c2e2f); }
button.flat, button:hover { background-image: linear-gradient(to bottom, #3d4142, #36393a 60%, #313434); }""")
    eq("rules: title", (hexrgb(gb.title_bg), hexrgb(gb.unfocused_title_bg), hexrgb(gb.title_fg)), ("#343637", "#3b3e3f", "#eeeeec"))
    for lk in (light, dark, gb):
        eq("title contrast %s" % lk.name, (contrast(lk.title_fg, lk.title_bg) >= 4.5,
                                           contrast(lk.unfocused_title_fg, lk.unfocused_title_bg) >= 3.0), (True, True))
    eq("rules: button", ([hexrgb(c) for c in gb.button_stops], hexrgb(gb.button_hover_stops[0]), gb.button_radius),
       (["#36393a", "#313434", "#2c2e2f"], "#3d4142", 3))
    eq("rules: border", hexrgb(gb.button_border), hexrgb(shade((0x3b, 0x3e, 0x3f, 1.0), 0.8)))
    eq("rules: css", "linear-gradient(to bottom, #36393a, #313434, #2c2e2f)" in css_text(gb) and "border-radius: 3px" in css_text(gb),
       True)
    eq("rules: none", (light.button_stops, light.button_radius), (None, 4))
    eq("font", dark.font_parts(), ("Noto Sans", 11.0, True))
    eq("font plain", light.font_parts(), ("Sans", 10.0, False))
    eq("font none", Look("x", False, "", css_text="").font_parts(), ("Sans", 10.0, False))
    eq("name dark", (name_is_dark("Greybird-dark"), name_is_dark("Adwaita"), name_is_dark("Yaru-Dark"),
                     name_is_dark("Darkroom")), (True, False, True, False))
    eq("bad names", (theme_css("../x", False), theme_css("", False), theme_css(".x", False)), (None, None, None))
    r = reg_text(dark, face="Noto Sans")
    eq("reg head", r.splitlines()[0], "REGEDIT4")
    eq("reg title", '"ActiveTitle"="47 50 51"' in r and '"TitleText"="255 255 255"' in r, True)
    eq("reg sizes", '"CaptionHeight"="-720"' in r and '"CaptionWidth"="-720"' in r and '"SmCaptionHeight"="-690"' in r, True)
    lf = logfont_hex("Noto Sans", 11, True).split(",")
    eq("logfont size", len(lf), 92)
    eq("logfont height and weight", (lf[0], lf[16], lf[17], lf[23]), ("0b", "bc", "02", "01"))
    eq("logfont face", (lf[28], lf[29], lf[30]), ("4e", "00", "6f"))
    # Greybird's selection colour in its light (#398ee7) and dark (#145ba6) variants: one blue, white text at 4.5-5:1
    blues = []
    for lk in (light, dark, gb, Look("Missing", False, "", css_text=""), Look("Missing-dark", False, "", css_text=""),
               Look("GD", False, "", css_text="@define-color theme_bg_color #3b3e3f; @define-color theme_fg_color #eeeeec;"
                    "@define-color theme_selected_bg_color #145ba6;")):
        css = css_text(lk, extra="/* own */")

        def colour(pattern):
            return Parser("@define-color x %s;" % re.search(pattern, css).group(1)).get("x")
        dimc = colour(r"\.dim-label[^{]*\{ opacity: 1; color: (#[0-9a-f]{6})")
        eq("dim contrast %s" % lk.name, contrast(dimc, lk.bg) >= 4.5, True)
        chk = colour(r"button\.toggle:checked \{ background-image: none; background-color: (#[0-9a-f]{6}); color: #ffffff")
        edge = colour(r"button\.toggle:checked \{[^}]*border-color: (#[0-9a-f]{6})")
        bbg = colour(r"background-color: (#[0-9a-f]{6}); color: #[0-9a-f]{6};\n  border: 1px")
        main_low = colour(r"button\.suggested-action \{ background-image: linear-gradient\(to bottom, #[0-9a-f]{6}, (#[0-9a-f]{6})")
        white = (255, 255, 255, 1.0)
        eq("blue under white text %s" % lk.name, 4.5 <= contrast(chk, white) <= 5.0, True)
        eq("main button's low end %s" % lk.name, contrast(main_low, white) >= 4.5, True)
        eq("chosen edge against a button and the window %s" % lk.name, min(contrast(edge, bbg), contrast(edge, lk.bg)) >= 3.5,
           True)
        eq("chosen edge two pixels %s" % lk.name, "box-shadow: inset 0 0 0 1px %s" % hexrgb(edge) in css, True)
        chip = colour(r"button\.kestrel-chip \{[^}]*border-color: (#[0-9a-f]{6})")
        eq("chip outline %s" % lk.name, contrast(chip, lk.bg) >= 3.0, True)
        back = colour(r"button:backdrop \{ color: (#[0-9a-f]{6})")
        eq("text in the background %s" % lk.name, min(contrast(back, lk.bg), contrast(back, bbg)) >= 4.5, True)
        eq("labels follow their button %s" % lk.name, "button label, button:backdrop label," in css, True)
        eq("warning text %s" % lk.name, contrast(colour(r"\.kestrel-warn \{ color: (#[0-9a-f]{6})"), lk.bg) >= 4.5, True)
        eq("danger text %s" % lk.name,
           contrast(colour(r"button\.kestrel-quiet-danger \{[^}]*; color: (#[0-9a-f]{6})"), lk.bg) >= 4.5, True)
        eq("selected weight %s" % lk.name, "font-weight: bold" in re.search(r"button:checked[^}]*\}", css).group(0), False)
        eq("sizes %s" % lk.name, all(s in css for s in (
            "headerbar { min-height: %dpx; padding: 2px 4px 1px 10px" % (TITLE_BAR - 4), "min-width: %dpx; min-height: %dpx; padding: 0" % TITLE_BUTTON,
            "min-height: %dpx; padding: 0 12px; font-weight: normal" % (BUTTON - 2),
            "button.kestrel-chip { min-height: %dpx" % (CHIP - 2), "row { min-height: %dpx" % TOUCH,
            "scrollbar slider { min-width: %dpx" % SCROLL_THUMB)), True)
        eq("own rules last %s" % lk.name, css.endswith("/* own */"), True)
        blues.append(chk)
    eq("one blue", max(abs(a - b) for x in blues for y in blues for a, b in zip(x[:3], y[:3])) <= 40, True)
    print("selftest ok")


def main(argv):
    if argv == ["--selftest"]:
        selftest()
        return 0
    if argv == ["reg"]:
        sys.stdout.write(reg_text(current()))
        return 0
    if argv == ["css"]:
        sys.stdout.write(css_text(current()))
        return 0
    if argv == ["show"]:
        lk = current()
        print("theme\t%s\ndark\t%s\nsource\t%s\nfont\t%s" % (lk.name, lk.dark, lk.source, lk.font))
        for k in ("bg", "fg", "base", "selected_bg", "selected_fg", "borders", "title_bg", "title_fg", "unfocused_title_bg",
                  "unfocused_title_fg", "error"):
            print("%s\t%s" % (k, hexrgb(getattr(lk, k))))
        return 0
    print("usage: kestrel-gtk-theme.py css | reg | show | --selftest", file=sys.stderr)
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
