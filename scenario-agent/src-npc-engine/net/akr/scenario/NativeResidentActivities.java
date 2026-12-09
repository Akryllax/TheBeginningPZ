package net.akr.scenario;

import java.util.Objects;
import net.akr.scenario.npc.core.CivilianNavigation.Tile;
import zombie.characters.IsoPlayer;
import zombie.iso.IsoObject;

/** Exact reconstructible furniture references; discovery and effects stay on the game thread. */
final class NativeResidentActivities {
  record Seat(String id, IsoObject object, long generation, Tile approach, String sprite) {
    boolean valid() {
      var square = object.getSquare();
      return square != null
          && object.getObjectIndex() >= 0
          && object.getSprite() != null
          && Objects.equals(object.getSprite().getName(), sprite)
          && id.startsWith("seat:" + square.x + ":" + square.y + ":" + square.z + ":");
    }
  }

  /** Null is an unsupported/unreachable pose, not an invitation to substitute a standing wait. */
  static Seat inspect(IsoPlayer actor, IsoObject object) {
    GameHooks.ownThread();
    if (object == null || object.getSquare() == null || object.getSprite() == null) return null;
    var pose = NativeResidentRest.seatApproach(actor, object);
    if (pose == null) return null;
    var tile =
        new Tile(
            (int) Math.floor(pose.x()), (int) Math.floor(pose.y()), (int) Math.floor(pose.z()));
    var square = zombie.network.ServerMap.instance.getGridSquare(tile.x(), tile.y(), tile.z());
    if (square == null
        || !square.TreatAsSolidFloor()
        || !square.isFree(false)
        || square.HasStairs()
        || Math.hypot(pose.x() - tile.x() - .5, pose.y() - tile.y() - .5) > .58) return null;
    var origin = object.getSquare();
    String name = Objects.toString(object.getSprite().getName(), "unknown");
    String id =
        "seat:"
            + origin.x
            + ":"
            + origin.y
            + ":"
            + origin.z
            + ":"
            + object.getObjectIndex()
            + ":"
            + Integer.toUnsignedString(name.hashCode());
    return new Seat(id, object, 1, tile, object.getSprite().getName());
  }

  private NativeResidentActivities() {}
}
