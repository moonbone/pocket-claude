const fs = require('fs');
const path = require('path');
const { DATA_DIR } = require('./jobs');

// Which Claude model and effort every run uses, set from the app (Settings →
// Claude) instead of only from .env, so the owner can move to a lighter model
// when the usage limit runs short. PC_MODEL and PC_EFFORT are the defaults.

const FILE = path.join(DATA_DIR, 'claude-settings.json');
const MODELS = ['opus', 'sonnet', 'haiku'];
const EFFORTS = ['low', 'medium', 'high'];

function read() {
  try {
    return JSON.parse(fs.readFileSync(FILE, 'utf8'));
  } catch {
    return {};
  }
}

function current() {
  const saved = read();
  return {
    model: MODELS.includes(saved.model) ? saved.model : process.env.PC_MODEL || 'opus',
    effort: EFFORTS.includes(saved.effort) ? saved.effort : process.env.PC_EFFORT || 'high',
  };
}

const view = () => ({ ...current(), models: MODELS, efforts: EFFORTS });

// → the new view, or { error }.
function update({ model, effort } = {}) {
  if (model !== undefined && !MODELS.includes(model)) return { error: `model is one of ${MODELS.join(', ')}` };
  if (effort !== undefined && !EFFORTS.includes(effort)) return { error: `effort is one of ${EFFORTS.join(', ')}` };
  const next = { ...current(), ...(model && { model }), ...(effort && { effort }) };
  fs.mkdirSync(DATA_DIR, { recursive: true });
  fs.writeFileSync(FILE, JSON.stringify(next));
  return view();
}

module.exports = { current, view, update };
