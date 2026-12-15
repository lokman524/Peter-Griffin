---
status: draft
owner: planner
depends_on: [design.md]
---

# Tasks: opencode-dialogue-provider

One task at a time, in order. Each task ends with `npm run check` green and a clean
`git diff` limited to the files named in it. No commits, pushes, deploys, or
`docker compose up`. No new dependency. No backend request/response, frontend, or TTS
changes. Never print `OPENCODE_API_KEY`, a session header, or a request body that
contains them.

**Human precondition:** a personal `oc_sk_...` key in the root `.env` is needed only
for T4's live step. T1–T3 and every stub test run without it.

**Why T1 before T2:** the repo rule is that every task leaves `npm run check` green;
the new stub test is red until the provider exists, so the implementation lands first
and the test is added in T2.

**Environment notes (Windows dev box):** `npm run check` is the gate for all four
tasks; if it reports `found Java 8`, set `$env:JAVA_HOME` to a JDK 17 before running.
`docker` may need
`$env:Path = "$env:LOCALAPPDATA\Programs\DockerDesktop\resources\bin;$env:Path"`
(see `docs/PROJECT_MAP.md` Gotchas). If Docker is still unavailable, report the
compose commands as **skipped with the exact command**, not as passed.

---

## T1 — Replace the OpenRouter call with the configured OpenCode chat call

**Files**

- `backend/backend/src/main/java/org/petergriffin/backend/dialogue/DialogueService.java`
- `backend/backend/src/main/resources/application.properties`
- `backend/backend/src/test/java/org/petergriffin/backend/BackendApplicationTests.java`
- `compose.yaml`
- `.env.example`

**Changes** (design §1, §2, §4)

1. `application.properties`: delete `app.api.openrouter-token = ${OPENROUTER_TOKEN}`;
   add
   ```properties
   app.api.opencode-key = ${OPENCODE_API_KEY:}
   app.api.opencode-chat-url = ${OPENCODE_CHAT_URL:https://opencode.ai/inference/go/openai/v1/chat/completions}
   app.api.opencode-model = ${OPENCODE_MODEL:deepseek-v4.1-flash}
   app.api.opencode-connect-timeout-ms = ${OPENCODE_CONNECT_TIMEOUT_MS:10000}
   app.api.opencode-read-timeout-ms = ${OPENCODE_READ_TIMEOUT_MS:120000}
   ```
2. `DialogueService`: remove the `@Value` field and the commented-out GitHub/Azure
   block; add the five-argument constructor from design §1 with `private final` fields.
   Implement design §2 steps 1–9: per-call `ses_<uuid>`, blank-key guard throwing
   `DialogueServiceException` naming `OPENCODE_API_KEY`, two `JSONObject` messages
   (`system` = `prompt.getPromptSettings()`, `user` = `prompt.getPromptContent()`),
   `model` from config, headers `Content-Type`, `Accept`, `Authorization: Bearer`,
   `User-Agent: peter-griffin/1.0`, `x-opencode-session`, connect/read timeouts,
   full-body read, non-2xx → `DialogueServiceException` with status + redacted body,
   `IOException`/timeout → `DialogueServiceException`, `choices[0].message.content`
   parse, `split("/")` unchanged, `disconnect()` in `finally`, no logging.
   Add `private String redact(String)` per design §2 (exact key + `oc_sk_…` pattern →
   `[REDACTED]`).
3. `BackendApplicationTests`: `app.api.openrouter-token=test-token` →
   `app.api.opencode-key=test-key` (other two properties unchanged).
4. `compose.yaml` `backend.environment`: replace `- OPENROUTER_TOKEN=${OPENROUTER_TOKEN}`
   with the three `OPENCODE_*` lines from design §4 (`:-` defaults for URL/model).
5. `.env.example`: replace `OPENROUTER_TOKEN=` with `OPENCODE_API_KEY=`,
   `OPENCODE_CHAT_URL`, `OPENCODE_MODEL` and the comments from design §4.

Do **not** touch `config.java`, `ReelController`, `ReelService`, `VoiceService`,
`Prompt`, `build.gradle`, `README.md`, or `docs/`.

**Verify**

```powershell
npm run check
```

Expected: no `[FAIL]` line; `[PASS] backend test — 9 test(s), 0 failure(s), 0 error(s), 0 skipped`;
final summary `check passed.` (new tests arrive in T2, so the count is still 9).

```powershell
docker compose config -q; "exit=$LASTEXITCODE"
$env:OPENCODE_API_KEY='dummy'; docker compose config -q; "exit=$LASTEXITCODE"; Remove-Item Env:OPENCODE_API_KEY
docker compose config | Select-String -Pattern "OPENCODE_"
```

Expected: `exit=0` twice (the unset run may warn
`The "OPENCODE_API_KEY" variable is not set` — acceptable); the `Select-String` output
shows all three `OPENCODE_*` variables with the Go URL and `deepseek-v4.1-flash`
resolved.

```powershell
git grep -n -i "openrouter\|deepseek-chat-v3.1" -- backend compose.yaml .env.example
```

Expected: no output (docs still mention OpenRouter and are handled in T3).

Spot-check: `git grep -n "Using API Token" -- backend` → no output;
`git diff --stat` lists only the five files above.

**Advances:** AC 1 (code/config half), AC 2, AC 3, AC 4, AC 7, AC 11, AC 12.
**Rollback if red:** `git checkout -- <the five files>`; the old OpenRouter code needs
`OPENROUTER_TOKEN`, so a red T1 must be fixed forward, not left half-applied.

---

## T2 — Pin the request shape with a network-free `DialogueServiceTest`

**File**

- `backend/backend/src/test/java/org/petergriffin/backend/dialogue/DialogueServiceTest.java` (new)

**Changes** (design §3)

JDK `com.sun.net.httpserver.HttpServer` on `127.0.0.1:0`, context
`/openai/v1/chat/completions`, `@AfterEach` `server.stop(0)`; service constructed as
`new DialogueService("http://127.0.0.1:" + port + "/openai/v1/chat/completions", "test-key", "test-model", 1000, 2000)`.
Eight tests, named exactly:

1. `requestShapeIsOpenAiCompatible` — `POST`, path match, `Content-Type: application/json`,
   `Authorization: Bearer test-key`, `User-Agent: peter-griffin/1.0`,
   `x-opencode-session` starts with `ses_`.
2. `sendsSystemThenUserMessage` — `model == "test-model"`; `messages.size() == 2`;
   roles `system`,`user`; contents equal the `Prompt` getters and differ; no duplicated
   key inside a single message object.
3. `splitsResponseOnSlash` — `one/two/*TIME*` → `["one","two","*TIME*"]`;
   `a//b` → `["a","","b"]`.
4. `sessionIsNewPerCall` — two calls → two requests, both `ses_`, values differ.
5. `non2xxThrowsWithRedactedBody` — 401 body contains `marker-401` and the literal
   `test-key`; thrown `DialogueServiceException` contains `401` and `marker-401`,
   does not contain `test-key`.
6. `readTimeoutFailsFast` — handler sleeps 3000 ms, service read timeout 250 ms;
   `DialogueServiceException` within < 2500 ms; message has no key.
7. `missingKeyFailsBeforeAnyRequest` — empty key → `DialogueServiceException` naming
   `OPENCODE_API_KEY`; request counter stays 0.
8. `blankContentFailsAsProviderError` — a 200 with `choices[0].message.content == ""`
   and a 200 with `{}` both throw `DialogueServiceException`
   (`stage() == "dialogue"`), not an empty reel and not an NPE.

No Mockito, no Spring context, no `build.gradle` edit.

**Verify**

```powershell
cd backend/backend; .\gradlew.bat --no-daemon cleanTest test --tests "org.petergriffin.backend.dialogue.DialogueServiceTest"; cd ../..
```

Expected: `BUILD SUCCESSFUL`, and
`backend/backend/build/test-results/test/TEST-org.petergriffin.backend.dialogue.DialogueServiceTest.xml`
reports `tests="8" failures="0" errors="0"`.

```powershell
npm run check
```

Expected: `[PASS] backend test — 17 test(s), 0 failure(s), 0 error(s), 0 skipped` and
`check passed.`

**AC 5 negative check (scratch only, revert immediately, never commit)** — run
`npm run check -- --only=backend` after each single mutation and confirm it fails:

| Mutation | Failing test |
|---|---|
| put `role` twice on one message object | `sendsSystemThenUserMessage` |
| URL path `/api/v1/chat/completions` | `requestShapeIsOpenAiCompatible` (stub answers 404) |
| drop the `Authorization` header | `requestShapeIsOpenAiCompatible` |
| drop `x-opencode-session` | `requestShapeIsOpenAiCompatible` |
| return `content` unsplit | `splitsResponseOnSlash` |
| hardcode the model | `sendsSystemThenUserMessage` |

Restore the original file after each mutation; finish with a green
`npm run check` and `git status --short` showing only `DialogueServiceTest.java` added.

**Advances:** AC 2, AC 3, AC 4, AC 5, AC 6, AC 9 (split semantics), AC 11.
**Rollback if red:** delete the new test file (it is the only addition).

---

## T3 — Document key creation, configuration, and the free-tier limit

**Files**

- `README.md`
- `docs/PROJECT_MAP.md`
- `docs/RELEASE.md`

**Changes** (design §5)

- `README.md`: Prerequisites — replace `OPENROUTER_TOKEN` with `OPENCODE_API_KEY`;
  Run-the-stack comment — `cp .env.example .env  # then set OPENCODE_API_KEY`. Add one
  short paragraph: create a personal key in the OpenCode Console (`oc_sk_...`), put it
  in `.env`; the default model `deepseek-v4.1-flash` is covered by Go (override with
  `OPENCODE_MODEL`); free-tier chat models answer **403** to external clients.
- `docs/PROJECT_MAP.md`: overview "LLM (OpenRouter)" → OpenCode; request-flow step 2
  names `POST https://opencode.ai/inference/go/openai/v1/chat/completions` and the
  `system`+`user` messages; Environment table — replace the `OPENROUTER_TOKEN` row with
  `OPENCODE_API_KEY` (required, request time), `OPENCODE_CHAT_URL` (default Go URL),
  `OPENCODE_MODEL` (default `deepseek-v4.1-flash`); replace the Gotchas entry about the
  token print / duplicated `role` with: the two defects are fixed, free-tier models are
  refused externally, and the Go URL keeps `/go` while pay-as-you-go drops it.
- `docs/RELEASE.md`: Preconditions — `.env` has a non-empty `OPENCODE_API_KEY`
  (`oc_sk_...`); Verification — the existing `generate_reel` step needs it, and a 502
  `{"stage":"dialogue"}` naming `OPENCODE_API_KEY` means it is missing.

Do not edit spec/design files, specs of other features, or code.

**Verify**

```powershell
npm run check; npm run doctor
```

Expected: `check passed.`; doctor reports no `FAIL` (existing warnings are fine).

```powershell
git grep -n -i "openrouter\|deepseek-chat-v3.1" -- ":!docs/specs"
```

Expected: no output (AC 1 complete for live files).

```powershell
Select-String -Path README.md,docs/PROJECT_MAP.md,docs/RELEASE.md -Pattern "oc_sk_|OPENCODE_API_KEY|OPENCODE_MODEL|403"
```

Expected: at least one hit per fact: key creation + `oc_sk_`, the env var, the model,
and the 403 note.

```powershell
git grep -n -E 'oc_sk_[A-Za-z0-9_-]{8,}'
```

Expected: no output — no real key was pasted into the docs; bare `oc_sk_...`
placeholder examples are allowed and do not match.

**Advances:** AC 1 (docs half), AC 10.
**Rollback if red:** `git checkout -- README.md docs/PROJECT_MAP.md docs/RELEASE.md`.

---

## T4 — Verify against the spec (no edits)

**Files:** none. This task only runs commands and writes the report into
`docs/specs/opencode-dialogue-provider/verify.md` (verifier-owned; do not create
`progress.md`).

**Steps**

1. ```powershell
   npm run check
   ```
   Expect `[PASS] backend test — 17 test(s), 0 failure(s), 0 error(s), 0 skipped`,
   four PASS lines, `check passed.` (AC 6).
2. ```powershell
   docker compose config -q; "set-exit=$LASTEXITCODE"
   $env:OPENCODE_API_KEY='dummy'; docker compose config -q; "dummy-exit=$LASTEXITCODE"; Remove-Item Env:OPENCODE_API_KEY
   ```
   Expect both `0`; unset-variable warning acceptable (AC 7). If `docker` is not on
   PATH, record the command as skipped with that reason.
3. Stub proof without a network: rerun only the new class
   `.\gradlew.bat --no-daemon cleanTest test --tests "*DialogueServiceTest"` from
   `backend/backend`; expect BUILD SUCCESSFUL, `tests="8"` (AC 5).
4. **Live (AC 8), conditional.** Check presence without printing the value:
   ```powershell
   docker compose config --format json | node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>{const k=(JSON.parse(s).services.backend.environment||{}).OPENCODE_API_KEY||'';console.log(k.trim()?'key present':'key MISSING')})"
   ```
   If `key MISSING`: record **AC 8 skipped, not passed**, with this exact command:
   ```powershell
   curl.exe -sS -X POST http://localhost:8080/api/v1/reel/generate_reel -H "Content-Type: application/json" -d '{"promptContent":"Photosynthesis converts light into chemical energy."}' -o reel.json -w "%{http_code}\n"
   ```
   If present: `docker compose up -d --build backend`, wait for 8080, run that command,
   expect `200`, then
   ```powershell
   node -e "const r=require('./reel.json');if(!Array.isArray(r.dialogues)||!r.dialogues.length)process.exit(1);if(!r.videoData||!r.videoData.sequence)process.exit(1);console.log('ok',r.dialogues.length)"
   ```
   prints `ok <n>`. A `401` means the key is wrong (`skipped/failed`, not passed); a
   `403` means the model is not Go/paid-covered — change `OPENCODE_MODEL`, do not
   select a free-tier model.
5. Audit (AC 1, 9, 12):
   ```powershell
   git grep -n -i "openrouter\|deepseek-chat-v3.1" -- ":!docs/specs"
   git grep -n -E 'oc_sk_[A-Za-z0-9_-]{8,}'
   git diff --name-only | Select-String -Pattern "^(frontend|voice_service)/"
   git diff --stat backend/backend/build.gradle
   git diff --stat
   ```
   Expect: empty, empty (no real `oc_sk_` credential — `oc_sk_...` placeholders and the
   `oc_sk_…` redaction pattern do not match), empty, empty, and a stat limited to `DialogueService.java`,
   `application.properties`, `BackendApplicationTests.java`,
   `DialogueServiceTest.java`, `compose.yaml`, `.env.example`, `README.md`,
   `docs/PROJECT_MAP.md`, `docs/RELEASE.md` (AC 9 minimizes scope).
6. No-choices behaviour: confirm from code reading that a missing
   `choices[0].message.content` throws `DialogueServiceException` (502
   `stage:"dialogue"`), recorded as the deliberate change noted in design §7.

**AC matrix to report** — 1: step 5; 2/3: T2 tests; 4: T2 tests 5–6 + code read;
5: T2 mutations; 6: step 1; 7: step 2; 8: step 4 (pass or skipped); 9: step 5;
10: T3 grep; 11: T2 test 7 + context load; 12: step 5.

**Rollback if red:** none — report the failing command and output; do not paper over it
with edits. Fix forward in a new T1/T2-style task if the verifier finds a defect.
