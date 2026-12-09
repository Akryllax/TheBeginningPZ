package net.akr.scenario;

/** Pure watched-client seating evidence checks; no game state or native classes are loaded. */
final class RestPresentationFixture {
  private static final RestPresentationGate.Target TARGET =
      new RestPresentationGate.Target(120, 220, 0, 4, "furniture.chair");

  static void run() {
    missingAndIdleReportsCannotQualify();
    freshExactSeatReportsNeedTheAnimationFlagAndSpan();
    staleGenerationAndTargetReportsCannotQualify();
    nativeExitNeedsFreshClientExitWithoutFurnitureReference();
  }

  private static void missingAndIdleReportsCannotQualify() {
    var idle = gate();
    idle.observe(sample(100, true, true, true, false, "IdleState", "idle", TARGET));
    idle.observe(sample(350, true, true, true, true, "IdleState", "idle", TARGET));
    check(!idle.presentationQualified(), "idle state and action cannot claim visible sitting");

    var missing = gate();
    missing.observe(
        sample(
            100, true, false, true, true, "PlayerSitOnFurnitureState", "sitonfurniture", TARGET));
    missing.observe(
        sample(
            350, true, false, true, true, "PlayerSitOnFurnitureState", "sitonfurniture", TARGET));
    check(!missing.presentationQualified(), "missing native API observation cannot qualify");

    var standing = gate();
    standing.observe(
        sample(
            100, true, true, false, true, "PlayerSitOnFurnitureState", "sitonfurniture", TARGET));
    standing.observe(
        sample(
            350, true, true, false, true, "PlayerSitOnFurnitureState", "sitonfurniture", TARGET));
    check(!standing.presentationQualified(), "standing client cannot claim sitting presentation");
  }

  private static void freshExactSeatReportsNeedTheAnimationFlagAndSpan() {
    var gate = gate();
    gate.observe(
        sample(
            100, true, true, true, false, "PlayerSitOnFurnitureState", "sitonfurniture", TARGET));
    gate.observe(
        sample(200, true, true, true, true, "PlayerSitOnFurnitureState", "sitonfurniture", TARGET));
    check(!gate.presentationQualified(), "two reports only 100 ms apart are insufficient");
    gate.observe(
        sample(
            300, true, true, true, false, "PlayerSitOnFurnitureState", "sitonfurniture", TARGET));
    check(
        gate.presentationQualified(),
        "fresh exact-seat reports spanning 200 ms plus event qualify");
    check(
        gate.seatReports() == 3 && gate.seatSpanMs() == 200, "distinct report evidence is latched");

    var duplicate = gate();
    duplicate.observe(
        sample(100, true, true, true, true, "PlayerSitOnFurnitureState", "sitonfurniture", TARGET));
    duplicate.observe(
        sample(100, true, true, true, true, "PlayerSitOnFurnitureState", "sitonfurniture", TARGET));
    check(duplicate.seatReports() == 1, "repeated snapshot timestamp is not a second report");
    duplicate.observe(
        sample(
            301, false, true, true, true, "PlayerSitOnFurnitureState", "sitonfurniture", TARGET));
    check(duplicate.seatReports() == 1, "stale report cannot add evidence");
  }

  private static void staleGenerationAndTargetReportsCannotQualify() {
    var wrongGeneration = gate();
    wrongGeneration.observe(
        new RestPresentationGate.Observation(
            true,
            100,
            4096,
            8,
            true,
            true,
            true,
            true,
            "PlayerSitOnFurnitureState",
            "sitonfurniture",
            true,
            TARGET.x(),
            TARGET.y(),
            TARGET.z(),
            TARGET.objectIndex(),
            TARGET.sprite()));
    wrongGeneration.observe(
        sample(350, true, true, true, true, "PlayerSitOnFurnitureState", "sitonfurniture", TARGET));
    check(!wrongGeneration.presentationQualified(), "old actor generation cannot contribute");

    var wrongTarget = gate();
    wrongTarget.observe(
        sample(100, true, true, true, true, "PlayerSitOnFurnitureState", "sitonfurniture", TARGET));
    wrongTarget.observe(
        sample(
            350,
            true,
            true,
            true,
            true,
            "PlayerSitOnFurnitureState",
            "sitonfurniture",
            new RestPresentationGate.Target(120, 220, 0, 5, "furniture.chair")));
    check(!wrongTarget.presentationQualified(), "wrong object index cannot contribute");
    wrongTarget.observe(
        sample(
            600,
            true,
            true,
            true,
            true,
            "PlayerSitOnFurnitureState",
            "sitonfurniture",
            new RestPresentationGate.Target(120, 220, 0, 4, "furniture.other")));
    check(!wrongTarget.presentationQualified(), "wrong target sprite cannot contribute");
  }

  private static void nativeExitNeedsFreshClientExitWithoutFurnitureReference() {
    var gate = gate();
    gate.observe(
        sample(100, true, true, true, true, "PlayerSitOnFurnitureState", "sitonfurniture", TARGET));
    gate.observe(
        sample(
            350, true, true, true, false, "PlayerSitOnFurnitureState", "sitonfurniture", TARGET));
    check(gate.presentationQualified(), "seat presentation prerequisite");
    gate.nativeExitObserved();
    gate.observe(sample(350, true, true, false, false, "IdleState", "idle", null));
    check(!gate.clientExitConfirmed(), "the last seated sample cannot double as the exit report");
    gate.observe(sample(450, true, true, false, false, "IdleState", "idle", TARGET));
    check(!gate.clientExitConfirmed(), "lingering furniture reference blocks exit confirmation");
    gate.observe(sample(550, true, true, false, false, "IdleState", "idle", null));
    check(
        gate.clientExitConfirmed() && gate.complete(),
        "fresh client exit clears furniture reference");
  }

  private static RestPresentationGate gate() {
    return new RestPresentationGate(4096, 7, TARGET);
  }

  private static RestPresentationGate.Observation sample(
      long sampleMs,
      boolean fresh,
      boolean valid,
      boolean sitting,
      boolean animationStarted,
      String state,
      String action,
      RestPresentationGate.Target observedTarget) {
    boolean targetPresent = observedTarget != null;
    return new RestPresentationGate.Observation(
        fresh,
        sampleMs,
        4096,
        7,
        true,
        valid,
        sitting,
        animationStarted,
        state,
        action,
        targetPresent,
        targetPresent ? observedTarget.x() : -1,
        targetPresent ? observedTarget.y() : -1,
        targetPresent ? observedTarget.z() : -1,
        targetPresent ? observedTarget.objectIndex() : -1,
        targetPresent ? observedTarget.sprite() : "");
  }

  private static void check(boolean condition, String message) {
    if (!condition) throw new AssertionError(message);
  }

  private RestPresentationFixture() {}
}
