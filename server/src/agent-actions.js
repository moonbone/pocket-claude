const { runClaude } = require('./claude');
const { EXECUTOR_RUNS } = require('./agent-tools');
const prompts = require('./agent-prompts');
const agent = require('./agent');
const log = require('./logger');

// The owner's approval of an action the agent proposed, and its execution.
//
// The same "execute exactly what the owner approved" pattern as keep.js: the
// executor is a fresh run that sees only the stored payload (with the owner's
// edit, if any), holds the one tool for its kind (agent-tools.js), and answers
// with JSON the server checks; the server, not Claude, decides done or failed.
// The approve call can replace the text of an email, nothing else: never the
// recipients, the thread or the event.
//
// State: pending → running → done | failed; pending (or failed) → dismissed.

const DONE_TEXT = {
  email: 'המייל נשלח.',
  email_reply: 'התשובה נשלחה.',
  event: 'האירוע נוצר ביומן.',
  event_update: 'האירוע עודכן ביומן.',
};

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

async function execute(id) {
  const action = agent.actions.get(id);
  const started = Date.now();
  let fields;
  try {
    const raw = await runClaude({
      prompt: prompts.executorPrompt(action.kind, action.payload),
      ...EXECUTOR_RUNS[action.kind],
      timeout: 300000,
    });
    let result;
    try {
      result = prompts.parseExecution(raw);
    } catch {
      // The tool may have run: say so, so the owner checks before trying again.
      result = { ok: false, id: '', error: 'unclear answer', unclear: true };
    }
    fields = result.ok
      ? { state: 'done', result: DONE_TEXT[action.kind], error: null, externalId: result.id || null }
      : { state: 'failed', result: null, error: result.unclear ? 'לא ברור אם הפעולה בוצעה. כדאי לבדוק לפני שמאשרים שוב.' : result.error || 'הפעולה לא הצליחה.' };
    log.info(`agent action executed id=${id}`, `kind=${action.kind}`, `ok=${result.ok}`, `ms=${Date.now() - started}`);
  } catch (err) {
    log.error(`agent action id=${id} failed`, err);
    fields = { state: 'failed', result: null, error: 'Claude לא הצליח לבצע את הפעולה. כדאי לבדוק אם היא בוצעה לפני שמאשרים שוב.' };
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

// `body` is the optional edit: { subject, body } for email, { body } for email_reply.
function approve(id, body) {
  const action = agent.actions.get(id);
  if (!action) return { error: 'no such action', code: 404 };
  if (!['pending', 'failed'].includes(action.state)) return { error: `the action is ${action.state}`, code: 409 };
  if (executedToday() >= agent.MAX_EXECUTED_PER_DAY) return { error: `at most ${agent.MAX_EXECUTED_PER_DAY} actions a day`, code: 429 };
  const { payload, error } = edited(action, body && typeof body === 'object' ? body : {});
  if (error) return { error, code: 400 };
  const changed = JSON.stringify(payload) !== JSON.stringify(action.payload);
  agent.actions.update(id, {
    state: 'running',
    payload,
    error: null,
    approvals: [...(action.approvals || []), new Date().toISOString()],
    ...(changed && { editedByOwner: true }),
  });
  log.info(`agent action approved id=${id}`, `kind=${action.kind}`, `edited=${changed}`);
  execute(id);
  return { action: agent.publicAction(agent.actions.get(id)) };
}

function dismiss(id) {
  const action = agent.actions.get(id);
  if (!action) return { error: 'no such action', code: 404 };
  if (!['pending', 'failed'].includes(action.state)) return { error: `the action is ${action.state}`, code: 409 };
  log.info(`agent action dismissed id=${id}`);
  return { action: agent.publicAction(agent.actions.update(id, { state: 'dismissed' })) };
}

module.exports = { approve, dismiss, executedToday };
