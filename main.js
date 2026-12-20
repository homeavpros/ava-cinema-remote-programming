// AVA Cinema Remote Companion Desktop desktop app (Electron).
// Finds (or downloads) Google's adb tool, runs the mirror server on this
// computer only, and shows the mirror page in its own window.

import { app, BrowserWindow, Menu, net, shell, dialog } from "electron";
import { execFile } from "node:child_process";
import { existsSync, readFileSync } from "node:fs";
import { mkdir, writeFile, rm, rename, readFile } from "node:fs/promises";
import { createHash } from "node:crypto";
import os from "node:os";
import path from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { WebSocketServer } from "ws";

const APP_DIR = path.dirname(fileURLToPath(import.meta.url));
const BUNDLED_VERSION = JSON.parse(readFileSync(path.join(APP_DIR, "package.json"), "utf8")).version;
// Where new versions of the app code are published
const UPDATE_BASE = process.env.RM_UPDATE_BASE || "https://raw.githubusercontent.com/homeavpros/ava-cinema-remote-programming/main/";

let server = null; // the loaded server module (bundled or updated copy)
let runningVersion = BUNDLED_VERSION;

const IS_WIN = process.platform === "win32";
const ADB_EXE = IS_WIN ? "adb.exe" : "adb";
const PREFERRED_PORT = 8000;

let win = null;
let quitting = false;
let usingOwnAdb = false;

// The app was renamed (from "AVA Cinema Remote Programming"); keep using the same
// data folder so pairings, saved remotes and downloaded updates carry over.
app.setPath("userData", path.join(app.getPath("appData"), "AVA Cinema Remote Programming"));

if (!app.requestSingleInstanceLock()) {
  app.quit();
}

app.on("second-instance", () => {
  if (win) {
    if (win.isMinimized()) win.restore();
    win.focus();
  }
});

// ---------- status screen shown while starting ----------

function showStatus(title, detail = "", isError = false) {
  const esc = (s) => String(s).replace(/[&<>"]/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;" }[c]));
  const html = `<!DOCTYPE html><html><head><meta charset="utf-8"><title>AVA Cinema Remote Companion Desktop</title>
<style>
  body{margin:0;height:100vh;display:flex;align-items:center;justify-content:center;
    background:#0f1115;color:#e8eaf0;font-family:system-ui,-apple-system,"Segoe UI",sans-serif;text-align:center}
  .box{max-width:380px;padding:24px}
  h1{font-size:18px;font-weight:600;margin:0 0 10px;color:${isError ? "#ff6b6b" : "#e8eaf0"}}
  p{color:#9aa1b1;font-size:14px;line-height:1.5;white-space:pre-wrap;margin:0}
  .spin{width:28px;height:28px;margin:0 auto 16px;border:3px solid #2a2f3a;border-top-color:#4c8dff;
    border-radius:50%;animation:s 1s linear infinite;${isError ? "display:none" : ""}}
  @keyframes s{to{transform:rotate(360deg)}}
</style></head><body><div class="box"><div class="spin"></div><h1>${esc(title)}</h1><p>${esc(detail)}</p></div></body></html>`;
  return win.loadURL("data:text/html;charset=utf-8," + encodeURIComponent(html));
}

// ---------- finding adb ----------

function run(file, args, timeout = 15000) {
  return new Promise((resolve) => {
    execFile(file, args, { timeout, windowsHide: true }, (err, stdout) => resolve(err ? null : stdout));
  });
}

async function works(adbPath) {
  if (!adbPath) return false;
  if (path.isAbsolute(adbPath) && !existsSync(adbPath)) return false;
  const out = await run(adbPath, ["version"]);
  return !!out && /Android Debug Bridge/i.test(out);
}

function ownAdbDir() {
  return path.join(app.getPath("userData"), "platform-tools");
}

async function findAdb() {
  const home = os.homedir();
  const candidates = [];
  if (process.env.ADB) candidates.push(process.env.ADB);

  // On PATH
  const where = await run(IS_WIN ? "where" : "which", ["adb"]);
  if (where) candidates.push(...where.split(/\r?\n/).map((l) => l.trim()).filter(Boolean));

  // Usual install locations
  if (IS_WIN) {
    const local = process.env.LOCALAPPDATA || path.join(home, "AppData", "Local");
    candidates.push(
      path.join(local, "Android", "Sdk", "platform-tools", ADB_EXE),
      path.join(home, "platform-tools", ADB_EXE),
      path.join(home, "Downloads", "platform-tools", ADB_EXE),
      path.join(home, "Desktop", "platform-tools", ADB_EXE),
      "C:\\platform-tools\\adb.exe",
      "C:\\adb\\adb.exe",
    );
  } else {
    candidates.push(
      path.join(home, "Library", "Android", "sdk", "platform-tools", ADB_EXE),
      path.join(home, "Android", "Sdk", "platform-tools", ADB_EXE),
      path.join(home, "platform-tools", ADB_EXE),
      path.join(home, "Downloads", "platform-tools", ADB_EXE),
      "/opt/homebrew/bin/adb",
      "/usr/local/bin/adb",
    );
  }

  for (const c of candidates) {
    if (await works(c)) return { path: c, own: false };
  }

  // A copy this app downloaded earlier
  const own = path.join(ownAdbDir(), ADB_EXE);
  if (await works(own)) return { path: own, own: true };
  return null;
}

async function downloadAdb() {
  const platform = IS_WIN ? "windows" : process.platform === "darwin" ? "darwin" : "linux";
  const url = `https://dl.google.com/android/repository/platform-tools-latest-${platform}.zip`;
  const dataDir = app.getPath("userData");
  const zipPath = path.join(dataDir, "platform-tools.zip");
  await mkdir(dataDir, { recursive: true });

  let res;
  try {
    res = await net.fetch(url);
  } catch (e) {
    throw new Error(`Couldn't download Google's Android tools (${e.message}).`);
  }
  if (!res.ok) throw new Error(`Download failed (HTTP ${res.status}).`);
  await writeFile(zipPath, Buffer.from(await res.arrayBuffer()));

  await rm(ownAdbDir(), { recursive: true, force: true });
  // The zip contains a "platform-tools" folder
  await new Promise((resolve, reject) => {
    const done = (err) => (err ? reject(new Error("Couldn't unpack the Android tools: " + err.message)) : resolve());
    if (IS_WIN) {
      execFile("powershell.exe", [
        "-NoProfile", "-NonInteractive", "-Command",
        "Expand-Archive -LiteralPath $env:RM_ZIP -DestinationPath $env:RM_DEST -Force",
      ], { env: { ...process.env, RM_ZIP: zipPath, RM_DEST: dataDir }, windowsHide: true, timeout: 120000 }, done);
    } else {
      execFile("unzip", ["-oq", zipPath, "-d", dataDir], { timeout: 120000 }, done);
    }
  });
  await rm(zipPath, { force: true });

  const own = path.join(ownAdbDir(), ADB_EXE);
  if (!(await works(own))) throw new Error("The downloaded Android tools didn't run.");
  return { path: own, own: true };
}

async function ensureAdb() {
  await showStatus("Starting AVA Cinema Remote Companion Desktop…", "Looking for Android tools (adb)…");
  const found = await findAdb();
  if (found) return found;

  await showStatus("Downloading Android tools…", "AVA Cinema Remote Companion Desktop needs Google's free adb tool (about 7 MB).\nThis happens only once.");
  return await downloadAdb();
}

// ---------- server ----------

async function startOnFreePort() {
  try {
    return await server.startServer({ port: PREFERRED_PORT, host: "127.0.0.1" });
  } catch (e) {
    if (e.code !== "EADDRINUSE") throw e;
    return await server.startServer({ port: 0, host: "127.0.0.1" });
  }
}

// ---------- automatic updates ----------
// The app code (server + page) can be updated without reinstalling. New
// versions are published to GitHub as app/manifest.json plus the files it
// lists. Updates are downloaded to the app's data folder, checked against
// their SHA-256 hashes, and used from the next start.

const liveDir = () => path.join(app.getPath("userData"), "live");

function newer(a, b) {
  const pa = String(a).split(".").map(Number), pb = String(b).split(".").map(Number);
  for (let i = 0; i < 3; i++) {
    if ((pa[i] || 0) !== (pb[i] || 0)) return (pa[i] || 0) > (pb[i] || 0);
  }
  return false;
}

const sha256 = (buf) => createHash("sha256").update(buf).digest("hex");

// Pick the code folder to run: a downloaded update if it is valid and newer
async function chooseCodeDir() {
  try {
    const dir = liveDir();
    const manifest = JSON.parse(await readFile(path.join(dir, "manifest.json"), "utf8"));
    if (!newer(manifest.version, BUNDLED_VERSION)) return { dir: APP_DIR, version: BUNDLED_VERSION };
    if (manifest.minShell && newer(manifest.minShell, BUNDLED_VERSION)) return { dir: APP_DIR, version: BUNDLED_VERSION };
    for (const [file, hash] of Object.entries(manifest.files)) {
      if (sha256(await readFile(path.join(dir, file))) !== hash) throw new Error("hash mismatch " + file);
    }
    return { dir, version: manifest.version };
  } catch {
    return { dir: APP_DIR, version: BUNDLED_VERSION };
  }
}

async function loadServer() {
  globalThis.__RM_WS = WebSocketServer;
  const { dir, version } = await chooseCodeDir();
  try {
    server = await import(pathToFileURL(path.join(dir, "server.js")).href);
    runningVersion = version;
  } catch (e) {
    console.warn("Couldn't load updated code, using the installed version:", e);
    server = await import(pathToFileURL(path.join(APP_DIR, "server.js")).href);
    runningVersion = BUNDLED_VERSION;
  }
  // The scrcpy helper always comes from the installed app
  server.setScrcpyPath(path.join(APP_DIR, "vendor", "scrcpy-server").replace(/app\.asar(?=[\\/])/, "app.asar.unpacked"));
  console.log(`Running app code version ${runningVersion} from ${dir === APP_DIR ? "the installed app" : "an update"}`);
}

function safeRelPath(file) {
  if (typeof file !== "string" || path.isAbsolute(file) || file.split(/[\\/]/).includes("..")) throw new Error("bad file path " + file);
  return file;
}

async function checkForUpdate() {
  try {
    const res = await net.fetch(UPDATE_BASE + "manifest.json?t=" + Date.now(), { cache: "no-store" });
    if (!res.ok) return;
    const manifest = await res.json();
    if (!newer(manifest.version, runningVersion)) return;
    if (manifest.minShell && newer(manifest.minShell, BUNDLED_VERSION)) {
      console.log(`Version ${manifest.version} needs a new installer`);
      return;
    }
    // Download every file into a fresh folder and verify it
    const staging = liveDir() + "-new";
    await rm(staging, { recursive: true, force: true });
    for (const [file, hash] of Object.entries(manifest.files)) {
      const rel = safeRelPath(file);
      const r = await net.fetch(UPDATE_BASE + rel.split(path.sep).join("/") + "?v=" + manifest.version, { cache: "no-store" });
      if (!r.ok) throw new Error(`download failed for ${rel}`);
      const buf = Buffer.from(await r.arrayBuffer());
      if (sha256(buf) !== hash) throw new Error(`checksum mismatch for ${rel}`);
      await mkdir(path.dirname(path.join(staging, rel)), { recursive: true });
      await writeFile(path.join(staging, rel), buf);
    }
    await writeFile(path.join(staging, "manifest.json"), JSON.stringify(manifest, null, 2));
    // Swap it in (used from the next start)
    await rm(liveDir(), { recursive: true, force: true });
    await rename(staging, liveDir());
    console.log(`Update ${manifest.version} downloaded`);

    if (!win || win.isDestroyed()) return;
    const { response } = await dialog.showMessageBox(win, {
      type: "info",
      title: app.getName(),
      message: `Version ${manifest.version} is ready`,
      detail: (manifest.notes ? manifest.notes + "\n\n" : "") + "Restart now to use it, or it will be used the next time you open the app.",
      buttons: ["Restart now", "Later"],
      defaultId: 0,
      cancelId: 1,
    });
    if (response === 0) {
      quitting = true;
      server?.stopAllSessions();
      app.relaunch();
      app.exit(0);
    }
  } catch (e) {
    console.warn("Update check failed:", e?.message || e);
  }
}

function setupAutoUpdates() {
  setTimeout(checkForUpdate, 5000);
  setInterval(checkForUpdate, 4 * 60 * 60 * 1000);
}

// ---------- app lifecycle ----------

async function boot() {
  if (process.platform === "darwin") {
    // Macs need a menu for Cmd+C / Cmd+V in text boxes and Cmd+Q to quit
    Menu.setApplicationMenu(Menu.buildFromTemplate([
      { role: "appMenu" },
      { role: "editMenu" },
      { role: "windowMenu" },
    ]));
  } else {
    Menu.setApplicationMenu(null);
  }
  win = new BrowserWindow({
    width: 720,
    height: 1000,
    minWidth: 360,
    minHeight: 480,
    backgroundColor: "#0f1115",
    title: "AVA Cinema Remote Companion Desktop",
    autoHideMenuBar: true,
    webPreferences: { contextIsolation: true, nodeIntegration: false, sandbox: true },
  });
  win.on("page-title-updated", (e) => e.preventDefault());

  // Keep the window on the mirror page; open any other link in the normal browser
  win.webContents.setWindowOpenHandler(({ url }) => {
    if (/^https?:\/\//.test(url)) shell.openExternal(url);
    return { action: "deny" };
  });

  try {
    const found = await ensureAdb();
    await loadServer();
    server.setAdbPath(found.path);
    usingOwnAdb = found.own;
    console.log("Using adb:", found.path);

    await showStatus("Starting AVA Cinema Remote Companion Desktop…", "Starting the mirror service…");
    const port = await startOnFreePort();
    const base = `http://127.0.0.1:${port}/`;
    win.webContents.on("will-navigate", (e, url) => {
      if (!url.startsWith(base)) {
        e.preventDefault();
        if (/^https?:\/\//.test(url)) shell.openExternal(url);
      }
    });
    await win.loadURL(base);
  } catch (e) {
    console.error(e);
    await showStatus(
      "Couldn't start AVA Cinema Remote Companion Desktop",
      `${e.message}\n\nCheck your internet connection and open AVA Cinema Remote Companion Desktop again.\n\n` +
        `Or download Google's "SDK Platform-Tools for Windows", unzip it to C:\\platform-tools, and reopen AVA Cinema Remote Companion Desktop.`,
      true,
    );
  }
}

app.whenReady().then(() => {
  boot();
  setupAutoUpdates();
});

app.on("window-all-closed", () => app.quit());

app.on("before-quit", (e) => {
  if (quitting) return;
  quitting = true;
  server?.stopAllSessions();
  if (usingOwnAdb && server) {
    // Stop the background adb process this app started, so it doesn't linger
    e.preventDefault();
    server.adb(["kill-server"], { timeout: 3000 }).catch(() => {}).finally(() => app.quit());
  }
});

process.on("uncaughtException", (e) => {
  console.error(e);
  if (app.isReady()) dialog.showErrorBox("AVA Cinema Remote Companion Desktop", e.message);
});
