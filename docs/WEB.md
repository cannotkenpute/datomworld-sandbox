# dao.sandbox web IDE — build contract

A Replit-like web interface on top of the existing `dao.sandbox` runtime: browser IDE (file tree,
editor, Run, console + REPL, snapshots, share links, lease status) backed by an HTTP API and a
**process-isolated** Python evaluator.

**All agents: read §0 first. Then read your own module in §2 (backend) or §3/§4 (frontend).**

---

## 0. Environment & rules (all agents)

| | |
|---|---|
| Project root | `/home/kshen/Documents/projects/datomworld-sandbox` |
| Clojure CLI | `/home/kshen/.local/bin/clojure` (NOT on PATH) |
| Datom.World checkout (read-only) | `/home/kshen/.gemini/antigravity/scratch/datomworld` |
| Run one test ns | `cd /home/kshen/Documents/projects/datomworld-sandbox && /home/kshen/.local/bin/clojure -J-Xmx700m -M:test -n dao.sandbox.<name>-test` |
| Run all tests | `/home/kshen/.local/bin/clojure -M:test` |
| Static assets live at | `resources/public/` (already on the classpath: `:paths ["src" "test" "resources"]`) |

### Hard rules

1. **Only create/edit the files assigned to you** (listed in your task). Never edit `deps.edn`,
   `docs/WEB.md`, another agent's files, or any existing `src/dao/sandbox/*.clj` module unless your
   task explicitly says you own it. 14 other agents are editing in parallel.
2. Backend: JVM Clojure `.clj` in `src/dao/sandbox/` (test in `test/dao/sandbox/`).
   Frontend: vanilla JS, **classic scripts** (no `import`/`export`, no npm, no CDN). Attach
   everything to `window.SBX` (namespace object created by `store.js`).
3. Offline. No network calls from frontend except to this same origin (`/api/...`).
4. Run your tests / syntax checks yourself and report the exact output.
5. If an existing API disagrees with this doc, trust the source and say so in your report.

### Existing backend you build on (verified working, 138 tests green)

| ns | API you may call |
|---|---|
| `dao.sandbox.runtime` | `(create {:name :owner :dir :now})` → sandbox map; `(put-file sbx path src)` → sbx'; `(eval-expr sbx expr)` → `[sbx' {:status :ok\|:error :value v :error s :output [..]}]`; `(snapshot! sbx)` → `[sbx' {:snapshot/hash h :snapshot/size n}]`; `(restore sbx hash)` → `[sbx' {:snapshot/hash h}]`; `(output sbx)` → `[lines]`; `(functions sbx)` → `[{:name .. :params ..}]`; `(facts sbx)` → fact vector; `(close sbx)` → sbx'; `(renew-lease sbx now)` → sbx'; `(lease-state sbx now)` → `"granted"\|"reclaimed"\|"released"\|nil` |
| `dao.sandbox.engine` | `(create)` → engine; `(eval-program eng defs-vec expr)` → eng'; `(value eng)`, `(status eng)`, `(error-message eng)`, `(output eng)` |
| `dao.sandbox.code` | `(program-ast defs expr)` → AST; `(functions datoms)`; `(ast-datoms ast)` |
| `dao.sandbox.shibi` | `(mint {:issuer :grantee :caps :secret :expires-at})` → token map; `(allows? token cap now)`; `(verify token secret)`; `(bearer token)` → string; `(from-bearer s)` → token; `(attenuate token caps secret)` |
| `dao.sandbox.facts` | `(append facts e a v)`, `(tx facts triples)`, `(lookup facts e a)`, `(by-attr facts a)`, `(query facts q)`, `(next-eid facts)` |
| `dao.sandbox.events` | `(create! {:capacity nil :identity ".."})`, `(append! h v)`, `(cursor h)`, `(next! h c)`, `(to-vector h)` |
| `dao.sandbox.serve` | the *old* WS-only LAN server (port 7890). Do not touch. |

**Sandbox map keys** (runtime): `:sandbox/name :sandbox/owner :sandbox/eid :sandbox/status :sandbox/files {"path" src} :sandbox/file-order [..] :sandbox/defs [def-line ..] :sandbox/engine :sandbox/jing :sandbox/events :sandbox/lease .. :sandbox/facts .. :sandbox/now :sandbox/last`

### Verified Python facts (do not re-derive)

* Yang Python subset (this checkout): literals, variables, `+ - * /`, comparisons, `and`/`or`,
  `lambda`, single-line `def name(params): return expr`, calls, ternary. No lists/dicts/strings ops.
* Statement desugaring **works** through `engine/eval-program`:
  * `x = e` then rest → `(lambda x: <rest>)(<e>)`
  * `x += e` → `(lambda x: <rest>)(x + (<e>))`
  * expression statement then rest → `(lambda _: <rest>)(<expr>)`
  * verified: `(lambda x: (lambda y: (lambda _: print(x * y))(0))(x + 2))(1)` → stdout `3`
* `print(...)` is a custom primitive installed by `dao.sandbox.engine` (returns nil, captured to
  `engine/output`). `def` alone does not persist across evals; defs are passed in each time.
* `code/program-ast` takes **def source strings** + **one expression string**.

---

## 1. Product shape

* Browser opens `http://<host>:8080/` → IDE.
* Left: file tree, functions outline, lease badge, sandbox badge.
* Center: tab + code editor.
* Bottom: console (stdout/result/error) + REPL input.
* Topbar: Run (`#btn-run`), Snapshot (`#btn-snapshot`), Share (`#btn-share`), status dot.
* Creating a session (`POST /api/sessions`) returns an owner token (all caps). The page keeps
  `sessionId` + `token` in `localStorage`; shared links carry `?s=<id>&token=<scoped>`.
* **Sandboxing**: each session's evaluation runs in a *separate JVM worker process*
  (`dao.sandbox.isolation`): own heap cap, own cwd (sandbox dir), killable on timeout, no I/O
  primitives in the language, capability-gated API, lease-based auto-reclaim (sweeper).

---

## 2. Backend modules (5 agents)

### A — `dao.sandbox.pyfront` — `src/dao/sandbox/pyfront.clj` (+ `test/dao/sandbox/pyfront_test.clj`)

```clojure
(ns dao.sandbox.pyfront)

(defn compile-script
  "Split a Python script (Yang subset + simple statements) into
   {:defs [\"def f(x): return x + 1\" ...]  :expr \"<one Python expression>\"}.

   Supported line kinds (trimmed, blank lines and comments skipped):
     - single-line def:  def name(params): return <expr>
     - assignment:       name = <expr>          (also name = name … chains not required)
     - augmented assign: name += <expr> | -= | *=
     - expression stmt:  <expr>                 e.g. print(x * 2), f(3), x + 1

   Desugaring: statements become nested lambda applications (see §0), defs are collected
   in source order and passed through to program-ast. If the last line is an expression,
   it is the script's value; otherwise the expr is \"None\".
   Throws ex-info with {:line n :source line} on unsupported syntax (for loops, if blocks,
   multi-line defs, imports, list/dict literals)."
  [src] -> {:defs [..] :expr ".."})

(defn run-script
  "compile-script + dao.sandbox.engine/eval-program. (run-script engine src) -> engine'."
  [engine src])
```

Tests: assignment sequencing, augmented assign, print capture, def + assignment + call,
last-expression value, comments/blank lines, error line numbers.

### B — `dao.sandbox.isolation` — `src/dao/sandbox/isolation.clj` + `src/dao/sandbox/worker.clj` (+ `test/dao/sandbox/isolation_test.clj`)

A **process-isolated evaluator**: one child JVM per worker, line-delimited EDN protocol over
stdin/stdout.

```clojure
(ns dao.sandbox.isolation)

(defn start
  "{:name s :dir path :memory-mb 192 :timeout-ms 3000} -> worker handle."
  [opts])

(defn eval!
  "worker {..., :defs [..] :expr \"..\" :timeout-ms n}
   -> {:status :ok|:error :value v :error s :output [..] :ms n :timeout bool}"
  [worker req])

(defn stop!  [worker])   ; destroyForcibly + wait
(defn alive? [worker])
(defn info   [worker])   ; {:pid .. :mode :process|:in-process :memory-mb .. :timeout-ms .. :restarts n}
```

* Child JVM: `java -Xmx<memory-mb>m -XX:ActiveProcessorCount=1 -cp <java.class.path> clojure.main -m dao.sandbox.worker`
  with `ProcessBuilder.directory` = `:dir`. Protocol frames are EDN maps on stdin/stdout.
* `dao.sandbox.worker/-main`: loop reading forms; on `{:op :eval :defs .. :expr ..}` run
  `dao.sandbox.engine/eval-program` on a persistent engine (created once per worker), sanitize the
  value (closure map → `{:type "closure" :params [..]}`; other values EDN-safe only), write
  `{:id .. :status :ok|:error :value .. :error .. :output [..] :ms ..}`. Non-protocol stdout noise
  (Timbre banner etc.) must be tolerated: supervisor ignores lines not starting with `{`.
* Timeout: `.get(timeout)` on the pending response future; on timeout `.destroyForcibly` the child
  (record `:timeout true`, status :error, error "timeout after N ms", increment restarts) and
  respawn lazily on the next eval.
* `:mode` may be `:in-process` **only** as a documented fallback if the child JVM cannot be
  spawned here — then evaluate in-process with a watchdog thread and report it honestly in `info`.
* Tests: start+eval (2+2=4), print capture, def+call, timeout kills child then next eval works,
  stop!/alive?, two workers isolated from each other.

### C — `dao.sandbox.service` — `src/dao/sandbox/service.clj` (+ `test/dao/sandbox/service_test.clj`)

Session registry + auth + all business ops. State is a plain map in an atom owned by the caller.

```clojure
(ns dao.sandbox.service)
(def secret "dao-sandbox-dev-secret")
(def caps [:sandbox/read :sandbox/eval :sandbox/write :sandbox/snapshot :sandbox/lease])
(defn initial-state [] {:sessions {} :seq 0})

(defn sweep! [state now])   ; judge leases; reclaim dead ones: runtime/close + isolation/stop!; returns state'
(defn start-sweeper! [state-atom interval-ms]) ; -> stop-fn; calls sweep! every interval with (System/currentTimeMillis)

;; session map:  {:id "s1" :name "Untitled" :token "<bearer>" :sandbox <runtime sandbox>
;;                :worker <isolation worker> :created-at ms :last-touch ms}
;; summary (JSON-safe): {:id :name :status "open"|"closed"|"reclaimed" :files ["main.py" ..]
;;                       :lease {:state .. :remainingMs n} :sandbox {:mode .. :memoryMb .. :timeoutMs ..}}
(defn summary [session now])

;; ops — each returns [state' result-map]; result-map is {:status "ok"|"error" :error ".." :data {..}}
(defn op-create   [state {:keys [name]}])          ; creates runtime sbx + worker + owner token (all caps, grantee = id)
(defn op-list     [state])                          ; [{:id :name :status :files}]
(defn op-get      [state id bearer])               ; summary + :sources {path src} + :functions
(defn op-put-file [state id path source bearer])   ; cap :sandbox/write
(defn op-get-file [state id path bearer])          ; cap :sandbox/read
(defn op-eval     [state id code bearer])          ; cap :sandbox/eval
(defn op-run      [state id path bearer])          ; read file + eval its source; cap :sandbox/eval
(defn op-snapshot [state id bearer])               ; cap :sandbox/snapshot
(defn op-snapshots[state id bearer])
(defn op-restore  [state id hash bearer])          ; cap :sandbox/snapshot
(defn op-functions[state id bearer])               ; cap :sandbox/read
(defn op-share    [state id {:keys [caps ttl-seconds]} bearer]) ; cap :sandbox/lease (only owner/all caps may share)
(defn op-renew    [state id bearer])               ; cap :sandbox/lease
(defn op-lease    [state id bearer])               ; cap :sandbox/read
(defn op-output   [state id bearer])               ; cap :sandbox/read
(defn op-close    [state id bearer])               ; cap :sandbox/lease
```

* **Auth**: `(allows-bearer? bearer cap id now)` → true iff `shibi/verify` with `secret`,
  cap ∈ `:token/caps`, `:token/grantee` == id (or nil = owner? no — always set), not expired.
  Bearer string comes from `shibi/bearer` (owner token) — client sends it back after
  `(shibi/from-bearer s)`.
* **op-eval**: `pyfront/compile-script` → `{:defs d :expr e}`; call
  `isolation/eval!` on the session worker with `:defs` = `(vec (concat (:sandbox/defs sbx) d))`
  and `:expr e`; on :ok update session sandbox `:sandbox/engine`? (worker holds the engine; just
  store `:last-result` on the session) and return `{:status .. :value .. :valueText .. :output .. :error .. :ms n}`.
  `valueText` = `(str value)` for scalars, `(pr-str value)` otherwise. Deny when lease reclaimed:
  `{:status "error" :error "sandbox reclaimed"}`.
* **op-create** mints owner token: `(shibi/mint {:issuer "dao-sandbox" :grantee id :caps (set caps) :secret secret :expires-at nil})` then `(shibi/bearer token)`.
* **op-share**: **attenuate** — only caps ⊆ caps; `ttl-seconds` → `:expires-at (+ now (* 1000 ttl))`;
  grantee = id. Returns `{:token "..." :caps [..]}`.
* **snapshots**: read from `(runtime/facts sbx)` → `(facts/by-attr facts :snapshot/hash)`.
* **lease**: `(runtime/lease-state sbx now)`; `remainingMs` = `(max 0 (- (+ granted-at duration) now))`
  (use `(facts/lookup ...)` on the lease book? simplest: `(:sandbox/now sbx)` + duration from session;
  document your choice; 0 when reclaimed).
* **op-close / sweep!**: `(runtime/close sbx)` + `(isolation/stop! worker)`; mark status closed.

### D — `dao.sandbox.web` — `src/dao/sandbox/web.clj` (+ `test/dao/sandbox/web_test.clj`)

http-kit HTTP server (`org.httpkit.server/run-server`). Serves static + JSON REST, calls `service`.

```clojure
(ns dao.sandbox.web)
(defn start! [opts]   ; {:port 8080} -> {:port .. :state (atom) :server <http-kit handle> :stop-fn .. :sweeper ..}
(defn stop!  [server]) ; stop-fn + stop sweeper
(defn -main [& args])  ; port from args (default 8080); start!; println LAN url; @(promise)
```

Routes (see §2.5 for exact JSON). Handler reads `Authorization: Bearer x` **or** `?token=x`.
Body JSON via `clojure.data.json`. Always `Content-Type: application/json; charset=utf-8` except
static. On unknown session → 404 `{"status":"error","error":"no such session","code":"not_found"}`;
denied → 403 `{"status":"error","error":"capability denied","code":"denied"}`.
Static: `GET /` → `public/index.html`; `GET /<path>` → classpath resource `public/<path>`
(css/js/images; 404 if missing). Path traversal rejected. Add
`Cache-Control: no-store` for JS/CSS in dev.

### E — `test/dao/sandbox/web_e2e_test.clj` (ns `dao.sandbox.web-e2e-test`)

Starts `web/start!` on a free port with fresh state, uses `java.net.http.HttpClient` + data.json:
health; static index; create session (token); put-file; eval script with assignment+print
(output contains expected); run file; snapshot → list → restore; share read-only token → eval with
it is 403, get is 200; 404; `DELETE` session; `stop!`. Guard with `can-load?` so a missing module
prints SKIP instead of failing. Use short timeouts.

---

## 2.5 REST API (exact — backend and frontend must both match)

Auth: `Authorization: Bearer <token>`; `?token=` also accepted. Bodies/responses JSON.
Success bodies include `"status":"ok"`. Errors: `{"status":"error","error":"...","code":"..."}`.

| Method | Path | Auth cap | Request body | 200 response |
|---|---|---|---|---|
| GET | `/api/health` | none | — | `{ok:true, service:"dao-sandbox", time:ms}` |
| POST | `/api/sessions` | none | `{name:"Untitled"}` | `{id:"s1", name, token:"<bearer>"}` |
| GET | `/api/sessions` | none | — | `{sessions:[{id,name,status,files:[..]}]}` |
| GET | `/api/sessions/:id` | read | — | `{session:{id,name,status,files:[paths],functions:[{name,params}],lease:{state,remainingMs},sandbox:{mode,memoryMb,timeoutMs}}, sources:{path:src}}` |
| DELETE | `/api/sessions/:id` | lease | — | `{closed:true}` |
| PUT | `/api/sessions/:id/files/:path` | write | `{source}` | `{path}` |
| GET | `/api/sessions/:id/files/:path` | read | — | `{path, source}` |
| POST | `/api/sessions/:id/eval` | eval | `{code}` | `{status:"ok"\|"error", value, valueText, output:[..], error, ms}` |
| POST | `/api/sessions/:id/run` | eval | `{path}` | same as eval |
| POST | `/api/sessions/:id/snapshot` | snapshot | — | `{hash, size}` |
| GET | `/api/sessions/:id/snapshots` | read | — | `{snapshots:[{hash, at, size}]}` |
| POST | `/api/sessions/:id/restore` | snapshot | `{hash}` | `{restored:true, hash}` |
| GET | `/api/sessions/:id/functions` | read | — | `{functions:[{name,params:[..]}]}` |
| POST | `/api/sessions/:id/share` | lease | `{caps:[..], ttlSeconds:3600}` | `{token, caps}` |
| POST | `/api/sessions/:id/renew` | lease | — | `{lease:{state, remainingMs}}` |
| GET | `/api/sessions/:id/lease` | read | — | `{state, remainingMs}` |
| GET | `/api/sessions/:id/output` | read | — | `{output:[..]}` |

Caps strings: `"sandbox/read" "sandbox/eval" "sandbox/write" "sandbox/snapshot" "sandbox/lease"`.
("read-only share" = `["sandbox/read"]`.)

---

## 3. Frontend: DOM contract (shell agent owns `index.html` + `css/app.css`)

**All ids below must exist exactly** in `resources/public/index.html`; other agents bind to them.

```
#app
  #topbar
    .brand                      "dao.sandbox"
    #session-name               (span or input, session name)
    #session-status             (small dot/label: idle/running/error)
    #btn-run                    "Run"        (primary)
    #btn-snapshot               "Snapshot"
    #btn-share                  "Share"
  #sidebar
    .side-head  "FILES"  +  #btn-new-file ("+")
    #file-list                  <ul>
    .side-head  "FUNCTIONS"
    #outline                    <ul>
    #lease-badge                (text "lease 59s")
    #btn-renew                  ("Renew")
    #sandbox-badge              (text "process · 192 MB")
  #workspace
    #tabs                       (tab bar; tabs for open files with active class)
    #editor-host                (editor mount point; editor.js fills it)
  #console-panel
    .console-tabs               (static labels Output / REPL)
    #console-output             (log lines appended here)
    #repl-input                 <input> for REPL expression
    #btn-repl                   "Run" next to repl input
  #statusbar
    #status-text
    #status-right
  #modal-root                   (modals mount here)
  #toast-root                   (toasts)
```

Script tags in `index.html`, in this exact order:
`/js/store.js /js/api.js /js/editor.js /js/files.js /js/console.js /js/outline.js /js/runner.js /js/snapshots.js /js/share.js /js/lease.js /js/app.js`

CSS variables on `:root` (theme: Replit-ish dark):
`--bg:#0e1525 --panel:#1c2333 --panel-2:#131a2b --border:#2b3245 --text:#f5f9fc --muted:#8b93a7
 --accent:#f26207 --accent-2:#ff8a3d --ok:#57ab5a --err:#e5534b --warn:#d29922 --radius:8px --mono:"JetBrains Mono",ui-monospace,monospace`
Classes the shell provides and JS may use: `.btn .btn.primary .btn.small .icon-btn .tab .tab.active .modal .modal-card .modal-backdrop .fade-in` plus `#console-output .line .line.out .line.result .line.error .line.info .line.input`, `#file-list li .file-item .active`, `#outline li`, `#toast .toast`.

---

## 4. Frontend: JS module contract (each agent owns listed files)

Every module is a classic script that adds to `window.SBX` (store.js creates `window.SBX = window.SBX || {}`).

### `js/store.js` (agent: client-core)
```js
SBX.store = {
  state: {sessionId:null, token:null, sessionName:'', files:{}, fileOrder:[],
          activeFile:null, dirty:{}, output:[], status:'idle',
          lease:{state:null, remainingMs:0}, sandbox:{mode:'', memoryMb:0, timeoutMs:0},
          snapshots:[], functions:[], readOnly:false, loaded:false},
  get(),                       // returns state object
  set(patch),                  // shallow merge + notify
  on(fn)                       // subscribe → unsubscribe fn
};
```

### `js/api.js` (agent: client-core)
```js
SBX.api = {
  setSession(sessionId, token),
  setToken(token),
  async createSession(name)                    // -> {id,name,token}
  async listSessions()                         // -> {sessions}
  async getSession()                           // -> {session, sources}
  async deleteSession()
  async putFile(path, source)                  // -> {path}
  async getFile(path)                          // -> {path, source}
  async evalCode(code)                         // -> {status,value,valueText,output,error,ms}
  async runFile(path)                          // -> same
  async snapshot()                             // -> {hash,size}
  async listSnapshots()                        // -> {snapshots}
  async restore(hash)
  async functions()                            // -> {functions}
  async share(caps, ttlSeconds)                // -> {token, caps}
  async renew()                                // -> {lease:{state,remainingMs}}
  async lease()                                // -> {state, remainingMs}
  async output()
  async raw(method, url, body, token)          // low-level; attaches Bearer; throws Error(msg) on !ok
};
```
Uses `SBX.store.state.sessionId/token` for session-scoped URLs `/api/sessions/<id>/...`.
Network error or non-2xx → `throw new Error(json.error || ('HTTP ' + status))`.

### `js/editor.js` (agent: editor)
```js
SBX.editor = {
  mount(el),                 // builds textarea + <pre> highlight overlay + line numbers inside el
  getValue(), setValue(text), setReadOnly(bool), focus(),
  onChange(fn),              // fires cb(value) on edits
  onRun(fn)                  // fires cb() on Ctrl/Cmd+Enter
};
```
Self-contained: Python keyword highlighting (def return if else lambda True False None and or not),
tab → 2 spaces, auto-indent after `:`, line numbers, monospace, min-height 100%.

### `js/files.js` (agent: files)
```js
SBX.files = { init(), render() };
```
Renders `#file-list` from `store.files`/`fileOrder` (active class on activeFile). Click selects
(loads into editor via SBX.editor.setValue, sets store.activeFile). `#btn-new-file` asks a name
(`prompt`) → adds to store → selects. Each item has a small delete control. Re-render on store
change (`store.on`). Also updates `#tabs` (simple: one tab per open file).

### `js/console.js` (agent: console)
```js
SBX.console = { init(), clear(), append(text, kind), printResult(result), bindRepl(fn) };
```
`#console-output` gets `<div class="line <kind>">…</div>`. `printResult(r)` prints stdout lines
(kind `out`), the value (kind `result`), error (kind `error`), and a timing line (kind `info`).
`bindRepl(fn)` wires `#repl-input` Enter + `#btn-repl` → fn(code) and clears input.

### `js/outline.js` (agent: app-extras)
```js
SBX.outline = { render(functions) };  // fills #outline with "name(params)"
```

### `js/runner.js` (agent: runner)
```js
SBX.runner = { init(), runActiveFile(), runRepl(code) };
```
`runActiveFile`: `api.runFile(activeFile)`; set store.status 'running' → 'idle'/'error'; `console.printResult`.
`runRepl`: `api.evalCode(code)` → print. `init` wires `#btn-run` + `editor.onRun`.
Disables `#btn-run` while running. On 401/403 print the error.

### `js/snapshots.js` (agent: snapshots)
```js
SBX.snapshots = { init(), open(), create(), render(list) };
```
`#btn-snapshot`: create a snapshot (`api.snapshot()` → toast → refresh list → open modal).
`open()`: modal (into `#modal-root`) listing `store.snapshots` (hash short, time, Restore button →
`api.restore(hash)` → toast, reload files via `api.getSession()`), plus a "New snapshot" button.
`render(list)` fills the list.

### `js/share.js` (agent: share)
```js
SBX.share = { init(), open(), close() };
```
`#btn-share` → modal: checkboxes for read/eval/write/snapshot/lease (read checked by default),
TTL select (1h/24h/7d), Generate → `api.share(caps, ttl)` → shows token + full link
`location.origin + '/?s=' + id + '&token=' + encodeURIComponent(token)` with a Copy button.

### `js/lease.js` (agent: lease)
```js
SBX.lease = { init(), poll(), refresh() };
```
Polls `api.lease()` every 2000 ms (only when a session exists). Updates `#lease-badge`
("lease 59s" / "reclaimed"), `#sandbox-badge` from `store.sandbox` ("process · 192 MB · 3s").
`#btn-renew` → `api.renew()`. When state `reclaimed`: badge red, show banner/toast, set
`store.set({status:'error'})`, disable `#btn-run`, `#btn-snapshot`.
Stop polling on `pagehide`.

### `js/app.js` (agent: app-extras)
```js
SBX.app = { boot() };
```
1. Parse `location.search` (`s`, `token`) → shared link; else `localStorage.sbx_session` JSON; 
   else `api.createSession('Untitled')` → save `{id, token}` to localStorage.
2. `api.setSession(id, token)`; `store.set({sessionId, token})`.
3. `api.getSession()` → store files/sources/functions/lease/sandbox; if no files → `putFile('main.py', '<template>')` and set it.
4. Mount editor (`SBX.editor.mount('#editor-host')`), set value of active file; editor.onChange →
   update `store.files[active]`, mark dirty, debounce 800ms → `api.putFile`. editor.onRun → `SBX.runner.runActiveFile()`.
5. `files.init()`, `console.init()`, `console.bindRepl(code => SBX.runner.runRepl(code))`,
   `runner.init()`, `snapshots.init()`, `share.init()`, `lease.init()`, `outline.render(functions)`.
6. Subscribe to store → re-render title `#session-name`, `#status-text` ("Ready"/"Running…"/"Error").
7. Read-only mode (`readOnly` when token lacks `sandbox/eval`): disable run/repl/save.
8. Template `main.py`:
   `def square(x): return x * x\nprint(square(6))\n`
9. `document.addEventListener('DOMContentLoaded', boot)`.

---

## 5. Definition of done per agent

* Backend: your test ns green via `-M:test -n dao.sandbox.<name>-test`; report the `Ran N tests…` line.
* Frontend: `node --check <file>` passes for every JS file you wrote (use `node` from PATH);
  report that. No npm, no imports, no CDN, ids exactly as in §3.
* Short final report: files, command, result, deviations.
