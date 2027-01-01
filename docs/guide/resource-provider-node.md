# Setting up a resource provider node

A **resource provider node** is a small Node.js service (`dao-sandbox-node`) that advertises what its machine can offer — CPU cores, RAM, free disk, turn timeout — as time-bound **DaoLease resource contracts**. The IDE shows those cards in the *New session* dialog and in the *Resource providers* modal; a session created from a contract inherits its terms.

> Repository: <https://github.com/cannotkenpute/dao-sandbox-node> · forked from `datom-maps-node`; the maps sync code is still in the tree, the sandbox provider is what the repo is for.

## 1. Requirements

- **Node.js 18+** (uses built-in `fetch`; no npm dependencies, no build step)
- A machine whose CPU/RAM/disk you are willing to advertise
- Optional: outbound network for the DHT/peer sync features; not needed for the contract API

## 2. Get the code and look at the offers

```sh
git clone https://github.com/cannotkenpute/dao-sandbox-node.git
cd dao-sandbox-node

# nothing to configure — the offers come from the host itself
node datom-maps-node.mjs contracts
node datom-maps-node.mjs contracts --json
node datom-maps-node.mjs providers --json
```

What you get is a catalogue of five tiers — `nano`, `small`, `medium`, `large`, `max` — each a plain data contract:

```json
{
  "id": "medium", "name": "Medium",
  "address": "lease:ccd18b44fc183bebe21d9185",
  "issuedAt": 1798745000000, "expiresAt": 1798746800000, "expiresInMs": 1800000,
  "cpuCores": 2, "storageMb": 256, "memoryMb": 4480, "timeoutMs": 5000
}
```

- **`address`** is `lease:` + `sha256(canonical terms)[:24]` — re-issuing the same offer gives the same address.
- **`expiresAt`** is epoch ms. After it the node answers **410** and the IDE asks the user to re-pick: a contract is an advertisement, never a reservation.
- **Numbers are host-derived**: `cpuCores` from `os.cpus()`, `memoryMb` as a share of `os.totalmem()`, `storageMb` from free disk (`df -Pk`), `timeoutMs` per tier. Nothing is stored — the node re-derives the offer on every request.

## 3. Run the provider HTTP server

The provider routes live on the node's **peer endpoint**, so enable the peer listener and pick a port:

```sh
node datom-maps-node.mjs configure --peer-enabled --peer-host 0.0.0.0 --peer-port 8790
node datom-maps-node.mjs start          # daemon; the listener comes up ~10–14 s after start
```

Check it:

```sh
ss -ltn | grep 8790
curl -s http://127.0.0.1:8790/api/sandbox/providers | jq '.providers[0].node_id, .providers[0].label'
curl -s http://127.0.0.1:8790/api/sandbox/contracts | jq '.contracts[].id'
```

### Routes the node serves

| Route | Response |
|---|---|
| `GET /api/sandbox/contracts` | `{status, address, generatedAt, contracts:[…]}` — the catalogue |
| `GET /api/sandbox/contracts/<id>` | `{status, contract}` · 404 unknown · 410 expired |
| `GET /api/sandbox/providers` | `{status, providers:[providerInfo]}` — this node + live capacity |
| `GET /api/sandbox/providers/<id>` | `{status, provider}` · 404 unknown |
| `GET /health` | `{ok:true, node_id, version, head, segments}` |

`providerInfo` adds `node_id` (`n1_` + hash of hostname+platform), `label`, `version`, `host` and `capacity` (`cpuCores`, `memoryMb`, `diskFreeMb`, `loadAvg`, `uptimeSec`, `platform`, `contractCount`).

### Listening beyond loopback

`--peer-host 0.0.0.0` (or a specific address) and allow the port in the firewall for the intended subnet only — e.g. on a tailnet, or on Wi-Fi for `192.168.1.0/24`. **There is no auth on the catalogue.** It is an advertisement, so never expose it to the public internet.

The node's config lives in `~/.datom/config.json` (`label`, `peer_enabled`, `peer_host`, `peer_port`, `hub`, `dht_*`, …); `configure` edits it, `status` prints it. Keep a node's `label` short — it becomes the contract-id prefix in the IDE (`mercury/medium`, `wabbit/small`).

## 4. Wire the IDE to the node

In the dao.sandbox checkout, start the IDE with the provider URL(s):

```sh
DAO_SANDBOX_PROVIDER=http://192.168.1.20:8790 clojure -M:web 8193
```

- `GET /api/contracts` on the IDE now proxies the node's catalogue (`source: "provider"`); without the env it falls back to a built-in list (`source: "default"`).
- `GET /api/providers` proxies `providerInfo`, so the IDE's **Resource providers** button shows the node, its capacity and its contracts.
- Creating a session with `{"name": "demo", "contract": "medium"}` makes it inherit the contract's cores, disk, memory, timeout and lease window. Unknown id → `400 unknown contract`; expired → `410 contract expired`.

### Several nodes

`DAO_SANDBOX_PROVIDER` takes a **comma- or space-separated list**:

```sh
DAO_SANDBOX_PROVIDER="http://127.0.0.1:8795,http://100.127.14.47:8790" clojure -M:web 8193
```

With more than one provider the catalogues merge and every contract id is prefixed with the node's label (`mercury/nano`, `wabbit/nano`, …). The IDE reads the label from the node's `/api/sandbox/providers`, not from the contracts body. `find-contract` matches the prefixed id, so a session created with `contract: "wabbit/small"` works as-is; with a single provider, the bare ids are used (`small`).

## 5. Keep the node running (systemd user unit)

```ini
# ~/.config/systemd/user/dao-sandbox-node.service
[Unit]
Description=dao-sandbox-node (resource provider)
After=network-online.target

[Service]
Type=simple
WorkingDirectory=%h/dao-sandbox-node
ExecStart=%h/.nvm/versions/node/v22.20.0/bin/node datom-maps-node.mjs --daemon
Restart=on-failure
RestartSec=5

[Install]
WantedBy=default.target
```

```sh
systemctl --user daemon-reload
systemctl --user enable --now dao-sandbox-node.service
loginctl enable-linger "$USER"     # so it starts at boot without a login
systemctl --user status dao-sandbox-node
```

(`--daemon` is the same loop `start` spawns; it writes its pid to `~/.datom/node.pid` and logs to `~/.datom/node.log`.)

## 6. Test and troubleshoot

```sh
node --test test/contracts.test.mjs    # contracts + provider routes + CLI
npm test                               # the whole node suite
```

- **The listener is not up after `start`** — wait 10–14 s and `ss -ltn | grep 8790` again; the peer listener starts after the hub attempt. `--peer-enabled` must be set, otherwise no route is served.
- **`Require stack:` / `@noble/hashes` error in `dht.mjs`** — the node needs `vendor/node_modules/@noble/hashes`. A tarball or copy that excluded `node_modules` loses it; `npm install` in the node directory.
- **"hub not reachable"** — harmless for the provider API; the node keeps retrying the hub in the background.
- **The IDE shows the built-in contracts, not the node's** — `DAO_SANDBOX_PROVIDER` is not set on the IDE process, or the node's port is not reachable from it (`curl <url>/api/sandbox/providers` from the IDE host).
- **A contract answers 410** — it expired between fetch and create; reload the dialog and pick a fresh card.

## Where the contract data goes

Contracts are **data only**: no counter, no reservation, no storage. The node re-derives them on every `GET`, the IDE passes the chosen terms to the session, and the session records `contract`, `contractAddress` and `contractExpiresAt`. See the repository docs `docs/DAOLEASE-v0.2.md` for the contract/lease vocabulary.
