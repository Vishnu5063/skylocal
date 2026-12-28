import { Icons } from "../icons.js";

const QUOTES = [
  { id: "oak", name: "Oak Supply", unit: 38, ship: 12, days: 3 },
  { id: "juniper", name: "Juniper Goods", unit: 43, ship: 90, days: 1 },
  { id: "cedar", name: "Cedar Craft", unit: 45, ship: 27, days: 2 },
  { id: "pine", name: "Pine Direct", unit: 48, ship: 40, days: 2 },
];

export function renderScreenView(root, ctx) {
  const { state, apiFetch, toast, sendMessage, escapeHtml } = ctx;
  let tool = "circle"; // circle | pointer | note

  async function refreshCapture(som = true) {
    try {
      const cap = await apiFetch(`/api/screen/capture?som=${som}`);
      state.screenCapture = cap;
      state.annotations = cap.annotations || state.annotations;
      draw();
    } catch (err) {
      toast("Screen capture failed: " + err.message, "danger");
    }
  }

  function draw() {
    const cap = state.screenCapture;
    const arrows = (state.annotations || []).filter((a) => a.kind === "arrow" && a.x2 != null && a.y2 != null);
    const arrowSvg = arrows.length ? `
      <svg viewBox="0 0 100 100" preserveAspectRatio="none" style="position:absolute;inset:0;width:100%;height:100%;pointer-events:none">
        <defs>
          <marker id="sky-arrow-head" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
            <path d="M 0 0 L 10 5 L 0 10 z" fill="#4b8df8" />
          </marker>
        </defs>
        ${arrows.map((a) => `<line x1="${a.x * 100}" y1="${a.y * 100}" x2="${a.x2 * 100}" y2="${a.y2 * 100}" stroke="${escapeHtml(a.color || "#4b8df8")}" stroke-width="0.9" marker-end="url(#sky-arrow-head)" />`).join("")}
      </svg>
    ` : "";

    const annHtml = arrowSvg + (state.annotations || []).map((a) => {
      const left = (a.x * 100).toFixed(1) + "%";
      const top = (a.y * 100).toFixed(1) + "%";
      const col = escapeHtml(a.color || "#4b8df8");
      if (a.kind === "arrow") return "";
      if (a.kind === "pointer") return `<div class="ann-pointer" style="left:${left};top:${top};background:${col};transition:left 260ms ease,top 260ms ease" title="${escapeHtml(a.text)}"></div>`;
      if (a.kind === "note") return `<div class="ann-note" style="left:${left};top:${top};border-color:${col}">${escapeHtml(a.text || "Note")}</div>`;
      return `<div class="ann-circle" style="left:${left};top:${top};border-color:${col}"></div>`;
    }).join("");

    root.innerHTML = `
      <div class="page-pad">
        <div class="section-header">
          <div>
            <h2>Live Screen Control &amp; Annotations</h2>
            <p>${cap?.virtual_display ? "Headless preview active — connect on a PC display to watch & control your real desktop." : "Click anywhere to drop a Skydive pointer, circle, arrow, or note synced to the desktop overlay."}</p>
          </div>
          <div style="display:flex;gap:8px;flex-wrap:wrap">
            <button class="btn btn-sm ${state.liveWatch ? "btn-ok" : ""}" id="live-watch-btn">${state.liveWatch ? "Live Watch: ON" : "Live Watch (1 fps)"}</button>
            <button class="btn btn-primary btn-sm" id="scan-som-btn">${Icons.scan()} Number controls (SoM)</button>
            <button class="btn btn-sm" id="refresh-cap-btn">${Icons.refresh()} Capture</button>
            <button class="btn btn-sm" id="clear-ann-btn">${Icons.trash()} Clear marks</button>
          </div>
        </div>

        <div class="screen-toolbar">
          <div class="segmented" role="group" aria-label="Annotation tool">
            <button type="button" data-tool="circle" class="${tool === "circle" ? "active" : ""}">${Icons.circle()} Circle</button>
            <button type="button" data-tool="pointer" class="${tool === "pointer" ? "active" : ""}">${Icons.pointer()} Pointer</button>
            <button type="button" data-tool="note" class="${tool === "note" ? "active" : ""}">${Icons.note()} Sticky note</button>
          </div>
          <div class="muted">${cap ? `${cap.width}&times;${cap.height} &middot; ${cap.elements?.length || 0} grounded controls` : "Ready to capture"}</div>
        </div>

        <div class="screen-stage-box" id="screen-stage">
          ${cap ? `<img src="data:image/png;base64,${cap.image_b64}" alt="Live screen frame" />` : `<div style="height:100%;display:flex;align-items:center;justify-content:center;color:var(--text-muted)">Click "Capture" or "Number controls" to inspect the screen.</div>`}
          <div class="annotation-layer">${annHtml}</div>
        </div>

        ${cap?.elements?.length ? `
          <div class="surface-card">
            <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:10px">
              <strong>Grounded Controls (click any badge to trigger approval preview)</strong>
              <span class="tag ok">Set-of-Mark active</span>
            </div>
            <div class="element-list">
              ${cap.elements.slice(0, 24).map((el) => `
                <button type="button" class="chip" data-click-el="${el.id}"><strong>#${el.id}</strong> ${escapeHtml(el.label)}</button>
              `).join("")}
            </div>
          </div>
        ` : ""}

        <!-- Built-in Practice Sandbox (safe Skydive test bench) -->
        <div class="surface-card">
          <div class="section-header" style="margin-bottom:14px">
            <div>
              <h3 style="margin:0;font-size:16px">Practice Sandbox: Quote Comparison</h3>
              <p>Safely test SkyLocal reasoning: find the cheapest supplier for <strong>8 kits &le; $400 shipped</strong> arriving in <strong>&le; 2 days</strong>.</p>
            </div>
            <button type="button" class="btn btn-sm btn-primary" id="ask-ai-solve-btn">Let AI solve this</button>
          </div>
          <div class="grid-2">
            <div class="item-list">
              ${QUOTES.map((q) => {
                const total = q.unit * 8 + q.ship;
                const match = total <= 400 && q.days <= 2;
                return `
                  <div class="list-row" style="cursor:pointer" data-pick-supplier="${q.id}" data-total="${total}" data-name="${q.name}" data-days="${q.days}">
                    <div class="list-row-main">
                      <div class="list-row-title">${q.name} &middot; ${q.days} ${q.days === 1 ? "day" : "days"}</div>
                      <div class="list-row-sub">8 &times; $${q.unit} + $${q.ship} shipping = <strong>$${total}</strong></div>
                    </div>
                    <span class="tag ${match ? "ok" : ""}">${match ? "Best fit" : (total > 400 ? "Over budget" : "Too slow")}</span>
                  </div>
                `;
              }).join("")}
            </div>
            <form id="sandbox-form" style="display:flex;flex-direction:column;gap:10px">
              <label class="muted">Selected Supplier<input class="input" id="sb-supplier" placeholder="Pick a supplier on the left" /></label>
              <label class="muted">Total Shipped Cost<input class="input" id="sb-total" placeholder="$0.00" /></label>
              <label class="muted">Reason<input class="input" id="sb-reason" placeholder="Why this offer wins…" /></label>
              <div style="display:flex;gap:8px;margin-top:4px">
                <button type="submit" class="btn btn-primary btn-sm">Save local draft</button>
                <button type="button" class="btn btn-sm" id="sb-reset-btn">Reset</button>
              </div>
              <div class="muted" id="sb-status"></div>
            </form>
          </div>
        </div>
      </div>
    `;

    root.querySelectorAll("[data-tool]").forEach((b) =>
      b.addEventListener("click", () => { tool = b.dataset.tool; draw(); })
    );
    root.querySelector("#live-watch-btn")?.addEventListener("click", () => {
      ctx.toggleLiveWatch?.(!state.liveWatch);
    });
    root.querySelector("#refresh-cap-btn")?.addEventListener("click", () => refreshCapture(false));
    root.querySelector("#scan-som-btn")?.addEventListener("click", () => refreshCapture(true));
    root.querySelector("#clear-ann-btn")?.addEventListener("click", async () => {
      await apiFetch("/api/screen/annotations", { method: "DELETE" });
      state.annotations = [];
      draw();
      toast("Annotations cleared.", "ok");
    });

    root.querySelector("#screen-stage")?.addEventListener("click", async (e) => {
      const rect = e.currentTarget.getBoundingClientRect();
      const x = (e.clientX - rect.left) / rect.width;
      const y = (e.clientY - rect.top) / rect.height;
      let text = "";
      if (tool === "note") {
        text = window.prompt("Sticky note label:", "Check this control") || "";
        if (!text) return;
      }
      await apiFetch("/api/screen/annotations", { method: "POST", body: { kind: tool, x, y, text } });
      toast(`Added ${tool} annotation.`, "ok");
    });

    root.querySelectorAll("[data-click-el]").forEach((btn) =>
      btn.addEventListener("click", () => sendMessage(`click ${btn.dataset.clickEl}`, "text"))
    );

    root.querySelectorAll("[data-pick-supplier]").forEach((row) =>
      row.addEventListener("click", () => {
        root.querySelector("#sb-supplier").value = row.dataset.name;
        root.querySelector("#sb-total").value = "$" + row.dataset.total + ".00";
        root.querySelector("#sb-reason").value = `Under $400, arrives in ${row.dataset.days} day(s)`;
      })
    );

    root.querySelector("#sb-reset-btn")?.addEventListener("click", () => {
      root.querySelector("#sb-supplier").value = "";
      root.querySelector("#sb-total").value = "";
      root.querySelector("#sb-reason").value = "";
      root.querySelector("#sb-status").textContent = "";
    });

    root.querySelector("#sandbox-form")?.addEventListener("submit", (e) => {
      e.preventDefault();
      const sup = root.querySelector("#sb-supplier").value.trim();
      const tot = root.querySelector("#sb-total").value.trim();
      if (!sup) { toast("Select a supplier first.", "warn"); return; }
      localStorage.setItem("skylocal_sandbox_draft", JSON.stringify({ sup, tot, ts: Date.now() }));
      root.querySelector("#sb-status").textContent = `Draft saved locally: ${sup} (${tot})`;
      toast("Sandbox draft saved locally.", "ok");
    });

    root.querySelector("#ask-ai-solve-btn")?.addEventListener("click", () => {
      sendMessage("calc (45*8)+27", "text");
    });
  }

  draw();
  if (!state.screenCapture) refreshCapture(true);
  return null;
}
