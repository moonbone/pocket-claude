const { runClaude, dateContext } = require('./claude');
const { Store } = require('./jobs');
const log = require('./logger');

// The owner's task list, edited from the phone. Every hour (08:00–21:00, the
// phone decides) the phone asks for a review: claude reads the open tasks and
// writes a suggestion per task plus, when it has something worth saying, a
// short message the phone shows as a notification.
//
// A review takes longer than CloudFront's 30s timeout, so it's a job the
// phone polls, like commands. Status: running → done, or error.

const STATUSES = ['todo', 'doing', 'done'];
const KEEP_REVIEWS = 50;

const tasks = new Store('tasks');
const reviews = new Store('reviews');
for (const review of reviews.list()) {
  if (review.status === 'running') reviews.update(review.id, { status: 'error', error: 'interrupted by a server restart' });
}

// Picks the editable fields out of a request body; null if one is invalid.
function taskFields(body, { create = false } = {}) {
  const fields = {};
  if (create || body.title !== undefined) {
    if (typeof body.title !== 'string' || !body.title.trim()) return null;
    fields.title = body.title.trim().slice(0, 500);
  }
  if (body.notes !== undefined) {
    if (typeof body.notes !== 'string') return null;
    fields.notes = body.notes.trim().slice(0, 4000);
  }
  if (body.status !== undefined) {
    if (!STATUSES.includes(body.status)) return null;
    fields.status = body.status;
  }
  if (create) fields.status ??= 'todo';
  const now = new Date().toISOString();
  if (fields.status === 'done') fields.done = now;
  else if (fields.status) fields.done = null;
  // `updated` also moves when a review writes a suggestion; `edited` is the owner's.
  fields.edited = now;
  return fields;
}

function openTasks() {
  return tasks.list().filter((t) => t.status !== 'done');
}

function reviewPrompt(open, lastMessage) {
  const lines = open.map((t) => JSON.stringify({
    id: t.id,
    title: t.title,
    notes: t.notes || undefined,
    status: t.status === 'doing' ? 'in progress' : 'to do',
    created: t.created,
    lastEdited: t.edited,
    previousSuggestion: t.suggestion || undefined,
    previousSuggestionAt: t.suggested || undefined,
  }));
  return [
    "You are the owner's personal assistant, helping them manage and make progress on their",
    'task list. Below are their open tasks, one JSON object per line. You run about once an',
    'hour during the day.',
    '',
    dateContext(),
    '',
    'For each task, write a short, concrete suggestion for the next step: how to approach it,',
    'how to break it down, what to check or prepare, or what would unblock it. You may use',
    'WebSearch when current information would make a suggestion clearly better.',
    'Keep a task\'s previous suggestion (repeat it as is) unless you have something better or',
    'its situation changed; do not reword for the sake of it.',
    '',
    'Then decide whether to notify the owner now. Notify only when it is worth interrupting',
    'them: a task that has been in progress or waiting for a long time, a good moment for a',
    'task given the time of day, a priority call between tasks, or a genuinely new idea.',
    'Do not repeat the last notification.',
    lastMessage ? `The last notification (${lastMessage.at}) was: ${JSON.stringify(lastMessage.text)}` : 'No notification was sent yet today.',
    '',
    'Reply with ONLY a JSON object, no code fence, in this shape:',
    '{"message": "...", "suggestions": [{"id": "...", "text": "..."}]}',
    '- message: one to three short sentences for the notification, or "" to stay quiet.',
    '- suggestions: one per task id above.',
    "Write in the tasks' language (Hebrew unless they're in English).",
    '',
    '--- TASKS ---',
    ...lines,
    '--- END TASKS ---',
  ].join('\n');
}

function parseReview(raw) {
  const json = raw.slice(raw.indexOf('{'), raw.lastIndexOf('}') + 1);
  const parsed = JSON.parse(json);
  const suggestions = Array.isArray(parsed.suggestions)
    ? parsed.suggestions.filter((s) => s && typeof s.id === 'string' && typeof s.text === 'string')
    : [];
  return { message: String(parsed.message || '').trim(), suggestions };
}

function lastMessage() {
  const last = reviews.list().find((r) => r.status === 'done' && r.message);
  return last && { text: last.message, at: last.updated };
}

async function runReview(id, open) {
  try {
    // The tasks are the owner's own words; still no file or shell access.
    const raw = await runClaude({
      prompt: reviewPrompt(open, lastMessage()),
      tools: ['WebSearch'],
      allowedTools: ['WebSearch'],
      timeout: 300000,
    });
    const { message, suggestions } = parseReview(raw);
    const now = new Date().toISOString();
    for (const s of suggestions) {
      const task = tasks.get(s.id);
      if (task && task.status !== 'done' && s.text.trim() && s.text.trim() !== task.suggestion) {
        tasks.update(task.id, { suggestion: s.text.trim(), suggested: now });
      }
    }
    reviews.update(id, { status: 'done', message });
    log.info(`task review done id=${id}`, `tasks=${open.length}`, `message=${JSON.stringify(message)}`);
  } catch (err) {
    log.error(`task review id=${id} failed`, err);
    reviews.update(id, { status: 'error', error: 'Claude failed to review the tasks' });
  }
}

// One review at a time: a second request gets the running one.
function startReview() {
  const running = reviews.list().find((r) => r.status === 'running');
  if (running) return running;
  for (const old of reviews.list().slice(KEEP_REVIEWS)) reviews.remove(old.id);

  const open = openTasks();
  if (!open.length) return reviews.create({ status: 'done', message: '' });
  const review = reviews.create({ status: 'running' });
  log.info(`task review id=${review.id}`, `tasks=${open.length}`);
  runReview(review.id, open);
  return review;
}

module.exports = { tasks, reviews, taskFields, startReview, parseReview };
