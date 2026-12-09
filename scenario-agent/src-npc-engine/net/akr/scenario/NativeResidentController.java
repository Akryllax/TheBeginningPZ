package net.akr.scenario;

import static net.akr.scenario.npc.core.CivilianNavigation.*;

import java.util.*;
import net.akr.scenario.npc.core.CivilianCombat;
import net.akr.scenario.npc.core.CivilianEscape;
import net.akr.scenario.npc.core.CivilianGeometryCache;
import net.akr.scenario.npc.core.CivilianGraphCapture;
import net.akr.scenario.npc.core.CivilianNavigationDiagnostics;
import net.akr.scenario.npc.core.CivilianPerception;
import net.akr.scenario.npc.core.CivilianPool;
import net.akr.scenario.npc.core.CivilianTraversal;
import se.krka.kahlua.vm.*;
import zombie.Lua.LuaManager;
import zombie.characters.*;
import zombie.inventory.types.HandWeapon;
import zombie.network.ServerMap;

/** Bounded server adapter for the same AKRResidents model used by detached tests. */
public final class NativeResidentController {
  private final CivilianPool<IsoPlayer> pool;
  private final NativeCivilianActors actors;
  private final CivilianPool.Token token;
  private final IsoPlayer body;
  private final KahluaTable model, resident;
  private final CivilianPerception perception;
  public final NativeCivilianCombat combat;
  public final NativeCivilianInjuries injuries;
  private final Map<String, Seen> seen = new HashMap<>();
  private long targetGeneration;

  private record Seen(IsoZombie body, long generation, long observed) {}

  private CivilianGraphCapture capture;
  private NativeStreamedPath streamed, streamedPreparation;
  private boolean streamedTried;
  private String queryStage = "IDLE";
  private CivilianEscape escape;
  private Search roam;
  private CivilianTraversal traversal;
  private NativeCivilianTraversal movementPort;
  private Result path, reply;
  private Key routeKey, searchKey;
  private long revision, mapRevision = 1, nextDecision;
  private Set<Tile> localBlockers = Set.of();
  private long localBlockersUntil;
  private boolean assessed, reachable, blocked, captureUnknown;
  private List<Tile> planningThreats = List.of();
  private Tile planningOrigin, planningGoal;
  public int decisions, defenses, completedAttacks, pathRequests, fleeRoutes;
  public double travelled;
  public final ProbeTiming work = new ProbeTiming(),
      perceptionWork = new ProbeTiming(),
      navigationWork = new ProbeTiming(),
      combatWork = new ProbeTiming(),
      injuryWork = new ProbeTiming(),
      decisionWork = new ProbeTiming();
  public final ProbeTiming courtesyWork = new ProbeTiming();
  private long pathRequestedAt;
  private boolean nativeRoutineRouting, nativeRoutePending;
  private long pathProgress;
  private int lastCaptureNodes;
  private boolean capturedGoalPrefix;
  private final net.akr.scenario.npc.core.CivilianRoutePreparation prepared =
      new net.akr.scenario.npc.core.CivilianRoutePreparation(NativeRoutinePaths.settings);
  private net.akr.scenario.npc.core.CivilianRoutePreparation.Leg preparing;
  private Key preparationKey;
  private long preparationSequence;
  private long courtesyWaitingId;
  private int courtesyAccepted, courtesyCompletions;
  private double courtesyDistance;
  private String courtesyDiagnostic = "idle";
  private final Map<String, NativeResidentActivities.Seat> seats = new LinkedHashMap<>();
  private final NativeResidentRest rest = new NativeResidentRest();
  private NativeResidentRest.Status restStatus;
  private final NativeResidentFuturePlans futurePlans =
      new NativeResidentFuturePlans(this, ResidentLimits.planPrefetchDepth);

  /** Bind an exact household furniture reference, never a pointer supplied by the worker. */
  void bindSeat(NativeResidentActivities.Seat seat) {
    if (!seats.containsKey(seat.id()) && seats.size() >= 16)
      throw new IllegalStateException("resident_seat_catalogue_limit");
    seats.put(seat.id(), seat);
  }

  long geometryRevisionForPlans() {
    return mapRevision;
  }

  void configureFutureOutings(
      java.util.function.IntFunction<List<net.akr.scenario.npc.core.StreetRoutine.Step>> factory) {
    futurePlans.configure(factory);
  }

  NativeResidentRest.Status nativeRestStatus() {
    return restStatus;
  }

  private void advanceRest(long now, boolean interrupted) {
    var action = currentAction();
    if (action == null || !"REST".equals(action.rawget("kind"))) {
      if (restStatus != null && restStatus.held()) restStatus = rest.interrupt("action_replaced");
      return;
    }
    if (!admitRoutine()) return;
    String target = Objects.toString(action.rawget("targetId"), "");
    var seat = seats.get(target);
    var furniture = seat != null && seat.valid() ? seat.object() : null;
    restStatus =
        rest.tick(
            body,
            token.resident(),
            token.residentGeneration(),
            actionId(),
            target,
            furniture,
            seat == null ? 0 : seat.generation(),
            action.rawget("durationSeconds") instanceof Number seconds ? seconds.intValue() : 30,
            interrupted ? "danger_or_injury" : "",
            now,
            this::stop);
    if (restStatus.state().equals("uncertain"))
      throw new IllegalStateException("rest_native_uncertain:" + restStatus.reason());
  }

  private final CivilianNavigationDiagnostics navigationDiagnostics =
      new CivilianNavigationDiagnostics();

  private void rejectedRoute(
      String reason, List<net.akr.scenario.npc.core.CivilianPathRequests.Point> points) {
    var tiles = new ArrayList<Tile>();
    for (var point : points) {
      tiles.add(
          new Tile(
              (int) Math.floor(point.x()),
              (int) Math.floor(point.y()),
              (int) Math.floor(point.z())));
      if (tiles.size() == 128) break;
    }
    long now = System.nanoTime();
    navigationDiagnostics.record(
        new CivilianNavigationDiagnostics.Rejection(
            now, queryStage, reason, "none", planningGoal, null, null, tiles),
        now);
  }

  private final net.akr.scenario.npc.core.CivilianPerceptionLatch perceptionLatch =
      new net.akr.scenario.npc.core.CivilianPerceptionLatch();
  public int preparationHits, preparationDiscards;
  private int nativeRoutes, rejectedNativeRoutes, groundAlternatives;
  private final Set<Action> pendingTraversal = EnumSet.noneOf(Action.class);
  private final ProbeTiming nativeQueue = new ProbeTiming();

  String routineNavigationSummary() {
    return "query="
        + queryStage
        + " target="
        + planningGoal
        + " path_progress="
        + pathProgress
        + " capture="
        + (capture == null
            ? "none"
            : "active:used="
                + lastCaptureNodes
                + ":limited="
                + capture.limited()
                + ":unknown="
                + capture.unknown())
        + " native="
        + nativeRoutes
        + " rejected="
        + rejectedNativeRoutes
        + " ground_alternatives="
        + groundAlternatives
        + " pending_actions="
        + pendingTraversal
        + " queue_p95_ms="
        + nativeQueue.percentile(.95)
        + " prefetch_depth="
        + NativeRoutinePaths.settings.depth()
        + " preparation_hits="
        + preparationHits
        + " preparation_discards="
        + preparationDiscards
        + " courtesy="
        + courtesyAccepted
        + "/"
        + courtesyCompletions
        + " courtesy_reason="
        + courtesyDiagnostic
        + " displacement="
        + courtesyDistance
        + " "
        + futurePlans.summary();
  }

  private NativeItemCollection collection;

  /** Bind one exact native inventory operation before the resident receives its first plan. */
  void collectAtActivity(NativeItemCollection operation) {
    var goal = goalPlan();
    if (goal == null || currentAction() != null)
      throw new IllegalStateException("collection_plan_already_started");
    collection = Objects.requireNonNull(operation);
    goal.rawset("collectItem", true);
  }

  /** Opt in to whole-route native planning while retaining bounded local execution windows. */
  void nativeRoutineRouting() {
    nativeRoutineRouting = true;
  }

  /** Assign a one-way goal before any proposal or action has been committed. */
  void assignTravel(Tile destination, String gait) {
    call(
        "assignTravel",
        resident,
        point(destination.x() + .5, destination.y() + .5, destination.z()),
        gait);
    nativeRoutineRouting();
  }

  /**
   * Start the next bounded outing only at an idle action boundary, after delivery is acknowledged.
   */
  boolean outingReady() {
    var g = goalPlan();
    return state().equals("IDLE")
        && g != null
        && ("complete".equals(g.rawget("status"))
            || ((Number) g.rawget("revision")).longValue() == 0)
        && !ResidentPlannerBridge.outcomes.owns(token.resident());
  }

  void assignOuting(List<net.akr.scenario.npc.core.StreetRoutine.Step> steps) {
    if (!outingReady()) throw new IllegalStateException("outing_not_settled");
    String completed = "";
    var previous = goalPlan();
    if (previous != null
        && "complete".equals(previous.rawget("status"))
        && previous.rawget("actions") instanceof KahluaTable actions) {
      for (int i = 1; i <= 6; i++)
        if (actions.rawget((double) i) instanceof KahluaTable action)
          completed = Objects.toString(action.rawget("id"), "");
    }
    stop();
    var values = table();
    for (int i = 0; i < steps.size(); i++) {
      var step = steps.get(i);
      var value = table();
      value.rawset("kind", step.kind());
      value.rawset("target", point(step.at().x() + .5, step.at().y() + .5, step.at().z()));
      value.rawset("locomotion", step.gait());
      value.rawset("waitSeconds", step.waitSeconds());
      if (step.kind().equals("REST")) {
        value.rawset("targetId", step.targetId());
        value.rawset("durationSeconds", (double) step.durationSeconds());
      }
      values.rawset((double) i + 1, value);
    }
    call("assignOuting", resident, values);
    nativeRoutineRouting();
    futurePlans.assigned(steps, completed, System.nanoTime());
  }

  /** Exercise the same Lua fallback used during worker absence in a native fixture. */
  void useLocalPlan() {
    call("fallbackPlan", resident);
  }

  /** A held controller has a committed action and checked execution window ready to release. */
  boolean movementReady() {
    return state().equals("WALK")
        && currentAction() != null
        && bufferedSteps() > 0
        && traversal != null
        && traversal.view().phase() == CivilianTraversal.Phase.RUNNING;
  }

  private int captureRadius;
  private final CivilianGeometryCache geometry;
  private final ArrayDeque<String> transitions = new ArrayDeque<>();
  private String traceSignature = "", lastInterrupt = "";
  private long executedEdges;
  private boolean wasReacting;
  public int pauses, resumes, routeReplacements;
  private Result committed;

  /** Detached bounded diagnostic data, generated only for an authorized subscriber. */
  KahluaTable debugSnapshot(boolean detailed) {
    long now = System.nanoTime();
    var row = table();
    row.rawset("actor", (double) token.slot());
    row.rawset("generation", (double) token.generation());
    row.rawset("id", token.resident());
    row.rawset("state", state());
    row.rawset("pathStage", queryStage);
    row.rawset("worker", ResidentPlannerBridge.workerMetrics());
    row.rawset("gait", gait());
    row.rawset("execution", executionStatus());
    row.rawset("goal", goal());
    row.rawset("action", actionId());
    row.rawset("revision", (double) revision);
    row.rawset("geometry", (double) mapRevision);
    var logicalPlan = goalPlan();
    row.rawset("planRevision", logicalPlan == null ? 0d : logicalPlan.rawget("revision"));
    row.rawset("buffered", (double) bufferedSteps());
    row.rawset("completed", (double) executedEdges);
    row.rawset("reason", diagnosticReason());
    var blockedDetail = blockedDetail(now);
    if (blockedDetail != null) row.rawset("blockedDetail", blockedDetail);
    row.rawset("depth", (double) NativeRoutinePaths.settings.depth());
    row.rawset("courtesyAccepted", (double) courtesyAccepted);
    row.rawset("courtesyCompleted", (double) courtesyCompletions);
    row.rawset("courtesyDistance", courtesyDistance);
    row.rawset("courtesyPending", NativeResidentCourtesy.pending(this));
    row.rawset("courtesyActive", NativeResidentCourtesy.active(this));
    row.rawset("courtesyReason", courtesyDiagnostic);
    row.rawset("nextPlan", futurePlans.summary());
    if (restStatus != null) {
      var activity = table();
      activity.rawset("kind", "REST");
      activity.rawset("phase", restStatus.phase());
      activity.rawset("state", restStatus.state());
      activity.rawset("reason", restStatus.reason());
      activity.rawset("target", restStatus.targetId());
      row.rawset("activity", activity);
    }
    row.rawset("hits", (double) preparationHits);
    row.rawset("discards", (double) preparationDiscards);
    var future = table();
    int fi = 0, geometryBudget = 128;
    for (var e : prepared.entries()) {
      var leg = table();
      leg.rawset("action", e.leg().action());
      leg.rawset("status", e.status());
      leg.rawset("reason", e.reason());
      leg.rawset("index", (double) ++fi);
      leg.rawset(
          "target", point(e.leg().goal().x() + .5, e.leg().goal().y() + .5, e.leg().goal().z()));
      int shown = Math.min(geometryBudget, Math.min(64, e.route().size()));
      if (detailed) leg.rawset("route", debugRoute(e.route(), shown));
      geometryBudget -= shown;
      leg.rawset("truncated", e.route().size() > shown);
      future.rawset((double) fi, leg);
    }
    row.rawset("future", future);
    if (detailed) {
      row.rawset(
          "route",
          traversal == null ? table() : debugRoute(traversal.acceptedRoute().route(), 128));
      row.rawset("edge", traversal == null ? 0d : (double) traversal.view().step());
      var g = goalPlan();
      if (g != null && g.rawget("actions") instanceof KahluaTable actions) {
        var copy = table();
        for (int j = 1; j <= 6; j++) {
          if (!(actions.rawget((double) j) instanceof KahluaTable a)) break;
          var ca = table();
          ca.rawset("id", a.rawget("id"));
          ca.rawset("kind", a.rawget("kind"));
          ca.rawset("locomotion", a.rawget("locomotion"));
          copy.rawset((double) j, ca);
        }
        row.rawset("actions", copy);
        row.rawset("cursor", g.rawget("cursor"));
      }
      row.rawset("source", planSource());
      var rejected = table();
      int ri = 0;
      for (var r : navigationDiagnostics.history(now)) {
        var j = table();
        j.rawset("stage", r.stage());
        j.rawset("reason", r.reason());
        j.rawset("obstacle", r.obstacle());
        j.rawset("ageMs", Math.max(0, now - r.atNanos()) / 1e6);
        if (r.goal() != null)
          j.rawset("goal", point(r.goal().x() + .5, r.goal().y() + .5, r.goal().z()));
        if (r.failedEdge() != null) {
          var edge = table();
          edge.rawset("from", point(r.from().x() + .5, r.from().y() + .5, r.from().z()));
          edge.rawset("to", point(r.to().x() + .5, r.to().y() + .5, r.to().z()));
          j.rawset("failedEdge", edge);
        }
        var points = table();
        int pi = 0;
        for (var p : r.excerpt())
          points.rawset((double) ++pi, point(p.x() + .5, p.y() + .5, p.z()));
        j.rawset("route", points);
        rejected.rawset((double) ++ri, j);
      }
      row.rawset("rejections", rejected);
    }
    return row;
  }

  private String diagnosticReason() {
    if (state().equals("BLOCKED")
        || traversal != null && traversal.view().phase() == CivilianTraversal.Phase.BLOCKED)
      return blockedReasonText(blockedDetail(System.nanoTime()));
    if (movementPort != null && !movementPort.avoidanceReason().isEmpty())
      return movementPort.avoidanceReason();
    if (!lastInterrupt.isBlank()) return lastInterrupt;
    return Objects.toString(resident.rawget("reason"), "");
  }

  private KahluaTable blockedDetail(long now) {
    boolean blockedNow =
        state().equals("BLOCKED")
            || traversal != null && traversal.view().phase() == CivilianTraversal.Phase.BLOCKED;
    if (!blockedNow) return null;

    var history = navigationDiagnostics.history(now);
    CivilianNavigationDiagnostics.Rejection latest = history.isEmpty() ? null : history.getLast();
    Tile from = null, to = null;
    String traversalReason = "none";
    if (traversal != null && traversal.view().phase() == CivilianTraversal.Phase.BLOCKED) {
      traversalReason = boundedText(traversal.view().reason(), 128, "unknown");
      var route = traversal.acceptedRoute().route();
      int edge = traversal.view().step();
      if (edge > 0 && edge < route.size()) {
        from = route.get(edge - 1).at();
        to = route.get(edge).at();
      }
    }
    if ((from == null || to == null) && latest != null && latest.failedEdge() != null) {
      from = latest.from();
      to = latest.to();
    }
    String movementFailure = boundedText(actors.movementFailure(body), 128, "none");
    String avoidance =
        movementPort == null ? "" : boundedText(movementPort.avoidanceReason(), 128, "");
    String obstacle =
        !avoidance.isBlank()
            ? avoidance
            : !movementFailure.equals("none")
                ? movementFailure
                : !traversalReason.equals("none") ? traversalReason : "unknown";
    String stage =
        traversal != null && traversal.view().phase() == CivilianTraversal.Phase.BLOCKED
            ? "EXECUTION"
            : boundedText(queryStage, 64, "MODEL");
    String wait =
        NativeResidentCourtesy.active(this)
            ? "courtesy_active"
            : NativeResidentCourtesy.pending(this)
                ? "courtesy_pending"
                : streamed != null
                    ? boundedText(streamed.stage(), 64, "path_pending")
                    : bufferedSteps() == 0 ? "no_buffered_route" : "none";
    String recovery =
        !lastInterrupt.isBlank()
            ? boundedText(lastInterrupt, 128, "unknown")
            : !traversalReason.equals("none")
                ? traversalReason
                : boundedText(Objects.toString(resident.rawget("reason"), ""), 128, "model_repath");
    Tile failedGoal = planningGoal != null ? planningGoal : latest == null ? null : latest.goal();
    var detail = table();
    detail.rawset("stage", stage);
    detail.rawset("edgeText", from == null ? "none" : from + ">" + to);
    detail.rawset("obstacle", obstacle);
    detail.rawset("wait", wait);
    detail.rawset("recovery", recovery);
    detail.rawset("movementFailure", movementFailure);
    detail.rawset("traversalReason", traversalReason);
    if (from != null && to != null) {
      var edge = table();
      edge.rawset("from", point(from.x() + .5, from.y() + .5, from.z()));
      edge.rawset("to", point(to.x() + .5, to.y() + .5, to.z()));
      detail.rawset("edge", edge);
    }
    if (failedGoal != null)
      detail.rawset("failedGoal", point(failedGoal.x() + .5, failedGoal.y() + .5, failedGoal.z()));
    return detail;
  }

  private static String blockedReasonText(KahluaTable detail) {
    if (detail == null)
      return "BLOCKED stage=unknown edge=none obstacle=unknown wait=unknown recovery=unknown";
    return "BLOCKED stage="
        + Objects.toString(detail.rawget("stage"), "unknown")
        + " edge="
        + Objects.toString(detail.rawget("edgeText"), "none")
        + " obstacle="
        + Objects.toString(detail.rawget("obstacle"), "unknown")
        + " wait="
        + Objects.toString(detail.rawget("wait"), "unknown")
        + " recovery="
        + Objects.toString(detail.rawget("recovery"), "unknown")
        + " movementFailure="
        + Objects.toString(detail.rawget("movementFailure"), "none")
        + " traversalReason="
        + Objects.toString(detail.rawget("traversalReason"), "none");
  }

  private static String boundedText(String value, int maximum, String fallback) {
    if (value == null || value.isBlank()) return fallback;
    return value.substring(0, Math.min(maximum, value.length()));
  }

  private KahluaTable debugRoute(List<Step> steps, int limit) {
    var out = table();
    int i = 0;
    for (var s : steps) {
      if (i >= limit) break;
      var p = point(s.at().x() + .5, s.at().y() + .5, s.at().z());
      p.rawset("kind", s.action().name());
      out.rawset((double) ++i, p);
    }
    return out;
  }

  public List<String> trace() {
    return List.copyOf(transitions);
  }

  public String goal() {
    return resident.rawget("goalPlan") instanceof KahluaTable g
        ? Objects.toString(g.rawget("goal"), "")
        : "";
  }

  public String planSource() {
    return resident.rawget("goalPlan") instanceof KahluaTable g
        ? Objects.toString(g.rawget("source"), "")
        : "";
  }

  public double health() {
    return body.getBodyDamage().getHealth();
  }

  public List<String> wireTrace() {
    var all = trace();
    return all.subList(Math.max(0, all.size() - 6), all.size()).stream()
        .map(s -> s.substring(0, Math.min(240, s.length())))
        .toList();
  }

  public String perceptionDiagnostic() {
    return perception.diagnostic(System.nanoTime());
  }

  public String gait() {
    return actors.gait(body);
  }

  public double speed() {
    return actors.commandedSpeed(body);
  }

  public String nativeState() {
    return body.getCurrentStateName();
  }

  public String interruptReason() {
    if (state().equals("BLOCKED")
        || traversal != null && traversal.view().phase() == CivilianTraversal.Phase.BLOCKED)
      return blockedReasonText(blockedDetail(System.nanoTime()));
    return lastInterrupt;
  }

  /** Recent rejection records for REST/debug consumers; entries expire after thirty seconds. */
  public List<CivilianNavigationDiagnostics.Rejection> navigationFailureHistory(long now) {
    return navigationDiagnostics.history(now);
  }

  /** Directed failed edges for the current captured geometry revision. */
  public List<CivilianNavigationDiagnostics.FailedEdge> navigationFeedbackEdges(long now) {
    return navigationDiagnostics.failedEdges(mapRevision, now);
  }

  /** Whether this exact actor-generation/map/origin/goal retry has reached its failure limit. */
  public boolean navigationRetrySuppressed(Tile origin, Tile goal, long now) {
    return navigationDiagnostics.retrySuppressed(token, mapRevision, origin, goal, now);
  }

  private void trace(long now, String reason) {
    String state =
        reason
            + " state="
            + state()
            + " avoid="
            + (movementPort == null ? "" : movementPort.avoidanceReason())
            + " native="
            + body.getCurrentStateName()
            + " hit="
            + body.getHitReaction()
            + " locked="
            + body.getIgnoreMovement()
            + " floor="
            + body.isOnFloor()
            + " grapple="
            + body.isGrappling()
            + " gait="
            + gait()
            + " route="
            + (routeKey == null ? 0 : routeKey.actionRevision())
            + " collision="
            + actors.movementFailure(body);
    if (state.equals(traceSignature)) return;
    traceSignature = state;
    if (transitions.size() == 32) transitions.removeFirst();
    transitions.addLast(now + " " + state + " xy=" + body.getX() + "," + body.getY());
  }

  private final net.akr.scenario.npc.core.StreetProgress streetProgress =
      new net.akr.scenario.npc.core.StreetProgress(ResidentLimits.streetStallSeconds);

  /** Deadline uses actual movement and committed milestones; retries do not reset it. */
  boolean outingStalled(long now) {
    var goal = (KahluaTable) logical().rawget("goalPlan");
    var actions = (KahluaTable) goal.rawget("actions");
    Object action = actions.rawget(goal.rawget("cursor"));
    boolean waiting = action instanceof KahluaTable row && "WAIT".equals(row.rawget("kind"));
    return streetProgress.stalled(
        now, body.getX(), body.getY(), ((Number) goal.rawget("phase")).intValue(), waiting);
  }

  KahluaTable logical() {
    return resident;
  }

  Map<Object, Object> actualPosition() {
    return Map.of("x", (double) body.getX(), "y", (double) body.getY(), "z", (double) body.getZ());
  }

  CivilianPool.Token courtesyToken() {
    return token;
  }

  IsoPlayer courtesyBody() {
    return body;
  }

  NativeCivilianActors courtesyActors() {
    return actors;
  }

  boolean courtesyOwnsBody() {
    return !terminal && pool.body(token) == body && !body.isDead();
  }

  Key courtesyRoute() {
    return routeKey;
  }

  int courtesyStep() {
    return traversal == null ? 0 : traversal.view().step();
  }

  boolean courtesyCanRequest() {
    KahluaTable action = currentAction();
    return courtesyOwnsBody()
        && !fixtureMovementHold
        && !stationaryDefenseFixture
        && !combat.action.busy()
        && !injuries.reacting(System.nanoTime())
        && Set.of("IDLE", "WALK").contains(state())
        && action != null
        && ("WALK".equals(action.rawget("kind"))
            || "REST".equals(action.rawget("kind"))
                && restStatus != null
                && restStatus.actionId().equals(actionId())
                && restStatus.phase().equals("approach"))
        && traversal != null
        && traversal.view().phase() == CivilianTraversal.Phase.BLOCKED
        && movementPort != null
        && movementPort.avoidanceReason().startsWith("yield_body:")
        && routeKey != null;
  }

  /** A stopped walking action can yield without abandoning its durable goal or cursor. */
  boolean courtesyBlockedPath() {
    var action = currentAction();
    return action != null
        && "WALK".equals(action.rawget("kind"))
        && (NativeResidentCourtesy.active(this)
            || state().equals("BLOCKED")
            || traversal != null && traversal.view().phase() == CivilianTraversal.Phase.BLOCKED
            || state().equals("WALK")
                && actors.commandedSpeed(body) <= .01
                && movementPort != null
                && movementPort.avoidanceReason().startsWith("yield_"));
  }

  boolean courtesyCanReceive(long now, boolean reacting, boolean threatObserved, boolean online) {
    if (!courtesyOwnsBody()
        || !online
        || reacting
        || wasReacting
        || fixtureMovementHold
        || stationaryDefenseFixture
        || combat.action.busy()
        || injuries.reacting(now)
        || !Set.of("IDLE", "WALK", "BLOCKED").contains(state())
        || threatObserved
        || hasFreshThreat(now)) return false;
    if (traversal != null && traversal.view().phase() == CivilianTraversal.Phase.UNRESOLVED)
      return false;
    boolean stoppedPath = courtesyBlockedPath();
    if (state().equals("BLOCKED") && !stoppedPath) return false;
    if (state().equals("WALK") && bufferedSteps() != 0 && !stoppedPath) return false;
    if (stoppedPath && !NativeResidentCourtesy.active(this) && actors.commandedSpeed(body) > .01)
      return false;
    boolean noActiveTraversal =
        traversal == null
            || traversal.view().phase() != CivilianTraversal.Phase.RUNNING
                && traversal.view().phase() != CivilianTraversal.Phase.UNRESOLVED;
    return (noActiveTraversal || stoppedPath)
        && (movementPort == null
            || !movementPort.nativeActionActive()
            || stoppedPath && movementPort.interruptibleWalkingWait());
  }

  boolean courtesyCanContinue(long now, boolean reacting, String capturedAction, boolean online) {
    return actionId().equals(capturedAction) && courtesyCanReceive(now, reacting, false, online);
  }

  String courtesyAbortReason(long now, boolean reacting, boolean online) {
    if (hasFreshThreat(now)) return "courtesy_threat_veto";
    if (reacting || wasReacting || injuries.reacting(now)) return "courtesy_injury";
    if (combat.action.busy()) return "courtesy_combat";
    if (fixtureMovementHold || stationaryDefenseFixture) return "fixture_hold";
    if (!online) return "controller_stopped";
    if (!courtesyOwnsBody()) return "controller_unregistered";
    return "courtesy_aborted";
  }

  private boolean hasFreshThreat(long now) {
    for (Seen threat : seen.values())
      if (now - threat.observed() <= 500_000_000L && !threat.body().isDead()) return true;
    return false;
  }

  boolean courtesyRequestCurrent(net.akr.scenario.npc.core.CivilianCourtesyLedger.Request request) {
    if (!request.requester().equals(token)
        || !courtesyOwnsBody()
        || !state().equals("WALK")
        || wasReacting
        || injuries.reacting(System.nanoTime())
        || combat.action.busy()
        || fixtureMovementHold
        || stationaryDefenseFixture
        || hasFreshThreat(System.nanoTime())
        || revision != request.routeRevision()
        || routeKey == null
        || routeKey.actionRevision() != request.routeRevision()
        || !actionId().equals(request.actionId())
        || traversal == null
        || Math.abs(body.getZ() - request.z()) > .3
        || Math.hypot(body.getX() - request.requesterX(), body.getY() - request.requesterY()) > .2)
      return false;
    var view = traversal.view();
    return view.key() != null
        && view.key().actor().equals(token)
        && view.key().actionRevision() == request.routeRevision()
        && view.step() == request.routeStep()
        && view.phase() == CivilianTraversal.Phase.BLOCKED;
  }

  void courtesyWaiting(net.akr.scenario.npc.core.CivilianCourtesyLedger.Request request) {
    courtesyWaitingId = request.id();
    courtesyDiagnostic = "courtesy_pending";
  }

  void courtesyIntentStarted() {
    // The route and speculative suffix belong to the previous physical origin; cancel only
    // reconstructible work. The durable Lua action, target and cursor remain untouched.
    // A blocked walking edge may still be RUNNING while its port physically waits.
    // Cancel only that reconstructible physical route before the courtesy port takes over.
    if (traversal != null && actors.commandedSpeed(body) <= .01) {
      traversal.cancel();
      if (traversal.view().phase() == CivilianTraversal.Phase.UNRESOLVED)
        throw new IllegalStateException("courtesy_walk_stop_unconfirmed");
      committed = null;
    }
    discardPreparation();
    clearCandidate();
  }

  void courtesyAccepted() {
    courtesyAccepted++;
  }

  void courtesyMoved(double distance, String reason) {
    if (Double.isFinite(distance) && distance > .001) courtesyDistance += distance;
    if (reason != null && reason.startsWith("courtesy_")) courtesyDiagnostic = reason;
  }

  void courtesyReason(String reason) {
    courtesyDiagnostic = Objects.toString(reason, "courtesy_unknown");
  }

  void courtesyFinished(double distance, boolean moved, String reason, boolean started) {
    courtesyDiagnostic = Objects.toString(reason, "courtesy_finished");
    if (started) {
      if (moved && distance > .05) courtesyCompletions++;
      if (!courtesyInterrupt(reason)) blocked = true;
    }
  }

  void courtesyRequestFinished(
      net.akr.scenario.npc.core.CivilianCourtesyLedger.Request request,
      boolean displaced,
      boolean moved,
      String reason,
      long now) {
    if (!request.requester().equals(token) || !courtesyOwnsBody()) return;
    if (courtesyWaitingId != request.id()) return;
    courtesyWaitingId = 0;
    if ("controller_stopped".equals(reason) || "controller_unregistered".equals(reason)) return;
    if (displaced) {
      discardPreparation();
      clearCandidate();
      localBlockers = Set.of();
      localBlockersUntil = 0;
    }
    if (!courtesyInterrupt(reason)) blocked = true;
    courtesyDiagnostic = Objects.toString(reason, "courtesy_finished");
  }

  String courtesyDiagnostic() {
    return courtesyDiagnostic;
  }

  int courtesyCompletions() {
    return courtesyCompletions;
  }

  int courtesyAcceptedCount() {
    return courtesyAccepted;
  }

  double courtesyDistance() {
    return courtesyDistance;
  }

  boolean courtesyActive() {
    return NativeResidentCourtesy.active(this);
  }

  boolean courtesyPending() {
    return NativeResidentCourtesy.pending(this);
  }

  private static boolean courtesyInterrupt(String reason) {
    return reason != null
        && (reason.startsWith("courtesy_threat")
            || reason.startsWith("courtesy_injury")
            || reason.startsWith("courtesy_combat")
            || reason.startsWith("fixture_hold")
            || reason.startsWith("controller_stopped")
            || reason.startsWith("controller_unregistered"));
  }

  private KahluaTable goalPlan() {
    return resident.rawget("goalPlan") instanceof KahluaTable g ? g : null;
  }

  private KahluaTable currentAction() {
    var g = goalPlan();
    return g != null
            && g.rawget("actions") instanceof KahluaTable actions
            && actions.rawget(g.rawget("cursor")) instanceof KahluaTable a
        ? a
        : null;
  }

  String actionId() {
    var a = currentAction();
    return a == null ? "" : Objects.toString(a.rawget("id"), "");
  }

  String executionStatus() {
    var g = goalPlan();
    if (g != null && "complete".equals(g.rawget("status"))) return "completed";
    if (Set.of("TERMINAL", "UNRESOLVED").contains(state())) return "failed";
    if (wasReacting || Set.of("FLEE", "DEFEND", "RECOVER").contains(state())) return "paused";
    if (state().equals("BLOCKED")) return "blocked";
    if (actionId().isEmpty()) return "needs_plan";
    return state().equals("WALK") && bufferedSteps() == 0 ? "waiting_path" : "executing";
  }

  private boolean admitRoutine() {
    collectOutcomes();
    var g = goalPlan();
    var a = currentAction();
    if (g == null
        || a == null
        || g.rawget("outcomes") instanceof KahluaTable pending && pending.rawget(1d) != null)
      return false;
    return ResidentPlannerBridge.outcomes.reserve(
        new ResidentReceipts.Key(
            token.resident(),
            token.residentGeneration(),
            ((Number) g.rawget("revision")).longValue(),
            actionId()));
  }

  private void collectOutcomes() {
    var g = goalPlan();
    if (g == null
        || !(g.rawget("outcomes") instanceof KahluaTable pending)
        || pending.rawget(1d) == null) return;
    var retained = table();
    int index = 0;
    for (int i = 1; i <= 6; i++)
      if (pending.rawget((double) i) instanceof KahluaTable row) {
        var key =
            new ResidentReceipts.Key(
                token.resident(),
                ((Number) row.rawget("generation")).longValue(),
                ((Number) row.rawget("planRevision")).longValue(),
                (String) row.rawget("action"));
        if (ResidentPlannerBridge.outcomes.reserve(key))
          ResidentPlannerBridge.outcomes.finish(
              key, (String) row.rawget("state"), (String) row.rawget("reason"));
        else retained.rawset((double) ++index, row);
      }
    g.rawset("outcomes", retained);
  }

  /** Accept a newer detached long-horizon plan while the current action remains engine-safe. */
  void acceptPlan(KahluaTable plan) {
    if (terminal || body.isDead() || pool.body(token) != body) return;
    var result = call("acceptPlan", resident, plan);
    System.out.println(
        "[ResidentPlan] "
            + resident.rawget("id")
            + " accepted="
            + result.rawget("accepted")
            + " reason="
            + result.rawget("reason"));
  }

  private boolean routeSafe(long now) {
    if (traversal == null
        || committed == null
        || traversal.view().phase() != CivilianTraversal.Phase.RUNNING) return false;
    int first = traversal.view().step(), end = Math.min(committed.route().size(), first + 8);
    for (Seen threat : seen.values())
      if (now - threat.observed() < 500_000_000L && !threat.body().isDead()) {
        double
            near =
                Math.hypot(body.getX() - threat.body().getX(), body.getY() - threat.body().getY()),
            minimum = Math.min(1.5, near);
        for (int i = first; i < end; i++) {
          Tile t = committed.route().get(i).at();
          if (t.z() == (int) threat.body().getZ()
              && Math.hypot(t.x() + .5 - threat.body().getX(), t.y() + .5 - threat.body().getY())
                  < minimum) return false;
        }
      }
    return true;
  }

  /** Feed a newly blocked native static edge into bounded future searches. */
  private void recordExecutionCollision(long now) {
    if (traversal == null || traversal.view().phase() != CivilianTraversal.Phase.BLOCKED) return;
    var route = traversal.acceptedRoute().route();
    int edgeIndex = traversal.view().step() - 1;
    if (edgeIndex < 0 || edgeIndex + 1 >= route.size()) return;
    Tile from = route.get(edgeIndex).at(), to = route.get(edgeIndex + 1).at();
    String movementFailure = actors.movementFailure(body);
    String traversalReason = traversal.view().reason();
    var passage = NativeCivilianGeometry.classify(body, from, to);
    if (passage.reason().equals("unloaded")) return;
    boolean nativeCollision =
        movementFailure.startsWith("native_collision:")
            || movementFailure.equals("native_line_or_floor");
    boolean changedStaticEdge =
        traversalReason.equals("changed_obstacle")
            && !passage.permitted()
            && !passage.reason().equals("unloaded");
    if (!nativeCollision && !changedStaticEdge) return;
    String obstacle =
        !passage.reason().isBlank()
            ? passage.reason()
            : movementFailure.startsWith("native_collision:")
                ? "native_collision"
                : "native_line_or_floor";
    String reason =
        "traversal="
            + boundedText(traversalReason, 128, "blocked")
            + ";movement="
            + boundedText(movementFailure, 128, "none");
    navigationDiagnostics.recordStaticCollision(
        token,
        mapRevision,
        tile(),
        planningGoal,
        from,
        to,
        obstacle,
        reason,
        route.stream().map(Step::at).toList(),
        edgeIndex,
        now);
    discardPreparation();
  }

  public double pathAgeMs(long now) {
    return capture != null || escape != null || roam != null ? (now - pathRequestedAt) / 1e6 : 0;
  }

  public NativeResidentController(
      CivilianPool<IsoPlayer> pool,
      NativeCivilianActors actors,
      CivilianPool.Token token,
      Tile anchor) {
    this(pool, actors, token, anchor, token.slot());
  }

  public NativeResidentController(
      CivilianPool<IsoPlayer> pool,
      NativeCivilianActors actors,
      CivilianPool.Token token,
      Tile anchor,
      long seed) {
    this.pool = pool;
    this.actors = actors;
    this.token = token;
    body = Objects.requireNonNull(pool.body(token));
    if (!(LuaManager.env.rawget("AKRResidentModel") instanceof KahluaTable m))
      throw new IllegalStateException("resident_model_not_registered");
    model = m;
    var anchors = table();
    anchors.rawset(1d, point(anchor.x() + .5, anchor.y() + .5, anchor.z()));
    if (LuaManager.env.rawget("AKRResidentState") instanceof KahluaTable saved)
      resident =
          call(
              "bind",
              saved,
              token.resident(),
              (double) (Math.floorMod(seed, 2147483646L) + 1),
              position(),
              anchors,
              (double) token.residentGeneration());
    else
      resident =
          call(
              "new",
              token.resident(),
              (double) (Math.floorMod(seed, 2147483646L) + 1),
              position(),
              anchors);
    resident.rawset("generation", (double) token.residentGeneration());
    perception = new CivilianPerception(new NativeCivilianPerception(body));
    combat = new NativeCivilianCombat(pool, actors, token);
    injuries = new NativeCivilianInjuries(pool, token);
    geometry =
        new CivilianGeometryCache(
            new NativeCivilianGraphSource(body, () -> mapRevision, List.of(), List.of()),
            System::nanoTime);
    ResidentPlannerBridge.register(this);
    NativeResidentCourtesy.register(this);
  }

  private static KahluaTable table() {
    return LuaManager.platform.newTable();
  }

  private static KahluaTable point(double x, double y, double z) {
    var t = table();
    t.rawset("x", x);
    t.rawset("y", y);
    t.rawset("z", z);
    return t;
  }

  private KahluaTable position() {
    return point(body.getX(), body.getY(), body.getZ());
  }

  private Tile tile() {
    return new Tile(
        (int) Math.floor(body.getX()),
        (int) Math.floor(body.getY()),
        (int) Math.floor(body.getZ()));
  }

  private KahluaTable call(String name, Object... args) {
    var result =
        LuaManager.caller.protectedCall(LuaManager.thread, (LuaClosure) model.rawget(name), args);
    if (!result.isSuccess() || !(result.getFirst() instanceof KahluaTable t))
      throw new IllegalStateException("resident_model_" + name + ":" + result.getErrorString());
    return t;
  }

  public String state() {
    return Objects.toString(resident.rawget("state"), "UNKNOWN");
  }

  public boolean unresolved() {
    return state().equals("UNRESOLVED") || combat.action.phase() == CivilianCombat.Phase.UNRESOLVED;
  }

  private boolean terminal;

  void died() {
    if (terminal) return;
    futurePlans.cancel();
    restStatus = rest.interrupt("resident_dead");
    terminal = true;
    stop();
    NativeResidentCourtesy.unregister(this, System.nanoTime());
    injuries.dispose();
    call("cancelAction", resident, "failed", "resident_dead");
    collectOutcomes();
    resident.rawset("state", "TERMINAL");
    resident.rawset("life", "DEAD");
    resident.rawset("newBody", false);
    resident.rawset("body", null);
    ResidentPlannerBridge.unregister(this);
  }

  private boolean fixtureMovementHold, stationaryDefenseFixture;

  void stationaryDefenseFixture() {
    stationaryDefenseFixture = true;
    holdFixtureMovement(true);
  }

  void holdFixtureMovement(boolean held) {
    fixtureMovementHold = held;
    if (held) {
      NativeResidentCourtesy.cancel(this, System.nanoTime(), "fixture_hold");
      if (traversal != null) traversal.pause();
      else actors.stop(body);
    }
  }

  /** Invalidate captured geometry after a door, wall or traversal state changes. */
  public void geometryChanged() {
    if (streamed != null) streamed.cancel();
    streamed = null;
    discardPreparation();
    NativeRoutinePaths.cancel(token);
    nativeRoutePending = false;
    mapRevision++;
    streamedTried = false;
    queryStage = "IDLE";
    assessed = reachable = false;
    capture = null;
    escape = null;
    roam = null;
    reply = null;
    if (traversal != null) traversal.cancel();
    blocked = true;
  }

  private void clearCandidate() {
    if (streamed != null) streamed.cancel();
    streamed = null;
    NativeRoutinePaths.cancel(token);
    nativeRoutePending = false;
    capture = null;
    escape = null;
    roam = null;
    reply = null;
    path = null;
    searchKey = null;
    planningOrigin = null;
    assessed = reachable = false;
  }

  /** Request a bounded movement stop without discarding the retained resident goal. */
  public void stop() {
    NativeResidentCourtesy.cancel(this, System.nanoTime(), "controller_stopped");
    perceptionLatch.clear();
    discardPreparation();
    if (traversal != null) traversal.cancel();
    clearCandidate();
    committed = null;
    combat.action.cancel("controller_stopped");
    actors.stop(body);
  }

  public int bufferedSteps() {
    return traversal == null ? 0 : traversal.buffered();
  }

  public long completedEdges() {
    return executedEdges;
  }

  public long routeRevision() {
    return routeKey == null ? 0 : routeKey.actionRevision();
  }

  /** Release this controller's planning state after the owning Actor is retired. */
  public void dispose() {
    futurePlans.cancel();
    var exit = rest.interrupt("execution_disposed");
    if (exit.held() || exit.state().equals("uncertain"))
      throw new IllegalStateException("rest_exit_resources_retained:" + exit.reason());
    if (body.isDead()) died();
    stop();
    NativeResidentCourtesy.unregister(this, System.nanoTime());
    injuries.dispose();
    if (Boolean.TRUE.equals(resident.rawget("planEnabled"))) {
      call("cancelAction", resident, "cancelled", "execution_disposed");
      collectOutcomes();
      call("detach", resident);
    }
    ResidentPlannerBridge.unregister(this);
    if (LuaManager.env.rawget("AKRCombatActions") instanceof KahluaTable actions)
      actions.rawset((double) token.slot(), null);
  }

  /** Caller schedules at most four adapters: eight geometry nodes and 32 A* polls each per tick. */
  /** Reconcile engine state, threats and buffered actions under one game-thread budget. */
  public void tick(long now, boolean online) {
    tick(now, online, true);
  }

  public void tick(long now, boolean online, boolean planningWork) {
    GameHooks.ownThread();
    long began = System.nanoTime();
    try {
      if (pool.body(token) != body) {
        NativeResidentCourtesy.unregister(this, now);
        return;
      }
      if (terminal || body.isDead()) {
        died();
        return;
      }
      if (!online) {
        futurePlans.cancel();
        rest.interrupt("controller_offline");
        stop();
        return;
      }
      int priorInjuries = injuries.attempts;
      long component = System.nanoTime();
      injuries.tick(
          seen.values().stream()
              .filter(s -> now - s.observed() < 500_000_000L)
              .map(Seen::body)
              .toList(),
          now);
      injuryWork.add(System.nanoTime() - component);
      if (body.isDead()) {
        died();
        return;
      }
      if (injuries.attempts != priorInjuries) {
        lastInterrupt = "native_attack";
        combat.action.cancel("native_attack");
        NativeResidentCourtesy.cancel(this, now, "courtesy_injury");
        trace(now, "injury");
      }
      boolean reacting = injuries.reacting(now);
      if (reacting) {
        NativeResidentCourtesy.cancel(this, now, "courtesy_injury");
        if (!wasReacting) pauses++;
        if (traversal != null) traversal.pause();
        else actors.stop(body);
      } else if (wasReacting) {
        resumes++;
        lastInterrupt = "reaction_completed";
        if (traversal != null) traversal.pause();
      }
      wasReacting = reacting;
      component = System.nanoTime();
      var prior = combat.action.phase();
      combat.action.tick(now);
      if (prior != CivilianCombat.Phase.COMPLETE
          && combat.action.phase() == CivilianCombat.Phase.COMPLETE) {
        completedAttacks++;
        assessed = reachable = false;
      }
      if (combat.action.phase() == CivilianCombat.Phase.UNRESOLVED)
        throw new IllegalStateException(combat.action.reason(), combat.action.failure());
      if (combat.action.busy()) NativeResidentCourtesy.cancel(this, now, "courtesy_combat");
      combatWork.add(System.nanoTime() - component);
      advanceRest(now, reacting || combat.action.busy() || hasFreshThreat(now));
      CivilianPerception.Observation courtesyObservation = null;
      boolean courtesyWasActive = NativeResidentCourtesy.active(this);
      if (online && NativeResidentCourtesy.hasWork(this, now)) {
        long courtesyPerception = System.nanoTime();
        courtesyObservation =
            perception.sample(
                tile(), ResidentLimits.capacity > 4 ? 128 : 32, now, System.nanoTime() + 250_000L);
        perceptionWork.add(System.nanoTime() - courtesyPerception);
        ResidentPlannerBridge.charge(courtesyPerception);
        boolean courtesyThreat = !courtesyObservation.threats().isEmpty() || hasFreshThreat(now);
        if (courtesyThreat) discardPreparation();
        long courtesyStarted = System.nanoTime();
        NativeResidentCourtesy.tickReceiver(this, now, online, reacting, courtesyThreat);
        courtesyWork.add(System.nanoTime() - courtesyStarted);
      }
      boolean courtesyActive = courtesyWasActive || NativeResidentCourtesy.active(this);
      component = System.nanoTime();
      if (reacting || !online || !Set.of("IDLE", "WALK").contains(state())) discardPreparation();
      if (!courtesyActive && planningWork && ResidentPlannerBridge.available()) {
        long pathStarted = System.nanoTime();
        advancePath(now);
        ResidentPlannerBridge.charge(pathStarted);
      }
      if (fixtureMovementHold && traversal != null) traversal.pause();
      if (!courtesyActive
          && traversal != null
          && !combat.action.busy()
          && !reacting
          && !fixtureMovementHold) {
        if (traversal.view().phase() == CivilianTraversal.Phase.RUNNING && !routeSafe(now)) {
          lastInterrupt = "unsafe_route";
          stop();
          blocked = true;
        }
        long beforeEdges = traversal.completedEdges();
        CivilianTraversal.Phase phaseBefore = traversal.view().phase();
        float x = body.getX(), y = body.getY();
        traversal.tick(routeKey);
        executedEdges += traversal.completedEdges() - beforeEdges;
        travelled += Math.hypot(body.getX() - x, body.getY() - y);
        routeKey = traversal.view().key();
        committed = traversal.route();
        if (traversal.view().phase() == CivilianTraversal.Phase.UNRESOLVED)
          throw new IllegalStateException(traversal.view().reason());
        if (traversal.view().phase() == CivilianTraversal.Phase.BLOCKED) {
          blocked = true;
          assessed = reachable = false;
          if (phaseBefore != CivilianTraversal.Phase.BLOCKED) recordExecutionCollision(now);
          if (movementPort.avoidanceReason().startsWith("yield_body:")) {
            localBlockers = movementPort.blockedTiles();
            localBlockersUntil = now + 3_000_000_000L;
            discardPreparation();
            NativeResidentCourtesy.request(this, movementPort.blockedActor(), now);
          }
        }
      }
      navigationWork.add(System.nanoTime() - component);
      if (courtesyActive) {
        if (courtesyObservation != null)
          perceptionLatch.observe(courtesyObservation, tile(), perception.unloadedThisSample());
        trace(now, "courtesy_active");
        return;
      }
      component = System.nanoTime();
      if (!planningWork) return;
      var observed =
          courtesyObservation != null
              ? courtesyObservation
              : perception.sample(
                  tile(),
                  ResidentLimits.capacity > 4 ? 128 : 32,
                  now,
                  Math.min(component + 250_000L, ResidentPlannerBridge.deadline()));
      ResidentPlannerBridge.charge(component);
      if (!observed.threats().isEmpty()) {
        discardPreparation();
        NativeResidentCourtesy.cancel(this, now, "courtesy_threat_veto");
      }
      perceptionLatch.observe(observed, tile(), perception.unloadedThisSample());

      perceptionWork.add(System.nanoTime() - component);
      if (now < nextDecision) return;
      nextDecision = now + 200_000_000L;
      observed = perceptionLatch.choose(observed, tile(), now);

      decisions++;
      component = System.nanoTime();
      var o = table();
      if (nativeRoutineRouting && (capture != null || roam != null || streamed != null))
        o.rawset("pathProgress", (double) pathProgress);
      o.rawset("pathStage", queryStage);
      o.rawset("geometryRevision", (double) mapRevision);
      var provider = ResidentPlannerBridge.navigationTransport;
      o.rawset(
          "navigationRevision",
          mapRevision
              + ":"
              + (provider == null ? "native" : provider.health + ":" + provider.mapIdentity)
              + ":"
              + (now < localBlockersUntil ? localBlockers.hashCode() : 0));
      o.rawset("online", true);
      o.rawset("known", observed.known());
      o.rawset("position", position());
      o.rawset("dead", body.isDead());
      o.rawset("blocked", blocked && !NativeResidentCourtesy.deferBlocked(this, now));
      o.rawset("reacting", reacting);
      o.rawset("plannerPending", ResidentPlannerBridge.pending(this));
      blocked = false;
      o.rawset("routineAdmission", admitRoutine());
      o.rawset("admittedAction", actionId());
      if (restStatus != null && restStatus.actionId().equals(actionId())) {
        var status = table();
        status.rawset("actionId", restStatus.actionId());
        status.rawset("state", restStatus.state());
        status.rawset("phase", restStatus.phase());
        status.rawset("reason", restStatus.reason());
        o.rawset("actionStatus", status);
        o.rawset(
            "restApproach",
            point(restStatus.approachX(), restStatus.approachY(), restStatus.approachZ()));
      }
      boolean safe = routeSafe(now);
      o.rawset("routeSafe", safe);
      o.rawset(
          "routeRefresh",
          traversal != null
              && safe
              && !traversal.hasReplacement()
              && !traversal.hasRetainedTail()
              && traversal.buffered() <= CivilianTraversal.REFILL
              && (planningGoal == null
                  || !traversal.route().route().getLast().at().equals(planningGoal)));
      o.rawset(
          "goalReached",
          planningGoal != null
              && Math.hypot(
                      body.getX() - (planningGoal.x() + .5), body.getY() - (planningGoal.y() + .5))
                  < .15);
      var threats = table();
      int index = 0;
      seen.entrySet().removeIf(e -> now - e.getValue().observed() > 3_000_000_000L);
      for (var t : observed.threats()) {
        IsoZombie z = ServerMap.instance.zombieMap.get(Short.parseShort(t.id()));
        if (z == null || z.isDead()) continue;
        var previous = seen.get(t.id());
        long gen =
            previous != null && previous.body() == z ? previous.generation() : ++targetGeneration;
        seen.put(t.id(), new Seen(z, gen, now));
        var row = table();
        row.rawset("id", t.id());
        row.rawset("generation", (double) gen);
        row.rawset("position", point(z.getX(), z.getY(), z.getZ()));
        row.rawset("zombie", true);
        row.rawset("visible", t.visible());
        row.rawset("dead", false);
        threats.rawset((double) ++index, row);
      }
      o.rawset("threats", threats);
      var c = table();
      c.rawset("known", observed.known());
      c.rawset("escapeAssessed", stationaryDefenseFixture || assessed);
      c.rawset("escapeReachable", !stationaryDefenseFixture && reachable);
      c.rawset(
          "pathPending",
          !stationaryDefenseFixture
              && (nativeRoutePending
                  || streamed != null
                  || capture != null
                  || escape != null
                  || roam != null));
      c.rawset("attacking", combat.action.busy());
      c.rawset("knockedDown", body.isKnockedDown() || body.isOnFloor());
      c.rawset(
          "weaponUsable",
          body.getPrimaryHandItem() instanceof HandWeapon w
              && !w.isRanged()
              && w.getCondition() > 0);
      c.rawset("endurance", (double) body.getStats().get(CharacterStat.ENDURANCE));
      o.rawset("combat", c);
      if (collection != null) {
        boolean permitted =
            !reacting
                && Boolean.TRUE.equals(o.rawget("routineAdmission"))
                && observed.known()
                && observed.threats().isEmpty()
                && Set.of("IDLE", "WALK").contains(state())
                && !combat.action.busy()
                && currentAction() != null
                && "COLLECT".equals(currentAction().rawget("kind"));
        if (collection.tick(body, actionId(), now, permitted))
          o.rawset("interactionComplete", actionId());
      }
      if (reply != null
          && reply.status() == Status.FOUND
          && (traversal != null && traversal.view().phase() == CivilianTraversal.Phase.RUNNING
              ? !approachingCandidate()
              : reply.route().stream().noneMatch(s -> s.at().equals(tile())))) {
        reply = path = new Result(reply.key(), Status.STALE, List.of(), reply.expansions(), 0);
        lastInterrupt = "candidate_origin_stale";
      }
      if (reply != null && observed.known() && !reacting) {
        var p = table();
        p.rawset("revision", (double) reply.key().actionRevision());
        p.rawset("generation", (double) token.residentGeneration());
        p.rawset(
            "status",
            reply.status() == Status.FOUND
                ? "found"
                : reply.status().name().toLowerCase(Locale.ROOT));
        p.rawset("route", table());
        o.rawset("path", p);
        reply = null;
      }
      if (traversal != null && traversal.view().phase() == CivilianTraversal.Phase.COMPLETE)
        o.rawset("arrivedRevision", (double) routeKey.actionRevision());
      var intents = call("tick", resident, now / 1e9, o);
      if (resident.rawget("lastKnown") instanceof Number accepted
          && Math.abs(accepted.doubleValue() - now / 1e9) < .000001) perceptionLatch.clear();
      for (int i = 1; i <= 8; i++) {
        Object value = intents.rawget((double) i);
        if (value == null) break;
        if (!(value instanceof KahluaTable intent))
          throw new IllegalStateException("resident_intent");
        apply(intent, now);
      }
      collectOutcomes();
      long futureStarted = System.nanoTime();
      if (ResidentPlannerBridge.available())
        futurePlans.tick(
            now,
            online
                && !reacting
                && observed.known()
                && observed.threats().isEmpty()
                && !combat.action.busy());
      ResidentPlannerBridge.charge(futureStarted);
      // Speculate only after accepted decisions, never over an interruption or threat.
      if (online
          && !reacting
          && observed.known()
          && observed.threats().isEmpty()
          && Set.of("IDLE", "WALK").contains(state())
          && !combat.action.busy()
          && Boolean.TRUE.equals(o.rawget("routineAdmission"))) {
        long preparationStarted = System.nanoTime();
        if (ResidentPlannerBridge.available()) prepareTick(now);
        ResidentPlannerBridge.charge(preparationStarted);
      }
      trace(now, lastInterrupt);
      decisionWork.add(System.nanoTime() - component);
    } catch (Exception error) {
      resident.rawset("state", "UNRESOLVED");
      stop();
      throw new IllegalStateException("resident_execution:" + token.resident(), error);
    } finally {
      work.add(System.nanoTime() - began);
    }
  }

  /** Translate an accepted Lua intent into safe engine action boundaries. */
  private void apply(KahluaTable intent, long now) {
    long rev = ((Number) intent.rawget("revision")).longValue();
    if (rev < revision) return;
    if (rev > revision) {
      if (!pool.acceptIntent(token, rev)) throw new IllegalStateException("intent_generation");
      revision = rev;
    }
    String kind = (String) intent.rawget("kind");
    if (kind.equals("stop")) {
      if ("DEFER_TO_BOUNDARY".equals(intent.rawget("cancellation"))
          && traversal != null
          && routeSafe(now)) {
        discardPreparation();
        clearCandidate();
        traversal.cancel(CivilianTraversal.Cancellation.DEFER_TO_BOUNDARY);
      } else stop();
      return;
    }
    if (kind.equals("navigate")) {
      if (stationaryDefenseFixture)
        return; // Explicit watched fixture: defense/contact only, not autonomous escape
      // qualification.
      pathRequestedAt = now;
      assessed = reachable = false;
      planningOrigin = tile();
      planningThreats = new ArrayList<>();
      if ("flee".equals(intent.rawget("mode"))) {
        var ts = (KahluaTable) intent.rawget("threats");
        for (int i = 1; i <= 32; i++) {
          if (!(ts.rawget((double) i) instanceof KahluaTable t)) break;
          planningThreats.add(readPoint((KahluaTable) t.rawget("position")));
        }
        planningGoal = null;
        if (routeSafe(now) && !traversal.hasReplacement())
          planningOrigin =
              traversal.endingAtBoundary()
                  ? traversal.nextBoundary().at()
                  : traversal.route().route().getLast().at();
      } else {
        planningGoal = readPoint((KahluaTable) intent.rawget("target"));
        if (routeSafe(now) && traversal.nextBoundary() != null)
          planningOrigin =
              traversal.endingAtBoundary()
                  ? traversal.nextBoundary().at()
                  : traversal.route().route().getLast().at();
      }
      searchKey = new Key(token, revision, mapRevision);
      pathProgress = 0;
      streamedTried = false;
      if (streamedPreparation != null) streamedPreparation.cancel();
      streamedPreparation = null;
      if (streamed != null) streamed.cancel();
      streamed = null;
      if (nativeRoutineRouting && planningGoal != null && now >= localBlockersUntil) {
        var g = goalPlan();
        var cached =
            g == null
                ? List.<Step>of()
                : prepared.take(
                    token,
                    ((Number) g.rawget("revision")).longValue(),
                    actionId(),
                    planningOrigin,
                    mapRevision);
        if (!cached.isEmpty()) {
          if (preparationKey != null) NativeRoutinePaths.cancel(token);
          preparing = null;
          preparationKey = null;
          preparationHits++;
          reply = path = new Result(searchKey, Status.FOUND, cached, 0, 0);
          nativeRoutePending = false;
          capture = null;
          escape = null;
          roam = null;
          return;
        }
        if (preparationKey != null) {
          NativeRoutinePaths.cancel(token);
          preparing = null;
          preparationKey = null;
        }
        pathRequests++;
        capture = null;
        escape = null;
        roam = null;
        reply = null;
        if (beginStreamed(now)) return;
        nativeRoutePending =
            NativeRoutinePaths.submit(searchKey, body, planningOrigin, planningGoal, now);
        if (!nativeRoutePending)
          reply = path = new Result(searchKey, Status.BUDGET_EXHAUSTED, List.of(), 0, 0);
        return;
      }
      pathRequests++;
      captureRadius =
          planningGoal == null
              ? 3
              : Math.min(8, Math.max(1, (int) Math.ceil(planningOrigin.distance(planningGoal))));
      CivilianGraphCapture.Source source =
          now < localBlockersUntil
              ? new net.akr.scenario.npc.core.CivilianObstacleSource(
                  geometry, localBlockers, planningOrigin)
              : geometry;
      capture = new CivilianGraphCapture(source, planningOrigin, captureRadius);
      escape = null;
      roam = null;
      return;
    }
    if (kind.equals("follow")) {
      if (path == null || path.status() != Status.FOUND || path.key().actionRevision() != revision)
        throw new IllegalStateException("path_receipt_mismatch");
      if (traversal != null && traversal.replaceAtBoundary(path)) {
        movementPort.speed(
            "RUN".equals(intent.rawget("gait")) || state().equals("FLEE") ? 2.6 : 1.45);
        committed = traversal.route();
        routeReplacements++;
        return;
      }
      // A fresh route can start at the actual tile. Moving replacements must join
      // through the existing port at a physically reached boundary.
      int join = -1;
      for (int i = 0; i < path.route().size(); i++)
        if (path.route().get(i).at().equals(tile())) join = i;
      if (join < 0) {
        lastInterrupt = "candidate_origin_stale";
        blocked = traversal == null;
        return;
      }
      if (traversal != null && traversal.view().phase() == CivilianTraversal.Phase.RUNNING) {
        lastInterrupt = "candidate_origin_stale";
        return;
      }
      var joined = new ArrayList<>(path.route().subList(join, path.route().size()));
      if (joined.size() == 1
          && Math.hypot(
                  body.getX() - (joined.getFirst().at().x() + .5),
                  body.getY() - (joined.getFirst().at().y() + .5))
              >= .01) joined.add(new Step(joined.getFirst().at(), Action.WALK));
      committed =
          new Result(
              path.key(), path.status(), List.copyOf(joined), path.expansions(), path.cost());
      movementPort = new NativeCivilianTraversal(token, body, actors);
      movementPort.speed(
          "RUN".equals(intent.rawget("gait")) || state().equals("FLEE") ? 2.6 : 1.45);
      traversal = new CivilianTraversal(movementPort);
      traversal.start(committed);
      routeKey = committed.key();
      routeReplacements++;
      return;
    }
    if (kind.equals("defend")) {
      var t = seen.get(Objects.toString(intent.rawget("target")));
      Object gen = intent.rawget("targetGeneration");
      if (t == null
          || !(gen instanceof Number n)
          || n.longValue() != t.generation()
          || now - t.observed() > 500_000_000L) return;
      if (combat.defend(
          revision,
          t.body(),
          t.generation(),
          "melee".equals(intent.rawget("style"))
              ? CivilianCombat.Style.MELEE
              : CivilianCombat.Style.SHOVE,
          now)) defenses++;
      return;
    }
    throw new IllegalStateException("unknown_resident_intent:" + kind);
  }

  private static Tile readPoint(KahluaTable p) {
    return new Tile(
        (int) Math.floor(((Number) p.rawget("x")).doubleValue()),
        (int) Math.floor(((Number) p.rawget("y")).doubleValue()),
        ((Number) p.rawget("z")).intValue());
  }

  private void discardPreparation() {
    if (streamedPreparation != null) streamedPreparation.cancel();
    streamedPreparation = null;
    if (!prepared.entries().isEmpty()) preparationDiscards++;
    prepared.clear();
    if (preparationKey != null && NativeRoutinePaths.current(preparationKey))
      NativeRoutinePaths.cancel(token);
    preparing = null;
    preparationKey = null;
  }

  private void consumeStreamedRejections(NativeStreamedPath source, Key expected, long now) {
    if (source == null || expected == null) return;
    var g = goalPlan();
    long plan = g == null || !(g.rawget("revision") instanceof Number n) ? 0 : n.longValue();
    for (var rejection : source.drainRejectedCandidates()) {
      if (!rejection.key().equals(expected)
          || !rejection.key().actor().equals(token)
          || rejection.key().mapRevision() != mapRevision
          || rejection.planRevision() != plan) continue;
      navigationDiagnostics.record(
          new CivilianNavigationDiagnostics.Rejection(
              now,
              rejection.stage(),
              rejection.reason(),
              rejection.obstacle(),
              rejection.goal(),
              rejection.from(),
              rejection.to(),
              rejection.excerpt()),
          now);
    }
  }

  /** Fill an ordered future suffix; never mutate the durable action cursor or effects. */
  private void prepareTick(long now) {
    if (!nativeRoutineRouting
        || nativeRoutePending
        || streamed != null
        || now < localBlockersUntil
        || capture != null
        || roam != null
        || NativeRoutinePaths.settings.depth() == 0) return;
    var g = goalPlan();
    if (g == null
        || !"active".equals(g.rawget("status"))
        || !(g.rawget("actions") instanceof KahluaTable actions)) return;
    int cursor = ((Number) g.rawget("cursor")).intValue();
    long plan = ((Number) g.rawget("revision")).longValue();
    var expected = new ArrayList<net.akr.scenario.npc.core.CivilianRoutePreparation.Leg>();
    Tile origin = tile();
    String predecessor = "";
    for (int i = cursor; i <= 6; i++) {
      if (!(actions.rawget((double) i) instanceof KahluaTable a)) break;
      String id = Objects.toString(a.rawget("id"), "");
      if ("WALK".equals(a.rawget("kind")) && a.rawget("target") instanceof KahluaTable t) {
        Tile goal = readPoint(t);
        if (i == cursor) {
          for (var e : prepared.entries())
            if (e.leg().plan() == plan && e.leg().action().equals(id)) expected.add(e.leg());
        }
        if (i != cursor)
          expected.add(
              new net.akr.scenario.npc.core.CivilianRoutePreparation.Leg(
                  token, plan, id, predecessor, origin, goal, mapRevision));
        origin = goal;
      }
      predecessor = id;
    }
    prepared.expect(expected);
    if (streamedPreparation != null) {
      if (prepared.entries().stream().noneMatch(e -> e.leg().equals(preparing))) {
        streamedPreparation.cancel();
      } else {
        streamedPreparation.advance(
            now, Math.min(System.nanoTime() + 250_000L, ResidentPlannerBridge.deadline()));
        consumeStreamedRejections(streamedPreparation, preparationKey, now);
        var result = streamedPreparation.result();
        if (result == null) return;
        if (result.status() == Status.FOUND && !streamedPreparation.continuation()) {
          if (!prepared.ready(preparing, result.route())) prepared.reject(preparing, "budget");
        } else prepared.reject(preparing, streamedPreparation.reason());
      }
      streamedPreparation = null;
      preparationKey = null;
      preparing = null;
    }
    if (preparationKey != null) {
      if (!NativeRoutinePaths.current(preparationKey)
          || prepared.entries().stream().noneMatch(e -> e.leg().equals(preparing))) {
        if (NativeRoutinePaths.current(preparationKey)) NativeRoutinePaths.cancel(token);
        preparing = null;
        preparationKey = null;
      } else {
        var result = NativeRoutinePaths.poll(token, now);
        if (result == null) return;
        var leg = preparing;
        preparing = null;
        preparationKey = null;
        if (result.status() == Status.FOUND) {
          var checked = NativeCivilianGeometry.inspect(body, result.points());
          if (checked.reason().isEmpty()
              && checked.steps().stream()
                  .allMatch(s -> NativeCivilianGeometry.executableActions().contains(s.action()))) {
            if (!prepared.ready(leg, checked.steps())) prepared.reject(leg, "budget");
          } else {
            rejectedRoute(
                checked.reason().isEmpty() ? "unsupported_traversal" : checked.reason(),
                result.points());
            prepared.reject(leg, "rejected");
          }
        } else {
          rejectedRoute(result.reason(), result.points());
          prepared.reject(leg, "rejected");
        }
      }
    }
    var next = prepared.next();
    if (next == null || next.action().equals(actionId())) return;
    // Negative request revisions are internal speculation IDs, never committed intents.
    Key key = new Key(token, --preparationSequence, mapRevision);
    var worker = ResidentPlannerBridge.navigationTransport;
    if (navigationDiagnostics.retrySuppressed(
        token, mapRevision, next.origin(), next.goal(), now)) {
      prepared.reject(next, "static_collision_retry_suppressed");
      return;
    }
    if (worker != null
        && worker.health.equals("ready")
        && !worker.mapIdentity.isEmpty()
        && next.origin().z() == 0
        && next.goal().z() == 0) {
      prepared.pending(next);
      preparing = next;
      preparationKey = key;
      streamedPreparation =
          new NativeStreamedPath(
              worker,
              body,
              key,
              next.origin(),
              next.goal(),
              plan,
              now,
              true,
              navigationDiagnostics.failedEdges(mapRevision, now));
    } else if (NativeRoutinePaths.submit(key, body, next.origin(), next.goal(), now, true)) {
      prepared.pending(next);
      preparing = next;
      preparationKey = key;
    }
  }

  private boolean approachingCandidate() {
    return traversal != null && reply != null && traversal.canReplace(reply);
  }

  /** Submit immutable map work only when the negotiated provider covers this ground layer. */
  private boolean beginStreamed(long now) {
    var worker = ResidentPlannerBridge.navigationTransport;
    if (streamedTried
        || planningOrigin == null
        || planningOrigin.z() != 0
        || planningGoal == null
        || planningGoal.z() != 0) return false;
    if (navigationDiagnostics.retrySuppressed(
        token, mapRevision, planningOrigin, planningGoal, now)) {
      streamedTried = true;
      queryStage = "SUPPRESSED";
      lastInterrupt = "static_collision_retry_suppressed";
      reply = path = new Result(searchKey, Status.NO_PATH, List.of(), 0, 0);
      return true;
    }
    if (worker == null || !worker.health.equals("ready") || worker.mapIdentity.isEmpty())
      return false;
    var g = goalPlan();
    long planRevision = g == null ? 0 : ((Number) g.rawget("revision")).longValue();
    streamed =
        new NativeStreamedPath(
            worker,
            body,
            searchKey,
            planningOrigin,
            planningGoal,
            planRevision,
            now,
            false,
            navigationDiagnostics.failedEdges(mapRevision, now));
    streamedTried = true;
    queryStage = "QUEUED";
    reply = path = null;
    return true;
  }

  private void advancePath(long now) {
    if (streamed != null) {
      long chargedAt = System.nanoTime();
      streamed.advance(now, Math.min(chargedAt + 250_000L, ResidentPlannerBridge.deadline()));
      consumeStreamedRejections(streamed, searchKey, now);
      pathProgress = streamed.progress();
      queryStage = streamed.stage();
      if (streamed.result() != null) {
        reply = path = streamed.result();
        lastInterrupt = "streamed_route:" + queryStage + ":" + streamed.reason();
        if (path.status() == Status.FOUND) groundAlternatives++;
        streamed = null;
        if (path.status() != Status.FOUND) {
          nativeRoutePending =
              NativeRoutinePaths.submit(searchKey, body, planningOrigin, planningGoal, now);
          if (nativeRoutePending) {
            reply = path = null;
            queryStage = "NATIVE_FALLBACK";
          }
        }
      }
      return;
    }
    if (nativeRoutePending) {
      var nativeReply = NativeRoutinePaths.poll(token, now);
      if (nativeReply == null) return;
      nativeRoutePending = false;
      nativeQueue.add(nativeReply.queueNanos());
      if (!nativeReply.key().equals(searchKey) || searchKey.mapRevision() != mapRevision) return;
      if (nativeReply.status() != Status.FOUND) {
        rejectedRoute(nativeReply.reason(), nativeReply.points());
        lastInterrupt = "native_route:" + nativeReply.reason();
        reply = path = new Result(searchKey, nativeReply.status(), List.of(), 0, 0);
        return;
      }
      var inspected = NativeCivilianGeometry.inspect(body, nativeReply.points());
      lastInterrupt = "native_inspection:" + inspected.reason();
      boolean allowed =
          inspected.reason().isEmpty()
              && inspected.steps().stream()
                  .allMatch(s -> NativeCivilianGeometry.executableActions().contains(s.action()));
      if (!allowed) {
        rejectedRoute(
            inspected.reason().isEmpty() ? "unsupported_traversal" : inspected.reason(),
            nativeReply.points());
        rejectedNativeRoutes++;
        for (var step : inspected.steps())
          if (!NativeCivilianGeometry.executableActions().contains(step.action()))
            pendingTraversal.add(step.action());
        lastInterrupt =
            "native_route_unsupported:"
                + inspected.reason()
                + ":"
                + inspected.steps().stream().map(s -> s.action()).distinct().toList();
        // Native routes may use windows or fences. Search the bounded loaded neighborhood
        // for a walk/door alternative rather than executing unsupported traversal.
        if (beginStreamed(now)) return;
        queryStage = "CAPTURING";
        captureRadius = ResidentLimits.groundAlternativeRadius;
        capture =
            new CivilianGraphCapture(
                CivilianGraphCapture.executable(
                    geometry, NativeCivilianGeometry.executableActions()),
                planningOrigin,
                captureRadius,
                planningGoal);
        reply = path = null;
      } else {
        nativeRoutes++;
        queryStage = "FOUND";
        reply = path = new Result(searchKey, Status.FOUND, inspected.steps(), 0, 0);
      }
      return;
    }

    if (capture != null) {
      queryStage = "CAPTURING";
      lastCaptureNodes =
          capture.advance(
              nativeRoutineRouting && planningGoal != null ? 32 : 8,
              ResidentPlannerBridge.deadline());
      pathProgress += lastCaptureNodes;
      if (!capture.complete()) return;
      var graph = capture.result();
      capturedGoalPrefix = capture.completedEarly();
      boolean limited = capture.limited();
      captureUnknown = capture.unknown();
      capture = null;
      if (limited) {
        reply = path = new Result(searchKey, Status.BUDGET_EXHAUSTED, List.of(), 0, 0);
        return;
      }
      if (planningGoal == null && !planningThreats.isEmpty())
        escape =
            new CivilianEscape(
                searchKey,
                graph,
                planningOrigin,
                planningThreats,
                NativeCivilianGeometry.executableActions());
      else if (planningGoal != null) {
        Tile goal =
            graph.edges().containsKey(planningGoal)
                ? planningGoal
                : graph.edges().keySet().stream()
                    .min(
                        Comparator.comparingDouble((Tile t) -> t.distance(planningGoal))
                            .thenComparing(t -> t))
                    .orElse(planningOrigin);
        if (goal.equals(planningOrigin) && !goal.equals(planningGoal)) {
          reply = path = new Result(searchKey, Status.NO_PATH, List.of(), 0, 0);
          lastInterrupt = "local_fallback_no_progress:" + planningGoal;
          return;
        }
        roam =
            new Search(
                searchKey, graph, planningOrigin, goal, NativeCivilianGeometry.executableActions());
      } else {
        reply = path = new Result(searchKey, Status.STALE, List.of(), 0, 0);
        return;
      }
    }
    Result result = null;
    if (escape != null) {
      escape.advance(32, mapRevision);
      result = escape.result();
    } else if (roam != null) {
      roam.advance(32, mapRevision);
      pathProgress++;
      result = roam.result();
    }
    if (result == null || result.status() == Status.PENDING) return;
    if (planningGoal == null && result.status() == Status.NO_PATH && captureRadius < 8) {
      captureRadius = 8;
      capture = new CivilianGraphCapture(geometry, planningOrigin, 8);
      escape = null;
      roam = null;
      return;
    }
    if (capturedGoalPrefix && planningGoal != null && result.status() == Status.NO_PATH) {
      // A clipped diagonal frontier can remove a valid prefix edge. Preserve completeness
      // with a bounded exhaustive retry, rather than declaring an unreachable destination.
      capturedGoalPrefix = false;
      capture =
          new CivilianGraphCapture(
              CivilianGraphCapture.executable(geometry, NativeCivilianGeometry.executableActions()),
              planningOrigin,
              captureRadius);
      roam = null;
      return;
    }
    capturedGoalPrefix = false;
    if (captureUnknown && result.status() == Status.NO_PATH)
      result = new Result(result.key(), Status.STALE, List.of(), result.expansions(), 0);
    if (escape != null) {
      assessed = result.status() == Status.FOUND || result.status() == Status.NO_PATH;
      reachable = result.status() == Status.FOUND;
      if (reachable) fleeRoutes++;
    }
    if (nativeRoutineRouting && result.status() == Status.FOUND) groundAlternatives++;
    if (nativeRoutineRouting)
      lastInterrupt = "local_route:" + result.status() + ":expansions=" + result.expansions();
    queryStage = result.status().name();
    reply = path = result;
    escape = null;
    roam = null;
  }
}
