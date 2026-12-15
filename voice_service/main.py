import asyncio
import base64
import contextlib
import hashlib
import json
import os
import threading
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from typing import Any, List, Optional

import numpy as np
import soundfile as sf
import torch
from fastapi import FastAPI, HTTPException, Query, Request
from fastapi.responses import JSONResponse, Response, StreamingResponse
from pydantic import BaseModel
from TTS.api import TTS

from aligner import WHISPER_MODEL, WhisperUnavailable, align, get_whisper, is_loaded, load_error
from render import (
    RenderCancelledError,
    RenderError,
    RenderUnavailableError,
    RenderValidationError,
)
from render import render_reel as render_reel_mp4

app = FastAPI()

def _resolve_device():
    """Resolve the TTS device from ``TTS_DEVICE`` (``auto`` | ``cuda`` | ``cpu``).

    ``auto`` prefers CUDA and falls back to CPU when torch cannot see a GPU.
    An explicit ``cuda`` request that cannot be honoured is not silently
    downgraded: the error is returned so it surfaces in ``/health`` and logs
    instead of the service quietly running on CPU while claiming GPU support.
    """
    requested = (os.environ.get("TTS_DEVICE") or "auto").strip().lower()
    if requested not in ("auto", "cuda", "cpu"):
        print(f"tts: unknown TTS_DEVICE={requested!r}, treating as auto", flush=True)
        requested = "auto"
    if requested == "cpu":
        print("tts: device cpu (TTS_DEVICE=cpu)", flush=True)
        return "cpu", requested, None
    try:
        if not torch.cuda.is_available():
            raise RuntimeError("torch.cuda.is_available() is false")
        # Force a real driver/context init so a broken passthrough fails here
        # rather than on the first synthesis request.
        torch.cuda.init()
        torch.zeros(1, device="cuda")
        name = torch.cuda.get_device_name(0)
        print(f"tts: device cuda ({name}), requested={requested}", flush=True)
        return "cuda", requested, None
    except Exception as exc:
        error = f"CUDA requested ({requested}) but unavailable: {exc}"
        if requested == "cuda":
            print(f"tts: {error}", flush=True)
            return "cpu", requested, error
        print(f"tts: {error}; falling back to cpu", flush=True)
        return "cpu", requested, None


# Actual device in use, the env request, and a CUDA-init error (if any).
device, REQUESTED_DEVICE, _device_error = _resolve_device()

# Per-speaker reference clips, resolved from this module's directory (not the
# CWD). Every supported speaker has its own voice reference; requests name a
# speaker explicitly and default to PETER when omitted.
_APP_DIR = Path(__file__).resolve().parent
SPEAKER_REFS = {
    "PETER": _APP_DIR / "ref.wav",
    "STEWIE": _APP_DIR / "speaker_refs" / "stewie.wav",
}
DEFAULT_SPEAKER = "PETER"

# Per-request scratch directory; the compose bind mount puts it on the host.
OUTPUT_DIR = Path(os.environ.get("OUTPUT_DIR", "/app/output/tmp"))
STALE_AFTER_SECONDS = 60 * 60

# Read-only reel assets (background clips + character portraits) and the
# bundled caption font for the server-side MP4 renderer.
RENDER_ASSETS_DIR = Path(os.environ.get("RENDER_ASSETS_DIR", "/render_assets"))
RENDER_FONTS_DIR = Path(
    os.environ.get("RENDER_FONTS_DIR", str(Path(__file__).resolve().parent / "fonts"))
)
# Rendering is CPU-heavy and memory-bounded (cached overlays): serialize it.
# It deliberately does NOT take `_tts_lock`: rendering only reads assets and
# works even while the models are still loading.
_render_lock = threading.Semaphore(1)

# Persistent cache for identical synthesis lines (WAV + duration + words). It
# defaults into the `tts-models` volume, next to the other model caches
# (`XDG_CACHE_HOME=/models/cache`). Every cache access is best-effort: a missing
# or unwritable directory logs a warning and synthesis proceeds uncached.
# Entries are content-hash keyed and deliberately unbounded (no entry cap): the
# directory grows with distinct lines/settings and is reclaimed by deleting it,
# e.g. `docker compose exec tts-api rm -rf /models/cache/synth`.
SYNTH_CACHE_DIR = Path(os.environ.get("SYNTH_CACHE_DIR", "/models/cache/synth"))
# v2 adds WHISPER_MODEL to the key, invalidating entries that could carry words
# from a different alignment checkpoint. v3 adds the speaker and that speaker's
# reference hash, so PETER and STEWIE lines never share a cache entry.
SYNTH_CACHE_VERSION = "v3"

# XTTS inference is serialized (the GPU model is not thread-safe): one
# synthesis at a time. Alignment is deliberately NOT covered by this lock:
# it runs on a dedicated single worker below so line N can align on CPU while
# line N+1 synthesizes on GPU.
_tts_lock = threading.Semaphore(1)
# One align worker serializes the non-thread-safe Whisper model and gives
# synthesis and alignment separate concurrency. Handlers are plain `def`
# (Starlette runs them in its threadpool), which keeps `/health` responsive.
_ALIGN_EXECUTOR = ThreadPoolExecutor(max_workers=1, thread_name_prefix="align")
# One synth worker lets `/synthesize_batch_stream` start line N+1's synthesis
# while line N aligns, without making line N's yield wait for that synthesis.
_SYNTH_EXECUTOR = ThreadPoolExecutor(max_workers=1, thread_name_prefix="synth")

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
# Precomputed conditioning latents per speaker (`PETER`/`STEWIE`), reused by
# every line. A missing entry selects the `speaker_wav` fallback for that
# speaker only.
_speaker_latents = {}

# SHA-256 of each speaker's reference clip, computed once at startup and part of
# every cache key so changing a reference clip invalidates its cached audio
# automatically.
_reference_hashes = {}
_reference_hash_lock = threading.Lock()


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


def _normalize_speaker(speaker, label="speaker"):
    """Canonical uppercase speaker name, defaulting PETER; 400 when unknown."""
    if speaker is None:
        return DEFAULT_SPEAKER
    if not isinstance(speaker, str):
        raise HTTPException(status_code=400, detail=f"{label} must be a string")
    candidate = speaker.strip().upper()
    if not candidate:
        return DEFAULT_SPEAKER
    if candidate not in SPEAKER_REFS:
        supported = ", ".join(SPEAKER_REFS)
        raise HTTPException(
            status_code=400,
            detail=f"{label} {speaker!r} is not supported; expected one of: {supported}",
        )
    return candidate


def _resolve_speakers(speakers, count):
    """Per-line speaker list aligned with `lines`; omitted means all PETER."""
    if speakers is None:
        return [DEFAULT_SPEAKER] * count
    if len(speakers) != count:
        raise HTTPException(
            status_code=400,
            detail=f"speakers must contain {count} entries to match lines, got {len(speakers)}",
        )
    return [
        _normalize_speaker(speaker, label=f"speakers[{index}]")
        for index, speaker in enumerate(speakers)
    ]


def _precompute_speaker_latents(tts, speaker):
    """Compute the XTTS conditioning latents for one speaker reference once.

    This mirrors what `Xtts.synthesize` does for every `speaker_wav` call
    (`get_conditioning_latents` with the model config's voice settings) but
    keeps the resulting `(gpt_cond_latent, speaker_embedding)` pair for reuse
    instead of re-encoding the reference clip on every line.
    """
    model = tts.synthesizer.tts_model
    config = getattr(model, "config", {}) or {}
    return model.get_conditioning_latents(
        audio_path=str(SPEAKER_REFS[speaker]),
        max_ref_length=config.get("max_ref_len", 30),
        gpt_cond_len=config.get("gpt_cond_len", 30),
        gpt_cond_chunk_len=config.get("gpt_cond_chunk_len", 4),
        sound_norm_refs=bool(config.get("sound_norm_refs", False)),
    )


def _bootstrap():
    """Download/load both models off the request path, one log line per state.

    Runs in a daemon thread started by the startup handler. A failed load leaves
    the service (and `/health`) up and makes the synthesis endpoints answer 503
    instead of crashing the container.
    """
    global _tts, _xtts_state, _tts_error, _speaker_latents

    started = time.monotonic()
    if _device_error is not None:
        _tts_error = _device_error
        _xtts_state = "failed"
        print(f"xtts: failed after {time.monotonic() - started:.1f}s: {_device_error}", flush=True)
    else:
        try:
            if not _xtts_cached():
                print("xtts: downloading…", flush=True)
            _tts = TTS(XTTS_MODEL).to(device)
            for speaker in SPEAKER_REFS:
                try:
                    _speaker_latents[speaker] = _precompute_speaker_latents(_tts, speaker)
                    print(
                        f"xtts: speaker latents ready for {speaker} in "
                        f"{time.monotonic() - started:.1f}s",
                        flush=True,
                    )
                except Exception as exc:
                    _speaker_latents.pop(speaker, None)
                    print(
                        f"xtts: speaker latents unavailable for {speaker} ({exc}); "
                        "falling back to speaker_wav",
                        flush=True,
                    )
            _xtts_state = "ready"
            print(
                f"xtts: ready on {device} in {time.monotonic() - started:.1f}s",
                flush=True,
            )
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


def _warm_render_time_stretch():
    """Pre-compile librosa/numba's time-stretch ufuncs off the request path.

    The first `librosa.effects.time_stretch` call triggers a ~15 s numba JIT
    compile; warming it once at startup makes the first `/render_reel` fast.
    Purely optional: a failure only logs and the first render pays the cost.
    """
    started = time.monotonic()
    try:
        import numpy as _np
        import librosa

        librosa.effects.time_stretch(
            _np.zeros(4096, dtype=_np.float32), rate=1.5
        )
        print(f"render: time_stretch ready in {time.monotonic() - started:.1f}s", flush=True)
    except Exception as exc:
        print(f"render: time_stretch warm-up failed ({exc})", flush=True)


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
        body = {
            "status": "healthy",
            "provider": "xtts_v2",
            "device": device,
            "whisper": WHISPER_MODEL,
            "xtts_loaded": xtts_ready,
            "whisper_loaded": whisper_ready,
        }
        if _device_error is not None:
            body["device_error"] = _device_error
        return body, 200
    reasons = []
    if not xtts_ready:
        reasons.append(_tts_error or "XTTS model is still loading")
    if not whisper_ready:
        reasons.append(f"whisper unavailable: {load_error() or 'model is still loading'}")
    failed = _xtts_state == "failed" or load_error() is not None
    body = {
        "status": "degraded" if failed else "loading",
        "provider": "xtts_v2",
        "device": device,
        "whisper": WHISPER_MODEL,
        "xtts_loaded": xtts_ready,
        "whisper_loaded": whisper_ready,
        "detail": "; ".join(reasons),
    }
    if _device_error is not None:
        body["device_error"] = _device_error
    return body, 503


# Define request model
class TextInput(BaseModel):
    text: str
    speaker: str = DEFAULT_SPEAKER


class SynthRequest(BaseModel):
    text: str
    language: str = "en"
    speaker: str = DEFAULT_SPEAKER


class BatchSynthRequest(BaseModel):
    lines: List[str]
    language: str = "en"
    speakers: Optional[List[str]] = None


class RenderReelRequest(BaseModel):
    """Payload from the backend's `/api/v1/reel/export`.

    Fields are intentionally permissive here so validation happens in one
    place (`render.py`) and returns clear 400/413 details instead of 422s.
    """

    sequence: Any = None
    background: Any = "default"
    speed: Any = 1.5
    preserve_pitch: Any = True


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


def _sweep_stale_cache_temps():
    """Drop `*.tmp` cache scratch files left behind by an interrupted write."""
    cutoff = time.time() - STALE_AFTER_SECONDS
    try:
        candidates = [
            path for path in SYNTH_CACHE_DIR.iterdir() if path.name.endswith(".tmp")
        ]
    except OSError as exc:
        print(f"synth cache: could not scan {SYNTH_CACHE_DIR}: {exc}", flush=True)
        return
    for path in candidates:
        try:
            if path.is_file() and path.stat().st_mtime < cutoff:
                path.unlink()
        except FileNotFoundError:
            continue
        except OSError as exc:
            print(f"synth cache: could not remove stale {path.name}: {exc}", flush=True)


def _wav_duration(audio_path):
    try:
        return float(sf.info(str(audio_path)).duration)
    except Exception as exc:
        raise HTTPException(status_code=500, detail=f"duration failed: {exc}") from exc


def _unlink(audio_path):
    try:
        audio_path.unlink()
    except FileNotFoundError:
        pass
    except OSError as exc:
        print(f"could not remove {audio_path.name}: {exc}", flush=True)


def _synthesize_with_latents(tts, text, language, audio_path, latents):
    """Synthesize one line using precomputed XTTS conditioning latents.

    Mirrors `Synthesizer.tts(..., split_sentences=True)` for XTTS: split into
    sentences, run `Xtts.inference` with the model config's inference settings
    (so the voice/output match the `speaker_wav` path), append the same 10,000
    zero samples between sentences, and save at the model's output rate.
    """
    synthesizer = tts.synthesizer
    model = synthesizer.tts_model
    config = getattr(model, "config", {}) or {}
    inference_settings = {
        "temperature": config.get("temperature", 0.75),
        "length_penalty": config.get("length_penalty", 1.0),
        "repetition_penalty": config.get("repetition_penalty", 10.0),
        "top_k": config.get("top_k", 50),
        "top_p": config.get("top_p", 0.85),
    }
    gpt_cond_latent, speaker_embedding = latents
    sentences = synthesizer.split_into_sentences(text) or [text]
    chunks = []
    for sentence in sentences:
        outputs = model.inference(
            text=sentence,
            language=language,
            gpt_cond_latent=gpt_cond_latent,
            speaker_embedding=speaker_embedding,
            **inference_settings,
        )
        wav = np.asarray(outputs["wav"]).squeeze()
        chunks.append(wav)
        chunks.append(np.zeros(10000, dtype=wav.dtype))
    wav = np.concatenate(chunks) if chunks else np.zeros(0, dtype=np.float32)
    synthesizer.save_wav(wav=wav, path=str(audio_path))


def _validate_line(text, label):
    if not text or not text.strip():
        raise HTTPException(status_code=400, detail=f"{label} must not be empty")


def _validate_lines(lines, label="text"):
    """Shared 400 validation for single-line and batch requests."""
    if not lines:
        raise HTTPException(status_code=400, detail=f"{label} must not be empty")
    for index, text in enumerate(lines):
        item_label = label if len(lines) == 1 else f"{label}[{index}]"
        _validate_line(text, item_label)


def _require_models_ready():
    """Fast 503 while either model is still loading or after a load failure.

    `_bootstrap` loads XTTS first and Whisper second. Between the two, requests
    must get the designed 503 instead of queueing on the Whisper load lock
    (which waits for a ~141 MB checkpoint on a cold volume).
    """
    if not is_loaded():
        if load_error() is not None:
            raise HTTPException(status_code=503, detail=f"whisper unavailable: {load_error()}")
        raise HTTPException(status_code=503, detail="models are still loading")
    get_tts()


def _reference_identity(speaker=DEFAULT_SPEAKER):
    """SHA-256 of one speaker's reference clip, read once and reused per key."""
    speaker = _normalize_speaker(speaker)
    if speaker not in _reference_hashes:
        with _reference_hash_lock:
            if speaker not in _reference_hashes:
                try:
                    _reference_hashes[speaker] = hashlib.sha256(
                        SPEAKER_REFS[speaker].read_bytes()
                    ).hexdigest()
                except OSError as exc:
                    print(
                        f"synth cache: reference audio for {speaker} unavailable ({exc})",
                        flush=True,
                    )
                    _reference_hashes[speaker] = "unavailable"
    return _reference_hashes[speaker]


def _voice_settings(speaker=DEFAULT_SPEAKER):
    """The synthesis settings that affect the produced audio, for the key."""
    speaker = _normalize_speaker(speaker)
    config = {}
    tts = _tts
    if tts is not None:
        model = getattr(getattr(tts, "synthesizer", None), "tts_model", None)
        config = getattr(model, "config", {}) or {}
    return {
        "path": "latents" if speaker in _speaker_latents else "speaker_wav",
        "split_sentences": True,
        "temperature": config.get("temperature", 0.75),
        "length_penalty": config.get("length_penalty", 1.0),
        "repetition_penalty": config.get("repetition_penalty", 10.0),
        "top_k": config.get("top_k", 50),
        "top_p": config.get("top_p", 0.85),
    }


def _synth_cache_key(text, language, speaker=DEFAULT_SPEAKER):
    """Stable SHA-256 over the canonical JSON identity of one voiced line."""
    speaker = _normalize_speaker(speaker)
    payload = {
        "cache_version": SYNTH_CACHE_VERSION,
        "text": text,
        "language": language or "en",
        "speaker": speaker,
        "model": XTTS_MODEL,
        "whisper_model": WHISPER_MODEL,
        "reference_sha256": _reference_identity(speaker),
        "settings": _voice_settings(speaker),
    }
    canonical = json.dumps(
        payload, sort_keys=True, separators=(",", ":"), ensure_ascii=False, default=str
    )
    return hashlib.sha256(canonical.encode("utf-8")).hexdigest()


def _is_wav(data):
    return len(data) > 12 and data[:4] == b"RIFF" and data[8:12] == b"WAVE"


def _ensure_synth_cache_dir():
    try:
        SYNTH_CACHE_DIR.mkdir(parents=True, exist_ok=True)
        return True
    except OSError as exc:
        print(f"synth cache: directory unavailable ({SYNTH_CACHE_DIR}): {exc}", flush=True)
        return False


def _cache_get(key):
    """Return `(wav_bytes, duration, words)` for a valid entry, else `None`."""
    path = SYNTH_CACHE_DIR / f"{key}.json"
    try:
        raw = path.read_text(encoding="utf-8")
    except FileNotFoundError:
        return None
    except OSError as exc:
        print(f"synth cache: read failed for {key[:12]}… ({exc})", flush=True)
        return None
    try:
        entry = json.loads(raw)
        if not isinstance(entry, dict):
            raise ValueError("entry is not a JSON object")
        if entry.get("cache_version") != SYNTH_CACHE_VERSION:
            raise ValueError("cache version mismatch")
        if entry.get("media_type") != "audio/wav":
            raise ValueError("unexpected media_type")
        audio_base64 = entry.get("audio_base64")
        if not isinstance(audio_base64, str) or not audio_base64:
            raise ValueError("missing audio_base64")
        audio = base64.b64decode(audio_base64, validate=True)
        if not _is_wav(audio):
            raise ValueError("payload is not a RIFF/WAVE clip")
        duration = entry.get("duration")
        if isinstance(duration, bool) or not isinstance(duration, (int, float)):
            raise ValueError("invalid duration")
        duration = float(duration)
        words = entry.get("words")
        if not isinstance(words, list):
            raise ValueError("invalid words list")
        for word in words:
            if not isinstance(word, dict):
                raise ValueError("word entry is not an object")
            if not isinstance(word.get("word"), str):
                raise ValueError("word text missing")
            for field in ("start", "end"):
                value = word.get(field)
                if isinstance(value, bool) or not isinstance(value, (int, float)):
                    raise ValueError(f"word {field} missing")
        return audio, duration, words
    except Exception as exc:
        # A corrupt or truncated entry is ignored and the line is recomputed;
        # the next successful synthesis atomically replaces it.
        print(f"synth cache: ignoring invalid entry {key[:12]}… ({exc})", flush=True)
        return None


def _cache_put(key, audio, duration, words):
    """Persist one clip atomically; failures only warn and never break a request."""
    path = SYNTH_CACHE_DIR / f"{key}.json"
    tmp_path = None
    try:
        if not _ensure_synth_cache_dir():
            return
        entry = {
            "cache_version": SYNTH_CACHE_VERSION,
            "media_type": "audio/wav",
            "audio_base64": base64.b64encode(audio).decode("ascii"),
            "duration": duration,
            "words": words,
        }
        payload = json.dumps(entry, ensure_ascii=False).encode("utf-8")
        tmp_path = path.with_name(f".{path.name}.{uuid.uuid4().hex}.tmp")
        tmp_path.write_bytes(payload)
        # Atomic rename: concurrent requests see either the old complete file
        # or the new complete file, never a partially written one.
        os.replace(tmp_path, path)
    except Exception as exc:
        print(f"synth cache: write failed for {key[:12]}… ({exc})", flush=True)
        if tmp_path is not None:
            try:
                tmp_path.unlink()
            except OSError:
                pass


def _synthesize_to_file(text, language="en", speaker=DEFAULT_SPEAKER):
    """Run only the XTTS synthesis step (serialized) and return the WAV path."""
    speaker = _normalize_speaker(speaker)
    tts = get_tts()
    _ensure_output_dir()
    audio_path = OUTPUT_DIR / f"{uuid.uuid4().hex}.wav"
    language = language or "en"
    try:
        with _tts_lock:
            latents = _speaker_latents.get(speaker)
            if latents is not None:
                _synthesize_with_latents(tts, text, language, audio_path, latents)
            else:
                tts.tts_to_file(
                    text=text,
                    speaker_wav=str(SPEAKER_REFS[speaker]),
                    language=language,
                    file_path=str(audio_path),
                )
    except Exception as exc:
        _unlink(audio_path)
        raise HTTPException(status_code=500, detail=f"synthesis failed: {exc}") from exc

    if not audio_path.is_file():
        raise HTTPException(status_code=500, detail="synthesis failed: no audio file was produced")
    return audio_path


def _align_clip(audio_path, language="en"):
    """Align one scratch WAV on the dedicated worker and return the clip.

    Returns `(wav_bytes, duration_seconds, words)`. The temporary WAV is read
    into memory and unlinked before returning, whatever happens.
    """
    try:
        try:
            words = align(audio_path, language=language or "en")
        except WhisperUnavailable as exc:
            raise HTTPException(status_code=503, detail=f"whisper unavailable: {exc}") from exc
        except Exception as exc:
            raise HTTPException(status_code=500, detail=f"transcription failed: {exc}") from exc

        if not audio_path.is_file():
            raise HTTPException(status_code=500, detail="synthesis failed: no audio file was produced")

        try:
            audio = audio_path.read_bytes()
            duration = _wav_duration(audio_path)
        except HTTPException:
            raise
        except Exception as exc:
            raise HTTPException(status_code=500, detail=f"audio read failed: {exc}") from exc
        return audio, duration, words
    finally:
        _unlink(audio_path)


def _synthesize_many(lines, language="en", speakers=None, label="text"):
    """Synthesize and align lines in input order, pipelining both stages.

    Each line is looked up in the persistent cache first; a hit skips both XTTS
    and Whisper entirely. Misses are synthesized under `_tts_lock`, then their
    alignment is submitted to the single align worker; the next line synthesizes
    while the previous one aligns. All handlers share that worker, so Whisper is
    still never used concurrently. `speakers` is aligned with `lines`; omitted
    means every line is voiced as PETER.
    """
    _validate_lines(lines, label=label)
    resolved_speakers = _resolve_speakers(speakers, len(lines))
    _require_models_ready()
    _ensure_output_dir()

    results = [None] * len(lines)
    pending = []
    try:
        for index, text in enumerate(lines):
            speaker = resolved_speakers[index]
            cache_key = _synth_cache_key(text, language, speaker)
            cached = _cache_get(cache_key)
            if cached is not None:
                results[index] = cached
                continue
            audio_path = _synthesize_to_file(text, language, speaker)
            try:
                future = _ALIGN_EXECUTOR.submit(_align_clip, audio_path, language)
            except Exception:
                _unlink(audio_path)
                raise
            pending.append((index, cache_key, future, audio_path))
        for index, cache_key, future, _audio_path in pending:
            clip = future.result()
            results[index] = clip
            _cache_put(cache_key, clip[0], clip[1], clip[2])
        return results
    finally:
        for _index, _cache_key, future, audio_path in pending:
            # A cancelled (never-started) align job leaves its scratch file behind.
            if future.cancel():
                _unlink(audio_path)


def _stream_error(index, exc):
    """Shape one post-header failure event; never exposes an empty detail."""
    if isinstance(exc, HTTPException):
        detail = exc.detail
    else:
        detail = str(exc)
    if not isinstance(detail, str) or not detail:
        detail = str(detail) if detail is not None else exc.__class__.__name__
    if not detail:
        detail = "synthesis failed"
    return {"index": index, "error": detail}


def _discard_prepared(result):
    """Unlink scratch/alignment work from a prepared line that will not yield."""
    if not isinstance(result, tuple) or not result or result[0] != "pending":
        return
    _kind, _cache_key, future, audio_path = result
    # A cancelled (never-started) align job leaves its scratch file behind; a
    # started one unlinks itself in `_align_clip`'s finally block.
    if future.cancel():
        _unlink(audio_path)


def _discard_prefetch(future):
    """Dispose of a lookahead synth future when the stream stops early."""
    if future.cancel():
        return

    def after(done):
        try:
            result = done.result()
        except Exception:
            return
        _discard_prepared(result)

    future.add_done_callback(after)


def _stream_synthesized_many(lines, language="en", speakers=None):
    """Yield per-line cache/synthesis/alignment events in input order.

    Mirrors `_synthesize_many`'s pipeline (persistent cache, serialized XTTS
    synthesis under `_tts_lock`, alignment on the single worker) but yields each
    line as soon as it is ready so the HTTP layer can flush NDJSON incrementally.
    A cache hit yields immediately; otherwise line N+1's synthesis is started on
    the synth worker while line N aligns, so synthesis still overlaps alignment
    without delaying line N's yield behind line N+1's synthesis. The first failure
    is yielded once as `{"index", "error"}` and ends the stream; queued scratch
    files are cleaned up.
    """
    n = len(lines)
    resolved_speakers = _resolve_speakers(speakers, n)

    def prepare(index):
        """Look up the cache, else synthesize and submit alignment for one line."""
        text = lines[index]
        speaker = resolved_speakers[index]
        cache_key = _synth_cache_key(text, language, speaker)
        cached = _cache_get(cache_key)
        if cached is not None:
            return ("ready", cached)
        audio_path = _synthesize_to_file(text, language, speaker)
        try:
            future = _ALIGN_EXECUTOR.submit(_align_clip, audio_path, language)
        except Exception:
            _unlink(audio_path)
            raise
        return ("pending", cache_key, future, audio_path)

    prefetched = {}  # index -> Future on the single synth worker

    def prefetch(index):
        if index < n and index not in prefetched:
            prefetched[index] = _SYNTH_EXECUTOR.submit(prepare, index)

    try:
        for index in range(n):
            prefetch(index)
            future = prefetched.pop(index)
            try:
                prepared = future.result()
            except Exception as exc:
                yield _stream_error(index, exc)
                return
            if prepared[0] == "ready":
                yield {"index": index, "result": _clip_response(prepared[1])}
                continue
            _kind, cache_key, align_future, _audio_path = prepared
            # This line is aligning now: start the next line's synthesis so it
            # overlaps alignment while this line's result yields immediately.
            prefetch(index + 1)
            try:
                clip = align_future.result()
            except Exception as exc:
                yield _stream_error(index, exc)
                return
            _cache_put(cache_key, clip[0], clip[1], clip[2])
            yield {"index": index, "result": _clip_response(clip)}
    finally:
        for future in prefetched.values():
            _discard_prefetch(future)


def _synthesize(text, language="en", speaker=DEFAULT_SPEAKER):
    """Synthesize one line and align it (`(wav_bytes, duration, words)`)."""
    # Validate here so a single-line 400 names `speaker`, not `speakers[0]`.
    speaker = _normalize_speaker(speaker)
    return _synthesize_many([text], language=language, speakers=[speaker], label="text")[0]


def _clip_response(clip):
    audio, duration, words = clip
    return {
        "audio_base64": base64.b64encode(audio).decode("ascii"),
        "media_type": "audio/wav",
        "duration": duration,
        "words": words,
    }


@app.on_event("startup")
def warm_models():
    _ensure_output_dir()
    # Still ahead of the bootstrap thread: stale scratch WAVs are swept at once.
    _sweep_stale_outputs()
    # Hash each speaker's reference clip once and make sure the cache dir exists
    # (both are best-effort; a failure only logs and leaves synthesis uncached).
    for _speaker in SPEAKER_REFS:
        _reference_identity(_speaker)
    if _ensure_synth_cache_dir():
        # Interrupted atomic writes leave `*.tmp` scratch files behind; sweep
        # stale ones at startup like the output scratch directory.
        _sweep_stale_cache_temps()
    # Models load in the background so uvicorn starts listening (and `/health`
    # answers 503 "loading") instead of blocking for the first-run download.
    threading.Thread(target=_bootstrap, name="model-bootstrap", daemon=True).start()
    # Warm the renderer's pitch-preserving time-stretch JIT in parallel; it
    # touches no models and does not block startup or `/health`.
    threading.Thread(
        target=_warm_render_time_stretch, name="render-warmup", daemon=True
    ).start()


@app.get("/")
def get_voice_or_root(
    text: str = Query(None, description="Text to convert to speech"),
    speaker_id: str = Query(default="", description="Speaker ID (optional)"),
    style_wav: str = Query(default="", description="Style wav (optional)"),
    language_id: str = Query(default="en", description="Language ID"),
    speaker: str = Query(default=DEFAULT_SPEAKER, description="Speaker (PETER or STEWIE)")
):
    """Root endpoint that handles both status and TTS requests"""

    # If no text provided, return status
    if text is None:
        body, status_code = _health_body()
        if status_code != 200:
            return JSONResponse(content={"message": "TTS API is running", **body}, status_code=status_code)
        return {"message": "TTS API is running", "status": "healthy"}

    audio, _duration, _words = _synthesize(
        text, language=language_id or "en", speaker=speaker
    )
    return Response(content=audio, media_type="audio/wav")


@app.get("/health")
async def health_check():
    body, status_code = _health_body()
    if status_code != 200:
        return JSONResponse(content=body, status_code=status_code)
    return body


@app.post("/synthesize")
def synthesize(text_input: SynthRequest):
    return _clip_response(
        _synthesize(
            text_input.text, language=text_input.language, speaker=text_input.speaker
        )
    )


@app.post("/synthesize_batch")
def synthesize_batch(batch: BatchSynthRequest):
    clips = _synthesize_many(
        batch.lines, language=batch.language, speakers=batch.speakers, label="lines"
    )
    return {"results": [_clip_response(clip) for clip in clips]}


@app.post("/synthesize_batch_stream")
def synthesize_batch_stream(batch: BatchSynthRequest):
    """Stream one NDJSON event per line, in input order, as each line is ready.

    Validation, readiness and 503 checks happen before the response starts so
    they keep the same status codes as `/synthesize_batch`; failures after the
    stream has started arrive as `{"index": i, "error": "..."}` and end it.
    """
    _validate_lines(batch.lines, label="lines")
    speakers = _resolve_speakers(batch.speakers, len(batch.lines))
    _require_models_ready()
    _ensure_output_dir()
    events = _stream_synthesized_many(
        batch.lines, language=batch.language, speakers=speakers
    )

    def encode():
        for event in events:
            yield json.dumps(event, ensure_ascii=False) + "\n"

    return StreamingResponse(encode(), media_type="application/x-ndjson")


@app.post("/get_voice")
def get_voice(text_input: TextInput):
    audio, _duration, _words = _synthesize(
        text_input.text, speaker=text_input.speaker
    )
    return Response(content=audio, media_type="audio/wav")


def _acquire_render_slot(cancel_event: threading.Event) -> bool:
    """Wait for the single render slot, giving up when the client disconnects."""
    while not cancel_event.is_set():
        if _render_lock.acquire(timeout=0.05):
            return True
    return False


def _render_reel_sync(payload, cancel_event):
    """Run one render under `_render_lock`, aborting queued/running if cancelled."""
    if not _acquire_render_slot(cancel_event):
        raise RenderCancelledError("render cancelled before start")
    try:
        if cancel_event.is_set():
            raise RenderCancelledError("render cancelled before start")
        return render_reel_mp4(
            payload,
            assets_dir=RENDER_ASSETS_DIR,
            fonts_dir=RENDER_FONTS_DIR,
            cancel_event=cancel_event,
        )
    finally:
        _render_lock.release()


async def _watch_render_disconnect(request: Request, cancel_event: threading.Event):
    """Poll the ASGI receive channel and flag the renderer when the client goes."""
    while not cancel_event.is_set():
        if await request.is_disconnected():
            cancel_event.set()
            return
        await asyncio.sleep(0.05)


@app.post("/render_reel")
async def render_reel_endpoint(request: RenderReelRequest, http_request: Request):
    """Render a reel sequence to MP4 bytes (clean stage, speed/pitch applied).

    Does not require the TTS/Whisper models and never waits on `_tts_lock`;
    only the bundled assets/fonts are needed. Concurrent renders are
    serialized by `_render_lock`; a client disconnect cancels both a queued
    wait and the running render so the slot is released promptly.
    """
    payload = request.model_dump()
    cancel_event = threading.Event()
    watcher = asyncio.create_task(_watch_render_disconnect(http_request, cancel_event))
    try:
        mp4 = await asyncio.to_thread(_render_reel_sync, payload, cancel_event)
    except RenderValidationError as exc:
        raise HTTPException(status_code=exc.status_code, detail=exc.message) from exc
    except RenderCancelledError:
        return Response(status_code=499)
    except RenderUnavailableError as exc:
        raise HTTPException(status_code=503, detail=f"render unavailable: {exc}") from exc
    except RenderError as exc:
        raise HTTPException(status_code=500, detail=f"render failed: {exc}") from exc
    except HTTPException:
        raise
    except Exception as exc:
        print(f"render_reel: failed: {exc}", flush=True)
        raise HTTPException(status_code=500, detail=f"render failed: {exc}") from exc
    finally:
        cancel_event.set()
        watcher.cancel()
        with contextlib.suppress(asyncio.CancelledError, Exception):
            await watcher
    return Response(content=mp4, media_type="video/mp4")
