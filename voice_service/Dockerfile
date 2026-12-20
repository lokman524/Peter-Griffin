# syntax=docker/dockerfile:1

# ---------------------------------------------------------------------------
# Stage 1: builder
# Resolves and builds every wheel once, with the compilers and a persistent pip
# cache. Nothing from this stage reaches the final image except /wheels.
# No model weights are downloaded here: they arrive at runtime into the
# tts-models volume (see compose.yaml).
#
# TORCH_FLAVOR picks the PyTorch build:
#   cpu  -> torch +cpu and CPU torchaudio (portable: linux/amd64 and linux/arm64)
#   cuda -> torch/torchaudio +cu128 + nvidia-* wheels (linux/amd64 only)
# compose.yaml builds the CPU image; compose.gpu.yaml selects CUDA instead.
# ---------------------------------------------------------------------------
FROM python:3.11-slim AS builder

ARG TORCH_FLAVOR=cpu
ARG TARGETARCH

WORKDIR /app

# Fail before downloading anything when the requested flavour cannot exist on
# the target architecture (PyTorch publishes no CUDA wheels for linux/arm64).
# /tmp/torch-variant.txt holds three lines: index URL, torch spec, torchaudio
# spec. On ARM64 the CPU torchaudio wheel has a plain "2.8.0" version (there is
# no 2.8.0+cpu build for aarch64), while torch itself is 2.8.0+cpu.
RUN case "${TORCH_FLAVOR}:${TARGETARCH}" in \
        cpu:amd64) \
            printf '%s\n' 'https://download.pytorch.org/whl/cpu' '2.8.0+cpu' '2.8.0+cpu' > /tmp/torch-variant.txt ;; \
        cpu:arm64) \
            printf '%s\n' 'https://download.pytorch.org/whl/cpu' '2.8.0+cpu' '2.8.0' > /tmp/torch-variant.txt ;; \
        cuda:amd64) \
            printf '%s\n' 'https://download.pytorch.org/whl/cu128' '2.8.0+cu128' '2.8.0+cu128' > /tmp/torch-variant.txt ;; \
        cuda:*) \
            echo "ERROR: TORCH_FLAVOR=cuda requires linux/amd64, but the build target is '${TARGETARCH}'" >&2; \
            exit 1 ;; \
        *) \
            echo "ERROR: TORCH_FLAVOR must be cpu or cuda (got '${TORCH_FLAVOR}' on '${TARGETARCH}')" >&2; \
            exit 1 ;; \
    esac

# Compilers are needed to build the remaining sdists (python-crfsuite, …).
# They stay in this discarded stage only.
RUN apt-get update \
    && apt-get install -y --no-install-recommends build-essential \
    && rm -rf /var/lib/apt/lists/*

COPY requirements.txt .

# The torch pins in the constraint file keep a transitive `torch` requirement on
# the exact wheel selected for this flavour instead of resolving to another
# build. (The old `setuptools<81` entry is gone with openai-whisper, whose sdist
# was the only thing that needed it.)
RUN torch_build=$(sed -n '2p' /tmp/torch-variant.txt) \
    && audio_build=$(sed -n '3p' /tmp/torch-variant.txt) \
    && printf 'torch==%s\ntorchaudio==%s\n' "$torch_build" "$audio_build" > /tmp/build-constraints.txt
ENV PIP_CONSTRAINT=/tmp/build-constraints.txt

# Selected torch first, from the matching PyTorch index. For CUDA, the nvidia-*
# runtime libraries it links against arrive as transitive dependencies and are
# carried into the wheelhouse below; the host passes libcuda through the nvidia
# container runtime at run time. The CPU flavour installs no nvidia packages.
RUN --mount=type=cache,target=/root/.cache/pip \
    index=$(sed -n '1p' /tmp/torch-variant.txt) \
    && torch_build=$(sed -n '2p' /tmp/torch-variant.txt) \
    && audio_build=$(sed -n '3p' /tmp/torch-variant.txt) \
    && pip install --extra-index-url "$index" "torch==$torch_build" "torchaudio==$audio_build"

# Build the wheelhouse. The filtered requirements file drops the torch/torchaudio
# lines so the bulk resolver cannot re-resolve them to a different build; the two
# selected wheels are downloaded explicitly instead. The assertions fail the
# build if the wheelhouse contains the other flavour or is missing the libraries
# that flavour needs.
RUN --mount=type=cache,target=/root/.cache/pip \
    index=$(sed -n '1p' /tmp/torch-variant.txt) \
    && torch_build=$(sed -n '2p' /tmp/torch-variant.txt) \
    && audio_build=$(sed -n '3p' /tmp/torch-variant.txt) \
    && grep -viE '^(torch|torchaudio)[=<>! ]' requirements.txt > /tmp/requirements-wheel.txt \
    && pip wheel --wheel-dir /wheels \
        --extra-index-url "$index" \
        -r /tmp/requirements-wheel.txt \
    && pip download --dest /wheels \
        --extra-index-url "$index" \
        "torch==$torch_build" "torchaudio==$audio_build" \
    && if [ "$TORCH_FLAVOR" = "cuda" ]; then \
        if ls /wheels | grep -qiE '^torch(audio)?-2\.8\.0\+cpu'; then \
            echo "ERROR: CPU-only torch wheels in the CUDA wheelhouse:"; \
            ls /wheels | grep -iE '^torch(audio)?-'; exit 1; \
        fi; \
        if ! ls /wheels | grep -qiE '^torch-2\.8\.0\+cu128'; then \
            echo "ERROR: missing CUDA torch wheel:"; ls /wheels | grep -i '^torch-'; exit 1; \
        fi; \
        if ! ls /wheels | grep -qiE '^torchaudio-2\.8\.0\+cu128'; then \
            echo "ERROR: missing CUDA torchaudio wheel:"; ls /wheels | grep -i '^torchaudio-'; exit 1; \
        fi; \
        if ! ls /wheels | grep -qi '^nvidia'; then \
            echo "ERROR: CUDA torch selected but no nvidia wheels in the wheelhouse"; exit 1; \
        fi; \
    else \
        if ls /wheels | grep -qiE '^torch(audio)?-2\.8\.0\+cu'; then \
            echo "ERROR: CUDA torch wheels in the CPU wheelhouse:"; \
            ls /wheels | grep -iE '^torch(audio)?-'; exit 1; \
        fi; \
        if ls /wheels | grep -qi '^nvidia'; then \
            echo "ERROR: nvidia wheels in the CPU wheelhouse:"; \
            ls /wheels | grep -i '^nvidia'; exit 1; \
        fi; \
        if ! ls /wheels | grep -qiE '^torch-2\.8\.0\+cpu'; then \
            echo "ERROR: missing CPU torch wheel:"; ls /wheels | grep -i '^torch-'; exit 1; \
        fi; \
        if ! ls /wheels | grep -qiE '^torchaudio-2\.8\.0(\+cpu)?-'; then \
            echo "ERROR: missing CPU torchaudio wheel:"; ls /wheels | grep -i '^torchaudio-'; exit 1; \
        fi; \
    fi \
    && echo "wheelhouse ok: ${TORCH_FLAVOR} torch wheels"

# ---------------------------------------------------------------------------
# Stage 2: runtime
# Installs only from the wheelhouse: no compiler, no git, no network, no pip
# cache, no model weights.
# ---------------------------------------------------------------------------
FROM python:3.11-slim

WORKDIR /app

# libsndfile1 is what soundfile (XTTS WAV output) links against. libgomp1
# provides the OpenMP runtime needed by the CPU torch/torchaudio wheels on
# ARM64 (the CUDA image happened to carry it transitively via nvidia wheels).
# No ffmpeg: Debian's ffmpeg package drags in ~450 MB of libav*/mesa/sdl2 that
# nothing here uses — faster-whisper decodes through PyAV (`av.libs`, bundled
# FFmpeg) and the service never shells out to the ffmpeg CLI. Proven in
# measurements.md §7.7.
RUN apt-get update \
    && apt-get install -y --no-install-recommends libsndfile1 libgomp1 \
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
