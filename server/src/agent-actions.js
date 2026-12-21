const { runClaude } = require('./claude');
const { executorRun, EXECUTOR_TOOLS } = require('./agent-tools');
const prompts = require('./agent-prompts');
const agent = require('./agent');
const log = require('./logger');

// The owner's approval of an action the agent proposed, and its execution.
//
// The same "execute exactly what the owner approved" pattern as keep.js: the
// executor is a fresh run that sees only the arguments built here from the
// stored payload (with the owner's edit, if any) and holds the one tool for its
// kind. It is not trusted to do as told: the guard (agent-tools.js,
// executorRun) lets that tool run once and only with exactly those arguments,
// and what the guard logged, not what the run answers, decides done or failed.
// The approve call can replace the text of an email, nothing else: never the
// recipients, the thread or the event.
//
// State: pending → running → done | failed; pending (or failed) → dismissed.
// A failed action can be approved again. When it may have gone out after all
// it carries `needsCheck`, and approving it again takes `confirmRetry`: the
// owner saying they looked and it isn't there.

const DONE_TEXT = {
  email: 'המייל נשלח.',
  email_reply: 'התשובה נשלחה.',
  event: 'האירוע נוצר ביומן.',
  event_update: 'האירוע עודכן ביומן.',
  kids_transaction: 'נרשם ב-Kids Cash.',
  kids_balance: 'היתרה עודכנה ב-Kids Cash.',
  doc_create: 'המסמך נוצר ב-Drive.',
  doc_append: 'הטקסט נוסף למסמך.',
};
const UNSURE_TEXT = 'לא ברור אם הפעולה בוצעה. כדאי לבדוק לפני שמאשרים שוב.';

// Every approval counts, also a second try of a failed one: each may have
// gone out.
function executedToday() {
  const today = prompts.localDate(new Date());
  return agent.actions.list()
    .flatMap((a) => a.approvals || [])
    .filter((at) => prompts.localDate(new Date(at)) === today).length;
}

// The owner's edit → the payload to execute, or { error }.
function edited(action, body) {
  const payload = { ...action.payload };
  const editable = { email: ['subject', 'body'], email_reply: ['body'] }[action.kind] || [];
  for (const key of editable) {
    if (body[key] === undefined) continue;
    const value = key === 'subject' ? prompts.subjectText(body[key]) : prompts.bodyText(body[key]);
    if (!value) return { error: `${key} must be non-empty text` };
    payload[key] = value;
  }
  return { payload };
}

// What happened, from the guard's log of the run (`seen`, null when the run
// left none) and the run's own answer (`answer`, null when there was none).
// → the action's new fields.
//
// The call either never passed the guard (nothing went out: safe to try
// again), or passed and the tool answered (done), or passed and then failed
// or was cut off. Only the first is known not to have happened.
function createdId(response) {
  const raw = String(response?.response || '');
  try {
    const id = JSON.parse(raw)?.id;
    if (typeof id === 'string' && /^[A-Za-z0-9_-]{20,}$/.test(id)) return id;
  } catch {
    // not JSON: look for the id in the text
  }
  return (/"id"\s*:\s*"([A-Za-z0-9_-]{20,})"/.exec(raw) || [])[1] || null;
}

function outcome(action, seen, answer) {
  const tool = EXECUTOR_TOOLS[action.kind];
  const failed = (error, needsCheck) => ({ state: 'failed', result: null, error, needsCheck });
  // No hook ran, so nothing held the run and nothing was logged.
  if (!seen || !seen.alive) return failed(UNSURE_TEXT, true);
  const refused = seen.calls.filter((c) => !c.allowed);
  if (refused.length) log.error(`agent action id=${action.id}`, `${refused.length} calls refused:`, refused.map((c) => `${c.tool}: ${c.reason}`).join('; '));
  if (!seen.calls.some((c) => c.allowed && c.tool === tool)) {
    return failed(refused.length ? 'הפעולה לא בוצעה: Claude ניסה לשנות אותה ונעצר. אפשר לאשר שוב.' : 'הפעולה לא בוצעה. אפשר לאשר שוב.', false);
  }
  const answered = seen.responses.some((r) => r.tool === tool);
  if (answered && answer?.ok) {
    // A new document's id from Drive's own answer, not the run's: it is what may be appended to later.
    const externalId = action.kind === 'doc_create' ? createdId(seen.responses.find((r) => r.tool === tool)) : answer.id || null;
    return { state: 'done', result: DONE_TEXT[action.kind], error: null, needsCheck: false, externalId };
  }
  // The tool said it failed. A send can fail on the way back too, so the
  // owner still checks before a second try.
  if (!answered && seen.failures.some((f) => f.tool === tool)) return failed('הפעולה נכשלה אצל Google. כדאי לבדוק לפני שמאשרים שוב.', true);
  // It answered and the run calls that a failure, or it never answered.
  return failed(UNSURE_TEXT, true);
}

async function execute(id) {
  const action = agent.actions.get(id);
  const started = Date.now();
  let fields;
  try {
    const args = prompts.toolArguments(action.kind, action.payload);
    let seen = null;
    let answer = null;
    try {
      const run = await runClaude({ kind: 'agent executor', prompt: prompts.executorPrompt(action.kind, args), ...executorRun(action.kind, args), timeout: 300000 });
      seen = run.guard;
      try {
        answer = prompts.parseExecution(run.text);
      } catch {
        // Not JSON: the log still says whether the call happened.
      }
    } catch (err) {
      // A run that failed or timed out may have made its call first.
      log.error(`agent action id=${id} run failed`, err);
      seen = err.guard || null;
    }
    fields = outcome(action, seen, answer);
    log.info(`agent action executed id=${id}`, `kind=${action.kind}`, `state=${fields.state}`, `needsCheck=${fields.needsCheck}`, `ms=${Date.now() - started}`);
  } catch (err) {
    // Before any run (a payload that can't be turned into arguments): nothing went out.
    log.error(`agent action id=${id} failed`, err);
    fields = { state: 'failed', result: null, error: 'הפעולה לא בוצעה: הפרטים שלה לא תקינים.', needsCheck: false };
  }
  agent.actions.update(id, fields);
  agent.addFeed({
    kind: 'result',
    title: action.title,
    text: fields.result || fields.error,
    taskId: action.taskId,
    actionId: id,
    // Success is what the owner expects after approving; a failure is news.
    notify: fields.state === 'failed',
  });
}

// `body` is the optional edit ({ subject, body } for email, { body } for
// email_reply) and `confirmRetry: true` for an action marked needsCheck.
function approve(id, body) {
  const action = agent.actions.get(id);
  if (!action) return { error: 'no such action', code: 404 };
  if (!['pending', 'failed'].includes(action.state)) return { error: `the action is ${action.state}`, code: 409 };
  const given = body && typeof body === 'object' ? body : {};
  if (action.needsCheck && given.confirmRetry !== true) {
    return { error: 'this action may already have gone out: check, then approve with confirmRetry', code: 409 };
  }
  // A form a task's browser filled (task-browser.js): approving sends it, once.
  if (action.kind === 'browser_submit') {
    const { action: done, error, code } = require('./task-browser').approve(action);
    if (error) return { error, code };
    log.info(`agent action approved id=${id}`, 'kind=browser_submit');
    return { action: agent.publicAction(done) };
  }
  // A routine: approving it is what lets it run (agent-routines.js); nothing goes out here.
  if (action.kind === 'routine') {
    const { action: done, error, code } = require('./agent-routines').approve(action);
    if (error) return { error, code };
    log.info(`agent action approved id=${id}`, 'kind=routine');
    return { action: agent.publicAction(done) };
  }
  // Purchases have their own flow (purchases.js): preparing in the browser, ordering after this.
  if (action.kind.startsWith('purchase')) {
    const { action: done, error, code } = require('./purchases').approve(action, given);
    if (error) return { error, code };
    log.info(`agent action approved id=${id}`, `kind=${action.kind}`, `retry=${given.confirmRetry === true}`);
    return { action: agent.publicAction(done) };
  }
  if (executedToday() >= agent.MAX_EXECUTED_PER_DAY) return { error: `at most ${agent.MAX_EXECUTED_PER_DAY} actions a day`, code: 429 };
  const { payload, error } = edited(action, given);
  if (error) return { error, code: 400 };
  const changed = JSON.stringify(payload) !== JSON.stringify(action.payload);
  agent.actions.update(id, {
    state: 'running',
    payload,
    error: null,
    needsCheck: false,
    approvals: [...(action.approvals || []), new Date().toISOString()],
    ...(changed && { editedByOwner: true }),
  });
  log.info(`agent action approved id=${id}`, `kind=${action.kind}`, `edited=${changed}`, `retry=${given.confirmRetry === true}`);
  execute(id);
  return { action: agent.publicAction(agent.actions.get(id)) };
}

function dismiss(id) {
  const action = agent.actions.get(id);
  if (!action) return { error: 'no such action', code: 404 };
  if (!['pending', 'failed'].includes(action.state)) return { error: `the action is ${action.state}`, code: 409 };
  log.info(`agent action dismissed id=${id}`);
  if (action.kind.startsWith('purchase')) require('./purchases').dismiss(action);
  if (action.kind === 'routine') require('./agent-routines').dismissed(action);
  if (action.kind === 'browser_submit') require('./task-browser').dismissed(action);
  return { action: agent.publicAction(agent.actions.update(id, { state: 'dismissed', needsCheck: false })) };
}

module.exports = { approve, dismiss, executedToday, outcome };
