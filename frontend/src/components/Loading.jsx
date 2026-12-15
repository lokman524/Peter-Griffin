import "./Loading.css";

function Loading({ elapsedSeconds = 0 }) {
  return (
    <div className="loading" role="status" aria-live="polite">
      <div className="test-card" aria-hidden="true">
        <div className="test-card-top">
          <span className="test-card-lamp">
            <span className="test-card-lamp-dot" />
            On Air
          </span>
          <span className="test-card-channel">CH 01 &middot; Test card</span>
        </div>

        <div className="test-card-screen">
          <div className="test-card-bars">
            <span className="test-card-bar test-card-bar-cream" />
            <span className="test-card-bar test-card-bar-mustard" />
            <span className="test-card-bar test-card-bar-tomato" />
            <span className="test-card-bar test-card-bar-teal" />
            <span className="test-card-bar test-card-bar-ink" />
            <span className="test-card-bar test-card-bar-cream" />
            <span className="test-card-bar test-card-bar-mustard" />
          </div>
          <div className="test-card-sweep" />
          <div className="test-card-scanlines" />
          <div className="test-card-center">
            <span className="test-card-kicker">Please stand by</span>
            <p className="test-card-title">Tuning in&hellip;</p>
          </div>
        </div>

        <div className="test-card-bottom">
          <span className="test-card-elapsed" aria-hidden="true">
            {elapsedSeconds}s elapsed
          </span>
        </div>
      </div>

      <p className="loading-status">
        Generating your reel. This usually takes 1&ndash;3 minutes.
      </p>
      <p className="loading-helper">
        Writing dialogue, voicing lines, and aligning captions.
      </p>
      <p className="loading-note">
        You can keep writing; resubmitting cancels the current run.
      </p>
    </div>
  );
}

export default Loading;
