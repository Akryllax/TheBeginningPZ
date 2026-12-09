package net.akr.scenario;

import java.util.*;
import net.akr.scenario.npc.core.CivilianPool;
import net.akr.scenario.npc.core.StreetVisitSchedule;
import zombie.characters.IsoPlayer;
import zombie.iso.IsoWorld;
import zombie.network.ServerMap;

/** Zero-client capacity stages using the exact watched scene, plans and engine controllers. */
final class NativeStreetBatch {
  private final String epoch;
  private final int count;
  private final boolean cleanupCheck;
  private final NativeStreetScene scene = new NativeStreetScene();
  private final List<CivilianPool.Token> tokens = new ArrayList<>();
  private final List<NativeResidentController> controllers = new ArrayList<>();
  private final List<IsoPlayer> bodies = new ArrayList<>();
  private final Map<CivilianPool.Token, IsoPlayer> ownedBodies = new HashMap<>();
  private final int[] cycles, roles;
  private NativeCivilianActors actors;
  private CivilianPool<IsoPlayer> pool;
  private long tick, activeAt, nextLog;
  private int phase, cursor, pairStage;
  private long pairStarted;
  private String pairReceiverAction;
  private boolean retiring, restored;
  private final CleanupDisposalGate disposal = new CleanupDisposalGate();
  private final java.util.Set<Integer> retirementRequested = new java.util.HashSet<>();
  final ProbeTiming work = new ProbeTiming();
  final ProbeTiming activeWork = new ProbeTiming();

  NativeStreetBatch(String epoch, int count) {
    this(epoch, count, false);
  }

  NativeStreetBatch(String epoch, int count, boolean cleanupCheck) {
    if (count != 2 && count != 4 && count != 16 && count != 32)
      throw new IllegalArgumentException("street_headless_count");
    this.epoch = epoch;
    this.count = count;
    this.cleanupCheck = cleanupCheck;
    if (cleanupCheck && count != 4) throw new IllegalArgumentException("cleanup_check_four_slots");
    cycles = new int[count];
    roles = new int[count];
    for (int i = 0; i < count; i++)
      roles[i] =
          count == 2
              ? new int[] {11, 27}[i]
              : count == 4 ? new int[] {0, 8, 20, 28}[i] : i * 32 / count;
    scene.activeSlots(roles);
  }

  String componentCosts() {
    double perception = 0, navigation = 0, injury = 0, combat = 0, decisions = 0, courtesy = 0;
    double health = 0, hitHealth = 0, bookkeeping = 0, reach = 0, los = 0, contact = 0;
    long healthCalls = 0, hitCalls = 0;
    for (var c : controllers) {
      perception += c.perceptionWork.total;
      navigation += c.navigationWork.total;
      injury += c.injuryWork.total;
      combat += c.combatWork.total;
      decisions += c.decisionWork.total;
      courtesy += c.courtesyWork.total;
      health += c.injuries.unconditionalUpdateWork.total;
      hitHealth += c.injuries.perHitUpdateWork.total;
      bookkeeping += c.injuries.bookkeepingWork.total;
      reach += c.injuries.reachWork.total;
      los += c.injuries.losWork.total;
      contact += c.injuries.contactWork.total;
      healthCalls += c.injuries.unconditionalUpdateWork.count;
      hitCalls += c.injuries.perHitUpdateWork.count;
    }
    double frames = Math.max(1, work.count) * 1_000_000.0;
    return "mean_ms_per_harness_tick perception="
        + perception / frames
        + " navigation="
        + navigation / frames
        + " injury="
        + injury / frames
        + " combat="
        + combat / frames
        + " decisions="
        + decisions / frames
        + " courtesy="
        + courtesy / frames
        + " injury_native_update="
        + health / frames
        + " injury_per_hit_update="
        + hitHealth / frames
        + " injury_bookkeeping="
        + bookkeeping / frames
        + " injury_reach="
        + reach / frames
        + " injury_los="
        + los / frames
        + " injury_contact="
        + contact / frames
        + " health_calls="
        + healthCalls
        + " hit_health_calls="
        + hitCalls;
  }

  private String positions() {
    return java.util.stream.IntStream.range(0, bodies.size())
        .mapToObj(
            i -> {
              var b = bodies.get(i);
              return i
                  + ":"
                  + b.getID()
                  + "@"
                  + b.getX()
                  + ","
                  + b.getY()
                  + ":"
                  + controllers.get(i).executionStatus()
                  + ":courtesy="
                  + controllers.get(i).courtesyDiagnostic();
            })
        .toList()
        .toString();
  }

  NativeCivilianActors metricActors() {
    return actors;
  }

  int occupied() {
    return pool == null ? 0 : pool.occupied();
  }

  int constructed() {
    return actors == null ? 0 : actors.constructed;
  }

  int parked() {
    return actors == null ? 0 : actors.parkedCount();
  }

  int reused() {
    return actors == null ? 0 : actors.reused;
  }

  String summary() {
    return "fixture="
        + (count == 2 ? "courtesy_pair" : "street_population")
        + " count="
        + count
        + " houses="
        + scene.houses.size()
        + " cycles="
        + Arrays.toString(cycles)
        + " occupied="
        + occupied()
        + " courtesy_completions="
        + controllers.stream().mapToInt(NativeResidentController::courtesyCompletions).sum()
        + " courtesy_distance="
        + controllers.stream().mapToDouble(NativeResidentController::courtesyDistance).sum()
        + " courtesy_pending="
        + NativeResidentCourtesy.pendingCount()
        + " courtesy_active="
        + NativeResidentCourtesy.activeCount()
        + " navigation="
        + controllers.stream().map(NativeResidentController::routineNavigationSummary).toList();
  }

  boolean tick(long now) throws Exception {
    long start = System.nanoTime();
    try {
      NativeStreetScene.keepLoaded();
      ServerMap.instance.characterIn(Math.floorDiv(10756, 8), Math.floorDiv(9856, 8), 7);
      if (phase == 0) {
        if (!scene.survey()) return false;
        actors = new NativeCivilianActors(IsoWorld.getWorldVersion(), false, count);
        pool = new CivilianPool<>(epoch + "-street", actors, count);
        phase = 1;
      }
      pool.tick(++tick, now);
      if (phase == 1) {
        if (actors.constructed < count) {
          var h = scene.homes.get(roles[actors.constructed]);
          actors.prewarmOne(h.x(), h.y(), 0);
          return false;
        }
        for (int i = 0; i < count; i++) {
          var h = scene.homes.get(roles[i]);
          String id = "street-" + i;
          actors.profile(
              id,
              new NativeCivilianActors.Profile(
                  id,
                  i % 2 == 0 ? "Generic01" : "Tourist",
                  i % 2 != 0,
                  count == 2 ? (i == 0 ? 10726.802f : 10726.242f) : h.x() + .5f,
                  count == 2 ? (i == 0 ? 9880.436f : 9880.418f) : h.y() + .5f,
                  0));
          var token = pool.reserve(id, 1, true, null);
          if (token == null) throw new IllegalStateException("street_reserve");
          tokens.add(token);
        }
        phase = 2;
      }
      if (phase == 2) {
        for (var token : tokens) if (pool.body(token) == null) return false;
        scene.prepareDoors(pool.body(tokens.getFirst()));
        for (int i = 0; i < count; i++) {
          var body = pool.body(tokens.get(i));
          bodies.add(body);
          ownedBodies.put(tokens.get(i), body);
          var c = new NativeResidentController(pool, actors, tokens.get(i), scene.entry(roles[i]));
          controllers.add(c);
          if (cleanupCheck && i == 0)
            throw new IllegalStateException("native_injected_partial_setup");
          if (count == 2) {
            c.assignTravel(
                new net.akr.scenario.npc.core.CivilianNavigation.Tile(
                    10728, i == 0 ? 9886 : 9864, 0),
                "WALK");
            c.holdFixtureMovement(true);
          } else {
            final int member = i;
            c.configureFutureOutings(
                offset -> scene.previewOuting(roles[member], cycles[member] + offset, 1, c));
            c.assignOuting(scene.outing(roles[i], 0, 1, c));
          }
        }
        activeAt = now;
        phase = 3;
      }
      if (phase == 3 && count == 2) {
        if (tickCourtesyPair(now)) phase = 4;
      } else if (phase == 3) {
        for (int visit = 0; visit < count; visit++) {
          int i = StreetVisitSchedule.indexAt(cursor, visit, count);
          var c = controllers.get(i);
          boolean due = now - activeAt >= Math.floorMod(1 + roles[i] * 1103L, 45000) * 1_000_000L;
          if (!due) continue;
          boolean heavy = StreetVisitSchedule.heavyAt(visit, count);
          if (heavy
              && "complete"
                  .equals(
                      ((se.krka.kahlua.vm.KahluaTable) c.logical().rawget("goalPlan"))
                          .rawget("status"))
              && c.outingReady()) {
            cycles[i]++;
            c.assignOuting(scene.outing(roles[i], cycles[i], 1, c));
          }
          c.tick(now, true, heavy);
          if (c.outingStalled(now))
            throw new IllegalStateException(
                "street_actor_stalled:"
                    + i
                    + ":"
                    + c.wireTrace()
                    + ":"
                    + positions()
                    + ":"
                    + summary());
          if (c.unresolved() || !bodies.get(i).isAlive())
            throw new IllegalStateException("street_controller:" + i + ":" + summary());
        }
        cursor = StreetVisitSchedule.advance(cursor, count);
        if (now >= nextLog) {
          System.out.println(
              "[StreetHeadless] "
                  + summary()
                  + " reasons="
                  + java.util.stream.IntStream.range(0, Math.min(4, count))
                      .mapToObj(n -> controllers.get((cursor + n) % count))
                      .map(c -> c.logical().rawget("reason") + ":" + c.wireTrace())
                      .toList());
          nextLog = now + 10_000_000_000L;
        }
        // Each capacity stage must repeat every resident's outing, not just show initial movement.
        if (Arrays.stream(cycles).allMatch(n -> n >= 2)) phase = 4;
        else if (now - activeAt > 450_000_000_000L)
          throw new IllegalStateException("street_progress_timeout:" + summary());
      }
      if (phase == 4) return abort(now);
      return false;
    } finally {
      long cost = System.nanoTime() - start;
      work.add(cost);
      if (activeAt != 0 && now - activeAt >= 30_000_000_000L && phase == 3) activeWork.add(cost);
    }
  }

  /** Reproduce the recorded choke with a real WALK controller waiting for its next path. */
  private boolean tickCourtesyPair(long now) {
    var receiver = controllers.get(0);
    var requester = controllers.get(1);
    if (pairStarted == 0) pairStarted = now;
    if (receiver.courtesyAcceptedCount() > 12 && receiver.courtesyCompletions() == 0)
      throw new IllegalStateException("courtesy_pair_repeated_no_progress:" + positions());
    if (now - pairStarted > 120_000_000_000L)
      throw new IllegalStateException(
          "courtesy_pair_timeout:stage="
              + pairStage
              + ":"
              + positions()
              + ":receiver="
              + receiver.wireTrace()
              + ":requester="
              + requester.wireTrace());
    if (pairStage == 0) {
      receiver.tick(now, true);
      requester.tick(now, true);
      if (receiver.movementReady() && requester.movementReady()) {
        pairReceiverAction = receiver.actionId();
        receiver.stop();
        receiver.holdFixtureMovement(false);
        requester.holdFixtureMovement(false);
        if (!receiver.executionStatus().equals("waiting_path"))
          throw new IllegalStateException("courtesy_receiver_not_waiting_path");
        pairStage = 1;
        System.out.println(
            "[CourtesyPair] receiver waiting_path; native peer request enabled " + positions());
      }
    } else {
      receiver.tick(now, true, receiver.courtesyActive() || receiver.courtesyCompletions() > 0);
      requester.tick(now, true);
      if (receiver.courtesyCompletions() > 0 && pairStage == 1) {
        if (receiver.courtesyDistance() < .05)
          throw new IllegalStateException("courtesy_without_displacement");
        if (!pairReceiverAction.equals(receiver.actionId()))
          throw new IllegalStateException("courtesy_changed_durable_action");
        pairStage = 2;
        System.out.println(
            "[CourtesyPair] yielded distance="
                + receiver.courtesyDistance()
                + "; resuming retained goals");
      }
      if (pairStage == 2 && receiver.outingReady() && requester.outingReady()) {
        cycles[0] = cycles[1] = 1;
        System.out.println("[CourtesyPair] both retained travel goals completed " + positions());
        return true;
      }
    }
    for (int i = 0; i < count; i++)
      if (controllers.get(i).unresolved() || !bodies.get(i).isAlive())
        throw new IllegalStateException("courtesy_pair_controller:" + i);
    return false;
  }

  /** Only confirmed live owned resources are retired; unexpected deaths stay quarantined. */
  boolean abort(long now) throws Exception {
    if (pool == null) return true;
    NativeStreetScene.keepLoaded();
    if (!restored && !tokens.isEmpty() && pool.body(tokens.getFirst()) != null) {
      scene.cleanup(pool.body(tokens.getFirst()));
      restored = true;
    }
    var allowance = new CleanupSlice(2, 1_000_000L);
    if (!retiring) {
      for (int i = 0; i < tokens.size(); i++) {
        if (disposal.completed(i)) continue;
        if (!allowance.claim(tokens.get(i).slot())) return false;
        final int member = i;
        disposal.dispose(
            i,
            () -> {
              if (member < controllers.size()) controllers.get(member).dispose();
            });
      }
      retiring = true;
    }
    pool.tick(++tick, now, allowance::claim);
    for (var token : tokens) {
      if (!retirementRequested.contains(token.slot()) && allowance.claim(token.slot())) {
        var body = pool.body(token);
        if (body == null || body.isDead())
          throw new IllegalStateException("street_abort_uncertain:" + token);
        ownedBodies.putIfAbsent(token, body);
        if (!pool.retire(token)) throw new IllegalStateException("street_abort_retire");
        retirementRequested.add(token.slot());
      }
    }
    while (pool.peekRetired() != null && allowance.claim(pool.peekRetired().token().slot())) {
      var receipt = pool.peekRetired();
      var body = ownedBodies.get(receipt.token());
      if (body == null)
        throw new IllegalStateException("street_retired_body_missing:" + receipt.token());
      actors.park(receipt.token(), body, receipt.snapshot());
      pool.pollRetired();
    }
    boolean parkedAll = pool.occupied() == 0 && actors.parkedCount() == count;
    if (parkedAll && !NativeResidentCourtesy.empty())
      throw new IllegalStateException("street_courtesy_resources_retained");
    return parkedAll;
  }
}
