# Project Map

## What this is

A text-to-video generator. The user pastes text or uploads a PDF; the Spring Boot
API asks an LLM (OpenCode Go by default; also OpenAI-compatible, native Anthropic,
native Google Gemini, or Azure OpenAI via `LLM_PROVIDER`) to split it into a
Peter + Stewie dialogue (strictly PETER/STEWIE lines), sends each line with its speaker
to a Coqui XTTS v2 FastAPI service that voices PETER with `ref.wav` and STEWIE
with `speaker_refs/stewie.wav` and returns WAV audio **and** word timings
(Whisper, in that same service), and returns a reel (audio + word sequence) that
the React frontend renders with synced subtitles.

## Entry points

| App | Entry file | How it starts |
|---|---|---|
| Backend API | `backend/backend/src/main/java/org/petergriffin/backend/BackendApplication.java` | `./gradlew bootRun` or the `backend` compose service |
| TTS service | `voice_service/main.py` | `uvicorn main:app --port 8000` (compose service `tts-api`); models load from the `tts-models` volume in a background thread |
| Frontend (prod) | `frontend/src/main.jsx` → `App.jsx` → `InputForm.jsx` | `docker compose up` builds `frontend/Dockerfile` and nginx serves the bundle as the `web` service on `http://localhost:3000` (`/api` proxied to the backend) |
| Frontend (dev) | same | `npm run dev` — Vite on 5173, **dev only**, proxying `/api` to 8080 |

## Request flow

1. **Generate a reel** — `POST /api/v1/reel/generate_reel` with `{ promptContent }`
   1. `reel/ReelController.generateReel` → `reel/ReelService.createReel`
   2. `dialogue/DialogueService.GenerateDialogues` resolves `LLM_PROVIDER`
      (`opencode` default; case-insensitive aliases `openai-compatible`→`openai`,
      `claude`→`anthropic`, `google`→`gemini`, `azure`→`azure-openai`; unknown
      values fail with the allowed list before any request). It builds the
      provider-specific request and parses the native response:
      - **opencode** (default, unchanged): `POST` `OPENCODE_CHAT_URL` (default
        `https://opencode.ai/inference/go/openai/v1/chat/completions`), model
        `deepseek-v4.1-flash`, system+user `messages`,
        `Authorization: Bearer $OPENCODE_API_KEY`, fresh
        `x-opencode-session: ses_<uuid>` per call; parses
        `choices[0].message.content`.
      - **openai** (OpenAI-compatible: OpenAI, OpenRouter, Groq, DeepSeek, Mistral,
        Together, xAI, Ollama/vLLM): `OPENAI_CHAT_URL` (default
        `https://api.openai.com/v1/chat/completions`), `OPENAI_MODEL` default
        `gpt-4o-mini`, same messages body, `Authorization: Bearer`, no
        `x-opencode-session`; content may be a string or text-part array.
      - **anthropic** (native Messages API): `POST {ANTHROPIC_BASE_URL}/messages`
        (default base `https://api.anthropic.com/v1`), `ANTHROPIC_MODEL` default
        `claude-sonnet-4-5`, `ANTHROPIC_VERSION` default `2023-06-01`,
        `LLM_MAX_TOKENS` default `2048`; body `{model, max_tokens, system:
        promptSettings, messages:[{role:"user", content: promptContent}]}`; headers
        `x-api-key`, `anthropic-version`, `content-type`, `accept` only;
        concatenates `content[]` text blocks.
      - **gemini** (native Google Gemini): `POST {GEMINI_BASE_URL}/{model}:generateContent`
        (default base `https://generativelanguage.googleapis.com/v1beta/models`;
        trailing slashes stripped and optional `models/` model prefix removed),
        `GEMINI_MODEL` default `gemini-2.5-flash`, key `GEMINI_API_KEY` or fallback
        `GOOGLE_API_KEY` sent in the `x-goog-api-key` header (never URL query);
        body `{system_instruction:{parts:[{text: settings}]}, contents:[{role:"user",
        parts:[{text: content}]}], generationConfig:{maxOutputTokens: LLM_MAX_TOKENS}}`;
        parses `candidates[0].content.parts[].text`, reports
        `promptFeedback.blockReason`/missing candidates clearly.
      - **azure-openai**: `POST {endpoint}/openai/deployments/{deployment}/chat/completions?api-version={version}`
        (`AZURE_OPENAI_ENDPOINT`, `AZURE_OPENAI_DEPLOYMENT` required;
        `AZURE_OPENAI_API_VERSION` default `2024-10-21`), body uses deployment as
        `model`, header `api-key` (no `Authorization`).

      All providers share `OPENCODE_CONNECT_TIMEOUT_MS`/`OPENCODE_READ_TIMEOUT_MS`
      and send `OPENCODE_USER_AGENT`; only OpenCode sends `x-opencode-session`.
      Missing keys/endpoints fail naming the active provider and env var
      (`OPENCODE_API_KEY`, `OPENAI_API_KEY`, `ANTHROPIC_API_KEY`, `GEMINI_API_KEY`,
      `AZURE_OPENAI_API_KEY`/endpoint/deployment) with no request; error bodies
      redact the configured key and common token patterns (`oc_sk_...`, `sk-ant-...`,
      `sk-...`, `AIza...`, `gsk_...`, `xai-...`, `Bearer <token>`) and are capped;
      prompt content/session/key are never logged. A line containing `*` is treated
      as a pause. Successful results are kept in a bounded in-memory access-order
      **LRU cache (32 entries)** keyed by `(promptContent, promptSettings)` and
      returned as fresh copies; failures are not cached, the provider config is
      fixed per process, and a restart clears the cache.
   3. `voice/VoiceService.synthesizeBatch` posts all speech lines in one
      `POST {VOICE_URL}/synthesize_batch`
      (`{lines, language: "en", speakers: ["PETER"|"STEWIE", ...]}`; the
      `speakers` field is aligned 1:1 with the lines and omitted by the
      legacy/default overload, which means all PETER) and gets
      `{results: [{audio_base64, media_type, duration, words}, ...]}` in input
      order. Every clip is validated (`audio/wav` + RIFF/WAVE), decoded to
      `VOICE_STORAGE/{uuid}.wav`, and its `words` mapped into the reel's
      `WordSeqence` — the TTS service owns alignment, the backend does not align
      anything. Blank lines carry no audio; `*` becomes a pause. The batch POST
      uses `app.api.voice-read-timeout-ms` (code default **300000 ms**; the CPU
      compose stack raises it to **1800000 ms**, CUDA overlay keeps 300000 ms) so
      a slow CPU batch finishes as one request; `VOICE_READ_TIMEOUT_MS` /
      `VOICE_CONNECT_TIMEOUT_MS` override it.
   4. `ReelService` parses only PETER/STEWIE speaker prefixes (`PETER`,
      `STEWIE`, `PETER GRIFFIN`, `STEWIE GRIFFIN`, case-insensitive) and strips
      them before TTS; an unknown speaker label is kept in the text and falls
      back to PETER. `ReelService` resolves each returned filename
      under `VOICE_STORAGE` (a missing artifact is a hard failure, never a
      skip), builds `Voice(path, line, wordSeqence, speaker)`, and deletes every
      file the request produced in a `finally` block.
   5. `Reel` (dialogues + `Video` sequence) is serialized back to the browser.
      Failures are stage-tagged: `502 {stage: "dialogue"|"voice"}`, `500 {stage: "reel"}`.
2. **Stream a reel** — `POST /api/v1/reel/generate_reel/stream` with the same
   `{ promptContent }` returns `application/x-ndjson`:
   - the dialogue stage still runs before headers, so its failure stays
     `502 {stage: "dialogue"}`;
   - events are `{"type":"dialogues","dialogues":[...]}`,
     `{"type":"segment","index":n,"element":{"content":{...}}}` in sequence order
     (pauses as soon as reached, voice segments as `/synthesize_batch_stream`
     yields them), then `{"type":"done"}`;
   - a failure after streaming starts becomes
     `{"type":"error","stage":"voice"|"reel","message":...}` and ends the stream
     without `done`; artifacts are deleted on every path including a client
     disconnect;
   - the frontend consumes NDJSON, rejects stream-level errors and a clean EOF
     without `done` as `ReelApiError` with no HTTP status (only real non-OK HTTP
     responses carry one), and a failed stream keeps the already-streamed player
     marked incomplete so it shows a neutral stopped state rather than the
     success endcard.
3. **Direct TTS** — `POST http://localhost:8000/synthesize` with
   `{text, language?, speaker?}` returns
   `{audio_base64, media_type: "audio/wav", duration, words}`;
   `POST /synthesize_batch` with `{lines, language, speakers?}` returns
   `{"results": [...]}` in input order; `POST /synthesize_batch_stream` with the
   same body streams one NDJSON event per line in input order as each is ready —
   `{"index": n, "result": {...}}` or `{"index": n, "error": "..."}` ending the
   stream. Speaker support: `speaker` (single) / `speakers` (batch, aligned
   with `lines`) accept `PETER` or `STEWIE` case-insensitively, default `PETER`;
   an unsupported speaker or a `speakers` length that does not match `lines`
   returns `400` before any model or stream work (`/` takes a `speaker` query
   param and `/get_voice` takes `{text, speaker?}`). Cache hits skip both models; misses synthesize serially under
   `_tts_lock` while a dedicated Whisper worker aligns, and the streaming path
   starts line N+1's synthesis on a synth worker while line N aligns so line N
   yields immediately on alignment. `GET /` with no `text` returns
   `{"message": ..., "status": "healthy"}` (`GET /?text=...` still streams a raw
   WAV); `GET /health` also reports `provider` (`xtts_v2`), the active `device`
   and the Whisper model name, and the optional `language` (default `en`) is
   passed to both XTTS and the aligner. Until both models are loaded, `/health`
   answers `503` with `{"status": "loading" | "degraded", ...}` and the synthesis
   endpoints answer `503` instead of queueing behind the bootstrap — including
   in the window where XTTS is ready but Whisper is not.
4. **Frontend** — `InputForm.jsx` extracts PDF text in the browser (PDF.js
   vendored under `frontend/public/pdfjs/`, served same-origin), `App.jsx` calls
   `api/reel.js` and renders `ReelPlayer.jsx`, which plays
   the sequence in order at a fixed 1.5× with preserved (original) pitch and
   highlights the spoken word; the MP4 export mirrors that (1.5×, pitch
   preserved). Reels are Peter +
   Stewie only: `ReelPlayer.jsx` maps only `PETER` (`characters/peter.png`) and
   `STEWIE` (`characters/stewie.png`) to portraits/handles and normalizes any
   unknown or missing speaker to `PETER`; the server-side MP4 renderer uses the
   same two-portrait allowlist (`voice_service/render.py` `SPEAKER_FILES`) with
   the same `PETER` fallback.

## TTS service (`tts-api`): models and startup

- **Models live in the `tts-models` volume** mounted at `/models`, never in the
  image: the build downloads no weights. `TTS_HOME=/models` holds XTTS v2 under
  `/models/tts/tts_models--multilingual--multi-dataset--xtts_v2/` — on
  `coqui-tts==0.27.1` those files are fetched by URL, not through the Hub, so
  `HF_HOME=/models/hf` stays empty until Whisper runs. `HF_HOME` holds the
  faster-whisper checkpoint (`hub/models--Systran--faster-whisper-base.en`,
  ≈141 MB); `XDG_CACHE_HOME=/models/cache` catches the remaining caches.
  `COQUI_TOS_AGREED=1` accepts the XTTS licence non-interactively (without it the
  container blocks on `input()`).
- **First run downloads, later runs reuse.** An empty volume means
  `xtts: downloading…` → `xtts: ready in 148.3s` → `whisper model loaded:
  base.en (cpu)` and ≈2.0 GB in the volume (≈2.5 min total). A cached `restart`
  or `down` + `up -d` logs no download and is healthy in ≈15–30 s (recent CUDA
  restart: `xtts: ready on cuda in 12.8s`, Whisper loaded ~0.6 s later,
  `/health` 200 ~2 s after that).
- **GPU/CUDA and CPU image flavours.** `voice_service/Dockerfile` takes
  `TORCH_FLAVOR=cpu|cuda`. The CPU flavour installs
  `torch==2.8.0+cpu` / `torchaudio==2.8.0+cpu` from the PyTorch CPU index, has no
  nvidia wheels and builds for `linux/amd64` and `linux/arm64`. The CUDA flavour
  installs the existing `torch==2.8.0+cu128` / `torchaudio==2.8.0+cu128` plus
  nvidia runtime wheels and intentionally fails early unless the target is
  `linux/amd64` (PyTorch publishes no ARM64 CUDA wheels). The wheelhouse checks
  reject the wrong torch flavour, missing nvidia wheels for CUDA, and any
  nvidia wheels in the CPU image.
  - `compose.yaml` is the portable **CPU** stack: image
    `petergriffin/tts-api:local-cpu`, `TORCH_FLAVOR=cpu`, no GPU reservation,
    `TTS_DEVICE=cpu`, backend defaults 2700 s browser stream (Spring async) / 1800 s voice / 1200 s export. It works on
    macOS (Docker Desktop's Linux VM has no NVIDIA passthrough), Windows and
    Linux, and builds natively on Apple Silicon (no `platform`/amd64 emulation).
  - `compose.gpu.yaml` is the NVIDIA overlay: image
    `petergriffin/tts-api:local-cuda`, `TORCH_FLAVOR=cuda`, reserves one NVIDIA
    GPU (`deploy.resources.reservations.devices`), sets `TTS_DEVICE=auto`, and
    restores backend defaults 600 s browser stream / 300 s voice / 300 s export. Both stacks share
    ports, `.env` and the `tts-models` volume, so switching modes does not
    re-download models.
  - `frontend/nginx.conf` sets `proxy_read_timeout`/`proxy_send_timeout` to
    2700 s as a transport ceiling above the maximum CPU backend limit. GPU
    streams still end at 600 s because Spring's mode-specific async timeout is
    the effective browser-facing limit.
  - `_resolve_device()` uses CUDA when torch can initialise a device and falls
    back to CPU otherwise; `/health` reports the actual `device`, and an explicit
    `TTS_DEVICE=cuda` that cannot initialise fails into `degraded` instead of
    silently downgrading. `TTS_DEVICE=cpu` forces CPU. `WHISPER_DEVICE` defaults
    to `cpu` (`compute_type="int8"`; `cuda` opts into CTranslate2 `float16` and
    its own CUDA/cuDNN requirements) so Whisper stays off the GPU and XTTS keeps
    the card.
  - `scripts/lib/stack.mjs` selects the configuration: `--gpu`/`--cpu` override;
    otherwise AMD64 + an `nvidia` Docker runtime selects CUDA, and everything
    else (including every Mac) selects CPU. `npm run deploy` / `up` / `down` /
    `rollback` use it; raw `docker compose -f compose.yaml` is always CPU and
    raw CUDA adds `-f compose.gpu.yaml`.
- **Persistent synthesis cache.** `SYNTH_CACHE_DIR` (default
  `/models/cache/synth`, compose sets the same, inside the `tts-models` volume)
  stores one `{sha256}.json` per voiced line with base64 WAV, duration and word
  timings. The key covers cache version `v3`, exact text, language, speaker
  (`PETER`/`STEWIE`), XTTS model, `WHISPER_MODEL`, SHA-256 of that speaker's
  reference clip and the XTTS voice settings, so changing the alignment model,
  a reference clip, the speaker or settings cannot return stale audio/words and
  the same text voiced by PETER vs STEWIE produces distinct cache entries.
  Writes are atomic (`*.tmp` + replace); reads are best-effort
  (missing/corrupt/unwritable entries warn and recompute). Stale `*.tmp` files
  older than an hour are swept at startup like the output scratch directory;
  existing `{key}.json` entries are **unbounded** (no entry cap) and are reclaimed
  by deleting the directory (`docker compose exec tts-api rm -rf
  /models/cache/synth`). Older `v2` entries are simply ignored (cache miss).
- **Background bootstrap.** `TTS(...)` is built in a daemon thread from the
  startup handler, not at import time, so uvicorn listens immediately. `/health`
  reports `loading` → `healthy` (200) or `degraded` (503 with a `detail`), tracked
  independently for XTTS and Whisper. Log markers: `xtts: downloading…`,
  `xtts: speaker latents ready for PETER in <s>`,
  `xtts: speaker latents ready for STEWIE in <s>`, `xtts: ready in <s>`,
  `whisper model loaded: <name> (<device>)`. Latents are precomputed per
  speaker (`_speaker_latents: dict`); if one speaker's latents fail, only that
  speaker falls back to `tts_to_file(speaker_wav=<its reference>)`.
- **Alignment is `faster-whisper==1.2.1`** on CPU by default (`WHISPER_DEVICE`
  defaults to `cpu`, `compute_type="int8"`; `WHISPER_DEVICE=cuda` uses
  CTranslate2 `float16`); `WHISPER_MODEL` is set to `base.en` in compose (code
  default the same) → `Systran/faster-whisper-base.en`, ≈0.7 s per line; a value
  containing `/` is used as an explicit HF repo id. It is also part of the synth
  cache key. `POST /synthesize`'s `language` reaches `align()`, but the `base.en`
  checkpoint is English-only: faster-whisper logs
  `The current model is English-only but the language parameter is set to 'de';
  using 'en' instead.` and `words` for non-English audio stay English text. The
  product path never sends a language.
- **Speaker references**: `PETER` → `voice_service/ref.wav`, `STEWIE` →
  `voice_service/speaker_refs/stewie.wav`. Both are trimmed 24 s, ~1.15 MB, mono
  24 kHz 16-bit PCM clips (Peter's `ref.wav` was 86 MB / 8:09 stereo 44.1 kHz
  before trimming) and both files are copied into the `tts-api` image
  (`Dockerfile` builds fail if either is missing).
- **Measured timings** (2026-12-15, this host, `/health` → `device: cuda`,
  `whisper: base.en` on CPU): fresh 5-line `/synthesize_batch_stream` returned
  segment 0 at **2.8 s**, then +1.6 s / +1.9 s / +1.5 s / +1.5 s, total **9.2 s**;
  the identical cached repeat returned segment 0 at 55 ms and all 5 by 73 ms.
  Through the backend `:3000` stream, OpenCode dialogue took 21.4 s, the first
  segment followed 1.46 s later (2.9 s after dialogues), and 3 segments + `done`
  completed in order at 25.2 s. CPU fallback costs ~10 s/line (~17 lines ≈170 s);
  the CUDA overlay keeps the 300 s voice timeout, while the portable CPU stack
  defaults to 1800 s because a Mac/CPU Docker VM measured about 25 s per 2.3 s
  line. A 10-segment Mac stream took ~10 minutes and was cut off by the old
  fixed 10-minute Spring async timeout (`AsyncRequestTimeoutException` logged
  after the response was committed), which is why the browser stream now gets
  2700 s on CPU only while CUDA keeps 600 s.
- The CUDA image is `petergriffin/tts-api:local-cuda`, ≈12.7 GB on disk with the
  CUDA torch/torchaudio and nvidia runtime libraries (`docker image inspect .Size`
  = 12,720,335,757 B on the reference host), with no model weights in it. The
  CPU image is `petergriffin/tts-api:local-cpu`: no nvidia libraries, much
  smaller, and built natively for the host architecture (arm64 on Apple
  Silicon). Exact image size depends on architecture.

## Key files

| Area | File |
|---|---|
| Reel orchestration | `backend/backend/src/main/java/org/petergriffin/backend/reel/ReelService.java` |
| LLM dialogue split (providers + LRU cache) | `backend/backend/src/main/java/org/petergriffin/backend/dialogue/DialogueService.java`, `LlmProvider.java` |
| TTS client + storage | `backend/backend/src/main/java/org/petergriffin/backend/voice/VoiceService.java` |
| Voice value object | `backend/backend/src/main/java/org/petergriffin/backend/voice/Voice.java` (`audioData`, `transcription`, `wordSeqence`) |
| Word timings (faster-whisper `base.en`) | `voice_service/aligner.py` |
| Config / timeouts | `backend/backend/src/main/resources/application.properties`, `backend/backend/src/main/java/org/petergriffin/backend/config/config.java` |
| Dev CORS | `backend/backend/src/main/java/org/petergriffin/backend/config/WebConfig.java` |
| TTS model, `/synthesize*`, synth cache | `voice_service/main.py` (XTTS v2 via `coqui-tts==0.27.1`; per-speaker refs `ref.wav` (PETER) and `speaker_refs/stewie.wav` (STEWIE), per-speaker latents) |
| API client | `frontend/src/api/reel.js` |
| UI components | `frontend/src/components/` (`InputForm`, `Loading`, `ReelPlayer`) |
| Playback + word highlight | `frontend/src/components/ReelPlayer.jsx` |
| Prod web serving | `frontend/nginx.conf`, `frontend/Dockerfile` |
| Container wiring | `compose.yaml`, `compose.gpu.yaml`, `scripts/lib/stack.mjs`, `backend/backend/Dockerfile`, `voice_service/Dockerfile` |

## Data model

No database. In-memory/on-disk only:

- `Prompt` — `promptContent` + `promptSettings` (LLM system message); the
  wrapper appended to `promptContent` requires a strictly Peter + Stewie
  conversation with `PETER`/`STEWIE` labels, so editing it changes the dialogue
  cache key naturally
- `Reel` — `List<String> dialogues` + `Video`
- `Video` → `Sequence` → `SequenceElement` — either a `Voice` (transcription,
  `WordSeqence`, `audioData`, `speaker` = `PETER`/`STEWIE`) or a `Pause`
- `WordSeqence` (spelling kept on purpose) → `WordSequenceElement` — word +
  start/end seconds, clip-relative floats taken from Whisper
- Generated audio: `voice_storage/{uuid}.wav`, deleted per request, so the
  directory is empty once a reel finishes
- Dialogue cache: process-local in-memory access-order LRU (max 32) keyed by
  `(promptContent, promptSettings)`, immutable line snapshots, successful calls
  only; provider config is fixed per process, cleared on backend restart
- Synth cache: `SYNTH_CACHE_DIR/{sha256}.json` in the `tts-models` volume, one
  WAV + duration + words entry per (text, language, speaker, ref hash,
  settings) key; best-effort atomic writes, unbounded entry count

## Commands

| Command | Does |
|---|---|
| `npm run setup` | install frontend dependencies |
| `npm run dev` | Vite dev server on 5173 (dev only) |
| `npm run up` | portable CPU `docker compose ... up -d` by default; auto-selects CUDA on AMD64+NVIDIA (or `-- --cpu` / `-- --gpu`); reuses built images (no rebuild) |
| `npm run down` | stop the stack without removing `tts-models` (extra args pass through, e.g. `-- -v` is destructive) |
| `npm run deploy` | build + start the auto-selected mode (`up -d --build`), wait up to 15 min for backend/TTS health (reports `loading` while models download), record commit |
| `npm run rollback -- --yes` | redeploy the previously recorded commit, using that commit's legacy compose files when needed |
| `docker compose up -d --build` | raw portable CPU stack (macOS/Windows/Linux); rebuilds and starts `web`, `backend`, `tts-api` |
| `docker compose -f compose.yaml -f compose.gpu.yaml up -d --build` | raw NVIDIA/CUDA stack (AMD64 + nvidia runtime) |
| `npm run check` | frontend lint+build (Linux-safe), backend tests (fails if 0 execute), python syntax (`compileall voice_service`) |
| `npm run doctor` | consistency, toolchain, and selected stack mode (`CPU`/`CUDA`) checks |
| `npm run smoke` | probe ports 8080 and 8000 |

## Environment

| Variable | Purpose | Required |
|---|---|---|
| `LLM_PROVIDER` | active dialogue provider: `opencode` (default), `openai`, `anthropic`, `gemini`, `azure-openai`; case-insensitive aliases `openai-compatible`, `claude`, `google`, `azure` | no (default `opencode`) |
| `LLM_MAX_TOKENS` | output-token limit (`max_tokens` Anthropic, `maxOutputTokens` Gemini); default `2048` | no |
| `OPENCODE_API_KEY` | OpenCode personal key (`oc_sk_...`), `Authorization: Bearer` | yes when `LLM_PROVIDER=opencode` (checked at request time) |
| `OPENCODE_CHAT_URL` | OpenCode chat endpoint; default `https://opencode.ai/inference/go/openai/v1/chat/completions` | no |
| `OPENCODE_MODEL` | OpenCode chat model; default `deepseek-v4.1-flash` (must be Go/paid-covered) | no |
| `OPENCODE_USER_AGENT` | `User-Agent` sent to every LLM provider; default `peter-griffin/1.0` | no |
| `OPENCODE_CONNECT_TIMEOUT_MS` / `OPENCODE_READ_TIMEOUT_MS` | shared LLM connect/read timeouts; defaults `10000` / `120000` | no |
| `OPENAI_API_KEY` | OpenAI-compatible key, `Authorization: Bearer` | yes when `LLM_PROVIDER=openai` |
| `OPENAI_CHAT_URL` | OpenAI-compatible chat endpoint; default `https://api.openai.com/v1/chat/completions` | no |
| `OPENAI_MODEL` | OpenAI-compatible model; default `gpt-4o-mini` | no |
| `ANTHROPIC_API_KEY` | Anthropic key, `x-api-key` | yes when `LLM_PROVIDER=anthropic` |
| `ANTHROPIC_MODEL` | Anthropic model; default `claude-sonnet-4-5` | no |
| `ANTHROPIC_BASE_URL` | Anthropic API base (`/messages` appended); default `https://api.anthropic.com/v1` | no |
| `ANTHROPIC_VERSION` | Anthropic `anthropic-version` header; default `2023-06-01` | no |
| `GEMINI_API_KEY` | Google Gemini key, `x-goog-api-key` header | yes when `LLM_PROVIDER=gemini` (unless `GOOGLE_API_KEY` set) |
| `GOOGLE_API_KEY` | fallback Gemini key when `GEMINI_API_KEY` is empty | no |
| `GEMINI_MODEL` | Gemini model; default `gemini-2.5-flash` (optional `models/` prefix stripped) | no |
| `GEMINI_BASE_URL` | Gemini API base; default `https://generativelanguage.googleapis.com/v1beta/models` | no |
| `AZURE_OPENAI_API_KEY` | Azure OpenAI key, `api-key` header | yes when `LLM_PROVIDER=azure-openai` |
| `AZURE_OPENAI_ENDPOINT` | Azure resource endpoint, e.g. `https://RESOURCE.openai.azure.com` | yes when `LLM_PROVIDER=azure-openai` |
| `AZURE_OPENAI_DEPLOYMENT` | Azure deployment name (also sent as `model`) | yes when `LLM_PROVIDER=azure-openai` |
| `AZURE_OPENAI_API_VERSION` | Azure `api-version` query value; default `2024-10-21` | no |
| `GITHUB_TOKEN` | passed to the backend; legacy GitHub Models path is unused | compose sets it |
| `VOICE_URL` | TTS base URL (`http://tts-api:8000` in compose) | yes |
| `VOICE_STORAGE` | directory the backend writes/reads generated WAV files in | yes |
| `VOICE_CONNECT_TIMEOUT_MS` | backend TTS connect timeout in ms (default `5000`) | no |
| `STREAM_ASYNC_TIMEOUT_MS` | browser-facing `/generate_reel/stream` deadline (Spring `spring.mvc.async.request-timeout`); code default `600000`, CPU compose default `2700000`, CUDA overlay default `600000`; explicit value wins | no |
| `VOICE_READ_TIMEOUT_MS` | backend TTS read timeout in ms; compose CPU default `1800000`, CUDA overlay default `300000` (covers one `/synthesize_batch`); explicit value wins in either mode | no |
| `EXPORT_READ_TIMEOUT_MS` | backend `/render_reel` read timeout in ms; compose CPU default `1200000`, CUDA overlay default `300000`; explicit value wins | no |
| `WHISPER_MODEL` | alignment checkpoint for faster-whisper; compose sets `base.en` → `Systran/faster-whisper-base.en`, a value with `/` is an explicit HF repo id; part of the synth cache key | compose sets it |
| `WHISPER_DEVICE` | faster-whisper device; default `cpu` (`int8`), `cuda` opts into CTranslate2 `float16` | no |
| `TTS_DEVICE` | XTTS device request: `auto` (CUDA when available, else CPU; fails loud if explicitly `cuda` and unavailable), `cpu`; base compose sets `cpu`, CUDA overlay sets `auto` | compose sets `cpu`, overlay sets `auto` |
| `SYNTH_CACHE_DIR` | persistent synth cache dir; default and compose `/models/cache/synth` (in `tts-models` volume) | compose sets it |
| `TTS_HOME` | Coqui model dir; compose sets `/models` (XTTS v2 lands in `/models/tts/…`) | compose sets it |
| `HF_HOME` | Hub cache; compose sets `/models/hf` (faster-whisper checkpoint) | compose sets it |
| `XDG_CACHE_HOME` | other model/tool caches; compose sets `/models/cache` | compose sets it |
| `COQUI_TOS_AGREED` | `1` accepts the XTTS licence without a prompt; without it the container blocks on `input()` | compose sets it |
| `OUTPUT_DIR` | scratch directory the TTS service writes per-request WAVs in and sweeps stale files from (default `/app/output/tmp`) | no |
| `VITE_API_BASE_URL` | frontend API base; empty means same-origin (nginx or the Vite proxy) | no |

## Deploy

| Target | How |
|---|---|
| Local / single host (macOS, Windows, Linux) | `npm run deploy` ⇒ `http://localhost:3000`. Auto-selects CPU on macOS/everything without NVIDIA and CUDA on AMD64 hosts whose Docker engine advertises the `nvidia` runtime (`-- --cpu` / `-- --gpu` override) — see `docs/RELEASE.md` |
| Raw portable CPU host | `docker compose up -d --build` ⇒ same URLs, native CPU image `local-cpu`, no GPU device request |
| Raw NVIDIA/AMD64 host | `docker compose -f compose.yaml -f compose.gpu.yaml up -d --build` ⇒ same URLs, CUDA image `local-cuda`, `driver: nvidia` |
| Hosted | not configured yet |

## Gotchas

- **Java 8 is the default `java` on this machine.** The build needs JDK 17
  (`build.gradle` toolchain). Set `JAVA_HOME` to a 17 JDK before running Gradle.
- **Docker Desktop is installed**, but older shells may still not have `docker` on
  PATH: prepend its directory for the current shell,
  `$env:Path = "$env:LOCALAPPDATA\Programs\DockerDesktop\resources\bin;$env:Path"`;
  restarting the shell is the permanent fix. Do not call `docker.exe` by full path —
  that breaks `docker-credential-desktop` lookups, which live on PATH too.
- **Backend tests need `useJUnitPlatform()`** on the `test` task in
  `backend/backend/build.gradle`; `npm run check` fails when zero tests execute.
- **CI runs on every branch** (`.github/workflows/ci.yml` → `check` + `docker`), so
  only a human push can confirm a run, and Actions must be enabled in the repo
  settings.
- **The backend image uses `eclipse-temurin:17-*`**; the old `openjdk:` tags no
  longer exist, so `backend/backend/Dockerfile` must not go back to them.
- **Local CORS allows `http://localhost:5173` (Vite dev) and
  `http://localhost:3000` (nginx single-origin stack)** (`config/WebConfig.java`,
  no wildcard). Unknown origins are still rejected by the negative preflight; a
  new local origin has to be added there explicitly. Production should be
  same-origin and needs no CORS at all.
- **Audio is deleted after each request** (`ReelService` `finally` →
  `VoiceService.deleteArtifact`), so `voice_storage/` should be empty after a
  successful reel. The TTS service also unlinks its own
  `/app/output/tmp/{uuid}.wav` per request.
- **The `tts-api` build downloads no weights.** XTTS v2 (~1.7 GB) and the
  faster-whisper `base.en` checkpoint (~141 MB, ≈2.0 GB together) are fetched on
  the first start into the `tts-models` volume (`docker volume ls` →
  `peter-griffin_tts-models`). That first start takes ≈2.5 min (`xtts: ready in
  148.3s` plus the Whisper fetch) and `/health` answers 503 `loading` in
  milliseconds meanwhile; later starts download nothing and are healthy in ≈15–30 s.
- **`compose.yaml` is CPU; NVIDIA support is the `compose.gpu.yaml` overlay.**
  The base stack has no `deploy` GPU reservation and sets `TTS_DEVICE=cpu`;
  `docker compose config` therefore has no `devices` entry. Adding
  `-f compose.gpu.yaml` adds `driver: nvidia` and flips the image/build arg to
  CUDA. `npm run deploy` / `up` / `down` / `rollback` select this automatically
  (AMD64 + nvidia runtime → CUDA, everything else → CPU; `--cpu`/`--gpu` force).
  Plain `docker compose up` on an NVIDIA host now runs CPU unless the overlay is
  added; that is the portability tradeoff.
- **macOS runs a native CPU image.** Docker Desktop for Mac (Apple Silicon or
  Intel) cannot pass an NVIDIA GPU into Linux containers, and PyTorch has no
  CUDA wheels for Linux ARM64. `TORCH_FLAVOR=cuda` fails the build early with an
  architecture error; the default `TORCH_FLAVOR=cpu` installs `+cpu` wheels and
  works on arm64/amd64. CPU synthesis is much slower than the CUDA host; the CPU
  stack's 2700 s stream / 1800 s voice / 1200 s export defaults and 15-minute
  deploy health wait cover first model loading and long reels (which can take
  minutes on a Mac). `--gpu` on a Mac/ARM engine is rejected before Compose
  runs. The `compose.cpu.yaml` file was retired (rollback still recognises it in
  old commits).
- **Browser-facing stream timeout and backend/nginx defaults differ by stack.**
  Spring reads `spring.mvc.async.request-timeout=${STREAM_ASYNC_TIMEOUT_MS:600000}`.
  `compose.yaml` sets `STREAM_ASYNC_TIMEOUT_MS=2700000` (45 min) for CPU;
  `compose.gpu.yaml` restores `600000` (10 min) so GPU behaviour is unchanged.
  nginx's `proxy_read_timeout`/`proxy_send_timeout` are 2700 s ceilings for the
  longest CPU wait; they are not the effective GPU limit because the backend
  closes at 600 s. A request that hits the Spring async timeout after headers
  are committed produces `AsyncRequestTimeoutException`, ends HTTP 200 without
  a `done` event, and the UI reports how many segments streamed.
- **Backend voice/export timeouts also differ by stack.** Code defaults are
  300 s (`app.api.voice-read-timeout-ms`) and 300 s export; `compose.yaml` sets
  `1800000`/`1200000` ms for CPU hosts and `compose.gpu.yaml` restores
  `300000`/`300000` ms for CUDA. `createReel` posts the whole reel to
  `/synthesize_batch` in one request, so a slow CPU reel can take minutes.
  Explicit `STREAM_ASYNC_TIMEOUT_MS`, `VOICE_READ_TIMEOUT_MS`, and
  `EXPORT_READ_TIMEOUT_MS` in `.env` always win.
- **`docker compose up -d` does not rebuild.** Compose builds only when the image
  named by `image:` is absent. Rebuilds stay explicit (`docker compose ... up -d
  --build`, or `npm run deploy`, which always passes `--build`). CPU and CUDA use
  separate tags (`petergriffin/tts-api:local-cpu` / `:local-cuda`) so switching
  modes never reuses the wrong image; both share the `tts-models` volume. A
  cached `up -d` is fast; `npm run deploy` reports `WAIT tts-api health — loading
  models` rather than looking hung while a first download completes.
- **`docker compose down -v` / `npm run down -- -v` is destructive**: it deletes
  the `tts-models` volume, so the next start is a first run again (~2 GB
  re-download). Use plain `npm run down` (or `docker compose down`) for daily
  stops.
- **`DialogueService` never logs the token, session, or prompt content.**
  OpenAI-compatible payloads are two messages (`system` = `promptSettings`, then
  `user` = `promptContent`), without the old duplicated `role` key. Exception text
  redacts the configured active key plus common token patterns (`oc_sk_...`,
  `sk-ant-...`, `sk-...`, `AIza...`, `gsk_...`, `xai-...`, `Bearer <token>`) and
  caps large error bodies. Only `LLM_PROVIDER=opencode` sends `x-opencode-session`;
  OpenAI/Anthropic/Gemini/Azure never send it. Anthropic/Gemini/Azure use their
  native headers (`x-api-key`/`anthropic-version`, `x-goog-api-key`, `api-key`) and
  no `Authorization`; Gemini's key is a header, never a URL query parameter.
- **OpenCode free-tier chat models are refused (403) for external clients.** With
  `LLM_PROVIDER=opencode`, `OPENCODE_MODEL` must name a Go/paid-covered model; the
  default `deepseek-v4.1-flash` is covered. A non-2xx chat answer becomes
  `502 {"stage": "dialogue"}` carrying the status and a redacted body, so a 403
  means "change `OPENCODE_MODEL`", not "bad key" (401). Unknown `LLM_PROVIDER`
  fails with the allowed list before any request.
- **The OpenCode Go endpoint keeps `/go`.** `OPENCODE_CHAT_URL` defaults to
  `https://opencode.ai/inference/go/openai/v1/chat/completions`; the pay-as-you-go
  endpoint drops that segment, so a wrong base path fails as 404/403.
- **Provider config is read at startup.** `LLM_PROVIDER` and the per-provider
  keys/URLs/models come from `application.properties`/environment; changing them
  requires a backend restart, and the dialogue LRU cache is per process. Azure
  fails before any request unless endpoint and deployment are set alongside the key.
- 20 generated `.mp3` files are still committed from the pre-WAV era; `voice_storage/`
  should be untracked and never receive new media.
