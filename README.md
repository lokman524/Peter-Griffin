# Peter Griffin - Text-to-Speech Video Generator

A full-stack application that converts text content into spoken dialogue with synchronized video output, featuring the voice of Peter Griffin from Family Guy.

## Features

- **PDF Text Extraction**: Upload PDF documents and extract text content
- **Text-to-Speech**: Convert text to speech using Coqui TTS with Peter Griffin's voice
- **Video Generation**: Create synchronized video with the generated speech
- **Web Interface**: User-friendly React-based frontend
- **RESTful API**: Spring Boot backend for processing requests

## Tech Stack

- **Frontend**: React, Vite
- **Backend**: Spring Boot (Java)
- **Text-to-Speech**: Coqui TTS
- **Containerization**: Docker, Docker Compose
- **Build Tools**: Gradle (Backend), npm (Frontend)

## Getting Started

### Prerequisites

- Docker Desktop (for the backend + TTS services)
- JDK 17 (only if you run the backend outside Docker)
- Node.js 22+ and npm (frontend)
- An `OPENCODE_API_KEY` in a root `.env` (copy `.env.example`)

The backend splits text into dialogue with **OpenCode Go**, an OpenAI-compatible
chat API. Create a personal key in the OpenCode Console (Account → Personal API
keys) — it looks like `oc_sk_...` and is shown only once — and put it in `.env` as
`OPENCODE_API_KEY`. The default model `deepseek-v4.1-flash` is covered by Go;
override it with `OPENCODE_MODEL` and the endpoint with `OPENCODE_CHAT_URL`
(default `https://opencode.ai/inference/go/openai/v1/chat/completions`). Only
Go/paid models are usable: free-tier chat models answer `403` to external clients.

### Run the stack

```bash
cp .env.example .env        # then set OPENCODE_API_KEY
docker compose up -d        # backend on :8080, TTS API on :8000

npm run setup               # frontend deps
npm run dev                 # frontend on :5173
```

### Verify

```bash
npm run doctor   # repo/toolchain consistency
npm run check    # frontend lint+build, backend tests, python syntax
npm run smoke    # probe the running stack
```

### Development

#### Backend (`backend/backend`)

```bash
cd backend/backend
./gradlew bootRun
```

#### Frontend (`frontend`)

```bash
npm run dev
```

## API Endpoints

- `GET /` (backend) - health check only if a mapping exists; TTS service root returns status
- `POST /api/v1/reel/generate_reel` - generate dialogues + audio + word timings for a prompt
- `GET http://localhost:8000/?text=...` - synthesize a single line to WAV

## Project Structure

```
.
├── backend/                 # Spring Boot backend
│   ├── src/
│   │   ├── main/java/org/petergriffin/backend/
│   │   │   ├── config/     # Configuration classes
│   │   │   ├── dialogue/   # Dialogue management
│   │   │   ├── reel/       # Video reel generation
│   │   │   ├── sequence/   # Text sequence processing
│   │   │   ├── video/      # Video processing
│   │   │   └── voice/      # Voice processing
│   │   └── resources/      # Configuration files
├── frontend/               # React frontend
│   ├── public/             # Static files
│   └── src/
│       ├── components/     # React components
│       ├── App.jsx         # Main App component
│       └── main.jsx        # Entry point
├── voice_service/          # FastAPI + Coqui XTTS v2 (tts-api)
├── scripts/                # check / doctor / smoke / deploy / rollback
├── docs/                   # PROJECT_MAP, RELEASE, specs/<feature> artifacts
├── AGENTS.md               # agent contract: commands, conventions, rules
└── compose.yaml            # Docker Compose configuration
```

See `docs/PROJECT_MAP.md` for the request flow and `AGENTS.md` for the
verification commands the coding agents use.

## Contributing

1. Fork the repository
2. Create your feature branch (`git checkout -b feature/AmazingFeature`)
3. Commit your changes (`git commit -m 'Add some AmazingFeature'`)
4. Push to the branch (`git push origin feature/AmazingFeature`)
5. Open a Pull Request

## License

Distributed under the MIT License. See `LICENSE` for more information.

## Acknowledgments

- Coqui TTS for the text-to-speech engine
- Mozilla's PDF.js for PDF text extraction