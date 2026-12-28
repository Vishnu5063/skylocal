const { app, BrowserWindow, globalShortcut, screen, Tray, Menu, ipcMain, nativeImage } = require("electron");
const path = require("path");
const http = require("http");

const SERVER_URL = process.env.SKYLOCAL_URL || "http://127.0.0.1:8765";

let mainWin = null;
let capsuleWin = null;
let overlayWin = null;
let tray = null;
let lastEscTime = 0;

function createOverlayWindow() {
  const { width, height } = screen.getPrimaryDisplay().bounds;
  overlayWin = new BrowserWindow({
    x: 0,
    y: 0,
    width,
    height,
    transparent: true,
    frame: false,
    alwaysOnTop: true,
    skipTaskbar: true,
    focusable: false,
    hasShadow: false,
    resizable: false,
    webPreferences: {
      preload: path.join(__dirname, "preload.js"),
      contextIsolation: true,
      nodeIntegration: false,
    },
  });
  overlayWin.setIgnoreMouseEvents(true, { forward: true });
  overlayWin.setAlwaysOnTop(true, "screen-saver");
  overlayWin.loadFile(path.join(__dirname, "overlay.html"));
}

function createCapsuleWindow() {
  const { width, height } = screen.getPrimaryDisplay().workAreaSize;
  const cw = 620;
  const ch = 96;
  capsuleWin = new BrowserWindow({
    x: Math.round((width - cw) / 2),
    y: height - ch - 18,
    width: cw,
    height: ch,
    transparent: true,
    frame: false,
    alwaysOnTop: true,
    skipTaskbar: true,
    hasShadow: false,
    resizable: false,
    webPreferences: {
      preload: path.join(__dirname, "preload.js"),
      contextIsolation: true,
      nodeIntegration: false,
    },
  });
  capsuleWin.setAlwaysOnTop(true, "floating");
  capsuleWin.loadFile(path.join(__dirname, "capsule.html"));
}

function createMainWindow() {
  mainWin = new BrowserWindow({
    width: 1120,
    height: 760,
    minWidth: 420,
    minHeight: 560,
    show: false,
    title: "SkyLocal",
    backgroundColor: "#0e1013",
    autoHideMenuBar: true,
    icon: path.join(__dirname, "..", "frontend", "assets", "icon-192.png"),
    webPreferences: {
      contextIsolation: true,
      nodeIntegration: false,
    },
  });
  mainWin.loadURL(SERVER_URL);
  mainWin.on("close", (e) => {
    if (!app.isQuitting) {
      e.preventDefault();
      mainWin.hide();
    }
  });
}

function triggerEmergencyStop() {
  const req = http.request(`${SERVER_URL}/api/stop`, { method: "POST" });
  req.on("error", () => {});
  req.end();
  if (overlayWin && !overlayWin.isDestroyed()) {
    overlayWin.webContents.send("overlay:clear");
  }
}

function createTray() {
  const icon = nativeImage.createFromPath(path.join(__dirname, "..", "frontend", "assets", "icon-192.png"));
  tray = new Tray(icon.isEmpty() ? nativeImage.createEmpty() : icon.resize({ width: 18, height: 18 }));
  tray.setToolTip("SkyLocal - Skydive Floating Capsule");
  const menu = Menu.buildFromTemplate([
    { label: "Toggle Floating Capsule (Ctrl+Space)", click: () => (capsuleWin?.isVisible() ? capsuleWin.hide() : capsuleWin?.show()) },
    { label: "Open Full Dashboard", click: () => { mainWin?.show(); mainWin?.focus(); } },
    { label: "Clear Screen Annotations", click: () => overlayWin?.webContents.send("overlay:clear") },
    { label: "Emergency Stop (Escx2)", click: triggerEmergencyStop },
    { type: "separator" },
    { label: "Quit SkyLocal", click: () => { app.isQuitting = true; app.quit(); } },
  ]);
  tray.setContextMenu(menu);
  tray.on("click", () => {
    if (capsuleWin?.isVisible()) capsuleWin.hide();
    else { capsuleWin?.show(); capsuleWin?.focus(); }
  });
}

ipcMain.on("capsule:open-main", () => {
  mainWin?.show();
  mainWin?.focus();
});

app.whenReady().then(() => {
  createOverlayWindow();
  createCapsuleWindow();
  createMainWindow();
  createTray();

  globalShortcut.register("CommandOrControl+Space", () => {
    if (!capsuleWin) return;
    if (capsuleWin.isVisible() && capsuleWin.isFocused()) capsuleWin.hide();
    else {
      capsuleWin.show();
      capsuleWin.focus();
    }
  });

  globalShortcut.register("Escape", () => {
    const now = Date.now();
    if (now - lastEscTime < 900) {
      triggerEmergencyStop();
      lastEscTime = 0;
    } else {
      lastEscTime = now;
    }
  });
});

app.on("will-quit", () => {
  globalShortcut.unregisterAll();
});
