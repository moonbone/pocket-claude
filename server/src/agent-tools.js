// What every Claude run of the agent may use (agent.js, agent-actions.js). This
// is the one place where the agent's tool names appear; anything not listed
// for a run is denied in it, without asking.
//
// The rule behind every list: untrusted text (mail, calendar invitations from
// other people, web pages) and a way out (sending, sharing, WebSearch, whose
// query is itself a message to the outside) never meet in one run. A run that
// reads one gets nothing of the other. What leaves the machine waits for the
// owner's approval, and is then done by an executor that sees only the
// approved payload and holds exactly one write tool.
//
// Each run is { tools, allowedTools, calendar }, passed to runClaude as is:
// `tools` is the built-in tool set ([] = none: no Read, Bash, files), and the
// claude.ai connectors exist only with `calendar: true`. Every connector name
// was checked against the connectors' tool lists (2026-11-14).

const { CALENDAR_TOOLS } = require('./claude');

const GMAIL = 'mcp__claude_ai_Gmail__';

// Gmail, reading only. Not: send_message, reply, forward (they send),
// create_draft, update_draft, delete_draft (a draft is one tap from being sent,
// and nothing here needs one: an email goes out through an approval card),
// labels, trash, spam (they change the mailbox).
const GMAIL_READ = [
  `${GMAIL}search_threads`,
  `${GMAIL}get_thread`,
  `${GMAIL}get_message`,
  `${GMAIL}list_labels`,
];

// Google Calendar, reading only. Not: create_event, update_event (outside
// effects, only through an approval card), delete_event and respond_to_event
// (never given to anything: one deletes, the other answers the organizer).
const CALENDAR_READ = [
  CALENDAR_TOOLS.list,
  CALENDAR_TOOLS.search,
  CALENDAR_TOOLS.get,
  CALENDAR_TOOLS.listCalendars,
  CALENDAR_TOOLS.suggestTime,
];

// The calendar observer: the next 48 hours, as a JSON digest the server checks.
// Invitations carry other people's text, so nothing else: no web search, no
// mail, no write.
const OBSERVER_RUN = { tools: [], allowedTools: CALENDAR_READ, calendar: true };

// The planner reads everything (tasks, the digest, inbox proposals that were
// written from mail, memory, the feed) and so may do nothing at all: no tool,
// no connector. Its only output is a JSON plan the server validates and acts on.
const PLANNER_RUN = { tools: [], allowedTools: [], calendar: false };

// Research on one task: web search only, and no connectors, so nothing of the
// owner's can be read in it. Its prompt is built by the server from the task
// (title, notes, the owner's own messages), never from what the planner wrote.
const RESEARCH_RUN = { tools: ['WebSearch'], allowedTools: ['WebSearch'], calendar: false };

// Drafting a reply to one inbox thread: Gmail read only. The thread is
// untrusted, so no web search and no send: the draft comes back as JSON and
// becomes an approval card.
const DRAFT_REPLY_RUN = { tools: [], allowedTools: GMAIL_READ, calendar: true };

// The executors, one per action kind, run only after the owner approved the
// action. Each sees the approved payload and nothing else, and holds exactly
// the one tool that does that action: no read tools either, so there is
// nothing in the run that someone else wrote.
// Not, for any kind: forward, drafts, delete_event, respond_to_event, sharing.
const EXECUTOR_RUNS = {
  email: { tools: [], allowedTools: [`${GMAIL}send_message`], calendar: true },
  email_reply: { tools: [], allowedTools: [`${GMAIL}reply`], calendar: true },
  event: { tools: [], allowedTools: [CALENDAR_TOOLS.create], calendar: true },
  event_update: { tools: [], allowedTools: [CALENDAR_TOOLS.update], calendar: true },
};

module.exports = { OBSERVER_RUN, PLANNER_RUN, RESEARCH_RUN, DRAFT_REPLY_RUN, EXECUTOR_RUNS };
