# The agent: design and API contract

The agent works on the owner's day by itself: it reads the task list, the
calendar and what the inbox scan found, decides what needs doing, does what is
safe to do alone, and asks for approval before anything that leaves the
machine. This file is the contract between the server and the phone app.

## Rules that shape everything

1. **Untrusted text and a way out never meet in one run.** Mail, calendar
   invitations, web pages and files are untrusted. Sending, sharing and
   WebSearch (a query is a message to the outside) are ways out. Every Claude
   run gets one or the other, never both. The tool list of every run lives in
   `server/src/agent-tools.js`, with what is left out and why, the way
   `task-tools.js` does it for the reply run. The owner reviews that file.
2. **Two tiers of effect.**
   - *Inside* (done without asking): a new task in the todo list, a reminder,
     a note in the feed, a research result, a memory entry.
   - *Outside* (always an approval card first): sending or replying to mail,
     creating or changing a calendar event. The card shows the whole payload.
     What is executed is exactly what the owner read (and maybe edited).
3. **The server builds every prompt that has a way out.** The planner has read
   untrusted text, so nothing it writes goes into a WebSearch run: a research
   job is named by task id only and the server builds the prompt from the task.
4. **A run is held to its calls, and the server reads the source itself.**
   A tool list says which tools a run has, not with what arguments or how
   often, and a prompt only asks. So the runs that touch the owner's accounts
   have a guard (`tool-guard.js`, a hook inside the sandbox): the executor's
   one call must have exactly the approved arguments, once; the draft run may
   read only its one thread. The guard also logs what each call returned, and
   what can be read from that log is not taken from the run's answer: the
   events of the digest, who a reply goes to, and whether an approved action
   went out.
5. **Limits.** One cycle at a time. Caps per cycle on new tasks, reminders,
   workers and proposed actions; a cap on executed actions per day; an on/off
   switch. All in `agent.js` as named constants with env overrides.
6. The model and effort are whatever `runClaude` uses today (`PC_MODEL`,
   `PC_EFFORT`). Nothing here changes them.

## A cycle

Each step is its own sandboxed `runClaude` (a sub-agent with its own tools):

| Step | Reads | Tools | Writes |
|---|---|---|---|
| Calendar observer | the calendar, next 48h | Calendar `list_events` and `list_calendars` only | which events matter, conflicts, things to prepare. The events themselves (title, time, calendar, guests) are taken from what `list_events` returned |
| Mail | nothing new: the pending inbox proposals of the existing scan (Gmail read only) | none | none |
| Planner | open tasks, calendar digest, pending proposals, memory, pending actions, upcoming reminders, recent feed, the owner's message if there is one | Calendar read only (list, search, get), a few calls under the guard; the events it reads count like the observer's | a JSON plan |
| Worker `research` (≤2 per cycle together with drafts) | one task, by id. Only the owner's own: a task the agent made is marked `by: 'agent'` and is not researched until the owner rewrites its title or notes, and the notes of a task that came from mail are left out | WebSearch only | a result for the feed |
| Worker `draft_reply` | one mail thread, by the thread id of an inbox proposal | Gmail `get_thread`, on that thread only | a proposed reply → an approval card. The recipient is the sender of the answered message as Gmail returned it, not what the draft says |
| Executor (only after approval) | the approved arguments, nothing else | exactly one write tool, one call, exactly those arguments | the action's result, decided from the guard's log |

The plan (planner output), every field validated and clipped by the server:

```json
{
  "brief": "morning brief text, only in the first cycle of the day, else null",
  "notes": [{ "title": "", "text": "", "taskId": null, "notify": false }],
  "tasks": [{ "title": "", "notes": "", "why": "" }],
  "adopt": ["<inbox proposal id>"],
  "reminders": [{ "at": "2026-11-15T08:30", "text": "", "taskId": null },
                { "place": "בית", "on": "arrive", "distanceKm": 1, "text": "", "taskId": null }],
  "work": [{ "type": "research", "taskId": "" }, { "type": "draft_reply", "proposalId": "", "instruction": "" }],
  "actions": [{ "kind": "event", "title": "", "why": "", "taskId": null, "payload": {} }],
  "memory": ["only in a cycle the owner started with a message"],
  "reply": "answer to the owner's message, or null"
}
```

`reminders[].at` is local time (Asia/Jerusalem, `PC_TIMEZONE`); the server
turns it into an ISO instant. A reminder in the past is dropped. A reminder by
place names one of the owner's places (see Places); `arrive` rings within
`distanceKm` (default 1), `leave` as soon as the owner leaves (300 m).

What the server drops from a plan, whatever the planner wrote:

- an `email` to an address the owner never wrote (in a message to the agent or
  in memory);
- an `event_update` of an event the digest doesn't mark `canChange`: one with
  guests, or one the owner didn't organize. The calendar id comes from the
  digest too;
- an all-day `event` longer than 31 days;
- a `memory` entry with an address, a web address or a long number that isn't
  in the owner's message;
- invisible and direction-changing characters, everywhere.

When a cycle runs: at the slots in `PC_AGENT_SLOTS` (default
`07:45,11:00,14:00,17:00,20:00`, local time; the first one writes the brief),
on "run now", and when the owner writes to the agent. If a cycle is running, a
new request waits for it (one is queued at most; a second message joins the
queued one).

## Spoken requests: the agent is the front door

In the beta, every spoken request (the phone's assistant, which is the beta
app, and the beta watch's Ask) goes to `voice.js` instead of the stable
server's voice helper. A routing run (no tools, only the owner's transcribed
words) picks one of:

- `quick`: the stable server's voice helper (`assistant.js`: calendar, web
  search, the coffee machine, a handoff to the computer) gets the owner's
  words, as before, and answers in seconds. The request and its answer are
  added to the feed (`owner` and `reply` with `via`), but no cycle answers
  them.
- `assistant`: the words become an owner message (`via: 'voice'`) and start a
  cycle. The phone says so at once; the answer is the cycle's `reply`.
- `both`: both get the words; each is told which part the quick helper does
  (`quickPart`, shown to the planner as `quickHelperDoes`).

Anything unclear, or a routing run that fails, goes to the assistant. A
request with the shared screen, and a meeting action item, is not routed: it
holds other people's text, so it goes to the stable server untouched.

The routes are the stable server's (`POST /commands`, `POST /voice`,
`GET /commands/:id`, the last falling through to the stable server for a
command it doesn't know). A command has two more fields: `route`
(`quick|assistant|both`, null when not routed) and `agentRun`, the cycle that
will answer. The phone, given `agentRun` (from its own request, or from the
watch over the Data Layer), follows that cycle and syncs the feed when it
ends, so the answer is notified at once instead of at the next 15-minute sync.

## Buying online

The owner asks ("buy X at shop Y"), or the agent, on its own, proposes buying
again at a shop the owner has bought from (`SHOPS`); never at a shop named only
in an email. The planner adds work `{ "type": "purchase", "host", "request" }`
and `purchases.js` takes it from there:

1. **Preparing**: a browser run in the owner's Chrome (`browser.js`, like the
   Keep runs) on that host only. It signs in, fills the cart, goes through
   checkout to the last step before paying, and takes screenshots of the cart,
   the address and the total. It has no card: it can't pay.
2. An approval card, kind `purchase`, with those screenshots (the source of
   truth), what the run read (items, shipping, total) and `newShop` when the
   owner hasn't bought there before.
3. **Ordering**, after approval: a fresh browser run checks the cart and the
   total are what the owner saw (else it stops, "changed"), pays, and takes a
   screenshot of the confirmation (`orderShots`). If it fails after the card
   was typed, the action gets `needsCheck`.

**Bills from the inbox.** When a card is set (`PC_CARD_NUMBER`), an inbox
proposal gets `canPay`, and the planner may add work
`{ "type": "pay_bill", "proposalId" }`. A run that can only read that one
thread (`billRun`, like a draft) reports the payment link, payee and amount;
the link must appear in the email's text word for word, and the sender is
taken from Gmail's answer. The purchase flow then opens that link and stops
before the card; the card (kind `purchase`, with `bill`) shows the sender,
the bill's details, and `mismatch` when the payment page is not on the
sender's domain. The preparing run gets only the payer's name, email and
phone. Once per email thread.

A shop that wants the owner's account gives a `purchase_login` card (approve
with `{ "username", "password" }`, kept in `data/shop-logins.json`, mode 600)
and starts preparing again. A code the shop sends is asked for while the run
waits (see below).

**Memory on the owner's word.** Besides adding entries, a cycle that answers the
owner can rewrite or delete one (`memoryChanges` in the plan, by the entry's id), only
when the owner asked. A rewrite may hold an address, a number or a link only if it is in
the owner's message or already in the entry it replaces.

**Google Docs.** Only when the owner asked in their message, the planner may propose
`doc_create` `{ title, content }` (Drive `create_file`, plain text made a Doc, no folder)
or `doc_append` `{ documentId, docTitle, text }` (Docs `update_doc`, one `insertText` at
the end of the body). Appending is only to a document the owner linked to in a message
or one an approved `doc_create` made; the new document's id is read from Drive's answer.

**A browser for a task.** When the owner asks on a task for something done on a website, the
reply sets `browser: true` and `task-browser.js` runs a job in a Chromium of its own
(`web-browser.js`): a new profile each job, the internet only (a proxy refuses loopback and
private addresses), with nothing held (the owner's choice, 2026-12-25: searches and forms on
the sites work). The run gets only Playwright's MCP tools (no evaluate, no uploads) and a
prompt with the whole task, the reply's messages included, so it has what the reply found in
mail and the calendar; stopping before the final send is its prompt's rule. The research
worker still gets only the owner's words and web search. A filled form becomes a card, kind
`browser_submit`, payload `{ jobId, url, host, pageTitle, submit, filled: [{field, value}],
shots }`; screenshots at `GET /agent/browser/:jobId/shots/:name`. Approving runs, in the same
browser, a run that clicks the named button once (the guard allows one click). The browser
closes after 45 minutes, on dismiss, after sending, and on a restart.

**Shop logins from 1Password.** The `purchase_login` card takes a username and password or
`{ onePasswordLink }`, a 1Password share link; the server opens it in its own empty browser
(`onepassword.js`, no model), reads the username and password, checks the item's website is the
shop's, and saves them like typed ones. A share link in a message to the agent is cut out of the
message before it is stored and goes to the login that waits (or the latest purchase).

**Routines.** When the owner asks for something once at a set time, on a schedule
(daily, or on given weekdays at a time), or now with a tool the agent doesn't hold, the
planner adds a routine (`agent-routines.js`). It never runs before the owner approves
its card, kind `routine`, payload `{ routineId, title, instruction, when, scopes: [{id,
label}] }`; approving runs nothing outside, it lets the routine run. Each run gets only
the read tools the card named (`ROUTINE_SCOPES`: mail, calendar, drive, kids, web) and
a prompt built from the approved instruction; it reports to the feed (kind `work`) and
the routine's task. Routes: `GET /agent/routines` → `{ routines: [{ id, title,
instruction, when, schedule, scopes, taskId, state: pending|active|paused|done, lastRun:
{ at, ok, text }, nextRun, runs }] }`, `PATCH /agent/routines/:id` `{ state:
active|paused }`, `DELETE /agent/routines/:id`, `POST /agent/routines/:id/run`. Limits:
20 routines, 30 runs a day, 20 calls per tool per run.

**A "not a robot" check is for a person.** When a page shows one (reCAPTCHA and the
like), the browser run never tries to pass it: it stops with `needs_human`, leaves
its tab open and a card of kind `purchase_human` (payload `{ purchaseId, host }`)
asks the owner. In the app they see that tab's screenshot and tap on it; the server
sends the taps straight to that tab (`human-check.js` over `chrome-bridge.js`: the
Claude in Chrome extension's MCP server, no model involved) and, when they press
Continue, a run carries on in the same tab. Only that tab, only while it is on the
purchase's site, for 30 minutes and 120 actions, with taps, scrolling, a short text and
Enter/Tab/Backspace; nothing is stored. Routes: `GET /agent/purchases/:id/human/screen`
(JPEG, `X-Shot-Width`/`X-Shot-Height`), `POST .../human/act` (`{ clicks: [{x, y}] in 0..1,
scroll, text, key }`), `POST .../human/continue`. A check during the ordering run is not
supported yet: that run fails and nothing is paid.

**A code or an approval in the middle.** The card company often sends a code
while paying, and the page that asks for it lives only in that run's tab. So a
purchase run has one more tool, `ask_owner` (`owner-ask.js`, a small MCP server
that `browser.js` starts), and calling it holds the run, with the tab open,
until the owner answers. The server shows a card, `purchase_code` or
`purchase_confirm` (an approval in the bank's app), up to 10 minutes, and the
wait isn't counted in the run's timeout. The code joins the run's secrets as
`{{owner.code}}`: the run never sees it and nothing stores it. A dismissed card
or no answer tells the run to stop. The feed item is `urgent`, and `GET /agent`
has `purchaseRunning`: while it's true the phone asks every 5 seconds
(`PurchaseWatchWorker`) and notifies at once, at night too.

**Secrets never reach a model.** The runs type placeholders
(`{{card.number}}`, `{{login.password}}`) and the guard hook
fills in the value as the call is made, and puts the placeholder back in its
log (`tool-guard.js`, `secrets`). The values: the card from `PC_CARD_NUMBER`,
`PC_CARD_EXP_MONTH`, `PC_CARD_EXP_YEAR`, `PC_CARD_CVV`, `PC_CARD_HOLDER`,
`PC_CARD_HOLDER_ID`, in `~/.config/pocket-claude/purchase.env` (mode 600, apart
from the tokens and outside the repository; `PC_PURCHASE_ENV` to move it),
which the server loads at start.

**The owner's name, phone, email and address are not secrets** (the owner's
choice, 2026-12-27). They come from `PC_SHIP_NAME`, `PC_SHIP_PHONE`,
`PC_SHIP_EMAIL`, `PC_SHIP_STREET`, `PC_SHIP_CITY`, `PC_SHIP_ZIP` and
`PC_SHIP_COUNTRY` in the same file, and go into the run's prompt as they are: it
splits, translates and formats them for each shop's form, and never invents a
missing part. As placeholders they could only be typed whole.

Screenshots: `GET /agent/purchases/:id/shots/:name` (PNG/JPEG). Chrome must be
open on the computer with the Claude extension connected.

## Tidying memory

On `PC_AGENT_TIDY_DAYS` (default Sunday and Wednesday, `0,3`), the evening
slot also tidies: a run with no tools goes over the memory and the
conversation since last time. It may remove entries that are past or done,
and rewrite one to merge others (only with what the owner wrote, like any
memory entry), and it writes `digest`, a short summary of the conversation
that every later plan reads. A note on the feed says what it removed and
changed. The same run sums up each open task's conversation once it has
grown by 8 messages since its last summary (`task.summary` = `{ text, at,
through }`): the app shows the summary on top with the messages it covers
folded, and every later prompt reads the summary instead of those messages.
`POST /agent/tidy` runs it now.

## Where the tasks are

The agent never opens the task files. It goes through `server/src/backend.js`:

```js
listTasks()                 // → [task]  (GET /tasks)
createTask({ title, notes })// → task    (POST /tasks, by: 'agent')
listProposals()             // → [proposal] pending inbox proposals (GET /inbox/proposals)
adoptProposal(id)           // → { proposal, task } (POST /inbox/proposals/:id/add?by=agent)
```

all async. With `PC_UPSTREAM` set (the beta server) these are HTTP calls to the
stable server on loopback with `POCKET_TOKEN`; without it they call `tasks.js`
and `inbox.js` in this process. The agent's own data (feed, actions,
reminders, memory, runs, state, and which task ids it created and in what kind
of cycle) is in its own `Store`s: `agent-feed`, `agent-actions`,
`agent-reminders`, `agent-memory`, `agent-runs`, `agent-state`, `agent-tasks`.

## API

All under `/pc/api/agent` (the beta app reaches the same routes at
`/pc/beta/api/agent`). Same auth as everything else. Errors are
`{ "error": "..." }` with a 4xx/5xx status. Times are ISO-8601 UTC instants.

### `GET /agent?since=<seq>`

```json
{
  "enabled": true,
  "running": false,
  "lastRun": "2026-11-14T09:00:03.120Z",
  "nextRun": "2026-11-14T12:00:00.000Z",
  "seq": 57,
  "feed": [FeedItem],
  "actions": [Action],
  "reminders": [Reminder],
  "memory": [{ "id": "", "text": "", "at": "" }],
  "places": [{ "id": "", "name": "" }]
}
```

- `feed`: items with `seq > since`, oldest first, at most 100. Without `since`:
  the latest 100, oldest first.
- `actions`: those waiting for the owner (`pending`), those being executed
  (`running`) and those that failed (`failed`, until approved again, dismissed
  or expired), oldest first.
- `reminders`: `scheduled` ones, soonest first.
- `seq`: the highest seq there is; the phone stores it and asks `since` it.
- `lastRun`/`nextRun` may be null.

**FeedItem**

```json
{ "id": "", "seq": 12, "at": "", "kind": "note", "title": "", "text": "",
  "taskId": null, "actionId": null, "reminderId": null, "notify": false }
```

`kind` is one of:

| kind | what | title / text |
|---|---|---|
| `brief` | the morning brief | title fixed by server, text = the brief |
| `note` | something the owner should know | from the plan |
| `task` | the agent added a task (`taskId`) | title = task title, text = why |
| `reminder` | a reminder came due (`reminderId`, maybe `taskId`); always `notify` | text = reminder |
| `work` | a research result (`taskId`) | title = task title, text = result |
| `action` | an approval card was created (`actionId`); always `notify` | title = action title, text = why |
| `result` | an approved action was executed or failed (`actionId`) | text = what happened |
| `owner` | what the owner wrote | text |
| `reply` | the agent's answer to it | text |
| `error` | a cycle failed | text |

Unknown kinds must be shown as a plain note by the app.

**Action**

```json
{ "id": "", "at": "", "kind": "email_reply", "title": "", "why": "",
  "state": "pending", "taskId": null, "payload": {}, "result": null, "error": null,
  "needsCheck": false }
```

`state`: `pending` → `running` → `done` | `failed`; or `pending` → `dismissed`.
A `failed` action can be approved again.

`needsCheck` is true on a failed action that may have gone out after all: the
tool was called and then failed or never answered, the run ended without a
log, or the server restarted while it ran. The app must tell the owner to look
(Sent in Gmail, the calendar) and ask before approving again, and then send
`confirmRetry`. A failed action without it never reached the tool.

An action nobody answered for `PC_AGENT_ACTION_EXPIRE_DAYS` (7) days, and an
`event` card whose time has passed, is dismissed by the server.

| kind | payload | executed with |
|---|---|---|
| `email` | `{ "to": ["a@b"], "cc": [], "subject": "", "body": "" }` | Gmail `send_message` only |
| `email_reply` | `{ "threadId": "", "messageId": "", "to": ["a@b"], "subject": "shown only", "body": "" }`: the reply goes to exactly `to`, the sender of that message | Gmail `reply` only |
| `event` | `{ "title": "", "start": "2026-11-15T10:00", "end": "2026-11-15T11:00", "allDay": false, "location": "", "description": "" }` (local time, no attendees; for an all-day event `end` is its last day) | Calendar `create_event` only |
| `event_update` | `{ "eventId": "", "calendarId": "primary", "current": "shown only: title and time now", "changes": { "title": "", "start": "", "end": "", "location": "", "description": "" } }` (only the changed keys) | Calendar `update_event` only |
| `kids_transaction` | `{ "accountId": "", "account": "shown only", "current": 440, "amount": 50, "description": "", "date": "YYYY-MM-DD" }` (only when the owner asked in a message; the account and its balance as Kids Cash returned them) | Kids Cash `add_transaction` only |
| `kids_balance` | `{ "accountId": "", "account": "shown only", "current": 440, "balance": 500, "description": "" }` | Kids Cash `set_balance` only |

**Reminder**

```json
{ "id": "", "at": "2026-11-15T06:30:00.000Z", "text": "", "taskId": null, "state": "scheduled",
  "place": null }
```

`state`: `scheduled` → `fired` (the server adds a `reminder` feed item at `at`)
or `dismissed`. The phone also sets its own alarm for each scheduled reminder,
so it rings on time; it must not notify twice for the same `reminderId`.

A reminder by place has `at: null` and
`"place": { "id": "", "name": "בית", "on": "arrive|leave", "radius": 1000 }`
(meters). The phone registers a geofence for it, notifies when it is crossed,
and then reports `POST /agent/reminders/:id/fired`. `reminders` lists time
reminders first, then those by place.

### Places

The owner's places (home, work…) are kept on the phone, with their
coordinates, which never leave it. The server knows only `{ id, name }` and
whether leaving the place should bring an update (`updates`); the planner sees
only the names. When the phone leaves a place with `updates`, it reports
`POST /agent/departures`; once a day per place, after `PC_AGENT_DEPARTURE_AFTER`
(15:00 local, so lunch doesn't count) and while the agent is on, that starts a
cycle (kind `departure`) whose `brief` is an update for the way: feed kind
`brief`, title `בדרך מ<place>`.

### Other routes

| Route | Body | Answer |
|---|---|---|
| `POST /agent/messages` | `{ "text": "" }` (1–4000 chars) | `201 { "item": FeedItem(owner), "run": Run }`; starts or queues a cycle |
| `POST /agent/runs` | none | `202 Run`: the new cycle, or the one already running |
| `GET /agent/runs/:id` | | `Run` |
| `GET /agent/actions/:id` | | `Action` |
| `POST /agent/actions/:id/approve` | optional `{ "subject": "", "body": "" }` for `email`, `{ "body": "" }` for `email_reply`: the owner's edit, which replaces the payload's text before execution; `{ "confirmRetry": true }` for an action with `needsCheck` | `202 Action` (`running`); `409` if not `pending`/`failed`, or if it has `needsCheck` and the body has no `confirmRetry`; `429` when the day's cap is reached |
| `POST /agent/actions/:id/dismiss` | none | `200 Action` (`dismissed`); `409` if not `pending`/`failed` |
| `DELETE /agent/reminders/:id` | | `204` |
| `POST /agent/reminders/:id/fired` | none | `200 Reminder` (`fired`); `404`; `409` if not `scheduled` |
| `PUT /agent/places` | `{ "places": [{ "id": "", "name": "", "updates": false }] }`, at most 20; ids `[A-Za-z0-9_-]{1,40}`, names 1–40 chars and unique | `200 { "places": [...] }`; replaces the list |
| `POST /agent/departures` | `{ "placeId": "" }` | `202 { "run": Run }`, or `200 { "run": null }` when not due; `404` unknown place; `409` a place without `updates` |
| `DELETE /agent/memory/:id` | | `204` |
| `PATCH /agent/settings` | `{ "enabled": true }` | `200 { "enabled": true }` |

**Run**: `{ "id": "", "kind": "slot|manual|message|departure", "status": "running|done|error", "created": "", "finished": null, "error": null, "summary": "one line: what this cycle did" }`

When `enabled` is false no slot cycle runs and "run now" answers `409`; a
message from the owner still gets a cycle (they asked), and approvals still
execute.

## Server modules

| File | What |
|---|---|
| `agent-tools.js` | the tool list and the guard rules of every run above, with what's left out and why |
| `tool-guard.js` | the hook that holds a run to those rules and logs what its calls returned; mounted into the sandbox by `runClaude` when a run has `guard` |
| `agent-prompts.js` | the prompts, and the parsers that validate and clip each JSON answer |
| `agent.js` | stores, a cycle, the queue, slots and reminder timers; exports `start()` (resume after a restart, schedule) and what the routes need |
| `agent-actions.js` | approve/dismiss, the executor, and what its outcome was |
| `voice.js` | spoken requests in the beta: the routing run, and the hand-off to the quick helper and the agent |
| `stt.js` | the speech-to-text client (shared with `meetings.js`) |
| `agent-routes.js` | exports an `express.Router()` with the routes above, relative to `/agent` (it calls `express.json()` itself) |
| `backend.js` | the task list, local or through the stable server |
| `beta.js` | entry point of the beta server |

`index.js` and `beta.js` both do:

```js
app.use('/pc/api/agent', require('./agent-routes'));
require('./agent').start();
```

## The beta

One address, one port forward. The stable server (branch `main`, port 8788)
passes `/pc/beta/api/*` to the beta server on `127.0.0.1:8798` after checking
the bearer. The beta server (`src/beta.js`, `pocket-claude-beta.service`, run
from the `agentic-assistant` worktree in `~/git/pocket-claude-beta`) serves
the agent itself and passes every other route back to the stable server, so
the beta app is a complete app and nothing is scheduled twice. It reads the
stable server's `.env` (`PC_ENV_FILE`) and keeps its own `server/data`.

The beta apps are a `beta` build type of `:app` and `:wear`: application id
`dev.moonbone.pocketclaude.beta`, name "Pocket Claude β", API under
`/pc/beta/api`. They install next to the stable apps. JWTs are minted at the
stable path (`/pc/api/auth/token`) in both.
