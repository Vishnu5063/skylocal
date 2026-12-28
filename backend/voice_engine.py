"""Local offline speech engine: faster-whisper STT + Kokoro-82M / system TTS with clean browser fallback."""

from __future__ import annotations

import importlib.util
import shutil
import tempfile
from pathlib import Path
from typing import Any


KOKORO_VOICES = [
    {"id": "af_heart", "label": "Heart (Warm, Natural — US Female)"},
    {"id": "af_bella", "label": "Bella (Clear, Bright — US Female)"},
    {"id": "am_michael", "label": "Michael (Calm, Assistant — US Male)"},
    {"id": "am_fenrir", "label": "Fenrir (Deep, Crisp — US Male)"},
    {"id": "bf_emma", "label": "Emma (British Female)"},
    {"id": "bm_george", "label": "George (British Male)"},
]

WHISPER_MODELS = [
    {"id": "tiny", "size_mb": 75, "note": "Ultra fast on low-end laptops"},
    {"id": "base", "size_mb": 145, "note": "Best speed/accuracy balance (default)"},
    {"id": "small", "size_mb": 465, "note": "Strong multilingual & accent accuracy"},
    {"id": "turbo", "size_mb": 809, "note": "Near-human accuracy (Whisper v3 Turbo)"},
]


class VoiceEngine:
    """Lazily initializes local speech models only when installed and requested."""

    def __init__(self) -> None:
        self._whisper = None
        self._whisper_model_name: str | None = None
        self._kokoro = None

    def capabilities(self) -> dict[str, Any]:
        has_fw = importlib.util.find_spec("faster_whisper") is not None
        has_kokoro = importlib.util.find_spec("kokoro_onnx") is not None
        has_pyttsx3 = importlib.util.find_spec("pyttsx3") is not None
        has_espeak = shutil.which("espeak-ng") is not None or shutil.which("espeak") is not None
        has_say = shutil.which("say") is not None
        return {
            "faster_whisper": has_fw,
            "kokoro_onnx": has_kokoro,
            "pyttsx3": has_pyttsx3,
            "system_tts": has_espeak or has_say,
            "browser_fallback_ready": True,
            "whisper_models": WHISPER_MODELS,
            "kokoro_voices": KOKORO_VOICES,
            "stt_active": "faster_whisper" if has_fw else "browser_web_speech",
            "tts_active": "kokoro" if has_kokoro else ("system" if (has_pyttsx3 or has_espeak or has_say) else "browser_synthesis"),
        }

    def transcribe_bytes(self, audio_bytes: bytes, suffix: str = ".webm", model_name: str = "base", language: str = "auto") -> dict[str, Any]:
        if importlib.util.find_spec("faster_whisper") is None:
            return {
                "ok": False,
                "engine": "browser_fallback",
                "text": "",
                "message": "Using zero-setup browser microphone STT. Install `faster-whisper` via install_models for 100% offline transcription.",
            }
        from faster_whisper import WhisperModel  # type: ignore

        if self._whisper is None or self._whisper_model_name != model_name:
            self._whisper = WhisperModel(model_name, device="auto", compute_type="int8")
            self._whisper_model_name = model_name

        with tempfile.NamedTemporaryFile(suffix=suffix, delete=False) as tmp:
            tmp.write(audio_bytes)
            tmp_path = Path(tmp.name)

        try:
            lang = None if language in ("", "auto") else language
            segments, info = self._whisper.transcribe(str(tmp_path), language=lang, vad_filter=True)
            text = " ".join(s.text.strip() for s in segments).strip()
            return {"ok": True, "engine": f"faster-whisper ({model_name})", "text": text, "language": getattr(info, "language", language)}
        finally:
            try:
                tmp_path.unlink(missing_ok=True)
            except Exception:
                pass

    def synthesize_wav(self, text: str, voice: str = "af_heart") -> tuple[bytes | None, str]:
        """Return (wav_bytes, engine_name). If Kokoro isn't installed locally, returns (None, 'browser')."""
        if importlib.util.find_spec("kokoro_onnx") is None:
            return None, "browser"
        try:
            import io
            import soundfile as sf  # type: ignore
            from kokoro_onnx import Kokoro  # type: ignore

            model_dir = Path.home() / ".cache" / "skylocal" / "kokoro"
            onnx_path = model_dir / "kokoro-v1.0.onnx"
            voices_path = model_dir / "voices-v1.0.bin"
            if not (onnx_path.exists() and voices_path.exists()):
                return None, "browser"
            if self._kokoro is None:
                self._kokoro = Kokoro(str(onnx_path), str(voices_path))
            samples, sample_rate = self._kokoro.create(text[:1000], voice=voice, speed=1.0, lang="en-us")
            buf = io.BytesIO()
            sf.write(buf, samples, sample_rate, format="WAV")
            return buf.getvalue(), "kokoro-onnx"
        except Exception:
            return None, "browser"
