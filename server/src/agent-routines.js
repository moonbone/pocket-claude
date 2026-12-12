const { runClaude } = require('./claude');
const { Store } = require('./jobs');
const agent = require('./agent');
const backend = require('./backend');
const prompts = require('./agent-prompts');
const { ROUTINE_SCOPES, routineRun } = require('./agent-tools');
const log = require('./logger');

// Routines: something the owner asked the agent to do once or on a schedule
// ("every Tuesday at 8, look for mail from the school and sum it up"), maybe
// with tools the agent doesn't hold (mail, the calendar, Drive, the web).
//
// The planner proposes one only when the owner wrote to it (parsePlan). It
// doesn't run until the owner approves its card, which shows the instruction,
// the schedule and the tools by name; the run then gets only those tools,
// read only (agent-tools.js, ROUTINE_SCOPES), and a prompt the server builds
// from what the owner approved. What it finds goes to the feed (and the task,
// if it has one); anything to do outside is an approval card, as ever.
//
// State: pending (its card waits) → active ⇄ paused; declined (the card was
// dismissed); done (a one-time routine ran). Deleting removes it.

const routines = new Store('agent-routines');

const MAX_ACTIVE = 20;
const MAX_RUNS_PER_DAY = 30;
const TIMEOUT_MS = 600000;
// setTimeout overflows past about 24.8 days; a far run waits in steps.
const MAX_TIMER = 20 * 86400000;
const DAY_NAMES = ['ראשון', 'שני', 'שלישי', 'רביעי', 'חמישי', 'שישי', 'שבת'];

const timers = new Map();
const queue = [];
let running = null;

const pad = (n) => String(n).padStart(2, '0');
const hm = (v) => {
  const m = typeof v === 'string' && /^(\d{1,2}):(\d{2})$/.exec(v.trim());
  return m && +m[1] < 24 && +m[2] < 60 ? `${pad(+m[1])}:${m[2]}` : null;
};

// What the planner wrote → { type: 'once', at } | { type: 'daily', time } |
// { type: 'weekly', days: [0..6], time }, or null. `now` for a one-time run's
// "in the future"; "now" itself (at: null) is a run as soon as it's approved.
function parseSchedule(s, now = new Date()) {
  if (!s || typeof s !== 'object') return null;
  if (s.type === 'once') {
    if (s.at === null || s.at === undefined || s.at === '' || s.at === 'now') return { type: 'once', at: null };
    const at = prompts.parseLocal(s.at);
    if (!at || at - now >= 366 * 86400000) return null;
    return { type: 'once', at: at <= now ? null : at.toISOString() };
  }
  const time = hm(s.time);
  if (!time) return null;
  if (s.type === 'daily') return { type: 'daily', time };
  if (s.type === 'weekly') {
    const days = [...new Set((Array.isArray(s.days) ? s.days : []).filter((d) => Number.isInteger(d) && d >= 0 && d <= 6))].sort();
    return days.length ? { type: 'weekly', days, time } : null;
  }
  return null;
}

// In words, for the card and the list (Hebrew: the owner reads it).
function describeSchedule(s) {
  if (s.type === 'once') return s.at ? `פעם אחת, ${prompts.localStamp(new Date(s.at)).replace('T', ' ב-')}` : 'פעם אחת, מיד אחרי האישור';
  if (s.type === 'daily') return `כל יום ב-${s.time}`;
  if (s.days.length === 7) return `כל יום ב-${s.time}`;
  return `כל יום ${s.days.map((d) => DAY_NAMES[d]).join(', ')} ב-${s.time}`;
}

// The next run after `after`, or null (a one-time routine that ran).
function nextRun(r, after = new Date()) {
  const s = r.schedule;
  if (s.type === 'once') {
    if (r.lastRun) return null;
    return s.at ? new Date(Math.max(Date.parse(s.at), after.getTime())) : after;
  }
  const [hour, minute] = s.time.split(':').map(Number);
  const today = prompts.localParts(after);
  for (let offset = 0; offset <= 8; offset++) {
    const d = new Date(Date.UTC(today.year, today.month - 1, today.day + offset));
    if (s.type === 'weekly' && !s.days.includes(d.getUTCDay())) continue;
    const t = prompts.localTime(d.getUTCFullYear(), d.getUTCMonth() + 1, d.getUTCDate(), hour, minute);
    if (t > after) return t;
  }
  return null;
}

const scopeView = (scopes) => scopes.map((id) => ({ id, label: ROUTINE_SCOPES[id].label }));

function publicRoutine(r) {
  const next = r.state === 'active' ? nextRun(r) : null;
  return {
    id: r.id, title: r.title, instruction: r.instruction, schedule: r.schedule, when: describeSchedule(r.schedule),
    scopes: scopeView(r.scopes), taskId: r.taskId || null, state: r.state, created: r.created,
    approvedAt: r.approvedAt || null, lastRun: r.lastRun || null, nextRun: next ? next.toISOString() : null, runs: r.runs || 0,
  };
}

// For the planner: what exists, so it doesn't propose a copy and can name one to change.
const plannerView = () => routines.list()
  .filter((r) => ['pending', 'active', 'paused'].includes(r.state))
  .map((r) => ({ id: r.id, title: r.title, instruction: r.instruction, when: describeSchedule(r.schedule), tools: r.scopes, state: r.state }));

// --- Proposing and approving ---

// From a validated plan entry: { title, instruction, schedule, scopes, taskId }.
function propose(entry) {
  const same = routines.list().find((r) => ['pending', 'active', 'paused'].includes(r.state)
    && r.instruction === entry.instruction && JSON.stringify(r.schedule) === JSON.stringify(entry.schedule));
  if (same) return null;
  if (routines.list().filter((r) => ['pending', 'active', 'paused'].includes(r.state)).length >= MAX_ACTIVE) {
    log.error('agent routine not proposed: too many routines');
    return null;
  }
  const r = routines.create({ ...entry, state: 'pending', created: new Date().toISOString(), runs: 0, lastRun: null });
  const tools = entry.scopes.length ? entry.scopes.map((s) => ROUTINE_SCOPES[s].label).join(', ') : 'בלי כלים נוספים';
  const action = agent.createAction({
    kind: 'routine',
    title: `משימה ${entry.schedule.type === 'once' ? 'חד-פעמית' : 'קבועה'}: ${entry.title}`,
    why: `${entry.instruction}\n\nמתי: ${describeSchedule(entry.schedule)}\nכלים: ${tools}`,
    taskId: entry.taskId,
    payload: { routineId: r.id, title: entry.title, instruction: entry.instruction, when: describeSchedule(entry.schedule), scopes: scopeView(entry.scopes) },
  });
  routines.update(r.id, { actionId: action.id });
  log.info(`agent routine proposed id=${r.id}`, `schedule=${JSON.stringify(entry.schedule)}`, `scopes=${entry.scopes.join(',') || '-'}`);
  return r;
}

// The owner approved its card (agent-actions.js).
function approve(action) {
  const r = routines.get(action.payload?.routineId);
  if (!r || r.state !== 'pending') return { error: 'this routine is no longer waiting for approval', code: 409 };
  routines.update(r.id, { state: 'active', approvedAt: new Date().toISOString() });
  const next = nextRun(routines.get(r.id));
  const done = agent.actions.update(action.id, {
    state: 'done', error: null,
    result: next && next - Date.now() > 60000 ? `אושר. ההרצה הבאה: ${prompts.localStamp(next).replace('T', ' ב-')}.` : 'אושר. רץ עכשיו.',
  });
  log.info(`agent routine approved id=${r.id}`);
  schedule(routines.get(r.id));
  return { action: done };
}

function dismissed(action) {
  const r = routines.get(action.payload?.routineId);
  if (r?.state === 'pending') routines.update(r.id, { state: 'declined' });
}

// --- Owner's changes (the app's list, or the planner on the owner's word) ---

function setState(id, wanted) {
  const r = routines.get(id);
  if (!r) return { error: 'no such routine', code: 404 };
  if (wanted === 'deleted') {
    clearTimeout(timers.get(id));
    timers.delete(id);
    const card = r.actionId && agent.actions.get(r.actionId);
    if (card?.state === 'pending') agent.actions.update(card.id, { state: 'dismissed' });
    routines.remove(id);
    log.info(`agent routine deleted id=${id}`);
    return { deleted: true };
  }
  if (!['active', 'paused'].includes(wanted)) return { error: 'state is active, paused or deleted', code: 400 };
  if (!['active', 'paused'].includes(r.state)) return { error: `the routine is ${r.state}`, code: 409 };
  routines.update(id, { state: wanted });
  if (wanted === 'paused') {
    clearTimeout(timers.get(id));
    timers.delete(id);
  } else {
    schedule(routines.get(id));
  }
  log.info(`agent routine ${wanted} id=${id}`);
  return { routine: publicRoutine(routines.get(id)) };
}

function runNow(id) {
  const r = routines.get(id);
  if (!r) return { error: 'no such routine', code: 404 };
  if (!['active', 'paused'].includes(r.state)) return { error: `the routine is ${r.state}`, code: 409 };
  if (running === id || queue.includes(id)) return { error: 'it is running already', code: 409 };
  enqueue(id);
  return { routine: publicRoutine(routines.get(id)) };
}

// --- Running ---

function schedule(r) {
  clearTimeout(timers.get(r.id));
  timers.delete(r.id);
  if (r.state !== 'active') return;
  const next = nextRun(r);
  if (!next) return;
  const delay = next - Date.now();
  if (delay <= 0) return enqueue(r.id);
  timers.set(r.id, setTimeout(() => {
    timers.delete(r.id);
    const current = routines.get(r.id);
    if (!current || current.state !== 'active') return;
    if (delay > MAX_TIMER) return schedule(current);
    enqueue(r.id);
  }, Math.min(delay, MAX_TIMER)));
}

function enqueue(id) {
  if (running !== id && !queue.includes(id)) queue.push(id);
  if (!running) drain();
}

const runsToday = () => {
  const today = prompts.localDate(new Date());
  return routines.list().reduce((n, r) => n + (r.history || []).filter((h) => prompts.localDate(new Date(h)) === today).length, 0);
};

async function drain() {
  while (queue.length) {
    const id = queue.shift();
    const r = routines.get(id);
    if (!r || !['active', 'paused'].includes(r.state)) continue;
    running = id;
    try {
      if (runsToday() >= MAX_RUNS_PER_DAY) {
        log.error(`agent routine id=${id} skipped: ${MAX_RUNS_PER_DAY} routine runs today already`);
        routines.update(id, { lastRun: { at: new Date().toISOString(), ok: false, text: 'דולג: יותר מדי הרצות היום.' } });
      } else {
        await runOne(r);
      }
    } catch (err) {
      log.error(`agent routine id=${id} failed`, err);
    } finally {
      running = null;
    }
    const after = routines.get(id);
    if (after) {
      if (after.schedule.type === 'once' && after.state === 'active') routines.update(id, { state: 'done' });
      else schedule(after);
    }
  }
}

async function runOne(r) {
  const started = Date.now();
  const at = new Date().toISOString();
  let result;
  try {
    const run = await runClaude({ kind: 'agent routine', prompt: prompts.routinePrompt(r), ...routineRun(r.scopes), timeout: TIMEOUT_MS });
    const raw = typeof run === 'string' ? run : run.text;
    const guard = typeof run === 'string' ? null : run.guard;
    const refused = guard ? guard.calls.filter((c) => !c.allowed) : [];
    if (refused.length || (guard && !guard.alive)) log.error(`agent routine id=${r.id}`, guard.alive ? `${refused.length} calls refused: ${refused.map((c) => c.tool).join(', ')}` : 'the guard did not run');
    guard?.done?.();
    result = prompts.parseRoutineResult(raw);
  } catch (err) {
    log.error(`agent routine id=${r.id} run failed`, err);
    result = { text: '', notify: true, failed: true };
  }
  const fields = {
    runs: (r.runs || 0) + 1,
    history: [...(r.history || []), at].slice(-60),
    lastRun: { at, ok: !result.failed, text: prompts.line(result.text, 300) || null },
  };
  routines.update(r.id, fields);
  log.info(`agent routine ran id=${r.id}`, `ok=${!result.failed}`, `chars=${result.text.length}`, `ms=${Date.now() - started}`);
  if (result.failed) {
    agent.addFeed({ kind: 'error', title: r.title, text: 'המשימה הקבועה נכשלה הפעם. היא תרוץ שוב בזמן הבא.', taskId: r.taskId, notify: true });
    return;
  }
  // Nothing to report (a routine that looks for something that didn't come) stays quiet.
  if (!result.text) return;
  agent.addFeed({ kind: 'work', title: r.title, text: result.text, taskId: r.taskId, notify: result.notify });
  if (r.taskId) {
    try {
      await backend.addTaskNote(r.taskId, result.text);
    } catch (err) {
      log.error(`agent routine id=${r.id}: not added to task ${r.taskId}`, err);
    }
  }
}

let started = false;
function start() {
  if (started) return;
  started = true;
  for (const r of routines.list()) if (r.state === 'active') schedule(r);
}

const list = () => routines.list()
  .filter((r) => r.state !== 'declined')
  .sort((a, b) => String(b.created).localeCompare(String(a.created)))
  .map(publicRoutine);

module.exports = {
  routines, start, list, propose, approve, dismissed, setState, runNow, plannerView, parseSchedule, describeSchedule, nextRun, publicRoutine,
  SCOPES: Object.keys(ROUTINE_SCOPES),
};
