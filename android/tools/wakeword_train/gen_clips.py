"""
Step 1: synthetic speech for the "Hey Sofia" wake word.

Positives: "Hey Sofia" (and the same-sounding "Hey Sophia", plus the bare name) spoken by
every English neural voice Microsoft Edge offers, at several rates and pitches.
Negatives: look-alike phrases ("hey sofa", "hey Sophie", "hey Sonia", ...) and everyday
sentences in the same voices, plus "hey jarvis" (she must not answer to him).
Held-out: the Windows SAPI voices (Hazel, Zira, ...) are kept for validation only.

    python gen_clips.py <out_dir>
"""
import asyncio, os, random, sys, io
import numpy as np, soundfile as sf
from scipy.signal import resample_poly

OUT = sys.argv[1] if len(sys.argv) > 1 else "data"
random.seed(7)

POS = ["Hey Sofia", "Hey, Sofia.", "Hey Sofia!", "Hey Sophia", "Sofia", "Sofia?", "hey sofia"]
NEG_ADV = ["Hey sofa", "Hey Sophie", "Hey Sonia", "Hey Sylvia", "Hey Sarah", "Hey Siri", "Hey Sophie, come here",
           "say so far", "so fear", "hey so", "a sofa", "Hey Jarvis", "hey Olivia", "hey Zoe", "Hey Sofie", "hey Sofi",
           "the sofa is here", "Sophia's cousin", "Sonia is late", "hey Nadia", "hey Sofya"]
NEG_SENT = ["Turn on the lights in the kitchen please.", "What is the weather like today?", "I will be home at seven.",
            "The meeting starts in ten minutes.", "Can you play some music?", "It is raining again this evening.",
            "Remind me to call my mother tomorrow.", "The battery is almost empty.", "Hello, how are you doing?",
            "Good morning everyone.", "Set a timer for twenty minutes.", "Where did I leave my keys?",
            "The train was delayed by half an hour.", "Let's order pizza tonight.", "This film is really boring.",
            "Please close the window, it's cold.", "He said he would be here soon.", "Happy birthday to you!",
            "The quick brown fox jumps over the lazy dog.", "My phone needs charging.", "Do you want tea or coffee?",
            "Sophia is coming over later.", "I love this song so much.", "Stop. Wait. Go back.", "What time is it?",
            "Open the door for me.", "Thank you very much.", "See you tomorrow morning.", "The soup is too salty.",
            "She finished the report yesterday.", "Hey, did you see that?", "Hey there, welcome back.", "Hey hey hey.",
            "So fine, so far, so good.", "Sofia Vergara is an actress.", "Nice to meet you, Sophie."]

RATES = ["-12%", "+18%"]
PITCH = ["-25Hz", "+0Hz", "+30Hz"]


def to_wav16k(mp3_bytes: bytes) -> np.ndarray:
    x, sr = sf.read(io.BytesIO(mp3_bytes), dtype="float32")
    if x.ndim > 1: x = x.mean(axis=1)
    if sr != 16000:
        from math import gcd
        g = gcd(16000, sr); x = resample_poly(x, 16000 // g, sr // g)
    return x.astype(np.float32)


async def synth(tts, text, voice, rate, pitch):
    import edge_tts
    c = edge_tts.Communicate(text, voice, rate=rate, pitch=pitch)
    buf = bytearray()
    async for chunk in c.stream():
        if chunk["type"] == "audio": buf.extend(chunk["data"])
    return bytes(buf)


async def main():
    import edge_tts
    voices = [v["ShortName"] for v in await edge_tts.list_voices() if v["Locale"].startswith("en-")]
    random.shuffle(voices)
    print(len(voices), "edge voices", flush=True)
    os.makedirs(f"{OUT}/pos", exist_ok=True); os.makedirs(f"{OUT}/neg", exist_ok=True)
    jobs = []
    for v in voices:
        for p in POS:
            for r in RATES:
                jobs.append(("pos", p, v, r, random.choice(PITCH)))
        for p in random.sample(NEG_ADV, 6):
            jobs.append(("neg", p, v, random.choice(RATES), random.choice(PITCH)))
        for p in random.sample(NEG_SENT, 5):
            jobs.append(("neg", p, v, random.choice(RATES), "+0Hz"))
    print(len(jobs), "clips to synthesise", flush=True)
    sem = asyncio.Semaphore(14)
    done = 0

    async def one(i, kind, text, voice, rate, pitch):
        nonlocal done
        path = f"{OUT}/{kind}/{i:05d}_{voice}.wav"
        if os.path.exists(path): done += 1; return
        async with sem:
            for attempt in range(3):
                try:
                    mp3 = await synth(None, text, voice, rate, pitch)
                    if len(mp3) < 500: raise RuntimeError("empty")
                    x = to_wav16k(mp3)
                    sf.write(path, x, 16000, subtype="PCM_16")
                    with open(path + ".txt", "w", encoding="utf-8") as f: f.write(text)
                    break
                except Exception as e:
                    if attempt == 2: print("failed", voice, text, e)
                    await asyncio.sleep(1.5)
        done += 1
        if done % 100 == 0: print("...", done, "/", len(jobs), flush=True)

    await asyncio.gather(*(one(i, *j) for i, j in enumerate(jobs)))
    print("edge done")

    # Held-out validation voices: Windows SAPI
    try:
        import win32com.client
        sp = win32com.client.Dispatch("SAPI.SpVoice"); vs = sp.GetVoices()
        os.makedirs(f"{OUT}/val_pos", exist_ok=True); os.makedirs(f"{OUT}/val_neg", exist_ok=True)
        for i in range(vs.Count):
            v = vs.Item(i); name = v.GetDescription().split()[1]
            for kind, phrases in (("val_pos", ["Hey Sofia", "Hey Sofia, what's the weather?", "Sofia"]),
                                  ("val_neg", ["Hey Sophie", "Hey sofa", "Hey Jarvis", "What time is it?", "The sofa is comfortable", "Hey Sonia"])):
                for j, text in enumerate(phrases):
                    fs = win32com.client.Dispatch("SAPI.SpFileStream"); fmt = win32com.client.Dispatch("SAPI.SpAudioFormat"); fmt.Type = 18
                    fs.Format = fmt; path = f"{OUT}/{kind}/{name}_{j}.wav"; fs.Open(path, 3)
                    sp.Voice = v; sp.AudioOutputStream = fs; sp.Rate = random.choice([-2, 0, 2]); sp.Speak(text); fs.Close()
        print("sapi done")
    except Exception as e:
        print("sapi skipped:", e)


if __name__ == "__main__":
    asyncio.run(main())
