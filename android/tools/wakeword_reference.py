"""
Reference streaming "hey jarvis" detector (openWakeWord pipeline), used to
check the Android port (WakeWord.kt) step by step.

    python wakeword_reference.py [wav files...]
"""

import sys
import wave
from pathlib import Path

import numpy as np
import onnxruntime as ort

MODELS = Path(__file__).resolve().parents[1] / "app/src/main/assets/wakeword"
CHUNK = 1280            # 80 ms at 16 kHz
MEL_CONTEXT = 480       # 3 extra hops so each chunk yields exactly 8 mel frames


class WakeWord:
    def __init__(self, model=None):
        opts = ["CPUExecutionProvider"]
        self.mel = ort.InferenceSession(str(MODELS / "melspectrogram.onnx"), providers=opts)
        self.emb = ort.InferenceSession(str(MODELS / "embedding_model.onnx"), providers=opts)
        self.ww = ort.InferenceSession(str(model or MODELS / "hey_jarvis_v0.1.onnx"), providers=opts)
        self.ww_in = self.ww.get_inputs()[0].name
        self.reset()

    def reset(self):
        self.audio = np.zeros(0, np.int16)
        self.mel_buf = np.ones((76, 32), np.float32)
        self.feat_buf = np.zeros((16, 96), np.float32)
        self.chunks = 0

    def _mel(self, samples: np.ndarray) -> np.ndarray:
        out = self.mel.run(None, {"input": samples.astype(np.float32)[None, :]})[0]
        return np.squeeze(out) / 10.0 + 2.0          # (frames, 32)

    def process(self, chunk: np.ndarray) -> float:
        """Feed exactly 1280 int16 samples, get the wake score (0..1)."""
        self.audio = np.concatenate([self.audio, chunk])[-(CHUNK + MEL_CONTEXT):]
        if len(self.audio) < CHUNK + MEL_CONTEXT:
            self.chunks += 1
            return 0.0
        self.mel_buf = np.vstack([self.mel_buf, self._mel(self.audio)])[-120:]
        window = self.mel_buf[-76:][None, :, :, None].astype(np.float32)
        emb = self.emb.run(None, {"input_1": window})[0].reshape(96)
        self.feat_buf = np.vstack([self.feat_buf, emb])[-16:]
        self.chunks += 1
        if self.chunks < 16:                          # warm-up: score only once 16 real embeddings are buffered
            return 0.0
        return float(self.ww.run(None, {self.ww_in: self.feat_buf[None].astype(np.float32)})[0][0][0])


def score_file(det: WakeWord, path: str, threshold=0.5):
    """Returns (best score, longest run of consecutive chunks above threshold) like the app's detector."""
    w = wave.open(path)
    assert w.getframerate() == 16000 and w.getnchannels() == 1
    pcm = np.frombuffer(w.readframes(w.getnframes()), np.int16)
    pad = np.zeros(16000, np.int16)
    pcm = np.concatenate([pad, pcm, pad])
    det.reset()
    best, run, best_run = 0.0, 0, 0
    for i in range(0, len(pcm) - CHUNK + 1, CHUNK):
        s = det.process(pcm[i:i + CHUNK])
        best = max(best, s)
        run = run + 1 if s > threshold else 0
        best_run = max(best_run, run)
    return best, best_run


if __name__ == "__main__":
    args = sys.argv[1:]
    model = None
    if args and args[0] == "--model":
        model = args[1]; args = args[2:]
    det = WakeWord(model)
    for f in args:
        best, run = score_file(det, f)
        print(f"{best:.3f}  run={run}  {Path(f).name}")
