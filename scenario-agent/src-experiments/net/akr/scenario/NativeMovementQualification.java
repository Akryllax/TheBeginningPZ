package net.akr.scenario;

import static net.akr.scenario.npc.core.CivilianNavigation.Tile;

import java.util.*;
import net.akr.scenario.npc.core.CivilianPool;
import se.krka.kahlua.vm.KahluaTable;
import zombie.characters.IsoPlayer;
import zombie.iso.*;
import zombie.iso.SpriteDetails.IsoFlagType;
import zombie.iso.objects.IsoDoor;
import zombie.network.GameServer;
import zombie.network.ServerMap;
import zombie.pathfind.PolygonalMap2;

/**
 * Native loaded-map obstacle and opposing-door checks; unavailable fixtures never count as passes.
 */
final class NativeMovementQualification {
  private static final int X0 = NativeHouseScene.ORIGIN.x() - 24;
  private static final int Y0 = NativeHouseScene.ORIGIN.y() - 24;
  private static final int WIDTH = 49;
  private static final int HEIGHT = 49;
  private static final long TOTAL_TIMEOUT = 300_000_000_000L;
  private static final long CASE_TIMEOUT = 120_000_000_000L;

  private enum Phase {
    SURVEY,
    FIND_OBSTACLE,
    FIND_DOOR,
    PREWARM,
    STATIC_RESERVE,
    STATIC_WAIT,
    STATIC_MOVE,
    STATIC_RETIRE,
    DOOR_RESERVE,
    DOOR_WAIT,
    DOOR_MOVE,
    DOOR_RETIRE,
    CLEANUP,
    COMPLETE
  }

  private record Obstacle(IsoGridSquare square, IsoObject object, String sprite) {}

  private record Route(Tile from, Tile to, boolean horizontal, Obstacle obstacle) {}

  record Crossing(double x, double y) {}

  private record Doorway(
      IsoDoor door,
      Tile a,
      Tile b,
      Tile startA,
      Tile startB,
      boolean open,
      boolean locked,
      boolean keyed) {}

  private record Evidence(String name, String status, String reason, String detail) {}

  private final String epoch;
  private final List<Obstacle> obstacles = new ArrayList<>();
  private final List<IsoDoor> doors = new ArrayList<>();
  private final Set<IsoDoor> knownDoors = Collections.newSetFromMap(new IdentityHashMap<>());
  private final List<Evidence> evidence = new ArrayList<>();
  private final Map<CivilianPool.Token, IsoPlayer> tokenBodies = new HashMap<>();
  private final Set<CivilianPool.Token> reservedTokens = new HashSet<>();
  private final Set<CivilianPool.Token> retiring = new HashSet<>();
  private final IdentityHashMap<IsoPlayer, CivilianPool.Token> owners = new IdentityHashMap<>();
  private final Map<CivilianPool.Token, NativeResidentController> controllers = new HashMap<>();
  private final IdentityHashMap<IsoPlayer, Travel> travel = new IdentityHashMap<>();
  private final ProbeTiming work = new ProbeTiming();

  private Phase phase = Phase.SURVEY;
  private NativeCivilianActors actors;
  private CivilianPool<IsoPlayer> pool;
  private Route obstacleRoute;
  private Doorway doorway;
  private CivilianPool.Token staticToken, tokenA, tokenB;
  private IsoDoor changedDoor;
  private boolean doorChanged, setup, stopRequested, cleanupStarted, complete;
  private String activeCase = "";
  private int squareCursor, objectCursor, obstacleIndex, obstacleTrial, doorIndex, prewarmIndex;
  private long started, phaseAt, tick, nextLog, missingSquareAt, abortAt;
  private String failure = "";
  private int missingX, missingY;

  private static final class Travel {
    final Tile start, goal;
    double distance;
    float lastX, lastY, lastZ;
    double goalDistanceAtArrival = Double.NaN;
    long goalArrivalAt = -1;
    Crossing observedDoorCrossing;
    boolean routeDetours, plannedDoorCrossing, goalArrivalLatched;

    Travel(Tile start, Tile goal, IsoPlayer body) {
      this.start = start;
      this.goal = goal;
      lastX = body.getX();
      lastY = body.getY();
      lastZ = body.getZ();
    }
  }

  NativeMovementQualification(String epoch) {
    this.epoch = Objects.requireNonNull(epoch);
  }

  void setup() {
    if (setup) return;
    setup = true;
  }

  boolean tick(long now) throws Exception {
    return update(now);
  }

  boolean update(long now) throws Exception {
    setup();
    if (complete) return true;
    long began = System.nanoTime();
    try {
      if (started == 0) started = phaseAt = now;
      if (now >= nextLog) {
        System.out.println(
            "[NativeMovementQualification] "
                + summary()
                + " "
                + controllers.keySet().stream().map(this::controllerSummary).toList());
        nextLog = now + 5_000_000_000L;
      }
      if (now - started > TOTAL_TIMEOUT)
        throw new IllegalStateException("navigation_check_timeout:" + summary());
      if (stopRequested) return abort(now);
      if (pool != null) {
        pool.tick(++tick, now);
        drainRetired();
      }
      NativeHouseScene.keepLoaded();
      if (!GameServer.server || !GameServer.Players.isEmpty())
        throw new IllegalStateException("navigation_check_requires_zero_client_server");
      switch (phase) {
        case SURVEY -> survey();
        case FIND_OBSTACLE -> findObstacleRoute();
        case FIND_DOOR -> findDoorway();
        case PREWARM -> prewarm();
        case STATIC_RESERVE -> reserveStatic();
        case STATIC_WAIT -> waitForStaticActor(now);
        case STATIC_MOVE -> moveStatic(now);
        case STATIC_RETIRE -> retireStatic();
        case DOOR_RESERVE -> reserveDoorActors();
        case DOOR_WAIT -> waitForDoorActors(now);
        case DOOR_MOVE -> moveOpposingActors(now);
        case DOOR_RETIRE -> retireDoorActors();
        case CLEANUP -> cleanup(now);
        case COMPLETE -> complete = true;
      }
      return complete;
    } catch (RuntimeException error) {
      recordFailure(activeCase, error);
      throw error;
    } catch (Exception error) {
      recordFailure(activeCase, error);
      throw error;
    } finally {
      work.add(System.nanoTime() - began);
    }
  }

  void stop() {
    stopRequested = true;
  }

  boolean abort(long now) throws Exception {
    setup();
    if (complete) return true;
    if (!cleanupStarted) {
      cleanupStarted = true;
      abortAt = now;
      for (var controller : controllers.values()) controller.dispose();
      controllers.clear();
      restoreDoor();
    }
    if (pool == null) {
      complete = true;
      phase = Phase.COMPLETE;
      return true;
    }
    pool.tick(++tick, now);
    drainRetired();
    for (var token : new ArrayList<>(reservedTokens)) {
      if (retiring.contains(token)) continue;
      IsoPlayer body = tokenBodies.get(token);
      if (body == null) body = pool.body(token);
      if (body == null) continue; // A reserved slot may still be materializing.
      if (body.isDead())
        throw new IllegalStateException("navigation_abort_uncertain_actor:" + token);
      tokenBodies.put(token, body);
      owners.put(body, token);
      if (!pool.retire(token)) throw new IllegalStateException("navigation_abort_retire:" + token);
      retiring.add(token);
    }
    pool.tick(++tick, now);
    drainRetired();
    if (pool.occupied() != 0) {
      if (now - abortAt > 10_000_000_000L)
        throw new IllegalStateException("navigation_abort_cleanup_timeout_resources_retained");
      return false;
    }
    if (doorChanged) restoreDoor();
    if (actors.parkedCount() != actors.constructed)
      throw new IllegalStateException("navigation_abort_unreconciled_actors");
    actors.clearParked();
    if (actors.retainedBodies() != 0)
      throw new IllegalStateException("navigation_abort_retained_body");
    complete = true;
    phase = Phase.COMPLETE;
    return true;
  }

  boolean completed() {
    return complete;
  }

  boolean qualified() {
    return evidence.stream()
        .anyMatch(e -> e.name().equals("opposing_doorway") && e.status().equals("passed"));
  }

  NativeCivilianActors metricActors() {
    return actors;
  }

  int constructed() {
    return actors == null ? 0 : actors.constructed;
  }

  int reused() {
    return actors == null ? 0 : actors.reused;
  }

  int parked() {
    return actors == null ? 0 : actors.parkedCount();
  }

  int occupied() {
    return pool == null ? 0 : pool.occupied();
  }

  double workP95Ms() {
    return work.percentile(.95);
  }

  String failure() {
    return failure;
  }

  String summary() {
    return "phase="
        + phase
        + " selected="
        + (obstacleRoute == null
            ? "none"
            : obstacleRoute.obstacle().sprite()
                + ":"
                + obstacleRoute.from()
                + "->"
                + obstacleRoute.to())
        + " cases="
        + evidence
        + " constructed="
        + (actors == null ? 0 : actors.constructed)
        + " reused="
        + (actors == null ? 0 : actors.reused)
        + " parked="
        + (actors == null ? 0 : actors.parkedCount())
        + " occupied="
        + (pool == null ? 0 : pool.occupied())
        + " work_p95_ms="
        + work.percentile(.95)
        + " work_max_ms="
        + work.max / 1e6;
  }

  String casesJson() {
    var rows = new ArrayList<String>();
    for (var row : evidence)
      rows.add(
          "{\"name\":"
              + quote(row.name())
              + ",\"status\":"
              + quote(row.status())
              + ",\"reason\":"
              + quote(row.reason())
              + ",\"detail\":"
              + quote(row.detail())
              + "}");
    return "[" + String.join(",", rows) + "]";
  }

  private void survey() {
    if (squareCursor == WIDTH * HEIGHT) {
      phase = Phase.FIND_OBSTACLE;
      return;
    }
    int squares = 0, objects = 0;
    while (squareCursor < WIDTH * HEIGHT && squares < 48 && objects < 160) {
      int x = X0 + squareCursor % WIDTH, y = Y0 + squareCursor / WIDTH;
      IsoGridSquare square = ServerMap.instance.getGridSquare(x, y, 0);
      if (square == null) {
        if (missingSquareAt == 0) {
          missingSquareAt = System.nanoTime();
          missingX = x;
          missingY = y;
        }
        if (System.nanoTime() - missingSquareAt > 60_000_000_000L) {
          unavailable(
              "static_obstacle", "loaded_map_incomplete", "missing=" + missingX + "," + missingY);
          unavailable(
              "opposing_doorway", "loaded_map_incomplete", "missing=" + missingX + "," + missingY);
          phase = Phase.CLEANUP;
          return;
        }
        return;
      }
      missingSquareAt = 0;
      var list = square.getObjects();
      while (objectCursor < list.size() && objects < 160) {
        IsoObject object = list.get(objectCursor++);
        objects++;
        if (object instanceof IsoDoor door && knownDoors.add(door)) doors.add(door);
        if (hasNativeBlockingProps(object)
            && object.getSquare() == square
            && object.getObjectIndex() >= 0
            && object.getSprite() != null) {
          String name = Objects.toString(object.getSprite().getName(), "");
          if (stockObstacleSprite(name)) obstacles.add(new Obstacle(square, object, name));
        }
      }
      if (objectCursor < list.size()) return;
      objectCursor = 0;
      squareCursor++;
      squares++;
    }
    if (squareCursor == WIDTH * HEIGHT) phase = Phase.FIND_OBSTACLE;
  }

  private void findObstacleRoute() {
    if (obstacles.isEmpty()) {
      unavailable("static_obstacle", "no_loaded_stock_pole_lamp_or_bin", scanArea());
      phase = Phase.FIND_DOOR;
      return;
    }
    int budget = 8;
    while (obstacleIndex < obstacles.size() && budget-- > 0) {
      Obstacle obstacle = obstacles.get(obstacleIndex);
      Route candidate = obstacleTrial(obstacle, obstacleTrial++);
      if (candidate != null) {
        obstacleRoute = candidate;
        activeCase = "static_obstacle";
        phase = Phase.FIND_DOOR;
        return;
      }
      if (obstacleTrial == 6) {
        obstacleTrial = 0;
        obstacleIndex++;
      }
    }
    if (obstacleIndex >= obstacles.size()) {
      unavailable(
          "static_obstacle",
          "stock_collision_object_found_but_no_clear_ground_corridor",
          "objects=" + obstacles.size());
      phase = Phase.FIND_DOOR;
    }
  }

  private Route obstacleTrial(Obstacle obstacle, int trial) {
    IsoGridSquare objectSquare = obstacle.square();
    int distance = 3 + trial / 2;
    boolean horizontal = trial % 2 == 0;
    Tile from =
        horizontal
            ? new Tile(objectSquare.x - distance, objectSquare.y, 0)
            : new Tile(objectSquare.x, objectSquare.y - distance, 0);
    Tile to =
        horizontal
            ? new Tile(objectSquare.x + distance, objectSquare.y, 0)
            : new Tile(objectSquare.x, objectSquare.y + distance, 0);
    IsoGridSquare a = square(from), b = square(to);
    if (!freeGround(a) || !freeGround(b) || a.getBuilding() != b.getBuilding()) return null;
    if (NativeCivilianGeometry.solidOccupancy(objectSquare)
        || PolygonalMap2.instance.lineClearCollide(
            from.x() + .5f, from.y() + .5f, to.x() + .5f, to.y() + .5f, 0, null, false, true)) {
      Route route = new Route(from, to, horizontal, obstacle);
      if (hasClearDetour(route)) return route;
    }
    return null;
  }

  /** Admit a fixture only when a checked ground detour exists inside the fallback radius. */
  private boolean hasClearDetour(Route route) {
    for (int side : new int[] {-3, -2, 2, 3}) {
      Tile a = route.from(), b = route.to();
      Tile first =
          route.horizontal() ? new Tile(a.x(), a.y() + side, 0) : new Tile(a.x() + side, a.y(), 0);
      Tile second =
          route.horizontal() ? new Tile(b.x(), b.y() + side, 0) : new Tile(b.x() + side, b.y(), 0);
      if (clearGroundSegment(a, first)
          && clearGroundSegment(first, second)
          && clearGroundSegment(second, b)) return true;
    }
    return false;
  }

  private boolean clearGroundSegment(Tile a, Tile b) {
    int samples = (int) Math.ceil(a.distance(b) * 2);
    Tile previous = null;
    for (int i = 0; i <= samples; i++) {
      double f = samples == 0 ? 0 : (double) i / samples;
      var at =
          ServerMap.instance.getGridSquare(
              (int) Math.floor(a.x() + .5 + (b.x() - a.x()) * f),
              (int) Math.floor(a.y() + .5 + (b.y() - a.y()) * f),
              0);
      if (!freeGround(at) || NativeCivilianGeometry.solidOccupancy(at)) return false;
      Tile current = new Tile(at.x, at.y, at.z);
      if (previous != null && !previous.equals(current)) {
        var before = square(previous);
        // Fixture proof is WALK-only; avoid nullable-Actor door/window predicates.
        if (before.getDoorTo(at) != null || before.getWindowTo(at) != null) return false;
        var passage = NativeCivilianGeometry.classify(null, previous, current);
        if (!passage.permitted()
            || passage.action() != net.akr.scenario.npc.core.CivilianNavigation.Action.WALK)
          return false;
      }
      previous = current;
    }
    return !PolygonalMap2.instance.lineClearCollide(
        a.x() + .5f, a.y() + .5f, b.x() + .5f, b.y() + .5f, 0, null, false, true);
  }

  private void findDoorway() {
    if (doorway != null) {
      createPool();
      return;
    }
    if (doors.isEmpty() || doorIndex >= doors.size()) {
      if (doorway == null)
        unavailable("opposing_doorway", "no_loaded_usable_native_door", "doors=" + doors.size());
      createPool();
      return;
    }
    IsoDoor door = doors.get(doorIndex++);
    Doorway candidate = inspectDoor(door);
    if (candidate != null) doorway = candidate;
  }

  private Doorway inspectDoor(IsoDoor door) {
    IsoGridSquare square = door.getSquare();
    if (square == null
        || !square.getObjects().contains(door)
        || door.getObjectIndex() < 0
        || door.isBarricaded()) return null;
    Tile a = new Tile(square.x, square.y, square.z);
    Tile b =
        new Tile(
            square.x - (door.getNorth() ? 0 : 1), square.y - (door.getNorth() ? 1 : 0), square.z);
    if (a.z() != 0 || b.z() != 0 || a.distance(b) != 1) return null;
    IsoGridSquare sideA = square(a), sideB = square(b);
    if (sideA == null || sideB == null || sideA.getBuilding() == sideB.getBuilding()) return null;
    Tile startA = approach(a, sideA.getBuilding());
    Tile startB = approach(b, sideB.getBuilding());
    if (startA == null || startB == null || startA.equals(startB)) return null;
    return new Doorway(
        door, a, b, startA, startB, door.isOpen(), door.isLocked(), door.isLockedByKey());
  }

  private Tile approach(Tile threshold, zombie.iso.areas.IsoBuilding building) {
    var candidates = new ArrayList<Tile>();
    for (int radius = 1; radius <= 2; radius++)
      for (int dy = -radius; dy <= radius; dy++)
        for (int dx = -radius; dx <= radius; dx++) {
          if (Math.max(Math.abs(dx), Math.abs(dy)) != radius) continue;
          Tile tile = new Tile(threshold.x() + dx, threshold.y() + dy, threshold.z());
          IsoGridSquare square = square(tile);
          if (square == null
              || square.getBuilding() != building
              || !freeGround(square)
              || PolygonalMap2.instance.lineClearCollide(
                  tile.x() + .5f,
                  tile.y() + .5f,
                  threshold.x() + .5f,
                  threshold.y() + .5f,
                  0,
                  null,
                  false,
                  true)) continue;
          candidates.add(tile);
        }
    return candidates.stream()
        .min(
            Comparator.comparingDouble((Tile tile) -> tile.distance(threshold))
                .thenComparing(t -> t))
        .orElse(null);
  }

  private void createPool() {
    if (pool != null) return;
    if (obstacleRoute == null && doorway == null) {
      phase = Phase.CLEANUP;
      return;
    }
    Tile first = obstacleRoute == null ? doorway.startA() : obstacleRoute.from();
    Tile second = doorway == null ? first : doorway.startB();
    actors = new NativeCivilianActors(IsoWorld.getWorldVersion(), false, 2);
    pool = new CivilianPool<>(epoch + "-navigation", actors, 2);
    prewarmIndex = 0;
    initialSpawnA = first;
    initialSpawnB = second;
    phase = Phase.PREWARM;
  }

  private Tile initialSpawnA, initialSpawnB;

  private void prewarm() throws Exception {
    if (actors.parkedCount() < 2) {
      Tile at = prewarmIndex++ == 0 ? initialSpawnA : initialSpawnB;
      actors.prewarmOne(at.x(), at.y(), at.z());
      return;
    }
    if (actors.constructed != 2 || actors.parkedCount() != 2 || pool.occupied() != 0)
      throw new IllegalStateException("navigation_prewarm_identity");
    phase = obstacleRoute == null ? Phase.DOOR_RESERVE : Phase.STATIC_RESERVE;
  }

  private void reserveStatic() {
    activeCase = "static_obstacle";
    reserve("navigation-0", obstacleRoute.from(), 0);
    staticToken = latestToken;
    phaseAt = System.nanoTime();
    phase = Phase.STATIC_WAIT;
  }

  private CivilianPool.Token latestToken;

  private void reserve(String id, Tile start, int seed) {
    actors.profile(
        id,
        new NativeCivilianActors.Profile(
            id, "Generic01", seed % 2 != 0, start.x() + .5f, start.y() + .5f, start.z()));
    CivilianPool.Token token = pool.reserve(id, 1, true, null);
    if (token == null) throw new IllegalStateException("navigation_pool_reservation:" + id);
    reservedTokens.add(token);
    latestToken = token;
  }

  private void waitForStaticActor(long now) {
    IsoPlayer body = active(staticToken);
    if (body == null) {
      if (now - phaseAt > CASE_TIMEOUT)
        throw new IllegalStateException("static_actor_materialize_timeout");
      return;
    }
    tokenBodies.put(staticToken, body);
    owners.put(body, staticToken);
    if (Math.hypot(
            body.getX() - obstacleRoute.from().x() - .5,
            body.getY() - obstacleRoute.from().y() - .5)
        > .15) throw new IllegalStateException("static_actor_spawn_mismatch");
    NativeResidentController controller =
        new NativeResidentController(pool, actors, staticToken, obstacleRoute.from());
    controller.assignTravel(obstacleRoute.to(), "WALK");
    controller.useLocalPlan();
    controllers.put(staticToken, controller);
    travel.put(body, new Travel(obstacleRoute.from(), obstacleRoute.to(), body));
    phaseAt = now;
    phase = Phase.STATIC_MOVE;
  }

  private void moveStatic(long now) {
    if (now - phaseAt > CASE_TIMEOUT)
      throw new IllegalStateException(
          "static_obstacle_traversal_timeout:" + controllerSummary(staticToken));
    NativeResidentController controller = controllers.get(staticToken);
    IsoPlayer body = tokenBodies.get(staticToken);
    if (controller == null || body == null || body.isDead())
      throw new IllegalStateException("static_actor_ownership_lost");
    controller.tick(now, true);
    observe(controller, body, travel.get(body), null);
    if (controller.unresolved())
      throw new IllegalStateException(
          "static_controller_unresolved:" + controllerSummary(staticToken));
    if (!goalComplete(controller)) return;
    Travel movement = travel.get(body);
    double direct = obstacleRoute.from().distance(obstacleRoute.to());
    double remaining = distance(body, obstacleRoute.to());
    if (remaining > .18)
      throw new IllegalStateException(
          "static_goal_distance:" + remaining + ":" + controllerSummary(staticToken));
    if (!movement.routeDetours || movement.distance <= direct + .2)
      throw new IllegalStateException(
          "static_route_did_not_detour:"
              + movement.distance
              + ":"
              + direct
              + ":"
              + controllerSummary(staticToken));
    passed(
        "static_obstacle",
        "native_actor_reached_goal_after_direct_collision",
        "sprite="
            + obstacleRoute.obstacle().sprite()
            + " object="
            + obstacleRoute.obstacle().square().x
            + ","
            + obstacleRoute.obstacle().square().y
            + " route_distance="
            + movement.distance
            + " direct_distance="
            + direct
            + " goal_distance="
            + remaining);
    disposeAndRetire(staticToken);
    phase = Phase.STATIC_RETIRE;
  }

  private void retireStatic() {
    if (pool.occupied() != 0) return;
    if (actors.parkedCount() != 2 || actors.constructed != 2)
      throw new IllegalStateException("static_actor_reuse_pool_not_reconciled");
    phase = doorway == null ? Phase.CLEANUP : Phase.DOOR_RESERVE;
  }

  private void reserveDoorActors() {
    activeCase = "opposing_doorway";
    actors.profile(
        "navigation-door-0",
        new NativeCivilianActors.Profile(
            "navigation-door-0",
            "Generic01",
            false,
            doorway.startA().x() + .5f,
            doorway.startA().y() + .5f,
            doorway.startA().z()));
    actors.profile(
        "navigation-door-1",
        new NativeCivilianActors.Profile(
            "navigation-door-1",
            "Tourist",
            true,
            doorway.startB().x() + .5f,
            doorway.startB().y() + .5f,
            doorway.startB().z()));
    tokenA = pool.reserve("navigation-door-0", 1, true, null);
    tokenB = pool.reserve("navigation-door-1", 1, true, null);
    if (tokenA == null || tokenB == null) throw new IllegalStateException("door_actor_reservation");
    reservedTokens.add(tokenA);
    reservedTokens.add(tokenB);
    phaseAt = System.nanoTime();
    phase = Phase.DOOR_WAIT;
  }

  private void waitForDoorActors(long now) {
    IsoPlayer a = active(tokenA), b = active(tokenB);
    if (a == null || b == null) {
      if (now - phaseAt > CASE_TIMEOUT)
        throw new IllegalStateException("door_actor_materialize_timeout");
      return;
    }
    tokenBodies.put(tokenA, a);
    tokenBodies.put(tokenB, b);
    owners.put(a, tokenA);
    owners.put(b, tokenB);
    if (distance(a, doorway.startA()) > .15 || distance(b, doorway.startB()) > .15)
      throw new IllegalStateException("door_actor_spawn_mismatch");
    IsoGridSquare square = doorway.door().getSquare();
    if (square == null
        || !square.getObjects().contains(doorway.door())
        || doorway.door().getObjectIndex() < 0)
      throw new IllegalStateException("door_identity_changed");
    changedDoor = doorway.door();
    changedDoor.setLocked(false);
    changedDoor.setLockedByKey(false);
    doorChanged = true;
    if (!changedDoor.couldBeOpen(a)) {
      unavailable("opposing_doorway", "native_actor_cannot_open_loaded_door", doorSummary());
      restoreDoor();
      disposeAndRetire(tokenA);
      disposeAndRetire(tokenB);
      phase = Phase.DOOR_RETIRE;
      return;
    }
    var left = new NativeResidentController(pool, actors, tokenA, doorway.startA());
    var right = new NativeResidentController(pool, actors, tokenB, doorway.startB());
    left.assignTravel(doorway.startB(), "WALK");
    right.assignTravel(doorway.startA(), "WALK");
    left.useLocalPlan();
    right.useLocalPlan();
    controllers.put(tokenA, left);
    controllers.put(tokenB, right);
    travel.put(a, new Travel(doorway.startA(), doorway.startB(), a));
    travel.put(b, new Travel(doorway.startB(), doorway.startA(), b));
    phaseAt = now;
    phase = Phase.DOOR_MOVE;
  }

  private void moveOpposingActors(long now) {
    if (now - phaseAt > CASE_TIMEOUT)
      throw new IllegalStateException(
          "opposing_doorway_timeout:" + doorSummary() + ":" + summary());
    NativeResidentController a = controllers.get(tokenA), b = controllers.get(tokenB);
    IsoPlayer bodyA = tokenBodies.get(tokenA), bodyB = tokenBodies.get(tokenB);
    if (a == null
        || b == null
        || bodyA == null
        || bodyB == null
        || bodyA.isDead()
        || bodyB.isDead()) throw new IllegalStateException("opposing_actor_ownership_lost");
    Travel first = travel.get(bodyA), second = travel.get(bodyB);
    latchGoalArrival(a, bodyA, first, now);
    latchGoalArrival(b, bodyB, second, now);
    a.tick(now, true);
    observe(a, bodyA, first, doorway);
    latchGoalArrival(a, bodyA, first, now);
    b.tick(now, true);
    observe(b, bodyB, second, doorway);
    latchGoalArrival(b, bodyB, second, now);
    if (a.unresolved() || b.unresolved())
      throw new IllegalStateException("opposing_controller_unresolved:" + doorSummary());
    if (changedDoor.isOpen()) sawDoorOpen = true;
    boolean bothNear =
        distance(bodyA, doorway.door().getSquare()) <= 1.6
            && distance(bodyB, doorway.door().getSquare()) <= 1.6;
    metAtDoor |= bothNear;
    if (!goalComplete(a) || !goalComplete(b)) return;
    if (a.courtesyActive() || a.courtesyPending() || b.courtesyActive() || b.courtesyPending())
      return;
    double distanceA = distance(bodyA, doorway.startB()),
        distanceB = distance(bodyB, doorway.startA());
    if (!first.goalArrivalLatched || !second.goalArrivalLatched)
      throw new IllegalStateException(
          "opposing_goal_arrival_unproven:"
              + first.goalArrivalLatched
              + ":"
              + first.goalDistanceAtArrival
              + ":"
              + distanceA
              + ":"
              + second.goalArrivalLatched
              + ":"
              + second.goalDistanceAtArrival
              + ":"
              + distanceB);
    if (!first.plannedDoorCrossing || !second.plannedDoorCrossing)
      throw new IllegalStateException("opposing_route_did_not_cross_exact_door:" + doorSummary());
    if (first.observedDoorCrossing == null || second.observedDoorCrossing == null)
      throw new IllegalStateException("opposing_body_did_not_cross_exact_door:" + doorSummary());
    if (!metAtDoor)
      throw new IllegalStateException("opposing_actors_never_met_at_doorway:" + doorSummary());
    if (!doorway.open() && !sawDoorOpen)
      throw new IllegalStateException("closed_door_not_opened_by_native_actor:" + doorSummary());
    passed(
        "opposing_doorway",
        "two_simultaneous_native_actors_crossed_the_same_loaded_door_in_opposite_directions",
        doorSummary()
            + " actor_a_distance="
            + first.distance
            + " actor_b_distance="
            + second.distance
            + " goal_arrival_a="
            + first.goalArrivalLatched
            + ":"
            + first.goalDistanceAtArrival
            + "@"
            + first.goalArrivalAt
            + " goal_arrival_b="
            + second.goalArrivalLatched
            + ":"
            + second.goalDistanceAtArrival
            + "@"
            + second.goalArrivalAt
            + " goal_a="
            + distanceA
            + " goal_b="
            + distanceB
            + " planned_door_crossing_a="
            + first.plannedDoorCrossing
            + " planned_door_crossing_b="
            + second.plannedDoorCrossing
            + " observed_door_crossing_a="
            + first.observedDoorCrossing
            + " observed_door_crossing_b="
            + second.observedDoorCrossing
            + " met_at_door=true"
            + " courtesy_a="
            + a.courtesyAcceptedCount()
            + "/"
            + a.courtesyCompletions()
            + " courtesy_b="
            + b.courtesyAcceptedCount()
            + "/"
            + b.courtesyCompletions());
    restoreDoor();
    disposeAndRetire(tokenA);
    disposeAndRetire(tokenB);
    phase = Phase.DOOR_RETIRE;
  }

  private boolean sawDoorOpen, metAtDoor;

  private void retireDoorActors() {
    if (pool.occupied() != 0) return;
    if (doorChanged) restoreDoor();
    if (actors.parkedCount() != 2 || actors.constructed != 2)
      throw new IllegalStateException("door_actor_reuse_pool_not_reconciled");
    phase = Phase.CLEANUP;
  }

  private void cleanup(long now) throws Exception {
    if (pool != null && pool.occupied() != 0) {
      if (!cleanupStarted) return;
      abort(now);
      return;
    }
    if (doorChanged) restoreDoor();
    if (actors != null) {
      if (actors.parkedCount() != actors.constructed)
        throw new IllegalStateException("navigation_cleanup_unreconciled_actors");
      actors.clearParked();
      if (actors.retainedBodies() != 0)
        throw new IllegalStateException("navigation_cleanup_retained_body");
    }
    complete = true;
    phase = Phase.COMPLETE;
  }

  private void disposeAndRetire(CivilianPool.Token token) {
    NativeResidentController controller = controllers.remove(token);
    if (controller != null) controller.dispose();
    IsoPlayer body = tokenBodies.get(token);
    if (body == null || body.isDead() || pool.body(token) != body)
      throw new IllegalStateException("navigation_retire_uncertain_actor:" + token);
    if (!pool.retire(token)) throw new IllegalStateException("navigation_retire_denied:" + token);
    retiring.add(token);
  }

  private void drainRetired() throws Exception {
    if (pool == null) return;
    CivilianPool.Retired retired;
    while ((retired = pool.pollRetired()) != null) {
      IsoPlayer body = tokenBodies.get(retired.token());
      if (body == null || !retired.token().equals(owners.get(body)))
        throw new IllegalStateException("navigation_retirement_identity:" + retired.token());
      actors.park(retired.token(), body, retired.snapshot());
      tokenBodies.remove(retired.token());
      owners.remove(body);
      retiring.remove(retired.token());
      reservedTokens.remove(retired.token());
    }
  }

  private IsoPlayer active(CivilianPool.Token token) {
    if (token == null) return null;
    var view =
        pool.views().stream()
            .filter(candidate -> token.equals(candidate.token()))
            .findFirst()
            .orElseThrow(() -> new IllegalStateException("navigation_token_missing:" + token));
    if (view.state() == CivilianPool.State.UNRESOLVED)
      throw new IllegalStateException("navigation_actor_unresolved:" + view.reason());
    return view.state() == CivilianPool.State.ACTIVE ? pool.body(token) : null;
  }

  private void observe(
      NativeResidentController controller, IsoPlayer body, Travel movement, Doorway targetDoor) {
    float x = body.getX(), y = body.getY();
    float z = body.getZ();
    movement.distance += Math.hypot(x - movement.lastX, y - movement.lastY);
    if (targetDoor != null && movement.observedDoorCrossing == null) {
      Tile source = expectedDoorSource(movement, targetDoor);
      Tile destination = expectedDoorDestination(movement, targetDoor);
      if (source != null && destination != null)
        movement.observedDoorCrossing =
            physicalDoorCrossing(
                source, destination, movement.lastX, movement.lastY, movement.lastZ, x, y, z);
    }
    movement.lastX = x;
    movement.lastY = y;
    movement.lastZ = z;
    KahluaTable snapshot = controller.debugSnapshot(true);
    if (snapshot.rawget("route") instanceof KahluaTable route) {
      Tile previous = null;
      for (int i = 1; i <= 128; i++) {
        if (!(route.rawget((double) i) instanceof KahluaTable point)) break;
        Tile current = pointTile(point);
        if (current == null) continue;
        if (obstacleRoute != null
            && activeCase.equals("static_obstacle")
            && outsideDirectCorridor(point, movement)) movement.routeDetours = true;
        if (targetDoor != null
            && previous != null
            && crossesInExpectedDirection(previous, current, targetDoor, movement))
          movement.plannedDoorCrossing = true;
        previous = current;
      }
    }
  }

  private static boolean outsideDirectCorridor(KahluaTable point, Travel movement) {
    Object x = point.rawget("x"), y = point.rawget("y");
    if (!(x instanceof Number nx) || !(y instanceof Number ny)) return false;
    return movement.start.x() == movement.goal.x()
        ? Math.abs(nx.doubleValue() - movement.start.x() - .5) > .2
        : Math.abs(ny.doubleValue() - movement.start.y() - .5) > .2;
  }

  private boolean goalComplete(NativeResidentController controller) {
    Object plan = controller.logical().rawget("goalPlan");
    return plan instanceof KahluaTable goal && "complete".equals(goal.rawget("status"));
  }

  private void latchGoalArrival(
      NativeResidentController controller, IsoPlayer body, Travel movement, long now) {
    if (movement.goalArrivalLatched || !goalComplete(controller)) return;
    double atGoal = distance(body, movement.goal);
    if (atGoal <= .18) {
      movement.goalArrivalLatched = true;
      movement.goalDistanceAtArrival = atGoal;
      movement.goalArrivalAt = now;
    }
  }

  private static boolean crossesInExpectedDirection(
      Tile from, Tile to, Doorway doorway, Travel movement) {
    return from.equals(expectedDoorSource(movement, doorway))
        && to.equals(expectedDoorDestination(movement, doorway));
  }

  private static Tile expectedDoorSource(Travel movement, Doorway doorway) {
    if (movement.start.equals(doorway.startA()) && movement.goal.equals(doorway.startB()))
      return doorway.a();
    if (movement.start.equals(doorway.startB()) && movement.goal.equals(doorway.startA()))
      return doorway.b();
    return null;
  }

  private static Tile expectedDoorDestination(Travel movement, Doorway doorway) {
    if (movement.start.equals(doorway.startA()) && movement.goal.equals(doorway.startB()))
      return doorway.b();
    if (movement.start.equals(doorway.startB()) && movement.goal.equals(doorway.startA()))
      return doorway.a();
    return null;
  }

  /** Return the observed doorway-line intersection when the body crosses the opening. */
  static Crossing physicalDoorCrossing(
      Tile source,
      Tile destination,
      double previousX,
      double previousY,
      double previousZ,
      double currentX,
      double currentY,
      double currentZ) {
    if (!Double.isFinite(previousX)
        || !Double.isFinite(previousY)
        || !Double.isFinite(previousZ)
        || !Double.isFinite(currentX)
        || !Double.isFinite(currentY)
        || !Double.isFinite(currentZ)
        || source.z() != destination.z()
        || Math.abs(source.x() - destination.x()) + Math.abs(source.y() - destination.y()) != 1
        || Math.abs(previousZ - source.z()) > .15
        || Math.abs(previousZ - currentZ) > .10
        || Math.abs(currentZ - source.z()) > .15) return null;
    double previousAxis, currentAxis, threshold, previousLateral, currentLateral;
    int lateralTile;
    if (source.x() != destination.x()) {
      if (source.y() != destination.y()) return null;
      previousAxis = previousX;
      currentAxis = currentX;
      threshold = (source.x() + destination.x() + 1.0) / 2.0;
      previousLateral = previousY;
      currentLateral = currentY;
      lateralTile = source.y();
    } else if (source.y() != destination.y()) {
      previousAxis = previousY;
      currentAxis = currentY;
      threshold = (source.y() + destination.y() + 1.0) / 2.0;
      previousLateral = previousX;
      currentLateral = currentX;
      lateralTile = source.x();
    } else {
      return null;
    }
    double direction =
        Math.signum(
            source.x() != destination.x()
                ? destination.x() - source.x()
                : destination.y() - source.y());
    if (direction > 0
        ? !(previousAxis < threshold && currentAxis >= threshold)
        : !(previousAxis > threshold && currentAxis <= threshold)) return null;
    double fraction = (threshold - previousAxis) / (currentAxis - previousAxis);
    double lateralAtCrossing = previousLateral + (currentLateral - previousLateral) * fraction;
    if (lateralAtCrossing < lateralTile + .10 || lateralAtCrossing > lateralTile + .90) return null;
    return source.x() != destination.x()
        ? new Crossing(threshold, lateralAtCrossing)
        : new Crossing(lateralAtCrossing, threshold);
  }

  private static Tile pointTile(KahluaTable point) {
    Object x = point.rawget("x"), y = point.rawget("y"), z = point.rawget("z");
    if (!(x instanceof Number nx) || !(y instanceof Number ny) || !(z instanceof Number nz))
      return null;
    return new Tile(
        (int) Math.floor(nx.doubleValue()),
        (int) Math.floor(ny.doubleValue()),
        (int) Math.floor(nz.doubleValue()));
  }

  private void restoreDoor() {
    if (!doorChanged || doorway == null) return;
    IsoGridSquare square = doorway.door().getSquare();
    if (square == null
        || !square.getObjects().contains(doorway.door())
        || doorway.door().getObjectIndex() < 0)
      throw new IllegalStateException("navigation_door_restore_identity_lost");
    IsoPlayer actor =
        tokenBodies.values().stream().filter(body -> !body.isDead()).findFirst().orElse(null);
    if (actor == null) throw new IllegalStateException("navigation_door_restore_actor_unavailable");
    IsoDoor door = doorway.door();
    door.setLocked(false);
    door.setLockedByKey(false);
    if (door.isOpen() != doorway.open()) door.ToggleDoor(actor);
    if (door.isOpen() != doorway.open())
      throw new IllegalStateException("navigation_door_open_state_restore_failed");
    door.setLockedByKey(doorway.keyed());
    door.setLocked(doorway.locked());
    if (door.isLocked() != doorway.locked() || door.isLockedByKey() != doorway.keyed())
      throw new IllegalStateException("navigation_door_lock_state_restore_failed");
    doorChanged = false;
  }

  private void recordFailure(String name, Throwable error) {
    if (failure.isEmpty())
      failure = error.getClass().getSimpleName() + ":" + Objects.toString(error.getMessage(), "");
    if (name != null && !name.isBlank() && evidence.stream().noneMatch(e -> e.name().equals(name)))
      evidence.add(new Evidence(name, "failed", "native_check_failed", failure));
  }

  private void unavailable(String name, String reason, String detail) {
    if (evidence.stream().noneMatch(e -> e.name().equals(name)))
      evidence.add(new Evidence(name, "unavailable", reason, detail));
  }

  private void passed(String name, String reason, String detail) {
    if (evidence.stream().anyMatch(e -> e.name().equals(name)))
      throw new IllegalStateException("navigation_duplicate_case:" + name);
    evidence.add(new Evidence(name, "passed", reason, detail));
  }

  private String controllerSummary(CivilianPool.Token token) {
    NativeResidentController controller = controllers.get(token);
    return controller == null
        ? "controller=none"
        : controller.routineNavigationSummary() + " traces=" + controller.wireTrace();
  }

  private String doorSummary() {
    if (doorway == null) return "door=none";
    return "sprite="
        + Objects.toString(doorway.door().getSprite().getName(), "unknown")
        + " threshold="
        + doorway.a()
        + "->"
        + doorway.b()
        + " starts="
        + doorway.startA()
        + "/"
        + doorway.startB()
        + " open="
        + doorway.door().isOpen()
        + " locked="
        + doorway.door().isLocked()
        + " keyed="
        + doorway.door().isLockedByKey();
  }

  private static boolean stockObstacleSprite(String rawName) {
    String name = rawName.toLowerCase(Locale.ROOT);
    return name.startsWith("lighting_outdoor_")
        || name.startsWith("trash_")
        || name.contains("street_lamp")
        || name.contains("streetlamp")
        || name.contains("street_light")
        || name.contains("streetlight")
        || name.contains("utility_pole")
        || name.contains("street_pole")
        || name.contains("traffic_pole")
        || name.contains("trash")
        || name.contains("dumpster")
        || name.contains("garbage")
        || name.contains("bin_");
  }

  private static boolean hasNativeBlockingProps(IsoObject object) {
    var properties = object.getProperties();
    return properties != null
        && (properties.has(IsoFlagType.solid)
            || properties.has(IsoFlagType.solidtrans)
            || properties.has(IsoFlagType.collideN)
            || properties.has(IsoFlagType.collideW)
            || properties.has("StopCar")
            || properties.has("PhysicsMesh")
            || properties.has("PhysicsShape") && !"Floor".equals(properties.get("PhysicsShape")));
  }

  private static boolean freeGround(IsoGridSquare square) {
    return square != null
        && square.isFree(false)
        && square.TreatAsSolidFloor()
        && !square.HasStairs();
  }

  private static IsoGridSquare square(Tile tile) {
    return ServerMap.instance.getGridSquare(tile.x(), tile.y(), tile.z());
  }

  private static double distance(IsoPlayer body, Tile tile) {
    return Math.sqrt(
        Math.pow(body.getX() - tile.x() - .5, 2)
            + Math.pow(body.getY() - tile.y() - .5, 2)
            + Math.pow(body.getZ() - tile.z(), 2));
  }

  private static double distance(IsoPlayer body, IsoGridSquare square) {
    return square == null
        ? Double.POSITIVE_INFINITY
        : Math.hypot(body.getX() - square.x - .5, body.getY() - square.y - .5);
  }

  private String scanArea() {
    return "x=" + X0 + ".." + (X0 + WIDTH - 1) + ",y=" + Y0 + ".." + (Y0 + HEIGHT - 1);
  }

  private static String quote(String value) {
    return "\""
        + Objects.toString(value, "")
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
            .replace("\t", "\\t")
        + "\"";
  }
}
