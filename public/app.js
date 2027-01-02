"use strict";

const $ = (id) => document.getElementById(id);
const setupEl = $("setup");
const mirrorEl = $("mirror");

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
    inEl.classList.add("vSlideIn");           // pre-slide state, no transition yet
    outEl.classList.add("vTrans", "vAbs");     // first screen on top, about to melt
    void outEl.offsetWidth;
    requestAnimationFrame(() => outEl.classList.add("vMelt"));
    switchTimer = setTimeout(() => {
      switchTimer = null;
      // Melt done — remove the first screen, then slide the remote in.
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

// ---------- setup screen ----------

const ICON = (id) => `<svg><use href="#i-${id}"/></svg>`;

function setMsg(text, kind = "") {
  const el = $("setupMsg");
  if (!el) return;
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
  const dotClass = d.kind === "companion" ? (d.sharing ? "green" : "amber") : (ready ? "green" : "amber");
  icon.innerHTML = ICON("remote") + `<span class="dot ${dotClass}"></span>`;
  const text = document.createElement("div");
  text.className = "deviceText";
  const name = document.createElement("div");
  name.className = "deviceName";
  name.textContent = d.model || "Android device";
  const sub = document.createElement("div");
  sub.className = "deviceSub";
  if (ready) {
    const txt = d.kind === "companion" ? `Companion app · ${d.address}` : d.serial;
    const track = document.createElement("span");
    track.className = "subTrack";
    const t1 = document.createElement("span");
    t1.className = "subTxt";
    t1.textContent = txt;
    track.append(t1);
    sub.append(track);
    sub.dataset.text = txt;
  } else {
    sub.classList.add("warn");
    sub.textContent = d.state === "unauthorized" ? "Tap “Allow” on the remote to continue" : `Status: ${d.state}`;
  }
  text.append(name, sub);
  li.append(icon, text);
  if (ready) {
    if (d.kind === "companion") li.append(dealerOptions(d.serial, d.reachable, d.batteryTone));
    const btn = document.createElement("button");
    btn.className = "btn primary";
    btn.textContent = "Open";
    btn.onclick = () => startMirror(d.serial, d.model);
    li.append(btn);
  }
  return li;
}

// A "Dealer Options" dropdown (Lost Remote Tone + 10% Battery tone + Reachable toggle).
function dealerOptions(serial, reachableOn, batteryOn) {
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
    try { await api("/api/relay/tone", { serial }); }
    catch (e) { setMsg(e.message, "error"); }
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
      await api("/api/relay/batteryTone", { serial, on: !bon });
      setTimeout(() => { refreshDevices(); refreshRelay(); }, 600);
    } catch (e) {
      setMsg(e.message, "error");
      batt.textContent = bon ? "10% Battery tone: On" : "10% Battery tone: Off";
      batt.disabled = false;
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
      await api("/api/relay/reachable", { serial, on: !on });
      setTimeout(() => { refreshDevices(); refreshRelay(); }, 600);
    } catch (e) {
      setMsg(e.message, "error");
      reach.textContent = on ? "Reachable: On" : "Reachable: Off";
      reach.disabled = false;
    }
  };

  menu.append(tone, batt, reach);

  if (String(serial).startsWith("companion:")) {
    const sendFile = document.createElement("button");
    sendFile.className = "ddItem";
    sendFile.textContent = "Send a file…";
    sendFile.title = "Open this remote and send a file to it";
    sendFile.onclick = (e) => {
      e.stopPropagation();
      closeAllMenus();
      pendingSend = true;
      startMirror(serial);
    };
    menu.append(sendFile);
  }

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

// Scroll the connection-type line (marquee) only when it's too long to fit.
function applyScroll(sub) {
  const track = sub.querySelector(".subTrack");
  if (!track) return;
  sub.classList.remove("scroll");
  track.querySelectorAll(".subTxt").forEach((e, i) => { if (i > 0) e.remove(); });
  const first = track.querySelector(".subTxt");
  if (!first) return;
  if (first.scrollWidth > sub.clientWidth + 1) {
    const dup = first.cloneNode(true);
    dup.setAttribute("aria-hidden", "true");
    track.append(dup);
    sub.classList.add("scroll");
  }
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
      li.textContent = "No remotes found yet. On the remote, open the AVA Remote Companion app and tap Start. It shows up here by itself.";
      list.append(li);
    } else {
      for (const d of devices) list.append(deviceRow(d));
      requestAnimationFrame(() => list.querySelectorAll(".deviceSub").forEach(applyScroll));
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

// ---------- away from home (your own relay) ----------

function renderRelay(r) {
  const text = $("relayText"), steps = $("relaySteps"), list = $("relayRemotes");
  if (document.activeElement !== $("relayInput")) $("relayInput").value = r.url && !r.builtIn ? r.url.replace(/^https:\/\//, "") : "";
  list.innerHTML = "";
  steps.hidden = true;
  text.innerHTML = "";
  // Only say something about the relay when it has a problem
  const problem = !r.reachable ? "Can’t reach the relay right now. Check your internet connection."
    : r.linking === false ? "The relay is online, but its connection part (Cloudflare Durable Objects) isn’t working, so remotes can’t connect."
    : "";
  text.hidden = !problem;
  if (problem) {
    const dot = document.createElement("span");
    dot.className = "dot red";
    text.append(dot, document.createTextNode("  " + problem));
  }
  // Online remotes (app open or sharing) are listed under Online Remotes. This list has the rest:
  // reachable-in-the-background remotes (amber dot, still toneable) and fully offline ones (red dot).
  const remotes = r.remotes || [];
  const notOnline = remotes.filter((x) => !x.online);
  for (const rem of notOnline) {
    const li = document.createElement("li");
    const dot = document.createElement("span");
    dot.className = "dot " + (rem.reachable ? "amber" : "red");
    const addr = document.createElement("span");
    addr.className = "addr";
    addr.textContent = rem.reachable ? `${rem.name} · reachable` : rem.name;
    li.append(dot, addr);
    if (rem.reachable) li.append(dealerOptions(rem.serial, true, rem.batteryTone));
    const rm = document.createElement("button");
    rm.className = "btn secondary small removeRemote";
    rm.textContent = "Remove";
    rm.onclick = () => removeRemote(rem.id, rem.name);
    li.append(rm);
    list.append(li);
  }
  list.hidden = !notOnline.length;
  const msgEl = $("relayMsg");
  msgEl.className = "msg";
  msgEl.textContent = !remotes.length ? "No remotes added yet."
    : !notOnline.length ? "All your remotes are online." : "";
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

function removeRemote(id, name) {
  if (!id) return;
  confirmDialog(`Remove "${name}"?`, `This removes it from this computer. You can add it back later with its code.`, "Remove", () => doRemoveRemote(id));
}

async function doRemoveRemote(id) {
  try {
    await api("/api/relay/remove", { id });
    refreshRelay();
    refreshDevices();
  } catch (err) {
    const m = $("relayMsg"); m.className = "msg error"; m.textContent = err.message;
  }
}

async function refreshRelay() {
  try { renderRelay(await api("/api/relay")); } catch {}
}

$("relayForm").onsubmit = async (e) => {
  e.preventDefault();
  const msg = $("relayFormMsg");
  msg.className = "menuMsg";
  msg.textContent = "Checking the relay…";
  try {
    const r = await api("/api/relay", { url: $("relayInput").value });
    msg.className = "menuMsg ok";
    msg.textContent = r.builtIn ? "Using the built-in relay." : "Saved. Remotes need the same relay address in the companion app.";
    renderRelay(r);
  } catch (err) {
    msg.className = "menuMsg error";
    msg.textContent = err.message;
  }
};
$("relayDefaultBtn").onclick = () => {
  $("relayInput").value = "";
  $("relayForm").requestSubmit();
};
$("addCodeForm").onsubmit = async (e) => {
  e.preventDefault();
  const msg = $("addCodeMsg"), btn = e.target.querySelector("button");
  msg.className = "msg";
  msg.textContent = "Looking for the remote…";
  btn.disabled = true;
  try {
    const { name } = await api("/api/relay/add", { code: $("addCodeInput").value });
    $("addCodeInput").value = "";
    msg.className = "msg ok";
    msg.textContent = `Added ${name}. It's under Online Remotes while it's sharing. Click Open and enter its PIN.`;
    refreshDevices();
    refreshRelay();
  } catch (err) {
    msg.className = "msg error";
    msg.textContent = err.message;
  } finally {
    btn.disabled = false;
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

// Options menu (top-right of the main page)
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

// Dealer Sync (in the Options menu)
async function renderSyncMenu() {
  let s = {};
  try { s = await api("/api/sync"); } catch {}
  const linked = !!(s && s.linked);
  $("syncLinked").hidden = !linked;
  $("syncUnlinked").hidden = linked;
  $("syncState").textContent = linked ? "Linked. This app shares its remote list with your other apps." : "Not linked.";
  $("syncState").className = "menuMsg" + (linked ? " ok" : "");
  if (linked) $("syncCodeShown").value = s.code || "";
}
$("syncMenuBtn").onclick = () => {
  const panel = $("syncPanel");
  panel.hidden = !panel.hidden;
  $("syncMenuBtn").setAttribute("aria-expanded", String(!panel.hidden));
  if (!panel.hidden) renderSyncMenu();
};
async function syncAction(body, okText) {
  const msg = $("syncMsg");
  msg.className = "menuMsg"; msg.textContent = "Working…";
  try {
    const r = await api("/api/sync", body);
    msg.className = "menuMsg ok"; msg.textContent = okText;
    await renderSyncMenu();
    try { renderRelay(await api("/api/relay")); } catch {}
  } catch (e) {
    msg.className = "menuMsg error"; msg.textContent = (e && e.message) || "Couldn't reach the relay.";
    await renderSyncMenu();
  }
}
$("syncCreateBtn").onclick = () => syncAction({ action: "create" }, "Linked. Copy this code into your other apps.");
$("syncForm").onsubmit = (e) => {
  e.preventDefault();
  const code = $("syncInput").value.trim();
  if (!/^([A-Za-z0-9!@#$%&*?+=_-]{8}|[A-Za-z0-9_-]{16,64})$/.test(code)) { const m = $("syncMsg"); m.className = "menuMsg error"; m.textContent = "That doesn't look like a sync code."; return; }
  syncAction({ action: "link", code }, "Linked. Your remotes will appear in a moment.");
};
$("syncNowBtn").onclick = () => syncAction({ action: "now" }, "Synced.");
$("syncUnlinkBtn").onclick = () => syncAction({ action: "unlink" }, "Unlinked. This app now keeps its own list.");
$("syncCopyBtn").onclick = () => {
  const inp = $("syncCodeShown");
  inp.select();
  navigator.clipboard && navigator.clipboard.writeText(inp.value).catch(() => {});
  const m = $("syncMsg"); m.className = "menuMsg ok"; m.textContent = "Code copied.";
};

// Dealer Info (in the Options menu)
let dealerLoaded = false;
let dealerLogo = ""; // base64 data URL, or ""
function setDealerLogo(dataUrl) {
  dealerLogo = dataUrl || "";
  const img = $("dealerLogoPreview");
  if (dealerLogo) { img.src = dealerLogo; img.hidden = false; $("dealerLogoRemove").hidden = false; }
  else { img.removeAttribute("src"); img.hidden = true; $("dealerLogoRemove").hidden = true; }
}
async function loadDealer() {
  try {
    const d = await api("/api/dealer");
    $("dealerName").value = d.name || "";
    $("dealerPhone").value = d.phone || "";
    $("dealerEmail").value = d.email || "";
    $("dealerWebsite").value = d.website || "";
    setDealerLogo(d.logo || "");
    const has = (d.name || d.phone || d.email || d.website || d.logo);
    $("dealerSaveBtn").textContent = has ? "Update" : "Save";
    dealerLoaded = true;
  } catch {}
}
// Shrink a chosen image to a small logo (max 220px) and keep it compact.
function fileToLogo(file) {
  return new Promise((resolve, reject) => {
    const url = URL.createObjectURL(file);
    const img = new Image();
    img.onload = () => {
      URL.revokeObjectURL(url);
      const max = 220;
      const scale = Math.min(1, max / Math.max(img.width, img.height));
      const w = Math.max(1, Math.round(img.width * scale));
      const h = Math.max(1, Math.round(img.height * scale));
      const c = document.createElement("canvas");
      c.width = w; c.height = h;
      c.getContext("2d").drawImage(img, 0, 0, w, h);
      let out = c.toDataURL("image/png");
      if (out.length > 300000) out = c.toDataURL("image/jpeg", 0.85);
      resolve(out);
    };
    img.onerror = () => { URL.revokeObjectURL(url); reject(new Error("Couldn't read that image.")); };
    img.src = url;
  });
}
$("dealerLogoInput").onchange = async (e) => {
  const file = e.target.files && e.target.files[0];
  e.target.value = "";
  if (!file) return;
  const msg = $("dealerMsg");
  try {
    setDealerLogo(await fileToLogo(file));
    msg.className = "menuMsg";
    msg.textContent = "Logo ready — click Save to apply.";
  } catch (err) { msg.className = "menuMsg error"; msg.textContent = err.message; }
};
$("dealerLogoRemove").onclick = () => { setDealerLogo(""); const m = $("dealerMsg"); m.className = "menuMsg"; m.textContent = "Logo removed — click Save to apply."; };
$("dealerMenuBtn").onclick = () => {
  const panel = $("dealerPanel");
  panel.hidden = !panel.hidden;
  $("dealerMenuBtn").setAttribute("aria-expanded", String(!panel.hidden));
  if (!panel.hidden) { if (!dealerLoaded) loadDealer(); $("dealerName").focus(); }
};
$("dealerForm").onsubmit = async (e) => {
  e.preventDefault();
  const msg = $("dealerMsg"), btn = $("dealerSaveBtn");
  const info = {
    name: $("dealerName").value.trim(),
    phone: $("dealerPhone").value.trim(),
    email: $("dealerEmail").value.trim(),
    website: $("dealerWebsite").value.trim(),
    logo: dealerLogo,
  };
  btn.disabled = true;
  msg.className = "menuMsg";
  msg.textContent = "Saving…";
  try {
    const r = await api("/api/dealer", info);
    setDealerLogo(r.logo || ""); // reflect what the server accepted
    msg.className = "menuMsg ok";
    const has = (info.name || info.phone || info.email || info.website || r.logo);
    msg.textContent = has
      ? (r.pushed ? `Saved. Sent to ${r.pushed} online remote${r.pushed === 1 ? "" : "s"}.` : "Saved. It'll appear on each remote when it's online.")
      : "Cleared. It won't show on remotes.";
    btn.textContent = has ? "Update" : "Save";
  } catch (err) {
    msg.className = "menuMsg error";
    msg.textContent = err.message;
  } finally {
    btn.disabled = false;
  }
};

// "Check for updates" (in the Options menu)
$("checkUpdateBtn").onclick = async () => {
  const btn = $("checkUpdateBtn"), msg = $("checkUpdateMsg");
  btn.disabled = true;
  btn.classList.add("spin");
  msg.className = "menuMsg";
  msg.textContent = "Checking…";
  try {
    const u = await checkUpdate(true);
    if (u && u.available) {
      msg.textContent = `Version ${u.available} is available`;
    } else {
      msg.className = "menuMsg ok";
      msg.textContent = `You're up to date (version ${u?.current || "?"})`;
    }
  } catch (e) {
    msg.className = "menuMsg error";
    msg.textContent = "Couldn't check for updates. Check your internet connection.";
  } finally {
    btn.disabled = false;
    btn.classList.remove("spin");
    clearTimeout(btn._t);
    btn._t = setTimeout(() => { msg.textContent = ""; }, 15000);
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
  ArrowLeft: 21, ArrowRight: 22,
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

  // Companion app: ask for the 6-digit PIN shown on the remote (first time only), in a popup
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
          if (pinDialogView === this) closePinDialog();
          this.realWidth = msg.width || 0;
          this.realHeight = msg.height || 0;
          if (this === views[0]) $("deviceName").textContent = msg.deviceName || "";
          this.showOverlay(msg.fileOnly ? "Screen sharing is off — you can still send a file." : "Waiting for video…");
          this.ready = true;
          if (this === views[0]) {
            $("sendFileBtn").hidden = !String(this.serial).startsWith("companion:");
            if (pendingSend) { pendingSend = false; setTimeout(() => pickAndSendFile(), 300); }
          }
        } else if (msg.type === "error") { if (pinDialogView === this) closePinDialog(); this.showOverlay(msg.text, true); }
        else if (msg.type === "needpin") this.askPin(msg.wrong);
        else if (msg.type === "file-ok") {
          this.notice.textContent = `Sent to the remote: ${msg.name}`;
          this.notice.hidden = false;
          clearTimeout(this._fileNoticeT);
          this._fileNoticeT = setTimeout(() => { this.notice.hidden = true; }, 3500);
        } else if (msg.type === "file-err") {
          this.notice.textContent = `The remote couldn't save ${msg.name || "the file"}.`;
          this.notice.hidden = false;
        }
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
    if (!isKey && this.decoder.decodeQueueSize > 3) {
      // Decoder is behind: skip to a fresh key frame instead of showing late video
      this.waitingForKey = true;
      const now = performance.now();
      if (!this.lastReset || now - this.lastReset > 500) { this.lastReset = now; this.send({ type: "reset" }); }
      return;
    }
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

  // For a second screen (keypad), its keys can sit to one side with black space on the other.
  // Find the non-black content box now and then, so we can center it in the display area.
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
    if (x1 < 0) return; // all black right now: keep the last offset
    const kx = srcW / pw, ky = srcH / ph;
    const cx0 = x0 * kx, cx1 = (x1 + 1) * kx, cy0 = y0 * ky, cy1 = (y1 + 1) * ky;
    // Shift so the content box's center lines up with the display center
    let ox = Math.round(srcW / 2 - (cx0 + cx1) / 2);
    let oy = Math.round(srcH / 2 - (cy0 + cy1) / 2);
    // Ignore tiny offsets (and leave full-screen content alone)
    if (Math.abs(ox) < 4) ox = 0;
    if (Math.abs(oy) < 4) oy = 0;
    this.offX = ox;
    this.offY = oy;
    this.box = { sw: srcW };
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
    this.updateCenter(src, srcW, srcH);
    const ox = this.offX || 0, oy = this.offY || 0;
    // If the content needs centering, draw it shifted on a black canvas of the same size
    let drawSrc = src;
    if (ox !== 0 || oy !== 0) {
      if (!this.centered) this.centered = document.createElement("canvas");
      if (this.centered.width !== srcW || this.centered.height !== srcH) { this.centered.width = srcW; this.centered.height = srcH; }
      const cc = this.centered.getContext("2d");
      cc.fillStyle = "#000";
      cc.fillRect(0, 0, srcW, srcH);
      cc.drawImage(src, ox, oy);
      drawSrc = this.centered;
    }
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
    ctx.drawImage(drawSrc, 0, 0, srcW, srcH);
    ctx.setTransform(1, 0, 0, 1, 0, 0);
  }

  // Mouse position -> position on the device's own screen (undoing rotate/flip and any centering shift)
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
    // Undo the centering shift so taps land on the real key
    x -= (this.offX || 0);
    y -= (this.offY || 0);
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
      // Up/Down arrows scroll the screen (one notch per press, hold to keep scrolling)
      if (e.key === "ArrowUp" || e.key === "ArrowDown") {
        const r = c.getBoundingClientRect();
        const ev = { clientX: r.left + r.width / 2, clientY: r.top + r.height / 2 };
        this.send({ type: "scroll", ...this.toDevice(ev), hscroll: 0, vscroll: e.key === "ArrowUp" ? 3 : -3 });
        e.preventDefault();
        return;
      }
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
let pendingSend = false;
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
  document.body.classList.add("liveView");
  // Show the update banner inside the live layout (between the top bar and the screens)
  $("mirror").insertBefore($("updateBar"), $("stage"));
  switchView(setupEl, mirrorEl, "forward");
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
  pendingSend = false;
  $("sendFileBtn").hidden = true;
  for (const v of views) v.close();
  views = [];
  $("screens").innerHTML = "";
  document.body.prepend($("updateBar"));
  switchView(mirrorEl, setupEl, "back", () => document.body.classList.remove("liveView"));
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
  e.target.value = "";
  if (file) sendFileToRemote(file);
});

// ----- Send a file to the remote (over the main screen's connection, via the local server) -----
let sending = false;
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

function pickAndSendFile() {
  const v = views[0];
  if (!v || !v.ws || v.ws.readyState !== WebSocket.OPEN) return;
  if (sending) return;
  if (!v.ready) { v.notice.textContent = "Connecting to the remote first…"; v.notice.hidden = false; return; }
  $("fileInput").click();
}

async function sendFileToRemote(file) {
  const v = views[0];
  if (!v || !v.ws || v.ws.readyState !== WebSocket.OPEN) return;
  if (sending) return;
  sending = true;
  const note = v.notice;
  const show = (t) => { note.textContent = t; note.hidden = false; };
  const CHUNK = 48 * 1024; // stay under the local WS 64 KiB payload cap
  try {
    show(`Sending ${file.name}… 0%`);
    v.send({ type: "file-begin", name: file.name, size: file.size, mime: file.type || "application/octet-stream" });
    const buf = new Uint8Array(await file.arrayBuffer());
    let off = 0;
    if (buf.length === 0) { v.send({ type: "file-end", name: file.name }); show(`Sent ${file.name}. Waiting for the remote…`); return; }
    while (off < buf.length) {
      while (v.ws.bufferedAmount > 4 * 1024 * 1024) {
        await sleep(15);
        if (!v.ws || v.ws.readyState !== WebSocket.OPEN) throw new Error("connection closed");
      }
      const end = Math.min(off + CHUNK, buf.length);
      v.ws.send(buf.subarray(off, end));
      off = end;
      show(`Sending ${file.name}… ${Math.round((off / buf.length) * 100)}%`);
    }
    v.send({ type: "file-end", name: file.name });
    show(`Sent ${file.name}. Waiting for the remote…`);
  } catch (e) {
    show(`Couldn't send ${file.name}: ${e.message}`);
    setTimeout(() => { note.hidden = true; }, 4000);
  } finally {
    sending = false;
  }
}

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
function closePinDialog() {
  $("pinDialog").hidden = true;
  pinDialogView = null;
}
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
  if (v) { v.showOverlay("Pairing…"); v.send({ type: "pin", pin }); }
};
$("pinDialogCancel").onclick = () => {
  closePinDialog();
  $("disconnectBtn").click();
};
document.addEventListener("keydown", (e) => {
  if (e.key === "Escape" && !$("pinDialog").hidden) $("pinDialogCancel").click();
});
