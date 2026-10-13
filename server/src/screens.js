const crypto = require('crypto');

// What was on the phone's screen when the owner opened the assistant with the
// Screen chip on: the app, its visible text, and a screenshot. Held in memory
// only, handed to exactly one command, and dropped after 10 minutes otherwise.

const TTL_MS = 10 * 60 * 1000;
const MAX_TEXT = 8000;
const screens = new Map();

function addScreen({ app, text, image }) {
  for (const [id, s] of screens) if (Date.now() - s.created > TTL_MS) screens.delete(id);
  const id = crypto.randomBytes(12).toString('hex');
  screens.set(id, {
    created: Date.now(),
    app: typeof app === 'string' ? app.slice(0, 200) : '',
    text: typeof text === 'string' ? text.slice(0, MAX_TEXT) : '',
    // Base64 JPEG; anything else is ignored rather than passed to claude.
    image: typeof image === 'string' && /^[A-Za-z0-9+/=]+$/.test(image) ? image : null,
  });
  return id;
}

function takeScreen(id) {
  const screen = id ? screens.get(String(id)) : null;
  if (!screen) return null;
  screens.delete(String(id));
  return Date.now() - screen.created > TTL_MS ? null : screen;
}

module.exports = { addScreen, takeScreen };
