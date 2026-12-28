# Windows PowerShell installer for Ollama + Qwen3-VL + Optional Offline Speech
param([string]$Model = "qwen3-vl:4b")

Write-Host "=== Installing Unlimited Local AI Stack for SkyLocal ===" -ForegroundColor Cyan

if (-not (Get-Command ollama -ErrorAction SilentlyContinue)) {
    Write-Host "Installing Ollama via winget..."
    winget install --id Ollama.Ollama -e --accept-source-agreements --accept-package-agreements
}

Write-Host "Pulling local vision & action model: $Model ..."
ollama pull $Model

$ans = Read-Host "Also install offline speech (faster-whisper + Kokoro TTS + PyAutoGUI + OCR)? [y/N]"
if ($ans -match '^[Yy]') {
    if (Test-Path ".\.venv\Scripts\Activate.ps1") { . .\.venv\Scripts\Activate.ps1 }
    pip install -r requirements-voice.txt
}

Write-Host "All set! Double-click start.bat to launch SkyLocal." -ForegroundColor Green
