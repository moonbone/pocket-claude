const { runClaude } = require('./claude');
const { Store } = require('./jobs');
const backend = require('./backend');
const prompts = require('./agent-prompts');
const { billRun, OBSERVER_RUN, PLANNER_RUN, TIDY_RUN, RESEARCH_RUN, draftReplyRun } = require('./agent-tools');
const log = require('./logger');

// The agent: a few times a day (and whenever the owner writes to it) it reads
// the task list, the calendar and what the inbox scan found, and works on the
// owner's day. The contract with the phone app is docs/agent-design.md.
//
// A cycle is a chain of separate Claude runs, each with its own tools
// (agent-tools.js): the calendar observer reads the calendar, the planner
// reads everything and can do nothing, and the server carries out the plan.
// What stays here (tasks, reminders, notes, research) is done at once; what
// leaves the machine becomes a pending action that only the owner's approval
// runs (agent-actions.js).
//
// Run status: running → done, or error. One cycle at a time.

const envInt = (name, fallback) => {
  const n = Number(process.env[name]);
  return process.env[name] && Number.isInteger(n) && n >= 0 ? n : fallback;
};

// Per cycle. New tasks and adopted proposals count together; workers are
// research and draft runs together; actions are the planner's and the drafts'.
const LIMITS = {
  tasks: envInt('PC_AGENT_MAX_TASKS', 5),
  reminders: envInt('PC_AGENT_MAX_REMINDERS', 5),
  notes: envInt('PC_AGENT_MAX_NOTES', 6),
  notify: envInt('PC_AGENT_MAX_NOTIFY', 2),
  workers: envInt('PC_AGENT_MAX_WORKERS', 2),
  actions: envInt('PC_AGENT_MAX_ACTIONS', 3),
  memory: envInt('PC_AGENT_MAX_MEMORY_PER_CYCLE', 5),
};
// Approvals executed per local day; the next one is answered 429.
const MAX_EXECUTED_PER_DAY = envInt('PC_AGENT_MAX_EXECUTED_PER_DAY', 10);
// The update on leaving a place: once a day per place, and not before this
// local time, so going out for lunch doesn't count as leaving work.
const DEPARTURE_AFTER = (process.env.PC_AGENT_DEPARTURE_AFTER || '15:00').split(':').map(Number);
// A departure older than this when its cycle starts is no longer "on the way".
const DEPARTURE_FRESH_MS = 30 * 60000;
const MAX_PLACES = 20;
const MAX_MEMORY = envInt('PC_AGENT_MAX_MEMORY', 40);
// Twice a week, at the evening slot, the agent tidies its memory and sums up
// the conversation (tidy). Local weekdays, 0 = Sunday.
const TIDY_DAYS = new Set((process.env.PC_AGENT_TIDY_DAYS || '0,3').split(',').map(Number).filter((d) => d >= 0 && d <= 6));
const TIDY_FROM_HOUR = 19;
// When the owner writes, the calendar is read this far ahead.
const CALENDAR_DAYS_ASKED = envInt('PC_AGENT_CALENDAR_DAYS_ASKED', 30);
const RESEARCH_AGAIN_DAYS = envInt('PC_AGENT_RESEARCH_AGAIN_DAYS', 7);
const TIDY_FEED = 80;
// Reminders waiting to fire, all together: each is a timer here and an alarm on the phone.
const MAX_SCHEDULED = envInt('PC_AGENT_MAX_SCHEDULED_REMINDERS', 50);
// A card nobody answered for this long is dismissed: what it answers has moved on.
const EXPIRE_DAYS = envInt('PC_AGENT_ACTION_EXPIRE_DAYS', 7);
const KEEP_FEED = 500;
const KEEP_RUNS = 100;
const KEEP_DAYS = 30;
const FEED_PAGE = 100;
const PROMPT_FEED = 30;
const PROMPT_TASKS = 80;
const DEFAULT_SLOTS = '07:45,11:00,14:00,17:00,20:00';
// setTimeout overflows above 2^31-1 ms (about 24.8 days) and fires at once,
// so a far reminder waits in steps of at most this and re-checks.
const MAX_TIMER = 20 * 86400000;

const feed = new Store('agent-feed');
const actions = new Store('agent-actions');
const reminders = new Store('agent-reminders');
const memory = new Store('agent-memory');
const runs = new Store('agent-runs');
const state = new Store('agent-state');
// One entry per task the agent made (id = the task's id). The task itself
// carries `by: 'agent'` until the owner rewrites its title or notes
// (tasks.js); this is the agent's own record, so a task it made is never
// researched on the word of a server that doesn't keep the mark.
const agentTasks = new Store('agent-tasks');
// The emails already checked for a bill to pay (offerBills), by thread id.
const billChecks = new Store('agent-bill-checks');

const STATE = 'state';
if (!state.get(STATE)) state.create({ id: STATE, seq: 0, enabled: true, answeredSeq: 0, briefDate: null });
const getState = () => state.get(STATE);

// "HH:MM,HH:MM" → [[h, m], …], sorted; the default if nothing in it is valid.
function parseSlots(value) {
  const slots = value.split(',')
    .map((s) => /^(\d{1,2}):(\d{2})$/.exec(s.trim()))
    .filter((m) => m && +m[1] < 24 && +m[2] < 60)
    .map((m) => [+m[1], +m[2]])
    .sort((a, b) => a[0] - b[0] || a[1] - b[1]);
  return slots.length ? slots : parseSlots(DEFAULT_SLOTS);
}
const SLOTS = parseSlots(process.env.PC_AGENT_SLOTS || DEFAULT_SLOTS);

// The slot times around `now`, yesterday to tomorrow (as inbox.js does it).
function slotTimes(now) {
  const today = prompts.localParts(now);
  const times = [];
  for (const dayOffset of [-1, 0, 1]) {
    const d = new Date(Date.UTC(today.year, today.month - 1, today.day + dayOffset));
    for (const [hour, minute] of SLOTS) {
      times.push(prompts.localTime(d.getUTCFullYear(), d.getUTCMonth() + 1, d.getUTCDate(), hour, minute));
    }
  }
  return times.sort((a, b) => a - b);
}
const nextSlot = (now) => slotTimes(now).find((t) => t > now);

// The brief is written by the first cycle of the local day that runs at or
// after the day's first slot, whatever started it. Normally that is the first
// slot itself; if it was skipped (a cycle was running) or failed, the next
// cycle writes it. A cycle before the first slot (a message at 06:00) doesn't:
// the morning slot still comes.
function briefAllowed(now) {
  const today = prompts.localDate(now);
  if (getState().briefDate === today) return false;
  const p = prompts.localParts(now);
  return now >= prompts.localTime(p.year, p.month, p.day, SLOTS[0][0], SLOTS[0][1]);
}

// --- Feed ---

const sortedFeed = () => [...feed.items.values()].sort((a, b) => a.seq - b.seq);

// Every item gets the next seq; the counter lives in agent-state, so it keeps
// growing across restarts and the phone's `since` stays valid.
// `via` says where an `owner` or `reply` item came from: 'voice' for what the
// owner said to the voice button, 'quick' for the quick voice helper's answer
// (voice.js). `quickPart` on a spoken message is the part the quick helper
// does, so the cycle leaves it alone; `handled: 'quick'` marks a spoken
// request that went to the quick helper only, which no cycle answers.
// `urgent`: something is waiting for the owner right now, so the phone notifies at night too.
function addFeed({ kind, title = '', text = '', taskId = null, actionId = null, reminderId = null, notify = false, urgent = false, via = null, quickPart = null, handled = null }) {
  const seq = getState().seq + 1;
  state.update(STATE, { seq });
  return feed.create({
    seq, at: new Date().toISOString(), kind, title, text, taskId, actionId, reminderId, notify,
    ...(urgent && { urgent }), ...(via && { via }), ...(quickPart && { quickPart }), ...(handled && { handled }),
  });
}

const publicFeed = (i) => ({
  id: i.id, seq: i.seq, at: i.at, kind: i.kind, title: i.title, text: i.text,
  taskId: i.taskId, actionId: i.actionId, reminderId: i.reminderId, notify: i.notify, urgent: i.urgent === true, via: i.via || null,
});

// The owner messages a cycle hasn't answered yet. A spoken request the quick
// helper took alone is not one: it was answered there.
const unanswered = (i) => i.kind === 'owner' && i.handled !== 'quick' && i.seq > getState().answeredSeq;
const publicAction = (a) => ({
  id: a.id, at: a.at, kind: a.kind, title: a.title, why: a.why, state: a.state,
  taskId: a.taskId, payload: a.payload, result: a.result, error: a.error,
  // A failed action that may have gone out after all (agent-actions.js).
  needsCheck: a.needsCheck === true,
});
const publicReminder = (r) => ({ id: r.id, at: r.at || null, text: r.text, taskId: r.taskId, state: r.state, place: r.place || null });

// Time reminders first, soonest first; then reminders by place, oldest first.
const byWhen = (a, b) => (a.at && b.at ? a.at.localeCompare(b.at) : a.at ? -1 : b.at ? 1 : a.created.localeCompare(b.created));
const scheduledReminders = () => reminders.list().filter((r) => r.state === 'scheduled').sort(byWhen);
const publicRun = (r) => ({
  id: r.id, kind: r.kind, status: r.status, created: r.created, finished: r.finished, error: r.error, summary: r.summary,
});

function prune() {
  for (const old of sortedFeed().slice(0, -KEEP_FEED)) feed.remove(old.id);
  for (const old of runs.list().slice(KEEP_RUNS)) runs.remove(old.id);
  const cutoff = Date.now() - KEEP_DAYS * 86400000;
  // A card left unanswered is dismissed after a while, and one for an event
  // whose time has passed at once: approving it later would send a reply to a
  // conversation that has moved on, or put a past event in the calendar.
  const stale = Date.now() - EXPIRE_DAYS * 86400000;
  const nowLocal = prompts.localStamp(new Date());
  for (const a of actions.list()) {
    if (['done', 'dismissed'].includes(a.state) && Date.parse(a.updated || a.created) < cutoff) actions.remove(a.id);
    if (!['pending', 'failed'].includes(a.state)) continue;
    const passed = a.kind === 'event' && (a.payload.allDay ? a.payload.end < nowLocal.slice(0, 10) : a.payload.start < nowLocal);
    if (passed || Date.parse(a.updated || a.created) < stale) {
      actions.update(a.id, { state: 'dismissed', expired: true });
      if (a.kind === 'routine') require('./agent-routines').dismissed(a);
      log.info(`agent action expired id=${a.id}`, `kind=${a.kind}`, passed ? 'its time has passed' : `unanswered for ${EXPIRE_DAYS} days`);
    }
  }
  for (const r of reminders.list()) {
    if (r.state !== 'scheduled' && Date.parse(r.firedAt || r.updated || r.created) < cutoff) reminders.remove(r.id);
  }
}

// --- Reminders ---

const timers = new Map();

function fireReminder(id) {
  timers.delete(id);
  const r = reminders.get(id);
  if (!r || r.state !== 'scheduled') return;
  reminders.update(id, { state: 'fired', firedAt: new Date().toISOString() });
  addFeed({ kind: 'reminder', text: r.text, taskId: r.taskId, reminderId: id, notify: true });
  log.info(`agent reminder fired id=${id}`, r.place ? `place=${r.place.id} on=${r.place.on}` : `at=${r.at}`);
}

// A reminder by place is fired by the phone, which alone knows where the
// place is and where the owner is. It has notified already; this records it.
function placeReminderFired(id) {
  const r = reminders.get(id);
  if (!r) return { error: 'no such reminder', code: 404 };
  if (r.state !== 'scheduled') return { error: `the reminder is ${r.state}`, code: 409 };
  fireReminder(id);
  return { reminder: publicReminder(reminders.get(id)) };
}

// Overdue ones (the server was down at their time) fire now.
function scheduleReminder(r) {
  if (!r.at) return;
  clearTimeout(timers.get(r.id));
  const delay = Date.parse(r.at) - Date.now();
  if (delay <= 0) return fireReminder(r.id);
  timers.set(r.id, setTimeout(() => {
    const current = reminders.get(r.id);
    if (current?.state === 'scheduled') scheduleReminder(current);
  }, Math.min(delay, MAX_TIMER)));
}

function dismissReminder(id) {
  const r = reminders.get(id);
  if (!r) return false;
  clearTimeout(timers.get(id));
  timers.delete(id);
  if (r.state === 'scheduled') reminders.update(id, { state: 'dismissed' });
  return true;
}

function deleteMemory(id) {
  if (!memory.get(id)) return false;
  memory.remove(id);
  return true;
}

const sameAction = (a, b) => a.kind === b.kind && JSON.stringify(a.payload) === JSON.stringify(b.payload);
// What the owner still has to decide on, oldest first. A failed action is
// among them: it can be approved again, and must not be proposed a second time.
const openActions = () => actions.list().reverse().filter((a) => ['pending', 'running', 'failed'].includes(a.state));

function createAction({ kind, title, why, taskId, payload, urgent = false }) {
  const action = actions.create({ at: new Date().toISOString(), kind, title, why, state: 'pending', taskId, payload, result: null, error: null, needsCheck: false });
  addFeed({ kind: 'action', title, text: why, taskId, actionId: action.id, notify: true, urgent });
  log.info(`agent action proposed id=${action.id}`, `kind=${kind}`);
  return action;
}

// Documents the agent may append to: ones it made (an approved doc_create,
// whose id is what Drive returned) and ones the owner linked to in a message.
function knownDocs() {
  const docs = new Map();
  for (const i of sortedFeed()) if (i.kind === 'owner') for (const id of prompts.docIdsIn(i.text)) docs.set(id, null);
  for (const a of actions.list()) {
    if (a.kind === 'doc_create' && a.state === 'done' && /^[A-Za-z0-9_-]{20,}$/.test(a.externalId || '')) docs.set(a.externalId, a.payload.title);
  }
  return new Map([...docs].slice(-20));
}

// --- A cycle ---

async function observe(runId, days) {
  const started = Date.now();
  try {
    // The events come from what the calendar returned (the guard's log); the
    // run's answer picks among them and adds what it noticed.
    const { text, guard } = await runClaude({ kind: 'agent calendar', prompt: prompts.observerPrompt(days), ...OBSERVER_RUN, timeout: 300000 });
    const seen = prompts.calendarEvents(guard.responses);
    const digest = prompts.parseDigest(text, seen);
    const refused = guard.calls.filter((c) => !c.allowed).length;
    log.info(`agent observer done run=${runId}`, `events=${digest.events.length}`, `returned=${seen.size}`, `calls=${guard.calls.length}`, `ms=${Date.now() - started}`);
    if (refused || !guard.alive) log.error(`agent observer run=${runId}`, guard.alive ? `${refused} calls refused` : 'the guard did not run');
    return digest;
  } catch (err) {
    // The plan can still be made without the calendar; the prompt says so.
    log.error(`agent observer run=${runId} failed`, err);
    return null;
  }
}

const clip = (v, max) => (typeof v === 'string' && v.length > max ? `${v.slice(0, max)}…` : v || undefined);

// What a pending action is, for the planner: enough to not propose it again.
function actionSummary(a) {
  const p = a.payload;
  const brief = {
    email: () => ({ to: p.to, subject: p.subject }),
    email_reply: () => ({ threadId: p.threadId, subject: p.subject }),
    event: () => ({ title: p.title, start: p.start, end: p.end }),
    event_update: () => ({ eventId: p.eventId, current: p.current, changes: p.changes }),
    kids_transaction: () => ({ account: p.account, amount: p.amount, description: p.description }),
    kids_balance: () => ({ account: p.account, balance: p.balance, description: p.description }),
    doc_create: () => ({ title: p.title }),
    doc_append: () => ({ documentId: p.documentId, docTitle: p.docTitle }),
  }[a.kind];
  return { kind: a.kind, title: a.title, state: a.state, taskId: a.taskId || undefined, payload: brief ? brief() : undefined };
}

async function research(run, task) {
  const started = Date.now();
  const result = prompts.parseResearch(await runClaude({ kind: 'agent research', prompt: prompts.researchPrompt(task), ...RESEARCH_RUN, timeout: 300000 }));
  log.info(`agent research run=${run.id}`, `task=${task.id}`, `chars=${result.length}`, `ms=${Date.now() - started}`);
  if (!result) return 0;
  addFeed({ kind: 'work', title: task.title, text: result, taskId: task.id });
  // In the task itself too, where the owner works on it; the feed scrolls on.
  try {
    await backend.addTaskNote(task.id, result);
  } catch (err) {
    log.error(`agent research run=${run.id} task=${task.id}: not added to the task`, err);
  }
  return 1;
}

async function draftReply(run, proposal, instruction) {
  const started = Date.now();
  const { text, guard } = await runClaude({
    kind: 'agent draft reply',
    prompt: prompts.draftReplyPrompt(proposal, instruction),
    ...draftReplyRun(proposal.threadId),
    timeout: 300000,
  });
  // The message answered and its sender are looked up in the thread as Gmail
  // returned it to this run; a draft that names anything else is dropped.
  const messages = prompts.threadMessages(guard.responses, proposal.threadId);
  const draft = prompts.parseDraft(text, messages);
  const refused = guard.calls.filter((c) => !c.allowed).length;
  log.info(`agent draft run=${run.id}`, `proposal=${proposal.id}`, `drafted=${Boolean(draft)}`, `messages=${messages.size}`, `ms=${Date.now() - started}`);
  if (refused) log.error(`agent draft run=${run.id}`, `${refused} calls refused:`, guard.calls.filter((c) => !c.allowed).map((c) => c.reason).join('; '));
  return draft;
}

// Where a payment link really leads: mail links often go through a tracking
// service first (Mi Avivim's through webversion.net to paybill.milgam.co.il).
// Followed here by HTTP redirects only, https only, a few hops; nothing is
// submitted. → { url, hosts } (every host on the way, the last one last).
async function followLink(url) {
  let current = url;
  const hosts = [];
  for (let hop = 0; hop < 6; hop++) {
    hosts.push(new URL(current).hostname.toLowerCase().replace(/^www\./, ''));
    let answer;
    try {
      answer = await fetch(current, { redirect: 'manual', signal: AbortSignal.timeout(10000), headers: { 'user-agent': 'Mozilla/5.0' } });
    } catch {
      break;
    }
    const location = answer.headers.get('location');
    if (answer.status < 300 || answer.status >= 400 || !location) break;
    const next = new URL(location, current);
    if (next.protocol !== 'https:') break;
    current = next.href;
  }
  return { url: current, hosts: [...new Set(hosts)] };
}

// A bill from the inbox: one run reads the thread (and nothing else), the
// payment link is checked to be in the email, and the purchase flow opens it
// and stops before paying, for the owner to see. → true when it started.
async function payBill(run, proposal) {
  if (!proposal) return 'none';
  const started = Date.now();
  const { text, guard } = await runClaude({ kind: 'agent bill', prompt: prompts.billPrompt(proposal), ...billRun(proposal.threadId), timeout: 300000 });
  const messages = prompts.threadMessages(guard.responses, proposal.threadId);
  // A payment link in the email, or else a payee paid on its own site by numbers.
  const bill = prompts.parseBill(text, messages) || prompts.parseBillByNumbers(text, messages);
  log.info(`agent bill run=${run.id}`, `proposal=${proposal.id}`, bill ? `host=${bill.host} mode=${bill.mode || 'link'} mismatch=${bill.mismatch}` : 'no payable bill', `ms=${Date.now() - started}`);
  if (!bill) {
    // A bill the server can't pay for (no link, a payee it doesn't know): say so, once.
    let said = null;
    try {
      said = JSON.parse(text.slice(text.indexOf('{'), text.lastIndexOf('}') + 1));
    } catch {
      said = null;
    }
    if (said?.ok === true) {
      addFeed({
        kind: 'note',
        title: 'חשבון לתשלום',
        text: `${prompts.line(said.payee, 80) || 'התקבל חשבון'}: במייל אין קישור לתשלום, אז לא הכנתי תשלום. ${prompts.line(said.why, 300)}`.trim(),
        taskId: null,
        notify: true,
      });
      return 'no link';
    }
    return 'not a bill';
  }
  // The page the owner sees on the card, and is asked to check, is where the link ends up.
  const { url, hosts } = bill.mode === 'numbers' ? { url: bill.url, hosts: [bill.host] } : await followLink(bill.url);
  const host = hosts[hosts.length - 1];
  const fromHost = bill.from.split('@')[1] || '';
  log.info(`agent bill run=${run.id}`, `link=${hosts.join(' > ')}`);
  const { error } = require('./purchases').start({
    host,
    url,
    request: [`Pay ${bill.payee || 'this bill'}`, bill.contract && `contract ${bill.contract}`, bill.invoice && `invoice ${bill.invoice}`, bill.amount && `amount ${bill.amount} ${bill.currency}`].filter(Boolean).join(', '),
    by: 'agent',
    bill: { threadId: proposal.threadId, ...bill, url, host, via: hosts.slice(0, -1), mismatch: !fromHost || prompts.baseDomain(fromHost) !== prompts.baseDomain(host) },
  });
  if (error) log.error(`agent bill run=${run.id} not started: ${error}`);
  return error ? 'busy' : 'started';
}

// Every email the owner has a task or a proposal from is checked once for a
// bill to pay, and a bill starts the payment card: by the server, not left to
// the planner, which sometimes only mentioned the bill. At most two a cycle;
// one whose purchase couldn't start (another one running) is tried again.
const BILL_CHECKS_PER_CYCLE = 2;
async function offerBills(run, candidates) {
  let offered = 0;
  for (const c of candidates) {
    if (offered >= BILL_CHECKS_PER_CYCLE) break;
    if (billChecks.list().some((b) => b.threadId === c.threadId)) continue;
    try {
      const outcome = await payBill(run, c);
      if (outcome === 'busy') break;
      billChecks.create({ threadId: c.threadId, outcome, at: new Date().toISOString() });
      if (outcome === 'started') offered++;
    } catch (err) {
      log.error(`agent bill check run=${run.id} thread=${c.threadId} failed`, err);
    }
  }
  return offered;
}

// Carries out a validated plan. Every step checks again what the parser can't
// know: duplicates of open tasks and pending actions, and the caps across the
// planner's actions and the drafts.
async function applyPlan(run, plan, { open, proposals, departure, billTasks }) {
  const done = { notes: 0, tasks: 0, reminders: 0, memory: 0, actions: 0, research: 0, drafts: 0 };

  if (plan.reply) addFeed({ kind: 'reply', text: plan.reply, notify: true });
  if (plan.brief && departure) {
    addFeed({ kind: 'brief', title: `בדרך מ${departure.name}`, text: plan.brief, notify: true });
  } else if (plan.brief) {
    addFeed({ kind: 'brief', title: 'סיכום הבוקר', text: plan.brief, notify: true });
    state.update(STATE, { briefDate: prompts.localDate(new Date()) });
  }
  for (const n of plan.notes) {
    addFeed({ kind: 'note', title: n.title, text: n.text, taskId: n.taskId, notify: n.notify });
    done.notes++;
  }
  const routines = require('./agent-routines');
  for (const c of plan.routineChanges || []) {
    const out = routines.setState(c.id, c.state);
    if (out.error) log.error(`agent routine change run=${run.id} id=${c.id}`, out.error);
    else done.routineChanges = (done.routineChanges || 0) + 1;
  }
  for (const r of plan.routines || []) {
    if (routines.propose(r)) done.routines = (done.routines || 0) + 1;
  }

  // Titles compared trimmed and case-insensitive, against the open tasks and
  // what this cycle already added.
  const titles = new Set(open.map((t) => String(t.title || '').trim().toLowerCase()));
  const fresh = (title) => {
    const key = title.trim().toLowerCase();
    if (titles.has(key)) return false;
    titles.add(key);
    return true;
  };
  for (const t of plan.tasks) {
    if (done.tasks >= LIMITS.tasks) break;
    if (!fresh(t.title)) {
      log.info(`agent task skipped run=${run.id}: same title as an open task`);
      continue;
    }
    try {
      const task = await backend.createTask({ title: t.title, notes: t.notes });
      agentTasks.create({ id: task.id, cycle: run.kind, run: run.id });
      addFeed({ kind: 'task', title: task.title, text: t.why, taskId: task.id });
      done.tasks++;
    } catch (err) {
      log.error(`agent task create run=${run.id} failed`, err);
    }
  }
  for (const id of plan.adopt) {
    if (done.tasks >= LIMITS.tasks) break;
    const proposal = proposals.get(id);
    if (!fresh(proposal.title || '')) continue;
    try {
      const { task } = await backend.adoptProposal(id);
      agentTasks.create({ id: task.id, cycle: run.kind, run: run.id, proposal: id });
      addFeed({ kind: 'task', title: task.title, text: prompts.line(proposal.notes, 500), taskId: task.id });
      done.tasks++;
    } catch (err) {
      log.error(`agent adopt proposal=${id} run=${run.id} failed`, err);
    }
  }

  const scheduled = reminders.list().filter((r) => r.state === 'scheduled');
  for (const r of plan.reminders) {
    const same = (s) => s.text === r.text && (r.place ? s.place?.id === r.place.id && s.place?.on === r.place.on : s.at === r.at);
    if (scheduled.some(same)) continue;
    if (scheduled.length >= MAX_SCHEDULED) {
      log.error(`agent reminder skipped run=${run.id}: ${MAX_SCHEDULED} are already waiting`);
      break;
    }
    const reminder = reminders.create({ ...r, state: 'scheduled' });
    if (r.place) log.info(`agent reminder by place id=${reminder.id}`, `place=${r.place.id}`, `on=${r.place.on}`, `radius=${r.place.radius}`);
    scheduled.push(reminder);
    scheduleReminder(reminder);
    done.reminders++;
  }

  for (const c of plan.memoryChanges || []) {
    if (!memory.get(c.id)) continue;
    if (c.delete) memory.remove(c.id);
    else memory.update(c.id, { text: c.text, edited: new Date().toISOString() });
    log.info(`agent memory ${c.delete ? 'deleted' : 'rewritten'} run=${run.id} id=${c.id}`);
    done.memoryChanges = (done.memoryChanges || 0) + 1;
  }
  for (const text of plan.memory) {
    if (memory.list().some((m) => m.text === text)) continue;
    memory.create({ text, at: new Date().toISOString() });
    done.memory++;
  }
  for (const old of memory.list().slice(MAX_MEMORY)) memory.remove(old.id);

  const pendingNow = openActions();
  const propose = (action) => {
    if (done.actions >= LIMITS.actions || pendingNow.some((a) => sameAction(a, action))) return false;
    pendingNow.push(createAction(action));
    done.actions++;
    return true;
  };
  for (const a of plan.actions) propose(a);

  // The workers run side by side; one failing doesn't fail the cycle.
  const byId = new Map(open.map((t) => [t.id, t]));
  await Promise.all(plan.work.map(async (w) => {
    try {
      if (w.type === 'pay_bill') {
        const bill = w.proposalId ? proposals.get(w.proposalId) : billTasks.get(w.taskId);
        if (await payBill(run, bill) === 'started') done.bills = (done.bills || 0) + 1;
        return;
      }
      if (w.type === 'purchase') {
        // Started, not awaited: preparing takes minutes in the browser, and ends in a card.
        const { error } = require('./purchases').start({ host: w.host, request: w.request, by: run.kind === 'message' ? 'owner' : 'agent', taskId: w.taskId });
        if (error) log.error(`agent purchase run=${run.id} not started: ${error}`);
        else done.purchases = (done.purchases || 0) + 1;
        return;
      }
      if (w.type === 'research') {
        // Awaited first: `done.research += await …` would read the count before the other worker added to it.
        const found = await research(run, byId.get(w.taskId));
        done.research += found;
        return;
      }
      const proposal = proposals.get(w.proposalId);
      if (pendingNow.some((a) => a.kind === 'email_reply' && a.payload.threadId === proposal.threadId)) return;
      const draft = await draftReply(run, proposal, w.instruction);
      if (!draft) return;
      const payload = { threadId: proposal.threadId, messageId: draft.messageId, to: draft.to, subject: draft.subject || proposal.subject || '', body: draft.body };
      if (propose({ kind: 'email_reply', title: `תשובה: ${payload.subject || proposal.title}`.slice(0, 150), why: draft.why, taskId: null, payload })) done.drafts++;
    } catch (err) {
      log.error(`agent ${w.type} run=${run.id} failed`, err);
    }
  }));

  return done;
}

// --- Tidying ---

function tidyDue(now) {
  const p = prompts.localParts(now);
  const weekday = new Date(Date.UTC(p.year, p.month - 1, p.day)).getUTCDay();
  return TIDY_DAYS.has(weekday) && p.hour >= TIDY_FROM_HOUR && getState().tidyDate !== prompts.localDate(now);
}

// Memory entries that are past (an event that happened) go, ones that say
// the same thing are merged, and the conversation since the last time is
// summed up into `digest`, which every later plan reads. No tools; the server
// applies only removals and rewrites of existing entries, and a rewrite only
// with what the owner wrote (grounded()). → a summary line.
async function tidy(run) {
  const st = getState();
  const since = st.tidyAt || '';
  const entries = memory.list().reverse();
  const talk = sortedFeed().filter((i) => ['owner', 'reply', 'brief', 'note'].includes(i.kind) && i.at > since).slice(-TIDY_FEED);
  const raw = await runClaude({
    kind: 'agent tidy',
    prompt: prompts.tidyPrompt({
      memory: entries.map((m) => ({ id: m.id, saved: prompts.localDate(new Date(m.at)), text: m.text })),
      digest: st.digest || '',
      conversation: talk.map((i) => ({ at: prompts.localStamp(new Date(i.at)), kind: i.kind, text: clip(i.text, 600) })),
    }),
    ...TIDY_RUN,
    timeout: 600000,
  });
  const ownerText = [...entries.map((m) => m.text), ...talk.filter((i) => i.kind === 'owner').map((i) => i.text)].join('\n');
  const result = prompts.parseTidy(raw, { ids: new Set(entries.map((m) => m.id)), ownerText });
  const before = new Map(entries.map((m) => [m.id, m.text]));
  for (const r of result.remove) {
    r.text = before.get(r.id);
    memory.remove(r.id);
  }
  for (const u of result.update) memory.update(u.id, { text: u.text });
  state.update(STATE, { digest: result.digest || st.digest || '', tidyDate: prompts.localDate(new Date()), tidyAt: new Date().toISOString() });
  const changed = result.remove.length + result.update.length;
  log.info(`agent tidy run=${run.id}`, `removed=${result.remove.length}`, `updated=${result.update.length}`, `digest=${(result.digest || '').length}`);
  if (result.note || changed) {
    const lines = [
      result.note,
      ...result.remove.map((r) => `• נמחק: ${r.text}${r.why ? ` (${r.why})` : ''}`),
      ...result.update.map((u) => `• עודכן: ${u.text}`),
    ].filter(Boolean);
    addFeed({ kind: 'note', title: 'סדר בזיכרון', text: lines.join('\n'), notify: changed > 0 });
  }
  let summed = 0;
  try {
    summed = await summarizeTasks(run);
  } catch (err) {
    log.error(`agent task summaries run=${run.id} failed`, err);
  }
  return `tidy: removed ${result.remove.length}, updated ${result.update.length}, task summaries ${summed}`;
}

// Task conversations that grew since their last summary are summed up, in
// one run with no tools; the summary stands in for the older messages in the
// app and in every later prompt (tasks.js, threadLines). → how many.
const SUMMARY_AFTER = 8;
const SUMMARY_BATCH = 8;
async function summarizeTasks(run) {
  const tasksMod = require('./tasks');
  const due = tasksMod.tasks.list().filter((t) => t.status !== 'done').map((t) => {
    const since = (t.thread || []).filter((m) => !t.summary || m.at > t.summary.through);
    return { t, since };
  }).filter(({ since }) => since.length >= SUMMARY_AFTER).slice(0, SUMMARY_BATCH);
  if (!due.length) return 0;
  const items = due.map(({ t, since }) => ({
    id: t.id,
    title: clip(t.title, 200),
    notes: clip(t.notes, 800) || undefined,
    earlierSummary: t.summary?.text || undefined,
    messages: since.slice(-60).map((m) => ({ at: prompts.localStamp(new Date(m.at)), from: m.from === 'owner' ? 'owner' : 'assistant', text: clip(m.text, 900) })),
  }));
  const raw = await runClaude({ kind: 'task summaries', prompt: prompts.taskSummaryPrompt(items), ...TIDY_RUN, timeout: 600000 });
  const summaries = prompts.parseTaskSummaries(raw, new Set(due.map(({ t }) => t.id)));
  for (const { t, since } of due) {
    const text = summaries.get(t.id);
    if (text) tasksMod.setSummary(t.id, text, since[since.length - 1].at);
  }
  log.info(`agent task summaries run=${run.id}`, `due=${due.length}`, `written=${summaries.size}`);
  return summaries.size;
}

function tidyNow() {
  if (current) return { error: 'a cycle is running', code: 409 };
  return { run: publicRun(requestCycle('tidy')) };
}

async function runCycle(run) {
  if (run.kind === 'tidy') {
    try {
      const summary = await tidy(run);
      runs.update(run.id, { status: 'done', finished: new Date().toISOString(), summary });
    } catch (err) {
      log.error(`agent tidy run=${run.id} failed`, err);
      runs.update(run.id, { status: 'error', finished: new Date().toISOString(), error: err.message.slice(0, 300), summary: 'failed' });
    }
    return;
  }
  const started = Date.now();
  const message = run.kind === 'message';
  // The owner's messages this cycle answers: all not answered yet, up to now.
  // One that arrives while it runs waits for the queued cycle.
  const messages = message ? sortedFeed().filter(unanswered) : [];
  const answeredUpTo = messages.length ? messages[messages.length - 1].seq : null;
  const calendarDays = message ? CALENDAR_DAYS_ASKED : 2;
  // Taken by whichever cycle runs next, so one queued behind a message still
  // writes it; dropped when it waited too long to be "on the way".
  const pending = getState().departure;
  if (pending) state.update(STATE, { departure: null });
  const departure = pending && Date.now() - Date.parse(pending.at) < DEPARTURE_FRESH_MS ? pending : null;
  try {
    prune();
    const [taskList, allProposals, digest] = await Promise.all([backend.listTasks(), backend.listProposals(), observe(run.id, calendarDays)]);
    // An email that already has a task, open or done (its notes link the
    // thread), is not proposed again: an old duplicate proposal once brought
    // back a bill the owner had already paid.
    const linked = taskList.map((t) => String(t.notes || '')).join('\n');
    const proposalList = allProposals.filter((p) => !p.threadId || !linked.includes(`#all/${p.threadId}`));
    const open = taskList.filter((t) => t.status !== 'done').slice(0, PROMPT_TASKS);
    const researchable = new Set(open.filter((t) => {
      // The owner's own, or one of the agent's that the owner has since made
      // theirs (rewriting its title or notes sets `by` to null).
      if (t.by === 'agent' || (agentTasks.get(t.id) && t.by !== null)) return false;
      // Not again within a week of the last research in its thread, unless the
      // owner wrote on it since: the same search mostly finds the same things.
      const thread = t.thread || [];
      const last = [...thread].reverse().find((m) => m.from === 'agent');
      if (!last) return true;
      const ownerSince = thread.some((m) => m.from === 'owner' && m.at > last.at);
      return ownerSince || Date.now() - Date.parse(last.at) > RESEARCH_AGAIN_DAYS * 86400000;
    }).map((t) => t.id));
    const pendingNow = openActions();
    const drafted = new Set(pendingNow.filter((a) => a.kind === 'email_reply').map((a) => a.payload.threadId));
    const proposals = new Map(proposalList.map((p) => [p.id, p]));
    // Bills that can be offered for paying: a card is set, and this thread has no purchase yet.
    const purchasesMod = require('./purchases');
    const payable = new Set(purchasesMod.cardReady()
      ? proposalList.filter((p) => prompts.GMAIL_ID.test(p.threadId || '') && !purchasesMod.hasThread(p.threadId)).map((p) => p.id)
      : []);
    // A bill the owner already made a task of (from the inbox screen) can be
    // offered too: its notes link the email. Keyed by task id → { threadId, title }.
    const billTasks = new Map(purchasesMod.cardReady() ? open.map((t) => {
      const threadId = (/#all\/([0-9a-zA-Z_-]{1,64})/.exec(String(t.notes || '')) || [])[1];
      return threadId && prompts.GMAIL_ID.test(threadId) && !purchasesMod.hasThread(threadId) ? [t.id, { id: t.id, threadId, title: t.title }] : null;
    }).filter(Boolean) : []);
    const now = new Date();
    const brief = briefAllowed(now);

    const prompt = prompts.plannerPrompt({
      limits: LIMITS,
      briefAllowed: brief,
      departure: departure ? { place: departure.name } : null,
      places: places().map((pl) => pl.name),
      shops: require('./purchases').knownHosts(),
      routines: require('./agent-routines').plannerView(),
      docs: [...knownDocs()].map(([id, title]) => ({ id, title: title || "(a document the owner linked to)" })),
      memoryAllowed: message,
      tasks: open.map((t) => ({
        id: t.id,
        title: clip(t.title, 200),
        notes: clip(t.notes, 500),
        status: t.status === 'doing' ? 'in progress' : 'to do',
        created: t.created,
        byAgent: agentTasks.get(t.id) ? true : undefined,
        research: researchable.has(t.id),
        canPay: billTasks.has(t.id) || undefined,
        ownerSaid: (t.thread || []).filter((m) => m.from === 'owner').slice(-3).map((m) => clip(m.text, 300)),
      })),
      digest,
      proposals: proposalList.slice(0, 40).map((p) => ({
        id: p.id, title: clip(p.title, 200), notes: clip(p.notes, 500), from: clip(p.from, 100), subject: clip(p.subject, 200),
        due: p.due || undefined, canDraft: prompts.GMAIL_ID.test(p.threadId || '') && !drafted.has(p.threadId),
        canPay: payable.has(p.id) || undefined,
      })),
      memory: memory.list().reverse().map((m) => ({ id: m.id, text: m.text })),
      // The conversation summary (tidy); `digest` above is the calendar.
      talk: getState().digest || '',
      calendarDays,
      actions: pendingNow.map(actionSummary),
      reminders: scheduledReminders().map((r) => ({
        ...(r.place
          ? { place: r.place.name, on: r.place.on, distanceKm: r.place.on === 'arrive' ? r.place.radius / 1000 : undefined }
          : { at: prompts.localStamp(new Date(r.at)) }),
        text: r.text,
        taskId: r.taskId || undefined,
      })),
      feed: sortedFeed().filter((i) => !unanswered(i)).slice(-PROMPT_FEED)
        .map((i) => ({ at: prompts.localStamp(new Date(i.at)), kind: i.kind, via: i.via || undefined, quickHelperOnly: i.handled === 'quick' || undefined, title: i.title || undefined, text: clip(i.text, 300) })),
      messages: messages.map((m) => ({
        at: prompts.localStamp(new Date(m.at)),
        via: m.via || undefined,
        text: m.text,
        quickHelperDoes: m.quickPart || undefined,
      })),
    });

    const planStarted = Date.now();
    const { text: raw, guard: planGuard } = await runClaude({ kind: 'agent planner', prompt, ...PLANNER_RUN, timeout: 600000 });
    const refusedReads = planGuard.calls.filter((c) => !c.allowed);
    if (refusedReads.length || !planGuard.alive) log.error(`agent plan run=${run.id}`, planGuard.alive ? `${refusedReads.length} calls refused` : 'the guard did not run');
    // Events the planner read itself, from the calendar's answers, next to the observer's.
    const readEvents = prompts.calendarEvents(planGuard.responses);
    const kidsAccounts = prompts.kidsAccounts(planGuard.responses);
    let plan;
    try {
      plan = prompts.parsePlan(raw, {
        taskIds: new Set(open.map((t) => t.id)),
        researchable,
        proposals,
        events: new Map([...readEvents, ...(digest?.events || []).map((e) => [e.id, e])]),
        kidsAccounts,
        // Addresses the owner typed: in any message to the agent, and in
        // memory, which only takes an address from such a message.
        knownAddresses: new Set([
          ...sortedFeed().filter((i) => i.kind === 'owner').flatMap((i) => prompts.addressesIn(i.text)),
          ...memory.list().flatMap((m) => prompts.addressesIn(m.text)),
        ]),
        ownerText: messages.map((m) => m.text).join('\n'),
        briefAllowed: brief || Boolean(departure),
        places: places(),
        payable,
        billTasks,
        shops: require('./purchases').knownHosts(),
        knownDocs: knownDocs(),
        memoryById: new Map(memory.list().map((m) => [m.id, m.text])),
        routineScopes: require('./agent-routines').SCOPES,
        routineIds: new Set(require('./agent-routines').plannerView().map((r) => r.id)),
        parseSchedule: require('./agent-routines').parseSchedule,
        memoryAllowed: message,
        message,
        limits: LIMITS,
        now: new Date(),
      });
    } catch (err) {
      log.error(`agent plan run=${run.id} is not valid JSON`, `chars=${raw.length}`, err.message);
      throw Object.assign(new Error('the plan was not valid JSON'), { feedText: 'התוכנית שהתקבלה מ-Claude לא הייתה תקינה, אז הסבב לא עשה דבר.' });
    }
    log.info(`agent plan run=${run.id}`, `ms=${Date.now() - planStarted}`, JSON.stringify({
      notes: plan.notes.length, tasks: plan.tasks.length, adopt: plan.adopt.length, reminders: plan.reminders.length,
      work: plan.work.length, actions: plan.actions.length, routines: plan.routines.length, routineChanges: plan.routineChanges.length, memory: plan.memory.length, brief: Boolean(plan.brief), reply: Boolean(plan.reply),
    }));
    if (message && !plan.reply) log.error(`agent plan run=${run.id} has no reply to the owner`);

    const done = await applyPlan(run, plan, { open, proposals, departure, billTasks });
    // Bills: every email with a task or proposal, checked once (offerBills).
    const billCandidates = [
      ...proposalList.filter((p) => payable.has(p.id)),
      ...billTasks.values(),
    ].filter((c) => !require('./purchases').hasThread(c.threadId));
    done.bills = (done.bills || 0) + await offerBills(run, billCandidates);
    // The evening slot of a tidy day also tidies, after its own work.
    let tidied = null;
    if (run.kind === 'slot' && tidyDue(new Date())) {
      try {
        tidied = await tidy(run);
      } catch (err) {
        log.error(`agent tidy run=${run.id} failed`, err);
      }
    }
    const summary = [
      tidied,
      plan.brief && (departure ? 'departure' : 'brief'),
      plan.reply && 'reply',
      ...Object.entries(done).filter(([, n]) => n).map(([k, n]) => `${k} ${n}`),
      !digest && 'no calendar',
    ].filter(Boolean).join(', ') || 'nothing to do';
    runs.update(run.id, { status: 'done', finished: new Date().toISOString(), summary });
    log.info(`agent cycle done id=${run.id}`, `kind=${run.kind}`, `summary=${JSON.stringify(summary)}`, `ms=${Date.now() - started}`);
  } catch (err) {
    log.error(`agent cycle id=${run.id} failed`, err);
    runs.update(run.id, { status: 'error', finished: new Date().toISOString(), error: err.message.slice(0, 300), summary: 'failed' });
    addFeed({ kind: 'error', text: err.feedText || 'הסבב נכשל. אפשר לנסות שוב.', notify: message });
  } finally {
    // Answered even when the cycle failed: the error item says so, and the
    // owner can write again. Otherwise every later cycle would retry it.
    if (answeredUpTo !== null && answeredUpTo > getState().answeredSeq) state.update(STATE, { answeredSeq: answeredUpTo });
  }
}

// --- The queue ---

let current = null;
let queued = null;

function begin(run) {
  current = run.id;
  if (run.queued) runs.update(run.id, { queued: false, summary: '' });
  log.info(`agent cycle id=${run.id}`, `kind=${run.kind}`);
  runCycle(run).finally(() => {
    current = null;
    const next = queued && runs.get(queued);
    queued = null;
    if (next) begin(next);
  });
}

// One cycle at a time. A slot while one runs is skipped (the running cycle
// covers it); "run now" gets the running one; a message waits in the one
// queued cycle, which a second message joins.
function requestCycle(kind) {
  if (!current) {
    const run = runs.create({ kind, status: 'running', finished: null, error: null, summary: '' });
    begin(run);
    return run;
  }
  if (kind === 'slot') {
    log.info(`agent slot skipped: cycle ${current} is running`);
    return null;
  }
  if (kind === 'manual') return runs.get(current);
  if (queued) return runs.get(queued);
  const run = runs.create({ kind, status: 'running', queued: true, finished: null, error: null, summary: 'waiting for the running cycle' });
  queued = run.id;
  log.info(`agent cycle id=${run.id} queued`, `behind=${current}`);
  return run;
}

// `via` and `quickPart` for a spoken request (voice.js); see addFeed.
function postMessage(text, { via = null, quickPart = null } = {}) {
  // A 1Password share link carries a password: it goes to the shop's login
  // (purchases.js) and is never kept in the feed or shown to a run.
  const opLink = require('./onepassword').linkIn(text);
  if (opLink) {
    text = text.replace(opLink, '[קישור 1Password: הוסר מהשיחה ונשלח להתחברות לאתר]');
    const used = require('./purchases').loginLinkFromMessage(opLink);
    if (!used) text += '\n(אין קנייה שמחכה להתחברות, אז הקישור לא נשמר.)';
  }
  const item = addFeed({ kind: 'owner', text, via, quickPart });
  log.info(`agent message seq=${item.seq}`, `chars=${text.length}`, ...(via ? [`via=${via}`] : []));
  return { item: publicFeed(item), run: publicRun(requestCycle('message')) };
}

// A spoken request the quick helper took alone, and then its answer: both go
// into the conversation so the owner sees one thread, and later cycles know
// what was asked and done. Neither starts a cycle.
function noteQuickRequest(text) {
  return publicFeed(addFeed({ kind: 'owner', text, via: 'voice', handled: 'quick' }));
}

function noteQuickReply(text) {
  return publicFeed(addFeed({ kind: 'reply', text, via: 'quick' }));
}

// --- Places ---
//
// The owner's places, as the phone names them. Where they are stays on the
// phone: the server, and so every Claude run, knows only the names.

const PLACE_ID = /^[A-Za-z0-9_-]{1,40}$/;
const places = () => getState().places || [];

// → { places } or { error }. Replaces the list.
function setPlaces(list) {
  if (!Array.isArray(list) || list.length > MAX_PLACES) return { error: `places must be a list of at most ${MAX_PLACES}` };
  const seen = new Set();
  const clean = [];
  for (const p of list) {
    const id = typeof p?.id === 'string' && PLACE_ID.test(p.id) ? p.id : null;
    const name = prompts.line(p?.name, 40);
    if (!id || !name) return { error: 'each place needs an id ([A-Za-z0-9_-], up to 40) and a name (up to 40)' };
    const key = name.toLowerCase();
    if (seen.has(key) || clean.some((c) => c.id === id)) return { error: `duplicate place ${name}` };
    seen.add(key);
    clean.push({ id, name, updates: p.updates === true });
  }
  state.update(STATE, { places: clean });
  log.info('agent places set', `count=${clean.length}`);
  return { places: clean };
}

// The phone left a place marked for updates. → { run } (null when not due) or { error, code }.
function departed(placeId) {
  const place = places().find((p) => p.id === placeId);
  if (!place) return { error: 'no such place', code: 404 };
  if (!place.updates) return { error: 'this place has no update on leaving', code: 409 };
  const now = new Date();
  const today = prompts.localDate(now);
  const p = prompts.localParts(now);
  const st = getState();
  const notYet = now < prompts.localTime(p.year, p.month, p.day, DEPARTURE_AFTER[0], DEPARTURE_AFTER[1] || 0);
  if (!st.enabled || notYet || (st.departures || {})[placeId] === today) {
    log.info(`agent departure place=${placeId} not due`, !st.enabled ? 'the agent is off' : notYet ? 'too early' : 'already today');
    return { run: null };
  }
  state.update(STATE, {
    departures: { ...(st.departures || {}), [placeId]: today },
    departure: { placeId, name: place.name, at: now.toISOString() },
  });
  log.info(`agent departure place=${placeId}`);
  return { run: publicRun(requestCycle('departure')) };
}

function runNow() {
  if (!getState().enabled) return { error: 'the agent is off', code: 409 };
  return { run: publicRun(requestCycle('manual')) };
}

function setEnabled(enabled) {
  state.update(STATE, { enabled });
  log.info(`agent ${enabled ? 'enabled' : 'disabled'}`);
  return { enabled };
}

// GET /agent. `since` is a number or null.
function status(since) {
  const st = getState();
  const items = sortedFeed().filter((i) => since === null || i.seq > since).slice(-FEED_PAGE);
  const last = runs.list()[0];
  return {
    enabled: st.enabled,
    running: Boolean(current),
    lastRun: last ? last.created : null,
    nextRun: st.enabled ? nextSlot(new Date()).toISOString() : null,
    seq: st.seq,
    purchaseRunning: require('./purchases').running(),
    feed: items.map(publicFeed),
    actions: openActions().map(publicAction),
    reminders: scheduledReminders().map(publicReminder),
    places: places().map(({ id, name }) => ({ id, name })),
    // The conversation summed up at the last tidy, and when.
    talk: st.digest ? { text: st.digest, at: st.tidyAt || null } : null,
    memory: memory.list().reverse().map((m) => ({ id: m.id, text: m.text, at: m.at })),
  };
}

function scheduleSlots() {
  // A second past now, so a timer that fires a hair early doesn't pick the same slot again.
  const next = nextSlot(new Date(Date.now() + 1000));
  setTimeout(() => {
    if (getState().enabled) requestCycle('slot');
    else log.info('agent slot skipped: the agent is off');
    scheduleSlots();
  }, next - Date.now());
  log.info(`next agent slot at ${next.toISOString()}`);
}

let started = false;

// After a restart: what was running was cut off. An action that was being
// executed may or may not have gone out, so it is failed and marked
// `needsCheck`: approving it again takes the owner's word that they looked.
// The owner hears once when Claude's login on the computer stops working
// (every run with the calendar or mail fails until it's renewed), and once
// when it works again. Kept in the state, so a restart doesn't say it twice.
function watchAuth() {
  const { authEvents } = require('./claude');
  authEvents.on('failed', (why) => {
    if (getState().authDown) return;
    state.update(STATE, { authDown: new Date().toISOString() });
    log.error('claude login failed; telling the owner', why);
    addFeed({
      kind: 'error',
      title: 'Claude התנתק במחשב',
      text: 'ההתחברות של Claude במחשב פגה ולא התחדשה, אז כל מה שמשתמש ביומן או במייל נכשל: העוזר, הסריקות והבקשות הקוליות. כדי לתקן: לפתוח במחשב טרמינל ולהריץ claude, ואם הוא מבקש, ‎/login.',
      notify: true,
    });
  });
  authEvents.on('ok', () => {
    if (!getState().authDown) return;
    state.update(STATE, { authDown: null });
    log.info('claude login works again');
    addFeed({ kind: 'note', title: 'Claude מחובר שוב', text: 'ההתחברות במחשב עובדת שוב, והכול חוזר לפעול.', notify: true });
  });
}

function start() {
  if (started) return;
  started = true;
  watchAuth();
  for (const run of runs.list()) {
    if (run.status === 'running') runs.update(run.id, { status: 'error', finished: new Date().toISOString(), error: 'interrupted by a server restart', summary: 'failed' });
  }
  for (const a of actions.list()) {
    if (a.state === 'running') {
      actions.update(a.id, { state: 'failed', needsCheck: true, error: 'השרת הופעל מחדש באמצע הביצוע, ולא ידוע אם הפעולה בוצעה. כדאי לבדוק לפני שמאשרים שוב.' });
    }
  }
  prune();
  for (const r of reminders.list()) if (r.state === 'scheduled') scheduleReminder(r);
  require('./agent-routines').start();
  require('./task-browser').startUp();
  scheduleSlots();
}

module.exports = {
  LIMITS, MAX_EXECUTED_PER_DAY,
  actions, addFeed, createAction, publicAction, publicRun, publicFeed,
  runs, start, status, postMessage, noteQuickRequest, noteQuickReply, setPlaces, departed, placeReminderFired, tidyNow, runNow, setEnabled, dismissReminder, deleteMemory,
  parseSlots, slotTimes,
};
