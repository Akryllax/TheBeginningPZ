package net.akr.scenario.npc.core;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import net.akr.scenario.npc.core.CivilianNavigation.Tile;

/** Small deterministic rules shared by native clearance and detached movement fixtures. */
public final class CivilianMovementPolicy {
  private static final double PASSAGE_MARGIN = 0.08;
  private static final double COLLISION_EPSILON = 0.01;

  /** Checks one complete corridor from its supplied origin to its supplied endpoint. */
  @FunctionalInterface
  public interface CorridorCheck {
    /**
     * Returns whether the full corridor is clear.
     *
     * @param fromX corridor origin x
     * @param fromY corridor origin y
     * @param toX corridor endpoint x
     * @param toY corridor endpoint y
     * @return whether every part of the corridor is clear
     */
    boolean clear(double fromX, double fromY, double toX, double toY);
  }

  /** Owns the verified lookahead for one native movement frame. */
  public static final class MovementPrediction {
    private double distance;

    /** Clears lookahead before a new frame or an early exit. */
    public void reset() {
      distance = 0;
    }

    /**
     * Stores a previously checked route prefix, or zero when that prefix is unsafe.
     *
     * @param requested requested prediction horizon
     * @param verifiedCorridor length of the corridor that was checked
     * @param clear whether the checked corridor is safe
     */
    public void setVerified(double requested, double verifiedCorridor, boolean clear) {
      distance = verifiedPredictionDistance(requested, verifiedCorridor, clear);
    }

    /**
     * Checks a bounded corridor from the supplied post-step origin toward a route target.
     *
     * @param fromX post-step origin x
     * @param fromY post-step origin y
     * @param targetX remaining route target x
     * @param targetY remaining route target y
     * @param maximumDistance maximum lookahead distance for this frame
     * @param check full static and dynamic corridor check
     * @throws NullPointerException if {@code check} is null
     */
    public void verifyToward(
        double fromX,
        double fromY,
        double targetX,
        double targetY,
        double maximumDistance,
        CorridorCheck check) {
      distance = 0;
      Objects.requireNonNull(check);
      if (!Double.isFinite(fromX)
          || !Double.isFinite(fromY)
          || !Double.isFinite(targetX)
          || !Double.isFinite(targetY)
          || !Double.isFinite(maximumDistance)
          || maximumDistance <= 0) return;
      double dx = targetX - fromX, dy = targetY - fromY, remaining = Math.hypot(dx, dy);
      if (!Double.isFinite(remaining) || remaining <= 0) return;
      double corridor = Math.min(remaining, maximumDistance);
      double toX = fromX + dx / remaining * corridor;
      double toY = fromY + dy / remaining * corridor;
      if (check.clear(fromX, fromY, toX, toY)) distance = corridor;
    }

    /**
     * Returns the verified lookahead distance for the current frame.
     *
     * @return current frame's verified distance, or zero when it is unsafe or unset
     */
    public double distance() {
      return distance;
    }
  }

  /** A lower stable Actor ID wins an uncommitted passage request. */
  public static boolean passageRequestWins(int requesterId, int ownerId, boolean ownerCommitted) {
    return requesterId == ownerId || !ownerCommitted && requesterId < ownerId;
  }

  /** Only the higher-ID Actor backs away when two Actors meet. */
  public static boolean shouldBackOff(int actorId, int otherId) {
    return actorId > otherId;
  }

  /** Whether the Actor's body currently overlaps the doorway clearance envelope. */
  public static boolean occupiesPassage(double signedDistance, double bodyWidth) {
    if (!Double.isFinite(signedDistance) || !Double.isFinite(bodyWidth) || bodyWidth < 0)
      return false;
    return Math.abs(signedDistance) <= clearance(bodyWidth);
  }

  /** A committed claim releases only after the full body clears the doorway threshold. */
  public static boolean passagePhysicallyClear(
      boolean entered, int initialSide, double signedDistance, double bodyWidth) {
    if (!Double.isFinite(signedDistance) || !Double.isFinite(bodyWidth) || bodyWidth < 0)
      return false;
    boolean crossed = entered || side(signedDistance) != side(initialSide);
    return crossed && Math.abs(signedDistance) > clearance(bodyWidth);
  }

  /** Full-body clearance beside the one-tile native door opening, after a checked lateral move. */
  public static boolean passageLaterallyClear(double tangentDistance, double bodyWidth) {
    return Double.isFinite(tangentDistance)
        && Double.isFinite(bodyWidth)
        && bodyWidth >= 0
        && Math.abs(tangentDistance) > .5 + clearance(bodyWidth);
  }

  /** Accepts the native obstacle resolver's result only when it reaches the requested point. */
  public static boolean collisionResolved(
      double requestedX, double requestedY, double resolvedX, double resolvedY) {
    return Double.isFinite(requestedX)
        && Double.isFinite(requestedY)
        && Double.isFinite(resolvedX)
        && Double.isFinite(resolvedY)
        && Math.hypot(resolvedX - requestedX, resolvedY - requestedY) <= COLLISION_EPSILON;
  }

  /** Prediction cannot extend beyond the route prefix checked by the native collision path. */
  public static double verifiedPredictionDistance(
      double requested, double verifiedCorridor, boolean collisionClear) {
    if (!collisionClear
        || !Double.isFinite(requested)
        || !Double.isFinite(verifiedCorridor)
        || requested <= 0
        || verifiedCorridor <= 0) return 0;
    return Math.min(requested, verifiedCorridor);
  }

  /** Waiting is allowed only at a planned stop, away from transit and unsafe squares. */
  public static boolean safeWaitingTile(Tile tile, Set<Tile> transit, Set<Tile> unsafe) {
    return tile != null && !transit.contains(tile) && !unsafe.contains(tile);
  }

  /** Declared physical props are combined per object; wall decorations exempt only themselves. */
  public static boolean physicalProp(
      String shape, String mesh, String moveType, boolean stopCar, String sprite) {
    if ("WallObject".equals(moveType)) return false;
    return mesh != null
        || stopCar
        || shape != null && !"Floor".equals(shape)
        || shape == null && sprite != null && sprite.startsWith("lighting_outdoor_");
  }

  /** Every crossed grid cell, including both side cells at exact corners; empty means unsafe. */
  public static List<Tile> corridorCells(
      double fromX, double fromY, double toX, double toY, int z, int limit) {
    if (limit < 1
        || limit > 64
        || !Double.isFinite(fromX)
        || !Double.isFinite(fromY)
        || !Double.isFinite(toX)
        || !Double.isFinite(toY)
        || Math.max(
                Math.max(Math.abs(fromX), Math.abs(fromY)), Math.max(Math.abs(toX), Math.abs(toY)))
            > 10_000_000) return List.of();
    int x = (int) Math.floor(fromX), y = (int) Math.floor(fromY);
    int endX = (int) Math.floor(toX), endY = (int) Math.floor(toY);
    int sx = Double.compare(toX, fromX), sy = Double.compare(toY, fromY);
    double dx = toX - fromX, dy = toY - fromY;
    double stepX = sx == 0 ? Double.POSITIVE_INFINITY : Math.abs(1 / dx);
    double stepY = sy == 0 ? Double.POSITIVE_INFINITY : Math.abs(1 / dy);
    double nextX =
        sx == 0 ? Double.POSITIVE_INFINITY : (sx > 0 ? x + 1 - fromX : fromX - x) / Math.abs(dx);
    double nextY =
        sy == 0 ? Double.POSITIVE_INFINITY : (sy > 0 ? y + 1 - fromY : fromY - y) / Math.abs(dy);
    var cells = new LinkedHashSet<Tile>();
    cells.add(new Tile(x, y, z));
    while (x != endX || y != endY) {
      double crossingX = x == endX ? Double.POSITIVE_INFINITY : nextX;
      double crossingY = y == endY ? Double.POSITIVE_INFINITY : nextY;
      if (Math.abs(crossingX - crossingY) < 1e-12) {
        cells.add(new Tile(x + sx, y, z));
        cells.add(new Tile(x, y + sy, z));
        x += sx;
        y += sy;
        nextX += stepX;
        nextY += stepY;
      } else if (crossingX < crossingY) {
        x += sx;
        nextX += stepX;
      } else {
        y += sy;
        nextY += stepY;
      }
      cells.add(new Tile(x, y, z));
      if (cells.size() > limit) return List.of();
    }
    return List.copyOf(cells);
  }

  private static double clearance(double bodyWidth) {
    // Native width is also used as the radius in character-to-character separation.
    return bodyWidth + PASSAGE_MARGIN;
  }

  private static int side(double value) {
    return value < 0 ? -1 : 1;
  }

  private CivilianMovementPolicy() {}
}
