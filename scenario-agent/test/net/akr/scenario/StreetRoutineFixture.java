package net.akr.scenario;

import java.util.*;
import net.akr.scenario.npc.core.*;
import net.akr.scenario.protocol.RuntimeControl.CivilianEncounterCase;

/** Independent stress bounds, recipe variation and native queue fairness checks. */
final class StreetRoutineFixture {
  static void run() {
    var watchdog = new StreetProgress();
    assert !watchdog.stalled(1, 10, 10, 0, false);
    assert watchdog.stalled(31_000_000_001L, 10, 10, 0, false);
    assert !watchdog.stalled(32_000_000_001L, 10, 10, 0, true);
    assert !watchdog.stalled(62_000_000_001L, 10.6, 10, 0, false);
    assert !watchdog.stalled(92_000_000_001L, 10.6, 10, 1, false);
    // A fence-free gate seventeen tiles away is unreachable in the old sixteen-tile capture.
    var corridor = new HashSet<CivilianNavigation.Tile>();
    for (int x = 10; x <= 27; x++) {
      corridor.add(new CivilianNavigation.Tile(x, 10, 0));
      corridor.add(new CivilianNavigation.Tile(x, 12, 0));
    }
    corridor.add(new CivilianNavigation.Tile(27, 11, 0));
    CivilianGraphCapture.Source source =
        new CivilianGraphCapture.Source() {
          public long revision() {
            return 1;
          }

          public double danger(CivilianNavigation.Tile t) {
            return 0;
          }

          public List<CivilianNavigation.Edge> edges(CivilianNavigation.Tile t) {
            return corridor.stream()
                .filter(n -> n.distance(t) == 1)
                .map(n -> new CivilianNavigation.Edge(n, CivilianNavigation.Action.WALK, 1))
                .toList();
          }
        };
    var start = new CivilianNavigation.Tile(10, 10, 0);
    var destination = new CivilianNavigation.Tile(10, 12, 0);
    var gateKey =
        new CivilianNavigation.Key(new CivilianPool.Token("gate", 4096, 1, "resident", 1), 1, 1);
    for (int radius : new int[] {16, 24}) {
      var capture = new CivilianGraphCapture(source, start, radius);
      while (!capture.complete()) assert capture.advance(8) <= 8;
      assert !capture.limited();
      var search =
          new CivilianNavigation.Search(
              gateKey,
              capture.result(),
              start,
              destination,
              Set.of(CivilianNavigation.Action.WALK));
      while (search.result().status() == CivilianNavigation.Status.PENDING) search.advance(8, 1);
      assert search.result().status()
          == (radius == 16 ? CivilianNavigation.Status.NO_PATH : CivilianNavigation.Status.FOUND);
    }
    var counts = new HashMap<String, Integer>();
    var h = new CivilianNavigation.Tile(10, 10, 0);
    var entry = new CivilianNavigation.Tile(11, 10, 0);
    var roomA = new CivilianNavigation.Tile(10, 11, 0);
    var roomB = new CivilianNavigation.Tile(10, 12, 0);
    var a = new CivilianNavigation.Tile(15, 10, 0);
    var b = new CivilianNavigation.Tile(25, 10, 0);
    var c = new CivilianNavigation.Tile(15, 11, 0);
    var yard = new CivilianNavigation.Tile(12, 10, 0);
    var transit = Set.of(entry, a, b, c, yard);
    for (int i = 0; i < 32; i++) {
      counts.merge(StreetRoutine.role(i), 1, Integer::sum);
      var one = StreetRoutine.outing(i, 0, 1, h, entry, roomA, roomB, a, b, c, yard);
      var two = StreetRoutine.outing(i, 1, 1, h, entry, roomA, roomB, a, b, c, yard);
      assert one.size()
          == switch (StreetRoutine.role(i)) {
            case "walker" -> 5;
            case "yard" -> 4;
            default -> 6;
          };
      assert two.size() == one.size();
      assert one.getLast().at().equals(h) && one.getLast().kind().equals("WAIT");
      for (var step : one)
        if (step.kind().equals("WAIT"))
          assert CivilianMovementPolicy.safeWaitingTile(step.at(), transit, Set.of())
              : "routine waits on a transit square";
      if (StreetRoutine.role(i).equals("jogger"))
        assert one.stream().filter(s -> s.gait().equals("RUN")).count() == 3;
    }
    assert counts.equals(Map.of("indoor", 8, "walker", 12, "jogger", 8, "yard", 4));
    assert CivilianMovementPolicy.passageRequestWins(10, 20, false);
    assert !CivilianMovementPolicy.passageRequestWins(20, 10, false);
    assert !CivilianMovementPolicy.passageRequestWins(10, 20, true);
    assert CivilianMovementPolicy.shouldBackOff(20, 10);
    assert !CivilianMovementPolicy.shouldBackOff(10, 20);
    assert !CivilianMovementPolicy.occupiesPassage(-.5, .4);
    assert CivilianMovementPolicy.occupiesPassage(-.2, .4);
    assert !CivilianMovementPolicy.passagePhysicallyClear(false, -1, -.2, .4);
    assert CivilianMovementPolicy.passagePhysicallyClear(true, -1, .6, .4);
    assert !CivilianMovementPolicy.passagePhysicallyClear(false, -1, -.5, .4);
    assert !CivilianMovementPolicy.safeWaitingTile(a, transit, Set.of());
    assert !CivilianMovementPolicy.safeWaitingTile(h, transit, Set.of(h));
    // PolygonalMap2's native resolver moves endpoints away from thin props such as poles and bins.
    assert !CivilianMovementPolicy.collisionResolved(10.5, 10.5, 10.34, 10.5);
    assert !CivilianMovementPolicy.collisionResolved(10.5, 10.5, 10.5, 10.19);
    assert CivilianMovementPolicy.collisionResolved(10.5, 10.5, 10.505, 10.5);
    assert CivilianMovementPolicy.verifiedPredictionDistance(1.0, .4, true) == .4;
    assert CivilianMovementPolicy.verifiedPredictionDistance(1.0, .4, false) == 0;
    final int[] started = {0};
    var driver =
        new CivilianPathRequests.Driver<Object>() {
          public void request(
              Object body,
              CivilianPathRequests.Point from,
              CivilianPathRequests.Point to,
              java.util.function.Consumer<List<CivilianPathRequests.Point>> done,
              Runnable failed) {
            started[0]++;
            done.accept(List.of(from, to));
          }

          public void cancel(Object body) {}
        };
    var queue = new CivilianPathRequests<>(driver, k -> true, () -> 1, () -> 32);
    var keys = new ArrayList<CivilianNavigation.Key>();
    for (int i = 0; i < 32; i++) {
      var token = new CivilianPool.Token("epoch", 4096 + i, 1, "resident" + i, 1);
      var key = new CivilianNavigation.Key(token, 1, 1);
      keys.add(key);
      assert queue.submit(
          key,
          new Object(),
          new CivilianPathRequests.Point(10, 10, 0, 0),
          new CivilianPathRequests.Point(15, 10, 0, 0),
          0);
    }
    for (int i = 0; i < 32; i++) queue.tick(i + 1, (i + 1) * 100_000_000L);
    assert started[0] == 32;
    for (var key : keys) assert queue.poll(key.actor()).status() == CivilianNavigation.Status.FOUND;
    var definition =
        EncounterDefinition.from(
            CivilianEncounterCase.newBuilder()
                .setScenario(CivilianEncounterCase.Scenario.STREET_ROUTINE)
                .setActors(32)
                .setTimeoutSeconds(600)
                .build());
    assert definition.actors() == 32 && definition.timeoutSeconds() == 600;
    for (int slot = 0; slot < 32; slot++) assert definition.streetSlot(slot) == slot;
    var fourResidents =
        EncounterDefinition.from(
            CivilianEncounterCase.newBuilder()
                .setScenario(CivilianEncounterCase.Scenario.STREET_ROUTINE)
                .setActors(4)
                .setTimeoutSeconds(300)
                .build());
    assert fourResidents.actors() == 4;
    assert java.util.stream.IntStream.range(0, 4)
        .map(fourResidents::streetSlot)
        .boxed()
        .toList()
        .equals(List.of(0, 8, 20, 28));
    try {
      EncounterDefinition.from(
          CivilianEncounterCase.newBuilder()
              .setScenario(CivilianEncounterCase.Scenario.STREET_ROUTINE)
              .setActors(1)
              .setTimeoutSeconds(300)
              .build());
      throw new AssertionError("one-Actor street profile accepted");
    } catch (IllegalArgumentException expected) {
    }
    var ledger = new EventResources(true);
    for (int i = 0; i < 32; i++)
      ledger.acquire(new EventResources.Resource(EventResources.Kind.ACTOR, "a" + i));
    try {
      ledger.acquire(new EventResources.Resource(EventResources.Kind.ACTOR, "too_many"));
      throw new AssertionError();
    } catch (IllegalStateException expected) {
    }
    for (var r : ledger.snapshot()) assert ledger.release(r, true, true);
    assert ledger.empty();
    var normal = new EventResources();
    for (int i = 0; i < 4; i++)
      normal.acquire(new EventResources.Resource(EventResources.Kind.ACTOR, "a" + i));
    try {
      normal.acquire(new EventResources.Resource(EventResources.Kind.ACTOR, "fifth"));
      throw new AssertionError();
    } catch (IllegalStateException expected) {
    }
    var props = new Properties();
    ResidentLimits.configure("production", props);
    assert ResidentLimits.capacity == 4;
    props.setProperty("encounter.street.enabled", "true");
    try {
      ResidentLimits.configure("production", props);
      throw new AssertionError();
    } catch (IllegalArgumentException expected) {
    }
    ResidentLimits.configure("AKR_DayOne_Test_fixture", props);
    assert ResidentLimits.capacity == 32;
    assert ResidentLimits.groundAlternativeRadius == 24;
    ResidentLimits.configure("production", new Properties());
    assert ResidentLimits.groundAlternativeRadius == 16;
  }
}
