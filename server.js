// AVA Cinema Remote Companion Desktop: show and control an Android device (e.g. an AVA Cinema Remote)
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
import { readFileSync, writeFileSync } from "node:fs";
import { mkdir, writeFile, rm, rename } from "node:fs/promises";
import { createHash } from "node:crypto";
import net from "node:net";
import dgram from "node:dgram";
import { Duplex } from "node:stream";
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
        const cid = String(m.id).replace(/[^A-Za-z0-9_-]/g, "").slice(0, 64);
        if (m.room) rememberRemote(cid, { name: String(m.name || "AVA Remote").slice(0, 80), room: String(m.room), displays: m.displays }).catch(() => {});
        companions.set(String(m.id), {
          id: cid,
          name: String(m.name || "AVA Remote").slice(0, 80),
          host: rinfo.address,
          port: Number(m.port) || 47801,
          displays: Array.isArray(m.displays)
            ? m.displays.slice(0, 8).map((d) => ({ id: Number(d.id) || 0, width: Number(d.width) || 0, height: Number(d.height) || 0 }))
            : [{ id: 0, width: 0, height: 0 }],
          reachable: m.reachable !== false,
          batteryTone: m.batteryTone !== false,
          sharing: m.sharing !== false,   // a LAN beacon only comes from a sharing remote
          appOpen: m.appOpen === true,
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

// --- Connecting to a companion and asking who it is ---

function splitAddress(address) {
  const m = address.match(/^\[?(.+?)\]?(?::(\d+))?$/);
  return { host: m[1], port: Number(m[2]) || 47801 };
}

// Open a TCP connection to a companion
function connectCompanion(target) {
  if (target.relayRoom) return relayStream(target.relayRoom);
  return net.connect(target.port || 47801, target.host);
}

// ---------- Relay (away from home) ----------
// The companion keeps a connection open to the user's own relay (Cloudflare
// Worker, see relay/). For each stream we open a "viewer" WebSocket; the relay
// asks the companion to open the matching side and passes bytes through.
// This returns something that behaves like a TCP socket for the rest of the code.

function relaySettingsFile() { return tsFile("relay.json"); }
function knownRemotesFile() { return tsFile("known-remotes.json"); }
function dealerFile() { return tsFile("dealer-info.json"); }
function loadDealer() {
  try {
    const d = JSON.parse(readFileSync(dealerFile(), "utf8"));
    return { name: String(d.name || ""), phone: String(d.phone || ""), email: String(d.email || ""), website: String(d.website || ""), logo: String(d.logo || "") };
  } catch { return { name: "", phone: "", email: "", website: "", logo: "" }; }
}
function dealerHasInfo(d) { return !!(d && (d.name || d.phone || d.email || d.website || d.logo)); }
function tsFile(name) {
  const dir = electron?.app ? electron.app.getPath("userData") : os.homedir();
  return path.join(dir, electron?.app ? name : ".ava-" + name);
}
// The homeavpros relay is built in, so nobody has to type an address.
// A different relay can still be saved in the app.
const DEFAULT_RELAY = "https://ava-remote-relay.holy-dawn-5738.workers.dev";
function relayUrl() {
  try { return JSON.parse(readFileSync(relaySettingsFile(), "utf8")).url || DEFAULT_RELAY; } catch { return DEFAULT_RELAY; }
}
function knownRemotes() {
  try { const v = JSON.parse(readFileSync(knownRemotesFile(), "utf8")); return v && typeof v === "object" ? v : {}; } catch { return {}; }
}
// Play a short locate beep on a companion remote (one-shot, lightweight).
function sendTone(serial) {
  const id = serial.replace(/^companion:/, "");
  const comp = liveCompanions().find((c) => "companion:" + c.id === serial);
  if (!comp) return Promise.reject(new Error("That remote isn't online right now."));
  return new Promise((resolve, reject) => {
    let buf = Buffer.alloc(0), done = false;
    const sock = connectCompanion(comp);
    const finish = (ok, err) => { if (done) return; done = true; clearTimeout(t); try { sock.destroy(); } catch {} ok ? resolve() : reject(err || new Error("The remote didn't respond.")); };
    const t = setTimeout(() => finish(false, new Error("The remote didn't respond.")), 12000);
    sock.on("error", (e) => finish(false, e));
    sock.on("data", (chunk) => {
      buf = Buffer.concat([buf, chunk]);
      while (buf.length >= 5) {
        const len = buf.readUInt32BE(1);
        if (buf.length < 5 + len) break;
        const type = buf[0];
        const payload = buf.subarray(5, 5 + len);
        buf = buf.subarray(5 + len);
        if (type !== 1) continue;
        let msg; try { msg = JSON.parse(payload.toString()); } catch { continue; }
        if (msg.type === "hello") {
          const body = Buffer.from(JSON.stringify({ type: "auth", token: validToken(id), display: -1, tone: true }));
          const head = Buffer.alloc(5); head[0] = 1; head.writeUInt32BE(body.length, 1);
          sock.write(Buffer.concat([head, body]));
        } else if (msg.type === "toned" || msg.type === "configured") finish(true);
        else if (msg.type === "token") saveToken(id, msg.token).catch(() => {});
        else if (msg.type === "authfail") finish(false, new Error("Not paired with this remote yet. Open it once and enter the PIN, then try the tone."));
      }
    });
  });
}

function sendReachable(serial, on) {
  const id = serial.replace(/^companion:/, "");
  const comp = liveCompanions().find((c) => "companion:" + c.id === serial);
  if (!comp) return Promise.reject(new Error("That remote isn't online right now."));
  return new Promise((resolve, reject) => {
    let buf = Buffer.alloc(0), done = false;
    const sock = connectCompanion(comp);
    const finish = (ok, err) => { if (done) return; done = true; clearTimeout(t); try { sock.destroy(); } catch {} ok ? resolve() : reject(err || new Error("The remote didn't respond.")); };
    const t = setTimeout(() => finish(false, new Error("The remote didn't respond.")), 12000);
    sock.on("error", (e) => finish(false, e));
    sock.on("data", (chunk) => {
      buf = Buffer.concat([buf, chunk]);
      while (buf.length >= 5) {
        const len = buf.readUInt32BE(1);
        if (buf.length < 5 + len) break;
        const type = buf[0];
        const payload = buf.subarray(5, 5 + len);
        buf = buf.subarray(5 + len);
        if (type !== 1) continue;
        let msg; try { msg = JSON.parse(payload.toString()); } catch { continue; }
        if (msg.type === "hello") {
          const body = Buffer.from(JSON.stringify({ type: "auth", token: validToken(id), display: -1, reachable: !!on }));
          const head = Buffer.alloc(5); head[0] = 1; head.writeUInt32BE(body.length, 1);
          sock.write(Buffer.concat([head, body]));
        } else if (msg.type === "configured" || msg.type === "toned") finish(true);
        else if (msg.type === "token") saveToken(id, msg.token).catch(() => {});
        else if (msg.type === "authfail") finish(false, new Error("Not paired with this remote yet. Open it once and enter the PIN, then try again."));
      }
    });
  });
}

function sendDealer(serial, info) {
  const id = serial.replace(/^companion:/, "");
  const comp = liveCompanions().find((c) => "companion:" + c.id === serial);
  if (!comp) return Promise.reject(new Error("That remote isn't online right now."));
  return new Promise((resolve, reject) => {
    let buf = Buffer.alloc(0), done = false;
    const sock = connectCompanion(comp);
    const finish = (ok, err) => { if (done) return; done = true; clearTimeout(t); try { sock.destroy(); } catch {} ok ? resolve() : reject(err || new Error("The remote didn't respond.")); };
    const t = setTimeout(() => finish(false, new Error("The remote didn't respond.")), 12000);
    sock.on("error", (e) => finish(false, e));
    sock.on("data", (chunk) => {
      buf = Buffer.concat([buf, chunk]);
      while (buf.length >= 5) {
        const len = buf.readUInt32BE(1);
        if (buf.length < 5 + len) break;
        const type = buf[0];
        const payload = buf.subarray(5, 5 + len);
        buf = buf.subarray(5 + len);
        if (type !== 1) continue;
        let msg; try { msg = JSON.parse(payload.toString()); } catch { continue; }
        if (msg.type === "hello") {
          const body = Buffer.from(JSON.stringify({ type: "auth", token: validToken(id), display: -1, dealer: info }));
          const head = Buffer.alloc(5); head[0] = 1; head.writeUInt32BE(body.length, 1);
          sock.write(Buffer.concat([head, body]));
        } else if (msg.type === "configured" || msg.type === "toned") finish(true);
        else if (msg.type === "token") saveToken(id, msg.token).catch(() => {});
        else if (msg.type === "authfail") finish(false, new Error("not paired"));
      }
    });
  });
}
async function pushDealerToAll(info) {
  let pushed = 0;
  await Promise.all(liveCompanions().map(async (c) => {
    try { await sendDealer("companion:" + c.id, info); pushed++; } catch {}
  }));
  return pushed;
}

function sendBatteryTone(serial, on) {
  const id = serial.replace(/^companion:/, "");
  const comp = liveCompanions().find((c) => "companion:" + c.id === serial);
  if (!comp) return Promise.reject(new Error("That remote isn't online right now."));
  return new Promise((resolve, reject) => {
    let buf = Buffer.alloc(0), done = false;
    const sock = connectCompanion(comp);
    const finish = (ok, err) => { if (done) return; done = true; clearTimeout(t); try { sock.destroy(); } catch {} ok ? resolve() : reject(err || new Error("The remote didn't respond.")); };
    const t = setTimeout(() => finish(false, new Error("The remote didn't respond.")), 12000);
    sock.on("error", (e) => finish(false, e));
    sock.on("data", (chunk) => {
      buf = Buffer.concat([buf, chunk]);
      while (buf.length >= 5) {
        const len = buf.readUInt32BE(1);
        if (buf.length < 5 + len) break;
        const type = buf[0];
        const payload = buf.subarray(5, 5 + len);
        buf = buf.subarray(5 + len);
        if (type !== 1) continue;
        let msg; try { msg = JSON.parse(payload.toString()); } catch { continue; }
        if (msg.type === "hello") {
          const body = Buffer.from(JSON.stringify({ type: "auth", token: validToken(id), display: -1, batteryTone: !!on }));
          const head = Buffer.alloc(5); head[0] = 1; head.writeUInt32BE(body.length, 1);
          sock.write(Buffer.concat([head, body]));
        } else if (msg.type === "configured" || msg.type === "toned") finish(true);
        else if (msg.type === "token") saveToken(id, msg.token).catch(() => {});
        else if (msg.type === "authfail") finish(false, new Error("Not paired with this remote yet. Open it once and enter the PIN, then try again."));
      }
    });
  });
}

async function forgetRemote(id) {
  const all = knownRemotes();
  if (!all[id]) return false;
  if (syncLinked()) {
    // Leave a tombstone so the removal reaches the dealer's other apps on the next push.
    all[id] = { ...all[id], deleted: true, updatedAt: Date.now() };
  } else {
    delete all[id];
  }
  await writeFile(knownRemotesFile(), JSON.stringify(all, null, 2));
  companions.delete(id);
  relayErrors.delete(id);
  if (syncLinked()) syncPush().catch(() => {});
  return true;
}
async function rememberRemote(id, info) {
  if (!id || !/^[a-f0-9]{32}$/.test(info.room || "")) return;
  const all = knownRemotes();
  const prev = all[id] || {};
  if (prev.room === info.room && prev.name === info.name && JSON.stringify(prev.displays) === JSON.stringify(info.displays) && !prev.deleted) return;
  all[id] = { name: info.name, room: info.room, displays: info.displays || prev.displays || [{ id: 0, width: 0, height: 0 }],
    reachable: prev.reachable !== false, batteryTone: prev.batteryTone !== false, updatedAt: Date.now() };
  await writeFile(knownRemotesFile(), JSON.stringify(all, null, 2));
  if (syncLinked()) syncPush().catch(() => {});
}

function relayStream(room) {
  const base = relayUrl().replace(/^http/, "ws").replace(/\/+$/, "");
  const conn = randomToken(20);
  const d = new Duplex({
    read() {},
    write(chunk, enc, cb) {
      if (ws.readyState === 1) { ws.send(chunk); cb(); }
      else if (ws.readyState === 0) pending.push([chunk, cb]);
      else cb(new Error("Relay connection closed"));
    },
    final(cb) { try { ws.close(); } catch {} cb(); },
    destroy(err, cb) { try { ws.close(); } catch {} clearTimeout(d._t); cb(err); },
  });
  const pending = [];
  d.setNoDelay = () => d;
  d.setTimeout = (ms, fn) => { clearTimeout(d._t); if (ms && fn) d._t = setTimeout(fn, ms); return d; };
  let ws;
  try {
    if (!base) throw new Error("No relay address set.");
    ws = new WebSocket(`${base}/ws?room=${room}&role=viewer&conn=${conn}`);
  } catch (e) {
    process.nextTick(() => d.destroy(e));
    return d;
  }
  ws.binaryType = "arraybuffer";
  ws.onopen = () => {
    for (const [c, cb] of pending) { ws.send(c); cb(); }
    pending.length = 0;
    d.emit("connect");
  };
  ws.onmessage = (e) => { if (typeof e.data !== "string") d.push(Buffer.from(e.data)); };
  ws.onclose = (e) => {
    if (e.code === 4404 || e.code === 4408) d.destroy(new Error("The remote isn't connected to the relay. Make sure the companion app is sharing."));
    else { d.push(null); d.destroy(); }
  };
  ws.onerror = () => d.destroy(new Error(relayCheckCache.ok
    ? "The relay didn't find this remote. Its ID may have changed (for example after reinstalling the companion app) or it uses a different relay address. Open it once on the home Wi-Fi to refresh."
    : "Couldn't reach the relay."));
  return d;
}

function randomToken(n) {
  const chars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789";
  let s = "";
  for (let i = 0; i < n; i++) s += chars[Math.floor(Math.random() * chars.length)];
  return s;
}

let relayCheckCache = { url: "", at: 0, ok: false, linking: null };
async function checkRelayCached(url) {
  if (relayCheckCache.url === url && Date.now() - relayCheckCache.at < 30000) return relayCheckCache;
  const ok = await checkRelay(url);
  const linking = ok ? await checkRelayLinking(url) : null;
  relayCheckCache = { url, at: Date.now(), ok, linking };
  return relayCheckCache;
}

// The relay's front page can load even if the part that links connections
// (Durable Objects) isn't working. Test it in a throwaway room: connect as a
// "remote", then as a "viewer", and check the relay tells the remote to open.
function checkRelayLinking(url) {
  return new Promise((resolve) => {
    let remote, viewer, done = false;
    const finish = (v) => {
      if (done) return;
      done = true;
      clearTimeout(t);
      try { remote?.close(); } catch {}
      try { viewer?.close(); } catch {}
      resolve(v);
    };
    const t = setTimeout(() => finish(false), 12000);
    try {
      const base = url.replace(/^http/, "ws").replace(/\/+$/, "");
      const room = Array.from({ length: 32 }, () => "0123456789abcdef"[Math.floor(Math.random() * 16)]).join("");
      remote = new WebSocket(`${base}/ws?room=${room}&role=remote`);
      remote.onerror = () => finish(false);
      remote.onopen = () => {
        viewer = new WebSocket(`${base}/ws?room=${room}&role=viewer&conn=${randomToken(16)}`);
        viewer.onerror = () => {};
      };
      remote.onmessage = (e) => {
        try { if (JSON.parse(String(e.data)).type === "open") finish(true); } catch {}
      };
    } catch { finish(false); }
  });
}

async function checkRelay(url) {
  try {
    const r = await doFetch(url.replace(/\/+$/, "") + "/?t=" + Date.now());
    return r.ok && /AVA remote relay/.test(await r.text());
  } catch { return false; }
}

// Every few seconds, look for remembered remotes through the relay (when not on this Wi-Fi)
let relayProbing = false;
const relayErrors = new Map(); // remote id -> why the last relay check failed
async function probeRelayRemotes() {
  if (relayProbing || !relayUrl()) return;
  relayProbing = true;
  try {
    for (const [id, r] of Object.entries(knownRemotes())) {
      const local = companions.get(id);
      if (local && !local.relayRoom && Date.now() - local.seen < 8000) continue; // here on the Wi-Fi
      const target = { relayRoom: r.room };
      const info = await probeCompanion(target);
      relayErrors.set(id, info ? "" : target.lastError || "no answer");
      if (!info) continue;
      companions.set(id, {
        id,
        name: String(info.name || r.name || "AVA Remote").slice(0, 80),
        relayRoom: r.room,
        viaAddress: "relay",
        displays: Array.isArray(info.displays) && info.displays.length
          ? info.displays.slice(0, 8).map((d) => ({ id: Number(d.id) || 0, width: Number(d.width) || 0, height: Number(d.height) || 0 }))
          : r.displays,
        reachable: info.reachable !== false,
        batteryTone: info.batteryTone !== false,
        sharing: info.sharing === true,
        appOpen: info.appOpen === true,
        seen: Date.now(),
      });
    }
  } finally {
    relayProbing = false;
  }
}
setInterval(probeRelayRemotes, 8000);

// At home: give paired companions the relay address in the background, so the
// remote is ready for "away from home" without any extra steps.
const relayConfigured = new Map(); // companion id -> { url, at }
function configureCompanion(c, url, token) {
  return new Promise((resolve) => {
    let buf = Buffer.alloc(0), done = false;
    const sock = connectCompanion(c);
    const finish = (ok) => { if (done) return; done = true; clearTimeout(timer); sock.destroy(); resolve(ok); };
    const timer = setTimeout(() => finish(false), 8000);
    const send = (obj) => {
      const body = Buffer.from(JSON.stringify(obj));
      const head = Buffer.alloc(5);
      head[0] = 1;
      head.writeUInt32BE(body.length, 1);
      sock.write(Buffer.concat([head, body]));
    };
    sock.on("error", () => finish(false));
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
          const d = loadDealer();
          send({ type: "auth", token, pin: "", display: -1, relay: url, ...(dealerHasInfo(d) ? { dealer: d } : {}) });
        }
        else if (msg.type === "configured") finish(true);
        else if (msg.type === "authfail") finish(false);
      }
    });
  });
}
/** Check a remote's PIN without opening a screen. Resolves to { ok, token, reason }. */
function pairWithPin(c, pin) {
  return new Promise((resolve) => {
    let buf = Buffer.alloc(0), done = false, token = null;
    const sock = connectCompanion(c);
    const finish = (r) => { if (done) return; done = true; clearTimeout(timer); sock.destroy(); resolve(r); };
    const timer = setTimeout(() => finish({ ok: false, reason: "timeout" }), 15000);
    const send = (obj) => {
      const body = Buffer.from(JSON.stringify(obj));
      const head = Buffer.alloc(5);
      head[0] = 1;
      head.writeUInt32BE(body.length, 1);
      sock.write(Buffer.concat([head, body]));
    };
    sock.on("error", () => finish({ ok: false, reason: "timeout" }));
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
        if (msg.type === "hello") send({ type: "auth", token: "", pin, display: -1 });
        else if (msg.type === "token") token = msg.token;
        else if (msg.type === "configured") finish({ ok: true, token });
        else if (msg.type === "authfail") finish({ ok: false, reason: "wrong-pin" });
      }
    });
  });
}

setInterval(async () => {
  const url = relayUrl();
  if (!url) return;
  const tokens = {};
  for (const id of Object.keys(loadTokens())) { const t = validToken(id); if (t) tokens[id] = t; }
  for (const c of liveCompanions()) {
    if (c.relayRoom || c.viaAddress || !tokens[c.id]) continue; // only paired remotes on this Wi-Fi
    const prev = relayConfigured.get(c.id);
    if (prev && prev.url === url && Date.now() - prev.at < 10 * 60 * 1000) continue;
    if ([...activeBySerial.keys()].some((k) => k.startsWith("companion:" + c.id))) continue; // being viewed
    if (await configureCompanion(c, url, tokens[c.id])) relayConfigured.set(c.id, { url, at: Date.now() });
  }
}, 20000);
setTimeout(probeRelayRemotes, 2000);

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
    // Through the relay the first connection can take a while (internet + encryption setup)
    let opened = false, gotBytes = false;
    const timer = setTimeout(() => {
      if (!hello) {
        t.lastError = !t.relayRoom ? "took too long to answer"
          : !opened ? "couldn't open a connection to the relay"
          : !gotBytes ? "didn't answer the relay (it may not be sharing, or not connected to this relay)"
          : "answered but didn't finish connecting";
      } else t.lastError = "answered but didn't finish connecting";
      finish(hello ? { ...hello, displays: null } : null);
    }, t.relayRoom ? 12000 : 4000);
    sock.on("error", (e) => { t.lastError = e?.message || "connection failed"; finish(null); });
    sock.on("connect", () => { opened = true; });
    sock.on("data", (chunk) => {
      gotBytes = true;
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
          finish({ id: msg.id, name: msg.name, displays: msg.displays, reachable: msg.reachable, batteryTone: msg.batteryTone, sharing: msg.sharing, appOpen: msg.appOpen });
        }
      }
    });
  });
}



// Tailscale was removed in 2.9.1: clean up anything an earlier version downloaded or saved
setTimeout(async () => {
  if (!electron?.app) return;
  const dir = electron.app.getPath("userData");
  for (const name of ["components", "tailscale", "tailscale-settings.json", "remote-addresses.json"]) {
    try { await rm(path.join(dir, name), { recursive: true, force: true }); } catch {}
  }
}, 3000);

function liveCompanions() {
  const now = Date.now();
  return [...companions.values()].filter((c) => now - c.seen < (c.relayRoom ? 20000 : c.viaAddress ? 15000 : 8000));
}
// "Online" = the companion app is open on the remote or it's actively sharing.
// A remote that's only reachable in the background (app closed, not sharing) is NOT online.
function companionOnline(c) { return !!c && (c.sharing === true || c.appOpen === true); }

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
  markUsed(id);
  // Share the pairing token so the dealer's other apps can open this remote without re-entering the PIN.
  if (syncLinked()) touchRemoteAndPush(id, {});
}

// A saved pairing is forgotten after 10 minutes without being connected to that remote,
// so the PIN has to be entered again.
const PAIRING_IDLE_MS = 10 * 60 * 1000;
const usedFile = () => path.join(path.dirname(tokenFile()), electron?.app ? "pairing-last-used.json" : ".ava-remote-pairing-last-used.json");
function loadUsed() {
  try { return JSON.parse(readFileSync(usedFile(), "utf8")); } catch { return {}; }
}
function markUsed(id) {
  const all = loadUsed();
  all[id] = Date.now();
  try { writeFileSync(usedFile(), JSON.stringify(all, null, 2)); } catch {}
}
/**
 * Keep the pairing fresh for remotes that are currently online, so the idle timeout only
 * forgets a pairing after a remote has actually been unreachable for a while. Without this,
 * Dealer Options (tone / reachable / battery) on a paired-but-not-mirrored remote wrongly
 * reported "not paired" once the 10-minute idle timer lapsed. Throttled to one write / 30s.
 */
function touchPairings(ids) {
  if (!ids || !ids.length) return;
  const tokens = loadTokens();
  const used = loadUsed();
  const now = Date.now();
  let changed = false;
  for (const id of ids) {
    if (tokens[id] && now - (used[id] || 0) > 30_000) { used[id] = now; changed = true; }
  }
  if (changed) try { writeFileSync(usedFile(), JSON.stringify(used, null, 2)); } catch {}
}
/** The saved pairing for this remote, or "" if there's none or it has expired (then it's deleted). */
function validToken(id) {
  const tokens = loadTokens();
  if (!tokens[id]) return "";
  // (while connected, the time is refreshed every 20 seconds, so it never runs out mid-session)
  const last = loadUsed()[id] || 0;
  if (Date.now() - last <= PAIRING_IDLE_MS) return tokens[id];
  forgetPairing(id);
  return "";
}
function forgetPairing(id) {
  const tokens = loadTokens();
  const used = loadUsed();
  delete tokens[id];
  delete used[id];
  try { writeFileSync(tokenFile(), JSON.stringify(tokens, null, 2)); } catch {}
  try { writeFileSync(usedFile(), JSON.stringify(used, null, 2)); } catch {}
}
// Clean up expired pairings once a minute
setInterval(() => { for (const id of Object.keys(loadTokens())) validToken(id); }, 60 * 1000).unref?.();

// ---------- Dealer Sync: share the remote list + dealer info with the dealer's other apps ----------
function syncFile() { return tsFile("sync.json"); }
function syncState() { try { return JSON.parse(readFileSync(syncFile(), "utf8")) || {}; } catch { return {}; } }
function writeSyncState(s) { try { writeFileSync(syncFile(), JSON.stringify(s, null, 2)); } catch {} }
function syncCode() { return syncState().code || ""; }
function syncLinked() { return !!syncCode(); }
function setSyncCode(code) { const s = syncState(); s.code = code; writeSyncState(s); }
function clearSyncCode() { const s = syncState(); delete s.code; writeSyncState(s); }
function dealerUpdatedAt() { return Number(syncState().dealerUpdatedAt) || 0; }
function genSyncCode() {
  const up = "ABCDEFGHIJKLMNOPQRSTUVWXYZ", lo = "abcdefghijklmnopqrstuvwxyz", dg = "0123456789", sy = "!@#$%&*?+=_-";
  const all = up + lo + dg + sy;
  const pick = (s) => s[Math.floor(Math.random() * s.length)];
  const chars = [pick(up), pick(lo), pick(dg), pick(sy)]; // at least one of each kind
  for (let i = 4; i < 8; i++) chars.push(pick(all));
  for (let i = chars.length - 1; i > 0; i--) { const j = Math.floor(Math.random() * (i + 1)); const t = chars[i]; chars[i] = chars[j]; chars[j] = t; }
  return chars.join("");
}
const doFetchJson = (url, obj) => (electron?.net?.fetch ? electron.net.fetch : fetch)(url, {
  method: "POST", headers: { "content-type": "application/json" }, body: JSON.stringify(obj), cache: "no-store",
});

function buildSyncPush() {
  const all = knownRemotes();
  const tokens = loadTokens();
  const out = {};
  for (const [id, r] of Object.entries(all)) {
    if (!r || !r.room) continue;
    out[r.room] = {
      room: r.room, id, name: r.name || "", displays: r.displays || [],
      token: tokens[id] || r.token || "",
      reachable: r.reachable !== false, batteryTone: r.batteryTone !== false,
      updatedAt: r.updatedAt || Date.now(), deleted: r.deleted === true,
    };
  }
  return out;
}

async function applyMerged(resp) {
  if (!resp || !resp.remotes) return;
  const all = knownRemotes();
  const tokens = loadTokens();
  const used = loadUsed();
  let tokensChanged = false;
  for (const room of Object.keys(resp.remotes)) {
    const e = resp.remotes[room];
    const id = String(e.id || "").replace(/[^A-Za-z0-9_-]/g, "").slice(0, 64);
    if (!id) continue;
    if (e.deleted) {
      delete all[id];
      if (tokens[id]) { delete tokens[id]; delete used[id]; tokensChanged = true; }
      continue;
    }
    all[id] = {
      name: e.name || "AVA Remote", room: e.room, displays: e.displays || [{ id: 0, width: 0, height: 0 }],
      reachable: e.reachable !== false, batteryTone: e.batteryTone !== false, updatedAt: e.updatedAt || Date.now(),
    };
    if (e.token && tokens[id] !== e.token) { tokens[id] = e.token; used[id] = Date.now(); tokensChanged = true; }
  }
  try { writeFileSync(knownRemotesFile(), JSON.stringify(all, null, 2)); } catch {}
  if (tokensChanged) {
    try { writeFileSync(tokenFile(), JSON.stringify(tokens, null, 2)); } catch {}
    try { writeFileSync(usedFile(), JSON.stringify(used, null, 2)); } catch {}
  }
  if (resp.dealer && (Number(resp.dealer.updatedAt) || 0) > dealerUpdatedAt()) {
    const d = resp.dealer;
    try {
      writeFileSync(dealerFile(), JSON.stringify({ name: d.name || "", phone: d.phone || "", email: d.email || "", website: d.website || "", logo: d.logo || "" }, null, 2));
      const s = syncState(); s.dealerUpdatedAt = Number(d.updatedAt) || Date.now(); writeSyncState(s);
    } catch {}
  }
}

async function syncCall(remotes) {
  const code = syncCode();
  if (!code) return null;
  const base = relayUrl().replace(/\/+$/, "");
  const d = loadDealer();
  const dealer = dealerHasInfo(d) ? { ...d, updatedAt: dealerUpdatedAt() || Date.now() } : undefined;
  try {
    const r = await doFetchJson(base + "/sync", { code, remotes, dealer });
    if (!r.ok) return null;
    const resp = await r.json();
    await applyMerged(resp);
    return resp;
  } catch { return null; }
}
const syncPush = () => syncCall(buildSyncPush());
const syncPull = () => syncCall({});

// Mark a remote's entry changed (so the next push wins) and push when linked.
function touchRemoteAndPush(id, patch) {
  const all = knownRemotes();
  if (all[id]) { Object.assign(all[id], patch || {}, { updatedAt: Date.now() }); try { writeFileSync(knownRemotesFile(), JSON.stringify(all, null, 2)); } catch {} }
  if (syncLinked()) syncPush().catch(() => {});
}

// Pull on startup so a freshly-linked machine fills in right away
setTimeout(() => { if (syncLinked()) syncPull().catch(() => {}); }, 1500);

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

  // A chunk of a file being sent to the remote (type 3), from the browser as a binary WS message
  handleBinary(buf) {
    if (this.socket && !this.socket.destroyed) this.frame(3, Buffer.isBuffer(buf) ? buf : Buffer.from(buf));
  }

  auth(pin = "") {
    const relay = this.companion.relayRoom ? "" : relayUrl(); // hand over the relay address at home
    // Push THIS desktop's dealer info on connect (only on the main display, to avoid resending the
    // logo for every screen). Dealer info comes from this desktop, never shared via the relay.
    const d = loadDealer();
    const dealer = (this.displayId === 0 && dealerHasInfo(d)) ? { dealer: d } : {};
    this.sendToRemote({ type: "auth", token: validToken(this.companion.id), pin, display: this.displayId, ...(relay ? { relay } : {}), ...dealer });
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
        const isConfig = payload[0] & 1, isKey = payload[0] & 2;
        if (this.ws.readyState !== 1) continue;
        if (!isConfig && !isKey && (this.skipToKey || this.ws.bufferedAmount > 1024 * 1024)) {
          // The window is behind: skip to the next key frame rather than show old video
          if (!this.skipToKey) { this.skipToKey = true; this.sendToRemote({ type: "reset" }); }
          continue;
        }
        if (isKey) this.skipToKey = false;
        this.ws.send(Buffer.from(payload));
      } else if (type === 1) {
        let msg;
        try { msg = JSON.parse(payload.toString()); } catch { continue; }
        this.onMessage(msg);
      }
    }
  }

  onMessage(msg) {
    if (msg.type === "hello") this.auth();
    else if (msg.type === "authfail") {
      if (this.displayId === 0) {
        this.sendJson({ type: "needpin", wrong: msg.reason === "wrong-pin" });
      } else {
        // Second screens (the keypad) don't ask for the PIN: they wait for the main
        // screen to pair, then use the same saved pairing.
        this.sendJson({ type: "status", text: "Enter the PIN on the main screen…" });
        clearTimeout(this.retryTimer);
        this.retryTimer = setTimeout(() => { if (!this.closed) this.auth(); }, 1500);
      }
    }
    else if (msg.type === "token") saveToken(this.companion.id, msg.token).catch(() => {});
    else if (msg.type === "file-ok" || msg.type === "file-err") this.sendJson(msg);
    else if (msg.type === "notice") this.sendJson({ type: "notice", level: "WARN", text: String(msg.text || "") });
    else if (msg.type === "ready") {
      this.wasReady = true;
      if (msg.token) saveToken(this.companion.id, msg.token).catch(() => {});
      this.sendJson({ type: "ready", deviceName: msg.name || this.companion.name, width: msg.width, height: msg.height, fileOnly: !!msg.fileOnly });
      markUsed(this.companion.id);
      if (this.displayId === 0) this.wakeTimer = setInterval(() => { this.sendToRemote({ type: "key", keycode: 224 }); markUsed(this.companion.id); }, 20000);
      // At home: tell the companion where the relay is, so it works away from home too
      const url = relayUrl();
      if (this.displayId === 0 && url && !this.companion.relayRoom) this.sendToRemote({ type: "setRelay", url });
    }
  }

  handleInput(msg) {
    if (msg.type === "pin") {
      const pin = String(msg.pin || "").replace(/\D/g, "").slice(0, 6);
      if (pin.length === 6) this.auth(pin);
      return;
    }
    if (["touch", "scroll", "key", "text", "wake", "reset", "file-begin", "file-end", "file-cancel"].includes(msg.type)) this.sendToRemote(msg);
  }

  close() {
    if (this.closed) return;
    this.closed = true;
    if (this.wasReady) markUsed(this.companion.id); // the 10 minutes start when you disconnect
    clearInterval(this.wakeTimer);
    clearTimeout(this.retryTimer);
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
  "/ava-bg.webp": ["ava-bg.webp", "image/webp"],
};

async function readBody(req, maxLen = 10000) {
  let data = "";
  for await (const chunk of req) {
    data += chunk;
    if (data.length > maxLen) throw new Error("Request too large");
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
    if (req.method === "POST" && url.pathname === "/api/relay/tone") {
      if (!sameOrigin(req)) return sendJson(res, 403, { error: "Forbidden" });
      const { serial } = await readBody(req);
      try { await sendTone(String(serial || "")); return sendJson(res, 200, { ok: true }); }
      catch (e) { return sendJson(res, 400, { error: e.message }); }
    }
    if (req.method === "POST" && url.pathname === "/api/relay/reachable") {
      if (!sameOrigin(req)) return sendJson(res, 403, { error: "Forbidden" });
      const { serial, on } = await readBody(req);
      try {
        await sendReachable(String(serial || ""), !!on);
        touchRemoteAndPush(String(serial || "").replace(/^companion:/, ""), { reachable: !!on });
        return sendJson(res, 200, { ok: true, on: !!on });
      } catch (e) { return sendJson(res, 400, { error: e.message }); }
    }
    if (req.method === "GET" && url.pathname === "/api/dealer") {
      if (!sameOrigin(req)) return sendJson(res, 403, { error: "Forbidden" });
      return sendJson(res, 200, loadDealer());
    }
    if (req.method === "POST" && url.pathname === "/api/dealer") {
      if (!sameOrigin(req)) return sendJson(res, 403, { error: "Forbidden" });
      const b = await readBody(req, 600000); // allows a small base64 logo
      const rawLogo = String(b.logo || "").trim();
      const logo = /^data:image\/(png|jpeg|jpg|webp|gif);base64,/i.test(rawLogo) && rawLogo.length <= 400000 ? rawLogo : "";
      const info = {
        name: String(b.name || "").trim().slice(0, 80),
        phone: String(b.phone || "").trim().slice(0, 40),
        email: String(b.email || "").trim().slice(0, 120),
        website: String(b.website || "").trim().slice(0, 120),
        logo,
      };
      await writeFile(dealerFile(), JSON.stringify(info, null, 2));
      { const s = syncState(); s.dealerUpdatedAt = Date.now(); writeSyncState(s); }
      if (syncLinked()) syncPush().catch(() => {});
      let pushed = 0;
      try { pushed = await pushDealerToAll(info); } catch {}
      return sendJson(res, 200, { ok: true, pushed, ...info });
    }
    if (req.method === "POST" && url.pathname === "/api/relay/batteryTone") {
      if (!sameOrigin(req)) return sendJson(res, 403, { error: "Forbidden" });
      const { serial, on } = await readBody(req);
      try { await sendBatteryTone(String(serial || ""), !!on); touchRemoteAndPush(String(serial || "").replace(/^companion:/, ""), { batteryTone: !!on }); return sendJson(res, 200, { ok: true, on: !!on }); }
      catch (e) { return sendJson(res, 400, { error: e.message }); }
    }
    if (url.pathname === "/api/sync") {
      if (!sameOrigin(req)) return sendJson(res, 403, { error: "Forbidden" });
      if (req.method === "GET") return sendJson(res, 200, { linked: syncLinked(), code: syncCode() });
      if (req.method === "POST") {
        const { action, code } = await readBody(req);
        if (action === "unlink") { clearSyncCode(); return sendJson(res, 200, { linked: false }); }
        if (action === "now") { const resp = await syncPush(); return sendJson(res, 200, { ok: !!resp, linked: syncLinked(), code: syncCode() }); }
        if (action === "create" || action === "link") {
          const c = action === "create" ? genSyncCode() : String(code || "").trim();
          if (!/^([A-Za-z0-9!@#$%&*?+=_-]{8}|[A-Za-z0-9_-]{16,64})$/.test(c)) return sendJson(res, 400, { error: "That doesn't look like a sync code." });
          setSyncCode(c);
          const resp = await syncPush();
          if (!resp) { clearSyncCode(); return sendJson(res, 400, { error: "Couldn't reach the relay. Check the relay address and try again." }); }
          return sendJson(res, 200, { linked: true, code: c });
        }
        return sendJson(res, 400, { error: "Unknown action." });
      }
    }
    if (req.method === "POST" && url.pathname === "/api/relay/remove") {
      if (!sameOrigin(req)) return sendJson(res, 403, { error: "Forbidden" });
      const { id } = await readBody(req);
      const clean = String(id || "").replace(/[^A-Za-z0-9_-]/g, "").slice(0, 64);
      if (!clean) return sendJson(res, 400, { error: "Missing remote." });
      const ok = await forgetRemote(clean);
      return sendJson(res, 200, { removed: ok });
    }
    if (req.method === "POST" && url.pathname === "/api/relay/add") {
      // Add a remote that has never been on this network, using the code it shows
      if (!sameOrigin(req)) return sendJson(res, 403, { error: "Forbidden" });
      const base = relayUrl();
      if (!base) return sendJson(res, 400, { error: "Save your relay address first." });
      const { code, pin } = await readBody(req);
      const c = String(code || "").toUpperCase().replace(/[^A-Z0-9]/g, "");
      if (!/^[A-HJ-NP-Z2-9]{8}$/.test(c)) return sendJson(res, 400, { error: "Enter the 8-character code shown on the remote, like K7QM-2XPA." });
      const p = String(pin || "").replace(/\D/g, ""); // optional: pairs right away when given
      let room;
      try {
        const r = await doFetch(base.replace(/\/+$/, "") + "/pair?code=" + c);
        const j = await r.json().catch(() => ({}));
        if (r.status === 404) return sendJson(res, 400, { error: "That code wasn't found or has expired. Make a new one on the remote." });
        if (r.status === 429) return sendJson(res, 400, { error: "Too many tries. Wait a few minutes and try again." });
        if (!r.ok || !j.room) return sendJson(res, 400, { error: "Your relay doesn't support codes yet, or couldn't be reached." });
        room = j.room;
      } catch {
        return sendJson(res, 400, { error: "Couldn't reach the relay." });
      }
      const target = { relayRoom: room };
      const info = await probeCompanion(target);
      if (!info || !info.id) {
        return sendJson(res, 400, { error: "The code is right, but the remote didn't answer. Make sure the companion app is sharing, then try again." });
      }
      const id = String(info.id).replace(/[^A-Za-z0-9_-]/g, "").slice(0, 64);
      const paired = p ? await pairWithPin(target, p) : { ok: true };
      if (!paired.ok) {
        return sendJson(res, 400, { error: paired.reason === "wrong-pin"
          ? "Wrong PIN. Check the Pairing PIN in the remote's companion app. (After 5 wrong tries it locks for 5 minutes.)"
          : "The remote didn't answer while checking the PIN. Try again." });
      }
      if (paired.token) await saveToken(id, paired.token).catch(() => {});
      const displays = Array.isArray(info.displays) && info.displays.length
        ? info.displays.slice(0, 8).map((d) => ({ id: Number(d.id) || 0, width: Number(d.width) || 0, height: Number(d.height) || 0 }))
        : [{ id: 0, width: 0, height: 0 }];
      await rememberRemote(id, { name: String(info.name || "AVA Remote").slice(0, 80), room, displays });
      companions.set(id, { id, name: String(info.name || "AVA Remote").slice(0, 80), relayRoom: room, viaAddress: "relay", displays, reachable: info.reachable !== false, batteryTone: info.batteryTone !== false, sharing: info.sharing === true, appOpen: info.appOpen === true, seen: Date.now() });
      return sendJson(res, 200, { name: info.name || "AVA Remote", paired: true });
    }
    if (url.pathname === "/api/relay") {
      if (!sameOrigin(req)) return sendJson(res, 403, { error: "Forbidden" });
      if (req.method === "POST") {
        let { url: u } = await readBody(req);
        u = String(u || "").trim().replace(/\/+$/, "");
        if (u && !/^https?:\/\//i.test(u)) u = "https://" + u;
        if (u) {
          let parsed;
          try { parsed = new URL(u); } catch { return sendJson(res, 400, { error: "That doesn't look like a web address." }); }
          if (parsed.protocol !== "https:" && !["127.0.0.1", "localhost"].includes(parsed.hostname)) {
            return sendJson(res, 400, { error: "The relay address must start with https://" });
          }
          if (!(await checkRelay(u))) return sendJson(res, 400, { error: "Couldn't reach a relay at that address. Check it and try again." });
          relayCheckCache = { url: "", at: 0, ok: false, linking: null };
        }
        await writeFile(relaySettingsFile(), JSON.stringify({ url: u }, null, 2));
        probeRelayRemotes();
      }
      const u = relayUrl();
      if (syncLinked()) await syncPull().catch(() => {});   // bring in remotes added on the dealer's other apps
      touchPairings(liveCompanions().map((c) => c.id));   // keep online remotes' pairing from going idle-stale
      const remotes = Object.entries(knownRemotes()).filter(([, r]) => !r.deleted).map(([id, r]) => {
        const c = companions.get(id);
        const live = !!(c && Date.now() - c.seen < 20000);
        const online = live && companionOnline(c);
        const reachable = live && !online && c.reachable !== false; // app closed, but reachable in the background
        const why = relayErrors.get(id);
        return {
          id,
          serial: "companion:" + id,
          name: r.name,
          online,
          reachable,
          batteryTone: c ? c.batteryTone !== false : true,
          where: online ? (c.relayRoom ? "Online through the relay" : "On this Wi-Fi")
            : reachable ? "Reachable in the background" : "Not online",
          reason: online ? "" : reachable ? "" : why
            ? (/isn't connected to the relay\. Make sure/.test(why) ? "The remote isn't connected to the relay"
              : /^(couldn't|didn't|answered|took)/.test(why) ? `The remote ${why}` : why)
            : "Checking…",
        };
      });
      const chk = u ? await checkRelayCached(u) : null;
      return sendJson(res, 200, { url: u, builtIn: u === DEFAULT_RELAY, reachable: chk ? chk.ok : null, linking: chk ? chk.linking : null, remotes });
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
      touchPairings(liveCompanions().map((c) => c.id));   // keep online remotes' pairing from going idle-stale
      for (const c of liveCompanions()) {
        if (!companionOnline(c)) continue;   // reachable-but-closed remotes live under "Dealer Installed Remotes"
        devices.push({ serial: "companion:" + c.id, state: "device", model: c.name, kind: "companion", address: c.relayRoom ? "away from home (relay)" : c.viaAddress || c.host, remote: !!c.viaAddress, reachable: c.reachable !== false, batteryTone: c.batteryTone !== false, sharing: c.sharing === true, appOpen: c.appOpen === true });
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
        if (isBinary) { session.handleBinary(data); return; }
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
  for (const s of activeBySerial.values()) s.close();
}

export { adb };

// Run directly with `node server.js`
if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  startServer().then(async () => {
    console.log(`\nAVA Cinema Remote Companion Desktop is running: open http://${HOST === "0.0.0.0" ? "localhost" : HOST}:${PORT} in your browser.\n`);
    try {
      await adb(["version"]);
    } catch (e) {
      console.error(`WARNING: ${e.message}\n`);
    }
  });
}
