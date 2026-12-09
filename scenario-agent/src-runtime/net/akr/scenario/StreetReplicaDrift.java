package net.akr.scenario;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** Tracks street-case replica drift warnings without stopping the watched run. */
final class StreetReplicaDrift {
  private static final int MAX_ANNOUNCEMENTS = 8;
  private static final long ANNOUNCEMENT_INTERVAL = 10_000_000_000L;

  private final Set<Integer> active = new HashSet<>();
  private int episodes;
  private int announcements;
  private long lastAnnouncementAt;

  String sample(int seat, int slot, String viewer, boolean drifting, double gap, long now) {
    if (seat < 0 || seat >= 4 || slot < 0 || slot >= 32)
      throw new IllegalArgumentException("street_replica_identity");
    if (drifting && (!Double.isFinite(gap) || gap < 0))
      throw new IllegalArgumentException("street_replica_gap");
    int identity = seat * 32 + slot;
    if (!drifting) {
      active.remove(identity);
      return null;
    }
    if (!active.add(identity)) return null;
    if (episodes < Integer.MAX_VALUE) episodes++;
    if (announcements >= MAX_ANNOUNCEMENTS
        || (announcements > 0 && now - lastAnnouncementAt < ANNOUNCEMENT_INTERVAL)) return null;
    announcements++;
    lastAnnouncementAt = now;
    String safeViewer = viewer == null ? "unknown" : viewer.replaceAll("[^A-Za-z0-9_.-]", "_");
    if (safeViewer.length() > 24) safeViewer = safeViewer.substring(0, 24);
    return String.format(Locale.ROOT, "viewer=%s actor=%d gap=%.2f tiles", safeViewer, slot, gap);
  }

  boolean warned() {
    return episodes > 0;
  }

  int episodes() {
    return episodes;
  }

  int announcements() {
    return announcements;
  }

  void reset() {
    active.clear();
    episodes = announcements = 0;
    lastAnnouncementAt = 0;
  }

  String outcome() {
    return warned()
        ? "FAILED_REPLICA_DRIFT_WARNINGS:episodes=" + episodes + ";announcements=" + announcements
        : "PASSED";
  }
}
