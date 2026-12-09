---
type: design
status: implementation-in-progress
updated: 2026-10-18
---

# Street navigation and activities

User accepted this iteration after the watched street review. Work belongs in the isolated
42.21 checkout. Normal admission stays four; the 32-resident profile is diagnostic only.
The user remained actively watching: do not attribute missing reports to pause/minimize.

## Evidence

Run `20261018-194308-e7679c8b` reached 119 outings/456 active seconds, then failed on
stale client reports. Client OnTick diagnostics have a roughly four-second gap beginning
before cleanup. Cleanup verified all32 bodies parked and no resources retained. Render
callbacks continued; those intervals do not establish simulation progress. There were614
null-object WARNs despite zero ERROR/Exception lines. Whole-event work p95/p99/max:
7.1/10/71.3ms; street update 6.7/9.1ms. Queue latency was not exported.

Doorway waits are partly authored in the WALK/WAIT recipes. Native movement already checks
collision; prop parity and prediction divergence need targeted evidence. BLOCKED reasons and
streamed rejections are lost by the old debug snapshot path. Historical replica peaks mix
visible/relevant and retained off-screen actors, and must not be treated as all-visible jumps.

## Accepted implementation

- Structured blocking/recovery reasons and streamed rejection history (four records,30s,
  bounded excerpts including the failed edge), visible red paths and no invented paths.
- Native swept clearance retained; collision failure feeds a bounded edge overlay, discards
  affected speculative routes, and suppresses identical futile retries. Doorways are transit
  space; safe destinations and deterministic passage ownership prevent doorway resting.
- Native chair/sofa REST is the first functional home activity, with walking/jogging retained.
  Use SeatingManager and PlayerSitOnFurnitureState with stock State packets. One Actor per
  furniture object; exact resident/generation/action ownership; no standing WAIT substitute.
  Invoke stock sitting endurance recovery once per simulation tick. Default minimum8s,
  maximum30s; finish after minimum at endurance>=.95. No sleep/fatigue claim.
- Keep route-leg prefetch independently configurable. Add successor-plan depth0..2, default1,
  with expected terminal facts/origin and completed-predecessor guards. No effects or seat
  reservation during speculation. One shared speculative job by default, active work first,
  one worker reserved for active work; speculation disabled with a one-worker configuration.
- Cleanup shares a two-Actor/1ms allowance; atomic native overruns are measured. Detached
  snapshots go to a bounded asynchronous writer; failed writes retain ownership. No observer
  relocation while client reports are stale; confirmed disconnect permits normal reconciliation.
- Capture worker waits, per-stage cleanup cost, client OnTick cadence/world progress,
  network warnings, relevance and actual movement-packet age. Critical exits retain case logs.

## Gates

Code tests precede native checks: obstacle categories, blocked feedback, opposing passage,
stale speculative promotions, seat contention/interruption, persistence backpressure/failure.
Native one/two/four checks precede another32-resident run. Chair/sofa pose and exit require
an ordinary watched client. Keep lifecycle, pooling, doors, WALK/RUN and vehicle regressions.
Native functional success does not qualify capacity, human presentation, or two-client play.
No automatic game/client launch for this implementation; warn and coordinate the later check.
