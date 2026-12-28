const { contextBridge, ipcRenderer } = require("electron");

const base = process.env.SKYLOCAL_URL || "http://127.0.0.1:8765";
contextBridge.exposeInMainWorld("skyOverlay", {
  onClear: (cb) => ipcRenderer.on("overlay:clear", cb),
  openMain: () => ipcRenderer.send("capsule:open-main"),
  serverUrl: base,
  serverWs: base.replace(/^http/, "ws") + "/ws?device=overlay&name=Desktop+Overlay",
});
