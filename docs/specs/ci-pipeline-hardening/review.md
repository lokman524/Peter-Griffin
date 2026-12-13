---
status: draft
owner: reviewer
depends_on: [spec.md]
---

# Review: ci-pipeline-hardening

Round 2. Findings 1–5 are resolved with the evidence below; findings 6–7 stay open as
verifier items. **No blockers.**

## Findings

### 1. resolved (minor) — The voice_service start command is now asserted

`.github/workflows/ci.yml:80`

Why it mattered: AC 7(c) requires *both* Dockerfiles to be checked for "existence, a
maintained base image, expected exposed port, expected start command"; the voice
service — the one file no PR build ever runs — had no `CMD` assertion.

Fix applied: `grep -q 'CMD \["uvicorn", "main:app"' voice_service/Dockerfile`.

Evidence: ran the whole "Assert Dockerfiles" block (`ci.yml:66-80`) in Git Bash against
the real tree → `ASSERTIONS_OK`, exit 0. Discrimination checked separately with the
same pattern via `grep -f`: the real Dockerfile and a correct
`CMD ["uvicorn", "main:app", "--host", …]` line match (exit 0), a wrong
`CMD ["uvicorn", "app:app", …]` line does not (exit 1). The assertion is
format-sensitive by design, so an innocuous `CMD` reformat will fail the job — which
is the point of pinning it.

### 2. resolved (minor) — Skipped tests no longer satisfy the zero-test guard

`scripts/check.mjs:119`, `scripts/check.mjs:123`, `scripts/check.mjs:130`

Why it mattered: a `@Disabled` suite writes `tests="1" skipped="1"`, so "no test body
executed" reported a pass; `counts.skipped` was summed but discarded.

Fix applied: guard is now `counts.tests - counts.skipped === 0`, the failure detail
reads `0 tests executed (N skipped) — …`, and the pass detail appends `N skipped`.

Evidence: arithmetic reproduced in-memory against the real XML
(`tests=1, skipped=0` → 1 − 0 ≠ 0 → pass) and with `skipped=1` (→ 0 → fail); real runs
print `1 test(s), 0 failure(s), 0 error(s), 0 skipped` and exit 0. Note for the
verifier: the pass detail now has four fields, one more than `design.md:192` shows —
intended, not drift.

### 3. resolved (minor) — Docker PATH advice no longer recommends the full exe path

`docs/PROJECT_MAP.md:94-97`

Why it mattered: calling `DockerDesktop\resources\bin\docker.exe` by full path breaks
every registry operation with `error getting credentials - err:
exec: "docker-credential-desktop": executable file not found in %PATH%` (reproduced
in round 1), while the note implied it was the workaround.

Fix applied: the note now says to prepend the directory
(`$env:Path = "$env:LOCALAPPDATA\Programs\DockerDesktop\resources\bin;$env:Path"`),
keeps "restarting the shell is the permanent fix", and explicitly warns that the full
path breaks `docker-credential-desktop` lookups. Encoding verified: the em dash on
line 97 is a real U+2014, not mojibake.

### 4. resolved (question) — The JUnit count is parsed from `<testsuite>` only

`scripts/check.mjs:64-65`

Why it mattered: the numeric regex scanned the whole document, which also contains the
test JVM's stdout in `<system-out>` CDATA (2.6 KB in this repo's XML).

Fix applied: `xml.match(/<testsuite\b[^>]*>/)?.[0] ?? ""` scopes every `num()` call to
the opening tag.

Evidence: real XML → `{tests:1, skipped:0, failures:0, errors:0}`. Injecting
`tests="9" failures="7" errors="5"` into the CDATA still yields `1/0/0/0`. A document
with no `<testsuite>` tag yields `0` (fail-closed), and a tag rewritten to
`tests="0"` yields `0`. `\b` means a future surefire-style `<testsuites>` wrapper would
also read as 0, i.e. still fails closed rather than passing silently.

### 5. resolved (question) — An explicit `JAVA_HOME` ≥ 17 is now inherited

`scripts/check.mjs:103-109`

Why it mattered: `detectJava()` prefers the highest major, so on `ubuntu-latest` it can
pick a 21 JDK from `/usr/lib/jvm` and force it into the wrapper's `JAVA_HOME`, ignoring
the 17 that `actions/setup-java` pinned.

Fix applied: `explicitMajor = javaMajorOf($JAVA_HOME/bin/java)`, `explicitUsable` when
it is ≥ 17; only when it is unusable does the code fall back to
`dirname(dirname(java.source))`. `scripts/lib/run.mjs` is unchanged (confirmed: absent
from `git status`); `javaMajorOf` and `isWin` were already exported, so no new helper
or dependency.

Evidence: decision reproduced with the real helpers — `JAVA_HOME`=Temurin 17 →
`explicitMajor 17, honored true, fallsBack false`; `JAVA_HOME`=JRE 1.8.0_431 →
`8, false, true`; nonexistent `JAVA_HOME` → `null, false, true`; unset → `null, false,
true`. End-to-end `--only=backend` passes in all four configurations (`A` unset, `B`
17, `C` Java 8, `D` bogus path), each printing
`1 test(s), 0 failure(s), 0 error(s), 0 skipped`.

### 6. open (question) — AC 4's console clause cannot be satisfied by Gradle 8.13

`docs/specs/ci-pipeline-hardening/spec.md:73-78`

AC 4 asks that "the console shows `BackendApplicationTests` executed rather than
`NO-SOURCE`/up-to-date". Gradle 8.13 prints only `> Task :test` for a passing test
(confirmed again in round 2), so the literal check is unmeetable without adding
`testLogging { events "passed" }`, which tasks.md forbids.

Minimal fix: none in code; record in `verify.md` that the substitute evidence is
`> Task :test` (executed, not `NO-SOURCE`, not `UP-TO-DATE`) plus the fresh XML.

### 7. open (question) — progress.md records conclusions, not captured output

`docs/specs/ci-pipeline-hardening/progress.md:18-19`

T8/T9 are marked `pass` with one-line summaries, and the two negative tests (AC 5
zero-test, AC 6 aligner) still have no captured raw output or exit codes. The two
negatives are the part a verifier cannot cheaply re-derive and are the core of AC 5/6.

Minimal fix: paste the actual `[FAIL] backend test — 0 tests executed …` and
`[FAIL] python syntax — whisper_aligner.py: …` lines with `$LASTEXITCODE` into
`verify.md` before AC 5 and AC 6 are signed off.

## Round 2 regression checks

Touched lines only, all run on the current working tree:

- `node scripts/check.mjs --only=backend` (no `JAVA_HOME`) → `[PASS]`, `1 test(s), 0
  failure(s), 0 error(s), 0 skipped`, exit 0.
- `node scripts/check.mjs --only=python` → `[PASS] python syntax`, exit 0.
- `npm run check` → 4 PASS (`frontend lint`, `frontend build`, `backend test`,
  `python syntax`), `check passed.`, exit 0.
- `npm run doctor` → `0 error(s), 2 warning(s)` — the same two pre-existing warnings
  (tracked media, docker not on PATH); no new warning from the docs edit.
- `docker run --rm -v $PWD:/repo rhysd/actionlint:latest` → exit 0, so the added
  `grep` line does not disturb the step's shellcheck cleanliness or YAML validity.
- Import line in `check.mjs:11` resolves (`javaMajorOf`, `isWin` exported by
  `scripts/lib/run.mjs:51,8`); `scripts/` is not linted by `npm run check`, so no
  formatting gate applies.
- Working tree unchanged apart from the same 9 allowlisted files plus
  `docs/specs/ci-pipeline-hardening/`; `scripts/lib/run.mjs`, dependency files and the
  spec folder's opening artifacts are untouched.

## Verified (round 1, unchanged by these fixes)

- actionlint exit 0; the `! grep … || { echo; exit 1; }` construction is correct under
  `set -euo pipefail`; `docker compose config -q` with dummy env exits 0; both
  `docker build --check` runs report "no warnings found"; `imagetools inspect
  python:3.11-slim` resolves.
- Backend image builds (415 MB) with `CMD ["java","-jar","/app/backend-0.0.1-SNAPSHOT.jar"]`,
  `EXPOSE 8080`, same jar name, no `openjdk:` layer; the `ci.yml:103-127` probe loop run
  verbatim reaches `Started BackendApplication` with `State.Running=true` and does not
  need `GITHUB_TOKEN`.
- Zero-test/stale-XML guard: `cleanTest test` executed `:test` twice in a row with a
  count of 1 both times; no `gradle.properties`, so no `FROM-CACHE` count is possible.
- Test scoping: the three injected `app.api.*` keys are all covered; `github-token` is
  injected by no bean; `tasks.named('test')` is the only build change.
- Scope: 9 allowlisted files only; no dependency-file changes; no `secrets.` or
  `echo … TOKEN`; `git diff --check` clean; `AGENTS.md` is 51 lines.
- AC 1, 2, 7, 9, 10 remain post-push per the spec's Verification limits.

## Verdict

approve — findings 1–5 are resolved and verified; findings 6–7 are documentation/
evidence items for the verifier, not code changes.
