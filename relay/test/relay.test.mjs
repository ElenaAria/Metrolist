// Runs the relay with `wrangler dev` and checks the rendezvous rules with two simulated devices.
import { spawn } from "node:child_process";
import assert from "node:assert/strict";
import { randomBytes } from "node:crypto";

const PORT = 8799;
const BASE = `ws://127.0.0.1:${PORT}`;
const PAIRED = '{"relay":"paired"}';

const mailbox = () => randomBytes(32).toString("hex");

function open(box, side) {
  const socket = new WebSocket(`${BASE}/v1/rendezvous/${box}?side=${side}`);
  const messages = [];
  const waiters = [];
  socket.closed = new Promise((resolve) => socket.addEventListener("close", (event) => resolve(event.code)));
  socket.addEventListener("message", (event) => {
    const waiter = waiters.shift();
    if (waiter) waiter(event.data);
    else messages.push(event.data);
  });
  socket.next = () =>
    messages.length > 0 ? Promise.resolve(messages.shift()) : new Promise((resolve) => waiters.push(resolve));
  return new Promise((resolve, reject) => {
    socket.addEventListener("open", () => resolve(socket), { once: true });
    socket.addEventListener("error", reject, { once: true });
  });
}

// Local `wrangler dev` can hold the TCP connection after a server close, so the client only reaches CLOSING.
const closedByServer = (socket) =>
  new Promise((resolve) => {
    const poll = setInterval(() => {
      if (socket.readyState >= WebSocket.CLOSING) {
        clearInterval(poll);
        resolve(true);
      }
    }, 50);
  });

const timeout = (promise, ms, label) =>
  Promise.race([promise, new Promise((_, reject) => setTimeout(() => reject(new Error(`timeout: ${label}`)), ms))]);

async function waitForServer() {
  for (let attempt = 0; attempt < 120; attempt++) {
    try {
      const response = await fetch(`http://127.0.0.1:${PORT}/health`);
      if (response.ok) return;
    } catch {}
    await new Promise((resolve) => setTimeout(resolve, 500));
  }
  throw new Error("relay did not start");
}

const tests = {
  async "pairs both sides and forwards frames both ways"() {
    const box = mailbox();
    const a = await open(box, "a");
    const b = await open(box, "b");
    assert.equal(await timeout(a.next(), 3000, "a paired"), PAIRED);
    assert.equal(await timeout(b.next(), 3000, "b paired"), PAIRED);
    a.send("from a");
    assert.equal(await timeout(b.next(), 3000, "b receives"), "from a");
    b.send("from b");
    assert.equal(await timeout(a.next(), 3000, "a receives"), "from b");
    a.close();
    assert.equal(await timeout(b.closed, 3000, "b closed"), 4001);
  },

  async "keeps a lone device waiting without pairing"() {
    const a = await open(mailbox(), "a");
    const outcome = await Promise.race([a.next(), new Promise((resolve) => setTimeout(() => resolve("waiting"), 1000))]);
    assert.equal(outcome, "waiting");
    a.close();
  },

  async "rejects frames sent before pairing"() {
    const a = await open(mailbox(), "a");
    a.send("too early");
    assert.equal(await timeout(a.closed, 3000, "early sender closed"), 4002);
  },

  async "replaces a reconnecting side and pairs the new socket"() {
    const box = mailbox();
    const first = await open(box, "a");
    const second = await open(box, "a");
    assert.equal(await timeout(closedByServer(first), 3000, "first replaced"), true);
    const b = await open(box, "b");
    assert.equal(await timeout(second.next(), 3000, "second paired"), PAIRED);
    assert.equal(await timeout(b.next(), 3000, "b paired"), PAIRED);
    second.close();
    b.close();
  },

  async "keeps mailboxes apart"() {
    const a = await open(mailbox(), "a");
    const b = await open(mailbox(), "b");
    const outcome = await Promise.race([a.next(), new Promise((resolve) => setTimeout(() => resolve("waiting"), 1000))]);
    assert.equal(outcome, "waiting");
    a.close();
    b.close();
  },

  async "refuses invalid mailboxes and sides"() {
    assert.equal((await fetch(`http://127.0.0.1:${PORT}/v1/rendezvous/abc?side=a`)).status, 404);
    assert.equal((await fetch(`http://127.0.0.1:${PORT}/v1/rendezvous/${mailbox()}?side=c`)).status, 400);
    assert.equal((await fetch(`http://127.0.0.1:${PORT}/v1/rendezvous/${mailbox()}?side=a`)).status, 426);
  },
};

const server = spawn("npx", ["wrangler", "dev", "--port", String(PORT), "--ip", "127.0.0.1"], {
  cwd: new URL("..", import.meta.url),
  stdio: ["ignore", "pipe", "pipe"],
  detached: true,
});
let output = "";
server.stdout.on("data", (chunk) => (output += chunk));
server.stderr.on("data", (chunk) => (output += chunk));

let failed = 0;
try {
  await waitForServer();
  for (const [name, run] of Object.entries(tests)) {
    try {
      await run();
      console.log(`ok - ${name}`);
    } catch (error) {
      failed++;
      console.log(`not ok - ${name}: ${error.message}`);
    }
  }
} catch (error) {
  failed++;
  console.log(`relay failed to start: ${error.message}\n${output}`);
} finally {
  process.kill(-server.pid);
}
process.exit(failed === 0 ? 0 : 1);
