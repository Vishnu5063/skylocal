#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"

echo "=== Starting SkyLocal (Unlimited Local Voice & Screen AI) ==="

if [ ! -d ".venv" ]; then
  echo "[1/3] Creating Python virtual environment..."
  python3 -m venv .venv
fi

source .venv/bin/activate
echo "[2/3] Installing lightweight core dependencies..."
pip install -q --upgrade pip
pip install -q -r requirements.txt

PORT="${SKYLOCAL_PORT:-8765}"
echo "[3/3] Launching SkyLocal server at http://localhost:${PORT}"
echo "      Scan the QR code in 'Phone & Devices' to connect your mobile phone!"
echo "      Press Ctrl+C to stop."

(sleep 1.5 && (command -v open >/dev/null && open "http://localhost:${PORT}" || command -v xdg-open >/dev/null && xdg-open "http://localhost:${PORT}" || true)) &
exec uvicorn backend.main:app --host 0.0.0.0 --port "${PORT}"
