const express = require('express');
const agent = require('./agent');
const agentActions = require('./agent-actions');
const log = require('./logger');

// The agent's API, mounted at /pc/api/agent after the auth check (index.js,
// beta.js). The routes and their answers are the contract in
// docs/agent-design.md.

const router = express.Router();
router.use(express.json());

router.get('/', (req, res) => {
  let since = null;
  if (req.query.since !== undefined) {
    since = Number(req.query.since);
    if (!Number.isInteger(since) || since < 0) return res.status(400).json({ error: 'since is a seq number' });
  }
  res.json(agent.status(since));
});

router.post('/messages', (req, res) => {
  const text = typeof req.body?.text === 'string' ? req.body.text.trim() : '';
  if (!text || text.length > 4000) return res.status(400).json({ error: 'text is 1 to 4000 characters' });
  res.status(201).json(agent.postMessage(text));
});

router.post('/runs', (req, res) => {
  const { run, error, code } = agent.runNow();
  if (error) return res.status(code).json({ error });
  res.status(202).json(run);
});

// Tidies memory and sums up the conversation now, instead of at the next tidy day.
router.post('/tidy', (req, res) => {
  const { run, error, code } = agent.tidyNow();
  if (error) return res.status(code).json({ error });
  res.status(202).json(run);
});

router.get('/runs/:id', (req, res) => {
  const run = agent.runs.get(req.params.id);
  if (!run) return res.status(404).json({ error: 'no such run' });
  res.json(agent.publicRun(run));
});

router.get('/actions/:id', (req, res) => {
  const action = agent.actions.get(req.params.id);
  if (!action) return res.status(404).json({ error: 'no such action' });
  res.json(agent.publicAction(action));
});

router.post('/actions/:id/approve', (req, res) => {
  const { action, error, code } = agentActions.approve(req.params.id, req.body);
  if (error) return res.status(code).json({ error });
  res.status(202).json(action);
});

router.post('/actions/:id/dismiss', (req, res) => {
  const { action, error, code } = agentActions.dismiss(req.params.id);
  if (error) return res.status(code).json({ error });
  res.json(action);
});

router.delete('/reminders/:id', (req, res) => {
  if (!agent.dismissReminder(req.params.id)) return res.status(404).json({ error: 'no such reminder' });
  res.status(204).end();
});

router.get('/purchases', (req, res) => {
  res.json(require('./purchases').history());
});

// A screenshot the browser took for a purchase (the cart before, the confirmation after).
router.get('/purchases/:id/shots/:name', (req, res) => {
  const file = require('./purchases').shotPath(req.params.id, req.params.name);
  if (!file) return res.status(404).json({ error: 'no such screenshot' });
  // Private: no cache on the way (CloudFront) may keep a copy and hand it to a
  // request without the token. sendFile's default is "public, max-age=0".
  res.set('Cache-Control', 'private, no-store');
  res.sendFile(file, { cacheControl: false });
});

// A screenshot of a page a task's browser filled or sent (task-browser.js).
router.get('/browser/:id/shots/:name', (req, res) => {
  const file = require('./task-browser').shotPath(req.params.id, req.params.name);
  if (!file) return res.status(404).json({ error: 'no such screenshot' });
  res.set('Cache-Control', 'private, no-store');
  res.sendFile(file, { cacheControl: false });
});

// Routines (agent-routines.js): the list, pausing, resuming, deleting, running now.
// Creating one is the planner's, on the owner's message, and waits for its card.
router.get('/routines', (req, res) => res.json({ routines: require('./agent-routines').list() }));

router.patch('/routines/:id', (req, res) => {
  const out = require('./agent-routines').setState(req.params.id, req.body?.state);
  if (out.error) return res.status(out.code || 500).json({ error: out.error });
  res.json(out);
});

router.delete('/routines/:id', (req, res) => {
  const out = require('./agent-routines').setState(req.params.id, 'deleted');
  if (out.error) return res.status(out.code || 500).json({ error: out.error });
  res.json({ ok: true });
});

router.post('/routines/:id/run', (req, res) => {
  const out = require('./agent-routines').runNow(req.params.id);
  if (out.error) return res.status(out.code || 500).json({ error: out.error });
  res.status(202).json(out);
});

// A person passing a "not a robot" check from the phone (purchases.js, human-check.js).
router.get('/purchases/:id/human/screen', async (req, res) => {
  const out = await require('./purchases').humanScreen(req.params.id);
  if (out.error) return res.status(out.code || 500).json({ error: out.error });
  res.set({ 'Cache-Control': 'private, no-store', 'Content-Type': out.image.mimeType, 'X-Shot-Width': String(out.width), 'X-Shot-Height': String(out.height) });
  res.send(out.image.buffer);
});

router.post('/purchases/:id/human/act', async (req, res) => {
  const out = await require('./purchases').humanAct(req.params.id, req.body || {});
  if (out.error) return res.status(out.code || 500).json({ error: out.error });
  res.json({ ok: true });
});

router.post('/purchases/:id/human/continue', (req, res) => {
  const out = require('./purchases').humanContinue(req.params.id);
  if (out.error) return res.status(out.code || 500).json({ error: out.error });
  res.status(202).json({ ok: true });
});

// The phone notified a reminder by place; this records it.
router.post('/reminders/:id/fired', (req, res) => {
  const { reminder, error, code } = agent.placeReminderFired(req.params.id);
  if (error) return res.status(code).json({ error });
  res.json(reminder);
});

router.put('/places', (req, res) => {
  const { places, error } = agent.setPlaces(req.body?.places);
  if (error) return res.status(400).json({ error });
  res.json({ places });
});

// The phone's record of geofence events (fence ids and times, never where),
// logged here so a reminder that didn't ring can be traced.
router.post('/places/events', (req, res) => {
  const lines = Array.isArray(req.body?.lines) ? req.body.lines.filter((l) => typeof l === 'string').slice(0, 100) : [];
  for (const l of lines) log.info('agent place event', JSON.stringify(l.slice(0, 300)));
  res.status(204).end();
});

router.post('/departures', (req, res) => {
  const { run, error, code } = agent.departed(req.body?.placeId);
  if (error) return res.status(code).json({ error });
  res.status(run ? 202 : 200).json({ run });
});

router.delete('/memory/:id', (req, res) => {
  if (!agent.deleteMemory(req.params.id)) return res.status(404).json({ error: 'no such memory entry' });
  res.status(204).end();
});

router.patch('/settings', (req, res) => {
  if (typeof req.body?.enabled !== 'boolean') return res.status(400).json({ error: 'enabled is true or false' });
  res.json(agent.setEnabled(req.body.enabled));
});

// A body that isn't JSON, or too big: answered as JSON like every other error.
router.use((err, req, res, next) => {
  if (res.headersSent) return next(err);
  res.status(err.status && err.status < 500 ? err.status : 500).json({ error: err.status && err.status < 500 ? 'the body must be JSON' : 'server error' });
});

module.exports = router;
