import { Icons } from "./icons.js";
import { VoiceController } from "./voice.js";
import { renderAssistantView } from "./views/assistant.js";
import { renderScreenView } from "./views/screen.js";
import { renderDevicesView } from "./views/devices.js";
import { renderModelsView } from "./views/models.js";
import { renderWorkflowsView } from "./views/workflows.js";
import { renderMemoryView } from "./views/memory.js";
import { renderSettingsView } from "./views/settings.js";

const NAV_ITEMS = [
  { id: "assistant", label: "Assistant", sub: "Listen, see, and act locally with zero token limits", icon: Icons.assistant, mobile: true },
  { id: "screen", label: "Screen Control", sub: "Live vision, Set-of-Mark numbering, annotations & sandbox", icon: Icons.screen, mobile: true },
  { id: "devices", label: "Phone & Devices", sub: "QR pairing, mobile camera AI & Android Wireless ADB", icon: Icons.devices, mobile: true },
  { id: "models", label: "Models & Voice", sub: "Unlimited local Ollama models, Whisper STT & Kokoro TTS", icon: Icons.models, mobile: true },
  { id: "workflows", label: "Workflows", sub: "Reusable voice automations & multi-step commands", icon: Icons.workflows, mobile: false },
  { id: "memory", label: "Memory & Tasks", sub: "Infinite compacted history, notes, reminders & audit log", icon: Icons.memory, mobile: false },
  { id: "settings", label: "Settings", sub: "Safety approvals, speed, wake word, language & theme", icon: Icons.settings, mobile: true },
];

export const state = {
  route: "assistant",
  health: null,
  settings: { theme: "dark", speak_replies: true, continuous_listen: false, approval_mode: "smart", language: "auto" },
  messages: [],
  approvals: [],
  annotations: [],
  screenCapture: null,
  contextStats: null,
  interimTranscript: "",
  voiceState: { listening: false, speaking: false },
  attachedImageB64: null,
  attachedScreen: false,
  agentState: null,
  liveWatch: false,
  autoTaskMode: false,
  sending: false,
  wsConnected: false,
  lastEscTs: 0,
  toast: null,
};

let ws = null;
let viewCleanup = null;

export function escapeHtml(str) {
  return String(str ?? "")
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

export function renderMarkdown(md) {
  const safe = escapeHtml(md);
  let out = safe.replace(/```([\s\S]*?)```/g, (_, code) => `<pre><code>${code.trim()}</code></pre>`);
  out = out.replace(/`([^`]+)`/g, "<code>$1</code>");
  out = out.replace(/\*\*([^*]+)\*\*/g, "<strong>$1</strong>");
  out = out.replace(/_([^_\n]+)_/g, "<em>$1</em>");
  out = out.replace(/\[([^\]]+)\]\((https?:\/\/[^\s)]+)\)/g, '<a href="$2" target="_blank" rel="noopener">$1</a>');
  out = out.replace(/^[-*]\s+(.+)$/gm, "<li>$1</li>");
  out = out.replace(/((?:<li>.*<\/li>\n?)+)/g, "<ul>$1</ul>");
  out = out.replace(/^\d+\.\s+(.+)$/gm, "<li>$1</li>");
  out = out.replace(/\n/g, "<br>");
  out = out.replace(/<br><ul>/g, "<ul>").replace(/<\/ul><br>/g, "</ul>").replace(/<\/li><br><li>/g, "</li><li>");
  return out;
}

export function toast(message, kind = "ok") {
  const root = document.getElementById("toast-root");
  if (!root) return;
  const el = document.createElement("div");
  el.className = `toast ${kind}`;
  el.textContent = message;
  root.appendChild(el);
  setTimeout(() => { el.remove(); }, 3400);
}

export async function apiFetch(url, options = {}) {
  const opts = { ...options };
  if (opts.body && typeof opts.body === "object" && !(opts.body instanceof FormData)) {
    opts.headers = { "Content-Type": "application/json", ...(opts.headers || {}) };
    opts.body = JSON.stringify(opts.body);
  }
  const resp = await fetch(url, opts);
  if (!resp.ok) {
    const errText = await resp.text();
    throw new Error(errText || `HTTP ${resp.status}`);
  }
  return resp.json();
}

export const voiceCtrl = new VoiceController({
  onTranscript: (text) => {
    const wake = (state.settings.wake_word || "").toLowerCase().trim();
    let cleaned = text.trim();
    if (wake && cleaned.toLowerCase().startsWith(wake)) {
      cleaned = cleaned.slice(wake.length).replace(/^[,.\s]+/, "").trim();
    }
    if (cleaned) sendMessage(cleaned, "voice");
  },
  onInterim: (txt) => {
    state.interimTranscript = txt;
    const bar = document.getElementById("interim-text");
    if (bar) bar.textContent = txt || "Listening… speak naturally";
  },
  onStateChange: (vs) => {
    state.voiceState = vs;
    if (state.route === "assistant") renderCurrentView();
  },
  onError: (msg) => toast(msg, "warn"),
});

export async function sendMessage(text, source = "text") {
  if ((!text || !text.trim()) && !state.attachedImageB64) return;
  if (state.sending) return;
  state.sending = true;
  if (state.route !== "assistant") navigate("assistant");
  renderCurrentView();

  const isMobile = window.innerWidth <= 820;
  try {
    const payload = {
      text: (text || "").trim(),
      session_id: "default",
      source,
      device: isMobile ? "mobile" : "pc",
      image_b64: state.attachedImageB64,
      attach_screen: state.attachedScreen,
    };
    state.attachedImageB64 = null;
    state.attachedScreen = false;

    const data = await apiFetch("/api/chat", { method: "POST", body: payload });
    if (data.assistant_message?.content) {
      if (state.settings.speak_replies && (source === "voice" || state.settings.continuous_listen)) {
        voiceCtrl.speak(data.assistant_message.content, true);
      }
      const openView = data.assistant_message.metadata?.open_view;
      if (openView && openView !== state.route) {
        toast(`Switched to ${openView}`, "ok");
      }
    }
    if (data.context) state.contextStats = data.context;
    await refreshHealth();
  } catch (err) {
    toast(`Request failed: ${err.message}`, "danger");
  } finally {
    state.sending = false;
    renderCurrentView();
  }
}

export async function runAgentGoal(goal) {
  const txt = (goal || "").trim();
  if (!txt) return;
  try {
    const isMobile = window.innerWidth <= 820;
    const res = await apiFetch("/api/agent/run", {
      method: "POST",
      body: { goal: txt, device: isMobile ? "mobile" : "pc" },
    });
    state.agentState = res.agent;
    toast("Skydive Auto Task started — type anytime to steer!", "ok");
    renderCurrentView();
  } catch (err) {
    toast("Auto Task error: " + err.message, "danger");
  }
}

export async function steerAgent(text) {
  const txt = (text || "").trim();
  if (!txt) return;
  try {
    await apiFetch("/api/agent/steer", { method: "POST", body: { text: txt } });
    toast(`Steering sent: "${txt}"`, "ok");
  } catch (err) {
    toast("Steer error: " + err.message, "danger");
  }
}

export async function toggleLiveWatch(enabled) {
  try {
    const res = await apiFetch("/api/screen/watch", { method: "POST", body: { enabled: !!enabled } });
    state.liveWatch = !!res.enabled;
    toast(state.liveWatch ? "Live Watch ON (1 fps, change-gated)." : "Live Watch paused.", "ok");
    renderCurrentView();
  } catch (err) {
    toast("Live Watch error: " + err.message, "danger");
  }
}

export async function triggerEmergencyStop() {
  voiceCtrl.stopListening();
  voiceCtrl.stopSpeaking();
  try {
    await apiFetch("/api/stop", { method: "POST" });
    toast("Emergency Stop activated — all actions paused.", "danger");
  } catch (err) {
    toast("Stop sent locally.", "warn");
  }
}

export async function decideApproval(id, decision) {
  try {
    await apiFetch(`/api/approvals/${id}`, { method: "POST", body: { decision } });
    state.approvals = state.approvals.filter((a) => a.id !== id);
    toast(decision === "deny" ? "Action denied." : "Action approved.", decision === "deny" ? "warn" : "ok");
    renderCurrentView();
  } catch (err) {
    toast(`Approval error: ${err.message}`, "danger");
  }
}

export async function refreshHealth() {
  try {
    const h = await apiFetch("/api/health");
    state.health = h;
    state.contextStats = h.context;
    voiceCtrl.setCapabilities(h.voice);
    updateStatusChips();
  } catch {}
}

function updateStatusChips() {
  const dot = document.getElementById("llm-status-dot");
  const txt = document.getElementById("llm-status-text");
  if (dot && txt && state.health) {
    if (state.health.llm?.connected) {
      dot.className = "status-dot ok";
      const label = state.health.llm.provider === "ollama" ? "Ollama Local" : "Local Server";
      txt.textContent = label;
    } else {
      dot.className = "status-dot warn";
      txt.textContent = "Instant Local";
    }
  }
  const wsDot = document.getElementById("ws-status-dot");
  const wsTxt = document.getElementById("ws-status-text");
  if (wsDot && wsTxt) {
    wsDot.className = state.wsConnected ? "status-dot ok" : "status-dot err";
    const total = state.health?.clients?.total || 1;
    wsTxt.textContent = state.wsConnected ? `Live (${total})` : "Offline";
  }
}

export function applyTheme(theme) {
  const t = theme === "light" ? "light" : "dark";
  document.documentElement.setAttribute("data-theme", t);
  const meta = document.querySelector('meta[name="theme-color"]');
  if (meta) meta.setAttribute("content", t === "light" ? "#f6f6f4" : "#0e1013");
}

function renderNav() {
  const desktop = document.getElementById("desktop-nav");
  const mobile = document.getElementById("mobile-nav");
  if (desktop) {
    desktop.innerHTML = NAV_ITEMS.map((item) => `
      <button type="button" class="nav-item ${state.route === item.id ? "active" : ""}" data-route="${item.id}" id="nav-${item.id}">
        ${item.icon()}
        <span>${item.label}</span>
      </button>
    `).join("");
    desktop.querySelectorAll("button").forEach((btn) =>
      btn.addEventListener("click", () => navigate(btn.dataset.route))
    );
  }
  if (mobile) {
    mobile.innerHTML = NAV_ITEMS.filter((i) => i.mobile).map((item) => `
      <button type="button" class="${state.route === item.id ? "active" : ""}" data-route="${item.id}">
        ${item.icon()}
        <span>${item.label.split(" ")[0]}</span>
      </button>
    `).join("");
    mobile.querySelectorAll("button").forEach((btn) =>
      btn.addEventListener("click", () => navigate(btn.dataset.route))
    );
  }
}

export function navigate(route) {
  state.route = route;
  const meta = NAV_ITEMS.find((i) => i.id === route) || NAV_ITEMS[0];
  const t = document.getElementById("topbar-title");
  const s = document.getElementById("topbar-sub");
  if (t) t.textContent = meta.label;
  if (s) s.textContent = meta.sub;
  renderNav();
  renderCurrentView();
}

export function renderCurrentView() {
  if (typeof viewCleanup === "function") {
    try { viewCleanup(); } catch {}
    viewCleanup = null;
  }
  const root = document.getElementById("view-root");
  if (!root) return;

  const ctx = { state, apiFetch, toast, sendMessage, runAgentGoal, steerAgent, toggleLiveWatch, triggerEmergencyStop, decideApproval, voiceCtrl, navigate, refreshHealth, applyTheme, escapeHtml, renderMarkdown };
  if (state.route === "assistant") viewCleanup = renderAssistantView(root, ctx);
  else if (state.route === "screen") viewCleanup = renderScreenView(root, ctx);
  else if (state.route === "devices") viewCleanup = renderDevicesView(root, ctx);
  else if (state.route === "models") viewCleanup = renderModelsView(root, ctx);
  else if (state.route === "workflows") viewCleanup = renderWorkflowsView(root, ctx);
  else if (state.route === "memory") viewCleanup = renderMemoryView(root, ctx);
  else if (state.route === "settings") viewCleanup = renderSettingsView(root, ctx);
}

function connectWebSocket() {
  const proto = location.protocol === "https:" ? "wss" : "ws";
  const isMobile = window.innerWidth <= 820;
  const name = isMobile ? "Mobile Phone" : "PC Browser";
  const url = `${proto}://${location.host}/ws?device=${isMobile ? "mobile" : "pc"}&name=${encodeURIComponent(name)}`;
  ws = new WebSocket(url);

  ws.onopen = () => {
    state.wsConnected = true;
    updateStatusChips();
  };
  ws.onclose = () => {
    state.wsConnected = false;
    updateStatusChips();
    setTimeout(connectWebSocket, 2500);
  };
  ws.onmessage = (ev) => {
    try {
      const msg = JSON.parse(ev.data);
      if (msg.type === "hello") {
        state.annotations = msg.annotations || [];
        state.approvals = msg.approvals || [];
        if (msg.settings) {
          state.settings = msg.settings;
          applyTheme(msg.settings.theme);
        }
        updateStatusChips();
        renderCurrentView();
      } else if (msg.type === "message_created") {
        if (!state.messages.some((m) => m.id === msg.message.id)) {
          state.messages.push(msg.message);
          if (state.route === "assistant") renderCurrentView();
        }
      } else if (msg.type === "chat_cleared") {
        state.messages = [];
        if (state.route === "assistant") renderCurrentView();
      } else if (msg.type === "approval_required") {
        if (!state.approvals.some((a) => a.id === msg.approval.id)) {
          state.approvals.push(msg.approval);
          toast(`Approval needed: ${msg.approval.summary}`, "warn");
          if (state.route === "assistant") renderCurrentView();
        }
      } else if (msg.type === "approval_resolved") {
        state.approvals = state.approvals.filter((a) => a.id !== msg.id);
        if (state.route === "assistant") renderCurrentView();
      } else if (msg.type === "annotations_updated") {
        state.annotations = msg.annotations || [];
        if (state.route === "screen") renderCurrentView();
      } else if (msg.type === "screen_updated") {
        state.screenCapture = msg.capture;
        if (state.route === "screen") renderCurrentView();
      } else if (msg.type === "settings_updated") {
        state.settings = msg.settings;
        applyTheme(msg.settings.theme);
      } else if (msg.type === "timer_done") {
        toast(`Timer finished: ${msg.label}`, "ok");
        voiceCtrl.speak(`Timer finished: ${msg.label}`, state.settings.speak_replies);
      } else if (msg.type === "agent_status") {
        state.agentState = msg.agent;
        if (!msg.agent?.running && msg.agent?.summary) {
          toast(msg.agent.summary, msg.agent.status === "done" ? "ok" : "warn");
          voiceCtrl.speak(msg.agent.summary, state.settings.speak_replies);
        }
        if (state.route === "assistant") renderCurrentView();
      } else if (msg.type === "agent_step") {
        state.agentState = msg.agent;
        if (msg.step?.speak) voiceCtrl.speak(msg.step.speak, state.settings.speak_replies);
        if (state.route === "assistant") renderCurrentView();
      } else if (msg.type === "live_watch_status") {
        state.liveWatch = !!msg.enabled;
        if (state.route === "screen") renderCurrentView();
      } else if (msg.type === "stopped") {
        state.approvals = [];
        if (state.agentState) state.agentState.running = false;
        toast("Stopped all active tasks.", "danger");
        renderCurrentView();
      }
    } catch {}
  };
}

function bindGlobalShortcuts() {
  document.getElementById("rail-stop-btn")?.addEventListener("click", triggerEmergencyStop);
  document.getElementById("topbar-stop-btn")?.addEventListener("click", triggerEmergencyStop);
  document.getElementById("theme-toggle-btn")?.addEventListener("click", async () => {
    const next = state.settings.theme === "light" ? "dark" : "light";
    state.settings.theme = next;
    applyTheme(next);
    try { await apiFetch("/api/settings", { method: "PATCH", body: { theme: next } }); } catch {}
  });

  window.addEventListener("keydown", (e) => {
    // Ctrl+Space or Cmd+Space focuses command bar
    if ((e.ctrlKey || e.metaKey) && e.code === "Space") {
      e.preventDefault();
      navigate("assistant");
      setTimeout(() => document.getElementById("chat-input")?.focus(), 40);
    }
    // Skydive signature: Double-Esc within 900ms triggers instant Stop
    if (e.key === "Escape") {
      const now = Date.now();
      if (now - state.lastEscTs < 900) {
        triggerEmergencyStop();
        state.lastEscTs = 0;
      } else {
        state.lastEscTs = now;
      }
    }
  });
}

async function init() {
  renderNav();
  bindGlobalShortcuts();

  try {
    const [settings, msgData] = await Promise.all([
      apiFetch("/api/settings"),
      apiFetch("/api/messages?session_id=default&limit=100"),
    ]);
    state.settings = settings;
    applyTheme(settings.theme);
    state.messages = msgData.messages || [];
    state.contextStats = msgData.context;
  } catch {}

  await refreshHealth();
  connectWebSocket();
  renderCurrentView();

  if ("serviceWorker" in navigator) {
    navigator.serviceWorker.register("/sw.js").catch(() => {});
  }
}

init();
