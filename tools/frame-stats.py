#!/usr/bin/env python3
"""Summarize SurfaceFlinger frame timing.

Input: one or more files, each the output of `dumpsys SurfaceFlinger --latency <layer>` (first line is the
refresh period in ns, then rows `desired_present actual_present frame_ready`). Files from repeated polling
are merged: rows are de-duplicated by actual present time, so a long run can be covered by polling every 0.5 s
(SurfaceFlinger keeps only the last 128 frames). Gaps between polls longer than 128 refreshes are reported.

Usage: tools/frame-stats.py FILE... [--json]"""
import json, sys

files = [a for a in sys.argv[1:] if not a.startswith('--')]
period = None
present = set()
for f in files:
    lines = open(f).read().split('\n')
    if not lines or not lines[0].strip().isdigit():
        continue
    period = int(lines[0]) / 1e6
    for l in lines[1:]:
        r = l.split()
        if len(r) == 3 and 0 < int(r[1]) < 2**62:
            present.add(int(r[1]))
p = sorted(present)
d = [(b - a) / 1e6 for a, b in zip(p, p[1:])]
if not d or period is None:
    sys.exit("no frames")
gaps = [x for x in d if x > period * 128]
d = [x for x in d if x <= period * 128]       # drop gaps caused by missed polls
late = sum(1 for x in d if x > period * 1.5)
ds = sorted(d)
res = {
    "refresh_ms": round(period, 3), "frames": len(d) + 1, "span_s": round((p[-1] - p[0]) / 1e9, 1),
    "median_ms": round(ds[len(ds) // 2], 2), "p99_ms": round(ds[min(len(ds) - 1, int(len(ds) * .99))], 2),
    "max_ms": round(ds[-1], 2), "on_time_pct": round(100 * (len(d) - late) / len(d), 2),
    "missed_refreshes": int(sum(round(x / period) - 1 for x in d if x > period * 1.5)),
    "fps": round(1000 / (sum(d) / len(d)), 1), "poll_gaps": len(gaps),
}
if '--json' in sys.argv:
    print(json.dumps(res))
else:
    print(f"{res['frames']} frames over {res['span_s']} s at {res['refresh_ms']} ms refresh: {res['fps']} fps, "
          f"on time {res['on_time_pct']}%, missed refreshes {res['missed_refreshes']}, median {res['median_ms']} ms, "
          f"p99 {res['p99_ms']} ms, max {res['max_ms']} ms, poll gaps {res['poll_gaps']}")
