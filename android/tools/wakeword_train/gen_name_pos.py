"""Extra positives for the bare name: "Sofia" alone must wake her too (not only "Hey Sofia").
Also removes the negatives that contradict that ("say Sofia", "Sofia's" - the name followed by a pause).

    python gen_name_pos.py <data_dir>
"""
import asyncio, glob, os, random, sys
import soundfile as sf
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from gen_clips import PITCH, synth, to_wav16k

OUT = sys.argv[1] if len(sys.argv) > 1 else "data"
random.seed(23)
NAME = ["Sofia", "Sofia?", "Sofia!", "Sofia.", "Sophia", "Sofia...", "So-fia"]
RATES = ["-12%", "+0%", "+18%"]
CONFLICT = {"say sofia", "sofia's", "sofia", "sophia"}


async def main():
    import edge_tts
    removed = 0
    for t in glob.glob(f"{OUT}/neg/*.txt"):
        if open(t, encoding="utf-8").read().strip().lower().rstrip(".!?") in CONFLICT:
            os.remove(t); os.remove(t[:-4]); removed += 1
    print("removed", removed, "conflicting negatives", flush=True)
    voices = [v["ShortName"] for v in await edge_tts.list_voices() if v["Locale"].startswith("en-")]
    jobs = [(v, p, r) for v in voices for p in NAME for r in random.sample(RATES, 2)]
    print(len(jobs), "name clips", flush=True)
    sem = asyncio.Semaphore(14); done = 0

    async def one(i, voice, text, rate):
        nonlocal done
        path = f"{OUT}/pos/name{i:05d}_{voice}.wav"
        if not os.path.exists(path):
            async with sem:
                for attempt in range(3):
                    try:
                        mp3 = await synth(None, text, voice, rate, random.choice(PITCH))
                        if len(mp3) < 500: raise RuntimeError("empty")
                        sf.write(path, to_wav16k(mp3), 16000, subtype="PCM_16")
                        open(path + ".txt", "w", encoding="utf-8").write(text)
                        break
                    except Exception as e:
                        if attempt == 2: print("failed", voice, text, e, flush=True)
                        await asyncio.sleep(1.5)
        done += 1
        if done % 100 == 0: print("...", done, "/", len(jobs), flush=True)

    await asyncio.gather(*(one(i, *j) for i, j in enumerate(jobs)))
    print("name positives done", flush=True)


asyncio.run(main())
