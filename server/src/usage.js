const fs = require('fs');
const path = require('path');
const { DATA_DIR } = require('./jobs');
const log = require('./logger');

// What each Claude run used, one JSON line per run in data/usage/<YYYY-MM>.jsonl,
// for the app's Usage screen: which part of the server ran it (kind), the model,
// tokens in and out, cache, the context of its largest turn, the cost Claude
// Code estimates (API prices: a measure of weight on a subscription, not a
// bill), and how long it took.

const DIR = path.join(DATA_DIR, 'usage');

function record(entry) {
  try {
    fs.mkdirSync(DIR, { recursive: true });
    const at = new Date();
    fs.appendFileSync(path.join(DIR, `${at.toISOString().slice(0, 7)}.jsonl`), `${JSON.stringify({ at: at.toISOString(), ...entry })}\n`);
  } catch (err) {
    log.error('usage not recorded', err);
  }
}

// From claude's stream-json output: the result line and every assistant
// message's own usage (one per turn). → { usage fields } or null.
function fromStream(lines, kind, ok) {
  const result = lines.find((m) => m?.type === 'result');
  const turns = lines.filter((m) => m?.type === 'assistant' && m.message?.usage);
  if (!result && !turns.length) return null;
  const u = result?.usage || {};
  const context = Math.max(0, ...turns.map((t) => {
    const x = t.message.usage;
    return (x.input_tokens || 0) + (x.cache_read_input_tokens || 0) + (x.cache_creation_input_tokens || 0);
  }));
  const models = Object.keys(result?.modelUsage || {});
  return {
    kind,
    model: turns.at(-1)?.message?.model || models[0] || '',
    ok: ok && !result?.is_error,
    inputTokens: u.input_tokens || 0,
    outputTokens: u.output_tokens || 0,
    cacheReadTokens: u.cache_read_input_tokens || 0,
    cacheWriteTokens: u.cache_creation_input_tokens || 0,
    context,
    costUsd: result?.total_cost_usd || 0,
    ms: result?.duration_ms || 0,
    turns: result?.num_turns || turns.length,
  };
}

function read(days) {
  const since = Date.now() - days * 86400000;
  const months = new Set();
  for (let t = since; t <= Date.now() + 86400000; t += 86400000 * 27) months.add(new Date(t).toISOString().slice(0, 7));
  months.add(new Date().toISOString().slice(0, 7));
  const out = [];
  for (const m of months) {
    let text;
    try {
      text = fs.readFileSync(path.join(DIR, `${m}.jsonl`), 'utf8');
    } catch {
      continue;
    }
    for (const line of text.split('\n')) {
      if (!line) continue;
      try {
        const e = JSON.parse(line);
        if (Date.parse(e.at) >= since) out.push(e);
      } catch {
        // A torn line from a crash: skipped.
      }
    }
  }
  return out.sort((a, b) => a.at.localeCompare(b.at));
}

const TZ = process.env.PC_TIMEZONE || 'Asia/Jerusalem';
const localDay = (iso) => new Intl.DateTimeFormat('en-CA', { timeZone: TZ, year: 'numeric', month: '2-digit', day: '2-digit' }).format(new Date(iso));

function add(acc, e) {
  acc.runs += 1;
  acc.errors += e.ok ? 0 : 1;
  acc.inputTokens += e.inputTokens || 0;
  acc.outputTokens += e.outputTokens || 0;
  acc.cacheReadTokens += e.cacheReadTokens || 0;
  acc.cacheWriteTokens += e.cacheWriteTokens || 0;
  acc.costUsd += e.costUsd || 0;
  return acc;
}
const zero = () => ({ runs: 0, errors: 0, inputTokens: 0, outputTokens: 0, cacheReadTokens: 0, cacheWriteTokens: 0, costUsd: 0 });
const round = (o) => ({ ...o, costUsd: Math.round(o.costUsd * 10000) / 10000 });

function summary(days) {
  const entries = read(days);
  const totals = entries.reduce(add, zero());
  const group = (keyOf) => {
    const map = new Map();
    for (const e of entries) {
      const k = keyOf(e);
      const g = map.get(k) || { ...zero(), contexts: [], ms: [] };
      add(g, e);
      g.contexts.push(e.context || 0);
      g.ms.push(e.ms || 0);
      map.set(k, g);
    }
    return map;
  };
  const avg = (xs) => (xs.length ? Math.round(xs.reduce((a, b) => a + b, 0) / xs.length) : 0);
  const byKind = [...group((e) => e.kind || 'other')].map(([kind, g]) => round({
    kind, runs: g.runs, errors: g.errors, inputTokens: g.inputTokens, outputTokens: g.outputTokens,
    cacheReadTokens: g.cacheReadTokens, cacheWriteTokens: g.cacheWriteTokens, costUsd: g.costUsd,
    avgContext: avg(g.contexts), maxContext: Math.max(0, ...g.contexts), avgMs: avg(g.ms),
  })).sort((a, b) => b.costUsd - a.costUsd);
  const byModel = [...group((e) => e.model || 'unknown')].map(([model, g]) => round({
    model, runs: g.runs, costUsd: g.costUsd, inputTokens: g.inputTokens, outputTokens: g.outputTokens,
  })).sort((a, b) => b.costUsd - a.costUsd);
  const byDay = [...group((e) => localDay(e.at))].map(([day, g]) => round({
    day, runs: g.runs, costUsd: g.costUsd, inputTokens: g.inputTokens, outputTokens: g.outputTokens,
  })).sort((a, b) => a.day.localeCompare(b.day));
  const recent = entries.slice(-50).reverse().map((e) => ({
    at: e.at, kind: e.kind, model: e.model, inputTokens: e.inputTokens, outputTokens: e.outputTokens,
    cacheReadTokens: e.cacheReadTokens, cacheWriteTokens: e.cacheWriteTokens, context: e.context,
    costUsd: e.costUsd, ms: e.ms, ok: e.ok,
  }));
  return {
    since: new Date(Date.now() - days * 86400000).toISOString(),
    until: new Date().toISOString(),
    totals: round(totals), byKind, byModel, byDay, recent,
  };
}

module.exports = { record, fromStream, summary };
