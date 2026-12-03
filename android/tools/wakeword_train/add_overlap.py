"""
Training clips from "interrupt" recordings: the tablet microphone while Sofia herself is talking
(`adb shell am start -n com.jarvis.tab/.MainActivity --ei record_compare 36`, files/cmp_aec_*.wav).

The owner's voice is the loud bursts over her (quieter, echo-reduced) speech. Each burst is checked
with Whisper on its own; bursts that say "(hey) Sofia" become positives (with her voice still under
and before them, as the detector will hear it), everything else becomes 2 s negatives.

    python add_overlap.py <data_dir> <cmp_aec.wav> [...]            wake words spoken over her
    python add_overlap.py <data_dir> --trust <cmp_aec.wav> [...]    same, for a controlled test where the owner said
                                                                    nothing but the wake words: every loud burst counts
                                                                    (Whisper cannot read a 0.4 s word over other speech)
    python add_overlap.py <data_dir> --neg-only <cmp_aec.wav> [...]  she talks alone (must never trigger)
"""
import os, re, sys, wave
import numpy as np
from faster_whisper import WhisperModel

args = sys.argv[1:]
DATA = args.pop(0)
NEG_ONLY = "--neg-only" in args
TRUST = "--trust" in args
# --min-peak N: with --trust, keep only bursts whose loudest 100 ms exceeds N (raw sample units). Set it above
# the loudest her own voice gets in a she-talks-alone recording, so her speech is never labelled as the wake word.
MIN_PEAK = float(args[args.index("--min-peak") + 1]) if "--min-peak" in args else 0.0
if "--min-peak" in args: del args[args.index("--min-peak"): args.index("--min-peak") + 2]
files = [a for a in args if not a.startswith("--")]
os.makedirs(f"{DATA}/pos_real", exist_ok=True); os.makedirs(f"{DATA}/neg_real", exist_ok=True)
asr = WhisperModel("small", device="cpu", compute_type="int8")
# what Whisper makes of a short, overlapped "Sofia": Sofia / Sophia / Sofya / "so few" / "D so few"...
NAME = re.compile(r"(sofi|sophi|sofy|sufi|safi|so few|so far|so fi|so fe|sophie|sofa)", re.I)
FR = 320


def save(path, pcm):
    with wave.open(path, "wb") as o:
        o.setnchannels(1); o.setsampwidth(2); o.setframerate(16000); o.writeframes(np.clip(pcm, -32768, 32767).astype(np.int16).tobytes())


def loud_bursts(x):
    n = len(x) // FR
    rms = np.sqrt((x[: n * FR].reshape(n, FR) ** 2).mean(axis=1))
    rms = np.convolve(rms, np.ones(5) / 5, mode="same")                 # 100 ms smoothing
    active = rms[rms > 20]
    thr = max(float(np.median(active)) * 1.9, float(rms.max()) * 0.3) if len(active) else 1e9
    hot = rms > thr
    out, i = [], 0
    while i < n:
        if hot[i]:
            j = i
            while j < n and (hot[j] or hot[j: j + 12].any()): j += 1    # bridge gaps up to 0.24 s
            if 0.2 <= (j - i) * 0.02 <= 1.5: out.append((i * 0.02, j * 0.02, float(rms[i:j].max())))
            i = j
        else: i += 1
    print("  loudest 100 ms: %.0f" % rms.max())
    return out, thr


npos = nneg = 0
for path in files:
    w = wave.open(path); pcm = np.frombuffer(w.readframes(w.getnframes()), np.int16).astype(np.float32)
    tag = "ovl_" + os.path.basename(path)[:-4].split("_")[-1]
    bursts, thr = loud_bursts(pcm)
    peak = max(float(np.percentile(np.abs(pcm), 99.95)), 1.0)
    x = pcm * (16000 / peak)                                            # ~0.5 full scale like the synthetic clips
    spans, other = [], []
    for a, b, pk in bursts:
        seg = np.clip(x[int(max(0, a - 0.15) * 16000): int((b + 0.25) * 16000)] / 32768, -1, 1)
        segs, _ = asr.transcribe(seg, language="en", beam_size=5, condition_on_previous_text=False, vad_filter=False)
        text = " ".join(s.text.strip() for s in segs)
        if TRUST and pk < MIN_PEAK: text = "(not loud enough to be sure it is the owner: left out)"
        (spans if ((TRUST and pk >= MIN_PEAK) or (not TRUST and NAME.search(text))) and not NEG_ONLY else other).append((a, b, text))
    for k, (a, b, _) in enumerate(spans):                               # 0.6 s of her voice before, cut right after the word
        save(f"{DATA}/pos_real/{tag}_{k}.wav", x[int(max(0, a - 0.6) * 16000): int(min(len(x) / 16000, b + 0.25) * 16000)]); npos += 1
    # She-talks-alone: a loud burst that sounds like the name is the owner forgetting to stay silent; skip it.
    avoid = spans + ([o for o in other if NAME.search(o[2])] if NEG_ONLY else other if TRUST else [])
    for start in range(0, len(x) - 32000, 16000):                       # 2 s windows, 1 s hop
        t0, t1 = start / 16000, start / 16000 + 2
        if all(t1 < a - 0.5 or t0 > b + 0.5 for a, b, _ in avoid):
            save(f"{DATA}/neg_real/{tag}_{start // 16000}.wav", x[start: start + 32000]); nneg += 1
    print(f"{tag}: threshold {thr:.0f}, {len(spans)} wake utterances: " + ", ".join("%.1f-%.1fs '%s'" % s for s in spans))
    if other: print("   other loud bursts:", [(round(a, 1), round(b, 1), t) for a, b, t in other])
print("positives:", npos, "negatives:", nneg)
