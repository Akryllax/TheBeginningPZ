package net.akr.scenario;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import net.akr.scenario.npc.core.CivilianPool;

/** Exercises shared retirement limits and acknowledged asynchronous persistence. */
final class CleanupFixture {
  static void run() throws Exception {
    var time = new AtomicLong(10);
    var slice = new CleanupSlice(2, 100, time::get);
    check(slice.claim(1) && slice.claim(1) && slice.claim(2), "same actor shares allowance");
    check(!slice.claim(3) && slice.count() == 2, "two actor bound");
    time.set(110);
    check(!slice.claim(1), "no more work after atomic overrun");
    var disposal = new CleanupDisposalGate();
    for (int i = 0; i < 2; i++) {
      try {
        disposal.dispose(
            1,
            () -> {
              throw new IllegalStateException("native_exit_uncertain");
            });
        throw new AssertionError("failed exit allowed cleanup");
      } catch (IllegalStateException expected) {
        check(!disposal.completed(1), "uncertain exit remains owned across frames");
      }
    }
    disposal.dispose(1, () -> {});
    check(disposal.completed(1), "only confirmed disposal authorizes retirement");

    var port = new CivilianFixture.Port();
    var pool = new CivilianPool<CivilianFixture.Body>("cleanup", port, 4);
    var tokens = new ArrayList<CivilianPool.Token>();
    for (int i = 0; i < 4; i++) tokens.add(pool.reserve("resident" + i, 1, true, null));
    for (int i = 0; i < 4; i++) pool.tick(i, i);
    for (var token : tokens) check(pool.retire(token), "retirement accepted");
    int previous = 0;
    for (int i = 4; i < 12; i++) {
      var quota = new CleanupSlice(2, Long.MAX_VALUE / 4, () -> 0L);
      pool.tick(i, i * 1_000_000_000L, quota::claim);
      check(port.removals - previous <= 2, "native removals bounded per tick");
      previous = port.removals;
    }
    check(port.removals == 4 && pool.occupied() == 0, "fair retirement reaches all actors");
    var peek = pool.peekRetired();
    check(
        peek != null && pool.peekRetired() == peek && pool.pollRetired() == peek,
        "backpressure retains exact receipt");

    Path directory = Files.createTempDirectory(Path.of("artifacts"), "cleanup-writer-fixture-");
    Path file = directory.resolve("resident.bin");
    try (var writer = new CleanupSnapshotWriter()) {
      var ticket = writer.submit(file, CivilianFixture.snapshot(7));
      check(ticket != null, "write admitted");
      ticket.completion().get(5, TimeUnit.SECONDS);
      ticket.verify();
      check(Files.readAllBytes(file)[0] == 7, "immutable snapshot persisted before ack");
      var duplicate = writer.submit(file, CivilianFixture.snapshot(8));
      check(duplicate != null, "duplicate reaches writer");
      try {
        duplicate.completion().get(5, TimeUnit.SECONDS);
        throw new AssertionError("snapshot overwritten");
      } catch (java.util.concurrent.ExecutionException expected) {
        check(duplicate.done(), "failed write is an explicit completed receipt");
      }
      check(Files.readAllBytes(file)[0] == 7, "failed duplicate preserves original snapshot");
    }
  }

  private static void check(boolean okay, String reason) {
    if (!okay) throw new AssertionError(reason);
  }
}
