// Vplus Browser relay.
//   Phone:  GET  /phone   (WebSocket, Authorization: Bearer <token>)  - first phone pairs (token hash stored)
//   Claude: POST /cmd     {action, ...}  -> forwarded to the phone, waits for its reply
//           GET  /status
// The token itself is never stored, only its SHA-256.
import { DurableObject } from "cloudflare:workers";

const json = (obj, status = 200) =>
  new Response(JSON.stringify(obj), { status, headers: { "content-type": "application/json" } });

async function sha256(text) {
  const d = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text));
  return [...new Uint8Array(d)].map(b => b.toString(16).padStart(2, "0")).join("");
}

function bearer(req) {
  const h = req.headers.get("authorization") || "";
  const m = h.match(/^Bearer\s+(.+)$/i);
  return m ? m[1].trim() : "";
}

export class Hub extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
    this.pending = new Map();
    this.ctx.setWebSocketAutoResponse(new WebSocketRequestResponsePair("ping", "pong"));
  }

  async pairing() {
    const epoch = String(this.env.PAIRING_EPOCH || "1");
    let p = await this.ctx.storage.get("pair");
    if (p && p.epoch !== epoch) {
      await this.ctx.storage.delete("pair");
      p = null;
    }
    return { p, epoch };
  }

  async fetch(req) {
    const url = new URL(req.url);
    const token = bearer(req);
    if (token.length < 20) return json({ error: "missing or short bearer token" }, 401);
    const hash = await sha256(token);
    let { p, epoch } = await this.pairing();

    if (url.pathname === "/phone") {
      if (req.headers.get("upgrade") !== "websocket") return json({ error: "expected websocket" }, 426);
      if (!p) {
        p = { hash, epoch, at: new Date().toISOString() };
        await this.ctx.storage.put("pair", p);
      } else if (p.hash !== hash) {
        return json({ error: "this relay is paired with another token" }, 403);
      }
      for (const old of this.ctx.getWebSockets()) {
        try { old.close(4000, "replaced by a new connection"); } catch (_) {}
      }
      const [client, server] = Object.values(new WebSocketPair());
      this.ctx.acceptWebSocket(server);
      return new Response(null, { status: 101, webSocket: client });
    }

    if (!p) return json({ error: "not paired yet: open Vplus Browser on the phone first" }, 409);
    if (p.hash !== hash) return json({ error: "wrong token" }, 403);

    // Only an open socket counts; a socket that died without a clean close can linger in the list.
    const phone = this.ctx.getWebSockets().find(ws => ws.readyState === 1);
    if (url.pathname === "/status") {
      return json({ paired: true, pairedAt: p.at, phoneConnected: !!phone });
    }

    if (url.pathname === "/cmd" && req.method === "POST") {
      if (!phone) return json({ ok: false, error: "phone not connected: open Vplus Browser and keep it on screen" }, 409);
      let body;
      try { body = await req.json(); } catch (_) { return json({ error: "bad json" }, 400); }
      const id = crypto.randomUUID();
      const waitMs = Math.min(Math.max(Number(body.timeout) || 60, 5), 170) * 1000;
      delete body.timeout;
      const reply = new Promise(resolve => {
        const timer = setTimeout(() => {
          this.pending.delete(id);
          resolve({ ok: false, error: "timeout: the phone did not answer in time" });
        }, waitMs);
        this.pending.set(id, d => { clearTimeout(timer); resolve(d); });
      });
      try {
        phone.send(JSON.stringify({ ...body, id }));
      } catch (e) {
        this.pending.delete(id);
        try { phone.close(1011, "send failed"); } catch (_) {}
        return json({ ok: false, error: "phone connection dropped: reopen Vplus Browser" }, 409);
      }
      const d = await reply;
      delete d.id;
      return json(d);
    }
    return json({ error: "not found" }, 404);
  }

  async webSocketMessage(ws, message) {
    let d;
    try { d = JSON.parse(message); } catch (_) { return; }
    const done = this.pending.get(d.id);
    if (done) { this.pending.delete(d.id); done(d); }
  }

  async webSocketClose(ws, code, reason) {
    try { ws.close(code, reason); } catch (_) {}
  }
}

export default {
  async fetch(req, env) {
    const url = new URL(req.url);
    if (url.pathname === "/") return new Response("Vplus Browser relay\n");
    try {
      const stub = env.HUB.get(env.HUB.idFromName("main"));
      return await stub.fetch(req);
    } catch (e) {
      return json({ ok: false, error: "relay error: " + String((e && e.message) || e) }, 500);
    }
  },
};
