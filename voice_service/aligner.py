"""Word-level alignment for synthesized speech, using faster-whisper.

The model is a lazily initialized module-level singleton: ``get_whisper()``
loads it at most once per process (guarded by a lock) and later calls reuse
the cached instance, so a request with N dialogue lines never reloads it. A
failed load is cached too, so it is attempted once rather than once per line.
``main.py`` calls ``get_whisper()`` from its startup handler to warm it before
the first request.

faster-whisper runs the same Whisper weights through CTranslate2 with int8
quantization on the CPU. The checkpoint is fetched from the Hugging Face Hub
into ``$HF_HOME`` (the ``tts-models`` volume, never the image), and it is about
half the size of the equivalent ``openai-whisper`` ``.pt`` file.
"""

import os
import threading

from faster_whisper import WhisperModel

WHISPER_MODEL = os.environ.get("WHISPER_MODEL", "base.en")
# Keep Whisper on CPU by default: CUDA is reserved for XTTS and CTranslate2
# needs its own CUDA/cuDNN libraries. Set WHISPER_DEVICE=cuda to opt in.
WHISPER_DEVICE = (os.environ.get("WHISPER_DEVICE") or "cpu").strip().lower()

# faster-whisper loads CTranslate2 checkpoints from the Hub, so a bare Whisper
# name has to be mapped to its converted repo id.
_HUB_PREFIX = "Systran/faster-whisper-"

_whisper = None
_whisper_error = None
_whisper_lock = threading.Lock()


class WhisperUnavailable(RuntimeError):
    """The Whisper model could not be loaded (missing weights, bad name, ...)."""


def _repo_id(name):
    """``base.en`` → ``Systran/faster-whisper-base.en``; a repo id passes through."""
    return name if "/" in name else f"{_HUB_PREFIX}{name}"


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
        # CPU default uses int8 (fast and small); an explicit CUDA opt-in uses
        # float16 because CTranslate2 int8 is a CPU compute type.
        device = WHISPER_DEVICE
        compute_type = "int8" if device == "cpu" else "float16"
        repo_id = _repo_id(WHISPER_MODEL)
        try:
            model = WhisperModel(repo_id, device=device, compute_type=compute_type)
        except Exception as exc:
            _whisper_error = (
                f"could not load whisper model '{repo_id}' on {device}: {exc}"
            )
            raise WhisperUnavailable(_whisper_error) from exc
        _whisper = model
        # Exactly one line per process: this is the model-load marker (AC 4).
        print(f"whisper model loaded: {WHISPER_MODEL} ({device})", flush=True)
    return _whisper


def align(audio_path, language=None):
    """Return clip-relative word timings for one audio file.

    ``[{"word": str, "start": float, "end": float}, ...]`` in seconds, relative
    to the start of the clip. Empty words and words without usable timings are
    dropped; ``word`` is stripped because the player renders it verbatim.

    ``language`` is the language the clip was synthesized in (``"en"``,
    ``"de"``, ...); ``main.py`` passes the request's language through so a
    non-English line is transcribed by the same language. When it is omitted or
    empty, Whisper auto-detects, which is what the pre-swap path did.
    """
    model = get_whisper()
    # ``transcribe`` returns a lazy generator: the work happens while the
    # segments are consumed, and the word list is only complete after the loop.
    segments, _info = model.transcribe(
        str(audio_path),
        language=language or None,
        word_timestamps=True,
        vad_filter=False,
    )

    words = []
    for segment in segments:
        for word in segment.words or []:
            text = (word.word or "").strip()
            start = word.start
            end = word.end
            if not text or start is None or end is None or end <= start:
                continue
            words.append({"word": text, "start": float(start), "end": float(end)})
    return words
