import { Icons } from "../icons.js";

const QUICK_PROMPTS = [
  "system status",
  "show numbers",
  "search best local AI models 2026",
  "calc 18% of 2450",
  "remember I prefer dark mode",
  "note Check phone wireless ADB later",
  "task Review supplier quotes",
];

export function renderAssistantView(root, ctx) {
  const { state, sendMessage, decideApproval, voiceCtrl, apiFetch, toast, escapeHtml, renderMarkdown, navigate } = ctx;
  const { listening, speaking } = state.voiceState;

  const approvalHtml = state.approvals.map((apr) => `
    <div class="approval-card" data-apr="${apr.id}">
      ${apr.preview_b64 ? `<img class="approval-zoom" src="data:image/png;base64,${apr.preview_b64}" alt="Magnified target preview" />` : ""}
      <div class="approval-body">
        <div style="display:flex;align-items:center;gap:8px;flex-wrap:wrap">
          <span class="tag ${apr.risk === "high" || apr.risk === "blocked" ? "danger" : "warn"}">${apr.risk.toUpperCase()}</span>
          <strong style="font-size:13.5px">${escapeHtml(apr.summary)}</strong>
        </div>
        <div class="muted">${escapeHtml(apr.reason)}</div>
        <div class="approval-actions">
          <button class="btn btn-sm btn-ok" data-action="allow" data-id="${apr.id}">${Icons.check()} Allow once</button>
          ${apr.risk === "medium" ? `<button class="btn btn-sm" data-action="always" data-id="${apr.id}">Always allow (${escapeHtml(apr.action_type)})</button>` : ""}
          <button class="btn btn-sm btn-danger" data-action="deny" data-id="${apr.id}">${Icons.x()} Deny</button>
        </div>
      </div>
    </div>
  `).join("");

  const messagesHtml = state.messages.length === 0
    ? `
      <div class="welcome-stage">
        <button id="orb-mic-btn" type="button" class="voice-orb-btn ${listening ? "listening" : ""} ${speaking ? "speaking" : ""}" aria-label="Tap to speak to SkyLocal">
          ${Icons.mic(34)}
        </button>
        <h2 class="welcome-title">${listening ? "Listening to you…" : speaking ? "Speaking reply…" : "What should we handle?"}</h2>
        <p class="welcome-sub">Tap the orb to talk hands-free, attach a screen or phone photo, or type any task. Runs locally on your PC and phone with unlimited memory and zero cloud token cutoffs.</p>
        <div class="quick-chips">
          ${QUICK_PROMPTS.map((q) => `<button type="button" class="chip" data-quick="${escapeHtml(q)}">${escapeHtml(q)}</button>`).join("")}
        </div>
      </div>
    `
    : state.messages.map((m) => `
      <div class="msg-row ${m.role}">
        <div class="msg-bubble">${m.role === "user" ? escapeHtml(m.content) : renderMarkdown(m.content)}</div>
        <div class="msg-meta">
          <span>${m.role === "user" ? (m.device === "mobile" ? "Phone" : "You") : "SkyLocal"}</span>
          ${m.metadata?.latency_ms ? `<span>${m.metadata.latency_ms} ms</span>` : ""}
          ${m.metadata?.model ? `<span class="mono">${escapeHtml(m.metadata.model)}</span>` : ""}
          ${m.source === "fast_router" ? `<span class="tag ok">Instant Local</span>` : ""}
          ${m.metadata?.open_view ? `<button class="btn btn-ghost btn-sm" style="padding:1px 6px" data-open-view="${m.metadata.open_view}">Open ${m.metadata.open_view}</button>` : ""}
        </div>
      </div>
    `).join("") + (state.sending ? `<div class="msg-row assistant"><div class="msg-bubble muted">Working on it…</div></div>` : "");

  root.innerHTML = `
    <div class="assistant-view">
      <div class="chat-scroll" id="chat-scroll">
        <div class="chat-inner">
          ${messagesHtml}
        </div>
      </div>

      <div class="composer-wrap">
        ${approvalHtml}
        ${listening ? `
          <div class="live-transcript-bar">
            <div style="display:flex;align-items:center;gap:10px;min-width:0">
              <span class="wave-bars"><span></span><span></span><span></span><span></span></span>
              <span id="interim-text" style="white-space:nowrap;overflow:hidden;text-overflow:ellipsis">${escapeHtml(state.interimTranscript || "Listening… speak naturally")}</span>
            </div>
            <button type="button" class="btn btn-sm btn-ghost" id="stop-mic-inline">Stop mic</button>
          </div>
        ` : ""}
        ${state.attachedImageB64 ? `
          <div class="attachment-strip">
            <img src="${state.attachedImageB64}" alt="Attached preview" />
            <span>Image attached for local vision AI</span>
            <button type="button" class="btn btn-sm btn-ghost" id="clear-img-btn" style="margin-left:auto">${Icons.x()}</button>
          </div>
        ` : ""}
        ${state.attachedScreen ? `
          <div class="attachment-strip">
            ${Icons.screen()}
            <span>Live PC screen with Set-of-Mark numbering will be attached</span>
            <button type="button" class="btn btn-sm btn-ghost" id="clear-screen-btn" style="margin-left:auto">${Icons.x()}</button>
          </div>
        ` : ""}

        <form class="composer-capsule" id="chat-form">
          <button type="button" class="btn btn-ghost btn-icon" id="mic-btn" title="Voice input (hands-free)" style="${listening ? "color:var(--accent);background:var(--accent-soft)" : ""}">
            ${Icons.mic()}
          </button>
          <button type="button" class="btn btn-ghost btn-icon" id="attach-screen-btn" title="Attach live PC screen with numbered controls" style="${state.attachedScreen ? "color:var(--accent);background:var(--accent-soft)" : ""}">
            ${Icons.screen()}
          </button>
          <label class="btn btn-ghost btn-icon" title="Upload photo or phone camera snapshot" style="cursor:pointer">
            ${Icons.camera()}
            <input type="file" id="image-upload-input" accept="image/*" capture="environment" hidden />
          </label>
          <input id="chat-input" class="composer-input" type="text" placeholder="Ask or say a command…" autocomplete="off" />
          <button type="submit" class="btn btn-primary btn-icon" id="send-btn" title="Send" ${state.sending ? "disabled" : ""}>
            ${Icons.send()}
          </button>
        </form>

        <div class="composer-hint">
          <span class="desktop-only-hint"><strong>Ctrl+Space</strong> focus &middot; <strong>Esc &times; 2</strong> stop &middot; Mode: <strong>${escapeHtml(state.settings.approval_mode)}</strong></span>
          <span>${state.contextStats ? `${state.contextStats.total_messages} msgs stored &middot; &infin; rolling memory` : "&infin; zero token limit"}</span>
        </div>
      </div>
    </div>
  `;

  const scroller = root.querySelector("#chat-scroll");
  if (scroller) scroller.scrollTop = scroller.scrollHeight;

  const startVoice = () => voiceCtrl.toggleListening({
    continuous: !!state.settings.continuous_listen,
    language: state.settings.language || "auto",
  });

  root.querySelector("#orb-mic-btn")?.addEventListener("click", startVoice);
  root.querySelector("#mic-btn")?.addEventListener("click", startVoice);
  root.querySelector("#stop-mic-inline")?.addEventListener("click", () => voiceCtrl.stopListening());

  root.querySelector("#attach-screen-btn")?.addEventListener("click", () => {
    state.attachedScreen = !state.attachedScreen;
    renderAssistantView(root, ctx);
  });
  root.querySelector("#clear-screen-btn")?.addEventListener("click", () => {
    state.attachedScreen = false;
    renderAssistantView(root, ctx);
  });
  root.querySelector("#clear-img-btn")?.addEventListener("click", () => {
    state.attachedImageB64 = null;
    renderAssistantView(root, ctx);
  });

  root.querySelector("#image-upload-input")?.addEventListener("change", async (e) => {
    const file = e.target.files?.[0];
    if (!file) return;
    const fd = new FormData();
    fd.append("file", file);
    try {
      const res = await apiFetch("/api/upload/image", { method: "POST", body: fd });
      state.attachedImageB64 = res.image_b64;
      toast("Photo ready — ask your question or tap Send.", "ok");
      renderAssistantView(root, ctx);
    } catch (err) {
      toast("Upload failed: " + err.message, "danger");
    }
  });

  root.querySelector("#chat-form")?.addEventListener("submit", (e) => {
    e.preventDefault();
    const input = root.querySelector("#chat-input");
    const val = input?.value || "";
    if (!val.trim() && !state.attachedImageB64) return;
    input.value = "";
    sendMessage(val, "text");
  });

  root.querySelectorAll("[data-quick]").forEach((btn) =>
    btn.addEventListener("click", () => sendMessage(btn.dataset.quick, "text"))
  );
  root.querySelectorAll("[data-open-view]").forEach((btn) =>
    btn.addEventListener("click", () => navigate(btn.dataset.openView))
  );
  root.querySelectorAll(".approval-actions button").forEach((btn) =>
    btn.addEventListener("click", () => decideApproval(btn.dataset.id, btn.dataset.action))
  );

  return null;
}
