import { Icons } from "../icons.js";

export function renderDevicesView(root, ctx) {
  const { apiFetch, toast, escapeHtml, state, sendMessage, navigate } = ctx;
  let pairing = null;
  let adbInfo = null;
  let phoneCap = null;

  async function load() {
    try {
      const [p, a] = await Promise.all([apiFetch("/api/pairing"), apiFetch("/api/android/devices")]);
      pairing = p;
      adbInfo = a;
      draw();
    } catch (err) {
      toast("Device check error: " + err.message, "danger");
    }
  }

  function draw() {
    root.innerHTML = `
      <div class="page-pad">
        <div class="section-header">
          <div>
            <h2>Phone &amp; Connected Devices</h2>
            <p>Use SkyLocal on iPhone, Android, or tablets over Wi-Fi or Tailscale — zero cloud quotas, instant sync with your PC.</p>
          </div>
          <button type="button" class="btn btn-sm" id="dev-refresh-btn">${Icons.refresh()} Refresh</button>
        </div>

        <!-- QR Pairing Card -->
        <div class="surface-card" style="display:flex;gap:22px;align-items:center;flex-wrap:wrap">
          <div class="qr-frame">${pairing?.qr_svg || "<span class='muted'>Loading QR…</span>"}</div>
          <div style="flex:1;min-width:240px;display:flex;flex-direction:column;gap:8px">
            <div style="display:flex;align-items:center;gap:8px">
              <strong style="font-size:16px">Scan on iPhone or Android</strong>
              <span class="tag ok">Live sync: ${pairing?.live_clients?.total || 1} online</span>
            </div>
            <p style="margin:0;color:var(--text-secondary);font-size:13px">
              Open your phone camera on the same Wi-Fi, scan the QR code, then tap <strong>Add to Home Screen</strong> to install SkyLocal as a mobile app.
            </p>
            <div class="mono" style="padding:8px 10px;border-radius:8px;background:var(--bg-input);border:1px solid var(--border-subtle);word-break:break-all">
              ${escapeHtml(pairing?.primary_url || "http://localhost:8765")}
            </div>
            <div class="muted">${escapeHtml(pairing?.tailscale_tip || "")}</div>
          </div>
        </div>

        <!-- Two Columns: Connected Devices + Phone Camera Vision -->
        <div class="grid-2">
          <div class="surface-card">
            <h3 style="margin:0 0 12px;font-size:15px">Android Wireless ADB Control</h3>
            <p class="muted" style="margin:0 0 12px">
              Optional native phone control (like Skydive directly inside Android). Reads exact accessibility XML buttons for 99% tap accuracy.
              ${adbInfo?.adb_available ? `<span class="tag ok" style="margin-left:4px">ADB ready</span>` : `<span class="tag warn" style="margin-left:4px">ADB not found</span>`}
            </p>
            <form id="adb-pair-form" style="display:flex;flex-direction:column;gap:8px">
              <div class="grid-2" style="gap:8px">
                <select class="select" id="adb-alias">
                  <option value="s24">Galaxy S24 (Phone)</option>
                  <option value="tab">Galaxy Tab S9 FE (Tablet)</option>
                </select>
                <input class="input" id="adb-host" placeholder="IP:Port (e.g. 192.168.1.42:37215)" />
              </div>
              <input class="input" id="adb-code" placeholder="6-digit Wireless Pairing Code (blank to connect)" />
              <div style="display:flex;gap:8px;flex-wrap:wrap">
                <button type="submit" class="btn btn-primary btn-sm">Pair / Connect</button>
                <button type="button" class="btn btn-sm" id="adb-capture-s24-btn">Capture S24</button>
                <button type="button" class="btn btn-sm" id="adb-capture-tab-btn">Capture Tab S9 FE</button>
              </div>
            </form>
            <div style="margin-top:12px" class="item-list">
              ${(adbInfo?.devices?.length)
                ? adbInfo.devices.map((d) => `
                  <div class="list-row">
                    <div class="list-row-main">
                      <div class="list-row-title">${escapeHtml(d.model)} <span class="tag accent" style="margin-left:4px">${escapeHtml(d.alias || "android")}</span></div>
                      <div class="list-row-sub mono">${escapeHtml(d.serial)}</div>
                    </div>
                    <span class="tag ok">${escapeHtml(d.state)}</span>
                  </div>
                `).join("")
                : `<div class="muted">No Android device paired yet. Enable Developer Options &rarr; Wireless Debugging on your S24 or Tab S9 FE.</div>`}
            </div>
          </div>

          <div class="surface-card">
            <h3 style="margin:0 0 12px;font-size:15px">Snap Phone Camera or Screenshot</h3>
            <p class="muted" style="margin:0 0 12px">
              Take a photo of a document, error message, or textbook on your S24 or Tab S9 FE — SkyLocal sends it straight to your PC's unlimited local vision model.
            </p>
            <label class="btn btn-primary btn-sm" style="cursor:pointer;display:inline-flex">
              ${Icons.camera()} Capture / Upload Image
              <input type="file" id="dev-img-input" accept="image/*" capture="environment" hidden />
            </label>
            <div style="margin-top:18px;border-top:1px solid var(--border-subtle);padding-top:12px">
              <strong style="font-size:13px">Recent Paired Clients</strong>
              <div class="item-list" style="margin-top:8px">
                ${(pairing?.devices?.length)
                  ? pairing.devices.slice(0, 6).map((d) => `
                    <div class="list-row">
                      <div class="list-row-main">
                        <div class="list-row-title">${escapeHtml(d.name)}</div>
                        <div class="list-row-sub">${escapeHtml(d.platform)} &middot; ${escapeHtml(d.transport)}</div>
                      </div>
                      <span class="tag">Synced</span>
                    </div>
                  `).join("")
                  : `<div class="muted">Active browser session connected. Scan the QR code on your S24 &amp; Tab S9 FE to pair.</div>`}
              </div>
            </div>
          </div>
        </div>

        ${phoneCap?.ok ? `
          <div class="surface-card">
            <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:10px">
              <strong>Live ${escapeHtml((phoneCap.target || "Android").toUpperCase())} Screen &amp; Exact Elements (${phoneCap.elements.length})</strong>
              <div style="display:flex;gap:6px">
                <button class="btn btn-sm" data-adb-key="KEYCODE_BACK">Back</button>
                <button class="btn btn-sm" data-adb-key="KEYCODE_HOME">Home</button>
              </div>
            </div>
            <div class="grid-2">
              <img src="data:image/png;base64,${phoneCap.image_b64}" alt="Android screen" style="max-height:460px;border-radius:12px;border:1px solid var(--border-strong);object-fit:contain;background:#000" />
              <div class="item-list" style="max-height:460px;overflow-y:auto">
                ${phoneCap.elements.map((el) => `
                  <div class="list-row">
                    <div class="list-row-main">
                      <div class="list-row-title">#${el.id} ${escapeHtml(el.label)}</div>
                      <div class="list-row-sub mono">center (${el.center[0]}, ${el.center[1]})</div>
                    </div>
                    <button class="btn btn-sm" data-tap-x="${el.center[0]}" data-tap-y="${el.center[1]}">Tap</button>
                  </div>
                `).join("")}
              </div>
            </div>
          </div>
        ` : ""}
      </div>
    `;

    root.querySelector("#dev-refresh-btn")?.addEventListener("click", load);
    root.querySelector("#adb-pair-form")?.addEventListener("submit", async (e) => {
      e.preventDefault();
      const alias = root.querySelector("#adb-alias").value;
      const host = root.querySelector("#adb-host").value.trim();
      const code = root.querySelector("#adb-code").value.trim();
      if (!host) { toast("Enter device IP:Port first.", "warn"); return; }
      const res = await apiFetch("/api/android/pair", { method: "POST", body: { host_port: host, pairing_code: code, alias } });
      toast(res.output || (res.ok ? "Connected" : "Failed"), res.ok ? "ok" : "warn");
      load();
    });

    const captureTarget = async (alias) => {
      const cap = await apiFetch(`/api/android/screen?serial=${encodeURIComponent(alias)}`);
      if (!cap.ok) { toast(cap.error, "warn"); return; }
      phoneCap = cap;
      draw();
    };
    root.querySelector("#adb-capture-s24-btn")?.addEventListener("click", () => captureTarget("s24"));
    root.querySelector("#adb-capture-tab-btn")?.addEventListener("click", () => captureTarget("tab"));

    root.querySelectorAll("[data-adb-key]").forEach((btn) =>
      btn.addEventListener("click", async () => {
        const res = await apiFetch("/api/android/action", { method: "POST", body: { action: "key", key: btn.dataset.adbKey } });
        toast(res.output, res.ok ? "ok" : "warn");
      })
    );

    root.querySelectorAll("[data-tap-x]").forEach((btn) =>
      btn.addEventListener("click", async () => {
        const res = await apiFetch("/api/android/action", { method: "POST", body: { action: "tap", x: Number(btn.dataset.tapX), y: Number(btn.dataset.tapY) } });
        toast(res.output, res.ok ? "ok" : "warn");
      })
    );

    root.querySelector("#dev-img-input")?.addEventListener("change", async (e) => {
      const file = e.target.files?.[0];
      if (!file) return;
      const fd = new FormData();
      fd.append("file", file);
      try {
        const res = await apiFetch("/api/upload/image", { method: "POST", body: fd });
        state.attachedImageB64 = res.image_b64;
        navigate("assistant");
        toast("Image attached — ask anything about it!", "ok");
      } catch (err) {
        toast("Upload error: " + err.message, "danger");
      }
    });
  }

  draw();
  load();
  return null;
}
