---
status: pending-human-decision
owner: implementer
task: T6 (Phase 3 gate — measure, do not implement)
depends_on: [design.md, measurements.md]
---

# Decision record: TTS provider (Phase 3 gate)

**This record does not change the product.** The default provider after T6 is
still **XTTS v2** with the trimmed `ref.wav`, served by
`petergriffin/tts-api:local` (`git diff --stat -- voice_service compose.yaml` is
empty; no code, compose, or default env was touched). T6 is a gate: it measures
two alternatives against the shipped XTTS baseline and asks the human for a
decision. **Human decision: `pending`.**

Measured on 2026-12-14 on the same host as `measurements.md` (Windows 11, Docker
Desktop 29.10.1, 16 GB RAM), XTTS healthy on `localhost:8000`.

---

## 1. Method

### 1.1 Fixed inputs — the same five sentences for every engine

Chosen to exercise a short question, a long clause with punctuation, digits, a
hyphenated compound, and an all-caps exclamation (`design.md` §5):

1. `Question one, what is photosynthesis?`
2. `Photosynthesis converts light into chemical energy, and it happens inside the chloroplast.`
3. `There are 3 stages, and the year is 2026.`
4. `This is a well-known, long-term, self-sustaining process.`
5. `WOW, THAT IS AMAZING!`

These are deliberately **not** the five sentences of `measurements.md` §6.3; this
gate uses its own fixed set so that both engines render byte-identical inputs.

### 1.2 XTTS (baseline)

Measured numbers are the already-recorded ones, not re-derived here:

- image size, compressed content size, RAM, cached startup: `measurements.md`
  §6.2, §7.7.3, §8.2;
- per-line latency 5 × 3: `measurements.md` §6.3;
- model on disk: `docker run --rm -v peter-griffin_tts-models:/m alpine sh -c 'du -sh /m/tts/*'`
  (re-run for this record: `1.7G /m/tts/tts_models--multilingual--multi-dataset--xtts_v2`,
  `141.0M` faster-whisper `base.en`).

The five T6 sentences were additionally rendered once through the live service to
produce the A/B audio (cross-check only — the row keeps the 5 × 3 §6.3 numbers):

```
# body passed as a file: `curl.exe -d '{"text":…}'` loses inner quotes on this host
@{ text = $s } | ConvertTo-Json -Compress | Set-Content -Encoding utf8 -NoNewline req_N.json
curl.exe -s -X POST http://localhost:8000/synthesize -H 'Content-Type: application/json' \
  --data-binary "@req_N.json" -o resp_N.json -w '%{http_code} %{time_total}'
# base64 → WAV
node -e "const j=require('./resp_N.json');require('fs').writeFileSync('xtts_sN.wav',Buffer.from(j.audio_base64,'base64'))"
```

Result: `http=200` on all five, `time_total` 8.84 / 13.80 / 10.74 / 10.86 / 8.15 s
(mean 10.48 s, max 13.80 s — one pass, so host-load noise is larger than the
difference to §6.3's 9.56 s mean / 13.55 s max; §6.3 stays the cited row).

### 1.3 Piper (scratch image, not part of the product)

Everything lives under `.deploy/scratch/` (`.deploy/` is gitignored; nothing was
added to `voice_service/`):

| Path | What |
|---|---|
| `.deploy/scratch/piper/Dockerfile` | `python:3.11-slim` + `piper-tts==1.9.1` + `onnxruntime==1.32.0`, no model baked in |
| `.deploy/scratch/piper/bench.py` | downloads the voice if absent, loads it, synthesizes the five sentences, prints JSON timings |
| `.deploy/scratch/piper/bench.log`, `warm-start.log` | raw run logs |
| `.deploy/scratch/voices/` | `en_US-lessac-medium.onnx` + `.onnx.json` (63.2 MB) |
| `.deploy/scratch/xtts/gen.ps1` | the XTTS render used for the A/B |
| `.deploy/scratch/audio/` | all WAVs, including the blind A/B pairs and `AB-KEY.txt` |

Commands:

```
docker build --progress=plain -t pg-piper-t6:local .deploy/scratch/piper
docker image inspect -f '{{.Size}}' pg-piper-t6:local
docker image ls --tree pg-piper-t6:local                       # DISK / CONTENT SIZE

# cold: empty voice dir → download + load + first WAV
docker run --rm -v "<repo>/.deploy/scratch/voices:/voices" \
  -v "<repo>/.deploy/scratch/audio:/audio" pg-piper-t6:local --phase first
# warm: voice already on disk
docker run --rm ... pg-piper-t6:local --phase first
# 5 sentences × 3 runs
docker run --rm ... pg-piper-t6:local --phase bench --runs 3
# idle RAM after load (detached, sampled with docker stats)
docker run -d --name pg-piper-idle ... pg-piper-t6:local --phase idle --idle-seconds 90
docker stats --no-stream --format '{{.Name}} {{.MemUsage}}' pg-piper-idle
docker exec pg-piper-idle sh -c 'cat /sys/fs/cgroup/memory.peak'
# peak RAM over one full 5 × 3 pass
docker run --rm --entrypoint sh ... pg-piper-t6:local \
  -c 'python /work/bench.py --phase bench --runs 3 > /audio/bench_peak.log 2>&1; echo peak_bytes=$(cat /sys/fs/cgroup/memory.peak)'
```

The voice is `en_US-lessac-medium` from `rhasspy/piper-voices`
(`en/en_US/lessac/medium/en_US-lessac-medium.onnx`, 63,201,294 B + 4,885 B json).
It is downloaded at container start, not baked into the image, so the two size
rows stay comparable with XTTS's volume-resident model.

**Piper has no HTTP layer here.** The scratch image runs a script, so its
"startup" is *container start → first WAV written*, not *→ `/health` 200*.
Wrapping it in uvicorn would add an unmeasured HTTP/ASGI cost; that is not
counted below.

### 1.4 Hosted

One documented provider was chosen — OpenAI `POST /v1/audio/speech`
(`gpt-4o-mini-tts`). **Not measured — no key is available on this machine**
(`TTS_HOSTED_API_KEY`, `OPENAI_API_KEY`, `ELEVENLABS_API_KEY` are all unset).
The command that would have been run, per sentence `N`:

```
curl.exe -s -X POST https://api.openai.com/v1/audio/speech \
  -H "Authorization: Bearer $env:TTS_HOSTED_API_KEY" \
  -H 'Content-Type: application/json' \
  --data-binary "@hosted_req_N.json" \
  -o .deploy/scratch/audio/hosted_sN.wav -w '%{http_code} %{time_total}'
# hosted_req_N.json: {"model":"gpt-4o-mini-tts","voice":"onyx","response_format":"wav","input":"<sentence N>"}
```

No latency, price, or quality number for it appears anywhere in this record,
because none was observed. Pricing and terms are the provider's published ones;
they were **not verified in this task**.

---

## 2. Comparison table

| Metric | **XTTS v2** (baseline, shipped) | **Piper** (`en_US-lessac-medium`) | **Hosted** (OpenAI `/v1/audio/speech`) | How measured |
|---|---|---|---|---|
| Runtime image size (disk) | **2,988,254,699 B** (2.99 GB) | **487,099,120 B** (487 MB) | n/a (client only) | `docker image inspect -f '{{.Size}}'` |
| Runtime image size (compressed content) | **670 MB** | **133 MB** | n/a | `docker image ls --tree` |
| Resident RAM, idle | **2.707 GiB** (60 s after `/health` 200) | **113.5 MiB** (`docker stats`), cgroup peak 118 MiB | not measured — `curl …/v1/audio/speech` — no API key on this machine | `docker stats --no-stream` |
| Resident RAM, peak | **2.946 GiB** (one 5-line pass; +0.24 GiB over idle) | **248 MiB** (`memory.peak` over one 5 × 3 pass) | not measured — same reason as above | `docker stats` / `/sys/fs/cgroup/memory.peak` |
| Startup, models cached | **≈ 32 s** container start → `/health` 200 (32.1 s, `measurements.md` §8.2) | **0.883 s** container start → first WAV (no HTTP layer); 1.44 s host wall for `docker run` | not measured — no API key | stopwatch + app log lines |
| Startup, cold (download included) | 148.3 s `xtts: ready` + 141 MB whisper fetch on an empty volume (§4, §6.5) | **6.59 s** → first WAV (63.2 MB voice fetched in 5.4 s); 7.09 s host wall | not measured — no API key | stopwatch + script markers |
| Per-line latency, mean / max (5 sentences × 3) | **9.56 s / 13.55 s** (§6.3) | **0.097 s / 0.176 s** | not measured — no API key | wall clock per line |
| On-disk model | **1.7 GiB** XTTS v2 + 141 MB `base.en` ⇒ 2.0 GB volume | **63,206,179 B** (63.2 MB) | n/a | `du -sh` in volume / `ls -l` |
| Output format | 24 kHz mono 16-bit PCM | 22.05 kHz mono 16-bit PCM | unknown, not measured | WAV header parse |
| Licence | **CPML — non-commercial** | engine **GPL-3.0-or-later**; voice **research-only** (§4) | provider ToS + user text leaves the machine | licence texts |
| Human fidelity rating (1–5) | **pending** | **pending** | not measured — no key, no audio | blind A/B, §3 |

Piper per-line detail (`bench.log`):

| Line | r1 | r2 | r3 | mean | max |
|---|---|---|---|---|---|
| 1 | 0.088 | 0.076 | 0.069 | 0.078 | 0.088 |
| 2 | 0.170 | 0.176 | 0.160 | 0.169 | 0.176 |
| 3 | 0.099 | 0.107 | 0.098 | 0.101 | 0.107 |
| 4 | 0.098 | 0.101 | 0.094 | 0.098 | 0.101 |
| 5 | 0.043 | 0.040 | 0.041 | 0.041 | 0.043 |

Overall mean **0.097 s**, max **0.176 s** (line 2, run 2). Line 2 produces 5.53 s
of audio in 0.169 s — roughly 33× faster than real time.

Ratios, for the reader who wants one line: Piper is **6.1× smaller on disk**
(2.99 GB → 487 MB) and **5.0× smaller to pull** (670 MB → 133 MB), uses **~24×
less idle RAM** (2.707 GiB → 113.5 MiB) and **~12× less peak RAM**
(2.946 GiB → 248 MiB), starts **~36× faster** when models are cached
(32 s → 0.88 s), and synthesizes a line **~98× faster** (9.56 s → 0.097 s). It
also produces a *different voice*, which is the whole question (§3).

---

## 3. Fidelity: blind A/B, human rating `pending`

Files (all in `.deploy/scratch/audio/`, untracked):

| Line | Blind pair | Unblinded originals |
|---|---|---|
| 1 | `ab_s1_A.wav`, `ab_s1_B.wav` | `xtts_s1.wav`, `piper_s1_r1.wav` |
| 2 | `ab_s2_A.wav`, `ab_s2_B.wav` | `xtts_s2.wav`, `piper_s2_r1.wav` |
| 3 | `ab_s3_A.wav`, `ab_s3_B.wav` | `xtts_s3.wav`, `piper_s3_r1.wav` |
| 4 | `ab_s4_A.wav`, `ab_s4_B.wav` | `xtts_s4.wav`, `piper_s4_r1.wav` |
| 5 | `ab_s5_A.wav`, `ab_s5_B.wav` | `xtts_s5.wav`, `piper_s5_r1.wav` |

The A/B mapping is randomised per line and stored in
`.deploy/scratch/audio/AB-KEY.txt` — read it only after filling in the ratings.
All three runs per line are kept as `piper_sN_r{1,2,3}.wav` for repeat listening.

**Rubric (1–5, anchored on the current reel):**

| Score | Meaning |
|---|---|
| 1 | wrong character and/or robotic — unusable |
| 2 | intelligible, clearly the wrong character |
| 3 | intelligible, plausibly the intended character but audibly different from the current reel |
| 4 | close to the current reel; differences audible in A/B but not in normal use |
| 5 | indistinguishable from the current reel in a blind A/B |

Anchors 1, 3 and 5 are `design.md` §5's wording; 2 and 4 are interpolations.

| Engine | Rating (1–5) | Rated by | Date |
|---|---|---|---|
| XTTS v2 | **pending** | human | — |
| Piper `en_US-lessac-medium` | **pending** | human | — |

The agent prepared the audio and the rubric and **did not rate the voices**.

---

## 4. Licensing

| Component | Licence | Consequence |
|---|---|---|
| **Coqui XTTS v2 model weights** | **Coqui Public Model License (CPML)** — **non-commercial**. Commercial use needs a commercial licence from Coqui. | The current default is fine for personal/non-commercial use. Shipping this commercially requires a Coqui licence *or* another provider. |
| Coqui TTS code (`coqui-tts==0.27.1`) | MPL-2.0 (the `coqui-tts` fork's own licence) | Not the blocker; the **weights'** CPML is. |
| The cloned voice itself | Derived from `voice_service/ref.wav` (the repo's own Peter Griffin reference clip) | Voice cloning of a copyrighted character/performance is a separate rights question for any distribution, independent of the engine. Unchanged by this gate. |
| **Piper engine (`piper-tts==1.9.1`, the version measured here)** | **GPL-3.0-or-later** — from the installed wheel's metadata (`pip show piper-tts` → `License: GPL-3.0-or-later`) | **This contradicts `design.md` §5's "Piper's engine is permissive".** The historical `rhasspy/piper` line was MIT (`piper-tts==1.2.0` metadata: `License: MIT`), but the package that installs today is the GPL fork. Distributing a Piper-based service means GPL-3.0-or-later obligations for the engine. |
| **Piper voice `en_US-lessac-medium`** | **Per-voice model-card terms**: the card points to the **Blizzard 2013 Lessac dataset licence**, a *Research Licence Agreement* — "Research Purposes only", explicitly excluding "development, marketing, commercialisation, sale or licencing of voice synthesis … products or services". | The free public voice catalogue is **not** automatically commercially usable, and its licence is not uniform per voice. Any voice chosen for production must be checked on its own model card. |
| A Peter Griffin voice for Piper | Does not exist in the public catalogue | Using Piper means either a different character or training/owning a voice model — a product decision, not a swap. |
| **Hosted provider** (e.g. OpenAI `/v1/audio/speech`) | Provider ToS + data processing terms; per-character pricing | **User text leaves the machine** (the reel script is sent to a third party), and cost scales with characters. Terms and pricing were **not verified in this task**. |

**Human licensing decision: `pending`.** Nothing above decides it: CPML makes the
status quo non-commercial, and the free Piper voices measured here are
research-only too, so "swap to Piper" is not a licence escape by itself.

---

## 5. Recommendation

**One recommendation: keep XTTS v2 as the default provider; do not change the
provider in this feature.**

Reasoning, tied to the numbers above:

1. **Voice identity dominates every resource axis.** Piper wins on all of them —
   6.1× smaller image, ~24× less idle RAM, ~36× faster cached start, ~98× faster
   per line — but it cannot produce the Peter Griffin voice the product is built
   around (`ref.wav` cloning). AC 11 ("the voice does not change silently") and
   the whole point of the reel are about that voice, and the fidelity rating that
   would justify a change is `pending`, so the numbers alone cannot carry the
   decision.
2. **The resource win is real but is not what this feature was blocked on.** The
   image is 2.99 GB / 670 MB compressed against the ≤ 1.5 GB target; if that
   target ever becomes a hard requirement, Piper is the only measured route that
   gets there (487 MB / 133 MB) — that is the strongest argument *for* the swap,
   and it is a product trade, not an engineering one.
3. **Licensing does not favour a swap today.** XTTS is CPML non-commercial; the
   measured Piper voice is research-only and the current `piper-tts` package is
   GPL-3.0-or-later. Neither is a commercial-ready answer, so swapping now would
   trade one licence problem for two.
4. **Latency is not currently the bottleneck either.** 9.56 s per line is well
   inside a batch reel-generation flow; the gate found no requirement that needs
   0.1 s per line.

**Flip condition (so the next session does not have to re-argue this):** if the
human rates Piper's fidelity **≥ 4** on the rubric in §3 *and* either (a) the
≤ 1.5 GB image target becomes hard, or (b) commercial distribution is required,
then the recommendation flips to Piper and the work becomes the follow-up named
below — with a voice whose model card permits the intended use.

---

## 6. Follow-up boundary

This feature (`tts-image-slimming`) **only implements the gate**. If the human
decision is anything other than "keep XTTS", the implementation is a separate,
named follow-up: **`tts-provider-swap`**. That follow-up owns the provider
abstraction in `voice_service/main.py`, the image/compose change, the voice
selection and its licence, the `/health` provider reporting, and the backend's
expectations about output format (Piper is 22.05 kHz vs XTTS's 24 kHz).

Nothing of that is done here: `voice_service/`, `compose.yaml`, the backend and
the frontend are unchanged by T6 (`git diff --stat -- voice_service compose.yaml`
is empty), and the default provider remains XTTS v2.

---

## 7. What this record does not claim

- **Hosted TTS is `not measured`** — no key was available (`TTS_HOSTED_API_KEY`
  unset); the command in §1.4 is what would have been run. No latency, price, or
  quality figure is invented for it.
- **Fidelity is `pending`** — both ratings are the human's to give (§3); the agent
  prepared blind audio and the scale only.
- **Piper's "startup to `/health` 200" is `not measured`** — the scratch image has
  no HTTP layer; the measured figure is container start → first WAV. Adding a
  server is part of `tts-provider-swap`, not this gate.
- **Piper's voice output is not deterministic**: the same sentence produced
  113,708 / 107,564 / 110,124 / 102,956-byte WAVs across runs (Piper adds noise
  scale variation). The timings are unaffected; the A/B uses run 1.
- The XTTS row is **cited from `measurements.md`**, not re-measured for every
  cell here; only the model-size `du` and the five-sentence render were re-run.
