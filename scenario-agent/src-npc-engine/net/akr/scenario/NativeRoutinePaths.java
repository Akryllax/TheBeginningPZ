package net.akr.scenario;

import java.util.HashMap;
import java.util.Map;
import net.akr.scenario.npc.core.CivilianNavigation.Key;
import net.akr.scenario.npc.core.CivilianNavigation.Tile;
import net.akr.scenario.npc.core.CivilianPathRequests;
import net.akr.scenario.npc.core.CivilianPool;
import zombie.characters.IsoPlayer;

/** Shared bounded native route jobs; movement and world validation remain on the game thread. */
final class NativeRoutinePaths {
  static net.akr.scenario.npc.core.CivilianNavigationSettings settings =
      net.akr.scenario.npc.core.CivilianNavigationSettings.DEFAULT;
  private static final Map<CivilianPool.Token, Key> current = new HashMap<>();
  private static final Map<CivilianPool.Token, Object> speculativeOwners = new HashMap<>();
  private static final CivilianPathRequests<IsoPlayer> requests =
      new CivilianPathRequests<>(
          new NativeCivilianNavigation(),
          k -> k.equals(current.get(k.actor())),
          () -> settings.speculativeJobs(),
          () -> ResidentLimits.capacity);

  static boolean submit(Key key, IsoPlayer body, Tile from, Tile goal, long now) {
    return submit(key, body, from, goal, now, false);
  }

  static boolean submit(
      Key key, IsoPlayer body, Tile from, Tile goal, long now, boolean speculative) {
    GameHooks.ownThread();
    if (!current.containsKey(key.actor()) && current.size() >= ResidentLimits.capacity)
      return false;
    var transport = ResidentPlannerBridge.navigationTransport;
    if (speculative) {
      if (speculativeOwners.containsKey(key.actor())
          || transport == null
          || !transport.tryAcquireSpeculative(key)) return false;
      speculativeOwners.put(key.actor(), key);
    } else releaseSpeculative(key.actor());
    current.put(key.actor(), key);
    boolean accepted = requests.submit(key, body, point(from), point(goal), now, speculative);
    if (!accepted) releaseSpeculative(key.actor());
    return accepted;
  }

  static boolean current(Key key) {
    return key.equals(current.get(key.actor()));
  }

  private static CivilianPathRequests.Point point(Tile tile) {
    return new CivilianPathRequests.Point(tile.x() + .5f, tile.y() + .5f, tile.z(), 0);
  }

  static CivilianPathRequests.Reply poll(CivilianPool.Token token, long now) {
    GameHooks.ownThread();
    requests.tick(now, now);
    var reply = requests.poll(token);
    if (reply != null) releaseSpeculative(token);
    return reply;
  }

  static void cancel(CivilianPool.Token token) {
    GameHooks.ownThread();
    requests.cancel(token);
    current.remove(token);
    releaseSpeculative(token);
  }

  private static void releaseSpeculative(CivilianPool.Token token) {
    Object owner = speculativeOwners.remove(token);
    var transport = ResidentPlannerBridge.navigationTransport;
    if (owner != null && transport != null) transport.releaseSpeculative(owner);
  }

  private NativeRoutinePaths() {}
}
