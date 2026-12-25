const { spawn } = require('child_process');
const { sandboxArgs } = require('./sandbox');
const { connectorHome, authEvents, AUTH_FAILED } = require('./claude');
const usage = require('./usage');
const log = require('./logger');

// A conversation with Claude that stays open: one `claude -p` in the same bwrap
// sandbox as runClaude(), but fed messages one at a time over stream-json, so
// after the first message there is no start-up, the connectors are already
// there, and Claude remembers what it read. The answer arrives as it's written.
//
// This is what the Claude Agent SDK does underneath: it starts this same
// program and speaks this same protocol. Doing it here keeps the sandbox and
// adds no dependency.
//
// A session holds a copy of this machine's Claude login (connectorHome), and
// refreshing a login makes every other copy useless. So a refresh made here is
// copied back after each turn, and once the login changed elsewhere the session
// is `stale` and must not get another turn.

const TURN_TIMEOUT = 300000;

// What the owner sees while Claude uses a tool instead of writing.
const ACTIVITY = [
  ['WebSearch', 'Searching the web'],
  ['mcp__claude_ai_Gmail__create_draft', 'Writing a draft'],
  ['mcp__claude_ai_Gmail__update_draft', 'Writing a draft'],
  ['mcp__claude_ai_Gmail__', 'Looking in your mail'],
  ['mcp__claude_ai_Google_Calendar__create_event', 'Adding to your calendar'],
  ['mcp__claude_ai_Google_Calendar__update_event', 'Changing your calendar'],
  ['mcp__claude_ai_Google_Calendar__', 'Looking in your calendar'],
  ['mcp__claude_ai_Google_', 'Working with your documents'],
  ['mcp__claude_ai_Dropbox__', 'Looking in Dropbox'],
];
const activityOf = (tool) => ACTIVITY.find(([prefix]) => tool.startsWith(prefix))?.[1] || 'Working';

class ChatSession {
  constructor({ kind, tools, allowedTools, model, effort, onClose = () => {} }) {
    this.home = connectorHome(allowedTools);
    this.kind = kind; // for the usage log
    this.cost = 0; // what the turns so far cost
    this.closed = false;
    this.turns = 0;
    this.lastUsed = Date.now();
    this.current = null; // the turn being answered
    this.stderr = '';
    this.child = spawn('bwrap', [
      ...sandboxArgs(this.home),
      'claude', '-p',
      '--input-format', 'stream-json', '--output-format', 'stream-json', '--verbose', '--include-partial-messages',
      '--model', model, '--effort', effort,
      '--tools', tools.join(','),
      '--allowedTools', ...allowedTools,
    ], { stdio: ['pipe', 'pipe', 'pipe'] });

    let rest = '';
    this.child.stdout.setEncoding('utf8').on('data', (chunk) => {
      const lines = (rest + chunk).split('\n');
      rest = lines.pop();
      for (const line of lines) {
        let msg;
        try { msg = JSON.parse(line); } catch { continue; }
        this.read(msg);
      }
    });
    this.child.stderr.setEncoding('utf8').on('data', (chunk) => { this.stderr = (this.stderr + chunk).slice(-2000); });
    this.child.stdin.on('error', () => {}); // it died; 'close' tells
    const gone = (why) => {
      if (this.gone) return;
      this.gone = true;
      this.closed = true;
      this.home.sync();
      this.home.remove();
      this.finish(new Error(`claude ended: ${why} stderr=${JSON.stringify(this.stderr.trim())}`));
      onClose(this);
    };
    this.child.on('error', (err) => gone(err.message));
    this.child.on('close', (code, signal) => gone(`exit=${code ?? signal}`));
  }

  get busy() {
    return this.current !== null;
  }

  get stale() {
    return this.closed || !this.home.current();
  }

  // Sends a message; resolves to the whole answer. `onText` gets the answer so
  // far each time it grows, `onActivity` what Claude is doing, or null.
  turn(text, { onText = () => {}, onActivity = () => {} } = {}) {
    if (this.closed || this.busy) return Promise.reject(new Error('the session cannot take a message now'));
    this.turns += 1;
    return new Promise((resolve, reject) => {
      this.current = { resolve, reject, onText, onActivity, text: '', lines: [], timer: setTimeout(() => {
        this.finish(new Error('claude took too long'));
        this.close();
      }, TURN_TIMEOUT) };
      this.child.stdin.write(`${JSON.stringify({ type: 'user', message: { role: 'user', content: [{ type: 'text', text }] } })}\n`);
    });
  }

  read(msg) {
    const turn = this.current;
    if (!turn || msg.parent_tool_use_id) return;
    if (msg.type === 'stream_event') {
      const { type, content_block: block, delta } = msg.event;
      if (type === 'content_block_start' && block.type === 'tool_use') turn.onActivity(activityOf(block.name));
      // Text after a tool call is a new block; keep it apart from the text before.
      if (type === 'content_block_start' && block.type === 'text' && turn.text) turn.text = `${turn.text.trimEnd()}\n\n`;
      if (type === 'content_block_delta' && delta.type === 'text_delta') {
        if (!turn.text.trim() || turn.text.endsWith('\n\n')) turn.onActivity(null);
        turn.text += delta.text;
        turn.onText(turn.text);
      }
    } else if (msg.type === 'assistant') {
      turn.lines.push(msg);
    } else if (msg.type === 'result') {
      this.home.sync();
      this.spent([...turn.lines, msg]);
      if (msg.is_error || msg.subtype !== 'success') {
        const why = String(msg.result ?? msg.subtype);
        if (AUTH_FAILED.test(why)) authEvents.emit('failed', why.slice(0, 200));
        this.finish(new Error(`claude failed: ${why.slice(0, 500)}`));
        this.close();
      } else {
        authEvents.emit('ok');
        this.finish(null, (turn.text.trim() || String(msg.result || '')).trim());
      }
    }
  }

  // One line in the usage log per answer. The cost in a result line is the whole
  // session's so far, so an answer's own is what it added.
  spent(lines) {
    const entry = usage.fromStream(lines, this.kind, true);
    if (!entry) return;
    const total = entry.costUsd;
    usage.record({ ...entry, costUsd: Math.max(0, total - this.cost) });
    this.cost = Math.max(this.cost, total);
  }

  finish(err, text) {
    const turn = this.current;
    if (!turn) return;
    this.current = null;
    this.lastUsed = Date.now();
    clearTimeout(turn.timer);
    if (err) turn.reject(err);
    else turn.resolve(text);
  }

  // Ends it now, in the middle of an answer too: the sandbox dies with it, so
  // nothing it was about to do still happens.
  close() {
    if (this.closed) return;
    this.closed = true;
    this.child.kill('SIGKILL');
  }
}

// The open sessions, one per key. A session is closed when it's been idle for a
// while, when a newer one needs its place, or when it's old, since a long
// conversation gets slower and costs more.
class SessionPool {
  constructor({ create, idleMs = 15 * 60000, maxAgeMs = 2 * 3600000, max = 2 }) {
    Object.assign(this, { create, idleMs, maxAgeMs, max });
    this.open = new Map();
    setInterval(() => this.sweep(), 60000).unref();
  }

  // The key's session, or a new one if it has none that can go on.
  get(key) {
    const existing = this.open.get(key);
    if (existing && (existing.busy || (!existing.stale && Date.now() - existing.born < this.maxAgeMs))) {
      existing.lastUsed = Date.now();
      return existing;
    }
    if (existing) this.close(key);
    // The least recently used go first; one that is answering is never cut.
    const idle = [...this.open].filter(([, s]) => !s.busy).sort(([, a], [, b]) => a.lastUsed - b.lastUsed);
    while (this.open.size >= this.max && idle.length) this.close(idle.shift()[0]);
    const session = this.create((ended) => { if (this.open.get(key) === ended) this.open.delete(key); });
    session.born = Date.now();
    this.open.set(key, session);
    log.info(`chat session opened key=${key}`, `open=${this.open.size}`);
    return session;
  }

  close(key) {
    const session = this.open.get(key);
    this.open.delete(key);
    session?.close();
  }

  sweep() {
    for (const [key, s] of this.open) if (!s.busy && Date.now() - s.lastUsed > this.idleMs) this.close(key);
  }
}

module.exports = { ChatSession, SessionPool };
