#!/usr/bin/env node
/**
 * Build and start the compose stack, then verify it is reachable.
 * Records the deployed commit in .deploy/state.json for rollback.
 *
 *   npm run deploy
 */
import fs from "node:fs";
import path from "node:path";
import { exec, repoRoot, firstLine } from "./lib/run.mjs";
import { probePort, httpBody, waitFor } from "./lib/net.mjs";

const stateDir = path.join(repoRoot, ".deploy");
const stateFile = path.join(stateDir, "state.json");

const readState = () => {
  try {
    return JSON.parse(fs.readFileSync(stateFile, "utf8"));
  } catch {
    return null;
  }
};

const docker = exec("docker", ["--version"], { capture: true });
if (!docker.ok) {
  console.error("deploy: docker is not available on PATH. Install/start Docker Desktop, then retry.");
  process.exit(2);
}

const head = exec("git", ["rev-parse", "HEAD"], { capture: true });
if (!head.ok) {
  console.error("deploy: not a git repository, or git failed: " + firstLine(head.stderr));
  process.exit(2);
}
const commit = head.stdout.trim();
const previous = readState();

console.log(`deploying ${commit.slice(0, 8)} (previous: ${previous?.commit?.slice(0, 8) || "none"})`);

const build = exec("docker", ["compose", "up", "-d", "--build"]);
if (!build.ok) {
  console.error("deploy: docker compose failed. Nothing was recorded; fix the build and retry.");
  process.exit(1);
}

const backend = await waitFor(() => probePort({ port: 8080 }), { label: "backend :8080" });
const tts = await waitFor(() => probePort({ port: 8000 }), { label: "tts-api :8000" });
const health = await waitFor(
  async () => {
    const res = await httpBody("http://127.0.0.1:8000/");
    return { ok: res.ok && res.body.includes("healthy"), detail: res.error || `HTTP ${res.status}` };
  },
  { label: "tts-api health" },
);

for (const [name, result] of Object.entries({ backend, tts, health })) {
  console.log(`${result.ok ? "PASS" : "FAIL"}  ${name}${result.ok ? "" : ` — ${result.detail}`}`);
}

if (!backend.ok || !tts.ok || !health.ok) {
  console.error("\ndeploy: stack started but verification failed. Run 'npm run rollback -- --yes' if this was a regression.");
  process.exit(1);
}

fs.mkdirSync(stateDir, { recursive: true });
fs.writeFileSync(
  stateFile,
  JSON.stringify({ commit, previous: previous?.commit ?? null, deployedAt: new Date().toISOString() }, null, 2) + "\n",
);

console.log(`\ndeploy ok. Recorded ${commit.slice(0, 8)} in .deploy/state.json.\n`);
