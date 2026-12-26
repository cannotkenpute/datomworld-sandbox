# Architecture — dao.sandbox is the IDE; yin.box is the runtime

This document states the division of responsibility between
[datomworld-sandbox](https://github.com/cannotkenpute/datomworld-sandbox) (this repository) and
[yin.box](https://github.com/cannotkenpute/yin-box). It is the source of truth for the
transitional framing that governs everything else in this tree.

## The split

```
                    ┌─────────────────────────────────────────────┐
                    │  dao.sandbox  —  the IDE                     │
                    │                                              │
                    │  browser editor  ·  sessions  ·  capabilities │
                    │  leases  ·  facts  ·  replays  ·  share links │
                    └──────────────────────┬──────────────────────┘
                                           │ delegates execution
                                           ▼
                    ┌─────────────────────────────────────────────┐
                    │  yin.box  —  the runtime                     │
                    │                                              │
                    │  manifest  ·  yin.box/run  ·  confinement     │
                    │  resource contracts  ·  continuations        │
                    │  ┌───────────┐ ┌──────────┐ ┌────────────┐   │
                    │  │ Yin       │ │ Python   │ │ <any       │   │
                    │  │ frontend  │ │ frontend │ │  language> │   │
                    │  └───────────┘ └──────────┘ └────────────┘   │
                    └──────────────────────┬──────────────────────┘
                                           │
                                DaoLease · Shibi · DaoStream · DaoJing
                                           │
                                Datom.World infrastructure (datom node)
```

**dao.sandbox is only the IDE.** It owns the browser surface and the session-facing
orchestration: creating and editing files, sending a request to execute a program, showing
stdout and results, managing capabilities, leases and replay manifests. It does **not** execute
user programs itself.

**yin.box is the runtime.** It owns execution: interpreting a manifest, running a program on a
language runtime, enforcing resource contracts, and returning output. A runtime is a language
frontend over the Yin.VM semantic engine — Yin and Python today, and any language whose
semantics the project implements (spec yin.box §38: JavaScript, Lua, a restricted Clojure
subset, Rust as long-term goals).

## What "runs yin.box runtimes of any language you want" means

A box's manifest names a `:runtime.frontend` (e.g. `:yang.python`). The IDE is language-agnostic:
it edits text files and sends `run`/`eval` requests. Which language executes the program is a
property of the runtime the box is wired to, not of the IDE. Adding a language means adding a
yin.box frontend — the IDE does not change.

## Current state — yin.box is linked directly; Docker is legacy

yin.box is now a direct dependency (`yinbox/yinbox` in `deps.edn`) and the IDE exposes a
Docker-independent execution path through [`dao.sandbox.yinbox`](../src/dao/sandbox/yinbox.clj):

- `python.box` (yin-box `resources/runtimes/python3/python.box`) is the `python3:core` image —
  a `.box` manifest compiled by `:yang.python` and executed by Yin.VM.
- `GET /api/yinbox` returns the runtime identity: engine `yin.vm`, semantic-abi
  `yin-python3-v1`, image-version `0.2.1`, image-file `python.box`, and the compatibility matrix.
- `POST /api/yinbox/eval` runs Python through Yin.VM — **no Docker, no CPython**. A program
  outside the verified Yang subset (lists, assignment, loops, imports, mutable collections) is
  reported as an explicit `unsupported Python feature` error, never silently run elsewhere.

Docker is **no longer the execution path** for the supported subset. The CPython container
adapter (`resources/box.py` + `resources/guest.py`, `resources/term.py`,
`src/dao/sandbox/{python,term}.clj`) is retained only as a **legacy compatibility backend** for
Python the Yang frontend does not yet cover, and is retired as yin.box expands its semantics.
Nothing in the IDE's session/capability/lease/facts layer depends on *how* execution happens,
so the remaining swap is internal to the delegation boundary.

## What does not change

- The capability vocabulary (`sandbox/read|eval|write|snapshot|lease`), the session model, the
  lease book, and the fact/replay layer stay in dao.sandbox — they are IDE concerns, not runtime
  concerns.
- The REST API and browser `SBX.*`/DOM contract (`docs/WEB.md`) stay fixed; only the backend of
  `eval`/`run`/terminal changes.

## Division of the two repositories

| Concern | Owner |
|---|---|
| Editor, files, console, Tk viewing | dao.sandbox |
| Sessions, capabilities, leases, share links | dao.sandbox |
| Facts, snapshots, replay manifests | dao.sandbox (shared vocabulary with yin.box) |
| Program execution (any language) | yin.box |
| Resource contracts (DaoLease) and authority (Shibi) | yin.box + Datom.World primitives |
| Continuations, migration, distributed execution | yin.box (later milestones) |
