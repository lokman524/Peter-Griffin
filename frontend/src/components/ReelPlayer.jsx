import { useEffect, useRef, useState } from "react";
import "./ReelPlayer.css";

/** Decode the base64 WAV the backend returns into a blob URL. */
function audioDataToObjectUrl(audioData) {
  if (typeof audioData !== "string" || audioData.length === 0) return null;
  try {
    const binary = atob(audioData);
    const bytes = new Uint8Array(binary.length);
    for (let i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i);
    return URL.createObjectURL(new Blob([bytes], { type: "audio/wav" }));
  } catch {
    return null;
  }
}

/**
 * Index of the word spoken at `time` (clip-relative seconds), or -1 before the
 * first word. A gap between tokens keeps the previous word highlighted, which
 * is what the design asks for.
 */
function activeWordIndex(words, time) {
  let active = -1;
  for (let i = 0; i < words.length; i++) {
    const word = words[i];
    const start = typeof word?.start === "number" ? word.start : null;
    if (start === null) continue;
    if (time < start) break;
    const end = typeof word?.end === "number" ? word.end : start;
    if (time < end) return i;
    active = i;
  }
  return active;
}

/**
 * Plays `reel.videoData.sequence.sequenceElements` in order with one <audio>
 * element: voice elements use their own blob URL, pause elements advance on a
 * timer. The caption is the current line and the spoken word is highlighted
 * from `content.wordSeqence.wordSequenceElements`.
 */
function ReelPlayer({ reel, onError }) {
  const audioRef = useRef(null);
  const onErrorRef = useRef(onError);
  const [queue, setQueue] = useState([]);
  const [index, setIndex] = useState(0);
  const [currentTime, setCurrentTime] = useState(0);

  const elements = reel?.videoData?.sequence?.sequenceElements;

  useEffect(() => {
    onErrorRef.current = onError;
  }, [onError]);

  // Build the playback queue and own every object URL it creates.
  useEffect(() => {
    const source = Array.isArray(elements) ? elements : [];
    const urls = [];
    const built = [];
    let skipped = 0;

    for (const element of source) {
      const content = element?.content;
      if (!content) {
        skipped += 1;
        continue;
      }

      if (typeof content.duration === "number") {
        built.push({ kind: "pause", duration: content.duration });
        continue;
      }

      const url = audioDataToObjectUrl(content.audioData);
      if (!url) {
        skipped += 1;
        continue;
      }
      urls.push(url);
      built.push({
        kind: "voice",
        transcription: content.transcription ?? "",
        words: content.wordSeqence?.wordSequenceElements ?? [],
        url,
      });
    }

    setQueue(built);
    setIndex(0);
    setCurrentTime(0);
    if (skipped > 0) {
      onErrorRef.current?.(`${skipped} element(s) in the reel had no playable audio and were skipped.`);
    }

    return () => {
      for (const url of urls) URL.revokeObjectURL(url);
    };
  }, [elements]);

  // Drive the single <audio> element from the current queue entry.
  useEffect(() => {
    const audio = audioRef.current;
    const current = queue[index];
    setCurrentTime(0);
    if (!audio) return;
    if (!current || current.kind !== "voice") {
      audio.pause();
      return;
    }

    audio.src = current.url;
    const started = audio.play();
    if (started && typeof started.catch === "function") {
      started.catch((reason) => {
        // AbortError: src changed. NotAllowedError: autoplay policy, the
        // controls are there so the user can start it by hand.
        if (reason?.name === "AbortError" || reason?.name === "NotAllowedError") return;
        onErrorRef.current?.(`Could not start playback: ${reason?.message ?? reason}`);
      });
    }
  }, [queue, index]);

  // Pauses advance on a timer, not on media events.
  useEffect(() => {
    const current = queue[index];
    if (!current || current.kind !== "pause") return undefined;
    const timer = setTimeout(
      () => setIndex((previous) => previous + 1),
      Math.max(current.duration, 0) * 1000,
    );
    return () => clearTimeout(timer);
  }, [queue, index]);

  function handleEnded() {
    setIndex((previous) => previous + 1);
  }

  function handleTimeUpdate() {
    setCurrentTime(audioRef.current?.currentTime ?? 0);
  }

  function handleAudioError() {
    onErrorRef.current?.("The audio element could not play this clip.");
  }

  const current = queue[index];
  const activeWord =
    current && current.kind === "voice" ? activeWordIndex(current.words, currentTime) : -1;

  return (
    <div className="reel-player">
      <h2>Your reel</h2>

      <audio
        ref={audioRef}
        controls
        onEnded={handleEnded}
        onTimeUpdate={handleTimeUpdate}
        onError={handleAudioError}
      />

      <div className="reel-caption" aria-live="polite">
        {current && current.kind === "voice" && current.words.length > 0 ? (
          current.words.map((word, wordIndex) => (
            <span
              key={`${wordIndex}-${word?.word ?? ""}`}
              className={wordIndex === activeWord ? "reel-word reel-word-active" : "reel-word"}
            >
              {word?.word ?? ""}{" "}
            </span>
          ))
        ) : (
          <span className="reel-caption-text">
            {current ? (current.kind === "pause" ? "Pause" : current.transcription) : ""}
          </span>
        )}
      </div>

      <p className="reel-progress">
        {current
          ? `Segment ${index + 1} of ${queue.length}`
          : `Reel complete (${queue.length} segment${queue.length === 1 ? "" : "s"}).`}
      </p>
    </div>
  );
}

export default ReelPlayer;
