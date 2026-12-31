#!/usr/bin/env python3
"""Measures the live preview in FlowTest's screenshots: the chart's colour patches must sit where the export would put them.
Usage: check_shots.py FEATURES_DIR SHOTS_DIR"""
import json, sys
from pathlib import Path
import numpy as np
from make_features import PATCHES, PATCH_AT, BW, BH
from check_features import look, misread, view

def blobs(a, c, tol):
    """Connected areas of colour [c], largest first, as (x, y, width, height)."""
    from collections import deque
    m = np.abs(a - c).max(-1) < tol; seen = np.zeros_like(m); out = []
    for y, x in zip(*np.nonzero(m)):
        if seen[y, x]: continue
        q = deque([(y, x)]); seen[y, x] = 1; pts = []
        while q:
            i, j = q.popleft(); pts.append((i, j))
            for k, l in ((i + 1, j), (i - 1, j), (i, j + 1), (i, j - 1)):
                if 0 <= k < m.shape[0] and 0 <= l < m.shape[1] and m[k, l] and not seen[k, l]: seen[k, l] = 1; q.append((k, l))
        p = np.array(pts); h, w = p.max(0) - p.min(0) + 1
        if len(pts) > .8 * w * h: out.append((len(pts), p[:, 1].min() + w / 2, p[:, 0].min() + h / 2, w, h))
    return [b[1:] for b in sorted(out, reverse=True)[:3]]

def main(F, S):
    from PIL import Image
    F, S = Path(F), Path(S); clips = json.loads((F / "clips/clips.json").read_text()); bad = 0
    for j in sorted(S.glob("preview-*.json")):
        req = json.loads(j.read_text()); C = clips[req["clip"]]; a = np.asarray(Image.open(j.with_suffix(".png")).convert("RGB")) / 255.
        top = a[:int(a.shape[0] * .53)]                      # the editor's preview half
        if C["bits"] == 10: print(f"   {j.stem:28} skipped: the emulators can't play 10-bit HEVC"); continue
        at, size, frame, _ = view(req, C["w"], C["h"], -C["rot"] % 360); L = look(req, F / "luts"); best = None
        # Cyan and magenta are only in the row of patches: next to each other, they give the picture's place and scale.
        i, k = 3, 4; assert PATCHES[i][0] < .3 and PATCHES[k][1] < .3
        # The second is what emulated graphics make of BT.709. The player's shading makes a low picture darker, evenly along a row.
        for col in [lambda c, f=f, l=l: f(c) * l for l in (1, .92, .84, .76, .68) for f in (L, lambda c: L(misread(c, False)))]:
            for b in blobs(top, col(PATCHES[i]), .09):
                for d in blobs(top, col(PATCHES[k]), .09):
                    if abs(b[2] - d[2]) > 3 or abs(b[3] - d[3]) > 3: continue
                    p, q = np.array(at(*PATCH_AT[i])), np.array(at(*PATCH_AT[k])); g, h = np.array(b[:2]), np.array(d[:2]); w = np.array(size(BW, BH))
                    n = int(np.argmax(np.abs(q - p)))        # the row's direction on screen
                    if abs(g[1 - n] - h[1 - n]) > 3 or (h[n] - g[n]) * (q[n] - p[n]) <= 0: continue
                    s = np.zeros(2); s[n] = (h[n] - g[n]) / (q[n] - p[n]); s[1 - n] = b[2 + 1 - n] / w[1 - n]; t = g - p * s
                    es = []
                    for c, xy in zip(PATCHES, PATCH_AT):
                        u = at(*xy)
                        if not (w[0] / 2 < u[0] < 1 - w[0] / 2 and w[1] / 2 < u[1] < 1 - w[1] / 2): continue
                        x, y = (np.array(u) * s + t).astype(int)
                        if 0 <= y < a.shape[0] and 0 <= x < a.shape[1]: es.append(np.abs(a[y, x] - col(c)).max())
                        else: es.append(1)
                    # A row that runs down the screen passes under the player's label and buttons: those two or three don't count.
                    es.sort(); seen = len(es) - (3 if n == 1 else 0); e = es[seen - 1]
                    off = abs(s[0] / s[1] / frame - 1)
                    if best is None or e + off < best[0]: best = (e + off, e, off, s, seen)
        if best is None: print(f"   {j.stem:28}   ✗ the row of patches isn't where the export has it"); bad += 1; continue
        _, e, off, s, seen = best; why = []
        if off > .04: why.append(f"shape {s[0] / s[1]:.3f}, export {frame:.3f}")      # the row is some 30 pixels high here: 1 pixel is 3%
        if e > .08: why.append(f"colours or places off by up to {e * 100:.0f}%")
        print(f"   {j.stem:28} {s[0]:.0f}×{s[1]:.0f} px, {seen} patches ±{e * 100:.1f}%" + ("" if not why else "   ✗ " + "; ".join(why))); bad += bool(why)
    print(f"previews: {bad} wrong"); sys.exit(bad > 0)

if __name__ == "__main__": main(*sys.argv[1:3])
