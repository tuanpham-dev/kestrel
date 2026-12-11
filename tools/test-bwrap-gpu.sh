#!/usr/bin/env bash
# Runs the Flatpak GPU launcher self-test (tests/guest/test-bwrap-gpu.py) on this computer:
# no device, no root, no mounts — the launcher's decisions against fake runtimes and trees.
set -euo pipefail
cd "$(dirname "$0")/.."
exec python3 -I tests/guest/test-bwrap-gpu.py "$@"
