package net.akr.scenario.npc.core;

import java.util.ArrayList;
import java.util.List;

/** Pure bounded choices and physical release predicates for Actor passing yields. */
public final class CivilianPassingYield {
  public record Offset(double x, double y) {}

  private static final double[] DISTANCES = {1.2, .8, .45};
  private static final double[] ANGLES = {Math.PI / 2, -Math.PI / 2, Math.PI / 4, -Math.PI / 4, 0};
  private static final double PASSAGE_MARGIN = .08;

  /** At most fifteen candidates, favoring lateral clearance and useful retreat distance. */
  public static List<Offset> candidates(double awayX, double awayY) {
    if (!Double.isFinite(awayX) || !Double.isFinite(awayY)) return List.of();
    double length = Math.hypot(awayX, awayY);
    if (length < .01) return List.of();
    double ax = awayX / length, ay = awayY / length;
    var result = new ArrayList<Offset>(15);
    for (double distance : DISTANCES)
      for (double angle : ANGLES) {
        double dx = ax * Math.cos(angle) - ay * Math.sin(angle);
        double dy = ax * Math.sin(angle) + ay * Math.cos(angle);
        result.add(new Offset(dx * distance, dy * distance));
      }
    return List.copyOf(result);
  }

  /** The peer has crossed the doorway to this Actor's original side and cleared its body. */
  public static boolean peerClearedDoorway(
      int ownSide, double peerSignedDistance, double peerWidth) {
    return (ownSide == -1 || ownSide == 1)
        && Double.isFinite(peerSignedDistance)
        && Double.isFinite(peerWidth)
        && peerWidth >= 0
        && peerSignedDistance * ownSide > peerWidth + PASSAGE_MARGIN;
  }

  public static boolean bodiesClear(
      double firstX,
      double firstY,
      double firstWidth,
      double secondX,
      double secondY,
      double secondWidth) {
    if (!Double.isFinite(firstX)
        || !Double.isFinite(firstY)
        || !Double.isFinite(firstWidth)
        || !Double.isFinite(secondX)
        || !Double.isFinite(secondY)
        || !Double.isFinite(secondWidth)
        || firstWidth < 0
        || secondWidth < 0) return false;
    return Math.hypot(firstX - secondX, firstY - secondY)
        > firstWidth + secondWidth + PASSAGE_MARGIN;
  }

  /** Fallback for non-door encounters: the peer must pass behind the yield origin. */
  public static boolean peerPassedBehind(
      double peerX,
      double peerY,
      double originX,
      double originY,
      double forwardX,
      double forwardY,
      double requiredClearance) {
    if (!Double.isFinite(peerX)
        || !Double.isFinite(peerY)
        || !Double.isFinite(originX)
        || !Double.isFinite(originY)
        || !Double.isFinite(forwardX)
        || !Double.isFinite(forwardY)
        || !Double.isFinite(requiredClearance)
        || requiredClearance < 0) return false;
    double length = Math.hypot(forwardX, forwardY);
    if (length < .01) return false;
    double along = ((peerX - originX) * forwardX + (peerY - originY) * forwardY) / length;
    return along < -requiredClearance;
  }

  /** The subject has crossed a fixed point in the supplied forward direction. */
  public static boolean passedPoint(
      double subjectX,
      double subjectY,
      double pointX,
      double pointY,
      double forwardX,
      double forwardY,
      double requiredClearance) {
    if (!Double.isFinite(subjectX)
        || !Double.isFinite(subjectY)
        || !Double.isFinite(pointX)
        || !Double.isFinite(pointY)
        || !Double.isFinite(forwardX)
        || !Double.isFinite(forwardY)
        || !Double.isFinite(requiredClearance)
        || requiredClearance < 0) return false;
    double length = Math.hypot(forwardX, forwardY);
    if (length < .01) return false;
    double along = ((subjectX - pointX) * forwardX + (subjectY - pointY) * forwardY) / length;
    return along > requiredClearance;
  }

  public static boolean timedOut(long now, long startedAt, long timeoutNanos) {
    if (timeoutNanos <= 0) return false;
    long elapsed = now - startedAt;
    return elapsed >= timeoutNanos;
  }

  private CivilianPassingYield() {}
}
