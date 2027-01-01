# dao.sandbox — the browser IDE for Datom.World

Write and run programs in a browser, and interact with a console or a Tkinter window in the same
tab. **dao.sandbox is the IDE layer only**: it edits files, manages sessions, capabilities and
leases, and sends each run to a **yin.box runtime** that performs the actual execution.

> **Where execution happens.** dao.sandbox links **directly with
> [yin.box](https://github.com/cannotkenpute/yin-box)** — the Docker-independent runtime whose
> manifests drive *any* language frontend (Yin, Python, and later JavaScript, Lua, a Clojure
> subset, Rust). The `python3:core` image is the `python.box` manifest, compiled by
> `:yang.python` and executed by Yin.VM. **Docker is no longer the execution path**: the old
> CPython-in-a-container adapter is retained only as a *legacy compatibility backend* for
> Python the Yang frontend does not yet cover, and is being retired. See
> [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for the split.

[Datom.World](https://datom.world) manages session facts, capabilities, leases, and replay
manifests. The browser frontend is plain HTML, CSS, and JavaScript served by http-kit. No Node
build or CDN is required.

> **For trusted development environments only.** The server defaults to loopback. It has no
> account login, TLS, or global resource quotas, and uses a development signing secret. The host
> controller can operate Docker. Don't expose it to the public internet.

[Quick start](#quick-start) · [Using the IDE](#using-the-ide) · [Tkinter](#tkinter) · [Completions](#inline-completions) · [Limits](#runtime-and-storage) · [API](#rest-api) · [Tests](#tests)

**Guide:** [Using the IDE](docs/guide/using-the-ide.md) · [Setting up a resource provider node](docs/guide/resource-provider-node.md) · [Contributing and pull requests](docs/guide/contributing-and-pull-requests.md) · [Guide index](docs/guide/README.md)

## Quick start

The server needs Linux, a JDK (21 recommended) and the [Clojure CLI](https://clojure.org/guides/install_clojure). The yin.box runtime needs nothing else — execution is Yin.VM, no Docker. A Docker daemon and `/usr/bin/python3` (3.10+) are required **only** for the legacy CPython compatibility adapter (Tkinter, pygame, the Terminal tab). Browser clients need none of these.

1. Clone this repository and obtain a compatible Datom.World engine checkout. In [deps.edn](deps.edn), change the machine-specific `datomworld/datomworld` dependency to `{:local/root "/absolute/path/to/datomworld"}`. The engine is not bundled.
2. From the repository root, start the web server (yin.box runs on Yin.VM, no Docker):
```sh
clojure -M:web 8193
```
The legacy CPython adapter (only if you need full Python, Tkinter or the Terminal tab) additionally needs the pinned image and the Tk image:
```sh
docker pull python:3.12-slim@sha256:df5f432ededef71dda688441d1e57f631b2427541ac6cce5cf65da41745d3f76
docker build -t dao-python-tk:3.12 resources/tk  # optional: Tkinter
```

3. Open [http://127.0.0.1:8193](http://127.0.0.1:8193). The IDE creates a session and remembers its credentials in browser storage. Check [the health endpoint](http://127.0.0.1:8193/api/health) if the page does not load. Omitting the port starts the web server on 8080.

## Using the IDE

Select `main.py`, paste this program, and press **Run** or **Ctrl/Cmd+Enter**:

```python
number = int(input("Pick a number: "))
if number < 0:
    print("negative")
elif number == 0:
    print("zero")
else:
    print("positive")
```

At `input()`, type a reply in the console and press **Enter** or **Send**. The interpreter resumes with the same variables and random state. **Stop** cancels a waiting program. For a longer example, try [Blackjack](examples/blackjack.py).

- **Files:** Create, rename, or delete editor files. Import other Python modules from the same workspace. A workspace `.env` supplies simple `KEY=value` pairs to the guest process. It is a readable project file, **not** a secret store.
- **Packages:** Open `requirements.txt`, enter one PyPI distribution per line, then switch back to a `.py` file and run it. A manifest replaces import inference, even if empty.
- **Share:** Give a collaborator a capability link with only the permissions they need. Treat links as credentials. Anyone with read access can see your source files.
- **New session:** Choose CPU and storage limits. Save important work outside the sandbox before closing, switching sessions, or restarting the server.

### Installing packages

Without a manifest, the [resolver](resources/resolve.py) recognizes common imports such as `numpy`, `requests`, `PIL` (Pillow), and `yaml` (PyYAML). It does not send arbitrary unknown imports to PyPI. For other packages or specific versions, use a manifest:

```text
humanize==4.12.3
colorama>=0.4,<1
```

A separate networked installer receives validated package requirements, not the workspace. Only compatible wheels are supported. URLs, pip options, source builds, extras, and nested manifests are not supported. **Programs themselves have no outbound network access**, even with an HTTP library installed.

## Tkinter

With the Tk image built, create a fresh session and run:

```python
import tkinter as tk

root = tk.Tk()
root.title("Counter")
count = tk.IntVar(value=0)
tk.Label(root, textvariable=count, font=("Helvetica", 24)).pack(pady=12)
tk.Button(root, text="Add one", command=lambda: count.set(count.get() + 1)).pack(padx=50, pady=12)
root.mainloop()
```

The IDE shows a private 900 × 570 virtual display. Click inside to interact, drag the title bar to move it, or use the outer window controls to minimize, maximize, or stop. Use `Entry` or `simpledialog` instead of console `input()` in GUI programs. The guest does not connect to your desktop display. The viewer stops after ten minutes or 60 seconds without viewer requests.

## Terminal

The **Terminal** tab (Ctrl+`) runs a real shell inside the session's container. Commands execute with the sandbox's resource limits and no network. A host-side allowlist permits a fixed set of read-only utilities plus `pip install` and `python`; unknown commands are refused before reaching the container. See [docs/TERMINAL.md](docs/TERMINAL.md) for the allowlist, `cwd` rules, and the `/api/sessions/:id/terminal` API.

## Inline completions

The default provider is local Ollama. Run it on the **server** at `127.0.0.1:11434` and install the base model:

```sh
ollama pull qwen2.5-coder:0.5b-base
```

Pause while typing Python to see ghost text. **Tab** accepts it, **Esc** dismisses it, and **Ctrl+Space** requests a suggestion. Toggle suggestions with the status-bar button. Unaccepted text is never saved or executed. The IDE still works without a model.

The editor sends up to 2,400 characters before and 600 after the cursor to the sandbox server. The session configuration API supports `ollama`, `openai` (OpenAI-compatible), and `anthropic`. Remote providers receive this code context; only use endpoints you trust. External providers require an API key. The server keeps the key in memory and omits it from configuration responses. Don’t send credentials over an unprotected network.

## Runtime and storage

| Resource | Web session behavior |
|---|---|
| CPU | 1–4 cores, default 1; Docker quota and affinity, not dedicated hardware |
| Workspace | 16–256 MiB, default 64 MiB, temporary `/work` filesystem |
| Packages | Separate 384 MiB area |
| Memory and processes | 768 MiB total including tmpfs; 64-process limit |
| Console | 10 seconds per execution turn; 64 KiB output budget; up to five minutes per input prompt |
| Lifetime | Ten-minute renewable lease by default; 24-hour ceiling |

Each Run starts a fresh Python interpreter. Generated files persist between runs in the same container. Editor files are copied in before execution; generated files do not automatically appear in the editor. A closed or expired session, timeout, reset, or server shutdown can discard temporary data.

**Snapshots are not backups.** The Datom.World replay manifest can restore function definitions, not arbitrary CPython state, the complete file tree, or generated files. Restoring can replace the current editor files. Keep a separate copy of your source.

See [the Python runtime guide](docs/PYTHON.md) for lifecycle details and the input protocol.

## REST API

Create a session with `POST /api/sessions` and a JSON body such as `{"name":"demo","cpuCores":2,"storageMb":64}`. Send the returned token as `Authorization: Bearer <token>` on protected requests. Use `Content-Type: application/json` for request bodies.

| Method | Path | Cap | Body | 200 response |
|---|---|---|---|---|
| GET | `/api/health` | — | — | `{ok:true, service:"dao-sandbox", time:ms}` |
| GET | `/api/yinbox` | — | — | `{runtime:{runtime:"python3:core", engine:"yin.vm", semantic-abi, image-version, image-file:"python.box", compatibility}}` |
| POST | `/api/yinbox/eval` | — | `{code}` | `{status:"ok"\|"error", value, valueText, output, error, ms}` — Yin.VM, no Docker |
| POST | `/api/sessions` | — | `{name, cpuCores?, storageMb?}` | `{id, name, token}` |
| GET | `/api/sessions` | — | — | `{sessions:[{id,name,status,files}]}` |
| GET | `/api/sessions/:id` | read | — | `{session:{id,name,status,files,functions,lease:{state,remainingMs},sandbox:{mode,memoryMb,timeoutMs,cpuCores,storageMb,pythonActive}}, sources}` |
| DELETE | `/api/sessions/:id` | lease | — | `{closed:true}` |
| PUT | `/api/sessions/:id/files/:path` | write | `{source}` | `{path}` |
| GET | `/api/sessions/:id/files/:path` | read | — | `{path, source}` |
| DELETE | `/api/sessions/:id/files/:path` | write | — | `{deleted:true, path}` |
| POST | `/api/sessions/:id/files/:path/rename` | write | `{to}` | `{path}` |
| GET | `/api/sessions/:id/config` | read | — | `{config}` without the API key |
| POST | `/api/sessions/:id/config` | write | `{provider, model?, baseUrl?, apiKey?}` | `{config}` without the API key |
| POST | `/api/sessions/:id/complete` | write | `{prefix, suffix}` | `{completion}` |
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
**200** whose body says `"status":"error"`; check both the HTTP status and the JSON result. A rename conflict returns HTTP 409.

## Architecture and CLI

The repository has one responsibility — the IDE — and delegates execution to a runtime.

- [web.clj](src/dao/sandbox/web.clj) serves the editor and JSON routes. [service.clj](src/dao/sandbox/service.clj) checks capabilities and leases and coordinates sessions.
- Execution is delegated across a **runtime boundary** to **yin.box**, now a direct dependency.
  [yinbox.clj](src/dao/sandbox/yinbox.clj) adapts the `python3:core` runtime (the `python.box`
  image, `:yang.python` → Yin.VM) and is served at `/api/yinbox` and `/api/yinbox/eval` — no
  Docker, no CPython. The old CPython-in-a-container adapters ([python.clj](src/dao/sandbox/python.clj)
  → the [host controller](resources/box.py) → [guest.py](resources/guest.py)) remain only as a
  *legacy compatibility backend* for Python the Yang frontend does not yet cover. See
  [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).
- [runtime.clj](src/dao/sandbox/runtime.clj) records file and execution facts for the replay
  layer. Set up a session and run a program with:

```sh
clojure -M:run demo
clojure -M:run eval "1 + 2"
clojure -M:run snapshot
clojure -M:run query '[:find ?e ?n :where [?e :name ?n]]'
```

The [engine contract](docs/CONTRACT.md) and [web design notes](docs/WEB.md) describe the original
architecture. For current execution behavior, follow this README and [docs/PYTHON.md](docs/PYTHON.md),
and see [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for how execution is delegated to yin.box.

## Tests

Run from the repository root after setup. Web tests use Docker. The full integration checks also require the Tk image, PyPI access for the installer, cgroup v2, and the local Ollama model.

```sh
clojure -M:test
/usr/bin/python3 -B -m unittest discover -s test/python

# Include live service integrations
DAO_DOCKER_TEST=1 DAO_OLLAMA_TEST=1 clojure -M:test
DAO_DOCKER_TEST=1 /usr/bin/python3 -B -m unittest discover -s test/python
```

## Contributors

- **cannotkenpute** — author, owner, maintainer

Issues and pull requests are welcome. Include a minimal program, expected output, and actual output. Remove credentials and share tokens before posting.
