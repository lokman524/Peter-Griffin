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

# Model state. XTTS and Whisper are tracked independently and both start in
# "loading": the startup handler hands the actual downloads/loads to a daemon
# thread so uvicorn listens immediately and the first run (which fetches ~1.9 GB
# into the model volume) is a "loading" service, not a silent container start.
# Retry is "restart the container" — there is deliberately no in-process retry
# loop, which is how a half-populated cache happens.
XTTS_MODEL = "tts_models/multilingual/multi-dataset/xtts_v2"
_XTTS_DIR_NAME = "tts_models--multilingual--multi-dataset--xtts_v2"
_XTTS_FILES = ("model.pth", "config.json", "vocab.json", "speakers_xtts.pth")

_xtts_state = "loading"  # "loading" -> "ready" | "failed"
_tts = None
_tts_error = None


def _xtts_cache_dir():
    """Where Coqui stores XTTS v2 (`trainer.io.get_user_data_dir("tts")`).

    Mirrors the library: `$TTS_HOME`, else `$XDG_DATA_HOME`, else
    `~/.local/share`, followed by `tts/<model dir>`. In compose these point into
    the `tts-models` volume, which is what makes a restart cheap.
    """
    base = os.environ.get("TTS_HOME") or os.environ.get("XDG_DATA_HOME")
    root = Path(base) if base else Path.home() / ".local" / "share"
    return root / "tts" / _XTTS_DIR_NAME


def _xtts_cached():
    """True when the XTTS v2 weights are already on disk (i.e. in the volume)."""
    try:
        return all((_xtts_cache_dir() / name).is_file() for name in _XTTS_FILES)
    except OSError:
        return False


def _bootstrap():
    """Download/load both models off the request path, one log line per state.

    Runs in a daemon thread started by the startup handler. A failed load leaves
    the service (and `/health`) up and makes the synthesis endpoints answer 503
    instead of crashing the container.
    """
    global _tts, _xtts_state, _tts_error

    started = time.monotonic()
    try:
        if not _xtts_cached():
            print("xtts: downloading…", flush=True)
        _tts = TTS(XTTS_MODEL).to(device)
        _xtts_state = "ready"
        print(f"xtts: ready in {time.monotonic() - started:.1f}s", flush=True)
    except Exception as exc:
        _tts_error = f"XTTS failed to load on {device}: {exc}"
        _xtts_state = "failed"
        print(f"xtts: failed after {time.monotonic() - started:.1f}s: {exc}", flush=True)

    try:
        # Same singleton as the request path; it prints its own load marker.
        get_whisper()
    except Exception as exc:
        # Warn loudly but stay up: `/health` still answers and requests get 503.
        print(f"whisper warm-up failed: {exc}", flush=True)


def get_tts():
    """Return the loaded model, or raise 503 without ever waiting on the load."""
    if _xtts_state == "ready" and _tts is not None:
        return _tts
    if _xtts_state == "failed":
        raise HTTPException(status_code=503, detail=_tts_error or "XTTS model failed to load")
    raise HTTPException(status_code=503, detail="models are still loading")


def _health_body():
    """Model-state report and the HTTP status that matches it.

    The healthy body keeps `status: "healthy"` (which `npm run smoke` and
    `npm run deploy` grep for) and reports the active engine as `provider`, so
    "the voice did not change silently" is checkable without the logs; while
    either model is still loading the same fields report "loading" (503) and
    after a failure "degraded" (503), both with the reason in `detail`.
    """
    xtts_ready = _xtts_state == "ready" and _tts is not None
    whisper_ready = is_loaded()
    if xtts_ready and whisper_ready:
        return {
            "status": "healthy",
            "provider": "xtts_v2",
            "device": device,
            "whisper": WHISPER_MODEL,
        }, 200
    reasons = []
    if not xtts_ready:
        reasons.append(_tts_error or "XTTS model is still loading")
    if not whisper_ready:
        reasons.append(f"whisper unavailable: {load_error() or 'model is still loading'}")
    failed = _xtts_state == "failed" or load_error() is not None
    return {
        "status": "degraded" if failed else "loading",
        "provider": "xtts_v2",
        "device": device,
        "whisper": WHISPER_MODEL,
        "xtts_loaded": xtts_ready,
        "whisper_loaded": whisper_ready,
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

    # `_bootstrap` loads XTTS first and Whisper second. Between the two, this
    # request must get the designed fast 503 instead of taking
    # `_inference_lock` and blocking on the aligner's load lock (which waits for
    # a ~141 MB checkpoint on a cold volume).
    if not is_loaded():
        if load_error() is not None:
            raise HTTPException(status_code=503, detail=f"whisper unavailable: {load_error()}")
        raise HTTPException(status_code=503, detail="models are still loading")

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
                words = align(audio_path, language=language or "en")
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
    # Still ahead of the bootstrap thread: stale scratch WAVs are swept at once.
    _sweep_stale_outputs()
    # Models load in the background so uvicorn starts listening (and `/health`
    # answers 503 "loading") instead of blocking for the first-run download.
    threading.Thread(target=_bootstrap, name="model-bootstrap", daemon=True).start()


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
