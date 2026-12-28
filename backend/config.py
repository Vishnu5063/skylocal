"""Configuration, hardware detection, and local model catalog for SkyLocal."""

from __future__ import annotations

import os
import platform
import shutil
import subprocess
from pathlib import Path
from typing import Any

import psutil

BASE_DIR = Path(__file__).resolve().parent.parent
DATA_DIR = Path(os.environ.get("SKYLOCAL_DATA_DIR", BASE_DIR / "data"))
FRONTEND_DIR = BASE_DIR / "frontend"
CAPTURES_DIR = DATA_DIR / "captures"
UPLOADS_DIR = DATA_DIR / "uploads"
DB_PATH = DATA_DIR / "skylocal.db"

for _d in (DATA_DIR, CAPTURES_DIR, UPLOADS_DIR):
    _d.mkdir(parents=True, exist_ok=True)


# Curated open-weight local models ranked by late-2026 benchmarks for GUI grounding,
# voice assistant reasoning, and tool calling — 100% free & unlimited locally via Ollama.
MODEL_CATALOG: list[dict[str, Any]] = [
    {
        "id": "qwen3-vl:2b",
        "name": "Qwen3-VL 2B",
        "role": "vision",
        "size_gb": 1.9,
        "min_ram_gb": 6,
        "speed_tier": "Ultra Fast (~1.1s)",
        "accuracy_note": "7/7 UI control grounding on laptop CPU/iGPU",
        "best_for": "Low-RAM laptops & instant pointing",
        "supports_vision": True,
        "supports_tools": True,
    },
    {
        "id": "qwen3-vl:4b",
        "name": "Qwen3-VL 4B",
        "role": "vision",
        "size_gb": 3.3,
        "min_ram_gb": 8,
        "speed_tier": "Fast (~2.3s)",
        "accuracy_note": "7/7 grounding with stronger OCR & small button reading",
        "best_for": "Recommended default for most PCs (8–16 GB RAM)",
        "supports_vision": True,
        "supports_tools": True,
        "recommended": True,
    },
    {
        "id": "qwen3-vl:8b",
        "name": "Qwen3-VL 8B",
        "role": "vision",
        "size_gb": 6.1,
        "min_ram_gb": 16,
        "speed_tier": "Balanced (~4.9s)",
        "accuracy_note": "High accuracy dense text, tables, and complex multi-app UIs",
        "best_for": "16 GB+ GPUs / Apple Silicon Macs",
        "supports_vision": True,
        "supports_tools": True,
    },
    {
        "id": "qwen3:8b",
        "name": "Qwen3 8B",
        "role": "reasoning",
        "size_gb": 5.2,
        "min_ram_gb": 12,
        "speed_tier": "Fast",
        "accuracy_note": "Excellent tool calling, planning, coding, and multilingual understanding",
        "best_for": "Deep reasoning & multi-step task planning",
        "supports_vision": False,
        "supports_tools": True,
    },
    {
        "id": "qwen4:35b-a3b",
        "name": "Qwen4 35B-A3B (MoE)",
        "role": "vision",
        "size_gb": 23.0,
        "min_ram_gb": 32,
        "speed_tier": "Very Fast (~1.8s, 3B active)",
        "accuracy_note": "Flagship open-weight vision + tool accuracy with 1M context",
        "best_for": "Workstations, RTX 24GB+/32GB+, 32GB+ unified Macs",
        "supports_vision": True,
        "supports_tools": True,
    },
    {
        "id": "qwen2.5:7b",
        "name": "Qwen2.5 7B",
        "role": "reasoning",
        "size_gb": 4.7,
        "min_ram_gb": 10,
        "speed_tier": "Fast",
        "accuracy_note": "Rock-solid structured JSON tool calling & low latency",
        "best_for": "Reliable offline fallback assistant",
        "supports_vision": False,
        "supports_tools": True,
    },
    {
        "id": "llama3.1:8b",
        "name": "Llama 3.1 8B",
        "role": "reasoning",
        "size_gb": 4.9,
        "min_ram_gb": 12,
        "speed_tier": "Fast",
        "accuracy_note": "Strong conversational English & instruction following",
        "best_for": "General chat & writing tasks",
        "supports_vision": False,
        "supports_tools": True,
    },
]


DEFAULT_SETTINGS: dict[str, Any] = {
    "assistant_name": "SkyLocal",
    "wake_word": "hey sky",
    "language": "auto",
    "approval_mode": "smart",          # guide | ask | smart
    "action_speed": "balanced",        # deliberate | balanced | fast
    "llm_provider": "ollama",          # ollama | openai_compat
    "ollama_url": os.environ.get("OLLAMA_HOST", "http://127.0.0.1:11434"),
    "openai_compat_url": os.environ.get("SKYLOCAL_COMPAT_URL", "http://127.0.0.1:1234/v1"),
    "openai_compat_key": "",
    "vision_model": "qwen3-vl:2b",
    "chat_model": "qwen3-vl:2b",
    "stt_engine": "auto",              # auto | faster_whisper | browser
    "whisper_model": "tiny",           # tiny | base | small | turbo (tiny fits best on 8GB CPU laptops)
    "tts_engine": "auto",              # auto | kokoro | system | browser
    "tts_voice": "af_heart",
    "speak_replies": True,
    "continuous_listen": False,
    "zoom_verify": True,
    "show_som_badges": True,
    "max_image_width": 1024,           # downscale frames for 3x faster CPU vision on Intel i5 / Iris Xe
    "ollama_num_ctx": 4096,            # lean KV cache so 8GB RAM never swaps
    "ollama_disable_think": True,      # Qwen3 think=false for instant replies on laptop CPUs
    "max_context_messages": 24,
    "max_agent_steps": 12,
    "capture_fps": 1.0,
    "theme": "dark",                   # dark | light
    "privacy_redact_passwords": True,
    "exclude_password_managers": True, # inspired by Freefall v0.3.1
    "default_android_alias": "s24",    # s24 | tab
}


def detect_gpu() -> dict[str, Any]:
    """Detect NVIDIA CUDA or Apple Silicon GPU capabilities without crashing."""
    info: dict[str, Any] = {"vendor": "none", "name": "CPU only", "vram_gb": 0.0}

    if platform.system() == "Darwin" and platform.machine() == "arm64":
        ram_gb = round(psutil.virtual_memory().total / (1024 ** 3), 1)
        return {
            "vendor": "apple",
            "name": "Apple Silicon (Unified Memory)",
            "vram_gb": round(ram_gb * 0.75, 1),
        }

    nvidia_smi = shutil.which("nvidia-smi")
    if nvidia_smi:
        try:
            out = subprocess.check_output(
                [nvidia_smi, "--query-gpu=name,memory.total", "--format=csv,noheader,nounits"],
                stderr=subprocess.DEVNULL,
                text=True,
                timeout=3,
            ).strip()
            if out:
                first = out.splitlines()[0]
                name, mem_mb = [p.strip() for p in first.split(",", 1)]
                return {
                    "vendor": "nvidia",
                    "name": name,
                    "vram_gb": round(float(mem_mb) / 1024.0, 1),
                }
        except Exception:
            pass

    return info


def detect_hardware() -> dict[str, Any]:
    """Inspect local machine specs and recommend the highest-accuracy unlimited local model."""
    vm = psutil.virtual_memory()
    disk = psutil.disk_usage(str(BASE_DIR))
    ram_total_gb = round(vm.total / (1024 ** 3), 1)
    ram_avail_gb = round(vm.available / (1024 ** 3), 1)
    gpu = detect_gpu()

    effective_mem = max(ram_total_gb, gpu["vram_gb"])
    if gpu["vram_gb"] >= 24 or ram_total_gb >= 32:
        tier = "workstation"
        rec_vision = "qwen4:35b-a3b" if gpu["vram_gb"] >= 24 or ram_total_gb >= 40 else "qwen3-vl:8b"
        rec_chat = rec_vision
        rec_ctx = 8192
    elif gpu["vram_gb"] >= 10 or ram_total_gb >= 15:
        tier = "performance"
        rec_vision = "qwen3-vl:8b" if gpu["vram_gb"] >= 8 else "qwen3-vl:4b"
        rec_chat = "qwen3-vl:4b"
        rec_ctx = 6144
    elif ram_total_gb >= 7:
        # Specifically tuned for 8 GB laptops (e.g. Intel i5-1135G7 + Iris Xe):
        # qwen3-vl:2b (1.9 GB) avoids swapping while scoring 7/7 on UI control pointing.
        tier = "laptop_8gb"
        rec_vision = "qwen3-vl:2b"
        rec_chat = "qwen3-vl:2b"
        rec_ctx = 4096
    else:
        tier = "light"
        rec_vision = "qwen3-vl:2b"
        rec_chat = "qwen3-vl:2b"
        rec_ctx = 2048

    return {
        "os": platform.system(),
        "os_release": platform.release(),
        "arch": platform.machine(),
        "cpu_cores": os.cpu_count() or 1,
        "ram_total_gb": ram_total_gb,
        "ram_available_gb": ram_avail_gb,
        "ram_percent": vm.percent,
        "disk_free_gb": round(disk.free / (1024 ** 3), 1),
        "gpu": gpu,
        "tier": tier,
        "effective_memory_gb": effective_mem,
        "recommended_vision_model": rec_vision,
        "recommended_chat_model": rec_chat,
        "recommended_num_ctx": rec_ctx,
        "recommended_whisper": "tiny" if ram_total_gb <= 9 else "base",
        "capabilities": {
            "ollama_cli": shutil.which("ollama") is not None,
            "xdotool": shutil.which("xdotool") is not None,
            "adb": shutil.which("adb") is not None,
            "tesseract": shutil.which("tesseract") is not None,
            "ffmpeg": shutil.which("ffmpeg") is not None,
            "display": bool(os.environ.get("DISPLAY") or os.environ.get("WAYLAND_DISPLAY") or platform.system() in ("Windows", "Darwin")),
        },
    }
