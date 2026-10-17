const fs = require('fs');
const os = require('os');
const path = require('path');

// Adapted from ~/git/wa-bot/src/home.js. Home Assistant is reached from this
// process, never from the sandbox: the model only asks for an action by tag,
// and the token stays out of its reach.
const HA_URL = process.env.HA_URL || 'http://localhost:8123';
const HA_TOKEN_FILE = process.env.HA_TOKEN_FILE || path.join(os.homedir(), '.config', 'ha-token');
const COFFEE = process.env.HA_COFFEE_ENTITY || 'switch.linea_mini';

const COFFEE_TAG = /<coffee\s+action="(on|off|status)"\s*\/>/g;

function token() {
  return fs.readFileSync(HA_TOKEN_FILE, 'utf8').trim();
}

async function ha(method, endpoint, body) {
  const res = await fetch(`${HA_URL}/api/${endpoint}`, {
    method,
    headers: { Authorization: `Bearer ${token()}`, 'Content-Type': 'application/json' },
    body: body && JSON.stringify(body),
    signal: AbortSignal.timeout(15000),
  });
  if (!res.ok) throw new Error(`Home Assistant ${method} ${endpoint}: HTTP ${res.status}`);
  return res.json();
}

async function coffeeState() {
  return (await ha('GET', `states/${COFFEE}`)).state;
}

// The switch reports the new state only once the cloud confirms it, so poll
// briefly instead of trusting the service call alone.
async function setCoffee(on) {
  const want = on ? 'on' : 'off';
  await ha('POST', `services/switch/turn_${want}`, { entity_id: COFFEE });
  for (let i = 0; i < 10; i++) {
    const state = await coffeeState();
    if (state === want) return state;
    await new Promise((r) => setTimeout(r, 1000));
  }
  return coffeeState();
}

const STATE_TEXT = {
  he: { on: 'דלוקה', off: 'כבויה', unavailable: 'לא זמינה' },
  en: { on: 'on', off: 'off', unavailable: 'unavailable' },
};

async function runCoffee(action, lang) {
  const en = lang?.startsWith('en');
  const state = action === 'status' ? await coffeeState() : await setCoffee(action === 'on');
  const text = (en ? STATE_TEXT.en : STATE_TEXT.he)[state] || state;
  if (action !== 'status' && state !== action) {
    return en
      ? `⚠️ I asked to turn it ${action}, but the coffee machine is ${text}.`
      : `⚠️ ביקשתי ${action === 'on' ? 'להדליק' : 'לכבות'}, אבל המכונה ${text}.`;
  }
  return en ? `☕ The coffee machine is ${text}.` : `☕ מכונת הקפה ${text}.`;
}

module.exports = { COFFEE_TAG, runCoffee, coffeeState };
