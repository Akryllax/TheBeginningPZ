package net.akr.scenario;

import static net.akr.scenario.npc.core.CivilianNavigation.*;

import java.util.*;
import net.akr.scenario.npc.core.*;

/** Bounded history, edge preservation, expiry and equivalent retry suppression regressions. */
final class NavigationDiagnosticsFixture {
  static void run() {
    var actor = new CivilianPool.Token("epoch", 4096, 7, "resident", 3);
    var diagnostics = new CivilianNavigationDiagnostics();
    Tile origin = new Tile(0, 0, 0), goal = new Tile(99, 0, 0);
    var route = new ArrayList<Tile>();
    for (int x = 0; x < 100; x++) route.add(new Tile(x, 0, 0));
    Tile from = route.get(80), to = route.get(81);
    var excerpt = CivilianNavigationDiagnostics.excerpt(route, 80, from, to);
    check(excerpt.size() == 32, "path excerpt bound");
    check(
        excerpt.contains(from)
            && excerpt.contains(to)
            && excerpt.indexOf(to) == excerpt.indexOf(from) + 1,
        "failed edge retained in excerpt");
    check(
        CivilianNavigationDiagnostics.excerpt(List.of(), -1, null, null).isEmpty(),
        "empty result has no invented path");
    var detachedEdge =
        new CivilianNavigationDiagnostics.FailedEdge(new Tile(200, 0, 0), new Tile(201, 0, 0));
    check(
        CivilianNavigationDiagnostics.excerpt(
                List.of(origin, new Tile(1, 0, 0)), -1, detachedEdge.from(), detachedEdge.to())
            .equals(List.of(detachedEdge.from(), detachedEdge.to())),
        "unrelated excerpt is replaced by the actual failed edge");

    long now = 1_000_000_000L;
    for (int i = 0; i < 6; i++)
      diagnostics.record(
          new CivilianNavigationDiagnostics.Rejection(
              now + i,
              "VALIDATING",
              "candidate_rejected_" + i,
              "native_obstacle",
              goal,
              from,
              to,
              excerpt),
          now + i);
    var history = diagnostics.history(now + 6);
    check(history.size() == CivilianNavigationDiagnostics.HISTORY_LIMIT, "four-entry history cap");
    check(history.getFirst().reason().equals("candidate_rejected_2"), "history keeps newest");
    check(
        diagnostics.history(now + 6 + CivilianNavigationDiagnostics.TTL_NANOS).isEmpty(),
        "history expires after thirty seconds");

    diagnostics = new CivilianNavigationDiagnostics();
    for (int i = 1; i <= 2; i++)
      diagnostics.recordStaticCollision(
          actor,
          4,
          origin,
          goal,
          from,
          to,
          "native_collision:80,0",
          "native_collision",
          route,
          80,
          now + i);
    check(
        !diagnostics.retrySuppressed(actor, 4, origin, goal, now + 2),
        "first two equivalent failures remain retryable");
    diagnostics.recordStaticCollision(
        actor,
        4,
        origin,
        goal,
        from,
        to,
        "native_collision:80,0",
        "native_collision",
        route,
        80,
        now + 3);
    check(
        diagnostics.retrySuppressed(actor, 4, origin, goal, now + 3),
        "third equivalent collision suppresses retry");
    check(
        !diagnostics.retrySuppressed(actor, 5, origin, goal, now + 3),
        "new geometry revision permits retry");
    check(
        !diagnostics.retrySuppressed(actor, 4, new Tile(1, 0, 0), goal, now + 3),
        "changed route origin permits retry");
    check(
        !diagnostics.retrySuppressed(actor, 4, origin, new Tile(99, 1, 0), now + 3),
        "changed goal permits retry");
    check(
        !diagnostics.retrySuppressed(
            new CivilianPool.Token("epoch", 4096, 8, "resident", 4), 4, origin, goal, now + 3),
        "reused actor generation permits retry");
    var edges = diagnostics.failedEdges(4, now + 3);
    check(edges.size() == 2, "failed edge overlay includes reverse edge");
    check(
        edges.contains(new CivilianNavigationDiagnostics.FailedEdge(from, to)),
        "failed edge retained");
    check(
        diagnostics.failedEdges(4, now + 3 + CivilianNavigationDiagnostics.TTL_NANOS).isEmpty(),
        "failed edge feedback expires");
    check(
        !diagnostics.retrySuppressed(
            actor, 4, origin, goal, now + 3 + CivilianNavigationDiagnostics.TTL_NANOS),
        "equivalent failure suppression expires");
  }

  private static void check(boolean condition, String label) {
    if (!condition) throw new AssertionError(label);
  }
}
