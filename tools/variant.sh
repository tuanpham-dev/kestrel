#!/usr/bin/env bash
# Prints which variant this build makes: "play" when KESTREL_PLAY is 1 (the Google Play app, applicationId
# app.kestrel.linux.play), else "standard". The app's Gradle build decides by the same rule once and hands its answer to
# every script it runs as KESTREL_PLAY=1 or KESTREL_PLAY=0.
#   tools/variant.sh
set -euo pipefail
if [ "${KESTREL_PLAY:-}" = 1 ]; then echo play; else echo standard; fi
