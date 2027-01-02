"use strict";

// Browser version of the AVA Cinema Remote Companion desktop app.
// It talks to a remote only through the Cloudflare relay (away-from-home path):
// a browser can't do LAN discovery, direct LAN connections, or run adb.

const $ = (id) => document.getElementById(id);
const setupEl = $("setup");
const mirrorEl = $("mirror");

const DEFAULT_RELAY = "https://ava-remote-relay.holy-dawn-5738.workers.dev";
const TE = new TextEncoder();
const TD = new TextDecoder();

function relayBase() {
  return (localStorage.getItem("relayUrl") || DEFAULT_RELAY).replace(/\/+$/, "");
}
function wsBase() {
  return relayBase().replace(/^http/, "ws");
}
function rand(n) {
  const chars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789";
  let s = "";
  for (let i = 0; i < n; i++) s += chars[Math.floor(Math.random() * chars.length)];
  return s;
}
function concat(a, b) {
  const out = new Uint8Array(a.length + b.length);
  out.set(a, 0); out.set(b, a.length);
  return out;
}
function frame(type, payload) {
  const out = new Uint8Array(5 + payload.length);
  out[0] = type;
  new DataView(out.buffer).setUint32(1, payload.length, false);
  out.set(payload, 5);
  return out;
}

// Saved remotes live in the browser (localStorage), keyed by relay room.
function loadRemotes() {
  try { return JSON.parse(localStorage.getItem("remotes") || "{}") || {}; } catch { return {}; }
}
function saveRemotes(o) { localStorage.setItem("remotes", JSON.stringify(o)); }
function normDisplays(d) {
  return Array.isArray(d) && d.length
    ? d.slice(0, 8).map((x) => ({ id: Number(x.id) || 0, width: Number(x.width) || 0, height: Number(x.height) || 0 }))
    : [{ id: 0, width: 0, height: 0 }];
}

function setMsg(text, kind = "") {
  const el = $("setupMsg");
  if (!el) return;
  el.textContent = text;
  el.className = "msg" + (kind ? " " + kind : "");
}

// ---------- Dealer Sync: link this app's remote list with the dealer's other apps ----------
function syncCode() { return localStorage.getItem("syncCode") || ""; }
function isLinked() { return !!syncCode(); }
function genSyncCode() {
  const up = "ABCDEFGHIJKLMNOPQRSTUVWXYZ", lo = "abcdefghijklmnopqrstuvwxyz", dg = "0123456789", sy = "!@#$%&*?+=_-";
  const all = up + lo + dg + sy;
  const rnd = (typeof crypto !== "undefined" && crypto.getRandomValues)
    ? (n) => crypto.getRandomValues(new Uint32Array(1))[0] % n
    : (n) => Math.floor(Math.random() * n);
  const pick = (s) => s[rnd(s.length)];
  const chars = [pick(up), pick(lo), pick(dg), pick(sy)]; // at least one of each kind
  for (let i = 4; i < 8; i++) chars.push(pick(all));
  for (let i = chars.length - 1; i > 0; i--) { const j = rnd(i + 1); [chars[i], chars[j]] = [chars[j], chars[i]]; }
  return chars.join("");
}
function dealerBlob() { try { return JSON.parse(localStorage.getItem("dealerBlob") || "null"); } catch { return null; } }
function setDealerBlob(d) { if (d) localStorage.setItem("dealerBlob", JSON.stringify(d)); }

function remotesForPush() {
  const rs = loadRemotes(), out = {};
  for (const room in rs) {
    const r = rs[room];
    out[room] = {
      room, id: r.id || "", name: r.name || "", displays: normDisplays(r.displays),
      token: r.token || "", reachable: r.reachable !== false, batteryTone: r.batteryTone !== false,
      updatedAt: r.updatedAt || Date.now(), deleted: r.deleted === true,
    };
  }
  return out;
}

async function syncCall(remotes) {
  const code = syncCode();
  if (!code) return null;
  try {
    const r = await fetch(`${relayBase()}/sync`, {
      method: "POST", headers: { "content-type": "application/json" },
      body: JSON.stringify({ code, remotes, dealer: dealerBlob() || undefined }),
    });
    if (!r.ok) return null;
    const resp = await r.json();
    applyMerged(resp);
    return resp;
  } catch { return null; }
}
const syncPush = () => syncCall(remotesForPush());
const syncPull = () => syncCall({});

function applyMerged(resp) {
  if (!resp || !resp.remotes) return;
  const rs = loadRemotes();
  for (const room in resp.remotes) {
    const e = resp.remotes[room];
    if (e.deleted) { delete rs[room]; delete statusState[room]; }
    else rs[room] = {
      room, id: e.id, name: e.name, displays: normDisplays(e.displays), token: e.token || "",
      reachable: e.reachable !== false, batteryTone: e.batteryTone !== false, updatedAt: e.updatedAt || Date.now(),
    };
  }
  saveRemotes(rs);
  if (resp.dealer) setDealerBlob(resp.dealer);
}

// Record a pairing token for a remote and, when linked, share it with the other apps.
function rememberToken(room, token) {
  const rs = loadRemotes();
  if (rs[room]) { rs[room].token = token; rs[room].updatedAt = Date.now(); saveRemotes(rs); if (isLinked()) syncPush(); }
}

// ---------- low-level relay connection (framed companion protocol over a WebSocket) ----------

function openRelay(room, handlers) {
  let ws;
  try {
    ws = new WebSocket(`${wsBase()}/ws?room=${encodeURIComponent(room)}&role=viewer&conn=${rand(20)}`);
  } catch (e) {
    setTimeout(() => handlers.onError && handlers.onError(), 0);
    return { sendJson() {}, close() {}, bufferedAmount: () => 0, ws: null };
  }
  ws.binaryType = "arraybuffer";
  let buf = new Uint8Array(0);
  ws.onmessage = (e) => {
    if (typeof e.data === "string") return;
    const chunk = new Uint8Array(e.data);
    buf = buf.length ? concat(buf, chunk) : chunk;
    while (buf.length >= 5) {
      const len = new DataView(buf.buffer, buf.byteOffset + 1, 4).getUint32(0, false);
      if (buf.length < 5 + len) break;
      const type = buf[0];
      const payload = buf.subarray(5, 5 + len);
      buf = buf.subarray(5 + len);
      if (type === 1) {
        let m; try { m = JSON.parse(TD.decode(payload)); } catch { continue; }
        handlers.onJson && handlers.onJson(m);
      } else if (type === 2) {
        handlers.onVideo && handlers.onVideo(payload);
      } else if (type === 3) {
        handlers.onFileChunk && handlers.onFileChunk(payload.slice());
      }
    }
  };
  ws.onclose = (e) => handlers.onClose && handlers.onClose(e);
  ws.onerror = () => handlers.onError && handlers.onError();
  return {
    ws,
    sendJson(o) { if (ws.readyState === 1) ws.send(frame(1, TE.encode(JSON.stringify(o)))); },
    sendBytes(type, u8) { if (ws.readyState === 1) ws.send(frame(type, u8)); },
    close() { try { ws.onclose = null; ws.close(); } catch {} },
    bufferedAmount() { return ws.bufferedAmount; },
  };
}

// ---------- probes used for adding and for online/offline status ----------

function probeInfo(room, timeoutMs = 12000) {
  return new Promise((resolve, reject) => {
    let done = false;
    const t = setTimeout(() => fin(() => reject(new Error("The code is right, but the remote didn't answer. Make sure the companion app is sharing, then try again."))), timeoutMs);
    const c = openRelay(room, {
      onJson(m) {
        if (m.type === "hello") c.sendJson({ type: "info" });
        else if (m.type === "info") fin(() => resolve({ id: m.id, name: m.name, displays: m.displays, reachable: m.reachable, batteryTone: m.batteryTone }));
      },
      onClose(e) { fin(() => reject(new Error(e && (e.code === 4404 || e.code === 4408) ? "The remote isn't connected to the relay. Make sure the companion app is sharing." : "Couldn't reach the remote."))); },
      onError() { fin(() => reject(new Error("Couldn't reach the relay."))); },
    });
    function fin(cb) { if (done) return; done = true; clearTimeout(t); c.close(); cb(); }
  });
}

function probeAlive(room, timeoutMs = 7000) {
  return new Promise((resolve) => {
    let done = false;
    const t = setTimeout(() => fin(false), timeoutMs);
    const c = openRelay(room, {
      onJson(m) { if (m.type === "hello") fin(true); },
      onClose() { fin(false); },
      onError() { fin(false); },
    });
    function fin(v) { if (done) return; done = true; clearTimeout(t); c.close(); resolve(v); }
  });
}

// Ask the remote what it's doing: live + whether the app is open / sharing / reachable.
function probeStatus(room, timeoutMs = 7000) {
  return new Promise((resolve) => {
    let done = false;
    const t = setTimeout(() => fin({ live: false }), timeoutMs);
    const c = openRelay(room, {
      onJson(m) {
        if (m.type === "hello") c.sendJson({ type: "info" });
        else if (m.type === "info") fin({ live: true, sharing: m.sharing === true, appOpen: m.appOpen === true, reachable: m.reachable !== false, batteryTone: m.batteryTone !== false });
      },
      onClose() { fin({ live: false }); },
      onError() { fin({ live: false }); },
    });
    function fin(v) { if (done) return; done = true; clearTimeout(t); c.close(); resolve(v); }
  });
}
function isOnline(s) { return !!s && s.live && (s.sharing || s.appOpen); }
function isReachableOnly(s) { return !!s && s.live && !isOnline(s) && s.reachable; }

async function addByCode(code) {
  const c = String(code || "").toUpperCase().replace(/[^A-Z0-9]/g, "");
  if (!/^[A-HJ-NP-Z2-9]{8}$/.test(c)) throw new Error("Enter the 8-character code shown on the remote, like K7QM-2XPA.");
  let r;
  try { r = await fetch(`${relayBase()}/pair?code=${c}`); } catch { throw new Error("Couldn't reach the relay."); }
  if (r.status === 404) throw new Error("That code wasn't found or has expired. Make a new one on the remote.");
  if (r.status === 429) throw new Error("Too many tries. Wait a few minutes and try again.");
  const j = await r.json().catch(() => ({}));
  if (!r.ok || !j.room) throw new Error("Your relay doesn't support codes yet, or couldn't be reached.");
  const room = j.room;
  const info = await probeInfo(room);
  if (!info || !info.id) throw new Error("The remote didn't answer. Make sure the companion app is sharing, then try again.");
  const remotes = loadRemotes();
  remotes[room] = {
    room,
    id: String(info.id).slice(0, 64),
    name: String(info.name || "AVA Remote").slice(0, 80),
    displays: normDisplays(info.displays),
    token: (remotes[room] && remotes[room].token) || "",
    reachable: info.reachable !== false,
    batteryTone: info.batteryTone !== false,
    updatedAt: Date.now(),
  };
  saveRemotes(remotes);
  if (isLinked()) syncPush();
  return remotes[room];
}

// ---------- Devices page ----------

const statusState = {};   // room -> { live, sharing, appOpen, reachable }
let probing = false;

function remoteRowOnline(rem, status) {
  const s = status || {};
  const li = document.createElement("li");
  li.className = "device";
  const icon = document.createElement("div");
  icon.className = "deviceIcon";
  // Green only once sharing has started; amber when the app is just open (idle).
  icon.innerHTML = `<svg><use href="#i-remote"/></svg><span class="dot ${s.sharing ? "green" : "amber"}"></span>`;
  const text = document.createElement("div");
  text.className = "deviceText";
  const name = document.createElement("div");
  name.className = "deviceName";
  name.textContent = rem.name;
  const sub = document.createElement("div");
  sub.className = "deviceSub";
  sub.textContent = s.sharing ? "Online through the relay" : "App open · not sharing";
  text.append(name, sub);

  const dd = dealerOptionsWeb(rem.room, rem.reachable, rem.batteryTone);

  const btn = document.createElement("button");
  btn.className = "btn primary";
  btn.textContent = "Open";
  btn.onclick = () => openRemote(rem.room);
  li.append(icon, text, dd, btn);
  return li;
}

// A "Dealer Options" dropdown (Lost Remote Tone + 10% Battery tone + Reachable) for a companion remote (browser).
function dealerOptionsWeb(room, reachableOn, batteryOn) {
  const dd = document.createElement("div");
  dd.className = "dropdown";
  const ddBtn = document.createElement("button");
  ddBtn.className = "btn secondary ddToggle";
  ddBtn.textContent = "Dealer Options ▾";
  const menu = document.createElement("div");
  menu.className = "ddMenu";
  menu.hidden = true;

  const tone = document.createElement("button");
  tone.className = "ddItem";
  tone.textContent = "Lost Remote Tone";
  tone.title = "Play a locate beep on this remote";
  tone.onclick = async (e) => {
    e.stopPropagation();
    tone.disabled = true;
    const was = tone.textContent;
    tone.textContent = "Beeping…";
    try { await sendToneWeb(room); }
    catch (e) { const m = $("relayMsg"); m.className = "msg error"; m.textContent = e.message; }
    finally { setTimeout(() => { tone.disabled = false; tone.textContent = was; }, 1500); }
  };

  const batt = document.createElement("button");
  batt.className = "ddItem";
  const bon = batteryOn !== false;
  batt.textContent = bon ? "10% Battery tone: On" : "10% Battery tone: Off";
  batt.title = bon
    ? "This remote beeps every 5 minutes at or below 10% battery (unless charging). Click to turn off."
    : "Turn on to have this remote beep when its battery drops to 10% or lower.";
  batt.onclick = async (e) => {
    e.stopPropagation();
    batt.disabled = true;
    batt.textContent = "Saving…";
    try {
      await sendBatteryToneWeb(room, !bon);
      const rs = loadRemotes(); if (rs[room]) { rs[room].batteryTone = !bon; rs[room].updatedAt = Date.now(); saveRemotes(rs); if (isLinked()) syncPush(); }
      renderRemotes();
    } catch (e) {
      const m = $("relayMsg"); m.className = "msg error"; m.textContent = e.message;
      batt.textContent = bon ? "10% Battery tone: On" : "10% Battery tone: Off"; batt.disabled = false;
    }
  };

  const reach = document.createElement("button");
  reach.className = "ddItem";
  const on = reachableOn !== false;
  reach.textContent = on ? "Reachable: On" : "Reachable: Off";
  reach.title = on
    ? "This remote stays reachable in the background so you can locate and connect to it without anyone sharing. Click to turn off."
    : "Turn on to keep this remote reachable in the background (locate tone and connect without sharing).";
  reach.onclick = async (e) => {
    e.stopPropagation();
    reach.disabled = true;
    reach.textContent = "Saving…";
    try {
      await sendReachableWeb(room, !on);
      const rs = loadRemotes(); if (rs[room]) { rs[room].reachable = !on; rs[room].updatedAt = Date.now(); saveRemotes(rs); if (isLinked()) syncPush(); }
      renderRemotes();
    } catch (e) {
      const m = $("relayMsg"); m.className = "msg error"; m.textContent = e.message;
      reach.textContent = on ? "Reachable: On" : "Reachable: Off"; reach.disabled = false;
    }
  };

  const sendFile = document.createElement("button");
  sendFile.className = "ddItem";
  sendFile.textContent = "Send a file…";
  sendFile.title = "Open this remote and send a file to it";
  sendFile.onclick = (e) => {
    e.stopPropagation();
    closeAllMenus();
    pendingSend = true;
    openRemote(room);
  };

  menu.append(tone, batt, reach, sendFile);
  dd.append(ddBtn, menu);
  ddBtn.onclick = (e) => {
    e.stopPropagation();
    const willOpen = menu.hidden;
    closeAllMenus();
    menu.hidden = !willOpen;
  };
  return dd;
}

function closeAllMenus() {
  document.querySelectorAll(".ddMenu").forEach((m) => { m.hidden = true; });
}
document.addEventListener("click", closeAllMenus);

function sendToneWeb(room) {
  return new Promise((resolve, reject) => {
    let done = false;
    const token = (loadRemotes()[room] || {}).token || "";
    const t = setTimeout(() => fin(false, new Error("The remote didn't respond.")), 12000);
    const c = openRelay(room, {
      onJson(m) {
        if (m.type === "hello") c.sendJson({ type: "auth", token, display: -1, tone: true });
        else if (m.type === "toned" || m.type === "configured") fin(true);
        else if (m.type === "token") rememberToken(room, m.token);
        else if (m.type === "authfail") fin(false, new Error("Not paired yet. Open it once and enter the PIN, then try the tone."));
      },
      onClose() { fin(false, new Error("The remote isn't online.")); },
      onError() { fin(false, new Error("Couldn't reach the relay.")); },
    });
    function fin(ok, err) { if (done) return; done = true; clearTimeout(t); c.close(); ok ? resolve() : reject(err); }
  });
}

function sendReachableWeb(room, on) {
  return new Promise((resolve, reject) => {
    let done = false;
    const token = (loadRemotes()[room] || {}).token || "";
    const t = setTimeout(() => fin(false, new Error("The remote didn't respond.")), 12000);
    const c = openRelay(room, {
      onJson(m) {
        if (m.type === "hello") c.sendJson({ type: "auth", token, display: -1, reachable: !!on });
        else if (m.type === "configured" || m.type === "toned") fin(true);
        else if (m.type === "token") rememberToken(room, m.token);
        else if (m.type === "authfail") fin(false, new Error("Not paired yet. Open it once and enter the PIN, then try again."));
      },
      onClose() { fin(false, new Error("The remote isn't online.")); },
      onError() { fin(false, new Error("Couldn't reach the relay.")); },
    });
    function fin(ok, err) { if (done) return; done = true; clearTimeout(t); c.close(); ok ? resolve() : reject(err); }
  });
}

function sendBatteryToneWeb(room, on) {
  return new Promise((resolve, reject) => {
    let done = false;
    const token = (loadRemotes()[room] || {}).token || "";
    const t = setTimeout(() => fin(false, new Error("The remote didn't respond.")), 12000);
    const c = openRelay(room, {
      onJson(m) {
        if (m.type === "hello") c.sendJson({ type: "auth", token, display: -1, batteryTone: !!on });
        else if (m.type === "configured" || m.type === "toned") fin(true);
        else if (m.type === "token") rememberToken(room, m.token);
        else if (m.type === "authfail") fin(false, new Error("Not paired yet. Open it once and enter the PIN, then try again."));
      },
      onClose() { fin(false, new Error("The remote isn't online.")); },
      onError() { fin(false, new Error("Couldn't reach the relay.")); },
    });
    function fin(ok, err) { if (done) return; done = true; clearTimeout(t); c.close(); ok ? resolve() : reject(err); }
  });
}

function renderRemotes() {
  const remotes = Object.values(loadRemotes());
  const online = $("deviceList");
  const offline = $("relayRemotes");
  online.innerHTML = "";
  offline.innerHTML = "";

  const onlineRemotes = remotes.filter((r) => isOnline(statusState[r.room]));
  // Everything not "online" goes to Dealer Installed: reachable-in-background (toneable) first, then offline.
  const restRemotes = remotes.filter((r) => !isOnline(statusState[r.room]));

  if (!remotes.length) {
    const li = document.createElement("li");
    li.className = "empty";
    li.textContent = "No remotes added yet. Use “Add remote with code” below with the code from the remote’s companion app.";
    online.append(li);
  } else if (!onlineRemotes.length) {
    const li = document.createElement("li");
    li.className = "empty";
    li.textContent = "No remotes online right now. Open the companion app on the remote (and tap Start to view its screen).";
    online.append(li);
  } else {
    for (const r of onlineRemotes) online.append(remoteRowOnline(r, statusState[r.room]));
  }

  for (const r of restRemotes) {
    const reachable = isReachableOnly(statusState[r.room]);
    const li = document.createElement("li");
    const dot = document.createElement("span");
    dot.className = "dot " + (reachable ? "amber" : "red");
    const addr = document.createElement("span");
    addr.className = "addr";
    addr.textContent = reachable ? `${r.name} · reachable` : r.name;
    li.append(dot, addr);
    if (reachable) li.append(dealerOptionsWeb(r.room, r.reachable, r.batteryTone));
    const rm = document.createElement("button");
    rm.className = "btn secondary small removeRemote";
    rm.textContent = "Remove";
    rm.onclick = () => removeRemote(r.room, r.name);
    li.append(rm);
    offline.append(li);
  }
  offline.hidden = !restRemotes.length;
  const msgEl = $("relayMsg");
  msgEl.className = "msg";
  msgEl.textContent = !remotes.length ? "" : !restRemotes.length ? "All your remotes are online." : "";
}

// Styled verify popup (used before destructive actions like removing a remote)
function confirmDialog(title, text, okLabel, onOk) {
  const back = $("confirmDialog");
  $("confirmDialogTitle").textContent = title;
  $("confirmDialogText").textContent = text;
  const okBtn = $("confirmDialogOk");
  const cancelBtn = $("confirmDialogCancel");
  okBtn.textContent = okLabel || "OK";
  const close = () => {
    back.hidden = true;
    okBtn.onclick = null; cancelBtn.onclick = null; back.onclick = null;
    document.removeEventListener("keydown", onKey);
  };
  const onKey = (e) => { if (e.key === "Escape") close(); };
  okBtn.onclick = () => { close(); onOk(); };
  cancelBtn.onclick = close;
  back.onclick = (e) => { if (e.target === back) close(); };
  document.addEventListener("keydown", onKey);
  back.hidden = false;
  okBtn.focus();
}

function removeRemote(room, name) {
  confirmDialog(`Remove "${name}"?`, `You can add it back later with its code.`, "Remove", () => doRemoveRemote(room, name));
}

function doRemoveRemote(room, name) {
  const remotes = loadRemotes();
  if (isLinked()) {
    // Leave a tombstone so the removal syncs to the dealer's other apps, then push.
    remotes[room] = { room, deleted: true, updatedAt: Date.now() };
    saveRemotes(remotes);
    syncPush();
  } else {
    delete remotes[room];
    saveRemotes(remotes);
  }
  delete statusState[room];
  renderRemotes();
}

async function refreshRemotes(manual = false) {
  if (manual) $("refreshBtn").classList.add("spin");
  renderRemotes();
  if (probing) { if (manual) setTimeout(() => $("refreshBtn").classList.remove("spin"), 400); return; }
  probing = true;
  try {
    if (isLinked()) { await syncPull(); renderRemotes(); }
    const rooms = Object.keys(loadRemotes());
    await Promise.all(rooms.map(async (room) => { statusState[room] = await probeStatus(room); }));
    // Keep the stored reachable / battery-tone flags current for the Dealer Options menu.
    const rs = loadRemotes(); let changed = false;
    for (const room of rooms) {
      const st = statusState[room];
      if (st && st.live && rs[room]) {
        let c = false;
        if (rs[room].reachable !== st.reachable) { rs[room].reachable = st.reachable; c = true; }
        if (rs[room].batteryTone !== st.batteryTone) { rs[room].batteryTone = st.batteryTone; c = true; }
        if (c) { rs[room].updatedAt = Date.now(); changed = true; }
      }
    }
    if (changed) { saveRemotes(rs); if (isLinked()) syncPush(); }
    renderRemotes();
  } finally {
    probing = false;
    if (manual) setTimeout(() => $("refreshBtn").classList.remove("spin"), 400);
  }
}

$("refreshBtn").onclick = () => refreshRemotes(true);

$("addCodeForm").onsubmit = async (e) => {
  e.preventDefault();
  const msg = $("addCodeMsg"), btn = e.target.querySelector("button");
  msg.className = "msg";
  msg.textContent = "Looking for the remote…";
  btn.disabled = true;
  try {
    const rem = await addByCode($("addCodeInput").value);
    $("addCodeInput").value = "";
    statusState[rem.room] = { live: true, sharing: false, appOpen: true, reachable: rem.reachable !== false };
    msg.className = "msg ok";
    msg.textContent = `Added ${rem.name}. It's under Online Remotes — click Open and enter its PIN.`;
    renderRemotes();
    refreshRemotes();
  } catch (err) {
    msg.className = "msg error";
    msg.textContent = err.message;
  } finally {
    btn.disabled = false;
  }
};

// ---------- Options menu (relay setting) ----------

function setMenu(open) {
  $("optionsMenu").hidden = !open;
  $("optionsBtn").setAttribute("aria-expanded", String(open));
}
$("optionsBtn").onclick = (e) => { e.stopPropagation(); setMenu($("optionsMenu").hidden); };
$("optionsMenu").addEventListener("click", (e) => e.stopPropagation());
document.addEventListener("click", () => setMenu(false));
document.addEventListener("keydown", (e) => { if (e.key === "Escape") setMenu(false); });
$("relayMenuBtn").onclick = () => {
  const panel = $("relayPanel");
  panel.hidden = !panel.hidden;
  $("relayMenuBtn").setAttribute("aria-expanded", String(!panel.hidden));
  if (!panel.hidden) $("relayInput").focus();
};

// ---------- Dealer Sync menu ----------
function renderSyncMenu() {
  const linked = isLinked();
  $("syncLinked").hidden = !linked;
  $("syncUnlinked").hidden = linked;
  $("syncState").textContent = linked ? "Linked. This app shares its remote list with your other apps." : "Not linked.";
  $("syncState").className = "menuMsg" + (linked ? " ok" : "");
  if (linked) $("syncCodeShown").value = syncCode();
}
$("syncMenuBtn").onclick = () => {
  const panel = $("syncPanel");
  panel.hidden = !panel.hidden;
  $("syncMenuBtn").setAttribute("aria-expanded", String(!panel.hidden));
  if (!panel.hidden) renderSyncMenu();
};
async function linkWith(code, msgOk) {
  localStorage.setItem("syncCode", code);
  const msg = $("syncMsg");
  msg.className = "menuMsg"; msg.textContent = "Linking…";
  const resp = await syncPush(); // push our current list, then receive the merged one
  if (!resp) {
    localStorage.removeItem("syncCode");
    msg.className = "menuMsg error"; msg.textContent = "Couldn't reach the relay. Check the relay address and try again.";
    renderSyncMenu(); return;
  }
  msg.className = "menuMsg ok"; msg.textContent = msgOk;
  renderSyncMenu(); renderRemotes(); refreshRemotes();
}
$("syncCreateBtn").onclick = () => linkWith(genSyncCode(), "Linked. Copy this code into your other apps.");
$("syncForm").onsubmit = (e) => {
  e.preventDefault();
  const code = $("syncInput").value.trim();
  if (!/^([A-Za-z0-9!@#$%&*?+=_-]{8}|[A-Za-z0-9_-]{16,64})$/.test(code)) { const m = $("syncMsg"); m.className = "menuMsg error"; m.textContent = "That doesn't look like a sync code."; return; }
  linkWith(code, "Linked. Your remotes will appear in a moment.");
};
$("syncCopyBtn").onclick = () => {
  const inp = $("syncCodeShown");
  inp.select();
  navigator.clipboard && navigator.clipboard.writeText(inp.value).catch(() => {});
  const m = $("syncMsg"); m.className = "menuMsg ok"; m.textContent = "Code copied.";
};
$("syncNowBtn").onclick = async () => {
  const m = $("syncMsg"); m.className = "menuMsg"; m.textContent = "Syncing…";
  const resp = await syncPush();
  m.className = "menuMsg" + (resp ? " ok" : " error");
  m.textContent = resp ? "Synced." : "Couldn't reach the relay.";
  renderRemotes(); refreshRemotes();
};
$("syncUnlinkBtn").onclick = () => {
  localStorage.removeItem("syncCode");
  const m = $("syncMsg"); m.className = "menuMsg"; m.textContent = "Unlinked. This app now keeps its own list.";
  renderSyncMenu();
};
function initRelayInput() {
  const saved = localStorage.getItem("relayUrl");
  $("relayInput").value = saved ? saved.replace(/^https?:\/\//, "") : "";
}
$("relayForm").onsubmit = (e) => {
  e.preventDefault();
  const msg = $("relayFormMsg");
  let u = $("relayInput").value.trim().replace(/\/+$/, "");
  if (!u) {
    localStorage.removeItem("relayUrl");
    msg.className = "menuMsg ok";
    msg.textContent = "Using the built-in relay.";
  } else {
    if (!/^https?:\/\//.test(u)) u = "https://" + u;
    if (!/^https:\/\//.test(u)) { msg.className = "menuMsg error"; msg.textContent = "The relay address must start with https://"; return; }
    localStorage.setItem("relayUrl", u);
    msg.className = "menuMsg ok";
    msg.textContent = "Saved. Remotes need the same relay address.";
  }
  for (const k in statusState) delete statusState[k];
  refreshRemotes();
};
$("relayDefaultBtn").onclick = () => {
  $("relayInput").value = "";
  $("relayForm").requestSubmit();
};

// Transition between the Devices page and the live screen.
// Forward (into the remote): the first screen melts away, then the remote slides in.
// Back (to the list): a quick crossfade.
let switchTimer = null;
let switchTimer2 = null;
function switchView(outEl, inEl, dir, onDone) {
  if (switchTimer) { clearTimeout(switchTimer); switchTimer = null; }
  if (switchTimer2) { clearTimeout(switchTimer2); switchTimer2 = null; }
  if (window.matchMedia && window.matchMedia("(prefers-reduced-motion: reduce)").matches) {
    outEl.hidden = true; inEl.hidden = false;
    outEl.classList.remove("vTrans", "vAbs", "vMelt", "vLeaveBack");
    inEl.classList.remove("vTrans", "vSlideIn", "vEnterBack");
    if (onDone) onDone();
    return;
  }

  if (dir === "forward") {
    // Keep the remote in the DOM (not hidden) but invisible until it slides in, so callers that
    // check inEl.hidden to detect a disconnect mid-transition still work.
    inEl.hidden = false;
    inEl.classList.add("vSlideIn");
    outEl.classList.add("vTrans", "vAbs");
    void outEl.offsetWidth;
    requestAnimationFrame(() => outEl.classList.add("vMelt"));
    switchTimer = setTimeout(() => {
      switchTimer = null;
      outEl.hidden = true;
      outEl.classList.remove("vTrans", "vAbs", "vMelt");
      inEl.classList.add("vTrans");
      void inEl.offsetWidth;
      requestAnimationFrame(() => inEl.classList.remove("vSlideIn"));
      switchTimer2 = setTimeout(() => {
        switchTimer2 = null;
        inEl.classList.remove("vTrans");
        if (onDone) onDone();
      }, 400);
    }, 340);
    return;
  }

  // Back: crossfade
  inEl.hidden = false;
  inEl.classList.add("vTrans", "vEnterBack");
  outEl.classList.add("vTrans", "vAbs");
  void inEl.offsetWidth;
  requestAnimationFrame(() => {
    inEl.classList.remove("vEnterBack");
    outEl.classList.add("vLeaveBack");
  });
  switchTimer = setTimeout(() => {
    switchTimer = null;
    outEl.hidden = true;
    outEl.classList.remove("vTrans", "vAbs", "vLeaveBack");
    inEl.classList.remove("vTrans");
    if (onDone) onDone();
  }, 440);
}

// ---------- video decode (one live view per screen) ----------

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
  ArrowLeft: 21, ArrowRight: 22,
  PageUp: 92, PageDown: 93, Home: 122, End: 123,
};

class ScreenView {
  constructor(room, display, label, width, height) {
    this.room = room;
    this.display = display;
    this.decoder = null;
    this.pendingConfig = null;
    this.waitingForKey = true;
    this.conn = null;
    this.token = "";
    this.pointers = new Map();
    this.nextFinger = 0;

    this.el = document.createElement("div");
    this.el.className = "screenWrap";
    this.canvas = document.createElement("canvas");
    this.canvas.className = "screen";
    this.canvas.tabIndex = 0;
    this.canvas.setAttribute("aria-label", `${label}. Click to tap, drag to swipe, type to enter text.`);
    this.canvas.width = width || 360;
    this.canvas.height = height || 640;
    this.ctx = this.canvas.getContext("2d");
    this.ctx.fillStyle = "#000";
    this.ctx.fillRect(0, 0, this.canvas.width, this.canvas.height);
    this.overlay = document.createElement("div");
    this.overlay.className = "overlay";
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

  get failed() { return this.overlay.classList.contains("error"); }

  send(obj) { if (this.conn) this.conn.sendJson(obj); }
  auth(pin = "") { this.send({ type: "auth", token: this.token || "", pin, display: this.display }); }

  askPin(wrong) {
    this.showOverlay("Waiting for the PIN…");
    const dlg = $("pinDialog"), input = $("pinDialogInput"), err = $("pinDialogError");
    $("pinDialogName").textContent = $("deviceName").textContent || "this remote";
    err.textContent = wrong ? "That PIN didn’t match. Try again." : "";
    err.hidden = !wrong;
    input.value = "";
    $("pinDialogPair").disabled = false;
    pinDialogView = this;
    dlg.hidden = false;
    setTimeout(() => input.focus(), 50);
  }

  connect() {
    this.token = (loadRemotes()[this.room] || {}).token || "";
    this.conn = openRelay(this.room, {
      onJson: (m) => this.onJson(m),
      onVideo: (p) => { try { this.handleVideo(p); } catch (e) { console.warn(e); } },
      onClose: (e) => {
        if (this.failed) return;
        this.showOverlay(e && (e.code === 4404 || e.code === 4408)
          ? "The remote isn't connected to the relay. Make sure the companion app is sharing."
          : "Disconnected from the remote.", true);
      },
      onError: () => { if (!this.failed) this.showOverlay("Couldn't reach the relay.", true); },
    });
  }

  onJson(m) {
    if (m.type === "hello") this.auth(this.token ? "" : "");
    else if (m.type === "authfail") {
      if (this.display === 0) this.askPin(m.reason === "wrong-pin");
      else {
        // A second screen (keypad) doesn't ask for the PIN: it waits for the main screen to
        // pair, then reuses that saved token. Re-read it each retry so we pick it up once it's saved.
        clearTimeout(this.retry);
        this.retry = setTimeout(() => {
          if (!this.conn) return;
          this.token = (loadRemotes()[this.room] || {}).token || "";
          this.auth();
        }, 1500);
      }
    } else if (m.type === "token") {
      this.token = m.token;
      rememberToken(this.room, m.token);
    } else if (m.type === "ready") {
      if (m.token) { // the main screen's pairing token arrives inside "ready"
        this.token = m.token;
        rememberToken(this.room, m.token);
      }
      if (pinDialogView === this) closePinDialog();
      this.realWidth = m.width || 0;
      this.realHeight = m.height || 0;
      if (this === views[0]) $("deviceName").textContent = m.name || m.deviceName || "";
      this.showOverlay(m.fileOnly ? "Screen sharing is off — you can still send a file." : "Waiting for video…");
      this.ready = true;
      if (this === views[0] && pendingSend) { pendingSend = false; setTimeout(() => pickAndSendFile(), 300); }
      if (this.display === 0) { clearInterval(this.wake); this.wake = setInterval(() => this.send({ type: "key", keycode: 224 }), 20000); }
    } else if (m.type === "notice") {
      if (!this.overlay.hidden) this.showOverlay(m.text, true);
      else { this.notice.textContent = m.text; this.notice.hidden = false; }
    } else if (m.type === "file-ok") {
      this.notice.textContent = `Sent to the remote: ${m.name}`;
      this.notice.hidden = false;
      clearTimeout(this._fileNoticeT);
      this._fileNoticeT = setTimeout(() => { this.notice.hidden = true; }, 3500);
    } else if (m.type === "file-err") {
      this.notice.textContent = `The remote couldn't save ${m.name || "the file"}.`;
      this.notice.hidden = false;
    }
  }

  createDecoder() {
    if (this.decoder && this.decoder.state !== "closed") { try { this.decoder.close(); } catch {} }
    this.decoder = new VideoDecoder({
      output: (frame) => {
        this.paint(frame, frame.displayWidth, frame.displayHeight);
        frame.close();
        if (!this.overlay.hidden && !this.failed) { this.overlay.hidden = true; updateLiveChip(); }
      },
      error: (e) => { console.warn("Decoder error", e); this.waitingForKey = true; this.send({ type: "reset" }); },
    });
    this.decoder.configure({ codec: codecFromSps(this.pendingConfig), optimizeForLatency: true });
  }

  handleVideo(bytes) {
    if (bytes[0] & 16) { this.drawImage(bytes.subarray(9)); return; }
    const isConfig = (bytes[0] & 1) !== 0;
    const isKey = (bytes[0] & 2) !== 0;
    const pts = Number(new DataView(bytes.buffer, bytes.byteOffset, bytes.length).getBigUint64(1, false));
    const data = bytes.subarray(9);

    if (isConfig) { this.pendingConfig = data.slice(); this.createDecoder(); this.waitingForKey = true; return; }
    if (!this.pendingConfig) return;
    if (!this.decoder || this.decoder.state !== "configured") { if (!isKey) return; this.createDecoder(); }
    if (this.waitingForKey && !isKey) return;

    let payload = data;
    if (isKey) {
      payload = new Uint8Array(this.pendingConfig.length + data.length);
      payload.set(this.pendingConfig, 0);
      payload.set(data, this.pendingConfig.length);
    }
    this.waitingForKey = false;
    if (!isKey && this.decoder.decodeQueueSize > 3) {
      this.waitingForKey = true;
      const now = performance.now();
      if (!this.lastReset || now - this.lastReset > 500) { this.lastReset = now; this.send({ type: "reset" }); }
      return;
    }
    this.decoder.decode(new EncodedVideoChunk({ type: isKey ? "key" : "delta", timestamp: pts, data: payload }));
  }

  drawImage(jpeg) {
    if (this.imageBusy) return;
    this.imageBusy = true;
    createImageBitmap(new Blob([jpeg], { type: "image/jpeg" }))
      .then((bmp) => {
        this.paint(bmp, this.realWidth || bmp.width, this.realHeight || bmp.height);
        bmp.close();
        if (!this.overlay.hidden && !this.failed) { this.overlay.hidden = true; updateLiveChip(); }
      })
      .catch(() => {})
      .finally(() => { this.imageBusy = false; });
  }

  updateCenter(src, srcW, srcH) {
    if (this.display === 0) { this.offX = 0; this.offY = 0; return; }
    const now = performance.now();
    if (this.centerAt && now - this.centerAt < 1500 && this.box && this.box.sw === srcW) return;
    this.centerAt = now;
    const pw = Math.min(160, srcW), ph = Math.max(1, Math.round(srcH * (pw / srcW)));
    if (!this.probe) this.probe = document.createElement("canvas");
    this.probe.width = pw; this.probe.height = ph;
    const pctx = this.probe.getContext("2d", { willReadFrequently: true });
    pctx.drawImage(src, 0, 0, pw, ph);
    const px = pctx.getImageData(0, 0, pw, ph).data;
    let x0 = pw, y0 = ph, x1 = -1, y1 = -1;
    for (let y = 0; y < ph; y++) {
      for (let x = 0; x < pw; x++) {
        const i = (y * pw + x) * 4;
        if (px[i] > 16 || px[i + 1] > 16 || px[i + 2] > 16) {
          if (x < x0) x0 = x; if (x > x1) x1 = x;
          if (y < y0) y0 = y; if (y > y1) y1 = y;
        }
      }
    }
    if (x1 < 0) return;
    const kx = srcW / pw, ky = srcH / ph;
    const cx0 = x0 * kx, cx1 = (x1 + 1) * kx, cy0 = y0 * ky, cy1 = (y1 + 1) * ky;
    let ox = Math.round(srcW / 2 - (cx0 + cx1) / 2);
    let oy = Math.round(srcH / 2 - (cy0 + cy1) / 2);
    if (Math.abs(ox) < 4) ox = 0;
    if (Math.abs(oy) < 4) oy = 0;
    this.offX = ox; this.offY = oy; this.box = { sw: srcW };
  }

  paint(src, srcW, srcH) {
    if (src !== this.raw) {
      if (!this.raw) this.raw = document.createElement("canvas");
      if (this.raw.width !== srcW || this.raw.height !== srcH) { this.raw.width = srcW; this.raw.height = srcH; }
      this.raw.getContext("2d").drawImage(src, 0, 0, srcW, srcH);
      src = this.raw;
    }
    this.srcW = srcW; this.srcH = srcH;
    this.updateCenter(src, srcW, srcH);
    const ox = this.offX || 0, oy = this.offY || 0;
    let drawSrc = src;
    if (ox !== 0 || oy !== 0) {
      if (!this.centered) this.centered = document.createElement("canvas");
      if (this.centered.width !== srcW || this.centered.height !== srcH) { this.centered.width = srcW; this.centered.height = srcH; }
      const cc = this.centered.getContext("2d");
      cc.fillStyle = "#000"; cc.fillRect(0, 0, srcW, srcH);
      cc.drawImage(src, ox, oy);
      drawSrc = this.centered;
    }
    const rot = this.rotation, swap = rot === 90 || rot === 270;
    const cw = swap ? srcH : srcW, ch = swap ? srcW : srcH;
    if (this.canvas.width !== cw || this.canvas.height !== ch) {
      this.canvas.width = cw; this.canvas.height = ch; layoutScreens();
    }
    const ctx = this.ctx;
    ctx.setTransform(1, 0, 0, 1, 0, 0);
    if (this.mirror) { ctx.translate(cw, 0); ctx.scale(-1, 1); }
    if (rot === 90) { ctx.translate(cw, 0); ctx.rotate(Math.PI / 2); }
    else if (rot === 180) { ctx.translate(cw, ch); ctx.rotate(Math.PI); }
    else if (rot === 270) { ctx.translate(0, ch); ctx.rotate(-Math.PI / 2); }
    ctx.drawImage(drawSrc, 0, 0, srcW, srcH);
    ctx.setTransform(1, 0, 0, 1, 0, 0);
  }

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
    x -= (this.offX || 0); y -= (this.offY || 0);
    return { x: Math.max(0, Math.min(sw - 1, Math.round(x))), y: Math.max(0, Math.min(sh - 1, Math.round(y))), w: sw, h: sh };
  }

  bindInput() {
    const c = this.canvas;
    const fingerId = (e) => (e.pointerType === "mouse" ? -2 : this.nextFinger++ % 10);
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
      if (e.key === "ArrowUp" || e.key === "ArrowDown") {
        const r = c.getBoundingClientRect();
        const ev = { clientX: r.left + r.width / 2, clientY: r.top + r.height / 2 };
        this.send({ type: "scroll", ...this.toDevice(ev), hscroll: 0, vscroll: e.key === "ArrowUp" ? 3 : -3 });
        e.preventDefault();
        return;
      }
      if (KEYMAP[e.key] !== undefined) { this.send({ type: "key", keycode: KEYMAP[e.key] }); e.preventDefault(); }
      else if (e.key.length === 1) { this.send({ type: "text", text: e.key }); e.preventDefault(); }
    });
    c.addEventListener("focus", () => (lastFocused = this));
  }

  close() {
    clearInterval(this.wake);
    clearTimeout(this.retry);
    if (this.conn) { this.conn.close(); this.conn = null; }
    if (this.decoder && this.decoder.state !== "closed") { try { this.decoder.close(); } catch {} }
    this.decoder = null;
  }
}

// ---------- live session ----------

let views = [];
let pendingSend = false;
let lastFocused = null;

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
  const chip = $("liveChip"), text = $("liveText");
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

function openRemote(room) {
  if (typeof VideoDecoder === "undefined") {
    setMsg("This browser can't decode the video stream. Please use a recent Chrome or Edge.", "error");
    return;
  }
  const rem = loadRemotes()[room];
  if (!rem) return;
  document.body.classList.add("liveView");
  switchView(setupEl, mirrorEl, "forward");
  $("disconnectBtn").hidden = false;
  $("deviceName").textContent = rem.name;
  const screens = $("screens");
  screens.innerHTML = "";
  updateLiveChip();

  const displays = (rem.displays && rem.displays.length ? rem.displays.slice() : [{ id: 0 }]);
  displays.sort((a, b) => (a.id === 0 ? -1 : b.id === 0 ? 1 : a.id - b.id));
  views = displays.map((d) => new ScreenView(room, d.id, labelFor(d, displays), d.width, d.height));
  for (const v of views) { screens.append(v.el); v.connect(); }
  layoutScreens();
  updateLiveChip();
  lastFocused = views[0];
  views[0].canvas.focus();
}

function stopMirror() {
  pendingSend = false;
  for (const v of views) v.close();
  views = [];
  $("screens").innerHTML = "";
  switchView(mirrorEl, setupEl, "back", () => document.body.classList.remove("liveView"));
  $("disconnectBtn").hidden = true;
  $("deviceName").textContent = "";
  refreshRemotes();
}
$("disconnectBtn").onclick = stopMirror;

// ----- Send a file to the remote (over the main screen's live connection) -----
let sending = false;
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

function pickAndSendFile() {
  const v = views[0];
  if (!v || !v.conn) return;
  if (sending) return;
  if (!v.ready) { v.notice.textContent = "Connecting to the remote first…"; v.notice.hidden = false; return; }
  $("fileInput").click();
}

async function sendFileToRemote(file) {
  const v = views[0];
  if (!v || !v.conn) return;
  if (sending) return;
  sending = true;
  const note = v.notice;
  const show = (t) => { note.textContent = t; note.hidden = false; };
  const CHUNK = 128 * 1024;
  try {
    show(`Sending ${file.name}… 0%`);
    v.conn.sendJson({ type: "file-begin", name: file.name, size: file.size, mime: file.type || "application/octet-stream" });
    const buf = new Uint8Array(await file.arrayBuffer());
    let off = 0;
    if (buf.length === 0) { v.conn.sendJson({ type: "file-end", name: file.name }); show(`Sent ${file.name}. Waiting for the remote…`); return; }
    while (off < buf.length) {
      while (v.conn.bufferedAmount() > 4 * 1024 * 1024) {
        await sleep(15);
        if (!v.conn || !v.conn.ws || v.conn.ws.readyState !== 1) throw new Error("connection closed");
      }
      const end = Math.min(off + CHUNK, buf.length);
      v.conn.sendBytes(3, buf.subarray(off, end));
      off = end;
      show(`Sending ${file.name}… ${Math.round((off / buf.length) * 100)}%`);
    }
    v.conn.sendJson({ type: "file-end", name: file.name });
    show(`Sent ${file.name}. Waiting for the remote…`);
  } catch (e) {
    show(`Couldn't send ${file.name}: ${e.message}`);
    setTimeout(() => { note.hidden = true; }, 4000);
  } finally {
    sending = false;
  }
}

document.addEventListener("paste", (e) => {
  const v = views.find((x) => x.canvas === document.activeElement);
  const text = e.clipboardData && e.clipboardData.getData("text");
  if (v && text) v.send({ type: "text", text });
});

document.querySelectorAll(".controlBar button").forEach((btn) => {
  if (btn.hasAttribute("data-scroll")) return; // Up/Down are handled as hold-to-scroll below
  if (btn.hasAttribute("data-send")) return;   // Send file has its own handler
  btn.addEventListener("click", () => {
    const v = views[0];
    if (!v) return;
    if (btn.hasAttribute("data-wake")) v.send({ type: "wake" });
    else v.send({ type: "key", keycode: Number(btn.dataset.key) });
    (lastFocused || v).canvas.focus();
  });
});
$("sendFileBtn").addEventListener("click", () => pickAndSendFile());
$("fileInput").addEventListener("change", (e) => {
  const file = e.target.files && e.target.files[0];
  e.target.value = ""; // allow re-picking the same file later
  if (file) sendFileToRemote(file);
});

// Up/Down scroll pad: scroll the focused screen (hold to keep scrolling)
function scrollActive(dir) {
  const v = lastFocused || views[0];
  if (!v) return;
  const r = v.canvas.getBoundingClientRect();
  const ev = { clientX: r.left + r.width / 2, clientY: r.top + r.height / 2 };
  v.send({ type: "scroll", ...v.toDevice(ev), hscroll: 0, vscroll: dir > 0 ? 3 : -3 });
}
function holdScroll(id, dir) {
  const btn = $(id);
  if (!btn) return;
  let timer = null;
  const stop = () => { if (timer) { clearInterval(timer); timer = null; } };
  btn.addEventListener("pointerdown", (e) => {
    e.preventDefault();
    scrollActive(dir);
    stop();
    timer = setInterval(() => scrollActive(dir), 180);
  });
  ["pointerup", "pointerleave", "pointercancel"].forEach((ev) => btn.addEventListener(ev, stop));
}
holdScroll("scrollUp", 1);
holdScroll("scrollDown", -1);

// ----- PIN popup -----
let pinDialogView = null;
function closePinDialog() { $("pinDialog").hidden = true; pinDialogView = null; }
$("pinDialogForm").onsubmit = (e) => {
  e.preventDefault();
  const pin = $("pinDialogInput").value.replace(/\D/g, "");
  if (pin.length !== 6) {
    $("pinDialogError").textContent = "The PIN has 6 digits.";
    $("pinDialogError").hidden = false;
    $("pinDialogInput").focus();
    return;
  }
  const v = pinDialogView;
  $("pinDialogPair").disabled = true;
  $("pinDialogError").hidden = true;
  if (v) { v.showOverlay("Pairing…"); v.auth(pin); }
};
$("pinDialogCancel").onclick = () => { closePinDialog(); $("disconnectBtn").click(); };
document.addEventListener("keydown", (e) => { if (e.key === "Escape" && !$("pinDialog").hidden) $("pinDialogCancel").click(); });

// ---------- start ----------
initRelayInput();
renderRemotes();
refreshRemotes();
setInterval(() => { if (!setupEl.hidden) refreshRemotes(); }, 15000);
