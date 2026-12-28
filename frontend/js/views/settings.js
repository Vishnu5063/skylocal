export function renderSettingsView(root, ctx) {
  const { state, apiFetch, toast, applyTheme, escapeHtml } = ctx;
  const s = state.settings;

  async function save(patch) {
    try {
      const updated = await apiFetch("/api/settings", { method: "PATCH", body: patch });
      state.settings = updated;
      if (patch.theme) applyTheme(patch.theme);
      toast("Setting updated.", "ok");
    } catch (err) {
      toast("Could not save: " + err.message, "danger");
    }
  }

  root.innerHTML = `
    <div class="page-pad">
      <div class="section-header">
        <div>
          <h2>Safety, Voice &amp; Preferences</h2>
          <p>Tune how carefully SkyLocal confirms actions, how fast it moves, and how it listens.</p>
        </div>
      </div>

      <div class="surface-card">
        <h3 style="margin:0 0 6px;font-size:15px">Control &amp; Safety (Skydive Guardrails)</h3>

        <div class="setting-row">
          <div>
            <strong>Approval mode</strong>
            <div class="muted">Guide Only draws annotations without touching apps; Ask Always confirms every click/type; Smart Auto pauses only on risky actions.</div>
          </div>
          <div class="setting-control">
            <select class="select" data-key="approval_mode">
              <option value="guide" ${s.approval_mode === "guide" ? "selected" : ""}>Guide Only (Safest)</option>
              <option value="ask" ${s.approval_mode === "ask" ? "selected" : ""}>Ask Always</option>
              <option value="smart" ${s.approval_mode === "smart" ? "selected" : ""}>Smart Auto (Recommended)</option>
            </select>
          </div>
        </div>

        <div class="setting-row">
          <div>
            <strong>Action speed</strong>
            <div class="muted">How quickly SkyLocal moves the cursor and types after approval.</div>
          </div>
          <div class="setting-control">
            <select class="select" data-key="action_speed">
              <option value="deliberate" ${s.action_speed === "deliberate" ? "selected" : ""}>Deliberate (Easy to follow)</option>
              <option value="balanced" ${s.action_speed === "balanced" ? "selected" : ""}>Balanced</option>
              <option value="fast" ${s.action_speed === "fast" ? "selected" : ""}>Fast</option>
            </select>
          </div>
        </div>

        <div class="setting-row">
          <div>
            <strong>Zoom verification preview</strong>
            <div class="muted">Shows a 2.5&times; magnified crosshair crop on approval cards to prevent misclicks.</div>
          </div>
          <label class="switch"><input type="checkbox" data-bool="zoom_verify" ${s.zoom_verify ? "checked" : ""} /><span class="switch-slider"></span></label>
        </div>

        <div class="setting-row">
          <div>
            <strong>Set-of-Mark numbered badges</strong>
            <div class="muted">Stamps control numbers onto screenshots so local vision models achieve 90%+ click accuracy.</div>
          </div>
          <label class="switch"><input type="checkbox" data-bool="show_som_badges" ${s.show_som_badges ? "checked" : ""} /><span class="switch-slider"></span></label>
        </div>
      </div>

      <div class="surface-card">
        <h3 style="margin:0 0 6px;font-size:15px">Voice &amp; Language</h3>

        <div class="setting-row">
          <div>
            <strong>Wake phrase</strong>
            <div class="muted">Automatically stripped before sending spoken commands.</div>
          </div>
          <div class="setting-control">
            <input class="input" data-key="wake_word" value="${escapeHtml(s.wake_word || "hey sky")}" />
          </div>
        </div>

        <div class="setting-row">
          <div>
            <strong>Speech language</strong>
            <div class="muted">Controls voice recognition language (instant shortcuts support English, Hindi &amp; Spanish).</div>
          </div>
          <div class="setting-control">
            <select class="select" data-key="language">
              <option value="auto" ${s.language === "auto" ? "selected" : ""}>Automatic / English</option>
              <option value="hi" ${s.language === "hi" ? "selected" : ""}>Hindi (हिन्दी)</option>
              <option value="es" ${s.language === "es" ? "selected" : ""}>Spanish (Español)</option>
            </select>
          </div>
        </div>

        <div class="setting-row">
          <div>
            <strong>Speak replies aloud</strong>
            <div class="muted">Reads voice-initiated answers out loud using local Kokoro TTS or browser voice.</div>
          </div>
          <label class="switch"><input type="checkbox" data-bool="speak_replies" ${s.speak_replies ? "checked" : ""} /><span class="switch-slider"></span></label>
        </div>

        <div class="setting-row">
          <div>
            <strong>Continuous listening mode</strong>
            <div class="muted">Keeps the microphone open for back-and-forth conversations (tap Stop or say "stop" anytime).</div>
          </div>
          <label class="switch"><input type="checkbox" data-bool="continuous_listen" ${s.continuous_listen ? "checked" : ""} /><span class="switch-slider"></span></label>
        </div>
      </div>

      <div class="surface-card">
        <h3 style="margin:0 0 6px;font-size:15px">Appearance &amp; Infinite Context</h3>

        <div class="setting-row">
          <div>
            <strong>Theme</strong>
            <div class="muted">Choose Obsidian Graphite (dark) or Daylight Alabaster (light).</div>
          </div>
          <div class="setting-control">
            <select class="select" data-key="theme">
              <option value="dark" ${s.theme === "dark" ? "selected" : ""}>Obsidian Dark</option>
              <option value="light" ${s.theme === "light" ? "selected" : ""}>Daylight Light</option>
            </select>
          </div>
        </div>

        <div class="setting-row">
          <div>
            <strong>Rolling compaction window</strong>
            <div class="muted">Auto-summarizes older turns after this many messages so conversations run indefinitely without hitting token limits.</div>
          </div>
          <div class="setting-control">
            <input class="input" type="number" min="8" max="80" data-num="max_context_messages" value="${s.max_context_messages || 24}" />
          </div>
        </div>
      </div>

      <div class="surface-card">
        <h3 style="margin:0 0 8px;font-size:15px">Keyboard Shortcuts</h3>
        <div class="grid-2">
          <div class="list-row"><span class="list-row-title">Focus command bar</span><span class="tag mono">Ctrl + Space</span></div>
          <div class="list-row"><span class="list-row-title">Emergency Stop</span><span class="tag mono">Esc &times; 2</span></div>
        </div>
      </div>
    </div>
  `;

  root.querySelectorAll("[data-key]").forEach((el) =>
    el.addEventListener("change", () => save({ [el.dataset.key]: el.value }))
  );
  root.querySelectorAll("[data-bool]").forEach((el) =>
    el.addEventListener("change", () => save({ [el.dataset.bool]: el.checked }))
  );
  root.querySelectorAll("[data-num]").forEach((el) =>
    el.addEventListener("change", () => save({ [el.dataset.num]: Number(el.value) }))
  );

  return null;
}
