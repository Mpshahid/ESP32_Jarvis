"""
Step 3: train the "Hey Sofia" classifier (same architecture as openWakeWord's hey_jarvis head:
Flatten -> 128 -> LayerNorm -> ReLU -> 128 -> LayerNorm -> ReLU -> 1 -> Sigmoid) and export ONNX
with the same input shape [1,16,96], so WakeWord.kt needs no change.

    python train.py <data_dir> <out.onnx>
"""
import sys, os, numpy as np, torch, torch.nn as nn

DATA = sys.argv[1] if len(sys.argv) > 1 else "data"
OUT = sys.argv[2] if len(sys.argv) > 2 else "hey_sofia.onnx"
torch.manual_seed(1); np.random.seed(1)

d = np.load(f"{DATA}/features.npz")
Xp, Yp, Xn, Yn = d["Xp"], d["Yp"], d["Xn"], d["Yn"]
val = np.load(f"{DATA}/validation_set_features.npy") if os.path.exists(f"{DATA}/validation_set_features.npy") else None
if val is not None:
    # The file is one long embedding sequence (~10 h of real speech/noise); cut it into 16-step windows.
    seq = np.asarray(val, np.float32)
    stride = 5
    starts = np.arange(0, len(seq) - 16, stride)
    val = np.stack([seq[s: s + 16] for s in starts])
    print("openwakeword validation negatives:", val.shape)
    rng = np.random.default_rng(0); idx = rng.permutation(len(val))
    val_train, val_hold = val[idx[: int(len(val) * 0.7)]], val[idx[int(len(val) * 0.7):]]
else:
    val_train = val_hold = np.zeros((0, 16, 96), np.float32)

X = np.concatenate([Xp, Xn, val_train]); Y = np.concatenate([Yp, Yn, np.zeros(len(val_train), np.int8)]).astype(np.float32)
# Sample weights: positives balanced against negatives; look-alike/speech negatives count triple
# (they are the ones that fool the model), real-audio negatives once.
n_real_pos = int(d["n_real_pos"]) if "n_real_pos" in d else 0
Wp = np.ones(len(Yp), np.float32)
REAL_W = float(sys.argv[3]) if len(sys.argv) > 3 else 1.5
Wp[len(Yp) - n_real_pos:] = REAL_W                               # the owner's real voice (few clips) counts extra
W = np.concatenate([Wp, np.full(len(Yn), 3.0), np.ones(len(val_train))]).astype(np.float32)
print("real positive windows:", int(Yp[len(Yp) - n_real_pos:].sum()) if n_real_pos else 0)
print("train windows:", len(X), "positives:", int(Y.sum()))


class Head(nn.Module):
    def __init__(self):
        super().__init__()
        self.net = nn.Sequential(nn.Flatten(), nn.Linear(1536, 128), nn.LayerNorm(128), nn.ReLU(),
                                 nn.Linear(128, 128), nn.LayerNorm(128), nn.ReLU(), nn.Linear(128, 1))
    def forward(self, x): return torch.sigmoid(self.net(x))


model = Head()
Xt, Yt, Wt = torch.tensor(X), torch.tensor(Y)[:, None], torch.tensor(W)[:, None]
pos_w = torch.tensor([(len(Y) - Y.sum()) / max(Y.sum(), 1) * 0.5])   # negatives are many; weight positives
opt = torch.optim.AdamW(model.parameters(), lr=2e-3, weight_decay=1e-3)
sched = torch.optim.lr_scheduler.OneCycleLR(opt, max_lr=3e-3, total_steps=60 * (len(X) // 512 + 1))
bce = nn.BCELoss(reduction="none")
for epoch in range(60):
    model.train(); perm = torch.randperm(len(X)); tot = 0
    for i in range(0, len(X), 512):
        b = perm[i: i + 512]; xb, yb = Xt[b], Yt[b]
        p = model(xb); loss = bce(p, yb); loss = (loss * torch.where(yb > 0.5, pos_w * Wt[b], Wt[b])).mean()
        opt.zero_grad(); loss.backward(); opt.step(); sched.step(); tot += loss.item() * len(b)
    if epoch % 10 == 9 or epoch == 59:
        model.eval()
        with torch.no_grad():
            pv = model(torch.tensor(d["Xvp"])).numpy().ravel(); yv = d["Yvp"]
            nv = model(torch.tensor(d["Xvn"])).numpy().ravel()
            hold = model(torch.tensor(val_hold)).numpy().ravel() if len(val_hold) else np.zeros(0)
        print(f"epoch {epoch+1} loss {tot/len(X):.4f} | held-out voices: pos windows>0.5 {np.mean(pv[yv==1]>0.5):.2f} "
              f"| look-alike false>0.5 {np.mean(nv>0.5):.4f} | real-audio false>0.5 {np.mean(hold>0.5) if len(hold) else -1:.5f} (n={len(hold)})")

model.eval()
torch.onnx.export(model, torch.zeros(1, 16, 96), OUT, input_names=["x"], output_names=["score"], opset_version=13, dynamo=False)
print("exported", OUT, os.path.getsize(OUT), "bytes")
