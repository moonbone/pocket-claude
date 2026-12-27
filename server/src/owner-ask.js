// A tiny MCP server (stdio) for a browser run (browser.js): one tool, ask_owner,
// that waits until the owner answers on their phone. The run stays alive while it
// waits, and so does its tab, which no later run could reach: a code the bank
// sent has to go into the very page that asked for it.
//
// It talks to the server through files in PC_ASK_DIR: it writes ask-<n>.json and
// waits for answer-<n>.json. A code is never in the answer: the server puts it
// with the run's secrets, and the run types a placeholder (tool-guard.js).

const fs = require('fs');
const path = require('path');

const DIR = process.env.PC_ASK_DIR;
const MAX_ASKS = 4;
const TOOL = {
  name: 'ask_owner',
  description: 'Ask the owner, on their phone, for a verification code or for an approval outside this page, and wait for the answer (it can take minutes). kind "code": a code was sent to them (SMS, email, app). kind "approval": they must approve something themselves, for example in their bank\'s app.',
  inputSchema: {
    type: 'object',
    properties: {
      kind: { type: 'string', enum: ['code', 'approval'] },
      message: { type: 'string', description: 'For the owner, in Hebrew, one or two sentences: who asks, and where the code was sent or what to approve, as the page says it.' },
    },
    required: ['kind', 'message'],
    additionalProperties: false,
  },
};

let asked = 0;
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const send = (msg) => process.stdout.write(`${JSON.stringify({ jsonrpc: '2.0', ...msg })}\n`);

async function ask({ kind, message } = {}) {
  if (!['code', 'approval'].includes(kind)) return 'kind is code or approval.';
  if (asked >= MAX_ASKS) return 'The owner was already asked too many times in this run. Do not ask again; stop and report.';
  const n = asked++;
  fs.writeFileSync(path.join(DIR, `ask-${n}.tmp`), JSON.stringify({ n, kind, message: String(message || '').slice(0, 400) }));
  fs.renameSync(path.join(DIR, `ask-${n}.tmp`), path.join(DIR, `ask-${n}.json`));
  // The server always answers, if only to say nobody did (browser.js).
  for (;;) {
    try {
      return JSON.parse(fs.readFileSync(path.join(DIR, `answer-${n}.json`), 'utf8')).text;
    } catch {
      await sleep(500);
    }
  }
}

let rest = '';
process.stdin.setEncoding('utf8').on('data', (chunk) => {
  const lines = (rest + chunk).split('\n');
  rest = lines.pop();
  for (const line of lines) {
    let msg;
    try { msg = JSON.parse(line); } catch { continue; }
    if (msg.id === undefined) continue;
    if (msg.method === 'initialize') send({ id: msg.id, result: { protocolVersion: msg.params?.protocolVersion || '2025-06-18', capabilities: { tools: {} }, serverInfo: { name: 'owner', version: '1.0.0' } } });
    else if (msg.method === 'tools/list') send({ id: msg.id, result: { tools: [TOOL] } });
    else if (msg.method === 'ping') send({ id: msg.id, result: {} });
    else if (msg.method === 'tools/call' && msg.params?.name === TOOL.name) {
      ask(msg.params.arguments).then((text) => send({ id: msg.id, result: { content: [{ type: 'text', text }] } }));
    } else send({ id: msg.id, error: { code: -32601, message: 'method not found' } });
  }
}).on('end', () => process.exit(0));
