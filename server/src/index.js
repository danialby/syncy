import { LISTENER_HTML, QR_HTML, HOME_HTML } from "./pages.js";

const ROOM_RE = /^[a-z0-9]{6,32}$/;

function html(body) {
  return new Response(body, {
    headers: { "content-type": "text/html; charset=utf-8", "cache-control": "no-store" },
  });
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const ws = url.pathname.match(/^\/ws\/([a-z0-9]+)$/);
    if (ws) {
      if (!ROOM_RE.test(ws[1])) return new Response("bad room", { status: 400 });
      const stub = env.ROOM.get(env.ROOM.idFromName(ws[1]));
      return stub.fetch(request);
    }
    if (/^\/l\/[a-z0-9]+$/.test(url.pathname)) return html(LISTENER_HTML);
    if (/^\/qr\/[a-z0-9]+$/.test(url.pathname)) return html(QR_HTML);
    if (url.pathname === "/") return html(HOME_HTML);
    return new Response("not found", { status: 404 });
  },
};

// Clock-sync helper: answers {"type":"ping","c":clientMs} with the server time.
function replyPong(ws, text) {
  if (text.length > 100 || text.indexOf('"ping"') < 0) return false;
  try {
    const m = JSON.parse(text);
    if (m.type !== "ping") return false;
    ws.send(JSON.stringify({ type: "pong", c: m.c, s: Date.now() }));
    return true;
  } catch (_) {
    return false;
  }
}

/**
 * One Durable Object per room. The host (token-protected) sends a JSON config
 * text message followed by binary audio frames; every frame is relayed to all
 * listeners. Listeners are read-only: anything they send is ignored.
 */
export class Room {
  constructor(state) {
    this.state = state;
    this.listeners = new Set();
    this.host = null;
    this.config = null;
  }

  async fetch(request) {
    if (request.headers.get("Upgrade") !== "websocket") {
      return new Response("expected websocket", { status: 426 });
    }
    const url = new URL(request.url);
    const role = url.searchParams.get("role");

    if (role === "host") {
      const token = url.searchParams.get("token") || "";
      let saved = await this.state.storage.get("token");
      if (!saved) {
        if (token.length < 12) return new Response("bad token", { status: 400 });
        await this.state.storage.put("token", token);
        saved = token;
      }
      if (saved !== token) return new Response("forbidden", { status: 403 });
    } else if (role !== "listen") {
      return new Response("bad role", { status: 400 });
    }

    const pair = new WebSocketPair();
    const [client, server] = Object.values(pair);
    server.accept();

    if (role === "host") {
      if (this.host) {
        try { this.host.close(4000, "replaced"); } catch (_) {}
      }
      this.host = server;
      this.broadcast(JSON.stringify({ type: "live" }));
      server.addEventListener("message", (ev) => {
        if (typeof ev.data === "string") {
          if (replyPong(server, ev.data)) return;
          this.config = ev.data;
        }
        this.broadcast(ev.data);
      });
      const end = () => {
        if (this.host === server) {
          this.host = null;
          this.config = null;
          this.broadcast(JSON.stringify({ type: "ended" }));
        }
      };
      server.addEventListener("close", end);
      server.addEventListener("error", end);
    } else {
      this.listeners.add(server);
      server.send(JSON.stringify({ type: this.host ? "live" : "waiting" }));
      if (this.config) server.send(this.config);
      server.addEventListener("message", (ev) => {
        if (typeof ev.data === "string") replyPong(server, ev.data); // listeners may only ping
      });
      const rm = () => this.listeners.delete(server);
      server.addEventListener("close", rm);
      server.addEventListener("error", rm);
    }

    return new Response(null, { status: 101, webSocket: client });
  }

  broadcast(data) {
    for (const ws of this.listeners) {
      try { ws.send(data); } catch (_) { this.listeners.delete(ws); }
    }
  }
}
