// AVA Cinema Remote Programming: show and control an Android device (e.g. an AVA Cinema Remote)
// in a web browser, over Wi-Fi.
//
// How it works:
//   Android device  <-- adb wireless debugging -->  this server  <-- WebSocket -->  browser
// The server pushes the open-source scrcpy server to the device, receives its
// H.264 video stream and forwards it to the browser. Taps, swipes and keys from
// the browser are sent back to the device as scrcpy control messages.

import { spawn, execFile } from "node:child_process";
import { createServer } from "node:http";
import { readFile } from "node:fs/promises";
import { readFileSync } from "node:fs";
import { mkdir, writeFile, rm, rename } from "node:fs/promises";
import { createHash } from "node:crypto";
import net from "node:net";
import dgram from "node:dgram";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";
// When running as a downloaded update (outside the app bundle), the app
// passes in the WebSocket library because node_modules isn't next to this file.
const { WebSocketServer } = globalThis.__RM_WS ? { WebSocketServer: globalThis.__RM_WS } : await import("ws");

const __dirname = path.dirname(fileURLToPath(import.meta.url));

let PORT = Number(process.env.PORT || 8000);
// Listen only on this computer by default. Anyone who can open the page can
// control the device, so only set HOST=0.0.0.0 on a network you trust.
let HOST = process.env.HOST || "127.0.0.1";
let ADB = process.env.ADB || "adb";
export function setAdbPath(p) { ADB = p; }
const MAX_SIZE = Number(process.env.MAX_SIZE || 1280); // longest video side, px
const BIT_RATE = Number(process.env.BIT_RATE || 4_000_000);
const MAX_FPS = Number(process.env.MAX_FPS || 30);

const APP_VERSION = (() => {
  try { return JSON.parse(readFileSync(path.join(__dirname, "package.json"), "utf8")).version; } catch { return ""; }
})();

const SCRCPY_VERSION = "3.3.4"; // must match vendor/scrcpy-server exactly
// Inside a packaged app the file lives in app.asar.unpacked so adb can read it
let SCRCPY_LOCAL = path.join(__dirname, "vendor", "scrcpy-server").replace(/app\.asar(?=[\\/])/, "app.asar.unpacked");
export function setScrcpyPath(p) { SCRCPY_LOCAL = p; }
const SCRCPY_REMOTE = "/data/local/tmp/remote-mirror-scrcpy.jar";

// ---------- adb helpers ----------

function adb(args, { timeout = 20000 } = {}) {
  return new Promise((resolve, reject) => {
    execFile(ADB, args, { timeout, windowsHide: true }, (err, stdout, stderr) => {
      if (err) {
        if (err.code === "ENOENT") {
          reject(new Error(`Can't find "${ADB}". Install Android platform-tools and make sure adb is on your PATH (or set ADB=/path/to/adb).`));
        } else {
          reject(new Error((stderr || stdout || err.message).trim()));
        }
        return;
      }
      resolve(stdout.trim());
    });
  });
}

async function listDevices() {
  const out = await adb(["devices", "-l"]);
  return out
    .split("\n")
    .slice(1)
    .map((line) => line.trim())
    .filter(Boolean)
    .map((line) => {
      const [serial, state, ...rest] = line.split(/\s+/);
      const model = (rest.find((r) => r.startsWith("model:")) || "").slice(6);
      return { serial, state, model: model.replace(/_/g, " ") };
    });
}

const HOST_PORT_RE = /^[A-Za-z0-9.\-:\[\]%_]+:\d{1,5}$/;

function freePort() {
  return new Promise((resolve, reject) => {
    const srv = net.createServer();
    srv.unref();
    srv.on("error", reject);
    srv.listen(0, "127.0.0.1", () => {
      const { port } = srv.address();
      srv.close(() => resolve(port));
    });
  });
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

// Reads exact byte counts from a TCP socket.
class SocketReader {
  constructor(socket) {
    this.socket = socket;
    this.chunks = [];
    this.length = 0;
    this.waiter = null;
    this.ended = false;
    socket.on("data", (buf) => {
      this.chunks.push(buf);
      this.length += buf.length;
      this.#wake();
    });
    const end = () => {
      this.ended = true;
      this.#wake();
    };
    socket.on("end", end);
    socket.on("close", end);
    socket.on("error", end);
  }
  #wake() {
    const w = this.waiter;
    this.waiter = null;
    if (w) w();
  }
  async read(n) {
    while (this.length < n) {
      if (this.ended) throw new Error("Connection to device closed");
      await new Promise((r) => (this.waiter = r));
    }
    const all = this.chunks.length === 1 ? this.chunks[0] : Buffer.concat(this.chunks);
    const out = all.subarray(0, n);
    const rest = all.subarray(n);
    this.chunks = rest.length ? [rest] : [];
    this.length = rest.length;
    return out;
  }
}

function connectTcp(port) {
  return new Promise((resolve, reject) => {
    const s = net.connect(port, "127.0.0.1");
    s.once("connect", () => resolve(s));
    s.once("error", reject);
  });
}

// Ask the device which screens (displays) Android knows about
async function listDisplays(serial) {
  await adb(["-s", serial, "push", SCRCPY_LOCAL, SCRCPY_REMOTE], { timeout: 60000 });
  const out = await adb([
    "-s", serial, "shell",
    `CLASSPATH=${SCRCPY_REMOTE}`, "app_process", "/", "com.genymobile.scrcpy.Server",
    SCRCPY_VERSION, "list_displays=true", "log_level=info",
  ], { timeout: 30000 });
  const displays = [];
  for (const m of out.matchAll(/--display-id=(\d+)\s+\((\d+)x(\d+)\)/g)) {
    displays.push({ id: Number(m[1]), width: Number(m[2]), height: Number(m[3]) });
  }
  if (!displays.length) displays.push({ id: 0, width: 0, height: 0 });
  return displays;
}

// ---------- one mirroring session per screen ----------

class Session {
  constructor(ws, serial, displayId = 0) {
    this.ws = ws;
    this.serial = serial;
    this.displayId = displayId;
    this.closed = false;
    this.proc = null;
    this.forwardPort = null;
    this.video = null;
    this.control = null;
  }

  log(msg) {
    console.log(`[${this.serial} display ${this.displayId}] ${msg}`);
  }

  sendJson(obj) {
    if (this.ws.readyState === 1) this.ws.send(JSON.stringify(obj));
  }

  async start() {
    const s = this.serial;
    this.sendJson({ type: "status", text: "Copying mirroring helper to the device…" });
    await adb(["-s", s, "push", SCRCPY_LOCAL, SCRCPY_REMOTE], { timeout: 60000 });

    const scid = Math.floor(Math.random() * 0x7fffffff).toString(16).padStart(8, "0");
    this.forwardPort = await freePort();
    await adb(["-s", s, "forward", `tcp:${this.forwardPort}`, `localabstract:scrcpy_${scid}`]);

    this.sendJson({ type: "status", text: "Starting screen capture…" });
    const serverArgs = [
      `scid=${scid}`,
      "log_level=info",
      "tunnel_forward=true",
      "audio=false",
      "control=true",
      `display_id=${this.displayId}`,
      "video_codec=h264",
      `max_size=${MAX_SIZE}`,
      `video_bit_rate=${BIT_RATE}`,
      `max_fps=${MAX_FPS}`,
      "clipboard_autosync=false",
      "cleanup=true",
    ];
    if (this.displayId === 0) {
      // Keep the remote awake while it's being controlled. Only the main-screen
      // session changes these settings; they're put back when it stops.
      serverArgs.push("stay_awake=true", "screen_off_timeout=2147483647", "power_on=true");
    }
    this.proc = spawn(ADB, [
      "-s", s, "shell",
      `CLASSPATH=${SCRCPY_REMOTE}`, "app_process", "/", "com.genymobile.scrcpy.Server",
      SCRCPY_VERSION, ...serverArgs,
    ], { windowsHide: true });
    const onDeviceLog = (d) => {
      const text = d.toString();
      process.stdout.write(`[device ${this.displayId}] ${text}`);
      // Show warnings from the device on this screen's view (e.g. why taps don't work)
      for (const line of text.split(/\r?\n/)) {
        const m = line.match(/\b(WARN|ERROR):\s*(.+)$/);
        if (m && !/Failed to inject.*\bACTION_HOVER\b/.test(line)) this.sendJson({ type: "notice", level: m[1], text: m[2].trim() });
      }
    };
    this.proc.stdout.on("data", onDeviceLog);
    this.proc.stderr.on("data", onDeviceLog);
    this.proc.on("exit", (code) => {
      if (!this.closed) {
        this.sendJson({ type: "error", text: `Screen capture stopped on the device (exit code ${code}). Check the server window for details.` });
        this.close();
      }
    });

    // The adb forward accepts connections even before the device side is
    // listening, so retry until the device sends its "dummy byte".
    let reader;
    for (let attempt = 0; ; attempt++) {
      if (this.closed) return;
      try {
        const sock = await connectTcp(this.forwardPort);
        const r = new SocketReader(sock);
        await r.read(1); // dummy byte
        this.video = sock;
        reader = r;
        break;
      } catch {
        if (attempt > 50) throw new Error("The device didn't start screen capture in time.");
        await sleep(100);
      }
    }

    this.control = await connectTcp(this.forwardPort);
    this.control.on("data", () => {}); // device->computer messages (clipboard) are ignored
    this.control.on("error", () => {});

    const nameBuf = await reader.read(64);
    const deviceName = nameBuf.toString("utf8").replace(/\0.*$/s, "");
    const meta = await reader.read(12);
    const codecId = meta.readUInt32BE(0);
    if (codecId !== 0x68323634) throw new Error("Unexpected video codec from device");
    this.sendJson({ type: "ready", deviceName, width: meta.readUInt32BE(4), height: meta.readUInt32BE(8) });
    // Gentle "wake up" key every 20 s: does nothing while the screen is on,
    // but counts as activity so the screen doesn't time out or sleep.
    this.wakeTimer = setInterval(() => this.handleInput({ type: "key", keycode: 224 }), 20000);
    this.log(`mirroring "${deviceName}"`);

    // Video packets: 12-byte header (flags+pts u64, size u32) then data.
    // Forwarded to the browser as: [flags u8][pts as 8 bytes][data]
    while (!this.closed) {
      const header = await reader.read(12);
      const ptsAndFlags = header.readBigUInt64BE(0);
      const size = header.readUInt32BE(8);
      const data = await reader.read(size);
      const isConfig = (ptsAndFlags >> 63n) & 1n;
      const isKey = (ptsAndFlags >> 62n) & 1n;
      const pts = ptsAndFlags & ((1n << 62n) - 1n);
      const out = Buffer.allocUnsafe(9 + size);
      out[0] = Number(isConfig) | (Number(isKey) << 1);
      out.writeBigUInt64BE(pts, 1);
      data.copy(out, 9);
      if (this.ws.readyState === 1 && this.ws.bufferedAmount < 8 * 1024 * 1024) {
        this.ws.send(out);
      } else if (isConfig) {
        this.ws.send(out); // never drop config packets
      }
    }
  }

  // Browser input (JSON) -> scrcpy control message (binary)
  handleInput(msg) {
    if (!this.control || this.control.destroyed) return;
    let buf;
    switch (msg.type) {
      case "touch": {
        // [type=2][action u8][pointerId i64][x i32][y i32][w u16][h u16][pressure u16][actionButton i32][buttons i32]
        const action = { down: 0, up: 1, move: 2 }[msg.action];
        if (action === undefined) return;
        buf = Buffer.alloc(32);
        buf[0] = 2;
        buf[1] = action;
        buf.writeBigInt64BE(BigInt(clampInt(msg.pointerId, -2, 1000, -2)), 2);
        buf.writeInt32BE(clampInt(msg.x, 0, 65535, 0), 10);
        buf.writeInt32BE(clampInt(msg.y, 0, 65535, 0), 14);
        buf.writeUInt16BE(clampInt(msg.w, 1, 65535, 1), 18);
        buf.writeUInt16BE(clampInt(msg.h, 1, 65535, 1), 20);
        buf.writeUInt16BE(action === 1 ? 0 : 0xffff, 22);
        buf.writeInt32BE(0, 24);
        buf.writeInt32BE(0, 28);
        break;
      }
      case "scroll": {
        // [type=3][x i32][y i32][w u16][h u16][hscroll i16][vscroll i16][buttons i32]
        buf = Buffer.alloc(21);
        buf[0] = 3;
        buf.writeInt32BE(clampInt(msg.x, 0, 65535, 0), 1);
        buf.writeInt32BE(clampInt(msg.y, 0, 65535, 0), 5);
        buf.writeUInt16BE(clampInt(msg.w, 1, 65535, 1), 9);
        buf.writeUInt16BE(clampInt(msg.h, 1, 65535, 1), 11);
        buf.writeInt16BE(toI16Fixed((Number(msg.hscroll) || 0) / 16), 13);
        buf.writeInt16BE(toI16Fixed((Number(msg.vscroll) || 0) / 16), 15);
        buf.writeInt32BE(0, 17);
        break;
      }
      case "key": {
        // [type=0][action u8][keycode i32][repeat i32][metastate i32], sent as down then up
        const keycode = clampInt(msg.keycode, 0, 400, -1);
        if (keycode < 0) return;
        const make = (action) => {
          const b = Buffer.alloc(14);
          b[0] = 0;
          b[1] = action;
          b.writeInt32BE(keycode, 2);
          b.writeInt32BE(0, 6);
          b.writeInt32BE(clampInt(msg.meta, 0, 0x7fffffff, 0), 10);
          return b;
        };
        buf = Buffer.concat([make(0), make(1)]);
        break;
      }
      case "text": {
        // [type=1][length u32][utf8 text]
        const text = Buffer.from(String(msg.text || "").slice(0, 300), "utf8");
        if (!text.length) return;
        buf = Buffer.alloc(5 + text.length);
        buf[0] = 1;
        buf.writeUInt32BE(text.length, 1);
        text.copy(buf, 5);
        break;
      }
      case "wake": {
        // BACK_OR_SCREEN_ON: turns the screen on (or presses back if already on)
        buf = Buffer.from([4, 0, 4, 1]);
        break;
      }
      case "reset": {
        // RESET_VIDEO: ask the device for a fresh key frame (after a decode error)
        buf = Buffer.from([17]);
        break;
      }
      default:
        return;
    }
    this.control.write(buf);
  }

  close() {
    if (this.closed) return;
    this.closed = true;
    clearInterval(this.wakeTimer);
    try { this.video?.destroy(); } catch {}
    try { this.control?.destroy(); } catch {}
    try { this.proc?.kill(); } catch {}
    if (this.forwardPort) {
      adb(["-s", this.serial, "forward", "--remove", `tcp:${this.forwardPort}`]).catch(() => {});
    }
    if (this.ws.readyState === 1) this.ws.close();
    this.log("session closed");
  }
}

function clampInt(v, min, max, fallback) {
  const n = Math.round(Number(v));
  if (!Number.isFinite(n)) return fallback;
  return Math.min(max, Math.max(min, n));
}

function toI16Fixed(f) {
  const v = Math.round(Math.max(-1, Math.min(1, f)) * 0x8000);
  return Math.max(-0x8000, Math.min(0x7fff, v));
}

// ---------- AVA Remote Companion (Android app on the remote, no developer mode) ----------
// The companion app broadcasts a small UDP "I'm here" message every 2 seconds.
// We connect to it over TCP. Frames both ways: [type u8][length u32][payload],
// type 1 = JSON, type 2 = video packet in the same format the page already plays.

const COMPANION_BEACON_PORT = 47800;
const companions = new Map(); // id -> { id, name, host, port, seen }

function startCompanionDiscovery() {
  try {
    const sock = dgram.createSocket({ type: "udp4", reuseAddr: true });
    sock.on("message", (buf, rinfo) => {
      try {
        const m = JSON.parse(buf.toString());
        if (m.app !== "ava-companion" || !m.id) return;
        companions.set(String(m.id), {
          id: String(m.id).replace(/[^A-Za-z0-9_-]/g, "").slice(0, 64),
          name: String(m.name || "AVA Remote").slice(0, 80),
          host: rinfo.address,
          port: Number(m.port) || 47801,
          displays: Array.isArray(m.displays)
            ? m.displays.slice(0, 8).map((d) => ({ id: Number(d.id) || 0, width: Number(d.width) || 0, height: Number(d.height) || 0 }))
            : [{ id: 0, width: 0, height: 0 }],
          seen: Date.now(),
        });
      } catch {}
    });
    sock.on("error", (e) => console.warn("Companion discovery unavailable:", e.message));
    sock.bind(COMPANION_BEACON_PORT, () => {
      try { sock.setBroadcast(true); } catch {}
    });
  } catch (e) {
    console.warn("Companion discovery unavailable:", e.message);
  }
}
startCompanionDiscovery();

// --- Remotes saved by address (e.g. Tailscale name), for use away from home ---
// The UDP "I'm here" signal only works on the same Wi-Fi, so these are checked
// every few seconds by connecting and asking the companion who it is.

function addressFile() {
  const dir = electron?.app ? electron.app.getPath("userData") : os.homedir();
  return path.join(dir, electron?.app ? "remote-addresses.json" : ".ava-remote-addresses.json");
}
function loadAddresses() {
  try {
    const list = JSON.parse(readFileSync(addressFile(), "utf8"));
    return Array.isArray(list) ? list.filter((a) => typeof a === "string") : [];
  } catch { return []; }
}
async function saveAddresses(list) {
  await writeFile(addressFile(), JSON.stringify(list, null, 2));
}
const ADDRESS_RE = /^[A-Za-z0-9.-]{1,253}(:\d{1,5})?$|^\[[0-9A-Fa-f:.]+\](:\d{1,5})?$/;
const addressStatus = new Map(); // address -> { online, name, error, at }

function splitAddress(address) {
  const m = address.match(/^\[?(.+?)\]?(?::(\d+))?$/);
  return { host: m[1], port: Number(m[2]) || 47801 };
}

// Open a TCP connection to a companion: directly, or through the built-in Tailscale
function connectCompanion(target) {
  if (target.tsIp) {
    if (!ts.port) throw new Error("Tailscale isn't running.");
    const s = net.connect(ts.port, "127.0.0.1");
    s.once("connect", () => s.write(`${target.tsIp}:${target.port || 47801}\n`));
    return s;
  }
  return net.connect(target.port || 47801, target.host);
}

// Connect, read "hello", ask for "info", then hang up
function probeCompanion(address) {
  const t = typeof address === "string" ? splitAddress(address) : address;
  return new Promise((resolve) => {
    let buf = Buffer.alloc(0), hello = null, done = false;
    let sock;
    try { sock = connectCompanion(t); } catch { return resolve(null); }
    const finish = (result) => {
      if (done) return;
      done = true;
      clearTimeout(timer);
      sock.destroy();
      resolve(result);
    };
    const timer = setTimeout(() => finish(hello ? { ...hello, displays: null } : null), 4000);
    sock.on("error", () => finish(null));
    sock.on("data", (chunk) => {
      buf = Buffer.concat([buf, chunk]);
      while (buf.length >= 5) {
        const len = buf.readUInt32BE(1);
        if (buf.length < 5 + len) break;
        const type = buf[0];
        const payload = buf.subarray(5, 5 + len);
        buf = buf.subarray(5 + len);
        if (type !== 1) continue;
        let msg;
        try { msg = JSON.parse(payload.toString()); } catch { continue; }
        if (msg.type === "hello") {
          hello = { name: msg.name };
          const body = Buffer.from(JSON.stringify({ type: "info" }));
          const head = Buffer.alloc(5);
          head[0] = 1;
          head.writeUInt32BE(body.length, 1);
          sock.write(Buffer.concat([head, body]));
        } else if (msg.type === "info") {
          finish({ id: msg.id, name: msg.name, displays: msg.displays });
        }
      }
    });
  });
}

let probing = false;
async function probeSavedAddresses() {
  if (probing) return;
  probing = true;
  try {
    for (const address of loadAddresses()) {
      const info = await probeCompanion(address);
      if (!info) {
        addressStatus.set(address, { online: false, at: Date.now() });
        continue;
      }
      const { host, port } = splitAddress(address);
      const id = String(info.id || "addr-" + address).replace(/[^A-Za-z0-9_-]/g, "").slice(0, 64);
      addressStatus.set(address, { online: true, name: info.name, at: Date.now() });
      // Don't replace a remote that's also visible on the local Wi-Fi
      const local = companions.get(id);
      if (local && !local.viaAddress && Date.now() - local.seen < 8000) continue;
      companions.set(id, {
        id,
        name: String(info.name || "AVA Remote").slice(0, 80),
        host,
        port,
        viaAddress: address,
        displays: Array.isArray(info.displays) && info.displays.length
          ? info.displays.slice(0, 8).map((d) => ({ id: Number(d.id) || 0, width: Number(d.width) || 0, height: Number(d.height) || 0 }))
          : [{ id: 0, width: 0, height: 0 }],
        seen: Date.now(),
      });
    }
  } finally {
    probing = false;
  }
}
setInterval(probeSavedAddresses, 5000);
setTimeout(probeSavedAddresses, 500);

// --- Built-in Tailscale (no separate app) ---
// A small component (tsnode) is downloaded from the repo's "desktop-components"
// release, checked against its published SHA-256, and run in the background.

const TS_RELEASE = "https://github.com/homeavpros/ava-cinema-remote-programming/releases/download/desktop-components/";
const ts = { enabled: false, phase: "off", proc: null, port: 0, status: null, error: "" };

function tsFile(name) {
  const dir = electron?.app ? electron.app.getPath("userData") : os.homedir();
  return path.join(dir, name);
}
function tsSettings() {
  try { return JSON.parse(readFileSync(tsFile("tailscale-settings.json"), "utf8")); } catch { return {}; }
}
async function saveTsSettings(v) {
  await writeFile(tsFile("tailscale-settings.json"), JSON.stringify(v, null, 2));
}
function tsAssetName() {
  if (process.platform === "win32") return "tsnode-windows-amd64.exe";
  if (process.platform === "linux") return "tsnode-linux-amd64";
  return null;
}

async function ensureTsComponent() {
  if (process.env.RM_TSNODE_PATH) return process.env.RM_TSNODE_PATH; // for testing
  const asset = tsAssetName();
  if (!asset) throw new Error("Built-in Tailscale isn't available on this computer type.");
  const dest = tsFile(path.join("components", asset));
  const sums = await doFetch(TS_RELEASE + "SHA256SUMS?t=" + Date.now());
  if (!sums.ok) throw new Error(`Couldn't get the Tailscale component (HTTP ${sums.status}).`);
  const line = (await sums.text()).split(/\r?\n/).find((l) => l.trim().endsWith(asset));
  const want = line?.trim().split(/\s+/)[0];
  if (!want) throw new Error("The Tailscale component isn't published yet.");
  try {
    if (sha256(await readFile(dest)) === want) return dest; // already have this version
  } catch {}
  ts.phase = "downloading";
  const r = await doFetch(TS_RELEASE + asset + "?v=" + want.slice(0, 12));
  if (!r.ok) throw new Error(`Download failed (HTTP ${r.status}).`);
  const buf = Buffer.from(await r.arrayBuffer());
  if (sha256(buf) !== want) throw new Error("The downloaded Tailscale component didn't match its checksum.");
  await mkdir(path.dirname(dest), { recursive: true });
  await writeFile(dest + ".new", buf, { mode: 0o755 });
  await rm(dest, { force: true });
  await rename(dest + ".new", dest);
  return dest;
}

async function startTs() {
  if (ts.proc) return;
  ts.enabled = true;
  ts.error = "";
  ts.phase = "starting";
  try {
    const exe = await ensureTsComponent();
    if (!ts.enabled) return;
    const host = ("ava-desktop-" + os.hostname()).toLowerCase().replace(/[^a-z0-9-]/g, "-").slice(0, 60);
    const proc = spawn(exe, ["--dir", tsFile("tailscale"), "--hostname", host], { windowsHide: true });
    ts.proc = proc;
    let buf = "";
    proc.stdout.on("data", (d) => {
      buf += d.toString();
      let i;
      while ((i = buf.indexOf("\n")) >= 0) {
        const line = buf.slice(0, i).trim();
        buf = buf.slice(i + 1);
        try {
          const m = JSON.parse(line);
          if (m.type === "listening") ts.port = m.port;
          else if (m.type === "status") { ts.status = m; ts.phase = "running"; }
        } catch {}
      }
    });
    proc.stderr.on("data", () => {});
    proc.on("exit", (code) => {
      if (ts.proc === proc) {
        ts.proc = null;
        ts.port = 0;
        if (ts.enabled) {
          ts.phase = "error";
          ts.error = `The Tailscale component stopped (code ${code}).`;
        }
      }
    });
  } catch (e) {
    ts.phase = "error";
    ts.error = e.message;
  }
}

function stopTs() {
  ts.enabled = false;
  ts.phase = "off";
  ts.status = null;
  try { ts.proc?.stdin.end(); } catch {}
  const p = ts.proc;
  setTimeout(() => { try { p?.kill(); } catch {} }, 2000);
  ts.proc = null;
  ts.port = 0;
  for (const [id, c] of companions) if (c.tsIp) companions.delete(id);
}

function tsCommand(cmd) {
  try { ts.proc?.stdin.write(JSON.stringify({ cmd }) + "\n"); } catch {}
}

// Find companion remotes on the tailnet ("ava-companion-…") and check they answer
async function probeTailnet() {
  if (!ts.port || ts.status?.state !== "Running") return;
  for (const p of ts.status.peers || []) {
    if (!p.online || !/^ava-companion/i.test(p.name || "")) continue;
    const info = await probeCompanion({ tsIp: p.ip, port: 47801 });
    if (!info) continue;
    const id = String(info.id || "ts-" + p.ip).replace(/[^A-Za-z0-9_-]/g, "").slice(0, 64);
    const local = companions.get(id);
    if (local && !local.tsIp && !local.viaAddress && Date.now() - local.seen < 8000) continue; // same Wi-Fi: use that
    companions.set(id, {
      id,
      name: String(info.name || p.name).slice(0, 80),
      host: p.ip,
      tsIp: p.ip,
      port: 47801,
      viaAddress: "Tailscale",
      displays: Array.isArray(info.displays) && info.displays.length
        ? info.displays.slice(0, 8).map((d) => ({ id: Number(d.id) || 0, width: Number(d.width) || 0, height: Number(d.height) || 0 }))
        : [{ id: 0, width: 0, height: 0 }],
      seen: Date.now(),
    });
  }
}
let tsProbing = false;
setInterval(async () => {
  if (tsProbing) return;
  tsProbing = true;
  try { await probeTailnet(); } finally { tsProbing = false; }
}, 5000);

// Turn it back on at startup if it was on before
setTimeout(() => { if (tsSettings().enabled) startTs(); }, 1500);

function liveCompanions() {
  const now = Date.now();
  return [...companions.values()].filter((c) => now - c.seen < (c.viaAddress ? 15000 : 8000));
}

// Tokens the companion gave us after the PIN was entered once
function tokenFile() {
  const dir = electron?.app ? electron.app.getPath("userData") : os.homedir();
  return path.join(dir, electron?.app ? "companions.json" : ".ava-remote-companions.json");
}
function loadTokens() {
  try { return JSON.parse(readFileSync(tokenFile(), "utf8")); } catch { return {}; }
}
async function saveToken(id, token) {
  const all = loadTokens();
  all[id] = token;
  await writeFile(tokenFile(), JSON.stringify(all, null, 2));
}

class CompanionSession {
  constructor(ws, companion, displayId = 0) {
    this.ws = ws;
    this.companion = companion;
    this.serial = "companion:" + companion.id;
    this.displayId = displayId;
    this.closed = false;
    this.socket = null;
    this.buf = Buffer.alloc(0);
  }

  sendJson(obj) {
    if (this.ws.readyState === 1) this.ws.send(JSON.stringify(obj));
  }

  frame(type, payload) {
    const head = Buffer.alloc(5);
    head[0] = type;
    head.writeUInt32BE(payload.length, 1);
    this.socket?.write(Buffer.concat([head, payload]));
  }

  sendToRemote(obj) {
    if (this.socket && !this.socket.destroyed) this.frame(1, Buffer.from(JSON.stringify(obj)));
  }

  auth(pin = "") {
    this.sendToRemote({ type: "auth", token: loadTokens()[this.companion.id] || "", pin, display: this.displayId });
  }

  async start() {
    const { name } = this.companion;
    this.sendJson({ type: "status", text: `Connecting to ${name}…` });
    this.socket = await new Promise((resolve, reject) => {
      const s = connectCompanion(this.companion);
      s.setNoDelay(true);
      s.setTimeout(10000, () => s.destroy(new Error("The remote didn't answer.")));
      s.once("connect", () => { s.setTimeout(0); resolve(s); });
      s.once("error", reject);
    });
    this.socket.on("data", (chunk) => this.onData(chunk));
    const end = () => {
      if (!this.closed) {
        this.sendJson({ type: "error", text: "The remote stopped sharing. Tap Start in the companion app to share again." });
        this.close();
      }
    };
    this.socket.on("close", end);
    this.socket.on("error", () => {});
  }

  onData(chunk) {
    this.buf = this.buf.length ? Buffer.concat([this.buf, chunk]) : chunk;
    while (this.buf.length >= 5) {
      const len = this.buf.readUInt32BE(1);
      if (this.buf.length < 5 + len) break;
      const type = this.buf[0];
      const payload = this.buf.subarray(5, 5 + len);
      this.buf = this.buf.subarray(5 + len);
      if (type === 2) {
        const isConfig = payload[0] & 1;
        if (this.ws.readyState === 1 && (isConfig || this.ws.bufferedAmount < 8 * 1024 * 1024)) this.ws.send(Buffer.from(payload));
      } else if (type === 1) {
        let msg;
        try { msg = JSON.parse(payload.toString()); } catch { continue; }
        this.onMessage(msg);
      }
    }
  }

  onMessage(msg) {
    if (msg.type === "hello") this.auth();
    else if (msg.type === "authfail") this.sendJson({ type: "needpin", wrong: msg.reason === "wrong-pin" });
    else if (msg.type === "token") saveToken(this.companion.id, msg.token).catch(() => {});
    else if (msg.type === "notice") this.sendJson({ type: "notice", level: "WARN", text: String(msg.text || "") });
    else if (msg.type === "ready") {
      if (msg.token) saveToken(this.companion.id, msg.token).catch(() => {});
      this.sendJson({ type: "ready", deviceName: msg.name || this.companion.name, width: msg.width, height: msg.height });
      if (this.displayId === 0) this.wakeTimer = setInterval(() => this.sendToRemote({ type: "key", keycode: 224 }), 20000);
    }
  }

  handleInput(msg) {
    if (msg.type === "pin") {
      const pin = String(msg.pin || "").replace(/\D/g, "").slice(0, 6);
      if (pin.length === 6) this.auth(pin);
      return;
    }
    if (["touch", "scroll", "key", "text", "wake", "reset"].includes(msg.type)) this.sendToRemote(msg);
  }

  close() {
    if (this.closed) return;
    this.closed = true;
    clearInterval(this.wakeTimer);
    try { this.socket?.destroy(); } catch {}
    if (this.ws.readyState === 1) this.ws.close();
  }
}

// ---------- finding remotes on the network (no IP typing) ----------
// Android's Wireless debugging announces itself on the local network (mDNS).
// adb can list those announcements: "_adb-tls-connect._tcp" when Wireless
// debugging is on, and "_adb-tls-pairing._tcp" while a pairing screen is open.

async function mdnsServices() {
  let out = "";
  try {
    out = await adb(["mdns", "services"], { timeout: 8000 });
  } catch {
    return [];
  }
  const list = [];
  for (const line of out.split(/\r?\n/)) {
    const m = line.trim().match(/^(\S+)\s+(_adb-tls-(?:connect|pairing)\._tcp)\.?\s+(\S+:\d+)$/);
    if (m) list.push({ name: m[1], type: m[2].includes("pairing") ? "pairing" : "connect", address: m[3] });
  }
  return list;
}

let lastAutoConnect = 0;
const autoConnectFailures = new Map(); // address -> time of last failed try

// Connect to every remote that has Wireless debugging on and isn't connected yet
async function autoConnect(devices) {
  if (Date.now() - lastAutoConnect < 3000) return false;
  lastAutoConnect = Date.now();
  const services = (await mdnsServices()).filter((s) => s.type === "connect");
  let connected = false;
  for (const svc of services) {
    const already = devices.some((d) => d.serial === svc.address || d.serial.startsWith(svc.name));
    if (already) continue;
    if (Date.now() - (autoConnectFailures.get(svc.address) || 0) < 15000) continue;
    try {
      const out = await adb(["connect", svc.address], { timeout: 10000 });
      if (/connected to/i.test(out)) connected = true;
      else autoConnectFailures.set(svc.address, Date.now());
    } catch {
      autoConnectFailures.set(svc.address, Date.now());
    }
  }
  return connected;
}

// --- Pairing with just the 6-digit code (the address is found automatically) ---
async function pairWithCode(code) {
  const pairing = (await mdnsServices()).filter((s) => s.type === "pairing");
  if (!pairing.length) {
    throw new Error("Couldn't find the remote. On the remote, open Wireless debugging and tap \u201cPair device with pairing code\u201d, then try again while that window is showing.");
  }
  let lastError = "";
  for (const svc of pairing) {
    try {
      const out = await adb(["pair", svc.address, code], { timeout: 30000 });
      if (/success/i.test(out)) {
        lastAutoConnect = 0;
        return out;
      }
      lastError = out;
    } catch (e) {
      lastError = e.message;
    }
  }
  throw new Error(lastError || "Pairing failed. Check the code and try again.");
}

// ---------- app updates ("Update now") ----------
// Same format the app shell uses: manifest.json + files, verified by SHA-256,
// stored in <userData>/live and used from the next start.

let electron = null;
if (process.versions.electron) {
  try { electron = await import("electron"); } catch {}
}
const UPDATE_BASE = process.env.RM_UPDATE_BASE || "https://raw.githubusercontent.com/homeavpros/ava-cinema-remote-programming/main/";
const sha256 = (buf) => createHash("sha256").update(buf).digest("hex");
const doFetch = (url) => (electron?.net?.fetch ? electron.net.fetch(url, { cache: "no-store" }) : fetch(url, { cache: "no-store" }));

function newerVersion(a, b) {
  const pa = String(a).split(".").map(Number), pb = String(b).split(".").map(Number);
  for (let i = 0; i < 3; i++) if ((pa[i] || 0) !== (pb[i] || 0)) return (pa[i] || 0) > (pb[i] || 0);
  return false;
}

let manifestCache = { at: 0, data: null };
async function remoteManifest(force = false) {
  if (!force && manifestCache.data && Date.now() - manifestCache.at < 60000) return manifestCache.data;
  const res = await doFetch(UPDATE_BASE + "manifest.json?t=" + Date.now());
  if (!res.ok) throw new Error(`Update check failed (HTTP ${res.status})`);
  manifestCache = { at: Date.now(), data: await res.json() };
  return manifestCache.data;
}

const liveDir = () => path.join(electron.app.getPath("userData"), "live");

async function liveVersion() {
  try { return JSON.parse(await readFile(path.join(liveDir(), "manifest.json"), "utf8")).version; } catch { return null; }
}

async function updateStatus(force = false) {
  if (!electron?.app) return { current: APP_VERSION, available: null };
  const m = await remoteManifest(force);
  const installerVersion = electron.app.getVersion();
  const available = newerVersion(m.version, APP_VERSION) ? m.version : null;
  return {
    current: APP_VERSION,
    available,
    notes: available ? m.notes || "" : "",
    needsInstaller: !!(available && m.minShell && newerVersion(m.minShell, installerVersion)),
    ready: !!(available && (await liveVersion()) === m.version),
  };
}

async function downloadUpdate(m) {
  const staging = liveDir() + "-btn-" + Date.now();
  await rm(staging, { recursive: true, force: true });
  for (const [file, hash] of Object.entries(m.files)) {
    if (typeof file !== "string" || path.isAbsolute(file) || file.split(/[\\/]/).includes("..")) throw new Error("Bad file in update");
    const r = await doFetch(UPDATE_BASE + file + "?v=" + m.version);
    if (!r.ok) throw new Error(`Download failed for ${file}`);
    const buf = Buffer.from(await r.arrayBuffer());
    if (sha256(buf) !== hash) throw new Error(`Checksum mismatch for ${file}`);
    await mkdir(path.dirname(path.join(staging, file)), { recursive: true });
    await writeFile(path.join(staging, file), buf);
  }
  await writeFile(path.join(staging, "manifest.json"), JSON.stringify(m, null, 2));
  await rm(liveDir(), { recursive: true, force: true });
  await rename(staging, liveDir());
}

async function applyUpdateAndRestart() {
  const m = await remoteManifest(true);
  if (!newerVersion(m.version, APP_VERSION)) throw new Error("You already have the latest version.");
  if (m.minShell && newerVersion(m.minShell, electron.app.getVersion())) throw new Error("This update needs the new installer.");
  if ((await liveVersion()) !== m.version) await downloadUpdate(m);
  setTimeout(() => {
    stopAllSessions();
    electron.app.relaunch();
    electron.app.exit(0);
  }, 400);
  return m.version;
}

// ---------- HTTP: page + small JSON API ----------

const STATIC = {
  "/": ["index.html", "text/html; charset=utf-8"],
  "/app.js": ["app.js", "text/javascript; charset=utf-8"],
  "/style.css": ["style.css", "text/css; charset=utf-8"],
};

async function readBody(req) {
  let data = "";
  for await (const chunk of req) {
    data += chunk;
    if (data.length > 10000) throw new Error("Request too large");
  }
  return data ? JSON.parse(data) : {};
}

function sendJson(res, status, obj) {
  res.writeHead(status, { "Content-Type": "application/json" });
  res.end(JSON.stringify(obj));
}

const server = createServer(async (req, res) => {
  const url = new URL(req.url, "http://localhost");
  try {
    if (req.method === "GET" && STATIC[url.pathname]) {
      const [file, type] = STATIC[url.pathname];
      res.writeHead(200, { "Content-Type": type, "Cache-Control": "no-store" });
      res.end(await readFile(path.join(__dirname, "public", file)));
      return;
    }
    if (url.pathname === "/favicon.ico") {
      res.writeHead(204);
      res.end();
      return;
    }
    if (url.pathname === "/api/tailscale") {
      if (!sameOrigin(req)) return sendJson(res, 403, { error: "Forbidden" });
      if (req.method === "POST") {
        const { action } = await readBody(req);
        if (action === "enable") { await saveTsSettings({ enabled: true }); startTs(); }
        else if (action === "disable") { await saveTsSettings({ enabled: false }); stopTs(); }
        else if (action === "login") tsCommand("login");
        else if (action === "logout") tsCommand("logout");
      }
      const st = ts.status || {};
      return sendJson(res, 200, {
        enabled: ts.enabled,
        phase: ts.phase,
        error: ts.error || st.error || "",
        state: st.state || "",
        authURL: st.authURL || "",
        user: st.user || "",
        tailnet: st.tailnet || "",
        name: st.name || "",
        remotes: (st.peers || []).filter((p) => /^ava-companion/i.test(p.name || "")).map((p) => ({ name: p.name, online: p.online })),
      });
    }
    if (url.pathname === "/api/remote-addresses") {
      if (!sameOrigin(req)) return sendJson(res, 403, { error: "Forbidden" });
      let list = loadAddresses();
      if (req.method === "POST") {
        const { add, remove } = await readBody(req);
        if (add !== undefined) {
          const a = String(add).trim().toLowerCase();
          if (!ADDRESS_RE.test(a)) return sendJson(res, 400, { error: "Enter the remote's Tailscale name (like ava-remote) or address (like 100.101.102.103)." });
          if (!list.includes(a)) list.push(a);
        }
        if (remove !== undefined) {
          list = list.filter((x) => x !== String(remove));
          addressStatus.delete(String(remove));
          for (const [id, c] of companions) if (c.viaAddress === String(remove)) companions.delete(id);
        }
        await saveAddresses(list);
        probeSavedAddresses();
      }
      return sendJson(res, 200, {
        addresses: list.map((a) => ({ address: a, ...(addressStatus.get(a) || { online: null }) })),
      });
    }
    if (req.method === "GET" && url.pathname === "/api/update") {
      if (!sameOrigin(req)) return sendJson(res, 403, { error: "Forbidden" });
      return sendJson(res, 200, await updateStatus(url.searchParams.get("force") === "1"));
    }
    if (req.method === "POST" && url.pathname === "/api/update") {
      if (!sameOrigin(req)) return sendJson(res, 403, { error: "Forbidden" });
      if (!electron?.app) return sendJson(res, 400, { error: "Updates work in the desktop app only." });
      const version = await applyUpdateAndRestart();
      return sendJson(res, 200, { restarting: true, version });
    }
    if (req.method === "GET" && url.pathname === "/api/info") {
      return sendJson(res, 200, { version: APP_VERSION });
    }
    if (req.method === "GET" && url.pathname === "/api/devices") {
      if (!sameOrigin(req)) return sendJson(res, 403, { error: "Forbidden" });
      let devices = await listDevices().catch(() => []);
      if (await autoConnect(devices)) devices = await listDevices().catch(() => []);
      for (const c of liveCompanions()) {
        devices.push({ serial: "companion:" + c.id, state: "device", model: c.name, kind: "companion", address: c.viaAddress || c.host, remote: !!c.viaAddress });
      }
      sendJson(res, 200, { devices });
      return;
    }
    if (req.method === "POST" && url.pathname === "/api/pair-code") {
      if (!sameOrigin(req)) return sendJson(res, 403, { error: "Forbidden" });
      const { code } = await readBody(req);
      if (!/^\d{6}$/.test(String(code))) return sendJson(res, 400, { error: "Enter the 6-digit code shown on the remote." });
      try {
        return sendJson(res, 200, { output: await pairWithCode(String(code)) });
      } catch (e) {
        return sendJson(res, 400, { error: e.message });
      }
    }
    if (req.method === "GET" && url.pathname === "/api/displays") {
      if (!sameOrigin(req)) return sendJson(res, 403, { error: "Forbidden" });
      const serial = url.searchParams.get("serial") || "";
      if (serial.startsWith("companion:")) {
        const comp = liveCompanions().find((c) => "companion:" + c.id === serial);
        const displays = comp?.displays?.length ? comp.displays : [{ id: 0, width: 0, height: 0 }];
        // main screen first
        displays.sort((a, b) => (a.id === 0 ? -1 : b.id === 0 ? 1 : a.id - b.id));
        return sendJson(res, 200, { displays });
      }
      const devices = await listDevices();
      if (!devices.some((d) => d.serial === serial && d.state === "device")) {
        return sendJson(res, 400, { error: "That device isn't connected." });
      }
      return sendJson(res, 200, { displays: await listDisplays(serial) });
    }
    if (req.method === "POST" && url.pathname === "/api/pair") {
      // Only accept requests from this page (blocks other websites posting here)
      if (!sameOrigin(req)) return sendJson(res, 403, { error: "Forbidden" });
      const { address, code } = await readBody(req);
      if (!HOST_PORT_RE.test(String(address)) || !/^\d{6}$/.test(String(code))) {
        return sendJson(res, 400, { error: "Enter the IP:port and the 6-digit code shown on the device." });
      }
      const out = await adb(["pair", address, code], { timeout: 30000 });
      return sendJson(res, 200, { output: out });
    }
    if (req.method === "POST" && url.pathname === "/api/connect") {
      if (!sameOrigin(req)) return sendJson(res, 403, { error: "Forbidden" });
      const { address } = await readBody(req);
      if (!HOST_PORT_RE.test(String(address))) {
        return sendJson(res, 400, { error: "Enter the IP address and port shown under Wireless debugging, like 192.168.1.50:37123." });
      }
      const out = await adb(["connect", address], { timeout: 20000 });
      if (/cannot|failed|refused|unable/i.test(out)) return sendJson(res, 400, { error: out });
      return sendJson(res, 200, { output: out });
    }
    res.writeHead(404);
    res.end("Not found");
  } catch (e) {
    sendJson(res, 500, { error: e.message });
  }
});

const LOOPBACK_HOSTS = new Set(["localhost", "127.0.0.1", "[::1]"]);

function sameOrigin(req) {
  // Guard against DNS-rebinding: when listening only on this computer,
  // the page must be opened as localhost / 127.0.0.1.
  if (HOST === "127.0.0.1" || HOST === "localhost") {
    const hostName = String(req.headers.host || "").replace(/:\d+$/, "");
    if (!LOOPBACK_HOSTS.has(hostName)) return false;
  }
  const origin = req.headers.origin;
  if (!origin) return true;
  try {
    return new URL(origin).host === req.headers.host;
  } catch {
    return false;
  }
}

const wss = new WebSocketServer({ server, path: "/ws", maxPayload: 64 * 1024 });
// Errors from the HTTP server (like "port already in use") are handled in
// startServer(); without this listener ws would re-throw them and crash.
wss.on("error", () => {});
const activeBySerial = new Map();

wss.on("connection", async (ws, req) => {
  if (!sameOrigin(req)) {
    ws.close(1008, "Forbidden");
    return;
  }
  const url = new URL(req.url, "http://localhost");
  const serial = url.searchParams.get("serial") || "";
  const displayId = Math.max(0, Math.min(1000, parseInt(url.searchParams.get("display") || "0", 10) || 0));
  const key = `${serial}#${displayId}`;
  let session;
  try {
    if (serial.startsWith("companion:")) {
      const comp = liveCompanions().find((c) => "companion:" + c.id === serial);
      if (!comp) throw new Error("Can't find that remote anymore. Make sure the companion app is sharing.");
      activeBySerial.get(key)?.close();
      session = new CompanionSession(ws, comp, displayId);
      activeBySerial.set(key, session);
      ws.on("message", (data, isBinary) => {
        if (isBinary) return;
        try { session.handleInput(JSON.parse(data.toString())); } catch {}
      });
      ws.on("close", () => {
        session.close();
        if (activeBySerial.get(key) === session) activeBySerial.delete(key);
      });
      await session.start();
      return;
    }
    const devices = await listDevices();
    const dev = devices.find((d) => d.serial === serial);
    if (!dev) throw new Error("That device isn't connected anymore. Reconnect it and try again.");
    if (dev.state === "unauthorized") throw new Error("The device hasn't allowed this computer yet. Check the device screen for an \"Allow debugging\" prompt.");
    if (dev.state !== "device") throw new Error(`Device is ${dev.state}.`);

    // One viewer per screen: a new window takes over from an old one.
    activeBySerial.get(key)?.close();
    session = new Session(ws, serial, displayId);
    activeBySerial.set(key, session);

    ws.on("message", (data, isBinary) => {
      if (isBinary) return;
      try {
        session.handleInput(JSON.parse(data.toString()));
      } catch {}
    });
    ws.on("close", () => {
      session.close();
      if (activeBySerial.get(key) === session) activeBySerial.delete(key);
    });
    await session.start();
  } catch (e) {
    if (!session?.closed) {
      if (ws.readyState === 1) ws.send(JSON.stringify({ type: "error", text: e.message }));
      session ? session.close() : ws.close();
    }
  }
});

export function startServer({ port = PORT, host = HOST } = {}) {
  PORT = port;
  HOST = host;
  return new Promise((resolve, reject) => {
    const onError = (e) => reject(e);
    server.once("error", onError);
    server.listen(port, host, () => {
      server.off("error", onError);
      resolve(server.address().port);
    });
  });
}

export function stopAllSessions() {
  try { ts.proc?.stdin.end(); ts.proc?.kill(); } catch {}
  for (const s of activeBySerial.values()) s.close();
}

export { adb };

// Run directly with `node server.js`
if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  startServer().then(async () => {
    console.log(`\nAVA Cinema Remote Programming is running: open http://${HOST === "0.0.0.0" ? "localhost" : HOST}:${PORT} in your browser.\n`);
    try {
      await adb(["version"]);
    } catch (e) {
      console.error(`WARNING: ${e.message}\n`);
    }
  });
}
