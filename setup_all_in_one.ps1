# SkyLocal One-Line Automatic Windows Setup (NO git required)
# Run in Windows PowerShell:
#   irm https://raw.githubusercontent.com/Vishnu5063/skylocal/main/setup_all_in_one.ps1 | iex

$ErrorActionPreference = "Continue"
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12

Write-Host ""
Write-Host "=== SkyLocal Automatic Setup (Windows 11 / 8 GB i5 / S24 & Tab S9 FE) ===" -ForegroundColor Cyan

$installDir = Join-Path $env:USERPROFILE "skylocal"
$zipUrl = "https://github.com/Vishnu5063/skylocal/archive/refs/heads/main.zip"
$zipPath = Join-Path $env:TEMP "skylocal-main.zip"
$extractDir = Join-Path $env:TEMP "skylocal-extract"

# 1. Download & unpack latest SkyLocal (no git needed)
Write-Host "[1/5] Downloading SkyLocal from GitHub..." -ForegroundColor Yellow
if (Test-Path $zipPath) { Remove-Item $zipPath -Force }
if (Test-Path $extractDir) { Remove-Item $extractDir -Recurse -Force }
Invoke-WebRequest -UseBasicParsing -Uri $zipUrl -OutFile $zipPath
Expand-Archive -Path $zipPath -DestinationPath $extractDir -Force

$sourceFolder = Join-Path $extractDir "skylocal-main"
if (-not (Test-Path $installDir)) {
    New-Item -ItemType Directory -Path $installDir -Force | Out-Null
}
# Copy files while keeping any existing user data/ and .venv/ folders untouched
Get-ChildItem -Path $sourceFolder -Force | Where-Object { $_.Name -ne "data" -and $_.Name -ne ".venv" } | ForEach-Object {
    $dest = Join-Path $installDir $_.Name
    if ($_.PSIsContainer -and (Test-Path $dest)) {
        Remove-Item -Path $dest -Recurse -Force
    }
    Copy-Item -Path $_.FullName -Destination $dest -Recurse -Force
}
Remove-Item $zipPath -Force -ErrorAction SilentlyContinue
Remove-Item $extractDir -Recurse -Force -ErrorAction SilentlyContinue
Write-Host "      Installed to $installDir" -ForegroundColor Green

# 2. Tune Ollama environment variables for 8 GB RAM laptops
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

# 3. Verify/install Ollama, ensure server is running, and pull qwen3-vl:2b (1.9 GB)
$ollamaExe = Resolve-OllamaExe
if (-not $ollamaExe) {
    Write-Host "[2/5] Installing Ollama via winget..." -ForegroundColor Yellow
    winget install --id Ollama.Ollama -e --accept-source-agreements --accept-package-agreements
    $env:Path = [System.Environment]::GetEnvironmentVariable("Path","Machine") + ";" + [System.Environment]::GetEnvironmentVariable("Path","User")
    $ollamaExe = Resolve-OllamaExe
} else {
    Write-Host "[2/5] Ollama found at $ollamaExe" -ForegroundColor Green
}

if ($ollamaExe) {
    $ollamaUp = $false
    try {
        Invoke-WebRequest -UseBasicParsing -Uri "http://127.0.0.1:11434/api/tags" -TimeoutSec 2 | Out-Null
        $ollamaUp = $true
    } catch {
        $ollamaUp = $false
    }
    if (-not $ollamaUp) {
        Write-Host "      Starting Ollama background service..." -ForegroundColor Yellow
        Start-Process -FilePath $ollamaExe -ArgumentList "serve" -WindowStyle Hidden
        Start-Sleep -Seconds 4
    }

    Write-Host "[3/5] Downloading qwen3-vl:2b (1.9 GB - tuned for 8 GB RAM, zero token limits)..." -ForegroundColor Yellow
    & $ollamaExe pull qwen3-vl:2b
    if ($LASTEXITCODE -ne 0) {
        Write-Host "      Note: model pull returned code $LASTEXITCODE. You can also pull it inside Models & Voice." -ForegroundColor Yellow
    } else {
        Write-Host "      qwen3-vl:2b is ready!" -ForegroundColor Green
    }
} else {
    Write-Host "[2/5] Ollama not found on PATH yet. SkyLocal will still open in Instant Local Mode." -ForegroundColor Yellow
}

# 4. Create Python venv & install lightweight core dependencies
Set-Location $installDir
Write-Host "[4/5] Setting up Python environment & dependencies..." -ForegroundColor Yellow
if (-not (Get-Command python -ErrorAction SilentlyContinue)) {
    Write-Host "      Python not found; installing Python 3.11 via winget..." -ForegroundColor Yellow
    winget install --id Python.Python.3.11 -e --accept-source-agreements --accept-package-agreements
    $env:Path = [System.Environment]::GetEnvironmentVariable("Path","Machine") + ";" + [System.Environment]::GetEnvironmentVariable("Path","User")
}

if (-not (Test-Path (Join-Path $installDir ".venv\Scripts\python.exe"))) {
    python -m venv .venv
}
$venvPy = Join-Path $installDir ".venv\Scripts\python.exe"
& $venvPy -m pip install -q --upgrade pip
& $venvPy -m pip install -r (Join-Path $installDir "requirements.txt")

# 5. Create Desktop shortcut for 1-click launching forever
Write-Host "[5/5] Creating SkyLocal shortcut on your Desktop..." -ForegroundColor Yellow
try {
    $desktop = [Environment]::GetFolderPath("Desktop")
    $lnkPath = Join-Path $desktop "SkyLocal.lnk"
    $wsh = New-Object -ComObject WScript.Shell
    $sc = $wsh.CreateShortcut($lnkPath)
    $sc.TargetPath = Join-Path $installDir "start.bat"
    $sc.WorkingDirectory = $installDir
    $sc.Description = "SkyLocal - Personal Zero-Limit Voice & Screen AI"
    $sc.Save()
    Write-Host "      Created Desktop shortcut: SkyLocal" -ForegroundColor Green
} catch {
    Write-Host "      Skipped Desktop shortcut ($($_.Exception.Message))" -ForegroundColor DarkGray
}

Write-Host ""
Write-Host "DONE! Launching SkyLocal now..." -ForegroundColor Green
Write-Host "  - On your Galaxy S24 & Tab S9 FE: open 'Phone & Devices' and scan the QR code." -ForegroundColor Cyan
Write-Host "  - Optional later: run .\install_windows_i5.ps1 inside $installDir for offline Whisper/ADB." -ForegroundColor Cyan
Start-Process -FilePath (Join-Path $installDir "start.bat") -WorkingDirectory $installDir
