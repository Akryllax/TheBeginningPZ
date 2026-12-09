package net.akr.scenario;

import java.util.*;
import net.akr.scenario.npc.core.CivilianNavigation.Tile;
import net.akr.scenario.npc.core.StreetRoutine;
import zombie.characters.IsoPlayer;
import zombie.iso.*;
import zombie.iso.areas.IsoBuilding;
import zombie.iso.objects.IsoDoor;
import zombie.network.ServerMap;

/** Incremental survey of frontage homes beside the accepted house, with exact door restoration. */
final class NativeStreetScene {
  static final int LEFT = 10596, RIGHT = 10824, TOP = 9820, BOTTOM = 9904, STREET_Y = 9860;

  record Household(IsoBuilding building, List<Tile> rooms, List<IsoDoor> doors) {}

  record DoorState(boolean open, boolean locked, boolean keyed) {}

  private final Map<IsoBuilding, List<Tile>> rooms = new IdentityHashMap<>();
  private final Map<IsoBuilding, List<Tile>> living = new IdentityHashMap<>();
  private final Map<IsoBuilding, List<IsoDoor>> doors = new IdentityHashMap<>();
  private final Map<IsoBuilding, List<IsoDoor>> interiorDoors = new IdentityHashMap<>();
  private final Set<IsoBuilding> residential = Collections.newSetFromMap(new IdentityHashMap<>());
  private final Map<IsoBuilding, List<IsoObject>> activityObjects = new IdentityHashMap<>();
  private final Map<IsoBuilding, List<NativeResidentActivities.Seat>> seats =
      new IdentityHashMap<>();
  private final Map<IsoDoor, DoorState> original = new IdentityHashMap<>();
  private Set<Tile> doorBuffer = Set.of();
  private boolean doorBufferBuilt;
  final List<Household> houses = new ArrayList<>();
  final List<Tile> homes = new ArrayList<>();
  private final List<Household> assignments = new ArrayList<>();
  private Set<Integer> activeSlots =
      java.util.stream.IntStream.range(0, 32)
          .boxed()
          .collect(java.util.stream.Collectors.toUnmodifiableSet());

  void activeSlots(int[] slots) {
    var active = new HashSet<Integer>();
    for (int slot : slots) {
      if (slot < 0 || slot >= 32 || !active.add(slot))
        throw new IllegalArgumentException("street_active_slots");
    }
    if (active.isEmpty()) throw new IllegalArgumentException("street_active_slots");
    activeSlots = Set.copyOf(active);
  }

  private final int residentCount;

  NativeStreetScene() {
    this(32);
  }

  NativeStreetScene(int residentCount) {
    if (residentCount < 1 || residentCount > 32)
      throw new IllegalArgumentException("street_resident_count");
    this.residentCount = residentCount;
    activeSlots =
        java.util.stream.IntStream.range(0, residentCount)
            .boxed()
            .collect(java.util.stream.Collectors.toUnmodifiableSet());
  }

  private int cursor;
  private boolean ready;
  private Iterator<IsoBuilding> pendingHouses;

  static void keepLoaded() {
    for (int y = Math.floorDiv(TOP - 16, 64); y <= Math.floorDiv(BOTTOM + 16, 64); y++)
      for (int x = Math.floorDiv(LEFT - 16, 64); x <= Math.floorDiv(RIGHT + 16, 64); x++)
        ServerMap.instance.importantAreaIn(x, y);
  }

  /** Scan at most 128 squares per invocation; missing pages are retried rather than omitted. */
  boolean survey() {
    if (ready) return true;
    keepLoaded();
    int width = RIGHT - LEFT + 1, total = width * (BOTTOM - TOP + 1);
    for (int n = 0; n < 128 && cursor < total; n++, cursor++) {
      int x = LEFT + cursor % width, y = TOP + cursor / width;
      var s = ServerMap.instance.getGridSquare(x, y, 0);
      if (s == null) return false;
      var building = s.getBuilding();
      if (building != null && s.getRoom() != null) {
        String room = s.getRoom().getName();
        if (room.equals("livingroom") || room.equals("bedroom")) residential.add(building);
        if (room.equals("livingroom") && s.isFree(false) && !s.HasStairs())
          living.computeIfAbsent(building, ignored -> new ArrayList<>()).add(new Tile(x, y, 0));
        if ((room.equals("livingroom") || room.equals("bedroom"))
            && s.isFree(false)
            && !s.HasStairs())
          rooms.computeIfAbsent(building, ignored -> new ArrayList<>()).add(new Tile(x, y, 0));
      }
      for (int objectIndex = 0; objectIndex < s.getObjects().size(); objectIndex++) {
        var object = s.getObjects().get(objectIndex);
        if (building != null && s.getRoom() != null && object.getSprite() != null) {
          var candidates = activityObjects.computeIfAbsent(building, ignored -> new ArrayList<>());
          if (candidates.size() < 128) candidates.add(object);
        }
        if (!(object instanceof IsoDoor door)) continue;
        var other =
            ServerMap.instance.getGridSquare(
                x - (door.getNorth() ? 0 : 1), y - (door.getNorth() ? 1 : 0), 0);
        if (other == null) continue;
        if (building != null && other.getBuilding() == building)
          interiorDoors.computeIfAbsent(building, ignored -> new ArrayList<>()).add(door);
        IsoBuilding owner =
            building != null && other.getBuilding() == null
                ? building
                : building == null && other.getBuilding() != null ? other.getBuilding() : null;
        if (owner != null && Math.abs(y - STREET_Y) <= 24)
          doors.computeIfAbsent(owner, ignored -> new ArrayList<>()).add(door);
      }
    }
    if (cursor < total) return false;
    if (!doorBufferBuilt) {
      buildDoorBuffer();
      doorBufferBuilt = true;
    }
    if (pendingHouses == null) pendingHouses = residential.iterator();
    if (pendingHouses.hasNext()) {
      var building = pendingHouses.next();
      if (!doors.containsKey(building)) return false;
      var reachable = accessibleInterior(building);
      var tiles =
          rooms.getOrDefault(building, List.of()).stream()
              .filter(reachable::contains)
              .filter(tile -> !doorBuffer.contains(tile))
              .toList();
      living.put(
          building,
          living.getOrDefault(building, List.of()).stream()
              .filter(reachable::contains)
              .filter(tile -> !doorBuffer.contains(tile))
              .toList());
      if (tiles.size() < 4) throw new IllegalStateException("street_home_space_missing");
      var sorted = new ArrayList<>(tiles);
      sorted.sort(Comparator.comparingInt(Tile::y).thenComparingInt(Tile::x));
      for (var door : doors.get(building))
        if (door.isBarricaded()) throw new IllegalStateException("street_frontage_barricaded");
      houses.add(new Household(building, List.copyOf(sorted), List.copyOf(doors.get(building))));
      return false; // One bounded house connectivity survey per game tick.
    }
    houses.sort(
        Comparator.comparingInt((Household h) -> h.rooms().getFirst().x())
            .thenComparingInt(h -> h.rooms().getFirst().y()));
    if (houses.isEmpty() || houses.size() > 32)
      throw new IllegalStateException("street_home_count:" + houses.size());
    // Allocate one safe resident destination per tick, including overflow-house search.
    for (int i = homes.size(), end = Math.min(residentCount, i + 1); i < end; i++) {
      boolean assigned = false;
      for (int offset = 0; offset < houses.size(); offset++) {
        var h = houses.get((i + offset) % houses.size());
        var livingTiles = living.getOrDefault(h.building(), List.of());
        var available = h.rooms();
        double centerX = available.stream().mapToInt(Tile::x).average().orElseThrow();
        double centerY = available.stream().mapToInt(Tile::y).average().orElseThrow();
        var used = new ArrayList<Tile>();
        for (int previous = 0; previous < assignments.size(); previous++)
          if (assignments.get(previous) == h) used.add(homes.get(previous));
        var chosen =
            available.stream()
                .filter(t -> used.stream().allMatch(u -> u.distance(t) >= 2))
                .min(
                    Comparator.comparingDouble(
                            (Tile t) ->
                                (livingTiles.contains(t) ? 0 : 100)
                                    + (used.isEmpty()
                                        ? Math.hypot(t.x() - centerX, t.y() - centerY)
                                        : -used.stream()
                                            .mapToDouble(u -> u.distance(t))
                                            .min()
                                            .orElse(0)))
                        .thenComparingInt(Tile::y)
                        .thenComparingInt(Tile::x));
        if (chosen.isEmpty()) continue;
        homes.add(chosen.get());
        assignments.add(h);
        assigned = true;
        break;
      }
      if (!assigned) throw new IllegalStateException("street_separated_home_capacity:" + i);
    }
    if (homes.size() < residentCount) return false;
    ready = true;
    for (int slot = 0; slot < homes.size(); slot++)
      System.out.println(
          "[StreetManifest] slot="
              + slot
              + " house="
              + houses.indexOf(assignments.get(slot))
              + " role="
              + StreetRoutine.role(slot)
              + " home="
              + homes.get(slot));
    System.out.println(
        "[StreetScene] frontage_houses=" + houses.size() + " resident_homes=" + homes);
    return true;
  }

  private void buildDoorBuffer() {
    var buffer = new HashSet<Tile>();
    for (var list : doors.values()) for (var door : list) addDoorBuffer(buffer, door);
    for (var list : interiorDoors.values()) for (var door : list) addDoorBuffer(buffer, door);
    doorBuffer = Set.copyOf(buffer);
  }

  private static void addDoorBuffer(Set<Tile> buffer, IsoDoor door) {
    IsoGridSquare square = door.getSquare();
    if (square == null) return;
    int acrossX = square.x - (door.getNorth() ? 0 : 1),
        acrossY = square.y - (door.getNorth() ? 1 : 0);
    for (int[] side : new int[][] {{square.x, square.y}, {acrossX, acrossY}})
      for (int dy = -1; dy <= 1; dy++)
        for (int dx = -1; dx <= 1; dx++) buffer.add(new Tile(side[0] + dx, side[1] + dy, square.z));
  }

  /** Admit only tile-center walk/door components attached to a real frontage entrance. */
  private Set<Tile> accessibleInterior(IsoBuilding building) {
    var visited = new HashSet<Tile>();
    var pending = new ArrayDeque<Tile>();
    for (var door : doors.get(building)) {
      var s = door.getSquare();
      var across =
          ServerMap.instance.getGridSquare(
              s.x - (door.getNorth() ? 0 : 1), s.y - (door.getNorth() ? 1 : 0), 0);
      var inside = s.getBuilding() == building ? s : across;
      if (inside != null
          && inside.getBuilding() == building
          && inside.TreatAsSolidFloor()
          && inside.isFree(false)
          && !inside.HasStairs()) {
        var tile = new Tile(inside.x, inside.y, 0);
        if (visited.add(tile)) pending.add(tile);
      }
    }
    while (!pending.isEmpty()) {
      if (visited.size() > 256) throw new IllegalStateException("street_house_connectivity_budget");
      var at = pending.remove();
      var from = ServerMap.instance.getGridSquare(at.x(), at.y(), 0);
      for (int[] d : new int[][] {{1, 0}, {-1, 0}, {0, 1}, {0, -1}}) {
        var to = ServerMap.instance.getGridSquare(at.x() + d[0], at.y() + d[1], 0);
        if (to == null
            || to.getBuilding() != building
            || !to.TreatAsSolidFloor()
            || !to.isFree(false)
            || to.HasStairs()) continue;
        var tile = new Tile(to.x, to.y, 0);
        if (visited.contains(tile)) continue;
        var door = from.getDoorTo(to);
        boolean passage = door instanceof IsoDoor nativeDoor && !nativeDoor.isBarricaded();
        var boundary = d[0] > 0 || d[1] > 0 ? to : from;
        var flags =
            d[0] != 0
                ? new zombie.iso.SpriteDetails.IsoFlagType[] {
                  zombie.iso.SpriteDetails.IsoFlagType.HoppableW,
                  zombie.iso.SpriteDetails.IsoFlagType.TallHoppableW,
                  zombie.iso.SpriteDetails.IsoFlagType.WallW,
                  zombie.iso.SpriteDetails.IsoFlagType.WallWTrans
                }
                : new zombie.iso.SpriteDetails.IsoFlagType[] {
                  zombie.iso.SpriteDetails.IsoFlagType.HoppableN,
                  zombie.iso.SpriteDetails.IsoFlagType.TallHoppableN,
                  zombie.iso.SpriteDetails.IsoFlagType.WallN,
                  zombie.iso.SpriteDetails.IsoFlagType.WallNTrans
                };
        if (!passage
            && (from.getWindowTo(to) != null
                || from.getWindowThumpableTo(to) != null
                || from.getWindowFrameTo(to) != null
                || Arrays.stream(flags).anyMatch(boundary::has))) continue;
        if (!passage
            && zombie.pathfind.PolygonalMap2.instance.lineClearCollide(
                at.x() + .5f, at.y() + .5f, to.x + .5f, to.y + .5f, 0, null, false, true)) continue;
        visited.add(tile);
        pending.add(tile);
      }
    }
    return Set.copyOf(visited);
  }

  void prepareDoors(IsoPlayer actor) {
    for (var h : houses)
      for (var door :
          java.util.stream.Stream.concat(
                  h.doors().stream(), interiorDoors.getOrDefault(h.building(), List.of()).stream())
              .toList()) {
        original.putIfAbsent(
            door, new DoorState(door.isOpen(), door.isLocked(), door.isLockedByKey()));
        door.setLocked(false);
        door.setLockedByKey(false);
        if (door.isOpen()) door.ToggleDoor(actor);
      }
  }

  void cleanup(IsoPlayer actor) {
    for (var e : original.entrySet()) {
      var door = e.getKey();
      var s = e.getValue();
      if (door.isOpen() != s.open()) door.ToggleDoor(actor);
      // Key-lock setter also changes the ordinary lock; restore the independent flag last.
      door.setLockedByKey(s.keyed());
      door.setLocked(s.locked());
      if (door.isOpen() != s.open()
          || door.isLocked() != s.locked()
          || door.isLockedByKey() != s.keyed())
        throw new IllegalStateException(
            "street_door_restore_unconfirmed:"
                + door.getSquare().getX()
                + ","
                + door.getSquare().getY()
                + ":expected="
                + s
                + ":actual="
                + new DoorState(door.isOpen(), door.isLocked(), door.isLockedByKey()));
    }
    original.clear();
  }

  Tile viewing() {
    return outdoor(10757, STREET_Y - 5);
  }

  Tile entry(int slot) {
    var home = homes.get(slot);
    return outdoor(home.x(), home.y() < STREET_Y ? STREET_Y - 5 : STREET_Y + 4);
  }

  private Tile outdoor(int x, int y) {
    for (int r = 0; r <= 4; r++)
      for (int dy = -r; dy <= r; dy++)
        for (int dx = -r; dx <= r; dx++) {
          if (Math.max(Math.abs(dx), Math.abs(dy)) != r) continue;
          var s = ServerMap.instance.getGridSquare(x + dx, y + dy, 0);
          if (s != null
              && s.getBuilding() == null
              && s.isFree(false)
              && !s.HasStairs()
              && s.TreatAsSolidFloor()
              && !doorBuffer.contains(new Tile(s.x, s.y, 0))) return new Tile(s.x, s.y, 0);
        }
    throw new IllegalStateException("street_outdoor_missing:" + x + ":" + y);
  }

  List<StreetRoutine.Step> outing(int slot, int cycle, long seed) {
    var h = assignments.get(slot);
    var home = homes.get(slot);
    var entry = entry(slot);
    int offset = (int) Math.floorMod(seed + cycle * 19L + slot * 7L, 11);
    var a = outdoor(Math.max(LEFT + 12, entry.x() - 25 - offset), entry.y());
    var b = outdoor(Math.min(RIGHT - 12, entry.x() + 25 + offset), entry.y());
    var c =
        outdoor(
            Math.max(LEFT + 12, Math.min(RIGHT - 12, entry.x() + (cycle % 2 == 0 ? 14 : -14))),
            entry.y());
    // Yard visits stay beside a real exterior door. A coordinate offset from the sidewalk
    // can land inside a fenced garden and require unsupported LOW_FENCE traversal.
    var door =
        h.doors().stream()
            .min(Comparator.comparingInt(d -> Math.abs(d.getSquare().getY() - STREET_Y)))
            .orElseThrow();
    var ds = door.getSquare();
    var across =
        ServerMap.instance.getGridSquare(
            ds.x - (door.getNorth() ? 0 : 1), ds.y - (door.getNorth() ? 1 : 0), 0);
    var outside = ds.getBuilding() == null ? ds : across;
    if (outside == null || outside.getBuilding() != null)
      throw new IllegalStateException("street_yard_door_missing");
    var yard = outdoor(outside.x, outside.y);
    var indoor =
        h.rooms().stream()
            .filter(
                t ->
                    t.distance(home) >= 2
                        && t.distance(home) <= 7
                        && activeSlots.stream().map(homes::get).allMatch(u -> t.distance(u) >= 1.5))
            .toList();
    if (StreetRoutine.role(slot).equals("indoor") && indoor.size() < 2)
      throw new IllegalStateException("street_indoor_destinations_missing:" + slot);
    return StreetRoutine.outing(
        slot,
        cycle,
        seed,
        home,
        entry,
        indoor.isEmpty() ? home : indoor.get(Math.floorMod(cycle + slot * 7, indoor.size())),
        indoor.isEmpty()
            ? home
            : indoor.get(Math.floorMod(cycle + slot * 7 + indoor.size() / 2, indoor.size())),
        a,
        b,
        c,
        yard);
  }

  /** Warm one household's bounded furniture catalogue and bind reconstructible targets. */
  List<NativeResidentActivities.Seat> bindActivities(
      int slot, NativeResidentController controller) {
    var home = assignments.get(slot);
    var known =
        seats.computeIfAbsent(
            home.building(),
            ignored -> {
              var result = new ArrayList<NativeResidentActivities.Seat>();
              for (var object : activityObjects.getOrDefault(home.building(), List.of())) {
                var seat = NativeResidentActivities.inspect(controller.courtesyBody(), object);
                if (seat != null
                    && !doorBuffer.contains(seat.approach())
                    && home.rooms().contains(seat.approach())
                    && result.size() < 16) result.add(seat);
              }
              System.out.println(
                  "[StreetActivities] house="
                      + houses.indexOf(home)
                      + " native_seats="
                      + result.size());
              return List.copyOf(result);
            });
    for (var seat : known) controller.bindSeat(seat);
    return known;
  }

  /**
   * Choose an actual household rest opportunity; unavailable furniture is not committed as REST.
   */
  List<StreetRoutine.Step> outing(
      int slot, int cycle, long seed, NativeResidentController controller) {
    bindActivities(slot, controller);
    return previewOuting(slot, cycle, seed, controller);
  }

  /** Read-only speculative recipe selection: no binding, leases or action effects. */
  List<StreetRoutine.Step> previewOuting(
      int slot, int cycle, long seed, NativeResidentController controller) {
    var known = seats.getOrDefault(assignments.get(slot).building(), List.of());
    if (StreetRoutine.role(slot).equals("indoor") && cycle % 2 == 0 && !known.isEmpty()) {
      for (int offset = 0; offset < known.size(); offset++) {
        var seat = known.get(Math.floorMod(slot + cycle + offset, known.size()));
        if (seat.valid()
            && NativeResidentRest.seatAvailable(controller.courtesyBody(), seat.object(), null))
          return StreetRoutine.restAt(homes.get(slot), seat.approach(), seat.id(), 30);
      }
    }
    return outing(slot, cycle, seed);
  }
}
