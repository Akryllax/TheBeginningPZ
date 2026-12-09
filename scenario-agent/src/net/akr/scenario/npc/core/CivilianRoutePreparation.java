package net.akr.scenario.npc.core;

import static net.akr.scenario.npc.core.CivilianNavigation.*;

import java.util.*;

/** Ordered, bounded speculative routes. This collection never executes effects. */
public final class CivilianRoutePreparation {
  public record Leg(
      CivilianPool.Token actor,
      long plan,
      String action,
      String predecessor,
      Tile origin,
      Tile goal,
      long geometry) {}

  public record Entry(Leg leg, List<Step> route, String status, String reason) {
    public Entry(Leg leg, List<Step> route, String status) {
      this(leg, route, status, "");
    }

    public Entry {
      route = List.copyOf(route);
    }
  }

  private final CivilianNavigationSettings settings;
  private final LinkedHashMap<Leg, Entry> entries = new LinkedHashMap<>();

  public CivilianRoutePreparation(CivilianNavigationSettings settings) {
    this.settings = settings;
  }

  /** Refresh the expected linear suffix, preserving only matching preparations. */
  public void expect(List<Leg> legs) {
    var desired = legs.subList(0, Math.min(settings.depth(), legs.size()));
    entries.keySet().retainAll(desired);
    var ordered = new LinkedHashMap<Leg, Entry>();
    for (Leg leg : desired)
      ordered.put(leg, entries.getOrDefault(leg, new Entry(leg, List.of(), "waiting")));
    entries.clear();
    for (var pair : ordered.entrySet()) {
      entries.put(pair.getKey(), pair.getValue());
      if (terminal(pair.getValue().status())) break;
    }
  }

  private static boolean terminal(String status) {
    return status.equals("budget") || status.startsWith("rejected");
  }

  /** Nearest missing leg; a failed prefix prevents speculation beyond it. */
  public Leg next() {
    for (Entry e : entries.values()) {
      if (terminal(e.status())) return null;
      if (!e.status().equals("ready")) return e.leg();
    }
    return null;
  }

  public void pending(Leg leg) {
    if (entries.containsKey(leg)) entries.put(leg, new Entry(leg, List.of(), "pending"));
  }

  /** Store a checked route only when its endpoints and combined node budget match. */
  public boolean ready(Leg leg, List<Step> route) {
    if (!entries.containsKey(leg)
        || route.isEmpty()
        || route.size() > MAX_ROUTE
        || !route.getFirst().at().equals(leg.origin())
        || !route.getLast().at().equals(leg.goal())) return false;
    int other =
        entries.values().stream()
            .filter(e -> !e.leg().equals(leg))
            .mapToInt(e -> e.route().size())
            .sum();
    if (other + route.size() > settings.maxNodes()) {
      reject(leg, "budget");
      return false;
    }
    entries.put(leg, new Entry(leg, route, "ready"));
    return true;
  }

  /** Discard dependent suffixes while retaining a diagnostic for the failed prefix. */
  public void reject(Leg leg, String reason) {
    boolean suffix = false;
    for (Leg key : new ArrayList<>(entries.keySet())) {
      if (key.equals(leg)) {
        entries.put(
            key,
            new Entry(key, List.of(), reason.equals("budget") ? "budget" : "rejected", reason));
        suffix = true;
      } else if (suffix) entries.remove(key);
    }
  }

  /** Consume one prepared action only at its actual starting tile and matching identity. */
  public List<Step> take(
      CivilianPool.Token actor, long plan, String action, Tile at, long geometry) {
    for (Entry e : new ArrayList<>(entries.values())) {
      Leg l = e.leg();
      if (l.actor().equals(actor)
          && l.plan() == plan
          && l.action().equals(action)
          && l.geometry() == geometry
          && l.origin().equals(at)
          && e.status().equals("ready")) {
        entries.remove(l);
        return e.route();
      }
    }
    return List.of();
  }

  public List<Entry> entries() {
    return List.copyOf(entries.values());
  }

  public void clear() {
    entries.clear();
  }
}
