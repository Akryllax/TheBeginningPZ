package net.akr.scenario.npc.core;

/** Bounded progress watchdog. Replanning alone is not evidence of physical progress. */
public final class StreetProgress {
  private final long deadline;

  public StreetProgress() {
    this(30);
  }

  public StreetProgress(int seconds) {
    if (seconds < 1 || seconds > 180)
      throw new IllegalArgumentException("street_stall_seconds_1_to_180");
    deadline = seconds * 1_000_000_000L;
  }

  private long advancedAt;
  private double x, y;
  private int phase = -1;

  /** Planned waits suspend the movement deadline; movement must advance by at least half a tile. */
  public boolean stalled(long now, double px, double py, int milestone, boolean waiting) {
    if (advancedAt == 0 || waiting || milestone != phase || Math.hypot(px - x, py - y) >= .5) {
      advancedAt = now;
      x = px;
      y = py;
      phase = milestone;
    }
    return now - advancedAt > deadline;
  }
}
