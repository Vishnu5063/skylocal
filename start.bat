@echo off
title SkyLocal - Personal Zero-Limit AI
cd /d "%~dp0"

echo === Starting SkyLocal (Unlimited Local Voice and Screen AI) ===

if not exist ".venv\Scripts\python.exe" (
  echo [1/3] Creating Python virtual environment...
  python -m venv .venv
)

call .venv\Scripts\activate.bat
echo [2/3] Checking core dependencies...
python -m pip install -q --upgrade pip
python -m pip install -q -r requirements.txt

set SKYLOCAL_PORT=8765
echo [3/3] Launching SkyLocal at http://localhost:%SKYLOCAL_PORT%
echo       Open "Phone & Devices" to scan the QR code on your Galaxy S24 or Tab S9 FE!
start "" "http://localhost:%SKYLOCAL_PORT%"
python -m uvicorn backend.main:app --host 0.0.0.0 --port %SKYLOCAL_PORT%
pause
