package net.akr.scenario;

import java.util.*;
import net.akr.scenario.npc.core.CivilianClearance;
import net.akr.scenario.npc.core.CivilianMovementPolicy;
import net.akr.scenario.npc.core.CivilianPassingYield;
import zombie.characters.*;
import zombie.characters.IsoZombie;
import zombie.iso.*;
import zombie.network.ServerMap;
import zombie.pathfind.PolygonalMap2;

/**
 * Bounded live clearance and short detours; never moves other bodies or changes collision flags.
 */
final class NativeCivilianAvoidance {
  record Target(float x, float y, boolean waiting, boolean blocked, boolean detour) {}

  private record Door(int ax, int ay, int bx, int by, int z) {}

  private record Claim(IsoPlayer body, long refreshedAt, int initialSide, boolean entered) {}

  private record YieldAxis(Door door, int ownSide) {}

  private static final Map<Door, Claim> claims = new LinkedHashMap<>();
  private final IsoPlayer body;
  private static final long YIELD_PEER_TIMEOUT = 8_000_000_000L;
  private long waitingSince, sideUntil, progressAt;
  private double bestDistance = Double.POSITIVE_INFINITY;
  private float sideX, sideY;
  private float yieldX, yieldY;
  private IsoPlayer pendingPeer, yieldingPeer;
  private Door pendingDoor, yieldingDoor;
  private int pendingOwnSide, yieldingOwnSide;
  private long yieldingSince;
  private float yieldOriginX, yieldOriginY, yieldForwardX, yieldForwardY;
  private float originX, originY, goalX, goalY;

  void segment(float ax, float ay, float bx, float by) {
    release();
    originX = ax;
    originY = ay;
    goalX = bx;
    goalY = by;
  }

  String reason = "";
  private final List<IsoMovingObject> nearby = new ArrayList<>();
  private boolean complete;

  NativeCivilianAvoidance(IsoPlayer body) {
    this.body = body;
  }

  private boolean doorway(int x, int y) {
    var from = body.getSquare();
    var to = ServerMap.instance.getGridSquare(x, y, (int) body.getZ());
    if (from == null || to == null || from.getDoorTo(to) == null) return true;
    int ax = from.x, ay = from.y, bx = x, by = y;
    if (ax > bx || ax == bx && ay > by) {
      int t = ax;
      ax = bx;
      bx = t;
      t = ay;
      ay = by;
      by = t;
    }
    Door key = new Door(ax, ay, bx, by, (int) body.getZ());
    long now = System.nanoTime();
    cleanupClaims(now);
    Claim owner = claims.get(key);
    int initialSide = initialSide(key, body, x, y);
    if (owner != null && owner.body() != body) {
      boolean committed = committed(owner, key);
      if (!CivilianMovementPolicy.passageRequestWins(
          body.getID(), owner.body().getID(), committed)) {
        pendingPeer = owner.body();
        pendingDoor = key;
        pendingOwnSide = initialSide;
        return false;
      }
      owner = null;
    }
    if (owner == null) {
      if (claims.size() >= 16) return false;
      claims.put(key, new Claim(body, now, initialSide, false));
    } else {
      claims.put(key, refresh(owner, key, now));
    }
    return true;
  }

  private static void cleanupClaims(long now) {
    var iterator = claims.entrySet().iterator();
    while (iterator.hasNext()) {
      var entry = iterator.next();
      Claim claim = entry.getValue();
      if (claim.body().getSquare() == null) {
        iterator.remove();
        continue;
      }
      Door door = entry.getKey();
      double offset = signedPassageDistance(claim.body(), door);
      boolean entered =
          claim.entered()
              || CivilianMovementPolicy.occupiesPassage(offset, claim.body().getWidth())
              || side(offset) != claim.initialSide();
      if (CivilianMovementPolicy.passagePhysicallyClear(
              entered, claim.initialSide(), offset, claim.body().getWidth())
          || entered
              && CivilianMovementPolicy.passageLaterallyClear(
                  tangentPassageDistance(claim.body(), door), claim.body().getWidth())) {
        iterator.remove();
      } else if (!entered && now - claim.refreshedAt() > 1_500_000_000L) {
        iterator.remove();
      } else if (entered != claim.entered()) {
        entry.setValue(new Claim(claim.body(), now, claim.initialSide(), entered));
      }
    }
  }

  private static Claim refresh(Claim claim, Door door, long now) {
    double offset = signedPassageDistance(claim.body(), door);
    boolean entered =
        claim.entered()
            || CivilianMovementPolicy.occupiesPassage(offset, claim.body().getWidth())
            || side(offset) != claim.initialSide();
    return new Claim(claim.body(), now, claim.initialSide(), entered);
  }

  private static boolean committed(Claim claim, Door door) {
    return claim.entered()
        || CivilianMovementPolicy.occupiesPassage(
            signedPassageDistance(claim.body(), door), claim.body().getWidth());
  }

  private static double signedPassageDistance(IsoPlayer actor, Door door) {
    return door.ax() != door.bx()
        ? actor.getX() - (door.ax() + door.bx() + 1) * .5
        : actor.getY() - (door.ay() + door.by() + 1) * .5;
  }

  private static double tangentPassageDistance(IsoPlayer actor, Door door) {
    return door.ax() != door.bx() ? actor.getY() - door.ay() - .5 : actor.getX() - door.ax() - .5;
  }

  private static int initialSide(Door door, IsoPlayer actor, int targetX, int targetY) {
    double offset = signedPassageDistance(actor, door);
    if (Math.abs(offset) > .01) return side(offset);
    double targetOffset =
        door.ax() != door.bx()
            ? targetX + .5 - (door.ax() + door.bx() + 1) * .5
            : targetY + .5 - (door.ay() + door.by() + 1) * .5;
    return -side(targetOffset);
  }

  private static int side(double value) {
    return value < 0 ? -1 : 1;
  }

  private void sample() {
    nearby.clear();
    complete = true;
    int x = (int) Math.floor(body.getX()), y = (int) Math.floor(body.getY()), z = (int) body.getZ();
    int inspected = 0;
    for (int dx = -2; dx <= 2; dx++)
      for (int dy = -2; dy <= 2; dy++) {
        var sq = ServerMap.instance.getGridSquare(x + dx, y + dy, z);
        if (sq == null) {
          reason = "clearance_unloaded";
          complete = false;
          return;
        }
        var list = sq.getMovingObjects();
        for (int i = 0; i < list.size(); i++) {
          if (++inspected > 64) {
            reason = "clearance_saturated";
            complete = false;
            return;
          }
          var other = list.get(i);
          if (other == body
              || !(other instanceof IsoGameCharacter)
              || !other.isCollidable()
              || !other.isSolidForSeparate()
              || Math.abs(other.getZ() - body.getZ()) > .3) continue;
          if (other instanceof IsoPlayer p && !ServerActors.isActor(p) && p.isGhostMode()) continue;
          nearby.add(other);
        }
      }
  }

  private boolean clear(float tx, float ty, double speed, double dt) {
    if (!complete) return false;
    double length = Math.hypot(tx - body.getX(), ty - body.getY());
    double ratio = length < .001 ? 0 : Math.min(1, speed * dt / length);
    double nx = body.getX() + (tx - body.getX()) * ratio;
    double ny = body.getY() + (ty - body.getY()) * ratio;
    return clearTo(nx, ny);
  }

  private boolean clearTo(double nx, double ny) {
    if (!complete) return false;
    for (var other : nearby) {
      double clearance = body.getWidth() + other.getWidth() + .08;
      double current = Math.hypot(body.getX() - other.getX(), body.getY() - other.getY());
      double swept =
          CivilianClearance.distance(
              body.getX(),
              body.getY(),
              nx,
              ny,
              other.getX(),
              other.getY(),
              other.getX(),
              other.getY());
      if (swept < clearance
          && !(current < clearance
              && Math.hypot(nx - other.getX(), ny - other.getY()) > current + .001)) {
        reason = "yield_body:" + other.getID();
        return false;
      }
    }
    return true;
  }

  /** Snapshot only the bounded sampled occupants for a subsequent local replan. */
  Set<net.akr.scenario.npc.core.CivilianNavigation.Tile> blockedTiles() {
    var result = new HashSet<net.akr.scenario.npc.core.CivilianNavigation.Tile>();
    for (var other : nearby)
      result.add(
          new net.akr.scenario.npc.core.CivilianNavigation.Tile(
              (int) Math.floor(other.getX()), (int) Math.floor(other.getY()), (int) other.getZ()));
    return Set.copyOf(result);
  }

  boolean predictionClear(float x, float y, double speed) {
    return clear(x, y, speed, .6);
  }

  /** Re-sample and check the complete short corridor used for a courtesy packet lookahead. */
  boolean courtesyPredictionClear(float x, float y) {
    sample();
    return clearTo(x, y);
  }

  private boolean geometry(float x, float y) {
    var sq =
        ServerMap.instance.getGridSquare(
            (int) Math.floor(x), (int) Math.floor(y), (int) body.getZ());
    return sq != null
        && sq.TreatAsSolidFloor()
        && !sq.HasStairs()
        && NativeCivilianActors.collisionClear(body, x, y, (int) body.getZ());
  }

  Target choose(float x, float y, double speed, double dt, boolean allowDetour) {
    long now = System.nanoTime();
    sample();
    cleanupClaims(now);
    if (yieldingPeer != null) {
      int peerId = yieldingPeer.getID();
      if (peerPhysicallyPassed()) {
        clearYield();
        reason = "yield_peer_passed:" + peerId;
      } else if (CivilianPassingYield.timedOut(now, yieldingSince, YIELD_PEER_TIMEOUT)) {
        release();
        reason = "yield_body:peer_timeout:" + peerId;
        return new Target(x, y, true, true, false);
      } else {
        if (Math.hypot(body.getX() - yieldX, body.getY() - yieldY) > .05
            && geometry(yieldX, yieldY)
            && clear(yieldX, yieldY, speed, dt)) {
          reason = "yield_retreat:" + peerId;
          return new Target(yieldX, yieldY, false, false, true);
        }
        reason = "yield_wait_peer:" + peerId;
        return new Target(x, y, true, false, false);
      }
    }
    double toGoal = Math.hypot(body.getX() - goalX, body.getY() - goalY);
    if (progressAt == 0 || toGoal < bestDistance - .05) {
      bestDistance = toGoal;
      progressAt = now;
    } else if (now - progressAt >= 2_000_000_000L) {
      // Only the higher-ID Actor backs off; otherwise report blockage for a bounded replan.
      if (retreat(now, speed)) return new Target(yieldX, yieldY, false, false, true);
      reason = "yield_body:no_progress";
      release();
      return new Target(x, y, true, true, false);
    }
    if (sideUntil > now
        && Math.hypot(body.getX() - sideX, body.getY() - sideY) > .03
        && geometry(sideX, sideY)
        && clear(sideX, sideY, speed, dt)) return new Target(sideX, sideY, false, false, true);
    sideUntil = 0;
    boolean doorAllowed = doorway((int) Math.floor(x), (int) Math.floor(y));
    if (!doorAllowed) reason = "yield_doorway";
    if (doorAllowed && clear(x, y, speed, dt)) {
      waitingSince = 0;
      reason = "";
      return new Target(x, y, false, false, false);
    }
    if (waitingSince == 0) waitingSince = now;
    if (now - waitingSince >= 400_000_000L && retreat(now, speed))
      return new Target(yieldX, yieldY, false, false, true);
    if (now - waitingSince >= 2_000_000_000L) {
      release();
      waitingSince = 0;
      return new Target(x, y, true, true, false);
    }
    // Only WALK edges may sidestep, and only when the desired center is nearby.
    double dx = x - body.getX(), dy = y - body.getY(), length = Math.hypot(dx, dy);
    if (doorAllowed && allowDetour && length > .1 && !reason.startsWith("clearance_")) {
      for (int side : new int[] {1, -1}) {
        float sx = (float) (body.getX() + dy / length * .65 * side);
        float sy = (float) (body.getY() - dx / length * .65 * side);
        if (CivilianClearance.distance(originX, originY, goalX, goalY, sx, sy, sx, sy) <= 1
            && geometry(sx, sy)
            && clear(sx, sy, speed, dt)
            && !PolygonalMap2.instance.lineClearCollide(
                sx, sy, x, y, (int) body.getZ(), null, false, true)) {
          sideX = sx;
          sideY = sy;
          sideUntil = now + 700_000_000L;
          return new Target(sx, sy, false, false, true);
        }
      }
    }
    return new Target(x, y, true, false, false);
  }

  /** Nearest sampled pool Actor that physically blocked this body, if still in clearance range. */
  IsoPlayer blockedActor() {
    return nearby.stream()
        .filter(
            o ->
                o instanceof IsoPlayer p
                    && p != body
                    && ServerActors.isActor(p)
                    && Math.abs(o.getZ() - body.getZ()) <= .3
                    && Math.hypot(o.getX() - body.getX(), o.getY() - body.getY()) < 1.5)
        .map(o -> (IsoPlayer) o)
        .min(
            Comparator.comparingDouble(
                    (IsoPlayer o) -> Math.hypot(o.getX() - body.getX(), o.getY() - body.getY()))
                .thenComparingInt(IsoPlayer::getID))
        .orElse(null);
  }

  /** Pick one of at most fifteen swept-clear native floor points away from the requester. */
  float[] courtesyTarget(float requesterX, float requesterY) {
    sample();
    if (!complete) {
      reason = reason.startsWith("clearance_") ? reason : "courtesy_clearance_unknown";
      return null;
    }
    if (zombieNearby()) {
      reason = "courtesy_threat_veto";
      return null;
    }
    double ax = body.getX() - requesterX, ay = body.getY() - requesterY;
    double length = Math.hypot(ax, ay);
    if (length < .01 || Math.hypot(ax, ay) > 2.5) {
      reason = "courtesy_peer_out_of_range";
      return null;
    }
    ax /= length;
    ay /= length;
    boolean geometryCandidate = false;
    for (var offset : CivilianPassingYield.candidates(ax, ay)) {
      float tx = (float) (body.getX() + offset.x()), ty = (float) (body.getY() + offset.y());
      double distance = Math.hypot(offset.x(), offset.y());
      if (!geometry(tx, ty)) continue;
      geometryCandidate = true;
      if (!clear(tx, ty, 1.45, distance / 1.45)) continue;
      reason = "courtesy_target_ready";
      return new float[] {tx, ty};
    }
    reason = geometryCandidate ? "courtesy_clearance_rejected" : "courtesy_geometry_rejected";
    return null;
  }

  enum CourtesyCheck {
    CLEAR,
    BLOCKED,
    THREAT
  }

  /** Re-sample geometry and swept body clearance immediately before each native WALK step. */
  CourtesyCheck courtesyClear(float tx, float ty, double speed, double dt) {
    sample();
    if (!complete) {
      reason = reason.startsWith("clearance_") ? reason : "courtesy_clearance_unknown";
      return CourtesyCheck.BLOCKED;
    }
    if (zombieNearby()) {
      reason = "courtesy_threat_veto";
      return CourtesyCheck.THREAT;
    }
    if (!geometry(tx, ty) || !clear(tx, ty, speed, dt)) {
      if (!reason.startsWith("yield_body:") && !reason.startsWith("clearance_"))
        reason = "courtesy_geometry_rejected";
      return CourtesyCheck.BLOCKED;
    }
    return CourtesyCheck.CLEAR;
  }

  private boolean zombieNearby() {
    for (IsoMovingObject other : nearby)
      if (other instanceof IsoZombie zombie && !zombie.isDead()) return true;
    return false;
  }

  private boolean peerPhysicallyPassed() {
    if (yieldingPeer == null || yieldingPeer.getSquare() == null) return false;
    boolean bodyClear =
        CivilianPassingYield.bodiesClear(
            body.getX(),
            body.getY(),
            body.getWidth(),
            yieldingPeer.getX(),
            yieldingPeer.getY(),
            yieldingPeer.getWidth());
    if (!bodyClear) return false;
    if (yieldingDoor != null)
      return CivilianPassingYield.peerClearedDoorway(
          yieldingOwnSide,
          signedPassageDistance(yieldingPeer, yieldingDoor),
          yieldingPeer.getWidth());
    double clearance = body.getWidth() + yieldingPeer.getWidth() + .08;
    return CivilianPassingYield.peerPassedBehind(
        yieldingPeer.getX(),
        yieldingPeer.getY(),
        yieldOriginX,
        yieldOriginY,
        yieldForwardX,
        yieldForwardY,
        clearance);
  }

  private void clearYield() {
    yieldingPeer = null;
    yieldingDoor = null;
    yieldingOwnSide = 0;
    yieldingSince = 0;
    pendingPeer = null;
    pendingDoor = null;
    pendingOwnSide = 0;
  }

  /** The higher stable-ID Actor backs away through verified native clearance. */
  private boolean retreat(long now, double speed) {
    var peers =
        nearby.stream()
            .filter(
                o ->
                    o instanceof IsoPlayer p
                        && ServerActors.isActor(p)
                        && CivilianMovementPolicy.shouldBackOff(body.getID(), o.getID())
                        && Math.hypot(o.getX() - body.getX(), o.getY() - body.getY()) < 1.5)
            .filter(o -> pendingPeer == null || o == pendingPeer)
            .sorted(
                Comparator.comparingDouble(
                    o -> Math.hypot(o.getX() - body.getX(), o.getY() - body.getY())))
            .toList();
    if (peers.isEmpty()) return false;
    IsoPlayer peer = (IsoPlayer) peers.get(0);
    double ax = body.getX() - peer.getX(), ay = body.getY() - peer.getY();
    double length = Math.hypot(ax, ay);
    if (length < .01) return false;
    ax /= length;
    ay /= length;
    for (var offset : CivilianPassingYield.candidates(ax, ay)) {
      float tx = (float) (body.getX() + offset.x()), ty = (float) (body.getY() + offset.y());
      double distance = Math.hypot(offset.x(), offset.y());
      if (geometry(tx, ty) && clear(tx, ty, speed, distance / Math.max(.01, speed))) {
        yieldX = tx;
        yieldY = ty;
        yieldingPeer = peer;
        yieldingSince = now;
        yieldOriginX = body.getX();
        yieldOriginY = body.getY();
        double fx = goalX - yieldOriginX, fy = goalY - yieldOriginY;
        double forwardLength = Math.hypot(fx, fy);
        yieldForwardX = forwardLength < .01 ? 0 : (float) (fx / forwardLength);
        yieldForwardY = forwardLength < .01 ? 0 : (float) (fy / forwardLength);
        if (pendingPeer == peer && pendingDoor != null) {
          yieldingDoor = pendingDoor;
          yieldingOwnSide = pendingOwnSide;
        } else {
          YieldAxis axis = claimAxis(peer);
          if (axis != null) {
            yieldingDoor = axis.door();
            yieldingOwnSide = axis.ownSide();
          } else {
            yieldingDoor = null;
            yieldingOwnSide = 0;
          }
        }
        pendingPeer = null;
        pendingDoor = null;
        pendingOwnSide = 0;
        progressAt = now;
        bestDistance = Double.POSITIVE_INFINITY;
        reason = "yield_retreat:" + peer.getID();
        return true;
      }
    }
    return false;
  }

  /** Find the peer's held passage and our approach side for a progress-triggered yield. */
  private YieldAxis claimAxis(IsoPlayer peer) {
    for (var entry : claims.entrySet()) {
      if (entry.getValue().body() != peer) continue;
      Door door = entry.getKey();
      int ourSide = initialSide(door, body, (int) Math.floor(goalX), (int) Math.floor(goalY));
      if (ourSide != entry.getValue().initialSide()) return new YieldAxis(door, ourSide);
    }
    return null;
  }

  void release() {
    long now = System.nanoTime();
    cleanupClaims(now);
    claims
        .entrySet()
        .removeIf(e -> e.getValue().body() == body && !committed(e.getValue(), e.getKey()));
    sideUntil = 0;
    clearYield();
    waitingSince = 0;
    progressAt = 0;
    bestDistance = Double.POSITIVE_INFINITY;
  }
}
