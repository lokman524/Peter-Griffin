import { useCallback, useEffect, useRef, useState } from "react";
import { generateReelStream } from "./api/reel";
import InputForm from "./components/InputForm";
import Loading from "./components/Loading";
import ReelPlayer from "./components/ReelPlayer";
import "./App.css";

/**
 * Owns the reel request lifecycle. The UI states are:
 *   idle    — nothing requested yet
 *   loading — request in flight (elapsed counter visible)
 *   error   — request or playback failed (banner visible)
 *   ready   — a reel payload is available for ReelPlayer
 */
function App() {
  const [status, setStatus] = useState("idle");
  const [reel, setReel] = useState(null);
  const [error, setError] = useState(null);
  const [elapsedSeconds, setElapsedSeconds] = useState(0);
  const [streaming, setStreaming] = useState(false);
  const [streamFailed, setStreamFailed] = useState(false);
  const [streamKey, setStreamKey] = useState(0);
  const controllerRef = useRef(null);
  const runIdRef = useRef(0);
  const dialoguesRef = useRef([]);
  const segmentsRef = useRef(new Map());

  // Cancel whatever is in flight when the app unmounts.
  useEffect(() => () => controllerRef.current?.abort(), []);

  // Elapsed-seconds counter, only while a request is running.
  useEffect(() => {
    if (status !== "loading") return undefined;
    const startedAt = Date.now();
    setElapsedSeconds(0);
    const timer = setInterval(() => {
      setElapsedSeconds(Math.floor((Date.now() - startedAt) / 1000));
    }, 1000);
    return () => clearInterval(timer);
  }, [status]);

  const handleSubmit = useCallback(async (promptContent) => {
    controllerRef.current?.abort();
    const controller = new AbortController();
    controllerRef.current = controller;
    const runId = runIdRef.current + 1;
    runIdRef.current = runId;
    dialoguesRef.current = [];
    segmentsRef.current = new Map();

    setReel(null);
    setError(null);
    setStatus("loading");
    setStreaming(true);
    setStreamFailed(false);
    setStreamKey(runId);

    const isActive = () => runIdRef.current === runId && !controller.signal.aborted;
    let receivedSegment = false;

    const buildReel = () => {
      const ordered = [...segmentsRef.current.entries()]
        .sort(([left], [right]) => left - right)
        .map(([, element]) => element);
      return {
        dialogues: dialoguesRef.current,
        videoData: { sequence: { sequenceElements: ordered } },
      };
    };

    const showReadyReel = () => {
      setReel(buildReel());
      setStatus((previous) => (previous === "loading" ? "ready" : previous));
    };

    try {
      await generateReelStream(promptContent, {
        signal: controller.signal,
        onDialogues: (dialogues) => {
          if (!isActive()) return;
          dialoguesRef.current = dialogues;
        },
        onSegment: (index, element) => {
          if (!isActive()) return;
          const key =
            typeof index === "number" && Number.isFinite(index)
              ? index
              : segmentsRef.current.size;
          segmentsRef.current.set(key, element);
          receivedSegment = true;
          showReadyReel();
        },
        onDone: () => {
          if (!isActive()) return;
          setStreaming(false);
          setStreamFailed(false);
          if (!receivedSegment) showReadyReel();
        },
      });
      if (!isActive()) return;
      setStreaming(false);
      setStreamFailed(false);
      if (!receivedSegment) showReadyReel();
    } catch (err) {
      if (err?.name === "AbortError" || controller.signal.aborted) return;
      if (runIdRef.current !== runId) return;
      setStreaming(false);
      setStreamFailed(true);
      setError(err);
      if (!receivedSegment) {
        setReel(null);
        setStatus("error");
      }
    }
  }, []);

  const handlePlayerError = useCallback((message) => {
    setError(new Error(message));
  }, []);

  return (
    <div className="app">
      <header className="site-header">
        <div className="brand">
          <svg className="brand-mark" viewBox="0 0 48 48" aria-hidden="true" focusable="false">
            <path className="mark-antenna" d="M18 16 10 6M30 16l8-10" />
            <circle className="mark-tip" cx="10" cy="6" r="3" />
            <circle className="mark-tip" cx="38" cy="6" r="3" />
            <rect className="mark-body" x="3" y="14" width="42" height="30" rx="7" />
            <rect className="mark-screen" x="9" y="20" width="30" height="18" rx="3" />
            <path className="mark-play" d="M21 24l9 5-9 5z" />
            <circle className="mark-knob" cx="41" cy="38" r="2" />
          </svg>
          <span className="brand-wordmark">Peter Griffin</span>
          <span className="brand-badge">Reel Studio</span>
        </div>
      </header>

      <main>
        <section className="hero" aria-labelledby="hero-title">
          <p className="hero-overline">Late-night cartoon reel studio</p>
          <h1 className="hero-title" id="hero-title">
            Turn notes into a late-night reel.
          </h1>
          <p className="hero-sub">
            Paste an idea or drop a PDF and get a voiced reel with live, word-by-word
            captions.
          </p>
        </section>

        {error && (
          <div className="error-banner" role="alert">
            <strong>
              {error.stage ? `The ${error.stage} stage failed.` : "Something went wrong."}
            </strong>
            <p>{error.message}</p>
            {error.status ? <p className="error-banner-detail">HTTP {error.status}</p> : null}
          </div>
        )}

        <section className="workspace" aria-label="Reel workspace">
          <div className="desk">
            <InputForm onSubmit={handleSubmit} />
          </div>

          <div className="monitor">
            {status === "loading" && <Loading elapsedSeconds={elapsedSeconds} />}

            {status === "ready" && reel && (
              <ReelPlayer
                reel={reel}
                onError={handlePlayerError}
                streaming={streaming}
                streamFailed={streamFailed}
                streamKey={streamKey}
              />
            )}

            {status !== "loading" && !(status === "ready" && reel) && (
              <div className="stage-empty">
                <div className="stage-antenna" aria-hidden="true">
                  <svg viewBox="0 0 120 36" focusable="false">
                    <path d="M60 36 32 8M60 36l28-28" />
                    <circle cx="32" cy="8" r="5" />
                    <circle cx="88" cy="8" r="5" />
                  </svg>
                </div>
                <div className="stage-screen">
                  <div className="stage-bars" aria-hidden="true">
                    <span />
                    <span />
                    <span />
                    <span />
                    <span />
                  </div>
                  <p className="stage-idle-label">Your reel plays here</p>
                </div>
                <ul className="stage-hints">
                  <li>Write a script or drop a PDF on the desk.</li>
                  <li>We write the dialogue and voice every line.</li>
                  <li>Press play and follow the live captions.</li>
                </ul>
              </div>
            )}
          </div>
        </section>

        <section className="how-it-works" aria-labelledby="how-it-works-title">
          <h2 className="how-it-works-title" id="how-it-works-title">
            How it works
          </h2>
          <ol className="how-it-works-list">
            <li className="how-card">
              <span className="how-step">01</span>
              <h3>Write or drop a PDF</h3>
              <p>
                Paste an episode idea, quiz round or bulletin — or attach a PDF and we read
                its text.
              </p>
            </li>
            <li className="how-card">
              <span className="how-step">02</span>
              <h3>We write + voice the dialogue</h3>
              <p>
                Your notes become lines, each voiced in turn with word-level caption
                timing.
              </p>
            </li>
            <li className="how-card">
              <span className="how-step">03</span>
              <h3>Watch with live captions</h3>
              <p>
                Press play on the monitor and follow the active word as it lights up on
                air.
              </p>
            </li>
          </ol>
        </section>
      </main>

      <footer className="site-footer">
        <p>Original studio motifs: TV bezel, test bars, halftone and scanlines.</p>
        <p>Built for local demo.</p>
      </footer>
    </div>
  );
}

export default App;
