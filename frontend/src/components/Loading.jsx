function Loading({ elapsedSeconds = 0 }) {
  return (
    <div className="loading" role="status" aria-live="polite">
      <p>
        Generating dialogue and audio&hellip; ({elapsedSeconds}s elapsed)
      </p>
    </div>
  );
}

export default Loading;
