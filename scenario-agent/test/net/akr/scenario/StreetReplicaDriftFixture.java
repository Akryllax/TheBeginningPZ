package net.akr.scenario;

final class StreetReplicaDriftFixture {
  static void run() {
    var drift = new StreetReplicaDrift();
    long second = 1_000_000_000L;
    check(drift.sample(0, 3, "Observer", true, 4.25, second) != null, "warn immediately");
    check(drift.sample(0, 3, "Observer", true, 5, 2 * second) == null, "dedupe active drift");
    check(drift.episodes() == 1, "count sustained episode once");
    check(drift.sample(0, 3, "Observer", false, 0, 3 * second) == null, "clear recovered drift");
    check(drift.sample(1, 7, "Second", true, 3.5, 4 * second) == null, "rate-limit chat");
    check(drift.episodes() == 2, "rate limit retains warning evidence");
    check(
        drift.outcome().startsWith("FAILED_REPLICA_DRIFT_WARNINGS:"),
        "warnings fail clean outcome");

    int slot = 8;
    while (drift.announcements() < 8) {
      long at = (drift.announcements() + 1L) * 10 * second;
      check(
          drift.sample(2, slot++, "Observer", true, 3.25, at) != null, "allow next alert interval");
    }
    check(drift.sample(3, 31, "Observer", true, 7, 120 * second) == null, "cap chat alerts");
    check(
        drift.announcements() == 8 && drift.episodes() == 10, "alerts bounded, warnings retained");
    drift.reset();
    check(!drift.warned() && drift.outcome().equals("PASSED"), "new case starts clean");
  }

  private static void check(boolean value, String reason) {
    if (!value) throw new AssertionError(reason);
  }

  private StreetReplicaDriftFixture() {}
}
