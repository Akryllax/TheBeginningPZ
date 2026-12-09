package net.akr.scenario;

import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntFunction;
import net.akr.scenario.bridge.PrimitiveWrite;
import net.akr.scenario.npc.core.CivilianNavigation.Tile;
import net.akr.scenario.npc.core.CivilianPool;
import net.akr.scenario.npc.core.StreetRoutine;
import net.akr.scenario.protocol.NpcControl.FuturePlanGuard;
import net.akr.scenario.protocol.NpcControl.FuturePlanSignature;
import net.akr.scenario.protocol.NpcControl.Point;
import se.krka.kahlua.vm.KahluaTable;

/** Bounded speculative outing planner. Predictions are detached and have no gameplay effects. */
final class NativeResidentFuturePlans {
  private static final long MIN_RETRY_NANOS = 250_000_000L;
  private static final long MAX_RETRY_NANOS = 4_000_000_000L;

  private record Expected(
      FuturePlanBuffer.Guard guard, List<StreetRoutine.Step> steps, int offset) {
    Expected {
      steps = List.copyOf(steps);
    }
  }

  private record Flight(long request, Expected expected) {}

  private record FirstPlan(
      Expected expected,
      long planRevision,
      String lastActionId,
      FuturePlanBuffer.Origin lastOrigin) {}

  private record ActivePlan(
      String residentId,
      long generation,
      long planRevision,
      long geometryRevision,
      String lastActionId,
      FuturePlanBuffer.Origin lastOrigin,
      int remainingActions) {}

  private final NativeResidentController controller;
  private final int depth;
  private final FuturePlanBuffer buffer;
  private final AtomicLong requestSequence = new AtomicLong();
  private final ArrayDeque<Expected> accepted = new ArrayDeque<>();
  private IntFunction<List<StreetRoutine.Step>> futureOutingByOffset;
  private Flight flight;
  private FirstPlan firstPlan;
  private List<StreetRoutine.Step> firstSteps, secondSteps;
  private ActivePlan activeLineage;
  private boolean firstScheduled;
  private boolean secondScheduled;
  private long retryAt;
  private int retryExponent;
  private long submitted, acceptedCount, promoted, discarded, cancelled, rejected;
  private String lastResult = "idle";

  NativeResidentFuturePlans(NativeResidentController controller, int depth) {
    this.controller = Objects.requireNonNull(controller);
    if (depth < 0 || depth > 2) throw new IllegalArgumentException("futureplan_depth_0_to_2");
    this.depth = depth;
    this.buffer = new FuturePlanBuffer(depth);
  }

  /**
   * The callback must return a detached recipe only; it must not reserve furniture or mutate state.
   */
  void configure(IntFunction<List<StreetRoutine.Step>> futureOutingByOffset) {
    this.futureOutingByOffset = Objects.requireNonNull(futureOutingByOffset);
  }

  /** Poll one bounded result and opportunistically submit the next candidate. */
  void tick(long now, boolean safe) {
    PlannerTransport transport = ResidentPlannerBridge.navigationTransport;
    if (!safe
        || depth == 0
        || futureOutingByOffset == null
        || transport == null
        || !transport.health.equals("ready")
        || !transport.futurePlansSupported) {
      cancel();
      lastResult = safe ? "unavailable" : "unsafe";
      return;
    }

    var token = controller.courtesyToken();
    String residentId = token.resident();
    long generation = token.residentGeneration();
    var logical = controller.logical();
    if (!Objects.equals(logical.rawget("id"), residentId)
        || !(logical.rawget("generation") instanceof Number logicalGeneration)
        || logicalGeneration.longValue() != generation) {
      cancel();
      lastResult = "resident_reused";
      return;
    }

    acceptReply(transport, residentId, generation, now);

    ActivePlan current = activePlan(logical, residentId, generation);
    if (current == null) {
      // Assignment/acceptance can leave a short needs_plan window. Keep already guarded work, but
      // never derive a new prediction without a committed predecessor plan.
      KahluaTable goal = goalPlan(logical);
      if (goal == null
          || !"civilian_outing".equals(goal.rawget("goal"))
          || !("complete".equals(goal.rawget("status"))
              || "needs_plan".equals(goal.rawget("status")))) {
        cancel();
        activeLineage = null;
        lastResult = "lineage_unavailable";
      }
      return;
    }
    if (activeLineage == null) activeLineage = current;
    else if (!sameLineage(activeLineage, current)) {
      cancel();
      activeLineage = current;
      lastResult = "lineage_changed";
    }

    if (flight != null || now < retryAt) return;

    if (!firstScheduled && accepted.isEmpty()) {
      if (firstSteps == null) firstSteps = recipe(1);
      if (firstSteps == null) retryLater(now);
      if (firstSteps == null) return;
      var sample = ResidentPlannerBridge.sample(controller, now);
      FuturePlanBuffer.Guard guard = firstGuard(sample, current, firstSteps);
      if (guard == null) {
        lastResult = "invalid_current_plan";
        retryLater(now);
        return;
      }
      submit(transport, sample, guard, firstSteps, 1, now);
      return;
    }

    if (depth == 2 && firstPlan != null && !secondScheduled && accepted.size() < depth) {
      if (secondSteps == null) secondSteps = recipe(2);
      if (secondSteps == null) retryLater(now);
      if (secondSteps == null) return;
      var prepared = secondGuard(firstPlan, secondSteps);
      if (prepared == null) {
        lastResult = "invalid_first_future_plan";
        retryLater(now);
        return;
      }
      submit(transport, prepared.sample(), prepared.expected().guard(), secondSteps, 2, now);
    }
  }

  /** Validate the actual just-assigned outing against the predicted completion before promotion. */
  void assigned(List<StreetRoutine.Step> steps, String completedPredecessor, long now) {
    Objects.requireNonNull(steps);
    PlannerTransport transport = ResidentPlannerBridge.navigationTransport;
    var token = controller.courtesyToken();
    var observed = assignedSignature(token);
    if (observed == null || accepted.isEmpty()) {
      cancel();
      activeLineage = null;
      lastResult = observed == null ? "unsafe_origin" : "no_candidate";
      return;
    }

    var candidate = buffer.promoteOnCompletion(observed, completedPredecessor);
    Expected expected = accepted.pollFirst();
    if (candidate.isEmpty()
        || expected == null
        || !candidate.orElseThrow().guard().equals(expected.guard())
        || !expected.steps().equals(steps)) {
      cancel();
      activeLineage = null;
      lastResult = "promotion_mismatch";
      discarded++;
      return;
    }

    Map<Object, Object> plan = candidate.orElseThrow().plan();
    if (!planMatches(plan, expected.steps(), expected.guard().predictedTerminal())) {
      cancel();
      activeLineage = null;
      lastResult = "candidate_plan_invalid";
      discarded++;
      return;
    }

    try {
      long deadline = System.nanoTime() + Math.max(100_000L, ResidentLimits.planningBudgetNanos);
      var write = new PrimitiveWrite(plan);
      if (!write.step(deadline)) {
        cancel();
        activeLineage = null;
        lastResult = "materialize_budget";
        discarded++;
        return;
      }
      controller.acceptPlan(write.result);
    } catch (RuntimeException failure) {
      cancel();
      activeLineage = null;
      lastResult = "accept_failed";
      discarded++;
      return;
    }

    KahluaTable logical = controller.logical();
    KahluaTable goal = goalPlan(logical);
    if (goal == null
        || !"worker".equals(goal.rawget("source"))
        || !"active".equals(goal.rawget("status"))
        || !sameNumber(goal.rawget("revision"), number(plan, "plan_revision"))
        || !sameNumber(goal.rawget("facts"), number(plan, "based_on_revision"))) {
      cancel();
      activeLineage = null;
      lastResult = "accept_rejected";
      discarded++;
      return;
    }

    promoted++;
    lastResult = "promoted_" + expected.offset();
    ActivePlan acceptedPlan = activePlan(logical, token.resident(), token.residentGeneration());
    activeLineage = acceptedPlan;
    if (expected.offset() == 1 && depth == 2) {
      // Candidate two is derived from the exact worker plan now accepted as candidate one.
      firstScheduled = true;
      secondScheduled =
          accepted.stream().anyMatch(next -> next.offset() == 2)
              || (flight != null && flight.expected().offset() == 2);
    } else {
      // Depth one rolls forward on every accepted outing; depth two starts a fresh window after
      // its second slot is consumed.
      firstPlan = null;
      firstSteps = null;
      secondSteps = null;
      firstScheduled = false;
      secondScheduled = false;
      retryExponent = 0;
      retryAt = 0;
    }
    if (transport == null) lastResult = "transport_lost_after_promote";
  }

  void cancel() {
    PlannerTransport transport = ResidentPlannerBridge.navigationTransport;
    if (flight != null && transport != null) {
      var token = controller.courtesyToken();
      transport.cancelFuturePlan(token.resident(), token.residentGeneration());
      cancelled++;
    }
    flight = null;
    discarded += accepted.size();
    buffer.clear();
    accepted.clear();
    firstPlan = null;
    firstSteps = null;
    secondSteps = null;
    firstScheduled = false;
    secondScheduled = false;
    retryAt = 0;
    retryExponent = 0;
  }

  int depth() {
    return depth;
  }

  int buffered() {
    var token = controller.courtesyToken();
    return buffer.size(token.resident(), token.residentGeneration());
  }

  boolean pending() {
    return flight != null;
  }

  long submitted() {
    return submitted;
  }

  long promoted() {
    return promoted;
  }

  long acceptedCandidates() {
    return acceptedCount;
  }

  long discarded() {
    return discarded;
  }

  long cancelled() {
    return cancelled;
  }

  long rejected() {
    return rejected;
  }

  String summary() {
    return "future_depth="
        + depth
        + " buffered="
        + buffered()
        + " pending="
        + pending()
        + " submitted="
        + submitted
        + " accepted="
        + acceptedCount
        + " promoted="
        + promoted
        + " discarded="
        + discarded
        + " cancelled="
        + cancelled
        + " rejected="
        + rejected
        + " state="
        + lastResult;
  }

  private void acceptReply(
      PlannerTransport transport, String residentId, long generation, long now) {
    if (flight == null) return;
    long expectedRequest = flight.request();
    var reply =
        ResidentPlannerBridge.pollFuture(transport, residentId, generation, expectedRequest);
    if (reply == null) return;
    Expected expected = flight.expected();
    flight = null;
    var result = reply.result();
    if (reply.request() != expectedRequest
        || !Objects.equals(reply.key().residentId(), residentId)
        || reply.key().generation() != generation
        || !(result.get("plan") instanceof Map<?, ?> rawPlan)) {
      rejected++;
      lastResult = Objects.toString(result.get("reason"), "worker_rejected");
      retryLater(now);
      return;
    }
    var plan = copyMap(rawPlan);
    if (!planMatches(plan, expected.steps(), expected.guard().predictedTerminal())) {
      rejected++;
      lastResult = "worker_plan_mismatch";
      retryLater(now);
      return;
    }
    if (!buffer.offer(expected.guard(), plan)) {
      rejected++;
      lastResult = "buffer_full";
      retryLater(now);
      return;
    }
    accepted.addLast(expected);
    acceptedCount++;
    retryExponent = 0;
    retryAt = 0;
    lastResult = "buffered_" + expected.offset();
    if (expected.offset() == 1) {
      FuturePlanBuffer.Origin origin = lastActionOrigin(plan);
      String actionId = lastActionId(plan);
      long planRevision = number(plan, "plan_revision");
      if (origin == null || actionId.isBlank() || planRevision <= 0) {
        // This should have been excluded by planMatches; remove every dependent candidate anyway.
        cancel();
        lastResult = "worker_terminal_missing";
        rejected++;
        return;
      }
      firstPlan = new FirstPlan(expected, planRevision, actionId, origin);
      firstScheduled = true;
    } else if (expected.offset() == 2) secondScheduled = true;
  }

  private void submit(
      PlannerTransport transport,
      ResidentPlannerBridge.ResidentSample sample,
      FuturePlanBuffer.Guard guard,
      List<StreetRoutine.Step> steps,
      int offset,
      long now) {
    long id;
    try {
      id =
          ResidentPlannerBridge.submitFuture(
              sample,
              protocolGuard(guard),
              futureExecution(steps),
              transport,
              now,
              requestSequence::incrementAndGet);
    } catch (RuntimeException failure) {
      rejected++;
      retryLater(now);
      lastResult = "submit_failed_" + offset;
      return;
    }
    if (id == 0) {
      retryLater(now);
      lastResult = "admission_busy_" + offset;
      return;
    }
    var expected = new Expected(guard, steps, offset);
    flight = new Flight(id, expected);
    submitted++;
    if (offset == 1) firstScheduled = true;
    else secondScheduled = true;
    lastResult = "submitted_" + offset;
  }

  private void retryLater(long now) {
    long delay = Math.min(MAX_RETRY_NANOS, MIN_RETRY_NANOS << Math.min(4, retryExponent++));
    retryAt = now + delay;
    if (flight == null && firstPlan != null && depth == 2) secondScheduled = false;
    else if (flight == null) firstScheduled = false;
  }

  private List<StreetRoutine.Step> recipe(int offset) {
    try {
      List<StreetRoutine.Step> result = futureOutingByOffset.apply(offset);
      if (result == null || result.isEmpty() || result.size() > 6) {
        rejected++;
        lastResult = "recipe_invalid_" + offset;
        return null;
      }
      return List.copyOf(result);
    } catch (RuntimeException failure) {
      rejected++;
      lastResult = "recipe_failed_" + offset;
      return null;
    }
  }

  private FuturePlanBuffer.Guard firstGuard(
      ResidentPlannerBridge.ResidentSample sample,
      ActivePlan current,
      List<StreetRoutine.Step> steps) {
    if (steps.isEmpty() || current.remainingActions() < 1 || current.lastActionId().isBlank())
      return null;
    Map<Object, Object> resident = sample.resident();
    FuturePlanBuffer.Origin sourceOrigin = origin(resident.get("position"));
    if (sourceOrigin == null) return null;
    long facts = number(resident, "revision");
    long planRevision = number(resident, "plan_revision");
    long predictedFacts = facts + current.remainingActions() + 1;
    var source =
        signature(
            current.residentId(),
            current.generation(),
            facts,
            planRevision,
            sourceOrigin,
            current.geometryRevision());
    var predicted =
        signature(
            current.residentId(),
            current.generation(),
            predictedFacts,
            planRevision,
            current.lastOrigin(),
            current.geometryRevision());
    try {
      return new FuturePlanBuffer.Guard(source, predicted, current.lastActionId());
    } catch (IllegalArgumentException invalid) {
      return null;
    }
  }

  private record Prepared(ResidentPlannerBridge.ResidentSample sample, Expected expected) {}

  private Prepared secondGuard(FirstPlan first, List<StreetRoutine.Step> steps) {
    if (steps.isEmpty() || first.expected().steps().isEmpty()) return null;
    long sourceFacts =
        first.expected().guard().predictedTerminal().factsRevision()
            + first.expected().steps().size();
    long predictedFacts = sourceFacts + 1;
    long sourcePlanRevision = first.planRevision();
    long geometryRevision = first.expected().guard().predictedTerminal().geometryRevision();
    var source =
        signature(
            first.expected().guard().predictedTerminal().residentId(),
            first.expected().guard().predictedTerminal().generation(),
            sourceFacts,
            sourcePlanRevision,
            first.lastOrigin(),
            geometryRevision);
    var predicted =
        signature(
            source.residentId(),
            source.generation(),
            predictedFacts,
            sourcePlanRevision,
            first.lastOrigin(),
            geometryRevision);
    FuturePlanBuffer.Guard guard;
    try {
      guard = new FuturePlanBuffer.Guard(source, predicted, first.lastActionId());
    } catch (IllegalArgumentException invalid) {
      return null;
    }

    var base = new LinkedHashMap<Object, Object>();
    // Reuse only detached observations from candidate one, then replace its predicted terminal
    // signature. This does not read or mutate engine/world state for the speculative suffix.
    var currentSample = ResidentPlannerBridge.sample(controller, System.nanoTime());
    base.putAll(currentSample.resident());
    base.put("revision", (double) sourceFacts);
    base.put("plan_revision", (double) sourcePlanRevision);
    base.put("position", point(first.lastOrigin()));
    return new Prepared(
        new ResidentPlannerBridge.ResidentSample(System.nanoTime(), base),
        new Expected(guard, steps, 2));
  }

  private FuturePlanBuffer.Signature assignedSignature(CivilianPool.Token token) {
    KahluaTable logical = controller.logical();
    KahluaTable goal = goalPlan(logical);
    if (goal == null
        || !"civilian_outing".equals(goal.rawget("goal"))
        || !(goal.rawget("facts") instanceof Number facts)
        || !(goal.rawget("revision") instanceof Number planRevision)) return null;
    FuturePlanBuffer.Origin origin = quantizedActualOrigin(controller.actualPosition());
    if (origin == null) return null;
    long geometryRevision = controller.geometryRevisionForPlans();
    return signature(
        token.resident(),
        token.residentGeneration(),
        facts.longValue(),
        planRevision.longValue(),
        origin,
        geometryRevision);
  }

  private ActivePlan activePlan(KahluaTable logical, String residentId, long generation) {
    KahluaTable goal = goalPlan(logical);
    if (goal == null
        || !"civilian_outing".equals(goal.rawget("goal"))
        || !"active".equals(goal.rawget("status"))
        || !(goal.rawget("revision") instanceof Number revision)
        || !(goal.rawget("facts") instanceof Number)
        || !(goal.rawget("actions") instanceof KahluaTable actions)) return null;
    int cursor = (int) number(goal, "cursor");
    int last = arrayLength(actions, 6);
    int remaining = 0;
    for (int i = cursor; i <= last; i++)
      if (actions.rawget((double) i) instanceof KahluaTable) remaining++;
    if (remaining == 0) return null;
    Object lastValue = actions.rawget((double) last);
    if (!(lastValue instanceof KahluaTable lastAction)) return null;
    String lastActionId = Objects.toString(lastAction.rawget("id"), "");
    FuturePlanBuffer.Origin lastOrigin = origin(lastAction.rawget("target"));
    if (lastActionId.isBlank() || lastOrigin == null) return null;
    return new ActivePlan(
        residentId,
        generation,
        revision.longValue(),
        controller.geometryRevisionForPlans(),
        lastActionId,
        lastOrigin,
        remaining);
  }

  private boolean sameLineage(ActivePlan a, ActivePlan b) {
    return a.residentId().equals(b.residentId())
        && a.generation() == b.generation()
        && a.planRevision() == b.planRevision()
        && a.geometryRevision() == b.geometryRevision()
        && a.lastActionId().equals(b.lastActionId())
        && Objects.equals(a.lastOrigin(), b.lastOrigin());
  }

  private Map<Object, Object> futureExecution(List<StreetRoutine.Step> steps) {
    var result = new LinkedHashMap<Object, Object>();
    result.put("activity", point(steps.getFirst().at()));
    result.put("routine_phase", 0d);
    var milestones = new LinkedHashMap<Object, Object>();
    int index = 0;
    for (var step : steps) {
      var milestone = new LinkedHashMap<Object, Object>();
      milestone.put("kind", kind(step.kind()));
      milestone.put("target", point(step.at()));
      milestone.put("locomotion", gait(step.gait()));
      milestone.put("wait_seconds", step.waitSeconds());
      if ("REST".equals(step.kind())) {
        milestone.put("target_id", step.targetId());
        milestone.put("duration_seconds", (double) step.durationSeconds());
      }
      milestones.put((double) ++index, milestone);
    }
    result.put("routine_steps", milestones);
    return result;
  }

  private boolean planMatches(
      Map<Object, Object> plan,
      List<StreetRoutine.Step> steps,
      FuturePlanBuffer.Signature predicted) {
    return FuturePlanValidator.matches(plan, steps, predicted);
  }

  private FuturePlanBuffer.Origin lastActionOrigin(Map<Object, Object> plan) {
    if (!(plan.get("actions") instanceof Map<?, ?> actions)) return null;
    Object action = actions.get((double) actions.size());
    return action instanceof Map<?, ?> row ? origin(row.get("target")) : null;
  }

  private String lastActionId(Map<Object, Object> plan) {
    if (!(plan.get("actions") instanceof Map<?, ?> actions)) return "";
    Object action = actions.get((double) actions.size());
    return action instanceof Map<?, ?> row ? Objects.toString(row.get("id"), "") : "";
  }

  private FuturePlanGuard protocolGuard(FuturePlanBuffer.Guard guard) {
    return FuturePlanGuard.newBuilder()
        .setSource(protocolSignature(guard.source()))
        .setPredictedTerminal(protocolSignature(guard.predictedTerminal()))
        .setPredecessorActionId(guard.predecessorActionId())
        .build();
  }

  private FuturePlanSignature protocolSignature(FuturePlanBuffer.Signature signature) {
    return FuturePlanSignature.newBuilder()
        .setResidentId(signature.residentId())
        .setGeneration(signature.generation())
        .setFactsRevision(signature.factsRevision())
        .setPlanRevision(signature.planRevision())
        .setExpectedOrigin(protocolPoint(signature.expectedOrigin()))
        .setGeometryRevision(signature.geometryRevision())
        .build();
  }

  private static FuturePlanBuffer.Signature signature(
      String residentId,
      long generation,
      long facts,
      long planRevision,
      FuturePlanBuffer.Origin origin,
      long geometryRevision) {
    return new FuturePlanBuffer.Signature(
        residentId, generation, facts, planRevision, origin, geometryRevision);
  }

  private static KahluaTable goalPlan(KahluaTable logical) {
    return logical.rawget("goalPlan") instanceof KahluaTable goal ? goal : null;
  }

  private static int arrayLength(KahluaTable values, int maximum) {
    int length = 0;
    while (length < maximum && values.rawget((double) length + 1) != null) length++;
    return length;
  }

  private static int kind(String kind) {
    return switch (kind) {
      case "WAIT" -> 1;
      case "WALK" -> 2;
      case "REST" -> 4;
      default -> throw new IllegalArgumentException("future_step_kind");
    };
  }

  private static int gait(String gait) {
    return switch (gait) {
      case "IDLE" -> 1;
      case "WALK" -> 2;
      case "RUN" -> 3;
      default -> throw new IllegalArgumentException("future_step_gait");
    };
  }

  private static Map<Object, Object> point(Tile tile) {
    return Map.of("x", tile.x() + .5, "y", tile.y() + .5, "z", (double) tile.z());
  }

  private static Map<Object, Object> point(FuturePlanBuffer.Origin origin) {
    return Map.of("x", origin.x(), "y", origin.y(), "z", (double) origin.z());
  }

  private static Point protocolPoint(FuturePlanBuffer.Origin origin) {
    return Point.newBuilder().setX(origin.x()).setY(origin.y()).setZ(origin.z()).build();
  }

  private static FuturePlanBuffer.Origin origin(Object value) {
    if (value instanceof KahluaTable point) {
      Object x = point.rawget("x"), y = point.rawget("y"), z = point.rawget("z");
      if (x instanceof Number nx && y instanceof Number ny && z instanceof Number nz)
        return finiteOrigin(nx.doubleValue(), ny.doubleValue(), nz.doubleValue());
    }
    if (value instanceof Map<?, ?> point
        && point.get("x") instanceof Number x
        && point.get("y") instanceof Number y
        && point.get("z") instanceof Number z)
      return finiteOrigin(x.doubleValue(), y.doubleValue(), z.doubleValue());
    return null;
  }

  private static FuturePlanBuffer.Origin finiteOrigin(double x, double y, double z) {
    if (!Double.isFinite(x)
        || !Double.isFinite(y)
        || !Double.isFinite(z)
        || Math.abs(z - Math.rint(z)) > .001
        || z < -32
        || z > 32) return null;
    return new FuturePlanBuffer.Origin(x, y, (int) Math.rint(z));
  }

  private static FuturePlanBuffer.Origin quantizedActualOrigin(Map<Object, Object> point) {
    if (!(point.get("x") instanceof Number x)
        || !(point.get("y") instanceof Number y)
        || !(point.get("z") instanceof Number z)) return null;
    double centerX = Math.floor(x.doubleValue()) + .5;
    double centerY = Math.floor(y.doubleValue()) + .5;
    if (Math.abs(x.doubleValue() - centerX) > .15 || Math.abs(y.doubleValue() - centerY) > .15)
      return null;
    return finiteOrigin(centerX, centerY, z.doubleValue());
  }

  private static Map<Object, Object> copyMap(Map<?, ?> source) {
    var copy = new LinkedHashMap<Object, Object>();
    source.forEach((key, value) -> copy.put(key, value));
    return copy;
  }

  private static long number(Map<?, ?> values, String key) {
    Object value = values.get(key);
    return value instanceof Number n ? n.longValue() : Long.MIN_VALUE;
  }

  private static double number(Object value) {
    return value instanceof Number n ? n.doubleValue() : Double.NaN;
  }

  private static double number(KahluaTable values, String key) {
    return number(values.rawget(key));
  }

  private static boolean sameNumber(Object actual, double expected) {
    return actual instanceof Number n && n.doubleValue() == expected;
  }
}
