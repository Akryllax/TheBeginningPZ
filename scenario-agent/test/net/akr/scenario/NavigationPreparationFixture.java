package net.akr.scenario;

import static net.akr.scenario.npc.core.CivilianNavigation.*;

import java.util.*;
import net.akr.scenario.npc.core.*;

/** Regression checks for independent lookahead depth, suffix invalidation and subtile clearance. */
final class NavigationPreparationFixture {
  static void run() {
    var token = new CivilianPool.Token("epoch", 4096, 1, "r", 1);
    var legs = new ArrayList<CivilianRoutePreparation.Leg>();
    for (int i = 0; i < 4; i++)
      legs.add(
          new CivilianRoutePreparation.Leg(
              token, 1, "a" + i, "a" + (i - 1), new Tile(i, 0, 0), new Tile(i + 1, 0, 0), 1));
    for (int depth : new int[] {0, 1, 2, 3}) {
      var store = new CivilianRoutePreparation(new CivilianNavigationSettings(depth, 512, 1));
      store.expect(legs);
      ContinuousMovementFixture.check(store.entries().size() == depth, "configured depth");
      for (int i = 0; i < depth; i++) {
        var leg = store.next();
        store.pending(leg);
        ContinuousMovementFixture.check(
            store.ready(
                leg,
                List.of(new Step(leg.origin(), Action.WALK), new Step(leg.goal(), Action.WALK))),
            "prepare linear prefix");
      }
      if (depth > 0) {
        ContinuousMovementFixture.check(
            store.take(token, 2, "a0", new Tile(0, 0, 0), 1).isEmpty(), "stale plan");
        ContinuousMovementFixture.check(
            store.take(token, 1, "a0", new Tile(0, 0, 0), 2).isEmpty(), "stale geometry");
        ContinuousMovementFixture.check(
            store.take(token, 1, "a0", new Tile(0, 0, 0), 1).size() == 2, "exact promotion");
      }
    }
    var store = new CivilianRoutePreparation(new CivilianNavigationSettings(3, 128, 1));
    store.expect(legs);
    store.reject(legs.get(0), "NO_PATH:live_overlay_limit");
    ContinuousMovementFixture.check(
        store.entries().size() == 1 && store.next() == null, "rejected prefix drops successors");
    store.expect(legs);
    ContinuousMovementFixture.check(
        store.entries().size() == 1 && store.next() == null,
        "refresh cannot resurrect rejected dependencies");
    store.clear();
    store.expect(legs);
    var large = new ArrayList<Step>();
    for (int i = 0; i < 126; i++) large.add(new Step(new Tile(0, 0, 0), Action.WALK));
    large.add(new Step(new Tile(1, 0, 0), Action.WALK));
    ContinuousMovementFixture.check(store.ready(legs.get(0), large), "bounded first route");
    ContinuousMovementFixture.check(
        !store.ready(
            legs.get(1),
            List.of(
                new Step(new Tile(1, 0, 0), Action.WALK),
                new Step(new Tile(2, 0, 0), Action.WALK))),
        "combined node budget");
    var p = new Properties();
    p.setProperty("npc.prefetch.depth", "3");
    ContinuousMovementFixture.check(
        CivilianNavigationSettings.read(p).depth() == 3, "server properties");
    p.setProperty("npc.prefetch.depth", "-1");
    try {
      CivilianNavigationSettings.read(p);
      throw new AssertionError("invalid settings admitted");
    } catch (IllegalArgumentException expected) {
    }
    ContinuousMovementFixture.check(
        CivilianClearance.distance(.2, .5, .8, .5, .5, .5, .5, .5) < .001, "same tile crossing");
    ContinuousMovementFixture.check(
        CivilianClearance.distance(0, 0, 1, 0, 1, 0, 0, 0) < .001, "opposing sweeps");
    ContinuousMovementFixture.check(
        CivilianClearance.distance(0, 0, 1, 0, 0, 1, 1, 1) > .99, "parallel clearance");
    CivilianGraphCapture.Source source =
        new CivilianGraphCapture.Source() {
          public long revision() {
            return 1;
          }

          public double danger(Tile t) {
            return 0;
          }

          public List<Edge> edges(Tile t) {
            return List.of(
                new Edge(new Tile(1, 0, 0), Action.WALK, 1),
                new Edge(new Tile(1, 1, 0), Action.WALK, 1.4),
                new Edge(new Tile(0, 1, 0), Action.WALK, 1));
          }
        };
    var dynamic =
        new CivilianObstacleSource(
            source, Set.of(new Tile(1, 0, 0), new Tile(0, 0, 0)), new Tile(0, 0, 0));
    ContinuousMovementFixture.check(
        dynamic.edges(new Tile(0, 0, 0)).size() == 1,
        "occupied destination and diagonal corner excluded");
    ContinuousMovementFixture.check(
        source.edges(new Tile(0, 0, 0)).size() == 3,
        "dynamic observations do not mutate static geometry");
    var requests =
        new CivilianPathRequests<String>(
            new CivilianPathRequests.Driver<>() {
              public void request(
                  String body,
                  CivilianPathRequests.Point start,
                  CivilianPathRequests.Point goal,
                  java.util.function.Consumer<List<CivilianPathRequests.Point>> success,
                  Runnable failed) {
                ContinuousMovementFixture.check(
                    body.equals("active"), "active request precedes queued speculation");
              }

              public void cancel(String body) {}
            },
            key -> true);
    var at = new CivilianPathRequests.Point(0, 0, 0, 0);
    requests.submit(new Key(token, -1, 1), "speculative", at, at, 1, true);
    requests.submit(
        new Key(new CivilianPool.Token("epoch", 4097, 1, "s", 1), 1, 1), "active", at, at, 1);
    requests.tick(1, 1);
    System.out.println(
        "Navigation preparation: depths, budgets, stale promotion, dependent suffix, priority and"
            + " clearance passed");
  }
}
