require('dotenv').config({ path: require('path').join(__dirname, '..', '.env') });
// The card and shipping details for purchases (purchases.js) live apart from
// the tokens, outside the repository, readable by the owner only.
require('dotenv').config({ path: process.env.PC_PURCHASE_ENV || require('path').join(require('os').homedir(), '.config', 'pocket-claude', 'purchase.env'), quiet: true });

const crypto = require('crypto');
const fs = require('fs');
const path = require('path');
const express = require('express');
const { assist } = require('./assistant');
const { addScreen, takeScreen } = require('./screens');
const { Store } = require('./jobs');
const { tasks, reviews, taskFields, startReview, postMessage, stopReply, warmUp, forget, watchTask } = require('./tasks');
const inbox = require('./inbox');
const keep = require('./keep');
const { createAuth, fromLan } = require('./auth');
const { proxyTo } = require('./proxy');
const { meetings, createMeeting, resume, publicMeeting, transcribeShort, AUDIO_DIR } = require('./meetings');
const log = require('./logger');

const PORT = Number(process.env.PORT || 8788);
const HOST = process.env.PC_HOST || '0.0.0.0';
const TOKEN = process.env.POCKET_TOKEN || '';

// The server is reachable from the internet through CloudFront and can drive
// claude with the owner's calendar, so it never runs without a real secret.
if (TOKEN.length < 32) {
  console.error('Set POCKET_TOKEN in .env to a random string of at least 32 characters (openssl rand -hex 32)');
  process.exit(1);
}
// Signs the day-long JWTs (see auth.js). Separate from POCKET_TOKEN, so a
// leaked token can't be used to forge them.
const JWT_SECRET = process.env.JWT_SECRET || '';
if (JWT_SECRET.length < 32 || JWT_SECRET === TOKEN) {
  console.error('Set JWT_SECRET in .env to a random string of at least 32 characters, different from POCKET_TOKEN (openssl rand -hex 32)');
  process.exit(1);
}
const auth = createAuth({ token: TOKEN, jwtSecret: JWT_SECRET });
// The beta server, when one runs (server/src/beta.js on its branch): it listens
// on loopback only and is reached through this server, under /pc/beta/api.
const BETA_URL = process.env.PC_BETA_URL || 'http://127.0.0.1:8798';

const commands = new Store('commands');
for (const cmd of commands.list()) {
  if (cmd.status === 'running') commands.update(cmd.id, { status: 'error', error: 'interrupted by a server restart' });
}

const app = express();

// POCKET_TOKEN or a valid JWT.
function authorize(req, res, next) {
  req.auth = auth.check(req);
  if (!req.auth) {
    log.error(`unauthorized ${req.method} ${req.originalUrl.split('?')[0]} from=${req.ip}`);
    return res.status(401).json({ error: 'unauthorized' });
  }
  next();
}
app.use('/pc/api', authorize);

// Same address, same auth: the beta shares this server's secrets and checks
// the bearer again itself. JWTs are still minted only here (see proxy.js).
app.use('/pc/beta/api', authorize, proxyTo(BETA_URL));

// Which Claude model and effort every run uses (claude-settings.js).
app.get('/pc/api/settings/claude', (req, res) => res.json(require('./claude-settings').view()));
app.patch('/pc/api/settings/claude', express.json(), (req, res) => {
  const out = require('./claude-settings').update(req.body || {});
  if (out.error) return res.status(400).json(out);
  log.info('claude settings', `effort=${out.effort}`, out.kinds.filter((k) => k.model).map((k) => `${k.kind}=${k.model}`).join(' ') || 'all recommended');
  res.json(out);
});

// What the Claude runs used (usage.js), for the app's Usage screen.
app.get('/pc/api/usage', (req, res) => {
  const days = Math.min(30, Math.max(1, Number.parseInt(req.query.days, 10) || 7));
  res.json(require('./usage').summary(days));
});

app.get('/pc/api/health', (req, res) => res.json({ ok: true, auth: req.auth }));

// The agent (agent.js); its routes check nothing more than the auth above.
app.use('/pc/api/agent', require('./agent-routes'));

// Spoken requests go to the agent first, which hands what the quick helper
// does best to assist() here (voice.js). A request with the shared screen, or
// a meeting action item, falls through to the routes below as before.
const voice = require('./voice');
voice.useLocalQuick((text, lang) => assist({ text, lang, source: 'voice' }));
app.use('/pc/api', voice.router);

// A JWT good for a day. Only with POCKET_TOKEN itself (not a JWT, so one can't
// renew itself), and only from the home LAN, never through CloudFront.
app.post('/pc/api/auth/token', (req, res) => {
  if (req.auth !== 'token') return res.status(403).json({ error: 'minting a JWT needs POCKET_TOKEN' });
  if (!fromLan(req)) {
    log.error(`JWT mint refused off the LAN from=${req.socket.remoteAddress}`);
    return res.status(403).json({ error: 'JWTs can only be minted on the home network' });
  }
  const { jwt, expires } = auth.mint();
  log.info(`JWT minted from=${req.socket.remoteAddress}`, `expires=${new Date(expires * 1000).toISOString()}`);
  res.status(201).json({ jwt, expires });
});

// `transcribe` (spoken requests) resolves to the text first; until then the
// command is running with an empty text.
function startCommand({ text, transcribe, lang, source, meeting, screen, onDone }) {
  const cmd = commands.create({ text: text || '', lang, source, status: 'running', ...(screen && { screen: screen.app || 'unknown' }) });
  log.info(`command id=${cmd.id}`, `source=${source}`, `text=${JSON.stringify(text || '(audio)')}`);
  let transcribed = !transcribe;
  (transcribe ? transcribe() : Promise.resolve(text))
    .then((heard) => {
      transcribed = true;
      if (!transcribe) return assist({ text, lang, source, meeting, screen });
      commands.update(cmd.id, { text: heard });
      log.info(`command heard id=${cmd.id}`, `text=${JSON.stringify(heard)}`);
      return heard ? assist({ text: heard, lang, source, meeting, screen }) : null;
    })
    .then((result) => {
      if (!result) {
        commands.update(cmd.id, { status: 'error', error: "Didn't catch that" });
        return onDone?.(null);
      }
      commands.update(cmd.id, { status: 'done', ...result });
      log.info(`command done id=${cmd.id}`, `reply=${JSON.stringify(result.reply)}`);
      onDone?.(null);
    })
    .catch((err) => {
      log.error(`command failed id=${cmd.id}`, err);
      const error = transcribed ? 'Claude failed to handle the request' : 'Transcription failed';
      commands.update(cmd.id, { status: 'error', error });
      onDone?.(err);
    });
  return cmd;
}

app.post('/pc/api/commands', express.json(), (req, res) => {
  const text = typeof req.body?.text === 'string' ? req.body.text.trim() : '';
  if (!text) return res.status(400).json({ error: 'text is required' });
  const cmd = startCommand({ text: text.slice(0, 4000), lang: req.body.lang, source: 'voice', screen: takeScreen(req.body.screen) });
  res.status(202).json(cmd);
});

// The screen the owner shared with the Screen chip: {app, text, image (base64 JPEG)}.
// The reply is an id that one following /commands or /voice request can use.
app.post('/pc/api/screens', express.json({ limit: '8mb' }), (req, res) => {
  res.status(201).json({ id: addScreen(req.body || {}) });
});

app.get('/pc/api/commands/:id', (req, res) => {
  const cmd = commands.get(req.params.id);
  if (!cmd) return res.status(404).json({ error: 'no such command' });
  res.json(cmd);
});

const AUDIO_TYPES = { 'audio/mp4': '.m4a', 'audio/m4a': '.m4a', 'audio/aac': '.aac', 'audio/ogg': '.ogg', 'audio/mpeg': '.mp3', 'audio/wav': '.wav' };

// The body is the raw audio file (no multipart), streamed straight to disk.
app.post('/pc/api/meetings', async (req, res) => {
  const ext = AUDIO_TYPES[(req.get('content-type') || '').split(';')[0].trim()];
  if (!ext) return res.status(415).json({ error: `send audio as one of ${Object.keys(AUDIO_TYPES).join(', ')}` });
  try {
    const meeting = await createMeeting({
      stream: req,
      ext,
      title: String(req.query.title || '').slice(0, 200),
      lang: req.query.lang,
      recorded: req.query.recorded,
    });
    res.status(201).json(publicMeeting(meeting, false));
  } catch (err) {
    log.error('meeting upload failed', err);
    res.status(500).json({ error: 'upload failed' });
  }
});

// A spoken request as raw audio (a few seconds of WAV from the phone), for
// languages the phone can't recognize itself. Transcribed by Whisper, then
// handled like a typed command; the phone polls /commands/:id as usual.
app.post('/pc/api/voice', express.raw({ type: Object.keys(AUDIO_TYPES), limit: '10mb' }), (req, res) => {
  const ext = AUDIO_TYPES[(req.get('content-type') || '').split(';')[0].trim()];
  if (!ext || !Buffer.isBuffer(req.body) || !req.body.length) {
    return res.status(415).json({ error: `send audio as one of ${Object.keys(AUDIO_TYPES).join(', ')}` });
  }
  const lang = String(req.query.lang || 'he');
  const audioPath = path.join(AUDIO_DIR, `voice-${crypto.randomBytes(8).toString('hex')}${ext}`);
  fs.writeFileSync(audioPath, req.body);
  const transcribe = () => transcribeShort(audioPath, lang).finally(() => fs.rmSync(audioPath, { force: true }));
  res.status(202).json(startCommand({ transcribe, lang, source: 'voice', screen: takeScreen(req.query.screen) }));
});

// Speech to text only, for dictating into the assistant's message box: our own
// transcriber, a quiet recording raised first (voice.js). → { text }.
app.post('/pc/api/transcribe', express.raw({ type: Object.keys(AUDIO_TYPES), limit: '10mb' }), async (req, res) => {
  const ext = AUDIO_TYPES[(req.get('content-type') || '').split(';')[0].trim()];
  if (!ext || !Buffer.isBuffer(req.body) || !req.body.length) {
    return res.status(415).json({ error: `send audio as one of ${Object.keys(AUDIO_TYPES).join(', ')}` });
  }
  const { wavLevel, amplify } = require('./voice');
  const level = ext === '.wav' ? wavLevel(req.body) : null;
  if (level && level.peak > -60 && level.peak < -12) amplify(req.body, level.dataStart, level.dataEnd, Math.min(-6 - level.peak, 30));
  const audioPath = path.join(AUDIO_DIR, `dictate-${crypto.randomBytes(8).toString('hex')}${ext}`);
  fs.writeFileSync(audioPath, req.body);
  try {
    const text = await transcribeShort(audioPath, String(req.query.lang || 'he'));
    log.info('dictation', `chars=${text.length}`, level ? `peak=${level.peak}dBFS` : '');
    res.json({ text });
  } catch (err) {
    log.error('dictation failed', err);
    res.status(502).json({ error: 'transcription failed' });
  } finally {
    fs.rmSync(audioPath, { force: true });
  }
});

app.get('/pc/api/meetings', (req, res) => {
  res.json(meetings.list().map((m) => publicMeeting(m, false)));
});

app.get('/pc/api/meetings/:id', (req, res) => {
  const meeting = meetings.get(req.params.id);
  if (!meeting) return res.status(404).json({ error: 'no such meeting' });
  res.json(publicMeeting(meeting, true));
});

app.delete('/pc/api/meetings/:id', (req, res) => {
  const meeting = meetings.get(req.params.id);
  if (!meeting) return res.status(404).json({ error: 'no such meeting' });
  if (meeting.audioPath) fs.rmSync(meeting.audioPath, { force: true });
  meetings.remove(meeting.id);
  res.status(204).end();
});

// "Do it" on one action item. Runs the item's exact text, which the owner has
// read on screen, as a request — never automatically, and never with handoff.
app.post('/pc/api/meetings/:id/actions/:n', (req, res) => {
  const meeting = meetings.get(req.params.id);
  const n = Number(req.params.n);
  const item = meeting?.actionItems?.[n];
  if (!item) return res.status(404).json({ error: 'no such action item' });
  if (item.state === 'running') return res.status(409).json({ error: 'already running' });

  const setItem = (fields) => {
    const items = meetings.get(meeting.id).actionItems.slice();
    items[n] = { ...items[n], ...fields };
    meetings.update(meeting.id, { actionItems: items });
  };
  const cmd = startCommand({
    text: item.text,
    lang: meeting.lang,
    source: 'action',
    meeting: { title: meeting.title, recorded: meeting.recorded },
    onDone: (err) => setItem({ state: err ? 'error' : 'done' }),
  });
  setItem({ state: 'running', commandId: cmd.id });
  res.status(202).json(cmd);
});

// The agent's research on a task, into its thread (backend.js, for a beta
// server that reaches the tasks over HTTP).
app.post('/pc/api/tasks/:id/agent-notes', express.json(), (req, res) => {
  const text = typeof req.body?.text === 'string' ? req.body.text.trim().slice(0, 4000) : '';
  if (!text) return res.status(400).json({ error: 'text is required' });
  const task = require('./tasks').addAgentNote(req.params.id, text);
  if (!task) return res.status(404).json({ error: 'no such task' });
  res.status(201).json(task);
});

app.get('/pc/api/tasks', (req, res) => {
  res.json(tasks.list());
});

app.post('/pc/api/tasks', express.json(), (req, res) => {
  const fields = taskFields(req.body || {}, { create: true });
  if (!fields) return res.status(400).json({ error: 'a title is required; status is todo, doing or done' });
  res.status(201).json(tasks.create(fields));
});

app.get('/pc/api/tasks/:id', (req, res) => {
  const task = tasks.get(req.params.id);
  if (!task) return res.status(404).json({ error: 'no such task' });
  res.json(task);
});

// A message from the owner on a task; Claude's answer lands in the task's thread.
app.post('/pc/api/tasks/:id/messages', express.json(), (req, res) => {
  const task = tasks.get(req.params.id);
  if (!task) return res.status(404).json({ error: 'no such task' });
  const text = typeof req.body?.text === 'string' ? req.body.text.trim() : '';
  if (!text) return res.status(400).json({ error: 'text is required' });
  if (task.replying) return res.status(409).json({ error: 'Claude is still answering' });
  res.status(202).json(postMessage(task.id, text.slice(0, 4000)));
});

// The owner opened the conversation: get Claude ready for a message.
app.post('/pc/api/tasks/:id/open', (req, res) => {
  if (!tasks.get(req.params.id)) return res.status(404).json({ error: 'no such task' });
  warmUp(req.params.id);
  res.status(204).end();
});

app.post('/pc/api/tasks/:id/stop', (req, res) => {
  if (!stopReply(req.params.id)) return res.status(409).json({ error: 'Claude is not answering' });
  res.status(202).end();
});

// The task as it changes, and Claude's answer as it's written: server-sent
// events, each one JSON (watchTask). A comment every 10 seconds keeps the
// connection open through CloudFront, which gives up after 30 of silence. A
// phone that can't keep it open polls GET /tasks/:id, as before.
app.get('/pc/api/tasks/:id/stream', (req, res) => {
  if (!tasks.get(req.params.id)) return res.status(404).json({ error: 'no such task' });
  res.set({ 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-store, no-transform', 'X-Accel-Buffering': 'no' });
  res.flushHeaders();
  const stop = watchTask(req.params.id, (event) => {
    res.write(`data: ${JSON.stringify(event)}\n\n`);
    if (event.type === 'task' && !event.task) res.end();
  });
  const ping = setInterval(() => res.write(':\n\n'), 10000);
  res.on('close', () => { clearInterval(ping); stop(); });
});

app.patch('/pc/api/tasks/:id', express.json(), (req, res) => {
  if (!tasks.get(req.params.id)) return res.status(404).json({ error: 'no such task' });
  const fields = taskFields(req.body || {});
  if (!fields) return res.status(400).json({ error: 'title must not be empty; status is todo, doing or done' });
  res.json(tasks.update(req.params.id, fields));
});

app.delete('/pc/api/tasks/:id', (req, res) => {
  if (!tasks.get(req.params.id)) return res.status(404).json({ error: 'no such task' });
  forget(req.params.id);
  res.status(204).end();
});

// Claude goes over the open tasks; the phone polls /tasks/reviews/:id.
app.post('/pc/api/tasks/reviews', (req, res) => {
  res.status(202).json(startReview());
});

app.get('/pc/api/tasks/reviews/:id', (req, res) => {
  const review = reviews.get(req.params.id);
  if (!review) return res.status(404).json({ error: 'no such review' });
  res.json(review);
});

// Claude goes over the Gmail inbox and proposes tasks; the phone polls
// /inbox/scans/:id. Without ?force, the scan already made for this 08:00 or
// 18:00 slot is returned instead of a new one.
app.post('/pc/api/inbox/scans', (req, res) => {
  // ?force=1&since=<ISO time>: go over again from then (at most 30 days back).
  const since = req.query.since ? new Date(String(req.query.since)) : null;
  const from = since && !Number.isNaN(since.getTime()) && Date.now() - since.getTime() < 30 * 86400000 ? since : null;
  res.status(202).json(inbox.startScan({ force: req.query.force === '1', from }));
});

app.get('/pc/api/inbox/scans/:id', (req, res) => {
  const scan = inbox.scans.get(req.params.id);
  if (!scan) return res.status(404).json({ error: 'no such scan' });
  res.json(scan);
});

app.get('/pc/api/inbox/proposals', (req, res) => {
  res.json(inbox.pending());
});

// The owner's choice on a proposal: add it to the tasks, or dismiss it. The
// agent adds with ?by=agent, which marks the task as not the owner's own.
app.post('/pc/api/inbox/proposals/:id/:choice', (req, res) => {
  const state = { add: 'added', dismiss: 'dismissed' }[req.params.choice];
  if (!state) return res.status(404).json({ error: 'the choice is add or dismiss' });
  const result = inbox.decide(req.params.id, state, req.query.by === 'agent' ? 'agent' : undefined);
  if (!result) return res.status(404).json({ error: 'no such open proposal' });
  res.json(result);
});

// A photo of a handwritten list, as the raw image body. Claude reads it into
// items; the phone polls /keep/lists/:id until it's ready, shows the items,
// and only an approve adds them to the Keep note (see keep.js).
app.post('/pc/api/keep/lists', express.raw({ type: ['image/*'], limit: '12mb' }), (req, res) => {
  if (!Buffer.isBuffer(req.body) || !req.body.length) return res.status(415).json({ error: 'send the photo as the request body' });
  const type = (req.get('content-type') || '').split(';')[0].trim();
  const { list, error, code } = keep.createList({ buffer: req.body, type, note: req.query.note ? String(req.query.note) : null });
  if (error) return res.status(code).json({ error });
  res.status(202).json(list);
});

app.get('/pc/api/keep/notes', (req, res) => res.json(keep.NOTES));

app.get('/pc/api/keep/lists/:id', (req, res) => {
  const list = keep.lists.get(req.params.id);
  if (!list) return res.status(404).json({ error: 'no such list' });
  res.json(list);
});

// Body: {skip: [indexes of items to leave out], edits: {index: corrected text}}.
// Nothing else is read from it.
app.post('/pc/api/keep/lists/:id/approve', express.json(), (req, res) => {
  const { list, error, code } = keep.approve(req.params.id, req.body || {});
  if (error) return res.status(code).json({ error });
  res.status(202).json(list);
});

app.post('/pc/api/keep/lists/:id/dismiss', (req, res) => {
  const { list, error, code } = keep.dismiss(req.params.id);
  if (error) return res.status(code).json({ error });
  res.json(list);
});

resume();
inbox.scheduleScans();
require('./agent').start();
app.listen(PORT, HOST, () => log.info(`pocket-claude listening on ${HOST}:${PORT}`));
