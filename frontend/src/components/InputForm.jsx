import { useState } from "react";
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

function InputForm({ onSubmit }) {
  const [paragraph, setParagraph] = useState("");
  const [fileContent, setFileContent] = useState(null);
  const [submitMessage, setSubmitMessage] = useState("");
  const [isExtracting, setIsExtracting] = useState(false);

  function handleParagraphChange(e) {
    setParagraph(e.target.value);
  }

  function handleFileChange(e) {
    const file = e.target.files[0];
    setFileContent(file ?? null);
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
    <div className="container">
      <h1>User Input Form</h1>
      <form onSubmit={handleSubmit}>
        <label htmlFor="paragraphInput">Enter your paragraph:</label>
        <textarea
          id="paragraphInput"
          value={paragraph}
          onChange={handleParagraphChange}
          placeholder="Type your paragraph here..."
        />

        <label htmlFor="fileUpload">Upload a file:</label>
        <input
          id="fileUpload"
          type="file"
          multiple
          accept=".jpg,.jpeg,.png,.pdf,.ppt,.pptx,.doc,.docx"
          onChange={handleFileChange}
        />

        <button type="submit" disabled={isExtracting}>
          {isExtracting ? "Reading file..." : "Submit"}
        </button>
      </form>

      {submitMessage && (
        <p style={{ marginTop: "20px", color: "#c0392b" }}>{submitMessage}</p>
      )}
    </div>
  );
}

export default InputForm;
