import logoImage from "../assets/characters/family-guy-logo.png";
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
          <span className="test-card-channel">CH 5 &middot; Quahog</span>
        </div>

        <div className="test-card-screen">
          <div className="test-card-bars">
            <span className="test-card-bar test-card-bar-blue" />
            <span className="test-card-bar test-card-bar-cream" />
            <span className="test-card-bar test-card-bar-yellow" />
            <span className="test-card-bar test-card-bar-grass" />
            <span className="test-card-bar test-card-bar-orange" />
            <span className="test-card-bar test-card-bar-red" />
            <span className="test-card-bar test-card-bar-teal" />
          </div>
          <div className="test-card-sweep" />
          <div className="test-card-scanlines" />
          <div className="test-card-center">
            <img
              className="test-card-logo"
              src={logoImage}
              alt=""
              width="3840"
              height="2160"
            />
            <p className="test-card-title">Please stand by</p>
            <span className="test-card-sub">Quahog Cable Access is taping your reel</span>
          </div>
        </div>

        <div className="test-card-bottom">
          <span className="test-card-elapsed">{elapsedSeconds}s elapsed</span>
        </div>
      </div>

      <p className="loading-status">
        Peter and the gang are recording your reel. This usually takes less than 1 minute.
      </p>
      <p className="loading-note">
        You can keep writing; resubmitting cancels the current run.
      </p>
    </div>
  );
}

export default Loading;
