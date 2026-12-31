#!/usr/bin/env python3
"""Measures the live preview in FlowTest's screenshots: the chart's markers must sit where the export would put them.
Usage: check_shots.py FEATURES_DIR SHOTS_DIR"""
import json, sys
from pathlib import Path
import numpy as np
from make_features import MARKERS, PATCHES, PATCH_AT
from check_features import look, view

def blob(a, c, tol):
    from collections import deque
    m = np.abs(a - c).max(-1) < tol; best = None; seen = np.zeros_like(m)
    for y, x in zip(*np.nonzero(m)):
        if seen[y, x]: continue
        q = deque([(y, x)]); seen[y, x] = 1; pts = []
        while q:
            i, j = q.popleft(); pts.append((i, j))
            for k, l in ((i + 1, j), (i - 1, j), (i, j + 1), (i, j - 1)):
                if 0 <= k < m.shape[0] and 0 <= l < m.shape[1] and m[k, l] and not seen[k, l]: seen[k, l] = 1; q.append((k, l))
        if best is None or len(pts) > len(best): best = pts
    return best

def main(F, S):
    from PIL import Image
    F, S = Path(F), Path(S); clips = json.loads((F / "clips/clips.json").read_text()); bad = 0
    for j in sorted(S.glob("preview-*.json")):
        req = json.loads(j.read_text()); C = clips[req["clip"]]; a = np.asarray(Image.open(j.with_suffix(".png")).convert("RGB")) / 255.
        top = a[:int(a.shape[0] * .62)]                      # the editor's preview half
        at, size, frame, _ = view(req, C["w"], C["h"], -C["rot"] % 360); col = look(req, F / "luts"); why = []
        hdr = C["color"] in ("hlg", "pq"); got = {}
        for n, (x, y, c) in MARKERS.items():
            b = blob(top, col(c), .5 if hdr else .09)
            if b is None or len(b) < 30: why.append(f"{n} marker not found"); continue
            p = np.array(b); got[n] = p[:, 1].mean(), p[:, 0].mean()
        if len(got) == 4:
            e = {n: np.array(at(*MARKERS[n][:2])) for n in got}; G = np.array([got[n] for n in e]); E = np.array([e[n] for n in e])
            # one scale and one shift per axis explain all four markers, and the scales give the frame's shape
            (sx, tx), (sy, ty) = (np.polyfit(E[:, i], G[:, i], 1) for i in range(2)); fit = np.stack([E[:, 0] * sx + tx, E[:, 1] * sy + ty], 1)
            if np.abs(fit - G).max() > 6 or sx <= 0 or sy <= 0: why.append("the markers are in the wrong places")
            elif abs(sx / sy / frame - 1) > .03: why.append(f"shape {sx / sy:.3f}, export {frame:.3f}")
            else:
                errs = [np.abs(a[int(ty + at(*p)[1] * sy), int(tx + at(*p)[0] * sx)] - col(c)).max() for c, p in zip(PATCHES, PATCH_AT) if 0 < at(*p)[0] < 1]
                if not hdr and max(errs) > .06: why.append(f"colours off by up to {max(errs) * 100:.0f}%")
                print(f"   {j.stem:28} {sx:.0f}×{sy:.0f} px, colour ±{max(errs) * 100:.1f}%", end="")
        else: print(f"   {j.stem:28}", end="")
        print("" if not why else "   ✗ " + "; ".join(why)); bad += bool(why)
    print(f"previews: {bad} wrong"); sys.exit(bad > 0)

if __name__ == "__main__": main(*sys.argv[1:3])
