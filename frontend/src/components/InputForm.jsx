import { useRef, useState } from "react";
import "./InputForm.css";

const PDF_MIME_TYPE = "application/pdf";

let pdfjsModulePromise = null;

function assetPrefix() {
  const base = import.meta.env.BASE_URL || "/";
  return base.endsWith("/") ? base : `${base}/`;
}

/** Lazily load the locally vendored PDF.js build and point it at the local worker. */
function loadPdfJs() {
  if (!pdfjsModulePromise) {
    const prefix = assetPrefix();
    pdfjsModulePromise = import(/* @vite-ignore */ `${prefix}pdfjs/pdf.mjs`)
      .then((pdfjsLib) => {
        pdfjsLib.GlobalWorkerOptions.workerSrc = `${prefix}pdfjs/pdf.worker.mjs`;
        return pdfjsLib;
      })
      .catch((err) => {
        pdfjsModulePromise = null;
        throw err;
      });
  }
  return pdfjsModulePromise;
}

function isPdfFile(file) {
  if (!file) return false;
  const name = typeof file.name === "string" ? file.name.toLowerCase() : "";
  return name.endsWith(".pdf") || file.type === PDF_MIME_TYPE;
}

function itemsToText(items) {
  let text = "";
  for (const item of items) {
    if (typeof item.str !== "string") continue;
    text += item.str;
    if (item.hasEOL) {
      text += "\n";
    } else if (item.str && !/\s$/.test(item.str)) {
      text += " ";
    }
  }
  return text
    .replace(/\r\n?/g, "\n")
    .replace(/[\u00a0\u2007\u202f]/g, " ")
    .replace(/[ \t]+/g, " ")
    .replace(/ *\n */g, "\n")
    .replace(/\n{3,}/g, "\n\n")
    .trim();
}

/** Extract the text of an attached PDF in the browser (PDF.js is vendored under /pdfjs). */
async function extractPdfText(file) {
  if (!isPdfFile(file)) {
    throw new Error("Only PDF files can be read in the browser");
  }
  const pdfjsLib = await loadPdfJs();
  const data = new Uint8Array(await file.arrayBuffer());
  let loadingTask;
  try {
    loadingTask = pdfjsLib.getDocument({ data });
    const pdf = await loadingTask.promise;
    const pages = [];
    for (let currentPage = 1; currentPage <= pdf.numPages; currentPage++) {
      const page = await pdf.getPage(currentPage);
      const textContent = await page.getTextContent();
      pages.push(itemsToText(textContent.items));
      page.cleanup();
    }
    return pages.filter(Boolean).join("\n\n").trim();
  } finally {
    if (loadingTask) {
      await loadingTask.destroy().catch(() => {});
    }
  }
}

function pdfErrorMessage(err) {
  switch (err?.name) {
    case "PasswordException":
      return "it is password-protected. Remove the password and try again";
    case "InvalidPDFException":
      return "it is not a valid PDF or the file is damaged";
    case "MissingPDFException":
      return "the file could not be opened";
    default:
      return err?.message || "the file could not be read";
  }
}

const EXAMPLES = [
  "Peter and Stewie argue about which breakfast cereal deserves the top shelf.",
  "Lois explains this week's strangest news story to Peter at the kitchen table.",
  "Peter and Stewie quiz each other on Quahog trivia.",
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
    if (!file) {
      setFileContent(null);
      return;
    }
    if (!isPdfFile(file)) {
      setSubmitMessage(`${file.name} is not a PDF. PDF only — choose a .pdf file.`);
      if (fileInputRef.current) {
        fileInputRef.current.value = "";
      }
      return;
    }
    setFileContent(file);
    setSubmitMessage("");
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
            `Could not find selectable text in ${fileContent.name}. It may be a scanned or image-only PDF — paste the text instead.`,
          );
          return;
        }
        promptContent = [promptContent, extractedText].filter(Boolean).join("\n\n");
      } catch (err) {
        setSubmitMessage(`Could not read ${fileContent.name}: ${pdfErrorMessage(err)}.`);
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
      <div className="composer-clapper" aria-hidden="true" />
      <header className="composer-header">
        <h2 className="composer-title" id="composer-title">
          <span className="composer-title-mark">Write a Family Guy scene</span>
        </h2>
        <p className="composer-sub">
          Paste notes, pick a scene starter, or drop a PDF. We turn it into Peter, Stewie
          and Lois lines and voice every one.
        </p>
      </header>

      <form className="composer-form" onSubmit={handleSubmit}>
        <div className="field">
          <label className="composer-label" htmlFor="paragraphInput">
            Your scene idea or notes
          </label>
          <textarea
            id="paragraphInput"
            ref={textareaRef}
            className="composer-textarea"
            value={paragraph}
            onChange={handleParagraphChange}
            placeholder="Paste an article, outline a cutaway gag, or describe a Peter and Stewie scene…"
            aria-describedby={`paragraph-hint paragraph-count${
              submitMessage ? " form-error" : ""
            }`}
            aria-invalid={Boolean(submitMessage)}
          />
          <div className="field-meta">
            <p className="field-hint" id="paragraph-hint">
              Paste text, pick a scene starter, or attach a PDF.
            </p>
            <span id="paragraph-count" className="char-count">
              {paragraph.length} characters
            </span>
          </div>
        </div>

        <div className="examples" role="group" aria-labelledby="examples-label">
          <p className="examples-label" id="examples-label">
            Try a scene starter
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
              accept=".pdf,application/pdf"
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
          <span>{isExtracting ? "Reading file…" : "Record my reel"}</span>
        </button>
      </form>
    </section>
  );
}

export default InputForm;
