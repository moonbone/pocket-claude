const { runClaude, dateContext, CALENDAR_RULES } = require('./claude');
const { TASK_REPLY_TOOLS, TASK_REPLY_ABILITIES } = require('./task-tools');
const { Store } = require('./jobs');
const log = require('./logger');

// The owner's task list, edited from the phone. Every hour (08:00–21:00, the
// phone decides) the phone asks for a review: claude reads the open tasks and
// writes a suggestion per task plus, when it has something worth saying, a
// short message the phone shows as a notification.
//
// Each task also has a thread: Claude's suggestions and the owner's replies.
// When the owner writes on a task, Claude answers on it, so the two keep
// working the task forward; the hourly review reads the thread too.
//
// A review takes longer than CloudFront's 30s timeout, so it's a job the
// phone polls, like commands. Status: running → done, or error.

const STATUSES = ['todo', 'doing', 'done'];
const KEEP_REVIEWS = 50;
const KEEP_MESSAGES = 100;
const PROMPT_MESSAGES = 30;

const tasks = new Store('tasks');
const reviews = new Store('reviews');
for (const review of reviews.list()) {
  if (review.status === 'running') reviews.update(review.id, { status: 'error', error: 'interrupted by a server restart' });
}
for (const task of tasks.list()) {
  if (task.replying) tasks.update(task.id, { replying: false, replyError: 'interrupted by a server restart' });
}

function addMessage(id, from, text, fields = {}) {
  const task = tasks.get(id);
  const thread = [...(task.thread || []), { from, text, at: new Date().toISOString() }].slice(-KEEP_MESSAGES);
  return tasks.update(id, { ...fields, thread });
}

// What the agent found on the web for this task (agent.js, research), kept in
// the task's own thread so it isn't lost in the agent's feed. It starts no
// reply: the owner wrote nothing.
function addAgentNote(id, text) {
  if (!tasks.get(id)) return null;
  return addMessage(id, 'agent', text);
}

// A summary of the thread so far (agent.js, tidy): what is known, decided and
// open. `through` is the time of the last message it covers.
function setSummary(id, text, through) {
  if (!tasks.get(id)) return null;
  return tasks.update(id, { summary: { text, at: new Date().toISOString(), through } });
}

// The thread as the prompt shows it: its summary, if any, then the last
// messages after it, oldest first.
function threadLines(task) {
  const s = task.summary;
  const after = s ? (task.thread || []).filter((m) => m.at > s.through) : task.thread || [];
  return [...(s ? [`[summary of the conversation up to ${s.through}]: ${s.text}`] : []), ...after.slice(-PROMPT_MESSAGES)
    .map((m) => `[${m.at}] ${m.from === 'owner' ? 'OWNER' : m.from === 'agent' ? 'YOU (web research by the assistant)' : 'YOU'}: ${m.text}`)];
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
  // `by: 'agent'` marks a task the agent made (agent.js). A run that had read
  // mail wrote its title and notes, so they aren't the owner's words until the
  // owner rewrites them; until then the review, which has WebSearch, leaves the
  // task out. Moving it to another status, or writing on it, doesn't mean the
  // owner checked the text, so the mark stays.
  if (create) {
    if (body.by === 'agent') fields.by = 'agent';
  } else if (fields.title !== undefined || fields.notes !== undefined) {
    fields.by = null;
  }
  const now = new Date().toISOString();
  if (fields.status === 'done') fields.done = now;
  else if (fields.status) fields.done = null;
  // `updated` also moves when a review writes a suggestion; `edited` is the owner's.
  fields.edited = now;
  return fields;
}

// What the review goes over: the open tasks that are the owner's own.
function openTasks() {
  return tasks.list().filter((t) => t.status !== 'done' && t.by !== 'agent');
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
    conversation: t.thread?.length ? threadLines(t) : undefined,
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
    'Some tasks have a conversation between you and the owner about them: take what the owner',
    'said there into account (what they did, what is blocking them, what they decided).',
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
    'Write every link in full, starting with https://, so the app can open it.',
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
      kind: 'task review',
      prompt: reviewPrompt(open, lastMessage()),
      tools: ['WebSearch'],
      allowedTools: ['WebSearch'],
      timeout: 300000,
    });
    const { message, suggestions } = parseReview(raw);
    const now = new Date().toISOString();
    for (const s of suggestions) {
      const task = tasks.get(s.id);
      if (task && task.status !== 'done' && !task.replying && s.text.trim() && s.text.trim() !== task.suggestion) {
        addMessage(task.id, 'claude', s.text.trim(), { suggestion: s.text.trim(), suggested: now });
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

function replyPrompt(task) {
  return [
    "You are the owner's personal assistant, working with them on one task from their task",
    'list. Below are the task and your conversation about it so far; the last message is the',
    "owner's, and you are answering it.",
    '',
    dateContext(),
    '',
    'Help them move the task forward: answer what they asked, take in what they told you',
    '(progress, blockers, decisions), and say what the next concrete step is. You may use',
    'WebSearch when current information would make the answer clearly better.',
    '',
    TASK_REPLY_ABILITIES,
    '',
    CALENDAR_RULES,
    '',
    'A browser: when the owner, in their last message, asks for something to be done on a website',
    '(fill in a form, book an appointment, look something up that takes clicking through a site),',
    'set "browser": true. A separate browser, empty and without their logins, then does it from their',
    'own words and stops before sending anything; they approve the filled form on a card. In "reply"',
    'say that the browser is on it and will report here; for a form, make sure the owner gave every',
    'detail it needs (ask first, with "browser": false, if not). Not for anything that needs signing',
    'in or paying.',
    '',
    'Reply with ONLY a JSON object, no code fence, in this shape:',
    '{"reply": "...", "suggestion": "...", "browser": false}',
    '- reply: your answer, as plain text (no markdown headers), as short as it can be.',
    '- suggestion: one or two sentences, the next step on this task as things stand now.',
    '  It is shown on the task in the list.',
    "Write in the owner's language (Hebrew unless they write in English).",
    'Write every link in full, starting with https://, so the app can open it.',
    '',
    '--- TASK ---',
    JSON.stringify({
      title: task.title,
      notes: task.notes || undefined,
      status: { todo: 'to do', doing: 'in progress', done: 'done' }[task.status],
      created: task.created,
    }),
    '--- CONVERSATION ---',
    ...threadLines(task),
    '--- END ---',
  ].join('\n');
}

function parseReply(raw) {
  try {
    const parsed = JSON.parse(raw.slice(raw.indexOf('{'), raw.lastIndexOf('}') + 1));
    const reply = String(parsed.reply || '').trim();
    if (reply) return { reply, suggestion: String(parsed.suggestion || '').trim(), browser: parsed.browser === true };
  } catch {}
  // Better the answer without an updated suggestion than no answer.
  return { reply: raw.trim(), suggestion: '' };
}

async function runReply(id) {
  try {
    const raw = await runClaude({
      kind: 'task reply',
      prompt: replyPrompt(tasks.get(id)),
      tools: ['WebSearch'],
      // The list and why: task-tools.js.
      allowedTools: TASK_REPLY_TOOLS,
      // The connectors only load with the config copy (see runClaude).
      calendar: true,
      timeout: 300000,
    });
    const { reply, suggestion, browser } = parseReply(raw);
    if (!tasks.get(id)) return;
    const now = new Date().toISOString();
    addMessage(id, 'claude', reply, { replying: false, ...(suggestion && { suggestion, suggested: now }) });
    // The browser job is built from the owner's words (task-browser.js), not from this reply.
    if (browser) {
      const out = require('./task-browser').start(id);
      if (out.error) addMessage(id, 'agent', `הדפדפן לא התחיל: ${out.error}`);
    }
    log.info(`task reply done id=${id}`, `chars=${reply.length}`);
  } catch (err) {
    log.error(`task reply id=${id} failed`, err);
    if (tasks.get(id)) tasks.update(id, { replying: false, replyError: 'Claude failed to answer' });
  }
}

// The owner writes on a task; Claude answers in the background (the phone
// polls the task until `replying` is false).
function postMessage(id, text) {
  const task = addMessage(id, 'owner', text, { replying: true, replyError: null });
  log.info(`task message id=${id}`, `text=${JSON.stringify(text)}`);
  runReply(id);
  return task;
}

module.exports = { tasks, reviews, taskFields, startReview, postMessage, addAgentNote, setSummary, parseReview, parseReply };
