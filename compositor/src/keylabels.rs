//! What each key of the active layout prints, as text for the app's on-screen PC keyboard.
//! Pure: a keymap in, text out.
//!
//! Format: first line `layout <name> level3=<100 or 0>`; then one line per evdev code with a
//! printable level: `<code>\t<level 0>\t<level 1>\t<level 2>\t<level 3>`. A level is the character
//! (empty when the key has none there or it is a control character). Level 2 and 3 are the
//! AltGr levels (xkb levels 3 and 4 of a four-level key).

use smithay::input::keyboard::xkb;

/// Evdev code of the Right Alt key (xkb keycode 108).
const KEY_RIGHTALT: u32 = 100;

/// The spacing character of a dead keysym (the key prints it as the next key's accent).
fn dead_char(sym: u32) -> Option<char> {
    use xkb::keysyms::*;
    Some(match sym {
        KEY_dead_circumflex => '^',
        KEY_dead_acute => '´',
        KEY_dead_grave => '`',
        KEY_dead_diaeresis => '¨',
        KEY_dead_tilde => '~',
        KEY_dead_cedilla => '¸',
        KEY_dead_macron => '¯',
        KEY_dead_breve => '˘',
        KEY_dead_abovedot => '˙',
        KEY_dead_abovering => '˚',
        KEY_dead_doubleacute => '˝',
        KEY_dead_caron => 'ˇ',
        KEY_dead_ogonek => '˛',
        _ => return None,
    })
}

pub fn describe(keymap: &xkb::Keymap, layout: u32, name: &str) -> String {
    let syms = |code: u32, level: u32| -> String {
        let k = xkb::Keycode::new(code + 8);
        keymap
            .key_get_syms_by_level(k, layout, level)
            .first()
            .and_then(|s| {
                // a dead key prints its spacing character
                dead_char(s.raw()).or_else(|| char::from_u32(xkb::keysym_to_utf32(*s)))
            })
            .filter(|c| !c.is_control() && !c.is_whitespace())
            .map(String::from)
            .unwrap_or_default()
    };
    // AltGr is Right Alt only when the layout puts ISO_Level3_Shift on it; every layout has a
    // separate <LVL3> key at evdev 84, so only this one key says
    let level3 = keymap
        .key_get_syms_by_level(xkb::Keycode::new(KEY_RIGHTALT + 8), layout, 0)
        .iter()
        .any(|s| s.raw() == xkb::keysyms::KEY_ISO_Level3_Shift);
    let mut out = format!("layout {name} level3={}\n", if level3 { KEY_RIGHTALT } else { 0 });
    for code in 1..=255u32 {
        let f: Vec<String> = (0..4).map(|l| syms(code, l)).collect();
        if f.iter().any(|s| !s.is_empty()) {
            out += &format!("{code}\t{}\t{}\t{}\t{}\n", f[0], f[1], f[2], f[3]);
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A keymap for `layout` from the host's xkb data, or None (the test is skipped) without it.
    fn keymap(layout: &str) -> Option<xkb::Keymap> {
        let ctx = xkb::Context::new(xkb::CONTEXT_NO_FLAGS);
        let k = xkb::Keymap::new_from_names(&ctx, "", "", layout, "", None, xkb::KEYMAP_COMPILE_NO_FLAGS);
        if k.is_none() {
            eprintln!("skipped: no xkb data for {layout} (set XKB_CONFIG_ROOT)");
        }
        k
    }

    fn has(text: &str, line: &str) -> bool {
        text.lines().any(|l| l == line)
    }

    #[test]
    fn keylabels_us() {
        let Some(km) = keymap("us") else { return };
        let t = describe(&km, 0, "us");
        assert_eq!(t.lines().next(), Some("layout us level3=0"));
        assert!(has(&t, "16\tq\tQ\t\t"), "{t}");
        assert!(has(&t, "2\t1\t!\t\t"), "{t}");
        assert!(t.lines().count() > 48, "{}", t.lines().count());
        // Enter is a control character: no line
        assert!(!t.lines().any(|l| l.starts_with("28\t")));
    }

    #[test]
    fn keylabels_de() {
        let Some(km) = keymap("de") else { return };
        let t = describe(&km, 0, "de");
        assert_eq!(t.lines().next(), Some("layout de level3=100"));
        assert!(has(&t, "21\tz\tZ\t←\t¥"), "{t}");
        assert!(has(&t, "16\tq\tQ\t@\tΩ"), "{t}");
        // dead keys print their spacing characters (^ left of 1, ´ and ` right of ß)
        assert!(has(&t, "41\t^\t°\t′\t″"), "{t}");
        assert!(has(&t, "13\t´\t`\t¸\t˛"), "{t}");
        // Space has only whitespace levels: no line
        assert!(!t.lines().any(|l| l.starts_with("57\t")), "{t}");
    }
}
