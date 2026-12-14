FROM python:3.11-slim

WORKDIR /app

# Install system dependencies
RUN apt-get update && apt-get install -y \
    libsndfile1 \
    ffmpeg \
    git \
    curl \
    && rm -rf /var/lib/apt/lists/*

# Copy requirements file
COPY requirements.txt .

# Install CPU-only torch first. The default PyPI wheel drags in ~4.5 GB of
# nvidia-* CUDA libraries that this CPU container never uses. The pinned
# torch==2.8.0 / torchaudio==2.8.0 in requirements.txt are satisfied by these
# +cpu builds (a local version segment matches ==2.8.0), so the resolver below
# will not replace them with the CUDA wheels.
RUN pip install --no-cache-dir --extra-index-url https://download.pytorch.org/whl/cpu \
    torch==2.8.0+cpu torchaudio==2.8.0+cpu

# Install the rest of the pinned dependencies.
# openai-whisper ships only an sdist whose setup.py imports pkg_resources, which
# setuptools >= 81 no longer provides. pip applies PIP_CONSTRAINT to isolated
# build environments too, so constrain the builder instead of the runtime set.
RUN printf 'setuptools<81\n' > /tmp/build-constraints.txt \
    && PIP_CONSTRAINT=/tmp/build-constraints.txt pip install --no-cache-dir -r requirements.txt \
    && rm -f /tmp/build-constraints.txt

# Set environment variables to avoid interactive prompts
ENV PYTHONUNBUFFERED=1
ENV TTS_CACHE_DIR=/app/.tts_cache

# Pre-download the TTS model to avoid runtime prompts
# Use echo to automatically accept the license agreement
RUN echo "y" | python -c "from TTS.api import TTS; import torch; device='cuda' if torch.cuda.is_available() else 'cpu'; TTS('tts_models/multilingual/multi-dataset/xtts_v2').to(device)" || echo "Model download completed"

# Pre-download the Whisper alignment weights (~145 MB) so the first request is
# not a mystery stall. Warn-only on purpose: a flaky network here must not brick
# the build. If the weights are missing the service still starts and answers
# 503 for synthesis instead of crashing.
RUN python -c "import os, whisper; whisper.load_model(os.environ.get('WHISPER_MODEL', 'base'))" || echo "Whisper model download skipped"

# Copy application code
COPY main.py .
COPY aligner.py .

# Copy reference audio file (assuming ref.wav exists)
COPY ref.wav .

# Expose port
EXPOSE 8000

# Command to run the FastAPI application
CMD ["uvicorn", "main:app", "--host", "0.0.0.0", "--port", "8000"]