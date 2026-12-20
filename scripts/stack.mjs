#!/usr/bin/env node
/**
 * Start or stop the stack with the right Compose configuration.
 *
 *   npm run up                 # auto: CUDA on NVIDIA/amd64, CPU elsewhere
 *   npm run up -- --cpu        # force CPU
 *   npm run up -- --gpu        # force CUDA
 *   npm run down               # stop without deleting the tts-models volume
 */
import { exec } from "./lib/run.mjs";
import { resolveStack, StackModeError } from "./lib/stack.mjs";

const [action, ...args] = process.argv.slice(2);
if (action !== "up" && action !== "down") {
  console.error("stack: first argument must be 'up' or 'down'.");
  process.exit(2);
}

let stack;
try {
  stack = resolveStack(args);
} catch (err) {
  if (err instanceof StackModeError) {
    console.error(`stack: ${err.message}`);
    process.exit(2);
  }
  throw err;
}

const modeLabel = stack.mode === "cuda" ? "CUDA (NVIDIA)" : "CPU (portable)";
console.log(`${action}: ${modeLabel} — ${stack.reason}`);

const command = action === "up" ? ["up", "-d", ...stack.rest] : ["down", ...stack.rest];
const res = exec("docker", [...stack.compose, ...command]);
if (!res.ok) {
  console.error(`${action}: docker compose ${action} failed.`);
  process.exit(1);
}

if (action === "up") {
  console.log("stack up. Open http://localhost:3000 (use `npm run deploy` on a fresh checkout or after code changes).");
} else {
  console.log("stack stopped (the tts-models volume is preserved; `down -v` would delete it).");
}
