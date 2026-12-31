# Design

> **Scope:** this file is the visual/interaction design of **the IDE** only. It says nothing about
> how programs execute — execution is delegated to yin.box runtimes (see
> [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)). Nothing here changes when a new language runtime
> is added.

**Mode:** Operate — the visitor is here to get a coding task done.
**World (user-confirmed, pinned):** Replit's current look — light warm-gray paper, `#FF3C00`
orange, Diatype-style neo-grotesque sans, mono for code.

Scene sentence: a developer at a laptop, daytime, indoor light — the IDE is a bright workbench,
not a dark cave. Surfaces are warm paper, ink is warm near-black, and the one saturated colour
(Replit orange) is spent on the primary action and live state only.

Evidence: `docs.replit.com` tokens (`--primary: 255 60 0`, ABC Diatype Plus / Paper Mono, warm
gray ramp `250 244 242 → 17 12 10`), screenshot palette `#faf7f2 #fefdf9 #f1f0ee #fd6a34`.

## Colour

| token | value | use |
|---|---|---|
| `--bg` | `#faf7f2` | app canvas (warm paper) |
| `--panel` | `#fffdfa` | editor, cards, modal, inputs |
| `--panel-2` | `#f4f1ec` | topbar, sidebar, console, gutter |
| `--border` | `#e6e0d8` | 1px structural borders (hover `#d5cdc3`) |
| `--text` | `#1e1816` | ink (16.4:1 on bg) |
| `--muted` | `#6e6460` | secondary text (5.4:1 on bg) |
| `--accent` | `#ff3c00` | brand mark, active indicator, focus ring, icons |
| `--accent-2` | `#c23400` | accent **text**/links (5.2:1) and hover of primary |
| `--accent-strong` | `#d93500` | primary button fill — white label 4.7:1 |
| `--accent-soft` | `rgba(255,60,0,.10)` | active rows, soft tints |
| `--ok` `--err` `--warn` | `#1a7f37` `#c62828` `#8a5a00` | status only |
| `--hover` / `--hover-2` | `rgba(30,24,22,.05)` / `.08` | row/control hover |

`#ff3c00` itself is never used for small text on light surfaces (3.3:1); text uses `--accent-2`.
No gradients, no glow, no coloured halos. Focus ring: 2px `--accent` with 2px offset.

## Type

- **UI / headings:** `Schibsted Grotesk` (self-hosted variable font,
  `resources/public/fonts/schibsted-grotesk-*.woff2`) — a neo-grotesque with real personality
  (distinctive `a`/`g`/`y`) standing in for ABC Diatype Plus; fallback `ui-sans-serif, system-ui`.
- **Code / data:** `Fragment Mono` (self-hosted, 400) — a neo-grotesque mono standing in for Paper
  Mono, with `Geist Mono` as fallback. Chosen over the flagged default `Geist Mono` for the code
  face (impeccable detect: overused-font); Geist stays the UI face.
- Base 14px / 1.45; topbar brand 14px semibold; panel section labels 11px uppercase, tracking
  `.06em`, muted; console 12.5px mono / 19px line; editor 13px mono / 20px line.
- Tabular numerals in console output and lease countdown (`font-variant-numeric: tabular-nums`).

## Space & shape

4px base scale: 4 8 12 16 24 32. Topbar 48px, sidebar 248px, console 220px, statusbar 26px.
Radius: 10px cards/modals/buttons, 8px inputs, 999px pills. Shadows: one soft warm shadow
(`0 18px 48px rgba(60,30,10,.18)`) on modals/toasts only; buttons are flat with a 1px border and
a subtle inset top highlight on the primary only.

## Components (state coverage)

- **Buttons** `.btn` (panel fill, border, ink) / `.btn.primary` (accent-strong fill, white label,
  hover accent-2) / `.btn.small` / `.icon-btn` (ghost). Hover, `:active` (1px press), `:focus-visible`,
  `[disabled]` and `[aria-disabled="true"]` → flat warm-gray fill `#efeae3`, muted label, no
  opacity fade, `cursor: not-allowed`.
- **Tabs** `.tab` — active: panel fill, ink, 2px accent underline; close affordance on hover.
- **File rows** `#file-list li` — sans file names; hover `--hover`, active row `--accent-soft` with
  accent gutter dot and ink text; delete `×` appears on hover or keyboard focus in `--err`.
- **Outline** `#outline li` — mono, one line, ellipsis.
- **Console** `.line` — `out` ink mono, `result` accent-2 with `→` marker, `error` `--err` on
  `rgba(198,40,40,.07)`, `info` muted, `input` muted with `›` prefix.
- **Modals** (share, snapshots) — scrim `rgba(30,24,22,.32)` (not black), panel surface, 10px
  radius, soft shadow, focus trapped by dialog semantics.
- **Toasts** — panel fill, 1px tinted border by kind, ink text, shadow.
- **Status pills** `#session-status`, `#lease-badge` — pill, 1px border, dot from `::before`.

## Motion

One authored moment only: modal/toast `fade-in` 160ms `cubic-bezier(0.2, 0.8, 0.2, 1)` with
2px rise. Button/press transitions 120ms. `prefers-reduced-motion: reduce` disables all of it.

## Editor highlight palette (light)

kw `#a626a4` · str `#50a14f` · com `#8a827d` italic · num `#986801` · fn `#3b6ea5` ·
builtin `#c23400` · op `#0184bc` · punc `#57534e`.

Tokens flagged by `impeccable detect` and kept because the pinned brief earns them: the warm
paper ground (`cream-palette`) — Replit's own `background-light` is warm-neutral and the user
confirmed this look — and a mono face carrying most text (an IDE is code).

## Do not

Dark navy surfaces (the old Replit theme), Replit logos/assets, gradient text, glass blur,
one-sided accent bars, emoji as icons, coloured glows, dark-mode `color-scheme`.

## Verification

`impeccable shot` / browser screenshots at 1440×900 and 1100×760; font files fetched locally and
`document.fonts.ready` checked; contrast from the token table above; states (empty, error,
reclaimed lease, disabled run, modal) captured.
