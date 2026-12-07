// Whether a text cursor location the Shell's input method reports is a real caret. Wine's Wayland driver enables
// text input for every window that takes the keyboard and reports an empty cursor rectangle (0, 0, 0, 0) with it,
// so a game or an installer page would open Android's keyboard on every focus; a real caret has a height (GTK,
// Qt, and Wine once a Windows text field shows its caret). No imports: tools/test-gnome-caret.sh runs it.
export function isCaret(rect) {
    if (!rect) return false;
    const z = rect.size ?? rect;
    const h = Number(z.height);
    return Number.isFinite(h) && h > 0;
}
