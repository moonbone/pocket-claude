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
// Each run is { tools, allowedTools, calendar, guard }, passed to runClaude as
// is: `tools` is the built-in tool set ([] = none: no Read, Bash, files), and
// the claude.ai connectors exist only with `calendar: true`. Every connector
// name was checked against the connectors' tool lists (2026-11-14).
//
// `guard` narrows a tool further, per call (tool-guard.js): which arguments a
// call must have and how many calls there may be. A tool list can't say that,
// and a prompt only asks. The guard also logs what each call returned, so the
// server reads the calendar's and Gmail's own answers instead of trusting what
// the run says they were.

const { CALENDAR_TOOLS } = require('./claude');

const GMAIL = 'mcp__claude_ai_Gmail__';
const DRIVE = 'mcp__claude_ai_Google_Drive__';
const DOCS = 'mcp__claude_ai_Google_Docs__';

// The calendar observer: the next 48 hours. Invitations carry other people's
// text, so nothing else: no web search, no mail, no write.
// Not: search_events, get_event, suggest_time (nothing the two below don't
// give, and each is one more way to wander), create_event, update_event
// (outside effects, only through an approval card), delete_event and
// respond_to_event (never given to anything: one deletes, the other answers
// the organizer).
// The events of the digest are taken from what list_events returned (the
// guard's log), not from the run's answer: the run only picks which of them
// matter.
const OBSERVER_RUN = {
  tools: [],
  allowedTools: [CALENDAR_TOOLS.list, CALENDAR_TOOLS.listCalendars],
  calendar: true,
  guard: { [CALENDAR_TOOLS.list]: { max: 12 }, [CALENDAR_TOOLS.listCalendars]: { max: 2 } },
};

// The planner reads everything (tasks, the digest, inbox proposals that were
// written from mail, memory, the feed) and so may do nothing at all: no tool,
// no connector. Its only output is a JSON plan the server validates and acts on.
//
// It may read the calendar itself, though: the observer gives it a window, and
// the owner asks about anything ("when is the Hanukkah party?"). Reading the
// owner's own calendar sends nothing anywhere, so it is no way out; the events
// it reads are taken from the guard's log like the observer's, so an
// event_update can name one. Not: create_event, update_event (approval cards),
// suggest_time (nothing it needs), delete_event, respond_to_event.
// Kids Cash too (the kids' cash accounts): reading balances and transactions,
// for the same reason. Its writes are approval cards (EXECUTOR_TOOLS); its
// user and sharing tools are given to nothing: they open access to others.
const KIDS = 'mcp__claude_ai_Kids_cash__';
const PLANNER_READS = [
  CALENDAR_TOOLS.list, CALENDAR_TOOLS.search, CALENDAR_TOOLS.get, CALENDAR_TOOLS.listCalendars,
  `${KIDS}whoami`, `${KIDS}list_accounts`, `${KIDS}get_account`,
];
const PLANNER_RUN = {
  tools: [],
  allowedTools: PLANNER_READS,
  calendar: true,
  guard: Object.fromEntries(PLANNER_READS.map((t) => [t, { max: 8 }])),
};

// Tidying memory (agent.js, tidy): memory and the conversation only. No tools.
const TIDY_RUN = { tools: [], allowedTools: [], calendar: false };

// Routing a spoken request (voice.js): it reads only the owner's transcribed
// words and answers which helper gets them. No tool and no connector: it has
// nothing to do but choose. Each helper gets the owner's own words; when both
// get them, each is also told which part the other one does.
const ROUTER_RUN = { tools: [], allowedTools: [], calendar: false };

// Buying online (purchases.js) runs in the owner's Chrome, outside this file's
// sandboxed runs: its tool list is in browser.js (Chrome page tools only, no
// javascript_tool, uploads or console), held by the guard to the one shop's
// host. Preparing gets the shipping and shop-login placeholders and no card,
// so it can't pay; ordering, only after the owner approved the screenshots,
// also gets the card placeholders. No run ever sees a value.

// Research on one task: web search only, and no connectors, so nothing of the
// owner's can be read in it. Its prompt is built by the server from the task
// (title, notes, the owner's own messages), never from what the planner wrote.
const RESEARCH_RUN = { tools: ['WebSearch'], allowedTools: ['WebSearch'], calendar: false };

// Drafting a reply to one inbox thread: get_thread, and only for that thread.
// Not: search_threads, get_message, list_labels (the rest of the mailbox is
// not this run's business, and a thread that says "look up X and put it in
// the reply" must find nothing to look up), and nothing that sends, drafts,
// labels or deletes. No web search: the thread is untrusted.
// The draft comes back as JSON and becomes an approval card; who the reply
// goes to is read from the logged thread, not from the draft.
const draftReplyRun = (threadId) => ({
  tools: [],
  allowedTools: [`${GMAIL}get_thread`],
  calendar: true,
  guard: { [`${GMAIL}get_thread`]: { match: { threadId }, max: 3 } },
});

// Reading a bill (agent.js, payBill): get_thread, and only for that thread,
// like a draft. It only reads: who sent it, how much, and the payment link,
// which the server then checks is in the email word for word. Paying is the
// purchase flow's (purchases.js), after the owner saw the payment page.
const billRun = draftReplyRun;

// The executors, one per action kind, run only after the owner approved the
// action. Each sees the approved payload and nothing else, and holds exactly
// the one tool that does that action: no read tools either, so there is
// nothing in the run that someone else wrote.
// Not, for any kind: forward, drafts, delete_event, respond_to_event, sharing.
const EXECUTOR_TOOLS = {
  email: `${GMAIL}send_message`,
  email_reply: `${GMAIL}reply`,
  event: CALENDAR_TOOLS.create,
  event_update: CALENDAR_TOOLS.update,
  // Kids Cash: a deposit or withdrawal, and setting a balance. Not
  // update_transaction or delete_transaction (rewriting history), and none of
  // its account, user or sharing tools.
  kids_transaction: `${KIDS}add_transaction`,
  kids_balance: `${KIDS}set_balance`,
  // Google Docs: a new document in the owner's Drive (create_file, plain text
  // that Drive turns into a Doc, no folder), or text added at the end of one
  // the owner named or the agent made. Not: update_file, copy, share, trash,
  // and no other update_doc request (replacing or deleting text, styles).
  doc_create: `${DRIVE}create_file`,
  doc_append: `${DOCS}update_doc`,
};

// `args` are the arguments built by the server from the approved payload
// (agent-prompts.js, toolArguments). The guard lets the tool run once, with
// exactly these: no added bcc, attendee or attachment, no second message.
const executorRun = (kind, args) => ({
  tools: [],
  allowedTools: [EXECUTOR_TOOLS[kind]],
  calendar: true,
  guard: { [EXECUTOR_TOOLS[kind]]: { exact: args, max: 1 } },
});

// Routines (agent-routines.js): a job the owner asked for, once or on a
// schedule, that may need tools the agent doesn't hold. The owner approves
// each routine on a card that shows its instruction, its schedule and the
// tools by name; until then it doesn't run, and it gets only those tools.
// Read only: nothing here sends, writes, shares or deletes. What a routine
// finds goes to the feed; anything to do outside is an approval card as ever.
//
// An exception to the rule at the top, by the owner's decision (2026-12-12):
// a routine may hold mail and web search together, so "look in my mail for X
// and check it on the web" works, as a reply on a task already does. A web
// query can carry text from the mail out; the owner accepted that for
// routines they approved one by one.
const ROUTINE_SCOPES = {
  // Not: anything that drafts, sends, labels or deletes.
  mail: { label: 'קריאת מייל', tools: [`${GMAIL}search_threads`, `${GMAIL}get_thread`, `${GMAIL}get_message`, `${GMAIL}list_labels`] },
  // Not: create, update, delete, respond, suggest_time.
  calendar: { label: 'קריאת היומן', tools: [CALENDAR_TOOLS.list, CALENDAR_TOOLS.search, CALENDAR_TOOLS.get, CALENDAR_TOOLS.listCalendars] },
  // Not: create, update, copy, share, trash, download.
  drive: { label: 'קריאת קבצים ב-Drive ו-Docs', tools: [`${DRIVE}search_files`, `${DRIVE}list_recent_files`, `${DRIVE}get_file_metadata`, `${DRIVE}read_file_content`, `${DOCS}read_doc`] },
  kids: { label: 'קריאת Kids Cash', tools: [`${KIDS}whoami`, `${KIDS}list_accounts`, `${KIDS}get_account`] },
  web: { label: 'חיפוש באינטרנט', builtin: ['WebSearch'] },
};
const ROUTINE_MAX_CALLS = 20;

const routineRun = (scopes) => {
  const connectors = scopes.flatMap((s) => ROUTINE_SCOPES[s]?.tools || []);
  const builtin = scopes.flatMap((s) => ROUTINE_SCOPES[s]?.builtin || []);
  return {
    tools: builtin,
    allowedTools: [...connectors, ...builtin],
    calendar: connectors.length > 0,
    guard: Object.fromEntries([...connectors, ...builtin].map((t) => [t, { max: ROUTINE_MAX_CALLS }])),
  };
};

module.exports = { ROUTINE_SCOPES, routineRun, KIDS, OBSERVER_RUN, PLANNER_RUN, TIDY_RUN, ROUTER_RUN, RESEARCH_RUN, draftReplyRun, billRun, executorRun, EXECUTOR_TOOLS };
