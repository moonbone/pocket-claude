// Copied from ~/git/wa-bot/src/remote.js.

const path = require('path');
const { execFile } = require('child_process');

// The sandboxed assistant can't touch the machine (no shell, no LAN, no files),
// and it shouldn't: it also reads meeting transcripts with other people's
// words. When a request needs the machine, it hands the task off instead, and
// we start a normal Claude Code session here with Remote Control on, so the
// owner continues it from their phone. Claude only launches in trusted
// workspaces, so this dir must have been opened in `claude` once.
const SESSION_DIR = process.env.PC_SESSION_DIR || path.join(__dirname, '..');

const SESSION_URL = /https:\/\/claude\.ai\/code\/session_\w+/;

function claude(args, timeout = 60000) {
  return new Promise((resolve, reject) => {
    const child = execFile(
      'claude',
      args,
      {
        cwd: SESSION_DIR,
        timeout,
        maxBuffer: 10 * 1024 * 1024,
        // Not the bot's environment: keep POCKET_TOKEN and other secrets out.
        env: { HOME: process.env.HOME, PATH: process.env.PATH, LANG: 'en_US.UTF-8' },
      },
      (error, stdout, stderr) => {
        if (error) return reject(new Error(`claude ${args[0]} failed: ${(stdout + stderr).trim() || error.message}`));
        resolve(stdout);
      }
    );
    child.stdin.end();
  });
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function startRemoteSession({ name, prompt }) {
  // The task text comes from a model that read transcribed speech, so the session
  // must not act on it unattended: `manual` makes every tool call wait for the
  // owner's approval, overriding whatever default mode is set in settings.
  const out = await claude([
    '--bg',
    '--remote-control', name,
    '--name', name,
    '--permission-mode', 'manual',
    prompt,
  ]);
  const id = out.match(/backgrounded · (\w+)/)?.[1];
  if (!id) throw new Error(`unexpected claude --bg output: ${out.trim()}`);

  // The link only shows up once the session has connected to claude.ai.
  for (let i = 0; i < 20; i += 1) {
    await sleep(2000);
    const url = (await claude(['logs', id]).catch(() => '')).match(SESSION_URL)?.[0];
    if (url) return { id, url };
  }
  return { id, url: null };
}

module.exports = { startRemoteSession };
