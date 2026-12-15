---
status: draft
owner: planner
depends_on: [deployment-readiness]
---

# Spec: opencode-dialogue-provider

## Problem

The dialogue stage is the only LLM call in the product, and it cannot run: it posts
to `https://openrouter.ai/api/v1/chat/completions` with `OPENROUTER_TOKEN`, which
the user does not have. The same method prints the token to stdout
(`"Using API Token: " + key`), hardcodes the free model
`deepseek/deepseek-chat-v3.1:free`, and builds its payload by putting `role` twice on
one message object (`system` then `user`, same `content` key), so the system prompt is
silently replaced by the user prompt and the model sees one user message. There is no
timeout on the `HttpURLConnection`, so a stalled provider hangs the reel request until
the container is killed. The user does have OpenCode Go/Console, whose OpenAI-compatible
chat endpoint accepts a personal API key (`oc_sk_...`), requires a stable
`x-opencode-session` header for Go traffic, and — critically — refuses free-tier chat
models to external clients (403), so the replacement must use a Go-served model and
must be configurable rather than hardcoded. This change replaces OpenRouter with the
OpenCode OpenAI-compatible endpoint, fixes the message payload, makes URL/model/key
configurable with safe defaults, bounds the call with timeouts, stops leaking the key,
and adds a network-free stub-server test that pins the request shape.

## User stories

- As the deployer, I want to supply one personal OpenCode API key and have dialogue
  generation work, so that a reel can be produced without an OpenRouter account.
- As the deployer, I want to change the model and chat URL without editing Java, so
  that a model retirement or a Go-vs-pay-as-you-go switch is a config change.
- As a user, I want dialogue lines that actually follow the system instructions, so
  that the quiz format and the "no action words" rules are respected.
- As the maintainer, I want the backend to fail within a bounded time with a readable
  provider error, so that a slow or rejecting provider cannot hang a request and the
  cause is visible in the 502 body and the logs.
- As a maintainer of a public repo, I want the key to never appear in logs, error
  messages, or commits, so that a test run or a pasted log cannot leak it.
- As the maintainer, I want a test that fails when the two messages collapse into one,
  when the path/model/auth/session headers drift, or when the response split changes,
  so that this provider swap cannot silently regress and the test needs no network.

## Acceptance criteria

Each criterion is checkable by a command, a test, or a manual step with an expected
output. Criteria that need a real key are marked **(live)**; the stub tests are not.

1. **No stale provider wiring in live files.** `OPENROUTER_TOKEN`, `openrouter.ai`, and
   the hardcoded `deepseek/deepseek-chat-v3.1:free` model appear nowhere in the live
   tree: backend `src/main` and `src/test`, `compose.yaml`, `.env.example`, `README.md`,
   `docs/PROJECT_MAP.md`, `docs/RELEASE.md`. Check:
   `git grep -n -i "openrouter\|openrouter-token\|deepseek-chat-v3.1" -- ":!docs/specs"`
   returns nothing. Historical spec folders under `docs/specs/` are records of past
   state and are explicitly excluded. `BackendApplicationTests`' property override is
   renamed to the new key property in the same change.
2. **Configured provider, exactly two messages, correct roles.** `DialogueService`
   posts to the configurable OpenCode chat URL (default
   `https://opencode.ai/inference/go/openai/v1/chat/completions`) with the configurable
   model (default `deepseek-v4.1-flash`) and the configured key, and the JSON body's
   `messages` array has exactly two entries in order: `role: "system"` with
   `prompt.getPromptSettings()`, then `role: "user"` with `prompt.getPromptContent()`.
   Check: the stub test asserts `messages.length == 2`, `messages[0].role == "system"`,
   `messages[1].role == "user"`, each with its own distinct `content`, and
   `body.model` equal to the configured value.
3. **Required headers, stable per-reel session.** Every request carries
   `Authorization: Bearer <key>`, `Content-Type: application/json`, a non-empty
   `User-Agent` (`peter-griffin/1.0` unless configured otherwise), and an
   `x-opencode-session` whose value begins with `ses_`. The session value is created
   once per `GenerateDialogues` call (one reel request) and is not a constant: two
   sequential calls produce two different values. Check: the stub test asserts the
   header values and that one call makes exactly one chat request; a second call's
   session differs from the first. The header must never be logged.
4. **Bounded call, honest failure, no key leak.** The connection sets both a connect
   and a read timeout from config (documented defaults, overridable by properties). A
   non-2xx response throws an exception that contains the status code and the response
   body (redacted of anything resembling the key), and no exception or log line in any
   path contains the API key. Check: stub test (a) returns 401 with a body marker and
   asserts the thrown message contains `401` and the marker, and does not contain the
   test key; (b) a stub that accepts the connection but never responds makes the call
   fail with a timeout within roughly the configured read timeout (a small value set
   for the test) instead of hanging. Check by inspection: no statement in the class
   prints or concatenates the key.
5. **Stub test is genuinely load-bearing.** `DialogueServiceTest` uses only the JDK
   (`com.sun.net.httpserver.HttpServer`) plus the existing test stack — no new
   dependency and no network — and fails when any of these are mutated: the payload is
   back to one message with a duplicated `role`; the request path is wrong (for
   example the old `/api/v1/chat/completions`); `model` differs from the configured
   value; the `Authorization` header is missing or not `Bearer`; the
   `x-opencode-session` header is missing; the response content is returned whole
   instead of split. Check: run the test, then temporarily mutate the source (scratch
   only, never committed) one defect at a time and confirm the test fails each time.
6. **`npm run check` passes.** The new test runs alongside the existing 9 tests (2
   `VoiceServiceTest`, 3 `ReelServiceTest`, 3 `ReelControllerTest`, 1
   `BackendApplicationTests`), the executed count is reported and non-zero, and the
   run exits 0. Check: `npm run check` and report the real output, including any step
   skipped because Docker or JDK 17 is unavailable.
7. **Compose wiring is valid and complete.** `docker compose config -q` exits 0 both
   with `OPENCODE_API_KEY` set and with it unset (an unset-variable warning is
   acceptable), and `docker compose config` shows the `backend` service receiving
   `OPENCODE_API_KEY`, `OPENCODE_CHAT_URL`, and `OPENCODE_MODEL` (the latter two may
   be defaulted in compose or in `application.properties`, but the key must come from
   the environment). Check: run with `$env:OPENCODE_API_KEY='dummy'` and again with it
   empty, plus `docker compose config | Select-String -Pattern "OPENCODE_"`.
8. **Live reel succeeds with a real key** **(live)**. With a personal key in `.env`,
   `POST http://localhost:8080/api/v1/reel/generate_reel` returns HTTP 200 with a
   non-empty `dialogues` array. Check: `curl.exe -sS -X POST
   http://localhost:8080/api/v1/reel/generate_reel -H "Content-Type: application/json"
   -d '{"promptContent":"Photosynthesis converts light into chemical energy."}'
   -o reel.json -w "%{http_code}\n"` prints `200`, and `reel.json` parses with
   `dialogues.length > 0`. If `OPENCODE_API_KEY` is not present, this criterion is
   recorded as **skipped, not passed**, and the exact command above is written into
   `verify.md`.
9. **No API or pipeline shape change.** `POST /api/v1/reel/generate_reel` keeps the
   same request (`{promptContent, promptSettings?}`) and response/error shapes
   (`dialogues` + `videoData.sequence.sequenceElements`; stage-tagged 502/500), the
   dialogue split semantics are unchanged (content split on `/`, blank segments
   dropped downstream, a `*` line becomes a pause downstream), and no frontend or TTS
   file changes. Check: `git diff --stat` touches only `DialogueService`, its config
   (`application.properties`, `config.java` if timeouts live there), the new test, the
   test property override, `compose.yaml`, `.env.example`, and docs; nothing under
   `frontend/` or `voice_service/`.
10. **Docs let a new deployer recover alone.** `README.md`, `docs/PROJECT_MAP.md`, and
    `docs/RELEASE.md` explain how to create a personal API key in the OpenCode Console,
    that it looks like `oc_sk_...` and goes into `.env` as `OPENCODE_API_KEY`, how to
    pick a model with `OPENCODE_MODEL` (default `deepseek-v4.1-flash`, must be covered
    by Go/paid access), and that free-tier chat models return 403 to external clients.
    Check: read the three files and confirm each of the four facts is present; the
    `OPENROUTER_TOKEN` row in the `docs/PROJECT_MAP.md` Environment table is replaced,
    and the Gotchas entry about the token print / duplicated `role` is corrected.
11. **Missing key fails loudly at request time, not at startup.** With
    `OPENCODE_API_KEY` empty, the application still starts (the Spring context comes
    up, and `BackendApplicationTests` passes without a key value), and
    `POST /generate_reel` returns `502 {"stage":"dialogue", ...}` with a message naming
    the missing `OPENCODE_API_KEY` — not a `NullPointerException`, not a provider call
    with an empty bearer, and not a startup crash. Check: run the backend without the
    variable and assert the 502 body; the startup log shows no unresolved-placeholder
    failure.
12. **No new dependency, no committed secret.** `backend/backend/build.gradle` gains no
    runtime or test dependency, and no file in the diff contains a real `oc_sk_...`
    credential. Placeholder examples and comments (`oc_sk_...` in docs and
    `.env.example`, the `oc_sk_…` redaction pattern in `DialogueService`) are allowed.
    Check: the `build.gradle` diff has no `implementation`/`testImplementation` change,
    and `git grep -n -E 'oc_sk_[A-Za-z0-9_-]{8,}'` returns no matches; a bare
    `oc_sk_...` placeholder does not match that pattern.

## Verification limits

- **Human precondition (live only).** AC 8 requires a personal `oc_sk_...` key in the
  root `.env`. The agent must not read, print, or commit it; it only checks that the
  variable is non-empty and, if absent, records AC 8 as skipped with the exact command.
  AC 1–7 and 9–12 need no key.
- **No push.** Project config denies pushing, so no CI run confirms this change; the
  local `npm run check` and the stub test are the deliverable.
- **Docker availability.** AC 7 needs a working `docker` CLI (`docker compose config`
  is daemon-free, so it survives a stopped daemon). If `docker` is not on PATH, the
  criterion is reported as skipped with the exact command, not as passed.
- **AC 5 is a negative test** and requires a deliberately broken scratch copy of the
  service; it must be reverted and never committed.
- Free-tier 403 behaviour (AC 10's documented claim) is a provider fact taken from the
  OpenCode docs, not something this repo probes without a free-tier key.

## Out of scope

- Any fallback to OpenRouter, or a provider-selection mechanism/UI; the OpenCode
  endpoint replaces it outright.
- Retries, backoff, circuit breaking, streaming responses, response caching, token
  accounting, or prompt redesign (`Prompt`'s wrapper and dialogue semantics stay).
- Authn/authz or rate limiting on the backend API; a shared/public deployment story.
- Removing the legacy `GITHUB_TOKEN` / `app.api.github-token` property (unused, kept).
- TTS, alignment, reel assembly, and the frontend, including any request/response
  field changes.
- Committing a real key, adding it to CI secrets, or automating Console key creation.
