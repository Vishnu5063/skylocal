# SkyLocal — Personal Zero-Limit Voice & Screen AI for PC & Mobile

**SkyLocal** is an open, self-hosted personal AI assistant inspired by **OpenAI Skydive** — designed to listen to your voice, see your screen, understand your intent with high accuracy, and take real action across **your PC and mobile phone** with **zero cloud quotas and zero "tokens over" messages**.

## Why It Never Says "Tokens Over"

1. **100% Local Unlimited Inference**: Runs open-weight vision & reasoning models on your own hardware via **Ollama** (or **LM Studio / vLLM / llama.cpp**). Zero API bills, zero per-minute voice caps, zero account lockouts.
2. **Infinite Rolling Memory**: Every conversation is archived in local SQLite (`data/skylocal.db`), while older turns automatically compact into rolling summaries and important facts stay in searchable personal memory — so chats never hit context-window errors.
3. **High Accuracy Hybrid Pipeline**:
   - **Fast Path (<50 ms, 0 LLM wait)**: Instant deterministic router handles English, Hindi, and Spanish voice shortcuts (`scroll down`, `show numbers`, `click 8`, `circle top right`, `search`, `calc`, `note`, `task`, `timer`, `phone screen`, `stop`).
   - **Set-of-Mark (SoM) Grounding**: Stamps numbered badges onto clickable screen controls (OCR + accessibility bounds) so compact local VLMs like `qwen3-vl:4b` hit **90%+ exact control accuracy**.
   - **2.5× Zoom Verification Preview**: Every click approval card renders a magnified crosshair crop around the target before acting.
   - **Android Accessibility XML Control**: Pairs via Wireless ADB to read exact button bounds (`uiautomator dump`) for near-100% tap accuracy on Android phones.

## Quick Start (PC — Windows, macOS, Linux)

### Windows 11 (Zero-Git, Single Line in PowerShell)
Open PowerShell and paste this single line — it downloads SkyLocal, starts Ollama, pulls `qwen3-vl:2b`, installs Python dependencies, creates a **SkyLocal** Desktop shortcut, and launches it:
```powershell
irm https://raw.githubusercontent.com/Vishnu5063/skylocal/main/setup_all_in_one.ps1 | iex
```

### Samsung Galaxy S24 & Tab S9 FE (v6.0 Standalone APK — Skydive Real-Time Edition!)
Download **`SkyLocal-S24-v6.0.apk`** (~33 MB) directly on your S24 **and** Tab S9 FE:  
**https://github.com/Vishnu5063/skylocal/raw/main/releases/SkyLocal-S24-v6.0.apk**
*(Previous releases in `releases/`: `v5.0`, `v4.0`, `v3.0`, `v2.0`, `v1.0`.)*
1. Install the APK and tap **Download Qwen2.5 3B (1.96 GB — Smartest for S24)**, **1.5B (1.04 GB — Balanced / Fast)**, or **0.5B (468 MB — Ultra Fast / Tab S9 FE)** once — embedded `llama.cpp`, **no PC, no cloud, zero token limits**.
2. Enable the one-time permissions: **Screen Control & Vision (Accessibility)** *(on One UI Android 14+, first tap Settings → Apps → SkyLocal → ⋮ → Allow restricted settings)*, **Allow Floating Bar Over Apps**, **Allow Mic, Contacts & Alerts**, and **Allow All Files Access** *(lets voice commands scan Downloads/Documents/WhatsApp/Telegram with zero picker!)*.
3. Tap **Start Floating Bar** — **SkyLocal v6.0** runs Skydive-style real-time control over every app:
   - **Acts Before You Finish Speaking (`SpeculativeRunner`):** safe commands (`open YouTube`, `close YouTube`, `scroll down`, `show numbers`, `flashlight on/off`, `stop`) fire as soon as partial speech stabilizes, saving ~1s per turn while **strictly blocking** premature calls, texts, emails, merges, or notes. Compound tails (`"open YouTube and search lofi"`) execute without duplicating!
   - **Live Gliding Cursor, Arrows, Circles & Edge Halo (`SkydiveCanvasView`):** `"circle Search"`, `"arrow to top right"`, `"point to 4"`, `"annotate Search saying tap here"`, `"sticky note check this"`, `"clear annotations"`
   - **Real-Time Guidance & Safety Controls:** `"no, instead ..."` steers running loops live; **`Mute mic` / `Unmute mic`** silences background listening *without* killing running tasks; **`Stop` / `ruko`** cancels mid-sentence; optional **Accessibility Mode** (narrate every step + larger bar text).
   - **Faster Reactive Loop:** 60s `AppIndexCache` (`<1 ms` app lookups), compact prompt budget, 4–6 CPU threads (`contextSize=1536`), reactive `uiSignature()` polling instead of blind sleeps, plus live `ms` / `s` timing badges.
   - **Full v5.0 Bulk Voice Toolkit Included:** `"merge resume and marksheet pdfs and email them to hr@company.com"`, `"summarize invoice pdf and save as note"`, `"write an email to hr@company.com saying I need leave tomorrow"`, `"whatsapp Rahul saying reached home"`, `"morning"`, `"clean phone"`, `"See"` / `"what is on screen"`, `"research ..."`, `"follow AI news"`, `"brief me"`.
4. *(Optional)* Switch provider in **5. Voice, Safety & Optional Vision Server** to **PC Ollama** (`qwen3-vl:2b`) or an **OpenAI-Compatible Server** (URL + model + API key) for multimodal image vision and larger models.

### 1. Start the App (Manual / Already Downloaded)
- **macOS / Linux:**
  ```bash
  chmod +x start.sh install_models.sh
  ./start.sh
  ```
- **Windows:** Double-click `start.bat`.

The app works **immediately** in Instant Local Mode at `http://localhost:8765`.

### 2. Enable Full Local AI Brain & Vision (Free, Unlimited)
- **Windows 11 (8 GB RAM / Intel i5-1135G7 / Iris Xe recommended script):**
  ```powershell
  .\install_windows_i5.ps1
  ```
  Sets `OLLAMA_NUM_PARALLEL=1`, `OLLAMA_MAX_LOADED_MODELS=1`, `OLLAMA_KEEP_ALIVE=10m`, pulls **`qwen3-vl:2b`** (1.9 GB — fits smoothly in 7.75 GB usable RAM without swapping!), and optionally installs offline speech + **Android ADB Platform Tools** for your **Samsung Galaxy S24** & **Tab S9 FE**.
- **macOS / Linux:** `./install_models.sh` (pass `qwen3-vl:2b` for 8 GB laptops, `qwen3-vl:4b` for 16 GB, or `qwen4:35b-a3b` for 32 GB+ workstations).

Or open **Models & Voice** inside the app to scan your PC's RAM/GPU and pull models with a live progress bar.

### 3. Connect Your Samsung Galaxy S24 & Tab S9 FE (or iPhone)
1. Put your PC, **Galaxy S24**, and **Tab S9 FE** on the same Wi-Fi (or install free **Tailscale** on all three for encrypted 4G/5G access anywhere).
2. Open **Phone & Devices** inside SkyLocal on your PC.
3. Scan the **QR code** with both your S24 and Tab S9 FE cameras.
4. Tap **Add to Home Screen** (Chrome on Samsung/Android, Safari on iPhone) to install as a fullscreen app.

### 4. (Optional) Dual-Device Native Android Control via Wireless ADB
1. On **Galaxy S24** & **Tab S9 FE**: **Settings → Developer Options → Wireless Debugging**.
2. In SkyLocal **Phone & Devices**, enter each device's `IP:Port` and 6-digit pairing code (SkyLocal auto-detects `SM-S92x` as **`s24`** and `SM-X51x` as **`tab`**!).
3. Speak directly to either device:
   - `"s24 screen"` / `"tab screen"`
   - `"open youtube on tab"` / `"open whatsapp on s24"`
   - `"tap Settings on s24"` / `"swipe down on tab"`
   - `"s24 home"` / `"tab back"`

### 5. (Optional) Transparent Click-Through Desktop Overlay
Want Skydive-style glowing pointers, circles, and sticky notes floating directly over your real desktop windows?
```bash
cd desktop
npm install
npm start
```
Shortcuts: **`Ctrl+Space`** (`Cmd+Space` on Mac) toggles the capsule; **`Esc` twice** stops every action immediately.

## How SkyLocal Relates to Opensky & Freefall
Inspired by the best open-source OpenAI Skydive alternatives on GitHub:
- **[saadkamal/opensky](https://github.com/saadkamal/opensky)** (MIT) — inspired our `qwen3-vl:2b` 8 GB laptop recommendation, fast local command routing, Set-of-Mark/UI targeting, and close-up verification.
- **[walidboulanouar/freefall](https://github.com/walidboulanouar/freefall)** (MIT) — inspired our password-manager exclusion list (`Bitwarden`, `1Password`, `KeePass`, `Samsung Pass`, `Windows Security`), login/payment/OTP/close-window confirmation gates, double-send protection, secret-free audit log redaction, and `"again"` instant repeat grammar.
- *(Note: `skydive-project/skydive` is an unrelated real-time network topology analyzer, not a voice/desktop AI agent.)*

**What SkyLocal adds on top:** unified **PC + Galaxy S24 + Tab S9 FE** companion PWA (QR pairing), **dual-Android Wireless ADB** (`uiautomator` XML exact coordinates), **infinite SQLite rolling memory compaction**, built-in **Practice Sandbox**, and **8 GB Intel i5-1135G7 / Iris Xe CPU tuning** (`num_ctx=4096`, `think=false`, `1024px` image downscaling).

## Recommended Local Models (Dec 2026)

| Your PC Specs | Recommended Model | Size | Why |
| --- | --- | --- | --- |
| **8 GB RAM / Intel i5 + Iris Xe** | **`qwen3-vl:2b`** | 1.9 GB | Fastest (~1.1s), 7/7 UI pointing, zero swapping |
| 16 GB RAM / GPU | `qwen3-vl:4b` | 3.3 GB | Stronger OCR & dense small buttons |
| 16–24 GB VRAM / Mac | `qwen3-vl:8b` | 6.1 GB | Dense text, tables & multi-app UIs |
| 32 GB+ Workstation | `qwen4:35b-a3b` | ~23 GB | Flagship MoE vision + 1M context |

## Safety Guardrails
- **Guide Only**: Annotates the screen with circles/pointers/notes without clicking anything.
- **Ask Always**: Shows a magnified preview card and asks before every click, type, or shell command.
- **Smart Auto** (default): Runs safe read/navigation actions automatically and pauses on logins, passwords, OTPs, payments, window closes (`Alt+F4`/`Ctrl+W`), deletes, second message sends, and `sudo`/destructive shell commands.
- **Secret-free logs**: Typed text is redacted to character counts only in SQLite audit logs.
- **Emergency Stop**: Say `stop` / `cancel` / `ruko`, press **`Esc` twice**, or tap the red **Stop** button on PC, S24, or Tab S9 FE.
