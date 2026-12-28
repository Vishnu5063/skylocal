# Windows PowerShell installer for Ollama + Qwen3-VL + Optional Offline Speech
# Automatically refreshes PATH after winget install and falls back to the default Ollama path.
param([string]$Model = "")

$ErrorActionPreference = "Stop"
Write-Host "=== Installing Unlimited Local AI Stack for SkyLocal ===" -ForegroundColor Cyan

# Auto-pick qwen3-vl:2b on <= 9 GB RAM PCs (like Intel i5-1135G7 / 8 GB) to prevent swapping
if (-not $Model) {
    $ramGb = [math]::Round((Get-CimInstance Win32_ComputerSystem).TotalPhysicalMemory / 1GB, 1)
    if ($ramGb -le 9.5) {
        $Model = "qwen3-vl:2b"
        Write-Host "Detected $ramGb GB RAM -> selecting $Model (fast, 1.9 GB, zero swapping)" -ForegroundColor Cyan
    } else {
        $Model = "qwen3-vl:4b"
        Write-Host "Detected $ramGb GB RAM -> selecting $Model" -ForegroundColor Cyan
    }
}

# Keep Ollama lean on RAM
[System.Environment]::SetEnvironmentVariable("OLLAMA_NUM_PARALLEL", "1", "User")
[System.Environment]::SetEnvironmentVariable("OLLAMA_MAX_LOADED_MODELS", "1", "User")
[System.Environment]::SetEnvironmentVariable("OLLAMA_KEEP_ALIVE", "10m", "User")
$env:OLLAMA_NUM_PARALLEL = "1"
$env:OLLAMA_MAX_LOADED_MODELS = "1"
$env:OLLAMA_KEEP_ALIVE = "10m"

function Resolve-OllamaExe {
    $cmd = Get-Command ollama -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    $fallback = Join-Path $env:LOCALAPPDATA "Programs\Ollama\ollama.exe"
    if (Test-Path $fallback) { return $fallback }
    return $null
}

$ollamaExe = Resolve-OllamaExe
if (-not $ollamaExe) {
    Write-Host "Installing Ollama via winget..."
    winget install --id Ollama.Ollama -e --accept-source-agreements --accept-package-agreements
    $env:Path = [System.Environment]::GetEnvironmentVariable("Path","Machine") + ";" + [System.Environment]::GetEnvironmentVariable("Path","User")
    $ollamaExe = Resolve-OllamaExe
}

if (-not $ollamaExe) {
    Write-Host "Ollama installed, please close and reopen PowerShell then run: ollama pull $Model" -ForegroundColor Yellow
    exit 1
}

Write-Host "Pulling local vision & action model: $Model ..." -ForegroundColor Yellow
& $ollamaExe pull $Model

$scriptDir = if ($PSScriptRoot) { $PSScriptRoot } else { (Get-Location).Path }
$reqFile = Join-Path $scriptDir "requirements-voice.txt"

$ans = Read-Host "Also install offline speech (faster-whisper + Kokoro TTS + PyAutoGUI + OCR)? [y/N]"
if ($ans -match '^[Yy]') {
    if (Test-Path $reqFile) {
        $venvAct = Join-Path $scriptDir ".venv\Scripts\Activate.ps1"
        if (Test-Path $venvAct) { . $venvAct }
        pip install -r $reqFile
    } else {
        Write-Host "Could not find requirements-voice.txt in $scriptDir. Run this script from inside the skylocal folder." -ForegroundColor Yellow
    }
}

Write-Host "All set! Double-click start.bat inside $scriptDir to launch SkyLocal." -ForegroundColor Green
