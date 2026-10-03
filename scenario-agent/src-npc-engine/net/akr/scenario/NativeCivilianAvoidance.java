package net.akr.scenario;

import java.util.*;
import net.akr.scenario.npc.core.CivilianClearance;
import zombie.characters.*;
import zombie.iso.*;
import zombie.network.ServerMap;
import zombie.pathfind.PolygonalMap2;

/**
 * Bounded live clearance and short detours; never moves other bodies or changes collision flags.
 */
final class NativeCivilianAvoidance {
  record Target(float x, float y, boolean waiting, boolean blocked, boolean detour) {}

  private record Door(int ax, int ay, int bx, int by, int z) {}

  private record Claim(IsoPlayer body, long until) {}

  private static final Map<Door, Claim> claims = new LinkedHashMap<>();
  private final IsoPlayer body;
  private long waitingSince, sideUntil, progressAt;
  private double bestDistance = Double.POSITIVE_INFINITY;
  private float sideX, sideY;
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
    claims
        .entrySet()
        .removeIf(
            e ->
                e.getValue().until() < now
                    || e.getValue().body().isDead()
                    || e.getValue().body().getSquare() == null);
    Claim owner = claims.get(key);
    if (owner != null && owner.body() != body) return false;
    if (owner == null && claims.size() >= 16) return false;
    claims.put(key, new Claim(body, now + 500_000_000L));
    return true;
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

  private boolean geometry(float x, float y) {
    var sq =
        ServerMap.instance.getGridSquare(
            (int) Math.floor(x), (int) Math.floor(y), (int) body.getZ());
    return sq != null
        && sq.TreatAsSolidFloor()
        && !sq.HasStairs()
        && !PolygonalMap2.instance.lineClearCollide(
            body.getX(), body.getY(), x, y, (int) body.getZ(), null, false, true);
  }

  Target choose(float x, float y, double speed, double dt, boolean allowDetour) {
    long now = System.nanoTime();
    sample();
    double toGoal = Math.hypot(body.getX() - goalX, body.getY() - goalY);
    if (progressAt == 0 || toGoal < bestDistance - .05) {
      bestDistance = toGoal;
      progressAt = now;
    } else if (now - progressAt >= 2_000_000_000L) {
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

  void release() {
    claims.entrySet().removeIf(e -> e.getValue().body() == body);
    sideUntil = 0;
    waitingSince = 0;
    progressAt = 0;
    bestDistance = Double.POSITIVE_INFINITY;
  }
}
