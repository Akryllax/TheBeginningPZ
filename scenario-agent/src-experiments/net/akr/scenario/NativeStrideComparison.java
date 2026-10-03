package net.akr.scenario;

import java.util.*;
import zombie.characters.IsoPlayer;

/** Measures two ordinary plan-driven controllers; owns no path or movement executor. */
final class NativeStrideComparison {
  private final NativeResidentController[] controllers;
  private final IsoPlayer[] bodies;
  private final double[] startX = new double[2], startY = new double[2];
  private final long[] firstMotion = new long[2];
  private long preparingAt, releasedAt;
  final double[] seconds = new double[2];
  final double[] preparationSeconds = new double[2];

  NativeStrideComparison(NativeResidentController[] controllers, IsoPlayer[] bodies) {
    if (controllers.length != 2 || bodies.length != 2)
      throw new IllegalArgumentException("stride_requires_two_controllers");
    this.controllers = controllers.clone();
    this.bodies = bodies.clone();
    for (int i = 0; i < 2; i++) {
      startX[i] = bodies[i].getX();
      startY[i] = bodies[i].getY();
      controllers[i].holdFixtureMovement(true);
    }
  }

  /** Observe after the caller ticks each controller exactly once, including during preparation. */
  boolean tick(long now) {
    if (preparingAt == 0) preparingAt = now;
    for (int i = 0; i < 2; i++)
      if (controllers[i].unresolved() || !bodies[i].isAlive())
        throw new IllegalStateException("stride_controller_failed:" + i);
    if (releasedAt == 0) {
      if (now - preparingAt > 60_000_000_000L)
        throw new IllegalStateException("stride_preparation_timeout");
      for (int i = 0; i < 2; i++) {
        if (Math.hypot(bodies[i].getX() - startX[i], bodies[i].getY() - startY[i]) > .02)
          throw new IllegalStateException("stride_moved_before_release:" + i);
        if (controllers[i].movementReady() && preparationSeconds[i] == 0)
          preparationSeconds[i] = (now - preparingAt) / 1e9;
      }
      if (controllers[0].movementReady() && controllers[1].movementReady()) {
        releasedAt = now;
        for (var controller : controllers) controller.holdFixtureMovement(false);
      }
      return false;
    }
    if (now - releasedAt > 60_000_000_000L) throw new IllegalStateException("stride_timeout");
    for (int i = 0; i < 2; i++) {
      var controller = controllers[i];
      if (controller.unresolved() || !bodies[i].isAlive())
        throw new IllegalStateException("stride_controller_failed:" + i);
      if (controller.bufferedSteps() > 8) throw new IllegalStateException("stride_window:" + i);
      if (seconds[i] > 0) continue;
      if (firstMotion[i] == 0
          && Math.hypot(bodies[i].getX() - startX[i], bodies[i].getY() - startY[i]) > .001)
        firstMotion[i] = now;
      if (!Set.of("WALK", "IDLE").contains(controller.state()))
        throw new IllegalStateException(
            "stride_interrupted:"
                + i
                + ":"
                + controller.state()
                + ":"
                + controller.interruptReason()
                + ":"
                + controller.logical().rawget("reason")
                + ":"
                + controller.actualPosition()
                + ":"
                + controller.perceptionDiagnostic()
                + ":"
                + controller.wireTrace());
      if ("completed".equals(controller.executionStatus())) {
        if (firstMotion[i] == 0
            || controller.completedEdges() != 50
            || Math.abs(bodies[i].getY() - startY[i] - 50) > .15
            || Math.abs(bodies[i].getX() - startX[i]) > .15)
          throw new IllegalStateException("stride_distance:" + i);
        seconds[i] = (now - firstMotion[i]) / 1e9;
      }
    }
    if (seconds[0] > 0 && seconds[1] > 0) {
      if (seconds[0] / seconds[1] < 1.7)
        throw new IllegalStateException("stride_run_not_faster:" + Arrays.toString(seconds));
      return true;
    }
    return false;
  }

  /** Stop only these controllers; the owning harness still disposes and retires their bodies. */
  void cancel() {
    for (var controller : controllers) controller.stop();
  }
}
