#!/usr/bin/env bash
# Lists the files of this tree, one path per line, relative to the tree's top: the tracked files
# and the untracked ones git does not ignore, keeping only paths that still exist (a file moved
# away but not yet committed is left out). The private folder and the planning folder are never
# listed. Checks and exports use this list instead of git's index.
#   tools/tree-files.sh [--null]     (--null separates the paths with NUL instead of newlines)
set -euo pipefail
cd "$(dirname "$0")/.."
SEP='\n'
if [ "${1:-}" = --null ]; then SEP='\0'; fi
git ls-files -z -co --exclude-standard | sort -zu | while IFS= read -r -d '' p; do
    case "$p" in private/*|plan[s]/*) continue ;; esac
    if [ -f "$p" ] || [ -L "$p" ]; then printf "%s$SEP" "$p"; fi
done
