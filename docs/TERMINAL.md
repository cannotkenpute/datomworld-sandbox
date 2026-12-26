# dao.sandbox terminal — build contract

> **Legacy backend.** This tab runs commands inside the session's **Docker sandbox container**
> — it is part of the legacy CPython compatibility adapter, not the yin.box runtime. dao.sandbox
> now links directly with [yin.box](https://github.com/cannotkenpute/yin-box) (Yin.VM, no Docker);
> the terminal and this document remain only until the CPython backend is retired. See
> [ARCHITECTURE.md](ARCHITECTURE.md).

A terminal tab in the web IDE where a session's owner runs **basic Linux commands** and
**installs packages from external sources**, executed inside the session's existing
**Docker sandbox container** — never on the host.

**All agents: read §0 first. Then read your own module in §2 (backend) or §3 (frontend).**

---

## 0. Environment & verified ground truth (all agents)

| | |
|---|---|
| Project root | `/home/kshen/Documents/projects/datomworld-sandbox` |
| Clojure CLI | `/home/kshen/.local/bin/clojure` (NOT on PATH) |
| Datom.World checkout (read-only) | `/home/kshen/.gemini/antigravity/scratch/datomworld` — do not edit |
| One test ns | `cd <root> && ~/.local/bin/clojure -J-Xmx700m -M:test -n dao.sandbox.<name>-test` |
| All tests | `cd <root> && ~/.local/bin/clojure -J-Xmx1g -M:test` |
| Existing controller | `resources/box.py` (438 lines) — the trusted Docker controller, invoked as `/usr/bin/python3 -I resources/box.py` with a JSON request on stdin, prints one JSON response on stdout |
| Existing Clojure wrapper | `src/dao/sandbox/python.clj` — `(controller request)`, `(evaluate session code path)`, `(stop! session)` |
| Existing container image | `python:3.12-slim@sha256:df5f432ededef71dda688441d1e57f631b2427541ac6cce5cf65da41745d3f76`, running in this environment (Docker 25.0.2, `/usr/bin/docker`, user in `docker` group) |
| Web server | `src/dao/sandbox/web.clj` (`clojure -M:web <port>`), static from `resources/public/`, REST at `/api/*` |

### Verified container facts (measured on the live container; do not re-derive)

* Container name: `dao-py-<uuid>`, created by `box.py` `main()` with
  `--read-only --cap-drop=ALL --security-opt=no-new-privileges --pids-limit=64 --memory=768m
  --memory-swap=768m --shm-size=1m --init --network=none --user=65532:65532 --cpus=<n>
  --tmpfs=/tmp:size=8m,mode=1777 --tmpfs=/work:uid=65534,mode=0700,size=<mb>m
  --tmpfs=/deps:uid=65533,mode=0755,size=384m,exec -w / -e HOME=/work -e TMPDIR=/work`.
  Its default command is `sleep 86400`; guest runs use `docker exec -i -u 65534:65534 -w /work`.
* `id` inside as 65534: `uid=65534(nobody) gid=65534(nogroup)`.
* `/work` is owned by 65534 and writable; `/deps` is `65533:root 0755` (the guest cannot
  write `/deps`, the installer container `dao-py-<uuid>-pip` writes into it through a second
  `docker exec -u 65533:65533 … tar -C /deps/site -xf -` pipe).
* Only `/work` (tmpfs, `storageMb`), `/deps` (tmpfs 384m) and `/tmp` (tmpfs 8m) are writable;
  the root filesystem is read-only.
* `python3.12-slim` has `python` + `sh` + coreutils (`ls`, `cat`, `rm`, `mkdir`, `touch`,
  `echo`, `head`, `tail`, `grep`, `sed`, `awk`, `pwd`, `cp`, `mv`, `find`, `env`, `date`…),
  **no `curl`, no `wget`, no `git`, no `man`**. `pip` is present (`python -m pip`).
* **`PYTHONPATH=/deps/site` is respected by `python -c` but NOT by `python -I`** (isolated mode
  ignores `PYTHON*` env vars). Installed wheels live in `/deps/site`.
* Outbound network: the guest container runs `--network=none`; the **installer** container
  (`dao-py-…-pip`) is networked and only talks to PyPI. Host can reach `https://pypi.org/simple/`
  (HTTP 200).

### Hard rules (all agents)

1. **Only create/edit the files assigned to you.** Never edit `deps.edn`, `docs/TERMINAL.md`,
   `resources/box.py`, `src/dao/sandbox/python.clj`, or another agent's files — they write in
   parallel. The terminal routes through **`dao.sandbox.term`**, a new namespace, not through
   `python.clj`.
2. Backend: JVM Clojure `.clj` in `src/dao/sandbox/`, test in `test/dao/sandbox/`.
   Frontend: vanilla JS, **classic scripts** (no `import`/`export`, no npm, no CDN), attached to
   `window.SBX` (namespace object from `store.js`).
3. Python (controller side) lives in `resources/term.py` — a new trusted controller script.
   **Never run guest code with host Python.**
4. Offline for the frontend: only same-origin `/api/...`.
5. If an existing API disagrees with this doc, trust the source and say so in your report.
6. Run your tests yourself and report the exact output (`Ran N tests … 0 failures`).

### Existing APIs you may call

| ns | API |
|---|---|
| `dao.sandbox.python` | `(evaluate session code path)` → `[session' result]`; `(stop! session)`; private `(controller request)` → map. `session` keys: `:python-name` (container name), `:python-active`, `:python-packages`, `:cpuCores`, `:storageMb`, `:runtime`, `:sandbox {:sandbox/files {path src}}` |
| `dao.sandbox.service` | session map has `:id`, `:name`, `:token`, `:python-name`, `:python-active`, `:python-packages`, `:cpuCores`, `:storageMb`, `:lease`, `:last-touch`; ops are `(op-* state …)` returning `[state' result]` where `result` is `{:status "ok"|"error" :data {…}}` |
| `dao.sandbox.web` | `(service-call state-atom 'op-foo [args …])`; `(json-response status map)`, `(ok-response map)`, `(err-response status code msg)`, `(token-of req)`, `(json-body req)`; `api-route` cond-chain; `op-create`, `op-get`, `op-put-file`, `op-eval`, `op-run` as models |
| `dao.sandbox.shibi` | `(allows? token cap id now)`; caps `:sandbox/read :sandbox/eval :sandbox/write :sandbox/snapshot :sandbox/lease` |

---

## 1. What the terminal is

* In the web IDE, a **Terminal** tab sits beside Console/REPL (`#terminal-panel`).
* The user types a command line (`ls -la`, `cd /work`, `python hello.py`, `pip install requests`,
  `curl https://example.com`…), presses Enter, and sees the output in a scrollable log.
* Every command runs **inside the session's Docker container** (the CPython one) as uid 65534
  with cwd tracked per session. The host never executes guest commands.
* **Package installs from external sources** are first-class: `pip install <pkg>[==ver] …`
  uses the *networked* installer container (pip wheel-only, `--target /deps/site`), then the
  installed tree is streamed into the guest's `/deps/site` (tmpfs) exactly like `box.py:install`.
  The install is recorded on the session (`:python-packages`) so subsequent Python runs see it.
* A small **command allowlist** is enforced host-side before anything reaches the container:
  a command not on the list is refused with a clear message (not passed to `docker exec`).
  Allowed: `ls cat cp mv rm mkdir rmdir touch echo head tail wc grep sed awk sort uniq cut
  tr find pwd cd env date which python python3 pip pip3 sh bash true false test printf tee
  xargs chmod chown ln readlink realpath stat file diff tar gzip gunzip unzip curl wget
  git node npm make uname whoami id export` — anything else → `{"status":"error","error":
  "command not allowed: <name>"}`.

---

## 2. Backend modules

### A — `resources/term.py` — the trusted terminal controller

Stand-alone script, stdlib only, Python 3.10+. Invoked exactly like `box.py`:
`/usr/bin/python3 -I resources/term.py` with **one JSON object on stdin**, prints **one JSON
object on stdout**, exit 0 even for handled errors (a crash may exit non-zero; the Clojure side
must decode stdout-or-error).

Request (all fields optional except `name` and `op`):

```json
{"op": "exec", "name": "dao-py-<uuid>", "command": "ls -la", "cwd": "/work",
 "cpuCores": 1, "timeout": 15}
{"op": "install", "name": "dao-py-<uuid>", "packages": ["requests==2.32.3"], "cpuCores": 1}
{"op": "stop", "name": "dao-py-<uuid>"}
```

Response:

```json
{"status": "ok", "stdout": "...", "stderr": "...", "exitCode": 0, "cwd": "/work", "timedOut": false, "ms": 84}
{"status": "error", "error": "command not allowed: vim", "exitCode": 126, "stdout": "", "stderr": "", "cwd": "/work", "timedOut": false}
```

`op: "exec"` behaviour:
* Validate `name` matches `^dao-py-[a-f0-9-]{36}$`; validate `command` is a non-empty string
  ≤ 4000 chars; validate `cwd` is an absolute path under `/work` (normalise `..`; default
  `/work`).
* **Allowlist check** (the same list as §1) in `term.py` *and* in Clojure. Parse the command's
  first token: strip leading `VAR=value` assignments, handle `a && b`, `a; b`, `a | b`,
  `a || b` by checking **every** segment's first token. Reject if any segment is not allowed.
* Run the command in the guest container as the guest user, via
  `docker exec -i -u 65534:65534 -w <cwd> <name> sh -c <command>`, capturing stdout and stderr
  separately, with a hard wall-clock `timeout` (default 15 s, clamp 1–60). On timeout: kill the
  child, `docker exec -u 65534:65534 <name> python -I -c "import os,signal; os.kill(-1, signal.SIGKILL)"`
  (same as `box.py:terminate_jobs`) and return `timedOut: true`.
* `cd <dir>` is handled host-side: if the command is exactly `cd` or `cd <path>`, resolve the
  path against the current `cwd` (only under `/work`; `~` → `/work`), verify it exists in the
  container (`docker exec … test -d <path>`), and return `{"status":"ok","stdout":"","cwd":new,
  "exitCode":0}`. If the dir doesn't exist → `{"status":"error","error":"cd: no such directory:
  <path>","exitCode":1,"cwd":old}`.
* Never write files to the host; only stdout/stderr strings come back (cap each at 64 KiB,
  truncate with a `…[truncated]` marker).

`op: "install"` behaviour:
* `packages` must be a non-empty list of ≤ 20 strings matching `^[A-Za-z0-9][A-Za-z0-9_.+!<>=~,\[\]* -]{0,255}$`
  (same shape as `box.py`'s validation); otherwise `{"status":"error","error":"invalid package
  specification: …"}`.
* Do the **exact** `box.py:install` dance: clear `/deps/site` (`docker exec -u 65533:65533
  <name> python -I -c "import shutil,os; shutil.rmtree('/deps/site',ignore_errors=True);
  os.mkdir('/deps/site')"`), run a disposable networked installer container
  `--name <name>-pip` with the same flags as `box.py` (`BASE` list + `--cpus=1
  --user=65533:65533 --tmpfs=/tmp:size=512m <IMAGE> sh -ec 'python -I -m pip install --isolated
  --disable-pip-version-check --no-cache-dir --only-binary=:all: --retries 1 --timeout 12 -q
  --target /tmp/site -- "$@" >&2 && tar -C /tmp/site -cf - .' pip <packages>`), pipe its
  stdout tar into `docker exec -i -u 65533:65533 <name> tar --no-same-owner -C /deps/site -xf -`,
  always `docker rm -f <name>-pip` in a `finally`. Timeout 90 s for the whole install.
* On success: `{"status":"ok","packages":[…],"installed":[<what pip wrote — the package names
  as given, normalised `name==version` when pip printed it, else the given string>],
  "stdout": <last 4 KiB of pip stderr>, "exitCode": 0}`. On pip failure:
  `{"status":"error","error": <last 2 KiB of pip stderr>, "exitCode": 1, "packages": []}`.
* `op: "stop"`: `docker rm -f <name>`; `{"status":"ok"}`.

`python -I` note: the guest's `python -c` run by `box.py` uses `-I`, so the *resolver* must add
`/deps/site` to `sys.path` explicitly (or the guest runner does). For the **terminal** this is
moot: the user's `pip install` writes `/deps/site` and `python -c "import x"` run through
`sh -c` gets `PYTHONPATH=/deps/site` from the environment of the exec (`docker exec -e
PYTHONPATH=/deps/site`). Add `-e PYTHONPATH=/deps/site` to every `docker exec` in `term.py`.

Write **`test/python/test_term.py`** (stdlib `unittest`): unit-test the allowlist parser
(`a && b`, `FOO=1 ls`, `ls | grep x`, rejects `vim`, `rm -rf /` is allowed but
`..`-escape paths rejected), the cwd resolver, and the package-list validator — all **without
Docker** (pure functions). Then a `@unittest.skipUnless(os.environ.get("DAO_DOCKER_TEST"), …)`
integration test: `ls /work` in a throwaway container, `cd /tmp` refuses, `pip install
colorama==0.4.6` lands in `/deps/site` and `python -c "import colorama; print(colorama.__version__)"`
prints `0.4.6`. Run: `/usr/bin/python3 -B -m unittest discover -s test/python -p 'test_term.py'`.

### B — `dao.sandbox.term` — `src/dao/sandbox/term.clj` (+ `test/dao/sandbox/term_test.clj`)

Pure Clojure facade over `term.py`. No knowledge of sessions or HTTP.

```clojure
(ns dao.sandbox.term
  "Host-side terminal: allowlist, path rules, and the term.py controller call.
   Guest commands never run on the host.")

(def allowed-commands #{…the §1 list…})

(defn parse-segments
  "Split a command line into simple commands by && || ; | (not inside quotes).
   Returns [{:head \"ls\" :args …}] or throws {:code :bad-command}.")
  [command])

(defn check-command
  "{:ok true} | {:ok false :error \"command not allowed: vim\" :exit 126}."
  [command])

(defn normalise-cwd
  "Resolve `path` against `cwd`, keeping it under /work; `~` → /work.
   Returns {:ok true :cwd \"/work/x\"} | {:ok false :error \"path escapes /work\"}."
  [cwd path])

(defn exec!
  "Run a shell line in the session's container.
   (exec! {:name \"dao-py-…\" :command \"ls\" :cwd \"/work\" :timeout 15})
   -> {:status :ok|:error :stdout s :stderr s :exit-code n :cwd s :timed-out bool :ms n
       :error s}  (never throws)"
  [req])

(defn install!
  "(install! {:name \"dao-py-…\" :packages [\"requests==2.32.3\"]})
   -> {:status :ok|:error :packages [..] :installed [..] :stdout s :error s :exit-code n}"
  [req])

(defn stop! [name])                     ; docker rm -f, best effort
(defn available? []                     ; docker + term.py reachable? -> boolean
```

* `exec!` / `install!` call `/usr/bin/python3 -I resources/term.py` with the JSON request on
  stdin (like `python.clj`'s `controller`), parse the single JSON line, keywordise it. A
  non-zero exit or unparseable output → `{:status :error :error "terminal controller: …"}`.
* `check-command` is enforced **before** the controller is called (defence in depth; `term.py`
  enforces it too).
* `normalise-cwd`: reject absolute paths outside `/work`, `..` that climbs above `/work`,
  NUL bytes, and anything longer than 512 chars.
* Tests (no Docker): allowlist accept/reject table, segment parser (quotes, pipes, `&&`,
  `FOO=1 ls`), cwd rules (`cd ..` from `/work` → `/work`, `/etc` → refused, `~` → `/work`),
  `available?` returns a boolean.
  If `DAO_DOCKER_TEST=1` and a container is provided, an optional test runs `exec!` `ls /work`.

### C — `dao.sandbox.service` — `op-terminal` / `op-install-packages` (edit `service.clj` only for these two ops, at the end of the file; do not touch other functions)

Add to `src/dao/sandbox/service.clj` (append — keep every existing line):

```clojure
;; terminal -------------------------------------------------------------------

(defn op-terminal
  "Run one shell line in the session's container. Cap :sandbox/eval (owner or a
   shared eval token). Does not start the container: a session that has never
   run has no container yet -> error \"run a Python file first to start the sandbox\"."
  [state id command cwd bearer])   ; -> [state' {:status "ok"|"error" :data {...}}]

(defn op-install-packages
  "pip install packages into the session's /deps/site; records :python-packages.
   Cap :sandbox/eval."
  [state id packages bearer])      ; -> [state' {:status "ok"|"error" :data {...}}]
```

* Both use the existing `(check state id bearer :sandbox/eval now)` (it calls
  `allows-bearer?` and returns `[session nil]` or `[nil error]` — error maps already shaped as
  `{:status "error" :error "capability denied" :code "denied"}`). Return `[state error]` when
  the error is non-nil.
* Session must be open and have `:python-name`; if `:python-active` is false the container was
  never created → error `"run a Python file first to start the sandbox"`.
* `op-terminal`: call `(term/exec! {:name (:python-name s) :command command :cwd (or cwd "/work")
  :timeout 15})`. On `:ok` store `(:cwd result)` on the session (`:term-cwd`) and return
  `{:status "ok" :data {:stdout .. :stderr .. :exitCode .. :cwd .. :timedOut .. :ms ..}}`.
  On error return `{:status "error" :error (:error result) :data {:exitCode .. :cwd ..}}`.
  Touch `:last-touch` (the lease renews on activity, see the existing ops).
* `op-install-packages`: call `(term/install! {:name (:python-name s) :packages packages})`;
  on ok `(assoc s :python-packages (vec (concat (or (:python-packages s) []) (:installed r))))`
  (dedupe, keep order) and touch. Return the result map.
* Append tests to `test/dao/sandbox/service_test.clj` in a **new** `deftest` named
  `terminal-ops`: with a fake session (no Docker) check: cap denied without a token; eval cap
  accepted when a token is present; a session without `:python-name` errors with the
  "run a Python file first" message; with a fake `:python-name` and no Docker, `op-terminal`
  returns a clean error map (never throws). Use `with-redefs` on `term/exec!`/`term/install!`
  for the success path and assert the session's `:term-cwd`, `:python-packages`, `:last-touch`.

### D — `dao.sandbox.web` — routes (edit `web.clj`; add only the new ops + routing lines)

Add, next to the other ops:

```clojure
(defn- op-terminal [state-atom sid token req])       ; POST /api/sessions/:id/terminal
(defn- op-install-packages [state-atom sid token req]); POST /api/sessions/:id/install
```

Routes, in the `action` cond of `api-route` (the `(= 3 (count parts))` block):

| Method | Path | Body | 200 |
|---|---|---|---|
| POST | `/api/sessions/:id/terminal` | `{"command": "ls -la", "cwd": "/work"}` | `{"status":"ok","stdout":"…","stderr":"…","exitCode":0,"cwd":"/work","timedOut":false,"ms":84}` |
| POST | `/api/sessions/:id/install` | `{"packages": ["colorama==0.4.6"]}` | `{"status":"ok","packages":[…],"installed":[…],"stdout":"…","exitCode":0}` |

* Both pass `(token-of req)`; missing/blank `command` or `packages` → 400 `bad_request`
  ("command is required" / "packages is required").
* The response is exactly the `:data` map of the service result with `"status"` `"ok"`, or
  `{"status":"error","error":…,"code":…}` via the existing `error-response`.
* `op-terminal` also returns `"cwd"` even on error (the unchanged cwd).
* Append tests to `test/dao/sandbox/web_test.clj` in a new `deftest` `terminal-routes`:
  400 on missing command, 400 on missing packages, 403 when the token is absent (the existing
  harness creates a session and posts to `/api/sessions/:id/terminal`).

### E — `test/dao/sandbox/term_e2e_test.clj` — end-to-end through the real HTTP API

New test ns `dao.sandbox.term-e2e-test`. Start the real server on an ephemeral port
(`dao.sandbox.web/start! {:port 0}` → `{:port …}`), `POST /api/sessions` to create a session,
then use `java.net.http.HttpClient` (as `web_e2e_test.clj` does) to:
1. `POST /api/sessions/:id/terminal` with `{"command":"ls /work"}` on a session that never ran →
   `{"status":"error","error":"run a Python file first to start the sandbox"}`.
2. `POST /api/sessions/:id/terminal` with `{"command":"vim x"}` → error "command not allowed: vim",
   exitCode 126 (allowlist, host-side, no Docker needed).
3. `POST /api/sessions/:id/install` with `{"packages":[]}` → 400.
4. If `DAO_DOCKER_TEST=1`: put `main.py` `print("hi")`, run it (creates the container), then
   terminal `echo hello > /work/t.txt && cat /work/t.txt` → stdout `hello\n`; `cd /etc` →
   error; `install` `colorama==0.4.6` → `python -c "import colorama; print(colorama.__version__)"`
   → `0.4.6`; close.
The Docker part must be **skipped** (not failed) when the env var is unset.

---

## 3. Frontend

### F — `resources/public/js/terminal.js` (+ wiring in `index.html`, `css/app.css`)

Classic script exposing `window.SBX.terminal`:

```js
SBX.terminal = {
  init(),                      // bind DOM; no-op if #terminal-panel missing
  show(), hide(), toggle(),    // switch the console/terminal tab group
  append(text, kind),          // kind: out|err|info|cmd
  clear(),
  run(command),                // POST /api/sessions/:id/terminal {command, cwd}
  install(packages)            // POST /api/sessions/:id/install {packages}
};
```

* DOM contract (you own these ids; `index.html` is yours to edit for the tab):
  - `#terminal-panel` inside `#console-panel` area or as its own `<section>`; tab strip
    `#console-tabs` already has spans "Output" and "REPL" — add `<span class="console-tab"
    id="tab-terminal">Terminal</span>` and a `#terminal-panel` sibling of `#console-output`.
  - `#terminal-output` (role="log"), `#terminal-input` (`<input>`), `#btn-terminal-run`
    (button), `#terminal-clear` (button), `#terminal-cwd` (span showing `/work`).
* Behaviour: Enter runs the line; the prompt shows the current cwd; `cd` updates the prompt;
  `install` is typed as `pip install X` and routed to `/install` when the line starts with
  `pip install` (and the rest parsed as space-separated package specs, max 20); everything else
  goes to `/terminal`. Errors render in the `err` kind. While a request is in flight show
  `running…` and disable the input; re-enable in `finally`.
* Uses `SBX.store` for `sessionId`/`token` (same as `console.js`) and `fetch` with
  `Authorization: Bearer <token>`. Do not touch other JS files except `index.html`,
  `app.css`, and `api.js` if you need a helper (append only).
* `index.html`: add the Terminal tab + panel; add `<script src="/js/terminal.js"></script>`
  after `console.js`; `app.css`: append `.terminal-*` rules consistent with the existing
  warm-paper theme (`--panel`, `--border`, `--text`, `--muted`, `--accent`, monospace for
  output; the log area scrolls; no new fonts).
* Test with `node --check resources/public/js/terminal.js`.

### G — `resources/public/js/terminal.js` e2e (in the e2e test E, optional)

The e2e test may fetch `/js/terminal.js` and assert it is served with 200; no browser is
required for the test.

---

## 4. Definition of done

* All new tests pass (`dao.sandbox.term-test`, `dao.sandbox.term-e2e-test`,
  `dao.sandbox.service-test` `terminal-ops`, `dao.sandbox.web-test` `terminal-routes`,
  `test/python/test_term.py`), and the full `clojure -M:test` shows 0 failures / 0 errors.
* `node --check resources/public/js/terminal.js` clean.
* Report: files written, exact test command + pass line, any deviation from this doc.
