#!/usr/bin/env python3
"""Makes the test clips for ExportTest: 10-bit video whose every frame carries its number, with known sound in the
ways cameras store PCM. Usage: make_clips.py OUT_DIR   (needs ffmpeg with libx265 and an AV1 encoder, and numpy)"""
import subprocess, sys
from pathlib import Path
import numpy as np

W, H, FPS, SECS = 384, 288, 25, 3.0
CLIPS = {  # name: (container, codec, rate, channels, sound starts at, sound ends at, hdr)
    "s16_stereo": ("mov", "pcm_s16le", 48000, 2, 0.0, SECS, False),
    "s16be_441": ("mov", "pcm_s16be", 44100, 2, 0.0, SECS, False),
    "s24_stereo": ("mov", "pcm_s24le", 48000, 2, 0.0, SECS, False),
    "s24_mono_441": ("mov", "pcm_s24be", 44100, 1, 0.0, SECS, False),
    "s24_ipcm": ("mp4", "pcm_s24be", 48000, 2, 0.0, SECS, False),
    "s24_4ch": ("mp4", "pcm_s24be", 48000, 4, 0.0, SECS, False),
    "s16_6ch": ("mov", "pcm_s16le", 48000, 6, 0.0, SECS, False),
    "f32_stereo": ("mov", "pcm_f32le", 48000, 2, 0.0, SECS, False),
    "s24_96k": ("mov", "pcm_s24le", 96000, 2, 0.0, SECS, False),
    "late": ("mov", "pcm_s24le", 48000, 2, 0.52, SECS, False),
    "short": ("mov", "pcm_s16le", 48000, 2, 0.0, 1.8, False),
    "hlg": ("mov", "pcm_s24le", 48000, 2, 0.0, SECS, True),
    "aac": ("mp4", "aac", 48000, 2, 0.0, SECS, False),
    "silent": ("mp4", None, 48000, 0, 0.0, 0.0, False),
}
FULL = (0, 0)
CASES = []   # name, clip, mode (10bit / 8bit / lossless), start ms, end ms (0 0 = whole clip)
def case(clip, mode, trim=FULL): CASES.append((f"{clip}-{mode}" + (f"-{trim[0]}-{trim[1]}" if trim != FULL else ""), clip, mode, *trim))
for c in CLIPS: case(c, "10bit")
for c in ("s24_stereo", "s24_mono_441", "late", "short", "s24_96k"): case(c, "10bit", (700, 2200))
case("late", "10bit", (100, 400)); case("short", "10bit", (2000, 2800))          # parts without any sound
for c in ("s16_stereo", "s24_stereo", "s24_4ch", "s24_ipcm", "f32_stereo", "late", "short", "aac", "silent"): case(c, "8bit")
for c in ("s24_stereo", "late", "aac"): case(c, "8bit", (700, 2200))
case("late", "8bit", (100, 400))
for c in ("s16_stereo", "s24_stereo", "s24_mono_441", "s24_4ch", "f32_stereo", "late", "short", "hlg", "aac"): case(c, "lossless", (700, 2200))
case("s24_stereo", "lossless")

def sound(rate, ch, secs=SECS):
    """Noise below 8 kHz, different on every channel, each 2 dB quieter than the last; the first at -20 dBFS."""
    n = int(rate * secs); out = np.empty((n, ch))
    for c in range(ch):
        s = np.fft.rfft(np.random.default_rng(100 + c).standard_normal(n)); s[np.fft.rfftfreq(n, 1 / rate) > 8000] = 0
        x = np.fft.irfft(s, n); out[:, c] = x / np.sqrt(np.mean(x ** 2)) * 10 ** (-(20 + 2 * c) / 20)
    return out

def frames():
    """Top quarter: the frame's number as 8 dark/light blocks. Below: a ramp of 81 neighbouring 10-bit levels."""
    ramp = np.linspace(400, 480.99, W).astype(np.uint16)
    for i in range(int(FPS * SECS)):
        y = np.tile(ramp, (H, 1))
        for b in range(8): y[:H // 4, b * W // 8:(b + 1) * W // 8] = 800 if i >> b & 1 else 150
        yield y.tobytes() + np.full((H // 2, W), 512, np.uint16).tobytes()

def main(out):
    out = Path(out); out.mkdir(parents=True, exist_ok=True)
    run = lambda *a, **k: subprocess.run(["ffmpeg", "-v", "error", "-y", *map(str, a)], check=True, **k)
    raw = b"".join(frames())
    for hdr in (False, True):
        tags = ("bt2020", "arib-std-b67", "bt2020nc") if hdr else ("bt709", "bt709", "bt709")
        col = ["-color_primaries", tags[0], "-color_trc", tags[1], "-colorspace", tags[2], "-color_range", "tv"]
        src = ["-f", "rawvideo", "-pix_fmt", "yuv420p10le", "-s", f"{W}x{H}", "-r", FPS, "-i", "-"]
        x = f"keyint=12:min-keyint=12:scenecut=0:log-level=error:colorprim={tags[0]}:transfer={tags[1]}:colormatrix={tags[2]}"
        run(*src, "-c:v", "libx265", "-preset", "fast", "-crf", 12, "-x265-params", x, "-tag:v", "hvc1", *col, out / f"v_hevc_{hdr}.mp4", input=raw)
        # 8-bit: what cameras record beside PCM in H.264, and all that the oldest emulators can decode.
        run(*src, "-c:v", "libx264", "-pix_fmt", "yuv420p", "-crf", 12, "-g", 12, *col, out / f"v_avc_{hdr}.mp4", input=raw)
        run(*src, "-c:v", "libaom-av1", "-cpu-used", 8, "-crf", 18, "-b:v", 0, "-g", 12, *col, out / f"v_av1_{hdr}.mp4", input=raw)
    for name, (ext, codec, rate, ch, start, end, hdr) in CLIPS.items():
        for v in ("hevc", "avc", "av1"):
            a = []
            if codec:
                s = sound(rate, ch)[int(start * rate):int(end * rate)].astype("<f4")
                (out / "a.raw").write_bytes(s.tobytes())
                a = [*(["-itsoffset", start] if start else []), "-f", "f32le", "-ar", rate, "-ac", ch, "-i", out / "a.raw", "-map", "0:v", "-map", "1:a", "-c:a", codec]
                if codec == "aac": a += ["-b:a", "256k"]
            f = out / f"{name}.{v}.{'mp4' if v == 'av1' else ext}"   # MOV files can't hold AV1, so there PCM is stored the MP4 way
            run("-i", out / f"v_{v}_{hdr}.mp4", *a, "-c:v", "copy", "-movflags", "+write_colr", *(["-tag:v", "hvc1"] if v == "hevc" else []), f)
            if codec and "s24" in codec and f.suffix == ".mp4":   # ffmpeg 6 labels 24-bit ipcm as 32-bit; cameras write 24
                d = bytearray(f.read_bytes()); i = d.find(b"pcmC"); d[i + 9] = 24; f.write_bytes(d)
    for f in [out / "a.raw", *out.glob("v_*.mp4")]: f.unlink()
    (out / "cases.tsv").write_text("".join("\t".join(map(str, c)) + "\n" for c in CASES))
    print(f"{len(CLIPS)} clips, {len(CASES)} exports to make")

if __name__ == "__main__": main(sys.argv[1])
