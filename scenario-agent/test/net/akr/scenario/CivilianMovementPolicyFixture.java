package net.akr.scenario;

import java.util.Set;
import net.akr.scenario.npc.core.CivilianClearance;
import net.akr.scenario.npc.core.CivilianMovementPolicy;
import net.akr.scenario.npc.core.CivilianNavigation.Tile;
import net.akr.scenario.npc.core.StreetRoutine;

/** Focused checks for deterministic passage claims, safe waits and native-collision prediction. */
public final class CivilianMovementPolicyFixture {
  static void run() {
    // The higher-ID owner may be committed first: a fully clear lateral move frees its claim.
    assert !CivilianMovementPolicy.passagePhysicallyClear(true, -1, -.1, .4);
    assert !CivilianMovementPolicy.passageLaterallyClear(.9, .4);
    assert CivilianMovementPolicy.passageLaterallyClear(1.2, .4);
    assert CivilianMovementPolicy.passageLaterallyClear(-1.2, .4);
    assert !CivilianMovementPolicy.passageLaterallyClear(Double.NaN, .4);
    assert !CivilianMovementPolicy.physicalProp("Box", null, "WallObject", true, "wall");
    assert CivilianMovementPolicy.physicalProp("Box", null, null, true, "bin");
    assert !CivilianMovementPolicy.physicalProp("Floor", null, null, false, "floor");
    assert CivilianMovementPolicy.physicalProp(null, "mesh", null, false, "lamp");
    assert CivilianMovementPolicy.physicalProp(null, null, null, false, "lighting_outdoor_01_0");
    var corner = CivilianMovementPolicy.corridorCells(.99, .90, 1.09, 1.10, 0, 64);
    assert !CivilianMovementPolicy.corridorCells(1.5, .5, 1., 1., 0, 64).isEmpty();
    assert corner.contains(new Tile(1, 0, 0)) && corner.contains(new Tile(1, 1, 0));
    var exact = CivilianMovementPolicy.corridorCells(.5, .5, 1.5, 1.5, 0, 64);
    assert exact.containsAll(Set.of(new Tile(0, 1, 0), new Tile(1, 0, 0)));
    assert CivilianMovementPolicy.corridorCells(0, 0, 1000, 0, 0, 64).isEmpty();
    assert CivilianMovementPolicy.corridorCells(0, 0, 0, 0, 0, 64).size() == 1;
    assert CivilianMovementPolicy.passageRequestWins(10, 20, false);
    assert !CivilianMovementPolicy.passageRequestWins(20, 10, false);
    assert !CivilianMovementPolicy.passageRequestWins(10, 20, true);
    assert CivilianMovementPolicy.shouldBackOff(20, 10);
    assert !CivilianMovementPolicy.shouldBackOff(10, 20);
    int owner = 20;
    if (CivilianMovementPolicy.passageRequestWins(10, owner, false)) owner = 10;
    assert owner == 10 : "the lower ID did not preempt an uncommitted claim";
    assert !CivilianMovementPolicy.passageRequestWins(20, owner, false);
    assert !CivilianMovementPolicy.passageRequestWins(5, owner, true)
        : "a committed Actor lost a doorway it was already clearing";

    assert !CivilianMovementPolicy.occupiesPassage(-.5, .4);
    assert CivilianMovementPolicy.occupiesPassage(-.2, .4);
    assert !CivilianMovementPolicy.passagePhysicallyClear(false, -1, -.2, .4);
    assert !CivilianMovementPolicy.passagePhysicallyClear(true, -1, .3, .4);
    assert CivilianMovementPolicy.passagePhysicallyClear(true, -1, -.5, .4);
    assert !CivilianMovementPolicy.passagePhysicallyClear(false, -1, -.5, .4);
    assert CivilianMovementPolicy.passagePhysicallyClear(false, -1, .5, .4);

    var road = new Tile(1, 0, 0);
    var home = new Tile(4, 4, 0);
    var doorway = new Tile(3, 4, 0);
    assert !CivilianMovementPolicy.safeWaitingTile(road, Set.of(road), Set.of());
    assert !CivilianMovementPolicy.safeWaitingTile(home, Set.of(), Set.of(home));
    assert CivilianMovementPolicy.safeWaitingTile(home, Set.of(road), Set.of(doorway));

    // A native resolver-adjusted endpoint represents a prop collision (for example a pole/bin);
    // movement and client prediction must both reject that endpoint.
    assert !CivilianMovementPolicy.collisionResolved(10.5, 10.5, 10.34, 10.5);
    assert !CivilianMovementPolicy.collisionResolved(10.5, 10.5, 10.5, 10.19);
    assert CivilianMovementPolicy.collisionResolved(10.5, 10.5, 10.505, 10.5);
    assert CivilianMovementPolicy.verifiedPredictionDistance(1.0, .4, true) == .4;
    assert CivilianMovementPolicy.verifiedPredictionDistance(1.0, .4, false) == 0;

    var prediction = new CivilianMovementPolicy.MovementPrediction();
    prediction.reset();
    double peerX = .8, peerY = 0, clearance = .5;
    double currentFrameGap = CivilianClearance.distance(0, 0, .2, 0, peerX, peerY, peerX, peerY);
    assert currentFrameGap > clearance : "peer should be outside the current frame sweep";
    double[] predictedCorridor = new double[4];
    prediction.verifyToward(
        .2,
        0,
        3,
        0,
        .6,
        (fromX, fromY, toX, toY) -> {
          predictedCorridor[0] = fromX;
          predictedCorridor[1] = fromY;
          predictedCorridor[2] = toX;
          predictedCorridor[3] = toY;
          return CivilianClearance.distance(fromX, fromY, toX, toY, peerX, peerY, peerX, peerY)
              >= clearance;
        });
    assert Math.abs(predictedCorridor[0] - .2) < 1e-9
        : "prediction must start at the post-step position";
    assert Math.abs(predictedCorridor[2] - .8) < 1e-9
        : "prediction must check the full lookahead corridor";
    assert CivilianClearance.distance(
            predictedCorridor[0],
            predictedCorridor[1],
            predictedCorridor[2],
            predictedCorridor[3],
            peerX,
            peerY,
            peerX,
            peerY)
        < clearance;
    assert prediction.distance() == 0 : "unsafe courtesy lookahead must publish zero";

    double[] shortTarget = new double[2];
    prediction.verifyToward(
        .2,
        0,
        .35,
        0,
        .6,
        (fromX, fromY, toX, toY) -> {
          shortTarget[0] = toX;
          shortTarget[1] = toY;
          return true;
        });
    assert Math.abs(shortTarget[0] - .35) < 1e-9 && Math.abs(shortTarget[1]) < 1e-9
        : "short final prediction must stop at its route target";
    assert Math.abs(prediction.distance() - .15) < 1e-9;

    prediction.reset(); // A WAIT/BLOCKED/THREAT early exit begins with no prior-frame horizon.
    assert prediction.distance() == 0 : "early exit retained a stale prediction horizon";

    var route =
        StreetRoutine.outing(
            12,
            0,
            3,
            home,
            new Tile(4, 5, 0),
            new Tile(5, 4, 0),
            new Tile(6, 4, 0),
            new Tile(10, 4, 0),
            new Tile(14, 4, 0),
            new Tile(12, 4, 0),
            new Tile(4, 7, 0));
    var transit =
        Set.of(
            new Tile(4, 5, 0),
            new Tile(10, 4, 0),
            new Tile(14, 4, 0),
            new Tile(12, 4, 0),
            new Tile(4, 7, 0));
    for (var step : route)
      if (step.kind().equals("WAIT"))
        assert CivilianMovementPolicy.safeWaitingTile(step.at(), transit, Set.of());
  }

  public static void main(String[] args) {
    run();
  }

  private CivilianMovementPolicyFixture() {}
}
