---
description: Probe the running compose stack (backend 8080, tts-api 8000)
---

Run `npm run smoke` and report each line verbatim.

If a service fails:
1. `docker compose ps` to see whether it is running, restarting, or exited.
2. `docker compose logs --tail=50 backend` or `--tail=50 tts-api` for that service.
3. Report the likely cause in one sentence. Do not edit code unless asked.
