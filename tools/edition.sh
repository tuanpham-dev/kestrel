#!/usr/bin/env bash
# Prints which edition this tree builds: "full" when the private folder (private/app/src/main) is
# there and KESTREL_PRIVATE is not 0, else "public". The app's Gradle build decides by the same rule
# once and hands its answer to every script it runs as KESTREL_PRIVATE=1 or KESTREL_PRIVATE=0.
#   tools/edition.sh
set -euo pipefail
cd "$(dirname "$0")/.."
if [ -d private/app/src/main ] && [ "${KESTREL_PRIVATE:-}" != 0 ]; then echo full; else echo public; fi
