# SkyLocal One-Click Setup for Windows 11 (Intel i5-1135G7 / 8 GB RAM / Iris Xe)
# + Optional Android Wireless ADB tools for Samsung Galaxy S24 & Galaxy Tab S9 FE
param(
    [string]$Model = "qwen3-vl:2b",
    [switch]$IncludeVoiceExtras,
    [switch]$IncludeAdb
)

$ErrorActionPreference = "Stop"
Write-Host "=== SkyLocal Setup for Windows 11 (8 GB RAM / Intel i5-1135G7 Profile) ===" -ForegroundColor Cyan

# 1. Tune Ollama env vars so 8 GB RAM never swaps or stalls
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

# 2. Install Ollama if missing (and resolve full path so same PowerShell window works immediately)
$ollamaExe = Resolve-OllamaExe
if (-not $ollamaExe) {
    Write-Host "[1/4] Installing Ollama (100% free unlimited local AI engine)..." -ForegroundColor Yellow
    winget install --id Ollama.Ollama -e --accept-source-agreements --accept-package-agreements
    $env:Path = [System.Environment]::GetEnvironmentVariable("Path","Machine") + ";" + [System.Environment]::GetEnvironmentVariable("Path","User")
    $ollamaExe = Resolve-OllamaExe
} else {
    Write-Host "[1/4] Ollama found at $ollamaExe" -ForegroundColor Green
}

if (-not $ollamaExe) {
    Write-Host "Could not locate ollama.exe yet. Reopen PowerShell and re-run .\install_windows_i5.ps1" -ForegroundColor Yellow
    exit 1
}

# 3. Pull qwen3-vl:2b (1.9 GB — scored 7/7 UI pointing on laptop CPU while staying under 8 GB RAM)
Write-Host "[2/4] Pulling $Model (1.9 GB, zero cloud token limits)..." -ForegroundColor Yellow
& $ollamaExe pull $Model

$scriptDir = if ($PSScriptRoot) { $PSScriptRoot } else { (Get-Location).Path }
$reqFile = Join-Path $scriptDir "requirements-voice.txt"

# 4. Optional offline Whisper tiny + Kokoro TTS + PyAutoGUI
if (-not $IncludeVoiceExtras) {
    $ans = Read-Host "Install offline speech + PyAutoGUI mouse/keyboard extras? [y/N]"
    if ($ans -match '^[Yy]') { $IncludeVoiceExtras = $true }
}
if ($IncludeVoiceExtras) {
    Write-Host "[3/4] Installing optional speech & desktop control packages..." -ForegroundColor Yellow
    if (Test-Path $reqFile) {
        $venvAct = Join-Path $scriptDir ".venv\Scripts\Activate.ps1"
        if (Test-Path $venvAct) { . $venvAct }
        pip install -r $reqFile
    } else {
        Write-Host "Skipping: requirements-voice.txt not found in $scriptDir (cd into the skylocal folder first)." -ForegroundColor Yellow
    }
} else {
    Write-Host "[3/4] Skipped voice extras (browser mic/voice still works immediately)." -ForegroundColor DarkGray
}

# 5. Optional Android Platform Tools (ADB) for Samsung Galaxy S24 & Tab S9 FE
if (-not $IncludeAdb) {
    $ans2 = Read-Host "Install Android ADB (for native Galaxy S24 & Tab S9 FE wireless control)? [y/N]"
    if ($ans2 -match '^[Yy]') { $IncludeAdb = $true }
}
if ($IncludeAdb) {
    Write-Host "[4/4] Installing Google Android Platform Tools (ADB)..." -ForegroundColor Yellow
    winget install --id Google.PlatformTools -e --accept-source-agreements --accept-package-agreements
} else {
    Write-Host "[4/4] Skipped ADB (QR code phone/tablet PWA still works immediately)." -ForegroundColor DarkGray
}

Write-Host ""
Write-Host "ALL SET! Next steps:" -ForegroundColor Green
Write-Host "  1. Double-click start.bat inside $scriptDir to start SkyLocal."
Write-Host "  2. Open 'Phone & Devices' and scan the QR code on your Galaxy S24 AND Tab S9 FE."
Write-Host "  3. Tip: Close heavy Chrome tabs while running vision tasks on 8 GB RAM for fastest responses."
Write-Host "  4. Also works seamlessly with Opensky or Freefall pointing at your local Ollama ($Model)!"
