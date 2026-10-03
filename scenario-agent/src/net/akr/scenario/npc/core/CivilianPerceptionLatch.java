package net.akr.scenario.npc.core;

import static net.akr.scenario.npc.core.CivilianNavigation.*;

/** Carries a completed calm sweep across the bounded Java/Lua decision cadence. */
public final class CivilianPerceptionLatch {
  public static final long MAX_AGE_NANOS = 500_000_000L;
  private CivilianPerception.Observation pending;
  private Tile position;

  /**
   * Remember fresh calm evidence; visible threats or an unloaded page invalidate it immediately.
   *
   * @param observation bounded sampler result
   * @param at exact tile when sampled
   * @param unloaded whether this sample encountered an unloaded square
   */
  public void observe(CivilianPerception.Observation observation, Tile at, boolean unloaded) {
    if (unloaded || !observation.threats().isEmpty()) {
      clear();
    } else if (observation.known()) {
      pending = observation;
      position = at;
    }
  }

  /**
   * Use a completion pulse only near its original position and within half a second.
   *
   * @param current latest observation, which retains priority when known
   * @param at current Actor tile
   * @param now monotonic nanosecond clock
   * @return current observation or a still-valid calm completion pulse
   */
  public CivilianPerception.Observation choose(
      CivilianPerception.Observation current, Tile at, long now) {
    if (pending != null
        && (now < pending.sampledAt()
            || now - pending.sampledAt() > MAX_AGE_NANOS
            || at.z() != position.z()
            || at.distance(position) > 2)) clear();
    return !current.known() && pending != null ? pending : current;
  }

  /** Acknowledge only after the Lua model actually consumes the decision. */
  public void clear() {
    pending = null;
    position = null;
  }
}
