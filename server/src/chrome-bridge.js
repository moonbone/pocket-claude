const { spawn } = require('child_process');

// Talks to the owner's Chrome (the Claude in Chrome extension) directly, with no
// model: `claude --claude-in-chrome-mcp` is the extension's MCP server, and this
// speaks to it over stdio. Used for what a person has to do on a page the
// browser run met (a "not a robot" check): the app shows the page, the owner
// taps, and the server sends those taps to that tab (human-check.js).
//
// A bridge is started for one piece of work and killed after it: the extension's
// socket serves one client, and a browser run (browser.js) needs it too, so
// nothing here holds it open.

const CLAUDE = process.env.PC_CLAUDE_BIN || '/opt/claude-code/bin/claude';
const STARTUP_MS = 15000;

// → { width, height } of a PNG or a JPEG, or null.
function imageSize(buf) {
  if (buf.length > 24 && buf.readUInt32BE(0) === 0x89504e47) return { width: buf.readUInt32BE(16), height: buf.readUInt32BE(20) };
  if (buf[0] === 0xff && buf[1] === 0xd8) {
    let i = 2;
    while (i + 9 < buf.length) {
      if (buf[i] !== 0xff) return null;
      const marker = buf[i + 1];
      if (marker >= 0xc0 && marker <= 0xcf && ![0xc4, 0xc8, 0xcc].includes(marker)) {
        return { height: buf.readUInt16BE(i + 5), width: buf.readUInt16BE(i + 7) };
      }
      i += 2 + buf.readUInt16BE(i + 2);
    }
  }
  return null;
}

// A bridge that stays open: → { call, close }. Each connection to the
// extension has its own tab group and sees only the tabs it made, so a tab
// that must stay usable (a human check) needs its connection kept.
async function openChrome({ timeout = 60000, tabGroup = null } = {}) {
  let close;
  let ready;
  const done = new Promise((resolve) => { close = resolve; });
  const opened = new Promise((resolve, reject) => { ready = { resolve, reject }; });
  withChrome((call) => {
    ready.resolve(call);
    return done;
  }, { timeout }).catch((err) => ready.reject(err));
  const call = await opened;
  return { call, close: () => close() };
}

// Runs `work(call)` with a bridge to Chrome; `call(tool, args)` →
// { text, images: [{ mimeType, buffer }], isError }.
// `tabGroup` ("chat:" and a lowercase UUID, see tabGroupKey): connections with
// the same key share one tab group, so a browser run's tab stays reachable
// after the run (browser.js passes it the same way).
async function withChrome(work, { timeout = 60000, tabGroup = null } = {}) {
  // No model is behind this bridge: the server makes every call, and its
  // callers keep the tab on one site (human-check.js checkTab). Without this
  // mode every new connection asks for the site again in a Chrome window on
  // the laptop, which nobody at the phone can answer. The owner's decision
  // (2026-12-23); the browser runs skip it too (browser.js, dontAsk).
  const child = spawn(CLAUDE, ['--claude-in-chrome-mcp'], {
    stdio: ['pipe', 'pipe', 'pipe'],
    env: { HOME: process.env.HOME, PATH: process.env.PATH, LANG: 'en_US.UTF-8', CLAUDE_CHROME_PERMISSION_MODE: 'skip_all_permission_checks', ...(tabGroup && { CLAUDE_CHROME_TAB_GROUP_KEY: tabGroup }) },
  });
  const waiting = new Map();
  let buffer = '';
  let counter = 0;
  let dead = null;
  child.on('error', (err) => { dead = err; });
  child.on('exit', () => { dead = dead || new Error('the Chrome bridge exited'); for (const w of waiting.values()) w.reject(dead); waiting.clear(); });
  child.stderr.on('data', () => {});
  child.stdout.on('data', (chunk) => {
    buffer += chunk;
    let i;
    while ((i = buffer.indexOf('\n')) >= 0) {
      const line = buffer.slice(0, i);
      buffer = buffer.slice(i + 1);
      let message;
      try {
        message = JSON.parse(line);
      } catch {
        continue;
      }
      const w = message.id !== undefined && waiting.get(message.id);
      if (!w) continue;
      waiting.delete(message.id);
      if (message.error) w.reject(new Error(message.error.message || 'MCP error'));
      else w.resolve(message.result);
    }
  });
  const rpc = (method, params, ms = timeout) => new Promise((resolve, reject) => {
    if (dead) return reject(dead);
    const id = ++counter;
    const timer = setTimeout(() => { waiting.delete(id); reject(new Error(`${method} timed out`)); }, ms);
    waiting.set(id, { resolve: (r) => { clearTimeout(timer); resolve(r); }, reject: (e) => { clearTimeout(timer); reject(e); } });
    child.stdin.write(`${JSON.stringify({ jsonrpc: '2.0', id, method, params })}\n`);
  });
  try {
    await rpc('initialize', { protocolVersion: '2024-11-05', capabilities: {}, clientInfo: { name: 'pocket-claude', version: '1' } }, STARTUP_MS);
    child.stdin.write(`${JSON.stringify({ jsonrpc: '2.0', method: 'notifications/initialized' })}\n`);
    const call = async (tool, args = {}) => {
      const result = await rpc('tools/call', { name: tool, arguments: args });
      const content = Array.isArray(result?.content) ? result.content : [];
      return {
        isError: result?.isError === true,
        text: content.filter((c) => c.type === 'text').map((c) => c.text).join('\n'),
        images: content.filter((c) => c.type === 'image' && c.data).map((c) => ({ mimeType: c.mimeType || 'image/png', buffer: Buffer.from(c.data, 'base64') })),
      };
    };
    return await work(call);
  } finally {
    child.kill();
  }
}

const tabGroupKey = () => `chat:${require('crypto').randomUUID().toLowerCase()}`;

module.exports = { withChrome, openChrome, imageSize, tabGroupKey };
