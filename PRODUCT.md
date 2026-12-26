# Product

<!-- impeccable:product-schema 1 -->

## Platform

web

## Users

People who want to write and run a program in a browser without installing anything — students,
prototypers, and anyone evaluating what a Datom.World IDE feels like. They may be writing Python
today and another language tomorrow; the IDE is the same either way. One person per browser tab,
plus shared-reader links for collaborators who open the same session through a capability token.

## Product Purpose

A Replit-like web IDE that spans languages: create a session, edit files, press Run, see stdout and
results, keep state across evaluations, snapshot and restore, share a session with scoped
capability links, and watch the session lease. The IDE itself performs **no execution** — it
delegates every Run and eval to a **yin.box runtime**, so the language a program runs in is a
property of the runtime the session is wired to, not of the IDE. Success means a first-time user
types a few lines, presses Run, and sees the right answer without reading any docs.

## Positioning

The IDE is the visible face of Datom.World's computational substrate. Sessions are recorded as
immutable datoms — content-addressed, time-travellable (snapshots), lease-governed and
capability-scoped rather than login-governed. Execution is delegated across a runtime boundary to
[yin.box](https://github.com/cannotkenpute/yin-box): a manifest drives a language frontend
(Yin, Python, and later JavaScript, Lua, a Clojure subset, Rust) over the Yin.VM engine. The IDE
does not run programs itself; it edits files and orchestrates runs.

## Operating Context

A laptop or desktop browser on a local network, a tab kept open for a coding session of minutes to
an hour. The user alternates between typing in the editor, running the active file, and poking
expressions into the REPL. Screens are 1280-1600px wide most of the time, sometimes narrower.

## Capabilities and Constraints

- Language: the language a session runs is its runtime's choice. The yin.box **Yang Python**
  frontend supports single-line `def f(x): return <expr>`, assignments (`x = e`, `x += e`),
  expression statements, `print(...)`, ternary `if/else`, arithmetic and comparisons (no loops,
  lists, dicts, imports or multi-line statements); the bundled **CPython** runtime supports full
  Python 3.12 with imports and packages. The IDE is language-agnostic — it edits text and
  delegates execution.
- Files are text; one active file at a time; autosave.
- Sessions have a lease (renewable); a reclaimed lease blocks Run.
- Share links carry a Shibi capability token (read/eval/write/snapshot/lease).
- Prototype scope: no accounts, no OS-level user separation, no multi-tenant isolation beyond the
  runtime boundary and capability checks.
- The API and DOM contracts are fixed in `docs/WEB.md`; ids and `SBX.*` module APIs must not change.

## Brand Commitments

The user asked for a Replit-like web interface and confirmed the direction: **Replit's current
look** — light warm-gray paper surfaces, Replit orange `#FF3C00`, Diatype-style neo-grotesque
sans, monospace for code. Not the older navy Replit IDE. No Replit logo, assets, or copy are used.

## Evidence on Hand

- `docs/replit.com` CSS tokens (fetched): `--primary: 255 60 0`; fonts `ABC Diatype Plus`
  (headings/body) and `Paper Mono`; gray ramp `250 244 242` → `17 12 10`; backgrounds
  `250 250 250` (light) / `19 19 19` (dark).
- Replit docs IDE screenshots (mintcdn): `workspace/overview.jpg`, `workspace/tools-dock.png`,
  `workspace/console-tool.png` — light workspace, orange primary buttons, top tab strip
  (Tools / Preview / Console), right-hand Details panel.
- REA evidence envelope: `/tmp/rea-run/docs-bundle.json` (docs.replit.com — Mintlify + Vite,
  42 scripts). `replit.com` itself returns a Cloudflare challenge from this host, so no app
  bundle or API evidence exists; that surface is out of scope.

## Product Principles

1. The editor and the Run button are the product; everything else is one click away and quiet.
2. State is visible: lease, sandbox mode, offline/error states always say what happened and what
   to do next.
3. Every control names its action; errors name the problem and the recovery.
4. Density for the operator: an IDE is a tool, not a landing page — no decorative chrome.

## Accessibility & Inclusion

WCAG AA: body text ≥ 4.5:1, large text and icons ≥ 3:1, visible focus rings, full keyboard paths
for Run (Ctrl/Cmd+Enter), the REPL and dialogs; `prefers-reduced-motion` respected.
