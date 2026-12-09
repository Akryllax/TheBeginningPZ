package net.akr.scenario;

import net.akr.scenario.npc.core.CivilianPassingYield;

/** Focused deterministic tests for clearance-first yield choices and release. */
public final class CivilianPassingYieldFixture {
  static void run() {
    var candidates = CivilianPassingYield.candidates(1, 0);
    assert candidates.size() == 15;
    assert Math.abs(candidates.get(0).x()) < 1e-9;
    assert Math.abs(candidates.get(0).y() - 1.2) < 1e-9 : "first proposal was not lateral/long";
    assert Math.abs(candidates.get(1).y() + 1.2) < 1e-9;
    assert Math.abs(candidates.get(4).x() - 1.2) < 1e-9 : "axial proposal preceded lateral";
    assert Math.abs(candidates.get(5).y() - .8) < 1e-9 : "short proposal preceded useful range";
    assert CivilianPassingYield.candidates(0, 0).isEmpty();
    assert CivilianPassingYield.candidates(Double.NaN, 1).isEmpty();

    assert !CivilianPassingYield.peerClearedDoorway(-1, -.48, .4);
    assert CivilianPassingYield.peerClearedDoorway(-1, -.481, .4);
    assert !CivilianPassingYield.peerClearedDoorway(-1, .8, .4);
    assert !CivilianPassingYield.peerClearedDoorway(0, -.8, .4);
    assert !CivilianPassingYield.bodiesClear(0, 0, .4, .8, 0, .4);
    assert CivilianPassingYield.bodiesClear(0, 0, .4, .881, 0, .4);
    assert CivilianPassingYield.peerPassedBehind(1, 0, 0, 0, 1, 0, .5) == false;
    assert CivilianPassingYield.peerPassedBehind(-.51, 0, 0, 0, 1, 0, .5);
    assert !CivilianPassingYield.peerPassedBehind(-.5, 0, 0, 0, 1, 0, .5);
    assert !CivilianPassingYield.peerPassedBehind(-1, 0, 0, 0, 0, 0, .5);
    assert !CivilianPassingYield.passedPoint(.5, 0, 1, 0, 1, 0, .5);
    assert CivilianPassingYield.passedPoint(1.501, 0, 1, 0, 1, 0, .5);
    assert !CivilianPassingYield.passedPoint(2, 0, 1, 0, 0, 0, .5);
    assert !CivilianPassingYield.timedOut(9, 10, 1);
    assert !CivilianPassingYield.timedOut(20, 10, 0);
    assert !CivilianPassingYield.timedOut(19, 10, 10);
    assert CivilianPassingYield.timedOut(20, 10, 10);
  }

  public static void main(String[] args) {
    run();
  }

  private CivilianPassingYieldFixture() {}
}
