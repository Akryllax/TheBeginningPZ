package net.akr.scenario;

import java.nio.file.Path;
import net.akr.scenario.npc.core.CivilianPool;
import net.akr.scenario.npc.core.StreetRoutine;
import zombie.characters.CharacterStat;
import zombie.characters.IsoPlayer;
import zombie.iso.IsoWorld;
import zombie.network.ServerMap;

/** Native seat/endurance/exit check, followed by reuse of the exact same engine body. */
final class NativeRestQualification {
  private final String epoch;
  private final NativeStreetScene scene = new NativeStreetScene(1);
  private NativeCivilianActors actors;
  private CivilianPool<IsoPlayer> pool;
  private CivilianPool.Token token;
  private NativeResidentController controller;
  private IsoPlayer body, original;
  private NativeResidentActivities.Seat seat;
  private long tick, started, seatedAt, lastSeatedAt, nextLog;
  private boolean restCompleted;
  private int phase, assignments;
  private boolean seated, released, restored, retiring, finished;
  private double enduranceBefore, enduranceAfter;

  NativeRestQualification(String world, String epoch, Path directory) {
    if (!world.startsWith("AKR_DayOne_Test_Headless_") || !directory.isAbsolute())
      throw new IllegalArgumentException("rest_qualification_disposable_only");
    this.epoch = epoch;
  }

  boolean tick(long now) throws Exception {
    if (finished) return true;
    if (started == 0) started = now;
    if (now >= nextLog) {
      System.out.println("[NativeRestQualification] " + summary());
      nextLog = now + 5_000_000_000L;
    }
    if (now - started > 180_000_000_000L)
      throw new IllegalStateException("native_rest_timeout:" + summary());
    NativeStreetScene.keepLoaded();
    ServerMap.instance.characterIn(Math.floorDiv(10756, 8), Math.floorDiv(9856, 8), 7);
    if (phase == 0) {
      if (!scene.survey()) return false;
      actors = new NativeCivilianActors(IsoWorld.getWorldVersion(), false, 1);
      pool = new CivilianPool<>(epoch + "-rest", actors, 1);
      var home = scene.homes.getFirst();
      actors.prewarmOne(home.x(), home.y(), 0);
      reserve("rest-resident", false);
      phase = 1;
    }
    pool.tick(++tick, now);
    if (phase == 1) {
      body = pool.body(token);
      if (body == null) return false;
      original = body;
      scene.prepareDoors(body);
      controller = new NativeResidentController(pool, actors, token, scene.entry(0));
      var catalogue = scene.bindActivities(0, controller);
      if (catalogue.isEmpty()) throw new IllegalStateException("native_rest_seat_unavailable");
      seat = catalogue.getFirst();
      body.getStats().set(CharacterStat.ENDURANCE, .4f);
      controller.assignOuting(
          StreetRoutine.restAt(scene.homes.getFirst(), seat.approach(), seat.id(), 10));
      assignments++;
      phase = 2;
    }
    if (phase == 2) {
      controller.tick(now, true);
      if (body.isSittingOnFurniture() && body.getSitOnFurnitureObject() == seat.object()) {
        double endurance = body.getStats().get(CharacterStat.ENDURANCE);
        if (!seated) {
          seatedAt = now;
          enduranceBefore = endurance;
        }
        seated = true;
        lastSeatedAt = now;
        enduranceAfter = Math.max(enduranceAfter, endurance);
      }
      var status = controller.nativeRestStatus();
      restCompleted |=
          status != null
              && status.state().equals("completed")
              && status.targetId().equals(seat.id());
      if (controller.unresolved()) throw new IllegalStateException("native_rest_unresolved");
      if (controller.logical().rawget("goalPlan") instanceof se.krka.kahlua.vm.KahluaTable goal
          && "complete".equals(goal.rawget("status"))) {
        if (!seated
            || !restCompleted
            || lastSeatedAt - seatedAt < 7_000_000_000L
            || lastSeatedAt - seatedAt > 31_000_000_000L
            || enduranceAfter <= enduranceBefore
            || body.isSittingOnFurniture()
            || body.getSitOnFurnitureObject() != null)
          throw new IllegalStateException("native_rest_effect_or_exit_unconfirmed:" + summary());
        phase = 3;
      }
    }
    if (phase == 3 && retire(now)) {
      released = true;
      reserve("rest-replacement", true);
      controller = null;
      retiring = false;
      phase = 4;
    }
    if (phase == 4) {
      body = pool.body(token);
      if (body == null) return false;
      if (body != original || body.isSittingOnFurniture() || body.getSitOnFurnitureObject() != null)
        throw new IllegalStateException("rest_actor_reuse_failed");
      controller = new NativeResidentController(pool, actors, token, seat.approach());
      controller.assignTravel(seat.approach(), "WALK");
      assignments++;
      phase = 5;
    }
    if (phase == 5) {
      controller.tick(now, true);
      if (controller.unresolved()) throw new IllegalStateException("rest_replacement_unresolved");
      if (controller.logical().rawget("goalPlan") instanceof se.krka.kahlua.vm.KahluaTable goal
          && "complete".equals(goal.rawget("status"))) phase = 6;
    }
    if (phase == 6 && abort(now)) finished = true;
    return finished;
  }

  private void reserve(String id, boolean replacement) {
    var home = scene.homes.getFirst();
    actors.profile(
        id,
        new NativeCivilianActors.Profile(
            id,
            replacement ? "Tourist" : "Generic01",
            replacement,
            home.x() + .5f,
            home.y() + .5f,
            0));
    token = pool.reserve(id, 1, true, null);
    if (token == null) throw new IllegalStateException("rest_actor_reservation");
  }

  private boolean retire(long now) throws Exception {
    if (!retiring) {
      if (controller != null) controller.dispose();
      if (body == null || body.isDead() || !pool.retire(token)) return false;
      retiring = true;
    }
    var slice = new CleanupSlice(2, 1_000_000L);
    pool.tick(++tick, now, slice::claim);
    var receipt = pool.peekRetired();
    if (receipt != null && slice.claim(receipt.token().slot())) {
      actors.park(receipt.token(), body, receipt.snapshot());
      pool.pollRetired();
    }
    return pool.occupied() == 0 && actors.parkedCount() == 1;
  }

  boolean abort(long now) throws Exception {
    if (pool == null) return true;
    if (!restored && body != null) {
      scene.cleanup(body);
      restored = true;
    }
    return retire(now);
  }

  NativeCivilianActors metricActors() {
    return actors;
  }

  int occupied() {
    return pool == null ? 0 : pool.occupied();
  }

  boolean completed() {
    return finished;
  }

  String summary() {
    return "phase="
        + phase
        + " assignments="
        + assignments
        + " seated="
        + seated
        + " endurance="
        + enduranceBefore
        + "->"
        + enduranceAfter
        + " first_released="
        + released
        + " constructed="
        + (actors == null ? 0 : actors.constructed)
        + " reused="
        + (actors == null ? 0 : actors.reused)
        + " controller="
        + (controller == null
            ? "none"
            : controller.state() + ":" + controller.routineNavigationSummary())
        + " position="
        + (body == null ? "none" : body.getX() + "," + body.getY())
        + " rest="
        + (controller == null ? "none" : controller.nativeRestStatus())
        + " parked="
        + (actors == null ? 0 : actors.parkedCount());
  }
}
