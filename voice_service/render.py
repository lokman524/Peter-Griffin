"""Fast server-side reel MP4 renderer (Pillow + PyAV).

Turns the reel payload the backend holds in memory into a downloadable MP4
without a browser:

- validates the payload (allowlisted background, sane speed, element/duration
  caps; never accepts caller-supplied paths),
- decodes every line's base64 WAV with soundfile and joins them with pause
  silences on one mono timeline,
- applies the playback speed per voice clip (pitch-preserving time-stretch via
  librosa when ``preserve_pitch`` is true, tape-speed resampling otherwise),
  inserting pause silences at their original wall-clock length (matching the
  player) and scaling only voice durations/word timestamps by ``1 / speed``,
- composites the background clip, the reel scrim, the active speaker portrait
  and word-highlighted captions frame by frame,
- encodes H.264 (libx264, yuv420p) + AAC into a faststart MP4,
- stops promptly on an optional cancellation event, removing its temp files.

Only the clean reel stage is drawn: no topbar, controls, progress bar or
endcard.  Assets are read from the read-only ``RENDER_ASSETS_DIR`` mount and
the bundled caption font; a missing asset is a service-unavailable error.
"""

from __future__ import annotations

import base64
import binascii
import io
import math
import os
import shutil
import tempfile
from collections import OrderedDict
from fractions import Fraction
from pathlib import Path
from typing import Any

import av
import numpy as np
import soundfile as sf
from PIL import Image, ImageDraw, ImageFont

# Output contract (matches the frontend reel stage aspect ratio).
WIDTH = 480
HEIGHT = 854
FPS = 30

# Playback speed bounds and payload caps.
DEFAULT_SPEED = 1.5
MIN_SPEED = 1.0
MAX_SPEED = 2.0
MAX_ELEMENTS = 400
MAX_DURATION_SECONDS = 600.0
MAX_WORDS_PER_ELEMENT = 200
MAX_TOTAL_WORDS = 5000
MAX_AUDIO_DECODED_BYTES = 8 * 1024 * 1024
MAX_TOTAL_AUDIO_DECODED_BYTES = 100 * 1024 * 1024
# Base64 length covering MAX_AUDIO_DECODED_BYTES bytes (4 chars per 3 bytes).
MAX_AUDIO_BASE64_CHARS = ((MAX_AUDIO_DECODED_BYTES + 2) // 3) * 4

# Allowlisted background clips (relative to the assets root).
BACKGROUND_FILES = {
    "default": "reel-background.mp4",
    "minecraft": "reel-background-minecraft.mp4",
}
DEFAULT_BACKGROUND = "default"

# Allowlisted speaker portraits (relative to the assets root).
SPEAKER_FILES = {
    "PETER": "characters/peter.png",
    "STEWIE": "characters/stewie.png",
    "LOIS": "characters/lois.png",
}
DEFAULT_SPEAKER = "PETER"

FONT_FILE = "LuckiestGuy-Regular.ttf"
DEFAULT_ASSETS_DIR = Path(os.environ.get("RENDER_ASSETS_DIR", "/render_assets"))
DEFAULT_FONTS_DIR = Path(
    os.environ.get("RENDER_FONTS_DIR", str(Path(__file__).resolve().parent / "fonts"))
)

# Reel stage tokens (frontend/src/styles/global.css + ReelPlayer.css).
SCRIM_RGB = (6, 6, 12)
SCRIM_STOPS = ((0.0, 0.72), (0.22, 0.18), (0.46, 0.12), (0.78, 0.72), (1.0, 0.95))
MUSTARD = (255, 210, 63)  # --mustard #ffd23f
INK = (18, 17, 26)  # --ink-950 #12111a
STAGE_TEXT = (253, 243, 225)  # --stage-text #fdf3e1
WHITE = (255, 255, 255)
BLACK = (0, 0, 0)

CAPTION_TOP_FRACTION = 0.42
CAPTION_FONT_SIZE = 40
CAPTION_MAX_WIDTH = 444  # stage width 480 minus ~18px side padding
CAPTION_LINE_HEIGHT = 1.18
CAPTION_ACTIVE_PAD_X = 5
CAPTION_ACTIVE_PAD_Y = 4
CAPTION_ACTIVE_RADIUS = 6

# Small in-process caches (scrim + resized speaker base overlays). They hold
# only rendered RGBA images, never request data.
_SCRIM_CACHE: dict[tuple[int, int], Image.Image] = {}
_BASE_OVERLAY_CACHE: dict[tuple[str, str], Image.Image] = {}
_FONT_CACHE: dict[tuple[str, int], ImageFont.FreeTypeFont] = {}


class RenderValidationError(ValueError):
    """Invalid render request; carries the HTTP status the endpoint should use."""

    def __init__(self, message: str, status_code: int = 400):
        super().__init__(message)
        self.message = message
        self.status_code = status_code


class RenderCancelledError(RuntimeError):
    """The client went away and asked the render to stop; no response is sent."""


class RenderUnavailableError(RuntimeError):
    """A render dependency (asset/font/encoder) is missing; maps to 503."""


class RenderError(RuntimeError):
    """The renderer failed while producing the MP4; maps to 500."""


def _check_cancel(cancel_event: Any) -> None:
    if cancel_event is not None and cancel_event.is_set():
        raise RenderCancelledError("render cancelled")


def _asset_path(root: Path, relative: str) -> Path:
    """Resolve an allowlisted relative asset and refuse anything escaping root."""
    base = Path(root).resolve()
    candidate = (base / relative).resolve()
    if candidate != base and base not in candidate.parents:
        raise RenderError(f"render asset path escapes assets directory: {relative}")
    if not candidate.is_file():
        raise RenderUnavailableError(f"render asset missing: {relative}")
    return candidate


def _load_font(fonts_dir: Path) -> ImageFont.FreeTypeFont:
    path = Path(fonts_dir) / FONT_FILE
    if not path.is_file():
        raise RenderUnavailableError(f"caption font missing: {FONT_FILE}")
    key = (str(path.resolve()), CAPTION_FONT_SIZE)
    cached = _FONT_CACHE.get(key)
    if cached is not None:
        return cached
    try:
        font = ImageFont.truetype(str(path), CAPTION_FONT_SIZE)
    except Exception as exc:  # pragma: no cover - depends on Pillow/font build
        raise RenderUnavailableError(f"caption font could not be loaded: {exc}") from exc
    _FONT_CACHE[key] = font
    return font


def _scrim() -> Image.Image:
    key = (WIDTH, HEIGHT)
    cached = _SCRIM_CACHE.get(key)
    if cached is not None:
        return cached
    stops = SCRIM_STOPS
    alpha_rows = np.empty((HEIGHT, 1), dtype=np.uint8)
    for y in range(HEIGHT):
        f = y / (HEIGHT - 1)
        alpha = stops[-1][1]
        for (f0, a0), (f1, a1) in zip(stops, stops[1:]):
            if f <= f1:
                t = 0.0 if f1 <= f0 else (f - f0) / (f1 - f0)
                alpha = a0 + (a1 - a0) * max(0.0, min(1.0, t))
                break
        alpha_rows[y, 0] = int(round(alpha * 255))
    pixels = np.empty((HEIGHT, WIDTH, 4), dtype=np.uint8)
    pixels[..., 0] = SCRIM_RGB[0]
    pixels[..., 1] = SCRIM_RGB[1]
    pixels[..., 2] = SCRIM_RGB[2]
    pixels[..., 3] = np.broadcast_to(alpha_rows, (HEIGHT, WIDTH))
    image = Image.fromarray(pixels, "RGBA")
    _SCRIM_CACHE[key] = image
    return image


def _character_mask(assets_dir: Path, speaker: str) -> Image.Image:
    """Scrim + active speaker portrait, cached per speaker (RGBA, frame-sized)."""
    key = (str(Path(assets_dir).resolve()), speaker)
    cached = _BASE_OVERLAY_CACHE.get(key)
    if cached is not None:
        return cached
    path = _asset_path(assets_dir, SPEAKER_FILES[speaker])
    try:
        with Image.open(path) as image:
            character = image.convert("RGBA")
    except Exception as exc:
        raise RenderUnavailableError(f"speaker portrait unreadable ({speaker}): {exc}") from exc
    iw, ih = character.size
    if iw <= 0 or ih <= 0:
        raise RenderUnavailableError(f"speaker portrait has no pixels: {speaker}")
    # CSS: height 52%, max-width 82%, right 1%, bottom 0, object-fit contain.
    target_h = HEIGHT * 0.52
    max_w = WIDTH * 0.82
    natural_w = iw * (target_h / ih)
    scale = min(target_h / ih, max_w / iw)
    new_w = max(1, int(round(iw * scale)))
    new_h = max(1, int(round(ih * scale)))
    resized = character.resize((new_w, new_h), Image.LANCZOS)
    if natural_w <= max_w:
        x = int(round(WIDTH * 0.99)) - new_w
    else:
        box_left = WIDTH * 0.99 - max_w
        x = int(round(box_left + (max_w - new_w) / 2))
    y = HEIGHT - new_h
    overlay = _scrim().copy()
    layer = Image.new("RGBA", (WIDTH, HEIGHT), (0, 0, 0, 0))
    layer.paste(resized, (x, y))
    overlay.alpha_composite(layer)
    _BASE_OVERLAY_CACHE[key] = overlay
    return overlay


def _split_long_token(text: str, font: ImageFont.FreeTypeFont, max_width: float) -> list[str]:
    if font.getlength(text) <= max_width:
        return [text]
    pieces: list[str] = []
    chunk = ""
    for char in text:
        if chunk and font.getlength(chunk + char) > max_width:
            pieces.append(chunk)
            chunk = char
        else:
            chunk += char
    if chunk:
        pieces.append(chunk)
    return pieces


def _layout_caption(
    tokens: list[tuple[int | None, str]],
    font: ImageFont.FreeTypeFont,
    max_width: float,
) -> list[list[tuple[int | None, str, float]]]:
    space_w = font.getlength(" ")
    lines: list[list[tuple[int | None, str, float]]] = []
    current: list[tuple[int | None, str, float]] = []
    current_w = 0.0
    for word_index, text in tokens:
        if not text:
            continue
        for piece in _split_long_token(text, font, max_width):
            width = font.getlength(piece)
            added = width if not current else space_w + width
            if current and current_w + added > max_width:
                lines.append(current)
                current = []
                current_w = 0.0
                added = width
            current.append((word_index, piece, width))
            current_w += added
    if current:
        lines.append(current)
    return lines


def _render_caption_layer(
    segment: dict[str, Any],
    active_index: int,
    font: ImageFont.FreeTypeFont,
) -> Image.Image:
    layer = Image.new("RGBA", (WIDTH, HEIGHT), (0, 0, 0, 0))
    draw = ImageDraw.Draw(layer)

    highlight: int | None = None
    if segment["kind"] == "pause":
        tokens: list[tuple[int | None, str]] = [(None, "Pause")]
        color = STAGE_TEXT
    elif segment["words"]:
        tokens = [(i, word[0]) for i, word in enumerate(segment["words"])]
        color = WHITE
        if 0 <= active_index < len(segment["words"]):
            highlight = active_index
    else:
        transcription = segment.get("transcription") or ""
        if not transcription.strip():
            return layer
        tokens = [(None, word) for word in transcription.split()]
        color = STAGE_TEXT

    lines = _layout_caption(tokens, font, CAPTION_MAX_WIDTH)
    if not lines:
        return layer

    line_height = CAPTION_FONT_SIZE * CAPTION_LINE_HEIGHT
    total_height = len(lines) * line_height
    top = HEIGHT * CAPTION_TOP_FRACTION - total_height / 2.0
    space_w = font.getlength(" ")

    placed: list[tuple[int | None, str, float, float, float]] = []
    for line_index, line in enumerate(lines):
        line_width = sum(item[2] for item in line) + space_w * max(0, len(line) - 1)
        x = (WIDTH - line_width) / 2.0
        y = top + (line_index + 0.5) * line_height
        for word_index, text, width in line:
            placed.append((word_index, text, x, y, width))
            x += width + space_w

    # Soft drop shadow (offset black copy + outline).
    for _word_index, text, x, y, _width in placed:
        draw.text(
            (x, y + 3),
            text,
            font=font,
            fill=(0, 0, 0, 230),
            anchor="lm",
            stroke_width=4,
            stroke_fill=(0, 0, 0, 230),
        )

    # White / stage-text captions with a thick black outline.
    for word_index, text, x, y, _width in placed:
        if highlight is not None and word_index == highlight:
            continue
        draw.text(
            (x, y),
            text,
            font=font,
            fill=color + (255,),
            anchor="lm",
            stroke_width=3,
            stroke_fill=BLACK + (255,),
        )

    # Active word: dark ink text on a mustard rounded rectangle (no outline).
    if highlight is not None:
        for word_index, text, x, y, _width in placed:
            if word_index != highlight:
                continue
            bbox = font.getbbox(text, anchor="lm")
            left = x + bbox[0] - CAPTION_ACTIVE_PAD_X
            right = x + bbox[2] + CAPTION_ACTIVE_PAD_X
            upper = y + bbox[1] - CAPTION_ACTIVE_PAD_Y
            lower = y + bbox[3] + CAPTION_ACTIVE_PAD_Y
            draw.rounded_rectangle(
                (left, upper, right, lower),
                radius=CAPTION_ACTIVE_RADIUS,
                fill=MUSTARD + (255,),
            )
            draw.text((x, y), text, font=font, fill=INK + (255,), anchor="lm")

    return layer


def _combine_overlay(
    assets_dir: Path,
    speaker: str,
    segment: dict[str, Any],
    active_index: int,
    font: ImageFont.FreeTypeFont,
) -> tuple[Image.Image, Image.Image]:
    overlay = _character_mask(assets_dir, speaker).copy()
    caption = _render_caption_layer(segment, active_index, font)
    overlay.alpha_composite(caption)
    return overlay.convert("RGB"), overlay.getchannel("A")


class _OverlayCache:
    """Bounded LRU of composite overlays; keeps peak memory ~<= 20 MB."""

    def __init__(self, max_states: int = 8):
        self._max_states = max_states
        self._items: OrderedDict[tuple[int, int], tuple[Image.Image, Image.Image]] = OrderedDict()

    def get(self, key: tuple[int, int], build) -> tuple[Image.Image, Image.Image]:
        cached = self._items.get(key)
        if cached is not None:
            self._items.move_to_end(key)
            return cached
        value = build()
        self._items[key] = value
        self._items.move_to_end(key)
        while len(self._items) > self._max_states:
            self._items.popitem(last=False)
        return value


def _active_word_index(words: list[tuple[str, float, float]], time: float) -> int:
    """Mirror ReelPlayer.activeWordIndex: gaps keep the previous word lit."""
    active = -1
    for i, (_text, start, end) in enumerate(words):
        if time < start:
            break
        if time < end:
            return i
        active = i
    return active


class _BackgroundFrames:
    """Sequential background decoder with seamless looping and cover-crop.

    Frames are decoded once and cropped to 480x854; repeated output frames
    reuse the cached cropped bytes and no per-frame resize happens for the
    shipped 480px-wide clips.
    """

    def __init__(self, path: Path):
        self.path = path
        self._container = None
        self._stream = None
        self._iterator = None
        self._decoded_index = 0
        self._next_frame = None
        self._next_time: float | None = None
        self._current = None
        self._current_time = -math.inf
        self._current_rgb: bytes | None = None
        self._current_id = 0
        self.new_w = WIDTH
        self.new_h = HEIGHT
        self.clip_duration = 10.0
        try:
            self._open()
            stream = self._stream
            src_w, src_h = stream.width, stream.height
            if not src_w or not src_h:
                raise RenderError("background clip has no video dimensions")
            scale = max(WIDTH / src_w, HEIGHT / src_h)
            self.new_w = max(WIDTH, int(round(src_w * scale)))
            self.new_h = max(HEIGHT, int(round(src_h * scale)))
            duration = None
            if stream.duration is not None and stream.time_base is not None:
                duration = float(stream.duration * stream.time_base)
            elif self._container.duration:
                duration = self._container.duration / 1_000_000.0
            elif stream.frames and stream.average_rate:
                duration = float(stream.frames / stream.average_rate)
            if duration and duration > 0 and math.isfinite(duration):
                self.clip_duration = duration
        except RenderValidationError:
            raise
        except RenderError:
            self.close()
            raise
        except Exception as exc:
            self.close()
            raise RenderUnavailableError(f"background clip could not be opened: {exc}") from exc
        # Reset to the first frame cleanly on the first lookup.
        self._reset()

    def _open(self):
        container = av.open(str(self.path))
        try:
            stream = container.streams.video[0]
        except IndexError as exc:
            container.close()
            raise RenderError("background clip has no video stream") from exc
        self._container = container
        self._stream = stream
        self._iterator = container.decode(video=0)
        self._decoded_index = 0

    def _close_decoder(self):
        if self._container is not None:
            try:
                self._container.close()
            except Exception:
                pass
        self._container = None
        self._stream = None
        self._iterator = None
        self._decoded_index = 0

    def _reset(self):
        self._close_decoder()
        self._open()
        self._next_frame = None
        self._next_time = None
        self._current = None
        self._current_time = -math.inf
        self._current_rgb = None

    def close(self):
        self._close_decoder()
        self._next_frame = None
        self._current = None
        self._current_rgb = None

    def _decode_next(self):
        if self._iterator is None:
            return None
        try:
            frame = next(self._iterator)
        except StopIteration:
            return None
        except Exception as exc:
            raise RenderError(f"background clip decode failed: {exc}") from exc
        if frame.time is not None:
            timestamp = float(frame.time)
        elif self._stream is not None and self._stream.average_rate:
            timestamp = self._decoded_index / float(self._stream.average_rate)
        else:
            timestamp = self._decoded_index / FPS
        self._decoded_index += 1
        return frame, timestamp

    def _frame_bytes(self) -> tuple[int, bytes]:
        if self._current is None:
            raise RenderError("background clip produced no frames")
        if self._current_rgb is None:
            try:
                raw = self._current.to_ndarray(format="rgb24")
            except Exception as exc:
                raise RenderError(f"background frame conversion failed: {exc}") from exc
            if raw.shape[0] != self.new_h or raw.shape[1] != self.new_w:
                image = Image.fromarray(raw, "RGB").resize(
                    (self.new_w, self.new_h), Image.BILINEAR
                )
                raw = np.asarray(image, dtype=np.uint8)
            top = (self.new_h - HEIGHT) // 2
            left = (self.new_w - WIDTH) // 2
            cropped = raw[top : top + HEIGHT, left : left + WIDTH]
            if not cropped.flags["C_CONTIGUOUS"]:
                cropped = np.ascontiguousarray(cropped)
            self._current_rgb = cropped.tobytes()
            self._current_id += 1
        return self._current_id, self._current_rgb

    def frame_bytes_at(self, time: float) -> tuple[int, bytes]:
        target = time % self.clip_duration
        if self._current is None or target < self._current_time - 1e-6:
            self._reset()
        while True:
            if self._next_frame is None and self._next_time is None:
                decoded = self._decode_next()
                if decoded is None:
                    self._next_time = None
                    break
                self._next_frame, self._next_time = decoded
            if self._next_time is not None and self._next_time <= target + 1e-6:
                self._current = self._next_frame
                self._current_time = self._next_time
                self._current_rgb = None
                self._next_frame = None
                self._next_time = None
                continue
            break
        if self._current is None:
            if self._next_frame is not None:
                self._current = self._next_frame
                self._current_time = self._next_time if self._next_time is not None else 0.0
                self._current_rgb = None
                self._next_frame = None
                self._next_time = None
            else:
                # Empty clip: reopen once and try again; otherwise fail clearly.
                self._reset()
                decoded = self._decode_next()
                if decoded is None:
                    raise RenderError("background clip produced no frames")
                self._current, self._current_time = decoded
                self._current_rgb = None
        return self._frame_bytes()


def _validate_payload(payload: Any) -> dict[str, Any]:
    if not isinstance(payload, dict):
        raise RenderValidationError("request body must be a JSON object")
    sequence = payload.get("sequence")
    if not isinstance(sequence, list) or len(sequence) == 0:
        raise RenderValidationError("sequence must be a non-empty array")
    if len(sequence) > MAX_ELEMENTS:
        raise RenderValidationError(
            f"sequence has {len(sequence)} elements; at most {MAX_ELEMENTS} are allowed",
            status_code=413,
        )

    background = payload.get("background")
    if background is None:
        background = DEFAULT_BACKGROUND
    if not isinstance(background, str) or background not in BACKGROUND_FILES:
        allowed = ", ".join(sorted(BACKGROUND_FILES))
        raise RenderValidationError(f"background must be one of: {allowed}")

    speed = payload.get("speed")
    if speed is None:
        speed = DEFAULT_SPEED
    if (
        isinstance(speed, bool)
        or not isinstance(speed, (int, float))
        or not math.isfinite(float(speed))
        or float(speed) < MIN_SPEED
        or float(speed) > MAX_SPEED
    ):
        raise RenderValidationError(
            f"speed must be a number between {MIN_SPEED:g} and {MAX_SPEED:g}"
        )

    preserve_pitch = payload.get("preserve_pitch")
    if preserve_pitch is None:
        preserve_pitch = True
    if not isinstance(preserve_pitch, bool):
        raise RenderValidationError("preserve_pitch must be a boolean")

    elements = _normalize_sequence(sequence)
    return {
        "sequence": sequence,
        "elements": elements,
        "background": background,
        "speed": float(speed),
        "preserve_pitch": preserve_pitch,
    }


def _element_content(element: Any, index: int) -> dict[str, Any]:
    if not isinstance(element, dict):
        raise RenderValidationError(f"sequence[{index}] must be an object")
    if "content" in element:
        content = element.get("content")
    else:
        content = element
    if not isinstance(content, dict):
        raise RenderValidationError(f"sequence[{index}].content must be an object")
    return content


def _decoded_base64_size(audio_b64: str) -> int:
    """Decoded byte count implied by a valid padded base64 string."""
    size = (len(audio_b64) * 3) // 4
    if audio_b64.endswith("=="):
        return max(0, size - 2)
    if audio_b64.endswith("="):
        return max(0, size - 1)
    return size


def _normalize_sequence(sequence: list[Any]) -> list[dict[str, Any]]:
    """Validate structure/caps before decoding any base64 audio or rendering."""
    normalized: list[dict[str, Any]] = []
    total_words = 0
    total_audio_bytes = 0
    for index, element in enumerate(sequence):
        content = _element_content(element, index)
        duration_value = content.get("duration")
        if duration_value is not None:
            if isinstance(duration_value, bool) or not isinstance(duration_value, (int, float)):
                raise RenderValidationError(
                    f"sequence[{index}].content.duration must be a non-negative number"
                )
            pause_duration = float(duration_value)
            if not math.isfinite(pause_duration) or pause_duration < 0:
                raise RenderValidationError(
                    f"sequence[{index}] pause duration must be a non-negative number"
                )
            normalized.append(
                {
                    "kind": "pause",
                    "duration": pause_duration,
                    "speaker": None,
                    "words": [],
                    "transcription": "Pause",
                }
            )
            continue

        audio_b64 = content.get("audioData")
        if not isinstance(audio_b64, str) or not audio_b64:
            raise RenderValidationError(
                f"sequence[{index}].content must have a non-negative duration or a "
                "non-empty audioData base64 WAV string"
            )
        if len(audio_b64) > MAX_AUDIO_BASE64_CHARS:
            raise RenderValidationError(
                f"sequence[{index}] audio payload is too large ({len(audio_b64)} base64 "
                f"characters; limit {MAX_AUDIO_BASE64_CHARS})",
                status_code=413,
            )
        decoded_size = _decoded_base64_size(audio_b64)
        if decoded_size > MAX_AUDIO_DECODED_BYTES:
            raise RenderValidationError(
                f"sequence[{index}] audio payload is too large ({decoded_size} decoded "
                f"bytes; limit {MAX_AUDIO_DECODED_BYTES})",
                status_code=413,
            )
        total_audio_bytes += decoded_size
        if total_audio_bytes > MAX_TOTAL_AUDIO_DECODED_BYTES:
            raise RenderValidationError(
                f"total audio payload is too large ({total_audio_bytes} decoded bytes; "
                f"limit {MAX_TOTAL_AUDIO_DECODED_BYTES})",
                status_code=413,
            )
        words = _parse_words(content, index)
        if len(words) > MAX_WORDS_PER_ELEMENT:
            raise RenderValidationError(
                f"sequence[{index}] has {len(words)} words; at most "
                f"{MAX_WORDS_PER_ELEMENT} are allowed",
                status_code=413,
            )
        total_words += len(words)
        if total_words > MAX_TOTAL_WORDS:
            raise RenderValidationError(
                f"sequence has {total_words} words; at most {MAX_TOTAL_WORDS} are allowed",
                status_code=413,
            )
        transcription = content.get("transcription")
        if not isinstance(transcription, str):
            transcription = ""
        normalized.append(
            {
                "kind": "voice",
                "audio_data": audio_b64,
                "speaker": _normalize_speaker(content),
                "words": words,
                "transcription": transcription,
            }
        )
    return normalized


def _decode_audio(audio_b64: str, index: int) -> tuple[np.ndarray, int]:
    try:
        raw = base64.b64decode(audio_b64, validate=True)
    except (binascii.Error, ValueError) as exc:
        raise RenderValidationError(
            f"sequence[{index}].content.audioData is not valid base64: {exc}"
        ) from exc
    if len(raw) > MAX_AUDIO_DECODED_BYTES:
        raise RenderValidationError(
            f"sequence[{index}] audio payload is too large ({len(raw)} decoded bytes; "
            f"limit {MAX_AUDIO_DECODED_BYTES})",
            status_code=413,
        )
    try:
        data, sample_rate = sf.read(io.BytesIO(raw), dtype="float32", always_2d=False)
    except Exception as exc:
        raise RenderValidationError(
            f"sequence[{index}] audio could not be decoded: {exc}"
        ) from exc
    data = np.asarray(data, dtype=np.float32)
    if data.ndim > 1:
        data = data.mean(axis=1, dtype=np.float32)
    if data.ndim != 1:
        raise RenderValidationError(f"sequence[{index}] audio has an unsupported shape")
    if data.size == 0:
        raise RenderValidationError(f"sequence[{index}] audio is empty")
    if not (8000 <= int(sample_rate) <= 48000):
        raise RenderValidationError(
            f"sequence[{index}] audio sample rate {sample_rate} Hz is not supported"
        )
    data = np.nan_to_num(data, nan=0.0, posinf=1.0, neginf=-1.0)
    return np.ascontiguousarray(data, dtype=np.float32), int(sample_rate)


def _parse_words(content: dict[str, Any], index: int) -> list[tuple[str, float, float]]:
    word_seqence = content.get("wordSeqence")
    if word_seqence is None:
        return []
    if not isinstance(word_seqence, dict):
        raise RenderValidationError(f"sequence[{index}].content.wordSeqence must be an object")
    elements = word_seqence.get("wordSequenceElements")
    if elements is None:
        return []
    if not isinstance(elements, list):
        raise RenderValidationError(
            f"sequence[{index}].content.wordSeqence.wordSequenceElements must be an array"
        )
    if len(elements) > MAX_WORDS_PER_ELEMENT:
        raise RenderValidationError(
            f"sequence[{index}] has {len(elements)} words; at most "
            f"{MAX_WORDS_PER_ELEMENT} are allowed",
            status_code=413,
        )
    words: list[tuple[str, float, float]] = []
    for word_index, entry in enumerate(elements):
        if not isinstance(entry, dict):
            raise RenderValidationError(
                f"sequence[{index}] word {word_index} must be an object"
            )
        text = entry.get("word")
        if not isinstance(text, str):
            raise RenderValidationError(
                f"sequence[{index}] word {word_index} is missing its text"
            )
        start = entry.get("start")
        end = entry.get("end")
        if isinstance(start, bool) or not isinstance(start, (int, float)):
            raise RenderValidationError(
                f"sequence[{index}] word {word_index} has an invalid start time"
            )
        if isinstance(end, bool) or not isinstance(end, (int, float)):
            raise RenderValidationError(
                f"sequence[{index}] word {word_index} has an invalid end time"
            )
        start_f = float(start)
        end_f = float(end)
        if not math.isfinite(start_f) or not math.isfinite(end_f):
            raise RenderValidationError(
                f"sequence[{index}] word {word_index} has a non-finite timing"
            )
        if end_f < start_f:
            end_f = start_f
        words.append((text, start_f, end_f))
    return words


def _normalize_speaker(content: dict[str, Any]) -> str:
    speaker = content.get("speaker")
    if not isinstance(speaker, str):
        return DEFAULT_SPEAKER
    label = speaker.strip().upper()
    return label if label in SPEAKER_FILES else DEFAULT_SPEAKER


def _build_timeline(
    config: dict[str, Any],
    cancel_event: Any = None,
) -> tuple[list[np.ndarray], int, list[dict[str, Any]]]:
    """Decode every element into per-segment mono audio plus caption/voice segments."""
    rate: int | None = None
    pieces: list[np.ndarray] = []
    segments: list[dict[str, Any]] = []
    total_duration = 0.0

    for index, element in enumerate(config["elements"]):
        _check_cancel(cancel_event)
        if element["kind"] == "pause":
            pause_duration = element["duration"]
            total_duration += pause_duration
            if total_duration > MAX_DURATION_SECONDS:
                raise RenderValidationError(
                    f"sequence duration exceeds the {MAX_DURATION_SECONDS:g}s limit",
                    status_code=413,
                )
            if rate is None:
                rate = 24000
            pieces.append(np.zeros(int(round(pause_duration * rate)), dtype=np.float32))
            segments.append(
                {
                    "kind": "pause",
                    "duration": pause_duration,
                    "speaker": None,
                    "words": [],
                    "transcription": "Pause",
                }
            )
            continue

        audio, sample_rate = _decode_audio(element["audio_data"], index)
        _check_cancel(cancel_event)
        if rate is None:
            rate = sample_rate
        elif sample_rate != rate:
            try:
                import librosa

                audio = librosa.resample(audio, orig_sr=sample_rate, target_sr=rate)
            except Exception as exc:
                raise RenderValidationError(
                    f"sequence[{index}] audio at {sample_rate} Hz could not be resampled to {rate} Hz: {exc}"
                ) from exc
            audio = np.ascontiguousarray(audio, dtype=np.float32)
        duration = audio.size / float(rate)
        total_duration += duration
        if total_duration > MAX_DURATION_SECONDS:
            raise RenderValidationError(
                f"sequence duration exceeds the {MAX_DURATION_SECONDS:g}s limit",
                status_code=413,
            )
        segments.append(
            {
                "kind": "voice",
                "duration": duration,
                "speaker": element["speaker"],
                "words": element["words"],
                "transcription": element["transcription"],
            }
        )
        pieces.append(audio)

    if total_duration <= 0:
        raise RenderValidationError("sequence has zero total duration")
    assert rate is not None
    return pieces, rate, segments


def _fit_samples(audio: np.ndarray, target_samples: int) -> np.ndarray:
    target_samples = max(1, int(target_samples))
    if audio.size < target_samples:
        audio = np.pad(audio, (0, target_samples - audio.size))
    elif audio.size > target_samples:
        audio = audio[:target_samples]
    return np.ascontiguousarray(audio, dtype=np.float32)


def _speed_adjust_clip(
    audio: np.ndarray, speed: float, preserve_pitch: bool
) -> np.ndarray:
    """Apply playback speed to one voice clip (pitch-preserve or tape-speed)."""
    if abs(speed - 1.0) > 1e-9:
        try:
            if preserve_pitch:
                import librosa

                processed = librosa.effects.time_stretch(audio, rate=speed)
            else:
                from scipy.signal import resample_poly

                # Tape speed: output length = input / speed, pitch *= speed.
                ratio = Fraction(1.0 / speed).limit_denominator(1000)
                processed = resample_poly(audio, ratio.numerator, ratio.denominator)
        except Exception as exc:
            raise RenderError(f"audio speed adjustment failed: {exc}") from exc
    else:
        processed = audio
    processed = np.asarray(processed, dtype=np.float32).reshape(-1)
    processed = np.nan_to_num(processed, nan=0.0, posinf=1.0, neginf=-1.0)
    np.clip(processed, -1.0, 1.0, out=processed)
    return np.ascontiguousarray(processed, dtype=np.float32)


def _build_audio(
    audio: np.ndarray, rate: int, speed: float, preserve_pitch: bool, target_samples: int
) -> np.ndarray:
    """Apply speed to one mono voice clip and fit it to `target_samples`."""
    del rate  # Sample rate only matters to the timeline builder.
    return _fit_samples(_speed_adjust_clip(audio, speed, preserve_pitch), target_samples)


def _apply_timeline_speed(
    pieces: list[np.ndarray],
    segments: list[dict[str, Any]],
    rate: int,
    speed: float,
    preserve_pitch: bool,
    cancel_event: Any = None,
) -> tuple[np.ndarray, float]:
    """Speed-adjust each voice clip; pauses stay at their original duration."""
    scaled_pieces: list[np.ndarray] = []
    cursor = 0.0
    for piece, segment in zip(pieces, segments):
        _check_cancel(cancel_event)
        if segment["kind"] == "pause":
            processed = np.ascontiguousarray(piece, dtype=np.float32)
            scaled_duration = segment["duration"]
            segment["words_scaled"] = []
        else:
            processed = _speed_adjust_clip(piece, speed, preserve_pitch)
            scaled_duration = segment["duration"] / speed
            target_samples = max(1, int(round(scaled_duration * rate)))
            processed = _fit_samples(processed, target_samples)
            segment["words_scaled"] = [
                (word, start / speed, end / speed)
                for word, start, end in segment["words"]
            ]
        _check_cancel(cancel_event)
        segment["scaled_start"] = cursor
        segment["scaled_duration"] = scaled_duration
        cursor += scaled_duration
        segment["scaled_end"] = cursor
        scaled_pieces.append(processed)

    if cursor <= 0:
        raise RenderValidationError("sequence has zero total duration")
    audio = (
        np.concatenate(scaled_pieces)
        if len(scaled_pieces) > 1
        else scaled_pieces[0].copy()
    )
    audio = np.ascontiguousarray(audio, dtype=np.float32)
    audio = _fit_samples(audio, max(1, int(round(cursor * rate))))
    return audio, cursor


def render_reel(
    payload: Any,
    assets_dir: Path | str | None = None,
    fonts_dir: Path | str | None = None,
    cancel_event: Any = None,
) -> bytes:
    """Render one reel payload to MP4 bytes (raises the Render* error types)."""
    config = _validate_payload(payload)
    _check_cancel(cancel_event)
    assets_root = Path(assets_dir) if assets_dir is not None else DEFAULT_ASSETS_DIR
    font_root = Path(fonts_dir) if fonts_dir is not None else DEFAULT_FONTS_DIR
    font = _load_font(font_root)
    background_path = _asset_path(assets_root, BACKGROUND_FILES[config["background"]])

    pieces, rate, segments = _build_timeline(config, cancel_event=cancel_event)
    _check_cancel(cancel_event)
    audio, scaled_total = _apply_timeline_speed(
        pieces,
        segments,
        rate,
        config["speed"],
        config["preserve_pitch"],
        cancel_event=cancel_event,
    )
    del pieces
    _check_cancel(cancel_event)

    total_frames = max(1, int(math.ceil(scaled_total * FPS)))

    temp_dir = tempfile.mkdtemp(prefix="reel-render-")
    out_path = os.path.join(temp_dir, "reel.mp4")
    bg: _BackgroundFrames | None = None
    container = None
    vstream = None
    try:
        _check_cancel(cancel_event)
        bg = _BackgroundFrames(background_path)
        container = av.open(
            out_path,
            mode="w",
            format="mp4",
            options={"movflags": "+faststart"},
        )

        vstream = container.add_stream("libx264", rate=FPS)
        vstream.width = WIDTH
        vstream.height = HEIGHT
        vstream.pix_fmt = "yuv420p"
        vstream.options = {"preset": "veryfast", "crf": "28"}

        astream = container.add_stream("aac", rate=rate)
        astream.bit_rate = 128000
        try:
            astream.layout = "mono"
        except Exception:
            pass

        # Encode the whole audio track up front; packets are muxed interleaved
        # with the video loop by timestamp.
        audio_packets = []
        chunk_size = 1024
        pts = 0
        for start in range(0, audio.size, chunk_size):
            _check_cancel(cancel_event)
            chunk = audio[start : start + chunk_size]
            if chunk.size < chunk_size:
                chunk = np.pad(chunk, (0, chunk_size - chunk.size))
            frame = av.AudioFrame.from_ndarray(
                chunk.reshape(1, -1), format="fltp", layout="mono"
            )
            frame.sample_rate = rate
            frame.pts = pts
            frame.time_base = Fraction(1, rate)
            pts += chunk_size
            for packet in astream.encode(frame):
                audio_packets.append(packet)
        for packet in astream.encode(None):
            audio_packets.append(packet)
        next_audio = 0

        def mux_audio_until(limit_seconds: float) -> None:
            nonlocal next_audio
            while next_audio < len(audio_packets):
                packet = audio_packets[next_audio]
                if packet.pts is not None:
                    packet_time_base = packet.time_base or Fraction(1, rate)
                    packet_time = float(packet.pts * packet_time_base)
                    if packet_time > limit_seconds:
                        break
                container.mux(packet)
                next_audio += 1

        overlay_cache = _OverlayCache(max_states=8)
        last_bg_id = -1
        last_state: tuple[int, int] | None = None
        last_array = None
        segment_index = 0
        last_speaker = DEFAULT_SPEAKER

        for frame_index in range(total_frames):
            _check_cancel(cancel_event)
            t = frame_index / FPS
            while (
                segment_index < len(segments) - 1
                and t >= segments[segment_index]["scaled_end"] - 1e-9
            ):
                segment_index += 1
            segment = segments[segment_index]
            if segment["kind"] == "voice":
                last_speaker = segment["speaker"]
                speaker = last_speaker
            else:
                speaker = last_speaker
            active_index = -1
            if segment["kind"] == "voice" and segment["words_scaled"]:
                active_index = _active_word_index(
                    segment["words_scaled"], t - segment["scaled_start"]
                )
            state_key = (segment_index, active_index)

            background_id, background_bytes = bg.frame_bytes_at(t)
            if (
                background_id == last_bg_id
                and state_key == last_state
                and last_array is not None
            ):
                pixels = last_array
            else:
                overlay_rgb, overlay_alpha = overlay_cache.get(
                    state_key,
                    lambda: _combine_overlay(
                        assets_root, speaker, segment, active_index, font
                    ),
                )
                background_image = Image.frombytes("RGB", (WIDTH, HEIGHT), background_bytes)
                background_image.paste(overlay_rgb, (0, 0), overlay_alpha)
                pixels = np.array(background_image, dtype=np.uint8)
                last_bg_id = background_id
                last_state = state_key
                last_array = pixels

            video_frame = av.VideoFrame.from_ndarray(pixels, format="rgb24")
            video_frame.pts = frame_index
            for packet in vstream.encode(video_frame):
                container.mux(packet)
            mux_audio_until(t)

        _check_cancel(cancel_event)
        for packet in vstream.encode(None):
            container.mux(packet)
        while next_audio < len(audio_packets):
            container.mux(audio_packets[next_audio])
            next_audio += 1
        container.close()
        container = None

        with open(out_path, "rb") as handle:
            data = handle.read()
        if not data:
            raise RenderError("renderer produced an empty MP4")
        return data
    except (RenderValidationError, RenderUnavailableError, RenderCancelledError, RenderError):
        raise
    except Exception as exc:
        raise RenderError(f"render failed: {exc}") from exc
    finally:
        if container is not None:
            try:
                container.close()
            except Exception:
                pass
        if bg is not None:
            bg.close()
        shutil.rmtree(temp_dir, ignore_errors=True)
