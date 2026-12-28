import { Icons } from "../icons.js";

export function renderMemoryView(root, ctx) {
  const { apiFetch, toast, escapeHtml } = ctx;
  let memories = [];
  let notes = [];
  let tasks = [];
  let audit = [];
  let stats = {};

  async function load() {
    const [m, n, t, a] = await Promise.all([
      apiFetch("/api/memories"),
      apiFetch("/api/notes"),
      apiFetch("/api/tasks"),
      apiFetch("/api/audit"),
    ]);
    memories = m.memories || [];
    stats = m.context || {};
    notes = n.notes || [];
    tasks = t.tasks || [];
    audit = a.audit || [];
    draw();
  }

  function draw() {
    root.innerHTML = `
      <div class="page-pad">
        <div class="section-header">
          <div>
            <h2>Infinite Memory, Tasks &amp; Audit</h2>
            <p>Conversations auto-compact into persistent local summaries — you never lose memory or hit token cutoffs.</p>
          </div>
          <button class="btn btn-sm" id="mem-clear-chat-btn">${Icons.trash()} Clear chat history</button>
        </div>

        <div class="grid-3">
          <div class="surface-card">
            <div class="muted">Total Stored Messages</div>
            <div class="stat-value">${stats.total_messages ?? 0}</div>
            <div class="muted">&infin; SQLite persistent archive</div>
          </div>
          <div class="surface-card">
            <div class="muted">Active Context Window</div>
            <div class="stat-value">${stats.active_window ?? 0}</div>
            <div class="muted">${stats.compacted_messages ?? 0} older turns auto-summarized</div>
          </div>
          <div class="surface-card">
            <div class="muted">Saved Knowledge</div>
            <div class="stat-value">${memories.length + notes.length}</div>
            <div class="muted">${memories.length} memories &middot; ${notes.length} notes &middot; ${stats.open_tasks ?? 0} open tasks</div>
          </div>
        </div>

        <div class="grid-2">
          <!-- Memories -->
          <div class="surface-card">
            <h3 style="margin:0 0 10px;font-size:15px">Personal Memory</h3>
            <form id="mem-form" style="display:flex;gap:8px;margin-bottom:12px">
              <input class="input" id="mem-input" placeholder="Remember a preference or fact…" />
              <button class="btn btn-primary btn-sm" type="submit">${Icons.plus()}</button>
            </form>
            <div class="item-list">
              ${memories.length ? memories.map((m) => `
                <div class="list-row">
                  <div class="list-row-main">
                    <div class="list-row-title" style="font-weight:450">${escapeHtml(m.content)}</div>
                  </div>
                  <button class="btn btn-ghost btn-sm" data-del-mem="${m.id}">${Icons.x()}</button>
                </div>
              `).join("") : `<div class="muted">No saved memories yet. Say "remember …" anytime.</div>`}
            </div>
          </div>

          <!-- Tasks -->
          <div class="surface-card">
            <h3 style="margin:0 0 10px;font-size:15px">Tasks &amp; Reminders</h3>
            <form id="task-form" style="display:flex;gap:8px;margin-bottom:12px">
              <input class="input" id="task-input" placeholder="Add a todo…" />
              <button class="btn btn-primary btn-sm" type="submit">${Icons.plus()}</button>
            </form>
            <div class="item-list">
              ${tasks.length ? tasks.map((t) => `
                <div class="list-row">
                  <label style="display:flex;align-items:center;gap:10px;flex:1;cursor:pointer">
                    <input type="checkbox" ${t.done ? "checked" : ""} data-tog-task="${t.id}" />
                    <span style="${t.done ? "text-decoration:line-through;color:var(--text-muted)" : ""}">${escapeHtml(t.title)}</span>
                  </label>
                  <button class="btn btn-ghost btn-sm" data-del-task="${t.id}">${Icons.x()}</button>
                </div>
              `).join("") : `<div class="muted">No tasks yet.</div>`}
            </div>
          </div>
        </div>

        <!-- Notes -->
        <div class="surface-card">
          <h3 style="margin:0 0 10px;font-size:15px">Synced Notes (PC &amp; Mobile)</h3>
          <form id="note-form" style="display:flex;gap:8px;margin-bottom:12px">
            <input class="input" id="note-input" placeholder="Write a quick note synced across your devices…" />
            <button class="btn btn-primary btn-sm" type="submit">${Icons.plus()} Save</button>
          </form>
          <div class="grid-2">
            ${notes.length ? notes.map((n) => `
              <div class="list-row" style="align-items:flex-start">
                <div class="list-row-main">
                  <div class="list-row-title">${escapeHtml(n.title)}</div>
                  <div class="list-row-sub">${escapeHtml(n.body)}</div>
                </div>
                <button class="btn btn-ghost btn-sm" data-del-note="${n.id}">${Icons.x()}</button>
              </div>
            `).join("") : `<div class="muted">No notes saved yet.</div>`}
          </div>
        </div>

        <!-- Safety Audit Log -->
        <div class="surface-card">
          <h3 style="margin:0 0 10px;font-size:15px">Action Audit Log</h3>
          <div class="item-list">
            ${audit.length ? audit.slice(0, 15).map((a) => `
              <div class="list-row">
                <div class="list-row-main">
                  <div class="list-row-title">${escapeHtml(a.summary)}</div>
                  <div class="list-row-sub">${escapeHtml(a.action_type)} &middot; ${escapeHtml(a.device)} &middot; ${new Date(a.created_at * 1000).toLocaleTimeString()}</div>
                </div>
                <span class="tag ${a.status === "executed" ? "ok" : (a.status === "denied" ? "danger" : "warn")}">${escapeHtml(a.status)}</span>
              </div>
            `).join("") : `<div class="muted">No actions recorded yet.</div>`}
          </div>
        </div>
      </div>
    `;

    root.querySelector("#mem-form")?.addEventListener("submit", async (e) => {
      e.preventDefault();
      const val = root.querySelector("#mem-input").value.trim();
      if (!val) return;
      await apiFetch("/api/memories", { method: "POST", body: { content: val } });
      load();
    });
    root.querySelector("#task-form")?.addEventListener("submit", async (e) => {
      e.preventDefault();
      const val = root.querySelector("#task-input").value.trim();
      if (!val) return;
      await apiFetch("/api/tasks", { method: "POST", body: { title: val } });
      load();
    });
    root.querySelector("#note-form")?.addEventListener("submit", async (e) => {
      e.preventDefault();
      const val = root.querySelector("#note-input").value.trim();
      if (!val) return;
      await apiFetch("/api/notes", { method: "POST", body: { title: val.slice(0, 36), body: val } });
      load();
    });
    root.querySelectorAll("[data-del-mem]").forEach((b) => b.addEventListener("click", async () => { await apiFetch(`/api/memories/${b.dataset.delMem}`, { method: "DELETE" }); load(); }));
    root.querySelectorAll("[data-del-task]").forEach((b) => b.addEventListener("click", async () => { await apiFetch(`/api/tasks/${b.dataset.delTask}`, { method: "DELETE" }); load(); }));
    root.querySelectorAll("[data-tog-task]").forEach((b) => b.addEventListener("change", async () => { await apiFetch(`/api/tasks/${b.dataset.togTask}/toggle`, { method: "POST" }); load(); }));
    root.querySelectorAll("[data-del-note]").forEach((b) => b.addEventListener("click", async () => { await apiFetch(`/api/notes/${b.dataset.delNote}`, { method: "DELETE" }); load(); }));
    root.querySelector("#mem-clear-chat-btn")?.addEventListener("click", async () => {
      if (!confirm("Clear active chat messages? Personal memories & notes stay safe.")) return;
      await apiFetch("/api/messages?session_id=default", { method: "DELETE" });
      toast("Chat history cleared.", "ok");
      load();
    });
  }

  draw();
  load();
  return null;
}
