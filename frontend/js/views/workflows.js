import { Icons } from "../icons.js";

export function renderWorkflowsView(root, ctx) {
  const { apiFetch, toast, escapeHtml, navigate } = ctx;
  let workflows = [];

  async function load() {
    const data = await apiFetch("/api/workflows");
    workflows = data.workflows || [];
    draw();
  }

  function draw() {
    root.innerHTML = `
      <div class="page-pad">
        <div class="section-header">
          <div>
            <h2>Saved Voice Workflows</h2>
            <p>Chain repeatable commands behind a single spoken phrase. Supports variables like <code>{{topic}}</code>.</p>
          </div>
        </div>

        <div class="item-list">
          ${workflows.map((wf) => `
            <div class="surface-card" style="display:flex;justify-content:space-between;align-items:flex-start;gap:14px;flex-wrap:wrap">
              <div style="flex:1;min-width:240px">
                <div style="display:flex;align-items:center;gap:8px;flex-wrap:wrap">
                  <strong style="font-size:15px">${escapeHtml(wf.name)}</strong>
                  <span class="tag accent mono">"${escapeHtml(wf.trigger_phrase)}"</span>
                  <span class="muted">${wf.run_count || 0} runs</span>
                </div>
                <p style="margin:6px 0 8px;color:var(--text-secondary);font-size:13px">${escapeHtml(wf.description)}</p>
                <div style="display:flex;flex-direction:column;gap:4px">
                  ${(wf.steps || []).map((s, idx) => `<span class="mono muted">${idx + 1}. ${escapeHtml(s.cmd)}</span>`).join("")}
                </div>
              </div>
              <div style="display:flex;gap:6px">
                <button class="btn btn-primary btn-sm" data-run-wf="${wf.id}" data-vars="${escapeHtml((wf.variables || []).join(","))}">${Icons.play()} Run</button>
                <button class="btn btn-sm btn-ghost" data-del-wf="${wf.id}">${Icons.trash()}</button>
              </div>
            </div>
          `).join("")}
        </div>

        <div class="surface-card">
          <h3 style="margin:0 0 12px;font-size:15px">Create New Workflow</h3>
          <form id="wf-form" style="display:flex;flex-direction:column;gap:10px">
            <div class="grid-2">
              <input class="input" id="wf-name" placeholder="Workflow name (e.g. Evening Wrap)" required />
              <input class="input" id="wf-trigger" placeholder="Voice phrase (e.g. evening wrap)" required />
            </div>
            <input class="input" id="wf-desc" placeholder="Short description" />
            <textarea class="textarea mono" id="wf-steps" placeholder="One command per line, e.g.&#10;system status&#10;list tasks&#10;note Review finished tasks tomorrow" required></textarea>
            <button type="submit" class="btn btn-primary btn-sm" style="align-self:flex-start">${Icons.plus()} Save workflow</button>
          </form>
        </div>
      </div>
    `;

    root.querySelectorAll("[data-run-wf]").forEach((btn) =>
      btn.addEventListener("click", async () => {
        const varNames = (btn.dataset.vars || "").split(",").filter(Boolean);
        const variables = {};
        for (const v of varNames) {
          const val = window.prompt(`Value for {{${v}}}:`);
          if (val === null) return;
          variables[v] = val;
        }
        await apiFetch(`/api/workflows/${btn.dataset.runWf}/run`, { method: "POST", body: { variables } });
        toast("Workflow executed — see Assistant chat.", "ok");
        navigate("assistant");
      })
    );

    root.querySelectorAll("[data-del-wf]").forEach((btn) =>
      btn.addEventListener("click", async () => {
        await apiFetch(`/api/workflows/${btn.dataset.delWf}`, { method: "DELETE" });
        toast("Workflow deleted.", "ok");
        load();
      })
    );

    root.querySelector("#wf-form")?.addEventListener("submit", async (e) => {
      e.preventDefault();
      const name = root.querySelector("#wf-name").value.trim();
      const trigger = root.querySelector("#wf-trigger").value.trim();
      const desc = root.querySelector("#wf-desc").value.trim();
      const rawSteps = root.querySelector("#wf-steps").value.split("\n").map((s) => s.trim()).filter(Boolean);
      const vars = [...new Set([...(trigger + " " + rawSteps.join(" ")).matchAll(/\{\{(\w+)\}\}/g)].map((m) => m[1]))];
      await apiFetch("/api/workflows", {
        method: "POST",
        body: { name, trigger_phrase: trigger, description: desc, steps: rawSteps.map((cmd) => ({ cmd })), variables: vars },
      });
      toast("Workflow saved.", "ok");
      load();
    });
  }

  draw();
  load();
  return null;
}
