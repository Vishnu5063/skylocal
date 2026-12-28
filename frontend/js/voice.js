// Dual-mode Voice Engine: local faster-whisper / Kokoro-82M when available + zero-setup Web Speech API fallback.

export class VoiceController {
  constructor({ onTranscript, onInterim, onStateChange, onError }) {
    this.onTranscript = onTranscript;
    this.onInterim = onInterim;
    this.onStateChange = onStateChange;
    this.onError = onError;

    this.listening = false;
    this.speaking = false;
    this.continuous = false;
    this.language = "auto";
    this.recognition = null;
    this.mediaRecorder = null;
    this.audioChunks = [];
    this.serverCapabilities = {};
    this._currentAudio = null;
  }

  setCapabilities(caps) {
    this.serverCapabilities = caps || {};
  }

  stopSpeaking() {
    if (this._currentAudio) {
      try { this._currentAudio.pause(); } catch {}
      this._currentAudio = null;
    }
    if ("speechSynthesis" in window) {
      try { window.speechSynthesis.cancel(); } catch {}
    }
    this.speaking = false;
    this._emitState();
  }

  _emitState() {
    this.onStateChange?.({ listening: this.listening, speaking: this.speaking });
  }

  toggleListening({ continuous = false, language = "auto" } = {}) {
    if (this.listening) {
      this.stopListening();
    } else {
      this.startListening({ continuous, language });
    }
  }

  async startListening({ continuous = false, language = "auto" } = {}) {
    this.stopSpeaking(); // instant barge-in!
    this.continuous = continuous;
    this.language = language;

    // Prefer local faster-whisper if backend confirms it's installed
    if (this.serverCapabilities.faster_whisper && navigator.mediaDevices?.getUserMedia) {
      try {
        const stream = await navigator.mediaDevices.getUserMedia({ audio: true });
        this.audioChunks = [];
        this.mediaRecorder = new MediaRecorder(stream);
        this.mediaRecorder.ondataavailable = (e) => {
          if (e.data.size > 0) this.audioChunks.push(e.data);
        };
        this.mediaRecorder.onstop = async () => {
          stream.getTracks().forEach((t) => t.stop());
          const blob = new Blob(this.audioChunks, { type: "audio/webm" });
          if (blob.size < 500) return;
          const fd = new FormData();
          fd.append("file", blob, "speech.webm");
          fd.append("language", language);
          try {
            const res = await fetch("/api/voice/transcribe", { method: "POST", body: fd });
            const data = await res.json();
            if (data.ok && data.text) this.onTranscript?.(data.text);
          } catch (err) {
            this.onError?.("Local transcription error: " + err.message);
          }
        };
        this.mediaRecorder.start();
        this.listening = true;
        this._emitState();
        this.onInterim?.("Recording for local Whisper… tap mic again to send");
        return;
      } catch (err) {
        this.onError?.("Microphone permission denied.");
        return;
      }
    }

    // Zero-setup Web Speech API fallback (works out of the box in Chrome/Edge/Safari on PC & Phone)
    const SpeechRec = window.SpeechRecognition || window.webkitSpeechRecognition;
    if (!SpeechRec) {
      this.onError?.("Voice input isn't supported in this browser — install faster-whisper locally or use Chrome/Edge/Safari.");
      return;
    }

    try {
      this.recognition = new SpeechRec();
      this.recognition.continuous = continuous;
      this.recognition.interimResults = true;
      this.recognition.lang = language === "hi" ? "hi-IN" : (language === "es" ? "es-ES" : "en-US");

      this.recognition.onresult = (event) => {
        let interim = "";
        let finalText = "";
        for (let i = event.resultIndex; i < event.results.length; i++) {
          const chunk = event.results[i][0].transcript;
          if (event.results[i].isFinal) finalText += chunk;
          else interim += chunk;
        }
        if (interim) this.onInterim?.(interim.trim());
        if (finalText.trim()) {
          this.onInterim?.("");
          this.onTranscript?.(finalText.trim());
        }
      };

      this.recognition.onerror = (ev) => {
        if (ev.error !== "no-speech" && ev.error !== "aborted") {
          this.onError?.(`Mic notice: ${ev.error}`);
        }
        this.listening = false;
        this._emitState();
      };

      this.recognition.onend = () => {
        if (this.continuous && this.listening) {
          try { this.recognition.start(); return; } catch {}
        }
        this.listening = false;
        this.onInterim?.("");
        this._emitState();
      };

      this.recognition.start();
      this.listening = true;
      this._emitState();
    } catch (err) {
      this.listening = false;
      this._emitState();
      this.onError?.("Could not start microphone: " + err.message);
    }
  }

  stopListening() {
    this.continuous = false;
    this.listening = false;
    if (this.mediaRecorder && this.mediaRecorder.state !== "inactive") {
      try { this.mediaRecorder.stop(); } catch {}
      this.mediaRecorder = null;
    }
    if (this.recognition) {
      try { this.recognition.stop(); } catch {}
      this.recognition = null;
    }
    this.onInterim?.("");
    this._emitState();
  }

  async speak(text, enabled = true) {
    if (!enabled || !text) return;
    const clean = text
      .replace(/```[\s\S]*?```/g, "code block shown on screen")
      .replace(/\[([^\]]+)\]\([^)]+\)/g, "$1")
      .replace(/[*_`#>]/g, "")
      .replace(/\s+/g, " ")
      .trim()
      .slice(0, 500);
    if (!clean) return;

    this.stopSpeaking();

    // Try local Kokoro-82M WAV first if backend reports it installed
    if (this.serverCapabilities.kokoro_onnx) {
      try {
        const resp = await fetch("/api/voice/speak", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ text: clean }),
        });
        if (resp.ok && resp.headers.get("content-type")?.includes("audio/wav")) {
          const blob = await resp.blob();
          const url = URL.createObjectURL(blob);
          const audio = new Audio(url);
          this._currentAudio = audio;
          this.speaking = true;
          this._emitState();
          audio.onended = () => {
            URL.revokeObjectURL(url);
            this.speaking = false;
            this._emitState();
          };
          await audio.play();
          return;
        }
      } catch {}
    }

    // Fallback: instant browser SpeechSynthesis
    if ("speechSynthesis" in window) {
      try {
        const utt = new SpeechSynthesisUtterance(clean);
        utt.rate = 1.03;
        utt.onstart = () => { this.speaking = true; this._emitState(); };
        utt.onend = () => { this.speaking = false; this._emitState(); };
        utt.onerror = () => { this.speaking = false; this._emitState(); };
        window.speechSynthesis.speak(utt);
      } catch {}
    }
  }
}
