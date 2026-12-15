# Vendored PDF.js

Official PDF.js browser build, pinned and served locally so the app makes no
runtime requests to `mozilla.github.io`.

- Version: **7.0.447** (verified from the `pdfjsVersion` build string inside
  `pdf.mjs` and `pdf.worker.mjs`)
- Source:
  - `https://mozilla.github.io/pdf.js/build/pdf.mjs` → `pdf.mjs`
  - `https://mozilla.github.io/pdf.js/build/pdf.worker.mjs` → `pdf.worker.mjs`
  - `https://raw.githubusercontent.com/mozilla/pdf.js/master/LICENSE` → `LICENSE`
- License: Apache-2.0 (see `LICENSE`)

Upgrade all three files together and keep the API and worker versions identical —
PDF.js rejects a version mismatch between `pdf.mjs` and `pdf.worker.mjs`.
