const fs = require('fs');

// The client of pocket-claude's own speech-to-text service (../stt): a Hebrew
// Whisper model plus speaker detection, on localhost behind its own token,
// keeping nothing. Used for meetings (meetings.js) and spoken requests
// (index.js through meetings.js, and the beta's voice.js).

const STT_URL = process.env.STT_URL || 'http://127.0.0.1:8789';

class NoSuchJob extends Error {}

async function stt(pathname, options = {}) {
  const res = await fetch(`${STT_URL}${pathname}`, {
    ...options,
    headers: { Authorization: `Bearer ${process.env.STT_TOKEN || ''}`, ...options.headers },
  });
  if (res.status === 404) throw new NoSuchJob(pathname);
  if (!res.ok) throw new Error(`stt ${pathname}: ${res.status} ${await res.text()}`);
  return res.json();
}

// Voice commands go first (priority 0); meetings wait behind them.
function submitAudio(audioPath, { lang, speakers, priority }) {
  const query = new URLSearchParams({ lang: lang?.startsWith('en') ? 'en' : 'he', speakers: String(speakers), priority: String(priority) });
  return stt(`/jobs?${query}`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/octet-stream' },
    body: fs.createReadStream(audioPath),
    duplex: 'half',
  });
}

// Polls until the job is done. The service hands a result over once and then
// forgets it; a 404 means it restarted and lost the job, so it's sent again.
async function transcribe(audioPath, opts, { pollMs, deadline, onJob, onProgress } = {}) {
  let id = opts.id;
  for (;;) {
    if (!id) {
      ({ id } = await submitAudio(audioPath, opts));
      onJob?.(id);
    }
    let job;
    try {
      job = await stt(`/jobs/${id}`);
    } catch (err) {
      if (!(err instanceof NoSuchJob)) throw err;
      id = null;
      continue;
    }
    if (job.status === 'error') throw new Error(`transcription failed: ${job.error || 'unknown error'}`);
    if (job.status === 'done') return job.text;
    onProgress?.(job.progress ?? null);
    if (deadline && Date.now() > deadline) {
      stt(`/jobs/${id}`, { method: 'DELETE' }).catch(() => {});
      throw new Error('transcription timed out');
    }
    await new Promise((r) => setTimeout(r, pollMs));
  }
}

// A spoken request: a few seconds of audio, no speaker detection, polled fast
// because the owner is waiting. The phone's own recognizer has no Hebrew.
async function transcribeShort(audioPath, lang) {
  const text = await transcribe(audioPath, { lang, speakers: false, priority: 0 }, { pollMs: 300, deadline: Date.now() + 120000 });
  return text.trim();
}

module.exports = { transcribe, transcribeShort };
