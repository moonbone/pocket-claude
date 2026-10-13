// Copied from ~/git/wa-bot/src/logger.js.

const fs = require('fs');
const path = require('path');

const LOG_DIR = path.join(__dirname, '..', 'logs');
const LOG_FILE = path.join(LOG_DIR, 'pocket-claude.log');

fs.mkdirSync(LOG_DIR, { recursive: true });
const stream = fs.createWriteStream(LOG_FILE, { flags: 'a' });

function format(part) {
  if (typeof part === 'string') return part;
  if (part instanceof Error) return part.stack || String(part);
  return JSON.stringify(part);
}

// One line per entry so the log stays greppable — callers JSON.stringify
// anything that might contain newlines (message bodies, replies).
function write(level, parts) {
  const line = `${new Date().toISOString()} [${level}] ${parts.map(format).join(' ')}`;
  stream.write(`${line}\n`);
  process.stdout.write(`${line}\n`);
}

module.exports = {
  info: (...parts) => write('info', parts),
  error: (...parts) => write('error', parts),
  LOG_FILE,
};
