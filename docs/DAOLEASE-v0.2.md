# DaoLease

## Decentralized Resource Contract Protocol

Version 0.2 | Proposed specification | December 2026

A common contract layer for compute, storage, inference, bandwidth and other constrained
resources across independent Datom.world providers.

**Status.** Architectural proposal. This document supersedes v0.1. It is written to be
*subordinate to* `docs/design/datom.world.md` (the four Foundational Axioms, the
Non-Negotiable Invariants) and to *compose with* `docs/design/dao.lease.md` (the operative
lease contract) rather than replace either. Where v0.1 contradicted those documents this
revision removes the contradiction and says what it removed.

---

## 01 Purpose and scope

A **contract** is a time-bound, machine-enforceable agreement between a resource consumer
and a provider, expressed as plain facts on ordinary streams. It separates contractual
authority from physical execution: the contract says what may be done, the provider's
runtime does it, and nobody's identity is trust.

A contract is **not** a new lease vocabulary. It *composes* DaoLease: the grant that
allocates capacity is a `:dao.lease/accepted` grant with a `:dao.lease/subject` naming the
resource, and every lifecycle rule below is the lease contract's own rule applied to that
subject. The contract layer adds exactly three things the lease vocabulary does not have:
how a subject names a **resource**, how a **reservation** is derived from grants, and how
usage is **metered**.

Goals: portable terms; explicit authority; bounded allocation; auditable history;
deterministic policy; optional settlement.
Non-goals for this version: trustless verification of arbitrary computation; transparent
migration of running programs; global consensus; a token.

---

## 02 Architectural principles

These are the axioms, restated as obligations on this design.

| Axiom | Obligation here |
|---|---|
| **A1 Everything is a Stream** | Every contract fact is an ordinary payload on an ordinary `dao.stream`; no transport, no socket, no service required to understand it. |
| **A2 Interpretation Creates Semantics** | A contract fact means whatever an interpreter makes of it. The spec defines *terms* and *derived views*, never a privileged reader. There is no contract server; the provider's own interpreter is the only authority over its resources. |
| **A3 Code and State are Datoms** | Terms are the canonical five-tuple `[e a v t m]`; a proposal's policy is an AST value; usage is datoms. Nothing is an object. |
| **A4 Everything is a Continuation** | Capacity is a claim on a resource a provider holds; a provider that loses its ledger **reclaims and re-grants** (see §08) instead of promising continuity it cannot give. |

Invariants honored: no hidden global state (no registry, no counter authority, no clock);
no implicit control flow (a pass is a step function; a holder's renewal is its own append);
no callbacks (every notification is an event on a stream); no shared mutable state (the
ledger is the possessing interpreter's private data); interpretation and execution stay
separate (policy is evaluated as data; the reclaim is a separate act); graphs are
constructed, not assumed (a resource is a tuple, not a node in a predefined graph).

**Derive, don't persist.** The reserved/allocated totals in v0.1's §10 are *not* stored.
They are a Datalog query over the accepted grants and lapsed reclaims for a resource:

```clojure
(q '[:find ?grant ?subject ?unit ?mag
     :where [?g :dao.lease/status :dao.lease/accepted]
            [?g :dao.lease/subject ?subject]
            [?g :dao.lease/duration ?d]
            ...])   ; sum ?mag per subject, minus the same for :dao.lease/lapsed
```

A provider that needs a fast answer materializes an index, and an index is an
interpretation, not the truth.

---

## 03 Participants and identity

A **provider** possesses a physical resource pool and is the grantor for every lease over
it. A **consumer** is the holder. Nothing else is a participant.

**Identity is not trust.** A provider is a party whose authored facts are recognized by a
composition-supplied *attribution resolver* over the medium the facts arrived on — the same
resolver the lease contract already requires of every judge and holder
(`dao.lease.md` §Composition duties). A public key is one way for a resolver to attribute;
it is not a credential the contract mints, and possessing a key confers no authority.

**Capabilities define authority, not identity** (`docs/agents/architecture.md`). The only
authority is a Shibi token carried as data, checked at a gate. Nothing in this protocol
gives a holder rights by virtue of who it says it is.

**Key material, when used, is data on a stream.** Rotation and revocation are appended
facts (`:key/rotated`, `:key/revoked`) — not an out-of-band ceremony and not a server
lookup.

---

## 04 Contract representation

Terms are the lease vocabulary's own facts, plus the resource keys this layer adds. A
contract is not a second vocabulary; a **grant** is a contract:

| Fact | Where it lives | Notes |
|---|---|---|
| `:dao.lease/lease` | the grant | the contract's identity, minted by the grantor |
| `:dao.lease/subject` | the grant | what is leasable: `{:resource/id …}` (see §09) |
| `:dao.lease/holder` | the grant | the consumer party |
| `:dao.lease/duration`, `:dao.lease/max` | the grant | as the lease contract defines them: `{unit → positive integer}` — **not** timestamps |
| `:lease/revision` | a grant fact | the provider's term revision: a positive integer, monotone, never reused |
| `:lease/subject-terms` | a grant fact | resource specification: millicores, bytes, device class, model hash, token quotas … |

Facts are example five-tuples; the exact schema is still an open decision (§15):

```
[1000 :dao.lease/status   :dao.lease/accepted   1 0]
[1000 :dao.lease/lease    "lease-8f3a"          1 0]
[1000 :dao.lease/subject  {:resource/id "cpu-0"} 1 0]
[1000 :dao.lease/holder   "party:alice"         1 0]
[1000 :dao.lease/duration {:ms 3600000}         1 0]
[1000 :dao.lease/max      {:ms 86400000}        1 0]
[1000 :lease/revision     3                     1 0]
```

**Signed = authored.** A "signature" in this protocol is a fact whose authorship the
resolver can establish, not a field bolted onto a map. Two parties signing identical
canonical terms means both have authored facts whose canonical bytes agree; the canonical
encoding is a composition decision, and must be stated before any claim of
interoperability.

---

## 05 Lifecycle

The lifecycle is the lease contract's negotiation, with one addition: a grant over a
resource carries a **reservation** — a claim on capacity that lapses unless renewed, and
that is *derived* from the grant, never stored separately.

```
                  proposal (holder-authored, no state)
                        │
        ┌───────────────┴────────────────┐
        ▼                                ▼
   accepted (grantor)              rejected (grantor, answers the proposal by id)
        │
        ▼
   lapsed (grantor, cause ∈ :release :cap :policy :silence)
```

- **A proposal creates no state** (`dao.lease.md` §Authority). A counteroffer is a new
  proposal with a new proposal identity.
- **Only grantor-authored facts establish terms.** A holder cannot grant itself tenure.
- **A grant may be unsolicited**; the holder is the party it is delivered to.
- **A lapsed grant cannot be reactivated.** A new term is a new grant: the holder proposes
  again (or the grantor grants afresh), with a new lease identity and a higher revision.
  The facts of the old tenure stay.
- **Reservations have deadlines because durations do.** A grant's duration is the
  reservation's deadline; there is no separate `:expires-at` timestamp. At the deadline the
  judge either has a renewal (tenure continues) or has none (`:silence` reclaims).
- **Suspension is a policy cause**, not a fourth state: a provider that suspends a lease
  writes a `:policy` reclaim or withholds renewals as its own interpreter chooses. The
  vocabulary has no `:suspended` status.

---

## 06 Operations and transitions

**There are no contract operations.** The vocabulary is five status facts and two events
(`dao.lease.md` §Vocabulary). Everything v0.1 called an "operation" is one of:

- a **holder** append (proposal, renewal, release) — its own control flow;
- a **grantor** append (accept, reject, lapse) — its judge's pass;
- a **derived query** (what is reserved, what is allocated, what is free) — an interpreter
  reading the log;
- a **capability check** — an interpreter reading a Shibi token.

That is the point of the design: adding operations to a contract would make the protocol a
server. *"A lease is a grant that lapses unless renewed. It adds no operation to any
contract."*

Where v0.1 had operations, the obligations are these:

- **Idempotence comes from duplication, not from IDs.** A repeated fact is the same fact;
  a judge that reads the same renewal twice advances the same bound twice and is wrong. The
  lease contract already forbids repeated `:accepted`, `:released` and `:lapsed` per lease;
  a composition deduplicates by fact identity before applying.
- **Conflicting revisions are refused** by the judge: a fact whose `:lease/revision` is not
  greater than the last observed for that lease is defective and establishes nothing.
- **Only the grantor serializes allocation transitions**, because only the grantor
  possesses the resource. There is no global serializer, and no other party may write a
  grant.
- **A conflicting write to shared state is rejected by the resource, not the protocol** —
  see fencing (§12).

---

## 07 Cryptography and transport

- **Transport is DaoStream.** A contract is carried by whatever medium the composition
  already has: a ringbuffer in-process, a WebSocket across a host boundary, a UDP datagram
  stream. `dao.stream` stays unchanged; this protocol adds no key to any `:dao.stream/*`
  result map.
- **No absolute time in any fact.** Durations are `{unit → positive integer}` maps, measured
  against tick readings on the stream the composition wires. A reading that is not a
  single-entry map of a positive integer within the composition's unit table establishes
  nothing, and every consumer fails closed on it.
- **Canonical encoding is a composition decision.** A composition that wants
  cross-party-verifiable terms fixes its own canonical bytes (CBOR, transit, the universal
  AST's datoms) and states it. What this protocol requires is only that both parties'
  canonical bytes of the same terms be equal; it does not privilege an encoding, and no
  interchange claim is made without test vectors.
- **Signatures are attribution, not a field.** Whether authorship is established by a
  resolver reading per-author media, an envelope key, or a transport's attachment identity
  is the composition's choice. Ed25519 may be a useful default; it is not required by the
  vocabulary.
- **Replay is structural.** A renewal from the wrong author counts for nothing; a fact
  older than the newest reading observed is defective; a `:lapsed` records nothing unless
  the possessor's reclaim succeeded. No nonce field is required to make replay fail.

---

## 08 Shibi capabilities

**Capabilities gate access; leases gate attention.** The contract says who may act; the
Shibi token is what an interpreter checks before it *lets* them. `dao.lease.md` is explicit:
*"The bound bounds attention, not access. A holder needing exclusion obtains it from the
resource, through fencing."*

- A **provider** issues a Shibi token scoped to a contract's identity and revision when it
  accepts a grant. The token's caps name the permitted *reads* and *appends* the holder may
  make over the contract medium. Authority derives from possession of the token, not from
  identity (`datom.world/shibi`).
- **Verify active state and revocation on each privileged operation**: a token check is
  worth nothing if the interpreter does not also check that the lease is live (the
  judge's ledger) and that no `:lapsed` fact for that revision exists. Both are queries over
  facts the composition already has.
- **Delegation is a chain of ordinary leases** — this protocol adds no delegation keys, no
  depth counter, no aggregate quota. A holder that wants to sub-grant is a grantor for the
  subset it holds: a new `:dao.lease/accepted` over the same subject with a duration that
  does not exceed the parent's remaining tenure. "Child allocations must fit parent" is a
  **derived** check — the sum of live grants under a subject over the parent's remaining
  period — not a stored quota.
- **Revocation cascades** by the ordinary mechanics: the parent's `:lapsed` (cause
  `:policy` or `:cap`) is a fact the child's judge reads; a child's tenure that outlives
  its parent is defective and is reclaimed as `:policy` by the child's grantor.
- **No bearer credentials you can hand on.** A token is capability-as-data; it is not
  transferable in the sense of granting a third party the holder's authority — a third
  party presenting it is a different actor to the resolver, and attribution is what counts.

---

## 09 Resource schemas

A resource is a tuple. A subject names one:

```clojure
{:resource/id  "cpu-0"
 :resource/type :compute
 :resource/capacity {:millicores 4000 :memory-bytes 8589934592 :disk-bytes 21474836480}
 :resource/runtime "docker"
 :resource/policy  {:network :none :duration-ms 10000}}
```

| Type | Terms |
|---|---|
| `:compute` | `:millicores`, `:memory-bytes`, `:disk-bytes`, `:runtime`, `:duration`, `:network` |
| `:storage` | `:byte-quota`, `:retention`, `:replication`, `:encryption` |
| `:network` | `:bytes`, `:bandwidth`, `:destinations` |
| `:gpu` | `:device-class`, `:vram`, `:duration`, `:isolation` |
| `:inference` | `:model-id`, `:model-hash`, `:context-tokens`, `:output-tokens`, `:requests-per-minute`, `:tokens-per-hour`, `:max-concurrent`, `:retention` |

The terms a grant carries are whatever the provider's resource specification says; they are
plain values inside `:lease/subject-terms`. v0.1's illustrative facts for an inference
subject are unchanged as data. What changed is that none of them is a stored counter —
`tokens-per-hour` is a term, and the *current* spend is a query over metering facts (§11).

**Capacity is a fact the possessor publishes.** `allocated + reserved <= capacity` is an
invariant a provider enforces in its own interpreter before it authors an `:accepted`. It
is not a field it writes.

---

## 10 Allocation and enforcement

- **The provider is authoritative for its own capacity** and is the only party that writes
  an `:accepted` grant over it.
- **Allocation is the judge's act, in the pass.** The reserved total is computed from the
  accepted grants and the lapsed facts in the ledger the judge already keeps
  (`dao.lease.md` §The judge). A provider that needs an atomic check performs it inside the
  pass, seeded from *now*, as the lease contract requires.
- **Enforcement is the runtime's job, not the protocol's.** The provider's runtime enforces
  with cgroups, quotas, concurrency limits, or whatever it possesses. The contract's
  `:dao.lease/subject-terms` are the numbers the runtime is told to enforce; the runtime
  does not report back into the contract except as metering facts.
- **Advertisements are hints.** A provider may publish capacity, latency and price
  advertisements as facts; an advertisement is never a reservation.
- **Reconciliation after a crash is reclaim-then-re-grant**, the lease contract's own rule:
  a grantor that lost its ledger reclaims each resource it still possesses and grants
  afresh. It does not try to rebuild tenure it cannot prove.
- **The reserved-total query is the reconciliation**: `allocated` (live grants) and
  `reserved` (grants whose reclaim is pending) are both read from the same log; a provider
  that cannot find a grant is a provider that never wrote it.

---

## 11 Metering and receipts

Metering is **reporting**, not part of the lease vocabulary: a lease says nothing about
usage, and a metering fact is not a lease fact.

- A measurement is a fact on the provider's stream:
  `{:meter/subject … :meter/unit :cpu-ms :meter/magnitude 4200 :meter/interval {…} :meter/seq n}`.
- Units: CPU milliseconds, RAM byte-seconds, storage byte-hours, network bytes, inference
  input/output tokens. Magnitudes are positive integers within the composition's exactness
  bound; rounding is the composition's declared rule.
- A receipt is an aggregation of metering facts over an interval,
  `{:receipt/contract … :receipt/seq n :receipt/units {…} :receipt/method …}`. It is a
  claim, not proof: *"a malicious host can inspect plaintext execution and falsify
  measurements"* (v0.1 §19, kept verbatim because it is true).
- **Deduplicate by fact identity.** A receipt is the same receipt if its bytes are the same;
  a sequence number is a hint, not an authority.
- **Derive the spend.** "Tokens consumed this hour" is a query over `:meter/*` facts, not a
  counter the provider decrements.

---

## 12 Composite contracts

A parent contract coordinates children across providers. The composition is **not** an
atomic distributed transaction and the vocabulary says so:

- Each child is an ordinary lease with its own judge.
- **All-required / quorum / best-effort / fallback** are composition policies evaluated as
  data before the parent's `:accepted` is authored, or as `:policy` causes after it.
- **Compensation is an ordinary release**: releasing a child is the holder's `:released`
  fact (the reclaim is still the child grantor's act).
- **Partial failure is recorded** as the children's own `:lapsed` facts with their causes.
  There is no "compensation outcome" field; the log is the outcome.
- **Fencing is the resource's.** Two providers that both believe they hold the same
  exclusive resource are separated by a fencing token the resource itself checks — not by
  the contract. *"A holder needing real exclusion obtains it from the resource, through
  fencing."*

---

## 13 Delegation

No delegation machinery. *"A renewal is evidence about its own author. Delegation is a
chain of ordinary leases, each with its own judge."* (§08 says what a sub-grant is and how
its bounds are derived.) The protocol adds nothing: no depth counter, no aggregate quota
field, no revocation table. A revoked parent is a `:lapsed` fact its children's judges
read.

---

## 14 Policy evaluation

Policy is a **value** on a grant: an AST over identity, resource, time (as tick readings),
quotas and contract state. Evaluation is deterministic over explicit inputs; the policy
never reads a host clock and never has side effects. External observations enter as
signed/authored facts, never as hidden evaluation context.

`dao.lease.md` is stricter than v0.1 here and this revision follows it: **a `:policy` cause
may not consist of declining to count evidence received.** Eligible renewals are counted
whether or not another condition ends the lease. A provider that wants to end a lease
writes a `:policy` cause; it does not stop counting.

A later restricted Yin VM may evaluate policy with bounded execution and no unrestricted
I/O; until then, a pure evaluator over datoms is the policy engine.

---

## 15 Settlement

Settlement is a **separate fact stream**, never a lease status: a contract's lifecycle and
its payment state are independent. Amounts are integers with an explicit currency,
precision and rounding — plain values on `:settle/*` facts. Free, sponsored, reciprocal,
fixed-price, metered, credits, escrow and external smart-contract settlement are all just
different interpreters of the same `:settle/*` stream.

No native token is required and none is defined. An external settlement requires an agreed
oracle or dispute mechanism; a blockchain cannot independently establish physical usage,
and this protocol does not pretend otherwise.

---

## 16 Ledger and consistency

- The **fact stream is the ledger**. It is ordered by append, not by wall clock; the
  causal order across streams is carried in the metadata slot `m`, as `datom.world.md`
  says ("cross-stream causality is determined via metadata").
- **Signing is authorship** (§04, §07): a party's facts are the ones its resolver
  attributes to it. Equivocation — two conflicting authored facts at the same revision — is
  detected by comparing them; the protocol does not need a hash chain to detect it, though
  a composition may add one as a derived view.
- **No last-write-wins for multi-valued rights.** A second `:accepted` for the same lease
  is defective, not an update. A reclaim is a `:lapsed` fact with a cause; the tenure
  before it stays.
- **Global consensus is unnecessary.** A provider's own stream is authoritative for its own
  resources; consumers keep copies of the facts they authored and the facts they read.

---

## 17 Discovery and existing node network

**Discovery is advertising, and advertising is facts.** A provider publishes
signed/attributed, expiring capacity advertisements on streams a composition already has.
A consumer selects providers by latency, trust and availability — a query over
advertisements, never a registry.

There is no discovery server and no global index: "advertisements are hints, never
reservations." A composition may reuse `datom-maps-node` identity, peer discovery,
transport and hub bootstrap where interfaces permit, and may add compute, inference and
storage modules as *application* modules; Maps stays an application, not a compute
dependency.

- Contract facts, source code, output and checkpoints are **not** globally replicated:
  they travel on the medium the parties share.
- Terminal events and inference prompts are not globally replicated.
- Nothing about discovery is required for the contract to work: two parties that can
  already exchange facts need no network at all.

---

## 18 Failure and recovery

- **Provider availability ≠ contractual state.** A provider that is unreachable is not a
  provider that lapsed a lease; the lease lapses on *silence*, which is a fact the judge
  observes, not an inference from a ping.
- **Reclaim-then-re-grant** is the recovery rule for a lost ledger (§10).
- **Reassignment is a new contract.** A checkpoint a workload can restore from is
  restorable by whoever holds it; the *contract* does not migrate. "Do not promise
  transparent migration of arbitrary running programs."
- **Fencing tokens** reject stale writes to shared state, and they are the resource's, not
  the contract's.
- **Absence of a `:lapsed` fact is never evidence of tenure** (`dao.lease.md` §The judge).
  A judge that cannot read its evidence marks the lease `unknown` and demands a full clean
  duration before silence counts again. Weaker evidence may delay a conclusion; it must
  never accelerate one.

---

## 19 Security and privacy

- **Protect the host:** rootless containers or microVMs, resource limits, restricted
  syscalls, filesystem isolation, default-deny network access.
- **Protect the consumer:** encrypted transport and storage, scoped Shibi capabilities,
  trusted provider selection.
- **The honest ceiling:** *"a malicious host can inspect plaintext execution and falsify
  measurements; encryption at rest does not prevent this."* Confidential computing or a
  trusted provider is needed for sensitive workloads. This protocol does not claim
  otherwise.
- **Minimize retention:** don't publish private contract data; don't replicate what the
  parties didn't ask to replicate.
- **A lease is not an access control.** The bound bounds attention, not access; real
  exclusion comes from the resource.

---

## 20 Implementation structure

Pure contract logic in portable namespaces, side-effecting adapters separate — and **no
module that is a server**:

```
src/dao/lease/core.cljc        terms, units, validity          (pure, portable)
src/dao/lease/judge.cljc       the pass: classify, reclaim, record  (pure step function)
src/dao/lease/holder.cljc      observe-grant, renew-at-half, stop-at-bound (pure)
src/dao/lease/derive.cljc      reserved / allocated / free      (queries over facts)
src/dao/lease/policy.cljc      policy AST evaluation            (pure, deterministic)
src/dao/lease/meter.cljc       receipt aggregation              (pure)
src/dao/lease/settlement.cljc  :settle/* interpretation         (pure)
src/dao/lease/adapters/docker.clj   RuntimeAdapter over containers
src/dao/lease/adapters/cgroups.clj
src/dao/lease/adapters/storage.clj
src/dao/lease/adapters/inference.clj
```

**Interfaces.**

- `RuntimeAdapter`: `capacity`, `reserve!`, `activate!`, `inspect`, `measure`, `suspend!`,
  `resume!`, `release!` — idempotent, reporting success, and *the provider's own*, not a
  protocol surface.
- `ContractEngine`: `validate`, `authorize`, `transition`, `evaluate-policy`,
  `derive-state` — pure functions over facts and readings.

Side effects stay outside pure transition evaluation: persist intent before execution and
record outcome afterward. The lease vocabulary is already implemented upstream --
`src/cljc/dao/lease.cljc` in sonwh98/datomworld (merged 2026-09-20, per `dao.lease.md`) --
though the local engine checkout on this box predates it. This document describes a layer
above that vocabulary, not a rewrite of it.

---

## 21 Interfaces

The one interface this protocol fixes is the **judge's step**:

```
(pass ledger facts readings now) -> {:ledger ledger' :appends [fact …]}
```

A pass drains its tick cursor and its lease-fact cursors to `:blocked`, answers proposals,
classifies by the first cause that holds (`:release → :cap → :policy → :silence`),
reclaims each due lease through the composition-supplied procedure, and records `:lapsed`
only after the reclaim succeeded. There is no `notify!`, no callback, no timer: *"no timer
holds a callback and no notification marks a lapse."*

Everything else — discovery, metering, settlement, delegation — is an interpreter reading
or appending facts.

---

## 22 Sandbox integration and roadmap

Phase 1: single provider, multiple consumers; signed (attributed) contracts; atomic
allocation in the pass; expiry; scoped Shibi authorization; replay. **No blockchain.**

Phase 2: integrate `dao.sandbox.lease` and remote execution; move inference quotas into
contract terms while retaining local enforcement.

Phase 3: distributed provider discovery, encrypted transfer, checkpoints and failover.

Phase 4: reciprocal sharing and optional settlement.

Start with independent remote workloads on one node each. Shared inference containers can
serve multiple leases with bounded concurrency. The contract layer is a set of facts and
one pure pass; the sandbox is the runtime that enforces what the facts say.

---

## 23 Acceptance criteria and open decisions

Test: invalid attribution (a renewal not authored by the holder counts for nothing);
replay and duplicate facts; conflicting revisions; concurrent reservation against one
capacity; expiry by `:silence`; `:policy` that declines to count evidence (forbidden);
delegation bounds derived from facts; revocation cascade; crash recovery by
reclaim-then-re-grant; quota enforcement; private-data isolation; `:lapsed` recorded only
after a successful reclaim; state reconstruction from the committed events.

Open decisions (unchanged where still open): exact datom schema for `:lease/*` keys beyond
the lease vocabulary; the identity/attribution binding a composition supplies; canonical
encoding test vectors; clock tolerance (as tick readings); persistence transaction
boundaries; policy grammar; trust model; settlement dispute handling.

---

## Appendix — what v0.1 said and what it is now

| v0.1 | v0.2 |
|---|---|
| 14 operations, a lifecycle state machine | five status facts + two events; a derived view is not a state |
| "provider serializes allocation transitions" | the grantor's **judge** is the serializer; there is no contract server |
| `proposed → accepted → reserved → active → suspended → …` | `proposal → accepted → lapsed`; suspension is `:policy`; no `:suspended`, no `:reserved` state |
| "terminal contracts cannot be reactivated" | a lapsed contract is not reactivated; a **new** grant (new id, higher revision) is |
| delegation depth + aggregate quotas | a chain of ordinary leases; the bound is derived, never stored |
| `:expires-at` / absolute intervals in facts | durations `{unit → positive int}`; readings from a tick stream; no absolute time in any fact |
| `allocated + reserved <= capacity` as a stored invariant | a query the provider evaluates before authoring `:accepted`; an index is an interpretation |
| Ed25519 / CBOR / TLS as protocol defaults | a composition's choices; signatures are attribution; no encoding is privileged |
| "node identity binds to a verifiable public key" | identity is not trust; capability tokens define authority; a key is one attribution method |
| reclaim causes out of order | `:release → :cap → :policy → :silence`, exactly as `dao.lease.md` |
| policy may end a lease early by not counting | forbidden: eligible renewals are counted regardless |
| receipts with wall-clock intervals | metering facts on units; a receipt is a claim, aggregated by a declared rule |
| global consensus optional | global consensus unnecessary; a provider's own stream is authoritative for its resources |
