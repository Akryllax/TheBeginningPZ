package net.akr.scenario.npc.core;

import static net.akr.scenario.npc.core.CivilianNavigation.Tile;

import java.util.*;

/** Bounded, expiring path-failure evidence and static-edge feedback for one resident. */
public final class CivilianNavigationDiagnostics {
  public static final int HISTORY_LIMIT = 4, EXCERPT_LIMIT = 32, FAILED_EDGE_LIMIT = 8;
  public static final long TTL_NANOS = 30_000_000_000L;
  public static final int RETRY_SUPPRESSION_THRESHOLD = 3;

  public record FailedEdge(Tile from, Tile to) {
    public FailedEdge {
      Objects.requireNonNull(from);
      Objects.requireNonNull(to);
      if (from.equals(to)) throw new IllegalArgumentException("failed_edge");
    }

    public FailedEdge reverse() {
      return new FailedEdge(to, from);
    }
  }

  public record Rejection(
      long atNanos,
      String stage,
      String reason,
      String obstacle,
      Tile goal,
      Tile from,
      Tile to,
      List<Tile> excerpt) {
    public Rejection {
      stage = bounded(stage, 64, "unknown");
      reason = bounded(reason, 320, "unknown");
      obstacle = bounded(obstacle, 128, "unknown");
      var copy = new ArrayList<Tile>();
      if (excerpt != null)
        for (Tile tile : excerpt) {
          if (tile == null) continue;
          copy.add(tile);
          if (copy.size() == EXCERPT_LIMIT) break;
        }
      if (from != null && to != null && !containsEdge(copy, from, to)) {
        copy.clear();
        copy.add(from);
        copy.add(to);
      }
      excerpt = List.copyOf(copy);
    }

    public FailedEdge failedEdge() {
      return from == null || to == null || from.equals(to) ? null : new FailedEdge(from, to);
    }
  }

  private record RetryKey(
      CivilianPool.Token actor,
      long mapRevision,
      Tile origin,
      Tile goal,
      FailedEdge edge,
      String obstacle) {}

  private record OverlayKey(long mapRevision, FailedEdge edge) {}

  private static final class Repeats {
    int count;
    long lastAt;

    Repeats(int count, long lastAt) {
      this.count = count;
      this.lastAt = lastAt;
    }
  }

  private final ArrayDeque<Rejection> history = new ArrayDeque<>();
  private final LinkedHashMap<OverlayKey, Long> overlays = new LinkedHashMap<>();
  private final LinkedHashMap<RetryKey, Repeats> repeats = new LinkedHashMap<>(16, .75f, true);

  /** Add one streamed/native rejection without inventing a route for an empty result. */
  public void record(Rejection rejection, long now) {
    purge(now);
    history.addLast(
        new Rejection(
            now,
            rejection.stage(),
            rejection.reason(),
            rejection.obstacle(),
            rejection.goal(),
            rejection.from(),
            rejection.to(),
            rejection.excerpt()));
    while (history.size() > HISTORY_LIMIT) history.removeFirst();
  }

  /** Record a native static execution collision and feed its edge into later searches. */
  public void recordStaticCollision(
      CivilianPool.Token actor,
      long mapRevision,
      Tile origin,
      Tile goal,
      Tile from,
      Tile to,
      String obstacle,
      String reason,
      List<Tile> route,
      int failedEdgeIndex,
      long now) {
    if (from == null || to == null || from.equals(to)) return;
    var edge = new FailedEdge(from, to);
    var points = excerpt(route, failedEdgeIndex, from, to);
    String cause = bounded(obstacle, 128, "unknown");
    record(new Rejection(now, "EXECUTION", reason, cause, goal, from, to, points), now);
    var key = new RetryKey(actor, mapRevision, origin, goal, edge, cause);
    var previous = repeats.get(key);
    repeats.put(
        key,
        new Repeats(
            previous == null || now - previous.lastAt >= TTL_NANOS ? 1 : previous.count + 1, now));
    while (repeats.size() > 32) repeats.remove(repeats.keySet().iterator().next());
    putOverlay(new OverlayKey(mapRevision, edge), now + TTL_NANOS);
    putOverlay(new OverlayKey(mapRevision, edge.reverse()), now + TTL_NANOS);
    purge(now);
  }

  private void putOverlay(OverlayKey key, long expiresAt) {
    overlays.remove(key);
    overlays.put(key, expiresAt);
    while (overlays.size() > FAILED_EDGE_LIMIT)
      overlays.remove(overlays.keySet().iterator().next());
  }

  /** Suppress another equivalent search after three blocked executions. */
  public boolean retrySuppressed(
      CivilianPool.Token actor, long mapRevision, Tile origin, Tile goal, long now) {
    purge(now);
    return repeats.entrySet().stream()
        .anyMatch(
            entry ->
                entry.getValue().count >= RETRY_SUPPRESSION_THRESHOLD
                    && entry.getKey().actor().equals(actor)
                    && entry.getKey().mapRevision() == mapRevision
                    && Objects.equals(entry.getKey().origin(), origin)
                    && Objects.equals(entry.getKey().goal(), goal));
  }

  public List<Rejection> history(long now) {
    purge(now);
    return List.copyOf(history);
  }

  /** Return at most eight directed edges, only for the current geometry revision. */
  public List<FailedEdge> failedEdges(long mapRevision, long now) {
    purge(now);
    overlays.keySet().removeIf(key -> key.mapRevision() != mapRevision);
    return overlays.keySet().stream().map(OverlayKey::edge).limit(FAILED_EDGE_LIMIT).toList();
  }

  public static List<Tile> excerpt(List<Tile> route, int failedEdgeIndex, Tile from, Tile to) {
    if (route == null || route.isEmpty()) {
      return from != null && to != null && !from.equals(to) ? List.of(from, to) : List.of();
    }
    int size = route.size();
    int start = 0;
    if (size > EXCERPT_LIMIT && failedEdgeIndex >= 0 && failedEdgeIndex + 1 < size) {
      start = Math.max(0, Math.min(failedEdgeIndex - 15, size - EXCERPT_LIMIT));
    }
    int end = Math.min(size, start + EXCERPT_LIMIT);
    var result = new ArrayList<>(route.subList(start, end));
    if (from != null && to != null && !containsEdge(result, from, to)) {
      return List.of(from, to);
    }
    return List.copyOf(result);
  }

  private static boolean containsEdge(List<Tile> points, Tile from, Tile to) {
    for (int i = 1; i < points.size(); i++)
      if (points.get(i - 1).equals(from) && points.get(i).equals(to)) return true;
    return false;
  }

  private void purge(long now) {
    history.removeIf(failure -> now - failure.atNanos() >= TTL_NANOS);
    overlays.entrySet().removeIf(entry -> now >= entry.getValue());
    repeats.entrySet().removeIf(entry -> now - entry.getValue().lastAt >= TTL_NANOS);
  }

  private static String bounded(String value, int maximum, String fallback) {
    if (value == null || value.isBlank()) return fallback;
    return value.substring(0, Math.min(maximum, value.length()));
  }
}
