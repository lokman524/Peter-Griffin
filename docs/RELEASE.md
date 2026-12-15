# Release

## Targets

| Component | Target | How |
|---|---|---|
| Web (3000) | this machine / single Docker host | `docker compose up -d --build web` — nginx serves the built UI and proxies `/api` to the backend |
| Backend (8080) | this machine / single Docker host | `docker compose up -d --build backend` |
| TTS API (8000) | same host, needs CPU/RAM for XTTS v2 | `docker compose up -d --build tts-api` (image `petergriffin/tts-api:local`) |

The app is used through the `web` service: `http://localhost:3000`. Ports 8080
and 8000 stay published for debugging only. No registry and no hosted
environment yet. `npm run deploy` builds and restarts the local compose stack and
records the commit in `.deploy/state.json`.

The `tts-api` image is ≈3.0 GB on disk (`docker image inspect -f '{{.Size}}'` =
2,988,254,699 B) and ≈670 MB compressed. It contains **no** model weights: XTTS v2
and the faster-whisper checkpoint live in the `tts-models` volume (≈2.0 GB).

## Preconditions

- `npm run check` is green (or the skipped steps are named and accepted) and the
  CI run for the pushed commit is green (`check` + `docker` jobs).
- `.env` exists at the repo root with a non-empty `OPENCODE_API_KEY` — the personal
  `oc_sk_...` key from the OpenCode Console (Account → Personal API keys). Without it
  the stack still starts, but a reel fails at the dialogue stage.
- Docker Desktop is running.
- The `tts-models` volume is expected to be populated (≈2.0 GB). A host that has
  never run the TTS service downloads the weights on first start (~2 GB, ~2.5 min)
  while `/health` reports `503 loading` — allow the time instead of guessing that
  the stack hung.
- The git working tree is clean; the commit you deploy is the commit you tested.

## Steps

1. `npm run check`
2. `npm run deploy`
   - writes `.deploy/state.json` with the current commit
   - rebuilds and restarts `web`, `backend` and `tts-api` (`docker compose up -d --build`)
   - waits for the backend and TTS ports, up to 5 minutes. The first start on a
     host downloads ~2 GB of model weights (~2.5 min) with `/health` reporting
     `503 loading`; later starts load from the `tts-models` volume in ≈30 s

Daily start/stop is plain `docker compose up -d` / `down`: `up -d` does **not**
rebuild, it reuses the built images (≈1 s). Use `npm run deploy` or
`docker compose up -d --build` when code changed.

## Verification

- `GET http://localhost:8000/health` returns
  `{"status": "healthy", "device": "cpu", "whisper": "base.en"}` (200). `503` with
  `status: "loading"` is a first run still downloading; `status: "degraded"` means
  XTTS or Whisper failed to load — restart `tts-api` once before investigating.
  `GET http://localhost:8000/` reports the same `loading` / `healthy` state.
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

## Rollback

1. `npm run rollback -- --yes`
   - requires a clean tree
   - checks out the previously deployed commit in detached HEAD
   - rebuilds and restarts the stack, then probes both ports
2. Return to the branch with `git checkout -`.
3. If the previous image is also bad, `docker compose down` and redeploy a known
   good tag manually.
4. **Do not use `docker compose down -v` for a rollback.** `-v` deletes the
   `tts-models` volume, so the cache (≈2.0 GB) is lost and the next start is a
   first run again (~2.5 min download). A plain `down`, `up -d` and
   `npm run rollback` all keep the volume.

## Notify

Solo project: post the failed verification output in the session handoff, and
note the failing commit in `docs/specs/<feature>/progress.md`.
