# Encrypted files — client-key, sealed-at-rest

This document describes the file encryption layer: user files are encrypted at rest on the
node under a key that exists only in the user's browser. It is **at-rest protection driven by
a client-held key**, not end-to-end secrecy. The node holds the key while it works on the files,
and a node that is compromised or malicious can see file contents. See
[What this does not protect](#what-this-does-not-protect).

## Threat model

What the design does protect against:

- **A host holding the vault directory** — a disk snapshot, backup, stray tarball, or another
  process that reads the vault path cannot recover file contents without the browser key. Every
  entry at rest is an AES-GCM ciphertext envelope; the filesystem only shows file count, file
  sizes (approximately), and modification times.

What the design does not protect against — be explicit, these are real limits:

- **The node process itself.** Plaintext exists in RAM whenever the node serves, compiles,
  snapshots or executes a file. A node operator, a bug in the node, or a hostile node can read
  it. The key arrives in a request header, so the node sees the key too.
- **A malicious node.** It can keep the key, read plaintext in memory, log it, or serve
  tampered data. The design is not a defence against the node.
- **A host that obtains the browser cookie.** The cookie is readable by any script in the
  page's origin and by anything that can read the browser profile (or the user's cookie jar).
  Whoever holds the cookie can decrypt the vault.
- **No per-user identity.** The key is per-browser, not per-user or per-session. Two tabs in
  the same browser share one key; clearing cookies loses it. There is no account, no key
  recovery, no revocation.

In one sentence: this protects a **copy of the files on disk** that was never touched by the
node; it does not protect files **while the node is running them**, and it is not encryption
that survives a compromised host.

## Cookie lifecycle (`sbx_key`)

- The key is 32 random bytes from `crypto.getRandomValues`, carried in the cookie `sbx_key`
  as standard base64.
- Flags: `path=/; max-age=31536000; SameSite=Lax` (one year). Not `HttpOnly` and not `Secure`
  in the current implementation — the page's own JavaScript must read it to send the header.
- First visit: the browser creates the cookie if it is missing (idempotent `ensureKey`).
- Every file request reads the cookie and sends it as the header below; the key is never put
  in a URL, query string, `localStorage`, or `sessionStorage` (those hold only `{id, token}`).
- **Cookie loss = new key.** If the cookie is cleared, expired, or the user switches browser
  or profile, a fresh key is generated. Files sealed under the old key cannot be decrypted with
  the new key. The node will reject them as undecryptable (AES-GCM tag failure); it does not
  fall back to plaintext and does not silently delete them. Recovery is only possible with a
  copy of the old key value.
- **Insecure context (plain `http`).** `crypto.subtle` is unavailable; the browser cannot
  generate or use the key. Requests go without a key header and the node behaves as legacy
  plaintext. The client logs a one-shot console warning. Do not treat an http deployment as
  encrypted.

## Header contract

- Request header `X-Sandbox-Key: <base64 key>` sent by the browser on file reads and writes
  (and any other request that needs plaintext, e.g. run/eval/snapshot).
- No header → legacy plaintext behaviour (see API compatibility).
- A header that is present but not a valid 32-byte base64 key is a client error: reject the
  request rather than silently treating it as absent. Do not echo the key in responses or logs.
- The key is a bearer secret in transit: the transport is only as private as the deployment.
  HTTPS is required for the key to be meaningfully protected on the wire.

## Vault layout

Encrypted storage lives under:

```
$DAO_SANDBOX_VAULT_DIR/<session-id>/<sha256(path)>.enc
$DAO_SANDBOX_VAULT_DIR/<session-id>/index.json
```

- `DAO_SANDBOX_VAULT_DIR` overrides the root; the default is `~/.dao-sandbox-vault`.
- Each session has one directory named by its session id.
- A file is stored at `<sha256(hex path)>.enc` — the path is hashed so directory names do not
  leak the user's naming scheme.
- Each `.enc` file is a JSON envelope:

```json
{"v": 1, "alg": "A256GCM", "iv": "<base64 12 bytes>", "ct": "<base64 ciphertext+tag>"}
```

- `iv` is fresh random 12 bytes per seal; `ct` is ciphertext with the GCM authentication tag.
  The AAD (if any) is part of the format version `v`; do not change it without bumping `v`.
- `index.json` lists the sealed entries: hashed storage name and metadata (size, version).
  It must never contain plaintext file content or the key. It is bookkeeping, not authority:
  the content of a file is only ever read from its `.enc` envelope.
- Two encryptions of the same content differ because the IV is random.

> Status: this document specifies the design. The node-side vault module and the client
> `crypto.js` helpers are being built in parallel; until both land, treat the layout above as
> the target, not a description of what every deployment currently does.

## Server behaviour (RAM and replay)

- With a key header present, the node decrypts into memory, works on the plaintext there, and
  re-encrypts on write/commit. It keeps plaintext only in RAM (needed for execution), never
  writes plaintext to disk, logs, or snapshot manifests.
- Without the key, the node cannot decrypt the vault: reads of sealed files fail with a clear
  error, and it must not write a plaintext copy over a sealed entry.
- Deleting a sealed file removes its `.enc` entry and its index row. Deletion is not secure
  erasure: the OS or disk may retain blocks, and because the node holds the key while it
  runs, a deleted file is only as gone as the filesystem's own guarantees.
- Snapshots and replays inherit the same seal; a snapshot taken while sealed restores only
  under the same key.

## API compatibility (no key → plaintext)

- With no `X-Sandbox-Key` header, every endpoint keeps exactly its documented plaintext
  behaviour (`docs/WEB.md` §2.5). This is the legacy path and is what http or non-JS clients
  use.
- Adding the header must not change any response body shape: `GET /api/sessions/:id/files/:path`
  still returns `{path, source}`, `PUT` still takes `{source}` and returns `{path}`.
- Encryption is a storage-layer detail. A client that never sends the header cannot tell
  whether a session's files are sealed, except that a session written sealed is unreadable to
  it (decryption fails), not silently plaintext.
- Do not mix: a session written sealed and then read without the key is an error, not a
  plaintext fallback. A session written plaintext (no key) can be read with a key only if the
  node can distinguish the two; the design keeps sealed entries distinguishable by format
  (`v`/`alg` envelope, not raw source), so a keyed reader knows when there is nothing to
  decrypt.

## What this does not protect

- **A malicious node** can read plaintext from RAM, keep the key from the header, log
  requests, or return forged plaintext. This is not a defence against the node.
- **A host with the cookie** (or any script on the origin) can decrypt everything the key
  decrypts. The cookie is not `HttpOnly`, so an XSS bug in the page reads it.
- **The key in transit** is only protected by the transport. Plain http exposes it to anyone on
  the network path.
- **No per-user identity**: the key is a browser-local secret, not an account. Anyone who has
  the cookie is the user. There is no access control between users, no audit trail of who read
  what, and no key rotation that re-encrypts old data.
- **Metadata**: file count, approximate sizes, and access/modification times remain visible on
  disk. Paths are hashed but not hidden from an attacker who can observe the session id.
- **Backups and copies**: a copy of the vault plus a stolen cookie decrypts; a copy of the
  vault alone does not. Retention of old vault copies is outside this design.
- **No integrity guarantee against the node**: GCM detects tampering with a sealed entry, but
  the node holds the key and can re-seal anything it likes.
