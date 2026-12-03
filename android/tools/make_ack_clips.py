"""
Sofia's wake acknowledgements ("Hmm?", "Yes?"...) as short clips from a neural voice, because the
tablet's built-in TTS reads interjections stiffly. Output: app/src/main/assets/ack/*.wav (24 kHz mono),
silence trimmed and level-matched. Not used at the moment: the owner preferred one consistent (built-in) voice,
so MainActivity.acknowledge() speaks them with the tablet TTS. Kept in case the recorded clips are wanted again.

    python make_ack_clips.py [voice]        (default en-GB-SoniaNeural; needs `pip install edge-tts soundfile`)
"""
import asyncio, io, os, sys
import numpy as np, soundfile as sf

VOICE = sys.argv[1] if len(sys.argv) > 1 else "en-GB-SoniaNeural"
OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "../app/src/main/assets/ack")
# file name -> (text sent to the voice, rate, pitch)
CLIPS = {
    "hmm": ("Hmm?", "+0%", "+0Hz"),
    "yes": ("Yes?", "+0%", "+2Hz"),
    "uh_huh": ("Uh-huh?", "+0%", "+0Hz"),
    "yeah": ("Yeah?", "+0%", "+2Hz"),
    "im_here": ("I'm here.", "+5%", "+0Hz"),
    "tell_me": ("Tell me.", "+5%", "+0Hz"),
    "go_on": ("Go on.", "+0%", "+0Hz"),
}


async def synth(text, rate, pitch):
    import edge_tts
    buf = bytearray()
    async for chunk in edge_tts.Communicate(text, VOICE, rate=rate, pitch=pitch).stream():
        if chunk["type"] == "audio": buf.extend(chunk["data"])
    return bytes(buf)


async def main():
    os.makedirs(OUT, exist_ok=True)
    for name, (text, rate, pitch) in CLIPS.items():
        x, sr = sf.read(io.BytesIO(await synth(text, rate, pitch)), dtype="float32")
        if x.ndim > 1: x = x.mean(axis=1)
        env = np.abs(x); hot = np.where(env > env.max() * 0.03)[0]
        a, b = max(0, hot[0] - int(0.03 * sr)), min(len(x), hot[-1] + int(0.08 * sr))   # trim the silence
        x = x[a:b] * (0.7 / env.max())
        fade = int(0.01 * sr); x[:fade] *= np.linspace(0, 1, fade); x[-fade:] *= np.linspace(1, 0, fade)
        sf.write(f"{OUT}/{name}.wav", x, sr, subtype="PCM_16")
        print(f"{name}.wav  '{text}'  {len(x) / sr:.2f}s  {sr} Hz")


asyncio.run(main())
