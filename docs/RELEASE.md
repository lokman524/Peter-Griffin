# Release

## Targets

| Component | Target | How |
|---|---|---|
| Web (3000) | this machine / single Docker host | `npm run deploy` (or raw `docker compose ... up -d --build web`) — nginx serves the built UI and proxies `/api` to the backend |
| Backend (8080) | this machine / single Docker host | built inside Docker and started by the same compose stack (no host Java/Gradle setup) |
| TTS API (8000) | same host, needs CPU/RAM for XTTS v2 | started by the same compose stack: image `petergriffin/tts-api:local-cpu` on macOS/CPU hosts, `petergriffin/tts-api:local-cuda` on AMD64 hosts with the NVIDIA runtime |

The app is used through the `web` service: `http://localhost:3000`. Ports 8080
and 8000 stay published for debugging only. No registry and no hosted
environment yet. `npm run deploy` builds and restarts the local compose stack in
the detected mode (CUDA on AMD64 + NVIDIA runtime, CPU everywhere else; pass
`-- --cpu` or `-- --gpu` to force) and records the commit in `.deploy/state.json`.
Raw Docker commands:

```bash
# macOS / any CPU-only host
docker compose up -d --build

# Windows/Linux AMD64 with NVIDIA
docker compose -f compose.yaml -f compose.gpu.yaml up -d --build
```

Both images contain **no** model weights: XTTS v2 and the faster-whisper
checkpoint live in the `tts-models` volume (≈2.0 GB). The CUDA image is ≈12.7 GB
on disk with torch/torchaudio and nvidia libraries; the CPU image contains no
CUDA libraries, is smaller, and builds natively for the host architecture
(ARM64 on Apple Silicon).

## Preconditions

- `npm run check` is green (or the skipped steps are named and accepted).
- `.env` exists at the repo root with a non-empty `OPENCODE_API_KEY` — the personal
  `oc_sk_...` key from the OpenCode Console (Account → Personal API keys). Without it
  the stack still starts, but a reel fails at the dialogue stage.
- Docker Desktop is running. `npm run deploy` / `up` / `down` also need Node.js
  22+; raw Docker commands do not.
- CPU hosts (including every Mac): roughly 8 GB of memory available to Docker
  Desktop and disk space for the CPU image plus ≈2 GB of models. XTTS runs on
  CPU with no GPU passthrough, so synthesis/export can take many minutes; the CPU
  stack defaults to a 2700 s browser stream, 1800 s voice, and 1200 s export
  timeout. CUDA hosts keep 600 s / 300 s / 300 s, and nginx's 2700 s proxy
  ceiling does not change the effective 600 s GPU stream limit.
- The `tts-models` volume is expected to be populated (≈2.0 GB). A host that has
  never run the TTS service downloads the weights on first start (~2 GB) while
  `/health` reports `503 loading` — `npm run deploy` prints `loading` and waits
  up to 15 minutes instead of guessing that the stack hung.
- The git working tree is clean; the commit you deploy is the commit you tested.

## Steps

1. `npm run check`
2. `npm run deploy`
   - selects CPU (macOS / no NVIDIA) or CUDA (AMD64 + NVIDIA runtime); the
     selected mode and reason are printed
   - writes `.deploy/state.json` with the current commit and mode
   - rebuilds and restarts `web`, `backend` and `tts-api` (`up -d --build`)
   - waits for the backend/TTS ports and TTS health, up to 15 minutes. The first
     start on a host downloads ~2 GB of weights and reports `loading` while it
     does so; later starts reuse the `tts-models` volume

Daily start/stop is `npm run up` / `npm run down`: `up` does not rebuild, it
reuses the built images for the detected mode. Use `npm run deploy` (or raw
`docker compose ... up -d --build`) when code changed. `npm run down` keeps the
`tts-models` volume; never add `-v` for a routine stop.

Raw mode switch, if not using the npm helper:

```bash
docker compose up -d --build                              # CPU (macOS / no NVIDIA)
docker compose -f compose.yaml -f compose.gpu.yaml up -d --build   # CUDA (AMD64 + NVIDIA)
```

## Verification

- `GET http://localhost:8000/health` returns
  `{"status": "healthy", "device": "cpu", "whisper": "base.en"}` (200) on Mac/CPU
  hosts, or `"device": "cuda"` on the NVIDIA overlay. `503` with
  `status: "loading"` is a first run still downloading; `status: "degraded"`
  means XTTS or Whisper failed to load — restart `tts-api` once before
  investigating. `GET http://localhost:8000/` reports the same `loading` /
  `healthy` state.
- `docker volume ls` lists `<project>_tts-models`, and
  `docker run --rm -v <project>_tts-models:/m alpine du -sh /m` reports ≈2.0 GB
  (XTTS v2 ≈1.7 GB + `base.en` ≈141 MB)
- `docker compose logs --since 5m tts-api` has no `downloading` line on a cached start
- `docker compose ps` shows `web`, `backend` and `tts-api` `running` (not restarting)
- `POST http://localhost:8080/api/v1/reel/generate_reel` with a short prompt
  returns a reel with non-empty `dialogues` and a `videoData.sequence`. This step
  needs a live `OPENCODE_API_KEY` (`oc_sk_...`); a `502`
  `{"stage":"dialogue"}` naming `OPENCODE_API_KEY` means the variable is missing,
  `401` means it is wrong, and `403` means `OPENCODE_MODEL` is not Go/paid-covered.
- `docker compose logs --tail=50 backend` has no `Connection refused` to `tts-api`
- Open `http://localhost:3000`, submit text, confirm the reel renders and plays
  (allow extra time on a Mac/CPU host)

## Rollback

1. `npm run rollback -- --yes` (add `-- --cpu` / `-- --gpu` to force a mode)
   - requires a clean tree
   - checks out the previously deployed commit in detached HEAD
   - rebuilds and restarts the stack with that commit's compose layout, then
     probes both ports and TTS health
   - an old CPU-only overlay that still builds CUDA torch cannot run on ARM64;
     rollback detects a pre-ARM64 target before checking it out and refuses on
     Mac/ARM hosts
2. Return to the branch with `git checkout -`.
3. If the previous image is also bad, `docker compose down` and redeploy a known
   good tag manually.
4. **Do not use `docker compose down -v` (or `npm run down -- -v`) for a rollback.**
   `-v` deletes the `tts-models` volume, so the cache (≈2.0 GB) is lost and the
   next start is a first run again. A plain `down`, `up -d` and `npm run rollback`
   all keep the volume.

## Notify

Solo project: post the failed verification output in the session handoff, and
note the failing commit in `docs/specs/<feature>/progress.md`.
