package net.akr.scenario;

import java.util.*;
import net.akr.scenario.npc.core.CivilianNavigation.Tile;
import net.akr.scenario.npc.core.StreetRoutine;

/** Pure signature and depth checks for speculative plan promotion. */
public final class FuturePlanBufferFixture {
  public static void main(String[] args) {
    run();
  }

  public static void run() {
    depthsAndPromotion();
    mismatchDiscardsDependentSuffix();
    immutableCandidate();
    fractionalCoordinatesAndRestDuration();
    System.out.println("Future plan buffer: guarded promotion and outing validation passed");
  }

  private static void depthsAndPromotion() {
    var source = signature(4, 9, 1, 100, 100, 0);
    var predicted = signature(7, 9, 2, 120, 110, 0);
    var guard = new FuturePlanBuffer.Guard(source, predicted, "outing:4:last");
    var buffer = new FuturePlanBuffer();
    check(buffer.offer(guard, plan("resident-a")), "default depth admits one future plan");
    check(!buffer.offer(guard, plan("resident-a")), "default depth is one");
    var promoted = buffer.promoteOnCompletion(predicted, "outing:4:last");
    check(promoted.isPresent(), "predicted facts may advance from source facts");
    check(promoted.orElseThrow().guard().equals(guard), "promotion preserves source guard");
    check(buffer.size("resident-a", 9) == 0, "promoted entry is removed");

    check(!new FuturePlanBuffer(0).offer(guard, plan("resident-a")), "depth zero disables work");
    var two = new FuturePlanBuffer(2);
    check(two.offer(guard, plan("resident-a")), "depth two first entry");
    check(two.offer(guard, plan("resident-a")), "depth two second entry");
    check(!two.offer(guard, plan("resident-a")), "depth two remains bounded");
    check(rejects(() -> new FuturePlanBuffer(3)), "depth above two is rejected");
  }

  private static void mismatchDiscardsDependentSuffix() {
    var source = signature(4, 9, 1, 100, 100, 0);
    var predicted = signature(7, 9, 2, 120, 110, 2);
    var guard = new FuturePlanBuffer.Guard(source, predicted, "outing:4:last");
    var buffer = new FuturePlanBuffer(2);
    check(buffer.offer(guard, plan("resident-a")), "first dependent candidate");
    check(buffer.offer(guard, plan("resident-a")), "second dependent candidate");
    check(
        buffer.promoteOnCompletion(signature(7, 9, 3, 120, 110, 2), "outing:4:last").isEmpty(),
        "facts mismatch rejects promotion");
    check(buffer.size("resident-a", 9) == 0, "facts mismatch clears suffix");

    check(buffer.offer(guard, plan("resident-a")), "candidate after clear");
    check(
        buffer.promoteOnCompletion(predicted, "another-predecessor").isEmpty(),
        "predecessor mismatch rejects promotion");
    check(buffer.size("resident-a", 9) == 0, "predecessor mismatch clears candidate");
  }

  private static void immutableCandidate() {
    var nested = new LinkedHashMap<Object, Object>();
    nested.put("kind", "WALK");
    var actions = new LinkedHashMap<Object, Object>();
    actions.put(1d, nested);
    var plan = new LinkedHashMap<Object, Object>();
    plan.put("actions", actions);
    var buffer = new FuturePlanBuffer();
    var guard =
        new FuturePlanBuffer.Guard(
            signature(4, 9, 1, 100, 100, 0), signature(7, 9, 2, 120, 110, 0), "outing:4:last");
    check(buffer.offer(guard, plan), "candidate accepted");
    nested.put("kind", "WAIT");
    var copy = buffer.promoteOnCompletion(guard.predictedTerminal(), "outing:4:last").orElseThrow();
    var copiedActions = (Map<?, ?>) copy.plan().get("actions");
    var copiedStep = (Map<?, ?>) copiedActions.get(1d);
    check("WALK".equals(copiedStep.get("kind")), "candidate detached from caller mutation");
    check(
        rejects(() -> ((Map<Object, Object>) copiedStep).put("kind", "WAIT")),
        "candidate immutable");
  }

  private static void fractionalCoordinatesAndRestDuration() {
    var walk = new StreetRoutine.Step("WALK", new Tile(10, 20, 0), "WALK", 0);
    var rest = new StreetRoutine.Step("REST", new Tile(10, 20, 0), "IDLE", 0, "chair-10-20", 30);
    var steps = List.of(walk, rest);
    var walkAction = new LinkedHashMap<Object, Object>();
    walkAction.put("kind", 2d);
    walkAction.put("target", point(10.5, 20.5, 0));
    walkAction.put("locomotion", 2d);
    walkAction.put("id", "future:walk");
    var restAction = new LinkedHashMap<Object, Object>();
    restAction.put("kind", 4d);
    restAction.put("target", point(10.5, 20.5, 0));
    restAction.put("target_id", "chair-10-20");
    restAction.put("duration_hours", 30d / 3600d);
    restAction.put("id", "future:rest");
    var actions = new LinkedHashMap<Object, Object>();
    actions.put(1d, walkAction);
    actions.put(2d, restAction);
    var plan = new LinkedHashMap<Object, Object>();
    plan.put("resident_id", "resident-a");
    plan.put("generation", 9d);
    plan.put("based_on_revision", 7d);
    plan.put("plan_revision", 13d);
    plan.put("goal", "civilian_outing");
    plan.put("actions", actions);
    var predicted = signature(7, 9, 12, 10.5, 20.5, 0);

    check(
        FuturePlanValidator.matches(plan, steps, predicted),
        "centered targets and fractional REST hours preserve the selected outing");
    restAction.put("duration_hours", 31d / 3600d);
    check(
        !FuturePlanValidator.matches(plan, steps, predicted),
        "REST duration mismatch rejects plan");
    restAction.remove("duration_hours");
    check(
        !FuturePlanValidator.matches(plan, steps, predicted), "missing REST duration rejects plan");
    restAction.put("duration_hours", 30d / 3600d);
    walkAction.put("target", point(10.75, 20.5, 0));
    check(!FuturePlanValidator.matches(plan, steps, predicted), "target mismatch rejects plan");
  }

  private static FuturePlanBuffer.Signature signature(
      long facts, long generation, long plan, double x, double y, long geometry) {
    return new FuturePlanBuffer.Signature(
        "resident-a", generation, facts, plan, new FuturePlanBuffer.Origin(x, y, 0), geometry);
  }

  private static Map<Object, Object> plan(String resident) {
    return new LinkedHashMap<>(Map.of("resident_id", resident, "actions", Map.of(1d, "WALK")));
  }

  private static Map<Object, Object> point(double x, double y, double z) {
    return new LinkedHashMap<>(Map.of("x", x, "y", y, "z", z));
  }

  private static boolean rejects(Runnable operation) {
    try {
      operation.run();
      return false;
    } catch (RuntimeException expected) {
      return true;
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) throw new AssertionError(message);
  }
}
