package net.akr.scenario;

import net.akr.scenario.npc.core.CivilianNavigation.Tile;

/** Detached checks that doorway evidence requires an actual directional aperture crossing. */
final class DoorwayCrossingFixture {
  static void run() {
    Tile a = new Tile(10, 10, 0), b = new Tile(11, 10, 0);
    var hit = NativeMovementQualification.physicalDoorCrossing(a, b, 10.8, 10.5, 0, 11.2, 10.5, 0);
    check(hit != null && hit.x() == 11 && hit.y() == 10.5, "forward crossing");
    check(
        NativeMovementQualification.physicalDoorCrossing(b, a, 11.2, 10.5, 0, 10.8, 10.5, 0)
            != null,
        "reverse crossing");
    check(
        NativeMovementQualification.physicalDoorCrossing(a, b, 11.2, 10.5, 0, 10.8, 10.5, 0)
            == null,
        "wrong direction");
    check(
        NativeMovementQualification.physicalDoorCrossing(a, b, 10.8, 11, 0, 11.2, 11, 0) == null,
        "outside aperture");
    check(
        NativeMovementQualification.physicalDoorCrossing(a, b, 10.8, 10.4, 0, 10.8, 10.6, 0)
            == null,
        "parallel movement");
    check(
        NativeMovementQualification.physicalDoorCrossing(
                a, new Tile(12, 10, 0), 10.8, 10.5, 0, 12.2, 10.5, 0)
            == null,
        "nonadjacent tiles");
    check(
        NativeMovementQualification.physicalDoorCrossing(a, b, 10.8, 10.5, 0, 11.2, Double.NaN, 0)
            == null,
        "missing observation");
    check(
        NativeMovementQualification.physicalDoorCrossing(
                a, new Tile(10, 11, 0), 10.5, 10.8, 0, 10.5, 11.2, 0)
            != null,
        "north south crossing");
  }

  private static void check(boolean condition, String reason) {
    if (!condition) throw new AssertionError(reason);
  }
}
