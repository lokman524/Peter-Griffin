import { useEffect, useRef, useState } from "react";
import reelBackground from "../assets/reel-background.mp4";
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

/** Clock label, e.g. "1:05". Presentation only. */
function formatClock(seconds) {
  const value = typeof seconds === "number" && Number.isFinite(seconds) && seconds > 0 ? seconds : 0;
  const whole = Math.floor(value);
  const minutes = Math.floor(whole / 60);
  const remainder = whole % 60;
  return `${minutes}:${String(remainder).padStart(2, "0")}`;
}

/** Play/pause the decorative background video, honoring reduced motion. */
function syncBackgroundVideo(video, shouldPlay) {
  if (!video) return;
  const reduceMotion =
    typeof window.matchMedia === "function" &&
    window.matchMedia("(prefers-reduced-motion: reduce)").matches;
  if (!shouldPlay || reduceMotion) {
    video.pause();
    return;
  }
  const started = video.play();
  if (started && typeof started.catch === "function") started.catch(() => {});
}

/** Start audio playback, reporting unexpected failures. */
function startAudio(audio, { onBlocked, onError } = {}) {
  const started = audio.play();
  if (!started || typeof started.catch !== "function") return;
  started.catch((reason) => {
    // AbortError: src changed. NotAllowedError: autoplay policy, the controls
    // are there so the user can start it by hand.
    if (reason?.name === "AbortError") return;
    if (reason?.name === "NotAllowedError") {
      onBlocked?.();
      return;
    }
    onError?.(`Could not start playback: ${reason?.message ?? reason}`);
  });
}

/**
 * Plays `reel.videoData.sequence.sequenceElements` in order with one <audio>
 * element: voice elements use their own blob URL, pause elements advance on a
 * timer. The caption is the current line and the spoken word is highlighted
 * from `content.wordSeqence.wordSequenceElements`.
 */
function ReelPlayer({
  reel,
  onError,
  streaming = false,
  streamFailed = false,
  streamKey = null,
}) {
  const audioRef = useRef(null);
  const backgroundRef = useRef(null);
  const onErrorRef = useRef(onError);
  const pendingSeekRef = useRef(null);
  const playIntentRef = useRef(true);
  const isPlayingRef = useRef(false);
  const segmentKindRef = useRef(null);
  const urlsRef = useRef([]);
  const processedRef = useRef({ key: undefined, sourceLength: 0 });
  const preloadRef = useRef({ epoch: null, probed: new WeakSet(), cleanups: [] });
  const [queue, setQueue] = useState([]);
  const [queueBuilt, setQueueBuilt] = useState(false);
  const [queueEpoch, setQueueEpoch] = useState(0);
  const [index, setIndex] = useState(0);
  const [currentTime, setCurrentTime] = useState(0);
  const [isPlaying, setIsPlaying] = useState(false);
  const [duration, setDuration] = useState(0);
  const [isMuted, setIsMuted] = useState(false);
  const [volume, setVolume] = useState(1);
  const [volumeOpen, setVolumeOpen] = useState(false);
  const [segmentDurations, setSegmentDurations] = useState([]);
  const [pauseElapsed, setPauseElapsed] = useState(0);
  const [pauseTimerKey, setPauseTimerKey] = useState(0);

  const elements = reel?.videoData?.sequence?.sequenceElements;
  const current = queue[index];

  useEffect(() => {
    onErrorRef.current = onError;
  }, [onError]);

  // Background video follows actual audio playback state and reacts to
  // reduced-motion preference changes without starting while paused.
  useEffect(() => {
    const video = backgroundRef.current;
    if (!video) return undefined;
    const query =
      typeof window.matchMedia === "function"
        ? window.matchMedia("(prefers-reduced-motion: reduce)")
        : null;

    const apply = () => {
      syncBackgroundVideo(video, isPlayingRef.current);
    };

    apply();
    if (!query) return undefined;
    if (typeof query.addEventListener === "function") {
      query.addEventListener("change", apply);
      return () => query.removeEventListener("change", apply);
    }
    if (typeof query.addListener === "function") {
      query.addListener(apply);
      return () => query.removeListener(apply);
    }
    return undefined;
  }, []);

  // Reconcile the playback queue with the reel elements. A new streamKey
  // builds the queue from scratch (revoking the previous object URLs); growth
  // within the same stream appends only new elements and leaves the current
  // playback, index and time untouched.
  useEffect(() => {
    const source = Array.isArray(elements) ? elements : [];
    const previous = processedRef.current;
    const isReset =
      previous.key !== streamKey || source.length < previous.sourceLength;

    if (!isReset && source.length === previous.sourceLength) return;

    const startIndex = isReset ? 0 : previous.sourceLength;
    const built = [];
    let skipped = 0;

    if (isReset) {
      for (const url of urlsRef.current) URL.revokeObjectURL(url);
      urlsRef.current = [];
      setQueueBuilt(false);
      pendingSeekRef.current = null;
      playIntentRef.current = true;
      setIndex(0);
      setCurrentTime(0);
      setSegmentDurations([]);
      setQueueEpoch((epoch) => epoch + 1);
    }

    for (let i = startIndex; i < source.length; i += 1) {
      const content = source[i]?.content;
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
      urlsRef.current.push(url);
      built.push({
        kind: "voice",
        transcription: content.transcription ?? "",
        words: content.wordSeqence?.wordSequenceElements ?? [],
        url,
      });
    }

    processedRef.current = { key: streamKey, sourceLength: source.length };

    if (isReset) {
      setQueue(built);
      setQueueBuilt(true);
    } else if (built.length > 0) {
      setQueue((currentQueue) => [...currentQueue, ...built]);
    }

    if (skipped > 0) {
      onErrorRef.current?.(`${skipped} element(s) in the reel had no playable audio and were skipped.`);
    }
  }, [elements, streamKey]);

  // Revoke every object URL on unmount and force a rebuild if StrictMode (or a
  // later mount of the same component instance) runs the reconcile effect again.
  useEffect(
    () => () => {
      for (const url of urlsRef.current) URL.revokeObjectURL(url);
      urlsRef.current = [];
      processedRef.current = { key: undefined, sourceLength: 0 };
    },
    [],
  );

  // Preload each voice segment's duration with a temporary metadata probe so
  // the global timeline knows the reel length before a segment has played.
  // Only newly appended segments are probed; known durations are preserved.
  useEffect(() => {
    let preload = preloadRef.current;
    if (preload.epoch !== queueEpoch) {
      for (const cleanup of preload.cleanups) cleanup();
      preload = { epoch: queueEpoch, probed: new WeakSet(), cleanups: [] };
      preloadRef.current = preload;
      setSegmentDurations(
        queue.map((entry) =>
          entry.kind === "pause" &&
          typeof entry.duration === "number" &&
          Number.isFinite(entry.duration)
            ? Math.max(entry.duration, 0)
            : 0,
        ),
      );
    } else {
      setSegmentDurations((previous) => {
        if (previous.length >= queue.length) return previous;
        const next = previous.slice();
        for (let i = previous.length; i < queue.length; i += 1) {
          const entry = queue[i];
          next[i] =
            entry.kind === "pause" &&
            typeof entry.duration === "number" &&
            Number.isFinite(entry.duration)
              ? Math.max(entry.duration, 0)
              : 0;
        }
        return next;
      });
    }

    if (typeof Audio !== "function") return;

    queue.forEach((entry, segmentIndex) => {
      if (entry.kind !== "voice" || !entry.url) return;
      if (preload.probed.has(entry)) return;
      preload.probed.add(entry);

      let cancelled = false;
      const probe = new Audio();
      const handleMetadata = () => {
        if (cancelled) return;
        const value = probe.duration;
        if (typeof value !== "number" || !Number.isFinite(value) || value <= 0) return;
        setSegmentDurations((previous) => {
          if (segmentIndex >= previous.length) return previous;
          if (previous[segmentIndex] === value) return previous;
          const next = previous.slice();
          next[segmentIndex] = value;
          return next;
        });
      };
      const handleProbeError = () => {};
      probe.preload = "metadata";
      probe.addEventListener("loadedmetadata", handleMetadata);
      probe.addEventListener("error", handleProbeError);
      probe.src = entry.url;
      if (typeof probe.load === "function") probe.load();
      preload.cleanups.push(() => {
        if (cancelled) return;
        cancelled = true;
        probe.removeEventListener("loadedmetadata", handleMetadata);
        probe.removeEventListener("error", handleProbeError);
        probe.removeAttribute("src");
        if (typeof probe.load === "function") probe.load();
      });
    });
  }, [queue, queueEpoch]);

  // Stop metadata probes when the player unmounts.
  useEffect(
    () => () => {
      const preload = preloadRef.current;
      for (const cleanup of preload.cleanups) cleanup();
      preloadRef.current = { epoch: null, probed: new WeakSet(), cleanups: [] };
    },
    [],
  );

  // Drive the single <audio> element from the current queue entry. Depending
  // on the entry itself (not the queue array) means appending later segments
  // does not restart the segment that is already playing.
  useEffect(() => {
    const audio = audioRef.current;
    const pending = pendingSeekRef.current;
    setCurrentTime(pending && pending.index === index ? pending.offset : 0);
    segmentKindRef.current = current?.kind ?? null;
    if (!current) {
      isPlayingRef.current = false;
      setIsPlaying(false);
      if (audio) audio.pause();
      syncBackgroundVideo(backgroundRef.current, false);
      return;
    }
    if (current.kind !== "voice") {
      // Pause segments are part of the reel: stop the audio element, but keep
      // the reel and background video running while play intent holds.
      if (audio) audio.pause();
      const running = current.kind === "pause" && playIntentRef.current;
      isPlayingRef.current = running;
      setIsPlaying(running);
      syncBackgroundVideo(backgroundRef.current, running);
      return;
    }
    if (!audio) return;

    audio.src = current.url;
    if (!playIntentRef.current) {
      // Seeking while paused loads the target source without autoplay; the
      // pending offset is applied once metadata arrives.
      return;
    }
    startAudio(audio, {
      onBlocked: () => {
        stopPlaybackForFailure();
      },
      onError: (message) => stopPlaybackForFailure(message),
    });
  }, [current, index]);

  // Presentation-only: drop the previous segment's duration until the new
  // source reports its metadata. Does not touch playback.
  useEffect(() => {
    setDuration(0);
  }, [current, index]);

  // Pauses advance on a timer, not on media events.
  useEffect(() => {
    if (!current || current.kind !== "pause") return undefined;
    const timer = setTimeout(
      () => setIndex((previous) => previous + 1),
      Math.max(current.duration, 0) * 1000,
    );
    return () => clearTimeout(timer);
  }, [current, index, pauseTimerKey]);

  // Presentation-only: how far through a pause segment the timer is, for the
  // global timeline. Playback advancement still comes from the timer above.
  useEffect(() => {
    if (!current || current.kind !== "pause") {
      setPauseElapsed(0);
      return undefined;
    }
    const total = Math.max(current.duration, 0);
    setPauseElapsed(0);
    const startedAt = Date.now();
    const interval = setInterval(() => {
      const elapsed = Math.min((Date.now() - startedAt) / 1000, total);
      setPauseElapsed(elapsed);
    }, 100);
    return () => clearInterval(interval);
  }, [current, index, pauseTimerKey]);

  const effectiveDurations = queue.map((entry, segmentIndex) => {
    if (entry.kind === "pause") {
      const pauseDuration = typeof entry.duration === "number" ? entry.duration : 0;
      return Number.isFinite(pauseDuration) && pauseDuration > 0 ? pauseDuration : 0;
    }
    const preloaded = segmentDurations[segmentIndex];
    if (typeof preloaded === "number" && Number.isFinite(preloaded) && preloaded > 0) {
      return preloaded;
    }
    if (segmentIndex === index && duration > 0) return duration;
    return 0;
  });
  const totalDuration = effectiveDurations.reduce((sum, value) => sum + value, 0);

  function handleEnded() {
    setIndex((previous) => previous + 1);
  }

  function handleTimeUpdate() {
    setCurrentTime(audioRef.current?.currentTime ?? 0);
  }

  function handleAudioError() {
    onErrorRef.current?.("The audio element could not play this clip.");
  }

  // Autoplay was blocked or playback failed to start: stop the presentation
  // so the Press play chip appears and the On Air lamp/video do not run over
  // silent, paused audio.
  function stopPlaybackForFailure(message) {
    playIntentRef.current = false;
    isPlayingRef.current = false;
    setIsPlaying(false);
    syncBackgroundVideo(backgroundRef.current, false);
    if (message) onErrorRef.current?.(message);
  }

  // Presentation state/handlers below are derived from the same <audio> element.

  function handlePlay() {
    if (segmentKindRef.current === "pause" && !playIntentRef.current) return;
    isPlayingRef.current = true;
    setIsPlaying(true);
    syncBackgroundVideo(backgroundRef.current, true);
  }

  function handlePause() {
    if (segmentKindRef.current === "pause") {
      // The audio element pauses for pause segments; follow play intent so the
      // reel and background video stay running during them.
      const running = playIntentRef.current;
      isPlayingRef.current = running;
      setIsPlaying(running);
      syncBackgroundVideo(backgroundRef.current, running);
      return;
    }
    isPlayingRef.current = false;
    setIsPlaying(false);
    syncBackgroundVideo(backgroundRef.current, false);
  }

  function handleLoadedMetadata() {
    const audio = audioRef.current;
    const value = audio?.duration;
    const nextDuration =
      typeof value === "number" && Number.isFinite(value) && value > 0 ? value : 0;
    setDuration(nextDuration);
    if (nextDuration > 0) {
      setSegmentDurations((previous) => {
        if (index >= previous.length) return previous;
        if (previous[index] > 0) return previous;
        const next = previous.slice();
        next[index] = nextDuration;
        return next;
      });
    }
    const pending = pendingSeekRef.current;
    if (audio && pending && pending.index === index) {
      pendingSeekRef.current = null;
      const upper = nextDuration > 0 ? nextDuration : pending.offset;
      const offset = Math.max(0, Math.min(pending.offset, upper));
      try {
        audio.currentTime = offset;
      } catch {
        // Ignore browsers that reject seeking before metadata is ready.
      }
      setCurrentTime(offset);
    }
  }

  function handleAudioVolumeChange() {
    const audio = audioRef.current;
    if (!audio) return;
    setIsMuted(Boolean(audio.muted));
    if (typeof audio.volume === "number" && Number.isFinite(audio.volume)) {
      setVolume(audio.volume);
    }
  }

  function handlePlayPause() {
    const audio = audioRef.current;
    if (!audio) return;
    if (audio.paused) {
      playIntentRef.current = true;
      startAudio(audio, {
        onBlocked: () => {
          stopPlaybackForFailure();
        },
        onError: (message) => stopPlaybackForFailure(message),
      });
    } else {
      playIntentRef.current = false;
      audio.pause();
    }
  }

  function handleVolumeChange(event) {
    const next = Number(event.currentTarget.value);
    if (!Number.isFinite(next)) return;
    const clamped = Math.max(0, Math.min(1, next));
    setVolume(clamped);
    const audio = audioRef.current;
    if (!audio) return;
    audio.volume = clamped;
    if (clamped > 0) {
      if (audio.muted) audio.muted = false;
    } else {
      audio.muted = true;
    }
  }

  function handleToggleMute() {
    setVolumeOpen(true);
    const audio = audioRef.current;
    if (!audio) return;
    if (audio.muted) {
      audio.muted = false;
      if (audio.volume === 0) {
        const restored = volume > 0 ? volume : 0.8;
        audio.volume = restored;
        setVolume(restored);
      }
    } else {
      audio.muted = true;
    }
  }

  function seekToGlobal(targetSeconds) {
    if (queue.length === 0 || totalDuration <= 0) return;
    const clamped = Math.max(0, Math.min(targetSeconds, totalDuration));
    let cumulative = 0;
    let targetIndex = queue.length - 1;
    let targetOffset = 0;
    for (let i = 0; i < queue.length; i++) {
      const segmentDuration = effectiveDurations[i];
      if (clamped < cumulative + segmentDuration || i === queue.length - 1) {
        targetIndex = i;
        targetOffset = Math.max(0, clamped - cumulative);
        break;
      }
      cumulative += segmentDuration;
    }

    const targetEntry = queue[targetIndex];
    if (!targetEntry) return;

    if (targetEntry.kind === "pause") {
      // A global seek landing inside a pause snaps to that pause segment's start.
      pendingSeekRef.current = null;
      setCurrentTime(0);
      setPauseElapsed(0);
      setPauseTimerKey((previous) => previous + 1);
      setIndex(targetIndex);
      return;
    }

    const segmentDuration = effectiveDurations[targetIndex];
    const offset = Math.max(
      0,
      segmentDuration > 0 ? Math.min(targetOffset, segmentDuration) : targetOffset,
    );
    const audio = audioRef.current;
    if (targetIndex === index && targetEntry.kind === "voice") {
      pendingSeekRef.current = null;
      setCurrentTime(offset);
      if (audio && audio.readyState >= 1) {
        try {
          audio.currentTime = offset;
        } catch {
          // Ignore browsers that reject seeking before metadata is ready.
        }
      } else {
        pendingSeekRef.current = { index: targetIndex, offset };
      }
      return;
    }

    pendingSeekRef.current = { index: targetIndex, offset };
    setCurrentTime(offset);
    setIndex(targetIndex);
  }

  function handleGlobalSeek(event) {
    const value = Number(event.currentTarget.value);
    if (!Number.isFinite(value)) return;
    seekToGlobal(value);
  }

  function handleReplayReel() {
    const audio = audioRef.current;
    const first = queue[0];
    pendingSeekRef.current = null;
    playIntentRef.current = true;
    setPauseElapsed(0);
    setPauseTimerKey((previous) => previous + 1);
    setIndex(0);
    setCurrentTime(0);
    if (!first) return;
    if (first.kind !== "voice") {
      if (audio) audio.pause();
      // Replay sets play intent, so a leading pause segment keeps the reel
      // (and background video) running.
      isPlayingRef.current = true;
      setIsPlaying(true);
      syncBackgroundVideo(backgroundRef.current, true);
      return;
    }
    if (!audio || index !== 0) return;
    // Already on the first segment: the queue/index effect will not rerun, so
    // restart the media element directly.
    try {
      audio.currentTime = 0;
    } catch {
      // Ignore browsers that reject seeking before metadata is ready.
    }
    startAudio(audio, {
      onBlocked: () => {
        stopPlaybackForFailure();
      },
      onError: (message) => stopPlaybackForFailure(message),
    });
  }

  const activeWord =
    current && current.kind === "voice" ? activeWordIndex(current.words, currentTime) : -1;

  const isVoice = current?.kind === "voice";
  // While the stream is open the queue may be caught up with the server, so
  // neither endcard is final until the done/error event closes the stream. A
  // failed stream must never show the success "That's a wrap!" endcard: once
  // its received segments are exhausted it gets a neutral stopped state.
  const isEmpty = queueBuilt && queue.length === 0 && !streaming;
  const streamStopped = !current && queue.length > 0 && !streaming && streamFailed;
  const isComplete = !current && queue.length > 0 && !streaming && !streamFailed;
  const showPressPlay = Boolean(isVoice && !isPlaying && currentTime === 0);

  let globalPosition = 0;
  if (queue.length > 0) {
    if (current) {
      const preceding = effectiveDurations
        .slice(0, Math.max(index, 0))
        .reduce((sum, value) => sum + value, 0);
      const segmentDuration = effectiveDurations[index] || 0;
      if (current.kind === "pause") {
        globalPosition = preceding + Math.min(pauseElapsed, segmentDuration);
      } else {
        const played = Math.max(0, currentTime);
        globalPosition =
          preceding + (segmentDuration > 0 ? Math.min(played, segmentDuration) : played);
      }
    } else {
      globalPosition = totalDuration;
    }
  }
  globalPosition = Math.max(0, Math.min(globalPosition, totalDuration || 0));
  const globalFillPercent =
    totalDuration > 0 ? Math.min(100, Math.max(0, (globalPosition / totalDuration) * 100)) : 0;
  const canAdjustGlobal = queueBuilt && queue.length > 0 && totalDuration > 0;
  const globalValueText = `${formatClock(globalPosition)} of ${formatClock(totalDuration)}`;
  const canMute = queueBuilt && queue.length > 0;
  // A muted slider reads as empty without discarding the volume to restore.
  const displayVolume = isMuted ? 0 : volume;
  const displayVolumePercent = Math.round(displayVolume * 100);

  const segmentLabel =
    queue.length > 0
      ? `SEG ${current ? index + 1 : queue.length}/${queue.length}`
      : "SEG 0/0";

  return (
    <section className="reel-player" aria-label="Your reel">
      <div className="reel-stage">
        <video
          ref={backgroundRef}
          className="reel-bg-video"
          src={reelBackground}
          muted
          loop
          playsInline
          aria-hidden="true"
          tabIndex={-1}
        />
        <div className="reel-scrim" aria-hidden="true" />

        <div className="reel-topbar">
          <span className="reel-username">
            <span className="reel-avatar" aria-hidden="true">
              PG
            </span>
            <span className="reel-username-text">peter.griffin</span>
          </span>
          <span className="reel-top-meta">
            {isPlaying ? (
              <span className="reel-lamp reel-lamp-live">
                <span className="reel-lamp-dot" aria-hidden="true" />
                On Air
              </span>
            ) : null}
            <span className="reel-seg-mono">{segmentLabel}</span>
          </span>
        </div>

        {isEmpty || isComplete || streamStopped ? null : (
          <div className="reel-caption" aria-live="polite">
            {current && current.kind === "voice" && current.words.length > 0 ? (
              current.words.map((word, wordIndex) => (
                <span
                  key={`${wordIndex}-${word?.word ?? ""}`}
                  className={
                    wordIndex === activeWord ? "reel-word reel-word-active" : "reel-word"
                  }
                >
                  {word?.word ?? ""}{" "}
                </span>
              ))
            ) : (
              <span className="reel-caption-text">
                {current
                  ? current.kind === "pause"
                    ? "Pause"
                    : current.transcription
                  : streaming
                    ? "Waiting for the next segment…"
                    : ""}
              </span>
            )}
          </div>
        )}

        {showPressPlay ? (
          <button
            type="button"
            className="reel-btn reel-btn-primary reel-press-play"
            onClick={handlePlayPause}
          >
            Press play
          </button>
        ) : null}

        {queueBuilt && (isComplete || isEmpty || streamStopped) ? (
          <div className="reel-endcard" role="status">
            <p className="reel-endcard-text">
              {isEmpty
                ? "No playable audio in this reel."
                : streamStopped
                  ? `${queue.length} segment${queue.length === 1 ? "" : "s"} streamed before the reel stopped.`
                  : `${queue.length} segment${queue.length === 1 ? "" : "s"} aired.`}
            </p>
            {isComplete ? (
              <>
                <p className="reel-endcard-title">That&apos;s a wrap!</p>
                <button
                  type="button"
                  className="reel-btn reel-btn-primary"
                  onClick={handleReplayReel}
                >
                  Replay reel
                </button>
              </>
            ) : null}
          </div>
        ) : null}

        <div className="reel-bottom">
          {!queueBuilt || isEmpty || isComplete ? null : (
            <>
              <div className="reel-controls">
                <button
                  type="button"
                  className="reel-btn reel-btn-icon reel-ctrl-play"
                  onClick={handlePlayPause}
                  aria-label={isPlaying ? "Pause" : "Play"}
                  disabled={!isVoice}
                >
                  {isPlaying ? (
                    <svg viewBox="0 0 24 24" aria-hidden="true" focusable="false">
                      <path d="M7 5h4v14H7zM13 5h4v14h-4z" fill="currentColor" />
                    </svg>
                  ) : (
                    <svg viewBox="0 0 24 24" aria-hidden="true" focusable="false">
                      <path d="M8 5v14l11-7z" fill="currentColor" />
                    </svg>
                  )}
                </button>

                <button
                  type="button"
                  className="reel-btn reel-btn-icon reel-ctrl-replay"
                  onClick={handleReplayReel}
                  aria-label="Replay reel"
                  disabled={!canMute}
                >
                  <svg viewBox="0 0 24 24" aria-hidden="true" focusable="false">
                    <path
                      d="M4 12a8 8 0 1 0 2.34-5.66M4 4v4h4"
                      fill="none"
                      stroke="currentColor"
                      strokeWidth="2.2"
                      strokeLinecap="round"
                      strokeLinejoin="round"
                    />
                  </svg>
                </button>

                <div className={volumeOpen ? "reel-volume reel-volume-open" : "reel-volume"}>
                  <input
                    className="reel-volume-input"
                    type="range"
                    min="0"
                    max="1"
                    step="0.05"
                    value={displayVolume}
                    onChange={handleVolumeChange}
                    disabled={!canMute}
                    aria-label="Volume"
                    aria-valuetext={`${displayVolumePercent}%${isMuted ? " (muted)" : ""}`}
                    style={{ "--reel-fill": `${displayVolumePercent}%` }}
                  />

                  <button
                    type="button"
                    className="reel-btn reel-btn-icon reel-ctrl-mute"
                    onClick={handleToggleMute}
                    aria-label="Mute audio"
                    aria-pressed={isMuted}
                    disabled={!canMute}
                  >
                    {isMuted || volume === 0 ? (
                      <svg viewBox="0 0 24 24" aria-hidden="true" focusable="false">
                        <path d="M4 9h4l5-4v14l-5-4H4z" fill="currentColor" />
                        <path
                          d="M16 9l5 6M21 9l-5 6"
                          fill="none"
                          stroke="currentColor"
                          strokeWidth="2.2"
                          strokeLinecap="round"
                        />
                      </svg>
                    ) : (
                      <svg viewBox="0 0 24 24" aria-hidden="true" focusable="false">
                        <path d="M4 9h4l5-4v14l-5-4H4z" fill="currentColor" />
                        <path
                          d="M16 8.5a5 5 0 0 1 0 7"
                          fill="none"
                          stroke="currentColor"
                          strokeWidth="2.2"
                          strokeLinecap="round"
                        />
                      </svg>
                    )}
                  </button>
                </div>
              </div>
            </>
          )}

          {queueBuilt && !isEmpty ? (
            <div className="reel-global">
              <input
                className="reel-global-input"
                type="range"
                min="0"
                max={totalDuration}
                step="0.05"
                value={globalPosition}
                onChange={handleGlobalSeek}
                disabled={!canAdjustGlobal}
                aria-label="Reel progress"
                aria-valuetext={globalValueText}
                style={{ "--reel-fill": `${globalFillPercent}%` }}
              />
              <span className="reel-time reel-global-time" aria-hidden="true">
                {formatClock(globalPosition)} / {formatClock(totalDuration)}
              </span>
            </div>
          ) : null}

          {queueBuilt && !isEmpty ? (
            <div className="reel-progress">
              <p className="reel-progress-text">
                {current
                  ? `Segment ${index + 1} of ${queue.length}`
                  : streaming
                    ? "Waiting for the next segment…"
                    : streamFailed
                      ? `Reel stopped early (${queue.length} segment${queue.length === 1 ? "" : "s"}).`
                      : `Reel complete (${queue.length} segment${queue.length === 1 ? "" : "s"}).`}
              </p>
            </div>
          ) : null}
        </div>

        <audio
          ref={audioRef}
          className="reel-audio"
          onPlay={handlePlay}
          onPause={handlePause}
          onLoadedMetadata={handleLoadedMetadata}
          onVolumeChange={handleAudioVolumeChange}
          onEnded={handleEnded}
          onTimeUpdate={handleTimeUpdate}
          onError={handleAudioError}
        />
      </div>
    </section>
  );
}

export default ReelPlayer;
