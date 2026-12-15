"""Unit/probe tests for the server-side reel renderer.

Run inside the tts-api container (numpy/scipy/librosa/soundfile/av/Pillow live
there), e.g. copy next to the app and run `python -m unittest test_render`.
"""

from __future__ import annotations

import base64
import io
import os
import tempfile
import threading
import time
import unittest
from pathlib import Path
from unittest import mock

import numpy as np
import soundfile as sf

import render


def _tone_b64(freq: float, duration: float, sample_rate: int = 24000) -> str:
    t = np.arange(int(round(duration * sample_rate)), dtype=np.float32) / sample_rate
    samples = (0.8 * np.sin(2.0 * np.pi * freq * t)).astype(np.float32)
    return _samples_b64(samples, sample_rate)


def _samples_b64(samples: np.ndarray, sample_rate: int) -> str:
    buf = io.BytesIO()
    sf.write(buf, samples, sample_rate, format="WAV", subtype="PCM_16")
    return base64.b64encode(buf.getvalue()).decode("ascii")


def _peak_frequency(audio: np.ndarray, sample_rate: int) -> float:
    # Trim edge effects so time-stretch/resample transients do not dominate.
    trimmed = audio
    if trimmed.size > 2000:
        trimmed = trimmed[1000:-1000]
    window = np.hanning(trimmed.size).astype(np.float32)
    spectrum = np.abs(np.fft.rfft(trimmed * window))
    bins = np.fft.rfftfreq(trimmed.size, d=1.0 / sample_rate)
    return float(bins[int(np.argmax(spectrum))])


def _voice_element(audio_b64: str, words: list[dict] | None = None) -> dict:
    content = {"audioData": audio_b64, "speaker": "PETER", "transcription": "hi"}
    if words is not None:
        content["wordSeqence"] = {"wordSequenceElements": words}
    return {"content": content}


class SpeedResamplingTests(unittest.TestCase):
    def test_tape_speed_is_shorter_and_higher_pitched(self):
        rate = 24000
        source = np.arange(rate, dtype=np.float32) / rate
        tone = (0.8 * np.sin(2.0 * np.pi * 240.0 * source)).astype(np.float32)

        processed = render._speed_adjust_clip(tone, 1.5, preserve_pitch=False)

        self.assertAlmostEqual(processed.size / rate, 1.0 / 1.5, delta=0.002)
        self.assertAlmostEqual(_peak_frequency(processed, rate), 360.0, delta=5.0)

    def test_preserve_pitch_is_shorter_with_original_pitch(self):
        rate = 24000
        source = np.arange(rate, dtype=np.float32) / rate
        tone = (0.8 * np.sin(2.0 * np.pi * 240.0 * source)).astype(np.float32)

        processed = render._speed_adjust_clip(tone, 1.5, preserve_pitch=True)

        self.assertAlmostEqual(processed.size / rate, 1.0 / 1.5, delta=0.02)
        self.assertAlmostEqual(_peak_frequency(processed, rate), 240.0, delta=8.0)


class PauseTimelineTests(unittest.TestCase):
    def test_pauses_stay_wall_clock_while_voice_scales(self):
        rate = 24000
        voice = _tone_b64(240.0, 1.0, rate)
        words = [{"word": "hello", "start": 0.0, "end": 1.0}]
        payload = {
            "sequence": [
                _voice_element(voice, words),
                {"content": {"duration": 2.0, "content": "pause"}},
                _voice_element(voice),
            ],
            "speed": 1.5,
            "preserve_pitch": False,
        }

        config = render._validate_payload(payload)
        pieces, timeline_rate, segments = render._build_timeline(config)
        audio, total = render._apply_timeline_speed(
            pieces, segments, timeline_rate, 1.5, False
        )

        self.assertEqual(timeline_rate, rate)
        # 1/1.5 + 2.0 + 1/1.5 = 3.333..., not (1 + 2 + 1)/1.5 = 2.667.
        self.assertAlmostEqual(total, 1.0 / 1.5 + 2.0 + 1.0 / 1.5, delta=1e-6)
        self.assertAlmostEqual(audio.size / rate, total, delta=2.0 / rate)
        self.assertAlmostEqual(segments[0]["scaled_duration"], 1.0 / 1.5, delta=1e-6)
        self.assertAlmostEqual(segments[1]["scaled_duration"], 2.0, delta=1e-6)
        self.assertAlmostEqual(segments[2]["scaled_duration"], 1.0 / 1.5, delta=1e-6)
        self.assertEqual(segments[0]["words_scaled"][0][1:], (0.0, 1.0 / 1.5))
        self.assertEqual(segments[1]["words_scaled"], [])


class ValidationCapTests(unittest.TestCase):
    def test_word_cap_per_element_is_413(self):
        words = [
            {"word": f"w{i}", "start": 0.0, "end": 0.1}
            for i in range(render.MAX_WORDS_PER_ELEMENT + 1)
        ]
        payload = {"sequence": [_voice_element("AAAA", words)]}

        with self.assertRaises(render.RenderValidationError) as ctx:
            render._validate_payload(payload)
        self.assertEqual(ctx.exception.status_code, 413)
        self.assertIn("at most", ctx.exception.message)

    def test_total_word_cap_is_413(self):
        words = [
            {"word": f"w{i}", "start": 0.0, "end": 0.1}
            for i in range(render.MAX_WORDS_PER_ELEMENT)
        ]
        count = render.MAX_TOTAL_WORDS // render.MAX_WORDS_PER_ELEMENT + 1
        payload = {
            "sequence": [_voice_element("AAAA", words) for _ in range(count)]
        }

        with self.assertRaises(render.RenderValidationError) as ctx:
            render._validate_payload(payload)
        self.assertEqual(ctx.exception.status_code, 413)
        self.assertIn("words", ctx.exception.message)

    def test_oversized_clip_is_rejected_before_base64_decode(self):
        # Invalid characters would be a 400 if decode ran first; size cap must win.
        huge = "!" * (render.MAX_AUDIO_BASE64_CHARS + 4)
        payload = {"sequence": [_voice_element(huge)]}

        with self.assertRaises(render.RenderValidationError) as ctx:
            render._validate_payload(payload)
        self.assertEqual(ctx.exception.status_code, 413)
        self.assertIn("too large", ctx.exception.message)

    def test_total_decoded_audio_cap_is_413_before_decode(self):
        clip = base64.b64encode(b"x" * 80).decode("ascii")
        payload = {"sequence": [_voice_element(clip), _voice_element(clip)]}
        with mock.patch.object(render, "MAX_TOTAL_AUDIO_DECODED_BYTES", 100):
            with self.assertRaises(render.RenderValidationError) as ctx:
                render._validate_payload(payload)
        self.assertEqual(ctx.exception.status_code, 413)
        self.assertIn("total audio", ctx.exception.message)

    def test_malformed_nested_elements_are_400(self):
        bad_payloads = [
            [{"content": "nope"}],
            [None],
            [{"content": {"duration": -1}}],
            [{"content": {"duration": "1"}}],
            [{"content": {"audioData": ""}}],
            [{"content": {"audioData": "AAA", "wordSeqence": []}}],
        ]
        for sequence in bad_payloads:
            with self.assertRaises(render.RenderValidationError) as ctx:
                render._validate_payload({"sequence": sequence})
            self.assertEqual(ctx.exception.status_code, 400)


class SpeakerPortraitTests(unittest.TestCase):
    def test_speaker_files_are_peter_and_stewie_only(self):
        self.assertEqual(set(render.SPEAKER_FILES), {"PETER", "STEWIE"})
        self.assertEqual(render.SPEAKER_FILES["PETER"], "characters/peter.png")
        self.assertEqual(render.SPEAKER_FILES["STEWIE"], "characters/stewie.png")
        self.assertEqual(render.DEFAULT_SPEAKER, "PETER")
        self.assertNotIn("lois", " ".join(render.SPEAKER_FILES.values()).lower())

    def test_normalize_speaker_accepts_peter_and_stewie(self):
        self.assertEqual(render._normalize_speaker({"speaker": "PETER"}), "PETER")
        self.assertEqual(render._normalize_speaker({"speaker": "stewie"}), "STEWIE")
        self.assertEqual(render._normalize_speaker({"speaker": "  Stewie "}), "STEWIE")

    def test_unknown_or_missing_speaker_falls_back_to_peter(self):
        for content in (
            {},
            {"speaker": None},
            {"speaker": ""},
            {"speaker": 42},
            {"speaker": "LOIS"},
            {"speaker": "BRIAN"},
        ):
            with self.subTest(content=content):
                self.assertEqual(render._normalize_speaker(content), "PETER")

    def test_character_mask_selects_peter_and_stewie_portraits(self):
        assets = Path(os.environ.get("RENDER_ASSETS_DIR", "/render_assets"))
        if not (assets / "characters" / "stewie.png").is_file():
            self.skipTest("render assets not mounted")
        render._BASE_OVERLAY_CACHE.clear()
        peter = render._character_mask(assets, "PETER")
        stewie = render._character_mask(assets, "STEWIE")
        self.assertEqual(peter.size, (render.WIDTH, render.HEIGHT))
        self.assertEqual(stewie.size, (render.WIDTH, render.HEIGHT))
        self.assertNotEqual(peter.tobytes(), stewie.tobytes())
        with self.assertRaises(KeyError):
            render._character_mask(assets, "LOIS")


class CancellationTests(unittest.TestCase):
    def test_pre_cancelled_render_raises(self):
        event = threading.Event()
        event.set()
        payload = {"sequence": [{"content": {"duration": 2.0}}]}
        with self.assertRaises(render.RenderCancelledError):
            render.render_reel(payload, cancel_event=event)

    def test_mid_render_cancel_cleans_temp_dir(self):
        assets = Path(os.environ.get("RENDER_ASSETS_DIR", "/render_assets"))
        fonts = Path(
            os.environ.get(
                "RENDER_FONTS_DIR",
                str(Path(render.__file__).resolve().parent / "fonts"),
            )
        )
        if not (assets / "reel-background.mp4").is_file():
            self.skipTest("render assets not mounted")

        before = {
            path.name
            for path in Path(tempfile.gettempdir()).glob("reel-render-*")
        }
        event = threading.Event()

        def cancel_soon():
            time.sleep(0.05)
            event.set()

        thread = threading.Thread(target=cancel_soon, daemon=True)
        thread.start()
        started = time.monotonic()
        try:
            with self.assertRaises(render.RenderCancelledError):
                render.render_reel(
                    {"sequence": [{"content": {"duration": 15.0}}]},
                    assets_dir=assets,
                    fonts_dir=fonts,
                    cancel_event=event,
                )
        finally:
            thread.join(timeout=2.0)
        elapsed = time.monotonic() - started
        self.assertLess(elapsed, 5.0)
        after = {
            path.name
            for path in Path(tempfile.gettempdir()).glob("reel-render-*")
        }
        self.assertEqual(after - before, set())


if __name__ == "__main__":
    unittest.main()
