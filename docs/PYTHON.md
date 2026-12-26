# Legacy CPython compatibility adapter

> **This is the legacy backend.** dao.sandbox now links directly with
> [yin.box](https://github.com/cannotkenpute/yin-box) — the `python3:core` image (`python.box`)
> runs the supported Python subset on Yin.VM with no Docker. The CPython-in-a-container path
> documented below is retained **only** for Python the Yang frontend does not yet cover
> (full Python 3.12, third-party packages, Tkinter, the Terminal tab), and is being retired as
> yin.box expands its semantics. It is explicitly identified as CPython — never presented as
> Yin.VM execution.

Start the service from this checkout on Linux. Install Docker, make it accessible to the service account, and use `/usr/bin/python3` (3.10+). Pull the pinned image once:

```sh
docker pull python:3.12-slim@sha256:df5f432ededef71dda688441d1e57f631b2427541ac6cce5cf65da41745d3f76
# Optional for GUI programs:
docker build -t dao-python-tk:3.12 resources/tk
clojure -M:web 8193
```

The default listener is loopback only. Keep it local: the app has development authentication, no aggregate resource quotas and a shared registry lock. A long install can delay other requests. Do not expose it to untrusted users. The host controller uses Docker privileges. Never mount the Docker socket or host source directories into the guest.

## Run

Select **New session** for CPU and storage options. All web Run and Eval requests use CPython, including scripts without imports or a manifest. This path applies to web Run and Eval only, not the standalone Yang compiler or CLI. Each run starts a fresh interpreter; variables do not carry across runs. Import a sibling `.py` file to reuse code. CPython execution is not recorded in Yin replay manifests.

Without a manifest the offline resolver scans imports in editor Python files. Mappings include requests, numpy, pandas, colorama, PIL → Pillow, yaml → PyYAML and sklearn → scikit-learn. Unknown module names are never automatically sent to PyPI. See `resources/resolve.py` for the list.

**Packages** opens `requirements.txt`. It replaces inference. Enter one distribution per line, then switch to your script and click Run:

```text
humanize==4.12.3
colorama>=0.4,<1
```

```python
import humanize
print(humanize.intcomma(123456))
```

Only compatible PyPI wheels are supported. No pip flags, URLs, source builds, extras, markers or nested manifests. A disposable networked installer receives distribution names and constraints, not editor files. It streams installed files into a separate 384 MiB package area. The dependency list is reused until changed; changes rebuild it. Only install trusted packages. Guest code has no outbound network, even when a package such as requests is installed.

## Tkinter

Build the optional image above before starting a fresh session. Use `import tkinter as tk` or `from tkinter import ...` and call `root.mainloop()`. The IDE opens a movable viewer with mouse and keyboard input. It streams a private 900 × 570 Xvfb display, never the host desktop. Use the outer × to stop. Tk programs can run for up to ten minutes and stop after 60 seconds without viewer requests. Use Entry or simpledialog instead of console input() in Tk programs.

## Interactive programs

Run `examples/blackjack.py` in the IDE. At a Python `input()` prompt the
console switches from Run to **Send**. Type an answer and press Enter (an
empty answer is allowed). **Stop** cancels the program. Another Run replaces
the previous program, and a page reload does not reconnect to a prompt.

While waiting, the Docker container is paused for up to five minutes. Each
answer resumes the same Python process with a fresh 10-second turn budget.
The 64 KiB output limit spans the dialogue, and answers are limited to 2,000
characters. This is line input, not a terminal or `sys.stdin` emulation.

The web eval response for a question has `status: "ok"`, `output` and
`value: {daoInput: <one-use id>, prompt: <string>}`. Submit the next eval as
`# dao:stdin ` followed by JSON `{"id":"…","line":"h"}`; `null` cancels.
The same session and eval capability are required. Only one program can
wait per session. The Linux controller keeps the offline execution pipes
open across HTTP requests, accepting replies over a host-only Unix socket.

## Limits and lifecycle

`POST /api/sessions` accepts `name`, `cpuCores` (integer 1–4, default 1) and `storageMb` (integer 16–256, default 64). GET session returns these limits and `pythonActive` under `session.sandbox`. CPU limits use Docker CPU quotas and affinity, not dedicated hardware. The non-root runtime uses a read-only root, no host mounts, dropped capabilities, a 64-process limit and 768 MiB total memory including tmpfs. Runtime output is capped at 64 KiB; execution timeout is 10 seconds, separate from package installation.

Generated files under `/work` persist between successful runs in the same session. Editor files are copied in before each run, overriding matching generated paths. No automatic export back into the editor. Closing, lease reclamation, server shutdown, runtime timeout or reset can destroy the temporary workspace. Do not rely on snapshots to recover these files. Containers also have a 24-hour lifetime ceiling.

## Verification

```sh
/usr/bin/python3 -B -m unittest discover -s test/python
DAO_DOCKER_TEST=1 clojure -M:test
```

The optional integration test needs Docker, the pinned image, cgroup v2 and access to PyPI from the installer.