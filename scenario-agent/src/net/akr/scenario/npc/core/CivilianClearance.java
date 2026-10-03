package net.akr.scenario.npc.core;

/** Swept relative displacement; tile membership alone cannot describe body clearance. */
public final class CivilianClearance {
  private CivilianClearance() {}

  public static double distance(
      double x, double y, double nx, double ny, double ox, double oy, double onx, double ony) {
    double ax = x - ox, ay = y - oy, dx = nx - onx - ax, dy = ny - ony - ay;
    double length = dx * dx + dy * dy;
    double t = length < 1e-12 ? 0 : Math.max(0, Math.min(1, -(ax * dx + ay * dy) / length));
    return Math.hypot(ax + t * dx, ay + t * dy);
  }
}
