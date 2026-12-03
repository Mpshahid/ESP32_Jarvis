"""
Check a trained model the way the app uses it (WakeWord.kt: auto-gain, N chunks in a row above the
threshold; 0.35 normally, 0.5 while Sofia is speaking) on synthetic and real clips.

    python validate.py <work_dir> <model.onnx> [more models...]

<work_dir> holds data/val_pos, data/val_neg (held-out SAPI voices), long_neg.wav, and the real
recordings: real/ + real_name/ (owner, quiet room), cmp/cmp_aec_* (owner over her voice),
alone/cmp_aec_* (she talks alone), val_real/ (held-out owner clips).
"""
import glob, os, sys, wave
import numpy as np
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
from wakeword_reference import WakeWord, CHUNK

D = sys.argv[1]
PATIENCE = 3


def read(path, pad=True):
    w = wave.open(path); x = np.frombuffer(w.readframes(w.getnframes()), np.int16)
    if w.getnchannels() > 1: x = x.reshape(-1, w.getnchannels())[:, 0]
    return np.concatenate([np.zeros(32000, np.int16), x, np.zeros(16000, np.int16)]) if pad else x.copy()


def scores(det, pcm):
    det.reset(); env = 0.0; out = []
    for i in range(0, len(pcm) - CHUNK + 1, CHUNK):
        c = pcm[i:i + CHUNK].astype(np.float32)
        env = max(float(np.abs(c).max()), env * 0.94)
        if env >= 150:
            g = min(16.0, max(1.0, 16000.0 / env))
            if g > 1.05: c = np.clip(c * g, -32768, 32767)
        out.append(det.process(c.astype(np.int16)))
    return np.array(out)


def triggers(s, thr):
    run = n = 0
    for v in s:
        run = run + 1 if v > thr else 0
        if run == PATIENCE: n += 1
    return n


def files(pattern): return sorted(glob.glob(os.path.join(D, pattern)))


SETS = [  # name, files, what a good model does
    ("other voices 'Hey Sofia' (clips)", [f for f in files("data/val_pos/*.wav") if not f.endswith("_2.wav")], "fires on each"),
    ("other voices 'Sofia' alone (clips)", files("data/val_pos/*_2.wav"), "fires on each"),
    ("look-alikes: Hey Sophie, sofa... (clips)", files("data/val_neg/*.wav"), "never fires"),
    ("owner 'Hey Sofia', quiet room", files("real/wake_1795126250.wav"), "11 said"),
    ("owner 'Sofia' alone, quiet room", files("real_name/*.wav"), "6 said"),
    ("owner over her voice, test 1", files("cmp/cmp_aec_1795129265.wav"), "about 10 said"),
    ("owner over her voice, test 2", files("cmp/cmp_aec_1795129604.wav"), "about 10 said"),
    ("she talks alone, part 1 (trained on)", files("alone/cmp_aec_1795129656.wav"), "never fires"),
    ("she talks alone, part 2 (held out)", files("alone/cmp_aec_1795129699.wav"), "never fires"),
    ("4 min of other speech", files("long_neg.wav"), "never fires"),
]
for model in sys.argv[2:]:
    det = WakeWord(model)
    print("==", os.path.basename(model))
    for name, fs, want in SETS:
        if not fs: continue
        clips = len(fs) > 1
        res = [scores(det, read(f, pad=clips)) for f in fs]
        if clips:
            a = sum(triggers(s, 0.35) > 0 for s in res); b = sum(triggers(s, 0.5) > 0 for s in res)
            print(f"  {name:42s} fired on {a}/{len(fs)} at 0.35, {b}/{len(fs)} at 0.5   ({want})")
        else:
            print(f"  {name:42s} {triggers(res[0], 0.35)} triggers at 0.35, {triggers(res[0], 0.5)} at 0.5   ({want})")
