// The task list and the inbox proposals, as the agent sees them.
//
// The stable server owns those files (a Store is one process's memory mirrored
// to disk, so two servers can't share a data directory). The beta server runs
// next to it and sets PC_UPSTREAM: then the agent works on the real task list
// through the stable server's own API, on loopback, with POCKET_TOKEN. Without
// PC_UPSTREAM the agent is part of the one server and calls the modules
// directly. They are required lazily so the beta never loads their stores.
//
// Every task made here is marked `by: 'agent'` (tasks.js, taskFields): a run
// that had read mail wrote it, so the hourly review and the agent's own
// research, which search the web, leave it alone until the owner rewrites its
// title or notes.

const UPSTREAM = (process.env.PC_UPSTREAM || '').replace(/\/+$/, '');

async function call(method, path, body) {
  const answer = await fetch(`${UPSTREAM}/pc/api${path}`, {
    method,
    headers: {
      authorization: `Bearer ${process.env.POCKET_TOKEN}`,
      ...(body ? { 'content-type': 'application/json' } : {}),
    },
    body: body ? JSON.stringify(body) : undefined,
    signal: AbortSignal.timeout(15000),
  });
  if (!answer.ok) throw new Error(`${method} ${path} on the stable server: ${answer.status}`);
  return answer.json();
}

const remote = {
  listTasks: () => call('GET', '/tasks'),
  createTask: ({ title, notes }) => call('POST', '/tasks', { title, notes, by: 'agent' }),
  listProposals: () => call('GET', '/inbox/proposals'),
  adoptProposal: (id) => call('POST', `/inbox/proposals/${encodeURIComponent(id)}/add?by=agent`),
  addTaskNote: (id, text) => call('POST', `/tasks/${encodeURIComponent(id)}/agent-notes`, { text }),
};

const local = {
  async listTasks() {
    return require('./tasks').tasks.list();
  },
  async createTask({ title, notes }) {
    const { tasks, taskFields } = require('./tasks');
    const fields = taskFields({ title, notes, by: 'agent' }, { create: true });
    if (!fields) throw new Error('a task needs a title');
    return tasks.create(fields);
  },
  async listProposals() {
    return require('./inbox').pending();
  },
  async addTaskNote(id, text) {
    const task = require('./tasks').addAgentNote(id, text);
    if (!task) throw new Error('no such task');
    return task;
  },
  async adoptProposal(id) {
    const result = require('./inbox').decide(id, 'added', 'agent');
    if (!result) throw new Error('no such proposal');
    return result;
  },
};

module.exports = UPSTREAM ? remote : local;
