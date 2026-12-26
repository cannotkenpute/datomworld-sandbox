# dao.sandbox — a Replit-style Python sandbox built from Datom.World primitives

**Goal.** A *rough prototype* of just the sandbox: create a sandbox, put Python files in it,
run Python on Yin VM (compiled by Yang), keep state between evaluations, snapshot and
restore it, lease its lifetime, gate it with capability tokens, stream its output, and record
everything as datoms.

**Non-goals (be honest in code comments).** No real OS isolation (every sandbox runs in-process
in one JVM; the isolation boundary is a seam, not a feature), no full Python (see below), no
deployment, no billing, no accounts.

---

## 0. Environment (all agents)

| | |
|---|---|
| Project root | `/home/kshen/Documents/projects/datomworld-sandbox` |
| Source | `src/dao/sandbox/*.clj` (plain JVM Clojure, `.clj`) |
| Tests | `test/dao/sandbox/<name>_test.clj`, ns `dao.sandbox.<name>-test` |
| Clojure CLI | `/home/kshen/.local/bin/clojure` (NOT on PATH) |
| Datom.World checkout | `/home/kshen/.gemini/antigravity/scratch/datomworld` (read-only reference: `src/cljc/...`) |
| Run one test ns | `cd /home/kshen/Documents/projects/datomworld-sandbox && /home/kshen/.local/bin/clojure -M:test -n dao.sandbox.<name>-test` |
| Run everything | `/home/kshen/.local/bin/clojure -M:test` |

`deps.edn` already pulls `datomworld/datomworld` as a `:local/root` dependency, so
`yang.python`, `yin.vm*`, `dao.stream*`, `dao.db*`, `dao.postgraphics*` are on the classpath.
**Do not edit `deps.edn`.** Work offline; everything needed is installed.

### Rules

1. Only create/edit **your own** namespace + its test file. Never touch another agent's file,
   `deps.edn`, or this document.
2. Public functions return **plain data** (maps/vectors/strings). No atoms outside registries.
3. Pure logic takes `now` (epoch ms) as an argument; never call `System/currentTimeMillis`
   inside a pure function. Tests pass fixed times.
4. Every namespace needs tests that **pass** with the command above. Report the exact output.
5. If a Datom.World API does not behave as this document says, **trust the source in the
   checkout** and note the difference in your final report.

---

## 1. Ground truths (already verified on this box — don't re-derive)

```clojure
(require '[yang.python :as py] '[yin.vm :as vm] '[yin.vm.semantic :as sem])

(vm/value (vm/eval (sem/create-vm) (py/compile "1 + 2")))            ;=> 3
(vm/value (vm/eval (sem/create-vm) (py/compile "(lambda x: x + 10)(5)"))) ;=> 15
(vm/ast->datoms (py/compile "1 + 2"))   ;=> vector of [e a v t m] datoms
(vm/datoms->ast (vm/ast->datoms ast))   ;=> ast   (round-trips)
```

* **Yang Python subset** (this checkout): literals (int/float/string/bool/None), variables,
  `+ - * /`, comparisons, `and`/`or`, `lambda`, `def` (→ lambda), calls, ternary
  `a if c else b`, nested parens. **No** statements/assignment (`x = 1` fails), no lists/dicts,
  no multi-line bodies. `print(42)` compiles to an application of the variable `print`.
* **Custom primitives work**: `(sem/create-vm {:primitives {'print (fn [x] ...)}})` — a custom
  `print` is called by compiled Python.
* **Module composition works**: nested lambda application gives sequential scope:
  `(lambda f: (lambda g: g(3))(lambda y: f(y) + 1))(lambda x: x * 2)` → `7`.
* **`def` does not persist across `vm/eval` calls.** Scalar host bindings do:
  `(sem/create-vm {:env {'x 5}})` then eval `x + 1` → `6`. A closure value placed in `:env`
  does **not** resolve. So multi-def programs must be composed into one AST (module compiler).
* `vm/eval` on an already-used VM works (state kept in the returned VM value).
* **dao.db needs numeric entity IDs** (strings throw `String cannot be cast to Number`);
  arbitrary attributes work with an empty schema: `(im/create {})`, `(im/run-tx db [[:db/add 1 :name "a"]])`,
  `(db/q '[:find ?e ?n :where [?e :name ?n]] dba)`.
* **dao.stream**: `(ds/open! {:type :ringbuffer :capacity nil})`, `(ds/put! s v)` → `:ok`,
  `(ds/next s cursor)` → `{:ok v :cursor c'}` | `:blocked` | `:end` | `:daostream/gap`,
  `(ds/close! s)`.
* `dao.stream.apply` = request/response reified as two streams (`make-endpoint`, `request`,
  `response`, `serve-once!`, `dispatch-request`) — read
  `src/cljc/dao/stream/apply.cljc` in the checkout.
* `dao.stream.ws` on JVM: `(ws/listen! port opts)` (http-kit) and `(ws/connect! url opts)`.
* `yin.vm.telemetry`: installed via `(sem/create-vm {:telemetry {:stream <dao.stream> :vm-id :x}})`.
* `dao.postgraphics.validation` has validators (`valid-color?`, `positive-rect?`, …);
  `dao.postgraphics.terminal` has `put-frame!` — frames are plain data vectors like `[:frame/x]`.

---

## 2. Domain model: everything is a fact

A **fact** is the canonical 5-tuple `[e a v t m]` — entity (long), attribute (keyword), value
(any), transaction (long, monotonic), metadata (long, `0` in this prototype).

| attribute | value | meaning |
|---|---|---|
| `:sbx/kind` | `"sandbox"` \| `"file"` \| `"eval"` \| `"snapshot"` \| `"lease"` \| `"token"` \| `"task"` | entity kind |
| `:sbx/key` | string, e.g. `"alpha"` | external id / name |
| `:sbx/owner` | string | owner |
| `:sbx/status` | `"open"` \| `"closed"` \| `"reclaimed"` | lifecycle |
| `:sbx/created-at` | long, epoch ms | creation |
| `:file/path` | string, e.g. `"main.py"` | file path in sandbox |
| `:file/source` | string | Python source |
| `:file/ast-datoms` | vector of AST datoms | compiled UAST |
| `:file/ast-hash` | string `"sha256:…"` | content hash of the AST |
| `:eval/source` | string | the expression evaluated |
| `:eval/status` | `"ok"` \| `"error"` | result status |
| `:eval/value` | any | result value |
| `:eval/error` | string | error message when status = error |
| `:out/text` | string | one line of captured stdout |
| `:snapshot/hash` | string `"sha256:…"` | content hash of snapshot manifest |
| `:snapshot/program` | vector of strings | sources needed to replay |
| `:lease/id` | string | lease id |
| `:lease/holder` | string | holder |
| `:lease/state` | `"granted"` \| `"released"` \| `"reclaimed"` | state |
| `:token/id` | string | token id |
| `:token/caps` | set of keywords | capabilities |
| `:token/grantee` | string | grantee |
| `:task/id` | string | task id |
| `:task/op` | keyword | task operation |
| `:task/status` | `"open"` \| `"claimed"` \| `"done"` | task status |
| `:task/claimant` | string | who claimed it |

**Capability keywords** for Shibi: `:sandbox/read`, `:sandbox/eval`, `:sandbox/write`,
`:sandbox/snapshot`, `:sandbox/lease`.

**Module map (15 namespaces, one owner each):**

| # | namespace | file | role |
|---|---|---|---|
| 1 | `dao.sandbox.facts` | `facts.clj` | fact log, tx, lookup, dao.db bridge, Datalog query |
| 2 | `dao.sandbox.jing` | `jing.clj` | DaoJing: content-addressed immutable store on disk |
| 3 | `dao.sandbox.space` | `space.clj` | DaoSpace: tuple space, generative writes, associative match |
| 4 | `dao.sandbox.lease` | `lease.clj` | DaoLease: grants, renewals, judge, ordered reclaim causes |
| 5 | `dao.sandbox.shibi` | `shibi.clj` | capability tokens (mint / verify / attenuate / bearer) |
| 6 | `dao.sandbox.code` | `code.clj` | Yang Python → UAST → datoms; module compiler; queries |
| 7 | `dao.sandbox.engine` | `engine.clj` | Yin VM execution: eval, value, stdout capture, bindings |
| 8 | `dao.sandbox.snapshot` | `snapshot.clj` | snapshot manifest in DaoJing; restore payload |
| 9 | `dao.sandbox.events` | `events.clj` | 7-op DaoStream contract over real dao.stream transports |
| 10 | `dao.sandbox.api` | `api.clj` | request/response ops over `dao.stream.apply` |
| 11 | `dao.sandbox.server` | `server.clj` | WebSocket listener + remote call |
| 12 | `dao.sandbox.runtime` | `runtime.clj` | sandbox lifecycle (orchestrates everything) |
| 13 | `dao.sandbox.render` | `render.clj` | PostGraphics frame for sandbox output |
| 14 | `dao.sandbox.trace` | `trace.clj` | telemetry → trace datoms, step counts |
| 15 | `dao.sandbox.cli` (+ `dao.sandbox.accept`) | `cli.clj`, `test/dao/sandbox/accept.clj` | command line + end-to-end acceptance |

---

## 3. Module contracts

### 1 — `dao.sandbox.facts`

```clojure
(fact e a v t)        ; -> [e a v t 0]
(fact? x)             ; -> boolean
(e f) (a f) (v f) (t f) (m f)
(next-t facts)        ; -> long (max t + 1, 1 if empty)
(next-eid facts)      ; -> long (max e + 1, 1000 if empty)
(append facts e a v)  ; -> facts' with t = (next-t facts)
(tx facts triples)    ; triples [[e a v] …] -> facts', each gets its own t
(lookup facts e a)    ; -> latest v for e/a or nil
(lookup-all facts e a); -> [v …] in t order
(entity facts e)      ; -> {:attr v, …} latest per attr
(by-attr facts a)     ; -> [{:e :a :v :t} …] in t order
(as-of facts t)       ; -> facts with t' <= t
(to-db facts)         ; -> dao.db in-memory db (numeric eids, empty schema)
(query facts q & inputs) ; -> set of tuples, Datomic-style q over (to-db facts)
```

`facts` is an append-only vector. Nothing mutates in place.

### 2 — `dao.sandbox.jing`

Content-addressed, immutable, deduping store (the DaoJing role).

```clojure
(create dir)          ; -> store {:dir "/abs/path"} (creates dirs as needed)
(put! store bytes|string) ; -> {:hash "sha256:<64hex>" :size n}  (idempotent)
(get-bytes store hash)    ; -> byte[] or nil
(get-string store hash)   ; -> string or nil
(exists? store hash)      ; -> bool
(list-hashes store)       ; -> [hash …]
(manifest store)          ; -> {:version 1 :segments {hash {:size n}}}
```

On disk: `<dir>/segments/<hex-without-prefix>`. Same bytes → same hash → written once.

### 3 — `dao.sandbox.space`

Tuple space: generative writes into a writer's own log, associative reads.

```clojure
(create)                       ; -> space
(write! space writer tuple)    ; -> space'   (no recipient named; append to writer's log)
(read space writer)            ; -> [tuple …] that writer's log
(all space)                    ; -> [tuple …] all logs, write order
(match space template)         ; -> [tuple …] positional match; symbol _ is a wildcard
```

Tuples are vectors of any width. No removal: a claim is another write.

### 4 — `dao.sandbox.lease`

Pure functions over a `book` `{:leases {id lease-map}}`; no clock, no server.

```clojure
(grant book {:lease/id s :lease/holder s :lease/duration-ms n :lease/max-tenure-ms n} now) ; -> book'
(renew book id holder now)   ; -> book' (only granted + holder matches + before cap)
(release book id holder now) ; -> book'
(state book id)              ; -> "granted" | "released" | "reclaimed" | nil
(lease book id)              ; -> lease map or nil
(judge book now)             ; -> {:book book' :reclaimed [{:lease/id id :lease/cause kw} …]}
```

Reclaim causes, first that holds wins, in this order:
`:release` (holder released) → `:cap` (`now - granted-at >= max-tenure-ms`) →
`:policy` (a `:lease/policy` fn in the lease map returns truthy) →
`:silence` (`now - renewed-at > duration-ms`).
A lease already reclaimed keeps its cause and is never reclaimed twice.

### 5 — `dao.sandbox.shibi`

```clojure
(mint {:keys [issuer grantee caps secret expires-at]}) ; -> token map (see below)
(verify token secret)        ; -> boolean (sig matches)
(allows? token cap now)      ; -> boolean: verify + cap ∈ caps + not expired
(attenuate token caps secret); -> token' with a subset of caps, re-signed
(bearer token)               ; -> string (Base64 of pr-str) for stream descriptors
(from-bearer s)              ; -> token map
(sign token secret)          ; -> token with :token/sig filled (sha256 hex of (pr-str (dissoc token :token/sig) secret))
```

Token = `{:token/id string :token/issuer string :token/grantee string
:token/caps #{kw …} :token/expires-at long|nil :token/sig string}`.
`allows?` with `expires-at` in the past → false.

### 6 — `dao.sandbox.code`

```clojure
(compile-source src)          ; -> ast via yang.python/compile
(def->lambda src)             ; "def f(x): return x + 1" -> {:name 'f :ast <lambda ast>}
(program-ast defs expr)       ; defs: ["def f…" "def g…"] expr: "g(5)"
                              ; -> single ast: nested lambda applications, verified pattern
(ast-datoms ast)              ; -> (yin.vm/ast->datoms ast)
(ast-hash ast)                ; -> "sha256:…" (deterministic for the same ast)
(functions datoms)            ; -> [{:name "f" :params ["x"] :eid <n>} …]
(find-references datoms name) ; -> [{:eid <n> :type kw} …] (ast nodes that name it)
(round-trip ast)              ; -> ast via datoms->ast (for the datom-native claim)
```

`program-ast` `["def f(x): return x + 10" "def g(x): return f(x) * 2"]` `"g(5)"` must produce
an AST that evaluates to `30` on `yin.vm.semantic`. Test that.

### 7 — `dao.sandbox.engine`

```clojure
(create)                      ; -> engine state map (see below)
(eval-ast engine ast)         ; -> engine'
(eval-source engine src)      ; -> engine' (compile + eval-ast)
(eval-program engine defs expr) ; -> engine' (program-ast + eval-ast)
(value engine)                ; -> last value
(status engine)               ; -> :ok | :error | :empty
(error-message engine)        ; -> string or nil
(output engine)               ; -> [string …] captured stdout since create
(bind engine sym v)           ; -> engine' (scalar host binding, merged into :env)
(bindings engine)             ; -> {sym v}
```

Engine map: `{:engine/vm <yin vm> :engine/value v :engine/status :ok|:error :engine/error s
:engine/output [s …] :engine/env {sym v}}`.

Must capture `print(...)` calls: install a custom `print` primitive that appends to the
engine's output **and** returns nil. A compile failure or VM exception must set `:engine/status
:error` with the message — not throw.

### 8 — `dao.sandbox.snapshot`

Replay-based semantic snapshot stored in DaoJing (a manifest of what was run), not a raw VM image.

```clojure
(snapshot! jing {:defs [src …] :expr s :value v :created-at ms}) ; -> {:snapshot/hash h :snapshot/size n}
(manifest jing hash)          ; -> the stored manifest map
(restore jing hash)           ; -> manifest map
(verify jing hash)            ; -> boolean (manifest bytes hash to hash)
```

### 9 — `dao.sandbox.events` — the 7-op DaoStream contract

A thin 7-operation facade over real `dao.stream` transports (ringbuffer). Reading never consumes.

```clojure
(create! {:capacity n|null :identity "…"}) ; -> handle
(attach! descriptor)       ; -> handle (same-process registry lookup by :dao.stream/identity)
(descriptor handle)        ; -> {:dao.stream/type :sbx.event :dao.stream/identity "…"}  (portable data)
(cursor handle)            ; -> cursor (start position 0)
(next! handle cursor)      ; -> {:outcome :ok :value v :cursor c'} | {:outcome :blocked}
                           ;    | {:outcome :gap} | {:outcome :ended}
(append! handle v)         ; -> {:outcome :ok :position n} | {:outcome :full}
(close! handle)            ; -> {:outcome :ok}
(to-vector handle)         ; -> [v …] all currently available values (cursor 0 → end)
```

### 10 — `dao.sandbox.api`

Request/response ops over `dao.stream.apply`. Transport-agnostic: it takes two stream objects.

```clojure
(make-pair)                 ; -> {:request <stream> :response <stream>} (ringbuffers)
(send-request! pair op args); -> request-id
(serve-once! pair handler state) ; handler: (fn [state op args] -> [state' result])
                                 ; reads one request, appends a response, returns state'
(await-response pair request-id)  ; -> response value (reads response stream cursor 0..)
```

`request`/`response` shape must use `dao.stream.apply` (`request?`, `response?`, `request-id`,
`response-value`).

### 11 — `dao.sandbox.server`

```clojure
(start! {:port p :handler handler :state state}) ; -> server (dao.stream.ws/listen! underneath)
(stop! server)                                   ; -> :stopped
(connect! "ws://host:port")                      ; -> client
(call client op args)                            ; -> response value
```

Uses `dao.stream.ws/listen!` / `connect!`; frames are transit or pr-str. HTTP is a boundary, not
a special case: the server is an adapter over DaoStream. Keep it small and tested on localhost.

### 12 — `dao.sandbox.runtime` — the sandbox itself

```clojure
(create {:name "alpha" :owner "me" :dir "…" :now ms}) ; -> sandbox
(put-file sandbox path source)                         ; -> sandbox'
(eval-expr sandbox expr)                               ; -> [sandbox' result]
   ; result = {:status :ok|:error :value v :error s :output [s …]}
(eval-expr sandbox expr {:token t})                    ; with a Shibi token: needs :sandbox/eval
(snapshot! sandbox)                                    ; -> [sandbox' {:snapshot/hash h}]
(restore sandbox hash)                                 ; -> [sandbox' {:snapshot/hash h}]
(output sandbox)                                       ; -> [string …]
(functions sandbox)                                    ; -> [{:name :params} …]
(facts sandbox)                                        ; -> fact vector
(close sandbox)                                        ; -> sandbox'
(renew-lease sandbox now)                              ; -> sandbox'
(lease-state sandbox now)                              ; -> "granted" | "reclaimed" | nil
```

Sandbox map (at least): `{:sandbox/name … :sandbox/owner … :sandbox/status :open
:sandbox/files {"main.py" src} :sandbox/engine <engine> :sandbox/jing <store>
:sandbox/space <space> :sandbox/events <events handle> :sandbox/lease <lease id>
:sandbox/lease-book <book> :sandbox/facts <facts> :sandbox/defs [src …]}`.

Behaviour: `eval-expr` compiles the files' `def`s + the expression with `code/program-ast`, runs
`engine/eval-program`, appends an `:eval/*` fact, appends `:out/text` facts for stdout, and
returns the updated sandbox + result. `:sandbox/status` `:reclaimed` after `lease/state` judge.

### 13 — `dao.sandbox.render`

```clojure
(frame lines)       ; -> PostGraphics-style frame program (plain data) for lines of output
(frame-lines frame) ; -> [string …] (inverse, for tests)
(render-text lines) ; -> string for a plain terminal
```

### 14 — `dao.sandbox.trace`

```clojure
(capture f)        ; -> [result trace-events] : run f with yin telemetry on, collect events
(steps trace)      ; -> count
(trace-datoms trace); -> datoms [e a v t m] recording steps
(summary trace)    ; -> {:steps n :events [ … ]}
```

Uses `yin.vm.telemetry` (install via `:telemetry {:stream <ringbuffer> :vm-id :sandbox}`) and
`dao.stream` to read the telemetry stream.

### 15 — `dao.sandbox.cli` and acceptance

`cli/-main` commands: `demo` (the whole story, prints results), `eval "<python>"`,
`snapshot`, `query`; plus `(demo)` returning a summary map so tests can assert.

`test/dao/sandbox/accept.clj` (ns `dao.sandbox.accept-test`, run with `-n dao.sandbox.accept-test`):
an end-to-end test exercising the chain: create sandbox → put `main.py` with defs → eval expr
that calls them → eval again (state persists via defs) → snapshot → restore into a new sandbox
→ lease renew + expire → judge reclaims with `:silence` → token denied without `:sandbox/eval`
and allowed with it → events cursor reads output → space task post/claim → jing dedupe →
facts query finds the eval → render frames the output.

---

## 4. Definition of done

* `clojure -M:test` runs every `dao.sandbox.*-test` namespace with **0 failures, 0 errors**.
* No namespace requires JRuby/JS/Dart — JVM `.clj` only.
* Each module's public API matches the signatures above (runtime/cli depend on them).
