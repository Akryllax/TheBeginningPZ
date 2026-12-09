# Streamed navigation and pending street qualification

Accepted 2026-10-04. Implement in the isolated 42.21 worktree. Preserve the frozen
42.20 checkout, production .160, and all uncertain disposable-world ownership.

## Contract

- C++ owns reconstructible immutable map chunks and detached proposals; Java owns
  observations, native validation and effects. Navigation coverage is not loaded game terrain.
- Ground-level Muldraugh X [10400,11200), Y [9400,10752), 256-square chunks. Bake
  pedestrian floors, directional walls/doors and no-corner-cut eight-way adjacency.
  Keep unsupported traversal explicit. Existing vehicle behavior remains a regression.
- A shared MapStore loads on demand on a separate I/O thread (1 default, max 2),
  deduplicates requests, validates hashes/schema, and bounds decoded cache to 64 MiB
  and I/O buffers to 8 MiB. Missing data yields WAITING_MAP, never blocked terrain.
  Search slices release chunk leases; no disk waits occupy solver/game threads.
- Solver pool 4 default, configurable 1..8. Independent results, bounded queues
  (128 requests/results; 16 MiB payload), generation/epoch/revision guards, receipt
  independence, cancellation, active-before-speculative admission and fair scheduling.
- One goal, active path and speculative path per resident. Preserve configurable
  lookahead depth. Search slices 256 polls, cancellation every 64, 8192 expansions,
  16384 visited nodes, 128-step windows with explicit continuation.
- Native reads/Kahlua remain on the game thread. Incremental observations/validation
  and application share a configurable 1 ms adapter budget. Physical updates continue.
- Separate queue/map/capture/solve/validate/move/wait/block stages. Queue 5 s,
  map/capture/validation no-progress 5 s, accumulated solve 2 s, total preparation
  30 s. Repeated retries are not progress. Three equivalent failures suppress retries
  until relevant state changes. Native fallback remains capped at two requests.
- Protobuf additions negotiate capabilities and preserve existing field numbers.
  Live overlays and replies carry identity/revisions; stale work cannot drive reused Actors.

## Gates, in order

1. Pure and real IPC tests: chunk seams, eviction, duplicate loads, cold-query
   independence, cancellation, corrupt/missing data, saturation, stale generations,
   reconnect/receipt delivery and deterministic paths. Check native geometry parity.
2. Movement/door/prefetch/interruption/combat/lifecycle/pool regressions; vehicle
   code coverage. Code results do not replace native or watched evidence.
3. Headless street 4, 16, 32: >=2 outings per resident, restored doors, all owned
   bodies parked and zero occupied. Preserve failures; diagnose before widening limits.
4. Benchmark 2/4/6/8 workers. Record total/component game work, cold separately,
   cache/I/O/queue costs. Release targets p95 <2 ms, p99 <5 ms.
5. Watched 32: eight homes, roles 8 indoor/12 walkers/8 joggers/4 yard, staggered,
   30 s baseline/30 s settling/600 s measured. One protected spectator, placement,
   daylight, loaded 9mm, announcements, free exploration and verified cleanup.
   Warn before launching client; await fresh readiness. Two-client gate separate.

## Starting evidence / correction

Four passed native functional checks, not performance release. Latest sixteen run
20261003-221121-4bf761 failed on Actor 6, repeated unsupported native paths and
fallback preparation; cleanup parked 16/16. The 60 s deadline did not prove legitimate
waiting. Lua also has a separate 20 s absolute path timeout. No 32 or watched street
pass exists. Preserve source checkpoint and existing quarantined worlds.

## Implementation ledger

- Map store/baker, resumable C++ A*, independent plans/paths/receipts, native validation,
  guarded configurable-depth prefetch, IPC backpressure and deadline/retry guards implemented.
- Offline suite passed `20261003-233539-1b73fe0d`; four-resident native prefetch pass
  `20261003-233145-6ef49b` consumed 27 prepared routes and parked all four Actors.
- Sixteen-resident functional gate passed `20261004-004427-6bb402`: >=2 outings each,
  16 parked/zero occupied and restored doors. Steady added agent p95/p99 3.4/5.0 ms misses
  release targets. Thirty-two `20261004-005342-80ad36` failed on an interior two-body
  yielding deadlock, then parked32/zerooccupied; steady p95/p99 5.7/7.9ms.
  Thirty-two qualification, watched street and release-soak gates remain pending.
- Shared budget covers bridge application, route validation/preparation, incremental perception
  and fallback geometry capture. Unpreemptible native calls may overshoot and physical/injury
  updates remain separately measured. Implicit wall flags and live endpoint floor overrides
  now have regressions; ambient geometry invalidation and comprehensive parity remain gates.
- No client launch; normal population admission remains four.

## Courtesy follow-up (2026-10-04)

Bounded route-less courtesy, full-token expiry/interruption guards and collision-constrained
native WALK are implemented. Pair `20261004-014155-17f5f9` passed: original goals retained,
physical clearance and clean parking. A zero-speed native WALK warm-up failure was found and
fixed without skipping collision checks. Updated 16 run `20261004-014400-9ed2c8` passed.
32 run `20261004-015234-cdc8b3` reached 31/32 residents with >=2 outings but failed the unchanged
450-second deadline (slot26 completed one), then cleaned all resources. No courtesy was needed
in those population runs. Performance remains outside target; native health update is the
dominant measured injury cost. Next: diagnose slow-resident throughput/fairness and profile
native physiology without changing semantics; repeat 32 before watched progression. See Current
State for exact metrics and pending release/multiplayer gates.

Actual visit order now rotates by one/tick in both street callers, preserving the eight-heavy
cap and pre-admission stagger; fairness regression and final offline `20261004-020955-6d547588`
pass. Native retry `20261004-021036-75b638` still fails: a different active/active passage pair
(slot8 vs slot0) oscillates between yield and retreat. This is outside the route-less courtesy
contract. All32 cleaned up; no release qualification. Next correctness work is a focused
active-passage arbitration reproduction with safe boundary stops and durable-goal retention,
not broader courtesy eligibility or looser deadlines. Health-update profiling remains separate.
