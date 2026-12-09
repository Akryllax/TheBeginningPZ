package net.akr.scenario;

import static net.akr.scenario.protocol.RuntimeControl.CivilianEncounterCase.Scenario.*;

import java.nio.file.*;
import java.util.*;
import net.akr.scenario.npc.core.CivilianNavigation;
import net.akr.scenario.npc.core.CivilianPool;
import net.akr.scenario.npc.core.CivilianTraversal;
import net.akr.scenario.npc.core.ReplicaDriftGate;
import net.akr.scenario.npc.core.StreetRoutine;
import net.akr.scenario.npc.core.StreetVisitSchedule;
import net.akr.scenario.protocol.RuntimeControl.*;
import se.krka.kahlua.vm.KahluaTable;
import zombie.GameTime;
import zombie.Lua.LuaManager;
import zombie.VirtualZombieManager;
import zombie.characters.*;
import zombie.core.raknet.UdpConnection;
import zombie.iso.*;
import zombie.iso.objects.IsoDoor;
import zombie.iso.sprite.IsoSpriteManager;
import zombie.network.*;
import zombie.network.chat.ChatServer;
import zombie.network.packets.INetworkPacket;
import zombie.popman.NetworkZombiePacker;

/** Reusable, opt-in native encounter backend. Session pool persists; each event owns its scene. */
final class NativeEncounterBackend implements RuntimeSession.Backend {
  private static final int X = 10589, Y = 10060;
  private static final float PARK_X = 10590.5f, PARK_Y = 10220.5f;
  private final String world, epoch;
  private final Path directory;
  private final boolean lifecycleSession;
  private final int capacity;
  private final int viewingSpots;
  private final List<IsoPlayer> viewers = new ArrayList<>();
  private final Map<IsoPlayer, Long> teleportedAt = new IdentityHashMap<>();
  private final TerminalJournal journal;
  private String lastCleanupError = "";
  private String scenarioOutcome = "PENDING";
  private boolean sameActorReused;

  private boolean lifecycle() {
    return definition != null && definition.scenario() == LIFECYCLE;
  }

  private NativeCivilianActors actors;
  private CivilianPool<IsoPlayer> pool;
  private EventScheduler scheduler;
  private EventScheduler.View event;
  private EncounterDefinition definition;
  private final List<Pair> pairs = new ArrayList<>();
  private final List<IsoDoor> doors = new ArrayList<>();
  private final List<IsoGridSquare> doorSquares = new ArrayList<>();
  private final Set<EventResources.Resource> resources = new LinkedHashSet<>();
  private String stage = "IDLE";
  private long tick, stageAt, activeAt, holdAt, clearAt, aftermathVisibleAt;
  private int preparation, fixtureCursor;
  private boolean cleanupStarted, cleanupVerified;
  private ProbeTiming controllerWork = new ProbeTiming();
  private ProbeTiming streetTickWork = new ProbeTiming();
  private ProbeTiming cleanupWork = new ProbeTiming(),
      cleanupPoolWork = new ProbeTiming(),
      cleanupRelocationWork = new ProbeTiming(),
      cleanupParkWork = new ProbeTiming();
  private CleanupSnapshotWriter snapshotWriter;
  private final Map<Integer, PendingSnapshot> cleanupSnapshots = new LinkedHashMap<>();
  private final CleanupDisposalGate cleanupDisposal = new CleanupDisposalGate();

  private record PendingSnapshot(
      CivilianPool.Retired receipt, CleanupSnapshotWriter.Ticket ticket) {}

  private NativeStrideComparison stride;
  private NativeHouseScene house;
  private boolean houseRestored, houseUnblocked;

  private NativeStreetScene street;
  private int streetCursor;
  private long streetMinute;
  private boolean streetRestored;
  private final StreetReplicaDrift streetReplicaDrift = new StreetReplicaDrift();

  private boolean streetCase() {
    return definition != null && definition.scenario() == STREET_ROUTINE;
  }

  private boolean furnitureRestCase() {
    return definition != null && definition.scenario() == FURNITURE_REST;
  }

  private boolean streetSceneCase() {
    return streetCase() || furnitureRestCase();
  }

  private boolean houseCase() {
    return definition != null
        && (definition.scenario() == HOUSE_ROUTINE || definition.scenario() == HOUSE_BLOCKED);
  }

  private boolean comparison() {
    return definition != null && definition.scenario() == STRIDE_COMPARE;
  }

  /** Actor-only cases share visibility and exact-resource cleanup without spawning hunters. */
  private boolean actorOnly() {
    return streetCase()
        || furnitureRestCase()
        || comparison()
        || houseCase()
        || definition != null && definition.scenario() == ROUTINE;
  }

  private static final class Pair {
    final ReplicaDriftGate drift = new ReplicaDriftGate();
    final Map<IsoPlayer, ReplicaDriftGate> viewerDrift = new IdentityHashMap<>();
    final Map<IsoPlayer, RestPresentationGate> restPresentation = new IdentityHashMap<>();
    double rawReplicaPeak;
    boolean replicaComparable, replicaRelevant;
    double replicaPacketAgeMs = -1;
    CivilianPool.Token token;
    IsoPlayer actor;
    IsoZombie hunter;
    short hunterId;
    IsoGridSquare hunterSquare;
    NativeResidentController controller, replacementController;
    NativeItemCollection collection;
    boolean visitedOutside;
    UdpConnection owner;
    long lastControl, safeAt, motionResumeAt, exitSyncAt;
    float hx, hy;
    double hunterTravel, openedTravel;
    CivilianTraversal locomotion;
    CivilianNavigation.Key motionKey;
    int motionLeg;
    boolean motionStaged, motionCancel;
    int ownerChanges, slot, streetSlot, exitRemoved, streetCycles;
    long outingDue, restVisibilityWaitAt, restNativeExitAt;
    boolean opened, escaped, hunterRemoved, retiring, parked;
    EventResources.Resource actorResource, hunterResource, aftermathResource;
    NativeResidentLifecycle death;
    IsoPlayer original;
    boolean timerShortened, aftermathRemoved, aftermathDeleting;
    IsoGridSquare aftermathSquare;
    short aftermathId = -1;
    CivilianPool.Token deadToken;
    CivilianTraversal reuseWalk;
    String beforeDeathInventory;
    int beforeWorn, skin;
    NativeResidentActivities.Seat restSeat;
    long restSeatedAt, restLastSeatedAt;
    double restInitialEndurance, restSeatEndurance, restPeakEndurance;
    boolean restSeated, restExitConfirmed, restHomeReached;
    boolean restNativeExitObserved;
  }

  NativeEncounterBackend(String world, String epoch, Path directory) {
    this(world, epoch, directory, false);
  }

  NativeEncounterBackend(String world, String epoch, Path directory, boolean lifecycleSession) {
    this(world, epoch, directory, lifecycleSession, 1);
  }

  NativeEncounterBackend(
      String world, String epoch, Path directory, boolean lifecycleSession, int viewingSpots) {
    if (viewingSpots < 1 || viewingSpots > 4)
      throw new IllegalArgumentException("viewing_spots_1_to_4");
    this.viewingSpots = viewingSpots;
    if (!world.startsWith("AKR_DayOne_Test_")
        || world.contains("Headless")
        || !directory.isAbsolute()
        || !directory.normalize().startsWith("/run/akr"))
      throw new IllegalArgumentException("encounter_disposable_only");
    this.world = world;
    this.epoch = epoch;
    this.directory = directory;
    this.lifecycleSession = lifecycleSession;
    capacity = lifecycleSession ? 1 : ResidentLimits.capacity;
    journal = new TerminalJournal(directory.resolve("terminal"));
  }

  public boolean encountersEnabled() {
    return true;
  }

  private static void require(boolean valid, String reason) {
    if (!valid) throw new IllegalStateException(reason);
  }

  private void announce(String text) {
    System.out.println("[CivilianEncounter " + event.id() + "] " + text);
    ChatServer.getInstance().sendServerAlertMessageToServerChat("[Civilian test] " + text);
  }

  private void stage(String value) {
    stage = value;
    stageAt = System.nanoTime();
    publishConfig();
  }

  private void acquire(EventResources.Resource resource) {
    scheduler.acquire(event.id(), resource);
    resources.add(resource);
  }

  private void release(EventResources.Resource resource) {
    if (resources.contains(resource)) {
      require(scheduler.release(event.id(), resource, true, true), "resource_release");
      resources.remove(resource);
    }
  }

  private IsoPlayer observer() {
    for (var p : GameServer.Players)
      if (p != null && "akr".equals(p.getUsername())) {
        var c = GameServer.getConnectionFromPlayer(p);
        if (c != null && c.isFullyConnected()) return p;
      }
    return null;
  }

  /**
   * Enrol exactly the requested connections, with akr first; never replace a lost viewer mid-case.
   */
  private boolean enrolViewers() {
    if (!viewers.isEmpty()) return rosterPresent();
    var primary = observer();
    if (primary == null
        || GameServer.Players.size() != viewingSpots
        || GameServer.udpEngine.connections.size() != viewingSpots) return false;
    var others = new ArrayList<IsoPlayer>();
    for (var p : GameServer.Players) {
      var connection = GameServer.getConnectionFromPlayer(p);
      if (p == null
          || p.getSquare() == null
          || connection == null
          || !connection.isFullyConnected()) return false;
      if (p != primary) others.add(p);
    }
    others.sort(Comparator.comparing(IsoPlayer::getUsername));
    viewers.add(primary);
    viewers.addAll(others);
    return true;
  }

  private boolean rosterPresent() {
    if (viewers.size() != viewingSpots
        || GameServer.Players.size() != viewingSpots
        || GameServer.udpEngine.connections.size() != viewingSpots) return false;
    for (var p : viewers) {
      var c = GameServer.getConnectionFromPlayer(p);
      if (!GameServer.Players.contains(p) || c == null || !c.isFullyConnected()) return false;
    }
    return true;
  }

  private IsoPlayer protect() {
    require(rosterPresent(), "observer_disconnected_or_unexpected_connection");
    for (var p : viewers) {
      require(p.getVehicle() == null && p.getSquare() != null, "observer_on_foot_loaded_required");
      require(
          !"akr".equals(p.getUsername())
              || p.getRole() != null && "admin".equalsIgnoreCase(p.getRole().getName()),
          "observer_admin_on_foot_required");
      if (!p.isGodMod() || !p.isInvisible() || !p.isGhostMode()) {
        p.setGodMod(true, true);
        p.setInvisible(true, true);
        p.setGhostMode(true, true);
        GameServer.sendPlayerExtraInfo(p, null, true);
      }
    }
    return viewers.getFirst();
  }

  private boolean loadoutReady(IsoPlayer ignored) {
    if (!(LuaManager.env.rawget("AKRObserverLoadoutReports") instanceof KahluaTable reports))
      return false;
    for (var p : viewers) {
      if (!(reports.rawget(p.getUsername()) instanceof KahluaTable r)
          || r.rawget("player") != p
          || !epoch.equals(r.rawget("epoch"))
          || !event.id().equals(r.rawget("event"))) return false;
    }
    return rosterPresent();
  }

  /**
   * Place the fixed roster in adjacent ground-level spots; retain independent teleport deadlines.
   */
  private boolean teleport(IsoPlayer ignored, float x, float y, long now) {
    boolean ready = true;
    for (int i = 0; i < viewers.size(); i++) {
      var p = viewers.get(i);
      float spotX = x + i * 1.5f;
      if (Math.hypot(p.getX() - spotX, p.getY() - y) <= .65 && Math.abs(p.getZ()) < .1) continue;
      var square =
          ServerMap.instance.getGridSquare((int) Math.floor(spotX), (int) Math.floor(y), 0);
      if (square == null) {
        ready = false;
        continue;
      }
      require(
          square.TreatAsSolidFloor() && !square.HasStairs() && square.isFree(false),
          "observer_spot_obstructed");
      ready = false;
      if (now - teleportedAt.getOrDefault(p, 0L) > 3_000_000_000L) {
        GameServer.sendTeleport(p, spotX, y, 0);
        teleportedAt.put(p, now);
      }
    }
    return ready && viewers.size() == viewingSpots;
  }

  private void interest() {
    if (streetSceneCase()) NativeStreetScene.keepLoaded();
    if (houseCase()) NativeHouseScene.keepLoaded();
    for (int y = Y - 16; y <= 10224; y += 32)
      ServerMap.instance.characterIn(Math.floorDiv(X + 8, 8), Math.floorDiv(y, 8), 5);
  }

  public void begin(EventScheduler.View event, EventScheduler scheduler) {
    GameHooks.ownThread();
    require(
        resources.isEmpty() && (pool == null || pool.occupied() == 0), "previous_encounter_owned");
    for (var p : pairs) require(p.parked && p.hunterRemoved, "previous_cleanup_unverified");
    this.event = event;
    this.scheduler = scheduler;
    definition = Objects.requireNonNull(event.definition().encounter());
    require(lifecycle() == lifecycleSession, "lifecycle_requires_dedicated_one_actor_session");
    require(
        !streetCase() || capacity == definition.actors(),
        "street_actor_count_requires_matching_normal_or_stress_profile");
    require(!furnitureRestCase() || capacity == 4, "furniture_rest_requires_normal_profile");
    scenarioOutcome = "PENDING";
    sameActorReused = false;
    LuaManager.env.rawset("AKREncounterReports", LuaManager.platform.newTable());
    LuaManager.env.rawset("AKRObserverLoadoutReports", LuaManager.platform.newTable());
    viewers.clear();
    teleportedAt.clear();
    pairs.clear();
    doors.clear();
    doorSquares.clear();
    preparation = fixtureCursor = 0;
    activeAt = holdAt = clearAt = aftermathVisibleAt = 0;
    cleanupStarted = cleanupVerified = false;
    cleanupDisposal.clear();
    stride = null;
    house = null;
    street = null;
    streetCursor = 0;
    streetMinute = -1;
    streetRestored = false;
    streetReplicaDrift.reset();
    houseRestored = houseUnblocked = false;
    controllerWork = new ProbeTiming();
    streetTickWork = new ProbeTiming();
    cleanupWork = new ProbeTiming();
    cleanupPoolWork = new ProbeTiming();
    cleanupRelocationWork = new ProbeTiming();
    cleanupParkWork = new ProbeTiming();
    require(cleanupSnapshots.isEmpty(), "previous_snapshot_writes_owned");
    stage("WAIT_OBSERVER");
    announce(
        "Waiting for "
            + viewingSpots
            + " spectator connection(s), including akr; automatic placement follows.");
  }

  public boolean prepare() {
    GameHooks.ownThread();
    long now = System.nanoTime();
    interest();
    if (!journal.ready()) return false;
    require(!journal.restartUnresolved(), "terminal_world_restart_requires_reconciliation");
    IsoPlayer p = observer();
    var readiness =
        EncounterObserverGate.evaluate(
            p != null,
            p != null && p.getSquare() != null,
            preparation > 0,
            now - stageAt,
            180_000_000_000L);
    require(readiness != EncounterObserverGate.State.DISCONNECTED, "observer_disconnected");
    require(
        readiness != EncounterObserverGate.State.TIMED_OUT, "encounter_prepare_timeout:" + stage);
    if (readiness == EncounterObserverGate.State.WAITING) return false;
    if (!enrolViewers()) {
      require(preparation == 0, "observer_disconnected_or_unexpected_connection");
      return false;
    }
    protect();
    try {
      if (preparation == 0 && streetCase()) {
        if (street == null) {
          street = new NativeStreetScene();
          if (definition.actors() == 4) street.activeSlots(new int[] {0, 8, 20, 28});
        }
        if (!street.survey()) return false;
        var spot = street.viewing();
        if (!teleport(p, spot.x() + .5f, spot.y() + .5f, now) || !loadoutReady(p)) return false;
        if (!stage.equals("BASELINE")) {
          GameTime.getInstance().setTimeOfDay(12);
          GameServer.sendWeather();
          stage("BASELINE");
          announce(
              "Empty-street baseline: 30 seconds. Then off-screen preparation of "
                  + definition.actors()
                  + " residents.");
          return false;
        }
        if (now - stageAt < 30_000_000_000L) return false;
      }
      if (preparation == 0) {
        GameTime.getInstance().setTimeOfDay(12);
        GameServer.sendWeather();
        announce(
            "Preparing "
                + definition.scenario()
                + ": "
                + definition.actors()
                + (definition.actors() == 1 ? " civilian, " : " civilians, ")
                + (actorOnly() ? 0 : definition.actors())
                + (definition.actors() == 1 && !actorOnly() ? " shambler" : " shamblers")
                + (definition.scenario() == LOCOMOTION
                    ? " (held for the WALK/RUN demonstration)"
                    : "")
                + ". Moving you away for off-screen setup.");
        stage("PREWARM");
        preparation = 1;
      }
      if (preparation == 1) {
        if (!teleport(p, PARK_X, PARK_Y, now)) return false;
        if (streetSceneCase()) {
          if (street == null) {
            if (furnitureRestCase()) {
              street = new NativeStreetScene(1);
            } else {
              street = new NativeStreetScene();
              if (definition.actors() == 4) street.activeSlots(new int[] {0, 8, 20, 28});
            }
          }
          if (!street.survey()) return false;
        }
        if (houseCase()) {
          if (house == null) house = new NativeHouseScene();
          if (!house.survey()) return false;
        }
        if (ServerMap.instance.getGridSquare(X, Y, 0) == null) return false;
        if (actors == null) {
          transparentDoor(false);
          transparentDoor(true);
          actors = new NativeCivilianActors(IsoWorld.getWorldVersion(), true, capacity);
          pool = new CivilianPool<>(epoch + "-encounters", actors, capacity);
        }
        if (actors.constructed < capacity) {
          actors.prewarmOne(X, Y, 0);
          return false;
        }
        require(actors.parkedCount() == capacity, "warm_pool_baseline");
        acquire(new EventResources.Resource(EventResources.Kind.TERRAIN, event.id() + ".geometry"));
        stage("MATERIALIZE");
        preparation = 2;
      }
      pool.tick(++tick, now);
      if (preparation == 2) {
        if (pairs.size() < definition.actors()) {
          Pair c = new Pair();
          c.slot = pairs.size();
          c.streetSlot = streetSceneCase() ? definition.streetSlot(c.slot) : c.slot;
          pairs.add(c);
          c.actorResource =
              new EventResources.Resource(
                  EventResources.Kind.ACTOR, event.id() + ".actor" + c.slot);
          acquire(c.actorResource);
          c.aftermathResource =
              new EventResources.Resource(
                  EventResources.Kind.CORPSE, event.id() + ".aftermath" + c.slot);
          acquire(c.aftermathResource);
          String resident = event.id() + "-resident-" + c.slot;
          actors.profile(
              resident,
              new NativeCivilianActors.Profile(
                  resident,
                  comparison() ? "Generic01" : c.slot % 2 == 0 ? "Generic01" : "Tourist",
                  !comparison() && (definition.seed() + c.slot) % 2 != 0,
                  streetSceneCase()
                      ? street.homes.get(c.streetSlot).x() + .5f
                      : houseCase() ? house.homes.get(c.slot).x() + .5f : X + c.slot * 5 + .5f,
                  streetSceneCase()
                      ? street.homes.get(c.streetSlot).y() + .5f
                      : houseCase() ? house.homes.get(c.slot).y() + .5f : Y + 4.5f,
                  0));
          if (actorOnly()) c.hunterId = -1;
          c.token = pool.reserve(resident, 1, true, null);
          require(c.token != null, "pool_reservation");
          return false;
        }
        for (Pair c : pairs) {
          if (c.actor != null) continue;
          c.actor = pool.body(c.token);
          if (c.actor == null) return false;
          require(
              !c.actor.isDead() && c.actor.getBodyDamage().getHealth() > 99,
              "new_resident_health_leak");
          if (lifecycle()) {
            require(
                zombie.SandboxOptions.instance.lore.transmission.getValue() == 1
                    && zombie.SandboxOptions.instance.lore.mortality.getValue() == 7
                    && zombie.SandboxOptions.instance.lore.reanimate.getValue() == 5,
                "lifecycle_sandbox_required");
            // Full health: only actual native injuries may end this encounter.
            c.actor.getBodyDamage().setInfected(true);
            c.actor.getStats().set(CharacterStat.ZOMBIE_INFECTION, .5f);
            require(
                c.actor.isAlive()
                    && c.actor.getBodyDamage().getHealth() > 99
                    && c.actor.shouldBecomeZombieAfterDeath(),
                "lifecycle_fixture_health");
            var bag = c.actor.getInventory().AddItem("Base.Bag_Schoolbag");
            require(bag instanceof zombie.inventory.types.InventoryContainer, "fixture_bag");
            ((zombie.inventory.types.InventoryContainer) bag).getInventory().AddItem("Base.Pen");
          }
          if (definition.scenario() == DEFENSE_ESCAPE && c.slot % 2 == 0)
            c.actor.setPrimaryHandItem(c.actor.getInventory().AddItem("Base.Hammer"));
        }
        stage("FIXTURES");
        preparation = 3;
      }
      if (preparation == 3) {
        if (houseCase() && !house.selectActivity(pairs.getFirst().actor)) return false;
        if (comparison() && fixtureCursor < 100) {
          for (int budget = 0; budget < 8 && fixtureCursor < 100; budget++, fixtureCursor++) {
            Pair c = pairs.get(fixtureCursor / 50);
            int edge = fixtureCursor % 50;
            var from = new CivilianNavigation.Tile(X + c.slot * 5, Y + 4 + edge, 0);
            var to = new CivilianNavigation.Tile(from.x(), from.y() + 1, 0);
            var checked = NativeCivilianGeometry.classify(c.actor, from, to);
            require(
                checked.permitted() && checked.action() == CivilianNavigation.Action.WALK,
                "stride_lane_blocked:" + c.slot + ":" + edge);
          }
          return false;
        }
        if (!lifecycle()
            && !actorOnly()
            && definition.scenario() != OPEN_ESCAPE
            && definition.scenario() != LOCOMOTION
            && fixtureCursor < 20 * definition.actors()) {
          int lane = fixtureCursor / 20, n = fixtureCursor % 20, x = X + lane * 5;
          if (n < 18) addDoor(x + n % 2, Y + n / 2, false);
          else addDoor(x, Y + (n == 18 ? 0 : 9), true);
          fixtureCursor++;
          return false;
        }
        if (!actorOnly())
          for (Pair c : pairs)
            if (c.hunter == null) {
              spawn(c);
              return false;
            }
        if (houseCase()) {
          house.prepareDoors(pairs.getFirst().actor);
          if (definition.scenario() == HOUSE_BLOCKED) house.blockExits(true);
        }
        if (furnitureRestCase()) street.prepareDoors(pairs.getFirst().actor);
        stage("POSITIONING");
        preparation = 4;
        announce(
            "Scene ready. Moving you to the clear viewing point; the countdown waits for visible"
                + " participants.");
      }
      heartbeat();
      if (preparation == 4) {
        if (streetCase()) {
          var spot = street.viewing();
          if (!teleport(p, spot.x() + .5f, spot.y() + .5f, now)) return false;
          street.prepareDoors(pairs.getFirst().actor);
        } else if (houseCase() || furnitureRestCase()) {
          var spot = NativeHouseScene.viewing(pairs.getFirst().actor, viewingSpots);
          if (!teleport(p, spot.x() + .5f, spot.y() + .5f, now)) return false;
        } else if (!teleport(p, X + definition.actors() * 5 + 3.5f, Y + 5.5f, now)) return false;
        if (!clientReady(false) || !loadoutReady(p)) return false;
        if (!actorOnly())
          for (Pair c : pairs)
            if (c.hunter.getOwner() == null || !c.hunter.getOwner().isFullyConnected())
              return false;
        stage("COUNTDOWN");
        preparation = 5;
        announce("Starting " + definition.scenario() + " in 2 seconds.");
      }
      if (preparation == 5) {
        if (!clientReady(false)) {
          stage("POSITIONING");
          preparation = 4;
          return false;
        }
        if (now - stageAt < 2_000_000_000L) return false;
        for (Pair c : pairs) {
          c.controller =
              new NativeResidentController(
                  pool,
                  actors,
                  c.token,
                  houseCase()
                      ? house.activityFor(c.actor, c.slot)
                      : streetSceneCase()
                          ? street.homes.get(c.streetSlot)
                          : new CivilianNavigation.Tile(X + c.slot * 5, Y + 8, 0),
                  definition.seed() + c.slot);
          if (streetCase()) {
            c.controller.nativeRoutineRouting();
            c.controller.configureFutureOutings(
                offset ->
                    street.previewOuting(
                        c.streetSlot, c.streetCycles + offset, definition.seed(), c.controller));
            c.controller.assignOuting(
                street.outing(c.streetSlot, 0, definition.seed(), c.controller));
            c.outingDue =
                now + Math.floorMod(definition.seed() + c.slot * 1103L, 45000) * 1_000_000L;
          }
          if (furnitureRestCase()) {
            c.controller.nativeRoutineRouting();
            c.restSeat =
                street.bindActivities(c.streetSlot, c.controller).stream()
                    .filter(NativeResidentActivities.Seat::valid)
                    .filter(seat -> NativeResidentRest.seatAvailable(c.actor, seat.object(), null))
                    .findFirst()
                    .orElseThrow(
                        () -> new IllegalStateException("furniture_rest_native_seat_missing"));
            c.actor.getStats().set(CharacterStat.ENDURANCE, .4f);
            c.restInitialEndurance = c.actor.getStats().get(CharacterStat.ENDURANCE);
            require(
                Math.abs(c.restInitialEndurance - .4) < .0001, "furniture_rest_endurance_fixture");
            c.controller.assignOuting(
                StreetRoutine.restAt(
                    street.homes.get(c.streetSlot), c.restSeat.approach(), c.restSeat.id(), 10));
          }
          if (houseCase()) {
            c.controller.nativeRoutineRouting();
            c.collection = house.collection(c.actor, c.token.resident());
            c.controller.collectAtActivity(c.collection);
          }
          if (comparison())
            c.controller.assignTravel(
                new CivilianNavigation.Tile(
                    (int) Math.floor(c.actor.getX()), (int) Math.floor(c.actor.getY()) + 50, 0),
                c.slot == 0 ? "WALK" : "RUN");
          if (lifecycle()) c.controller.stationaryDefenseFixture();
          c.original = c.actor;
          c.deadToken = c.token;
          c.beforeDeathInventory = NativeResidentLifecycle.inventoryDigest(c.actor.getInventory());
          c.beforeWorn = c.actor.getWornItems().size();
          c.skin = c.actor.getHumanVisual().getSkinTextureIndex();
          c.death =
              new NativeResidentLifecycle(
                  world, journal, pool, actors, c.token, c.actor, c.controller.logical());
          if (c.hunter != null) {
            c.hunter.setUseless(definition.scenario() == LOCOMOTION);
            c.hunter.setTarget(null);
          }
          if (definition.scenario() == LOCOMOTION) startMotion(c);
        }
        if (comparison())
          stride =
              new NativeStrideComparison(
                  pairs.stream().map(c -> c.controller).toArray(NativeResidentController[]::new),
                  pairs.stream().map(c -> c.actor).toArray(IsoPlayer[]::new));
        activeAt = now;
        stage(streetCase() ? "SETTLING" : "RUNNING");
        announce(
            streetCase()
                ? definition.actors()
                    + " residents across "
                    + street.houses.size()
                    + " frontage homes: "
                    + (definition.actors() == 4
                        ? "1 indoor resident, 1 sidewalk walker, 1 jogger, 1 yard outing."
                        : "8 indoor residents, 12 sidewalk walkers, 8 joggers, 4 yard outings.")
                    + " Settling 30 seconds, then "
                    + definition.timeoutSeconds()
                    + " seconds of measurement. Free exploration; no"
                    + " further repositioning until cleanup."
                : furnitureRestCase()
                    ? "Furniture rest: exactly 1 civilian and 0 zombies. Starting at 0.40"
                        + " endurance, the civilian will walk to an exact household seat, recover"
                        + " through native sitting, stand, and return home. Watch the selected"
                        + " furniture from the clear same-room viewing spot."
                    : houseCase()
                        ? "House routine: leave through a door, collect one fixture item from a"
                            + " real container, then return home. No zombies."
                        : lifecycle()
                            ? "Stationary defense fixture: one full-health civilian and one strong"
                                + " shambler; escape movement is held for this contact test only."
                                + " Native defense, injury and death remain active."
                            : definition.scenario() == ROUTINE
                                ? "Calm routine: one civilian walks to a nearby activity, waits,"
                                    + " and returns home; no zombies."
                                : comparison()
                                    ? "50-tile parallel comparison: western lane WALKS, eastern"
                                        + " lane RUNS. Same start, distance and healthy profile;"
                                        + " no zombies."
                                    : "RUNNING: "
                                        + definition.actors()
                                        + " civilians and "
                                        + definition.actors()
                                        + " hunters. Decisions and damage are native/server"
                                        + " validated.");
        return true;
      }
      return false;
    } catch (Exception e) {
      throw new IllegalStateException("encounter_prepare:" + e.getMessage(), e);
    } finally {
      publishConfig();
    }
  }

  static zombie.iso.sprite.IsoSprite transparentDoor(boolean north) {
    // Bounded lookup of installed stock glass doors; never mutate a shared sprite.
    for (int i = 0; i < 256; i++) {
      var sprite = IsoSpriteManager.instance.namedMap.get("fixtures_doors_01_" + i);
      if (sprite == null
          || sprite.getType()
              != (north
                  ? zombie.iso.SpriteDetails.IsoObjectType.doorN
                  : zombie.iso.SpriteDetails.IsoObjectType.doorW)) continue;
      var props = sprite.getProperties();
      if (props.has(zombie.core.properties.IsoPropertyType.DOOR_TRANS)
          && !props.has(zombie.iso.SpriteDetails.IsoFlagType.open)
          && !props.has(zombie.core.properties.IsoPropertyType.DOUBLE_DOOR)
          && !props.has(zombie.core.properties.IsoPropertyType.GARAGE_DOOR)) return sprite;
    }
    throw new IllegalStateException("stock_transparent_door_unavailable");
  }

  private void addDoor(int x, int y, boolean north) {
    var square = ServerMap.instance.getGridSquare(x, y, 0);
    require(
        square != null && square.TreatAsSolidFloor() && !square.HasStairs() && square.isFree(false),
        "fixture_square_unavailable");
    var door = new IsoDoor(IsoWorld.instance.currentCell, square, transparentDoor(north), north);
    doors.add(door);
    doorSquares.add(square);
    door.setLocked(true);
    door.setLockedByKey(true);
    square.AddSpecialObject(door);
    square.RecalcAllWithNeighbours(true);
    door.transmitCompleteItemToClients();
  }

  private void spawn(Pair c) {
    c.hunterResource =
        new EventResources.Resource(EventResources.Kind.ZOMBIE, event.id() + ".hunter" + c.slot);
    acquire(c.hunterResource);
    var square = ServerMap.instance.getGridSquare(X + c.slot * 5, Y, 0);
    require(square != null && square.isFree(false), "hunter_square_unavailable");
    var factory = VirtualZombieManager.instance;
    var saved = new ArrayList<>(factory.choices);
    factory.choices.clear();
    factory.choices.add(square);
    try {
      c.hunter =
          GameHooks.withSpawnPermit(() -> factory.createRealZombieAlways(IsoDirections.S, false));
    } finally {
      factory.choices.clear();
      factory.choices.addAll(saved);
    }
    require(c.hunter != null, "hunter_spawn_uncertain");
    c.hunterId = c.hunter.getOnlineID();
    require(c.hunterId >= 0, "hunter_identity");
    c.hunter.doFastShambler();
    c.hunter.setUseless(true);
    c.hunter.setTarget(null);
    c.hx = c.hunter.getX();
    c.hy = c.hunter.getY();
  }

  public boolean update() {
    GameHooks.ownThread();
    long now = System.nanoTime();
    interest();
    require(protect().getSquare() != null, "observer_unloaded_during_encounter");
    if (!clientFresh()) {
      boolean exitGrace = furnitureRestClientExitGrace(now);
      if (!exitGrace
          && furnitureRestCase()
          && !pairs.isEmpty()
          && pairs.getFirst().restNativeExitObserved)
        throw new IllegalStateException(restPresentationFailure(pairs.getFirst()));
      require(exitGrace, "observer_report_stale");
    }
    if (stage.equals("HOLD")) {
      if (furnitureRestCase()
          && !waitForRestVisibility(
              pairs.getFirst(), now, "furniture_rest_actor_not_visible_during_hold")) {
        heartbeat();
        publishConfig();
        return false;
      }
      heartbeat();
      publishConfig();
      return now - holdAt >= definition.holdSeconds() * 1_000_000_000L;
    }
    if (lifecycle()
        && stage.equals("RUNNING")
        && !pairs.getFirst().actor.isDead()
        && now - activeAt >= definition.timeoutSeconds() * 1_000_000_000L) {
      scenarioOutcome = "NOT_EXERCISED";
      announce(
          "NOT EXERCISED: no qualifying fatal native attack within 120 seconds. Cleaning up; no"
              + " automatic retry.");
      return true;
    }
    if (!lifecycle() && !streetCase() && !furnitureRestCase())
      require(
          now - activeAt < definition.timeoutSeconds() * 1_000_000_000L,
          "encounter_active_timeout");
    pool.tick(++tick, now);
    if (lifecycle()) {
      try {
        return updateLifecycle(now);
      } finally {
        heartbeat();
        publishConfig();
      }
    }
    for (Pair c : pairs) checkReplica(c, now);
    if (streetCase()) return updateStreet(now);
    if (furnitureRestCase()) return updateFurnitureRest(now);
    if (houseCase()) return updateHouse(now);
    if (definition.scenario() == ROUTINE) {
      Pair c = pairs.getFirst();
      require(c.actor.isAlive(), "routine_actor_dead");
      if (c.actor.getAttackedBy() instanceof IsoPlayer other && !NativeCivilianActors.owns(other))
        throw new IllegalStateException("observer_interference");
      long begin = System.nanoTime();
      c.controller.tick(now, true);
      controllerWork.add(System.nanoTime() - begin);
      require(!c.controller.unresolved(), "routine_controller_unresolved");
      if (c.controller.logical().rawget("goalPlan") instanceof KahluaTable goal
          && "complete".equals(goal.rawget("status"))) {
        require(c.controller.travelled > 6, "routine_missing_round_trip");
        require(
            Math.hypot(c.actor.getX() - (X + .5), c.actor.getY() - (Y + 4.5)) < .5,
            "routine_home_not_reached");
        scenarioOutcome = "PASSED";
        holdAt = now;
        stage("HOLD");
        announce(
            "Routine complete: activity reached, wait completed, home reached. Planner source: "
                + c.controller.planSource()
                + ". Holding for visual feedback.");
      }
      heartbeat();
      publishConfig();
      return false;
    }
    if (comparison()) {
      for (Pair c : pairs) {
        long begin = System.nanoTime();
        c.controller.tick(now, true);
        controllerWork.add(System.nanoTime() - begin);
        require(c.actor.isAlive(), "stride_actor_dead");
        if (c.actor.getAttackedBy() instanceof IsoPlayer other && !NativeCivilianActors.owns(other))
          throw new IllegalStateException("observer_interference");
      }
      if (stride.tick(now)) {
        pairs.forEach(c -> c.escaped = true);
        scenarioOutcome = "PASSED";
        holdAt = now;
        stage("HOLD");
        announce(
            "50 tiles complete: WALK "
                + String.format(Locale.ROOT, "%.2f", stride.seconds[0])
                + "s, RUN "
                + String.format(Locale.ROOT, "%.2f", stride.seconds[1])
                + "s. Plans: "
                + pairs.get(0).controller.planSource()
                + "/"
                + pairs.get(1).controller.planSource()
                + ". Preparation WALK/RUN: "
                + String.format(
                    Locale.ROOT,
                    "%.2f/%.2fs",
                    stride.preparationSeconds[0],
                    stride.preparationSeconds[1])
                + ". Holding for visual feedback.");
      }
      heartbeat();
      publishConfig();
      return false;
    }
    for (Pair c : pairs) {
      require(c.actor.isAlive() && c.hunter.isAlive(), "unexpected_death_resources_retained");
      require(ServerMap.instance.zombieMap.get(c.hunterId) == c.hunter, "hunter_identity_changed");
      if (c.escaped) continue;
      if (c.actor.getAttackedBy() instanceof IsoPlayer other && !NativeCivilianActors.owns(other)
          || c.hunter.getAttackedBy() instanceof IsoPlayer other2
              && !NativeCivilianActors.owns(other2))
        throw new IllegalStateException("observer_interference");
      if (definition.scenario() == LOCOMOTION) {
        c.locomotion.tick(c.motionKey);
        c.motionKey = c.locomotion.view().key();
        require(
            c.locomotion.view().phase() != CivilianTraversal.Phase.BLOCKED
                && c.locomotion.view().phase() != CivilianTraversal.Phase.UNRESOLVED,
            "locomotion_blocked");
        if (c.motionLeg == 1 && !c.motionStaged && c.locomotion.completedEdges() >= 1) {
          long rev = c.motionKey.actionRevision() + 1;
          require(pool.acceptIntent(c.token, rev), "motion_continuation_revision");
          require(
              c.locomotion.replaceAtBoundary(motionRoute(c, rev, 12, 16)),
              "motion_continuation_join");
          c.motionStaged = true;
          announce(
              "RUN continuation queued: watch for uninterrupted running across the path handoff.");
        }
        if (c.motionLeg == 2 && !c.motionCancel && c.actor.getY() < Y + 16.45) {
          c.locomotion.cancel(CivilianTraversal.Cancellation.DEFER_TO_BOUNDARY);
          c.motionCancel = true;
          announce("Deferred stop requested: finish the current tile, then stop.");
        }
        require(c.locomotion.buffered() <= 8, "motion_window_overflow");
        if (c.locomotion.view().phase() == CivilianTraversal.Phase.CANCELLED) {
          require(
              c.motionLeg == 2
                  && c.motionCancel
                  && c.locomotion.completedEdges() == 1
                  && Math.abs(c.actor.getY() - (Y + 15.5)) < .01,
              "motion_soft_stop_failed");
          if (c.motionResumeAt == 0) {
            c.motionResumeAt = now + 2_000_000_000L;
            announce("Boundary stop confirmed. Holding still for two seconds, then resuming RUN.");
          } else if (now >= c.motionResumeAt) {
            c.motionLeg = 3;
            startMotion(c);
          }
        } else if (c.locomotion.view().phase() == CivilianTraversal.Phase.COMPLETE) {
          if (c.motionLeg == 0) {
            announce("Walking complete. Now RUNNING; the hunter remains held.");
            c.motionLeg = 1;
            startMotion(c);
          } else if (c.motionLeg == 1) {
            require(
                c.motionStaged && c.locomotion.completedEdges() == 8,
                "motion_continuation_incomplete");
            announce("Continuous RUN complete. Turning back for a deferred-stop check.");
            c.motionLeg = 2;
            startMotion(c);
          } else {
            require(c.motionLeg == 3, "motion_unexpected_completion");
            c.escaped = true;
          }
        }
        continue;
      }
      var owner = c.hunter.getOwner();
      if (owner != c.owner) {
        c.owner = owner;
        c.ownerChanges++;
        c.lastControl = 0;
      }
      c.hunterTravel += Math.hypot(c.hunter.getX() - c.hx, c.hunter.getY() - c.hy);
      c.hx = c.hunter.getX();
      c.hy = c.hunter.getY();
      if (owner != null && owner.isFullyConnected() && now - c.lastControl >= 1_000_000_000L) {
        INetworkPacket.send(owner, PacketTypes.PacketType.ZombieControl, c.hunter, c.actor);
        c.lastControl = now;
      }
      long began = System.nanoTime();
      c.controller.tick(now, true);
      controllerWork.add(System.nanoTime() - began);
      require(!c.controller.unresolved(), "controller_unresolved");
      if (definition.scenario() == INCOMING_INJURY
          && c.controller.injuries.attempts >= 5
          && c.controller.injuries.damagingHits == 0)
        throw new IllegalStateException("injury_unqualified_five_native_misses");
      boolean contact =
          definition.scenario() == INCOMING_INJURY
              ? c.controller.injuries.damagingHits > 0
              : c.controller.combat.contacts > 0 && !c.controller.combat.action.busy();
      if (definition.scenario() != OPEN_ESCAPE && !c.opened && (contact || c.exitRemoved > 0)) {
        // Release the artificial corridor without introducing a rotated door leaf
        // into the escape path. Remove at most one owned fixture per pair/tick.
        c.controller.holdFixtureMovement(true);
        if (c.exitSyncAt == 0) c.exitSyncAt = now;
        require(now - c.exitSyncAt < 5_000_000_000L, "client_exit_geometry_timeout:" + c.slot);
        if (c.exitRemoved < 9) {
          int exitIndex = c.slot * 20 + c.exitRemoved * 2 + 1;
          IsoDoor exit = doors.get(exitIndex);
          IsoGridSquare square = doorSquares.get(exitIndex);
          if (square.getObjects().contains(exit) || square.getSpecialObjects().contains(exit))
            square.transmitRemoveItemFromSquare(exit);
          require(
              !square.getObjects().contains(exit) && !square.getSpecialObjects().contains(exit),
              "exit_fixture_removal_failed");
          c.exitRemoved++;
          continue;
        }
        if (!clientExitClear(c)) continue;
        c.controller.holdFixtureMovement(false);
        c.opened = true;
        c.openedTravel = c.controller.travelled;
        c.controller.geometryChanged();
        announce(
            "Civilian "
                + (c.slot + 1)
                + ": "
                + (definition.scenario() == INCOMING_INJURY ? "native injury" : "native defense")
                + " confirmed; the fixture exit-side barriers are removed.");
      }
      double gap = Math.hypot(c.actor.getX() - c.hunter.getX(), c.actor.getY() - c.hunter.getY());
      boolean escaped =
          c.hunterTravel >= 2
              && c.controller.fleeRoutes > 0
              && (definition.scenario() == OPEN_ESCAPE
                  ? c.controller.travelled >= 10 && gap >= 8
                  : c.opened && c.controller.travelled - c.openedTravel >= 7 && gap >= 4);
      if (!escaped) c.safeAt = 0;
      else if (c.safeAt == 0) c.safeAt = now;
      if (c.safeAt != 0 && now - c.safeAt >= 2_000_000_000L) {
        c.escaped = true;
        c.controller.stop();
        c.hunter.setUseless(true);
        c.hunter.setTarget(null);
      }
    }
    heartbeat();
    publishConfig();
    if (pairs.stream().allMatch(c -> c.escaped)) {
      scenarioOutcome = "PASSED";
      holdAt = now;
      stage("HOLD");
      announce(
          "Case passed its native checks. Holding the scene for "
              + definition.holdSeconds()
              + " seconds before verified cleanup.");
    }
    return false;
  }

  private boolean updateLifecycle(long now) throws RuntimeException {
    Pair c = pairs.getFirst();
    require(
        stage.equals("RUNNING") || now - stageAt < 30_000_000_000L,
        "lifecycle_stage_timeout:" + stage);
    if (stage.equals("RUNNING")) {
      require(c.hunter.isAlive(), "lifecycle_hunter_died");
      checkReplica(c, now);
      if (c.actor.getAttackedBy() instanceof IsoPlayer other && !NativeCivilianActors.owns(other)
          || c.hunter.getAttackedBy() instanceof IsoPlayer other2
              && !NativeCivilianActors.owns(other2))
        throw new IllegalStateException("observer_interference");
      var owner = c.hunter.getOwner();
      if (owner != c.owner) {
        c.owner = owner;
        c.ownerChanges++;
        c.lastControl = 0;
      }
      if (owner != null && owner.isFullyConnected() && now - c.lastControl >= 1_000_000_000L) {
        INetworkPacket.send(owner, PacketTypes.PacketType.ZombieControl, c.hunter, c.actor);
        c.lastControl = now;
      }
      long began = System.nanoTime();
      c.controller.tick(now, true);
      controllerWork.add(System.nanoTime() - began);
      if (c.actor.isDead()) {
        c.controller.died();
        var contact = c.controller.injuries.lastDamage;
        require(
            contact != null
                && contact.token().equals(c.token)
                && c.actor.getAttackedBy() == c.hunter,
            "death_without_validated_native_injury");
        c.hunter.setUseless(true);
        c.hunter.setTarget(null);
        stage("DYING");
        announce(
            "Native attack was fatal. Waiting for the native corpse and durable terminal receipt.");
      }
    } else if (stage.equals("DYING")) {
      c.death.tick(false);
      require(c.death.failure.isEmpty(), c.death.failure);
      if (c.death.corpse != null) {
        require(c.beforeDeathInventory.equals(c.death.fingerprint), "fatal_inventory_transfer");
        if (c.death.zombie() == null)
          require(
              c.death.corpse.getWornItems().size() == c.beforeWorn
                  && c.death.corpse.getHumanVisual().getSkinTextureIndex() == c.skin,
              "corpse_appearance_transfer");
        stage("CORPSE_HOLD");
        announce(
            "Corpse created with its original inventory. Holding for 8 seconds before native"
                + " reanimation.");
      }
    } else if (stage.equals("CORPSE_HOLD")) {
      c.death.tick(false);
      require(c.death.failure.isEmpty(), c.death.failure);
      if (now - stageAt >= 8_000_000_000L) {
        c.death.corpse.reanimateNow();
        c.timerShortened = true;
        stage("REANIMATION");
      }
    } else if (stage.equals("REANIMATION")) {
      c.death.tick(false);
      require(c.death.failure.isEmpty(), c.death.failure);
      if (c.death.zombie() != null) {
        c.death.verifyTransfer();
        require(
            c.death.zombie().getWornItems().size() == c.beforeWorn,
            "reanimated_equipment_transfer");
        stage("REANIMATED_HOLD");
        announce("Native reanimation confirmed. Staying here to watch it before Actor reuse.");
      }
    } else if (stage.equals("REANIMATED_HOLD")) {
      c.death.tick(false);
      require(c.death.failure.isEmpty(), c.death.failure);
      if (!clientActorFlag(c, "reanimated_visible", true)) {
        aftermathVisibleAt = 0;
        return false;
      }
      if (aftermathVisibleAt == 0) aftermathVisibleAt = now;
      if (now - aftermathVisibleAt >= 8_000_000_000L) {
        stage("RETIRE_OLD");
        announce("Reanimation viewing complete. Moving you away for verified Actor reuse.");
      }
    } else if (stage.equals("RETIRE_OLD")) {
      if (!clearViewers(now)) return false;
      c.death.tick(true);
      require(c.death.failure.isEmpty(), c.death.failure);
      if (c.death.released) {
        c.parked = true;
        stage("ABSENCE");
      }
    } else if (stage.equals("ABSENCE")) {
      if (!clientActorAbsent(c) || now - stageAt < 1_000_000_000L) return false;
      require(clearViewers(now), "viewer_returned_before_reuse");
      c.controller.dispose();
      String id = event.id() + "-replacement";
      actors.profile(
          id,
          new NativeCivilianActors.Profile(
              "Replacement Resident", "Tourist", true, X + .5f, Y + 20.5f, 0));
      c.token = pool.reserve(id, 1, true, null);
      require(c.token != null, "lifecycle_reuse_capacity");
      c.parked = false;
      stage("REASSIGN");
    } else if (stage.equals("REASSIGN")) {
      var fresh = pool.body(c.token);
      if (fresh == null) return false;
      require(
          fresh == c.original && fresh.isAlive() && fresh.getBodyDamage().getHealth() > 99,
          "lifecycle_reuse_identity_or_health");
      require(
          !NativeResidentLifecycle.sharesItem(fresh.getInventory(), c.death.inventory),
          "lifecycle_inventory_leak");
      c.death.verifyTransfer();
      c.actor = fresh;
      c.replacementController =
          new NativeResidentController(
              pool,
              actors,
              c.token,
              new CivilianNavigation.Tile(X, Y + 28, 0),
              definition.seed() + 1);
      sameActorReused = true;
      stage("REUSE_POSITION");
    } else if (stage.equals("REUSE_POSITION")) {
      if (!teleport(protect(), X + 8.5f, Y + 23.5f, now) || !clientActorVisible(c)) return false;
      long revision = 1;
      require(pool.acceptIntent(c.token, revision), "reuse_walk_revision");
      var steps = new ArrayList<CivilianNavigation.Step>();
      for (int n = 20; n <= 28; n++)
        steps.add(
            new CivilianNavigation.Step(
                new CivilianNavigation.Tile(X, Y + n, 0), CivilianNavigation.Action.WALK));
      var port = new NativeCivilianTraversal(c.token, c.actor, actors);
      port.speed(1.45);
      c.reuseWalk = new CivilianTraversal(port);
      c.reuseWalk.start(
          new CivilianNavigation.Result(
              new CivilianNavigation.Key(c.token, revision, 1),
              CivilianNavigation.Status.FOUND,
              steps,
              0,
              0));
      stage("REUSE_WALK");
      announce(
          "The same initialized Actor now has a new identity and outfit. Watch its eight-tile"
              + " walk.");
    } else if (stage.equals("REUSE_WALK")) {
      checkReplica(c, now);
      c.reuseWalk.tick(c.reuseWalk.view().key());
      require(
          c.reuseWalk.view().phase() != CivilianTraversal.Phase.BLOCKED
              && c.reuseWalk.view().phase() != CivilianTraversal.Phase.UNRESOLVED,
          "reuse_walk_blocked");
      if (c.reuseWalk.view().phase() == CivilianTraversal.Phase.COMPLETE) {
        scenarioOutcome = "PASSED";
        holdAt = now;
        stage("HOLD");
        announce("Lifecycle native checks passed. Holding before exact-resource cleanup.");
      }
    }
    heartbeat();
    publishConfig();
    return false;
  }

  private boolean updateStreet(long now) {
    long tickStart = System.nanoTime();
    try {
      return tickStreet(now);
    } finally {
      if (now - activeAt >= 30_000_000_000L) streetTickWork.add(System.nanoTime() - tickStart);
    }
  }

  /** One civilian must complete the exact native furniture lifecycle and return to its home. */
  private boolean updateFurnitureRest(long now) {
    Pair c = pairs.getFirst();
    require(
        now - activeAt < definition.timeoutSeconds() * 1_000_000_000L, "furniture_rest_timeout");
    require(c.actor.isAlive(), "furniture_rest_actor_dead");
    require(c.restSeat != null && c.restSeat.valid(), "furniture_rest_native_seat_lost");
    if (c.actor.getAttackedBy() instanceof IsoPlayer other && !NativeCivilianActors.owns(other))
      throw new IllegalStateException("observer_interference");

    ensureRestPresentationGates(c);
    observeRestPresentation(c);
    boolean clearView =
        viewers.stream().allMatch(viewer -> NativeHouseScene.clearView(viewer, c.actor));
    if (!clearView) {
      var spot = NativeHouseScene.viewing(c.actor, viewingSpots);
      if (!c.restNativeExitObserved && !c.actor.isSittingOnFurniture())
        c.controller.holdFixtureMovement(true);
      if (!teleport(protect(), spot.x() + .5f, spot.y() + .5f, now)) {
        heartbeat();
        publishConfig();
        return false;
      }
    }
    if (!c.restNativeExitObserved
        && !waitForRestVisibility(c, now, "furniture_rest_actor_not_visible")) {
      heartbeat();
      publishConfig();
      return false;
    }
    c.controller.holdFixtureMovement(false);

    long began = System.nanoTime();
    c.controller.tick(now, true);
    controllerWork.add(System.nanoTime() - began);
    require(!c.controller.unresolved(), "furniture_rest_controller_unresolved");
    var status = c.controller.nativeRestStatus();
    boolean seatedOnExactObject =
        c.actor.isSittingOnFurniture() && c.actor.getSitOnFurnitureObject() == c.restSeat.object();
    require(
        !c.actor.isSittingOnFurniture() || seatedOnExactObject, "furniture_rest_wrong_native_seat");
    if (seatedOnExactObject) {
      if (!c.restSeated) {
        c.restSeated = true;
        c.restSeatedAt = now;
        c.restSeatEndurance = c.actor.getStats().get(CharacterStat.ENDURANCE);
      }
      c.restLastSeatedAt = now;
      c.restPeakEndurance =
          Math.max(c.restPeakEndurance, c.actor.getStats().get(CharacterStat.ENDURANCE));
    }
    if (status != null && (status.state().equals("failed") || status.state().equals("cancelled")))
      throw new IllegalStateException(
          "furniture_rest_native_" + status.state() + ":" + status.reason());
    if (status != null && status.state().equals("completed")) {
      require(
          c.restSeated
              && status.targetId().equals(c.restSeat.id())
              && status.reason().equals("rest_complete"),
          "furniture_rest_completion_not_confirmed");
      c.restExitConfirmed =
          !c.actor.isSittingOnFurniture() && c.actor.getSitOnFurnitureObject() == null;
      require(c.restExitConfirmed, "furniture_rest_native_exit_not_confirmed");
      if (!c.restNativeExitObserved) {
        c.restNativeExitObserved = true;
        c.restNativeExitAt = now;
        c.restVisibilityWaitAt = 0;
        for (var gate : c.restPresentation.values()) gate.nativeExitObserved();
      }
    }
    if (c.restNativeExitObserved && now - c.restNativeExitAt >= 5_000_000_000L)
      require(
          restPresentationQualified(c) && restClientExitConfirmed(c), restPresentationFailure(c));
    Object rawGoal = c.controller.logical().rawget("goalPlan");
    if (rawGoal instanceof KahluaTable goal && "complete".equals(goal.rawget("status"))) {
      var home = street.homes.get(c.streetSlot);
      var homeSquare = NativeHouseScene.square(home);
      c.restHomeReached =
          homeSquare != null
              && c.actor.getSquare() != null
              && c.actor.getSquare().getBuilding() == homeSquare.getBuilding()
              && Math.hypot(c.actor.getX() - (home.x() + .5), c.actor.getY() - (home.y() + .5))
                  < .5;
      require(c.restSeated, "furniture_rest_seat_never_occupied");
      require(c.restExitConfirmed, "furniture_rest_exit_not_observed");
      require(c.restLastSeatedAt - c.restSeatedAt >= 7_000_000_000L, "furniture_rest_too_short");
      require(
          c.restPeakEndurance > c.restSeatEndurance,
          "furniture_rest_native_endurance_not_recovered");
      require(c.restHomeReached, "furniture_rest_home_not_reached");
      if (!restPresentationQualified(c) || !restClientExitConfirmed(c)) {
        heartbeat();
        publishConfig();
        return false;
      }
      scenarioOutcome = "PASSED";
      holdAt = now;
      stage("HOLD");
      announce(
          "Furniture rest passed: exact seat "
              + c.restSeat.id()
              + " observed, native rest completed and exited, endurance "
              + String.format(
                  Locale.ROOT,
                  "%.3f start / %.3f seated -> %.3f peak",
                  c.restInitialEndurance,
                  c.restSeatEndurance,
                  c.restPeakEndurance)
              + ", home arrival confirmed, and every enrolled client reported exact-seat sitting"
              + " plus SitOnFurnitureStarted across distinct samples, followed by a fresh clear"
              + " client exit. Holding for separate human visual feedback.");
    }
    heartbeat();
    publishConfig();
    return false;
  }

  /** Give a freshly repositioned viewer a bounded window to report the actor in-frame. */
  private boolean waitForRestVisibility(Pair c, long now, String failure) {
    if (clientActorVisible(c)) {
      c.restVisibilityWaitAt = 0;
      return true;
    }
    if (c.restVisibilityWaitAt == 0) c.restVisibilityWaitAt = now;
    require(now - c.restVisibilityWaitAt < 5_000_000_000L, failure);
    return false;
  }

  private void ensureRestPresentationGates(Pair c) {
    if (c.restSeat == null || c.token == null || c.restSeat.object().getSquare() == null) return;
    var object = c.restSeat.object();
    var square = object.getSquare();
    var target =
        new RestPresentationGate.Target(
            square.x, square.y, square.z, object.getObjectIndex(), c.restSeat.sprite());
    for (var viewer : viewers)
      c.restPresentation.computeIfAbsent(
          viewer,
          ignored -> new RestPresentationGate(c.token.slot(), c.token.generation(), target));
  }

  private void observeRestPresentation(Pair c) {
    for (var viewer : viewers) {
      var gate = c.restPresentation.get(viewer);
      var report = viewerReport(viewer);
      if (gate == null
          || !reportFresh(viewer, report)
          || report.rawget("sample_ms") instanceof Number == false
          || !(report.rawget("pairs") instanceof KahluaTable rows)
          || !(rows.rawget((double) c.slot + 1) instanceof KahluaTable row)) continue;
      RestPresentationGate.Observation observation =
          new RestPresentationGate.Observation(
              true,
              ((Number) report.rawget("sample_ms")).longValue(),
              integerValue(row.rawget("actor"), -1),
              longValue(row.rawget("generation"), -1),
              Boolean.TRUE.equals(row.rawget("actor_visible")),
              Boolean.TRUE.equals(row.rawget("client_rest_observation_valid")),
              Boolean.TRUE.equals(row.rawget("client_is_sitting_on_furniture")),
              Boolean.TRUE.equals(row.rawget("client_sit_on_furniture_started")),
              Objects.toString(row.rawget("actor_state"), ""),
              Objects.toString(row.rawget("actor_action"), ""),
              Boolean.TRUE.equals(row.rawget("client_sit_object_present")),
              integerValue(row.rawget("client_sit_object_x"), -1),
              integerValue(row.rawget("client_sit_object_y"), -1),
              integerValue(row.rawget("client_sit_object_z"), -1),
              integerValue(row.rawget("client_sit_object_index"), -1),
              Objects.toString(row.rawget("client_sit_object_sprite"), ""));
      gate.observe(observation);
    }
  }

  private static int integerValue(Object value, int fallback) {
    if (!(value instanceof Number number)) return fallback;
    double numeric = number.doubleValue();
    return numeric == Math.rint(numeric)
            && numeric >= Integer.MIN_VALUE
            && numeric <= Integer.MAX_VALUE
        ? (int) numeric
        : fallback;
  }

  private static long longValue(Object value, long fallback) {
    if (!(value instanceof Number number)) return fallback;
    double numeric = number.doubleValue();
    return numeric == Math.rint(numeric) && numeric >= Long.MIN_VALUE && numeric <= Long.MAX_VALUE
        ? (long) numeric
        : fallback;
  }

  private boolean restPresentationQualified(Pair c) {
    return !viewers.isEmpty()
        && viewers.stream()
            .allMatch(
                viewer -> {
                  var gate = c.restPresentation.get(viewer);
                  return gate != null && gate.presentationQualified();
                });
  }

  private boolean restClientExitConfirmed(Pair c) {
    return !viewers.isEmpty()
        && viewers.stream()
            .allMatch(
                viewer -> {
                  var gate = c.restPresentation.get(viewer);
                  return gate != null && gate.clientExitConfirmed();
                });
  }

  private boolean furnitureRestClientExitGrace(long now) {
    if (!furnitureRestCase() || pairs.isEmpty()) return false;
    Pair c = pairs.getFirst();
    return c.restNativeExitObserved && now - c.restNativeExitAt < 5_000_000_000L;
  }

  private String restPresentationFailure(Pair c) {
    return !restClientExitConfirmed(c)
        ? "furniture_rest_client_exit_unconfirmed"
        : !restPresentationQualified(c)
            ? "furniture_rest_client_sitting_presentation_unqualified"
            : "observer_report_stale";
  }

  private boolean tickStreet(long now) {
    boolean measured = now - activeAt >= 30_000_000_000L;
    if (measured && stage.equals("SETTLING")) {
      stage("RUNNING");
      announce(
          "STREET MEASUREMENT START: "
              + definition.actors()
              + " residents, "
              + definition.timeoutSeconds()
              + " seconds. Explore freely.");
    }
    long elapsed = Math.max(0, (now - activeAt) / 1_000_000_000L - 30);
    if (measured && elapsed / 60 != streetMinute) {
      streetMinute = elapsed / 60;
      announce(
          "Street test: "
              + elapsed
              + " s elapsed; "
              + Math.max(0, definition.timeoutSeconds() - elapsed)
              + " s remaining; completed outings="
              + pairs.stream().mapToInt(c -> c.streetCycles).sum());
    }
    int count = pairs.size();
    for (int visit = 0; visit < count; visit++) {
      int i = StreetVisitSchedule.indexAt(streetCursor, visit, count);
      Pair c = pairs.get(i);
      require(c.actor.isAlive(), "street_actor_dead_or_interference:" + c.slot);
      if (c.actor.getAttackedBy() instanceof IsoPlayer other && !NativeCivilianActors.owns(other))
        throw new IllegalStateException("observer_interference");
      boolean due = now >= c.outingDue;
      if (!due) continue;
      boolean planning = StreetVisitSchedule.heavyAt(visit, count);
      if (planning
          && "complete"
              .equals(((KahluaTable) c.controller.logical().rawget("goalPlan")).rawget("status"))
          && c.controller.outingReady()) {
        if (((Number) ((KahluaTable) c.controller.logical().rawget("goalPlan")).rawget("revision"))
                .longValue()
            > 0) c.streetCycles++;
        c.controller.assignOuting(
            street.outing(c.streetSlot, c.streetCycles, definition.seed(), c.controller));
      }
      long begin = System.nanoTime();
      c.controller.tick(now, true, planning);
      controllerWork.add(System.nanoTime() - begin);
      require(!c.controller.unresolved(), "street_unresolved:" + c.slot);
      require(!c.controller.outingStalled(now), "street_actor_stalled:" + c.slot);
    }
    streetCursor = StreetVisitSchedule.advance(streetCursor, count);
    if (measured && elapsed >= definition.timeoutSeconds()) {
      require(pairs.stream().allMatch(c -> c.streetCycles > 0), "street_outings_incomplete");
      scenarioOutcome = streetReplicaDrift.outcome();
      holdAt = now;
      stage("HOLD");
      pairs.forEach(c -> c.controller.holdFixtureMovement(true));
      announce(
          streetReplicaDrift.warned()
              ? "Street run finished with replica drift warnings: "
                  + streetReplicaDrift.outcome()
                  + ". Holding eight seconds, then exact cleanup."
              : "Street run finished. Holding eight seconds, then exact cleanup.");
    }
    heartbeat();
    publishConfig();
    return false;
  }

  /** Real-world routine effects, independent controllers and exact home-return assertions. */
  private boolean updateHouse(long now) {
    var focus = pairs.getFirst().actor;
    var viewer = protect();
    if (viewer.getSquare().getRoom() != focus.getSquare().getRoom()
        || Math.hypot(viewer.getX() - focus.getX(), viewer.getY() - focus.getY()) > 8) {
      var spot = NativeHouseScene.viewing(focus, viewingSpots);
      for (Pair c : pairs) c.controller.holdFixtureMovement(true);
      if (!teleport(viewer, spot.x() + .5f, spot.y() + .5f, now)) {
        heartbeat();
        publishConfig();
        return false;
      }
    }
    for (Pair c : pairs) c.controller.holdFixtureMovement(false);
    if (definition.scenario() == HOUSE_BLOCKED && !houseUnblocked) {
      require(!house.outside(pairs.getFirst().actor), "barricaded_house_exit_crossed");
      if (now - activeAt >= 7_000_000_000L) {
        house.blockExits(false);
        pairs.forEach(c -> c.controller.geometryChanged());
        houseUnblocked = true;
        announce(
            "Blocked-exit check complete; removing the fixture barricades so the same goal can"
                + " resume.");
      }
    }
    boolean complete = true;
    for (Pair c : pairs) {
      require(c.actor.isAlive(), "house_actor_dead");
      long begin = System.nanoTime();
      c.controller.tick(now, true);
      controllerWork.add(System.nanoTime() - begin);
      require(!c.controller.unresolved(), "house_controller_unresolved");
      c.visitedOutside |= house.outside(c.actor);
      var goal = (KahluaTable) c.controller.logical().rawget("goalPlan");
      boolean done = "complete".equals(goal.rawget("status"));
      complete &= done;
      if (done)
        require(
            c.visitedOutside
                && c.collection.transfers == 1
                && c.actor.getSquare().getBuilding()
                    == NativeHouseScene.square(house.homes.get(c.slot)).getBuilding(),
            "house_round_trip_unconfirmed");
    }
    house.observe();
    if (complete) {
      require(house.observedOpenings > 0, "house_door_not_used");
      scenarioOutcome = "PASSED";
      holdAt = now;
      stage("HOLD");
      announce(
          "House routine complete: doors used, one item collected per civilian, everyone home."
              + " Holding before cleanup.");
    }
    heartbeat();
    publishConfig();
    return false;
  }

  private boolean clientActorAbsent(Pair c) {
    return clientActorFlag(c, "actor_present", false);
  }

  private boolean clientActorVisible(Pair c) {
    return clientActorFlag(c, "actor_visible", true);
  }

  private boolean clientActorFlag(Pair c, String key, boolean expected) {
    if (!clientFresh()) return false;
    for (var p : viewers) {
      var r = viewerReport(p);
      if (!stage.equals(r.rawget("stage"))
          || !(r.rawget("pairs") instanceof KahluaTable rows)
          || !(rows.rawget((double) c.slot + 1) instanceof KahluaTable row)
          || !Double.valueOf(c.token.generation()).equals(row.rawget("generation"))
          || !Boolean.valueOf(expected).equals(row.rawget(key))) return false;
    }
    return true;
  }

  private boolean noConnections() {
    return GameServer.udpEngine != null
        && GameServer.udpEngine.connections.isEmpty()
        && GameServer.Players.isEmpty();
  }

  private boolean clearViewers(long now) {
    IsoPlayer p = observer();
    if (p != null) {
      protect();
      // A frozen observer cannot acknowledge relocation. Retain all bodies in place.
      if (!clientFresh()) {
        clearAt = 0;
        return false;
      }
      if (p.getSquare() == null || !teleport(p, PARK_X, PARK_Y, now)) {
        clearAt = 0;
        return false;
      }
    } else if (!noConnections()) {
      clearAt = 0;
      return false;
    }
    // Every configured connection must remain identifiable; unknown viewers retain ownership.
    if (!EncounterCleanupGate.clearance(
        GameServer.udpEngine.connections.size(),
        GameServer.Players.size(),
        rosterPresent(),
        true,
        viewingSpots)) {
      clearAt = 0;
      return false;
    }
    for (Pair c : pairs)
      for (IsoPlayer viewer : GameServer.Players)
        if (viewer.getSquare() == null
            || c.actor != null
                && Math.hypot(viewer.getX() - c.actor.getX(), viewer.getY() - c.actor.getY()) < 72
            || c.hunter != null
                && Math.hypot(viewer.getX() - c.hunter.getX(), viewer.getY() - c.hunter.getY())
                    < 72) {
          clearAt = 0;
          return false;
        }
    if (clearAt == 0) clearAt = now;
    return now - clearAt >= 2_000_000_000L;
  }

  private void startMotion(Pair c) {
    long revision = c.motionKey == null ? 1 : c.motionKey.actionRevision() + 1;
    c.motionKey = new CivilianNavigation.Key(c.token, revision, 1);
    require(pool.acceptIntent(c.token, revision), "motion_revision");
    int from =
        switch (c.motionLeg) {
          case 0 -> 4;
          case 1 -> 8;
          case 2 -> 16;
          default -> 15;
        };
    int to = c.motionLeg == 0 ? 8 : 12;
    var port = new NativeCivilianTraversal(c.token, c.actor, actors);
    port.speed(c.motionLeg == 0 ? 1.45 : 2.6);
    c.locomotion = new CivilianTraversal(port);
    c.locomotion.start(motionRoute(c, revision, from, to));
  }

  private CivilianNavigation.Result motionRoute(Pair c, long revision, int from, int to) {
    var steps = new ArrayList<CivilianNavigation.Step>();
    int direction = from <= to ? 1 : -1;
    for (int i = from; ; i += direction) {
      steps.add(
          new CivilianNavigation.Step(
              new CivilianNavigation.Tile(X, Y + i, 0), CivilianNavigation.Action.WALK));
      if (i == to) break;
    }
    return new CivilianNavigation.Result(
        new CivilianNavigation.Key(c.token, revision, 1),
        CivilianNavigation.Status.FOUND,
        steps,
        0,
        0);
  }

  private void heartbeat() {
    if (actors != null)
      for (Pair c : pairs)
        if (c.actor != null && !c.retiring && !c.parked && !c.actor.isDead())
          actors.replicate(c.actor, 0, 0, false);
  }

  private KahluaTable viewerReport(IsoPlayer p) {
    if (!(LuaManager.env.rawget("AKREncounterReports") instanceof KahluaTable reports)) return null;
    return reports.rawget(p.getUsername()) instanceof KahluaTable r ? r : null;
  }

  private boolean reportFresh(IsoPlayer p, KahluaTable r) {
    return r != null
        && r.rawget("player") == p
        && epoch.equals(r.rawget("epoch"))
        && event.id().equals(r.rawget("event"))
        && r.rawget("received_ms") instanceof Number n
        && System.currentTimeMillis() - n.longValue() >= 0
        && System.currentTimeMillis() - n.longValue() <= 2500;
  }

  private boolean clientFresh() {
    if (!rosterPresent()) return false;
    for (var p : viewers) if (!reportFresh(p, viewerReport(p))) return false;
    return true;
  }

  private void checkReplica(Pair c, long now) {
    for (var viewer : viewers) {
      var report = viewerReport(viewer);
      if (report == null
          || !(report.rawget("pairs") instanceof KahluaTable rows)
          || !(rows.rawget((double) c.slot + 1) instanceof KahluaTable row)) return;
      boolean fresh =
          report.rawget("received_ms") instanceof Number received
              && System.currentTimeMillis() - received.longValue() < 500
              && Boolean.TRUE.equals(row.rawget("actor_present"));
      double gap =
          row.rawget("actor_x") instanceof Number x && row.rawget("actor_y") instanceof Number y
              ? Math.hypot(c.actor.getX() - x.doubleValue(), c.actor.getY() - y.doubleValue())
              : 0;
      if (fresh) c.rawReplicaPeak = Math.max(c.rawReplicaPeak, gap);
      // The actor may remain allocated after relevance ends; that is not visual drift.
      var sent = actors.replicaMovementStatus(c.actor, GameServer.getConnectionFromPlayer(viewer));
      c.replicaRelevant = sent.relevant();
      c.replicaPacketAgeMs = sent.ageNanos() == Long.MAX_VALUE ? -1 : sent.ageNanos() / 1e6;
      fresh &=
          Boolean.TRUE.equals(row.rawget("actor_visible"))
              && sent.relevant()
              && sent.ageNanos() <= 500_000_000L;
      c.replicaComparable = fresh;
      boolean diverged =
          c.viewerDrift
              .computeIfAbsent(
                  viewer, v -> v == viewers.getFirst() ? c.drift : new ReplicaDriftGate())
              .sample(now, fresh, gap);
      if (streetCase()) {
        String warning =
            streetReplicaDrift.sample(
                viewers.indexOf(viewer), c.slot, viewer.getUsername(), diverged, gap, now);
        if (warning != null) announce("CLIENT REPLICA DRIFT WARNING: " + warning);
        if (streetReplicaDrift.warned()) scenarioOutcome = streetReplicaDrift.outcome();
      } else {
        require(
            !diverged,
            "client_replica_divergence:"
                + viewer.getUsername()
                + ":"
                + c.slot
                + ":"
                + String.format(Locale.ROOT, "%.2f", gap));
      }
    }
  }

  private boolean clientExitClear(Pair c) {
    if (!clientFresh()) return false;
    for (var p : viewers) {
      var report = viewerReport(p);
      if (!(report.rawget("pairs") instanceof KahluaTable rows)
          || !(rows.rawget((double) c.slot + 1) instanceof KahluaTable row)) return false;
      if (!Boolean.TRUE.equals(row.rawget("exit_clear"))) return false;
    }
    return true;
  }

  private boolean clientReady(boolean absent) {
    if (!clientFresh()) return false;
    for (var viewer : viewers) {
      var r = viewerReport(viewer);
      if (absent && !stage.equals(r.rawget("stage"))) return false;
      if (!(r.rawget("pairs") instanceof KahluaTable list)) return false;
      for (int i = 0; i < pairs.size(); i++) {
        if (!(list.rawget((double) i + 1) instanceof KahluaTable row)) return false;
        if (absent) {
          if (!Boolean.FALSE.equals(row.rawget("actor_present"))
              || !Boolean.FALSE.equals(row.rawget("hunter_present"))) return false;
          if (pairs.get(i).death != null
              && pairs.get(i).death.corpse != null
              && (!Boolean.FALSE.equals(row.rawget("corpse_present"))
                  || !Boolean.FALSE.equals(row.rawget("reanimated_present")))) return false;
        } else if (!streetCase()
            && (!Boolean.TRUE.equals(row.rawget("actor_visible"))
                || !actorOnly() && !Boolean.TRUE.equals(row.rawget("hunter_visible"))))
          return false;
      }
    }
    return true;
  }

  private void publishConfig() {
    if (event == null) return;
    var config = LuaManager.platform.newTable();
    config.rawset("epoch", epoch);
    config.rawset("event", event.id());
    config.rawset("stage", stage);
    config.rawset("count", (double) definition.actors());
    config.rawset("zombie_count", (double) (actorOnly() ? 0 : definition.actors()));
    config.rawset("actor_only", actorOnly());
    config.rawset("street", streetCase());
    config.rawset("viewing_spots", (double) viewingSpots);
    var roster = LuaManager.platform.newTable();
    for (int i = 0; i < viewers.size(); i++)
      roster.rawset(viewers.get(i).getUsername(), (double) i + 1);
    config.rawset("viewers", roster);
    var list = LuaManager.platform.newTable();
    for (int i = 0; i < pairs.size(); i++) {
      Pair c = pairs.get(i);
      if (c.token == null || !actorOnly() && c.hunter == null) continue;
      var row = LuaManager.platform.newTable();
      row.rawset("actor", (double) c.token.slot());
      row.rawset("generation", (double) c.token.generation());
      row.rawset("hunter", (double) c.hunterId);
      if (furnitureRestCase() && c.restSeat != null && c.restSeat.object().getSquare() != null) {
        var targetSquare = c.restSeat.object().getSquare();
        row.rawset("furniture_rest_target", c.restSeat.id());
        row.rawset("furniture_rest_target_x", (double) targetSquare.x);
        row.rawset("furniture_rest_target_y", (double) targetSquare.y);
        row.rawset("furniture_rest_target_z", (double) targetSquare.z);
        row.rawset("furniture_rest_target_index", (double) c.restSeat.object().getObjectIndex());
        row.rawset("furniture_rest_target_sprite", c.restSeat.sprite());
      }
      if (c.death != null && c.death.corpse != null) {
        row.rawset("corpse", c.death.corpseId);
        row.rawset("corpse_x", (double) c.death.corpse.getX());
        row.rawset("corpse_y", (double) c.death.corpse.getY());
        var z = c.death.zombie();
        if (z != null && z.getOnlineID() >= 0) c.aftermathId = z.getOnlineID();
        row.rawset("reanimated", (double) c.aftermathId);
      }
      if (c.exitRemoved > 0) {
        row.rawset("exit_x", (double) (X + c.slot * 5 + 1));
        row.rawset("exit_y", (double) Y);
      }
      row.rawset(
          "active",
          !actorOnly()
              && stage.equals("RUNNING")
              && !c.escaped
              && definition.scenario() != LOCOMOTION);
      list.rawset((double) i + 1, row);
    }
    config.rawset("pairs", list);
    LuaManager.env.rawset("AKREncounterWatch", config);
  }

  public boolean cleanup() {
    GameHooks.ownThread();
    long cleanupStartedAt = System.nanoTime();
    long now = System.nanoTime();
    interest();
    try {
      if (!cleanupStarted) {
        cleanupStarted = true;
        stage("CLEANING");
        if (stride != null) stride.cancel();
        announce("Moving you away for cleanup. The next case waits for verified removal.");
      }
      var allowance = new CleanupSlice(2, 1_000_000L);
      for (Pair c : pairs) {
        if (!cleanupDisposal.completed(c.slot)) {
          if (!allowance.claim(c.token == null ? c.slot : c.token.slot())) return false;
          cleanupDisposal.dispose(
              c.slot,
              () -> {
                if (c.reuseWalk != null) c.reuseWalk.cancel();
                if (c.locomotion != null) c.locomotion.cancel();
                if (c.controller != null) c.controller.dispose();
                if (c.replacementController != null) c.replacementController.dispose();
              });
        }
      }
      if (pool == null || pairs.isEmpty() && resources.isEmpty()) {
        cleanupVerified = resources.isEmpty() && (pool == null || pool.occupied() == 0);
        return cleanupVerified;
      }
      long relocationStarted = System.nanoTime();
      boolean viewersClear = clearViewers(now);
      cleanupRelocationWork.add(System.nanoTime() - relocationStarted);
      if (!viewersClear) {
        heartbeat();
        return false;
      }
      long poolStarted = System.nanoTime();
      pool.tick(++tick, now, allowance::claim);
      cleanupPoolWork.add(System.nanoTime() - poolStarted);
      for (Pair c : pairs) {
        if (c.actor == null && c.token != null) c.actor = pool.body(c.token);
        if (c.actor != null && c.actor.isDead()) {
          if (c.death == null) return false;
          c.controller.died();
          c.death.tick(true);
          if (!c.death.failure.isEmpty() || !c.death.released) return false;
          c.parked = true;
          release(c.actorResource);
        }
        if (c.hunter != null && c.hunter.isDead())
          return false; // Unproven hunter corpse remains owned.
        if (c.death != null && c.death.corpse != null && !c.aftermathRemoved) {
          var z = c.death.zombie();
          if (!c.aftermathDeleting) {
            c.death.verifyTransfer();
            c.aftermathDeleting = true;
            if (z == null) {
              c.aftermathSquare = c.death.corpse.getSquare();
              if (c.aftermathSquare == null) return false;
              INetworkPacket.sendToAll(PacketTypes.PacketType.RemoveCorpseFromMap, c.death.corpse);
              c.aftermathSquare.removeCorpse(c.death.corpse, true);
            } else {
              c.aftermathSquare = z.getSquare();
              c.aftermathId = z.getOnlineID();
              NetworkZombiePacker.getInstance().deleteZombie(z);
              z.removeFromWorld();
              z.removeFromSquare();
              NetworkZombiePacker.getInstance().setExtraUpdate();
            }
            return false;
          }
          var cell = IsoWorld.instance.currentCell;
          if (z != null
              && (z.getSquare() != null
                  || ServerMap.instance.zombieMap.get(c.aftermathId) == z
                  || cell.getZombieList().contains(z)
                  || cell.getObjectList().contains(z)
                  || cell.getAddList().contains(z)
                  || cell.getRemoveList().contains(z)
                  || c.aftermathSquare != null && c.aftermathSquare.getMovingObjects().contains(z)))
            return false;
          // Stock removal retains the square reference; membership, not that pointer, proves
          // attachment.
          var corpse = c.death.corpse;
          var corpseSquare = corpse.getSquare();
          if (corpse.getStaticMovingObjectIndex() >= 0
              || corpseSquare != null && corpseSquare.getStaticMovingObjects().contains(corpse)
              || cell.getObjectList().contains(corpse)
              || cell.getAddList().contains(corpse)
              || cell.getRemoveList().contains(corpse)) return false;
          NativeResidentLifecycle.forget(c.death.corpse);
          c.aftermathRemoved = true;
        }
        release(c.aftermathResource);
        if (c.parked) release(c.actorResource);
      }
      for (Pair c : pairs)
        if (!c.hunterRemoved) {
          if (c.hunter == null) {
            if (c.hunterResource != null) return false;
            c.hunterRemoved = true;
            continue;
          }
          c.hunterSquare = c.hunter.getSquare();
          c.hunter.setTarget(null);
          c.hunter.setUseless(true);
          OffscreenZombieLease.release(c.hunter);
          NetworkZombiePacker.getInstance().deleteZombie(c.hunter);
          c.hunter.removeFromWorld();
          c.hunter.removeFromSquare();
          NetworkZombiePacker.getInstance().setExtraUpdate();
          c.hunterRemoved = true;
          return false;
        }
      for (Pair c : pairs)
        if (c.hunter != null) {
          var cell = IsoWorld.instance.currentCell;
          if (c.hunter.getSquare() != null
              || c.hunter.getOnlineID() >= 0
              || ServerMap.instance.zombieMap.get(c.hunterId) == c.hunter
              || cell.getZombieList().contains(c.hunter)
              || cell.getObjectList().contains(c.hunter)
              || cell.getAddList().contains(c.hunter)
              || cell.getRemoveList().contains(c.hunter)
              || c.hunterSquare != null && c.hunterSquare.getMovingObjects().contains(c.hunter))
            return false;
          release(c.hunterResource);
        }
      if (street != null && !streetRestored) {
        street.cleanup(pairs.getFirst().actor);
        streetRestored = true;
      }
      if (house != null && !houseRestored) {
        require(!pairs.isEmpty() && pairs.getFirst().actor != null, "house_cleanup_actor_missing");
        house.cleanup(pairs.getFirst().actor);
        houseRestored = true;
      }
      for (int i = 0; i < doors.size(); i++)
        if (doorSquares.get(i).getObjects().contains(doors.get(i))
            || doorSquares.get(i).getSpecialObjects().contains(doors.get(i))) {
          doorSquares.get(i).transmitRemoveItemFromSquare(doors.get(i));
          return false;
        }
      release(new EventResources.Resource(EventResources.Kind.TERRAIN, event.id() + ".geometry"));
      for (Pair c : pairs)
        if (!c.retiring && !c.parked) {
          require(cleanupDisposal.completed(c.slot), "controller_disposal_unconfirmed");
          if (c.token == null || !allowance.claim(c.token.slot())) continue;
          if (c.token == null) {
            return false;
          }
          if (c.actor == null) {
            if (!pool.retire(c.token)) return false;
            c.parked = true;
            release(c.actorResource);
            continue;
          }
          if (!pool.retire(c.token)) return false;
          c.retiring = true;
        }
      while (pool.peekRetired() != null) {
        var receipt = pool.peekRetired();
        if (!allowance.claim(receipt.token().slot())) break;
        Pair c =
            pairs.stream().filter(a -> receipt.token().equals(a.token)).findFirst().orElseThrow();
        if (snapshotWriter == null) snapshotWriter = new CleanupSnapshotWriter();
        var ticket =
            snapshotWriter.submit(
                directory
                    .resolve("encounters")
                    .resolve(event.id())
                    .resolve("resident-" + c.slot + ".bin"),
                receipt.snapshot());
        if (ticket == null) break;
        cleanupSnapshots.put(c.slot, new PendingSnapshot(pool.pollRetired(), ticket));
      }
      for (var iterator = cleanupSnapshots.entrySet().iterator(); iterator.hasNext(); ) {
        var pending = iterator.next().getValue();
        var receipt = pending.receipt();
        if (!pending.ticket().done() || !allowance.claim(receipt.token().slot())) continue;
        pending.ticket().verify(); // Failed persistence keeps the receipt and body owned.
        Pair c =
            pairs.stream().filter(a -> receipt.token().equals(a.token)).findFirst().orElseThrow();
        long parkStarted = System.nanoTime();
        actors.park(receipt.token(), c.actor, receipt.snapshot());
        cleanupParkWork.add(System.nanoTime() - parkStarted);
        c.parked = true;
        release(c.actorResource);
        iterator.remove();
      }
      if (pool.occupied() != 0
          || !cleanupSnapshots.isEmpty()
          || !pairs.stream().allMatch(c -> c.parked)
          || !EncounterCleanupGate.absent(
              GameServer.udpEngine.connections.size(),
              GameServer.Players.size(),
              clientReady(true),
              viewingSpots)) return false;
      require(
          actors.constructed == capacity && actors.parkedCount() == capacity && resources.isEmpty(),
          "pool_cleanup_baseline");
      cleanupVerified = true;
      stage("COMPLETE");
      announce("CASE COMPLETE: cleanup verified; all initialized bodies are parked for reuse.");
      return true;
    } catch (Exception e) {
      String why = e.getClass().getSimpleName() + ":" + e.getMessage();
      if (!why.equals(lastCleanupError)) {
        lastCleanupError = why;
        System.err.println("[CivilianEncounter] Cleanup retained resources: " + why);
      }
      return false;
    } finally {
      cleanupWork.add(System.nanoTime() - cleanupStartedAt);
      publishConfig();
    }
  }

  public List<ActorSample> samples() {
    var list = new ArrayList<ActorSample>();
    for (Pair c : pairs)
      if (c.actor != null && c.token != null)
        list.add(
            ActorSample.newBuilder()
                .setId(c.token.resident())
                .setOnlineId(c.token.slot())
                .setPosition(
                    Point.newBuilder()
                        .setX(c.actor.getX())
                        .setY(c.actor.getY())
                        .setZ((int) c.actor.getZ()))
                .setAction(c.controller == null ? stage : c.controller.state())
                .setServerOwned(true)
                .setPathAgeMs(c.controller == null ? 0 : c.controller.pathAgeMs(System.nanoTime()))
                .setDistanceMoved(c.controller == null ? 0 : c.controller.travelled)
                .build());
    return list;
  }

  public EncounterProgress encounter() {
    var result =
        EncounterProgress.newBuilder()
            .setViewingSpots(viewingSpots)
            .setStage(stage)
            .setCleanupVerified(cleanupVerified)
            .setScenarioOutcome(scenarioOutcome)
            .setCleanupOutcome(
                cleanupVerified
                    ? "VERIFIED"
                    : cleanupStarted ? "PENDING_OR_RETAINED" : "NOT_STARTED")
            .setSameActorReused(sameActorReused)
            .setControllerP95Ms(controllerWork.percentile(.95))
            .setControllerP99Ms(controllerWork.percentile(.99));
    if (streetCase() && street != null) {
      result
          .setStreetTickP95Ms(streetTickWork.percentile(.95))
          .setStreetTickP99Ms(streetTickWork.percentile(.99))
          .setFrontageHouses(street.houses.size())
          .setCompletedOutings(pairs.stream().mapToInt(c -> c.streetCycles).sum())
          .setStreetElapsedSeconds(
              activeAt == 0
                  ? 0
                  : (int) Math.max(0, (System.nanoTime() - activeAt) / 1_000_000_000L - 30));
      for (var c : pairs)
        if (c.controller != null) {
          if ("RUN".equals(c.controller.gait()))
            result.setRunningResidents(result.getRunningResidents() + 1);
          else if ("WALK".equals(c.controller.gait()))
            result.setWalkingResidents(result.getWalkingResidents() + 1);
          else result.setWaitingResidents(result.getWaitingResidents() + 1);
        }
    }
    for (int seat = 0; seat < viewers.size(); seat++) {
      var viewer = viewers.get(seat);
      var report = viewerReport(viewer);
      var sample =
          EncounterViewer.newBuilder()
              .setUsername(viewer.getUsername())
              .setSeat(seat + 1)
              .setFresh(reportFresh(viewer, report));
      if (report != null && report.rawget("received_ms") instanceof Number at)
        sample.setAgeMs(Math.max(0, System.currentTimeMillis() - at.longValue()));
      double peak = 0;
      for (Pair c : pairs) {
        if (c.token == null) continue;
        var drift = c.viewerDrift.get(viewer);
        if (drift != null) peak = Math.max(peak, drift.peak());
        if (report == null
            || !(report.rawget("pairs") instanceof KahluaTable rows)
            || !(rows.rawget((double) c.slot + 1) instanceof KahluaTable row)) continue;
        if (row.rawget("actor_x") instanceof Number x && row.rawget("actor_y") instanceof Number y)
          sample.addActors(
              ActorSample.newBuilder()
                  .setOnlineId(c.token.slot())
                  .setPosition(Point.newBuilder().setX(x.doubleValue()).setY(y.doubleValue()))
                  .setAction(Objects.toString(row.rawget("actor_state"), "")));
      }
      result.addViewers(sample.setReplicaPeakGap(peak));
    }
    if (lifecycle() && !pairs.isEmpty() && pairs.getFirst().death != null) {
      var d = pairs.getFirst().death;
      result
          .setCorpseId(d.corpseId)
          .setReanimatedId(pairs.getFirst().aftermathId)
          .setTerminalDurable(d.durable)
          .setLifecycleFailure(d.failure)
          .setInventoryDigest(Objects.toString(d.fingerprint, ""));
    }
    if (furnitureRestCase() && !pairs.isEmpty()) {
      var c = pairs.getFirst();
      var status = c.controller == null ? null : c.controller.nativeRestStatus();
      result
          .setFurnitureRestTarget(c.restSeat == null ? "" : c.restSeat.id())
          .setFurnitureRestState(status == null ? "not_started" : status.state())
          .setFurnitureRestPhase(status == null ? "approach" : status.phase())
          .setFurnitureRestStopReason(status == null ? "" : status.reason())
          .setFurnitureRestSeated(c.restSeated)
          .setFurnitureRestExitConfirmed(c.restExitConfirmed)
          .setFurnitureRestHomeReached(c.restHomeReached)
          .setFurnitureRestInitialEndurance(c.restInitialEndurance)
          .setFurnitureRestSeatedEndurance(c.restSeatEndurance)
          .setFurnitureRestPeakEndurance(c.restPeakEndurance)
          .setFurnitureRestPresentationQualified(restPresentationQualified(c))
          .setFurnitureRestClientExitConfirmed(restClientExitConfirmed(c))
          .setFurnitureRestSeatedSeconds(
              c.restSeatedAt == 0
                  ? 0
                  : (int) Math.max(0, (c.restLastSeatedAt - c.restSeatedAt) / 1_000_000_000L));
    }
    if (actors != null)
      result
          .setConstructed(actors.constructed)
          .setReused(actors.reused)
          .setParked(actors.parkedCount())
          .setWarmupMaxMs(actors.coldTiming.max / 1e6);
    for (Pair c : pairs)
      if (c.token != null) {
        var row =
            EncounterPair.newBuilder()
                .setActor(c.token.slot())
                .setGeneration(c.token.generation())
                .setHunter(c.hunterId)
                .setReplicaPeakGap(c.drift.peak())
                .setRawReplicaPeakGap(c.rawReplicaPeak)
                .setReplicaComparable(c.replicaComparable)
                .setReplicaRelevant(c.replicaRelevant)
                .setReplicaPacketAgeMs(c.replicaPacketAgeMs)
                .setState(c.controller == null ? stage : c.controller.state())
                .setHunterTravelled(c.hunterTravel)
                .setEscaped(c.escaped)
                .setOwned(c.owner != null)
                .setOwnerChanges(c.ownerChanges)
                .setHealth(c.actor == null ? 0 : c.actor.getBodyDamage().getHealth());
        if (c.controller != null)
          row.setTravelled(c.controller.travelled)
              .setContacts(c.controller.combat.contacts)
              .setInjuryAttempts(c.controller.injuries.attempts)
              .setInjuries(c.controller.injuries.damagingHits)
              .setPathRequests(c.controller.pathRequests)
              .setGait(c.controller.gait())
              .setNativeState(c.controller.nativeState())
              .setHitReaction(Objects.toString(c.controller.injuries.reaction(), ""))
              .setInterruptReason(c.controller.interruptReason())
              .addAllTransitions(c.controller.wireTrace())
              .setPauses(c.controller.pauses)
              .setResumes(c.controller.resumes)
              .setRouteReplacements(c.controller.routeReplacements)
              .setCommandedSpeed(c.controller.speed())
              .setGoal(c.controller.goal())
              .setPlanSource(c.controller.planSource())
              .setPerceptionDiagnostic(c.controller.perceptionDiagnostic())
              .setBufferedEdges(c.controller.bufferedSteps())
              .setRouteRevision(c.controller.routeRevision());
        if (c.controller != null)
          row.setNavigationDiagnostic(c.controller.routineNavigationSummary())
              .setBlockingReason(c.controller.interruptReason())
              .setPrefetchHits(c.controller.preparationHits)
              .setPrefetchDiscards(c.controller.preparationDiscards);
        if (furnitureRestCase() && c.restSeat != null && c.restSeat.object().getSquare() != null) {
          var targetSquare = c.restSeat.object().getSquare();
          var gate = viewers.isEmpty() ? null : c.restPresentation.get(viewers.getFirst());
          row.setFurnitureRestTarget(c.restSeat.id())
              .setFurnitureRestTargetX(targetSquare.x)
              .setFurnitureRestTargetY(targetSquare.y)
              .setFurnitureRestTargetZ(targetSquare.z)
              .setFurnitureRestTargetIndex(c.restSeat.object().getObjectIndex())
              .setFurnitureRestTargetSprite(c.restSeat.sprite())
              .setFurnitureRestClientSeated(gate != null && gate.presentationQualified())
              .setFurnitureRestClientAnimationStarted(
                  gate != null && gate.animationStartedObserved())
              .setFurnitureRestClientSeatedReports(gate == null ? 0 : gate.seatReports())
              .setFurnitureRestClientSeatedSpanMs(gate == null ? 0 : gate.seatSpanMs())
              .setFurnitureRestClientExitConfirmed(restClientExitConfirmed(c))
              .setFurnitureRestClientExitReports(gate == null ? 0 : gate.exitReports());
        }
        if (c.actor != null)
          row.setServerWalkModifier(c.actor.getVariableFloat("WalkSpeed", 0))
              .setPacketVariables(actors.packetVariables(c.actor));
        if (clientFresh()
            && LuaManager.env.rawget("AKREncounterReport") instanceof KahluaTable report
            && report.rawget("pairs") instanceof KahluaTable list
            && list.rawget((double) pairs.indexOf(c) + 1) instanceof KahluaTable client) {
          row.setClientObservationFresh(true)
              .setClientRunning(Boolean.TRUE.equals(client.rawget("actor_running")))
              .setClientLocked(Boolean.TRUE.equals(client.rawget("actor_locked")))
              .setClientState(Objects.toString(client.rawget("actor_state"), ""))
              .setClientVisibility(
                  Objects.toString(client.rawget("actor_visibility"), "unavailable"))
              .setClientAction(Objects.toString(client.rawget("actor_action"), ""))
              .setClientRestObservationValid(
                  Boolean.TRUE.equals(client.rawget("client_rest_observation_valid")))
              .setClientIsSittingOnFurniture(
                  Boolean.TRUE.equals(client.rawget("client_is_sitting_on_furniture")))
              .setClientSitOnFurnitureStarted(
                  Boolean.TRUE.equals(client.rawget("client_sit_on_furniture_started")))
              .setClientSitObjectPresent(
                  Boolean.TRUE.equals(client.rawget("client_sit_object_present")))
              .setClientSitObjectSprite(
                  Objects.toString(client.rawget("client_sit_object_sprite"), ""))
              .setClientReaction(Objects.toString(client.rawget("actor_reaction"), ""))
              .setClientHunterDiagnostic(Objects.toString(client.rawget("hunter_diagnostic"), ""));
          if (client.rawget("actor_walk_speed") instanceof Number n)
            row.setClientWalkModifier(n.doubleValue());
          if (client.rawget("actor_run_speed") instanceof Number n)
            row.setClientRunModifier(n.doubleValue());
          if (client.rawget("actor_x") instanceof Number n) row.setClientX(n.doubleValue());
          if (client.rawget("actor_y") instanceof Number n) row.setClientY(n.doubleValue());
          if (report.rawget("sample_ms") instanceof Number n) row.setClientSampleMs(n.longValue());
          if (client.rawget("client_sit_object_x") instanceof Number n)
            row.setClientSitObjectX((int) n.doubleValue());
          if (client.rawget("client_sit_object_y") instanceof Number n)
            row.setClientSitObjectY((int) n.doubleValue());
          if (client.rawget("client_sit_object_z") instanceof Number n)
            row.setClientSitObjectZ((int) n.doubleValue());
          if (client.rawget("client_sit_object_index") instanceof Number n)
            row.setClientSitObjectIndex((int) n.doubleValue());
        }
        result.addPairs(row);
      }
    for (Pair c : pairs)
      if (c.controller != null) {
        var timings =
            Map.of(
                "perception",
                c.controller.perceptionWork,
                "navigation",
                c.controller.navigationWork,
                "combat",
                c.controller.combatWork,
                "injury",
                c.controller.injuryWork,
                "decision",
                c.controller.decisionWork);
        for (var entry : timings.entrySet())
          result.addTimings(
              EncounterTiming.newBuilder()
                  .setComponent("actor" + c.slot + "." + entry.getKey())
                  .setP95Ms(entry.getValue().percentile(.95))
                  .setP99Ms(entry.getValue().percentile(.99))
                  .setMaxMs(entry.getValue().max / 1e6));
      }
    if (actors != null)
      for (var entry :
          Map.of(
                  "materialization",
                  actors.materializeTiming,
                  "movement",
                  actors.moveTiming,
                  "replication",
                  actors.replicationTiming)
              .entrySet())
        result.addTimings(
            EncounterTiming.newBuilder()
                .setComponent(entry.getKey())
                .setP95Ms(entry.getValue().percentile(.95))
                .setP99Ms(entry.getValue().percentile(.99))
                .setMaxMs(entry.getValue().max / 1e6));
    for (var entry :
        Map.of(
                "cleanup.total",
                cleanupWork,
                "cleanup.retirement",
                cleanupPoolWork,
                "cleanup.relocation",
                cleanupRelocationWork,
                "cleanup.parking",
                cleanupParkWork)
            .entrySet())
      result.addTimings(
          EncounterTiming.newBuilder()
              .setComponent(entry.getKey())
              .setP95Ms(entry.getValue().percentile(.95))
              .setP99Ms(entry.getValue().percentile(.99))
              .setMaxMs(entry.getValue().max / 1e6));
    return result.build();
  }
}
