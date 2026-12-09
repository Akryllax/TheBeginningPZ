package net.akr.scenario;

import java.util.*;

/**
 * Bounded, engine-free storage for worker proposals awaiting their exact predecessor completion.
 */
final class FuturePlanBuffer {
  record Origin(double x, double y, int z) {
    Origin {
      if (!Double.isFinite(x) || !Double.isFinite(y)) throw new IllegalArgumentException("origin");
    }
  }

  record Signature(
      String residentId,
      long generation,
      long factsRevision,
      long planRevision,
      Origin expectedOrigin,
      long geometryRevision) {
    Signature {
      if (residentId == null
          || residentId.isBlank()
          || generation < 0
          || factsRevision < 0
          || planRevision < 0
          || expectedOrigin == null
          || geometryRevision < 0) throw new IllegalArgumentException("signature");
    }
  }

  record Guard(Signature source, Signature predictedTerminal, String predecessorActionId) {
    Guard {
      if (source == null
          || predictedTerminal == null
          || !source.residentId().equals(predictedTerminal.residentId())
          || source.generation() != predictedTerminal.generation()
          || source.factsRevision() > predictedTerminal.factsRevision()
          || source.planRevision() > predictedTerminal.planRevision()
          || predecessorActionId == null
          || predecessorActionId.isBlank()
          || predecessorActionId.length() > 160) throw new IllegalArgumentException("guard");
    }
  }

  record Candidate(Guard guard, Map<Object, Object> plan) {
    Candidate {
      Objects.requireNonNull(guard);
      if (plan == null || plan.isEmpty()) throw new IllegalArgumentException("plan");
      plan = immutableMap(plan);
    }
  }

  private record Key(String residentId, long generation) {}

  private final int depth;
  private final Map<Key, ArrayDeque<Candidate>> candidates = new HashMap<>();

  FuturePlanBuffer() {
    this(1);
  }

  FuturePlanBuffer(int depth) {
    if (depth < 0 || depth > 2) throw new IllegalArgumentException("futureplan_depth_0_to_2");
    this.depth = depth;
  }

  synchronized boolean offer(Guard guard, Map<Object, Object> plan) {
    Objects.requireNonNull(guard);
    if (depth == 0) return false;
    Key key = key(guard.predictedTerminal());
    var queue = candidates.computeIfAbsent(key, ignored -> new ArrayDeque<>());
    if (queue.size() >= depth) return false;
    queue.addLast(new Candidate(guard, plan));
    return true;
  }

  /** Promote only after the identified predecessor completes at the predicted terminal state. */
  synchronized Optional<Candidate> promoteOnCompletion(
      Signature observed, String completedPredecessorActionId) {
    Objects.requireNonNull(observed);
    Key key = key(observed);
    var queue = candidates.get(key);
    if (queue == null || queue.isEmpty()) return Optional.empty();
    Candidate first = queue.peekFirst();
    if (!first.guard().predecessorActionId().equals(completedPredecessorActionId)
        || !first.guard().predictedTerminal().equals(observed)) {
      // A stale prefix makes every later proposal dependent on an invalid forecast.
      candidates.remove(key);
      return Optional.empty();
    }
    queue.removeFirst();
    if (queue.isEmpty()) candidates.remove(key);
    return Optional.of(first);
  }

  synchronized int size(String residentId, long generation) {
    var queue = candidates.get(new Key(residentId, generation));
    return queue == null ? 0 : queue.size();
  }

  synchronized void clear(String residentId, long generation) {
    candidates.remove(new Key(residentId, generation));
  }

  synchronized void clearResident(String residentId) {
    candidates.keySet().removeIf(key -> key.residentId().equals(residentId));
  }

  synchronized void clear() {
    candidates.clear();
  }

  private static Key key(Signature signature) {
    return new Key(signature.residentId(), signature.generation());
  }

  private static Map<Object, Object> immutableMap(Map<?, ?> source) {
    var copy = new LinkedHashMap<Object, Object>();
    source.forEach((key, value) -> copy.put(key, immutable(value)));
    return Collections.unmodifiableMap(copy);
  }

  private static Object immutable(Object value) {
    if (value instanceof Map<?, ?> map) return immutableMap(map);
    if (value instanceof List<?> list)
      return list.stream().map(FuturePlanBuffer::immutable).toList();
    return value;
  }
}
