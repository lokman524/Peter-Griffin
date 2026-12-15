import { useRef, useState } from "react";
import "./InputForm.css";
import * as pdfjsLib from 'https://mozilla.github.io/pdf.js/build/pdf.mjs';

pdfjsLib.GlobalWorkerOptions.workerSrc = 'https://mozilla.github.io/pdf.js/build/pdf.worker.mjs';

/** Extract the text of an attached PDF in the browser (pdf.js comes from the CDN). */
async function extractPdfText(file) {
  const url = URL.createObjectURL(file);
  try {
    const pdf = await pdfjsLib.getDocument(url).promise;
    const pages = [];
    for (let currentPage = 1; currentPage <= pdf.numPages; currentPage++) {
      const page = await pdf.getPage(currentPage);
      const textContent = await page.getTextContent();
      pages.push(textContent.items.map((item) => item.str).join(''));
    }
    return pages.join('\n').trim();
  } finally {
    URL.revokeObjectURL(url);
  }
}

const EXAMPLES = [
  "Quiz round: three silly questions about breakfast foods.",
  "Weather bulletin: a surprise mustard fog rolls into town.",
  "Monologue: the studio coffee machine goes on strike.",
];

function InputForm({ onSubmit }) {
  const [paragraph, setParagraph] = useState("");
  const [fileContent, setFileContent] = useState(null);
  const [submitMessage, setSubmitMessage] = useState("");
  const [isExtracting, setIsExtracting] = useState(false);
  const [isDragging, setIsDragging] = useState(false);
  const textareaRef = useRef(null);
  const fileInputRef = useRef(null);

  function handleParagraphChange(e) {
    setParagraph(e.target.value);
  }

  function acceptFile(file) {
    setFileContent(file ?? null);
  }

  function handleFileChange(e) {
    acceptFile(e.target.files[0]);
  }

  function handleRemoveFile() {
    setFileContent(null);
    if (fileInputRef.current) {
      fileInputRef.current.value = "";
    }
  }

  function handleExampleClick(example) {
    setParagraph(example);
    textareaRef.current?.focus();
  }

  function handleDragOver(e) {
    e.preventDefault();
    setIsDragging(true);
  }

  function handleDragLeave(e) {
    if (e.currentTarget.contains(e.relatedTarget)) return;
    setIsDragging(false);
  }

  function handleDrop(e) {
    e.preventDefault();
    setIsDragging(false);
    if (e.dataTransfer.files?.length) acceptFile(e.dataTransfer.files[0]);
  }

  async function handleSubmit(e) {
    e.preventDefault();

    if (!paragraph.trim() && !fileContent) {
      setSubmitMessage("Please enter a paragraph or attach a file before submitting.");
      return;
    }

    setSubmitMessage("");
    let promptContent = paragraph.trim();

    if (fileContent) {
      setIsExtracting(true);
      try {
        const extractedText = await extractPdfText(fileContent);
        if (!extractedText) {
          setSubmitMessage(
            `Could not find any text in ${fileContent.name}. Only PDF text can be read in the browser.`,
          );
          return;
        }
        promptContent = [promptContent, extractedText].filter(Boolean).join("\n\n");
      } catch (err) {
        setSubmitMessage(
          `Could not read ${fileContent.name}: ${err?.message ?? err}. Only PDF text can be read in the browser.`,
        );
        return;
      } finally {
        setIsExtracting(false);
      }
    }

    if (!promptContent) {
      setSubmitMessage("Please enter a paragraph or attach a file before submitting.");
      return;
    }

    onSubmit(promptContent);
  }

  return (
    <section className="composer" aria-labelledby="composer-title">
      <header className="composer-header">
        <p className="composer-overline">Script desk</p>
        <h2 className="composer-title" id="composer-title">
          Write your episode
        </h2>
        <p className="composer-sub">
          Paste notes, pick an example, or drop a PDF. We turn it into lines and voice
          every one.
        </p>
      </header>

      <form className="composer-form" onSubmit={handleSubmit}>
        <div className="field">
          <label className="composer-label" htmlFor="paragraphInput">
            Your notes or scene idea
          </label>
          <textarea
            id="paragraphInput"
            ref={textareaRef}
            className="composer-textarea"
            value={paragraph}
            onChange={handleParagraphChange}
            placeholder="Paste an article, outline a scene, or describe the episode…"
            aria-describedby={`paragraph-hint paragraph-count${
              submitMessage ? " form-error" : ""
            }`}
            aria-invalid={Boolean(submitMessage)}
          />
          <div className="field-meta">
            <p className="field-hint" id="paragraph-hint">
              Paste text, drop a script idea, or attach a PDF.
            </p>
            <span id="paragraph-count" className="char-count">
              {paragraph.length} characters
            </span>
          </div>
        </div>

        <div className="examples" role="group" aria-labelledby="examples-label">
          <p className="examples-label" id="examples-label">
            Try an example
          </p>
          {EXAMPLES.map((example) => (
            <button
              key={example}
              type="button"
              className="chip"
              onClick={() => handleExampleClick(example)}
            >
              {example}
            </button>
          ))}
        </div>

        <div
          className={`dropzone-wrap${isDragging ? " is-dragging" : ""}`}
          onDragOver={handleDragOver}
          onDragLeave={handleDragLeave}
          onDrop={handleDrop}
        >
          <label className="dropzone" htmlFor="fileUpload">
            <input
              id="fileUpload"
              ref={fileInputRef}
              className="sr-only"
              type="file"
              multiple
              accept=".jpg,.jpeg,.png,.pdf,.ppt,.pptx,.doc,.docx"
              onChange={handleFileChange}
            />
            <span className="dropzone-icon" aria-hidden="true">
              <svg viewBox="0 0 24 24" focusable="false">
                <path
                  d="M7 3h7l4 4v14H7z"
                  fill="none"
                  stroke="currentColor"
                  strokeWidth="2"
                  strokeLinejoin="round"
                />
                <path
                  d="M14 3v4h4"
                  fill="none"
                  stroke="currentColor"
                  strokeWidth="2"
                  strokeLinejoin="round"
                />
              </svg>
            </span>
            <span className="dropzone-copy">
              <span className="dropzone-title">
                Drop a PDF here or <span className="dropzone-browse">browse</span>
              </span>
              <span className="dropzone-note">
                PDF only — we read its text in your browser.
              </span>
            </span>
          </label>
        </div>

        {fileContent && (
          <div className="file-chip">
            <svg
              className="file-chip-icon"
              viewBox="0 0 24 24"
              aria-hidden="true"
              focusable="false"
            >
              <path
                d="M7 3h7l4 4v14H7z"
                fill="none"
                stroke="currentColor"
                strokeWidth="2"
                strokeLinejoin="round"
              />
              <path
                d="M14 3v4h4"
                fill="none"
                stroke="currentColor"
                strokeWidth="2"
                strokeLinejoin="round"
              />
            </svg>
            <span className="file-chip-name" title={fileContent.name}>
              {fileContent.name}
            </span>
            <button
              type="button"
              className="file-chip-remove"
              aria-label="Remove attached file"
              onClick={handleRemoveFile}
            >
              <svg viewBox="0 0 24 24" aria-hidden="true" focusable="false">
                <path
                  d="M6 6l12 12M18 6L6 18"
                  fill="none"
                  stroke="currentColor"
                  strokeWidth="3"
                  strokeLinecap="round"
                />
              </svg>
            </button>
          </div>
        )}

        {submitMessage && (
          <p id="form-error" className="form-error" role="alert">
            {submitMessage}
          </p>
        )}

        <button
          type="submit"
          className="btn btn-primary composer-cta"
          disabled={isExtracting}
          aria-busy={isExtracting}
        >
          <svg className="cta-icon" viewBox="0 0 24 24" aria-hidden="true" focusable="false">
            <path d="M5 3.5v17l15-8.5z" />
          </svg>
          <span>{isExtracting ? "Reading file…" : "Generate my reel"}</span>
        </button>
      </form>
    </section>
  );
}

export default InputForm;
