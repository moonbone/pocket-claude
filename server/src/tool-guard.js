// A Claude Code hook that holds a run to the tool calls the server expects.
// runClaude mounts it into the sandbox when it gets `guard` (claude.js), with
// the rules in /guard/rules.json and a log directory the server reads after
// the run. It runs inside the sandbox, so it uses nothing but node itself.
//
// `--allowedTools` says which tools a run may call, not with what arguments or
// how often. An executor holds the tool that sends, and the text it passes on
// was written by a run that had read mail, so "call it once with exactly these
// arguments" can't be left to the prompt. The rules are, per tool name:
//
//   { exact: {…} }   the arguments must be exactly these
//   { match: {…} }   these arguments must have these values, the rest are free
//   { max: n }       at most n calls that pass
//   { hosts: [...] }  a `url` argument must be on one of these hosts (or a
//                    subdomain of one), over https
//   { batch: true }  each action inside ({ name, input }) must pass the rule
//                    of its own tool, and can't be another batch
//   { secrets: true } placeholders like {{card.number}} in the arguments are
//                    filled in here, from /guard/secrets.json, after the
//                    checks: the run writes the placeholder and never sees
//                    the value, and the log has the placeholder back.
//
// A tool with no rule is refused. Whatever goes wrong here refuses the call
// too: a hook that fails any other way lets the call through.

const fs = require('fs');

// /guard in the sandbox; a run outside it (the browser runs) passes its own.
const DIR = process.env.PC_GUARD_DIR || '/guard';
const LOG = `${DIR}/log`;
const MAX_RESPONSE = 500000;

// JSON with the keys in order, so two objects with the same content are equal.
function canonical(v) {
  if (Array.isArray(v)) return `[${v.map(canonical).join(',')}]`;
  if (v && typeof v === 'object') {
    return `{${Object.keys(v).sort().map((k) => `${JSON.stringify(k)}:${canonical(v[k])}`).join(',')}}`;
  }
  return JSON.stringify(v) ?? 'null';
}

const PLACEHOLDER = /\{\{\s*([a-z][a-z0-9_.]*)\s*\}\}/gi;

function loadSecrets() {
  try {
    return JSON.parse(fs.readFileSync(`${DIR}/secrets.json`, 'utf8'));
  } catch {
    return {};
  }
}

// `v` with every known placeholder in its strings replaced; `used` collects the names.
function fill(v, secrets, used) {
  if (typeof v === 'string') {
    return v.replace(PLACEHOLDER, (whole, name) => {
      if (typeof secrets[name] !== 'string') return whole;
      used.add(name);
      return secrets[name];
    });
  }
  if (Array.isArray(v)) return v.map((x) => fill(x, secrets, used));
  if (v && typeof v === 'object') return Object.fromEntries(Object.entries(v).map(([k, x]) => [k, fill(x, secrets, used)]));
  return v;
}

// Any secret value in `text` back to its placeholder, so no log keeps it.
function redact(text, secrets) {
  let out = text;
  for (const [name, value] of Object.entries(secrets)) {
    if (typeof value === 'string' && value.length >= 3) out = out.split(value).join(`{{${name}}}`);
  }
  return out;
}

// Screenshots in a response are kept as files next to the log ({ type:
// 'image', file }), so the server can show the owner what the browser showed.
let images = 0;
function saveImages(v) {
  if (Array.isArray(v)) return v.map(saveImages);
  if (!v || typeof v !== 'object') return v;
  const data = v.type === 'image' && (v.source?.data || v.data);
  if (typeof data === 'string') {
    const type = v.source?.media_type || v.mimeType || 'image/png';
    const file = `img-${process.pid}-${Date.now()}-${images++}.${type.includes('jpeg') ? 'jpg' : 'png'}`;
    fs.writeFileSync(`${LOG}/${file}`, Buffer.from(data, 'base64'));
    return { type: 'image', file };
  }
  return Object.fromEntries(Object.entries(v).map(([k, x]) => [k, saveImages(x)]));
}

const record = (entry) => fs.appendFileSync(`${LOG}/calls.jsonl`, `${JSON.stringify(entry)}\n`);

function onHosts(raw, hosts) {
  try {
    const url = new URL(/^[a-z]+:\/\//i.test(raw) ? raw : `https://${raw}`);
    if (url.protocol !== 'https:' || url.username || url.password) return false;
    return hosts.some((h) => url.hostname === h || url.hostname.endsWith(`.${h}`));
  } catch {
    return false;
  }
}

// The tool's full name, for an action of a batch named by its short name.
const fullName = (tool, short) => (short.includes('__') ? short : tool.slice(0, tool.lastIndexOf('__') + 2) + short);

// Why the call is refused, or null.
function refusal(rule, tool, input, rules = {}) {
  if (!rule) return 'this tool is not part of this run';
  if (rule.hosts && input.url !== undefined && !onHosts(String(input.url), rule.hosts)) {
    return `only ${rule.hosts.join(', ')} may be opened`;
  }
  if (rule.batch) {
    const actions = Array.isArray(input.actions) ? input.actions : [];
    for (const action of actions) {
      const name = fullName(tool, String(action?.name || ''));
      const inner = Object.hasOwn(rules, name) ? rules[name] : null;
      if (!inner || inner.batch) return `${name} can't run in a batch here`;
      const why = refusal({ ...inner, max: 0 }, name, action?.input && typeof action.input === 'object' ? action.input : {}, rules);
      if (why) return why;
    }
  }
  if (rule.exact) {
    const keys = new Set([...Object.keys(rule.exact), ...Object.keys(input)]);
    const wrong = [...keys].filter((k) => canonical(rule.exact[k]) !== canonical(input[k]));
    if (wrong.length) return `the arguments must be exactly the given ones; these differ: ${wrong.join(', ')}`;
  }
  for (const [key, value] of Object.entries(rule.match || {})) {
    if (canonical(input[key]) !== canonical(value)) return `${key} must be ${JSON.stringify(value)}`;
  }
  if (rule.max) {
    // One file per allowed call, created exclusively: two calls made in the
    // same moment can't both take the last one.
    for (let n = 0; n < rule.max; n++) {
      try {
        fs.closeSync(fs.openSync(`${LOG}/${tool.replace(/\W/g, '_')}.${n}`, 'wx'));
        return null;
      } catch (err) {
        if (err.code !== 'EEXIST') throw err;
      }
    }
    return `this tool was already called${rule.max > 1 ? ` ${rule.max} times` : ''}; no more calls`;
  }
  return null;
}

let event = {};
try {
  event = JSON.parse(fs.readFileSync(0, 'utf8'));
  // Tells the server the hooks ran at all in this run.
  fs.writeFileSync(`${LOG}/alive`, '');

  const secrets = loadSecrets();
  const clean = (v) => JSON.parse(redact(JSON.stringify(v ?? null), secrets));
  if (event.hook_event_name === 'PostToolUse') {
    const response = typeof event.tool_response === 'string' ? event.tool_response : JSON.stringify(saveImages(event.tool_response ?? null));
    record({ event: 'post', tool: event.tool_name, input: clean(event.tool_input), response: redact(response, secrets).slice(0, MAX_RESPONSE) });
  } else if (event.hook_event_name === 'PostToolUseFailure') {
    record({ event: 'fail', tool: event.tool_name, input: clean(event.tool_input), error: redact(String(event.error ?? ''), secrets).slice(0, 2000) });
  } else if (event.hook_event_name === 'PreToolUse') {
    const rules = JSON.parse(fs.readFileSync(`${DIR}/rules.json`, 'utf8'));
    const tool = String(event.tool_name);
    const input = event.tool_input && typeof event.tool_input === 'object' ? event.tool_input : {};
    const reason = refusal(Object.hasOwn(rules, tool) ? rules[tool] : null, tool, input, rules);
    record({ event: 'pre', tool, input, allowed: !reason, ...(reason && { reason }) });
    if (reason) {
      process.stderr.write(`Refused: ${reason}.`);
      process.exit(2);
    }
    if (rules[tool].secrets) {
      const used = new Set();
      const filled = fill(input, secrets, used);
      if (used.size) {
        process.stdout.write(JSON.stringify({
          hookSpecificOutput: { hookEventName: 'PreToolUse', permissionDecision: 'allow', updatedInput: filled },
        }));
      }
    }
  }
} catch (err) {
  if (event.hook_event_name === 'PreToolUse' || !event.hook_event_name) {
    process.stderr.write(`Refused: the check of this call failed (${err.message}).`);
    process.exit(2);
  }
}
