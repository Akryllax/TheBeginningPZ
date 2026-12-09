package net.akr.scenario;

/** Detached unit/component checks. No game server, native simulation or player session. */
public final class RuntimeUnitFixture {
  public static void main(String[] args) throws Exception {
    TerminalJournalFixture.run();
    EventSchedulerFixture.run();
    PedestrianRuntimeFixture.run();
    EncounterRuntimeFixture.run();
    StreetRoutineFixture.run();
    StreetVisitScheduleFixture.run();
    StreetReplicaDriftFixture.run();
    CleanupFixture.run();
    NavigationDiagnosticsFixture.run();
    GoalCaptureFixture.run();
    CivilianMovementPolicyFixture.run();
    CivilianPassingYieldFixture.run();
    DoorwayCrossingFixture.run();
    ResidentRestFixture.run();
    RestPresentationFixture.run();
    FuturePlanBufferFixture.run();
    ResidentCourtesyFixture.run();
    CivilianFixture.run();
    ResidentExecutionFixture.run();
    ContinuousMovementFixture.run();
    NavigationPreparationFixture.run();
    NativeGaitSpeedFixture.run();
    PlannerTransportFixture.run();
    PlannerTransportFixture.multiplex();
    CivilianCombatFixture.run();
    OffscreenAdmissionFixture.run();
    ResidentPhysicsFixture.run();
    ProbeDriverFixture.run();
    TrafficTileObstacleFixture.run();
    ProbeImpactFixture.run();
    System.out.println(
        "Runtime unit/component layer passed; in-game functional validation not performed");
  }
}
