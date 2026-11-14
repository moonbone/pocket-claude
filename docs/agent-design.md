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
4. **Limits.** One cycle at a time. Caps per cycle on new tasks, reminders,
   workers and proposed actions; a cap on executed actions per day; an on/off
   switch. All in `agent.js` as named constants with env overrides.
5. The model and effort are whatever `runClaude` uses today (`PC_MODEL`,
   `PC_EFFORT`). Nothing here changes them.

## A cycle

Each step is its own sandboxed `runClaude` (a sub-agent with its own tools):

| Step | Reads | Tools | Writes |
|---|---|---|---|
| Calendar observer | the calendar, next 48h | Calendar read only (`calendar: true`) | a JSON digest: events, conflicts, things to prepare |
| Mail | nothing new: the pending inbox proposals of the existing scan (Gmail read only) | none | none |
| Planner | open tasks, calendar digest, pending proposals, memory, pending actions, upcoming reminders, recent feed, the owner's message if there is one | **none** (`tools: []`) | a JSON plan |
| Worker `research` (≤2 per cycle together with drafts) | one task, by id. Only the owner's own: a task the agent made is marked `by: 'agent'` and is not researched until the owner edits it or writes on it | WebSearch only | a result for the feed |
| Worker `draft_reply` | one mail thread, by the thread id of an inbox proposal | Gmail read only | a proposed reply → an approval card |
| Executor (only after approval) | the approved payload, nothing else | exactly one write tool | the action's result |

The plan (planner output), every field validated and clipped by the server:

```json
{
  "brief": "morning brief text, only in the first cycle of the day, else null",
  "notes": [{ "title": "", "text": "", "taskId": null, "notify": false }],
  "tasks": [{ "title": "", "notes": "", "why": "" }],
  "adopt": ["<inbox proposal id>"],
  "reminders": [{ "at": "2026-11-15T08:30", "text": "", "taskId": null }],
  "work": [{ "type": "research", "taskId": "" }, { "type": "draft_reply", "proposalId": "", "instruction": "" }],
  "actions": [{ "kind": "event", "title": "", "why": "", "taskId": null, "payload": {} }],
  "memory": ["only in a cycle the owner started with a message"],
  "reply": "answer to the owner's message, or null"
}
```

`reminders[].at` is local time (Asia/Jerusalem, `PC_TIMEZONE`); the server
turns it into an ISO instant. A reminder in the past is dropped.

When a cycle runs: at the slots in `PC_AGENT_SLOTS` (default
`07:45,11:00,14:00,17:00,20:00`, local time; the first one writes the brief),
on "run now", and when the owner writes to the agent. If a cycle is running, a
new request waits for it (one is queued at most; a second message joins the
queued one).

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
  "memory": [{ "id": "", "text": "", "at": "" }]
}
```

- `feed`: items with `seq > since`, oldest first, at most 100. Without `since`:
  the latest 100, oldest first.
- `actions`: those waiting for the owner (`pending`) and those being executed
  (`running`), oldest first.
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
  "state": "pending", "taskId": null, "payload": {}, "result": null, "error": null }
```

`state`: `pending` → `running` → `done` | `failed`; or `pending` → `dismissed`.
A `failed` action can be approved again.

| kind | payload | executed with |
|---|---|---|
| `email` | `{ "to": ["a@b"], "cc": [], "subject": "", "body": "" }` | Gmail `send_message` only |
| `email_reply` | `{ "threadId": "", "messageId": "", "to": "shown only", "subject": "shown only", "body": "" }` | Gmail `reply` only |
| `event` | `{ "title": "", "start": "2026-11-15T10:00", "end": "2026-11-15T11:00", "allDay": false, "location": "", "description": "" }` (local time, no attendees) | Calendar `create_event` only |
| `event_update` | `{ "eventId": "", "current": "shown only: title and time now", "changes": { "title": "", "start": "", "end": "", "location": "", "description": "" } }` (only the changed keys) | Calendar `update_event` only |

**Reminder**

```json
{ "id": "", "at": "2026-11-15T06:30:00.000Z", "text": "", "taskId": null, "state": "scheduled" }
```

`state`: `scheduled` → `fired` (the server adds a `reminder` feed item at `at`)
or `dismissed`. The phone also sets its own alarm for each scheduled reminder,
so it rings on time; it must not notify twice for the same `reminderId`.

### Other routes

| Route | Body | Answer |
|---|---|---|
| `POST /agent/messages` | `{ "text": "" }` (1–4000 chars) | `201 { "item": FeedItem(owner), "run": Run }`; starts or queues a cycle |
| `POST /agent/runs` | none | `202 Run`: the new cycle, or the one already running |
| `GET /agent/runs/:id` | | `Run` |
| `GET /agent/actions/:id` | | `Action` |
| `POST /agent/actions/:id/approve` | optional `{ "subject": "", "body": "" }` for `email`, `{ "body": "" }` for `email_reply`: the owner's edit, which replaces the payload's text before execution | `202 Action` (`running`); `409` if not `pending`/`failed`; `429` when the day's cap is reached |
| `POST /agent/actions/:id/dismiss` | none | `200 Action` (`dismissed`); `409` if not `pending`/`failed` |
| `DELETE /agent/reminders/:id` | | `204` |
| `DELETE /agent/memory/:id` | | `204` |
| `PATCH /agent/settings` | `{ "enabled": true }` | `200 { "enabled": true }` |

**Run**: `{ "id": "", "kind": "slot|manual|message", "status": "running|done|error", "created": "", "finished": null, "error": null, "summary": "one line: what this cycle did" }`

When `enabled` is false no slot cycle runs and "run now" answers `409`; a
message from the owner still gets a cycle (they asked), and approvals still
execute.

## Server modules

| File | What |
|---|---|
| `agent-tools.js` | the tool list of every run above, with what's left out and why |
| `agent-prompts.js` | the prompts, and the parsers that validate and clip each JSON answer |
| `agent.js` | stores, a cycle, the queue, slots and reminder timers; exports `start()` (resume after a restart, schedule) and what the routes need |
| `agent-actions.js` | approve/dismiss and the executor |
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
