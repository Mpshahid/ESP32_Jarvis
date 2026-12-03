"""
Turn real recordings from the tablet (files/wake_*.wav, pulled with adb) into training clips:
  - each "Hey Sofia" utterance -> data/pos_real/
  - everything else (room noise, other speech) -> data/neg_real/ as 2 s windows
Voice bursts are found by energy; each burst is then transcribed on its own with Whisper and kept
as a positive only if it says "(hey) Sofia". (Transcribing the whole file at once makes Whisper
loop on a repeated phrase and invent timings.)
The real clips are few, so features.py augments them many times.

    python add_real.py <data_dir> <real_dir>
"""
import glob, os, re, sys, wave
import numpy as np
from faster_whisper import WhisperModel

DATA, REAL = sys.argv[1], sys.argv[2]
os.makedirs(f"{DATA}/pos_real", exist_ok=True); os.makedirs(f"{DATA}/neg_real", exist_ok=True)
asr = WhisperModel("small", device="cpu", compute_type="int8")
NAME = re.compile(r"\b(sofia|sophia|sofie|sophie|sofiya|sofya|sufia|safia)\b", re.I)
FR = 320                                                       # 20 ms frames


def save(path, pcm):
    with wave.open(path, "wb") as o:
        o.setnchannels(1); o.setsampwidth(2); o.setframerate(16000); o.writeframes(pcm.astype(np.int16).tobytes())


def bursts(x):
    """(start_s, end_s) of voiced stretches: frame RMS above the noise floor, gaps < 0.35 s merged."""
    n = len(x) // FR
    rms = np.sqrt((x[: n * FR].reshape(n, FR) ** 2).mean(axis=1))
    thr = max(float(np.median(rms)) * 2.5, rms.max() * 0.05)
    hot = rms > thr
    out, i = [], 0
    while i < n:
        if hot[i]:
            j = i
            while j < n and (hot[j] or hot[j: j + 18].any()): j += 1     # bridge gaps up to 0.36 s
            if (j - i) * 0.02 >= 0.25: out.append((i * 0.02, j * 0.02))
            i = j
        else: i += 1
    return out


npos = nneg = 0
for path in sorted(glob.glob(f"{REAL}/*.wav")):
    w = wave.open(path); pcm = np.frombuffer(w.readframes(w.getnframes()), np.int16).astype(np.float32)
    peak = max(float(np.percentile(np.abs(pcm), 99.95)), 1.0)   # robust peak: ignore single clicks
    x = np.clip(pcm * (16000 / peak), -32768, 32767)            # ~0.5 full scale like the synthetic clips
    tag = os.path.basename(path)[:-4]
    spans, other = [], []
    for a, b in bursts(x):
        seg = x[int(max(0, a - 0.3) * 16000): int((b + 0.3) * 16000)] / 32768
        segs, _ = asr.transcribe(seg, language="en", beam_size=5, condition_on_previous_text=False, vad_filter=False)
        text = " ".join(s.text.strip() for s in segs)
        if NAME.search(text) and b - a <= 2.0: spans.append((a, b, text))
        else: other.append((round(a, 1), text))
    for k, (a, b, _) in enumerate(spans):                       # 0.35 s of room before, 0.35 s after
        save(f"{DATA}/pos_real/{tag}_{k}.wav", x[int(max(0, a - 0.35) * 16000): int(min(len(x) / 16000, b + 0.35) * 16000)]); npos += 1
    for start in range(0, len(x) - 32000, 32000):               # 2 s negatives at least 0.8 s from any utterance
        t0, t1 = start / 16000, start / 16000 + 2
        if all(t1 < a - 0.8 or t0 > b + 0.8 for a, b, _ in spans):
            save(f"{DATA}/neg_real/{tag}_{start // 16000}.wav", x[start: start + 32000]); nneg += 1
    print(f"{tag}: {len(spans)} utterances: " + ", ".join("%.1f-%.1fs '%s'" % s for s in spans))
    if other: print("   other speech:", other)
print("real positives:", npos, "real negatives:", nneg)
