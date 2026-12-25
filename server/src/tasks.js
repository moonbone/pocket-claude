const { EventEmitter } = require('events');
const { runClaude, dateContext, CALENDAR_RULES } = require('./claude');
const { TASK_REPLY_TOOLS, TASK_REPLY_ABILITIES } = require('./task-tools');
const { Store } = require('./jobs');
const { ChatSession, SessionPool } = require('./chat-session');
const claudeSettings = require('./claude-settings');
const log = require('./logger');

// The owner's task list, edited from the phone. Every hour (08:00–21:00, the
// phone decides) the phone asks for a review: claude reads the open tasks and
// writes a suggestion per task plus, when it has something worth saying, a
// short message the phone shows as a notification.
//
// Each task also has a thread: Claude's suggestions and the owner's replies.
// When the owner writes on a task, Claude answers on it, so the two keep
// working the task forward; the hourly review reads the thread too. That
// conversation is a session that stays open between messages, and the phone
// sees the answer as it's written (watchTask).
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

// --- The conversation on a task ---

// Medium effort by default: here a quick answer matters more than the last bit
// of thought, and the owner is there to ask again.
const chats = new SessionPool({
  create: (onClose) => new ChatSession({
    tools: ['WebSearch'],
    // The list and why: task-tools.js.
    allowedTools: TASK_REPLY_TOOLS,
    kind: 'task reply',
    // The model chosen in the app for replies in a task (claude-settings.js).
    model: claudeSettings.current('task reply').model,
    effort: process.env.PC_CHAT_EFFORT || 'medium',
    onClose,
  }),
});
// What is being written right now, by task id: { text, activity }. Only in
// memory; the whole answer goes into the thread when it's done.
const live = new Map();
const liveChanges = new EventEmitter().setMaxListeners(0);

// Claude ends its answer with the task's next step, for the task's card, and a
// line that starts the browser (task-browser.js) when the owner asked for one.
// The owner never sees the tags, nor the beginning of one while it's written.
const HIDDEN_TAGS = ['<next>', '<browser>'];
const hiddenFrom = (raw) => Math.min(...HIDDEN_TAGS.map((t) => raw.indexOf(t)).filter((at) => at >= 0), raw.length);
const tagText = (raw, tag) => (raw.includes(`<${tag}>`) ? raw.split(`<${tag}>`)[1].split(`</${tag}>`)[0].trim() : '');
function splitReply(raw) {
  return { reply: raw.slice(0, hiddenFrom(raw)).trim(), suggestion: tagText(raw, 'next'), browser: tagText(raw, 'browser') === 'start' };
}
function visible(raw) {
  const at = hiddenFrom(raw);
  if (at < raw.length) return raw.slice(0, at).trimEnd();
  for (const tag of HIDDEN_TAGS) {
    for (let n = tag.length - 1; n > 0; n--) if (raw.endsWith(tag.slice(0, n))) return raw.slice(0, -n).trimEnd();
  }
  return raw;
}

const taskFacts = (task) => JSON.stringify({
  title: task.title,
  notes: task.notes || undefined,
  status: { todo: 'to do', doing: 'in progress', done: 'done' }[task.status],
  created: task.created,
});

// The first message of a session: the rules, the task and the conversation so far.
function openingPrompt(task) {
  return [
    "You are the owner's personal assistant, in a chat with them about one task from their",
    'task list. Below are the task and your conversation about it so far; the last message is',
    "the owner's, and you are answering it. Their next messages will follow in this session.",
    '',
    dateContext(),
    '',
    'Help them move the task forward: answer what they asked, take in what they told you',
    '(progress, blockers, decisions), and say what the next concrete step is when there is one.',
    'You may use WebSearch when current information would make the answer clearly better.',
    '',
    'Write as in a chat: straight to the answer, as short as it can be, plain text with no',
    "markdown. Don't announce what you are about to look up; just do it, then answer.",
    "Write in the owner's language (Hebrew unless they write in English).",
    'Write every link in full, starting with https://, so the app can open it.',
    'End every answer with one line, which the owner does not see in the chat:',
    '<next>the next step on this task as things stand now, in one or two sentences</next>',
    '',
    TASK_REPLY_ABILITIES,
    '',
    CALENDAR_RULES,
    '',
    'A browser: when the owner, in their last message, asks for something to be done on a website',
    '(fill in a form, book an appointment, look something up that takes clicking through a site),',
    'a separate browser, empty and without their logins, can do it from this task and conversation.',
    'It stops before sending anything; they approve the filled form on a card. To start it, say in',
    'your answer that the browser is on it and will report here, and add one more line after <next>:',
    '<browser>start</browser>',
    'For a form, make sure the owner gave every detail it needs (ask first, without that line, if',
    'not). Not for anything that needs signing in or paying.',
    '',
    '--- TASK ---',
    taskFacts(task),
    '--- CONVERSATION ---',
    ...threadLines(task),
    '--- END ---',
  ].join('\n');
}

// Later messages: the owner's words, and what changed on the task meanwhile
// (an edit, a suggestion from the hourly review, the assistant's research).
function followUpPrompt(task, seen) {
  const thread = task.thread || [];
  const between = thread.slice(0, -1).filter((m) => m.at > seen.asked && m.at !== seen.answered);
  return [
    dateContext(),
    ...(taskFacts(task) !== seen.facts ? ['The task was changed since your last answer. It is now:', taskFacts(task)] : []),
    ...(between.length ? ['Added to the conversation since your last answer:', ...threadLines({ thread: between })] : []),
    'The owner writes:',
    thread.at(-1).text,
  ].join('\n');
}

async function runReply(id) {
  const now = { text: '', activity: null, stopped: false };
  live.set(id, now);
  const show = () => liveChanges.emit(id, now);
  const started = Date.now();
  let firstText = null;
  try {
    const session = chats.get(id);
    const warm = session.turns > 0;
    const task = tasks.get(id);
    // As they are now: the task may change while Claude is answering.
    const facts = taskFacts(task);
    const asked = task.thread.at(-1).at;
    const answer = session.turn(warm ? followUpPrompt(task, session.seen) : openingPrompt(task), {
      onText: (raw) => {
        if (now.stopped) return;
        firstText ??= Date.now() - started;
        now.text = visible(raw);
        show();
      },
      onActivity: (activity) => { now.activity = activity; show(); },
    });
    const { reply, suggestion, browser } = splitReply(await answer);
    if (!tasks.get(id)) return;
    if (!reply) throw new Error('claude answered nothing');
    live.delete(id);
    const at = new Date().toISOString();
    const updated = addMessage(id, 'claude', reply, { replying: false, ...(suggestion && { suggestion, suggested: at }) });
    session.seen = { asked, answered: updated.thread.at(-1).at, facts };
    if (browser) {
      const out = require('./task-browser').start(id);
      if (out.error) addMessage(id, 'agent', `הדפדפן לא התחיל: ${out.error}`);
    }
    log.info(`task reply done id=${id}`, `chars=${reply.length}`, `warm=${warm}`, `first=${firstText}ms`, `all=${Date.now() - started}ms`);
  } catch (err) {
    live.delete(id);
    if (!tasks.get(id)) return;
    // What was already written stays, so nothing the owner read disappears.
    const text = now.text.trim();
    const fields = { replying: false, replyError: now.stopped ? null : 'Claude failed to answer' };
    if (text) addMessage(id, 'claude', `${text} …`, fields);
    else tasks.update(id, fields);
    if (now.stopped) log.info(`task reply stopped id=${id}`);
    else log.error(`task reply id=${id} failed`, err);
  }
}

// The owner writes on a task; Claude answers in the background (`replying` is
// true until then).
function postMessage(id, text) {
  const task = addMessage(id, 'owner', text, { replying: true, replyError: null });
  log.info(`task message id=${id}`, `text=${JSON.stringify(text)}`);
  runReply(id);
  return task;
}

// The owner stops the answer. The session ends with it; the next message opens
// a new one, which reads the conversation from the thread.
function stopReply(id) {
  const now = live.get(id);
  if (!now) return false;
  now.stopped = true;
  chats.close(id);
  return true;
}

// The owner opened the task: start its session now, so it's ready by the time
// they've written something. Nothing is sent to Claude until they do.
function warmUp(id) {
  try {
    chats.get(id);
  } catch (err) {
    log.error(`chat session for task ${id} did not open`, err);
  }
}

function forget(id) {
  if (live.has(id)) live.get(id).stopped = true;
  chats.close(id);
  tasks.remove(id);
}

// Follows a task for the phone. `send` gets { type: 'task', task } now and on
// every change (task null: deleted), and while Claude is answering
// { type: 'text', from, text }: the answer from character `from` on, and
// { type: 'activity', activity }. Returns a function that ends it.
function watchTask(id, send) {
  let sent = '';
  let activity = null;
  let timer = null;
  function flush() {
    timer = null;
    const now = live.get(id);
    if (!now) return;
    if (now.activity !== activity) send({ type: 'activity', activity: (activity = now.activity) });
    if (now.text === sent) return;
    let from = 0;
    while (from < sent.length && sent[from] === now.text[from]) from++;
    send({ type: 'text', from, text: now.text.slice(from) });
    sent = now.text;
  }
  // A few times a second is smooth enough, and far fewer messages than words.
  const onLive = () => { timer ??= setTimeout(flush, 80); };
  const onTask = (task) => {
    if (!live.has(id)) { sent = ''; activity = null; }
    send({ type: 'task', task });
  };
  tasks.changes.on(id, onTask);
  liveChanges.on(id, onLive);
  onTask(tasks.get(id));
  flush();
  return () => {
    clearTimeout(timer);
    tasks.changes.off(id, onTask);
    liveChanges.off(id, onLive);
  };
}

module.exports = { tasks, reviews, taskFields, startReview, postMessage, stopReply, warmUp, forget, watchTask, addAgentNote, setSummary, parseReview, splitReply, visible };
