# syntax=docker/dockerfile:1

# ---------------------------------------------------------------------------
# Stage 1: builder
# Resolves and builds every wheel once, with the compilers and a persistent pip
# cache. Nothing from this stage reaches the final image except /wheels.
# No model weights are downloaded here: they arrive at runtime into the
# tts-models volume (see compose.yaml).
# ---------------------------------------------------------------------------
FROM python:3.11-slim AS builder

WORKDIR /app

# Compilers are needed to build the remaining sdists (python-crfsuite, …).
# They stay in this discarded stage only.
RUN apt-get update \
    && apt-get install -y --no-install-recommends build-essential \
    && rm -rf /var/lib/apt/lists/*

COPY requirements.txt .

# The torch pins in the constraint file keep a transitive `torch` requirement on
# the exact CUDA wheel below instead of resolving to another build. (The old
# `setuptools<81` entry is gone with openai-whisper, whose sdist was the only
# thing that needed it.)
RUN printf 'torch==2.8.0+cu128\ntorchaudio==2.8.0+cu128\n' > /tmp/build-constraints.txt
ENV PIP_CONSTRAINT=/tmp/build-constraints.txt

# CUDA-enabled torch first, from the cu128 index (compatible with the host
# RTX 3060 / driver). The nvidia-* runtime libraries it links against arrive as
# its transitive dependencies and are carried into the wheelhouse below; the
# host passes libcuda through the nvidia container runtime at run time.
RUN --mount=type=cache,target=/root/.cache/pip \
    pip install --extra-index-url https://download.pytorch.org/whl/cu128 \
        torch==2.8.0+cu128 torchaudio==2.8.0+cu128

# Build the wheelhouse. The filtered requirements file drops the torch/torchaudio
# lines so the bulk resolver cannot re-resolve them to a different build; the two
# +cu128 wheels are downloaded explicitly instead. The assertions fail the build
# if a CPU-only torch wheel or a missing nvidia runtime wheel shows up.
RUN --mount=type=cache,target=/root/.cache/pip \
    grep -viE '^(torch|torchaudio)[=<>! ]' requirements.txt > /tmp/requirements-wheel.txt \
    && pip wheel --wheel-dir /wheels \
        --extra-index-url https://download.pytorch.org/whl/cu128 \
        -r /tmp/requirements-wheel.txt \
    && pip download --dest /wheels \
        --extra-index-url https://download.pytorch.org/whl/cu128 \
        torch==2.8.0+cu128 torchaudio==2.8.0+cu128 \
    && if ls /wheels | grep -qiE '^torch(audio)?-2\.8\.0(\+|-).*cpu'; then \
        echo "ERROR: CPU-only torch wheels in the wheelhouse:"; \
        ls /wheels | grep -iE '^torch(audio)?-'; exit 1; \
    fi \
    && if ! ls /wheels | grep -qiE '^torch-2\.8\.0\+cu128'; then \
        echo "ERROR: missing CUDA torch wheel:"; ls /wheels | grep -i '^torch-'; exit 1; \
    fi \
    && if ! ls /wheels | grep -qiE '^torchaudio-2\.8\.0\+cu128'; then \
        echo "ERROR: missing CUDA torchaudio wheel:"; ls /wheels | grep -i '^torchaudio-'; exit 1; \
    fi \
    && if ! ls /wheels | grep -qi '^nvidia'; then \
        echo "ERROR: CUDA torch selected but no nvidia wheels in the wheelhouse"; exit 1; \
    fi \
    && echo "wheelhouse ok: CUDA torch + nvidia wheels"

# ---------------------------------------------------------------------------
# Stage 2: runtime
# Installs only from the wheelhouse: no compiler, no git, no network, no pip
# cache, no model weights.
# ---------------------------------------------------------------------------
FROM python:3.11-slim

WORKDIR /app

# libsndfile1 is what soundfile (XTTS WAV output) links against. No ffmpeg:
# Debian's ffmpeg package drags in ~450 MB of libav*/mesa/sdl2 that nothing here
# uses — faster-whisper decodes through PyAV (`av.libs`, bundled FFmpeg) and the
# service never shells out to the ffmpeg CLI. Proven in measurements.md §7.7.
RUN apt-get update \
    && apt-get install -y --no-install-recommends libsndfile1 \
    && rm -rf /var/lib/apt/lists/*

COPY requirements.txt .

# Mount the wheelhouse instead of copying it: a COPY layer would keep all ~640 MB
# of wheels in the image history even after `rm -rf /wheels`, because deleting a
# file never shrinks the layer that added it.
#
# The `pip uninstall` at the end runs in the same layer as the install, so the
# 229 MB of gruut language packs pulled in by coqui-tts's `gruut[de,es,fr]` extra
# never survive into a committed layer. XTTS tokenizes its own languages; English
# plus de/es/fr synthesis and alignment pass without them (§7.7). The requirements
# pins stay as they are: deleting the lines alone would only let the resolver
# reinstall the packs, new and unpinned (§7.3).
RUN --mount=from=builder,source=/wheels,target=/wheels \
    pip install --no-cache-dir --no-index --find-links=/wheels -r requirements.txt \
    && pip uninstall -y gruut-lang-de gruut-lang-es gruut-lang-fr

# Application code and the per-speaker reference clips (weights live in the volume).
COPY main.py .
COPY aligner.py .
COPY render.py .
COPY ref.wav .
COPY speaker_refs ./speaker_refs
# Fail the build if a speaker reference clip is missing from the image.
RUN test -f ref.wav && test -f speaker_refs/stewie.wav
# Bundled caption font (Apache-2.0 Luckiest Guy + licence) for the server-side
# reel renderer; no runtime CDN fetch.
COPY fonts ./fonts

ENV PYTHONUNBUFFERED=1
ENV PYTHONDONTWRITEBYTECODE=1

EXPOSE 8000

CMD ["uvicorn", "main:app", "--host", "0.0.0.0", "--port", "8000"]
