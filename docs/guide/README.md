# dao.sandbox guide

**dao.sandbox** is the browser IDE for [Datom.World](https://datom.world): write and run Clojure, PHP and Python in a tab, with a console, a file tree, sessions, leases and resource contracts. It is the **IDE layer only** — execution is delegated to [yin.box](https://github.com/cannotkenpute/yin-box) (Yin.VM), with a legacy CPython/Docker adapter for the Python the Yang frontend does not yet cover.

| Page | What it covers |
|---|---|
| [Using the IDE](using-the-ide.md) | The web UI: files, Run/Eval, console input, sessions, contracts, leases, share links, settings, the encrypted file vault, terminal, completions. |
| [Setting up a resource provider node](resource-provider-node.md) | Run `dao-sandbox-node` on a machine, publish its DaoLease contracts, and point the IDE at it (single provider or several). |
| [Contributing and pull requests](contributing-and-pull-requests.md) | Repo layout, local setup, tests, coding conventions, PR checklist and review flow. |

## The pieces

```
browser  ──►  dao.sandbox  (this repo: IDE, sessions, caps, leases, vault)
                  │
                  ├──►  yin.box / Yin.VM          program execution (clj, cljc, php, py)
                  ├──►  CPython + Docker adapter   legacy: full Python, Tkinter, Terminal
                  └──►  dao-sandbox-node           resource contracts (optional, one or more nodes)
```

- **IDE** — `~/Documents/projects/datomworld-sandbox` · <https://github.com/cannotkenpute/datomworld-sandbox>
- **Runtime** — [yin.box](https://github.com/cannotkenpute/yin-box) (Yin.VM, `python.box` image)
- **Provider node** — [dao-sandbox-node](https://github.com/cannotkenpute/dao-sandbox-node) (Node 18+, no dependencies)
- **Cloud IDE** — <https://cannotkenpute.datom.world/dao-sandbox-ide/>

## What a session is

Every tab is a **session**: a workspace of files, a token with capabilities (`sandbox/read`, `sandbox/eval`, `sandbox/write`, `sandbox/snapshot`, `sandbox/lease`), a resource contract, and a lease. Sessions live in the server's RAM; files can be sealed at rest in a per-session vault. Closing the server or letting the lease lapse discards the RAM state — keep your own copy of important work.

## Security model, in one paragraph

The server has **no account login, no TLS and no global quotas**, and it is for trusted development environments only — don't expose it to the public internet. A session token is a bearer credential; a share link is an attenuated token (a subset of your capabilities, optionally expiring). Files can be encrypted at rest with a key held only by the browser cookie, but the *node* decrypts them into RAM to run code, so this is at-rest protection, **not** end-to-end encryption.
