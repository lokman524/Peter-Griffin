#!/usr/bin/env node
/**
 * Redeploy the previously recorded commit. Detached HEAD; returns instructions.
 *
 *   npm run rollback -- --yes
 */
import fs from "node:fs";
import path from "node:path";
import { exec, repoRoot, firstLine } from "./lib/run.mjs";
import { probePort, waitFor } from "./lib/net.mjs";

if (!process.argv.includes("--yes")) {
  console.error("rollback: this checks out an older commit and rebuilds. Re-run with `npm run rollback -- --yes`.");
  process.exit(2);
}

const stateFile = path.join(repoRoot, ".deploy", "state.json");
let state;
try {
  state = JSON.parse(fs.readFileSync(stateFile, "utf8"));
} catch {
  console.error("rollback: no .deploy/state.json found. Deploy at least once before rolling back.");
  process.exit(2);
}

const target = state.previous;
if (!target) {
  console.error("rollback: state.json has no previous commit to roll back to.");
  process.exit(2);
}

const dirty = exec("git", ["status", "--porcelain"], { capture: true });
if (!dirty.ok) {
  console.error("rollback: git failed: " + firstLine(dirty.stderr));
  process.exit(2);
}
if (dirty.stdout.trim()) {
  console.error("rollback: working tree is not clean. Commit or stash before rolling back.");
  process.exit(2);
}

const docker = exec("docker", ["--version"], { capture: true });
if (!docker.ok) {
  console.error("rollback: docker is not available on PATH.");
  process.exit(2);
}

console.log(`rolling back ${state.commit.slice(0, 8)} -> ${target.slice(0, 8)}`);

const checkout = exec("git", ["checkout", "--detach", target]);
if (!checkout.ok) {
  console.error("rollback: git checkout failed: " + firstLine(checkout.stderr));
  process.exit(1);
}

const build = exec("docker", ["compose", "up", "-d", "--build"]);
if (!build.ok) {
  console.error(`rollback: rebuild failed. You are on ${target.slice(0, 8)}; return with 'git checkout -'.`);
  process.exit(1);
}

const backend = await waitFor(() => probePort({ port: 8080 }), { label: "backend :8080" });
const tts = await waitFor(() => probePort({ port: 8000 }), { label: "tts-api :8000" });

console.log(`${backend.ok ? "PASS" : "FAIL"}  backend :8080${backend.ok ? "" : ` — ${backend.detail}`}`);
console.log(`${tts.ok ? "PASS" : "FAIL"}  tts-api :8000${tts.ok ? "" : ` — ${tts.detail}`}`);

if (!backend.ok || !tts.ok) {
  console.error("\nrollback: the previous commit also fails verification. Stay detached and investigate.");
  process.exit(1);
}

fs.writeFileSync(stateFile, JSON.stringify({ commit: target, previous: state.commit, deployedAt: new Date().toISOString() }, null, 2) + "\n");

console.log(`\nrollback ok: running ${target.slice(0, 8)}.`);
console.log("Return to your branch with: git checkout -");
console.log("Then investigate the bad commit before deploying again.\n");
