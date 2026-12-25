const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const { EventEmitter } = require('events');

// Every request that ends up in claude takes longer than CloudFront's 30s
// origin timeout, so nothing is answered inline: a POST creates a job, the
// work runs in the background, and the phone polls the job. Jobs are kept in
// memory and mirrored to data/<kind>/<id>.json so results survive a restart.
const DATA_DIR = path.join(__dirname, '..', 'data');

class Store {
  constructor(kind) {
    this.dir = path.join(DATA_DIR, kind);
    fs.mkdirSync(this.dir, { recursive: true });
    this.items = new Map();
    // Emits an item's id with the item each time it's saved, or null once removed.
    this.changes = new EventEmitter().setMaxListeners(0);
    for (const file of fs.readdirSync(this.dir)) {
      if (!file.endsWith('.json')) continue;
      const job = JSON.parse(fs.readFileSync(path.join(this.dir, file), 'utf8'));
      this.items.set(job.id, job);
    }
  }

  create(fields) {
    const job = { id: crypto.randomBytes(8).toString('hex'), created: new Date().toISOString(), ...fields };
    this.items.set(job.id, job);
    this.save(job);
    return job;
  }

  get(id) {
    return this.items.get(id) || null;
  }

  list() {
    return [...this.items.values()].sort((a, b) => b.created.localeCompare(a.created));
  }

  update(id, fields) {
    const job = this.items.get(id);
    if (!job) return null;
    Object.assign(job, fields, { updated: new Date().toISOString() });
    this.save(job);
    return job;
  }

  remove(id) {
    this.items.delete(id);
    fs.rmSync(path.join(this.dir, `${id}.json`), { force: true });
    this.changes.emit(id, null);
  }

  save(job) {
    const file = path.join(this.dir, `${job.id}.json`);
    fs.writeFileSync(`${file}.tmp`, JSON.stringify(job, null, 2));
    fs.renameSync(`${file}.tmp`, file);
    this.changes.emit(job.id, job);
  }
}

module.exports = { Store, DATA_DIR };
