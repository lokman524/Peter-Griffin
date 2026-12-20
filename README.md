# Family Guy Reel Studio

Turn notes — or a PDF — into a voiced **Peter + Stewie** Family Guy-style conversation, rendered as a vertical 9:16 reel with word-level captions, a random gameplay background, and an MP4 download.

## Screenshots

![Family Guy Reel Studio desktop home page](docs/screenshots/desktop-home.png)

| Mobile home page |
|:---:|
| <img src="docs/screenshots/mobile-home.png" alt="Family Guy Reel Studio mobile home page" width="320" /> |

## What it does

- **Peter + Stewie dialogue** — an LLM turns notes or a PDF into a two-character script. OpenCode Go is the default; OpenAI-compatible, Anthropic, Gemini, and Azure OpenAI are also supported.
- **Two XTTS v2 voices** — PETER and STEWIE use separate reference clips, with word-level timings from faster-whisper `base.en`.
- **Streaming reel player** — lines start playing as they become ready: vertical 9:16 video, highlighted captions, 1.5× preserved-pitch playback, seek, volume, replay, and a random background.
- **MP4 export** — a server-side Pillow/PyAV renderer builds a 480×854 H.264/AAC video for download.
- **PDF input in the browser** — PDF.js extracts text from text-based PDFs locally (no upload, no OCR).
- **Runs on macOS, Windows, and Linux** — Docker builds a native CPU TTS image on Macs and hosts without NVIDIA; Windows/Linux AMD64 machines with Docker's NVIDIA runtime use CUDA automatically.

## Setup

### Prerequisites

- **Docker Desktop**, installed and running. No Java, Gradle, or Python installation is needed on the host.
  - macOS (Apple Silicon and Intel), Windows/Linux without NVIDIA: portable **CPU** TTS image.
  - Windows/Linux AMD64 with Docker's NVIDIA runtime: **CUDA** TTS image selected automatically.
- **Node.js 22+ and npm** for the helper commands below. They are not needed if you use raw Docker commands; `npm install` at the repo root is not required.
- A root `.env` with an LLM key. Copy the template and fill in `OPENCODE_API_KEY` (the default provider). Other providers and all options are described in [`docs/CONFIGURATION.md`](docs/CONFIGURATION.md).
  - OpenCode requires a Go/paid-covered model; the default `deepseek-v4.1-flash` is covered. A free-tier model returns `403`.
  - On Windows PowerShell, copy the template with `Copy-Item .env.example .env`.

### Start the stack

From the repo root, on macOS, Windows, or Linux:

```bash
cp .env.example .env        # then set OPENCODE_API_KEY
npm run deploy              # builds all images, starts the stack, checks health
# open http://localhost:3000
```

`npm run deploy` builds the frontend, backend, and TTS service inside Docker and chooses the right TTS build for the machine:

- **macOS / no NVIDIA:** CPU image `petergriffin/tts-api:local-cpu`, built for the host architecture.
- **Windows/Linux AMD64 with NVIDIA runtime:** CUDA image `petergriffin/tts-api:local-cuda` via the GPU overlay.
- Force a mode with `npm run deploy -- --cpu` or `npm run deploy -- --gpu`.

After the first deploy:

```bash
npm run up                  # start the existing images
npm run down                # stop the stack; keeps the model volume
```

- **First start** downloads about 2 GB of models (XTTS v2 + faster-whisper) into the `tts-models` volume. `/health` reports `503 loading` meanwhile; `npm run deploy` reports `loading` and waits up to 15 minutes. Later starts reuse the volume.
- **Rebuilds:** `npm run up` / `docker compose up -d` do not rebuild. After code changes, run `npm run deploy` (or add `--build` to the raw Docker command).
- **Never add `-v`** to a routine stop (`npm run down -- -v` or `docker compose down -v`): it deletes `tts-models`, forcing the ~2 GB download again.

Raw Docker equivalents, if you prefer not to use Node/npm:

```bash
# macOS / any CPU-only host (Windows or Linux without NVIDIA)
docker compose up -d --build
docker compose up -d
docker compose down

# Windows/Linux AMD64 with NVIDIA
docker compose -f compose.yaml -f compose.gpu.yaml up -d --build
docker compose -f compose.yaml -f compose.gpu.yaml up -d
docker compose -f compose.yaml -f compose.gpu.yaml down
```

Plain `docker compose` always runs the portable CPU stack; the `compose.gpu.yaml` overlay adds NVIDIA support. Both use the same `.env`, ports, and `tts-models` volume.

### Notes for macOS and CPU-only hosts

- Docker Desktop on a Mac runs Linux containers in a VM with no NVIDIA/CUDA passthrough, so synthesis and MP4 export run on the CPU. Expect a full reel to take minutes.
- `http://localhost:8000/health` reports `"device": "cpu"`.
- `npm run up` returns immediately, but the cached models still take roughly 1.5–2 minutes to load on CPU before `/health` becomes healthy; the web UI is reachable meanwhile.
- CPU-mode limits are raised so long reels can finish: 45 minutes for the browser stream, 30 minutes for a voice batch, and 20 minutes for export. GPU hosts keep their shorter defaults.
- Allow roughly 8 GB of memory for Docker Desktop and disk space for the CPU image plus ~2 GB of models.

### Local development

```bash
npm run setup               # install frontend dependencies
npm run dev                 # Vite on http://localhost:5173 (proxies /api → :8080)
```

Running the backend and TTS service directly, the CORS setup, and the full command list are in [`docs/DEVELOPMENT.md`](docs/DEVELOPMENT.md).

## Documentation

| Document | Contents |
|---|---|
| [`docs/CONFIGURATION.md`](docs/CONFIGURATION.md) | Environment variables, timeout profiles, and LLM provider setup |
| [`docs/API.md`](docs/API.md) | Backend and TTS HTTP API reference |
| [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) | Tech stack, diagrams, request flow, project structure, performance, and limitations |
| [`docs/DEVELOPMENT.md`](docs/DEVELOPMENT.md) | Local development and command reference |
| [`docs/PROJECT_MAP.md`](docs/PROJECT_MAP.md) | Deep internals, request/response details, and measurements |
| [`docs/RELEASE.md`](docs/RELEASE.md) | Deploy, verify, and rollback procedures |
| [`AGENTS.md`](AGENTS.md) | Agent workflow and verification contract |
