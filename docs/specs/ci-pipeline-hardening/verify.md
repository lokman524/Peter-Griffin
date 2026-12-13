---
status: draft
owner: verifier
depends_on: [spec.md]
---

# Verify: ci-pipeline-hardening

Verification date: 2026-12-13 (local UTC+8; command timestamps below are UTC).
Branch `ci/workflow-scaffolding`, `HEAD = 5dad0a6eba679f21995685c75be4fbf29de90e4b`
(identical to `origin/ci/workflow-scaffolding`; the feature diff is **uncommitted** —
see Blockers).

Environment actually used:

- Node `v26.14.0` (engines `>=22`), npm `11.21.3`
- JDK 17 on PATH for the Gradle wrapper (`npm run doctor` → `PASS  JDK 17 for backend (Java 17)`)
- Docker Desktop 29.10.1, `linux/x86_64`, reached by prepending
  `C:\Users\sinlm\AppData\Local\Programs\DockerDesktop\resources\bin` to `$env:Path`
  (the bare `docker` is still absent from the default PATH of a shell started before
  the install, so `npm run doctor` warns about it — see AC 11).
- `gh` is **not** installed. The public API was used instead
  (`api.github.com/repos/lokman524/Peter-Griffin/actions/runs?branch=ci/workflow-scaffolding`).

No file outside this `verify.md` was edited. The only scratch directories created were
two `%TEMP%` copies, both deleted (see AC 5/6).

---

## 1. `npm run check` (AC 4, 5, 6, 12)

Command: `npm run check` (no `JAVA_HOME` set; `check.mjs` detected JDK 17 itself).

Raw output (four steps, verbatim apart from the Vite size-table spacing):

```
> peter-griffin@1.0.0 check
> node scripts/check.mjs

> peter-griffin@0.0.0 lint
> eslint .

[PASS] frontend lint (1.2s)

> peter-griffin@0.0.0 build
> vite build

vite v6.3.5 building for production...
transforming...
35 modules transformed.
rendering chunks...
computing gzip size...
dist/index.html                    0.47 kB gzip:  0.31 kB
dist/assets/index-CYH2QhRY.css    2.35 kB gzip:  0.85 kB
dist/assets/index-DOFnGyJq.js   192.54 kB gzip: 61.04 kB
built in 688ms

[PASS] frontend build (1.6s)
> Task :cleanTest
> Task :compileJava UP-TO-DATE
> Task :processResources UP-TO-DATE
> Task :classes UP-TO-DATE
> Task :compileTestJava UP-TO-DATE
> Task :processTestResources NO-SOURCE
> Task :testClasses UP-TO-DATE
> Task :test

BUILD SUCCESSFUL in 14s
5 actionable tasks: 2 executed, 3 up-to-date

[PASS] backend test (15.1s) — 1 test(s), 0 failure(s), 0 error(s), 0 skipped

[PASS] python syntax (0.2s)

--------------------------------------------------------
PASS  frontend lint
PASS  frontend build
PASS  backend test
PASS  python syntax
--------------------------------------------------------
check passed.

EXITCODE=0
```

Four steps, one `PASS` each, backend detail is non-zero (`1 test(s)`), `check passed.`,
**exit code 0**.

Environment noise (not a failure): the JVM prints
`OpenJDK 64-Bit Server VM warning: Sharing is only supported for boot loader classes …`
on stderr, which PowerShell wraps as `NativeCommandError`. The process exit code is 0
and Gradle reports `BUILD SUCCESSFUL`.

Note on the em dash: this console (OEM code page) renders `—` in `check.mjs` output as
`??`. Re-running with `[Console]::OutputEncoding = UTF8` prints the line correctly, so
the character in `scripts/check.mjs:32` is a real U+2014:

```
[PASS] backend test (15.5s) — 1 test(s), 0 failure(s), 0 error(s), 0 skipped
check passed.
EXITCODE=0
```

## 2. `npm run doctor` (AC 11, 12, 13)

Command: `npm run doctor`.

```
PASS  file AGENTS.md
PASS  file docs/PROJECT_MAP.md
PASS  file docs/RELEASE.md
PASS  file docs/specs/README.md
PASS  file docs/specs/_template/tasks.md
PASS  file README.md
PASS  file .env.example
PASS  file .gitignore
PASS  script setup
PASS  script check
PASS  script doctor
PASS  script smoke
PASS  script deploy
PASS  script rollback
PASS  engines.node
PASS  AGENTS.md commands
PASS  AGENTS.md length
PASS  no tracked .env
WARN  generated media not tracked ??44 file(s) tracked, e.g. voice_storage/0c882d69-bb25-4fa1-b264-bb080255aa08.mp3
PASS  no tracked build output
PASS  JDK 17 for backend (Java 17)
WARN  docker available ??docker not on PATH; compose deploy/smoke unavailable
PASS  frontend deps installed

0 error(s), 2 warning(s)

EXITCODE=0
```

- **`0 error(s)`**, **exit code 0**.
- Two warnings, verbatim (`??` is the console's rendering of the em dash): the
  pre-existing 44 tracked media files, and `docker not on PATH` — the latter is shell
  state, not a repo defect: the same shell after
  `$env:Path = "C:\Users\sinlm\AppData\Local\Programs\DockerDesktop\resources\bin;$env:Path"`
  runs `docker version` successfully (server `29.10.1`). Both warnings match the two
  reported as pre-existing in `review.md` ("same two pre-existing warnings"); no new
  warning comes from the docs edit.
- `PASS  AGENTS.md length` (51 lines) — the AC 13 length clause.

## 3. Linux case-sensitivity proof (AC 3)

`git ls-files frontend/src/components`:

```
InputForm.css
InputForm.jsx
Loading.jsx
Quiz.css
Quiz.jsx
Results.jsx
Video.jsx
```

Import lines in `frontend/src/components/*.jsx` (working tree): `InputForm.jsx` imports
`./Loading`, `./Quiz`, `./InputForm.css`; `Quiz.jsx` imports `./Video`, `./Results`,
`./Quiz.css`; `Video.jsx` imports only `react`. `Results.jsx` exists with that exact
casing.

No tracked lowercase import:

```
$ git grep -n 'from "\./results"' -- frontend/src
no tracked lowercase ./results import
```

**Positive (working tree, read-only mount, copy inside the container):**

```
docker run --rm -v "<repo>/frontend:/src:ro" -w /tmp node:22-slim sh -c "cp -r /src /w && cd /w && npm ci && npm run build"
…
vite v6.3.5 building for production...
transforming...
35 modules transformed.
dist/index.html                    0.47 kB gzip:  0.31 kB
dist/assets/index-CYH2QhRY.css    2.35 kB gzip:  0.85 kB
dist/assets/index-DOFnGyJq.js   192.54 kB gzip: 61.04 kB
built in 720ms
EXITCODE=0
```

**Negative (old tree from `git archive HEAD frontend` in a temp dir):**

First attempt failed for the wrong reason — piping `git archive` through the PowerShell
pipeline corrupted the tar (`tar.exe: Damaged tar archive (bad header checksum)`), the
tree never extracted, and the container failed on a missing `package-lock.json`
(exit 1, no `Could not resolve`). Discarded; redone with `git archive -o`:

```
git -C <repo> archive -o "$tmp\head.tar" HEAD frontend
tar -xf "$tmp\head.tar" -C $tmp
OLD-TREE-LINE: import Results from "./results";
lockfile_present=True

docker run --rm -v "$tmp\frontend:/src:ro" -w /tmp node:22-slim sh -c "cp -r /src /w && cd /w && npm ci && npm run build"
…
vite v6.3.5 building for production...
transforming...
25 modules transformed.
Build failed in 249ms
error during build:
Could not resolve "./results" from "src/components/Quiz.jsx"
file: /w/src/components/Quiz.jsx
…
EXITCODE=1
```

Both temp directory (`pg-ci-linux-neg-545494461`) and the earlier corrupt one were
deleted; `frontend/node_modules` on the host is intact and `git status` unchanged.

## 4. AC 4 — the test really executed

`backend/backend/build/test-results/test/` after the run in section 1:

```
TEST-org.petergriffin.backend.BackendApplicationTests.xml   2026/12/13 01:43:36   2679 bytes
```

XML, opening tag and testcase, verbatim:

```xml
<testsuite name="org.petergriffin.backend.BackendApplicationTests" tests="1" skipped="0" failures="0" errors="0" timestamp="2026-12-12T17:43:35.164Z" hostname="DESKTOP-6D79AK9" time="0.94">
<testcase name="contextLoads()" classname="org.petergriffin.backend.BackendApplicationTests" time="0.94"/>
```

`tests="1"`, `skipped="0"`, `failures="0"`, `errors="0"`, one testcase
`contextLoads()`.

**Review finding 6 disposition.** AC 4's console clause ("the console shows
`BackendApplicationTests` executed") is unmeetable on Gradle 8.13: the run prints only
`> Task :test` for a passing test, and `testLogging { events "passed" }` is out of
scope. The substitute evidence accepted here, as the reviewer proposed, is:

- `> Task :test` present and executed — the same run also prints
  `5 actionable tasks: 2 executed, 3 up-to-date`, and `:test` is **not** `NO-SOURCE`
  and **not** `UP-TO-DATE` (`:processTestResources NO-SOURCE` refers to resources, not
  the test task); and
- fresh XML written by that invocation (`timestamp="2026-12-12T17:43:35Z"`, mtime
  `01:43:36` local = `17:43:36Z`), matching the run window.

## 5. AC 5 / AC 6 — raw negative evidence (review finding 7)

Scratch copy: `%TEMP%\pg-ci-scratch-1711306027`, created with

```
robocopy . $scratch /MIR /XD .git node_modules build .gradle __pycache__
```

and **deleted afterwards** (`deleted C:\Users\sinlm\AppData\Local\Temp\pg-ci-scratch-1711306027`);
`Get-ChildItem $env:TEMP -Directory -Filter 'pg-ci-*'` then returned nothing. No tracked
file in the repo was touched.

### 5a. Zero-test guard, run twice (AC 5)

In the copy, `tasks.named('test')` was reverted to the pre-change commented form:

```groovy
//tasks.named('test') {
//	useJUnitPlatform()
//}
```

```
=== RUN 1 ===
> Task :testClasses
> Task :test
BUILD SUCCESSFUL in 13s
[FAIL] backend test (14.8s) ??0 tests executed (0 skipped) ??JUnit Platform is likely disabled; enable useJUnitPlatform() for the test task in backend/backend/build.gradle
check failed: 1 step(s). Fix the failures above.
EXITCODE_RUN1=1

=== RUN 2 (no source change) ===
> Task :testClasses UP-TO-DATE
> Task :test
BUILD SUCCESSFUL in 9s
[FAIL] backend test (9.3s) ??0 tests executed (0 skipped) ??JUnit Platform is likely disabled; enable useJUnitPlatform() for the test task in backend/backend/build.gradle
check failed: 1 step(s). Fix the failures above.
EXITCODE_RUN2=1
```

Both runs: `[FAIL] backend test — 0 tests executed (0 skipped) — …`, **exit code 1**
each time (`$LASTEXITCODE`), i.e. no stale-XML pass on the second run, and no
cached/up-to-date zero either — Gradle exited 0 and the guard was what failed.

### 5b. All tests `@Disabled` (skipped must not count as executed)

Same copy, `useJUnitPlatform()` restored, `@Disabled("verifier scratch copy only")`
added to `contextLoads()` plus its import:

```
> Task :testClasses
> Task :test
BUILD SUCCESSFUL in 14s
[FAIL] backend test (15.0s) ??0 tests executed (1 skipped) ??JUnit Platform is likely disabled; enable useJUnitPlatform() for the test task in backend/backend/build.gradle
check failed: 1 step(s). Fix the failures above.
EXITCODE=1
```

XML written by that run:

```xml
<testsuite name="org.petergriffin.backend.BackendApplicationTests" tests="1" skipped="1" failures="0" errors="0" …>
<testcase name="contextLoads()" classname="org.petergriffin.backend.BackendApplicationTests" time="0.0">
```

So a `tests="1" skipped="1"` suite fails the guard (review finding 2's fix holds).

### 5c. Real count twice on the fixed tree (AC 5 stale-XML clause)

On the working tree, `node scripts/check.mjs --only=backend` back to back:

```
=== RUN A ===
> Task :testClasses UP-TO-DATE
> Task :test
BUILD SUCCESSFUL in 14s
[PASS] backend test (15.0s) — 1 test(s), 0 failure(s), 0 error(s), 0 skipped
check passed.
EXITCODE_A=0

=== RUN B (immediately after, no source change) ===
> Task :testClasses UP-TO-DATE
> Task :test
BUILD SUCCESSFUL in 13s
[PASS] backend test (13.5s) — 1 test(s), 0 failure(s), 0 error(s), 0 skipped
check passed.
EXITCODE_B=0
```

XML after run B: `tests="1" skipped="0" failures="0" errors="0"
timestamp="2026-12-12T17:49:21.039Z"`, file mtime `2026-12-13T01:49:22+08:00` — rewritten
by run B, not left over from run A.

### 5d. Aligner coverage (AC 6)

`node scripts/check.mjs --only=python` on the working tree is `[PASS] python syntax`
(section 1). Negative, in the same scratch copy, `def (` appended to
`backend/backend/src/main/python/whisper_aligner.py` (last lines then read
`print(timestamps)def (`):

```
  File "backend/backend/src/main/python/whisper_aligner.py", line 20
SyntaxError: invalid syntax
[FAIL] python syntax (2.9s) ??whisper_aligner.py: File "backend/backend/src/main/python/whisper_aligner.py", line 20
check failed: 1 step(s). Fix the failures above.
EXITCODE=1
```

The failure detail names the aligner (`whisper_aligner.py: File
"backend/backend/src/main/python/whisper_aligner.py", line 20`) and the step exits 1 —
the old `voice_service`-only step could not have produced this line.

## 6. Docker (AC 7, 8)

Docker server reachable after the PATH fix: `docker version` → `29.10.1`,
`docker info` → `linux/x86_64`.

### 6a. `docker compose config -q` (AC 7a)

```
OPENROUTER_TOKEN=ci-dummy GITHUB_TOKEN=ci-dummy docker compose config -q
level=warning msg="…\compose.yaml: the attribute `version` is obsolete, it will be ignored, please remove it to avoid potential confusion"
EXITCODE=0
```

Exit 0; only the obsolete-`version` warning the design anticipated.

### 6b. Dockerfile assertions (AC 7c) and `--check` (AC 7c)

The workflow's assertion patterns, evaluated against the real files:

```
temurin17jdk=1  jre=1  expose8080=1  cmdbrace=1  openjdk_from=0
py311slim=1  expose8000=1  uvicorn_cmd=1
```

(`openjdk_from=0` makes the workflow's `! grep -qi '^FROM *openjdk:'` succeed.)

```
docker build --check backend/backend
#1 [internal] load build definition from Dockerfile
…
Check complete, no warnings found.
EXITCODE_BACKEND=0

docker build --check voice_service
#2 [internal] load metadata for docker.io/library/python:3.11-slim
…
Check complete, no warnings found.
EXITCODE_VOICE=0
```

### 6c. `docker build -t pg-backend:ci backend/backend` (AC 8)

The image already existed (`pg-backend:ci 415MB`, `pg-backend:review 415MB`); the exact
command was re-run on the current tree:

```
docker build -t pg-backend:ci backend/backend
#18 [stage-1 3/3] COPY --from=build /app/build/libs/backend-0.0.1-SNAPSHOT.jar ./backend-0.0.1-SNAPSHOT.jar
#18 CACHED
#19 exporting to image
#19 naming to docker.io/library/pg-backend:ci done
EXITCODE=0
```

Image config (jar name, entry point, port preserved; base is Temurin, not `openjdk`):

```
Id=sha256:8a0d8541cb2e04bac3298a9d19acb580287f4df7af4b8e684b19f9b23f47951b
Created=2026-12-12T16:53:24.436199328Z
Cmd=["java","-jar","/app/backend-0.0.1-SNAPSHOT.jar"]
Entrypoint=["/__cacert_entrypoint.sh"]
Exposed={"8080/tcp":{}}
history: ENV JAVA_HOME=/opt/java/openjdk …  (eclipse-temurin layer)
```

`backend/backend/Dockerfile` on disk: `FROM eclipse-temurin:17-jdk-jammy AS build` →
`FROM eclipse-temurin:17-jre-jammy`, `EXPOSE 8080`,
`CMD ["java", "-jar", "/app/backend-0.0.1-SNAPSHOT.jar"]`. No `openjdk:` line.

### 6d. Bounded startup probe (AC 8)

```
docker run -d --name pg-backend-ci -e OPENROUTER_TOKEN=test -e VOICE_URL=http://localhost:8000 -e VOICE_STORAGE=/tmp/vs pg-backend:ci
29fcf43688561c55e9720166661132bb4737a3f666ca07ec73be42a2d1df98a1
RUN_EXIT=0
STARTED_LOGLINE=True attempts=3
Tomcat started on port 8080 (http) with context path '/'
Started BackendApplication in 2.009 seconds (process running for 2.416)
STATE_RUNNING=true
HEALTH_STATUS=running
docker rm -f pg-backend-ci
pg-backend-ci
RM_EXIT=0
```

`Started BackendApplication` matched on the 3rd poll, `{{.State.Running}}` = `true`,
container still `running`, no `-p` mapping used, container removed afterwards
(`docker ps -a --filter name=pg-backend-ci` empty). `GITHUB_TOKEN` was not supplied and
startup succeeded, matching the spec's claim.

Not run: the full TTS image build (`voice_service`) — excluded from PR runs by spec and
by the workflow's `workflow_dispatch` guard.

## 7. Static checks

**Triggers (AC 1 static clause)** — `.github/workflows/ci.yml` lines 1-18:

```yaml
on:
  push:
  pull_request:
  workflow_dispatch:
    inputs:
      build_tts_image:
        description: "Build the full TTS image (downloads XTTS; slow)"
        type: boolean
        default: false
```

No `branches` filter anywhere in the file (`Select-String '^\s+branches'` → `(none)`).

**Hygiene (AC 9):**

```
L21: check:          L22: runs-on: ubuntu-latest   L23: timeout-minutes: 20
L55: docker:         L56: runs-on: ubuntu-latest   L57: timeout-minutes: 30   L58: needs: check
L13: permissions:    L14: contents: read
L18: cancel-in-progress: true        (concurrency group `ci-${{ github.ref }}` at L16-17)
L37: cache: gradle                   (actions/setup-java, distribution temurin, java-version "17")
L41: python-version: "3.11"
```

Both jobs declare a timeout; no job lacks one.

**No secrets (AC 10 static clause):**

```
$ Select-String .github/workflows/ci.yml -Pattern 'secrets\.|echo.*TOKEN'   (case-insensitive)
(no matches)
```

**No new dependency (AC 10 static clause):**

```
git diff -- frontend/package.json frontend/package-lock.json voice_service/requirements.txt backend/backend/build.gradle
--- a/backend/backend/build.gradle
+++ b/backend/backend/build.gradle
@@ -25,6 +25,6 @@ dependencies {
 	implementation("org.json:json:20231013")
 }
 
-//tasks.named('test') {
-//	useJUnitPlatform()
-//}
+tasks.named('test') {
+	useJUnitPlatform()
+}
```

The `dependencies { … }` block is untouched; `package.json`, `package-lock.json` and
`requirements.txt` produce no diff at all.

**Diff scope (AC 11 allowlist):**

```
 .github/workflows/ci.yml                           | 102 ++++++++++++++++++++-
 AGENTS.md                                          |   4 +-
 backend/backend/Dockerfile                         |  27 +++---
 backend/backend/build.gradle                       |   6 +-
 .../backend/BackendApplicationTests.java           |   6 +-
 docs/PROJECT_MAP.md                                |  16 +++-
 docs/RELEASE.md                                    |   3 +-
 frontend/src/components/Quiz.jsx                   |   2 +-
 scripts/check.mjs                                  |  83 +++++++++++++++--
 9 files changed, 217 insertions(+), 32 deletions(-)

?? docs/specs/ci-pipeline-hardening/
```

Every path is on the allowlist (`Quiz.jsx`, `build.gradle`,
`BackendApplicationTests.java`, the Dockerfile, `scripts/check.mjs`, `ci.yml`, the three
docs, plus the spec folder as untracked docs). `scripts/lib/run.mjs` is **not** in
`git status`. `Quiz.jsx` diff is exactly one line (`./results` → `./Results`);
`BackendApplicationTests.java` adds only the annotation properties; `AGENTS.md`,
`PROJECT_MAP.md`, `RELEASE.md` diffs are documentation only.

**Docs (AC 13):** `AGENTS.md` Commands now reads "frontend lint+build (Linux-safe),
backend tests (fails if 0 execute), python syntax incl. `whisper_aligner.py`" plus
"ci: push any branch — `.github/workflows/ci.yml` runs `check` + `docker`"; each claim
matches what was observed above (four steps, non-zero count, aligner named on failure,
check + docker jobs present). `docs/PROJECT_MAP.md` carries the same `check` row and adds
the `useJUnitPlatform()` zero-test guard, the "CI runs on every branch / a human must
push / Actions must be enabled" note, the `eclipse-temurin:17-*` note, and the corrected
Docker note (prepend the directory; full exe path breaks `docker-credential-desktop`).
`npm run doctor` → `PASS  AGENTS.md length`.

**Repo state of CI (AC 1/2/7/10 runtime clauses):** `gh` is not installed, so the public
API was queried:

```
GET /repos/lokman524/Peter-Griffin/actions/runs?branch=ci/workflow-scaffolding
→ 200, {"total_count":0,"workflow_runs":[]}

GET /repos/lokman524/Peter-Griffin/actions/runs?per_page=5
→ 200, total_count 0
GET /repos/lokman524/Peter-Griffin
→ default_branch "main", pushed_at "2026-12-12T16:08:48Z"
```

No workflow run exists for the branch — or for the repository at all.

---

## Acceptance criteria

| AC | Status | Evidence |
|---|---|---|
| 1 Trigger coverage | **not verified — post-push** | Static clause passes: `push:` with no `branches` filter, plus `pull_request:` and `workflow_dispatch:` (`ci.yml:3-11`); `Select-String '^\s+branches'` → `(none)`. The run clause is unmet: `GET …/actions/runs?branch=ci/workflow-scaffolding` → `total_count: 0`. No commit containing this work exists yet (see Blockers). |
| 2 Ubuntu check job green | **not verified — post-push** | No run exists (API). Local Linux proxy for the part that failed on Ubuntu: `node:22-slim` container `npm ci && npm run build` → exit 0, no `Could not resolve`; full `npm run check` → 4 PASS, exit 0. A local proxy cannot prove a GitHub Actions job. |
| 3 Linux case fix | **pass** | `git ls-files` shows `Results.jsx`; `git grep 'from "\./results"'` → no match; Linux container build on the working tree → exit 0 (`built in 720ms`); same build on `git archive HEAD frontend` → exit 1, `Could not resolve "./results" from "src/components/Quiz.jsx"`. |
| 4 Backend tests execute | **pass** | XML `tests="1" skipped="0" failures="0" errors="0"` + `<testcase name="contextLoads()" …/>`; `> Task :test` executed (not `NO-SOURCE`, not `UP-TO-DATE`), `BUILD SUCCESSFUL`, fresh timestamp/mtime. Console clause substituted per review finding 6 (Gradle 8.13 prints no PASSED line). |
| 5 Zero-test fails, no stale results | **pass** | Scratch: `[FAIL] backend test — 0 tests executed (0 skipped) — …` twice with exit 1 both times (RUN1 `14.8s`, RUN2 `9.3s`, `> Task :test` each time); `@Disabled` variant → `0 tests executed (1 skipped)`, exit 1; fixed tree → `1 test(s), 0 failure(s), 0 error(s), 0 skipped` twice, fresh XML each run, exit 0. |
| 6 Python syntax covers aligner | **pass** | `--only=python` → `[PASS] python syntax`, exit 0; scratch with `def (` appended → `[FAIL] python syntax — whisper_aligner.py: File "backend/backend/src/main/python/whisper_aligner.py", line 20`, exit 1. |
| 7 Docker validated in CI | **not verified — post-push** | Local clauses pass: separate `docker` job (`needs: check`, `timeout-minutes: 30`); (a) `docker compose config -q` → exit 0; (b) `docker build -t pg-backend:ci backend/backend` → exit 0; (c) both `docker build --check` → "no warnings found", all assertion patterns match (incl. `python:3.11-slim`, `EXPOSE 8000`, `CMD ["uvicorn", "main:app"`); TTS build gated on `workflow_dispatch && inputs.build_tts_image`. The PR-run log clause needs the pushed run. |
| 8 Temurin-based backend image runs | **pass** | Dockerfile uses `eclipse-temurin:17-jdk-jammy` → `17-jre-jammy`, no `openjdk:`; `docker build -t pg-backend:ci backend/backend` exit 0 (415 MB); runtime probe: `Started BackendApplication in 2.009 seconds`, `{{.State.Running}}` `true`, `HEALTH_STATUS=running`; image `Cmd`/`ExposedPorts` unchanged (`backend-0.0.1-SNAPSHOT.jar`, `8080/tcp`). |
| 9 CI hygiene declared | **pass** | `timeout-minutes` on both jobs (20/30), `concurrency` `ci-${{ github.ref }}` with `cancel-in-progress: true`, `permissions: contents: read`, `cache: gradle` (setup-java temurin 17), `python-version: "3.11"`. All verified by grep of the committed file; no job lacks a timeout. (That GitHub honours them is only observable in a run — AC 1/2 carry that.) |
| 10 No secrets, no new dependency | **not verified — post-push** | Static clauses pass: `secrets.\|echo.*TOKEN` → no matches; `package.json` / `package-lock.json` / `requirements.txt` diffs empty; `build.gradle` diff is the test task only. The clause "a completed run's logs contain no `OPENROUTER_TOKEN`/`GITHUB_TOKEN` value" requires the pushed run. |
| 11 Behavior unchanged / scope | **pass** | 9 modified files, all on the allowlist, plus untracked `docs/specs/ci-pipeline-hardening/`; `Quiz.jsx` = one import line; `BackendApplicationTests.java` = annotation properties only; `scripts/lib/run.mjs` untouched; `npm run doctor` → `0 error(s), 2 warning(s)`, both pre-existing. |
| 12 Local check parity | **pass** | `npm run check` → 4 PASS with `1 test(s) …`, exit 0; `npm run doctor` → `0 error(s), 2 warning(s)`, exit 0. No step skipped (JDK 17 present, Docker present). |
| 13 Docs match reality | **pass** | `AGENTS.md` Commands + `ci:` line and `docs/PROJECT_MAP.md` Commands/Gotchas describe the four steps, the zero-test guard, the aligner, both CI jobs, Temurin and the Docker PATH fix — each matches observed behavior; `npm run doctor` `PASS  AGENTS.md length`. |

### Review findings handed to verification

- **Finding 6 (AC 4 console clause):** confirmed unmeetable on Gradle 8.13; substituted
  `> Task :test` (executed) + fresh XML as recorded in section 4.
- **Finding 7 (progress.md lacks raw negative output):** raw `[FAIL]` lines and exit
  codes for both negatives are now captured in section 5, including the second zero-test
  run (stale-XML guard), the `@Disabled` variant, and the aligner line.

---

## Not verified / skipped

| Item | Reason | Exact command that would be run |
|---|---|---|
| AC 1/2 run existence and green `check` job | No push; repo has **zero** workflow runs (public API `total_count: 0`) | Actions UI, or `gh run list --branch ci/workflow-scaffolding --limit 5`, or `GET api.github.com/repos/lokman524/Peter-Griffin/actions/runs?branch=ci/workflow-scaffolding` |
| AC 7 PR-run log (no TTS build) | No run exists | same as above, inspect the `docker` job steps |
| AC 10 log scan for token values | No run exists | open the run's `check`/`docker` logs and search `OPENROUTER_TOKEN`/`GITHUB_TOKEN` |
| Full TTS image build | Out of scope; excluded from PR runs by spec | `docker build -t pg-tts:ci voice_service` |
| `actionlint` | Not re-run by the verifier (reviewer ran it, exit 0); not required by any AC | `docker run --rm -v "$PWD:/repo" -w /repo rhysd/actionlint:latest` |

## Blockers

1. **The change is uncommitted, so no post-push verification is possible yet.**
   `HEAD` = `origin/ci/workflow-scaffolding` = `5dad0a6`, and `git status --porcelain`
   lists 9 modified files plus the untracked `docs/specs/ci-pipeline-hardening/`. A
   human must commit and push before AC 1/2/7/10 can be confirmed; pushing as-is would
   publish nothing of this work.
2. **The repository has never run CI.** The public API reports `total_count: 0` for the
   branch *and* for the whole repo (default branch `main`, `pushed_at`
   `2026-12-12T16:08:48Z`). If Actions is disabled in Settings, the trigger fix changes
   nothing — the design lists this as a risk, and it is the first thing to check after
   the push (Settings → Actions → General).
3. **`gh` is not installed**, so the push confirmation must go through the Actions UI or
   the public API URL above; do not claim AC 1 from a local file read alone.

## Verdict

**Local verification passes; AC 1, 2, 7 and 10 remain unproven pending a human
commit + push and an observed Actions run.**

- AC 3, 4, 5, 6, 8, 9, 11, 12, 13: **pass**, each with executed commands and captured
  output above.
- AC 1, 2, 7, 10: locally verifiable clauses pass (triggers, hygiene, dependency diff,
  no secrets, compose/build/`--check`/startup probe), but the run/log clauses are
  `not verified — post-push`. No workflow run exists (`total_count: 0`), so nothing here
  may be reported as a green CI.
- No local failures were observed; no criterion failed.
