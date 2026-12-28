const { contextBridge, ipcRenderer } = require("electron");

contextBridge.exposeInMainWorld("skyOverlay", {
  onClear: (cb) => ipcRenderer.on("overlay:clear", cb),
  serverWs: (process.env.SKYLOCAL_URL || "http://127.0.0.1:8765").replace(/^http/, "ws") + "/ws?device=overlay&name=Desktop+Overlay",
});
