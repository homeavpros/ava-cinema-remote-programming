"use strict";

const $ = (id) => document.getElementById(id);
const setupEl = $("setup");
const mirrorEl = $("mirror");

// ---------- setup screen ----------

const ICON = (id) => `<svg><use href="#i-${id}"/></svg>`;

function setMsg(text, kind = "") {
  const el = $("setupMsg");
  el.textContent = text;
  el.className = "msg" + (kind ? " " + kind : "");
}

async function api(path, body) {
  const res = await fetch(path, body ? {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  } : undefined);
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(data.error || `Request failed (${res.status})`);
  return data;
}

function deviceRow(d) {
  const li = document.createElement("li");
  li.className = "device";
  const ready = d.state === "device";
  const icon = document.createElement("div");
  icon.className = "deviceIcon";
  icon.innerHTML = ICON("remote") + `<span class="dot ${ready ? "green" : "amber"}"></span>`;
  const text = document.createElement("div");
  text.className = "deviceText";
  const name = document.createElement("div");
  name.className = "deviceName";
  name.textContent = d.model || "Android device";
  const sub = document.createElement("div");
  sub.className = "deviceSub";
  if (ready) {
    sub.textContent = d.kind === "companion"
      ? `Companion app · ${d.address}`
      : d.serial;
  } else {
    sub.classList.add("warn");
    sub.textContent = d.state === "unauthorized" ? "Tap “Allow” on the remote to continue" : `Status: ${d.state}`;
  }
  text.append(name, sub);
  li.append(icon, text);
  if (ready) {
    const btn = document.createElement("button");
    btn.className = "btn primary";
    btn.textContent = "Open";
    btn.onclick = () => startMirror(d.serial, d.model);
    li.append(btn);
  }
  return li;
}

async function refreshDevices(manual = false) {
  const list = $("deviceList");
  const btn = $("refreshBtn");
  if (manual) btn.classList.add("spin");
  try {
    const { devices } = await api("/api/devices");
    list.innerHTML = "";
    if (!devices.length) {
      const li = document.createElement("li");
      li.className = "empty";
      li.textContent = "No remotes connected yet. Follow the steps below to add one.";
      list.append(li);
    } else {
      for (const d of devices) list.append(deviceRow(d));
    }
  } catch (e) {
    list.innerHTML = "";
    const li = document.createElement("li");
    li.className = "empty error";
    li.textContent = e.message;
    list.append(li);
  } finally {
    if (manual) setTimeout(() => btn.classList.remove("spin"), 400);
  }
}

$("refreshBtn").onclick = () => refreshDevices(true);

// Six separate boxes for the pairing code
const codeBoxes = [];
for (let i = 0; i < 6; i++) {
  const inp = document.createElement("input");
  inp.inputMode = "numeric";
  inp.maxLength = 1;
  inp.autocomplete = "off";
  inp.setAttribute("aria-label", `Digit ${i + 1}`);
  inp.addEventListener("input", () => {
    inp.value = inp.value.replace(/\D/g, "").slice(-1);
    if (inp.value && i < 5) codeBoxes[i + 1].focus();
  });
  inp.addEventListener("keydown", (e) => {
    if (e.key === "Backspace" && !inp.value && i > 0) codeBoxes[i - 1].focus();
    if (e.key === "ArrowLeft" && i > 0) codeBoxes[i - 1].focus();
    if (e.key === "ArrowRight" && i < 5) codeBoxes[i + 1].focus();
  });
  inp.addEventListener("paste", (e) => {
    const digits = (e.clipboardData?.getData("text") || "").replace(/\D/g, "").slice(0, 6);
    if (!digits) return;
    e.preventDefault();
    digits.split("").forEach((c, k) => { if (codeBoxes[k]) codeBoxes[k].value = c; });
    codeBoxes[Math.min(digits.length, 5)].focus();
  });
  codeBoxes.push(inp);
  $("codeBoxes").append(inp);
}

async function withBusy(form, fn) {
  const btn = form.querySelector("button[type=submit]");
  btn.disabled = true;
  try { await fn(); } finally { btn.disabled = false; }
}

$("connectForm").onsubmit = (e) => {
  e.preventDefault();
  withBusy(e.target, async () => {
    setMsg("Connecting…");
    try {
      const { output } = await api("/api/connect", { address: $("connectAddr").value.trim() });
      setMsg(output || "Connected.", "ok");
      refreshDevices();
    } catch (err) {
      setMsg(err.message, "error");
    }
  });
};

$("pairForm").onsubmit = (e) => {
  e.preventDefault();
  const code = codeBoxes.map((b) => b.value).join("");
  if (code.length !== 6) {
    setMsg("Enter all 6 digits of the pairing code.", "error");
    codeBoxes[code.length]?.focus();
    return;
  }
  withBusy(e.target, async () => {
    setMsg("Pairing…");
    try {
      await api("/api/pair-code", { code });
      setMsg("Paired! The remote will appear under Devices in a few seconds.", "ok");
      codeBoxes.forEach((b) => (b.value = ""));
      refreshDevices();
    } catch (err) {
      setMsg(err.message, "error");
    }
  });
};

// ---------- away from home (your own relay) ----------

function renderRelay(r) {
  const text = $("relayText"), steps = $("relaySteps"), list = $("relayRemotes");
  if (document.activeElement !== $("relayInput")) $("relayInput").value = r.url ? r.url.replace(/^https:\/\//, "") : "";
  list.innerHTML = "";
  if (!r.url) {
    text.textContent = "Reach the companion app from anywhere through your own free relay on Cloudflare.";
    steps.hidden = false;
    return;
  }
  steps.hidden = true;
  text.innerHTML = "";
  const dot = document.createElement("span");
  dot.className = "dot " + (r.reachable ? "green" : "red");
  const healthy = r.reachable && r.linking !== false;
  dot.className = "dot " + (healthy ? "green" : "red");
  text.append(dot, document.createTextNode(
    !r.reachable ? "  Can’t reach the relay right now. Check the address or your internet connection."
    : r.linking === false ? "  The relay is online, but its connection part (Cloudflare Durable Objects) isn’t working, so remotes can’t connect. Redeploy the relay, or ask for help."
    : "  Relay is set up. Remotes appear under Devices from anywhere while the companion app is sharing."));
  for (const rem of r.remotes || []) {
    const li = document.createElement("li");
    li.innerHTML = '<span class="dot"></span><span class="addr"></span><span class="state"></span>';
    li.querySelector(".dot").classList.add(rem.online ? "green" : "red");
    li.querySelector(".addr").textContent = rem.name;
    li.querySelector(".state").textContent = rem.where;
    if (rem.reason) {
      li.title = rem.reason;
      const why = document.createElement("div");
      why.className = "why";
      why.textContent = rem.reason;
      li.querySelector(".addr").append(why);
    }
    list.append(li);
  }
  const msgEl = $("relayMsg");
  if (!(r.remotes || []).length) {
    msgEl.className = "msg";
    msgEl.textContent = "No remotes set up yet. At home, open the remote here once (with the companion app sharing).";
  } else if (r.reachable && r.remotes.some((x) => !x.online) && !/^Saved|^Checking/.test(msgEl.textContent)) {
    msgEl.className = "msg";
    const why = r.remotes.find((x) => !x.online && x.reason)?.reason;
    msgEl.textContent = (why ? why + ". " : "Not online? ") +
      "On the remote, the companion app must be sharing and show “Away from home: Connected”. If it doesn’t say that, tap Stop and then Start there.";
  } else if (r.remotes.every((x) => x.online) && /Away from home: Connected/.test(msgEl.textContent)) {
    msgEl.textContent = "";
  }
}

async function refreshRelay() {
  try { renderRelay(await api("/api/relay")); } catch {}
}

$("relayForm").onsubmit = async (e) => {
  e.preventDefault();
  const msg = $("relayMsg");
  msg.className = "msg";
  msg.textContent = "Checking the relay…";
  try {
    const r = await api("/api/relay", { url: $("relayInput").value });
    msg.className = "msg ok";
    msg.textContent = r.url ? "Saved. Now open your remote here once while at home." : "Relay removed.";
    renderRelay(r);
  } catch (err) {
    msg.className = "msg error";
    msg.textContent = err.message;
  }
};
refreshRelay();
setInterval(() => { if (!setupEl.hidden) refreshRelay(); }, 5000);

setInterval(() => { if (!setupEl.hidden) refreshDevices(); }, 4000);
refreshDevices();
// ---------- "Update now" ----------

async function checkUpdate(force = false) {
  try {
    const u = await api("/api/update" + (force ? "?force=1" : ""));
    const bar = $("updateBar");
    if (!u.available) { bar.hidden = true; document.body.classList.remove("hasUpdate"); return u; }
    $("updateText").textContent = u.needsInstaller
      ? `Version ${u.available} is available. It needs the new installer.`
      : `Version ${u.available} is available${u.notes ? ": " + u.notes : "."}`;
    $("updateBtn").hidden = !!u.needsInstaller;
    $("updateBtn").disabled = false;
    $("updateBtn").textContent = u.ready ? "Restart to update" : "Update now";
    bar.hidden = false;
    document.body.classList.add("hasUpdate");
    layoutScreens();
    return u;
  } catch (e) {
    if (force) throw e;
  }
}

// "Check for updates" button (top-right of the Devices page)
$("checkUpdateBtn").onclick = async () => {
  const btn = $("checkUpdateBtn"), msg = $("checkUpdateMsg");
  btn.disabled = true;
  btn.classList.add("spin");
  msg.className = "cornerMsg";
  msg.textContent = "Checking…";
  try {
    const u = await checkUpdate(true);
    if (u && u.available) {
      msg.textContent = `Version ${u.available} is available`;
    } else {
      msg.className = "cornerMsg ok";
      msg.textContent = `You're up to date (version ${u?.current || "?"})`;
    }
  } catch (e) {
    msg.className = "cornerMsg error";
    msg.textContent = "Couldn't check for updates. Check your internet connection.";
  } finally {
    btn.disabled = false;
    btn.classList.remove("spin");
    clearTimeout(btn._t);
    btn._t = setTimeout(() => { msg.textContent = ""; }, 8000);
  }
};

$("updateBtn").onclick = async () => {
  const btn = $("updateBtn");
  btn.disabled = true;
  btn.textContent = "Updating…";
  try {
    const { version } = await api("/api/update", {});
    $("updateText").textContent = `Installing version ${version} and restarting…`;
    btn.hidden = true;
  } catch (e) {
    $("updateText").textContent = e.message;
    btn.disabled = false;
    btn.textContent = "Try again";
  }
};

checkUpdate();
setInterval(checkUpdate, 30 * 60 * 1000);

api("/api/info").then(({ version }) => { if (version) $("appVersion").textContent = `Version ${version} · `; }).catch(() => {});

// ---------- one live view per screen ----------

const hex2 = (n) => n.toString(16).padStart(2, "0");

function codecFromSps(buf) {
  for (let i = 0; i + 6 < buf.length; i++) {
    if (buf[i] === 0 && buf[i + 1] === 0 && buf[i + 2] === 1 && (buf[i + 3] & 0x1f) === 7) {
      return "avc1." + hex2(buf[i + 4]) + hex2(buf[i + 5]) + hex2(buf[i + 6]);
    }
  }
  return "avc1.42e01f";
}

const KEYMAP = {
  Enter: 66, Backspace: 67, Delete: 112, Tab: 61, Escape: 4,
  ArrowUp: 19, ArrowDown: 20, ArrowLeft: 21, ArrowRight: 22,
  PageUp: 92, PageDown: 93, Home: 122, End: 123,
};

class ScreenView {
  constructor(serial, display, label, width, height, deviceKey) {
    this.serial = serial;
    this.display = display;
    this.decoder = null;
    this.pendingConfig = null;
    this.waitingForKey = true;
    this.ws = null;
    this.pointers = new Map();
    this.nextFinger = 0;

    this.el = document.createElement("div");
    this.el.className = "screenWrap";
    this.canvas = document.createElement("canvas");
    this.canvas.className = "screen";
    this.canvas.tabIndex = 0;
    this.canvas.setAttribute("aria-label", `${label}. Click to tap, drag to swipe, type to enter text.`);
    // Start at the screen's real shape (if known) so the layout is right before video arrives
    this.canvas.width = width || 360;
    this.canvas.height = height || 640;
    this.ctx = this.canvas.getContext("2d");
    this.ctx.fillStyle = "#000";
    this.ctx.fillRect(0, 0, this.canvas.width, this.canvas.height);
    this.overlay = document.createElement("div");
    this.overlay.className = "overlay";
    // The keypad panel is mounted upside down, so second screens are shown turned 180°
    this.rotation = display === 0 ? 0 : 180;
    this.mirror = false;
    this.notice = document.createElement("div");
    this.notice.className = "screenNotice";
    this.notice.hidden = true;
    this.el.append(this.canvas, this.overlay, this.notice);
    this.showOverlay("Connecting…");
    this.bindInput();
  }

  showOverlay(text, isError = false) {
    this.overlay.classList.remove("pin");
    this.overlay.textContent = text;
    this.overlay.classList.toggle("error", isError);
    this.overlay.hidden = false;
    updateLiveChip();
  }

  // Companion app: ask for the 6-digit PIN shown on the remote (first time only)
  askPin(wrong) {
    this.overlay.hidden = false;
    this.overlay.classList.remove("error");
    this.overlay.classList.add("pin");
    this.overlay.innerHTML = "";
    const title = document.createElement("div");
    title.className = "pinTitle";
    title.textContent = wrong ? "That PIN didn’t match. Try again." : "Enter the PIN shown in the companion app on the remote";
    const form = document.createElement("form");
    form.className = "pinForm";
    const input = document.createElement("input");
    input.inputMode = "numeric";
    input.maxLength = 7;
    input.placeholder = "000 000";
    input.autocomplete = "off";
    input.setAttribute("aria-label", "PIN from the remote");
    const btn = document.createElement("button");
    btn.type = "submit";
    btn.className = "btn primary";
    btn.textContent = "Pair";
    form.append(input, btn);
    form.onsubmit = (e) => {
      e.preventDefault();
      const pin = input.value.replace(/\D/g, "");
      if (pin.length !== 6) { input.focus(); return; }
      this.overlay.classList.remove("pin");
      this.showOverlay("Pairing…");
      this.send({ type: "pin", pin });
    };
    this.overlay.append(title, form);
    setTimeout(() => input.focus(), 50);
    updateLiveChip();
  }

  get failed() {
    return this.overlay.classList.contains("error");
  }

  send(obj) {
    if (this.ws && this.ws.readyState === WebSocket.OPEN) this.ws.send(JSON.stringify(obj));
  }

  connect() {
    const proto = location.protocol === "https:" ? "wss" : "ws";
    this.ws = new WebSocket(`${proto}://${location.host}/ws?serial=${encodeURIComponent(this.serial)}&display=${this.display}`);
    this.ws.binaryType = "arraybuffer";
    this.ws.onmessage = (e) => {
      if (typeof e.data === "string") {
        const msg = JSON.parse(e.data);
        if (msg.type === "status") this.showOverlay(msg.text);
        else if (msg.type === "ready") {
          this.realWidth = msg.width || 0;
          this.realHeight = msg.height || 0;
          if (this === views[0]) $("deviceName").textContent = msg.deviceName || "";
          this.showOverlay("Waiting for video…");
        } else if (msg.type === "error") this.showOverlay(msg.text, true);
        else if (msg.type === "needpin") this.askPin(msg.wrong);
        else if (msg.type === "notice") {
          if (!this.overlay.hidden) {
            // No picture yet: show the reason in place of "Connecting…"
            this.showOverlay(msg.text, true);
          } else {
            this.notice.textContent = msg.text;
            this.notice.hidden = false;
          }
        }
        return;
      }
      try { this.handleVideo(e.data); } catch (err) { console.warn(err); }
    };
    this.ws.onclose = () => {
      if (!this.failed) this.showOverlay("Disconnected from the device.", true);
    };
  }

  createDecoder() {
    if (this.decoder && this.decoder.state !== "closed") {
      try { this.decoder.close(); } catch {}
    }
    this.decoder = new VideoDecoder({
      output: (frame) => {
        this.paint(frame, frame.displayWidth, frame.displayHeight);
        frame.close();
        if (!this.overlay.hidden && !this.failed) {
          this.overlay.hidden = true;
          updateLiveChip();
        }
      },
      error: (e) => {
        console.warn("Decoder error", e);
        this.waitingForKey = true;
        this.send({ type: "reset" });
      },
    });
    this.decoder.configure({ codec: codecFromSps(this.pendingConfig), optimizeForLatency: true });
  }

  handleVideo(buffer) {
    const bytes = new Uint8Array(buffer);
    if (bytes[0] & 16) {
      // Still image (JPEG): used by the companion app for the keypad screen
      this.drawImage(bytes.subarray(9));
      return;
    }
    const isConfig = (bytes[0] & 1) !== 0;
    const isKey = (bytes[0] & 2) !== 0;
    const pts = Number(new DataView(buffer).getBigUint64(1));
    const data = bytes.subarray(9);

    if (isConfig) {
      // New stream settings (first start, rotation, resize): fresh decoder
      this.pendingConfig = data.slice();
      this.createDecoder();
      this.waitingForKey = true;
      return;
    }
    if (!this.pendingConfig) return;
    if (!this.decoder || this.decoder.state !== "configured") {
      if (!isKey) return;
      this.createDecoder();
    }
    if (this.waitingForKey && !isKey) return;

    let payload = data;
    if (isKey) {
      payload = new Uint8Array(this.pendingConfig.length + data.length);
      payload.set(this.pendingConfig, 0);
      payload.set(data, this.pendingConfig.length);
    }
    this.waitingForKey = false;
    if (!isKey && this.decoder.decodeQueueSize > 6) return; // keep latency low
    this.decoder.decode(new EncodedVideoChunk({ type: isKey ? "key" : "delta", timestamp: pts, data: payload }));
  }

  drawImage(jpeg) {
    if (this.imageBusy) return; // skip if the last one is still being drawn
    this.imageBusy = true;
    createImageBitmap(new Blob([jpeg], { type: "image/jpeg" }))
      .then((bmp) => {
        // Keep tap coordinates in the screen's real size (given in "ready")
        this.paint(bmp, this.realWidth || bmp.width, this.realHeight || bmp.height);
        bmp.close();
        if (!this.overlay.hidden && !this.failed) { this.overlay.hidden = true; updateLiveChip(); }
      })
      .catch(() => {})
      .finally(() => { this.imageBusy = false; });
  }

  // Draw a frame of the device screen (srcW x srcH), applying this screen's rotate/flip setting
  paint(src, srcW, srcH) {
    if (src !== this.raw) {
      if (!this.raw) this.raw = document.createElement("canvas");
      if (this.raw.width !== srcW || this.raw.height !== srcH) { this.raw.width = srcW; this.raw.height = srcH; }
      this.raw.getContext("2d").drawImage(src, 0, 0, srcW, srcH);
      src = this.raw;
    }
    this.srcW = srcW;
    this.srcH = srcH;
    const rot = this.rotation, swap = rot === 90 || rot === 270;
    const cw = swap ? srcH : srcW, ch = swap ? srcW : srcH;
    if (this.canvas.width !== cw || this.canvas.height !== ch) {
      this.canvas.width = cw;
      this.canvas.height = ch;
      layoutScreens();
    }
    const ctx = this.ctx;
    ctx.setTransform(1, 0, 0, 1, 0, 0);
    if (this.mirror) { ctx.translate(cw, 0); ctx.scale(-1, 1); }
    if (rot === 90) { ctx.translate(cw, 0); ctx.rotate(Math.PI / 2); }
    else if (rot === 180) { ctx.translate(cw, ch); ctx.rotate(Math.PI); }
    else if (rot === 270) { ctx.translate(0, ch); ctx.rotate(-Math.PI / 2); }
    ctx.drawImage(src, 0, 0, srcW, srcH);
    ctx.setTransform(1, 0, 0, 1, 0, 0);
  }

  // Mouse position -> position on the device's own screen (undoing rotate/flip)
  toDevice(e) {
    const c = this.canvas;
    const r = c.getBoundingClientRect();
    let cx = ((e.clientX - r.left) / r.width) * c.width;
    let cy = ((e.clientY - r.top) / r.height) * c.height;
    const sw = this.srcW || c.width, sh = this.srcH || c.height;
    if (this.mirror) cx = c.width - 1 - cx;
    let x = cx, y = cy;
    if (this.rotation === 90) { x = cy; y = sh - 1 - cx; }
    else if (this.rotation === 180) { x = sw - 1 - cx; y = sh - 1 - cy; }
    else if (this.rotation === 270) { x = sw - 1 - cy; y = cx; }
    return {
      x: Math.max(0, Math.min(sw - 1, Math.round(x))),
      y: Math.max(0, Math.min(sh - 1, Math.round(y))),
      w: sw,
      h: sh,
    };
  }

  bindInput() {
    const c = this.canvas;
    const fingerId = (e) => {
      if (e.pointerType === "mouse") return -2; // scrcpy "generic finger"
      return this.nextFinger++ % 10;
    };
    c.addEventListener("pointerdown", (e) => {
      if (e.button !== 0 || this.failed) return;
      c.focus();
      c.setPointerCapture(e.pointerId);
      const id = fingerId(e);
      this.pointers.set(e.pointerId, id);
      this.send({ type: "touch", action: "down", pointerId: id, ...this.toDevice(e) });
      e.preventDefault();
    });
    c.addEventListener("pointermove", (e) => {
      if (!this.pointers.has(e.pointerId)) return;
      this.send({ type: "touch", action: "move", pointerId: this.pointers.get(e.pointerId), ...this.toDevice(e) });
    });
    const end = (e) => {
      if (!this.pointers.has(e.pointerId)) return;
      this.send({ type: "touch", action: "up", pointerId: this.pointers.get(e.pointerId), ...this.toDevice(e) });
      this.pointers.delete(e.pointerId);
    };
    c.addEventListener("pointerup", end);
    c.addEventListener("pointercancel", end);
    c.addEventListener("contextmenu", (e) => e.preventDefault());
    c.addEventListener("wheel", (e) => {
      e.preventDefault();
      const step = (d) => (d === 0 ? 0 : Math.max(-4, Math.min(4, -d / 50)));
      this.send({ type: "scroll", ...this.toDevice(e), hscroll: step(e.deltaX), vscroll: step(e.deltaY) });
    }, { passive: false });
    c.addEventListener("keydown", (e) => {
      if (e.ctrlKey || e.metaKey || e.altKey) return;
      if (KEYMAP[e.key] !== undefined) {
        this.send({ type: "key", keycode: KEYMAP[e.key] });
        e.preventDefault();
      } else if (e.key.length === 1) {
        this.send({ type: "text", text: e.key });
        e.preventDefault();
      }
    });
    c.addEventListener("focus", () => (lastFocused = this));
  }

  close() {
    if (this.ws) { this.ws.onclose = null; this.ws.close(); this.ws = null; }
    if (this.decoder && this.decoder.state !== "closed") { try { this.decoder.close(); } catch {} }
    this.decoder = null;
  }
}

// ---------- mirroring session ----------

let views = [];
let lastFocused = null;

// Stack the screens top to bottom and scale them together to fit the window
function layoutScreens() {
  if (!views.length) return;
  const stage = $("stage");
  const gap = 14;
  const availW = stage.clientWidth - 32;
  const availH = stage.clientHeight - 32 - gap * (views.length - 1);
  const maxW = Math.max(...views.map((v) => v.canvas.width));
  const sumH = views.reduce((a, v) => a + v.canvas.height, 0);
  const scale = Math.max(0.05, Math.min(availW / maxW, availH / sumH, 1.5));
  for (const v of views) {
    v.canvas.style.width = Math.round(v.canvas.width * scale) + "px";
    v.canvas.style.height = Math.round(v.canvas.height * scale) + "px";
  }
}
window.addEventListener("resize", layoutScreens);

function updateLiveChip() {
  const chip = $("liveChip");
  const text = $("liveText");
  chip.className = "chip";
  if (!views.length) { text.textContent = "Connecting"; return; }
  if (views.some((v) => v.failed)) { chip.classList.add("error"); text.textContent = "Problem"; }
  else if (views.every((v) => v.overlay.hidden)) { chip.classList.add("live"); text.textContent = "Live"; }
  else text.textContent = "Connecting";
}

function labelFor(d, displays) {
  if (displays.length === 1) return "Screen";
  if (d.id === displays[0].id) return "Main screen";
  if (displays.length === 2) return "Keypad";
  return `Screen ${d.id}`;
}

async function startMirror(serial, model) {
  if (typeof VideoDecoder === "undefined") {
    setMsg("This browser can't decode the video stream. Please use a recent Chrome, Edge, Safari or Firefox.", "error");
    return;
  }
  setupEl.hidden = true;
  mirrorEl.hidden = false;
  document.body.classList.add("liveView");
  // Show the update banner inside the live layout (between the top bar and the screens)
  $("mirror").insertBefore($("updateBar"), $("stage"));
  $("disconnectBtn").hidden = false;
  $("deviceName").textContent = model || serial;
  const screens = $("screens");
  screens.innerHTML = "";
  updateLiveChip();

  let displays = [{ id: 0 }];
  try {
    displays = (await api(`/api/displays?serial=${encodeURIComponent(serial)}`)).displays;
  } catch (e) {
    console.warn("Couldn't list displays, showing the main screen only", e);
  }
  if (mirrorEl.hidden) return; // disconnected meanwhile

  screens.innerHTML = "";
  views = displays.map((d) => new ScreenView(serial, d.id, labelFor(d, displays), d.width, d.height, model || serial));
  for (const v of views) {
    screens.append(v.el);
    v.connect();
  }
  layoutScreens();
  updateLiveChip();
  lastFocused = views[0];
  views[0].canvas.focus();
}

function stopMirror() {
  for (const v of views) v.close();
  views = [];
  $("screens").innerHTML = "";
  mirrorEl.hidden = true;
  setupEl.hidden = false;
  document.body.classList.remove("liveView");
  document.body.prepend($("updateBar"));
  $("disconnectBtn").hidden = true;
  $("deviceName").textContent = "";
  refreshDevices();
}

$("disconnectBtn").onclick = stopMirror;

document.addEventListener("paste", (e) => {
  const v = views.find((x) => x.canvas === document.activeElement);
  const text = e.clipboardData?.getData("text");
  if (v && text) v.send({ type: "text", text });
});

// Back/Home/etc. go to the main screen
document.querySelectorAll(".controlBar button").forEach((btn) => {
  btn.addEventListener("click", () => {
    const v = views[0];
    if (!v) return;
    if (btn.hasAttribute("data-wake")) v.send({ type: "wake" });
    else v.send({ type: "key", keycode: Number(btn.dataset.key) });
    (lastFocused || v).canvas.focus();
  });
});
