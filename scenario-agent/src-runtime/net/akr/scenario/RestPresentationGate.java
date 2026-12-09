package net.akr.scenario;

import java.util.Objects;

/** Pure watched-client evidence gate for exact furniture presentation and exit. */
final class RestPresentationGate {
  record Target(int x, int y, int z, int objectIndex, String sprite) {
    Target {
      Objects.requireNonNull(sprite);
    }
  }

  record Observation(
      boolean fresh,
      long sampleMs,
      int actorSlot,
      long generation,
      boolean visible,
      boolean valid,
      boolean sitting,
      boolean animationStarted,
      String state,
      String action,
      boolean targetPresent,
      int targetX,
      int targetY,
      int targetZ,
      int targetIndex,
      String targetSprite) {
    Observation {
      state = Objects.toString(state, "");
      action = Objects.toString(action, "");
      targetSprite = Objects.toString(targetSprite, "");
    }
  }

  private final int actorSlot;
  private final long generation;
  private final Target target;
  private long lastSampleMs = -1;
  private long firstSeatSampleMs = -1;
  private long lastSeatSampleMs = -1;
  private long exitAfterSampleMs = -1;
  private int seatReports;
  private int exitReports;
  private boolean animationStarted, nativeExitObserved, clientExitConfirmed;

  RestPresentationGate(int actorSlot, long generation, Target target) {
    if (actorSlot < 0 || generation < 1) throw new IllegalArgumentException("rest_identity");
    this.actorSlot = actorSlot;
    this.generation = generation;
    this.target = Objects.requireNonNull(target);
    if (target.objectIndex() < 0) throw new IllegalArgumentException("rest_target_index");
  }

  /** Accept one fresh, new client report and latch exact-seat or post-exit evidence. */
  boolean observe(Observation observation) {
    if (!matchesIdentity(observation) || !observation.fresh() || observation.sampleMs() <= 0)
      return false;
    if (observation.sampleMs() <= lastSampleMs) return false;
    lastSampleMs = observation.sampleMs();
    if (nativeExitObserved) return observeExit(observation);
    if (!matchesExactSeat(observation) || !sittingPresentation(observation)) return false;

    if (seatReports == 0) firstSeatSampleMs = observation.sampleMs();
    seatReports++;
    lastSeatSampleMs = observation.sampleMs();
    animationStarted |= observation.animationStarted();
    return true;
  }

  /** Mark the native server exit and fence exit evidence against already received snapshots. */
  void nativeExitObserved() {
    if (nativeExitObserved) return;
    nativeExitObserved = true;
    exitAfterSampleMs = lastSampleMs;
  }

  boolean presentationQualified() {
    return animationStarted && seatReports >= 2 && seatSpanMs() >= 200;
  }

  boolean clientExitConfirmed() {
    return clientExitConfirmed;
  }

  boolean animationStartedObserved() {
    return animationStarted;
  }

  boolean complete() {
    return presentationQualified() && clientExitConfirmed;
  }

  int seatReports() {
    return seatReports;
  }

  long seatSpanMs() {
    return firstSeatSampleMs < 0 || lastSeatSampleMs < firstSeatSampleMs
        ? 0
        : lastSeatSampleMs - firstSeatSampleMs;
  }

  int exitReports() {
    return exitReports;
  }

  private boolean matchesIdentity(Observation o) {
    return o != null && o.actorSlot() == actorSlot && o.generation() == generation;
  }

  private boolean matchesExactSeat(Observation o) {
    return o.valid()
        && o.visible()
        && o.sitting()
        && o.targetPresent()
        && o.targetX() == target.x()
        && o.targetY() == target.y()
        && o.targetZ() == target.z()
        && o.targetIndex() == target.objectIndex()
        && target.sprite().equals(o.targetSprite());
  }

  private static boolean sittingPresentation(Observation o) {
    return o.state().equals("PlayerSitOnFurnitureState") || o.action().equals("sitonfurniture");
  }

  private boolean observeExit(Observation o) {
    if (o.sampleMs() <= exitAfterSampleMs
        || !o.valid()
        || !o.visible()
        || o.sitting()
        || o.targetPresent()
        || sittingPresentation(o)) return false;
    exitReports++;
    clientExitConfirmed = true;
    return true;
  }
}
