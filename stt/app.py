"""pocket-claude's own speech-to-text service.

Only the pocket-claude server talks to it: it listens on localhost and every
request needs the bearer token in STT_TOKEN. Nothing is kept: the audio is
written to a private temp dir, transcribed, and deleted, and the result lives
in memory only until the server fetches it (or an hour passes).

Voice commands (priority 0) jump ahead of meetings (priority 1), so a spoken
request never waits behind an hour-long recording.
"""
import hmac
import itertools
import logging
import os
import queue
import shutil
import tempfile
import threading
import time
import uuid

from fastapi import Depends, FastAPI, HTTPException, Request
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer

import diarize

MODEL = os.environ.get("STT_MODEL", "ivrit-ai/whisper-large-v3-turbo-ct2")
TOKEN = os.environ.get("STT_TOKEN", "")
RESULT_TTL = 3600
MAX_BYTES = 500 * 1024 * 1024

log = logging.getLogger("stt")
logging.basicConfig(level=logging.INFO, format="%(asctime)s [%(levelname)s] %(message)s")

if len(TOKEN) < 32:
    raise SystemExit("STT_TOKEN is missing or too short")

# A private dir on tmpfs when there is one; wiped on start, since nothing in
# it can be resumed after a restart anyway.
_base = os.environ.get("XDG_RUNTIME_DIR") or tempfile.gettempdir()
WORK = os.path.join(_base, "pocket-stt")
shutil.rmtree(WORK, ignore_errors=True)
os.makedirs(WORK, mode=0o700)

jobs: dict[str, dict] = {}
lock = threading.Lock()
work: queue.PriorityQueue = queue.PriorityQueue()
order = itertools.count()
model = None

app = FastAPI(docs_url=None, redoc_url=None, openapi_url=None)
bearer = HTTPBearer(auto_error=False)


def auth(creds: HTTPAuthorizationCredentials | None = Depends(bearer)) -> None:
    if creds is None or not hmac.compare_digest(creds.credentials.encode(), TOKEN.encode()):
        raise HTTPException(401, "unauthorized")


def to_txt(segments: list[dict]) -> str:
    """Plain text, or one "Speaker N:" paragraph per turn when speakers are known."""
    if not any(s.get("speaker") for s in segments):
        return "\n".join(s["text"] for s in segments).strip() + "\n"
    paragraphs: list[tuple[int | None, list[str]]] = []
    for s in segments:
        if paragraphs and paragraphs[-1][0] == s.get("speaker"):
            paragraphs[-1][1].append(s["text"])
        else:
            paragraphs.append((s.get("speaker"), [s["text"]]))
    return "\n\n".join(f"{f'Speaker {n}' if n else 'Unknown'}: {' '.join(p)}" for n, p in paragraphs) + "\n"


def run(job: dict) -> str:
    segments, info = model.transcribe(
        job["path"],
        language=job["lang"],
        vad_filter=True,
        word_timestamps=job["speakers"],
    )
    out = []
    for seg in segments:
        out.append({
            "start": seg.start,
            "end": seg.end,
            "text": seg.text.strip(),
            "words": [{"start": w.start, "end": w.end, "word": w.word} for w in seg.words or []],
        })
        if info.duration:
            job["progress"] = min(seg.end / info.duration, 1.0)
    if job["speakers"] and out:
        job["stage"] = "speakers"
        try:
            out = diarize.assign(out, diarize.turns(job["path"]))
        except Exception:
            # A transcript without speaker labels beats no transcript.
            log.exception("speaker detection failed for %s", job["id"])
    return to_txt(out)


def worker() -> None:
    while True:
        _, _, job_id = work.get()
        with lock:
            job = jobs.get(job_id)
        if job is None:
            continue
        job["status"] = "running"
        started = time.time()
        try:
            job["text"] = run(job)
            job["status"] = "done"
        except Exception as e:
            log.exception("job %s failed", job_id)
            job["status"], job["error"] = "error", str(e)
        finally:
            if os.path.exists(job["path"]):
                os.unlink(job["path"])
            job["finished"] = time.time()
        log.info("job %s %s in %.1fs", job_id, job["status"], time.time() - started)


def reaper() -> None:
    # Results nobody fetched are dropped after an hour.
    while True:
        time.sleep(60)
        now = time.time()
        with lock:
            for job_id in [k for k, j in jobs.items() if j.get("finished") and now - j["finished"] > RESULT_TTL]:
                del jobs[job_id]


@app.on_event("startup")
def startup() -> None:
    global model
    from faster_whisper import WhisperModel

    model = WhisperModel(MODEL, device="cpu", compute_type="int8", cpu_threads=os.cpu_count() or 4)
    threading.Thread(target=worker, daemon=True).start()
    threading.Thread(target=reaper, daemon=True).start()
    log.info("ready, model %s", MODEL)


@app.get("/health", dependencies=[Depends(auth)])
def health() -> dict:
    return {"ok": True, "queued": work.qsize()}


@app.post("/jobs", dependencies=[Depends(auth)])
async def create(request: Request, lang: str = "he", speakers: bool = False, priority: int = 1) -> dict:
    job_id = uuid.uuid4().hex
    path = os.path.join(WORK, job_id)
    size = 0
    with open(path, "wb") as f:
        os.chmod(path, 0o600)
        async for chunk in request.stream():
            size += len(chunk)
            if size > MAX_BYTES:
                f.close()
                os.unlink(path)
                raise HTTPException(413, "too large")
            f.write(chunk)
    if size == 0:
        os.unlink(path)
        raise HTTPException(400, "empty body")
    job = {"id": job_id, "path": path, "lang": "en" if lang.startswith("en") else "he",
           "speakers": speakers and diarize.available(), "status": "queued", "progress": 0.0}
    with lock:
        jobs[job_id] = job
    work.put((0 if priority == 0 else 1, next(order), job_id))
    return {"id": job_id, "speakers": job["speakers"]}


@app.get("/jobs/{job_id}", dependencies=[Depends(auth)])
def status(job_id: str) -> dict:
    with lock:
        job = jobs.get(job_id)
        if job is None:
            raise HTTPException(404, "no such job")
        out = {k: job.get(k) for k in ("status", "progress", "error", "text")}
        # Handed over once, then forgotten.
        if job["status"] in ("done", "error"):
            del jobs[job_id]
    return out


@app.delete("/jobs/{job_id}", dependencies=[Depends(auth)])
def cancel(job_id: str) -> dict:
    with lock:
        job = jobs.pop(job_id, None)
    if job and job["status"] == "queued" and os.path.exists(job["path"]):
        os.unlink(job["path"])
    return {"ok": True}
