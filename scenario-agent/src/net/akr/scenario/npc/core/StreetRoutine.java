package net.akr.scenario.npc.core;

import java.util.List;
import java.util.Set;
import net.akr.scenario.npc.core.CivilianNavigation.Tile;

/** Deterministic, bounded calm outing recipes; these are goals, never engine movement scripts. */
public final class StreetRoutine {
  public record Step(
      String kind, Tile at, String gait, double waitSeconds, String targetId, int durationSeconds) {
    public Step(String kind, Tile at, String gait, double waitSeconds) {
      this(kind, at, gait, waitSeconds, "", 0);
    }

    public Step {
      if (at == null
          || !(kind.equals("WALK") || kind.equals("WAIT") || kind.equals("REST"))
          || !(gait.equals("WALK") || gait.equals("RUN") || gait.equals("IDLE"))
          || !Double.isFinite(waitSeconds)
          || waitSeconds < 0
          || waitSeconds > 90) throw new IllegalArgumentException("street_step");
      if (kind.equals("REST")
          && (targetId == null
              || targetId.isBlank()
              || targetId.length() > 160
              || durationSeconds < 1
              || durationSeconds > 180)) throw new IllegalArgumentException("street_rest_target");
    }
  }

  public static String role(int slot) {
    if (slot < 0 || slot >= 32) throw new IllegalArgumentException("street_slot");
    return slot < 8 ? "indoor" : slot < 20 ? "walker" : slot < 28 ? "jogger" : "yard";
  }

  public static List<Step> outing(
      int slot,
      int cycle,
      long seed,
      Tile home,
      Tile entry,
      Tile roomA,
      Tile roomB,
      Tile a,
      Tile b,
      Tile c,
      Tile yard) {
    int variation = (int) Math.floorMod(seed + slot * 17L + cycle * 13L, 3);
    Tile first = variation == 0 ? a : variation == 1 ? b : c;
    Tile second = variation == 0 ? b : variation == 1 ? c : a;
    var steps =
        switch (role(slot)) {
          case "indoor" ->
              List.of(
                  walk(roomA),
                  waitAt(roomA, 8 + variation * 3),
                  walk(roomB),
                  waitAt(roomB, 10),
                  walk(home),
                  waitAt(home, 15 + variation * 5));
          case "walker" ->
              List.of(
                  walk(entry),
                  walk(first),
                  walk(second),
                  walk(home),
                  waitAt(home, 20 + variation * 5));
          case "jogger" ->
              List.of(
                  walk(entry),
                  run(first),
                  run(second),
                  run(entry),
                  walk(home),
                  waitAt(home, 25 + variation * 5));
          default -> List.of(walk(yard), walk(entry), walk(home), waitAt(home, 25));
        };
    var transit = Set.copyOf(List.of(entry, first, second, a, b, c, yard));
    for (var step : steps)
      if (step.kind().equals("WAIT")
          && !CivilianMovementPolicy.safeWaitingTile(step.at(), transit, Set.of()))
        throw new IllegalArgumentException("street_wait_on_transit_tile");
    return steps;
  }

  private static Step walk(Tile at) {
    return new Step("WALK", at, "WALK", 0);
  }

  private static Step run(Tile at) {
    return new Step("WALK", at, "RUN", 0);
  }

  private static Step waitAt(Tile at, double seconds) {
    return new Step("WAIT", at, "IDLE", seconds);
  }

  /**
   * A committed visit to native furniture, followed by return to the resident's safe home point.
   */
  public static List<Step> restAt(Tile home, Tile approach, String targetId, int seconds) {
    return List.of(
        walk(approach),
        new Step("REST", approach, "IDLE", 0, targetId, seconds),
        walk(home),
        waitAt(home, 8));
  }

  private StreetRoutine() {}
}
