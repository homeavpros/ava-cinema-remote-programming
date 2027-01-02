// AVA remote relay (Cloudflare Worker + Durable Object)
//
// Each remote has a random "room". Inside a room:
//   - the companion app keeps one control connection open:   /ws?room=R&role=remote
//   - the desktop app opens one connection per stream:         /ws?room=R&role=viewer&conn=C
//     -> the relay tells the companion {"type":"open","conn":C}
//   - the companion opens the matching data connection:        /ws?room=R&role=data&conn=C
//   - from then on the relay passes bytes between viewer C and data C, unchanged.
//
// The relay never sees inside the stream's pairing: the companion app still asks
// the desktop for its PIN/token, exactly like on the home network.

const ROOM_RE = /^[a-f0-9]{32}$/;
const CONN_RE = /^[A-Za-z0-9]{8,40}$/;
const CODE_RE = /^[A-HJ-NP-Z2-9]{8}$/; // "add a remote" codes, e.g. K7QM2XPA
const CODE_TTL = 15 * 60 * 1000;
const SYNC_CODE_RE = /^([A-Za-z0-9!@#$%&*?+=_-]{8}|[A-Za-z0-9_-]{16,64})$/; // dealer "sync code" (8-char mixed; legacy 16-64 char still accepted)

const CORS = {
  "access-control-allow-origin": "*",
  "access-control-allow-methods": "GET, POST, OPTIONS",
  "access-control-allow-headers": "content-type",
  "access-control-max-age": "86400",
};

async function sha256hex(s) {
  const buf = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(s));
  return [...new Uint8Array(buf)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

// Dealer sync: one shared remote list per sync code, kept in its own Durable Object.
async function handleSync(request, env) {
  if (request.method === "OPTIONS") return new Response(null, { status: 204, headers: CORS });
  const json = (obj, status = 200) => new Response(JSON.stringify(obj), { status, headers: { "content-type": "application/json", ...CORS } });
  if (request.method !== "POST") return json({ error: "POST only" }, 405);
  let body = {};
  try { body = await request.json(); } catch { return json({ error: "bad json" }, 400); }
  const code = String(body.code || "");
  if (!SYNC_CODE_RE.test(code)) return json({ error: "bad code" }, 400);
  const id = "sync:" + (await sha256hex(code));
  const stub = env.ROOMS.get(env.ROOMS.idFromName(id));
  const res = await stub.fetch(new Request("https://do/sync", {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify({ remotes: body.remotes || {}, dealer: body.dealer || null }),
  }));
  const out = await res.text();
  return new Response(out, { status: res.status, headers: { "content-type": "application/json", ...CORS } });
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (url.pathname === "/") {
      return new Response("AVA remote relay is running.\n", { headers: { "content-type": "text/plain" } });
    }
    if (url.pathname === "/pair") {
      // Short-lived codes that point a new computer at a remote's room
      const dir = env.ROOMS.get(env.ROOMS.idFromName("directory"));
      return dir.fetch(request);
    }
    if (url.pathname === "/sync") {
      // Dealer sync: share one remote list across a dealer's apps, keyed by their sync code
      return handleSync(request, env);
    }
    if (url.pathname !== "/ws") return new Response("Not found", { status: 404 });
    if (request.headers.get("Upgrade") !== "websocket") return new Response("Expected WebSocket", { status: 426 });
    const room = url.searchParams.get("room") || "";
    const role = url.searchParams.get("role") || "";
    const conn = url.searchParams.get("conn") || "";
    if (!ROOM_RE.test(room) || !["remote", "viewer", "data"].includes(role)) return new Response("Bad request", { status: 400 });
    if (role !== "remote" && !CONN_RE.test(conn)) return new Response("Bad request", { status: 400 });
    const stub = env.ROOMS.get(env.ROOMS.idFromName(room));
    return stub.fetch(request);
  },
};

export class Room {
  constructor(state) {
    this.state = state;
    this.queues = new Map(); // conn -> messages from the viewer waiting for the data connection
    // Keep-alive pings from the companion are answered without waking the room up
    this.state.setWebSocketAutoResponse(new WebSocketRequestResponsePair("ping", "pong"));
  }

  // The companion's live control connection. Old ones can linger for a moment
  // after a reconnect, so pick the newest that is still open.
  remote() {
    const open = this.state.getWebSockets("remote").filter((ws) => ws.readyState === 1);
    return open.length ? open[open.length - 1] : null;
  }

  safeSend(ws, msg) {
    try { ws.send(msg); return true; } catch { return false; }
  }

  safeClose(ws, code, reason) {
    try { ws.close(code, reason); } catch {}
  }

  // "Add a remote" codes (only used in the room named "directory")
  async pair(request) {
    const url = new URL(request.url);
    if (request.method === "OPTIONS") {
      return new Response(null, { status: 204, headers: {
        "access-control-allow-origin": "*",
        "access-control-allow-methods": "GET, POST, OPTIONS",
        "access-control-allow-headers": "content-type",
        "access-control-max-age": "86400",
      } });
    }
    const json = (obj, status = 200) => new Response(JSON.stringify(obj), { status, headers: { "content-type": "application/json", "access-control-allow-origin": "*" } });
    if (request.method === "POST") {
      let body = {};
      try { body = await request.json(); } catch {}
      if (!CODE_RE.test(body.code || "") || !ROOM_RE.test(body.room || "")) return json({ error: "bad request" }, 400);
      await this.state.storage.put("code:" + body.code, { room: body.room, exp: Date.now() + CODE_TTL });
      return json({ ok: true, expiresInMinutes: CODE_TTL / 60000 });
    }
    // Slow down guessing: at most 20 wrong codes per address per 10 minutes
    const ip = request.headers.get("cf-connecting-ip") || "unknown";
    const now = Date.now();
    this.misses = (this.misses || new Map());
    const m = this.misses.get(ip) || { n: 0, since: now };
    if (now - m.since > 10 * 60 * 1000) { m.n = 0; m.since = now; }
    if (m.n >= 20) return json({ error: "too many tries, wait a few minutes" }, 429);
    const code = (url.searchParams.get("code") || "").toUpperCase();
    const v = CODE_RE.test(code) ? await this.state.storage.get("code:" + code) : null;
    if (!v || v.exp < now) {
      m.n++;
      this.misses.set(ip, m);
      if (v) await this.state.storage.delete("code:" + code);
      return json({ error: "code not found or expired" }, 404);
    }
    return json({ room: v.room });
  }

  // ---------- dealer sync (this DO is keyed by the dealer's hashed sync code) ----------
  async sync(request) {
    const now = Date.now();
    const PRUNE = 30 * 24 * 60 * 60 * 1000; // drop tombstones after 30 days
    let body = {};
    try { body = await request.json(); } catch {}
    const json = (obj, status = 200) => new Response(JSON.stringify(obj), { status, headers: { "content-type": "application/json" } });

    const str = (v, n) => (typeof v === "string" ? v.slice(0, n) : "");
    const num = (v) => (Number.isFinite(v) ? v : 0);
    const cleanRemote = (room, r) => ({
      room,
      id: str(r.id, 64),
      name: str(r.name, 80),
      displays: Array.isArray(r.displays)
        ? r.displays.slice(0, 8).map((d) => ({ id: num(d && d.id), width: num(d && d.width), height: num(d && d.height) }))
        : [],
      token: str(r.token, 200),
      reachable: r.reachable !== false,
      batteryTone: r.batteryTone !== false,
      updatedAt: num(r.updatedAt) || now,
      deleted: r.deleted === true,
    });

    let remotes = (await this.state.storage.get("remotes")) || {};
    const incoming = body.remotes && typeof body.remotes === "object" ? body.remotes : {};
    let n = Object.keys(remotes).length;
    for (const room of Object.keys(incoming)) {
      if (!ROOM_RE.test(room)) continue;
      const inc = incoming[room];
      if (!inc || typeof inc !== "object") continue;
      const cur = remotes[room];
      const incAt = num(inc.updatedAt) || now;
      if (cur && num(cur.updatedAt) > incAt) continue; // we already have a newer copy
      if (!cur && n >= 300) continue; // cap the list size
      if (!cur) n++;
      remotes[room] = cleanRemote(room, inc);
    }
    // Forget old tombstones
    for (const room of Object.keys(remotes)) {
      if (remotes[room].deleted && now - num(remotes[room].updatedAt) > PRUNE) delete remotes[room];
    }
    await this.state.storage.put("remotes", remotes);

    let dealer = (await this.state.storage.get("dealer")) || null;
    if (body.dealer && typeof body.dealer === "object") {
      const d = body.dealer;
      const incAt = num(d.updatedAt) || now;
      if (!dealer || num(dealer.updatedAt) <= incAt) {
        let logo = str(d.logo, 200000);
        if (logo.length > 120000) logo = ""; // keep the stored blob within Durable Object limits
        dealer = {
          name: str(d.name, 120), phone: str(d.phone, 60), email: str(d.email, 120),
          website: str(d.website, 200), logo, updatedAt: incAt,
        };
        await this.state.storage.put("dealer", dealer);
      }
    }
    return json({ ok: true, remotes, dealer, serverTime: now });
  }

  async fetch(request) {
    const url = new URL(request.url);
    if (url.pathname === "/sync") return this.sync(request);
    if (url.pathname === "/pair") return this.pair(request);
    const role = url.searchParams.get("role");
    const conn = url.searchParams.get("conn") || "";
    const pair = new WebSocketPair();
    const [client, server] = Object.values(pair);

    if (role === "remote") {
      // A newer companion connection replaces the old one
      for (const old of this.state.getWebSockets("remote")) this.safeClose(old, 4000, "replaced");
      this.state.acceptWebSocket(server, ["remote"]);
    } else if (role === "viewer") {
      const remote = this.remote();
      this.state.acceptWebSocket(server, ["viewer", "v:" + conn]);
      if (!remote || !this.safeSend(remote, JSON.stringify({ type: "open", conn }))) {
        this.safeClose(server, 4404, "remote offline");
      } else {
        this.queues.set(conn, []);
        // Give up if the companion doesn't answer
        setTimeout(() => {
          if (this.queues.has(conn) && !this.state.getWebSockets("d:" + conn).length) {
            this.queues.delete(conn);
            for (const v of this.state.getWebSockets("v:" + conn)) this.safeClose(v, 4408, "remote didn't answer");
          }
        }, 15000);
      }
    } else if (role === "data") {
      const viewer = this.state.getWebSockets("v:" + conn)[0];
      this.state.acceptWebSocket(server, ["data", "d:" + conn]);
      if (!viewer) {
        this.safeClose(server, 4404, "viewer gone");
      } else {
        for (const m of this.queues.get(conn) || []) this.safeSend(server, m);
        this.queues.delete(conn);
      }
    }
    return new Response(null, { status: 101, webSocket: client });
  }

  partner(ws) {
    let tags = [];
    try { tags = this.state.getTags(ws); } catch { return null; }
    const v = tags.find((t) => t.startsWith("v:"));
    const d = tags.find((t) => t.startsWith("d:"));
    if (v) return { conn: v.slice(2), other: this.state.getWebSockets("d:" + v.slice(2))[0] || null, isViewer: true };
    if (d) return { conn: d.slice(2), other: this.state.getWebSockets("v:" + d.slice(2))[0] || null, isViewer: false };
    return null;
  }

  async webSocketMessage(ws, message) {
    const p = this.partner(ws);
    if (!p) return; // control connection: nothing to do (pings are auto-answered)
    if (p.other) {
      if (!this.safeSend(p.other, message)) this.safeClose(ws, 1011, "partner gone");
    } else if (p.isViewer && this.queues.has(p.conn)) {
      const q = this.queues.get(p.conn);
      if (q.length < 256) q.push(message);
    }
  }

  async webSocketClose(ws, code) {
    const p = this.partner(ws);
    if (p) {
      this.queues.delete(p.conn);
      if (p.other) this.safeClose(p.other, 1000, "closed");
    }
    // 1005/1006 can't be sent back; answer with a normal close
    this.safeClose(ws, code >= 3000 && code < 5000 ? code : 1000, "closed");
  }

  async webSocketError(ws) {
    await this.webSocketClose(ws, 1011);
  }
}
