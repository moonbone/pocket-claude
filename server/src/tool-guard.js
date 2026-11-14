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
//
// A tool with no rule is refused. Whatever goes wrong here refuses the call
// too: a hook that fails any other way lets the call through.

const fs = require('fs');

const DIR = '/guard';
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

const record = (entry) => fs.appendFileSync(`${LOG}/calls.jsonl`, `${JSON.stringify(entry)}\n`);

// Why the call is refused, or null.
function refusal(rule, tool, input) {
  if (!rule) return 'this tool is not part of this run';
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

  if (event.hook_event_name === 'PostToolUse') {
    const response = typeof event.tool_response === 'string' ? event.tool_response : JSON.stringify(event.tool_response ?? null);
    record({ event: 'post', tool: event.tool_name, input: event.tool_input, response: response.slice(0, MAX_RESPONSE) });
  } else if (event.hook_event_name === 'PostToolUseFailure') {
    record({ event: 'fail', tool: event.tool_name, input: event.tool_input, error: String(event.error ?? '').slice(0, 2000) });
  } else if (event.hook_event_name === 'PreToolUse') {
    const rules = JSON.parse(fs.readFileSync(`${DIR}/rules.json`, 'utf8'));
    const tool = String(event.tool_name);
    const input = event.tool_input && typeof event.tool_input === 'object' ? event.tool_input : {};
    const reason = refusal(Object.hasOwn(rules, tool) ? rules[tool] : null, tool, input);
    record({ event: 'pre', tool, input, allowed: !reason, ...(reason && { reason }) });
    if (reason) {
      process.stderr.write(`Refused: ${reason}.`);
      process.exit(2);
    }
  }
} catch (err) {
  if (event.hook_event_name === 'PreToolUse' || !event.hook_event_name) {
    process.stderr.write(`Refused: the check of this call failed (${err.message}).`);
    process.exit(2);
  }
}
