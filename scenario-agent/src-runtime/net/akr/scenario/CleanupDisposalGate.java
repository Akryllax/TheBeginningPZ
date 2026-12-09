package net.akr.scenario;

import java.util.HashSet;
import java.util.Set;

/** Failed native disposal is retried, and never authorizes retirement on a later frame. */
final class CleanupDisposalGate {
  private final Set<Integer> completed = new HashSet<>();

  boolean completed(int slot) {
    return completed.contains(slot);
  }

  void dispose(int slot, Runnable operation) {
    if (completed.contains(slot)) return;
    if (completed.size() >= 64) throw new IllegalStateException("cleanup_disposal_capacity");
    operation.run();
    completed.add(slot);
  }

  void clear() {
    completed.clear();
  }
}
