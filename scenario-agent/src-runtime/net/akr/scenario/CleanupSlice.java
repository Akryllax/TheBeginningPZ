package net.akr.scenario;

import java.util.HashSet;
import java.util.Set;
import java.util.function.LongSupplier;

/** One game-thread cleanup allowance shared by retirement, persistence and parking. */
final class CleanupSlice {
  private final int limit;
  private final long deadline;
  private final LongSupplier clock;
  private final Set<Integer> actors = new HashSet<>();

  CleanupSlice(int limit, long nanos) {
    this(limit, nanos, System::nanoTime);
  }

  CleanupSlice(int limit, long nanos, LongSupplier clock) {
    if (limit < 1 || nanos < 1) throw new IllegalArgumentException("cleanup_allowance");
    this.limit = limit;
    this.clock = clock;
    deadline = clock.getAsLong() + nanos;
  }

  /** An atomic native call may overrun; no subsequent operation starts after the deadline. */
  boolean claim(int actor) {
    if (clock.getAsLong() >= deadline) return false;
    if (actors.contains(actor)) return true;
    if (actors.size() >= limit) return false;
    actors.add(actor);
    return true;
  }

  int count() {
    return actors.size();
  }
}
