# Using the IDE

Open the IDE at <https://cannotkenpute.datom.world/dao-sandbox-ide/> (the public demo, proxied through the portfolio) or run it locally:

```sh
# from the datomworld-sandbox checkout
clojure -M:web 8193        # loopback only → http://127.0.0.1:8193
```

The page **creates a session on first load** and remembers its credentials in browser storage. Check `GET /api/health` (`{"status":"ok","ok":true,"service":"dao-sandbox"}`) if the page does not load.

## The screen

- **Top bar** — `New session`, the session name, the run button (`Run`, **Ctrl/Cmd+Enter**), `Snapshot`, `Share`, `Resource providers`, `Settings`.
- **Sidebar** — the file tree (`New file`, rename, delete), the `lease` badge (`lease 7m` or `lease ∞`; click to renew), the `sandbox` badge showing the session's runtime (`yin.vm`, `cpython`). The **outline** of the active file sits below the file list.
- **Editor** — a tab per file. The file menu creates `.clj`, `.cljc`, `.php` or `.py` files. Pause while typing for inline completions: **Tab** accepts, **Esc** dismisses, **Ctrl+Space** asks.
- **Console** — output of Run/Eval, plus a REPL input for `eval` and the input line for a program blocked on `input()` / `stdin`. Type a reply and press **Enter**. The **Terminal** tab (Ctrl+`) is a real shell, CPython/Docker sessions only.
- **Status bar** — completion provider, output budget, save state.

## Running a program

Pick or create `main.<ext>` and press **Run** (it sends the file's source to `POST /api/sessions/:id/run`), or select text and **Eval** (`POST .../eval` with the code).

- A run that **executed and failed** is still HTTP 200 — the JSON body says `"status":"error"` with the message. Both the console and the API report it that way.
- Each Run starts a fresh interpreter. Files you wrote in the editor are copied in first; files a program creates (e.g. `open("out.txt","w")`) persist in the workspace between runs but do not automatically appear in the editor.
- **Stop** cancels a running/waiting program.

### Languages and the Yin.VM subset

Default sessions run on **Yin.VM** (`sandbox.mode = "yin.vm"`). `dao.sandbox.languages` picks a frontend from the file extension:

| Extension | Frontend |
|---|---|
| `.clj` / `.cljc` | Yang Clojure (EDN forms; no reader eval, no host macros) |
| `.php` | Yang PHP (`<?php` … `?>`) |
| `.py` | Yang Python — `def`, `if/elif/else`, assignments, arithmetic, `print`, `math`, `tkinter` shim |

Anything else fails with `No Yin.VM frontend for <path>. Available: clj, cljc, php, py`. Python imports are limited to the modules the shim provides (`math`, `tkinter`); `import os` fails with `No Yin.VM module named 'os'`.

The Python subset is deliberately small: no `for`, no `while`, no list/tuple literals or comprehensions, only one-line `def`s. When Yin.VM rejects a program for one of those reasons (`Unsupported Python feature: …`) the **session falls back to CPython** for that run and remembers it: the response carries `"runtime":"cpython"`, the session records `mode: cpython`, and later runs skip Yin. A normal error (a `NameError`, a timeout) does *not* trigger the fallback.

When a run hits a **resource limit** (turn timeout, 64 KiB output cap, OOM, dead worker) the server retries it once on the next-larger contract on the same node, started temporarily for that one eval and stopped immediately. The response says `"escalated": {"temporary": true, "from": "...", "to": "..."}` — nothing on the session points at the bigger instance.

## Sessions, contracts and leases

**New session** opens the session dialog: contract cards rendered from `/api/contracts` (one card per tier per provider, e.g. `mercury/nano … mercury/max`, `wabbit/nano … wabbit/max`). The card carries the DaoLease address, CPU/disk/RAM/turn terms and the offer expiry. Pick one — the session inherits those terms. `Advanced` lets you set numbers by hand; they are clamped to the contract ranges. The developer **master key** field (under `Advanced` → master key) unlocks unlimited tenure if the server was started with a master key configured.

- A contract is a **time-bound advertisement, not a reservation**: the provider re-derives the offer from the host on each request, and an expired contract answers `410` (pick again).
- A session holds a **lease** (`state`, `remainingMs`, `windowMs`). The lease badge polls; once less than half the window remains it auto-renews silently; saves also renew. A rejected renew is ignored, and the server's sweeper reclaims lapsed sessions. The default window is 10 minutes, the ceiling 24 hours.
- `Share` creates a capability link: pass `caps` (a subset of your own) and an optional `ttlSeconds`. Anyone with the link can do what its caps allow — treat links as credentials.
- `Snapshot` stores a replay manifest hash of function definitions; `Restore` can replace current editor files. **Snapshots are not backups** of arbitrary state or the full file tree.

## Settings, files at rest, purge

**Settings** has the completion provider config (Ollama by default — the base model `qwen2.5-coder:0.5b-base` served from `127.0.0.1:11434`; also OpenAI-compatible and Anthropic, with the API key kept in server memory and never echoed), and **Your data**:

- **Reveal key** — shows the AES-GCM key this browser holds for sealing your files. It lives **only** in the `sbx_key` cookie, is sent as `X-Sandbox-Key` on file reads/writes, and the server stores `{v:1,alg:"A256GCM",iv,ct}` under `~/.dao-sandbox-vault/<session-id>/`. Clearing cookies loses the key; a file sealed with a key you no longer have answers `403 wrong key`.
- **Purge files** — two-step arm, then deletes the session's vault directory and the in-RAM copies.
- Plain-HTTP LAN origins (`http://<lan-ip>:8193`) are insecure contexts: `crypto.subtle` is undefined there, but the key only needs `crypto.getRandomValues`; sealing is server-side, so it works.
- The first-run notice explains all of this once (stored behind `localStorage.sbx_notice_seen`).

**Autosave**: an edit schedules a save 800 ms later, **Ctrl/Cmd+S** saves immediately (`Saved <path>`), and a 5-second autosave saves every dirty file.

## Resource providers modal

`Resource providers` in the top bar lists each node the IDE knows about — node id, host, version, a capacity grid (cores, RAM, free disk, load, uptime) and that node's contract cards with address and expiry — polling every 5 s while open. If no provider is configured, the IDE shows its built-in contract list (`source: "default"`); with a node configured it shows the live catalogue (`source: "provider"`). See [Setting up a resource provider node](Setting-up-a-resource-provider-node).

## REST API quick reference

Every protected request carries `Authorization: Bearer <token>`. Bodies are JSON.

| Method | Path | Does |
|---|---|---|
| GET | `/api/health` | liveness |
| GET | `/api/contracts` · `/api/providers` | contract catalogue / provider list (`source: "provider"` or `"default"`) |
| POST | `/api/sessions` | `{name, contract?, cpuCores?, storageMb?}` → `{id, name, token}` |
| GET | `/api/sessions/:id` | session summary (`sandbox.mode`, `lease`, `contract`, …) |
| PUT/GET/DELETE | `/api/sessions/:id/files/:path` | write `{source}` / read / delete |
| POST | `/api/sessions/:id/files/:path/rename` | `{to}` (409 on conflict) |
| POST | `/api/sessions/:id/run` | `{path}` — run a file |
| POST | `/api/sessions/:id/eval` | `{code, path?}` — run source |
| POST | `/api/sessions/:id/renew` | renew the lease |
| POST | `/api/sessions/:id/share` | `{caps, ttlSeconds}` → `{token, caps}` |
| POST | `/api/sessions/:id/snapshot` | `{hash, size}` |
| POST | `/api/sessions/:id/purge` | purge the session vault + in-RAM files |
| DELETE | `/api/sessions/:id` | close the session |

The full table, with request/response shapes and capability requirements, is in the repository README (`README.md`) and `docs/WEB.md`.
