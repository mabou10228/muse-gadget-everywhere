"""Edge TTS synthesis via the official `edge-tts` package.

Called from the native side (NativeMedia) on a worker thread. Writes an
MP3 of the text in the requested voice (default ja-JP-NanamiNeural) to
out_path and returns a JSON summary. Any failure raises, and the native
side falls back to the Android TTS engine for that utterance.
"""
from __future__ import annotations

import asyncio
import json
import os

DEFAULT_VOICE = "ja-JP-NanamiNeural"


def warmup() -> str:
    """Import the package early so the first real synthesis is not paying
    the cold import cost inside the conversation's response latency."""
    import edge_tts  # noqa: F401
    return "ok"


DEFAULT_RATE = "+12%"


def synthesize(text: str, voice: str, out_path: str, rate: str = DEFAULT_RATE) -> str:
    import edge_tts

    async def run() -> int:
        audio = bytearray()
        communicate = edge_tts.Communicate(text, voice or DEFAULT_VOICE, rate=rate)
        async for chunk in communicate.stream():
            if chunk.get("type") == "audio":
                audio.extend(chunk["data"])
        if not audio:
            raise RuntimeError("edge tts returned no audio")
        parent = os.path.dirname(out_path)
        if parent:
            os.makedirs(parent, exist_ok=True)
        with open(out_path, "wb") as fh:
            fh.write(audio)
        return len(audio)

    size = asyncio.run(run())
    return json.dumps({"ok": True, "bytes": size, "voice": voice or DEFAULT_VOICE})
