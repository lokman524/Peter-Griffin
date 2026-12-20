#!/usr/bin/env node
/**
 * Build and start the compose stack, then verify it is reachable.
 * Records the deployed commit in .deploy/state.json for rollback.
 *
 *   npm run deploy              auto: CUDA on NVIDIA/amd64, CPU everywhere else
 *   npm run deploy -- --cpu     force the portable CPU stack
 *   npm run deploy -- --gpu     force the CUDA overlay
 */
import fs from "node:fs";
import path from "node:path";
import { exec, repoRoot, firstLine } from "./lib/run.mjs";
import { probePort, waitFor } from "./lib/net.mjs";
import { waitForTtsHealth } from "./lib/health.mjs";
import { resolveStack, StackModeError } from "./lib/stack.mjs";

const stateDir = path.join(repoRoot, ".deploy");
const stateFile = path.join(stateDir, "state.json");

const readState = () => {
  try {
    return JSON.parse(fs.readFileSync(stateFile, "utf8"));
  } catch {
    return null;
  }
};

let stack;
try {
  stack = resolveStack();
} catch (err) {
  if (err instanceof StackModeError) {
    console.error(`deploy: ${err.message}`);
    process.exit(2);
  }
  throw err;
}

const head = exec("git", ["rev-parse", "HEAD"], { capture: true });
if (!head.ok) {
  console.error("deploy: not a git repository, or git failed: " + firstLine(head.stderr));
  process.exit(2);
}
const commit = head.stdout.trim();
const previous = readState();
const modeLabel = stack.mode === "cuda" ? "CUDA (NVIDIA)" : "CPU (portable)";

console.log(`deploying ${commit.slice(0, 8)} (previous: ${previous?.commit?.slice(0, 8) || "none"})`);
console.log(`stack mode: ${modeLabel} — ${stack.reason}`);

const build = exec("docker", [...stack.compose, "up", "-d", "--build", ...stack.rest]);
if (!build.ok) {
  console.error("deploy: docker compose failed. Nothing was recorded; fix the build and retry.");
  process.exit(1);
}

const backend = await waitFor(() => probePort({ port: 8080 }), { label: "backend :8080" });
const tts = await waitFor(() => probePort({ port: 8000 }), { label: "tts-api :8000" });
const health = await waitForTtsHealth({
  onWait: (detail) => console.log(`WAIT  tts-api health — ${detail}`),
});

for (const [name, result] of Object.entries({ backend, tts, health })) {
  console.log(`${result.ok ? "PASS" : "FAIL"}  ${name}${result.ok ? "" : ` — ${result.detail}`}`);
}

if (!backend.ok || !tts.ok || !health.ok) {
  console.error(
    `\ndeploy: stack started but verification failed. Inspect 'docker compose logs tts-api'` +
      `${health.ok ? "" : " and confirm `/health` on :8000"}.` +
      `\nRun 'npm run rollback -- --yes' if this was a regression.`,
  );
  process.exit(1);
}

fs.mkdirSync(stateDir, { recursive: true });
fs.writeFileSync(
  stateFile,
  JSON.stringify({ commit, previous: previous?.commit ?? null, mode: stack.mode, deployedAt: new Date().toISOString() }, null, 2) + "\n",
);

console.log(`\ndeploy ok. Recorded ${commit.slice(0, 8)} in .deploy/state.json.\n`);
