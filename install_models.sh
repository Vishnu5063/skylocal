#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"

echo "=== Installing Unlimited Local AI Stack (Ollama + Qwen3-VL + Optional Offline Speech) ==="

if ! command -v ollama >/dev/null 2>&1; then
  echo "Installing Ollama..."
  curl -fsSL https://ollama.com/install.sh | sh
fi

if ! curl -sf http://127.0.0.1:11434/api/tags >/dev/null 2>&1; then
  echo "Starting Ollama daemon..."
  ollama serve >/tmp/ollama.log 2>&1 &
  sleep 3
fi

MODEL="${1:-qwen3-vl:4b}"
echo "Pulling vision & computer-use model: ${MODEL} (zero API costs, zero token limits)..."
ollama pull "${MODEL}"

read -r -p "Also install offline speech (faster-whisper + Kokoro TTS + PyAutoGUI + OCR)? [y/N] " REPLY
if [[ "${REPLY:-N}" =~ ^[Yy]$ ]]; then
  [ -d ".venv" ] && source .venv/bin/activate
  pip install -r requirements-voice.txt
fi

echo "Done! Run ./start.sh and enjoy SkyLocal with zero cloud token limits."
