---
type: design
status: implementation-native-qualification
updated: 2026-10-04
---

# Streamed navigation

The accepted scope and gates are in [PLAN_StreamingNavigation.md](../../PLAN_StreamingNavigation.md).
The C++ service owns only reconstructible immutable navigation data and proposals. The game
owns geometry validation, movement, effects and resident state. Loaded navigation never
implies loaded native chunks. Unknown data remains distinct from blocked terrain.

## Storage and dispatch

`./dayone navigation bake` writes an immutable, checksummed 256x256 ground-pedestrian layer
under ignored artifacts; `navigation status` reports identity and coverage. The worker uses
`--pedestrian-map PATH`, `--map-cache-mb 64`, `--map-io-threads 1` (1..2), `--workers 4` (1..8).
The disposable launcher reads `npc.navigation.workers=4`, `npc.navigation.cache_mb=64`
and `npc.navigation.io_threads=1` from its server properties; bounds match the CLI. It checks
the map's game-JAR provenance before starting the worker. Manifest loading occurs at startup; tile I/O only on dedicated loader threads. Cache misses
yield solver jobs; small tile values are copied under a short cache lock so search state never
retains pointers into evictable chunks. Loaded and in-flight bytes are bounded before admission.

Paths use deterministic eight-way A* with an octile heuristic, bounded 256-poll slices,
8192 polls/16384 nodes, cancellation checks, and explicit 128-step continuation windows.
Unsupported traversal remains non-executable. The baker reproduces the pinned engine's implicit semantic wall flags. A small live floor
snapshot (source cardinal cross plus destination 5x5, max30 observations) overrides original furniture occupancy
for that query only; it does not mutate shared chunks. Snapshots are incrementally captured
on the game thread and the wire admits at most32 tiles. Static door portals are proposals, checked
against real native doors. Up to 120 directed cardinal endpoint edges are also captured from
native geometry, with at most 32 additional correction edges; these remain query-local.
Rejected live edges never authorize unsupported traversal.

Negotiated Protobuf capabilities retain legacy whole-batch replies while allowing new clients
to receive independent plans and paths. Completion receipts do not await path completion.
Epochs, resident/Actor generations, plan/action revisions and map identity guard results.
Future legs use the existing configurable preparation depth and only one speculative query
per resident. Same-epoch completed replies survive IPC disconnect; stale replies cannot apply.

## Evidence and limits

See [[Experiments/Current State]] for exact reports. The new code-only tests are not native
capacity qualification. Native collision/congestion and performance gates remain independent.
The private runtime bundle may contain derived maps for this machine; distributable bundles
must omit them and instruct operators to bake from their own installed game files.

## Timeout and retry behavior

IPC reads and writes are incremental with bounded frame queues; backpressure cannot hold
up the dispatcher in a write-until-complete loop. Incomplete frames and stalled writes expire.
A job must start within five seconds. Native validation fails after five seconds without
validating another edge; all preparation retains its thirty-second absolute deadline.
Three equal routine path failures at the same origin/leg/geometry stop automatic retries.
The durable goal survives. New origin, generation, leg or explicit geometry revision clears
the suppression; escape decisions remain independent. General ambient geometry-change event
wiring is not yet complete, so do not claim universal automatic recovery from edited terrain.

The shared adapter budget includes incremental perception and fallback geometry capture;
completion/observation dispatch gets serviced before background scans. A native page or
classification cannot be interrupted halfway through, so overshoot is measured. Native movement,
contact and body-damage simulation are outside this discretionary budget and remain active.

## Current qualification boundary (2026-10-04)

Four and sixteen repeated native outings pass. The focused interior courtesy reproduction
now passes; one 32 run failed overall throughput and the fair-order retry failed on a
different active/active passage oscillation. Both cleaned all32; neither qualifies capacity. See Current State for the immutable receipts. Preserve normal admission at four and the 32 stress profile as opt-in only.
Do not widen stall limits, ignore stationary occupants or disable collision to clear this gate.

The route-less pair reproduction and goal-preserving courtesy now pass. Next correctness
work is a bounded active/active pair reproduction: repeated retreat and re-entry can oscillate
without clearing the passage. A potential passage lease must preserve native boundary stops,
exact Actor identity, injury/combat interruption, durable plans and cleanup. Do not widen
courtesy eligibility into a second movement owner or bypass geometry.

For cost qualification, split injury-adapter timings into native BodyDamage.Update, contact
and bookkeeping. Do not rate-limit health progression based solely on the aggregate injury
probe; the known contact-only double update is absent from this healthy street baseline.
Add reproducible pair tests, then repeat 16 and 32 before the watched street batch.

## Route-less courtesy recovery (implementation contract)

A blocked moving resident may send one expiring courtesy request to an eligible nearby
registered resident. Both sides are identified by their complete pool Token, not online ID;
requester route/action identity guards stale requests. The receiver owns and validates its
movement. It may take one short WALK through sampled native floor/collision and swept body
clearance, using ordinary movement framing and replication. No teleport or collision changes.
Mailbox capacity is 32, requests have absolute expiry, and pending requests cannot extend
that lifetime through repeated publication. Injury, combat, threats, retirement, death,
offline state and token reuse invalidate courtesy. Persistent goals/actions/cursors survive;
local proposals made stale by displacement are cancelled and rebuilt from the new position.

`./dayone civilian-headless courtesy` uses the existing disposable street harness with two
Actors at the recorded choke. Both real routes prepare while held. The receiver then waits
without a buffered path until courtesy starts. Planning is enabled during the sidestep to
verify that courtesy retains exclusive movement ownership; normal routing resumes afterward.
Pass requires actual displacement, both original travel goals completed, door restoration,
exact pool parking and zero occupied. This pair case is explicitly not a population pass.
Then repeat 16/32 outing gates, without extending the stall deadline.

The injury adapter separately measures regular native health updates, per-hit health updates,
bookkeeping, contact, reach and LOS work. Reach excludes nested LOS; bookkeeping is the residual
inside the injury adapter. The enclosing controller probe additionally includes input-list
preparation. Calls and timing remain bounded, and physiology update cadence is unchanged.
