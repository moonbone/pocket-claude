const fs = require('fs');
const os = require('os');
const path = require('path');
const { execFile } = require('child_process');

// A Claude run that drives the owner's own signed-in Chrome on this machine
// (the Claude in Chrome extension), held to one shop by tool-guard.js.
//
// It runs outside the sandbox, because Chrome lives here, like the Keep runs
// (keep.js): --restricted and --tools "" take away the built-in tools,
// --strict-mcp-config every MCP server, dontAsk refuses whatever isn't
// allowed, and the guard checks each Chrome call: only the tools below, a
// page only on the shop's own host, and placeholders filled in from
// `secrets` so the run never sees a card number or a password.
//
// Resolves to { text, guard } like a guarded runClaude; `guard.images` are
// the screenshots the browser took, as files, oldest first, until `done()`
// removes them.

const CHROME = 'mcp__claude-in-chrome__';
const HOOK = path.join(__dirname, 'tool-guard.js');
const ASK = path.join(__dirname, 'owner-ask.js');
const ASK_TOOL = 'mcp__owner__ask_owner';

// Not: javascript_tool (it could read any field and send it anywhere),
// file_upload and upload_image (nothing of the owner's to upload), the
// console and network readers, gif_creator, shortcuts, switching browsers.
const PAGE_TOOLS = ['tabs_context_mcp', 'tabs_close_mcp', 'find', 'read_page', 'get_page_text'];
const URL_TOOLS = ['tabs_create_mcp', 'navigate'];
const TYPING_TOOLS = ['computer', 'form_input'];

function rulesFor(hosts) {
  const rules = {};
  for (const t of PAGE_TOOLS) rules[CHROME + t] = {};
  for (const t of URL_TOOLS) rules[CHROME + t] = { hosts, secrets: true };
  for (const t of TYPING_TOOLS) rules[CHROME + t] = { hosts, secrets: true };
  rules[`${CHROME}browser_batch`] = { batch: true, secrets: true };
  return rules;
}

function readLog(dir) {
  const seen = { alive: fs.existsSync(path.join(dir, 'alive')), calls: [], responses: [], failures: [], images: [] };
  let lines = [];
  try {
    lines = fs.readFileSync(path.join(dir, 'calls.jsonl'), 'utf8').split('\n').filter(Boolean);
  } catch {
    // No call was made.
  }
  for (const line of lines) {
    let e;
    try {
      e = JSON.parse(line);
    } catch {
      continue;
    }
    if (e.event === 'pre') seen.calls.push({ tool: e.tool, input: e.input, allowed: e.allowed, reason: e.reason });
    if (e.event === 'post') {
      seen.responses.push({ tool: e.tool, input: e.input, response: e.response });
      for (const m of String(e.response).matchAll(/"file":"(img-[\w.-]+)"/g)) seen.images.push(path.join(dir, m[1]));
    }
    if (e.event === 'fail') seen.failures.push({ tool: e.tool, input: e.input, error: e.error });
  }
  return seen;
}

// `hosts`: the shop's host(s). `secrets`: { name: value } for {{name}}.
// `onAsk({ kind, message })` gives the run the ask_owner tool (owner-ask.js): it
// resolves to { text, code? } whenever the owner answers. `text` is what the run
// reads; `code` it never sees, only {{owner.code}}, filled in like the other
// secrets. The run's timeout doesn't count the time spent waiting for an answer.
function runBrowser({ prompt, hosts, secrets = {}, timeout = 900000, onAsk = null }) {
  const work = fs.mkdtempSync(path.join(os.tmpdir(), 'pocket-claude-browser-'));
  const guardDir = path.join(work, 'guard');
  const logDir = path.join(guardDir, 'log');
  fs.mkdirSync(logDir, { recursive: true });
  const askDir = path.join(work, 'ask');
  fs.mkdirSync(askDir);
  fs.writeFileSync(path.join(guardDir, 'rules.json'), JSON.stringify({ ...rulesFor(hosts), ...(onAsk && { [ASK_TOOL]: {} }) }));
  const known = { ...secrets };
  // Whole at every moment: the hook may be reading it.
  const writeSecrets = () => {
    const tmp = path.join(guardDir, 'secrets.tmp');
    fs.writeFileSync(tmp, JSON.stringify(known), { mode: 0o600 });
    fs.renameSync(tmp, path.join(guardDir, 'secrets.json'));
  };
  writeSecrets();
  const hook = [{ matcher: '', hooks: [{ type: 'command', command: `"${process.execPath}" "${HOOK}"` }] }];
  const settings = { hooks: { SessionStart: hook, PreToolUse: hook, PostToolUse: hook, PostToolUseFailure: hook } };
  const allowed = [...PAGE_TOOLS, ...URL_TOOLS, ...TYPING_TOOLS, 'browser_batch'].map((t) => CHROME + t);
  if (onAsk) allowed.push(ASK_TOOL);
  const args = [
    '-p', prompt,
    '--output-format', 'json',
    '--restricted',
    '--tools', '',
    '--strict-mcp-config',
    ...(onAsk ? ['--mcp-config', JSON.stringify({ mcpServers: { owner: { command: process.execPath, args: [ASK], env: { PC_ASK_DIR: askDir } } } })] : []),
    '--chrome',
    '--permission-mode', 'dontAsk',
    '--allowedTools', ...allowed,
    '--settings', JSON.stringify(settings),
    '--disable-slash-commands',
    '--no-session-persistence',
    '--model', require('./claude-settings').current('purchase browser').model,
  ];
  const done = () => fs.rm(work, { recursive: true, force: true }, () => {});
  return new Promise((resolve, reject) => {
    const child = execFile('claude', args, {
      cwd: work,
      maxBuffer: 20 * 1024 * 1024,
      // Not the server's environment: POCKET_TOKEN and the card stay out of it.
      // The hook finds its rules, secrets and log by PC_GUARD_DIR.
      env: { HOME: process.env.HOME, PATH: process.env.PATH, LANG: 'en_US.UTF-8', PC_GUARD_DIR: guardDir, MCP_TOOL_TIMEOUT: '3600000' },
    }, (error, stdout, stderr) => {
      clearInterval(tick);
      // The secrets go first: nothing after the run needs them.
      fs.rmSync(path.join(guardDir, 'secrets.json'), { force: true });
      const seen = { ...readLog(logDir), done };
      if (error) {
        return reject(Object.assign(new Error(`claude failed: exit=${error.code ?? error.signal} stderr=${JSON.stringify(stderr.trim().slice(-300))}`), { guard: seen }));
      }
      let result;
      try {
        result = JSON.parse(stdout);
      } catch {
        return reject(Object.assign(new Error(`claude output is not JSON: ${stdout.slice(-300)}`), { guard: seen }));
      }
      // Its json result has the run's totals (no per-turn context here).
      const u = result.usage || {};
      require('./usage').record({
        kind: 'purchase browser', model: Object.keys(result.modelUsage || {})[0] || '', ok: !result.is_error,
        inputTokens: u.input_tokens || 0, outputTokens: u.output_tokens || 0,
        cacheReadTokens: u.cache_read_input_tokens || 0, cacheWriteTokens: u.cache_creation_input_tokens || 0,
        context: 0, costUsd: result.total_cost_usd || 0, ms: result.duration_ms || 0, turns: result.num_turns || 0,
      });
      if (result.is_error) return reject(Object.assign(new Error(`claude failed: ${JSON.stringify(result.result).slice(0, 300)}`), { guard: seen }));
      resolve({ text: String(result.result).trim(), guard: seen });
    });
    child.stdin.end();

    let left = timeout;
    let waiting = 0;
    let next = 0;
    const tick = setInterval(() => {
      if (!waiting && (left -= 1000) <= 0) return child.kill('SIGTERM');
      let ask;
      try {
        ask = JSON.parse(fs.readFileSync(path.join(askDir, `ask-${next}.json`), 'utf8'));
      } catch {
        return;
      }
      const n = next++;
      waiting += 1;
      Promise.resolve().then(() => onAsk(ask)).catch((err) => {
        require('./logger').error('asking the owner failed', err);
        return { text: 'The owner could not be asked. Stop and report.' };
      }).then(({ text, code }) => {
        waiting -= 1;
        if (child.exitCode !== null || child.signalCode) return;
        if (code) {
          known['owner.code'] = code;
          writeSecrets();
        }
        const tmp = path.join(askDir, `answer-${n}.tmp`);
        fs.writeFileSync(tmp, JSON.stringify({ text }));
        fs.renameSync(tmp, path.join(askDir, `answer-${n}.json`));
      });
    }, 1000);
  });
}

module.exports = { runBrowser, CHROME };
