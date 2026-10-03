package net.akr.scenario.npc.core;

import static net.akr.scenario.npc.core.CivilianNavigation.*;

import java.util.*;

/** Short-lived obstacle snapshot layered over static geometry, never cached as geometry. */
public final class CivilianObstacleSource implements CivilianGraphCapture.Source {
  private final CivilianGraphCapture.Source geometry;
  private final Set<Tile> occupied;

  public CivilianObstacleSource(
      CivilianGraphCapture.Source geometry, Set<Tile> occupied, Tile origin) {
    if (occupied.size() > 64) throw new IllegalArgumentException("local_obstacle_budget");
    this.geometry = geometry;
    var copy = new HashSet<>(occupied);
    copy.remove(origin);
    this.occupied = Set.copyOf(copy);
  }

  public long revision() {
    return geometry.revision();
  }

  public boolean complete(Tile at) {
    return geometry.complete(at);
  }

  public double danger(Tile at) {
    return geometry.danger(at);
  }

  public List<Edge> edges(Tile at) {
    var edges = geometry.edges(at);
    if (edges == null) return null;
    return edges.stream()
        .filter(
            e -> {
              Tile to = e.to();
              if (occupied.contains(to)) return false;
              if (at.x() != to.x() && at.y() != to.y())
                return !occupied.contains(new Tile(at.x(), to.y(), at.z()))
                    && !occupied.contains(new Tile(to.x(), at.y(), at.z()));
              return true;
            })
        .toList();
  }
}
