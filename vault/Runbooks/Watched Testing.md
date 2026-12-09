---
type: runbook
status: maintained
updated: 2026-10-19
---

# Watched testing

The ordinary client and server are pinned to 42.21.0. Use project commands and
`scripts/launch-pinned-client`, never Steam Play for these tests.

## Preparation

Read the active receipt and Current State. Record the scenario, exact counts, seed,
agent/game/mod hashes and source identity including dirty-source hashes. Preserve
previous evidence. Stop only the preceding disposable server when deployment requires
it. Copy Lua only while the test client is closed. Validate compatible installed files
before launching; never claim a running client loaded edited Lua.

Disposable character copies must remap matching `networkPlayers.world` rows as well as
account world names. Preserve the source database and unrelated-world rows.

Use the existing create/start/join commands listed in [[Operations]]. Runtime cases use
submit/status/cancel on the existing private socket; no repeated restart for unchanged
code. Never run a legacy startup harness and a runtime Actor case concurrently.

`pedestrian-test-join` launches the pinned client only when explicitly invoked. It refuses
if any existing desktop game client or another join using the same cache is detected; it
never closes a client. Each launch records its process/session identity, project, cache,
world and private stdout/stderr logs under that disposable test's `client-launches`
directory. The command fails as soon as the launched process exits and does not retry or
relaunch. Click **Click to Start** manually in the newly launched client; the command sends
no synthetic desktop input and continues waiting for the server connection.

## Observation

Automatically position akr before each case/wave. Verify on-foot admin/god/invisible/ghost,
clear noon, facing toward the participants at initial and reuse viewing stages, and fresh client reports from the actual viewing area. Reject blocked sightlines
or missing reports. Supply the idempotent loaded pistol, two spare magazines and ammo. Encounter positioning
waits for a loadout confirmation scoped to the current player connection, epoch and case;
never reuse a prior connection’s acknowledgment.
Announce preparation, exact population/scenario, countdown, each wave, the viewing hold,
cleanup and final outcome. The moving encounter batch uses an 8-second viewing hold, 2-second off-screen quiet period and 2-second countdown (60% shorter fixed idle waits). Readiness, collision and verified cleanup remain condition-based; active-case timeouts are unchanged. Unrecoverable death stops the operator immediately; transient cleanup gets at most 24 seconds.

Run the agreed batch continuously and collect feedback afterward. Under the user's
2026-09-29 regression policy, record a noncritical failure and continue only after verified
cleanup, an empty resource ledger and stable runtime identity. Disconnect, stale readiness,
critical runtime failure or uncertain cleanup stops the whole batch. See [[Visual Regression Batch]].
Do not replace a failed case with an easier demonstration.
A user may shoot; damage to participants invalidates the affected case rather than proving
an NPC result. Retire only exact tracked resources out of view of all observers.

## Evidence and acceptance

Machine evidence records epoch/event/case identities, deadlines, contacts and misses,
state transitions, native damage, ownership/freshness, positions, constructor/reuse counts,
cleanup and timing. Archive logs with a real byte-offset or timestamp boundary captured
before the case. Empty/missing/rotated boundaries are unavailable evidence, not zero errors.
Identify unrelated preexisting warnings separately.

Human acceptance is a separate receipt with verbatim feedback and scope. Preserve original
machine reports, including failure. Never infer sound/motion from flags or screenshots.
Single-client, headless, detached and two-client results have separate qualification gates.

Update Current State and the Implementation Ledger after a material result. Store evolving
scenario details in the design/runbook and link them from skills rather than duplicating them.


Client diagnostic APIs require a real Lua exposure check: a public Java getter may return
an opaque object that Lua cannot index (for example NetworkPlayerAI). Do not infer exposure
from a Java compilation or a permissive Lua mock. Diagnostic errors block a watched run;
record the failed attempt and fix them before advancing.

## Fatal lifecycle case

Use a separate `civilian-combat lifecycle-create` session and submit `run lifecycle`
after in-world readiness. One initialized body must be reused. Keep native non-attack
(`NOT_EXERCISED`), scenario failure and cleanup outcomes separate. Do not force a kill
or automatically retry. Confirmed empty connections allow native cleanup verification;
connected observers require fresh replica-absence reports, and unknown viewers block it.
The full sequence and remaining gates are in [[../Design/Civilian Defense and Death]].

When a visibility gate fails, inspect its own stage samples before interpreting later
cleanup absence. Distinguish replica presence, screen position, loaded geometry and LOS;
`client_visibility` records these independently. A present-but-hidden Actor is not evidence
of a failed identity reset or native replication.


## House routine batch (candidate preparation)

Once the deployed candidate runtime contains HOUSE_ROUTINE/HOUSE_BLOCKED and a clean
encounter session is ready, `./dayone civilian-combat run house-batch` submits:

1. One civilian: real house → door → outdoor container collection → return home.
2. One civilian: barricaded exits, removal of our exact barricades, same goal resumes.
3. Four civilians executing independent routines from the same house.

Single-case forms are `run house`, `run house-blocked`, and `run house 4`. The existing
nine-case `regression` remains unchanged. House cases have a 300-second active ceiling,
not an idle sleep. They reuse the ordinary runtime submit/status/cancel path, spectator
protection/loadout, announcements and exact-resource cleanup. Spectator placement starts
inside and follows the first civilian between rooms and outside; four distinct homes,
full multi-view coverage and collection animation remain separate acceptance gates.

**Not yet watched-qualified.** Warn before launching the client. Do not bypass a prior
CLEANUP_BLOCKED session or overwrite its evidence to run this batch. The interrupted
42.21 defense case from 20261002-110238-81acc69b still retains its death resources.

## Civilian stabilization check

After the deployed candidate includes `FURNITURE_REST` and four-Actor `STREET_ROUTINE`,
prepare one ordinary encounter runtime and run this fixed sequence after the spectator is
ready:

```sh
./dayone civilian-combat encounter-create
./dayone civilian-combat start
./dayone civilian-combat join
./dayone civilian-combat run stabilization
```

The sequence submits exactly four cases in order: one `FURNITURE_REST` Actor (300-second
case timeout), one `HOUSE_BLOCKED` Actor, four `HOUSE_ROUTINE` Actors, then four
`STREET_ROUTINE` Actors with a 180-second active timeout. It assigns ten Actor slots in all
and requests zero zombie hunters in every case. Cases reuse the same runtime after verified
cleanup; the normal four-slot encounter profile is sufficient. Inspect each case result and
cleanup in the batch report before accepting later cases.

The focused commands are `run rest` and
`run street --actors 4 --duration 180`. Street duration retains its existing 60–1200-second
bound, with a 600-second default. `run street --actors 32` is restricted to a world made by
`street-create`; omitting `--actors` preserves the legacy 32-Actor default and therefore also
requires that dedicated profile. Four-Actor street runs use `encounter-create` and do not
enable the 32-Actor stress capacity. Keep the startup spectator default at one.

These cases provide ordinary-client evidence for the specified resident routines. The
controlled furniture/prop and opposing-native-user fixtures remain headless checks. A visible
street scene or a general resident visibility report does not prove interaction with a
particular collider, so do not report this sequence as full collider or multiplayer coverage.
