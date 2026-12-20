# Architecture and internals

## Tech stack

| Layer | Technology |
|---|---|
| Frontend | React 19 + Vite 6 (JavaScript/JSX, no TypeScript), nginx in Docker |
| Backend API | Spring Boot 3.4, Java 17, Gradle 8.13 wrapper |
| TTS + rendering | FastAPI, Coqui XTTS v2 (`coqui-tts==0.27.1`), faster-whisper `base.en`, PyAV, Pillow, librosa, soundfile |
| Containers | Docker Compose (`web` :3000 → `backend` :8080 → `tts-api` :8000), portable CPU base + NVIDIA CUDA overlay |
| Dialogue LLM | Configurable via `LLM_PROVIDER`: OpenCode Go (default), OpenAI-compatible, Anthropic, Gemini, Azure OpenAI |
| PDF text extraction | PDF.js 7.0.447 vendored under `frontend/public/pdfjs/` |

## Architecture

```mermaid
flowchart LR
  subgraph Client["Browser"]
    UI["React UI + PDF.js 7.0.447"]
    Player["ReelPlayer + MP4 prefetch"]
  end

  subgraph API["Spring Boot 3.4 · Java 17 · :8080"]
    ReelCtrl["ReelController + ReelExportController"]
    ReelSvc["ReelService"]
    DialogueSvc["DialogueService + LRU cache"]
    VoiceSvc["VoiceService"]
    ExportSvc["ReelExportService"]
  end

  LLM["LLM provider (OpenCode Go default)"]

  subgraph TTS["TTS FastAPI :8000"]
    FastAPI["main.py"]
    XTTS["Coqui XTTS v2"]
    Whisper["faster-whisper base.en"]
    Renderer["Pillow + PyAV renderer"]
  end

  subgraph Storage["Volumes and assets"]
    Models["tts-models volume"]
    SynthCache["synth JSON cache"]
    VoiceStorage["voice_storage WAVs"]
    Output["output scratch"]
    Assets["frontend/src/assets (read-only)"]
  end

  UI -->|"POST /api/v1/reel/generate_reel or /stream"| ReelCtrl
  ReelCtrl --> ReelSvc
  ReelSvc --> DialogueSvc
  DialogueSvc -->|"chat completions"| LLM
  ReelSvc --> VoiceSvc
  VoiceSvc -->|"/synthesize_batch or /synthesize_batch_stream"| FastAPI
  FastAPI --> XTTS
  FastAPI --> Whisper
  FastAPI --> SynthCache
  SynthCache --- Models
  XTTS --- Models
  Whisper --- Models
  FastAPI --> Output
  VoiceSvc --> VoiceStorage
  Player -->|"POST /api/v1/reel/export"| ReelCtrl
  ReelCtrl --> ExportSvc
  ExportSvc -->|"POST /render_reel"| Renderer
  Renderer --> Assets
  Renderer --> Output
  ReelCtrl -->|"Reel JSON or NDJSON"| Player
  ExportSvc -->|"video/mp4"| Player
```

```mermaid
sequenceDiagram
  actor User
  participant UI as React UI
  participant API as Spring Boot
  participant LLM as LLM provider
  participant TTS as TTS FastAPI
  participant Render as render.py

  User->>UI: Notes and/or PDF text
  UI->>API: POST /api/v1/reel/generate_reel/stream
  API->>LLM: Chat completion (PETER/STEWIE script)
  LLM-->>API: Dialogue lines
  API-->>UI: NDJSON dialogues event
  API->>TTS: POST /synthesize_batch_stream
  loop lines in order
    TTS-->>API: NDJSON result (base64 WAV + word timings)
    API-->>UI: NDJSON segment event
    UI->>UI: Append segment and play progressively
  end
  API-->>UI: NDJSON done event
  UI->>API: POST /api/v1/reel/export (prefetch)
  API->>Render: POST /render_reel
  Render-->>API: video/mp4
  API-->>UI: MP4 blob ready for download
```

## How it works

1. **Input** — paste notes (optionally choose a scene starter) and/or attach a text PDF. PDF.js extracts the PDF text in the browser; typed notes and extracted text are combined into one prompt.
2. **Dialogue** — the backend sends the prompt to the configured `LLM_PROVIDER` (default OpenCode Go) and receives `/`-separated lines. Successful results are cached in a bounded 32-entry LRU.
3. **Parsing and batching** — `ReelService` splits `PETER:` / `STEWIE:` prefixes, drops pauses unless they follow an audience question, and sends the remaining speech lines with aligned speakers to the TTS service.
4. **Voice and alignment** — XTTS v2 synthesizes each line with the matching speaker reference clip; faster-whisper `base.en` produces word-level timings. Identical lines hit the on-disk synth cache. The streaming path yields each line's audio and timings as it becomes ready.
5. **Playback** — the frontend appends streamed segments to the 9:16 player, plays them at 1.5× with preserved pitch, highlights the active word, and satisfies the 60-second floor with a trailing pause if needed.
6. **Export** — once the stream completes, the browser prefetches `POST /api/v1/reel/export`; the renderer composites the background, portrait, scrim, and captions into an MP4 ready for the endcard download button.

## CPU and CUDA builds

- `compose.yaml` is the portable CPU stack: `petergriffin/tts-api:local-cpu`, built natively for `linux/arm64` (Apple Silicon) or `linux/amd64`, with PyTorch CPU wheels and no NVIDIA libraries.
- `compose.gpu.yaml` is the NVIDIA/AMD64 overlay: `petergriffin/tts-api:local-cuda`, PyTorch `+cu128` plus NVIDIA runtime wheels, and a GPU device reservation.
- The same ports, `.env`, and `tts-models` volume are shared, so switching stacks does not re-download models.
- CPU mode raises the browser stream deadline to 45 minutes, the backend voice read timeout to 30 minutes, and export to 20 minutes. CUDA mode keeps 10 / 5 / 5 minutes.
- `frontend/nginx.conf` has a 45-minute proxy ceiling so it does not cut a CPU request first. The backend's mode-specific async timeout still closes GPU streams at 10 minutes.
- Mode selection and Compose file layout are detailed in [`PROJECT_MAP.md`](PROJECT_MAP.md); user-facing timeouts are in [`CONFIGURATION.md`](CONFIGURATION.md#timeout-profiles).

## Project structure

```
.
├── backend/backend/              # Spring Boot 3.4 API (Java 17)
│   ├── src/main/java/org/petergriffin/backend/
│   │   ├── config/               # RestTemplate timeouts, local CORS
│   │   ├── dialogue/             # multi-provider LLM client + dialogue LRU cache
│   │   ├── prompt/               # Prompt wrapper + system settings
│   │   ├── reel/                 # Reel generation, streaming, MP4 export
│   │   ├── sequence/             # Sequence / WordSeqence model
│   │   ├── video/                # Video sequencing
│   │   └── voice/                # TTS client, artifacts, Voice/Pause
│   └── src/test/                 # 84 JUnit tests
├── frontend/
│   ├── public/pdfjs/             # Locally vendored PDF.js 7.0.447
│   ├── src/
│   │   ├── api/reel.js           # generate / stream / export clients
│   │   ├── assets/               # Character portraits, logo, background clips
│   │   ├── components/           # InputForm, Loading, ReelPlayer (+ CSS)
│   │   ├── styles/               # Global theme tokens
│   │   └── App.jsx               # Reel request lifecycle
│   ├── nginx.conf                # Same-origin /api proxy + streaming timeouts
│   └── Dockerfile
├── voice_service/                # FastAPI TTS + renderer (tts-api)
│   ├── main.py                   # XTTS v2, per-speaker latents, cache, routes
│   ├── aligner.py                # faster-whisper word timings
│   ├── render.py                 # Pillow + PyAV + librosa MP4 renderer
│   ├── test_render.py            # Renderer tests (unittest)
│   ├── ref.wav                   # PETER reference clip
│   ├── speaker_refs/             # stewie.wav reference clip
│   ├── fonts/                    # Bundled Luckiest Guy font + license
│   ├── requirements.txt
│   └── Dockerfile                # CPU or CUDA torch wheelhouse (TORCH_FLAVOR); no weights
├── scripts/                      # check / doctor / smoke / deploy / up / down / rollback / migrate
├── docs/
│   ├── ARCHITECTURE.md           # This file: stack, diagrams, structure, performance
│   ├── API.md                    # Backend and TTS HTTP API reference
│   ├── CONFIGURATION.md          # Environment variables, timeouts, LLM providers
│   ├── DEVELOPMENT.md            # Local development and commands
│   ├── PROJECT_MAP.md            # Deep internals, request flow, measurements
│   ├── RELEASE.md                # Deploy, verify, rollback
│   └── screenshots/              # desktop-home.png, mobile-home.png
├── voice_storage/                # Transient WAVs (deleted per request)
├── output/                       # TTS scratch output
├── compose.yaml                  # portable CPU base: web (3000), backend (8080), tts-api (8000)
├── compose.gpu.yaml              # NVIDIA/AMD64 CUDA overlay for tts-api (no macOS use)
├── package.json                  # Root scripts
├── AGENTS.md                     # Agent contract and commands
└── .env.example                  # Environment template
```

## Performance notes

Approximate measurements on the reference RTX host (CUDA XTTS, faster-whisper `base.en` on CPU); timings vary by hardware:

- XTTS v2 fresh synthesis: **~1.7–2 s per line** on CUDA; CPU fallback is much slower (**~8–10 s per line**).
- Persistent synth cache hit: **~0.05 s** per line; a fully cached reel returns in **~0.3–0.7 s**.
- Alignment: faster-whisper `base.en` about **0.7 s per line** on CPU.
- MP4 render: roughly **20–24 s for a 60 s reel** (480×854, 30 fps, H.264/AAC) on CPU; renders are serialized one at a time. Prefetch runs while the reel plays, so the MP4 is usually ready by the endcard.
- Clean `tts-api` start: first run ~2.5 min (~2 GB downloaded into `tts-models`); cached start on CUDA ~15–30 s.
- CUDA `tts-api` image: **~12.7 GB** on disk (model weights live in the volume, not the image). The CPU image is much smaller and builds natively for the host architecture.

### macOS / CPU performance

Macs run the portable CPU image inside Docker Desktop's Linux VM: there is no CUDA or GPU passthrough. XTTS synthesis is the slow part—on the test Apple Silicon host, one warm 2.3 s line took about 25 s, and a 10-segment stream took about 10 minutes. A full reel can therefore take 20–30+ minutes and the browser stream must stay open for it.

- The CPU stack defaults to a 45-minute browser stream, 30-minute voice read, and 20-minute export timeout. The ten-segment cut-off originally seen was the old fixed 10-minute Spring async timeout; both Spring and nginx have since been raised for CPU mode while GPU mode keeps 10 minutes.
- After a restart, loading cached XTTS + Whisper models into CPU memory takes roughly 1.5–2 minutes; `/health` stays `503 loading` until ready.
- The streaming UI starts playing as lines arrive; second runs of identical lines hit the persistent synthesis cache. Apple Silicon builds ARM64 natively (no `linux/amd64` emulation).

## Limitations and notes

- **Fan/demo project** — not affiliated with or endorsed by the rights holders of Family Guy. Character art, names, reference voice clips, and the XTTS v2 model carry their own terms; no commercial license is implied. Bundled PDF.js and font files retain their own licenses.
- **No database** — dialogue cache is in-memory and cleared on backend restart; the synth cache and models live in the `tts-models` volume; generated `voice_storage/` WAVs are deleted after each request.
- **Model download and image size** — the first start downloads ~2 GB into the `tts-models` volume; the CUDA image is ~12.7 GB and the CPU image is smaller. `docker compose down -v` (or `npm run down -- -v`) deletes the volume and forces the download again.
- **Macs are CPU-only** — Docker Desktop on macOS has no NVIDIA/CUDA passthrough. The app works with the native CPU image, but synthesis and export take noticeably longer than on an NVIDIA host; GPU acceleration on Mac would require a different native backend and is not part of this stack.
- **Server-side rendering is CPU-heavy** and limited to one render at a time; a client disconnect cancels its queued/running render.
- **PDFs are text-based only** — PDF.js extracts selectable text; scanned/image-only PDFs have no OCR and return a friendly error suggesting pasted text.
- **LLM access** — the active provider needs its own key; OpenCode Go also requires a Go/paid-covered model (free-tier models return `403`), and Azure OpenAI requires an endpoint and deployment. Provider settings are read at startup, so restart after changing `LLM_PROVIDER`.
- **English alignment** — the default `base.en` Whisper checkpoint is English-only.
- **Local single-host stack** — no hosted deployment is configured yet.

For deeper internals, request/response shapes, and measurements, see [`PROJECT_MAP.md`](PROJECT_MAP.md). For the agent workflow and verification contract, see [`../AGENTS.md`](../AGENTS.md).
