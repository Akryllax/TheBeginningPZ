package net.akr.scenario;

import java.util.*;
import net.akr.scenario.bridge.PrimitiveWrite;
import net.akr.scenario.protocol.NpcControl.FuturePlanGuard;
import net.akr.scenario.protocol.NpcControl.FuturePlanSignature;
import net.akr.scenario.protocol.NpcControl.Point;
import se.krka.kahlua.vm.KahluaTable;

/**
 * Admitted residents share independent bounded planner requests and completion delivery. Durable
 * state lives only in AKRResidents; this is a reconstructible observation adapter.
 */
final class ResidentPlannerBridge {
  record ResidentSample(long capturedAt, Map<Object, Object> resident) {
    ResidentSample {
      resident = Collections.unmodifiableMap(new LinkedHashMap<>(resident));
    }
  }

  static final ResidentReceipts outcomes = new ResidentReceipts();
  private static final Set<NativeResidentController> controllers = new LinkedHashSet<>();
  private static final Map<NativeResidentController, Long> sent = new IdentityHashMap<>();
  static String diagnostic = "not_started";
  private static final Map<Long, NativeResidentController> inFlight = new LinkedHashMap<>();
  private static final Map<Long, Long> submitted = new HashMap<>();
  static PlannerTransport navigationTransport;
  private static int dispatchCursor;
  private static long budgetRemaining;

  static void beginTick() {
    budgetRemaining = ResidentLimits.planningBudgetNanos;
  }

  static String workerMetrics() {
    return navigationTransport == null ? "unavailable" : navigationTransport.metrics();
  }

  static boolean available() {
    return budgetRemaining > 0;
  }

  static long deadline() {
    return System.nanoTime() + Math.max(0, budgetRemaining);
  }

  static void charge(long started) {
    budgetRemaining -= System.nanoTime() - started;
  }

  /** Game-thread-only, bounded read-only view of currently admitted controllers. */
  private static int debugCursor;

  static KahluaTable debugRows(int selected) {
    GameHooks.ownThread();
    var rows = zombie.Lua.LuaManager.platform.newTable();
    int i = 0;
    for (var c : controllers) {
      var summary = c.debugSnapshot(false);
      boolean detailed =
          selected == -2 && Math.floorMod(i - debugCursor, Math.max(1, controllers.size())) < 8
              || ((Number) summary.rawget("actor")).intValue() == selected;
      rows.rawset((double) ++i, detailed ? c.debugSnapshot(true) : summary);
    }
    if (selected == -2 && !controllers.isEmpty())
      debugCursor = (debugCursor + 8) % controllers.size();
    return rows;
  }

  static boolean pending() {
    return !inFlight.isEmpty() || incoming != null;
  }

  static boolean pending(NativeResidentController controller) {
    return inFlight.containsValue(controller);
  }

  private static PrimitiveWrite incoming;

  static void register(NativeResidentController c) {
    if (controllers.size() >= ResidentLimits.capacity)
      throw new IllegalStateException("resident_planner_budget");
    controllers.add(c);
  }

  static void unregister(NativeResidentController c) {
    controllers.remove(c);
    sent.remove(c);
    if (navigationTransport != null) {
      var resident = c.logical();
      if (resident.rawget("id") instanceof String id
          && resident.rawget("generation") instanceof Number generation)
        navigationTransport.cancelFuturePlan(id, generation.longValue());
    }
    inFlight
        .entrySet()
        .removeIf(
            e -> {
              if (e.getValue() != c) return false;
              submitted.remove(e.getKey());
              return true;
            });
  }

  static boolean active() {
    return !controllers.isEmpty() || !inFlight.isEmpty() || incoming != null;
  }

  private static double number(KahluaTable t, String k) {
    Object v = t.rawget(k);
    return v instanceof Number n ? n.doubleValue() : 0;
  }

  private static Map<Object, Object> point(KahluaTable t) {
    return new LinkedHashMap<>(
        Map.of("x", number(t, "x"), "y", number(t, "y"), "z", number(t, "z")));
  }

  private static Map<Object, Object> point(Point p) {
    return new LinkedHashMap<>(Map.of("x", p.getX(), "y", p.getY(), "z", (double) p.getZ()));
  }

  private static Map<Object, Object> signature(FuturePlanSignature s) {
    return new LinkedHashMap<>(
        Map.of(
            "resident_id", s.getResidentId(),
            "generation", (double) s.getGeneration(),
            "facts_revision", (double) s.getFactsRevision(),
            "plan_revision", (double) s.getPlanRevision(),
            "expected_origin", point(s.getExpectedOrigin()),
            "geometry_revision", (double) s.getGeometryRevision()));
  }

  private static Map<Object, Object> guard(FuturePlanGuard g) {
    return new LinkedHashMap<>(
        Map.of(
            "source", signature(g.getSource()),
            "predicted_terminal", signature(g.getPredictedTerminal()),
            "predecessor_action_id", g.getPredecessorActionId()));
  }

  private static Map<Object, Object> residentRow(NativeResidentController c) {
    var r = c.logical();
    var g = (KahluaTable) r.rawget("goalPlan");
    var row = new LinkedHashMap<Object, Object>();
    row.put("id", r.rawget("id"));
    row.put("generation", r.rawget("generation"));
    row.put("revision", number(g, "facts"));
    row.put("plan_revision", number(g, "revision"));
    row.put("position", c.actualPosition());
    row.put("home", point((KahluaTable) g.rawget("home")));
    row.put("health", c.health());
    row.put("materialized", true);
    row.put("infection", "healthy");
    var execution = new LinkedHashMap<Object, Object>();
    execution.put("routine_enabled", true);
    execution.put("requested_locomotion", "RUN".equals(g.rawget("locomotion")) ? 3d : 2d);
    execution.put("collect_item", Boolean.TRUE.equals(g.rawget("collectItem")));
    execution.put("routine_phase", number(g, "phase"));
    execution.put("activity", point((KahluaTable) g.rawget("activity")));
    if (g.rawget("steps") instanceof KahluaTable steps) {
      var milestones = new LinkedHashMap<Object, Object>();
      for (int index = 1; index <= 6; index++) {
        if (!(steps.rawget((double) index) instanceof KahluaTable step)) break;
        var milestone = new LinkedHashMap<Object, Object>();
        Object kind = step.rawget("kind");
        milestone.put("kind", "WALK".equals(kind) ? 2d : "REST".equals(kind) ? 4d : 1d);
        milestone.put("target", point((KahluaTable) step.rawget("target")));
        milestone.put(
            "locomotion",
            "RUN".equals(step.rawget("locomotion")) ? 3d : "WALK".equals(kind) ? 2d : 1d);
        milestone.put("wait_seconds", number(step, "waitSeconds"));
        if ("REST".equals(kind)) {
          Object targetId = step.rawget("targetId");
          if (!(targetId instanceof String)) targetId = step.rawget("target_id");
          milestone.put("target_id", Objects.toString(targetId, ""));
          Object duration = step.rawget("durationSeconds");
          if (!(duration instanceof Number)) duration = step.rawget("duration_seconds");
          milestone.put("duration_seconds", duration instanceof Number n ? n.doubleValue() : 0d);
        }
        milestones.put((double) index, milestone);
      }
      execution.put("routine_steps", milestones);
    }
    execution.put("goal", c.goal());
    execution.put("action_id", c.actionId());
    execution.put("status", c.executionStatus());
    execution.put("interrupt_reason", c.interruptReason());
    execution.put("route_revision", (double) c.routeRevision());
    execution.put("completed_edges", (double) c.completedEdges());
    execution.put("buffered_edges", (double) c.bufferedSteps());
    row.put("execution", execution);
    return row;
  }

  static ResidentSample sample(NativeResidentController controller, long now) {
    return new ResidentSample(now, residentRow(controller));
  }

  /** Submit a server-selected next outing against its predicted terminal state. */
  static long submitFuture(
      ResidentSample sample,
      FuturePlanGuard guard,
      Map<Object, Object> futureExecution,
      PlannerTransport transport,
      long now,
      java.util.function.LongSupplier sequence) {
    Objects.requireNonNull(sample);
    Objects.requireNonNull(guard);
    Objects.requireNonNull(futureExecution);
    Objects.requireNonNull(transport);
    if (!guard.hasSource() || !guard.hasPredictedTerminal()) return 0;
    var source = guard.getSource();
    var predicted = guard.getPredictedTerminal();
    var row = new LinkedHashMap<Object, Object>(sample.resident());
    if (!Objects.equals(row.get("id"), source.getResidentId())
        || ((Number) row.get("generation")).longValue() != source.getGeneration()
        || ((Number) row.get("revision")).longValue() != source.getFactsRevision()
        || ((Number) row.get("plan_revision")).longValue() != source.getPlanRevision()
        || !samePoint(row.get("position"), source.getExpectedOrigin())) return 0;
    row.put("revision", (double) predicted.getFactsRevision());
    row.put("plan_revision", (double) predicted.getPlanRevision());
    row.put("position", point(predicted.getExpectedOrigin()));
    var execution = new LinkedHashMap<Object, Object>();
    if (row.get("execution") instanceof Map<?, ?> currentExecution)
      currentExecution.forEach(execution::put);
    execution.putAll(futureExecution);
    execution.put("routine_enabled", true);
    execution.put("goal", "civilian_outing");
    execution.put("routine_phase", 0d);
    execution.put("status", "needs_plan");
    execution.put("action_id", "");
    row.put("execution", execution);
    long request = sequence.getAsLong();
    var batch = new LinkedHashMap<Object, Object>();
    batch.put("revision", (double) request);
    batch.put("online_players", 1d);
    batch.put("phase", "calm");
    batch.put("residents", new LinkedHashMap<>(Map.of(1d, row)));
    try {
      var requestFields = new LinkedHashMap<Object, Object>();
      requestFields.put("guard", guard(guard));
      requestFields.put("candidate", batch);
      return transport.submitFuturePlan(requestFields, now);
    } catch (RuntimeException error) {
      throw new IllegalArgumentException("Cannot construct future plan request", error);
    }
  }

  static PlannerTransport.FuturePlanReply pollFuture(
      PlannerTransport transport, String residentId, long generation, long expectedRequest) {
    return transport.pollFuturePlan(residentId, generation, expectedRequest);
  }

  static void cancelFuture(PlannerTransport transport, String residentId, long generation) {
    transport.cancelFuturePlan(residentId, generation);
  }

  private static boolean samePoint(Object value, Point expected) {
    if (!(value instanceof Map<?, ?> point)) return false;
    return point.get("x") instanceof Number x
        && point.get("y") instanceof Number y
        && point.get("z") instanceof Number z
        && x.doubleValue() == expected.getX()
        && y.doubleValue() == expected.getY()
        && z.intValue() == expected.getZ();
  }

  static void tick(PlannerTransport transport, long now, java.util.function.LongSupplier sequence) {
    if (navigationTransport != transport)
      transport.configureSpeculativeLimit(NativeRoutinePaths.settings.speculativeJobs());
    navigationTransport = transport;
    long chargedAt = System.nanoTime();
    long deadline = deadline();
    try {
      diagnostic = transport.health + ":" + transport.lastError + " flight=" + inFlight.size();
      if (incoming == null) {
        var response = transport.replies.poll();
        if (response != null) {
          var owner = inFlight.remove(response.request());
          submitted.remove(response.request());
          if (owner != null && controllers.contains(owner))
            incoming = new PrimitiveWrite(response.plans());
        }
      }
      if (incoming != null && incoming.step(deadline)) {
        if (incoming.result.rawget("plans") instanceof KahluaTable plans)
          for (int i = 1; i <= ResidentLimits.capacity; i++)
            if (plans.rawget((double) i) instanceof KahluaTable plan)
              for (var c : controllers)
                if (Objects.equals(c.logical().rawget("id"), plan.rawget("resident_id")))
                  c.acceptPlan(plan);
        incoming = null;
      }
      inFlight
          .entrySet()
          .removeIf(
              e -> {
                if (now - submitted.getOrDefault(e.getKey(), now) < 5_000_000_000L) return false;
                submitted.remove(e.getKey());
                return true;
              });
      if (!transport.health.equals("ready") || System.nanoTime() >= deadline) return;
      var candidates = new ArrayList<>(controllers);
      for (int n = 0; n < candidates.size() && System.nanoTime() < deadline; n++) {
        var c = candidates.get(Math.floorMod(dispatchCursor++, candidates.size()));
        if (pending(c)) continue;
        var r = c.logical();
        if (!(r.rawget("goalPlan") instanceof KahluaTable g)
            || !Boolean.TRUE.equals(r.rawget("planEnabled"))) continue;
        if ("complete".equals(g.rawget("status")) || !c.actionId().isEmpty()) continue;
        if (now - sent.getOrDefault(c, Long.MIN_VALUE / 2) < 1_000_000_000L) continue;
        var sample = sample(c, now);
        var row = new LinkedHashMap<Object, Object>(sample.resident());
        long request = sequence.getAsLong();
        var batch = new LinkedHashMap<Object, Object>();
        batch.put("revision", request);
        batch.put("online_players", 1d);
        batch.put("phase", "calm");
        batch.put("residents", new LinkedHashMap<>(Map.of(1d, row)));
        if (transport.observations.offer(
            new PlannerTransport.Sample(request, sample.capturedAt(), batch))) {
          sent.put(c, now);
          inFlight.put(request, c);
          submitted.put(request, now);
        }
      }
    } finally {
      charge(chargedAt);
    }
  }
}
