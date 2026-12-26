# dao.sandbox — a Replit-style Python sandbox on Datom.World

A working prototype of a browser IDE for Python, built on the
[datom.world](https://datom.world) engine: an in-browser file tree, a Python-highlighting
editor, a Run button, a console + REPL, snapshots you can restore, capability-scoped share
links, and a lease HUD — all backed by immutable facts, cursor-based streams, and a
child-JVM worker per session.

Everything is a fact (`[entity attribute value tx meta]`, append-only), streams are the
universal I/O boundary, and snapshots are replay manifests rather than VM dumps. There are
no accounts and no login: the only authority is a Shibi capability token you carry.

> **Local prototype.** The web IDE uses Yin for the original Python subset and
> [Docker CPython](docs/PYTHON.md) for imports, open() and requirements.txt.
> Do not expose the development service to untrusted users. There is no billing, no
> multi-user accounts, and no TLS on the HTTP boundary.

---

## Contents

- [Quick start](#quick-start)
- [The sandbox, in one minute](#the-sandbox-in-one-minute)
- [Architecture](#architecture)
- [The web IDE](#the-web-ide)
- [REST API](#rest-api)
- [The Python you get](#the-python-you-get)
- [CLI](#cli)
- [Tests](#tests)
- [Configuration](#configuration)
- [Security model](#security-model)
- [Repository layout](#repository-layout)
- [Design notes](#design-notes)
- [Contributors](#contributors)

---

## Local inline completions (web editor)

On the server host, start Ollama on loopback (`127.0.0.1:11434`) and run
`ollama pull qwen2.5-coder:0.5b-base`. The normal web server serves the same
completion endpoint to local and LAN clients; don't expose Ollama directly.
A Python edit triggers a suggestion after a 420 ms pause. **Tab** accepts,
**Esc** dismisses and **Ctrl+Space** requests a suggestion. The Qwen button in
the status bar toggles suggestions per browser. Tab still indents if there
is no suggestion. The ghost text isn't saved or executed until accepted.

For writable sessions, `POST /api/sessions/:id/complete` receives a prefix
and suffix and returns a single-line `completion`. The editor sends at most
2,400 characters before and 600 after the caret to the sandbox server. It
forwards that context only to its local Ollama model. This is local inference,
not encrypted transport: use a trusted network, and avoid secrets in code.
If the model isn't available, editing and Run still work.

## Quick start

Requirements: JDK 17+ (21 is what it is developed on), [Clojure CLI](https://clojure.org/guides/install_clojure),
and the datom.world checkout on disk (the engine is consumed as a `:local/root` dep — see
[Configuration](#configuration)).

```bash
# 1. point deps.edn at your datom.world checkout (if it isn't already)
#    :deps {datomworld/datomworld {:local/root "/path/to/datomworld"}}

# For web CPython: Linux, /usr/bin/python3, Docker and this pinned image:
docker pull python:3.12-slim@sha256:df5f432ededef71dda688441d1e57f631b2427541ac6cce5cf65da41745d3f76

# 2. run the default tests
clojure -M:test

# 3. start the web IDE (default port 8080; pass a port as the first arg)
clojure -M:web 8091
#   dao.sandbox web IDE listening
#   local: http://127.0.0.1:8091
#   loopback only
#   api:   http://127.0.0.1:8091/api/health
#   service: dao.sandbox.service loaded
```

Open `http://127.0.0.1:8091/` in a browser. The page creates a session on first load and
keeps its id + token in `localStorage`.

No build step, no npm, no CDN: the frontend is plain classic scripts on `window.SBX` served
straight from `resources/public/` by the same http-kit server that answers `/api/*`.

---

## The sandbox, in one minute

```bash
B=http://127.0.0.1:8091

# create a session -> id + owner token (all capabilities)
curl -s -X POST $B/api/sessions -H 'Content-Type: application/json' -d '{"name":"demo"}'

# put a file and run it
curl -s -X PUT  $B/api/sessions/s1/files/main.py \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"source":"def f(x): return x + 10\nprint(f(2) * 3)\ny = f(5)"}'
# -> {"status":"ok","path":"main.py"}

curl -s -X POST $B/api/sessions/s1/run \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"path":"main.py"}'
# -> {"status":"ok","value":null,"valueText":"","output":["36"],"error":null,"ms":84}

# REPL: evaluate against the file's defs
curl -s -X POST $B/api/sessions/s1/eval \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"code":"f(1) + 2"}'
# -> {"status":"ok","value":13,"valueText":"13","output":[],"error":null,"ms":8}

# snapshot -> content-addressed replay manifest in DaoJing
curl -s -X POST $B/api/sessions/s1/snapshot -H "Authorization: Bearer $TOKEN" -d '{}'
# -> {"status":"ok","hash":"sha256:b9f7…","size":84}

# lease (a 60s silence window that the sweeper honors)
curl -s $B/api/sessions/s1/lease -H "Authorization: Bearer $TOKEN"
# -> {"status":"ok","state":"granted","remainingMs":599965}
```

Every one of those calls is a fact recorded against the session: `:file/*`, `:eval/*`,
`:out/text`, `:snapshot/*`, `:lease/*` — queryable, `as-of`-able, and replayable.

---

## Architecture

```
              ┌──────────────────────────── browser ────────────────────────────┐
              │  index.html + 11 classic scripts (window.SBX.*)                │
              │  editor · files · console · outline · runner · snapshots ·     │
              │  share · lease · api · store · app                             │
              └───────────────────────────────┬────────────────────────────────┘
                                              │ fetch  /api/*  (+ Bearer token)
                                              ▼
   ┌─────────────────────────── dao.sandbox.web (http-kit) ──────────────────────┐
   │  static files ← resources/public · JSON REST · auth passthrough · sweeper   │
   └───────────────────────────────┬─────────────────────────────────────────────┘
                                   ▼
   ┌────────────────────────── dao.sandbox.service ─────────────────────────────┐
   │  session registry (plain map in an atom) · Shibi capability checks ·        │
   │  every business op: create / files / eval / run / snapshot / restore /      │
   │  functions / share / renew / lease / output / close / sweep                 │
   └──────┬──────────────────┬───────────────────────────┬───────────────────────┘
          ▼                  ▼                           ▼
 ┌────────────────┐  ┌──────────────────┐      ┌─────────────────────┐
 │ dao.sandbox    │  │ dao.sandbox      │      │ dao.sandbox         │
 │ .isolation     │  │ .pyfront         │      │ .runtime            │
 │ 1 child JVM    │  │ statements →     │      │ files · defs ·      │
 │ per worker,    │  │ nested lambdas   │      │ facts · lease book  │
 │ heap cap,      │  │ in the Yang      │      │ · snapshot manifest │
 │ timeout kill   │  │ subset           │      └─────────┬───────────┘
 └───────┬────────┘  └──────────────────┘                │
         ▼ (EDN lines on stdin/stdout)                   ▼
 ┌────────────────┐                        ┌─────────────────────────────────┐
 │ dao.sandbox    │                        │ facts · jing · space · lease ·  │
 │ .worker        │                        │ shibi · snapshot · events ·     │
 │ engine/eval-   │                        │ render · trace · code · engine  │
 │ program in the │                        └─────────────────────────────────┘
 │ child JVM      │                                     │
 └────────────────┘                                     ▼
                                          ┌─────────────────────────────────┐
                                          │ datom.world engine (cljc,      │
                                          │ :local/root): yang.python /     │
                                          │ yin.vm / dao.db / dao.stream /  │
                                          │ dao.stream.apply / dao.stream.ws│
                                          └─────────────────────────────────┘
```

### How an evaluation flows

1. **HTTP** — `dao.sandbox.web` parses the JSON, resolves the session from the bearer
   token, and calls `dao.sandbox.service` (`op-eval`, `op-run`, `op-put-file`, …).
2. **Service** — checks the Shibi capability (`:sandbox/eval`, `:sandbox/write`, …) against
   the token, the grantee (session id), and expiry; judges the lease (a reclaimed session
   refuses); then hands the code to `pyfront` + `isolation`.
3. **Front-end compiler** — `dao.sandbox.pyfront/compile-script` turns a *script* into the
   one shape the VM can run: a list of `def` source strings plus **one expression**.
   Assignments, augmented assignments, and expression statements are desugared into nested
   lambda applications; comments and blank lines are dropped. Unsupported syntax throws
   with `{:line n :source …}`.
4. **Isolation** — `dao.sandbox.isolation/eval!` serializes the call on the session's worker
   lock, writes one EDN frame
   (`{:op :eval :id n :defs [...] :expr "..."}`) to the child JVM's stdin, and waits for
   the matching reply, bounded by a timeout. On timeout the child is `destroyForcibly`'d
   and the next eval lazily respawns a fresh worker. A dead child is reported and
   respawned the same way.
5. **Worker** — the child JVM runs `dao.sandbox.worker/-main`: one long-lived Yin engine,
   `engine/eval-program` per frame, `print` captured to its output stream and sliced per
   eval, values sanitized (closures become `{:type "closure" :params [...]}`) before they
   cross the process boundary.
6. **Recorded** — the session keeps the result; the sandbox's append-only fact log gains
   `:eval/*` and `:out/text` facts; an event is appended to the sandbox's event stream.
   The HTTP response body is `{status, value, valueText, output, error, ms}`.

### The primitives (the "dao.*" substrate)

| namespace | role | what it gives you |
|---|---|---|
| `dao.sandbox.facts` | append-only fact log | `fact`/`tx`/`lookup`/`entity`/`as-of`/`query`, and `to-db` → a real `dao.db` in-memory db (numeric eids) |
| `dao.sandbox.jing` | content-addressed immutable store | `put!`/`get-bytes`/`get-string`/`exists?`/`manifest`; `<dir>/segments/<hex>` on disk; same bytes → same hash → written once |
| `dao.sandbox.space` | tuple space | generative writes into a writer's log, wildcard associative `match` |
| `dao.sandbox.lease` | pure lease book | `grant`/`renew`/`release`/`judge`; ordered reclaim causes `:release → :cap → :policy → :silence` |
| `dao.sandbox.shibi` | capability tokens | `mint`/`verify`/`allows?`/`attenuate`/`bearer`/`from-bearer`; sha256-signed token maps |
| `dao.sandbox.code` | Yang Python → UAST → datoms | `compile-source`/`def->lambda`/`program-ast`/`ast-datoms`/`ast-hash`/`functions`/`find-references` |
| `dao.sandbox.engine` | Yin VM execution | `create`/`eval-ast`/`eval-source`/`eval-program`/`value`/`status`/`output`/`bind` |
| `dao.sandbox.snapshot` | replay manifests in DaoJing | `snapshot!`/`manifest`/`restore`/`verify` |
| `dao.sandbox.events` | 7-op stream facade | `create!`/`attach!`/`descriptor`/`cursor`/`next!`/`append!`/`close!`/`to-vector` over `dao.stream` |
| `dao.sandbox.api` | request/response over `dao.stream.apply` | `make-pair`/`send-request!`/`serve-once!`/`await-response` |
| `dao.sandbox.server` | WebSocket boundary | `start!`/`stop!`/`connect!`/`call`; frames are transit-encoded `dao.stream.apply` maps |
| `dao.sandbox.runtime` | the sandbox map | `create`/`put-file`/`eval-expr`/`snapshot!`/`restore`/`output`/`functions`/`facts`/`close`/`renew-lease`/`lease-state` |
| `dao.sandbox.render` | output frames | `frame`/`frame-lines`/`render-text` (PostGraphics-style plain data) |
| `dao.sandbox.trace` | telemetry → trace datoms | `capture`/`steps`/`trace-datoms`/`summary` |
| `dao.sandbox.cli` | command line | `demo` / `eval` / `snapshot` / `query` |
| `dao.sandbox.pyfront` | script → defs + expr | `compile-script`/`run-script` (statement desugaring) |
| `dao.sandbox.isolation` + `.worker` | child-JVM evaluator | `start`/`eval!`/`stop!`/`alive?`/`info` |
| `dao.sandbox.service` | sessions + auth + ops | `initial-state`/`sweep!`/`start-sweeper!`/`op-*` |
| `dao.sandbox.web` | HTTP + static + REST | `start!`/`stop!`/`-main` |

Two diagrams' worth of detail lives in [`docs/CONTRACT.md`](docs/CONTRACT.md) (the core
prototype's exact signatures) and [`docs/WEB.md`](docs/WEB.md) (the web IDE contract: module
signatures, the REST table, the DOM and JS-module contracts).

---

## The web IDE

Open a session and you get:

- **Files sidebar** — the session's files, `+` for a new one; click to open in a tab.
- **Editor** — Python syntax highlighting, line numbers, autosave (debounced `PUT`).
- **Outline** — every `def name(params)` in the session, click to jump.
- **Console** — stdout · result · error from Run, with a REPL input (`>>>`) that evaluates
  the expression against the file's defs.
- **Run** (`Ctrl/Cmd+Enter`) — sends the active file; **Snapshot** — creates or restores a
  snapshot; **Share** — mints an attenuated bearer link (`?s=<id>&token=<scoped>`).
- **Lease HUD** — `lease granted · 59s` plus a **Renew** button; the sandbox badge shows the
  worker runtime (`process`, `192 MB`, `3000 ms`).

The page holds one session per browser tab; the token lives in `localStorage`; a shared link
carries the scoped token in the query string and gets a read-only or eval-only view
depending on the caps that token was minted with.

---

## REST API

Auth: `Authorization: Bearer <token>` (a `?token=` query param is also accepted). Bodies and
responses are JSON. Success bodies include `"status":"ok"`. Errors are
`{"status":"error","error":"…","code":"…"}` with HTTP 403 (`denied`), 404 (`not_found`),
400 (`bad_request`), or 503 (`unavailable`).

| Method | Path | Cap | Body | 200 response |
|---|---|---|---|---|
| GET | `/api/health` | — | — | `{ok:true, service:"dao-sandbox", time:ms}` |
| POST | `/api/sessions` | — | `{name}` | `{id, name, token}` |
| GET | `/api/sessions` | — | — | `{sessions:[{id,name,status,files}]}` |
| GET | `/api/sessions/:id` | read | — | `{session:{id,name,status,files,functions,lease:{state,remainingMs},sandbox:{mode,memoryMb,timeoutMs}}, sources}` |
| DELETE | `/api/sessions/:id` | lease | — | `{closed:true}` |
| PUT | `/api/sessions/:id/files/:path` | write | `{source}` | `{path}` |
| GET | `/api/sessions/:id/files/:path` | read | — | `{path, source}` |
| POST | `/api/sessions/:id/eval` | eval | `{code}` | `{status:"ok"\|"error", value, valueText, output, error, ms}` |
| POST | `/api/sessions/:id/run` | eval | `{path}` | same as eval (runs the file's source) |
| POST | `/api/sessions/:id/snapshot` | snapshot | — | `{hash, size}` |
| GET | `/api/sessions/:id/snapshots` | read | — | `{snapshots:[{hash, at, size}]}` |
| POST | `/api/sessions/:id/restore` | snapshot | `{hash}` | `{restored:true, hash}` |
| GET | `/api/sessions/:id/functions` | read | — | `{functions:[{name,params}]}` |
| POST | `/api/sessions/:id/share` | lease | `{caps, ttlSeconds}` | `{token, caps}` |
| POST | `/api/sessions/:id/renew` | lease | — | `{lease:{state, remainingMs}}` |
| GET | `/api/sessions/:id/lease` | read | — | `{state, remainingMs}` |
| GET | `/api/sessions/:id/output` | read | — | `{output:[…]}` |

Capabilities: `sandbox/read`, `sandbox/eval`, `sandbox/write`, `sandbox/snapshot`,
`sandbox/lease`. A share link is an *attenuated* token — its caps must be a subset of the
caller's, and it carries an optional `ttlSeconds` expiry. An eval that ran and failed is a
**200** whose body says `"status":"error"`; only auth/session failures are 403/404.

A WebSocket transport also exists (`dao.sandbox.server`, `:serve` alias on port 7890) with
the same ops, for LAN clients that want a streaming connection instead of HTTP.

---

## The Python you get

In the **web IDE**, run `import math; print(math.sqrt(81))` to use CPython.
Create `requirements.txt` (e.g. `colorama==0.4.6`) and run a `.py` file to
install dependencies automatically. An empty manifest also selects CPython.
See [limits, installation and session storage](docs/PYTHON.md).

The following describes only the original **Yin** path and CLI.
The Yang Python front-end is **expression-only**. A whole session file is compiled as:

- **single-line `def`** — `def f(x): return x + 10`
- **assignment** — `name = <expr>`
- **augmented assignment** — `name += <expr>` (`-=`, `*=`, `/=`)
- **expression statements** — `print(x * 2)`, `f(3)`, `x + 1`
- **comments and blank lines** — skipped; trailing `# …` stripped

What is *not* there: `if`/`for`/`while` blocks, indented suites, `import`, multi-line defs,
list/dict/tuple literals, comprehensions, classes, `try`, and any I/O primitive other than
`print` (which is captured as stdout). Anything else is rejected at compile time with the
offending line number — a compile error, not a silent miscompile.

How statements work: the front-end desugars them into nested lambda applications the VM
understands —

```
x = e        →  (lambda x: <rest>)(<e>)
x += e       →  (lambda x: <rest>)(x + (<e>))
<expr> ; rest →  (lambda _: <rest>)(<expr>)
```

`def`s are collected in source order and wrapped around the desugared expression, so a
later def can call an earlier one. Top-level assignments are visible to statements after
them but **not** inside def bodies (they live inside the desugared lambdas, not around the
defs) — a consequence of the composition, documented rather than papered over.

The scanner is deterministic and the numbers are integers/floats; `print` returns `None`,
so `print(x)` as the last line gives `value: null` and the printed line in `output`.
Results: a trailing expression becomes the eval's value; `valueText` is `(str value)` for
scalars and `pr-str` otherwise.

---

## CLI

```bash
clojure -M:run demo                 # the whole story, printed as a summary map
clojure -M:run eval "1 + 2"         # compile + evaluate one expression
clojure -M:run snapshot             # snapshot a fresh sandbox, print its hash
clojure -M:run query '[:find ?e ?n :where [?e :name ?n]]'
```

The CLI is the impure edge (it reads the clock and makes temp dirs); every module it calls
takes `now` explicitly. Demo scratch output lands under `$TMPDIR` (falling back to
`~/.hermes/cache/scratch`).

---

## Tests

```bash
clojure -M:test                    # default suite
DAO_DOCKER_TEST=1 clojure -M:test  # include live Docker/PyPI integration
/usr/bin/python3 -m unittest discover -s test/python
clojure -M:test -n dao.sandbox.isolation-test
clojure -M:accept                  # the end-to-end acceptance test only
```

The suite covers every namespace: facts (append-only semantics, `as-of`, Datalog queries),
jing dedupe, space matching, lease causes, shibi verify/attenuate, code AST/datom
round-trip, engine eval + print capture, snapshot/restore, the stream facade and the
request/response module, the WebSocket boundary on localhost, the runtime lifecycle,
render/trace, plus the web stack — `pyfront`, `isolation` (a real child JVM: timeout kill +
lazy respawn, two workers isolated from each other), `service` (sessions, caps, leasing,
sweeping), `web` (HTTP + static + paths), and a `web_e2e_test` that drives the real HTTP API
with `java.net.http`.

The e2e test starts the server on an ephemeral port and asserts the full chain over the
socket: create → put file → eval → run → snapshot → restore → lease → share → close.

---

## Configuration

| what | where | default |
|---|---|---|
| Engine checkout | `deps.edn` `datomworld/datomworld {:local/root "…"}` | `~/.gemini/antigravity/scratch/datomworld` |
| Classpath | `deps.edn` `:paths` | `["src" "test" "resources"]` |
| Web port | `clojure -M:web <port>` | `8080` |
| Static assets | `resources/public/` | served from the classpath under `/` |
| Worker heap | `dao.sandbox.isolation` `:memory-mb` | `192` |
| Worker eval timeout | `dao.sandbox.isolation` `:timeout-ms` | `3000` |
| Lease duration / max tenure | `dao.sandbox.runtime` | `60 000 ms` / `3 600 000 ms` |
| Signing secret (dev only) | `dao.sandbox.service/secret` | `"dao-sandbox-dev-secret"` |

The engine is a *local checkout* dependency on purpose: the project is developed against a
moving `datomworld` tree and is not yet pinned to a published artifact. To build elsewhere,
point `:local/root` at your own clone of the engine (it must expose `yang.python`,
`yin.vm`, `dao.db`, `dao.stream*`, `dao.postgraphics*`).

---

## Security model

What is real:

- **Child process + heap cap.** Every session's evaluations run in a separate JVM
  (`-Xmx<mb>m -XX:ActiveProcessorCount=1`, cwd = the sandbox dir). A runaway eval is
  `destroyForcibly`'d at the timeout and the next eval respawns a clean child.
- **Capability tokens, not logins.** Every session's owner token carries all five caps; a
  share token is attenuated to a subset and optionally expires. The service checks
  capability + grantee + expiry on every op (`sweep!` also reclaims dead leases).
- **No ambient authority.** The transport grants nothing by itself; `:authorize` is an
  optional data-driven policy hook on `dao.sandbox.server/start!`, and the Shibi checks
  live in the service.
- **Path hygiene.** Static serving percent-decodes, then rejects empty/`..`/backslash/
  control/leading-slash segments, so `..` can't escape the public root; file paths in the
  API are validated the same way.
- **Value sanitization.** Closures never cross the process boundary; values are reduced to
  EDN-safe data or a string.

What is *not* real yet (so you don't mistake it for a product):

- On the Yin path there is no OS-level isolation: the worker is a child JVM, not a container or microVM. A hostile
  `eval` should be assumed able to do anything the `kshen` user can do; run it on a
  trusted LAN only.
- No TLS, no rate limiting, no audit log retention beyond the fact log, no multi-tenant
  authentication.
- The signing secret is a hard-coded dev constant. Do not reuse these tokens outside
  localhost.
- The Yang subset has no I/O primitives beyond `print`, which is the main thing that makes
  this survivable today — do not add `open`, `import`, or network primitives without
  adding real isolation first.

---

## Repository layout

```
.
├── README.md                  ← you are here
├── deps.edn                   paths, deps (datomworld :local/root), :test / :run / :serve / :web / :accept aliases
├── docs/
│   ├── CONTRACT.md            the core prototype's exact module contracts (§3.1–3.15)
│   └── WEB.md                 the web IDE build contract: backend signatures, REST table, DOM + JS module APIs
├── resources/public/          the IDE — served as static assets at /
│   ├── index.html             shell: topbar, files, editor, console + REPL, statusbar
│   ├── css/app.css            warm-paper Replit-like theme (tokens, layout, components)
│   └── js/                    classic scripts on window.SBX, in load order:
│       store.js  api.js  editor.js  files.js  console.js  outline.js
│       runner.js snapshots.js  share.js  lease.js  app.js
├── src/dao/sandbox/
│   ├── facts.clj   jing.clj    space.clj   lease.clj    shibi.clj
│   ├── code.clj    engine.clj  snapshot.clj events.clj  api.clj
│   ├── server.clj  runtime.clj render.clj  trace.clj    serve.clj
│   ├── cli.clj     pyfront.clj isolation.clj worker.clj
│   └── service.clj web.clj
└── test/dao/sandbox/           one *_test.clj per namespace + accept_test.clj + web_e2e_test.clj
```

---

## Design notes

**Everything is a fact.** A fact is the canonical 5-tuple `[e a v t m]` — numeric entity,
keyword attribute, any value, monotonic transaction, metadata (0). The log is append-only;
a "current" value is just the latest fact for an entity/attribute, and history is never
lost. `to-db` lowers the log into a real `dao.db` in-memory db so Datalog `query` works on
it.

**Everything is a stream.** A sandbox's events (file written, eval, snapshot, lease
renewed, reclaimed, close) are a cursor-based stream — reading never consumes, and cursors
are plain maps. The WebSocket boundary and the request/response API are both adapters over
`dao.stream` rather than bespoke protocols.

**Snapshots are replay manifests.** A snapshot is the content-addressed manifest of what
was run — `{:defs [...] :expr "..." :value v :created-at ms}` — stored in DaoJing and
replayed on restore. No VM images, no continuation serialization; the same time-travel
semantics with plain data. A restore into a fresh session recompiles the manifest's defs
and re-evaluates its expr, so the restored session is immediately runnable.

**Leases, not logins.** A session carries a lease in a pure book (`{:leases {id …}}`).
`judge` applies reclaim causes in a fixed order — `:release`, `:cap`, `:policy`, `:silence` —
and a reclaimed session flips `:sandbox/status` to `:reclaimed` and refuses evaluation. The
sweeper is a plain interval loop; nothing else mutates in place.

**One worker per session, one child JVM.** Isolation is a seam: `isolation/start` either
spawns the child JVM or falls back to `:mode :in-process` (and says so in `info`), so the
rest of the stack works even where a JVM can't be spawned. In-process mode can only
*abandon* a timed-out eval, never kill it — the fallback is reported, not hidden.

**The VM is the boundary.** `dao.sandbox.engine` exposes a small, honest surface —
`eval-ast`, `eval-source`, `eval-program`, `value`, `status`, `error-message`, `output`,
`bind` — and `print` is a custom primitive installed to capture stdout. Errors become
status values (`:status :error` + `:error "message"`), not thrown exceptions.

---

## Contributors

- **cannotkenpute** — author, owner, maintainer

Contributions welcome: open an issue or a PR, or bring a session over with a share link.
The two contract docs (`docs/CONTRACT.md`, `docs/WEB.md`) define the seams that new modules
must fit; the test suite is the arbiter of "done".