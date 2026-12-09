---
type: decision
status: accepted
updated: 2026-12-09
---

# Single host after production loss

## Context

The production host `192.168.1.160` (`lofnet`) is permanently unavailable as of 2026-12-09.
The user's instruction: "The remote server is not available anymore, so deployments should
be done in this machine", and "Assume production world is gone."

What was lost with it: the live multiplayer world and its hourly backups, the production
Observer deployment and its data volume, the DNS updater container, and the Caddy
certificates for `map.lofers.net`. No server-side copy of the world exists locally; only
client map caches and the 2026-09-13 map-recovery snapshot under `~/Documents/`.

What survived: this project (all branches pushed), the standalone Observer source in
`~/Projects/zomboid-observer` (first committed 2026-12-09, no remote yet), the read-only
42.20.4 server copy in `data/game-files/`, and the isolated 42.21 builds in
`.tooling/game-builds/`.

Upstream moved while the project was idle. Stable is 42.22.2 (2026-11-09) and 42.23.0-RC2 is
in pre-release. 42.22 removes `TimSort` and `PZArrayList`, moves tile definitions and binary
map files to new formats, moves more combat resolution to the server and adds JRE integrity
checks. The Indie Stone now states Java mods are unsupported and that only the immediately
previous version stays available as a back-up branch.

## Decision

- `192.168.1.132` is the only deployment target for the game, the planner worker and the
  Observer. Existing ports stay as they are. Earlier "do not touch `.160`" guards are moot;
  historical evidence that mentions `.160` is left as recorded.
- New game inputs come from Steam through the project-local downloader, never from another
  host. Keep the local 42.20.4 and 42.21 copies until the 42.22 port is qualified, because
  upstream may withdraw them.
- Recovery order: (1) secure and push all work; (2) rebuild images and start the stack here;
  (3) finish 42.21 as a tagged known-good baseline, including the seating presentation fix;
  (4) port to 42.22.2 through a `pz42.22` compatibility profile and the existing auditor;
  (5) audit 42.23 once it is stable.
- A replacement live world, if wanted, starts fresh on this host and is separate from mod
  qualification.

## Consequences

Disk is the binding constraint: about 44 GB free, and a new client/server/workshop set needs
roughly 27 GB. The 42.20.4 client copy (10 GB) is the first candidate to archive once the
42.21 baseline is tagged. WAN access for Observer needs the router forward and DNS pointed at
this host, and a fresh certificate.

Watched-testing rules are unchanged: never launch a game client without an explicit request,
and warn before launching.
