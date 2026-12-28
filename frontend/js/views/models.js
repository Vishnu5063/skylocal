import { Icons } from "../icons.js";

export function renderModelsView(root, ctx) {
  const { state, apiFetch, toast, escapeHtml, refreshHealth, voiceCtrl } = ctx;
  let hwData = null;
  let pullingModel = null;
  let pullStatus = "";
  let pullPct = 0;

  async function load() {
    try {
      await refreshHealth();
      hwData = await apiFetch("/api/hardware");
      draw();
    } catch (err) {
      toast("Hardware scan failed: " + err.message, "danger");
    }
  }

  async function pullModel(modelId) {
    pullingModel = modelId;
    pullStatus = "Connecting to local Ollama…";
    pullPct = 2;
    draw();
    try {
      const resp = await fetch("/api/models/pull", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ model: modelId }),
      });
      const reader = resp.body.getReader();
      const decoder = new TextDecoder();
      while (true) {
        const { done, value } = await reader.read();
        if (done) break;
        const text = decoder.decode(value);
        for (const line of text.split("\n")) {
          if (!line.startsWith("data: ")) continue;
          const ev = JSON.parse(line.slice(6));
          pullStatus = ev.error || ev.status || "Downloading…";
          if (typeof ev.percent === "number") pullPct = ev.percent;
          const stEl = root.querySelector("#pull-status-text");
          const barEl = root.querySelector("#pull-bar-fill");
          if (stEl) stEl.textContent = pullStatus + (ev.percent ? ` (${ev.percent}%)` : "");
          if (barEl && ev.percent != null) barEl.style.width = `${ev.percent}%`;
        }
      }
      toast(`Finished pulling ${modelId}`, "ok");
      pullingModel = null;
      await load();
    } catch (err) {
      toast("Pull failed (ensure Ollama is running): " + err.message, "danger");
      pullingModel = null;
      draw();
    }
  }

  function draw() {
    const hw = hwData?.hardware;
    const catalog = hwData?.catalog || [];
    const installedNames = new Set((state.health?.llm?.models || []).map((m) => (typeof m === "string" ? m : m.name)));
    const vc = state.health?.voice || {};

    root.innerHTML = `
      <div class="page-pad">
        <div class="section-header">
          <div>
            <h2>Local Models &amp; Voice Engines</h2>
            <p>100% unlimited local inference — zero API bills, zero "tokens over" messages, complete privacy.</p>
          </div>
          <button type="button" class="btn btn-sm" id="mod-refresh-btn">${Icons.refresh()} Rescan</button>
        </div>

        <!-- Hardware Scan Cards -->
        <div class="grid-3">
          <div class="surface-card">
            <div class="muted">Memory &amp; Compute</div>
            <div class="stat-value">${hw ? `${hw.ram_total_gb} GB` : "—"}</div>
            <div class="muted">${hw ? `${hw.os} · ${hw.cpu_cores} cores · ${hw.gpu.name}` : "Scanning…"}</div>
          </div>
          <div class="surface-card">
            <div class="muted">Recommended Model</div>
            <div class="stat-value mono" style="font-size:19px">${hw ? escapeHtml(hw.recommended_vision_model) : "qwen3-vl:4b"}</div>
            <div class="muted">Tier: ${hw ? escapeHtml(hw.tier) : "standard"} &middot; Unlimited tokens</div>
          </div>
          <div class="surface-card">
            <div class="muted">Ollama Connection</div>
            <div class="stat-value" style="font-size:19px;color:${state.health?.llm?.connected ? "var(--ok)" : "var(--warn)"}">
              ${state.health?.llm?.connected ? "Connected" : "Not running"}
            </div>
            <div class="muted">${state.health?.llm?.connected ? `${installedNames.size} local model(s) ready` : "Run `ollama serve` or install_models.sh"}</div>
          </div>
        </div>

        ${pullingModel ? `
          <div class="surface-card">
            <div style="display:flex;justify-content:space-between;margin-bottom:8px">
              <strong>Downloading ${escapeHtml(pullingModel)}</strong>
              <span class="muted" id="pull-status-text">${escapeHtml(pullStatus)}</span>
            </div>
            <div class="progress-track"><div class="progress-fill" id="pull-bar-fill" style="width:${pullPct}%"></div></div>
          </div>
        ` : ""}

        <!-- Model Catalog -->
        <div class="surface-card">
          <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:14px;flex-wrap:wrap;gap:8px">
            <h3 style="margin:0;font-size:16px">Curated Open-Weight Models (2026 Benchmarks)</h3>
            <span class="tag ok">&infin; Free &amp; Unlimited</span>
          </div>
          <div class="item-list">
            ${catalog.map((m) => {
              const installed = installedNames.has(m.id);
              const active = state.settings.vision_model === m.id || state.settings.chat_model === m.id;
              return `
                <div class="list-row" style="flex-wrap:wrap">
                  <div class="list-row-main">
                    <div style="display:flex;align-items:center;gap:8px;flex-wrap:wrap">
                      <span class="list-row-title">${escapeHtml(m.name)}</span>
                      <span class="mono muted">${escapeHtml(m.id)}</span>
                      <span class="tag">${m.size_gb} GB</span>
                      <span class="tag ${m.supports_vision ? "accent" : ""}">${m.supports_vision ? "Vision + Actions" : "Reasoning"}</span>
                      ${m.recommended ? `<span class="tag ok">Recommended</span>` : ""}
                      ${active ? `<span class="tag ok">Active</span>` : ""}
                    </div>
                    <div class="list-row-sub">${escapeHtml(m.accuracy_note)} &middot; ${escapeHtml(m.speed_tier)} &middot; ${escapeHtml(m.best_for)}</div>
                  </div>
                  <div style="display:flex;gap:6px">
                    <button type="button" class="btn btn-sm ${active ? "btn-ok" : ""}" data-use-model="${escapeHtml(m.id)}" data-is-vis="${m.supports_vision}">
                      ${active ? "Selected" : "Set active"}
                    </button>
                    <button type="button" class="btn btn-sm btn-primary" data-pull-model="${escapeHtml(m.id)}" ${pullingModel ? "disabled" : ""}>
                      ${installed ? "Update" : "Pull"}
                    </button>
                  </div>
                </div>
              `;
            }).join("")}
          </div>
        </div>

        <!-- Custom OpenAI-Compatible Server + Speech Engines -->
        <div class="grid-2">
          <div class="surface-card">
            <h3 style="margin:0 0 10px;font-size:15px">Connect Local Server (Ollama / LM Studio / llama.cpp)</h3>
            <form id="provider-form" style="display:flex;flex-direction:column;gap:10px">
              <label class="muted">Provider
                <select class="select" id="prov-select">
                  <option value="ollama" ${state.settings.llm_provider === "ollama" ? "selected" : ""}>Ollama (Recommended, 1-click pulls)</option>
                  <option value="openai_compat" ${state.settings.llm_provider === "openai_compat" ? "selected" : ""}>OpenAI-compatible (LM Studio / vLLM / llama.cpp)</option>
                </select>
              </label>
              <label class="muted">Ollama URL
                <input class="input mono" id="ollama-url-input" value="${escapeHtml(state.settings.ollama_url || "http://127.0.0.1:11434")}" />
              </label>
              <label class="muted">Custom OpenAI-Compatible URL
                <input class="input mono" id="compat-url-input" value="${escapeHtml(state.settings.openai_compat_url || "http://127.0.0.1:1234/v1")}" />
              </label>
              <button type="submit" class="btn btn-primary btn-sm" style="align-self:flex-start">Save endpoint</button>
            </form>
          </div>

          <div class="surface-card">
            <h3 style="margin:0 0 10px;font-size:15px">Local Voice Stack (STT &amp; TTS)</h3>
            <div class="item-list" style="margin-bottom:12px">
              <div class="list-row">
                <div class="list-row-main">
                  <div class="list-row-title">Speech Recognition (STT)</div>
                  <div class="list-row-sub">${vc.faster_whisper ? "faster-whisper offline active" : "Browser Web Speech active (install faster-whisper for offline)"}</div>
                </div>
                <span class="tag ${vc.faster_whisper ? "ok" : "accent"}">${vc.faster_whisper ? "Local" : "Ready"}</span>
              </div>
              <div class="list-row">
                <div class="list-row-main">
                  <div class="list-row-title">Voice Synthesis (TTS)</div>
                  <div class="list-row-sub">${vc.kokoro_onnx ? "Kokoro-82M lifelike local voice active" : "Browser SpeechSynthesis ready (install Kokoro for studio voice)"}</div>
                </div>
                <span class="tag ${vc.kokoro_onnx ? "ok" : "accent"}">${vc.kokoro_onnx ? "Local" : "Ready"}</span>
              </div>
            </div>
            <div style="display:flex;gap:8px;align-items:center;flex-wrap:wrap">
              <select class="select" id="whisper-model-sel" style="width:auto;min-width:140px">
                ${(vc.whisper_models || [{ id: "base", note: "Default" }]).map((w) => `<option value="${w.id}" ${state.settings.whisper_model === w.id ? "selected" : ""}>Whisper ${w.id}</option>`).join("")}
              </select>
              <button type="button" class="btn btn-sm" id="test-voice-btn">${Icons.volume()} Test voice</button>
            </div>
          </div>
        </div>
      </div>
    `;

    root.querySelector("#mod-refresh-btn")?.addEventListener("click", load);
    root.querySelectorAll("[data-pull-model]").forEach((b) =>
      b.addEventListener("click", () => pullModel(b.dataset.pullModel))
    );
    root.querySelectorAll("[data-use-model]").forEach((b) =>
      b.addEventListener("click", async () => {
        const id = b.dataset.useModel;
        const patch = b.dataset.isVis === "true" ? { vision_model: id, chat_model: id } : { chat_model: id };
        state.settings = await apiFetch("/api/settings", { method: "PATCH", body: patch });
        toast(`Active local model set to ${id}`, "ok");
        draw();
      })
    );
    root.querySelector("#provider-form")?.addEventListener("submit", async (e) => {
      e.preventDefault();
      state.settings = await apiFetch("/api/settings", {
        method: "PATCH",
        body: {
          llm_provider: root.querySelector("#prov-select").value,
          ollama_url: root.querySelector("#ollama-url-input").value.trim(),
          openai_compat_url: root.querySelector("#compat-url-input").value.trim(),
        },
      });
      toast("Endpoint saved.", "ok");
      load();
    });
    root.querySelector("#whisper-model-sel")?.addEventListener("change", async (e) => {
      state.settings = await apiFetch("/api/settings", { method: "PATCH", body: { whisper_model: e.target.value } });
      toast(`Whisper model set to ${e.target.value}`, "ok");
    });
    root.querySelector("#test-voice-btn")?.addEventListener("click", () => {
      voiceCtrl.speak("Hello! SkyLocal is ready on your PC and phone with unlimited local memory.", true);
    });
  }

  draw();
  load();
  return null;
}
