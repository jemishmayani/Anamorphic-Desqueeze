#!/usr/bin/env python3
"""Measures the files ExportTest made against what its clips are known to contain: bit depth, colour tags, every frame's
place in time, and the sound's level, position and length. Usage: check_exports.py CLIPS_DIR EXPORTS_DIR
Prints one line per export and exits 1 if any is wrong. Times are in ms; "sync" is sound minus picture."""
import json, subprocess, sys
from pathlib import Path
import numpy as np
from make_clips import CLIPS, FPS, SECS, sound

def probe(f):
    r = subprocess.run(["ffprobe", "-v", "error", "-show_streams", "-of", "json", f], capture_output=True, text=True)
    st = json.loads(r.stdout or "{}").get("streams", [])
    return next((s for s in st if s["codec_type"] == "video"), None), next((s for s in st if s["codec_type"] == "audio"), None)

def video(f, v):
    """Per frame: time shown and frame number read from the picture; and the ramp's distinct 10-bit levels in one frame."""
    w, h = v["width"], v["height"]
    raw = subprocess.run(["ffmpeg", "-v", "error", "-i", f, "-map", "0:v", "-fps_mode", "passthrough", "-pix_fmt", "yuv420p10le", "-f", "rawvideo", "-"], capture_output=True).stdout
    size = w * h * 3 // 2 * 2; n = len(raw) // size
    y = np.frombuffer(raw[:n * size], np.uint16).reshape(n, -1)[:, :w * h].reshape(n, h, w)
    pts = [float(x) for x in subprocess.run(["ffprobe", "-v", "error", "-select_streams", "v", "-show_entries", "frame=pts_time", "-of", "csv=p=0", f],
        capture_output=True, text=True).stdout.replace(",", "").split()][:n]
    ids = [sum((y[i, h // 16:h // 6, int((b + .3) * w / 8):int((b + .7) * w / 8)].mean() > 475) << b for b in range(8)) for i in range(n)]
    ramp = np.median(y[n // 2, h // 2:h - h // 8], axis=0)
    # 10-bit survives if the ramp climbs in single steps; 8-bit jumps by 4.
    return np.array(pts), np.array(ids), len(np.unique(np.round(ramp)))

def audio(f, a):
    ch, rate = a["channels"], int(a["sample_rate"])
    raw = subprocess.run(["ffmpeg", "-v", "error", "-i", f, "-map", "0:a", "-f", "f32le", "-"], capture_output=True).stdout
    return np.frombuffer(raw, "<f4").reshape(-1, ch).astype(float), rate, float(a.get("start_time", 0))

def heard(f):
    """The same sound as the device's own decoder played it."""
    if not f.exists(): return None
    head, raw = f.read_bytes().split(b"\n", 1); ch, rate, us = map(int, head.split())
    return np.frombuffer(raw, "<i2").reshape(-1, ch) / 32768, rate, us / 1e6

def lag(x, ref):
    """Samples by which x is behind ref (sub-sample, by a parabola through the peak)."""
    n = 1 << int(np.ceil(np.log2(len(x) + len(ref))))
    c = np.fft.irfft(np.fft.rfft(x, n) * np.conj(np.fft.rfft(ref, n)), n); k = int(np.argmax(c))
    p, q, r = c[k - 1], c[k], c[(k + 1) % n]; d = (p - r) / (2 * (p - 2 * q + r)) if p - 2 * q + r else 0
    return (k if k < n // 2 else k - n) + d

def peak(x, ref):
    n = 1 << int(np.ceil(np.log2(len(x) + len(ref))))
    return np.abs(np.fft.irfft(np.fft.rfft(x, n) * np.conj(np.fft.rfft(ref, n)), n)).max() / (np.linalg.norm(x) * np.linalg.norm(ref) + 1e-9)

def main(clips, out):
    # ANGLE, the graphics driver that lets an emulator do 10-bit, labels every picture sRGB; the tags mean nothing there.
    dev = Path(out) / "device.txt"; info = dev.read_text() if dev.exists() else ""
    angle = "GL: ANGLE" in info
    bad = 0; rows = [l.rstrip("\n").split("\t") for l in open(Path(out) / "results.tsv", encoding="utf-8")]
    print(f"{'export':34}{'video':>22}{'levels':>7}{'start':>7}{'frames':>7}{'wrong':>6} |{'sound':>15}{'length':>7}{'level dB':>9}{'noise dB':>9}{'sync ms':>9}{'on device':>10}  problems")
    for name, clip, mode, start, end, variant, status, note in rows:
        _, codec, rate, ch, s0, s1, hdr = CLIPS[clip]; start = int(start) / 1000; end = int(end) / 1000 or SECS
        why = []; f = Path(out) / f"{name}.mp4"
        if not f.exists(): f = f.with_suffix(".mov")
        if status == "skipped": print(f"{name:34}  skipped: {note}"); continue
        if status != "ok" or not f.exists(): print(f"{name:34}  FAILED: {note}"); bad += 1; continue
        v, a = probe(f)
        if not v: print(f"{name:34}  FAILED: no video"); bad += 1; continue
        pts, ids, levels = video(f, v)
        ten = "10" in v.get("pix_fmt", "")
        if (mode != "8bit") != ten: why.append("bit depth")
        if mode != "8bit" and levels < 60: why.append("10-bit file, 8-bit picture")
        want = "arib-std-b67" if hdr and mode != "8bit" else "bt709"
        tagged = mode == "lossless" or not angle
        if tagged and v.get("color_transfer") not in ((want, "smpte170m") if want == "bt709" else (want,)): why.append(f"transfer {v.get('color_transfer')}")
        if tagged and hdr and v.get("color_primaries") != "bt2020": why.append(f"primaries {v.get('color_primaries')}")
        place = ids / FPS - pts; S = float(np.median(place)); off = np.abs(place - S) > .0015
        # The first frame of a trim may be pulled to the start of the file: less than one frame.
        if abs(place[0] - S) < 1 / FPS: off[0] = False
        slots = np.round((S + pts) * FPS).astype(int); gone = sorted(set(range(slots.min(), slots.max() + 1)) - set(slots))
        pcm = codec not in ("aac", None); remark = ""
        if off.any():
            text = "wrong picture: " + ", ".join(f"#{i} shows {ids[i]} at {pts[i] * 1000:.0f}" for i in np.flatnonzero(off)[:4]) + f" ({off.sum()} in all)"
            # That same driver now and then draws a frame wrong, in Media3's exports as in the app's own.
            if angle and mode != "lossless" and off.mean() < .25: remark = text
            else: why.append(text)
        if gone:
            text = f"{len(gone)} frames missing: {', '.join(map(str, gone[:8]))}"
            # Android 10's emulator loses a few frames while decoding, whichever Media3 version asks (v1.45 did the same).
            if "Android 10," in info and mode == "8bit" and len(gone) < 6: remark = text
            else: why.append(text)
        if mode == "lossless": ok = S <= start + .001 and start - S < 12.5 / FPS
        else: ok = abs(S - start) < (.0015 if a is not None and pcm else 1 / FPS)   # without sound, the first frame simply starts the file
        if not ok: why.append(f"starts at {S * 1000:.0f}")
        last = (slots.max() + 1) / FPS
        if not end - 1.01 / FPS <= last <= end + (.26 if mode == "lossless" else 1.01 / FPS): why.append(f"picture ends at {last:.2f}")
        line = f"{name:34}{v['codec_name'] + ' ' + v['pix_fmt'] + ' ' + str(v['width']):>22}{levels:>7}{S * 1000:>7.0f}{len(ids):>7}{off.sum():>6} |"
        a0, a1 = max(s0, S), min(s1, last)       # source times that should be heard
        if a1 - a0 < .05:
            if a is not None and codec is None: why.append("sound from nowhere")
            line += f"{'none (right)' if a is None else 'silent track':>15}{'':>34}"
        elif a is None: why.append("NO SOUND"); line += f"{'none':>15}{'':>34}"
        else:
            x, r, t0 = audio(f, a); ref = sound(rate, ch)
            if r != rate:                         # compare at the output's rate: the test sound has nothing above 8 kHz
                n = int(SECS * r); ref = np.stack([np.fft.irfft(np.fft.rfft(c)[:n // 2 + 1], n) * n / len(ref) for c in ref.T], 1)
            if x.shape[1] != ch: why.append(f"{x.shape[1]} channels")
            seg = ref[int(a0 * r):int(a1 * r)]; m = min(ch, x.shape[1])
            # Every channel's sound is different, so a mix-up shows.
            # The fourth of six is the bass channel, which AAC keeps only the lowest notes of.
            order = [c if ch == 6 and c == 3 else int(np.argmax([peak(x[:, c], seg[:, d]) for d in range(ch)])) for c in range(m)]
            if order != list(range(m)): why.append(f"channels in the order {order}"); seg = seg[:, order]
            shift = [lag(x[:, c], seg[:, c]) for c in range(m)]
            if ch == 6: shift[3] = shift[0]
            Sa = [a0 - k / r - t0 for k in shift]; sync = (S - np.array(Sa)) * 1000   # + = sound late
            gain, noise = [], []
            for c in range(m):
                if ch == 6 and c == 3: continue
                k = int(round(shift[c])); i0 = int(.06 * r); i1 = len(seg) - int(.06 * r)
                o = x[k + i0:k + i1, c]; w = seg[i0:i0 + len(o), c]; g = float(o @ w / (w @ w))
                gain.append(10 * np.log10(np.mean(o ** 2) / np.mean(w ** 2) + 1e-12)); noise.append(10 * np.log10(np.mean((o - g * w) ** 2) / np.mean((g * w) ** 2) + 1e-12))
            worst = max(gain, key=abs); length = t0 + len(x) / r
            due = (a1 if mode == "lossless" else min(a1, end)) - S
            h = heard(Path(out) / f"{name}.heard")
            if h and h[0].shape[1] == ch:
                late = (S - (a0 - lag(h[0][:, 0], seg[:, 0]) / h[1] - h[2])) * 1000
                sync = np.append(sync, late)
            elif h: why.append(f"device plays {h[0].shape[1]} channels")
            if max(abs(sync)) > (1.0 if pcm else 45): why.append("out of sync")
            if abs(worst) > .3: why.append("level")
            if max(noise) > -10: why.append("noisy")
            if not due - .03 <= length <= due + .07: why.append(f"sound length, expected {due:.2f}")
            if a0 - S > .1:
                q = x[:max(0, int((a0 - S - t0 - .05) * r))]
                if len(q) and np.sqrt(np.mean(q ** 2)) > 1e-3: why.append("not silent before the sound starts")
            line += f"{a['codec_name'] + ' ' + str(x.shape[1]) + 'ch ' + str(r):>15}{length:>7.2f}{worst:>9.2f}{max(noise):>9.1f}{max(sync[:m], key=abs):>9.2f}{(f'{late:>9.2f}' if h and h[0].shape[1] == ch else '-'):>9}"
        bad += bool(why)
        print(line + ("  " + "; ".join(why) if why else "  ok") + (f"  [emulator: {remark}]" if remark else ""))
        if note: print(f"{'':6}{variant}: {note}")
    print(f"\n{len(rows)} exports, {bad} with problems")
    sys.exit(bad > 0)

if __name__ == "__main__": main(*sys.argv[1:3])
