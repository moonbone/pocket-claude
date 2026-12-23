const fs = require('fs');
const path = require('path');
const { DATA_DIR } = require('./jobs');

// Which Claude model each kind of run uses, set from the app (Settings →
// Claude models), and one effort for all. Each kind has a recommended model,
// the lightest that does that job well: the owner moves kinds to a lighter
// model when the usage limit runs short. PC_EFFORT is the default effort;
// PC_MODEL, when set, is the model of a kind not in the list.

const FILE = path.join(DATA_DIR, 'claude-settings.json');
// The families follow the newest version; a pinned version stays put. Opus 5.5
// is here because the newer Opus refused to type the card in a purchase the
// owner had approved (2026-12-23), which Opus 5.5 did.
const MODELS = ['opus', 'sonnet', 'haiku', 'claude-opus-5-5'];
const EFFORTS = ['low', 'medium', 'high'];

// kind (as runClaude is called with it) → what the app shows, and the model
// recommended for it, with why in the comment.
const KINDS = [
  // Weighs everything the assistant knows and decides what to do and propose.
  { kind: 'agent planner', label: 'Assistant: planning', description: 'Decides what to do each cycle and answers your messages', recommended: 'opus' },
  // Reads the calendar and picks what matters: reading, little judgment.
  { kind: 'agent calendar', label: 'Assistant: calendar', description: 'Reads the next days of the calendar for each cycle', recommended: 'sonnet' },
  { kind: 'agent research', label: 'Assistant: research', description: 'Searches the web for one of your tasks', recommended: 'sonnet' },
  { kind: 'agent draft reply', label: 'Assistant: email drafts', description: 'Drafts a reply to an email for you to approve', recommended: 'sonnet' },
  // Copies the approved arguments into one tool call: no judgment at all.
  { kind: 'agent executor', label: 'Assistant: carrying out approvals', description: 'Sends the approved email or creates the approved event', recommended: 'haiku' },
  { kind: 'agent bill', label: 'Assistant: reading bills', description: 'Finds the payment link and amount in a bill email', recommended: 'sonnet' },
  { kind: 'agent tidy', label: 'Assistant: tidying memory', description: 'Twice a week: removes stale memories, sums up the conversation', recommended: 'sonnet' },
  { kind: 'task summaries', label: 'Task summaries', description: 'Twice a week: sums up long task conversations', recommended: 'sonnet' },
  // Hourly, so the heaviest on the limit; suggestions don't need the top model.
  { kind: 'task review', label: 'Hourly task review', description: 'Suggests the next step for each open task, every hour', recommended: 'sonnet' },
  // A conversation where the owner asks for real work (drafts, docs, research).
  { kind: 'task reply', label: 'Replies in a task', description: 'Answers what you write in a task, with mail, calendar and docs', recommended: 'opus' },
  // Many steps on pages built for people; the form is checked on a card before it's sent.
  { kind: 'task browser', label: 'Browser in a task', description: 'Fills in forms and reads sites in an empty browser, stops before sending', recommended: 'sonnet' },
  { kind: 'agent routine', label: 'Assistant: routines', description: 'Runs a routine you approved, with the read tools it was given', recommended: 'sonnet' },
  { kind: 'inbox scan', label: 'Inbox scan', description: 'Twice a day: finds emails that need you to do something', recommended: 'sonnet' },
  // A classification of a sentence.
  { kind: 'voice router', label: 'Voice: routing', description: 'Decides whether a spoken request goes to the quick helper or the assistant', recommended: 'haiku' },
  { kind: 'voice helper', label: 'Voice: quick helper', description: 'Calendar, quick questions, the coffee machine, the computer', recommended: 'sonnet' },
  { kind: 'meeting summary', label: 'Meeting summaries', description: 'Sums up a recorded meeting and its action items', recommended: 'sonnet' },
  { kind: 'keep photo', label: 'Shopping list from a photo', description: 'Reads a handwritten list', recommended: 'sonnet' },
  // Browses a shop and pays with the owner's card: the most reliable model.
  { kind: 'purchase browser', label: 'Purchases and bills', description: 'Prepares the cart and pays in the browser', recommended: 'opus' },
];
const BY_KIND = new Map(KINDS.map((k) => [k.kind, k]));

function read() {
  try {
    return JSON.parse(fs.readFileSync(FILE, 'utf8'));
  } catch {
    return {};
  }
}

function write(next) {
  fs.mkdirSync(DATA_DIR, { recursive: true });
  fs.writeFileSync(FILE, JSON.stringify(next));
}

const effort = () => {
  const saved = read().effort;
  return EFFORTS.includes(saved) ? saved : process.env.PC_EFFORT || 'high';
};

// The model a run of this kind uses: the owner's choice, else the recommended.
function modelFor(kind) {
  const chosen = (read().kinds || {})[kind];
  if (MODELS.includes(chosen)) return chosen;
  return BY_KIND.get(kind)?.recommended || process.env.PC_MODEL || 'sonnet';
}

const current = (kind) => ({ model: modelFor(kind), effort: effort() });

function view() {
  const chosen = read().kinds || {};
  return {
    effort: effort(),
    efforts: EFFORTS,
    models: MODELS,
    kinds: KINDS.map((k) => ({ ...k, model: MODELS.includes(chosen[k.kind]) ? chosen[k.kind] : null, effective: modelFor(k.kind) })),
  };
}

// { effort?, kinds?: { kind: model | null } } (null: back to the recommended)
// → the new view, or { error }.
function update(body = {}) {
  const saved = read();
  const next = { ...saved, kinds: { ...(saved.kinds || {}) } };
  if (body.effort !== undefined) {
    if (!EFFORTS.includes(body.effort)) return { error: `effort is one of ${EFFORTS.join(', ')}` };
    next.effort = body.effort;
  }
  if (body.kinds !== undefined) {
    if (!body.kinds || typeof body.kinds !== 'object' || Array.isArray(body.kinds)) return { error: 'kinds is { kind: model | null }' };
    for (const [kind, model] of Object.entries(body.kinds)) {
      if (!BY_KIND.has(kind)) return { error: `no kind ${kind}` };
      if (model === null) delete next.kinds[kind];
      else if (MODELS.includes(model)) next.kinds[kind] = model;
      else return { error: `model is one of ${MODELS.join(', ')}, or null for the recommended one` };
    }
  }
  delete next.model;
  write(next);
  return view();
}

module.exports = { current, view, update, KINDS };
