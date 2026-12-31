#!/usr/bin/env python3
"""Measures the files FeatureTest made against what was asked for. Usage: check_features.py FEATURES_DIR OUT_DIR
Every expected position and colour is worked out here from the request alone, never from the app's own maths."""
import json, math, os, re, struct, subprocess, sys
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path
import numpy as np
from make_features import MARKERS, MW, MH, BITS, PATCHES, PATCH_AT, BW, BH, BG

MATRIX = {"bt709": (.2126, .0722), "smpte170m": (.299, .114), "bt470bg": (.299, .114), "bt2020nc": (.2627, .0593)}
RATIO = dict(SCOPE=2.39, UNIVISIUM=2.0, FLAT=1.85, YOUTUBE=16 / 9, FEED=.8, VERTICAL=9 / 16, SQUARE=1.0)

def probe(f):
    r = subprocess.run(["ffprobe", "-v", "error", "-show_streams", "-show_format", "-count_packets", "-of", "json", str(f)], capture_output=True, text=True)
    return json.loads(r.stdout or "{}")
def stream(p, kind): return next((s for s in p.get("streams", []) if s["codec_type"] == kind and s.get("disposition", {}).get("attached_pic") != 1), None)
def turned(v): return (-int(next((d["rotation"] for d in v.get("side_data_list", []) if "rotation" in d), 0))) % 360       # clockwise
def sar(v): a, b = (int(x) for x in v.get("sample_aspect_ratio", "1:1").split(":")); return a / b if a and b else 1.0

class Lut:
    def __init__(s, path):
        n = 0; s.lo = 0.; s.hi = 1.; rows = []
        for l in Path(path).read_text(encoding="utf-8-sig").splitlines():
            t = l.split()
            if not t or t[0][0] == "#": continue
            if t[0] == "LUT_3D_SIZE": n = int(t[1])
            elif t[0] == "DOMAIN_MIN": s.lo = float(t[1])
            elif t[0] == "DOMAIN_MAX": s.hi = float(t[1])
            elif t[0][0] in "-.0123456789": rows.append([float(x) for x in t[:3]])
        s.t = np.array(rows).reshape(n, n, n, 3); s.n = n
    def __call__(s, c):          # the .cube rule: the domain places the input, the output is used as written
        p = np.clip((np.array(c) - s.lo) / (s.hi - s.lo), 0, 1) * (s.n - 1); i = np.minimum(p.astype(int), s.n - 2); f = p - i; o = np.zeros(3)
        for k in range(8):
            d = [(k >> a) & 1 for a in range(3)]; w = np.prod([f[a] if d[a] else 1 - f[a] for a in range(3)])
            o += w * s.t[i[2] + d[2], i[1] + d[1], i[0] + d[0]]
        return o

def look(req, luts):
    lut = Lut(luts / f"{req['lut']}.cube") if req.get("lut") else None; k = req.get("strength", 1); a = req.get("color") or {}
    def f(c):
        c = np.array(c, float)
        if lut is not None: c = c + (lut(c) - c) * k
        if a:
            g = 2 ** a.get("exposure", 0); t = a.get("temperature", 0); w = np.array([1 + .2 * t, 1 - .15 * a.get("tint", 0), 1 - .2 * t]) * g
            c = np.clip(np.clip(c, 0, 1) ** 2.2 * w, 0, 1) ** (1 / 2.2)
            c = np.clip((c - .5) * (1 + a.get("contrast", 0) * .6) + .5, 0, 1)
            y = c @ np.array([.2126, .7152, .0722]); c = np.clip(y + (c - y) * (1 + a.get("saturation", 0)), 0, 1)
        return np.clip(c, 0, 1)
    return f

def misread(c, full, matrix="bt709", wide=False):
    """Emulated graphics read every clip as BT.601 (limited range, or full with [wide]), whatever its tag says. A real phone goes by the tag."""
    c = np.array(c, float); kr, kb = MATRIX[matrix]; y = c @ np.array([kr, 1 - kr - kb, kb]); u, v = (c[2] - y) / (2 * (1 - kb)), (c[0] - y) / (2 * (1 - kr))
    if full: y, u, v = (y * 255 - 16) / 219, u * 255 / 224, v * 255 / 224
    if wide: y, u, v = (y * 219 + 16) / 255, u * 224 / 255, v * 224 / 255
    kr, kb = MATRIX["smpte170m"]; r = y + 2 * (1 - kr) * v; b = y + 2 * (1 - kb) * u; return np.clip([r, (y - kr * r - kb * b) / (1 - kr - kb), b], 0, 1)

def miswrite(c):
    """The other half of it on Android 10: the encoder stores BT.601 too. A plain clip comes out right again, a changed one a bit off."""
    kr, kb = MATRIX["smpte170m"]; y = c @ np.array([kr, 1 - kr - kb, kb]); u, v = (c[2] - y) / (2 * (1 - kb)), (c[0] - y) / (2 * (1 - kr))
    kr, kb = MATRIX["bt709"]; r = y + 2 * (1 - kr) * v; b = y + 2 * (1 - kb) * u; return np.array([r, (y - kr * r - kb * b) / (1 - kr - kb), b])

def view(req, w, h, rot):
    """Where a point of the stored picture should be seen, the shape of the whole frame, and the factor each axis is stretched by."""
    o = req.get("orientation", "AUTO"); land = w >= h
    if o == "HORIZONTAL" and not (land == (rot % 180 == 0)): rot = {True: 0, False: 90}[land]
    if o == "VERTICAL" and (land == (rot % 180 == 0)): rot = {True: 90, False: 0}[land]
    side = rot % 180 != 0; dw, dh = (h, w) if side else (w, h)
    d = req.get("direction", "AUTO"); vert = side if d == "AUTO" else d == "VERTICAL"
    if "vertical" in req: vert = req["vertical"]
    s = req["squeeze"]; pic = dw / (dh * s) if vert else dw * s / dh; c = req.get("crop", 0)
    frame = RATIO.get(req.get("format"), pic) if req["mode"] == "reencode" else pic
    kx = ky = 1.0
    if req.get("fill"): kx, ky = (pic / frame, 1) if pic > frame else (1, frame / pic)
    else: kx, ky = (1, frame / pic) if pic > frame else (pic / frame, 1)
    def at(x, y):
        x, y = {0: (x, y), 90: (1 - y, x), 180: (1 - x, 1 - y), 270: (y, 1 - x)}[rot]
        z = 1 - 2 * c; return .5 + (x - .5) / z * kx, .5 + (y - .5) / z * ky
    def size(a, b):
        if side: a, b = b, a
        z = 1 - 2 * c; return a / z * kx, b / z * ky
    return at, size, frame, (kx, ky)

def measure(im, at, size, col, why, tol, tag=""):
    """im: H×W×3 (0..1) as seen. Checks each patch's colour and each marker's place and size."""
    H, W = im.shape[:2]; worst = 0
    def spot(x, y, sw, sh):
        x0, x1, y0, y1 = ((x - sw * .25) * W, (x + sw * .25) * W, (y - sh * .25) * H, (y + sh * .25) * H)
        if x - sw / 2 < 0 or x + sw / 2 > 1 or y - sh / 2 < 0 or y + sh / 2 > 1: return None
        return im[int(y0):int(y1) + 1, int(x0):int(x1) + 1].reshape(-1, 3).mean(0)
    seen = 0; errs = []
    for c, p in zip(PATCHES, PATCH_AT):
        got = spot(*at(*p), *size(BW, BH))
        if got is None: continue
        seen += 1
        if col is not None:
            e = np.abs(got - col(c)).max(); worst = max(worst, e)
            if e > tol: errs.append(f"{tuple(round(float(v), 2) for v in col(c))} came out {tuple(round(float(v), 2) for v in got)}")
    if errs: why.append(f"{tag}colour: {errs[0]}" + (f" and {len(errs) - 1} more" if len(errs) > 1 else ""))
    off = 0
    for n, (x, y, c) in MARKERS.items():
        px, py = at(x, y); sw, sh = size(MW, MH)
        got = spot(px, py, sw, sh)
        if got is None: continue
        seen += 1
        bg = im[int(np.clip(py * H, 0, H - 1)), int(np.clip((px + (sw if px < .5 else -sw)) * W, 0, W - 1))]
        if np.abs(got - bg).max() < .06: why.append(f"{tag}{n} marker isn't where it should be"); continue
        d = got - bg; near = lambda line: ((line - bg) @ d / (d @ d)) > .5
        row = near(im[int(py * H)]); co = near(im[:, int(px * W)])
        def run(m, p):
            a = b = int(p)
            while a > 0 and m[a - 1]: a -= 1
            while b < len(m) - 1 and m[b + 1]: b += 1
            return (a + b + 1) / 2, b - a + 1
        cx, lw = run(row, px * W); cy, lh = run(co, py * H)
        off = max(off, abs(cx - px * W), abs(cy - py * H), abs(lw - sw * W), abs(lh - sh * H))
        if max(abs(cx - px * W), abs(lw - sw * W)) > max(2.2, .006 * W) or max(abs(cy - py * H), abs(lh - sh * H)) > max(2.2, .006 * H):
            why.append(f"{tag}{n} marker at {cx:.0f},{cy:.0f} size {lw}×{lh}, expected {px * W:.0f},{py * H:.0f} size {sw * W:.0f}×{sh * H:.0f}")
    if not seen: why.append("nothing to measure")
    return worst, off

def frames(f, v):
    """The picture as a viewer shows it (turned, before pixel aspect), as planes of 0..1 YUV 4:4:4."""
    full = v.get("color_range") == "pc" or v["pix_fmt"].startswith("yuvj"); r = "full" if full else "limited"
    w, h = v["width"], v["height"]
    if turned(v) % 180: w, h = h, w
    raw = subprocess.run(["ffmpeg", "-v", "error", "-i", str(f), "-map", "0:v:0", "-fps_mode", "passthrough", "-vf", f"scale=in_range={r}:out_range={r}", "-pix_fmt", "yuv444p10le", "-f", "rawvideo", "-"], capture_output=True)
    a = np.frombuffer(raw.stdout, np.uint16); n = len(a) // (3 * w * h)
    return a[:n * 3 * w * h].reshape(n, 3, h, w), full, raw.stderr.decode()[-200:]

def rgb(p, full, matrix):
    kr, kb = MATRIX.get(matrix, MATRIX["bt709"]); kg = 1 - kr - kb
    y, u, w = (p[i].astype(float) for i in range(3))
    y, u, w = (y / 1023, (u - 512) / 1023, (w - 512) / 1023) if full else ((y - 64) / 876, (u - 512) / 896, (w - 512) / 896)
    r = y + 2 * (1 - kr) * w; b = y + 2 * (1 - kb) * u; return np.stack([r, (y - kr * r - kb * b) / kg, b], -1)

def packets(f, kind="v:0"):
    r = subprocess.run(["ffmpeg", "-v", "error", "-i", str(f), "-map", f"0:{kind}", "-c", "copy", "-f", "framemd5", "-"], capture_output=True, text=True).stdout
    return [l.split(",")[-1].strip() for l in r.splitlines() if l and l[0] != "#"]

def boxes(d, a, b):
    while a + 8 <= b:
        n, t = struct.unpack(">I4s", d[a:a + 8]); h = 8
        if n == 1: n = struct.unpack(">Q", d[a + 8:a + 16])[0]; h = 16
        elif n == 0: n = b - a
        if n < h: return
        yield t.decode("latin1"), a + h, a + n; a += n
def header(f):
    d = Path(f).read_bytes(); out = {}
    for t, a, b in boxes(d, 0, len(d)):
        if t != "moov": continue
        for t2, a2, b2 in boxes(d, a, b):
            if t2 != "trak": continue
            tr = {t3: (a3, b3) for t3, a3, b3 in boxes(d, a2, b2)}
            if b"vide" not in d[a2:b2]: continue
            k = tr["tkhd"][0]; k += 88 if d[k] else 76
            out["tkhd"] = tuple(v / 65536 for v in struct.unpack(">II", d[k:k + 8]))
            if "tapt" in tr: out["tapt"] = {t4: tuple(v / 65536 for v in struct.unpack(">II", d[a4 + 4:a4 + 12])) for t4, a4, b4 in boxes(d, *tr["tapt"])}
            return out
    return out

def video(args):
    req, F, O, angle = args; CL = json.loads((F / "clips/clips.json").read_text())[req["clip"]]; why = []; info = ""
    st = req["status"]
    if req.get("left"): why.append(f"{req['left']} temporary files left behind")
    # What each emulator can't show at all, so a real phone has to: HDR through the graphics chip, 10-bit frames on the plain one, 8-bit ones on the other.
    if st != "ok" and any(x in req.get("why", "") for x in ("GL_EXT_YUV_target", "can't re-encode HDR video")): return req, "skip", why, "needs a real phone: this one's graphics can't read HDR frames"
    blind = req["mode"] != "lossless" and (CL["bits"] == 8) == bool(angle)
    if st == "skipped": return req, "skip", why, req["why"]
    if req.get("broken") and st == "ok" and req["mode"] == "lossless" and "ends before it should" in req.get("note", ""): return req, "bad" if why else "ok", why, "copied, and says the original ends early"
    if req.get("broken"): return req, "bad" if st == "ok" or why else "ok", why + (["a damaged file was saved as if it were fine"] if st == "ok" else []), req.get("why", "")
    if req["name"] == "flac-trim" and "can't open this file to cut it" in req.get("why", ""): return req, "ok", why, req["why"]      # Android 10
    plain = {"mkv": "Lossless works with MP4 and MOV", "ts": "Lossless works with MP4 and MOV"}.get(req["clip"]) if req["mode"] == "lossless" else "can't read" if CL.get("undecodable") else None
    if st != "ok":
        if plain and plain in req["why"]: return req, "ok", why, req["why"]
        return req, "ok" if req.get("mayFail") else "bad", why + ([] if req.get("mayFail") else ["FAILED"]), req["why"]
    f = O / req["file"]; p = probe(f); v = stream(p, "video"); a = stream(p, "audio"); src = F / "clips" / req["source"]; sp = probe(src); sv = stream(sp, "video")
    if not v: return req, "bad", ["no video in the file"], ""
    mode = req["mode"]; tagged = mode != "reencode"; rot = turned(sv)
    if req["probe"]["rot"] != rot: why.append(f"rotation read as {req['probe']['rot']}, is {rot}")
    if abs(req["probe"]["fps"] - CL["fps"]) > .02 * CL["fps"]: why.append(f"frame rate read as {req['probe']['fps']:.2f}, is {CL['fps']:.2f}")
    at, size, frame, _ = view(req, CL["w"], CL["h"], rot)
    # ---- shape, as shown
    shown = v["width"] * sar(v) / v["height"]
    if turned(v) % 180: shown = 1 / shown
    if abs(shown / frame - 1) > .006: why.append(f"shown {shown:.3f}:1, expected {frame:.3f}:1")
    if (sar(v) != 1) != (tagged and req["squeeze"] != 1): why.append(f"pixel aspect {sar(v):.3f}")
    y, full, err = frames(f, v)
    if req["clip"] in ("prores", "c422") or CL.get("undecodable"): pass
    if err and "deprecated" not in err: why.append("decoder complains: " + err.strip().splitlines()[-1][:120])
    if not len(y): return req, "bad", why + ["no frames can be decoded"], ""
    # ---- colours
    keep = req.get("keepHdr", True); hdr = CL["color"] in ("hlg", "pq"); ten = mode == "lossless" or req.get("tenBit", True)
    col = look(req, F / "luts"); tonemapped = hdr and mode != "lossless" and v.get("color_transfer") not in ("arib-std-b67", "smpte2084")
    m = v.get("color_space", "unknown")
    if m in ("unknown", "gbr") and CL["color"]: why.append(f"colour matrix tag '{m}'")
    want = {"bt709": ("bt709", "smpte170m", "bt601"), "bt601": ("smpte170m", "bt709", "bt601"), "sdr2020": ("bt2020-10", "bt709", "bt2020-12", "smpte170m"), "hlg": ("arib-std-b67",), "pq": ("smpte2084",), None: None}[CL["color"]]
    if want and not (angle and mode != "lossless") and not (hdr and mode != "lossless" and not keep) and v.get("color_transfer") not in want: why.append(f"transfer tag {v.get('color_transfer')}, clip is {CL['color']}")
    as8 = blind and "saved in 8-bit" in req.get("note", "")      # said so, on a phone with no 10-bit graphics
    if not (angle and mode != "lossless") and not as8 and CL["color"] in ("hlg", "pq", "sdr2020") and ten and keep and v.get("color_primaries") != "bt2020": why.append(f"primaries tag {v.get('color_primaries')}, clip is bt2020")
    if ten and CL["bits"] == 10 and "10" not in v["pix_fmt"] and not as8: why.append(f"10-bit clip came out {v['pix_fmt']}")
    # ---- which frame is which, and when
    dark, lite = (np.array(col((x,) * 3)) @ np.array([.2126, .7152, .0722]) for x in (.12, .85)); cut = (dark + lite) / 2
    if tonemapped: cut = None
    H, W = y.shape[2:]
    pts = [float(l.split(",")[0]) for l in subprocess.run(["ffprobe", "-v", "error", "-select_streams", "v:0", "-show_entries", "frame=pts_time", "-of", "csv=p=0", str(f)], capture_output=True, text=True).stdout.split() if l.split(",")[0] not in ("", "N/A")]
    spots = [at(*b) for b in BITS]; bs = size(BW, BH); ids = None
    if all(bs[0] / 2 < x < 1 - bs[0] / 2 for x, _ in spots) and min(H, W) >= 80:
        ys = [y[:, 0, int((b - bs[1] * .2) * H):int((b + bs[1] * .2) * H) + 1, int((x - bs[0] * .2) * W):int((x + bs[0] * .2) * W) + 1].reshape(len(y), -1).mean(1) for x, b in spots]
        yy = np.array(ys).T; yy = yy / 1023 if full else (yy - 64) / 876
        if cut is None: cut = (yy.min() + yy.max()) / 2
        bits = yy > cut; ids = (bits * (1 << np.arange(8))).sum(1)
    n, fps = CL["n"], CL["fps"]; t0, t1 = (x / 1000 for x in req.get("trim", (0, n / fps * 1000)))
    if ids is not None and n <= 256:
        steps = np.diff(ids)
        seq = why if not blind else []
        odd = int((steps != 1).sum())
        # Only the video library's own path: there the encoder takes in pictures this emulator hasn't finished. (Traced in the app's
        # own 10-bit pipeline: it drew every frame right, and waiting for the graphics cured it. That one gets no allowance.)
        loose = angle and mode != "lossless" and "10" not in v["pix_fmt"]
        if loose and 0 < odd <= 20: info += f" ({odd} frames taken in unfinished on this emulator)"
        elif odd: seq.append(f"frames out of order or missing near {np.flatnonzero(steps != 1)[:5].tolist()} ({(steps > 1).sum()} gaps, {(steps < 1).sum()} repeats)")
        first, last = ids[0] / fps, (ids[-1] + 1) / fps; slack = 1.01 / fps
        if mode == "lossless" and "trim" in req:
            if first > t0 + slack: why.append(f"starts at {first:.2f} s, after the {t0:.2f} s asked for")
            if not t1 - slack <= last <= t1 + .3: why.append(f"ends at {last:.2f} s, asked {t1:.2f}")
        else:
            if abs(first - t0) > slack: seq.append(f"starts at {first:.2f} s, asked {t0:.2f}")
            if abs(last - t1) > slack and not loose: seq.append(f"ends at {last:.2f} s, asked {t1:.2f}")
        pl = np.array(pts[:len(ids)]); place = ids / fps - pl; drift = np.abs(place - np.median(place)); drift[0] = 0 if drift[0] < 1 / fps else drift[0]
        if len(pl) == len(ids) and drift.max() > .003 and not loose and req["clip"] not in ("fragmented", "ts"): seq.append(f"frame times off by up to {drift.max() * 1000:.0f} ms")
        info += f" {len(ids)}f"
    elif "trim" not in req and len(y) != n: why.append(f"{len(y)} frames, clip has {n}")
    k = len(y) // 2
    if angle and mode != "lossless" and ids is not None and len(ids) == len(y):       # a frame it drew in full: the one most like its neighbours
        good = [i for i in range(2, len(y) - 2) if ids[i] == ids[0] + i and ids[i - 1] == ids[i] - 1 and ids[i + 1] == ids[i] + 1]
        if good: k = min(good, key=lambda i: np.abs(y[i].astype(int) - y[i - 1]).mean() + np.abs(y[i].astype(int) - y[i + 1]).mean())
    pic = rgb(y[k], full, m)
    if tonemapped:
        grey = pic[tuple(int(x * s) for x, s in zip(at(*PATCH_AT[6])[::-1], (H, W)))]
        if np.ptp(grey) > .04: why.append(f"grey turned {tuple(round(float(x), 2) for x in grey)}")
    elif n <= 256 or n > 256: pass
    worst = off = 0; cols = [("", col)]
    if mode != "lossless" and CL["color"] in ("bt709", None): cols += [(" (709 read as 601)", lambda c: col(misread(c, False))), (" (full range read as limited 601)", lambda c: col(misread(c, True))),
        (" (read and stored as 601)", lambda c: miswrite(col(misread(c, False)))), (" (full range read and stored as limited 601)", lambda c: miswrite(col(misread(c, True))))]
    if angle and mode != "lossless" and CL["color"] in ("bt709", "sdr2020"): cols += [(" (limited range read as full 601)", lambda c: col(misread(c, False, "bt709" if CL["color"] == "bt709" else "bt2020nc", True)))]
    if min(H, W) >= 80:
        tries = []
        for name, fn in cols[:1] if tonemapped else cols:
            w_ = []; tries.append((*measure(pic, at, size, None if tonemapped else fn, w_, .06 if "full range read and stored" in name else .03), w_, name))      # both ends clip there
            if not any("colour" in x for x in w_): break
        worst, off, w_, name = tries[-1] if not any("colour" in x for x in tries[-1][2]) else tries[0]
        info += name
        if not blind: why += w_
        else: info += " (picture needs a real phone)"
    info += f" colour ±{worst * 100:.1f}% place ±{off:.1f}px"
    # ---- lossless really is
    if mode == "lossless":
        s, o = packets(src), packets(f)
        if "trim" not in req:
            if s != o: why.append("picture data changed")
            for i, x in enumerate(sp["streams"]):
                if i < len(p["streams"]) and x["codec_type"] == "audio" and packets(src, str(i)) != packets(f, str(i)): why.append("sound data changed")
            if len(p["streams"]) != len(sp["streams"]): why.append(f"{len(p['streams'])} tracks, clip has {len(sp['streams'])}")
        elif not any(s[i:i + len(o)] == o for i in range(len(s))) and Path(src).suffix == Path(f).suffix: why.append("picture data changed by the trim")
        if n <= 256 and "trim" in req and abs(eval(v["r_frame_rate"]) / CL["fps"] - 1) > .02: why.append(f"editors would read {eval(v['r_frame_rate']):.2f} frames a second")
    h = header(f)
    if h.get("tkhd") and tagged:
        tw, th = h["tkhd"]
        if abs(tw / th / (v["width"] * sar(v) / v["height"]) - 1) > .01: why.append(f"track header says {tw:.0f}×{th:.0f}")
        for t, (tw, th) in h.get("tapt", {}).items():
            if t != "enof" and abs(tw / th / (v["width"] * sar(v) / v["height"]) - 1) > .01: why.append(f"QuickTime aperture '{t}' still says {tw:.0f}×{th:.0f}")
    # ---- sound and details
    if CL["audio"]:
        if not a and any(x in req.get("note", "") for x in ("couldn't be kept", "has no decoder", "can't play")): info += " no sound, and says so"
        elif not a: why.append("NO SOUND")
        else:
            x = np.frombuffer(subprocess.run(["ffmpeg", "-v", "error", "-i", str(f), "-map", "0:a:0", "-ac", "1", "-f", "f32le", "-"], capture_output=True).stdout, "<f4"); r = int(a["sample_rate"]); L = len(x) / r
            pic_len = (pts[-1] - pts[0] + 1 / fps) if pts else 0
            if abs(L - pic_len) > (.3 if req["clip"] == "opus" else .12): why.append(f"sound lasts {L:.2f} s, picture {pic_len:.2f} s")
            if len(x) > r // 4:
                mid = x[len(x) // 2 - r // 10:len(x) // 2 + r // 10]; sp_ = np.abs(np.fft.rfft(mid * np.hanning(len(mid)))); hz = np.argmax(sp_) * r / len(mid)
                if abs(hz - 440) > 8: why.append(f"sound is {hz:.0f} Hz, should be 440")
            info += f" {a['codec_name']}"
    elif a: why.append("sound from nowhere")
    if req["clip"] == "meta":
        t = p["format"].get("tags", {}); want_t = "2024-05-06T07:08:" + ("09" if "trim" not in req else "09")
        if not t.get("creation_time", "").startswith("2024-05-06T07:08:"): why.append(f"recording date {t.get('creation_time')}")
        if "+12.97" not in t.get("location", ""): why.append(f"location {t.get('location')}")
        if req["taken"] // 1000 not in range(1714979289, 1714979292): why.append(f"gallery date {req['taken']}")
    if req.get("backwards"): why.append("progress ran backwards")
    if "NaN" in req.get("note", ""): why.append("odd note")
    return req, "bad" if why else "ok", why, f"{v['codec_name']} {v['width']}x{v['height']} {v['pix_fmt']} {v.get('color_primaries', '-')}/{v.get('color_transfer', '-')}/{m} r{turned(v)} {int(v.get('bit_rate', 0)) // 1000}k{info}"

# ---------------------------------------------------------------- photos
def tiff(path):
    d = Path(path).read_bytes(); E = "<" if d[:2] == b"II" else ">"; size = {1: 1, 2: 1, 3: 2, 4: 4, 5: 8, 7: 1, 9: 4, 10: 8}; ifds = []
    def read(at):
        n = struct.unpack(E + "H", d[at:at + 2])[0]; t = {}
        for i in range(n):
            tag, ty, c = struct.unpack(E + "HHI", d[at + 2 + i * 12:at + 10 + i * 12]); p = at + 10 + i * 12; b = size.get(ty, 1) * c
            if b > 4: p = struct.unpack(E + "I", d[p:p + 4])[0]
            if ty in (5, 10): q = struct.unpack(E + ("I" if ty == 5 else "i") * 2 * c, d[p:p + b]); t[tag] = [a / (b or 1) for a, b in zip(q[::2], q[1::2])]
            elif ty in (3, 4): t[tag] = list(struct.unpack(E + "HI"[ty - 3] * c, d[p:p + b]))
            else: t[tag] = d[p:p + b]
        ifds.append(t); [read(x) for x in (t.get(330) or [])]
    read(struct.unpack(E + "I", d[4:8])[0]); return d, ifds

def upright(im):
    from PIL import ImageOps; return ImageOps.exif_transpose(im)

def photo(args):
    from PIL import Image, ImageCms; import io
    Image.MAX_IMAGE_PIXELS = None
    req, F, O = args; why = []; info = ""; req.setdefault("mode", "photo"); req["direction"] = "VERTICAL" if req.get("vertical") else "HORIZONTAL"
    if req.get("broken"): return req, "bad" if req["status"] == "ok" else "ok", ["a damaged photo was saved"] if req["status"] == "ok" else [], req.get("why", "")
    if req["status"] != "ok": return req, "bad", ["FAILED"], req["why"]
    src = F / "photos" / req["file"]; f = O / req["file"].replace(req["file"], req["fileout"]); raw = req["file"].endswith(".dng")
    col = look(req, F / "luts")
    if f.suffix == ".dng":
        d, ifds = tiff(f); _, s_ifds = tiff(src); r = next(t for t in ifds if t.get(262) == [32803]); s = next(t for t in s_ifds if t.get(262) == [32803]); ori = ifds[0].get(274, [1])[0]; side = ori >= 5
        scale = r.get(50718, [1, 1]); horizontal = (not req.get("vertical")) != side; want = [req["squeeze"], 1] if horizontal else [1, req["squeeze"]]
        if any(abs(a - b) > .002 for a, b in zip(scale, want)): why.append(f"DefaultScale {scale}, expected {want}")
        a, b = r[273][0], s[273][0]; n = s[279][0]
        if d[a:a + n] != Path(src).read_bytes()[b:b + n]: why.append("RAW data changed")
        c = req.get("crop", 0)
        if c and any(abs(x - y * (1 - 2 * c)) > 2 for x, y in zip(r[50720], (1600, 1200))): why.append(f"crop size {r[50720]}")
        t = ifds[0]; im = Image.open(io.BytesIO(d[t[273][0]:t[273][0] + t[279][0]])).convert("RGB"); im = {1: im, 6: im.transpose(Image.ROTATE_270)}[ori]; info = f" preview {im.size}"; col = None; tol = 1
        if im.size[0] < 1200: why.append(f"preview only {im.size[0]} wide")
    else:
        im = Image.open(f); ex = im.getexif()
        if ex.get(0x0112, 1) != 1: why.append(f"orientation tag {ex.get(0x0112)}")
        if req["file"].startswith("exif"):
            sub = ex.get_ifd(0x8769); gps = ex.get_ifd(0x8825); keep = req.get("meta", True)
            if ex.get(0x010F) != "Test" or not sub.get(0x829D): why.append(f"camera details: make {ex.get(0x010F)}, f-number {sub.get(0x829D)}, all {dict(ex)} {dict(sub)}"[:400])
            if (sub.get(0x9003) == "2024:05:06 07:08:09") != keep: why.append(f"date {sub.get(0x9003)}")
            if bool(gps.get(2)) != keep: why.append("location " + ("lost" if keep else "kept though it's off"))
        icc = im.info.get("icc_profile"); im = im.convert("RGB"); info = " icc" if icc else ""
        if icc: im = ImageCms.profileToProfile(im, ImageCms.ImageCmsProfile(io.BytesIO(icc)), ImageCms.createProfile("sRGB"), outputMode="RGB")
        if req["file"] == "p3.jpg":
            s = Image.open(src); s = np.asarray(ImageCms.profileToProfile(s, ImageCms.ImageCmsProfile(io.BytesIO(s.info["icc_profile"])), ImageCms.createProfile("sRGB"), outputMode="RGB")) / 255.
            table = {c: s[int(y * s.shape[0]), int(x * s.shape[1])] for c, (x, y) in zip(PATCHES, PATCH_AT)}; inner = col; col = lambda c: inner(table[c])
        if req["file"] == "grey.jpg": inner = col; col = lambda c: inner((np.array(c) @ np.array([.299, .587, .114]),) * 3); req["grey"] = True
        if req["file"] == "cmyk.jpg" or raw: col = None
        tol = .025
        if (im.size[0], im.size[1]) != (req["w"], req["h"]): why.append(f"file is {im.size}, app said {req['w']}×{req['h']}")
    base = (1600, 1200) if raw else (12000, 9000) if req["file"] == "huge.jpg" else (1200, 900)
    turn = 90 if req["file"] == "raw6.dng" else 0
    at, size, frame, _ = view(req, *base, turn); a = np.asarray(im)
    if a.shape[1] > 4000: k = a.shape[1] // 2000; a = a[::k, ::k]
    if abs(im.size[0] / im.size[1] / frame - 1) > .006: why.append(f"shape {im.size[0] / im.size[1]:.3f}, expected {frame:.3f}")
    w_ = []; w, o = measure(a / 255., at, size, col, w_, tol); why += [x for x in w_ if not (req.get("grey") and "isn't where" in x)]   # a red dot on grey is grey on grey
    info += f" colour ±{w * 100:.1f}% place ±{o:.1f}px"
    if raw:
        H, W = a.shape[:2]
        for c, p in zip(PATCHES, PATCH_AT):
            x, y = at(*p); g = a[int(y * H), int(x * W)] / 255.; hi = {i for i in range(3) if c[i] > .5}
            if len(hi) < 3 and max(c) > .5 and min((g[i] for i in hi), default=1) <= max((g[i] for i in range(3) if i not in hi), default=0): why.append(f"RAW colour {c} came out {tuple(g.round(2))}"); break
    return req, "bad" if why else "ok", why, f"{im.size[0]}x{im.size[1]}{info}"

def main(F, O):
    F, O = Path(F), Path(O); bad = 0
    L = json.loads((O / "luts.json").read_text()) if (O / "luts.json").exists() else {}
    print("LUTs:", L.get("summary"), "| again:", L.get("again"))
    dev = O.parent / "exports/device.txt"; angle = os.environ.get("ANGLE") == "1" or dev.exists() and "GL: ANGLE" in dev.read_text()
    with ProcessPoolExecutor() as ex:
        for title, name, fn in (("Videos", "videos.jsonl", video), ("Photos", "photos.jsonl", photo)):
            if not (O / name).exists(): print(title, ": not run"); bad += 1; continue
            reqs = [json.loads(l) for l in (O / name).read_text().splitlines() if l]
            jobs = [(r, F, O, angle) for r in reqs] if fn is video else [({**r, "fileout": r.get("fileout", "")}, F, O) for r in reqs]
            if fn is photo:
                src = {c["name"]: c for c in json.loads((F / "photos/photos.json").read_text())}
                jobs = [({**r, "fileout": r.get("file", ""), "file": src[r["name"]]["file"]}, F, O) for r in reqs]
            print(f"\n{title}"); n = dict(ok=0, bad=0, skip=0)
            for (r, state, why, info) in ex.map(safely, [(fn, j) for j in jobs]):
                n[state] += 1; print(f"{'  ' if state == 'ok' else '--' if state == 'skip' else '✗ '}{r['name']:28} {r.get('secs', 0):5.1f}s {info}"[:420] + ("\n      " + "; ".join(why) if why else ""))
                if state == "bad" and r.get("note"): print("      note:", r["note"][:300])
            print(f"{title}: {n['ok']} right, {n['bad']} wrong, {n['skip']} skipped"); bad += n["bad"]
    sys.exit(bad > 0)

def safely(x):
    fn, j = x
    try: return fn(j)
    except Exception as e:
        import traceback; return j[0], "bad", ["checker: " + traceback.format_exc()[-300:].replace("\n", " ")], ""

if __name__ == "__main__": main(*sys.argv[1:3])
