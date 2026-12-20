# Development

## Local development

```bash
npm run setup               # install frontend dependencies
npm run dev                 # Vite dev server on http://localhost:5173 (proxies /api → :8080)
```

- **Backend** (needs JDK 17; set `JAVA_HOME` if your default Java is older):
  ```bash
  cd backend/backend
  ./gradlew bootRun
  ```
- **TTS service** (Python 3.11 with `voice_service/requirements.txt`; Docker is the supported path because the CPU/CUDA torch build and model volumes are pre-wired):
  ```bash
  cd voice_service
  uvicorn main:app --port 8000
  ```
- **CORS** allows only `http://localhost:5173` (Vite dev) and `http://localhost:3000` (nginx stack). Production is same-origin through nginx.
- The Vite dev server expects the backend on `:8080`; the Docker stack publishes both `8080` and `8000` for debugging. Put the LLM key in the root `.env` as described in [`CONFIGURATION.md`](CONFIGURATION.md).

## Commands

| Command | What it does |
|---|---|
| `npm run setup` | Install frontend dependencies |
| `npm run dev` | Vite dev server on `:5173` (dev only; `/api` proxied to `:8080`) |
| `npm run check` | Frontend lint + build, backend tests (fails if 0 execute), Python syntax (`compileall voice_service`) |
| `npm run doctor` | Repo consistency, toolchain, Docker engine, and selected stack mode checks |
| `npm run smoke` | Probe backend `:8080` and TTS `:8000` on a running stack |
| `npm run migrate` | None — this stack has no database |
| `npm run deploy` | Build + start the stack in the detected mode (CPU on macOS/CPU hosts, CUDA on NVIDIA/AMD64; `-- --cpu` / `-- --gpu` overrides), wait for health (15 min max), record commit |
| `npm run up` | Start existing images in the detected mode (no rebuild) |
| `npm run down` | Stop the stack; keeps the `tts-models` volume (`-- -- -v` would delete it) |
| `npm run rollback -- --yes` | Redeploy the previously recorded commit (uses that commit's compose layout when needed) |
| `docker compose up -d --build` | Raw portable CPU stack: rebuild and start `web`, `backend`, `tts-api` |
| `docker compose up -d` | Raw CPU stack: start existing images without rebuilding |
| `docker compose -f compose.yaml -f compose.gpu.yaml up -d --build` | Raw NVIDIA/CUDA stack (AMD64 + nvidia runtime), rebuild and start |
| `python voice_service/test_render.py` | Renderer unit tests (run where numpy/soundfile/av/Pillow/librosa are installed, e.g. inside `tts-api`) |

`npm run check` runs four gates, including **84 backend tests** when a JDK 17 toolchain is available. If only a newer Java is installed locally, Gradle cannot provision JDK 17 without a toolchain repository; the backend tests can still be run inside the JDK 17 container image.

See [`PROJECT_MAP.md`](PROJECT_MAP.md) for request flow, internal timeouts, and measurements, and [`RELEASE.md`](RELEASE.md) for deploy and rollback verification.
