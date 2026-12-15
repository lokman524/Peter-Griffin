import { useCallback, useEffect, useRef, useState } from "react";
import { generateReelStream } from "./api/reel";
import InputForm from "./components/InputForm";
import Loading from "./components/Loading";
import ReelPlayer from "./components/ReelPlayer";
import logoImage from "./assets/characters/family-guy-logo.png";
import groupImage from "./assets/characters/family-guy-group.png";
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
    <div className="app" id="top">
      <header className="site-header">
        <div className="header-inner">
          <a className="brand" href="#top" aria-label="Family Guy Reel Studio, back to top">
            <img className="brand-logo" src={logoImage} alt="Family Guy" />
          </a>
          <div className="header-meta">
            <span className="studio-tag">Reel Studio</span>
            <span className="channel-bug">
              <svg
                className="channel-tv"
                viewBox="0 0 48 48"
                aria-hidden="true"
                focusable="false"
              >
                <path className="tv-antenna" d="M17 15 9 5M31 15l8-10" />
                <circle className="tv-tip" cx="9" cy="5" r="3.2" />
                <circle className="tv-tip" cx="39" cy="5" r="3.2" />
                <rect className="tv-body" x="3" y="13" width="42" height="31" rx="8" />
                <rect className="tv-screen" x="9" y="19" width="30" height="22" rx="3" />
                <path className="tv-play" d="M21 24l8 6-8 6z" />
                <circle className="tv-knob" cx="41" cy="40" r="2" />
              </svg>
              <span className="channel-bug-text">
                <span className="channel-num">CH 5</span>
                <span className="channel-place">Quahog Cable Access</span>
              </span>
            </span>
          </div>
        </div>
      </header>

      <main>
        <section className="hero" aria-labelledby="hero-title">
          <div className="hero-inner">
            <div className="hero-copy">
              <div className="hero-logo-plate">
                <img
                  className="hero-logo"
                  src={logoImage}
                  alt="Family Guy"
                  width="3840"
                  height="2160"
                />
              </div>
              <h1 className="hero-title" id="hero-title">
                Turn your notes into a Family Guy reel.
              </h1>
              <p className="hero-sub">
                Paste an idea or drop a PDF and get a voiced Peter, Stewie and Lois scene
                with live, word-by-word captions.
              </p>
              <div className="hero-actions">
                <a className="btn hero-cta" href="#script-desk">
                  Write your scene
                </a>
                <a className="btn hero-cta-secondary" href="#how-it-works">
                  How it works
                </a>
              </div>
            </div>

            <div className="hero-cast">
              <div className="hero-sun" aria-hidden="true" />
              <img
                className="hero-cast-img"
                src={groupImage}
                alt="The Griffin family: Meg, Lois, Peter, Chris, Stewie and Brian"
                width="1000"
                height="1000"
              />
            </div>
          </div>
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
          <div className="desk" id="script-desk">
            <InputForm onSubmit={handleSubmit} />
          </div>

          <div className="monitor">
            <div className="monitor-set">
              <div className="monitor-antenna" aria-hidden="true">
                <svg viewBox="0 0 140 52" focusable="false">
                  <path d="M70 50 30 12M70 50l40-38" />
                  <circle cx="30" cy="12" r="8" />
                  <circle cx="110" cy="12" r="8" />
                </svg>
              </div>

              <div className="monitor-screen" data-impeccable-ignore="nested-cards">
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
                    <div className="slate-top">
                      <img
                        className="slate-logo"
                        src={logoImage}
                        alt="Family Guy"
                        width="3840"
                        height="2160"
                      />
                      <span className="slate-channel">CH 5</span>
                    </div>
                    <div className="slate-art" aria-hidden="true">
                      <div className="slate-sun" />
                      <img
                        className="slate-group"
                        src={groupImage}
                        alt=""
                        width="1000"
                        height="1000"
                      />
                    </div>
                    <div className="slate-copy">
                      <p className="stage-idle-label">Your Family Guy reel plays here</p>
                      <p className="stage-idle-sub">
                        Write a scene on the script desk and press Record my reel.
                      </p>
                    </div>
                    <ul className="stage-hints">
                      <li>Write a scene or drop a PDF on the desk.</li>
                      <li>We draft and voice Peter, Stewie and Lois.</li>
                      <li>Press play and follow the live captions.</li>
                    </ul>
                  </div>
                )}
              </div>

              <div className="monitor-panel" aria-hidden="true">
                <span className="monitor-tag">CH 5</span>
                <span className="monitor-speaker" />
                <span className="monitor-knobs">
                  <span className="monitor-knob monitor-knob-yellow" />
                  <span className="monitor-knob monitor-knob-red" />
                </span>
              </div>
            </div>
          </div>
        </section>

        <section className="how-it-works" id="how-it-works" aria-labelledby="how-it-works-title">
          <div className="rundown">
            <header className="rundown-head">
              <h2 className="how-it-works-title" id="how-it-works-title">
                How it works
              </h2>
              <span className="rundown-channel">Tonight on CH 5</span>
            </header>
            <ol className="rundown-list">
              <li className="rundown-slot">
                <span className="rundown-cue">Cue 1</span>
                <h3>Set the scene</h3>
                <p>
                  Paste a Family Guy scene idea, news story or cutaway gag — or attach a PDF
                  and we read its text.
                </p>
              </li>
              <li className="rundown-slot">
                <span className="rundown-cue">Cue 2</span>
                <h3>The gang records it</h3>
                <p>
                  Your notes become a Peter, Stewie or Lois back-and-forth, each line voiced
                  in turn with word-level caption timing.
                </p>
              </li>
              <li className="rundown-slot">
                <span className="rundown-cue">Cue 3</span>
                <h3>Watch with live captions</h3>
                <p>
                  Press play on the monitor and follow the active word as it lights up on
                  air in Quahog.
                </p>
              </li>
            </ol>
          </div>
        </section>
      </main>

      <footer className="site-footer">
        <div className="footer-bars" aria-hidden="true">
          <span />
          <span />
          <span />
          <span />
          <span />
          <span />
          <span />
        </div>
        <div className="footer-inner">
          <div className="footer-signoff">
            <img
              className="footer-logo"
              src={logoImage}
              alt="Family Guy"
              width="3840"
              height="2160"
            />
            <div className="footer-signoff-text">
              <p className="footer-station">Quahog Cable Access, Channel 5</p>
              <p className="footer-place">Quahog, Rhode Island</p>
            </div>
          </div>
          <p className="footer-goodnight">Good night, Quahog.</p>
          <p className="footer-note">Family Guy Reel Studio, local demo</p>
        </div>
      </footer>
    </div>
  );
}

export default App;
