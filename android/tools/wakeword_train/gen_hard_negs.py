"""Extra hard negatives: every look-alike phrase in every Edge voice (gen_clips only sampled a few per voice).
    python gen_hard_negs.py <out_dir>
"""
import asyncio, os, random, sys
import soundfile as sf
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from gen_clips import NEG_ADV, RATES, PITCH, synth, to_wav16k

OUT = sys.argv[1] if len(sys.argv) > 1 else "data"
random.seed(11)
EXTRA = ["Hey Sophie!", "Hey, Sonia?", "hey sofa", "Hey Sylvie", "Hey Sophia's mum", "hey Sofie, hey",
         "say Sofia", "Sofia's", "hey Seville", "hey so fierce", "Hey Sophie, hey Sophie"]


async def main():
    import edge_tts
    voices = [v["ShortName"] for v in await edge_tts.list_voices() if v["Locale"].startswith("en-")]
    os.makedirs(f"{OUT}/neg", exist_ok=True)
    jobs = [(v, p) for v in voices for p in NEG_ADV + EXTRA]
    print(len(jobs), "hard negatives", flush=True)
    sem = asyncio.Semaphore(14); done = 0

    async def one(i, voice, text):
        nonlocal done
        path = f"{OUT}/neg/hard{i:05d}_{voice}.wav"
        if not os.path.exists(path):
            async with sem:
                for attempt in range(3):
                    try:
                        mp3 = await synth(None, text, voice, random.choice(RATES + ["+0%"]), random.choice(PITCH))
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
    print("hard negs done", flush=True)


asyncio.run(main())
