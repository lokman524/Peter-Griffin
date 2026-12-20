#!/usr/bin/env node
/**
 * Redeploy the previously recorded commit. Detached HEAD; returns instructions.
 *
 *   npm run rollback -- --yes
 *   npm run rollback -- --yes --cpu    # force CPU mode (same --gpu support)
 */
import fs from "node:fs";
import path from "node:path";
import { exec, repoRoot, firstLine } from "./lib/run.mjs";
import { probePort, waitFor } from "./lib/net.mjs";
import { waitForTtsHealth } from "./lib/health.mjs";
import { composeArgs, resolveStack, StackModeError } from "./lib/stack.mjs";

const argv = process.argv.slice(2);
if (!argv.includes("--yes")) {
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

const forwarded = argv.filter((a) => a !== "--yes");
let stack;
try {
  stack = resolveStack(forwarded);
} catch (err) {
  if (err instanceof StackModeError) {
    console.error(`rollback: ${err.message}`);
    process.exit(2);
  }
  throw err;
}
if (stack.rest.length) {
  console.error(`rollback: unexpected argument(s): ${stack.rest.join(" ")}`);
  process.exit(2);
}

const commitFile = (ref, file) =>
  exec("git", ["cat-file", "-e", `${ref}:${file}`], { capture: true }).ok;
const targetHasGpuOverlay = commitFile(target, "compose.gpu.yaml");
const targetHasCpuOverlay = commitFile(target, "compose.cpu.yaml");
if (!targetHasGpuOverlay && stack.mode === "cpu") {
  if (!targetHasCpuOverlay) {
    console.error(
      `rollback: ${target.slice(0, 8)} predates the portable CPU Compose setup; ` +
        `it cannot be deployed on this ${stack.info.ostype}/${stack.info.architecture} host.`,
    );
    process.exit(2);
  }
  if (stack.info.architecture === "arm64") {
    console.error(
      `rollback: ${target.slice(0, 8)} predates ARM64 CPU images ` +
        "(its old CPU overlay still builds CUDA torch), so it cannot run on this Mac/ARM host.",
    );
    process.exit(2);
  }
}

console.log(`rolling back ${state.commit.slice(0, 8)} -> ${target.slice(0, 8)}`);
console.log(`stack mode: ${stack.mode === "cuda" ? "CUDA (NVIDIA)" : "CPU (portable)"} — ${stack.reason}`);

const checkout = exec("git", ["checkout", "--detach", target]);
if (!checkout.ok) {
  console.error("rollback: git checkout failed: " + firstLine(checkout.stderr));
  process.exit(1);
}

// Recompute after checkout: a pre-overlay target uses the legacy compose files.
const compose = composeArgs(stack.mode, ["up", "-d", "--build"], { root: repoRoot });
const build = exec("docker", compose);
if (!build.ok) {
  console.error(`rollback: rebuild failed. You are on ${target.slice(0, 8)}; return with 'git checkout -'.`);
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
  console.error("\nrollback: the previous commit also fails verification. Stay detached and investigate.");
  process.exit(1);
}

fs.writeFileSync(
  stateFile,
  JSON.stringify(
    { commit: target, previous: state.commit, mode: stack.mode, deployedAt: new Date().toISOString() },
    null,
    2,
  ) + "\n",
);

console.log(`\nrollback ok: running ${target.slice(0, 8)}.`);
console.log("Return to your branch with: git checkout -");
console.log("Then investigate the bad commit before deploying again.\n");
