import { useCallback, useEffect, useRef, useState } from "react";
import { generateReel } from "./api/reel";
import InputForm from "./components/InputForm";
import Loading from "./components/Loading";
import ReelPlayer from "./components/ReelPlayer";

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
  const controllerRef = useRef(null);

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

    setReel(null);
    setError(null);
    setStatus("loading");

    try {
      const data = await generateReel(promptContent, { signal: controller.signal });
      if (controller.signal.aborted) return;
      setReel(data);
      setStatus("ready");
    } catch (err) {
      if (err?.name === "AbortError" || controller.signal.aborted) return;
      setError(err);
      setStatus("error");
    }
  }, []);

  const handlePlayerError = useCallback((message) => {
    setError(new Error(message));
  }, []);

  return (
    <div className="app-shell">
      <InputForm onSubmit={handleSubmit} />

      {status === "loading" && <Loading elapsedSeconds={elapsedSeconds} />}

      {error && (
        <div className="error-banner" role="alert">
          <strong>
            {error.stage ? `The ${error.stage} stage failed.` : "Something went wrong."}
          </strong>
          <p>{error.message}</p>
          {error.status ? <p className="error-banner-detail">HTTP {error.status}</p> : null}
        </div>
      )}

      {status === "ready" && reel && <ReelPlayer reel={reel} onError={handlePlayerError} />}
    </div>
  );
}

export default App;
