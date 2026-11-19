// The beta server: the agent, next to the stable server and behind it.
//
// It listens on loopback only. The stable server (main branch, the forwarded
// port) passes /pc/beta/api/* here after checking the bearer; this server
// checks it again, serves the agent, and passes every other route back to the
// stable server (PC_UPSTREAM). So the beta app is a whole app at the same
// address, and the stores and schedulers of tasks, inbox and meetings exist
// once, in the stable server. The agent reaches the task list through
// backend.js.
//
// The secrets are the stable server's own .env (PC_ENV_FILE), read in place so
// there is no second copy to keep in sync. The unit file sets PORT, PC_HOST and
// PC_UPSTREAM, and dotenv leaves alone what is already set.
require('dotenv').config({ path: process.env.PC_ENV_FILE || require('path').join(__dirname, '..', '.env') });
// The card and shipping details for purchases (purchases.js) live apart from
// the tokens, outside the repository, readable by the owner only.
require('dotenv').config({ path: process.env.PC_PURCHASE_ENV || require('path').join(require('os').homedir(), '.config', 'pocket-claude', 'purchase.env'), quiet: true });

const express = require('express');
const { createAuth } = require('./auth');
const { proxyTo } = require('./proxy');
const log = require('./logger');

const PORT = Number(process.env.PORT || 8798);
const HOST = process.env.PC_HOST || '127.0.0.1';
const TOKEN = process.env.POCKET_TOKEN || '';
const JWT_SECRET = process.env.JWT_SECRET || '';
const UPSTREAM = process.env.PC_UPSTREAM || '';

if (TOKEN.length < 32 || JWT_SECRET.length < 32 || JWT_SECRET === TOKEN) {
  console.error('The beta needs the stable server\'s POCKET_TOKEN and JWT_SECRET: set PC_ENV_FILE to its .env');
  process.exit(1);
}
if (!UPSTREAM) {
  console.error('Set PC_UPSTREAM to the stable server (http://127.0.0.1:8788). To run the agent as part of one server, start src/index.js instead');
  process.exit(1);
}
const auth = createAuth({ token: TOKEN, jwtSecret: JWT_SECRET });

const app = express();

app.use('/pc/api', (req, res, next) => {
  req.auth = auth.check(req);
  if (!req.auth) {
    log.error(`unauthorized ${req.method} ${req.originalUrl.split('?')[0]} from=${req.ip}`);
    return res.status(401).json({ error: 'unauthorized' });
  }
  next();
});

app.get('/pc/api/health', (req, res) => res.json({ ok: true, auth: req.auth, beta: true }));

app.use('/pc/api/agent', require('./agent-routes'));

// Spoken requests: the agent is the front door (voice.js).
app.use('/pc/api', require('./voice').router);

// Everything else is the stable server's. A JWT can't be minted this way: the
// request arrives there with a Via header (see proxy.js).
app.use('/pc/api', proxyTo(UPSTREAM));

require('./agent').start();
app.listen(PORT, HOST, () => log.info(`pocket-claude beta listening on ${HOST}:${PORT}, the rest goes to ${UPSTREAM}`));
