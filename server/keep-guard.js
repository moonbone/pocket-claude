#!/usr/bin/env node
// PreToolUse hook for the Keep runs (src/keep.js). Their claude has only the
// Chrome tools, and this keeps it to a few of them and to keep.google.com: a
// tool outside the list, a navigation anywhere else, or going back/forward is
// denied. browser_batch is checked action by action.

const ALLOWED = new Set([
  'tabs_context_mcp',
  'tabs_create_mcp',
  'tabs_close_mcp',
  'navigate',
  'computer',
  'find',
  'read_page',
  'get_page_text',
  'browser_batch',
]);
const PREFIX = 'mcp__claude-in-chrome__';

function keepUrl(raw) {
  try {
    const url = new URL(/^[a-z]+:\/\//i.test(raw) ? raw : `https://${raw}`);
    return url.protocol === 'https:' && url.hostname === 'keep.google.com' && !url.username && !url.password;
  } catch {
    return false;
  }
}

// Returns why a call is refused, or null.
function check(name, input, nested = false) {
  const short = name.startsWith(PREFIX) ? name.slice(PREFIX.length) : name;
  if (!ALLOWED.has(short) || (nested && short === 'browser_batch')) return `${name} is not allowed in a Keep run`;
  if (short === 'navigate' && !keepUrl(String(input?.url || ''))) return 'only https://keep.google.com may be opened';
  if (short === 'browser_batch') {
    const actions = Array.isArray(input?.actions) ? input.actions : [];
    for (const action of actions) {
      const why = check(String(action?.name || ''), action?.input, true);
      if (why) return why;
    }
  }
  return null;
}

if (require.main === module) {
  let raw = '';
  process.stdin.on('data', (chunk) => { raw += chunk; });
  process.stdin.on('end', () => {
    let why;
    try {
      const event = JSON.parse(raw);
      why = check(String(event.tool_name || ''), event.tool_input);
    } catch {
      why = 'unreadable hook input';
    }
    if (why) {
      process.stdout.write(JSON.stringify({
        hookSpecificOutput: { hookEventName: 'PreToolUse', permissionDecision: 'deny', permissionDecisionReason: why },
      }));
    }
    process.exit(0);
  });
}

module.exports = { check, keepUrl };
