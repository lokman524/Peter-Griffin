# Release

## Targets

| Component | Target | How |
|---|---|---|
| Web (3000) | this machine / single Docker host | `docker compose up -d --build web` — nginx serves the built UI and proxies `/api` to the backend |
| Backend (8080) | this machine / single Docker host | `docker compose up -d --build backend` |
| TTS API (8000) | same host, needs CPU/RAM for XTTS v2 | `docker compose up -d --build tts-api` |

The app is used through the `web` service: `http://localhost:3000`. Ports 8080
and 8000 stay published for debugging only. No registry and no hosted
environment yet. `npm run deploy` builds and restarts the local compose stack and
records the commit in `.deploy/state.json`.

## Preconditions

- `npm run check` is green (or the skipped steps are named and accepted) and the
  CI run for the pushed commit is green (`check` + `docker` jobs).
- `.env` exists at the repo root with a non-empty `OPENCODE_API_KEY` — the personal
  `oc_sk_...` key from the OpenCode Console (Account → Personal API keys). Without it
  the stack still starts, but a reel fails at the dialogue stage.
- Docker Desktop is running.
- The git working tree is clean; the commit you deploy is the commit you tested.

## Steps

1. `npm run check`
2. `npm run deploy`
   - writes `.deploy/state.json` with the current commit
   - rebuilds and restarts `web`, `backend` and `tts-api`
   - waits for the backend and TTS ports, up to 5 minutes (the first TTS build downloads the model)

## Verification

- `GET http://localhost:8000/` returns `{"status": "healthy"}` (`503`/`degraded` means XTTS or Whisper is not loaded)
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

## Notify

Solo project: post the failed verification output in the session handoff, and
note the failing commit in `docs/specs/<feature>/progress.md`.
