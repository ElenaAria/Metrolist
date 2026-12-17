/**
 * Asteri Device Connect relay.
 *
 * Two paired devices meet in a mailbox derived from their pair secret and the relay
 * forwards their text frames. Device Connect frames are already authenticated and
 * encrypted end to end, so the relay only sees ciphertext and never takes part in pairing.
 */

export interface Env {
  RENDEZVOUS: DurableObjectNamespace;
}

type Side = "a" | "b";

interface Attachment {
  side: Side;
  paired: boolean;
}

const MAILBOX_PATH = /^\/v1\/rendezvous\/([0-9a-f]{64})$/;
const PAIRED_FRAME = '{"relay":"paired"}';
// Device Connect caps frames at 64 KiB; leave headroom without accepting arbitrary payloads.
const MAX_FRAME_CHARS = 128 * 1024;

const CLOSE_REPLACED = 4000;
const CLOSE_PEER_LEFT = 4001;
const CLOSE_PROTOCOL = 4002;

export default {
  async fetch(request: Request, env: Env): Promise<Response> {
    const url = new URL(request.url);
    if (url.pathname === "/health") return new Response("ok");
    const match = MAILBOX_PATH.exec(url.pathname);
    if (!match) return new Response("not found", { status: 404 });
    const side = url.searchParams.get("side");
    if (side !== "a" && side !== "b") return new Response("invalid side", { status: 400 });
    if (request.headers.get("Upgrade")?.toLowerCase() !== "websocket") {
      return new Response("expected websocket", { status: 426 });
    }
    const stub = env.RENDEZVOUS.get(env.RENDEZVOUS.idFromName(match[1]));
    return stub.fetch(request);
  },
};

export class Rendezvous implements DurableObject {
  constructor(private readonly state: DurableObjectState) {}

  async fetch(request: Request): Promise<Response> {
    const side = new URL(request.url).searchParams.get("side") as Side;
    const other: Side = side === "a" ? "b" : "a";

    // A reconnecting device replaces its previous socket, and a new arrival ends a running relay
    // so both devices start a fresh Device Connect handshake.
    for (const socket of this.openSockets()) {
      const attachment = attachmentOf(socket);
      if (attachment?.side === side || attachment?.paired) closeQuietly(socket, CLOSE_REPLACED, "replaced");
    }

    const pair = new WebSocketPair();
    const [client, server] = Object.values(pair);
    this.state.acceptWebSocket(server, [side]);
    server.serializeAttachment({ side, paired: false } satisfies Attachment);

    const waiting = this.openSockets(other).find((socket) => attachmentOf(socket)?.paired === false);
    if (waiting) {
      for (const socket of [waiting, server]) {
        const attachment = attachmentOf(socket);
        if (attachment) socket.serializeAttachment({ ...attachment, paired: true } satisfies Attachment);
        socket.send(PAIRED_FRAME);
      }
    }
    return new Response(null, { status: 101, webSocket: client });
  }

  async webSocketMessage(socket: WebSocket, message: string | ArrayBuffer): Promise<void> {
    const attachment = attachmentOf(socket);
    if (!attachment?.paired || typeof message !== "string" || message.length > MAX_FRAME_CHARS) {
      this.endRelay(socket, CLOSE_PROTOCOL, "protocol");
      return;
    }
    const peer = this.openSockets(attachment.side === "a" ? "b" : "a").find((it) => attachmentOf(it)?.paired);
    if (!peer) {
      closeQuietly(socket, CLOSE_PEER_LEFT, "peer left");
      return;
    }
    peer.send(message);
  }

  async webSocketClose(socket: WebSocket): Promise<void> {
    this.endRelay(socket, CLOSE_PEER_LEFT, "peer left");
  }

  async webSocketError(socket: WebSocket): Promise<void> {
    this.endRelay(socket, CLOSE_PEER_LEFT, "peer left");
  }

  private endRelay(socket: WebSocket, code: number, reason: string): void {
    const attachment = attachmentOf(socket);
    closeQuietly(socket, code, reason);
    if (!attachment?.paired) return;
    const otherSide: Side = attachment.side === "a" ? "b" : "a";
    for (const peer of this.openSockets(otherSide)) {
      if (attachmentOf(peer)?.paired) closeQuietly(peer, CLOSE_PEER_LEFT, "peer left");
    }
  }

  private openSockets(side?: Side): WebSocket[] {
    const sockets = side === undefined ? this.state.getWebSockets() : this.state.getWebSockets(side);
    return sockets.filter((socket) => socket.readyState === WebSocket.OPEN);
  }
}

function attachmentOf(socket: WebSocket): Attachment | null {
  return socket.deserializeAttachment() as Attachment | null;
}

function closeQuietly(socket: WebSocket, code: number, reason: string): void {
  try {
    socket.close(code, reason);
  } catch {
    // Already closing.
  }
}
