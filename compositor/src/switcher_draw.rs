//! The window switcher's picture: where the panel and its tiles go ([`layout`]), the panel's
//! pixels ([`render`]) and which tile a point is on ([`hit`]). Pure functions: the switch itself
//! is switcher.rs.

use std::sync::Arc;

use smithay::utils::{Logical, Point, Rectangle};

use crate::deco::{draw_text, text_width, Canvas};

/// Grid tiles where the usable width is at least this (a tablet, a phone on its side).
const WIDE: i32 = 600;
/// Room kept between the panel and the usable area's edges, all sides together.
const MARGIN: i32 = 32;
const PANEL_RADIUS: f64 = 12.0;
const SELECTION_RADIUS: f64 = 8.0;
/// The icon's side in the corner of a window's picture, the chip around it (room on each side,
/// corner radius), and the selected picture's outline.
const CORNER_ICON: i32 = 20;
const CHIP_PAD: i32 = 2;
const CHIP_RADIUS: f64 = 5.0;
const OUTLINE: i32 = 2;

/// Where the panel and its tiles are, in logical output coordinates.
#[derive(Debug, Clone, PartialEq)]
pub struct Layout {
    pub panel: Rectangle<i32, Logical>,
    /// One per entry; entries in rows that are scrolled out of view have an empty rectangle.
    pub tiles: Vec<Rectangle<i32, Logical>>,
    pub cols: usize,
    pub rows_visible: usize,
    pub first_row: usize,
    /// The icon's side.
    pub icon: i32,
    /// The title's box.
    pub title_w: i32,
    pub title_h: i32,
    /// The title's font size.
    pub font: i32,
    pub list: bool,
    /// The window picture's box above the title (grid with previews; 0 by 0 otherwise).
    pub pic_w: i32,
    pub pic_h: i32,
    /// With more rows than fit, the row after those in view (or before them, at the end) peeks
    /// in at the panel's edge: its entries and tiles, which the panel cuts.
    pub peek: Vec<(usize, Rectangle<i32, Logical>)>,
}

/// A window's picture from the session (raw premultiplied BGRA).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Pic {
    pub w: u32,
    pub h: u32,
    pub tag: u32,
    pub px: Vec<u8>,
}

/// What a tile shows.
#[derive(Debug, Clone, Default)]
pub struct Tile {
    pub title: String,
    pub app: String,
    pub minimized: bool,
    pub icon: Option<Arc<Pic>>,
    pub title_pic: Option<Arc<Pic>>,
    pub thumb: Option<Arc<Pic>>,
}

/// The panel's colours (0xRRGGBB).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct Colours {
    pub bg: u32,
    pub fg: u32,
    pub sel_bg: u32,
    pub sel_fg: u32,
}

impl Colours {
    /// Android's dark or light look, where no desktop theme is known.
    pub fn android(dark: bool) -> Colours {
        if dark {
            Colours { bg: 0x2E2E33, fg: 0xE8E8EC, sel_bg: 0x3A6EA5, sel_fg: 0xFFFFFF }
        } else {
            Colours { bg: 0xF0F0F4, fg: 0x1C1C21, sel_bg: 0x1C71D8, sel_fg: 0xFFFFFF }
        }
    }

    /// These colours with each text on its background at least [`READABLE`] apart: a
    /// background is made darker (under light text) or lighter (under dark text) just enough;
    /// where even that is not enough, the text becomes black or white. The second value is
    /// true when a text colour changed (titles the session drew in the theme's colours no
    /// longer match).
    pub fn readable(self) -> (Colours, bool) {
        let (bg, fg) = fit_pair(self.bg, self.fg);
        let (sel_bg, sel_fg) = fit_pair(self.sel_bg, self.sel_fg);
        (Colours { bg, fg, sel_bg, sel_fg }, fg != self.fg || sel_fg != self.sel_fg)
    }
}

/// The contrast every text keeps with what is behind it (WCAG's ratio for body text).
pub const READABLE: f64 = 4.5;

/// The relative luminance of a 0xRRGGBB colour (WCAG).
fn luminance(rgb: u32) -> f64 {
    let ch = |s: u32| {
        let c = ((rgb >> s) & 255) as f64 / 255.0;
        if c <= 0.03928 {
            c / 12.92
        } else {
            ((c + 0.055) / 1.055).powf(2.4)
        }
    };
    0.2126 * ch(16) + 0.7152 * ch(8) + 0.0722 * ch(0)
}

/// The contrast ratio of two colours (1 to 21).
pub fn contrast(a: u32, b: u32) -> f64 {
    let (la, lb) = (luminance(a), luminance(b));
    (la.max(lb) + 0.05) / (la.min(lb) + 0.05)
}

/// A background and its text, the background moved toward black (under light text) or white
/// (under dark text) only as far as needed for [`READABLE`]; else black or white text.
fn fit_pair(bg: u32, fg: u32) -> (u32, u32) {
    if contrast(bg, fg) >= READABLE {
        return (bg, fg);
    }
    let away = if luminance(fg) > luminance(bg) { 0x000000 } else { 0xFFFFFF };
    for step in 1..=50 {
        let b = mix(bg, away, step as f64 / 50.0);
        if contrast(b, fg) >= READABLE {
            return (b, fg);
        }
    }
    (bg, if contrast(bg, 0xFFFFFF) >= contrast(bg, 0x000000) { 0xFFFFFF } else { 0x000000 })
}

/// How far a minimised window's title moves toward its background (about 30%, less where that
/// would leave it under [`READABLE`]).
fn dim_amount(fg: u32, back: u32) -> f64 {
    let mut t: f64 = 0.3;
    while t > 0.0 && contrast(mix(fg, back, t), back) < READABLE {
        t -= 0.02;
    }
    t.max(0.0)
}

/// Sizes of one tile kind.
struct Metrics {
    tile_w: i32,
    tile_h: i32,
    icon: i32,
    gap: i32,
    pad: i32,
    title_h: i32,
    font: i32,
    /// The window picture's box (previews).
    pic: (i32, i32),
}

fn metrics(area_w: i32, list: bool, preview: bool) -> Metrics {
    let wide = area_w >= WIDE;
    if list {
        Metrics { tile_w: 0, tile_h: 40, icon: 24, gap: 2, pad: 8, title_h: 20, font: 14, pic: (0, 0) }
    } else if preview && wide {
        Metrics { tile_w: 168, tile_h: 132, icon: 48, gap: 6, pad: 12, title_h: 20, font: 13, pic: (152, 96) }
    } else if preview {
        Metrics { tile_w: 120, tile_h: 104, icon: 40, gap: 6, pad: 12, title_h: 18, font: 12, pic: (104, 64) }
    } else if wide {
        Metrics { tile_w: 112, tile_h: 104, icon: 48, gap: 6, pad: 12, title_h: 20, font: 13, pic: (0, 0) }
    } else {
        Metrics { tile_w: 88, tile_h: 88, icon: 40, gap: 6, pad: 12, title_h: 18, font: 12, pic: (0, 0) }
    }
}

/// The layout for `n` entries with `selected` in view, centred in `area` (the usable area); the
/// grid's tiles have room for a window's picture when `preview` (the list never has).
pub fn layout(n: usize, selected: usize, area: Rectangle<i32, Logical>, list: bool, preview: bool) -> Layout {
    layout_scrolled(n, selected, 0, area, list, preview)
}

/// As [`layout`], keeping the first row shown at `first_row` when the selection is still in view
/// from there (the rows do not jump back while the selection moves up).
pub fn layout_scrolled(n: usize, selected: usize, first_row: usize, area: Rectangle<i32, Logical>, list: bool, preview: bool) -> Layout {
    let m = metrics(area.size.w, list, preview);
    let tile_w = if list { (area.size.w - MARGIN).min(420) - 2 * m.pad } else { m.tile_w }.max(1);
    let fit = |avail: i32, size: i32| (((avail - 2 * m.pad + m.gap) / (size + m.gap)).max(1)) as usize;
    let cols = if list { 1 } else { fit(area.size.w - MARGIN, tile_w).min(n.max(1)) };
    let rows = n.div_ceil(cols).max(1);
    let step = m.tile_h + m.gap;
    let mut rows_visible = fit(area.size.h - MARGIN, m.tile_h).min(rows);
    // more rows than fit: half a row more shows that the rows scroll
    let peek = if rows_visible < rows {
        rows_visible = fit(area.size.h - MARGIN - step / 2, m.tile_h).min(rows);
        step / 2
    } else {
        0
    };
    let sel_row = selected.min(n.saturating_sub(1)) / cols;
    let mut first = first_row.min(rows - rows_visible);
    if sel_row < first {
        first = sel_row;
    } else if sel_row >= first + rows_visible {
        first = sel_row + 1 - rows_visible;
    }
    // the row that peeks in: the next one, or at the end the one before those in view (above)
    let peek_row = (peek > 0).then(|| if first + rows_visible < rows { (first + rows_visible, false) } else { (first - 1, true) });
    let top = if peek_row.is_some_and(|(_, above)| above) { peek } else { 0 };
    let pw = 2 * m.pad + cols as i32 * tile_w + (cols as i32 - 1) * m.gap;
    let ph = 2 * m.pad + rows_visible as i32 * m.tile_h + (rows_visible as i32 - 1) * m.gap + peek;
    let panel = Rectangle::new((area.loc.x + (area.size.w - pw) / 2, area.loc.y + (area.size.h - ph) / 2).into(), (pw, ph).into());
    // rows are filled from the left, the last one too
    let at = |i: usize| {
        let (row, col) = (i / cols, i % cols);
        let x = panel.loc.x + m.pad + col as i32 * (tile_w + m.gap);
        let y = panel.loc.y + m.pad + top + (row as i32 - first as i32) * step;
        Rectangle::new((x, y).into(), (tile_w, m.tile_h).into())
    };
    let tiles = (0..n).map(|i| if (first..first + rows_visible).contains(&(i / cols)) { at(i) } else { Rectangle::default() }).collect();
    let peek = peek_row.map(|(r, _)| (r * cols..((r + 1) * cols).min(n)).map(|i| (i, at(i))).collect()).unwrap_or_default();
    let title_w = if list { tile_w - m.icon - 26 } else { tile_w - 12 };
    Layout { panel, tiles, cols, rows_visible, first_row: first, icon: m.icon, title_w: title_w.max(1), title_h: m.title_h, font: m.font, list, pic_w: m.pic.0, pic_h: m.pic.1, peek }
}

/// The entry whose tile holds `p`.
pub fn hit(layout: &Layout, p: Point<f64, Logical>) -> Option<usize> {
    let peek = || layout.peek.iter().find(|(_, t)| t.intersection(layout.panel).is_some_and(|v| v.to_f64().contains(p))).map(|(i, _)| *i);
    layout.tiles.iter().position(|t| t.size.w > 0 && t.to_f64().contains(p)).or_else(peek)
}

/// The pixel sizes the session's pictures are drawn at for `layout` at output scale `k`: the
/// icon's side, the title's box (width, height) and the title's font size.
pub fn pic_sizes(layout: &Layout, k: f64) -> (u32, u32, u32, u32) {
    let px = |v: i32| ((v as f64 * k).round() as i64).clamp(1, 16384) as u32;
    (px(layout.icon), px(layout.title_w), px(layout.title_h), px(layout.font))
}

/// The pixel box a window's picture is made to fit at output scale `k` (0 by 0: no pictures).
pub fn pic_box(layout: &Layout, k: f64) -> (u32, u32) {
    let px = |v: i32| ((v as f64 * k).round() as i64).clamp(0, 4096) as u32;
    (px(layout.pic_w), px(layout.pic_h))
}

/// The picture's size in pixels at output scale `k`.
pub fn image_size(layout: &Layout, k: f64) -> (u32, u32) {
    let px = |v: i32| ((v as f64 * k).round() as i64).clamp(1, 16384) as u32;
    (px(layout.panel.size.w), px(layout.panel.size.h))
}

/// `a` and `b` mixed: `t` of `b`.
fn mix(a: u32, b: u32, t: f64) -> u32 {
    let ch = |s: u32| ((a >> s) & 255) as f64 * (1.0 - t) + ((b >> s) & 255) as f64 * t;
    (ch(16).round() as u32) << 16 | (ch(8).round() as u32) << 8 | ch(0).round() as u32
}

/// A rounded rectangle of `rgb` (px), anti-aliased at the corners. The run between the corners
/// of each row has one coverage and is filled at once (a fully covered run is written directly):
/// a panel of a few million pixels is drawn per selection change.
fn round_rect(c: &mut Canvas, x: f64, y: f64, w: f64, h: f64, r: f64, rgb: u32) {
    let r = r.min(w / 2.0).min(h / 2.0).max(0.0);
    let (x0, y0) = (x.floor().max(0.0) as i32, y.floor().max(0.0) as i32);
    let (x1, y1) = (((x + w).ceil() as i32).min(c.w as i32), ((y + h).ceil() as i32).min(c.h as i32));
    // the run between the rounded corners: pixel centres at least half a pixel inside them
    let (ma, mb) = (((x + r).ceil() as i32).max(x0), ((x + w - r).floor() as i32).min(x1));
    let px_of = |rgb: u32| [(rgb & 255) as u8, ((rgb >> 8) & 255) as u8, ((rgb >> 16) & 255) as u8, 255u8];
    let solid = px_of(rgb);
    for py in y0..y1 {
        let fy = py as f64 + 0.5;
        let cy = if fy < y + r { y + r } else if fy > y + h - r { y + h - r } else { fy };
        let vy = ((fy - y).min(y + h - fy) + 0.5).clamp(0.0, 1.0);
        let one = |c: &mut Canvas, px: i32| {
            let fx = px as f64 + 0.5;
            let cx = if fx < x + r { x + r } else if fx > x + w - r { x + w - r } else { fx };
            let cov = if cx != fx && cy != fy {
                let d = ((fx - cx).powi(2) + (fy - cy).powi(2)).sqrt();
                (r - d + 0.5).clamp(0.0, 1.0)
            } else {
                ((fx - x).min(x + w - fx) + 0.5).clamp(0.0, 1.0).min(vy)
            };
            c.blend(px, py, rgb, cov);
        };
        if ma >= mb {
            for px in x0..x1 {
                one(c, px);
            }
            continue;
        }
        for px in x0..ma {
            one(c, px);
        }
        if vy >= 1.0 {
            // the run's first pixel, then doubled until the run is full (memory copies)
            let row = py as usize * c.w * 4;
            let run = &mut c.px[row + ma as usize * 4..row + mb as usize * 4];
            run[..4].copy_from_slice(&solid);
            let mut filled = 4;
            while filled < run.len() {
                let n = filled.min(run.len() - filled);
                run.copy_within(..n, filled);
                filled += n;
            }
        } else {
            for px in ma..mb {
                c.blend(px, py, rgb, vy);
            }
        }
        for px in mb..x1 {
            one(c, px);
        }
    }
}

/// Rows `sy..sy + sh` of `pic` drawn into the pixel box `(x, y, w, h)` of `c` (scaled
/// nearest-neighbour when the sizes differ), at opacity `a`. Opaque pixels at full opacity are
/// copied (a window's picture is drawn per selection change and per window).
fn blit(c: &mut Canvas, pic: &Pic, (sy, sh): (u32, u32), (x, y, w, h): (f64, f64, f64, f64), a: f64) {
    let (x0, y0) = (x.round() as i64, y.round() as i64);
    let (w, h) = (w.round().max(1.0) as i64, h.round().max(1.0) as i64);
    let a = (a.clamp(0.0, 1.0) * 256.0) as u32;
    let full = a >= 256;
    // the columns inside the canvas and the picture's column each one shows
    let (dx0, dx1) = ((-x0).max(0), (c.w as i64 - x0).min(w));
    if dx0 >= dx1 {
        return;
    }
    let cols: Vec<usize> = (dx0..dx1).map(|dx| ((dx as u64 * pic.w as u64 / w as u64) as u32).min(pic.w - 1) as usize * 4).collect();
    for dy in 0..h {
        let py = y0 + dy;
        if py < 0 || py >= c.h as i64 {
            continue;
        }
        let srow = (sy + (dy as u64 * sh as u64 / h as u64) as u32).min(pic.h - 1);
        let src = &pic.px[(srow * pic.w * 4) as usize..((srow + 1) * pic.w * 4) as usize];
        let o0 = (py as usize * c.w + (x0 + dx0) as usize) * 4;
        let dst = &mut c.px[o0..o0 + cols.len() * 4];
        for (d, sc) in dst.chunks_exact_mut(4).zip(&cols) {
            let s = &src[*sc..*sc + 4];
            if full && s[3] == 255 {
                d.copy_from_slice(s);
                continue;
            }
            let sa = s[3] as u32 * a / 256;
            if sa == 0 {
                continue;
            }
            for i in 0..4 {
                let sv = if i == 3 { sa } else { s[i] as u32 * a / 256 };
                d[i] = (sv + d[i] as u32 * (255 - sa) / 255).min(255) as u8;
            }
        }
    }
}

/// The columns of rows `sy..sy + sh` of `pic` that are not see-through (first, last).
fn extent(pic: &Pic, sy: u32, sh: u32) -> Option<(u32, u32)> {
    let mut out: Option<(u32, u32)> = None;
    for y in sy..(sy + sh).min(pic.h) {
        for x in 0..pic.w {
            if pic.px[((y * pic.w + x) * 4 + 3) as usize] != 0 {
                out = Some(out.map_or((x, x), |(a, b)| (a.min(x), b.max(x))));
            }
        }
    }
    out
}

/// Whether Kestrel's font has a glyph for some character of `text` (not a space).
fn drawable(text: &str) -> bool {
    use ab_glyph::Font;
    crate::deco::font().is_some_and(|f| text.chars().any(|ch| !ch.is_whitespace() && f.glyph_id(ch).0 != 0))
}

/// The tint of an application's lettered tile.
fn tint(app: &str) -> u32 {
    const PALETTE: [u32; 8] = [0x3D7CC9, 0x2E9E6B, 0xC2562B, 0x8A55C7, 0xC23D6C, 0x1F8C9E, 0xB0862A, 0x5B6B7C];
    // FNV-1a
    let h = app.bytes().fold(0x811c_9dc5u32, |h, b| (h ^ b as u32).wrapping_mul(0x0100_0193));
    PALETTE[(h % PALETTE.len() as u32) as usize]
}

/// The letter of a tile: the application's name (the last part of a reverse-DNS id), else the
/// title's, else `?`.
fn letter(app: &str, title: &str) -> String {
    let name = app.rsplit('.').next().unwrap_or(app);
    name.chars().chain(title.chars()).find(|c| c.is_alphanumeric()).map(|c| c.to_uppercase().collect()).unwrap_or_else(|| "?".to_string())
}

/// The panel's pixels (premultiplied BGRA, [`image_size`]) at output scale `k`: the rounded
/// panel, the selection (none when `selected` is past the entries), and per tile a lettered
/// icon and a one-line title (in the list, icon and title side by side). Minimised windows are
/// dimmed.
pub fn render(layout: &Layout, entries: &[Tile], selected: usize, colours: Colours, k: f64) -> Vec<u8> {
    render_into(Vec::new(), layout, entries, selected, colours, k)
}

/// As [`render`], drawn in `buf` (the memory of an earlier picture: a large panel's fresh memory
/// costs more to touch the first time than to draw).
pub fn render_into(mut buf: Vec<u8>, layout: &Layout, entries: &[Tile], selected: usize, colours: Colours, k: f64) -> Vec<u8> {
    let (w, h) = image_size(layout, k);
    buf.clear();
    buf.resize(w as usize * h as usize * 4, 0);
    let mut c = Canvas { w: w as usize, h: h as usize, px: buf };
    round_rect(&mut c, 0.0, 0.0, w as f64, h as f64, PANEL_RADIUS * k, colours.bg);
    let origin = layout.panel.loc;
    let at = |v: i32, o: i32| (v - o) as f64 * k;
    for (i, (rect, tile)) in layout.tiles.iter().zip(entries).enumerate() {
        if rect.size.w <= 0 {
            continue;
        }
        let r = (at(rect.loc.x, origin.x), at(rect.loc.y, origin.y), rect.size.w as f64 * k, rect.size.h as f64 * k);
        draw_tile(&mut c, layout, r, tile, i == selected, colours, k);
    }
    // the row peeking in, cut at the panel's edge (outside the picture)
    for (i, rect) in &layout.peek {
        if let Some(tile) = entries.get(*i) {
            let r = (at(rect.loc.x, origin.x), at(rect.loc.y, origin.y), rect.size.w as f64 * k, rect.size.h as f64 * k);
            draw_tile(&mut c, layout, r, tile, false, colours, k);
        }
    }
    c.px
}

/// The selected tile on its own (premultiplied BGRA, [`tile_size`]), shown over the panel drawn
/// with no selection: moving the selection draws only this.
pub fn render_selected(layout: &Layout, tile: &Tile, rect: Rectangle<i32, Logical>, colours: Colours, k: f64) -> Vec<u8> {
    let (w, h) = tile_size(rect, k);
    let mut c = Canvas { w: w as usize, h: h as usize, px: vec![0; w as usize * h as usize * 4] };
    draw_tile(&mut c, layout, (0.0, 0.0, w as f64, h as f64), tile, true, colours, k);
    c.px
}

/// The size in pixels of a tile's own picture at output scale `k`.
pub fn tile_size(rect: Rectangle<i32, Logical>, k: f64) -> (u32, u32) {
    let px = |v: i32| ((v as f64 * k).round() as i64).clamp(1, 4096) as u32;
    (px(rect.size.w), px(rect.size.h))
}

/// A window's own icon at `side` pixels square, as a picture (premultiplied BGRA): averaged
/// down from a larger icon, bilinear up from a smaller one. Its tag follows the icon's pixels
/// and the side, so a changed icon is drawn again.
pub fn own_icon_pic(icon: &crate::window::OwnIcon, side: u32) -> Pic {
    let side = side.max(1);
    let (w, h) = (icon.w.max(1) as usize, icon.h.max(1) as usize);
    let src = |x: usize, y: usize| -> [f64; 4] {
        let o = (y * w + x) * 4;
        let p = &icon.rgba[o..o + 4];
        // RGBA in, BGRA out
        [p[2] as f64, p[1] as f64, p[0] as f64, p[3] as f64]
    };
    let n = side as usize;
    let mut px = Vec::with_capacity(n * n * 4);
    for y in 0..n {
        for x in 0..n {
            let mut acc = [0f64; 4];
            if w >= n && h >= n {
                // every source pixel under this one, equally
                let (x0, x1) = (x * w / n, ((x + 1) * w / n).max(x * w / n + 1));
                let (y0, y1) = (y * h / n, ((y + 1) * h / n).max(y * h / n + 1));
                for sy in y0..y1 {
                    for sx in x0..x1 {
                        let p = src(sx, sy);
                        for i in 0..4 {
                            acc[i] += p[i];
                        }
                    }
                }
                let count = ((x1 - x0) * (y1 - y0)) as f64;
                for v in &mut acc {
                    *v /= count;
                }
            } else {
                let fx = ((x as f64 + 0.5) * w as f64 / n as f64 - 0.5).clamp(0.0, (w - 1) as f64);
                let fy = ((y as f64 + 0.5) * h as f64 / n as f64 - 0.5).clamp(0.0, (h - 1) as f64);
                let (x0, y0) = (fx.floor() as usize, fy.floor() as usize);
                let (x1, y1) = ((x0 + 1).min(w - 1), (y0 + 1).min(h - 1));
                let (tx, ty) = (fx - x0 as f64, fy - y0 as f64);
                let (a, b, c, d) = (src(x0, y0), src(x1, y0), src(x0, y1), src(x1, y1));
                for i in 0..4 {
                    acc[i] = (a[i] * (1.0 - tx) + b[i] * tx) * (1.0 - ty) + (c[i] * (1.0 - tx) + d[i] * tx) * ty;
                }
            }
            // premultiplied: no channel above alpha
            let a = acc[3].round().clamp(0.0, 255.0);
            px.extend([acc[0].round().min(a) as u8, acc[1].round().min(a) as u8, acc[2].round().min(a) as u8, a as u8]);
        }
    }
    let tag = crate::switcher_feed::fnv1a(&[icon.hash.to_le_bytes(), side.to_le_bytes()].concat());
    Pic { w: side, h: side, tag, px }
}

/// A tile's icon in the pixel square `(x, y, side)`: the one the session found (theme or window),
/// else the window's own, else the lettered tile.
fn draw_icon(c: &mut Canvas, tile: &Tile, (x, y, side): (f64, f64, f64), alpha: f64, dim: &dyn Fn(u32) -> u32) {
    if let Some(p) = &tile.icon {
        blit(c, p, (0, p.h), (x, y, side, side), alpha);
    } else {
        round_rect(c, x, y, side, side, side * 0.22, dim(tint(&tile.app)));
        let lp = (side * 0.55) as f32;
        let l = letter(&tile.app, &tile.title);
        let lw = text_width(&l, lp);
        draw_text(c, &l, x + (side - lw) / 2.0, y + side / 2.0 + lp as f64 * 0.36, lp, side, dim(0xFFFFFF));
    }
}

/// One tile in the pixel rectangle `(x, y, w, h)` of `c`: the selection behind it when
/// `sel`, the lettered icon and the one-line title (the app's name when the font draws none of
/// the title's characters); dimmed when the window is minimised.
fn draw_tile(c: &mut Canvas, layout: &Layout, (tx, ty, tw, th): (f64, f64, f64, f64), tile: &Tile, sel: bool, colours: Colours, k: f64) {
    let back = if sel { colours.sel_bg } else { colours.bg };
    if sel {
        round_rect(c, tx, ty, tw, th, SELECTION_RADIUS * k, colours.sel_bg);
    }
    // a minimised window's icon is faded; its title less, and not when selected
    let dim = |rgb: u32| if tile.minimized { mix(rgb, back, 0.5) } else { rgb };
    let text = if sel { colours.sel_fg } else { colours.fg };
    let text_dim = if tile.minimized && !sel { dim_amount(text, back) } else { 0.0 };
    let icon = layout.icon as f64 * k;
    let title_h = layout.title_h as f64 * k;
    let alpha = if tile.minimized { 0.5 } else { 1.0 };
    let (title_x, title_y) = if layout.list {
        let ix = tx + 8.0 * k;
        draw_icon(c, tile, (ix, ty + (th - icon) / 2.0, icon), alpha, &dim);
        (ix + icon + 10.0 * k, ty + (th - title_h) / 2.0)
    } else if layout.pic_w > 0 {
        // the window's picture in its box above the title, its icon small in the picture's
        // corner; a window with no picture shows its icon in the box
        let (bw, bh) = (layout.pic_w as f64 * k, layout.pic_h as f64 * k);
        let top = ty + (th - (bh + 6.0 * k + title_h)) / 2.0;
        let bx = tx + (tw - bw) / 2.0;
        match &tile.thumb {
            Some(p) => {
                let f = (bw / p.w as f64).min(bh / p.h as f64).min(1.0);
                let (pw, ph) = ((p.w as f64 * f).round().max(1.0), (p.h as f64 * f).round().max(1.0));
                let (px, py) = ((bx + (bw - pw) / 2.0).round(), (top + (bh - ph) / 2.0).round());
                blit(c, p, (0, p.h), (px, py, pw, ph), alpha);
                let line = (OUTLINE as f64 * k).round().max(1.0);
                if sel {
                    // the selected picture is outlined inside its edge
                    for (x, y, w, h) in [(px, py, pw, line), (px, py + ph - line, pw, line), (px, py, line, ph), (px + pw - line, py, line, ph)] {
                        round_rect(c, x, y, w, h, 0.0, colours.sel_fg);
                    }
                }
                // the icon on a small chip of the panel's colour in the picture's corner
                let s = (CORNER_ICON as f64 * k).round();
                let pad = (CHIP_PAD as f64 * k).round();
                let (cx, cy) = (px + pw - line - s - 2.0 * pad, py + ph - line - s - 2.0 * pad);
                round_rect(c, cx, cy, s + 2.0 * pad, s + 2.0 * pad, CHIP_RADIUS * k, colours.bg);
                draw_icon(c, tile, (cx + pad, cy + pad, s), alpha, &dim);
            }
            None => draw_icon(c, tile, (bx + (bw - icon) / 2.0, top + (bh - icon) / 2.0, icon), alpha, &dim),
        }
        (tx + 6.0 * k, top + bh + 6.0 * k)
    } else {
        let top = ty + (th - (icon + 8.0 * k + title_h)) / 2.0;
        draw_icon(c, tile, (tx + (tw - icon) / 2.0, top, icon), alpha, &dim);
        (tx + 6.0 * k, top + icon + 8.0 * k)
    };
    let max_w = layout.title_w as f64 * k;
    // the title as the session drew it (its upper half in the text colour, its lower half in the
    // selection's), centred under the icon in the grid; Kestrel's own font until it arrives
    if let Some(p) = &tile.title_pic {
        let row = p.h / 2;
        let sy = if sel { row } else { 0 };
        if let Some((a, b)) = extent(p, sy, row) {
            let x = if layout.list { title_x } else { title_x + ((max_w - (b - a + 1) as f64) / 2.0).round() - a as f64 };
            blit(c, p, (sy, row), (x, title_y, p.w as f64, row as f64), 1.0 - text_dim);
            return;
        }
    }
    let fg = mix(text, back, text_dim);
    let fp = (layout.font as f64 * k) as f32;
    let base = title_y + title_h / 2.0 + fp as f64 * 0.36;
    let line = |c: &mut Canvas, text: &str| {
        // a title with nothing Kestrel's font can draw is not drawn as empty boxes
        if !drawable(text) {
            return false;
        }
        let tw_px = text_width(text, fp);
        let x = if layout.list || tw_px >= max_w { title_x } else { title_x + (max_w - tw_px) / 2.0 };
        draw_text(c, text, x, base, fp, max_w, fg)
    };
    if !line(c, &tile.title) && !tile.app.is_empty() {
        line(c, &tile.app);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn area(w: i32, h: i32) -> Rectangle<i32, Logical> {
        Rectangle::new((0, 0).into(), (w, h).into())
    }

    fn check(n: usize, a: Rectangle<i32, Logical>, list: bool, preview: bool) {
        for selected in [0, n / 2, n - 1] {
            let l = layout(n, selected, a, list, preview);
            assert_eq!(l.tiles.len(), n);
            assert!(a.contains_rect(l.panel), "{n} at {a:?}: panel {:?} inside", l.panel);
            let shown: Vec<_> = l.tiles.iter().filter(|t| t.size.w > 0).collect();
            assert!(!shown.is_empty());
            for t in &shown {
                assert!(l.panel.contains_rect(**t), "tile {t:?} inside the panel {:?}", l.panel);
                assert!(t.size.w.min(t.size.h) >= 40, "tile {t:?} at least 40 units");
            }
            assert!(l.tiles[selected].size.w > 0, "{n} at {a:?}: selected {selected} in view");
            assert_eq!(hit(&l, l.tiles[selected].to_f64().loc + Point::from((5.0, 5.0))), Some(selected));
        }
    }

    #[test]
    fn layouts_fit_tablet_and_phone() {
        for (w, h) in [(1280, 800), (412, 800), (800, 1280), (1280, 400)] {
            for n in [1, 6, 40] {
                check(n, area(w, h), false, false);
                check(n, area(w, h), false, true);
                check(n, area(w, h), true, false);
            }
        }
    }

    #[test]
    fn small_tiles_under_600_units() {
        let wide = layout(6, 0, area(1280, 800), false, false);
        let narrow = layout(6, 0, area(412, 800), false, false);
        assert_eq!(wide.tiles[0].size, (112, 104).into());
        assert_eq!(narrow.tiles[0].size, (88, 88).into());
        assert!(narrow.cols < wide.cols);
        assert_eq!(wide.cols, 6, "no more columns than entries");
        assert_eq!(layout(1, 0, area(1280, 800), false, false).cols, 1);
        // with window pictures: bigger tiles with a picture box; the list has none
        let wide = layout(6, 0, area(1280, 800), false, true);
        let narrow = layout(6, 0, area(412, 800), false, true);
        assert_eq!((wide.tiles[0].size, wide.pic_w, wide.pic_h), ((168, 132).into(), 152, 96));
        assert_eq!((narrow.tiles[0].size, narrow.pic_w, narrow.pic_h), ((120, 104).into(), 104, 64));
        assert_eq!(layout(6, 0, area(1280, 800), true, true).pic_w, 0);
    }

    #[test]
    fn panel_is_centred_in_the_usable_area() {
        let a = Rectangle::new((0, 40).into(), (1280, 760).into());
        let l = layout(3, 0, a, false, false);
        assert_eq!(l.panel.loc.x * 2 + l.panel.size.w, 1280);
        assert_eq!((l.panel.loc.y - 40) * 2 + l.panel.size.h, 760);
    }

    #[test]
    fn rows_scroll_to_the_selection() {
        // 40 windows at a phone's size: not every row fits
        let a = area(412, 500);
        let l = layout(40, 39, a, false, false);
        assert!(l.rows_visible < 40usize.div_ceil(l.cols));
        assert!(l.tiles[39].size.w > 0 && l.tiles[0].size.w == 0);
        // moving up from there keeps the rows until the selection leaves them
        let first = l.first_row;
        let up = layout_scrolled(40, 39 - l.cols, first, a, false, false);
        assert_eq!(up.first_row, first);
        let top = layout_scrolled(40, 0, first, a, false, false);
        assert_eq!(top.first_row, 0);
    }

    #[test]
    fn render_sizes_and_selection() {
        let l = layout(2, 1, area(1280, 800), false, false);
        let tiles = vec![Tile { title: "Terminal".into(), app: "xfce4-terminal".into(), ..Default::default() }, Tile { title: "Notes".into(), app: "mousepad".into(), minimized: true, ..Default::default() }];
        let c = Colours::android(true);
        let px = render(&l, &tiles, 1, c, 2.0);
        let (w, h) = image_size(&l, 2.0);
        assert_eq!(px.len(), (w * h * 4) as usize);
        // the middle of the panel's top edge is the background; a selected tile's corner the selection
        let at = |x: u32, y: u32| {
            let o = ((y * w + x) * 4) as usize;
            (px[o + 2] as u32) << 16 | (px[o + 1] as u32) << 8 | px[o] as u32
        };
        assert_eq!(at(w / 2, 2), c.bg);
        let t = l.tiles[1];
        let (sx, sy) = (((t.loc.x - l.panel.loc.x + 4) * 2) as u32, ((t.loc.y - l.panel.loc.y + 4) * 2) as u32);
        assert_eq!(at(sx, sy), c.sel_bg);
        // the panel's corner is see-through
        assert_eq!(px[3], 0);
    }

    #[test]
    fn rounded_rectangle_runs_match_a_pixel_by_pixel_fill() {
        // the reference: every pixel's coverage computed and blended on its own
        fn naive(c: &mut Canvas, x: f64, y: f64, w: f64, h: f64, r: f64, rgb: u32) {
            for py in 0..c.h as i32 {
                for px in 0..c.w as i32 {
                    let (fx, fy) = (px as f64 + 0.5, py as f64 + 0.5);
                    let cx = fx.clamp(x + r, x + w - r);
                    let cy = fy.clamp(y + r, y + h - r);
                    let edge = ((fx - x).min(x + w - fx) + 0.5).clamp(0.0, 1.0).min(((fy - y).min(y + h - fy) + 0.5).clamp(0.0, 1.0));
                    let cov = if cx != fx && cy != fy { (r - ((fx - cx).powi(2) + (fy - cy).powi(2)).sqrt() + 0.5).clamp(0.0, 1.0) } else { edge };
                    c.blend(px, py, rgb, cov);
                }
            }
        }
        for (x, y, w, h, r) in [(0.0, 0.0, 40.0, 30.0, 6.0), (3.5, 2.25, 20.7, 11.3, 4.0), (1.0, 1.0, 8.0, 8.0, 4.0), (0.0, 0.0, 40.0, 30.0, 0.0)] {
            let mut a = Canvas { w: 48, h: 36, px: vec![0; 48 * 36 * 4] };
            let mut b = Canvas { w: 48, h: 36, px: vec![0; 48 * 36 * 4] };
            round_rect(&mut a, x, y, w, h, r, 0x3A6EA5);
            naive(&mut b, x, y, w, h, r, 0x3A6EA5);
            let worst = a.px.iter().zip(&b.px).map(|(p, q)| (*p as i32 - *q as i32).abs()).max().unwrap();
            assert!(worst <= 1, "({x}, {y}, {w}, {h}, {r}): off by {worst}");
        }
    }

    #[test]
    fn a_title_with_no_glyph_shows_the_app_name_alone() {
        // Android's font: not on every machine the tests run on
        if crate::deco::font().is_none() {
            return;
        }
        let l = layout(1, 0, area(1280, 800), false, false);
        let c = Colours::android(true);
        let draw = |title: &str, app: &str| render(&l, &[Tile { title: title.into(), app: app.into(), ..Default::default() }], usize::MAX, c, 1.0);
        // the CJK title draws nothing of its own: the same pixels as an empty title
        assert_eq!(draw("日本語のウィンドウ", "org.example.App"), draw("", "org.example.App"));
        assert_ne!(draw("Notes", "org.example.App"), draw("", "org.example.App"));
    }

    #[test]
    fn every_text_pair_is_made_readable() {
        // Android's own colours already are
        for dark in [true, false] {
            let c = Colours::android(dark);
            assert_eq!(c.readable(), (c, false));
            assert!(contrast(c.sel_bg, c.sel_fg) >= READABLE && contrast(c.bg, c.fg) >= READABLE);
        }
        // Greybird's selection (white on #398ee7): the selection is darkened just enough, the
        // text kept
        let grey = Colours { bg: 0xCECECE, fg: 0x3C3C3C, sel_bg: 0x398EE7, sel_fg: 0xFFFFFF };
        let (r, changed) = grey.readable();
        assert!(!changed);
        assert_eq!((r.bg, r.fg, r.sel_fg), (grey.bg, grey.fg, grey.sel_fg));
        assert!(contrast(r.sel_bg, r.sel_fg) >= READABLE);
        assert!(contrast(r.sel_bg, r.sel_fg) < READABLE + 0.5, "no darker than needed");
        assert!(luminance(r.sel_bg) < luminance(grey.sel_bg));
        // dark text on a mid background: the background is lightened
        let (r, _) = Colours { bg: 0x777777, fg: 0x111111, sel_bg: 0x3A6EA5, sel_fg: 0xFFFFFF }.readable();
        assert!(luminance(r.bg) > luminance(0x777777) && contrast(r.bg, r.fg) >= READABLE);
        // dark text a little lighter than its background: even black behind it is not enough,
        // so the text becomes white
        let (r, changed) = Colours { bg: 0x444444, fg: 0x555555, sel_bg: 0x3A6EA5, sel_fg: 0xFFFFFF }.readable();
        assert!(changed && r.fg == 0xFFFFFF && r.bg == 0x444444 && contrast(r.bg, r.fg) >= READABLE);
    }

    #[test]
    fn dimmed_titles_stay_readable() {
        for (fg, bg) in [(0xE8E8EC, 0x2E2E33), (0x1C1C21, 0xF0F0F4), (0xEEEEEC, 0x3B3E3F), (0x3C3C3C, 0xCECECE)] {
            let t = dim_amount(fg, bg);
            assert!(t > 0.0 && t <= 0.3);
            assert!(contrast(mix(fg, bg, t), bg) >= READABLE, "{fg:06x} on {bg:06x}");
        }
        assert!((dim_amount(0xE8E8EC, 0x2E2E33) - 0.3).abs() < 1e-9, "about 30% where that stays readable");
    }

    /// The colours (0xRRGGBB) of a picture's pixels.
    fn colours_of(px: &[u8]) -> std::collections::HashSet<u32> {
        px.chunks_exact(4).map(|p| (p[2] as u32) << 16 | (p[1] as u32) << 8 | p[0] as u32).collect()
    }

    #[test]
    fn a_selected_minimised_title_is_not_dimmed() {
        if crate::deco::font().is_none() {
            return;
        }
        let l = layout(1, 0, area(1280, 800), false, false);
        let c = Colours::android(true);
        let tile = Tile { title: "Notes".into(), app: "mousepad".into(), minimized: true, ..Default::default() };
        let sel = render_selected(&l, &tile, l.tiles[0], c, 2.0);
        assert!(colours_of(&sel).contains(&c.sel_fg), "the selection's own text colour");
        let unsel = render(&l, &[tile], usize::MAX, c, 2.0);
        let dimmed = mix(c.fg, c.bg, dim_amount(c.fg, c.bg));
        assert!(colours_of(&unsel).contains(&dimmed) && !colours_of(&unsel).contains(&c.fg), "dimmed when not selected");
    }

    #[test]
    fn a_selected_picture_is_outlined_and_its_icon_sits_on_a_chip() {
        let l = layout(1, 0, area(1280, 800), false, true);
        let c = Colours::android(true);
        let k = 1.0;
        let (bw, bh) = pic_box(&l, k);
        let pic = Pic { w: bw, h: bh, tag: 0, px: [0x10, 0x80, 0x20, 0xFF].repeat((bw * bh) as usize) };
        let tile = Tile { title: "x".into(), app: "a".into(), thumb: Some(Arc::new(pic)), ..Default::default() };
        let r = l.tiles[0];
        let (w, _) = tile_size(r, k);
        let at = |px: &[u8], x: u32, y: u32| {
            let o = ((y * w + x) * 4) as usize;
            (px[o + 2] as u32) << 16 | (px[o + 1] as u32) << 8 | px[o] as u32
        };
        // the picture fills its box: x 8..160, y 5..101 of the tile
        let sel = render_selected(&l, &tile, r, c, k);
        assert_eq!(at(&sel, 8, 50), c.sel_fg, "outline at the picture's left edge");
        assert_eq!(at(&sel, 9, 50), c.sel_fg);
        assert_eq!(at(&sel, 10, 50), 0x208010, "the picture inside the outline");
        assert_eq!(at(&sel, 80, 5), c.sel_fg, "and at its top");
        // the chip: 24 units, 2 inside the picture's corner; the icon 2 inside the chip
        assert_eq!(at(&sel, 135, 85), c.bg, "the chip");
        assert_ne!(at(&sel, 146, 87), 0x208010, "the icon on it");
        let plain = render(&l, &[tile], usize::MAX, c, k);
        let pw = image_size(&l, k).0;
        let off = |x: i32, y: i32| (((r.loc.y - l.panel.loc.y + y) as u32 * pw + (r.loc.x - l.panel.loc.x + x) as u32) * 4) as usize;
        let o = off(8, 50);
        assert_eq!((plain[o + 2], plain[o + 1], plain[o]), (0x20, 0x80, 0x10), "no outline when not selected");
    }

    #[test]
    fn the_next_row_peeks_in_when_rows_scroll() {
        let a = area(1280, 500);
        let l = layout(40, 0, a, false, true);
        assert!(l.rows_visible < 40usize.div_ceil(l.cols));
        assert!(!l.peek.is_empty());
        let step = 132 + 6;
        let full = 2 * 12 + l.rows_visible as i32 * 132 + (l.rows_visible as i32 - 1) * 6;
        assert_eq!(l.panel.size.h, full + step / 2, "half a row more");
        assert!(a.contains_rect(l.panel));
        // the next row, below those in view, cut by the panel's bottom edge
        let (i, t) = l.peek[0];
        assert_eq!(i, l.rows_visible * l.cols);
        assert!(t.loc.y < l.panel.loc.y + l.panel.size.h && t.loc.y + t.size.h > l.panel.loc.y + l.panel.size.h);
        assert_eq!(hit(&l, t.to_f64().loc + Point::from((5.0, 5.0))), Some(i), "a tap on it picks it");
        // at the end: the row before those in view peeks in at the top
        let end = layout_scrolled(40, 39, 0, a, false, true);
        let (i, t) = end.peek[0];
        assert_eq!(i / end.cols, end.first_row - 1);
        assert!(t.loc.y < end.panel.loc.y && t.loc.y + t.size.h > end.panel.loc.y);
        // all of them fit: no peeking, no extra height
        let few = layout(6, 0, a, false, true);
        assert!(few.peek.is_empty());
        // the last row is filled from the left
        let l = layout(10, 0, area(1280, 800), false, true);
        let last = l.tiles[l.cols];
        assert_eq!(last.loc.x, l.tiles[0].loc.x);
    }

    #[test]
    fn letters() {
        assert_eq!(letter("org.gnome.Terminal", ""), "T");
        assert_eq!(letter("firefox", "x"), "F");
        assert_eq!(letter("", "notes.txt"), "N");
        assert_eq!(letter("", "…"), "?");
    }
    fn icon(w: u32, h: u32, f: impl Fn(u32, u32) -> [u8; 4]) -> crate::window::OwnIcon {
        let mut rgba = Vec::new();
        for y in 0..h {
            for x in 0..w {
                rgba.extend(f(x, y));
            }
        }
        let hash = crate::switcher_feed::fnv1a(&rgba);
        crate::window::OwnIcon { w, h, rgba, hash }
    }

    #[test]
    fn own_icon_is_scaled_to_the_asked_side() {
        // left half red, right half blue (RGBA), opaque
        let i = icon(64, 64, |x, _| if x < 32 { [255, 0, 0, 255] } else { [0, 0, 255, 255] });
        let p = own_icon_pic(&i, 16);
        assert_eq!((p.w, p.h, p.px.len()), (16, 16, 16 * 16 * 4));
        // BGRA out: red is B 0, G 0, R 255
        assert_eq!(&p.px[..4], &[0, 0, 255, 255]);
        assert_eq!(&p.px[15 * 4..16 * 4], &[255, 0, 0, 255]);
        // down: a 2x2 checker averages to its mean
        let c = icon(2, 2, |x, y| if (x + y) % 2 == 0 { [200, 100, 0, 255] } else { [0, 100, 200, 255] });
        assert_eq!(own_icon_pic(&c, 1).px, vec![100, 100, 100, 255]);
        // up: 32 to 120, corners keep their colour, nothing above its alpha
        let small = icon(32, 32, |x, y| [x as u8 * 4, y as u8 * 4, 0, 128]);
        let up = own_icon_pic(&small, 120);
        assert_eq!((up.w, up.h), (120, 120));
        assert_eq!(&up.px[..4], &[0, 0, 0, 128]);
        assert!(up.px.chunks(4).all(|q| q[0] <= q[3] && q[1] <= q[3] && q[2] <= q[3]));
        // another icon or side, another tag
        assert_ne!(own_icon_pic(&i, 16).tag, own_icon_pic(&i, 17).tag);
        assert_ne!(own_icon_pic(&i, 16).tag, own_icon_pic(&c, 16).tag);
        assert_eq!(own_icon_pic(&i, 16), p);
    }
}
