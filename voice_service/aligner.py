"""Word-level alignment for synthesized speech, using OpenAI Whisper.

The model is a lazily initialized module-level singleton: ``get_whisper()``
loads it at most once per process (guarded by a lock) and later calls reuse
the cached instance, so a request with N dialogue lines never reloads it. A
failed load is cached too, so it is attempted once rather than once per line.
``main.py`` calls ``get_whisper()`` from its startup handler to warm it before
the first request.
"""

import os
import threading

import torch
import whisper

WHISPER_MODEL = os.environ.get("WHISPER_MODEL", "base")

_whisper = None
_whisper_error = None
_whisper_lock = threading.Lock()


class WhisperUnavailable(RuntimeError):
    """The Whisper model could not be loaded (missing weights, bad name, ...)."""


def whisper_device():
    """Run on the GPU when one is visible, otherwise on the CPU."""
    return "cuda" if torch.cuda.is_available() else "cpu"


def is_loaded():
    """True once the model is loaded and usable (for health checks)."""
    return _whisper is not None


def load_error():
    """The first load failure message, or ``None`` when no load failed."""
    return _whisper_error


def get_whisper():
    """Return the process-wide Whisper model, loading it on first use."""
    global _whisper, _whisper_error
    if _whisper is not None:
        return _whisper
    with _whisper_lock:
        if _whisper is not None:
            return _whisper
        # A failed load is cached too: retrying once per line is the cost the
        # preloaded model exists to prevent, and it holds the inference lock.
        if _whisper_error is not None:
            raise WhisperUnavailable(_whisper_error)
        device = whisper_device()
        try:
            model = whisper.load_model(WHISPER_MODEL, device=device)
        except Exception as exc:
            _whisper_error = (
                f"could not load whisper model '{WHISPER_MODEL}' on {device}: {exc}"
            )
            raise WhisperUnavailable(_whisper_error) from exc
        _whisper = model
        # Exactly one line per process: this is the model-load marker (AC 4).
        print(f"whisper model loaded: {WHISPER_MODEL} ({device})", flush=True)
    return _whisper


def align(audio_path):
    """Return clip-relative word timings for one audio file.

    ``[{"word": str, "start": float, "end": float}, ...]`` in seconds, relative
    to the start of the clip. Empty words and words without timings are
    dropped.
    """
    model = get_whisper()
    result = model.transcribe(
        str(audio_path),
        word_timestamps=True,
        fp16=torch.cuda.is_available(),
    )

    words = []
    for segment in result.get("segments") or []:
        for word in segment.get("words") or []:
            text = (word.get("word") or "").strip()
            start = word.get("start")
            end = word.get("end")
            if not text or start is None or end is None:
                continue
            words.append({"word": text, "start": float(start), "end": float(end)})
    return words
