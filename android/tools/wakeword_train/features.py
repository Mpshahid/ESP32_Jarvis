"""
Step 2: turn clips into the exact features the app's streaming detector sees.

The app feeds 80 ms chunks (1280 samples + 480 context) to melspectrogram.onnx, keeps the last
76 mel frames for embedding_model.onnx, and classifies the last 16 embeddings (1.28 s).
Here we run the same pipeline over each clip (with augmentation) and collect:
  - positive windows: the ones that end within ~0.4 s after the phrase finishes
  - negative windows: every window of negative clips, and openWakeWord's validation set

    python features.py <data_dir>   -> writes <data_dir>/features.npz
"""
import glob, os, sys, random
import numpy as np, soundfile as sf
from scipy.signal import resample_poly, fftconvolve
import onnxruntime as ort

DATA = sys.argv[1] if len(sys.argv) > 1 else "data"
MODELS = os.path.join(os.path.dirname(os.path.abspath(__file__)), "../../app/src/main/assets/wakeword")
CHUNK, CTX = 1280, 480
rng = np.random.default_rng(3)

opts = ort.SessionOptions(); opts.intra_op_num_threads = 1
mel = ort.InferenceSession(f"{MODELS}/melspectrogram.onnx", opts, providers=["CPUExecutionProvider"])
emb = ort.InferenceSession(f"{MODELS}/embedding_model.onnx", opts, providers=["CPUExecutionProvider"])


def embeddings(pcm_f32: np.ndarray) -> np.ndarray:
    """Streaming-equivalent embedding sequence, one 96-vector per 80 ms chunk."""
    pcm = np.concatenate([np.zeros(16000, np.float32), pcm_f32, np.zeros(8000, np.float32)])
    pcm = np.clip(pcm * 32767, -32768, 32767).astype(np.int16).astype(np.float32)
    n = (len(pcm) - CTX) // CHUNK
    mel_buf = np.ones((76, 32), np.float32)
    out = []
    for i in range(n):
        seg = pcm[i * CHUNK: i * CHUNK + CHUNK + CTX]
        m = mel.run(None, {"input": seg[None, :]})[0]
        frames = np.squeeze(m) / 10.0 + 2.0            # (8, 32)
        mel_buf = np.vstack([mel_buf, frames])[-76:]
        e = emb.run(None, {"input_1": mel_buf[None, :, :, None]})[0].reshape(96)
        out.append(e)
    return np.array(out, np.float32)                    # (n, 96)


def speech_end_chunk(pcm: np.ndarray) -> int:
    """Index of the chunk (in the padded stream) where the speech ends."""
    # 20 ms frame RMS, thresholded against both the loudest frame and the noise floor, so real
    # room recordings (noise ~3-4 % of peak) end where the voice ends, not at the clip end.
    n = len(pcm) // 320
    rms = np.sqrt((pcm[: n * 320].reshape(n, 320) ** 2).mean(axis=1))
    thr = max(rms.max() * 0.08, float(np.median(rms)) * 2.5, 1e-3)
    idx = np.where(rms > thr)[0]
    end = (idx[-1] + 1) * 320 if len(idx) else len(pcm)
    return (16000 + end - CTX) // CHUNK


def augment(x: np.ndarray) -> np.ndarray:
    y = x.copy()
    if rng.random() < 0.6:                                 # speed
        f = rng.uniform(0.82, 1.22); n = int(len(y) / f)
        y = resample_poly(y, n, len(y)).astype(np.float32) if n > 100 else y
    if rng.random() < 0.5:                                 # light reverb
        t = np.arange(0, int(16000 * rng.uniform(0.08, 0.35))) / 16000
        rir = rng.standard_normal(len(t)).astype(np.float32) * np.exp(-t / rng.uniform(0.02, 0.09))
        rir[0] = 1.0; rir /= np.abs(rir).sum() / 1.5
        y = fftconvolve(y, rir)[: len(y)].astype(np.float32)
    if rng.random() < 0.7:                                 # background noise (white/brown/babble-ish)
        kind = rng.integers(3)
        noise = rng.standard_normal(len(y)).astype(np.float32)
        if kind == 1: noise = np.cumsum(noise); noise -= noise.mean(); noise /= np.abs(noise).max() + 1e-6
        if kind == 2: noise = fftconvolve(noise, np.ones(40) / 40)[: len(y)]
        snr = rng.uniform(5, 25)
        ps = (y ** 2).mean() + 1e-9; pn = (noise ** 2).mean() + 1e-9
        y = y + noise * np.sqrt(ps / (pn * 10 ** (snr / 10)))
    y *= rng.uniform(0.25, 1.0) / (np.abs(y).max() + 1e-6)   # gain
    return y.astype(np.float32)


def windows(seq: np.ndarray):
    return [seq[i - 16: i] for i in range(16, len(seq) + 1)]


def load(path):
    x, sr = sf.read(path, dtype="float32")
    if x.ndim > 1: x = x.mean(axis=1)
    if sr != 16000:
        from math import gcd
        g = gcd(16000, sr); x = resample_poly(x, 16000 // g, sr // g).astype(np.float32)
    return x


def process_file(args):
    f, copies, positive, seed = args
    global rng
    rng = np.random.default_rng(seed)
    X, Y = [], []
    x = load(f)
    for c in range(copies):
        y = augment(x) if c > 0 else x
        seq = embeddings(y)
        if positive:
            end = speech_end_chunk(y)
            for i in range(16, len(seq) + 1):
                d = i - 1 - end
                if -1 <= d <= 5: X.append(seq[i - 16: i]); Y.append(1)
                elif d >= 12 or i - 1 < end - 10: X.append(seq[i - 16: i]); Y.append(0)
        else:
            for w in windows(seq): X.append(w); Y.append(0)
    return X, Y


def collect(kind, copies, positive):
    from multiprocessing import Pool
    files = sorted(glob.glob(f"{DATA}/{kind}/*.wav"))
    X, Y = [], []
    if not files: return np.zeros((0, 16, 96), np.float32), np.zeros(0, np.int8)
    with Pool(min(12, os.cpu_count() or 4)) as pool:
        for k, (xs, ys) in enumerate(pool.imap_unordered(process_file, [(f, copies, positive, 1000 + i) for i, f in enumerate(files)], chunksize=4)):
            X += xs; Y += ys
            if k % 100 == 0: print(kind, k, "/", len(files), flush=True)
    return np.array(X, np.float32), np.array(Y, np.int8)


if __name__ == "__main__":
    Xp, Yp = collect("pos", copies=3, positive=True)
    Xn, Yn = collect("neg", copies=2, positive=False)
    # Real recordings from the tablet (few clips, so many augmented copies each).
    Xpr, Ypr = collect("pos_real", copies=30, positive=True)
    Xnr, Ynr = collect("neg_real", copies=6, positive=False)
    if len(Xpr): Xp, Yp = np.concatenate([Xp, Xpr]), np.concatenate([Yp, Ypr])
    if len(Xnr): Xn, Yn = np.concatenate([Xn, Xnr]), np.concatenate([Yn, Ynr])
    print("real: pos windows", int(Ypr.sum()) if len(Ypr) else 0, "neg windows", len(Ynr))
    Xvp, Yvp = collect("val_pos", copies=1, positive=True)
    Xvn, Yvn = collect("val_neg", copies=1, positive=False)
    print("pos windows", int(Yp.sum()), "neg from pos clips", int((Yp == 0).sum()), "neg windows", len(Yn), "val", len(Yvp), len(Yvn))
    np.savez_compressed(f"{DATA}/features.npz", Xp=Xp, Yp=Yp, Xn=Xn, Yn=Yn, Xvp=Xvp, Yvp=Yvp, Xvn=Xvn, Yvn=Yvn,
                        n_real_pos=len(Xpr), n_real_neg=len(Xnr))
    print("saved")
