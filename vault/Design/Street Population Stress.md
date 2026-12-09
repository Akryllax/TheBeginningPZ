---
type: design
status: implementation-native-gates-pending
updated: 2026-10-03
---

# Street population stress

Opt-in disposable 42.21 experiment, not normal population admission or multiplayer qualification.
The user selected a ten-minute measured run, free exploration with initial automatic placement,
and staggered routines. One protected spectator is the default; no zombies are introduced.

The bounded frontage survey covers X 10596..10824, Y 9820..9904, with street reference Y 9860.
The current native map contains eight residential frontage buildings. Thirty-two pooled Actors
are assigned across every discovered home. Living-room spawn positions must be separated;
indoor destinations avoid other assigned home positions. Missing chunks are retried rather
than interpreted as missing houses. The survey examines at most 128 squares per update.

Roles: eight indoor residents, twelve sidewalk walkers, eight joggers, four yard visitors.
Each outing is an ordered, six-milestone WALK/WAIT goal. Gait and wait duration belong to
individual milestones. Worker planning and Lua fallback use the same plan contract; completion
and receipt acknowledgement precede assignment of the next outing. Bodies and controllers
remain assigned across repeated outings. This does not implement employment or item use.

Normal admission remains four. The explicit street profile permits 32 only in disposable
AKR_DayOne_Test_ worlds. Native path searches remain capped at two concurrent jobs. Movement,
injury and contact are updated for every active Actor; expensive planning/perception work is
rotated across eight Actors per update. Perception freshness is preserved, not bypassed.
Unsupported traversal proposals remain rejected and reported in pending-actions diagnostics.

Watched stages: 30-second empty baseline, pool preparation, 30-second settling, 600-second
measurement, eight-second viewing hold, verified cleanup. Initial outings are staggered over
45 seconds. The user may explore; simultaneous visibility of all indoor residents is not a gate.
Render callback histograms label baseline, settling and active phases. These are not GPU timings.

## Gates and commands

Run `./dayone civilian-headless street 4`, then 16, then 32. Every resident must complete
and reassign at least two outings; every constructed body must be parked with zero occupied
slots at completion. No published game UDP ports are used. Retain failed worlds and uncertain
resource ownership. Code-only success cannot replace these native gates or human observation.

After native gates pass, `./dayone civilian-combat street-create` prepares a fresh watched
profile. Use `./dayone civilian-combat run street` (default 600 seconds) after the established client
launch warning, fresh readiness, spectator protection, daylight and loaded 9mm setup.
Check `--help`/command dispatch for exact arguments before operating a prepared instance.

User-authorized diagnostic viewing (2026-10-04): replica drift in STREET_ROUTINE is
recorded and announced with bounded warnings instead of immediately ending inspection.
A completed viewing window with drift must not count as a clean replication pass. Other
regression cases retain the strict drift abort; disconnect, ownership, actor failure and
cleanup guards remain enforced. This exception does not qualify 32-resident capacity.

Known risks: narrow door traffic, resident-resident avoidance, unsupported fence proposals,
expensive cold initialization and capacity-dependent perception costs. Performance release
qualification, two-client replication and normal ambient activation remain separate gates.

Progress guard: the configured interval without half-tile movement or committed milestone advancement
fails an active outing. Planned WAIT actions suspend this movement deadline. Planner retries
and revision changes do not count as movement. Headless and watched harnesses share this guard.
CPU/memory samples are collected outside the game thread every ten seconds into resource-samples
JSONL. Missing measurements are explicit. Client render-window extraction preserves phase and
histogram overflow; no render windows means unavailable evidence, not zero frame cost.

The stress fallback capture radius defaults to 24 (`npc.navigation.ground_alternative_radius`,
range 1..31); normal sessions default to 16. The garden gate for one native home lies seventeen
tiles from its street approach. Native shortest paths prefer an unsupported fence hop there.
A larger bounded WALK/DOOR fallback searches for the real gate. Node/expansion/route budgets
remain unchanged. A detached regression fixture proves the 17-tile gate is unavailable to the
old capture and reachable with the stress capture. No fence traversal was enabled.

Steady street update p95/p99 excludes the first thirty seconds and includes all scheduled
resident-controller work in that harness update. It does not measure the entire engine frame.
Container samples and ordinary-client render callbacks provide complementary evidence.

The stress stationary deadline defaults to sixty seconds (normal thirty), configurable through
`npc.navigation.street_stall_seconds` in 1..180. The sixteen-resident failure was initially attributed to fair-scheduled capture, but the
subsequent sixty-second run also failed; that interpretation was not established. A separate
Lua twenty-second request timeout was also present. See PLAN_StreamingNavigation.md for
the accepted stage-aware replacement and streamed-worker work. Native headless starts now
use the watched scenario's same logical-slot staggering. The overall headless outing gate is
450 seconds, independent of planned waits and still bounded by the outer disposable harness.
