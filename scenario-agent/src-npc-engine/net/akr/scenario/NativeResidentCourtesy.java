package net.akr.scenario;

import java.util.*;
import net.akr.scenario.npc.core.CivilianCourtesyLedger;
import net.akr.scenario.npc.core.CivilianCourtesyLedger.Request;
import net.akr.scenario.npc.core.CivilianNavigation.Key;
import net.akr.scenario.npc.core.CivilianPassingYield;
import net.akr.scenario.npc.core.CivilianPool;
import se.krka.kahlua.vm.KahluaTable;
import zombie.characters.IsoPlayer;

/** Server-thread coordination for brief, route-less native WALK responses. */
final class NativeResidentCourtesy {
  private static final long REQUEST_TTL_NANOS = 3_000_000_000L;
  private static final long RECEIVER_HOLD_TIMEOUT_NANOS = 5_000_000_000L;
  private static final CivilianCourtesyLedger ledger = new CivilianCourtesyLedger();
  private static final Map<CivilianPool.Token, NativeResidentController> residents =
      new LinkedHashMap<>();
  private static final IdentityHashMap<IsoPlayer, NativeResidentController> byBody =
      new IdentityHashMap<>();
  private static final Map<CivilianPool.Token, Execution> executions = new LinkedHashMap<>();
  private static final Map<CivilianPool.Token, ReceiverHold> receiverHolds = new LinkedHashMap<>();
  private static long sequence;
  private static long expiredThrough = Long.MIN_VALUE;

  private record Execution(
      Request request,
      NativeResidentController receiver,
      NativeResidentController requester,
      NativeCivilianTraversal movement,
      String receiverAction,
      float targetX,
      float targetY,
      float startX,
      float startY,
      float lastX,
      float lastY,
      double travelled) {
    Execution position(float x, float y) {
      return new Execution(
          request,
          receiver,
          requester,
          movement,
          receiverAction,
          targetX,
          targetY,
          startX,
          startY,
          x,
          y,
          travelled + Math.hypot(x - lastX, y - lastY));
    }
  }

  private record GoalTarget(long planRevision, float x, float y, float z) {}

  private record ReceiverHold(
      Request request,
      NativeResidentController receiver,
      NativeResidentController requester,
      float receiverStartX,
      float receiverStartY,
      Key routeKey,
      GoalTarget goalTarget,
      long expiresAt) {}

  private NativeResidentCourtesy() {}

  static void register(NativeResidentController controller) {
    GameHooks.ownThread();
    if (residents.size() >= ResidentLimits.capacity
        && !residents.containsKey(controller.courtesyToken()))
      throw new IllegalStateException("resident_courtesy_capacity");
    var prior = residents.putIfAbsent(controller.courtesyToken(), controller);
    if (prior != null && prior != controller)
      throw new IllegalStateException("resident_courtesy_token_collision");
    NativeResidentController bodyOwner = byBody.putIfAbsent(controller.courtesyBody(), controller);
    if (bodyOwner != null && bodyOwner != controller)
      throw new IllegalStateException("resident_courtesy_body_collision");
  }

  static void unregister(NativeResidentController controller, long now) {
    GameHooks.ownThread();
    cancel(controller.courtesyToken(), now, "controller_unregistered");
    residents.remove(controller.courtesyToken(), controller);
    byBody.remove(controller.courtesyBody(), controller);
  }

  static void cancel(NativeResidentController controller, long now, String reason) {
    cancel(controller.courtesyToken(), now, reason);
  }

  private static void cancel(CivilianPool.Token token, long now, String reason) {
    for (Request request : ledger.cancel(token)) finish(request, false, reason, now);
    cancelHolds(token, reason);
  }

  static boolean request(NativeResidentController requester, IsoPlayer peer, long now) {
    GameHooks.ownThread();
    expire(now);
    NativeResidentController receiver = byBody.get(peer);
    if (receiver == null || receiver == requester) {
      requester.courtesyReason("courtesy_peer_not_admitted");
      return false;
    }
    if (receiverHolds.containsKey(receiver.courtesyToken())) {
      requester.courtesyReason("courtesy_receiver_held");
      return false;
    }
    if (!requester.courtesyCanRequest()) {
      requester.courtesyReason("courtesy_requester_not_stopped");
      return false;
    }
    if (!receiver.courtesyCanReceive(now, false, false, true)) {
      requester.courtesyReason(
          "courtesy_receiver_unavailable:" + receiver.state() + ":" + receiver.executionStatus());
      return false;
    }
    // Active/active recovery is ordered strictly by engine identity, preventing reciprocal
    // requests. Idle receivers retain the existing receiver-scoped mailbox arbitration.
    if (receiver.courtesyBlockedPath()
        && !net.akr.scenario.npc.core.CivilianMovementPolicy.shouldBackOff(
            receiver.courtesyBody().getID(), requester.courtesyBody().getID())) {
      requester.courtesyReason("courtesy_priority_wait");
      return false;
    }
    var route = requester.courtesyRoute();
    if (route == null) return false;
    Request request =
        new Request(
            nextId(),
            requester.courtesyToken(),
            receiver.courtesyToken(),
            route.actionRevision(),
            requester.courtesyStep(),
            requester.actionId(),
            now,
            saturatingAdd(now, REQUEST_TTL_NANOS),
            requester.courtesyBody().getX(),
            requester.courtesyBody().getY(),
            (int) requester.courtesyBody().getZ());
    Request replaced = ledger.pendingForReceiver(receiver.courtesyToken());
    var offer = ledger.offer(request, now);
    if (offer == CivilianCourtesyLedger.Offer.ACCEPTED
        || offer == CivilianCourtesyLedger.Offer.REPLACED) {
      requester.courtesyWaiting(request);
      if (offer == CivilianCourtesyLedger.Offer.REPLACED && replaced != null)
        finish(replaced, false, "arbitration_replaced", now);
      return true;
    }
    if (offer == CivilianCourtesyLedger.Offer.EXISTING) {
      Request existing = ledger.pendingFor(requester.courtesyToken());
      if (existing != null) requester.courtesyWaiting(existing);
      return true;
    }
    return false;
  }

  /** True while the controller has a pending/active mailbox entry. */
  static boolean hasWork(NativeResidentController controller, long now) {
    expire(now);
    return ledger.pendingForReceiver(controller.courtesyToken()) != null
        || ledger.activeForReceiver(controller.courtesyToken()) != null
        || executions.containsKey(controller.courtesyToken())
        || receiverHolds.containsKey(controller.courtesyToken());
  }

  static boolean deferBlocked(NativeResidentController controller, long now) {
    expire(now);
    Request request = ledger.forToken(controller.courtesyToken());
    return request != null
        && request.requester().equals(controller.courtesyToken())
        && controller.courtesyRequestCurrent(request);
  }

  /** Safety is sensed before any courtesy WALK step, even in a fixture with planner work paused. */
  static void tickReceiver(
      NativeResidentController receiver,
      long now,
      boolean online,
      boolean reacting,
      boolean threatObserved) {
    GameHooks.ownThread();
    expire(now);
    ReceiverHold hold = receiverHolds.get(receiver.courtesyToken());
    if (hold != null) {
      tickHold(hold, now, online, reacting, threatObserved);
      return;
    }
    Execution execution = executions.get(receiver.courtesyToken());
    if (execution == null) {
      if (threatObserved || !receiver.courtesyCanReceive(now, reacting, false, online)) return;
      // Geometry checks are discretionary and bounded; keep the immutable request queued when
      // other adapter work consumed this tick's shared planning allowance.
      if (!ResidentPlannerBridge.available()) return;
      Request request =
          ledger.claim(receiver.courtesyToken(), now, candidate -> requestCurrent(candidate, now));
      if (request == null) return;
      NativeResidentController requester = residents.get(request.requester());
      if (requester == null || !requestCurrent(request, now)) {
        finish(request, false, "request_stale", now);
        return;
      }
      var movement =
          new NativeCivilianTraversal(
              receiver.courtesyToken(), receiver.courtesyBody(), receiver.courtesyActors());
      long targetStarted = System.nanoTime();
      float[] target =
          movement.courtesyTarget(requester.courtesyBody().getX(), requester.courtesyBody().getY());
      ResidentPlannerBridge.charge(targetStarted);
      if (target == null) {
        receiver.courtesyReason(movement.courtesyReason());
        finish(request, false, movement.courtesyReason(), now);
        return;
      }
      if (!receiver.courtesyCanReceive(now, reacting, threatObserved, online)) {
        if (receiver.courtesyOwnsBody()) movement.pause();
        finish(request, false, "receiver_ineligible", now);
        return;
      }
      execution =
          new Execution(
              request,
              receiver,
              requester,
              movement,
              receiver.actionId(),
              target[0],
              target[1],
              receiver.courtesyBody().getX(),
              receiver.courtesyBody().getY(),
              receiver.courtesyBody().getX(),
              receiver.courtesyBody().getY(),
              0);
      executions.put(receiver.courtesyToken(), execution);
      receiver.courtesyIntentStarted();
      receiver.courtesyReason("courtesy_active");
      receiver.courtesyAccepted();
      requester.courtesyAccepted();
    }
    if (threatObserved
        || !requestCurrent(execution.request(), now)
        || !receiver.courtesyCanContinue(now, reacting, execution.receiverAction(), online)) {
      stop(execution);
      String reason =
          threatObserved
              ? "courtesy_threat_veto"
              : receiver.courtesyAbortReason(now, reacting, online);
      finish(execution.request(), false, reason, now);
      return;
    }
    float beforeX = receiver.courtesyBody().getX(), beforeY = receiver.courtesyBody().getY();
    var progress = execution.movement().courtesyWalk(execution.targetX(), execution.targetY());
    float afterX = receiver.courtesyBody().getX(), afterY = receiver.courtesyBody().getY();
    execution = execution.position(afterX, afterY);
    executions.put(receiver.courtesyToken(), execution);
    double frameDistance = Math.hypot(afterX - beforeX, afterY - beforeY);
    receiver.courtesyMoved(frameDistance, execution.movement().courtesyReason());
    switch (progress) {
      case WAITING, MOVING -> {}
      case COMPLETE ->
          finish(execution.request(), execution.travelled() > .05, "courtesy_completed", now);
      case THREAT -> {
        stop(execution);
        finish(execution.request(), false, "courtesy_threat_veto", now);
      }
      case BLOCKED -> {
        stop(execution);
        finish(execution.request(), false, execution.movement().courtesyReason(), now);
      }
    }
  }

  private static boolean requestCurrent(Request request, long now) {
    NativeResidentController requester = residents.get(request.requester());
    NativeResidentController receiver = residents.get(request.receiver());
    return requester != null
        && receiver != null
        && requester.courtesyRequestCurrent(request)
        && receiver.courtesyCanReceive(now, false, false, true);
  }

  private static void expire(long now) {
    expireHolds(now);
    if (now <= expiredThrough) return;
    expiredThrough = now;
    for (Request request : ledger.expire(now)) finish(request, false, "courtesy_expired", now);
  }

  private static void stop(Execution execution) {
    if (execution.receiver().courtesyOwnsBody()) execution.movement().pause();
  }

  private static void finish(Request request, boolean moved, String reason, long now) {
    boolean completedLease = ledger.complete(request.receiver(), request.id());
    Execution candidate = executions.get(request.receiver());
    Execution execution =
        candidate != null && candidate.request().id() == request.id()
            ? executions.remove(request.receiver())
            : null;
    NativeResidentController receiver = residents.get(request.receiver());
    NativeResidentController requester = residents.get(request.requester());
    double displacement = execution == null ? 0 : execution.travelled();
    ReceiverHold hold = null;
    if (execution != null) {
      if (execution.receiver().courtesyOwnsBody()) execution.movement().pause();
      receiver = execution.receiver();
      requester = execution.requester();
      if (completedLease
          && moved
          && "courtesy_completed".equals(reason)
          && requester != null
          && beginHold(execution, requester, now)) hold = receiverHolds.get(request.receiver());
    }
    if (receiver != null) receiver.courtesyFinished(displacement, moved, reason, execution != null);
    if (hold != null) receiver.courtesyReason("courtesy_hold_active:" + request.id());
    if (requester != null)
      requester.courtesyRequestFinished(request, displacement > .05, moved, reason, now);
  }

  static boolean pending(NativeResidentController controller) {
    return ledger.forToken(controller.courtesyToken()) != null;
  }

  static boolean active(NativeResidentController controller) {
    return executions.containsKey(controller.courtesyToken())
        || receiverHolds.containsKey(controller.courtesyToken());
  }

  static int registeredCount() {
    return residents.size();
  }

  static int pendingCount() {
    return ledger.pendingCount();
  }

  static int activeCount() {
    return ledger.activeCount() + receiverHolds.size();
  }

  static boolean empty() {
    return residents.isEmpty()
        && ledger.size() == 0
        && executions.isEmpty()
        && receiverHolds.isEmpty();
  }

  private static boolean beginHold(
      Execution execution, NativeResidentController requester, long now) {
    Request request = execution.request();
    NativeResidentController receiver = execution.receiver();
    if (!request.receiver().equals(receiver.courtesyToken())
        || !request.requester().equals(requester.courtesyToken())
        || residents.get(request.receiver()) != receiver
        || residents.get(request.requester()) != requester
        || !receiver.courtesyOwnsBody()
        || !requester.courtesyOwnsBody()
        || requesterGoalComplete(requester)) return false;
    var hold =
        new ReceiverHold(
            request,
            receiver,
            requester,
            execution.startX(),
            execution.startY(),
            requestRouteKey(requester, request),
            requestGoalTarget(requester, request),
            saturatingAdd(now, RECEIVER_HOLD_TIMEOUT_NANOS));
    if (receiverHolds.putIfAbsent(receiver.courtesyToken(), hold) != null)
      throw new IllegalStateException("courtesy_receiver_hold_collision");
    return true;
  }

  private static void tickHold(
      ReceiverHold hold, long now, boolean online, boolean reacting, boolean threatObserved) {
    NativeResidentController receiver = hold.receiver();
    NativeResidentController requester = hold.requester();
    if (!hold.request().receiver().equals(receiver.courtesyToken())
        || !hold.request().requester().equals(requester.courtesyToken())
        || residents.get(receiver.courtesyToken()) != receiver
        || residents.get(requester.courtesyToken()) != requester
        || !receiver.courtesyOwnsBody()) {
      releaseHold(hold, "courtesy_hold_owner_lost");
      return;
    }
    String receiverAbort = receiver.courtesyAbortReason(now, reacting, online);
    if (threatObserved || holdAbort(receiverAbort)) {
      releaseHold(
          hold, threatObserved ? "courtesy_hold_threat_veto" : "courtesy_hold_" + receiverAbort);
      return;
    }
    String requesterAbort = requester.courtesyAbortReason(now, false, online);
    if (!requester.courtesyOwnsBody() || holdAbort(requesterAbort)) {
      releaseHold(
          hold,
          "courtesy_hold_requester_"
              + (!requester.courtesyOwnsBody() ? "owner_lost" : requesterAbort));
      return;
    }
    if (requesterCleared(hold)) {
      releaseHold(hold, "courtesy_hold_peer_cleared");
      return;
    }
    if (now >= hold.expiresAt()) {
      releaseHold(hold, "courtesy_hold_timeout");
      return;
    }
    receiver.courtesyActors().stop(receiver.courtesyBody());
    receiver.courtesyReason("courtesy_hold_active:" + hold.request().id());
  }

  private static boolean requesterCleared(ReceiverHold hold) {
    Request request = hold.request();
    NativeResidentController requester = hold.requester();
    if (!requester.courtesyOwnsBody()) return true;
    Object plan = requester.logical().rawget("goalPlan");
    GoalTarget target = hold.goalTarget();
    if (target != null
        && plan instanceof KahluaTable goal
        && goal.rawget("revision") instanceof Number revision
        && revision.longValue() == target.planRevision()
        && "complete".equals(goal.rawget("status"))
        && Math.abs(requester.courtesyBody().getZ() - target.z()) <= .3
        && Math.hypot(
                requester.courtesyBody().getX() - target.x(),
                requester.courtesyBody().getY() - target.y())
            <= .18) return true;
    Key route = requester.courtesyRoute();
    if (hold.routeKey() != null
        && hold.routeKey().equals(route)
        && route.actionRevision() == request.routeRevision()
        && requester.courtesyStep() > request.routeStep()) return true;

    IsoPlayer peer = requester.courtesyBody(), body = hold.receiver().courtesyBody();
    boolean bodiesClear =
        CivilianPassingYield.bodiesClear(
            peer.getX(), peer.getY(), peer.getWidth(), body.getX(), body.getY(), body.getWidth());
    if (!bodiesClear) return false;
    double forwardX = hold.receiverStartX() - request.requesterX();
    double forwardY = hold.receiverStartY() - request.requesterY();
    return CivilianPassingYield.passedPoint(
        peer.getX(),
        peer.getY(),
        hold.receiverStartX(),
        hold.receiverStartY(),
        forwardX,
        forwardY,
        peer.getWidth() + .08);
  }

  private static Key requestRouteKey(NativeResidentController requester, Request request) {
    Key route = requester.courtesyRoute();
    return route != null && route.actionRevision() == request.routeRevision() ? route : null;
  }

  private static GoalTarget requestGoalTarget(NativeResidentController requester, Request request) {
    Object rawPlan = requester.logical().rawget("goalPlan");
    if (!(rawPlan instanceof KahluaTable goal)
        || !(goal.rawget("revision") instanceof Number revision)
        || !(goal.rawget("actions") instanceof KahluaTable actions)) return null;
    Object cursor = goal.rawget("cursor");
    if (!(actions.rawget(cursor) instanceof KahluaTable action)
        || !request.actionId().equals(Objects.toString(action.rawget("id"), ""))
        || !(action.rawget("target") instanceof KahluaTable target)
        || !(target.rawget("x") instanceof Number x)
        || !(target.rawget("y") instanceof Number y)
        || !(target.rawget("z") instanceof Number z)) return null;
    float targetX = x.floatValue(), targetY = y.floatValue(), targetZ = z.floatValue();
    if (!Float.isFinite(targetX) || !Float.isFinite(targetY) || !Float.isFinite(targetZ))
      return null;
    return new GoalTarget(revision.longValue(), targetX, targetY, targetZ);
  }

  private static boolean requesterGoalComplete(NativeResidentController requester) {
    Object plan = requester.logical().rawget("goalPlan");
    return plan instanceof KahluaTable goal && "complete".equals(goal.rawget("status"));
  }

  private static boolean holdAbort(String reason) {
    return reason.startsWith("courtesy_threat")
        || reason.startsWith("courtesy_injury")
        || reason.startsWith("courtesy_combat")
        || reason.startsWith("fixture_hold")
        || reason.startsWith("controller_stopped")
        || reason.startsWith("controller_unregistered");
  }

  private static void expireHolds(long now) {
    for (ReceiverHold hold : List.copyOf(receiverHolds.values()))
      if (now >= hold.expiresAt()) releaseHold(hold, "courtesy_hold_timeout");
  }

  private static void cancelHolds(CivilianPool.Token token, String reason) {
    for (ReceiverHold hold : List.copyOf(receiverHolds.values()))
      if (hold.request().receiver().equals(token)
          || hold.request().requester().equals(token) && requesterCancellation(reason))
        releaseHold(hold, "courtesy_hold_cancelled:" + reason);
  }

  private static boolean requesterCancellation(String reason) {
    return reason.startsWith("courtesy_threat")
        || reason.startsWith("courtesy_injury")
        || reason.startsWith("courtesy_combat")
        || reason.startsWith("fixture_hold")
        || reason.startsWith("controller_unregistered");
  }

  private static void releaseHold(ReceiverHold hold, String reason) {
    if (!receiverHolds.remove(hold.request().receiver(), hold)) return;
    if (hold.receiver().courtesyOwnsBody())
      hold.receiver().courtesyActors().stop(hold.receiver().courtesyBody());
    hold.receiver().courtesyReason(reason);
  }

  private static long nextId() {
    sequence = sequence == Long.MAX_VALUE ? 1 : sequence + 1;
    return sequence;
  }

  private static long saturatingAdd(long a, long b) {
    return a > Long.MAX_VALUE - b ? Long.MAX_VALUE : a + b;
  }
}
