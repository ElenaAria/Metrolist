# Asteri relay

A small Cloudflare Worker that lets paired Device Connect devices reach each other when they are not on the same network. Each pair meets in a mailbox derived from its pair secret, and the relay forwards their frames. Device Connect still runs its own handshake, pair proofs and encryption end to end, so the relay only sees ciphertext and cannot pair new devices.

## Deploy

You need a free Cloudflare account and Node.js 20 or later.

```bash
cd relay
npm install
npx wrangler login
npx wrangler deploy
```

`wrangler deploy` prints the address, such as `https://asteri-relay.<your-subdomain>.workers.dev`. The free Workers plan includes the SQLite-backed Durable Object the relay uses.

## Use it in the app

Enter the address under **Settings → Integrations → Device Connect → Remote connection server** on every device, or build it in by adding this line to the untracked `local.properties`:

```properties
ASTERI_RELAY_URL=https://asteri-relay.<your-subdomain>.workers.dev
```

A value saved in the app overrides the built-in address. Pair devices once on the same network. After that, a paired device that is not reachable locally connects through the relay.

## Protocol

- `GET /v1/rendezvous/<mailbox>?side=a|b` upgrades to a WebSocket. `mailbox` is 64 lowercase hex characters; the device with the smaller ID uses side `a`.
- When both sides are connected, the relay sends `{"relay":"paired"}` to each and then forwards text frames between them.
- A new socket for a side replaces the old one and ends a running relay. When one side leaves, the relay closes the other with code 4001. Frames sent before pairing, binary frames and frames over 128 KiB close the socket with code 4002.
- `GET /health` returns `ok`.

## Test

```bash
npm test
```

The test starts the relay with `wrangler dev` and checks pairing, forwarding, replacement and isolation with simulated devices.
