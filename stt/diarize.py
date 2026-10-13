"""Speaker detection with pyannote, merged into Whisper's word timings.

Adapted from ~/git/transcriber/app/diarize.py. The gated pyannote model is
loaded from the local Hugging Face cache in offline mode (HF_HUB_OFFLINE=1 in
the unit), so this service needs no Hugging Face token.
"""
import bisect
import os

PIPELINE = os.environ.get("STT_DIARIZATION_MODEL", "pyannote/speaker-diarization-community-1")

_pipeline = None


def available() -> bool:
    from huggingface_hub import try_to_load_from_cache

    return isinstance(try_to_load_from_cache(PIPELINE, "config.yaml"), str)


def turns(audio_path: str) -> list[tuple[float, float, str]]:
    """Return (start, end, speaker) turns, in time order."""
    global _pipeline
    import torch
    from faster_whisper.audio import decode_audio
    from pyannote.audio import Pipeline

    if _pipeline is None:
        torch.set_num_threads(os.cpu_count() or 1)
        _pipeline = Pipeline.from_pretrained(PIPELINE)

    # Hand pyannote the waveform rather than a path, so it needs no decoder of its own.
    waveform = torch.from_numpy(decode_audio(audio_path, sampling_rate=16000)).unsqueeze(0)
    output = _pipeline({"waveform": waveform, "sample_rate": 16000})
    # The "exclusive" variant allows one speaker at a time, which is what
    # matching against a single stream of words needs.
    annotation = getattr(output, "exclusive_speaker_diarization", None) or getattr(
        output, "speaker_diarization", output
    )
    return [(t.start, t.end, spk) for t, _, spk in annotation.itertracks(yield_label=True)]

def _speaker_at(start: float, end: float, turns: list, starts: list[float]) -> str | None:
    # Turns are sorted and (exclusive diarization) non-overlapping, so only
    # the few around the word's position can touch it.
    i = bisect.bisect_right(starts, end)
    lo = i - 1
    while lo > 0 and turns[lo - 1][1] > start:
        lo -= 1
    best, best_overlap, nearest, nearest_gap = None, 0.0, None, float("inf")
    for t_start, t_end, spk in turns[max(lo, 0):i + 1]:
        overlap = min(end, t_end) - max(start, t_start)
        if overlap > best_overlap:
            best, best_overlap = spk, overlap
        gap = max(t_start - end, start - t_end, 0)
        if gap < nearest_gap:
            nearest, nearest_gap = spk, gap
    # Words in a gap between turns go to the closest speaker.
    return best or nearest


def assign(segments: list[dict], turns: list[tuple[float, float, str]]) -> list[dict]:
    """Split word-timestamped segments into single-speaker segments.

    Speakers are numbered 1, 2, ... in order of first appearance.
    """
    turns = sorted(turns)
    starts = [t[0] for t in turns]
    numbers: dict[str, int] = {}
    out = []
    for seg in segments:
        words = seg.get("words") or [{"start": seg["start"], "end": seg["end"], "word": seg["text"]}]
        for w in words:
            label = _speaker_at(w["start"], w["end"], turns, starts)
            speaker = numbers.setdefault(label, len(numbers) + 1) if label is not None else None
            if out and out[-1]["speaker"] == speaker and not out[-1]["_closed"]:
                out[-1]["end"] = w["end"]
                out[-1]["text"] += w["word"]
            else:
                if out:
                    out[-1]["_closed"] = True
                out.append({"start": w["start"], "end": w["end"], "text": w["word"], "speaker": speaker, "_closed": False})
        # Keep Whisper's segment boundaries too, so subtitles stay short.
        if out:
            out[-1]["_closed"] = True
    for s in out:
        del s["_closed"]
        s["text"] = s["text"].strip()
    return [s for s in out if s["text"]]
