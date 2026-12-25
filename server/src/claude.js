// Copied from ~/git/wa-bot/src/claude.js.

const fs = require('fs');
const os = require('os');
const path = require('path');
const { execFile } = require('child_process');
const { EventEmitter } = require('events');
const claudeSettings = require('./claude-settings');
const usage = require('./usage');

// 'failed' when a run couldn't sign in to Claude (the login on this machine
// expired and couldn't be refreshed), 'ok' after any run that worked: the
// agent tells the owner (agent.js), since every connector run fails until the
// login is renewed and nothing else would say so.
const authEvents = new EventEmitter();
const AUTH_FAILED = /Failed to authenticate|OAuth (session|token) (has )?expired|Invalid API key|Please run \/login/i;
const { sandboxArgs, HOME } = require('./sandbox');
const log = require('./logger');

const CREDENTIALS = path.join(HOME, '.claude', '.credentials.json');

// The hooks of a guarded run (see `guard` at runClaude, and tool-guard.js).
// SessionStart is there only so the log shows the hooks ran, also in a run
// that never called a tool.
const GUARD_HOOK = [{ matcher: '', hooks: [{ type: 'command', command: '/usr/bin/node /guard/guard.js' }] }];
const GUARD_SETTINGS = JSON.stringify({
  hooks: { SessionStart: GUARD_HOOK, PreToolUse: GUARD_HOOK, PostToolUse: GUARD_HOOK, PostToolUseFailure: GUARD_HOOK },
});

// What the guard wrote: { alive, calls: [{ tool, input, allowed, reason }],
// responses: [{ tool, input, response }], failures: [{ tool, input, error }] }.
// `alive` false means no hook ran. A call that passed and has neither a
// response nor a failure was cut off, and may or may not have happened.
function readGuard(guardDir) {
  const log = path.join(guardDir, 'log');
  let lines = [];
  try {
    lines = fs.readFileSync(path.join(log, 'calls.jsonl'), 'utf8').split('\n').filter(Boolean)
      .map((l) => { try { return JSON.parse(l); } catch { return null; } }).filter(Boolean);
  } catch {
    // No call was made.
  }
  return {
    alive: fs.existsSync(path.join(log, 'alive')),
    calls: lines.filter((l) => l.event === 'pre'),
    responses: lines.filter((l) => l.event === 'post'),
    failures: lines.filter((l) => l.event === 'fail'),
  };
}

const TIMEZONE = process.env.PC_TIMEZONE || 'Asia/Jerusalem';

const CALENDAR = 'mcp__claude_ai_Google_Calendar__';
const CALENDAR_TOOLS = {
  create: `${CALENDAR}create_event`,
  update: `${CALENDAR}update_event`,
  get: `${CALENDAR}get_event`,
  list: `${CALENDAR}list_events`,
  search: `${CALENDAR}search_events`,
  listCalendars: `${CALENDAR}list_calendars`,
  suggestTime: `${CALENDAR}suggest_time`,
};

// Must be the *local* date: toISOString() is UTC, which is a day behind local
// between midnight and 03:00 here, and that silently shifted every relative
// date ("tomorrow", "Thursday") and every calendar event by a day.
// 'sv-SE' formats as YYYY-MM-DD.
function dateContext() {
  const now = new Date();
  const date = now.toLocaleDateString('sv-SE', { timeZone: TIMEZONE });
  const weekday = now.toLocaleDateString('en-US', { weekday: 'long', timeZone: TIMEZONE });
  const time = now.toLocaleTimeString('sv-SE', {
    timeZone: TIMEZONE,
    hour: '2-digit',
    minute: '2-digit',
  });

  return [
    `Right now it is ${weekday}, ${date}, ${time} local time (${TIMEZONE}).`,
    `Resolve every relative date ("tomorrow", "Thursday", "next week") against that, and treat all times as ${TIMEZONE}.`,
    // Personal facts every run should know (PC_OWNER_CONTEXT in .env, kept out of the code).
    ...(process.env.PC_OWNER_CONTEXT ? [process.env.PC_OWNER_CONTEXT] : []),
  ].join(' ');
}

const CALENDAR_RULES = [
  'Calendar rules:',
  '- Never create all-day/whole-day events. Every event must have a specific start and end time.',
  '- School-related events (anything about school, needing to be there, school activities): set the event time to 7:00am (school starts at 8am), and add two notifications/reminders: one the day before, and one at the event time.',
  '- Homework-related events: schedule the event on the day BEFORE the due date, at around 5:00pm — homework gets done the evening before it is due. Never place a homework event on the due date itself. Add a notification at the event time.',
  '- For any other kind of event, use your judgment for a sensible time and reminder(s) based on context.',
  '- Before creating an event, look in the calendar (list_events for that day, or search_events) for one about the same thing: the same activity on the same date, even if it is worded differently or at a slightly different time. Never create a second one. If you can update events, add the new details to the existing one with update_event (in its description, or fix its time) and say so; if you can not, leave it as it is and say in your reply that it is already in the calendar.',
  `- Create events in the ${TIMEZONE} timezone.`,
].join('\n');

// If the sandboxed claude refreshed its access token, the refresh token in the
// real credentials file is now spent: copy the new pair back, or every claude on
// the machine is logged out. Skipped if the real file changed meanwhile (another
// claude refreshed — its pair is the live one), and the copy is checked before
// it's trusted, since the sandbox could have written anything into it.
// Returns what the real file holds as far as this run is concerned.
function syncCredentials(original, copyPath) {
  let updated;
  try {
    updated = fs.readFileSync(copyPath, 'utf8');
  } catch {
    return original;
  }
  if (updated === original) return original;

  try {
    const next = JSON.parse(updated).claudeAiOauth;
    const prev = JSON.parse(original).claudeAiOauth;
    const valid =
      next &&
      typeof next.accessToken === 'string' &&
      typeof next.refreshToken === 'string' &&
      typeof next.expiresAt === 'number' &&
      next.expiresAt > prev.expiresAt;
    if (!valid) {
      log.error('sandbox credentials changed but look wrong; not syncing back');
      return original;
    }
    if (fs.readFileSync(CREDENTIALS, 'utf8') !== original) {
      log.info('credentials changed outside the sandbox during the run; keeping those');
      return original;
    }
    const tmp = `${CREDENTIALS}.pocket-claude-${process.pid}`;
    fs.writeFileSync(tmp, updated, { mode: 0o600 });
    fs.renameSync(tmp, CREDENTIALS);
    log.info('synced refreshed credentials back from the sandbox');
    return updated;
  } catch (err) {
    log.error('failed to sync sandbox credentials', err);
    return original;
  }
}

// What a run with the connectors gets of the real home (see sandbox.js):
// disposable copies of ~/.claude.json, with only the connectors that have an
// allowed tool (writeConfigCopy), and, in a writable ~/.claude, of the OAuth
// credentials. `sync` copies a refreshed login back, `current` is false once the
// login changed outside, which makes this copy useless.
function connectorHome(allowedTools, mediaDir = null) {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'pocket-claude-cfg-'));
  const configCopy = path.join(tmpDir, 'claude.json');
  writeConfigCopy(configCopy, allowedTools, mediaDir);
  fs.chmodSync(configCopy, 0o600);
  const credsDir = path.join(tmpDir, 'dot-claude');
  const copy = path.join(credsDir, '.credentials.json');
  fs.mkdirSync(credsDir, { mode: 0o700 });
  let original = fs.readFileSync(CREDENTIALS, 'utf8');
  fs.writeFileSync(copy, original, { mode: 0o600 });
  return {
    configCopy,
    credsDir,
    sync() { original = syncCredentials(original, copy); },
    current() {
      try { return fs.readFileSync(CREDENTIALS, 'utf8') === original; } catch { return false; }
    },
    remove() { fs.rm(tmpDir, { recursive: true, force: true }, () => {}); },
  };
}

// Runs `claude -p` inside the bwrap sandbox. `calendar` hands the sandbox a
// disposable copy of ~/.claude.json, which is where the calendar connector is
// configured — so the connector works without exposing the real file to
// writes, and runs without it never see the file at all.
//
// `tools: []` (pocket-claude addition) removes every built-in tool. In -p mode
// read-only tools like Read and Grep run without asking, and the sandbox
// mounts the OAuth credentials, so runs over untrusted text must pass it.
//
// `images` (base64 JPEG/PNG) go inside the message itself, via stream-json on
// stdin, so seeing them doesn't need the Read tool and a run can stay without
// any file access.
//
// `guard` (pocket-claude addition) holds the run to the tool calls the server
// expects: { '<tool name>': { exact | match, max } }, enforced by a hook inside
// the sandbox (tool-guard.js) that refuses any other call. A guarded run
// resolves to { text, guard } instead of the text, where `guard` is what the
// hook saw (readGuard); a failed one carries it as `err.guard`, because a run
// that timed out may still have made its call.
// `secrets` ({ name: value }, with `guard`): values the hook fills in for
// {{name}} placeholders in the arguments of a tool whose rule has `secrets`.
// The owner's claude.ai connectors, by the names Claude Code gives them (`claude
// mcp list`). Every run with `calendar` used to load all of them, and their tool
// descriptions alone came to about 120,000 tokens a run (a dollar on Opus for
// a one-line answer). The config copy now turns off every connector the run
// has no allowed tool of. PC_CONNECTORS (comma separated) overrides the list.
const CONNECTORS = (process.env.PC_CONNECTORS || 'claude.ai Gmail,claude.ai Google Calendar,claude.ai Google Drive,claude.ai Google Docs,claude.ai Google Sheets,claude.ai Dropbox,claude.ai Kids cash,claude.ai Claude Docs,claude.ai TomTom Maps')
  .split(',').map((s) => s.trim()).filter(Boolean);
const toolPrefix = (server) => `mcp__${server.replace(/[^A-Za-z0-9]/g, '_')}__`;

function writeConfigCopy(target, allowedTools, mediaDir) {
  const config = JSON.parse(fs.readFileSync(path.join(HOME, '.claude.json'), 'utf8'));
  const off = CONNECTORS.filter((server) => !allowedTools.some((t) => t.startsWith(toolPrefix(server))));
  // The run's working directory in the sandbox is its project (sandbox.js, --chdir).
  config.projects = config.projects || {};
  for (const dir of [mediaDir || '/tmp']) {
    config.projects[dir] = { ...(config.projects[dir] || {}), disabledMcpServers: off };
  }
  fs.writeFileSync(target, JSON.stringify(config), { mode: 0o600 });
}

// `kind` names the part of the server that runs it, for the usage log (usage.js).
function runClaude({ prompt, kind = 'other', allowedTools = [], tools = null, images = [], mediaDir = null, calendar = false, guard = null, secrets = null, mcp = null, timeout = 120000 }) {
  let home, guardDir, mcpDir;
  // `mcp` (pocket-claude addition): { mcpServers } for one run, loaded alone
  // (--strict-mcp-config), so no claude.ai connector comes with it. Paths in it
  // are as the sandbox sees them: the server's node_modules is /mcp/node_modules.
  if (mcp) {
    if (calendar) throw new Error('a run with its own MCP server has no connectors');
    mcpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'pocket-claude-mcp-'));
    fs.writeFileSync(path.join(mcpDir, 'mcp.json'), JSON.stringify(mcp), { mode: 0o600 });
  }
  if (guard) {
    guardDir = fs.mkdtempSync(path.join(os.tmpdir(), 'pocket-claude-guard-'));
    fs.writeFileSync(path.join(guardDir, 'rules.json'), JSON.stringify(guard));
    if (secrets) fs.writeFileSync(path.join(guardDir, 'secrets.json'), JSON.stringify(secrets), { mode: 0o600 });
    fs.mkdirSync(path.join(guardDir, 'log'));
  }
  if (calendar) home = connectorHome(allowedTools, mediaDir);

  // The sandbox gives claude a tmpfs HOME, so ~/.claude/settings.json is not
  // visible and its model/effort preferences do not apply. Pass them explicitly
  // or the run silently falls back to the default model.
  const args = [
    ...sandboxArgs({ mediaDir, configCopy: home?.configCopy, credsDir: home?.credsDir, guardDir, mcpDir }),
    'claude',
    '-p',
    // The prompt goes on stdin: as an argument, a long one (a task review with
    // long threads) hits the kernel's 128 KB limit on one argument (E2BIG).
    // stream-json either way: its lines carry each turn's tokens, for the usage log.
    ...(images.length ? ['--input-format', 'stream-json'] : []),
    '--output-format', 'stream-json', '--verbose',
    // Per kind, chosen in the app or the recommended one (claude-settings.js).
    '--model', claudeSettings.current(kind).model,
    '--effort', claudeSettings.current(kind).effort,
  ];
  if (tools) args.push('--tools', tools.join(','));
  if (allowedTools.length) args.push('--allowedTools', ...allowedTools);
  if (guard) args.push('--settings', GUARD_SETTINGS);
  if (mcpDir) args.push('--mcp-config', '/mcp/mcp.json', '--strict-mcp-config');

  return new Promise((resolve, reject) => {
    const child = execFile('bwrap', args, { timeout, maxBuffer: 50 * 1024 * 1024 }, (error, stdout, stderr) => {
      const lines = stdout.split('\n').map((line) => { try { return JSON.parse(line); } catch { return null; } }).filter(Boolean);
      const result = lines.find((msg) => msg.type === 'result');
      const spent = usage.fromStream(lines, kind, !error);
      if (spent) usage.record(spent);
      if (mcpDir) fs.rm(mcpDir, { recursive: true, force: true }, () => {});
      if (home) {
        home.sync();
        home.remove();
      }
      let seen;
      if (guardDir) {
        seen = readGuard(guardDir);
        fs.rm(guardDir, { recursive: true, force: true }, () => {});
      }
      // claude -p reports its own failures (auth, API errors) on stdout, so
      // stderr alone can be just noise — keep both.
      if (error) {
        const detail = [`exit=${error.code ?? error.signal}`, `stdout=${JSON.stringify(stdout.trim())}`, `stderr=${JSON.stringify(stderr.trim())}`];
        if (AUTH_FAILED.test(stdout) || AUTH_FAILED.test(stderr)) authEvents.emit('failed', stdout.trim().slice(0, 200));
        return reject(Object.assign(new Error(`claude failed: ${detail.join(' ')}`), seen && { guard: seen }));
      }
      if (!result || result.is_error) {
        const why = String(result?.result ?? stdout.slice(-500));
        if (AUTH_FAILED.test(why)) authEvents.emit('failed', why.slice(0, 200));
        return reject(Object.assign(new Error(`claude failed: ${JSON.stringify(why)}`), seen && { guard: seen }));
      }
      authEvents.emit('ok');
      const text = String(result.result).trim();
      if (guard) return resolve({ text, guard: seen });
      resolve(text);
    });
    if (images.length) {
      const content = [
        ...images.map(({ mediaType, data }) => ({ type: 'image', source: { type: 'base64', media_type: mediaType, data } })),
        { type: 'text', text: prompt },
      ];
      child.stdin.write(`${JSON.stringify({ type: 'user', message: { role: 'user', content } })}\n`);
    } else {
      child.stdin.write(prompt);
    }
    // An open stdin makes claude wait for more input.
    child.stdin.end();
  });
}

module.exports = { runClaude, connectorHome, authEvents, AUTH_FAILED, dateContext, CALENDAR_RULES, CALENDAR_TOOLS, TIMEZONE };
