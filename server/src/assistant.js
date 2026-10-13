const { runClaude, dateContext, CALENDAR_RULES, CALENDAR_TOOLS } = require('./claude');
const { startRemoteSession } = require('./remote');
const log = require('./logger');

// Adapted from ~/git/wa-bot/src/assistant.js.

const HANDOFF = /<remote_session\s+name="([^"]{1,80})">([\s\S]+?)<\/remote_session>/;
const SPEAK = /<speak>([\s\S]*?)<\/speak>/;

// Deleting events and answering invites are left out on purpose, as in wa-bot:
// a misheard command shouldn't be able to wipe or decline anything.
const ALLOWED_TOOLS = [...Object.values(CALENDAR_TOOLS), 'WebSearch'];

// Two kinds of request reach the assistant:
// - voice: the owner's own speech, run through Android's recognizer.
// - action: an action item from a meeting summary that the owner reviewed and
//   tapped "Do it" on. The owner chose to run it, but its wording was written
//   by a model that read other people's words, so it never gets a handoff.
function canHandOff(source) {
  return source === 'voice';
}

function handoffInstructions() {
  return [
    "You cannot run commands or reach the owner's computer, home network, devices or files.",
    "For those there is a HANDOFF: a full Claude Code session is started on the owner's",
    'computer with Remote Control on; it asks the owner to approve every action from their',
    'phone, and the owner continues the conversation there.',
    '',
    'Decide first whether a handoff is warranted:',
    '- If you can fully do the request with your own tools (calendar, web search, answering',
    '  from knowledge), just do it and reply with the result. Do NOT hand off.',
    "- Hand off only when the request needs the owner's machine (shell commands, files, code,",
    '  the local network, controlling a device) or is open-ended multi-step agent work, or',
    '  when the owner explicitly asks for a Claude / Claude Code session.',
    '- If part of the request is doable here, do that part yourself and hand off only the rest.',
    '',
    'To hand off, end your reply with',
    '  <remote_session name="short-english-name">task</remote_session>',
    'where task is a complete, self-contained prompt for that session (it sees nothing of this',
    'conversation): what the owner wants, in their words, plus anything you already found out.',
    'Before the tag, say briefly what you did yourself and that the rest continues in the',
    'session; the link is shown to the owner automatically.',
    '',
  ].join('\n');
}

function buildPrompt({ text, lang, source, meeting }) {
  const english = lang && lang.startsWith('en');
  return [
    "You are the owner's personal voice assistant, running on their phone in place of",
    'Google Assistant.',
    source === 'voice'
      ? [
          'The OWNER REQUEST below was spoken by the owner and transcribed by the phone, so',
          'allow for recognition errors and go with the most plausible meaning. Carry it out.',
        ].join('\n')
      : [
          `The OWNER REQUEST below is an action item from the meeting "${meeting?.title || 'untitled'}"`,
          `(recorded ${meeting?.recorded || 'recently'}). The owner reviewed it and asked you to carry it out.`,
          'Do only what the action item says.',
        ].join('\n'),
    '',
    'You have Google Calendar tools: list/search/get events, create events, update events.',
    'A request to be reminded of something means: create a calendar event for it at the',
    'requested time, with a notification at the event time.',
    'You can use WebSearch when the request needs current information.',
    '',
    canHandOff(source) ? handoffInstructions() : "You cannot run commands or reach the owner's computer.\n",
    'There is no conversation history: every request is handled fresh. Prefer acting with',
    'sensible defaults and stating the assumption you made. Ask a short question instead',
    'only when acting would be a guess.',
    '',
    dateContext(),
    CALENDAR_RULES,
    'Explicit times and reminders the owner asks for override these defaults.',
    '',
    'Reply format: start with <speak>one or two short sentences</speak> that will be read',
    'aloud (plain words, no symbols, no URLs, no lists). Then, after the tag, the full',
    'reply shown on screen: brief, plain text, no markdown headers. Either give the',
    "information asked for, or report exactly what you did, e.g. each event's title,",
    'date, time and reminders. Never claim an action that did not succeed; if a tool',
    'failed, say so.',
    english ? 'Reply in English.' : 'Reply in Hebrew (in English only if the request itself is in English).',
    '',
    '--- OWNER REQUEST ---',
    text,
    '--- END OWNER REQUEST ---',
  ].join('\n');
}

// Splits claude's reply into the line to speak and the text to show.
function parseReply(raw) {
  const spoken = raw.match(SPEAK)?.[1].trim();
  const shown = raw.replace(SPEAK, '').trim();
  return { speak: spoken || shown.split(/(?<=[.!?])\s/)[0] || shown, reply: shown || spoken || '' };
}

async function launchHandoff(reply, source) {
  const match = reply.match(HANDOFF);
  if (!match) return { reply };

  const text = reply.replace(HANDOFF, '').trim();
  if (!canHandOff(source)) {
    log.error(`ignored remote_session tag in a ${source} request`);
    return { reply: text };
  }

  const [, name, prompt] = match;
  try {
    const { id, url } = await startRemoteSession({ name: `pocket: ${name}`, prompt: prompt.trim() });
    log.info(`started remote session id=${id}`, `url=${url}`, `prompt=${JSON.stringify(prompt.trim())}`);
    return { reply: text, sessionId: id, sessionUrl: url };
  } catch (err) {
    log.error('failed to start remote session', err);
    return { reply: `${text}\n\n⚠️ Couldn't start the Claude Code session.` };
  }
}

async function assist({ text, lang, source = 'voice', meeting = null }) {
  const raw = await runClaude({
    prompt: buildPrompt({ text, lang, source, meeting }),
    allowedTools: ALLOWED_TOOLS,
    calendar: true,
    // Several calendar round trips can take longer than a one-shot answer.
    timeout: 240000,
  });
  const { speak, reply } = parseReply(raw);
  return { speak, ...(await launchHandoff(reply, source)) };
}

module.exports = { assist, buildPrompt, parseReply };
