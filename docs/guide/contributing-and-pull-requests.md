# Contributing and pull requests

Contributions are welcome. This page covers the repo layout, a local dev setup, how to run the tests, the conventions the code follows, and what a good pull request looks like.

## Repositories

| Repo | What lives there |
|---|---|
| [cannotkenpute/datomworld-sandbox](https://github.com/cannotkenpute/datomworld-sandbox) | the IDE: `web.clj` (HTTP), `service.clj` (sessions/caps/leases), `runtime.clj`, the browser frontend under `resources/public/`, docs in `docs/` |
| [cannotkenpute/yin-box](https://github.com/cannotkenpute/yin-box) | the runtime: manifests, the `python.box` image, language frontends on Yin.VM |
| [cannotkenpute/dao-sandbox-node](https://github.com/cannotkenpute/dao-sandbox-node) | resource provider node (Node 18+) |

Branches in `datomworld-sandbox`: `main` is the integration branch (features arrive via pull requests — the last two were `yin.box` PRs), and `yin.box` is the active feature branch (multi-language Yin.VM frontends, provider contracts, encrypted vault, escalation). Fork or branch from `main` unless you are continuing work that targets `yin.box`.

## Local setup

Needs Linux, a JDK (21 recommended) and the [Clojure CLI](https://clojure.org/guides/install_clojure). The Yin.VM path needs nothing else; Docker + `/usr/bin/python3` (3.10+) only for the legacy CPython adapter (full Python, Tkinter, Terminal tab).

```sh
git clone https://github.com/cannotkenpute/datomworld-sandbox.git
cd datomworld-sandbox
# deps.edn points at two local checkouts — fix BOTH paths for your machine:
#   datomworld/datomworld  {:local/root "/absolute/path/to/datomworld"}
#   yinbox/yinbox          {:local/root "/absolute/path/to/yin-box"}
clojure -M:web 8193        # → http://127.0.0.1:8193
```

`{local/root ...}` paths committed in `deps.edn` are machine-specific — do **not** include a path change in a PR; mention it in the PR description instead.

Optional extras:

```sh
docker pull python:3.12-slim@sha256:df5f432ededef71dda688441d1e57f631b2427541ac6cce5cf65da41745d3f76
docker build -t dao-python-tk:3.12 resources/tk     # Tkinter viewer
ollama pull qwen2.5-coder:0.5b-base                 # inline completions (server at 127.0.0.1:11434)
```

## Code map

| File | Responsibility |
|---|---|
| `src/dao/sandbox/web.clj` | the HTTP server and JSON routes (`op-*` handlers); serves `resources/public/` |
| `src/dao/sandbox/service.clj` | capabilities, leases, sessions; the `:yin` branch of `do-eval` (fallback, escalation) |
| `src/dao/sandbox/languages.clj`, `modules.clj`, `pyfront.clj` | the Yin.VM frontends (clj/cljc/php/py) and the per-run import allowlist |
| `src/dao/sandbox/yinbox.clj`, `engine.clj`, `worker.clj`, `isolation.clj` | the yin.box/runtime boundary and the worker isolation layer |
| `src/dao/sandbox/contracts.clj` | reads provider nodes (`DAO_SANDBOX_PROVIDER`), merges catalogues |
| `src/dao/sandbox/lease.clj`, `vault.clj`, `master.clj` | lease windows, the encrypted file vault, the development master key |
| `resources/public/js/*.js` | classic `SBX.*` scripts: `app.js` (boot, init), `files.js`, `store.js`, `api.js`, `lease.js`, `providers.js`, `settings.js`, `crypto.js`, `tk.js`, … |
| `resources/public/index.html`, `css/app.css` | the page and its styles |
| `resources/box.py`, `resources/guest.py` | host controller and in-container guest for the CPython/Docker adapter |

Architecture background: `docs/ARCHITECTURE.md` (the IDE/runtime split), `docs/DAOLEASE-v0.2.md` (contracts), `docs/WEB.md` (frontend and DOM contract), `docs/ENCRYPTED_FILES.md`.

## Tests

```sh
# targeted Clojure namespaces (fast) — run these while developing
clojure -M:test -n dao.sandbox.service-test
clojure -M:test -n dao.sandbox.languages-test
clojure -M:test -n dao.sandbox.vault-test -n dao.sandbox.web-vault-test -n dao.sandbox.encrypted-files-test

# the whole Clojure suite
clojure -M:test
# live integrations (Docker image / Ollama required)
DAO_DOCKER_TEST=1 DAO_OLLAMA_TEST=1 clojure -M:test

# Python unit tests
/usr/bin/python3 -B -m unittest discover -s test/python

# end-to-end probe against a running origin (create, run/eval each language, error cases)
python3 test/yin_lan.py http://127.0.0.1:8193
```

Guidelines for tests in a PR:

- Add a **targeted test** for the behaviour you changed, in the namespace that owns it (`service-test`, `languages-test`, `vault-test`, …). One good test in the right namespace beats a broad smoke pass.
- `test/yin_lan.py` is the contract for the live `:yin` session: six run/eval cases that must print `42`, and error cases that must stay **errors** (`example.xyz`, `import os`, `#=(+ 1 2)`). If your change touches the fallback, the allowlist or the frontends, run it against a live server and say so in the PR.
- Never report a suite as passing from a partial log. Run the whole namespace; if a run times out, say which case was unverified.

## Conventions

- **Clojure**: build conditional maps with `cond->` or a single `(assoc m :k v)`. `assoc` with an odd number of args compiles and throws at runtime (`IllegalArgumentException: assoc expects even number of arguments`), which the HTTP handler turns into `{"status":"error","error":"internal error","code":"internal"}` — check the JVM log for the real exception. `(vec x :contracts)` in a `let` is the same trap; write `(vec (:contracts x))`.
- **Frontend**: classic scripts, no build step. A new `resources/public/js/<name>.js` needs **both** a `<script>` tag in `index.html` **and** a `callInit('<name>')` in `app.js`'s `initModules()` — otherwise the module is loaded by nothing (this silently disabled the encrypted vault once, while server tests still passed). The store is flat: `SBX.store.get().sandbox`, `.lease`, `.sessionId`, `.files` — there is no `store.session` key.
- **HTTP**: `raw()` in `api.js` is the only place that builds `/api/...` URLs; it prefixes them from `<meta name="sbx-base">`, which keeps the IDE working under a path prefix. Don't build URLs elsewhere.
- **Errors**: an eval that ran and failed is **200 with `"status":"error"`** — check both the HTTP status and the JSON body. Rename conflicts are `409`.
- **Don't hard-couple new features to Docker.** Docker is being retired; push execution behind the DaoCompute seam (`yinbox.clj`, `languages.clj`, `modules.clj`). Keep resource limits as data.
- **The fallback regex** (`yin-unsupported-re` in `service.clj`) must match only Yin.VM's own subset signal (`unsupported python feature`). `No Yin.VM module named …` (allowlist) and `No Yin.VM frontend for …` (extension check) are deliberate errors and must stay errors.
- **No secrets in the tree**: the developer master key lives outside the repo (`~/.config/dao-sandbox/master.key`); never commit it, an API key, or a share token. `README.md` and the docs describe the master key as a development backdoor, not a security boundary — keep that honesty.
- **Docs belong with the change**: a new route/env var/UI surface goes into `README.md` or the relevant `docs/*.md` in the same PR, and this wiki page is updated when behaviour changes.

## Pull request checklist

Before opening a PR:

- [ ] Branch is based on the current `main` (or on `yin.box` if continuing that work); commits are small and have a clear subject (`fix …`, `add …`, `docs: …`).
- [ ] `git diff` contains only the intended files — no `deps.edn` local-path edits, no generated files, no credentials.
- [ ] The targeted Clojure namespace(s) for the change pass, and the PR body says which ones you ran and their result.
- [ ] For runtime/fallback/allowlist changes: `python3 test/yin_lan.py <origin>` against a live server, result pasted.
- [ ] Frontend changes verified in a browser (open the page, `Object.keys(window.SBX)`, the flow you touched), not only by curl.
- [ ] Docs updated (`README.md` / `docs/`): new routes, env vars, UI controls, limits.

Then open the PR with:

1. **What and why** — the problem, the approach, the user-visible effect.
2. **How to test it** — the exact commands or UI steps you ran, and what they returned.
3. **Screenshots** for UI changes (before/after if it is visual).
4. **Risks / follow-ups** — anything not done, any known limitation.

Keep PRs focused: one feature or fix per PR. Reviews look at correctness first (do the tests actually prove the behaviour?), then the conventions above, then style. Small follow-up review comments can be addressed with extra commits on the same branch — no need to force-push.

## Reporting issues

Include a minimal program, expected output, and actual output; the session's runtime (`yin.vm` vs `cpython`, from the sandbox badge or `GET /api/sessions/:id` → `sandbox.mode`); and the exact error text. Remove credentials, share tokens and the master key before posting.
