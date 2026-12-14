import base64
import os
import threading
import time
import uuid
from pathlib import Path

import soundfile as sf
import torch
from fastapi import FastAPI, HTTPException, Query
from fastapi.responses import JSONResponse, Response
from pydantic import BaseModel
from TTS.api import TTS

from aligner import WHISPER_MODEL, WhisperUnavailable, align, get_whisper, is_loaded, load_error

app = FastAPI()

# Get device
device = "cuda" if torch.cuda.is_available() else "cpu"

# Speaker reference clip, resolved from this module's directory (not the CWD).
REFERENCE_WAV = Path(__file__).resolve().parent / "ref.wav"

# Per-request scratch directory; the compose bind mount puts it on the host.
OUTPUT_DIR = Path(os.environ.get("OUTPUT_DIR", "/app/output/tmp"))
STALE_AFTER_SECONDS = 60 * 60

# XTTS and Whisper are both CPU-heavy and not documented as thread-safe, so a
# single process-wide permit serializes all inference. Handlers are plain `def`
# (Starlette runs them in its threadpool), which keeps `/health` responsive.
_inference_lock = threading.Semaphore(1)

# Initialize TTS. A failed load keeps the service (and `/health`) up and makes
# the synthesis endpoints answer 503 instead of crashing the container.
_tts = None
_tts_error = None
try:
    _tts = TTS("tts_models/multilingual/multi-dataset/xtts_v2").to(device)
except Exception as exc:
    _tts_error = f"XTTS failed to load on {device}: {exc}"
    print(_tts_error, flush=True)


def get_tts():
    if _tts is None:
        raise HTTPException(status_code=503, detail=_tts_error or "XTTS model not loaded")
    return _tts


def _health_body():
    """Model-state report and the HTTP status that matches it.

    The healthy body is unchanged from earlier releases (`npm run smoke` and
    `npm run deploy` grep it for "healthy"); when either model is unusable the
    same fields report "degraded" plus the reason.
    """
    xtts_loaded = _tts is not None
    whisper_loaded = is_loaded()
    if xtts_loaded and whisper_loaded:
        return {"status": "healthy", "device": device, "whisper": WHISPER_MODEL}, 200
    reasons = []
    if not xtts_loaded:
        reasons.append(_tts_error or "XTTS model not loaded")
    if not whisper_loaded:
        reasons.append(f"whisper unavailable: {load_error() or 'model not loaded'}")
    return {
        "status": "degraded",
        "device": device,
        "whisper": WHISPER_MODEL,
        "xtts_loaded": xtts_loaded,
        "whisper_loaded": whisper_loaded,
        "detail": "; ".join(reasons),
    }, 503


# Define request model
class TextInput(BaseModel):
    text: str


class SynthRequest(BaseModel):
    text: str
    language: str = "en"


def _ensure_output_dir():
    try:
        OUTPUT_DIR.mkdir(parents=True, exist_ok=True)
    except OSError as exc:
        print(f"output directory unavailable ({OUTPUT_DIR}): {exc}", flush=True)


def _sweep_stale_outputs():
    """Drop `*.wav` files left behind by a hard kill more than an hour ago."""
    cutoff = time.time() - STALE_AFTER_SECONDS
    try:
        candidates = list(OUTPUT_DIR.glob("*.wav"))
    except OSError as exc:
        print(f"could not scan {OUTPUT_DIR}: {exc}", flush=True)
        return
    for path in candidates:
        try:
            if path.stat().st_mtime < cutoff:
                path.unlink()
        except FileNotFoundError:
            continue
        except OSError as exc:
            print(f"could not remove stale {path.name}: {exc}", flush=True)


def _wav_duration(audio_path):
    try:
        return float(sf.info(str(audio_path)).duration)
    except Exception as exc:
        raise HTTPException(status_code=500, detail=f"duration failed: {exc}") from exc


def _synthesize(text, language="en"):
    """Synthesize one line and align it.

    Returns `(wav_bytes, duration_seconds, words)`. The temporary WAV is read
    into memory and unlinked before returning, whatever happens.
    """
    if not text or not text.strip():
        raise HTTPException(status_code=400, detail="text must not be empty")

    tts = get_tts()
    _ensure_output_dir()

    audio_path = OUTPUT_DIR / f"{uuid.uuid4().hex}.wav"
    try:
        with _inference_lock:
            try:
                tts.tts_to_file(
                    text=text,
                    speaker_wav=str(REFERENCE_WAV),
                    language=language or "en",
                    file_path=str(audio_path),
                )
            except Exception as exc:
                raise HTTPException(status_code=500, detail=f"synthesis failed: {exc}") from exc

            try:
                words = align(audio_path)
            except WhisperUnavailable as exc:
                raise HTTPException(status_code=503, detail=f"whisper unavailable: {exc}") from exc
            except Exception as exc:
                raise HTTPException(status_code=500, detail=f"transcription failed: {exc}") from exc

        if not audio_path.is_file():
            raise HTTPException(status_code=500, detail="synthesis failed: no audio file was produced")

        audio = audio_path.read_bytes()
        duration = _wav_duration(audio_path)
    finally:
        try:
            audio_path.unlink()
        except FileNotFoundError:
            pass
        except OSError as exc:
            print(f"could not remove {audio_path.name}: {exc}", flush=True)

    return audio, duration, words


@app.on_event("startup")
def warm_models():
    _ensure_output_dir()
    _sweep_stale_outputs()
    try:
        get_whisper()
    except Exception as exc:
        # Warn loudly but stay up: `/health` still answers and requests get 503.
        print(f"whisper warm-up failed: {exc}", flush=True)


@app.get("/")
def get_voice_or_root(
    text: str = Query(None, description="Text to convert to speech"),
    speaker_id: str = Query(default="", description="Speaker ID (optional)"),
    style_wav: str = Query(default="", description="Style wav (optional)"),
    language_id: str = Query(default="en", description="Language ID")
):
    """Root endpoint that handles both status and TTS requests"""

    # If no text provided, return status
    if text is None:
        body, status_code = _health_body()
        if status_code != 200:
            return JSONResponse(content={"message": "TTS API is running", **body}, status_code=status_code)
        return {"message": "TTS API is running", "status": "healthy"}

    audio, _duration, _words = _synthesize(text, language=language_id or "en")
    return Response(content=audio, media_type="audio/wav")


@app.get("/health")
async def health_check():
    body, status_code = _health_body()
    if status_code != 200:
        return JSONResponse(content=body, status_code=status_code)
    return body


@app.post("/synthesize")
def synthesize(text_input: SynthRequest):
    audio, duration, words = _synthesize(text_input.text, language=text_input.language)
    return {
        "audio_base64": base64.b64encode(audio).decode("ascii"),
        "media_type": "audio/wav",
        "duration": duration,
        "words": words,
    }


@app.post("/get_voice")
def get_voice(text_input: TextInput):
    audio, _duration, _words = _synthesize(text_input.text)
    return Response(content=audio, media_type="audio/wav")
