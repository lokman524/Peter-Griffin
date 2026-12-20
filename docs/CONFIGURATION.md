# Configuration

Environment variables are read from the root `.env` by Compose, or from the host environment for local runs. Never commit `.env` or real keys; `.env.example` is the template.

## Timeout profiles

The portable CPU stack runs XTTS on the CPU, so its timeouts are much longer than the CUDA stack's. The Compose stack is selected automatically (`npm run deploy`), or forced with `-- --cpu` / `-- --gpu`.

| Setting | CPU stack (`compose.yaml`, macOS/everything else) | CUDA overlay (`compose.gpu.yaml`) | What it bounds |
|---|---:|---:|---|
| `STREAM_ASYNC_TIMEOUT_MS` | `2700000` (45 min) | `600000` (10 min) | Total browser-facing `/generate_reel/stream` response (Spring MVC async timeout) |
| `VOICE_READ_TIMEOUT_MS` | `1800000` (30 min) | `300000` (5 min) | Backend → TTS `/synthesize_batch` and batch stream reads |
| `EXPORT_READ_TIMEOUT_MS` | `1200000` (20 min) | `300000` (5 min) | Backend → TTS `/render_reel` MP4 export request |

- These are **defaults**; an explicit value in `.env` (or the host environment) overrides them in either mode.
- The code-level default for the Spring async timeout is `600000` ms; the CPU stack raises it to 45 minutes so a slow Mac reel is not cut off after ten segments.
- `frontend/nginx.conf` sets its proxy read/send ceiling to 45 minutes (2700 s) so nginx does not cut a long CPU wait first. This is only a transport ceiling: the backend still enforces the selected mode's limit, so GPU streams continue to end at 10 minutes.
- Changes require restarting the affected container (`npm run deploy` rebuilds the backend and web images, then restarts the stack).

## Environment variables

| Variable | Purpose | Default / notes |
|---|---|---|
| `LLM_PROVIDER` | Active dialogue provider: `opencode`, `openai`, `anthropic`, `gemini`, `azure-openai` (case-insensitive; aliases `openai-compatible`, `claude`, `google`, `azure`) | `opencode` |
| `LLM_MAX_TOKENS` | Output-token limit for Anthropic (`max_tokens`) and Gemini (`maxOutputTokens`) | `2048` |
| `OPENCODE_API_KEY` | OpenCode personal API key sent as `Authorization: Bearer` | Required when `LLM_PROVIDER=opencode`; checked at request time |
| `OPENCODE_MODEL` | OpenCode chat model | `deepseek-v4.1-flash` (must be Go/paid-covered) |
| `OPENCODE_CHAT_URL` | OpenCode chat completions endpoint | `https://opencode.ai/inference/go/openai/v1/chat/completions` |
| `OPENCODE_USER_AGENT` | `User-Agent` sent to every LLM provider | `peter-griffin/1.0` |
| `OPENCODE_CONNECT_TIMEOUT_MS` / `OPENCODE_READ_TIMEOUT_MS` | Connect/read timeouts shared by all LLM providers | `10000` / `120000` |
| `VOICE_URL` | Backend → TTS service base URL | `http://tts-api:8000` in Compose |
| `VOICE_STORAGE` | Backend WAV artifact directory | `/app/voice_storage` in Compose |
| `TTS_DEVICE` | XTTS device: `auto`, `cuda`, or `cpu` | Base CPU stack sets `cpu`; `compose.gpu.yaml` sets `auto` (CUDA when available, else CPU) |
| `WHISPER_DEVICE` | faster-whisper device | `cpu` (`int8`); `cuda` opts into `float16` |
| `WHISPER_MODEL` | Alignment checkpoint | `base.en` → `Systran/faster-whisper-base.en` |
| `SYNTH_CACHE_DIR` | Persistent synthesis cache directory | `/models/cache/synth` (inside `tts-models` volume) |
| `STREAM_ASYNC_TIMEOUT_MS` | Browser-facing streaming deadline in ms | CPU stack `2700000`; CUDA overlay `600000` |
| `VOICE_READ_TIMEOUT_MS` | Backend TTS read timeout in ms | CPU stack `1800000`; CUDA overlay `300000` |
| `EXPORT_READ_TIMEOUT_MS` | Backend `/render_reel` read timeout in ms | CPU stack `1200000`; CUDA overlay `300000` |

`TTS_HOME`, `HF_HOME`, `XDG_CACHE_HOME`, and `COQUI_TOS_AGREED` are also set by Compose to keep all model caches in the `tts-models` volume. The full environment table, including internal service settings, is in [`PROJECT_MAP.md`](PROJECT_MAP.md#environment).

## LLM providers

Each provider only needs its own key (plus Azure endpoint/deployment); missing-key errors name the active provider and exact env var. All providers share the connect/read timeouts and `OPENCODE_USER_AGENT`.

| `LLM_PROVIDER` | API / headers | Required | Optional (defaults) |
|---|---|---|---|
| `opencode` (default) | OpenAI-compatible chat completions; `Authorization: Bearer`, `x-opencode-session` | `OPENCODE_API_KEY` | `OPENCODE_CHAT_URL`, `OPENCODE_MODEL` (`deepseek-v4.1-flash`) |
| `openai` (alias `openai-compatible`) | OpenAI chat completions; `Authorization: Bearer` (OpenAI, OpenRouter, Groq, DeepSeek, Mistral, Together, xAI, Ollama/vLLM) | `OPENAI_API_KEY` | `OPENAI_CHAT_URL` (`https://api.openai.com/v1/chat/completions`), `OPENAI_MODEL` (`gpt-4o-mini`) |
| `anthropic` (alias `claude`) | Native Messages API (`/messages`); `x-api-key`, `anthropic-version` | `ANTHROPIC_API_KEY` | `ANTHROPIC_MODEL` (`claude-sonnet-4-5`), `ANTHROPIC_BASE_URL` (`https://api.anthropic.com/v1`), `ANTHROPIC_VERSION` (`2023-06-01`) |
| `gemini` (alias `google`) | Native `:generateContent`; `x-goog-api-key` header (never URL query) | `GEMINI_API_KEY` or fallback `GOOGLE_API_KEY` | `GEMINI_MODEL` (`gemini-2.5-flash`), `GEMINI_BASE_URL` (`https://generativelanguage.googleapis.com/v1beta/models`) |
| `azure-openai` (alias `azure`) | Azure chat completions; `api-key` header | `AZURE_OPENAI_API_KEY`, `AZURE_OPENAI_ENDPOINT`, `AZURE_OPENAI_DEPLOYMENT` | `AZURE_OPENAI_API_VERSION` (`2024-10-21`) |

```bash
# OpenAI-compatible (example: OpenRouter; use the OpenAI/DeepSeek/Groq URL for others)
LLM_PROVIDER=openai
OPENAI_API_KEY=...
OPENAI_CHAT_URL=https://openrouter.ai/api/v1/chat/completions
OPENAI_MODEL=openai/gpt-4o-mini

# Anthropic
LLM_PROVIDER=anthropic
ANTHROPIC_API_KEY=...
ANTHROPIC_MODEL=claude-sonnet-4-5

# Azure OpenAI
LLM_PROVIDER=azure-openai
AZURE_OPENAI_API_KEY=...
AZURE_OPENAI_ENDPOINT=https://RESOURCE.openai.azure.com
AZURE_OPENAI_DEPLOYMENT=my-deployment
```

Restart the backend after changing provider settings. Provider error bodies redact the configured key and common token patterns (`oc_sk_...`, `sk-ant-...`, `sk-...`, `AIza...`, `gsk_...`, `xai-...`, `Bearer <token>`), and prompt content, session, and key are never logged.

OpenCode notes: only Go/paid-covered models work for external clients (free-tier chat models answer `403`). Keep the `/go` path segment in `OPENCODE_CHAT_URL`; a wrong base path fails as `404`/`403`.
