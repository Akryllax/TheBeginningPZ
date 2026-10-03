package net.akr.scenario.npc.core;

import java.util.Properties;

/** Immutable server-local speculative navigation limits; no client controls these values. */
public record CivilianNavigationSettings(int depth, int maxNodes, int speculativeJobs) {
  public static final int DEFAULT_DEPTH = 1, DEFAULT_NODES = 512, DEFAULT_JOBS = 1;
  public static final CivilianNavigationSettings DEFAULT =
      new CivilianNavigationSettings(DEFAULT_DEPTH, DEFAULT_NODES, DEFAULT_JOBS);

  public CivilianNavigationSettings {
    if (depth < 0
        || depth > 6
        || maxNodes < 128
        || maxNodes > 768
        || speculativeJobs < 1
        || speculativeJobs > 2) throw new IllegalArgumentException("npc_prefetch_settings_range");
  }

  /** Parse strict bounded overrides from the server agent properties. */
  public static CivilianNavigationSettings read(Properties p) {
    return new CivilianNavigationSettings(
        Integer.parseInt(p.getProperty("npc.prefetch.depth", "1")),
        Integer.parseInt(p.getProperty("npc.prefetch.max_nodes_per_actor", "512")),
        Integer.parseInt(p.getProperty("npc.prefetch.max_running_jobs", "1")));
  }
}
