package net.akr.scenario.npc.core;

/** Allocation-free rotating visit order and bounded heavy-work window for street residents. */
public final class StreetVisitSchedule {
  private static final int MAX_HEAVY = 8;

  public static int indexAt(int cursor, int visit, int count) {
    if (count < 1 || cursor < 0 || cursor >= count || visit < 0 || visit >= count)
      throw new IllegalArgumentException("street_visit_order");
    return (cursor + visit) % count;
  }

  public static boolean heavyAt(int visit, int count) {
    if (count < 1 || visit < 0 || visit >= count)
      throw new IllegalArgumentException("street_visit_heavy");
    return visit < Math.min(MAX_HEAVY, count);
  }

  public static int advance(int cursor, int count) {
    if (count < 1 || cursor < 0 || cursor >= count)
      throw new IllegalArgumentException("street_visit_cursor");
    return cursor + 1 == count ? 0 : cursor + 1;
  }

  private StreetVisitSchedule() {}
}
