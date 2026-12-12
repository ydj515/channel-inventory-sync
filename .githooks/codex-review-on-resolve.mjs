#!/usr/bin/env node
// Called by .githooks/post-commit.
// When the new HEAD carries a `Resolves-Expected-Failure:` trailer (the
// implementation commit of a task, see tasks/README.md), start the Codex
// adversarial review of step 4 in a detached process and print that it started.
//
// The review arguments are read from the `/codex:adversarial-review ...` line in
// tasks/README.md so the manual command and this hook never drift apart.
// Every reason for not starting a review is printed; the hook always exits 0.

import { spawn, spawnSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

const TRAILER_KEY = "Resolves-Expected-Failure";
const REVIEW_COMMAND = "/codex:adversarial-review";
const TASKS_README = path.join("tasks", "README.md");
// Test seam: point at a stub instead of the installed plugin script.
const COMPANION_OVERRIDE_ENV = "CODEX_COMPANION_SCRIPT";

function git(args) {
  const result = spawnSync("git", args, { encoding: "utf8" });
  return { ok: result.status === 0, out: (result.stdout ?? "").trim() };
}

function gitPath(name) {
  return git(["rev-parse", "--path-format=absolute", "--git-path", name]).out;
}

function say(message) {
  process.stdout.write(`[codex-review hook] ${message}\n`);
}

function compareVersions(a, b) {
  const pa = a.split(".").map(Number);
  const pb = b.split(".").map(Number);
  for (let i = 0; i < Math.max(pa.length, pb.length); i += 1) {
    const diff = (pa[i] ?? 0) - (pb[i] ?? 0);
    if (diff !== 0) {
      return diff;
    }
  }
  return 0;
}

function findCompanionScript() {
  const override = process.env[COMPANION_OVERRIDE_ENV];
  if (override) {
    return fs.existsSync(override) ? override : null;
  }
  const pluginRoot = path.join(os.homedir(), ".claude", "plugins", "cache", "openai-codex", "codex");
  let versions;
  try {
    versions = fs.readdirSync(pluginRoot);
  } catch {
    return null;
  }
  const candidates = versions
    .filter((name) => fs.existsSync(path.join(pluginRoot, name, "scripts", "codex-companion.mjs")))
    .sort(compareVersions);
  const latest = candidates.at(-1);
  return latest ? path.join(pluginRoot, latest, "scripts", "codex-companion.mjs") : null;
}

function readReviewArguments(repoRoot) {
  let text;
  try {
    text = fs.readFileSync(path.join(repoRoot, TASKS_README), "utf8");
  } catch {
    return null;
  }
  const line = text.split("\n").find((entry) => entry.trim().startsWith(`${REVIEW_COMMAND} `));
  return line ? line.trim().slice(REVIEW_COMMAND.length).trim() : null;
}

function readBaseRef(reviewArguments) {
  const match = /(?:^|\s)--base(?:\s+|=)(\S+)/.exec(reviewArguments);
  return match ? match[1] : null;
}

// Git exports GIT_DIR, GIT_INDEX_FILE and friends to hooks. The review runs its
// own git commands long after this commit, so it must not inherit them.
function environmentWithoutGitLocals() {
  const env = { ...process.env };
  for (const name of git(["rev-parse", "--local-env-vars"]).out.split("\n")) {
    delete env[name];
  }
  return env;
}

function main() {
  const head = git(["rev-parse", "HEAD"]);
  if (!head.ok) {
    return;
  }
  const trailer = git(["log", "-1", `--format=%(trailers:key=${TRAILER_KEY},valueonly)`]);
  if (!trailer.ok || trailer.out === "") {
    return;
  }

  const shortSha = head.out.slice(0, 7);

  // A rebase replays implementation commits one by one; reviewing each replay is noise.
  if (fs.existsSync(gitPath("rebase-merge")) || fs.existsSync(gitPath("rebase-apply"))) {
    say(`Review not started for ${shortSha}: a rebase is in progress.`);
    return;
  }

  const repoRoot = git(["rev-parse", "--show-toplevel"]).out;
  const reviewArguments = readReviewArguments(repoRoot);
  if (!reviewArguments) {
    say(`Review not started for ${shortSha}: no "${REVIEW_COMMAND} ..." line in ${TASKS_README}. Run it manually.`);
    return;
  }

  const baseRef = readBaseRef(reviewArguments);
  if (baseRef) {
    if (!git(["rev-parse", "--verify", "--quiet", `${baseRef}^{commit}`]).ok) {
      say(`Review not started for ${shortSha}: base ref "${baseRef}" does not exist.`);
      return;
    }
    if (git(["merge-base", "--is-ancestor", "HEAD", baseRef]).ok) {
      say(`Review not started for ${shortSha}: HEAD is already contained in "${baseRef}", so there is no branch diff.`);
      return;
    }
  }

  const companion = findCompanionScript();
  if (!companion) {
    say(`Review not started for ${shortSha}: the Codex plugin script (codex-companion.mjs) was not found.`);
    return;
  }

  const logFile = gitPath(`codex-review-${shortSha}.log`);
  let logFd;
  try {
    logFd = fs.openSync(logFile, "a");
  } catch (error) {
    say(`Review not started for ${shortSha}: cannot open log file (${error.message}).`);
    return;
  }

  const child = spawn(process.execPath, [companion, "adversarial-review", reviewArguments], {
    cwd: repoRoot,
    detached: true,
    stdio: ["ignore", logFd, logFd],
    env: environmentWithoutGitLocals()
  });
  child.on("error", (error) => {
    say(`Review not started for ${shortSha}: ${error.message}`);
  });
  child.on("spawn", () => {
    child.unref();
    fs.closeSync(logFd);
    say(`Codex adversarial review started for ${shortSha} (pid ${child.pid}). Do not start another one.`);
    say(`Result: /codex:status in Claude Code, or the log at ${logFile}`);
  });
}

main();
