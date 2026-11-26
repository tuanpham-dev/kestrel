#!/usr/bin/env bash
# Makes DIR a clone of URL at TAG whose checked-out commit is COMMIT (the tag's commit when it was pinned: a tag can be moved,
# a commit cannot). A clone already there is reused only when its HEAD is COMMIT; otherwise it is removed and cloned again,
# and a fresh clone whose HEAD is not COMMIT stops the build.
#   tools/clone-pinned.sh DIR URL TAG COMMIT
set -euo pipefail
[ $# = 4 ] || { echo "usage: $0 DIR URL TAG COMMIT" >&2; exit 2; }
DIR=$1 URL=$2 TAG=$3 COMMIT=$4
head() { git -C "$DIR" rev-parse -q --verify HEAD 2>/dev/null || true; }
if [ -d "$DIR/.git" ] && [ "$(head)" = "$COMMIT" ]; then exit 0; fi
rm -rf "$DIR"
mkdir -p "$(dirname "$DIR")"
git clone -q --depth 1 -b "$TAG" "$URL" "$DIR"
got=$(head)
if [ "$got" != "$COMMIT" ]; then
  echo "$URL tag $TAG is at $got, not the pinned $COMMIT: not building it" >&2
  rm -rf "$DIR"
  exit 1
fi
