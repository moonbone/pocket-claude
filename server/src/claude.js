// Copied from ~/git/wa-bot/src/claude.js.

const fs = require('fs');
const os = require('os');
const path = require('path');
const { execFile } = require('child_process');
const { sandboxArgs, HOME } = require('./sandbox');
const log = require('./logger');

const CREDENTIALS = path.join(HOME, '.claude', '.credentials.json');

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
    'Personal context comes from PC_OWNER_CONTEXT.',
    '',
    '',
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
function syncCredentials(original, copyPath) {
  let updated;
  try {
    updated = fs.readFileSync(copyPath, 'utf8');
  } catch {
    return;
  }
  if (updated === original) return;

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
      return;
    }
    if (fs.readFileSync(CREDENTIALS, 'utf8') !== original) {
      log.info('credentials changed outside the sandbox during the run; keeping those');
      return;
    }
    const tmp = `${CREDENTIALS}.pocket-claude-${process.pid}`;
    fs.writeFileSync(tmp, updated, { mode: 0o600 });
    fs.renameSync(tmp, CREDENTIALS);
    log.info('synced refreshed credentials back from the sandbox');
  } catch (err) {
    log.error('failed to sync sandbox credentials', err);
  }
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
function runClaude({ prompt, allowedTools = [], tools = null, images = [], mediaDir = null, calendar = false, timeout = 120000 }) {
  let tmpDir, configCopy, credsDir, credsOriginal;
  if (calendar) {
    tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'pocket-claude-cfg-'));
    configCopy = path.join(tmpDir, 'claude.json');
    fs.copyFileSync(path.join(HOME, '.claude.json'), configCopy);
    fs.chmodSync(configCopy, 0o600);

    // A copy of the OAuth credentials in a writable ~/.claude, synced back
    // after the run (see syncCredentials and sandbox.js).
    credsDir = path.join(tmpDir, 'dot-claude');
    fs.mkdirSync(credsDir, { mode: 0o700 });
    credsOriginal = fs.readFileSync(CREDENTIALS, 'utf8');
    fs.writeFileSync(path.join(credsDir, '.credentials.json'), credsOriginal, { mode: 0o600 });
  }

  // The sandbox gives claude a tmpfs HOME, so ~/.claude/settings.json is not
  // visible and its model/effort preferences do not apply. Pass them explicitly
  // or the run silently falls back to the default model.
  const args = [
    ...sandboxArgs({ mediaDir, configCopy, credsDir }),
    'claude',
    '-p',
    // The prompt goes on stdin: as an argument, a long one (a task review with
    // long threads) hits the kernel's 128 KB limit on one argument (E2BIG).
    ...(images.length ? ['--input-format', 'stream-json', '--output-format', 'stream-json', '--verbose'] : ['--output-format', 'text']),
    '--model',
    process.env.PC_MODEL || 'opus',
    '--effort',
    process.env.PC_EFFORT || 'high',
  ];
  if (tools) args.push('--tools', tools.join(','));
  if (allowedTools.length) args.push('--allowedTools', ...allowedTools);

  return new Promise((resolve, reject) => {
    const child = execFile('bwrap', args, { timeout, maxBuffer: 10 * 1024 * 1024 }, (error, stdout, stderr) => {
      if (tmpDir) {
        syncCredentials(credsOriginal, path.join(credsDir, '.credentials.json'));
        fs.rm(tmpDir, { recursive: true, force: true }, () => {});
      }
      // claude -p reports its own failures (auth, API errors) on stdout, so
      // stderr alone can be just noise — keep both.
      if (error) {
        const detail = [`exit=${error.code ?? error.signal}`, `stdout=${JSON.stringify(stdout.trim())}`, `stderr=${JSON.stringify(stderr.trim())}`];
        return reject(new Error(`claude failed: ${detail.join(' ')}`));
      }
      if (!images.length) return resolve(stdout.trim());
      const result = stdout.split('\n').map((line) => { try { return JSON.parse(line); } catch { return null; } })
        .find((msg) => msg?.type === 'result');
      if (!result || result.is_error) return reject(new Error(`claude failed: ${JSON.stringify(result?.result ?? stdout.slice(-500))}`));
      resolve(String(result.result).trim());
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

module.exports = { runClaude, dateContext, CALENDAR_RULES, CALENDAR_TOOLS, TIMEZONE };
