package net.akr.scenario.npc.core;

import static net.akr.scenario.npc.core.CivilianNavigation.*;

import java.util.*;

/** Incremental loaded-neighborhood capture. Source calls stay on the game thread. */
public final class CivilianGraphCapture {
  public interface Source {
    long revision();

    /** null means missing/unknown. No more than 16 detached outgoing edges. */
    List<Edge> edges(Tile tile);

    double danger(Tile tile);

    default boolean complete(Tile tile) {
      return true;
    }
  }

  /**
   * Restrict discovery itself, so nearest intermediate targets cannot lie across unsupported edges.
   */
  public static Source executable(Source source, Set<Action> allowed) {
    Set<Action> actions = Set.copyOf(allowed);
    return new Source() {
      public long revision() {
        return source.revision();
      }

      public double danger(Tile tile) {
        return source.danger(tile);
      }

      public boolean complete(Tile tile) {
        return source.complete(tile);
      }

      public List<Edge> edges(Tile tile) {
        var edges = source.edges(tile);
        return edges == null
            ? null
            : edges.stream().filter(e -> actions.contains(e.action())).toList();
      }
    };
  }

  private final Source source;
  private final Tile origin;
  private final Tile goal;
  private final long revision;
  private final int radius;
  private final ArrayDeque<Tile> pending = new ArrayDeque<>();
  private final Set<Tile> visited = new HashSet<>();
  private final Map<Tile, List<Edge>> edges = new TreeMap<>();
  private final Map<Tile, Double> danger = new HashMap<>();
  private boolean stale, limited, unknown, goalReached, completedEarly;
  private int processed;

  public CivilianGraphCapture(Source source, Tile origin) {
    this(source, origin, 16, null, false);
  }

  public CivilianGraphCapture(Source source, Tile origin, int radius) {
    this(source, origin, radius, null, false);
  }

  /** Capture only the connected neighborhood needed to observe this goal. */
  public CivilianGraphCapture(Source source, Tile origin, int radius, Tile goal) {
    this(source, origin, radius, Objects.requireNonNull(goal, "capture_goal"), true);
  }

  private CivilianGraphCapture(
      Source source, Tile origin, int radius, Tile goal, boolean goalAware) {
    if (radius < 1 || radius > 31) throw new IllegalArgumentException("capture_radius");
    if (goalAware && goal == null) throw new IllegalArgumentException("capture_goal");
    this.radius = radius;
    this.source = source;
    this.origin = origin;
    this.goal = goalAware ? goal : null;
    revision = source.revision();
    pending.add(origin);
    visited.add(origin);
  }

  public int advance(int budget) {
    return advance(budget, Long.MAX_VALUE);
  }

  /** Native source calls cannot be preempted; yield before starting the next square. */
  public int advance(int budget, long deadline) {
    if (source.revision() != revision) {
      stale = true;
      pending.clear();
      return 0;
    }
    int used = 0;
    while (used < budget && !pending.isEmpty() && System.nanoTime() < deadline) {
      Tile at = pending.remove();
      used++;
      processed++;
      List<Edge> observed = source.edges(at);
      if (observed == null) {
        unknown = true;
        continue;
      }
      if (!source.complete(at)) unknown = true;
      if (observed.size() > 16) throw new IllegalArgumentException("source_edge_budget");
      var accepted = new ArrayList<Edge>();
      boolean terminal = goal != null && goal.equals(at);
      boolean omittedGoalBranch = false;
      for (Edge edge : observed) {
        Tile next = edge.to();
        if (Math.abs(next.x() - origin.x()) > radius || Math.abs(next.y() - origin.y()) > radius)
          continue;
        if (!visited.contains(next)) {
          // The goal's outgoing edges are observed for completeness, but no new branches are
          // needed once its own square has been captured.
          if (terminal) {
            omittedGoalBranch = true;
            continue;
          }
          if (visited.size() >= MAX_NODES) {
            limited = true;
            continue;
          }
          visited.add(next);
          pending.add(next);
        }
        accepted.add(edge);
      }
      edges.put(at, accepted);
      danger.put(at, source.danger(at));
      if (terminal) {
        goalReached = true;
        completedEarly = omittedGoalBranch || !pending.isEmpty();
        pending.clear();
      }
    }
    return used;
  }

  public boolean complete() {
    return pending.isEmpty();
  }

  public boolean limited() {
    return limited;
  }

  public boolean unknown() {
    return unknown;
  }

  /** Number of coordinates discovered, including queued work. */
  public int visitedCount() {
    return visited.size();
  }

  /** Number of source reads attempted, including reads that returned unknown. */
  public int processedCount() {
    return processed;
  }

  public int pendingCount() {
    return pending.size();
  }

  public boolean goalReached() {
    return goalReached;
  }

  /** Whether this goal-aware capture stopped before exhausting its bounded reachable graph. */
  public boolean completedEarly() {
    return completedEarly;
  }

  public Graph result() {
    if (stale || source.revision() != revision) throw new IllegalStateException("stale_geometry");
    if (!complete()) throw new IllegalStateException("capture_pending");
    var captured = new TreeMap<Tile, List<Edge>>();
    for (var entry : edges.entrySet())
      captured.put(
          entry.getKey(),
          entry.getValue().stream().filter(e -> edges.containsKey(e.to())).toList());
    var known = new TreeMap<Tile, List<Edge>>();
    for (var entry : captured.entrySet())
      known.put(
          entry.getKey(),
          entry.getValue().stream()
              .filter(e -> hasCapturedWalkSupports(entry.getKey(), e, captured))
              .toList());
    return new Graph(revision, known, danger);
  }

  private static boolean hasCapturedWalkSupports(
      Tile from, Edge edge, Map<Tile, List<Edge>> captured) {
    Tile to = edge.to();
    if (edge.action() != Action.WALK
        || from.z() != to.z()
        || from.x() == to.x()
        || from.y() == to.y()) return true;
    Tile horizontal = new Tile(to.x(), from.y(), from.z());
    Tile vertical = new Tile(from.x(), to.y(), from.z());
    return hasWalk(captured, from, horizontal)
        && hasWalk(captured, from, vertical)
        && hasWalk(captured, horizontal, to)
        && hasWalk(captured, vertical, to);
  }

  private static boolean hasWalk(Map<Tile, List<Edge>> captured, Tile from, Tile to) {
    return captured.getOrDefault(from, List.of()).stream()
        .anyMatch(e -> e.action() == Action.WALK && e.to().equals(to));
  }
}
