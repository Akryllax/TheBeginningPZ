---
type: runbook
status: offline-suite-implemented
updated: 2026-09-27
---

# Runtime testing

The unit layer now includes the real Lua 5.1 civilian FSM/controller/ownership ledger
and detached Java pool, A*, escape selection, path admission, traversal and perception
fixtures. It runs 2,000 pool reuse cycles and fault injection without starting a world.
The integration layer additionally verifies the pinned Actor hook sites and copies a
real pooled native Path before clearing/reusing its nodes. See [[Civilian Qualification Batch]]
for the separately deferred native/visual cases. Stock body save/load and climbing remain
unqualified; compilation is not a native round-trip test.

Run from the project root:

```sh
./dayone runtime-test offline
```

This builds and runs the implemented Python, Java and C++ runtime checks. It never starts,
stops, restarts or submits commands to a game server. Dependencies and installed game files
must be present locally; the native build script can obtain its pinned dependencies under
`.tooling/` if missing. Build outputs remain project-local. This command does not deploy them.

Use narrower selections during development:

```sh
./dayone runtime-test unit
./dayone runtime-test integration
./dayone runtime-test worker
```

| Selection | Executed checks |
| --- | --- |
| `unit` | Python component/regression suite; detached Java scheduler, resources, native-owner backend faults, geometry/controller and impact-definition checks |
| `integration` | Java file control, Protobuf, real Unix IPC, installed-build hashes, transformed bytecode, original driver asset, agent bootstrap and pinned launcher discovery |
| `worker` | Native planner core tests and process/socket Protobuf tests |
| `offline` | All three selections, building/running the Java layers together |

Java unit execution is detached, but compilation still uses the pinned game JAR. Integration
fixtures exercise actual JVM/native libraries where appropriate; they do not start a playable
world or demonstrate collision behavior. Python includes configuration, operations and Lua
component checks; it is not exclusively pure unit tests. Observer/UI tests remain under the
existing `./dayone test` command rather than this runtime-specific suite.

## Reports and failure handling

Each run writes a unique directory under `artifacts/runtime-tests/`, containing `report.json`,
`report.md` and one log per step. Reports record source revision, working-tree dirtiness,
selection, elapsed times, exit status and pending in-game gates. A dirty revision is not a
reproducible source snapshot; preserve source changes with the evidence before sharing a result.

Failures produce a nonzero CLI exit. Later independent layers still run so their evidence is
retained. Each process has a timeout; timeout/interrupt terminates its own process group.
Interrupted runs retain completed results and identify later steps that were not run.
Overlapping `runtime-test` invocations are rejected because they share build outputs. This
lock does not cover direct manual builder invocations; do not run those concurrently.

The report's `passed` status applies only to the selected offline checks. Native functional,
same-session reload, native soak, watched and two-client gates remain explicitly pending.
The suite does not infer acceptance from the absence of failures or fabricate skipped gates
as passing. See [[Design/Live Event Runtime]] for rollout requirements.

## Regression coverage

| Regression | Automated protection | Remaining game evidence |
| --- | --- | --- |
| Commands overwritten while busy | File FIFO order, capacity, priority stop | Same-session live submission |
| Duplicate execution after retries | Scheduler identity/conflict/stale-epoch fixtures | Durable restart recovery |
| Next event starts before cleanup | Resource bounds, cancellation, partial failure and blocked-cleanup recovery | Java/native removal on a running server |
| Native world repeatedly initialized | 100 detached leases; foreign-owner and partial-initialization rejection | Native same-process batch |
| Terrain ownership lost after exceptions | Partial activation/deactivation fault injection | Real native failure/recovery observations |
| Jerky turns or unsafe steering | Curve/controller simulations and vehicle-capability limits | Client-observed movement |
| Passing without clearance | Footprint, bypass and reservation fixtures | Multi-car native avoidance |
| Protocol stalls/corruption | Fragmented/malformed frames, epoch rejection, queue bounds, reconnect and acknowledgments | Full event API protocol still to implement |
| Test failure reported as success | Runner exit, timeout, missing-tool, interruption and report regression tests | None; this concerns the offline harness |

Add a reproducing case when fixing a bug. Keep detached numerical/controller tests alongside
their Java fixtures and operations/reporting tests in `tests/`. Engine regressions additionally
need recorded native scenarios once the runtime batch API exists; mocks cannot replace those.

## Pending functional suite

The event API will provide the runner for route/stop, avoidance, generated static impact and
low-speed two-car cases. Each must check event outcome, exact owned-resource cleanup, baseline
restoration and measured tick costs before advancing. Reload cases must retain process/epoch;
the soak gate remains 100 real cases and 20 reloads. Use an empty disposable server for
unattended runs. Watched cases pause for operator advancement and verify observer placement.
Two-client replication remains a separate gate. Neither normal `.132` nor `.160` is a test target.

First unified offline execution: `artifacts/runtime-tests/20260927-125049-bb1ba0ea/` —
204 Python tests, Java unit/integration fixtures, native core and 13 worker wire scenarios
passed. No live server changes or native-world event tests occurred during that run.

## Isolated 42.21 migration

Run the commands from `.tooling/worktrees/pz42.21`, not the frozen root checkout.
`./dayone compat test --profile pz42.21 --full` runs fresh code-only checks. Exit 2 can
mean the selected checks passed but remaining migration review is explicit; read the report.
`./dayone civilian-headless run`, `survival`, and `planner` use separate disposable worlds,
container `akr-civilian-headless-pz42-21`, unpublished game UDP ports and loopback RCON
27065. Only that container is stopped by the candidate runner. Images share the existing
project Podman store; saves, agent copies, receipts and worker runtime files are separate.

Both runtime agents now take identity from the reviewed test-only profile. The game agent
rejects normal worlds and client-JVM mode, checks the full JAR, and checks exact hook counts
before world load. Observer must load first. Existing normal/watched launchers and dist
instructions have not yet been migrated; do not use them for a 42.21 client test.


## Ground-floor house routines (42.21 candidate, 2026-10-02)

`./dayone civilian-headless house` starts the separate zero-client fixture and worker.
It incrementally surveys the existing living-room house near (10753,9839), selects a
real container access point reachable using WALK/DOOR, and performs three rounds on
one four-body pool: one round trip, a physically barricaded exit followed by recovery,
and four independent round trips. One civilian's collection deliberately takes longer
in the final round; another must finish first. This is independence of execution,
not qualification of a redesigned parallel planner dispatcher.

Success requires leaving the house, observing a door open, transferring the exact
fixture item once, returning to the home building, restoring fixture items and door
state, and parking all four bodies. Unknown ownership fails closed. Reports include
constructor/reuse/occupied counts and total game-thread timing. Do not interpret a
headless pass as smooth animation, action presentation or multiplayer qualification.

Native solver paths containing unsupported traversal remain rejected. The fallback
captures at most 32 local tiles per tick, radius 16, then advances bounded A*. Search
progress extends only the idle watchdog; a 20-second absolute request deadline remains.
See [pending native traversal](../../TASK_Actor_Native_Traversal.md).

### Navigation preparation regression (42.21 isolated worktree)

Use `./dayone civilian-headless house prefetch=0`, then `prefetch=1` and `prefetch=3`
sequentially, inspecting each native receipt before advancing. These runs preserve four
prewarmed bodies across one-house, blocked-exit and four-independent-resident rounds.
Failure cleanup must show zero occupied/four parked or explicitly retain/quarantine
uncertain ownership before a new disposable world. Do not infer three prepared native
legs from a three-action house plan: only its available WALK suffix is exercised.

The focused watched specification is in the current visual-regression artifact alongside
its checklist. Use ordinary client AKRDevTools's NPC debug context-menu toggle and select
each Actor to inspect current/tail/prepared/rejected routes. Apply the watched-testing
skill, one spectator by default, and warn before launching the client. The code-only
Lua drawing tests validate transport/projection/bounds, not actual game graphics.

## Courtesy recovery and population progression

In the isolated 42.21 worktree, `./dayone civilian-headless courtesy` runs a two-Actor
choke-point reproduction using the existing disposable headless service. It must observe a
real waiting-path receiver, actual courtesy displacement with the same committed action,
both original goals completed, restored doors, parked bodies and an empty courtesy registry.
It is reported as `courtesy_pair`, not a street-population pass. This command launches no
ordinary client and does not qualify client replication or visible movement.

After its native pass, use `./dayone civilian-headless street 16`, then `street 32`.
Do not overwrite runtime bundles during a run. Preserve failed receipts and confirm pool,
door and courtesy cleanup before another attempt. Injury component reports separate normal
native health-update work and per-hit updates from bookkeeping/contact/reach/LOS. The parent
injury timer also includes input-list construction; do not sum inclusive and exclusive probes.
The focused courtesy and updated 16 runs pass; 32 runs fail the overall throughput deadline and, after fair-order scheduling, an
active/active passage stall. Keep this distinction and the unmet performance targets in Current State.


## Street stabilization native gates

Run sequentially in the isolated42.21 checkout: `civilian-headless rest`,
`civilian-headless navigation-check`, `civilian-headless cleanup-check`,
`civilian-headless house`, then `civilian-headless street 4`. Inspect each receipt and verified cleanup before advancing.
The rest check requires exact furniture entry, measured seated endurance recovery,
bounded duration, confirmed exit and exact Actor reuse. The navigation check requires
actual loaded collider and door fixtures; missing fixtures remain explicit failures.
The cleanup check deliberately fails after the first controller is registered. It passes
only after exact token-to-body reconciliation parks all four original bodies, leaves no
occupied slots or courtesy work, and emits the named `partial_setup_cleanup` case.
An unrelated setup or cleanup failure must remain a failure.
Do not start another32-Actor watched run merely because detached code tests pass.
The ordinary client is not launched by this sequence.
