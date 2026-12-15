---
status: draft
owner: planner
depends_on: [spec.md]
---

# Design: opencode-dialogue-provider

## Overview

`DialogueService` keeps its public contract (`List<String> GenerateDialogues(Prompt)`,
`throws Exception`) and its place in the pipeline
(`ReelController` → `ReelService` → `DialogueService`); only its transport and its
six configuration values change. The provider call is the OpenCode OpenAI-compatible
chat endpoint, its request shape is pinned by a network-free stub test, and every
failure mode is a `DialogueServiceException`, which `ReelController` already maps to
`502 {"stage":"dialogue","message":…}`. No controller, `Reel`, `Prompt`, `Voice`, TTS,
or frontend type changes.

Patterns reused from the repo: constructor injection with `@Value` parameters
(`VoiceService`), a dedicated stage exception (`DialogueServiceException`), JDK-only
test stubs (`ReelServiceTest`/`VoiceServiceTest` use JUnit + Mockito, no test server
yet), and `application.properties` as the only property source.

## 1. Configuration surface

### `backend/backend/src/main/resources/application.properties`

Replace line 5 (`app.api.openrouter-token = ${OPENROUTER_TOKEN}`) with:

```properties
app.api.opencode-key = ${OPENCODE_API_KEY:}
app.api.opencode-chat-url = ${OPENCODE_CHAT_URL:https://opencode.ai/inference/go/openai/v1/chat/completions}
app.api.opencode-model = ${OPENCODE_MODEL:deepseek-v4.1-flash}
app.api.opencode-connect-timeout-ms = ${OPENCODE_CONNECT_TIMEOUT_MS:10000}
app.api.opencode-read-timeout-ms = ${OPENCODE_READ_TIMEOUT_MS:120000}
```

- `key` has an **empty default** (`:`) so the Spring context starts with no env var
  (AC 11). The empty value is never resolved at startup — only the constructor is
  injected, no validation — and is rejected at request time.
- The URL/model defaults are the same values as the compose defaults, so a bare
  `./gradlew bootRun` with no env works for every case except the actual call.
- Timeouts: connect 10 s (container DNS + TLS + connection refusal), read 120 s
  (one deepseek chat completion). `HttpURLConnection` read timeout applies per read,
  so it bounds stalls, not total wall time.
- `app.api.github-token` / `GITHUB_TOKEN` and `app.api.voice-*` stay untouched.

`config.java` (the `RestTemplate` bean) is **not** touched: the dialogue call uses
`HttpURLConnection` directly, exactly as it does today, so the bean's voice timeouts
and the dialogue timeouts cannot drift into each other.

### `DialogueService` constructor

```java
public DialogueService(
        @Value("${app.api.opencode-chat-url}") String chatUrl,
        @Value("${app.api.opencode-key}") String apiKey,
        @Value("${app.api.opencode-model}") String model,
        @Value("${app.api.opencode-connect-timeout-ms}") int connectTimeoutMs,
        @Value("${app.api.opencode-read-timeout-ms}") int readTimeoutMs)
```

Fields become `private final`; the `@Value` field injection is removed. This is the
same shape as `VoiceService` and makes the class constructible in a plain JUnit test
without Spring. `ReelServiceTest`'s `mock(DialogueService.class)` keeps working
(no final class, no required no-arg construction by Mockito).

## 2. `DialogueService.GenerateDialogues` flow

1. **Session id:** `String session = "ses_" + UUID.randomUUID().toString().replace("-", "");`
   created once per call, i.e. once per reel request. Never logged, never stored in a
   field (a field would leak across requests and break AC 3).
2. **Key guard:** if `apiKey == null || apiKey.isBlank()`, throw
   `new DialogueServiceException("OPENCODE_API_KEY is not set; set it in .env and restart the backend")`
   before any socket is opened. No retry, no empty `Bearer `.
3. **Payload** (`org.json`, already a dependency):
   ```json
   {
     "model": "<configured model>",
     "messages": [
       {"role": "system", "content": "<prompt.getPromptSettings()>"},
       {"role": "user",   "content": "<prompt.getPromptContent()>"}
     ]
   }
   ```
   Two separate `JSONObject`s in a `JSONArray` — the current bug (one object, `role`
   and `content` put twice) is structurally impossible. Order matters and is asserted.
4. **Request:** `(HttpURLConnection) new URL(chatUrl).openConnection()`, then
   `setRequestMethod("POST")`, `setConnectTimeout(connectTimeoutMs)`,
   `setReadTimeout(readTimeoutMs)`, and headers
   `Content-Type: application/json`, `Accept: application/json`,
   `Authorization: Bearer <apiKey>`, `User-Agent: peter-griffin/1.0`,
   `x-opencode-session: <session>`; `setDoOutput(true)`; write the payload UTF-8 and
   flush it.
5. **Response read:** same shape as today (`getResponseCode()`, body from
   `getInputStream()` on 2xx else `getErrorStream()`, buffered reader). Body is read
   fully because it is needed for the error message; no line-by-line logging.
6. **Error path:** any non-2xx (today: only `!= 200`) throws
   `new DialogueServiceException("dialogue provider <chatUrl> returned HTTP <code>: <redacted body>")`.
   `SocketTimeoutException` / `IOException` / malformed URL become
   `new DialogueServiceException("dialogue provider call to <chatUrl> failed: <message>", e)`
   — the message names the timeout, never the key.
7. **Parsing:** Jackson `ObjectMapper` → `Map`; take `choices[0].message.content`;
   missing `choices`, empty list, missing `message`, or `null` `content` throws
   `DialogueServiceException("dialogue provider response had no choices[0].message.content")`.
   A non-null content is split exactly as today: `new ArrayList<>(Arrays.asList(content.split("/")))`
   (Java's default `split` keeps a trailing empty string only as far as it does
   today — no `-1` limit is added, so semantics are unchanged).
8. **Cleanup:** `conn.disconnect()` in a `finally` block, so timeouts and parse
   failures release the socket too.
9. **Logging:** no `System.out` line with the key, the session header, or the raw
   request. Allowed at most: nothing (keep the class silent) or a single
   `status + redacted body length` line. The restrained default is **no logging**.

### Redaction helper

```java
private String redact(String text)
```

- returns `""` for `null`;
- replaces the configured key, when non-blank, with `[REDACTED]`;
- replaces `oc_sk_[A-Za-z0-9_\-]+` with `oc_sk_[REDACTED]` (catches a key echoed by
  the provider in an error body, and any key other than the configured one);
- is applied to every string that reaches a `DialogueServiceException` message.

## 3. Test plan (`DialogueServiceTest`)

New file: `backend/backend/src/test/java/org/petergriffin/backend/dialogue/DialogueServiceTest.java`.
Plain JUnit 5, no `@SpringBootTest`, no Mockito, no network: JDK
`com.sun.net.httpserver.HttpServer` (module `jdk.httpserver`, present in the JDK 17
toolchain, resolved for classpath code by default — **no new dependency**, AC 12).

Harness:

- `@BeforeEach` — `HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)`,
  context `/openai/v1/chat/completions`, handler records method, raw path, header map,
  body (fields are plain instance fields; requests are sequential), replies
  `Content-Type: application/json` + `{"choices":[{"message":{"content":"..."}}]}`.
  Start on the ephemeral port.
- `@AfterEach` — `server.stop(0)` in `finally`-style teardown so a failed assertion
  never leaves a listening socket.
- Service under test: `new DialogueService("http://127.0.0.1:" + port + "/openai/v1/chat/completions", "test-key", "test-model", 1000, 2000)`.
- `Prompt` input built from `new Prompt("Photosynthesis converts light into energy.")`;
  expected message contents come from the getters, so `Prompt`'s wrapper is not
  duplicated in the test.

| Test | Asserts | AC |
|---|---|---|
| `requestShapeIsOpenAiCompatible` | method `POST`; request path exactly `/openai/v1/chat/completions`; `Content-Type` starts with `application/json`; `Authorization` is `Bearer test-key`; `User-Agent` is `peter-griffin/1.0`; `x-opencode-session` starts with `ses_` | 2, 3, 5 |
| `sendsSystemThenUserMessage` | parsed body `model == "test-model"`; `messages.size() == 2`; roles `system`,`user`; contents equal `prompt.getPromptSettings()` / `prompt.getPromptContent()` and differ from each other; exactly one JSON object per message | 2, 5 |
| `splitsResponseOnSlash` | content `one/two/*TIME*` → `List.of("one", "two", "*TIME*")`; content `a//b` → `["a", "", "b"]` (blank kept, dropped downstream as today) | 2, 5, 9 |
| `sessionIsNewPerCall` | two sequential `GenerateDialogues` calls: 2 requests, both sessions start with `ses_`, values differ, neither equals a literal | 3, 5 |
| `non2xxThrowsWithRedactedBody` | handler answers 401 with body containing `marker-401` **and** the literal `test-key`; thrown type is `DialogueServiceException`; message contains `401` and `marker-401`; message does **not** contain `test-key` | 4, 5 |
| `readTimeoutFailsFast` | handler sleeps 3000 ms before responding; service built with read timeout 250 ms; `assertThrows(DialogueServiceException.class)` and elapsed wall time `< 2500 ms`; message does not contain the key | 4, 5 |
| `missingKeyFailsBeforeAnyRequest` | service built with `""` key and a closed/black-hole URL; `DialogueServiceException` whose message names `OPENCODE_API_KEY`; no request reached the stub (request counter stays 0) | 11 |
| `blankContentFailsAsProviderError` | 200 with `choices[0].message.content == ""` and 200 with `{}` both throw `DialogueServiceException` with `stage() == "dialogue"`; no empty reel, no NPE | 4, 5 |

Negative-check evidence for AC 5 (scratch only, reverted): restore the single-object
payload → `sendsSystemThenUserMessage` fails; point the URL at
`/api/v1/chat/completions` → the stub answers 404 and `requestShapeIsOpenAiCompatible`
fails; drop the session header → `requestShapeIsOpenAiCompatible` fails; return
`content` unsplit → `splitsResponseOnSlash` fails; drop the `User-Agent` header →
`requestShapeIsOpenAiCompatible` fails (the assertion compares the configured value,
not mere presence, so `HttpURLConnection`'s own `Java/<version>` default cannot mask
the mutation).

`BackendApplicationTests`: change the property override
`app.api.openrouter-token=test-token` → `app.api.opencode-key=test-key` (the context
would also load without it, because the property defaults to empty; keeping the
override documents intent and mirrors the old test).

`ReelServiceTest` / `ReelControllerTest` / `VoiceServiceTest`: untouched (they mock or
construct the service, and `ReelController`'s catch of `DialogueServiceException` is
already what the new code throws).

## 4. Compose and environment

`compose.yaml`, `backend` service `environment:`:

```yaml
      - OPENCODE_API_KEY=${OPENCODE_API_KEY}
      - OPENCODE_CHAT_URL=${OPENCODE_CHAT_URL:-https://opencode.ai/inference/go/openai/v1/chat/completions}
      - OPENCODE_MODEL=${OPENCODE_MODEL:-deepseek-v4.1-flash}
```

`OPENROUTER_TOKEN` is deleted. `:-` (not `-`) is deliberate: an empty `.env` value
falls back to the default, so the backend never receives an empty URL/model string
(Spring's `${…:default}` only covers a *missing* property, not an empty one). Only the
key is allowed to be empty (missing key is a request-time 502, AC 11).

`.env.example`:

```bash
# OpenCode personal API key (OpenCode Console → API keys, `oc_sk_...`).
# Required to generate a reel; never commit `.env`.
OPENCODE_API_KEY=

# Optional overrides (defaults shown)
OPENCODE_CHAT_URL=https://opencode.ai/inference/go/openai/v1/chat/completions
OPENCODE_MODEL=deepseek-v4.1-flash
```

`GITHUB_TOKEN` stays (out of scope). No new compose service, port, or volume.

## 5. Docs changes

- **`README.md`**: Prerequisites/`Run the stack` — replace `OPENROUTER_TOKEN` with
  `OPENCODE_API_KEY`, and add one sentence: create a personal key in the OpenCode
  Console (starts `oc_sk_`), put it in `.env`, and pick a Go/paid-covered model with
  `OPENCODE_MODEL` (default `deepseek-v4.1-flash`); free-tier chat models are refused
  (403) to external clients.
- **`docs/PROJECT_MAP.md`**: overview sentence "asks an LLM (OpenRouter)" → OpenCode;
  request-flow step 2 names the OpenCode endpoint/model and the two messages;
  Environment table row `OPENROUTER_TOKEN` → `OPENCODE_API_KEY` (required at request
  time) plus `OPENCODE_CHAT_URL` / `OPENCODE_MODEL` (optional, defaults shown);
  Gotchas entry 191–193 replaced: the token print and duplicated `role` are fixed, and
  the new gotcha is "free-tier models 403 externally, use a Go model" plus "the Go URL
  is `https://opencode.ai/inference/go/openai/v1/chat/completions`; pay-as-you-go drops
  the `/go`".
- **`docs/RELEASE.md`**: Preconditions — `.env` contains a non-empty
  `OPENCODE_API_KEY` (personal `oc_sk_...` key); Verification — the existing
  `POST /api/v1/reel/generate_reel` step now requires it, and a 502
  `stage:"dialogue"` naming the key means the variable is missing.

No other doc claims need to change; `AGENTS.md` has no provider reference.

## 6. Files touched

| File | Change |
|---|---|
| `backend/.../dialogue/DialogueService.java` | rewrite transport/payload/config per §1–2 |
| `backend/.../resources/application.properties` | replace `openrouter-token`, add 5 `opencode-*` keys |
| `backend/src/test/.../dialogue/DialogueServiceTest.java` | new stub-server test (§3) |
| `backend/src/test/.../BackendApplicationTests.java` | property override rename |
| `compose.yaml` | env block |
| `.env.example` | new variables |
| `README.md`, `docs/PROJECT_MAP.md`, `docs/RELEASE.md` | §5 |

Not touched: `config.java`, `ReelController`, `ReelService`, `VoiceService`, `Prompt`,
`build.gradle`, `frontend/**`, `voice_service/**`.

## 7. Risks and failure modes

| Risk | Behaviour today | Mitigation in this design | Detection |
|---|---|---|---|
| Key missing/blank | NPE-style failure or empty bearer | explicit request-time `DialogueServiceException` naming `OPENCODE_API_KEY`; startup unaffected | AC 11 test, 502 body |
| Key rotation / revocation | — | 401 becomes 502 with status + redacted body; no key in message | `non2xxThrowsWithRedactedBody` |
| Go vs pay-as-you-go URL mismatch (`/inference/go` vs `/inference`) | 404/403, opaque | URL configurable; wrong path fails `requestShapeIsOpenAiCompatible` in tests; docs state both forms | stub path assertion + 502 body |
| Model not covered by Go | 403/404 | `OPENCODE_MODEL` configurable; docs state free models 403 externally and the default is Go-covered | 502 body after live call |
| `x-opencode-session` format/requirement | request rejected or mis-attributed | header always present, `ses_` + UUID per call, never logged | `sessionIsNewPerCall` |
| Provider latency > read timeout | request hangs (today: forever) | 120 s read timeout, 10 s connect; failure is 502 dialogue, not a hung worker | `readTimeoutFailsFast` |
| Key leaking via logs/errors | printed to stdout today | no logging of key/session/body; `redact()` on every exception string | `non2xxThrowsWithRedactedBody`; `git grep oc_sk_` |
| Body redaction misses a novel echo | — | exact-key replace plus `oc_sk_…` pattern | reviewed by inspection |
| Stub test drift (`HttpServer` module, thread leak) | — | JDK module is in the default root set; `server.stop(0)` in `@AfterEach`; sequential requests only | suite hangs/flakes |
| Deliberate behaviour change: a response with no `choices`/content now throws 502 instead of returning a one-empty-line reel with HTTP 200 | silently empty reel | documented here; still 502 `stage:"dialogue"`, no response-field change | AC 9 inspection + review |
| Compose `${OPENCODE_API_KEY}` unset warns on `docker compose config` | warning only | accepted, same class as the old `OPENROUTER_TOKEN` warning | AC 7 |

No stack limitation blocks this design: `HttpURLConnection`, `org.json`, Jackson and
`com.sun.net.httpserver` are all already available on JDK 17 with no dependency change
(AC 12). A `RestTemplate`-based rewrite was rejected because it would change timeout
ownership and the test surface for no gain.

## 8. Test plan → acceptance criteria

| AC | Evidence |
|---|---|
| 1 | `git grep -n -i "openrouter\|deepseek-chat-v3.1" -- ":!docs/specs"` → empty after §1/§4/§5 |
| 2 | `sendsSystemThenUserMessage`, `requestShapeIsOpenAiCompatible` |
| 3 | `sessionIsNewPerCall`, `requestShapeIsOpenAiCompatible` |
| 4 | `non2xxThrowsWithRedactedBody`, `readTimeoutFailsFast`, inspection (no key concatenation) |
| 5 | the seven stub tests + the four scratch mutations in §3 |
| 6 | `npm run check` (new test + 9 existing) |
| 7 | `docker compose config -q` with/without `OPENCODE_API_KEY`; `docker compose config` shows the three vars |
| 8 | live `curl.exe` command from spec AC 8; skipped-with-command if no key |
| 9 | `git diff --stat` scope in §6; `splitsResponseOnSlash` |
| 10 | read `README.md`, `docs/PROJECT_MAP.md`, `docs/RELEASE.md` |
| 11 | `missingKeyFailsBeforeAnyRequest` + `BackendApplicationTests` without the property |
| 12 | `git diff backend/backend/build.gradle` empty; `git grep oc_sk_` empty |

## 9. Rollback

- Revert the feature commit(s): `git revert <sha>` (or `git checkout -- <files>` on a
  single branch). No schema, volume, or data migration is involved, so no cleanup step.
- **OpenRouter is intentionally not restored.** A revert returns the tree to a state
  that needs `OPENROUTER_TOKEN`, which this deployment does not have; that is a
  diagnostic fallback, not an operational one. For an incident, prefer the config
  levers in order: (1) correct `OPENCODE_MODEL`, (2) correct `OPENCODE_CHAT_URL`
  (`/go` present for Go, absent for pay-as-you-go), (3) rotate `OPENCODE_API_KEY`,
  then `docker compose up -d --build backend` (rebuild is required because the image
  bakes `application.properties`, but the key reaches it through compose env).
- `.env` changes need only `docker compose up -d backend`, not a rebuild.

## 10. Out of scope

Mirrors the spec: no OpenRouter fallback or provider-selection UI; no retries, backoff,
circuit breaking, streaming, caching, token accounting, or prompt redesign; no
authn/authz or rate limiting on the backend API; no `GITHUB_TOKEN` removal; no TTS,
alignment, reel-assembly, or frontend work (request/response fields unchanged); no
secrets in the repo, CI, or docs; no automated Console key creation.
