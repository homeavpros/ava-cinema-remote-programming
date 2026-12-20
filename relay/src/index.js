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

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (url.pathname === "/") {
      return new Response("AVA remote relay is running.\n", { headers: { "content-type": "text/plain" } });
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

  async fetch(request) {
    const url = new URL(request.url);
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
