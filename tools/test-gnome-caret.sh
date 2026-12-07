#!/bin/sh
# Tests the GNOME Shell extension's caret rule (guest/gnome/kestrel-keyboard@kestrel/caret.js) on the PC with Node.js:
# Android's keyboard opens for a real text cursor, never for the empty rectangle Wine reports on every focus.
#   sh tools/test-gnome-caret.sh      (exit 77 without node)
set -eu
here=$(cd "$(dirname "$0")" && pwd)
command -v node >/dev/null 2>&1 || { echo "skip: node is not installed"; exit 77; }
T=$(mktemp -d)
trap 'rm -rf "$T"' EXIT INT TERM
cp "$here/../guest/gnome/kestrel-keyboard@kestrel/caret.js" "$T/caret.mjs"
cat > "$T/test.mjs" <<'JS'
import {isCaret} from './caret.mjs';
const cases = [
    ['Wine on focus: empty rectangle', {x: 0, y: 0, width: 0, height: 0}, false],
    ['Wine on focus, moved to the window (Graphene.Rect)', {origin: {x: 312, y: 80}, size: {width: 0, height: 0}}, false],
    ['nothing', null, false],
    ['a GTK caret (plain rectangle)', {x: 40, y: 30, width: 1, height: 18}, true],
    ['a Windows text field caret (Graphene.Rect)', {origin: {x: 400, y: 220}, size: {width: 2, height: 16}}, true],
    ['a zero-width caret with a height', {x: 5, y: 5, width: 0, height: 20}, true],
];
let fail = 0;
for (const [name, rect, want] of cases) {
    const got = isCaret(rect);
    console.log(`${got === want ? 'ok  ' : 'FAIL'} caret: ${name}`);
    if (got !== want) fail = 1;
}
console.log(fail ? 'FAILED' : 'all ok');
process.exit(fail);
JS
node "$T/test.mjs"
