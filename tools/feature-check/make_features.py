#!/usr/bin/env python3
"""Makes the clips, photos and LUTs for FeatureTest and PhotoTest, and the list of exports to try with each.
Usage: make_features.py OUT_DIR   (needs ffmpeg with libx264, libx265 and libaom, numpy and Pillow)

Every clip shows the same chart: four coloured markers, eight blocks that spell the frame's number, and eight colour
patches at known places. check_features.py finds them again in the exported file, so the shape, the orientation, the crop,
the frame order and the colours are all measured against what was asked for."""
import json, math, struct, subprocess, sys
from pathlib import Path
import numpy as np

# ---- the chart, in fractions of the picture
MARKERS = {"TL": (.2, .2, (.75, .1, .1)), "TR": (.8, .2, (.1, .7, .1)), "BL": (.2, .8, (.1, .1, .75)), "BR": (.8, .8, (.75, .75, .1))}
MW, MH = .06, .10                                  # marker size
BITS = [(.2 + .6 * (b + .5) / 8, .45) for b in range(8)]
PATCHES = [(.75, .1, .1), (.1, .75, .1), (.1, .1, .75), (.1, .7, .7), (.7, .1, .7), (.7, .7, .1), (.25, .25, .25), (.8, .6, .5)]
PATCH_AT = [(.2 + .6 * (b + .5) / 8, .60) for b in range(8)]
BW, BH = .6 / 8, .10
BG = (.45, .45, .45)
MATRIX = {"bt709": (.2126, .0722), "bt601": (.299, .114), "bt2020": (.2627, .0593)}

def chart(w, h, i):
    im = np.empty((h, w, 3)); im[:] = BG
    def box(cx, cy, bw, bh, c):
        im[round((cy - bh / 2) * h):round((cy + bh / 2) * h), round((cx - bw / 2) * w):round((cx + bw / 2) * w)] = c
    for x, y, c in MARKERS.values(): box(x, y, MW, MH, c)
    for b, (x, y) in enumerate(BITS): box(x, y, BW, BH, (.85,) * 3 if i >> b & 1 else (.12,) * 3)
    for c, (x, y) in zip(PATCHES, PATCH_AT): box(x, y, BW, BH, c)
    return im

def to_yuv(im, matrix, bits, full):
    kr, kb = MATRIX[matrix]; kg = 1 - kr - kb
    y = im @ np.array([kr, kg, kb]); cb = (im[..., 2] - y) / (2 * (1 - kb)); cr = (im[..., 0] - y) / (2 * (1 - kr))
    s = 1 << (bits - 8); top = (1 << bits) - 1; mid = 128 * s
    if full: Y = y * top; C = [c * top + mid for c in (cb, cr)]
    else: Y = 16 * s + y * 219 * s; C = [c * 224 * s + mid for c in (cb, cr)]
    C = [(c[0::2, 0::2] + c[1::2, 0::2] + c[0::2, 1::2] + c[1::2, 1::2]) / 4 for c in C]
    t = np.uint8 if bits == 8 else np.uint16
    return b"".join(np.clip(np.round(p), 0, top).astype(t).tobytes() for p in (Y, *C))

def ff(*a, **k): subprocess.run(["ffmpeg", "-v", "error", "-y", *map(str, a)], check=True, **k)

TAGS = {  # primaries, transfer, matrix as ffmpeg names them
    "bt709": ("bt709", "bt709", "bt709"), "bt601": ("smpte170m", "smpte170m", "smpte170m"),
    "sdr2020": ("bt2020", "bt2020-10", "bt2020nc"), "hlg": ("bt2020", "arib-std-b67", "bt2020nc"), "pq": ("bt2020", "smpte2084", "bt2020nc")}
MATRIX_OF = {"bt709": "bt709", "bt601": "bt601", "sdr2020": "bt2020", "hlg": "bt2020", "pq": "bt2020", None: "bt709"}

CLIPS = {}
def clip(out, name, w=640, h=360, n=50, fps="25", codec="avc", color="bt709", full=False, audio="aac", ext="mp4", rot=0, sar=None,
         write_colr=True, mux=(), sound_s=None, enc=(), src=None):
    """[codec]: avc, hevc or av1 (both 10-bit). Two 10-bit files are made: phones decode HEVC, the emulators only AV1."""
    bits = 8 if codec == "avc" else 10
    prim, trc, mat = TAGS[color] if color else (None,) * 3
    raw = b"".join(to_yuv(chart(w, h, i), MATRIX_OF[color], bits, full) for i in range(n))
    tags = [] if color is None else ["-color_primaries", prim, "-color_trc", trc, "-colorspace", mat]
    tags += ["-color_range", "pc" if full else "tv"]
    secs = n / eval(fps)
    for v in ("avc",) if codec == "avc" else ("hevc", "av1"):
        e = "mp4" if v == "av1" and ext == "mov" else ext
        f = out / f"{name}.{v}.{e}"; tmp = out / f"tmp.{v}.mp4"
        c = {"avc": ["-c:v", "libx264", "-preset", "fast", "-crf", 10, "-pix_fmt", "yuv420p"],
             "hevc": ["-c:v", "libx265", "-preset", "fast", "-crf", 8, "-tag:v", "hvc1"],
             "av1": ["-c:v", "libaom-av1", "-cpu-used", 8, "-crf", 12, "-b:v", 0]}[v]
        x = []
        if v == "hevc":
            p = "log-level=error" + (f":colorprim={prim}:transfer={trc}:colormatrix={mat}" if color else "") + (":range=full" if full else "")
            if color == "pq": p += ":master-display=G(8500,39850)B(6550,2300)R(35400,14600)WP(15635,16450)L(10000000,1):max-cll=1000,400:hdr10=1"
            x = ["-x265-params", p]
        ff("-f", "rawvideo", "-pix_fmt", "yuv420p" if bits == 8 else "yuv420p10le", "-s", f"{w}x{h}", *tags, "-r", fps, "-i", "-", *c, *x, "-g", 25, *enc, *tags, tmp, input=raw)
        a = []; s = sound_s if sound_s is not None else secs
        if audio: a = ["-f", "lavfi", "-t", s, "-i", "sine=frequency=440:sample_rate=48000", "-map", "0:v", "-map", "1:a", "-c:a", audio]
        ff(*(["-display_rotation:v:0", rot] if rot else []), "-i", tmp, *a, "-c:v", "copy", *(["-tag:v", "hvc1"] if v == "hevc" and ext in ("mp4", "mov") else []),
           *(["-aspect", sar] if sar else []), *(["-movflags", "+write_colr" if write_colr else "-write_colr"] if ext in ("mp4", "mov") else []), *mux, f)
        tmp.unlink()
        if not write_colr: strip_box(f, b"colr")
    CLIPS[name] = dict(w=w, h=h, n=n, fps=eval(fps), bits=bits, color=color, full=full, rot=rot, audio=audio)

def strip_box(f, kind):
    """Renames a box so that readers skip it (sizes stay the same)."""
    d = f.read_bytes(); f.write_bytes(d.replace(kind, b"free"))

def tapt(f):
    """QuickTime's 'track aperture mode dimensions', as iPhones, Atomos recorders and Final Cut write them."""
    d = bytearray(f.read_bytes()); w, h = 640 << 16, 360 << 16
    box = lambda t, p: struct.pack(">I4s", 8 + len(p), t) + p
    add = box(b"tapt", b"".join(box(t, struct.pack(">III", 0, w, h)) for t in (b"clef", b"prof", b"enof")))
    moov = d.find(b"moov") - 4; trak = d.find(b"trak", moov) - 4; tkhd = d.find(b"tkhd", trak) - 4
    assert d.find(b"mdat") < moov, "moov must come last"
    at = tkhd + struct.unpack(">I", d[tkhd:tkhd + 4])[0]; d[at:at] = add
    for p in (moov, trak): d[p:p + 4] = struct.pack(">I", struct.unpack(">I", d[p:p + 4])[0] + len(add))
    f.write_bytes(d)

CASES = []
def case(name, clip, mode="reencode", **k): CASES.append(dict(name=name, clip=clip, mode=mode, **k))

def cube(path, n, fn, head="", eol="\n", dom=None, bom=False):
    g = np.linspace(0, 1, n); lo, hi = dom or (0, 1)
    lines = [f"# test LUT", 'TITLE "test"', f"LUT_3D_SIZE {n}"] + ([f"DOMAIN_MIN {lo} {lo} {lo}", f"DOMAIN_MAX {hi} {hi} {hi}"] if dom else []) + ([head] if head else [])
    for b in g:
        for gg in g:
            for r in g: lines.append("%.6f %.6f %.6f" % tuple(fn(*(lo + v * (hi - lo) for v in (r, gg, b)))))
    path.write_bytes((b"\xef\xbb\xbf" if bom else b"") + eol.join(lines).encode() + eol.encode())

def luts(out):
    out.mkdir(exist_ok=True)
    warm = lambda r, g, b: (min(1, r * .8 + .2), g * .9, b * .7)
    cube(out / "warm33.cube", 33, warm)
    cube(out / "swap2.cube", 2, lambda r, g, b: (g, b, r))
    cube(out / "gamma65.cube", 65, lambda r, g, b: (r ** 1.5, g ** 1.5, b ** 1.5), eol="\r\n")
    # The table covers inputs from 0 to 2: the picture only uses its lower half. Outputs are never rescaled.
    cube(out / "domain.cube", 33, lambda r, g, b: tuple(min(1, max(0, v)) * .8 + .1 for v in (r, g, b)), dom=(0, 2))
    cube(out / "bom.cube", 17, warm, bom=True)
    (out / "oned.cube").write_text("LUT_1D_SIZE 4\n0 0 0\n.3 .3 .3\n.6 .6 .6\n1 1 1\n")
    (out / "short.cube").write_text("LUT_3D_SIZE 17\n0 0 0\n1 1 1\n")

def video(out):
    out.mkdir(exist_ok=True)
    # ---- 8-bit: every squeeze factor, orientation, direction, crop and format
    clip(out, "base")
    for s in (1.0, 1.2, 1.33, 1.5, 1.55, 1.6, 1.8, 2.0, 1.47, 3.0):
        case(f"sq{s}", "base", squeeze=s); case(f"sq{s}-lossless", "base", "lossless", squeeze=s)
    for r in (90, 180, 270):
        clip(out, f"rot{r}", rot=r)
        for m in ("reencode", "lossless"): case(f"rot{r}-{m}", f"rot{r}", m, squeeze=1.33)
        case(f"rot{r}-tagged-crop", f"rot{r}", "tagged", squeeze=1.33, crop=.1)
        case(f"rot{r}-horizontal", f"rot{r}", squeeze=1.33, direction="HORIZONTAL")
        case(f"rot{r}-landscape", f"rot{r}", squeeze=1.33, orientation="HORIZONTAL")
    case("vertical", "base", squeeze=1.33, direction="VERTICAL"); case("vertical-lossless", "base", "lossless", squeeze=1.33, direction="VERTICAL")
    case("portrait-override", "base", squeeze=1.33, orientation="VERTICAL"); case("portrait-override-lossless", "base", "lossless", squeeze=1.33, orientation="VERTICAL")
    case("portrait-override-crop", "base", squeeze=1.33, orientation="VERTICAL", crop=.05)
    clip(out, "portrait", w=360, h=640)
    case("native-portrait", "portrait", squeeze=1.33); case("native-portrait-lossless", "portrait", "lossless", squeeze=1.33)
    case("native-portrait-landscape", "portrait", squeeze=1.33, orientation="HORIZONTAL")
    for c in (.05, .15): case(f"crop{c}", "base", squeeze=1.33, crop=c); case(f"crop{c}-tagged", "base", "tagged", squeeze=1.33, crop=c)
    for f in ("SCOPE", "UNIVISIUM", "FLAT", "YOUTUBE", "FEED", "VERTICAL", "SQUARE"):
        for fill in (False, True): case(f"{f.lower()}-{'fill' if fill else 'fit'}", "base", squeeze=1.33, format=f, fill=fill)
    case("vertical-fit-crop-lut", "base", squeeze=1.33, format="YOUTUBE", crop=.05, lut="warm33")
    case("rot90-format", "rot90", squeeze=1.33, format="VERTICAL", fill=True)
    # ---- looks
    for l in ("warm33", "swap2", "gamma65", "domain", "bom"): case(f"lut-{l}", "base", squeeze=1.33, lut=l)
    case("lut-half", "base", squeeze=1.33, lut="warm33", strength=.5); case("lut-tagged", "base", "tagged", squeeze=1.33, lut="warm33")
    case("lut-zero", "base", squeeze=1.33, lut="warm33", strength=0)
    for k, v in dict(exposure=1, contrast=.5, saturation=-1, temperature=.6, tint=-.5).items(): case(f"color-{k}", "base", squeeze=1.33, color={k: v})
    case("lut-and-color", "base", squeeze=1.33, lut="warm33", strength=.7, color=dict(exposure=-.5, saturation=.4))
    # ---- quality and codec
    for q in ("MAX", "BALANCED", "SMALL"): case(f"quality-{q.lower()}", "base", squeeze=1.33, quality=q)
    case("h264", "base", squeeze=1.33, codec="H264")
    # ---- colour kinds
    clip(out, "full", full=True); clip(out, "sd601", w=720, h=576, color="bt601"); clip(out, "untagged", w=1280, h=720, n=15, color=None)
    clip(out, "vui", write_colr=False)
    for c in ("full", "sd601", "untagged", "vui"): case(f"color-of-{c}", c, squeeze=1.33); case(f"color-of-{c}-lossless", c, "lossless", squeeze=1.33)
    clip(out, "ten", codec="hevc"); clip(out, "tenfull", codec="hevc", full=True); clip(out, "sdr2020", codec="hevc", color="sdr2020")
    clip(out, "hlg", codec="hevc", color="hlg"); clip(out, "pq", codec="hevc", color="pq"); clip(out, "hlgvui", codec="hevc", color="hlg", write_colr=False)
    clip(out, "tenrot", codec="hevc", rot=90)
    for c in ("ten", "tenfull", "sdr2020", "hlg", "pq", "hlgvui", "tenrot"):
        case(f"{c}-10bit", c, squeeze=1.33); case(f"{c}-lossless", c, "lossless", squeeze=1.33); case(f"{c}-trim", c, "lossless", squeeze=1.33, trim=[600, 1500])
        case(f"{c}-8bit", c, squeeze=1.33, tenBit=False)
    for c in ("ten", "hlg", "pq"):
        case(f"{c}-10bit-lut", c, squeeze=1.33, lut="warm33"); case(f"{c}-8bit-lut", c, squeeze=1.33, lut="warm33", tenBit=False)
    case("hlg-10bit-color", "hlg", squeeze=1.33, color=dict(contrast=.3)); case("hlg-sdr", "hlg", squeeze=1.33, keepHdr=False)
    case("hlg-sdr-lut", "hlg", squeeze=1.33, keepHdr=False, lut="warm33"); case("pq-sdr", "pq", squeeze=1.33, keepHdr=False)
    case("ten-crop", "ten", squeeze=1.33, crop=.1); case("ten-fit", "ten", squeeze=1.33, format="YOUTUBE"); case("ten-fill", "ten", squeeze=1.33, format="VERTICAL", fill=True)
    case("ten-vertical", "ten", squeeze=1.5, direction="VERTICAL"); case("ten-portrait", "ten", squeeze=1.33, orientation="VERTICAL"); case("ten-tagged", "ten", "tagged", squeeze=1.33, lut="warm33")
    case("tenrot-landscape", "tenrot", squeeze=1.33, orientation="HORIZONTAL")
    # ---- frame rates, lengths, trims
    for f, fps in dict(f23="24000/1001", f29="30000/1001", f50="50", f60="60000/1001", f120="120").items():
        clip(out, f, fps=fps, n=60)
        case(f, f, squeeze=1.33); case(f"{f}-lossless", f, "lossless", squeeze=1.33)
    clip(out, "one", n=1, audio=None); clip(out, "tiny", n=5); clip(out, "nosound", audio=None)
    for c in ("one", "tiny", "nosound"): case(c, c, squeeze=1.33); case(f"{c}-lossless", c, "lossless", squeeze=1.33)
    for a, b in ((0, 1000), (500, 1300), (1200, 2000), (40, 1960)): case(f"trim-{a}-{b}", "base", squeeze=1.33, trim=[a, b]); case(f"trim-{a}-{b}-lossless", "base", "lossless", squeeze=1.33, trim=[a, b])
    clip(out, "sparse", n=100, enc=["-g", 250]); case("trim-sparse-lossless", "sparse", "lossless", squeeze=1.33, trim=[2000, 3000]); case("trim-sparse", "sparse", squeeze=1.33, trim=[2000, 3000])
    clip(out, "long", w=160, h=90, n=3600, fps="1", enc=["-g", 60], audio=None); case("long-lossless", "long", "lossless", squeeze=1.33); case("long-trim", "long", "lossless", squeeze=1.33, trim=[3_000_000, 3_300_000])
    clip(out, "uhd", w=3840, h=2160, n=6, audio=None); case("uhd", "uhd", squeeze=1.33); case("uhd-1.0", "uhd", squeeze=1.0); case("uhd-tagged", "uhd", "tagged", squeeze=1.33, crop=.05); case("uhd-youtube", "uhd", squeeze=1.33, format="YOUTUBE", res="P1080")
    # ---- how the file is put together
    clip(out, "faststart", mux=["-movflags", "+faststart+write_colr"]); clip(out, "fragmented", mux=["-movflags", "+frag_keyframe+empty_moov+write_colr"])
    clip(out, "qt", ext="mov"); clip(out, "qtrot", ext="mov", rot=90); clip(out, "aperture", ext="mov"); tapt(out / "aperture.avc.mov")
    clip(out, "tagged133", sar="640:270"); clip(out, "meta", mux=["-f", "mov", "-metadata", "creation_time=2024-05-06T07:08:09Z", "-metadata", "location=+12.9716+077.5946/"])
    for c in ("faststart", "fragmented", "qt", "qtrot", "aperture", "tagged133", "meta"):
        case(c, c, squeeze=1.33); case(f"{c}-lossless", c, "lossless", squeeze=1.33); case(f"{c}-trim", c, "lossless", squeeze=1.33, trim=[600, 1500])
    for a in ("ac3", "libmp3lame", "libopus", "flac"):
        n = a.replace("lib", "").replace("lame", ""); clip(out, n, audio=a, mux=["-strict", "-2"]); case(n, n, squeeze=1.33); case(f"{n}-lossless", n, "lossless", squeeze=1.33); case(f"{n}-trim", n, "lossless", squeeze=1.33, trim=[600, 1500])
    clip(out, "two", mux=["-timecode", "01:02:03:04"], ext="mov"); case("timecode-lossless", "two", "lossless", squeeze=1.33); case("timecode-trim", "two", "lossless", squeeze=1.33, trim=[600, 1500])
    for e in ("mkv", "ts"): clip(out, e, ext=e); case(e, e, squeeze=1.33); case(f"{e}-lossless", e, "lossless", squeeze=1.33)
    # Formats phones can't decode: Lossless is the only way.
    ff("-i", out / "base.avc.mp4", "-c:v", "prores_ks", "-c:a", "copy", out / "prores.avc.mov"); CLIPS["prores"] = dict(CLIPS["base"], undecodable=True)
    ff("-i", out / "base.avc.mp4", "-c:v", "libx265", "-pix_fmt", "yuv422p10le", "-x265-params", "log-level=error", "-tag:v", "hvc1", "-c:a", "copy", out / "c422.avc.mp4"); CLIPS["c422"] = dict(CLIPS["base"], undecodable=True)
    for c in ("prores", "c422"): case(f"{c}-lossless", c, "lossless", squeeze=1.33); case(c, c, squeeze=1.33, mayFail=True); case(f"{c}-trim", c, "lossless", squeeze=1.33, trim=[600, 1500], mayFail=True)
    # Damaged files: a clear message, never a crash or a saved wreck.
    good = (out / "faststart.avc.mp4").read_bytes(); last = (out / "base.avc.mp4").read_bytes()
    for n, d in dict(cut=good[:len(good) * 6 // 10], headless=last[:len(last) // 2], empty=b"", text=b"not a video " * 500).items():
        (out / f"{n}.avc.mp4").write_bytes(d); CLIPS[n] = dict(CLIPS["base"], broken=True)
        for m in ("reencode", "lossless"): case(f"{n}-{m}", n, m, squeeze=1.33, broken=True)
    (out / "clips.json").write_text(json.dumps(CLIPS)); (out / "cases.json").write_text(json.dumps(CASES))
    print(len(CLIPS), "clips,", len(CASES), "exports")

# ---------------------------------------------------------------- photos
def p3_profile():
    """A minimal Display P3 ICC profile (matrix and a plain 2.2 curve)."""
    s15 = lambda v: struct.pack(">i", round(v * 65536)); xyz = lambda *v: b"XYZ \0\0\0\0" + b"".join(map(s15, v))
    text = lambda s: b"desc\0\0\0\0" + struct.pack(">I", len(s) + 1) + s + b"\0" + bytes(78)
    curve = b"curv\0\0\0\0" + struct.pack(">IH", 1, round(2.2 * 256)) + b"\0\0"
    tags = {b"desc": text(b"Display P3"), b"cprt": b"text\0\0\0\0none\0\0\0\0", b"wtpt": xyz(.9505, 1, 1.0891), b"rXYZ": xyz(.5151, .2412, -.0011),
            b"gXYZ": xyz(.2920, .6922, .0419), b"bXYZ": xyz(.1571, .0666, .7841), b"rTRC": curve, b"gTRC": curve, b"bTRC": curve}
    table = b""; data = b""; at = 128 + 4 + 12 * len(tags)
    for k, v in tags.items():
        v += bytes(-len(v) % 4); table += k + struct.pack(">II", at + len(data), len(v)); data += v
    head = struct.pack(">I4sI4s4s4s", at + len(data), b"none", 0x02100000, b"mntr", b"RGB ", b"XYZ ") + bytes(12) + b"acsp" + bytes(28) + s15(.9642) + s15(1) + s15(.8249) + bytes(48)
    return head + struct.pack(">I", len(tags)) + table + data

def dng(path, w=1600, h=1200, orientation=1, active=0):
    """A plain Bayer DNG of the chart: linear, RGGB counted from the active area's corner, with a small JPEG preview."""
    from PIL import Image; import io
    im = np.zeros((h + 2 * active, w + 2 * active, 3)); im[active:active + h, active:active + w] = chart(w, h, 5) ** 2.2
    H, W = im.shape[:2]; y, x = np.mgrid[0:H, 0:W]; ch = np.array([[0, 1], [1, 2]])[(y - active) % 2, (x - active) % 2]
    raw = (np.take_along_axis(im, ch[..., None], 2)[..., 0] * (16383 - 512) + 512).astype("<u2").tobytes()
    b = io.BytesIO(); Image.fromarray((chart(320, 240, 5) * 255).astype(np.uint8)).save(b, "JPEG"); jpg = b.getvalue()
    pre = 8; out = bytearray(b"II*\0\0\0\0\0"); at_j = len(out); out += jpg; out += bytes(len(out) % 2); at_r = len(out); out += raw
    def ifd(tags):
        rows = b""; extra = []; big = {}
        for t, (ty, vals) in sorted(tags.items()):
            fmt = {1: "B", 2: "B", 3: "H", 4: "I", 5: "II", 10: "ii"}[ty]; flat = vals if ty not in (5, 10) else [v for p in vals for v in p]
            d = struct.pack("<" + fmt[0] * len(flat), *flat)
            if len(d) > 4: big[t] = d
            rows += struct.pack("<HHI", t, ty, len(vals)) + (d.ljust(4, b"\0") if len(d) <= 4 else b"@@" + struct.pack("<H", t))
        for t, d in big.items():
            if len(out) % 2: out.append(0)
            p = len(out); out.extend(d); rows = rows.replace(b"@@" + struct.pack("<H", t), struct.pack("<I", p))
        if len(out) % 2: out.append(0)
        p = len(out); out.extend(struct.pack("<H", len(tags)) + rows + bytes(4)); return p
    cm = [(round(v * 10000), 10000) for v in (3.2404542 * 0 + .4124564, .3575761, .1804375, .2126729, .7151522, .0721750, .0193339, .1191920, .9503041)]
    inv = np.linalg.inv(np.array([a / b for a, b in cm]).reshape(3, 3)); cam = [(round(v * 10000), 10000) for v in inv.flatten()]
    raw_ifd = ifd({254: (4, [0]), 256: (4, [W]), 257: (4, [H]), 258: (3, [16]), 259: (3, [1]), 262: (3, [32803]), 273: (4, [at_r]), 277: (3, [1]), 278: (4, [H]), 279: (4, [len(raw)]),
                   33421: (3, [2, 2]), 33422: (1, [0, 1, 1, 2]), 50714: (3, [512]), 50717: (3, [16383]), 50829: (4, [active, active, active + h, active + w]), 50719: (4, [0, 0]), 50720: (4, [w, h])})
    top = ifd({254: (4, [1]), 256: (4, [320]), 257: (4, [240]), 258: (3, [8, 8, 8]), 259: (3, [7]), 262: (3, [6]), 273: (4, [at_j]), 274: (3, [orientation]), 277: (3, [3]), 278: (4, [240]), 279: (4, [len(jpg)]),
               271: (2, list(b"Test\0")), 272: (2, list(b"Cam\0")), 306: (2, list(b"2024:05:06 07:08:09\0")), 330: (4, [raw_ifd]), 50706: (1, [1, 4, 0, 0]), 50708: (2, list(b"Test Cam\0")), 50721: (10, cam), 50728: (5, [(1, 1)] * 3), 50778: (3, [21])})
    out[4:8] = struct.pack("<I", top); path.write_bytes(out)

def photos(out):
    from PIL import Image
    from PIL.TiffImagePlugin import IFDRational as R
    out.mkdir(exist_ok=True); cases = []
    im = Image.fromarray((chart(1200, 900, 5) * 255 + .5).astype(np.uint8))
    turn = {1: None, 2: Image.FLIP_LEFT_RIGHT, 3: Image.ROTATE_180, 4: Image.FLIP_TOP_BOTTOM, 5: Image.TRANSPOSE, 6: Image.ROTATE_90, 7: Image.TRANSVERSE, 8: Image.ROTATE_270}
    for o, t in turn.items():       # stored so that a viewer which follows the tag shows the chart upright
        ex = Image.Exif(); ex[0x0112] = o; ex[0x010F] = "Test"; ex[0x0110] = "Cam"; ex[0x0132] = "2024:05:06 07:08:09"
        i = ex.get_ifd(0x8769); i[0x9003] = "2024:05:06 07:08:09"; i[0x829D] = R(28, 10); i[0x8827] = 200; i[0x920A] = R(50, 1)
        g = ex.get_ifd(0x8825); g[1] = "N"; g[2] = (R(12), R(58), R(17)); g[3] = "E"; g[4] = (R(77), R(35), R(40))
        (im if t is None else im.transpose(t)).save(out / f"exif{o}.jpg", quality=97, exif=ex); cases.append(dict(name=f"exif{o}", file=f"exif{o}.jpg", squeeze=1.33))
    im.save(out / "plain.png"); im.save(out / "plain.webp", quality=97); im.convert("L").save(out / "grey.jpg", quality=97); im.convert("CMYK").save(out / "cmyk.jpg", quality=97)
    a = im.convert("RGBA"); a.putalpha(255); a.save(out / "alpha.png"); im.save(out / "p3.jpg", quality=97, icc_profile=p3_profile())
    Image.fromarray((chart(12000, 9000, 5) * 255).astype(np.uint8)).save(out / "huge.jpg", quality=85); (out / "broken.jpg").write_bytes((out / "exif1.jpg").read_bytes()[:3000])
    dng(out / "raw.dng"); dng(out / "raw6.dng", orientation=6); dng(out / "rawodd.dng", active=5)
    for f in ("plain.png", "plain.webp", "grey.jpg", "alpha.png", "p3.jpg", "cmyk.jpg", "huge.jpg"):
        cases.append(dict(name=f.replace(".", "-"), file=f, squeeze=1.33))
    P = "exif1.jpg"
    for s in (1.0, 1.55, 2.0, 3.0): cases.append(dict(name=f"photo-sq{s}", file=P, squeeze=s))
    cases += [dict(name="photo-vertical", file=P, squeeze=1.33, vertical=True), dict(name="photo-crop", file=P, squeeze=1.33, crop=.1), dict(name="photo-png", file=P, squeeze=1.33, format="PNG"),
              dict(name="photo-lut", file=P, squeeze=1.33, lut="warm33"), dict(name="photo-domain", file=P, squeeze=1.33, lut="domain"), dict(name="photo-color", file=P, squeeze=1.33, color=dict(exposure=1, saturation=-.5)),
              dict(name="photo-p3-lut", file="p3.jpg", squeeze=1.33, lut="warm33"), dict(name="photo-nometa", file=P, squeeze=1.33, meta=False), dict(name="photo-broken", file="broken.jpg", squeeze=1.33, broken=True)]
    for r in ("raw", "raw6", "rawodd"):
        cases += [dict(name=f"{r}-dng", file=f"{r}.dng", squeeze=1.33, format="DNG"), dict(name=f"{r}-dng-crop", file=f"{r}.dng", squeeze=1.33, format="DNG", crop=.1), dict(name=f"{r}-jpeg", file=f"{r}.dng", squeeze=1.33)]
    cases.append(dict(name="raw6-vertical", file="raw6.dng", squeeze=1.33, format="DNG", vertical=True))
    (out / "photos.json").write_text(json.dumps(cases)); print(len(cases), "photo saves")

if __name__ == "__main__":
    o = Path(sys.argv[1]); o.mkdir(parents=True, exist_ok=True)
    luts(o / "luts"); photos(o / "photos"); video(o / "clips")
