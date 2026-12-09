package net.akr.scenario;

import java.util.Properties;

/** Startup-only limits. Stress capacity is permitted solely in an explicit disposable profile. */
final class ResidentLimits {
  static int capacity = 4;
  static int groundAlternativeRadius = 16;
  static int streetStallSeconds = 30;
  static int planPrefetchDepth = 1;

  static long planningBudgetNanos = 1_000_000L;

  static void configure(String world, Properties properties) {
    planPrefetchDepth = Integer.parseInt(properties.getProperty("npc.plan_prefetch.depth", "1"));
    if (planPrefetchDepth < 0 || planPrefetchDepth > 2)
      throw new IllegalArgumentException("plan_prefetch_depth_0_to_2");
    NativeResidentRest.configure(properties);
    boolean stress =
        Boolean.parseBoolean(properties.getProperty("encounter.street.enabled", "false"))
            || Boolean.parseBoolean(properties.getProperty("headless.street", "false"));
    if (stress && !world.startsWith("AKR_DayOne_Test_"))
      throw new IllegalArgumentException("street_disposable_only");
    int radius =
        Integer.parseInt(
            properties.getProperty(
                "npc.navigation.ground_alternative_radius", stress ? "24" : "16"));
    if (radius < 1 || radius > 31)
      throw new IllegalArgumentException("ground_alternative_radius_1_to_31");
    int stall =
        Integer.parseInt(
            properties.getProperty("npc.navigation.street_stall_seconds", stress ? "60" : "30"));
    if (stall < 1 || stall > 180)
      throw new IllegalArgumentException("street_stall_seconds_1_to_180");
    double budget =
        Double.parseDouble(properties.getProperty("npc.navigation.adapter_budget_ms", "1"));
    if (!Double.isFinite(budget) || budget < .1 || budget > 5)
      throw new IllegalArgumentException("adapter_budget_ms_0.1_to_5");
    planningBudgetNanos = (long) (budget * 1_000_000);
    streetStallSeconds = stall;
    capacity = stress ? 32 : 4;
    groundAlternativeRadius = radius;
  }

  private ResidentLimits() {}
}
