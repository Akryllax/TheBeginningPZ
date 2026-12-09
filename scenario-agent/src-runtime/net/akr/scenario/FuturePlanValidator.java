package net.akr.scenario;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import net.akr.scenario.npc.core.CivilianNavigation.Tile;
import net.akr.scenario.npc.core.StreetRoutine;

/** Pure checks that a speculative worker plan still represents its server-selected outing. */
final class FuturePlanValidator {
  private FuturePlanValidator() {}

  static boolean matches(
      Map<?, ?> plan, List<StreetRoutine.Step> steps, FuturePlanBuffer.Signature predicted) {
    if (!Objects.equals(plan.get("resident_id"), predicted.residentId())
        || integer(plan, "generation") != predicted.generation()
        || integer(plan, "based_on_revision") != predicted.factsRevision()
        || integer(plan, "plan_revision") <= predicted.planRevision()
        || !"civilian_outing".equals(plan.get("goal"))
        || !(plan.get("actions") instanceof Map<?, ?> actions)
        || actions.size() != steps.size()) return false;

    for (int index = 0; index < steps.size(); index++) {
      if (!(actions.get((double) index + 1) instanceof Map<?, ?> action)) return false;
      StreetRoutine.Step step = steps.get(index);
      if (integer(action, "kind") != kind(step.kind())
          || !samePoint(action.get("target"), point(step.at()))) return false;
      if ("WALK".equals(step.kind()) && integer(action, "locomotion") != gait(step.gait()))
        return false;
      if ("REST".equals(step.kind())
          && (!Objects.equals(action.get("target_id"), step.targetId())
              || !sameDuration(action, step.durationSeconds()))) return false;
      if (!(action.get("id") instanceof String id) || id.isBlank() || id.length() > 160)
        return false;
    }
    return true;
  }

  private static int kind(String kind) {
    return switch (kind) {
      case "WAIT" -> 1;
      case "WALK" -> 2;
      case "REST" -> 4;
      default -> -1;
    };
  }

  private static int gait(String gait) {
    return switch (gait) {
      case "IDLE" -> 1;
      case "WALK" -> 2;
      case "RUN" -> 3;
      default -> -1;
    };
  }

  private static Map<Object, Object> point(Tile tile) {
    return Map.of("x", tile.x() + .5, "y", tile.y() + .5, "z", (double) tile.z());
  }

  private static boolean samePoint(Object actual, Map<Object, Object> expected) {
    if (!(actual instanceof Map<?, ?> point)) return false;
    return decimal(point, "x") == decimal(expected, "x")
        && decimal(point, "y") == decimal(expected, "y")
        && decimal(point, "z") == decimal(expected, "z");
  }

  private static long integer(Map<?, ?> values, String key) {
    Object value = values.get(key);
    if (!(value instanceof Number number) || !Double.isFinite(number.doubleValue()))
      return Long.MIN_VALUE;
    double decimal = number.doubleValue();
    return decimal == Math.rint(decimal) ? number.longValue() : Long.MIN_VALUE;
  }

  private static double decimal(Map<?, ?> values, String key) {
    Object value = values.get(key);
    return value instanceof Number number ? number.doubleValue() : Double.NaN;
  }

  private static boolean sameDuration(Map<?, ?> action, int expectedSeconds) {
    double hours = decimal(action, "duration_hours");
    return Double.isFinite(hours) && Math.abs(hours * 3600d - expectedSeconds) <= 1e-6;
  }
}
