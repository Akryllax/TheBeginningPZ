package net.akr.scenario;

import java.util.Objects;
import java.util.Properties;
import net.akr.scenario.npc.core.ResidentRestLifecycle;
import net.akr.scenario.npc.core.ResidentSeatReservations;
import org.joml.Vector3f;
import zombie.ai.State;
import zombie.ai.states.IdleState;
import zombie.ai.states.PlayerSitOnFurnitureState;
import zombie.characters.CharacterStat;
import zombie.characters.IsoPlayer;
import zombie.iso.IsoDirections;
import zombie.iso.IsoObject;
import zombie.network.ServerMap;
import zombie.seating.SeatingManager;

/** Server-side native furniture rest. The owning controller routes to the reported seat pose. */
final class NativeResidentRest {
  record Status(
      String actionId,
      String targetId,
      String state,
      String phase,
      String reason,
      float approachX,
      float approachY,
      float approachZ,
      boolean held) {}

  /** Immutable native furniture approach data; constructing it does not reserve the seat. */
  record SeatApproach(float x, float y, float z, IsoDirections direction, String side) {}

  /** Stock action event that moves a player from idle or movement into sitting. */
  private static final String SIT_EVENT = "EventSitOnFurniture";

  private static final ResidentSeatReservations<IsoObject> reservations =
      new ResidentSeatReservations<>();
  private static int minimumSeconds = ResidentRestLifecycle.DEFAULT_MINIMUM_SECONDS;
  private static int maximumSeconds = ResidentRestLifecycle.DEFAULT_MAXIMUM_SECONDS;

  private IsoPlayer body;
  private IsoObject furniture;
  private ResidentSeatReservations.Owner owner;
  private ResidentRestLifecycle lifecycle;
  private SeatApproach pose;
  private String targetId = "";
  private int requestedSeconds;
  private boolean leaseHeld, exitPacketSent;
  private Status lastStatus;

  /** Read bounded rest defaults from the server launch properties. */
  static void configure(Properties properties) {
    int minimum =
        Integer.parseInt(properties.getProperty("npc.resident.rest.minimum_seconds", "8"));
    int maximum =
        Integer.parseInt(properties.getProperty("npc.resident.rest.maximum_seconds", "30"));
    if (minimum < 1 || maximum < minimum || maximum > 180)
      throw new IllegalArgumentException("resident_rest_seconds_1_to_180");
    minimumSeconds = minimum;
    maximumSeconds = maximum;
  }

  /** Return one of at most twelve native cardinal/side approach poses without claiming a seat. */
  static SeatApproach seatApproach(IsoPlayer body, IsoObject furniture) {
    GameHooks.ownThread();
    if (body == null || !validFurniture(furniture)) return null;
    try {
      return findSeatPose(body, furniture);
    } catch (RuntimeException unavailable) {
      return null;
    }
  }

  /** Check native occupancy and the identity lease; the current exact owner may reuse its seat. */
  static boolean seatAvailable(
      IsoPlayer body, IsoObject furniture, ResidentSeatReservations.Owner owner) {
    GameHooks.ownThread();
    if (body == null || !validFurniture(furniture) || !reservations.available(furniture, owner))
      return false;
    try {
      return !furniture.isFurnitureOccupied(body);
    } catch (RuntimeException unavailable) {
      return false;
    }
  }

  /**
   * Advance one rest action on the game thread.
   *
   * <p>Call once per resident physics-frame update. While actually seated, this performs exactly
   * one native endurance update. The controller routes toward the returned pose during {@code
   * approach}; this adapter never teleports an Actor to the furniture.
   *
   * @param body current pooled Actor body
   * @param residentId durable resident identity
   * @param residentGeneration generation of the logical resident bound to this Actor
   * @param actionId committed planner action identity
   * @param targetId concrete furniture identifier from the committed REST action
   * @param furniture exact resolved native furniture object
   * @param furnitureGeneration generation of the resolved furniture binding
   * @param durationSeconds requested maximum rest duration, or zero to use the configured default
   * @param interruptionReason a nonempty danger, injury, death, or cancellation reason, if present
   * @param nowNanos monotonic game-thread time
   * @param stopAtApproach stops physical movement after this adapter confirms the selected pose
   * @return current action status and the seat approach pose
   */
  Status tick(
      IsoPlayer body,
      String residentId,
      long residentGeneration,
      String actionId,
      String targetId,
      IsoObject furniture,
      long furnitureGeneration,
      int durationSeconds,
      String interruptionReason,
      long nowNanos,
      Runnable stopAtApproach) {
    GameHooks.ownThread();
    if (this.lifecycle != null
        && !sameAction(
            body, residentId, residentGeneration, actionId, targetId, furnitureGeneration)) {
      if (this.lifecycle.phase() != ResidentRestLifecycle.Phase.DONE) {
        requestStand(
            sameActionIdentity(body, residentId, residentGeneration, actionId, targetId)
                ? "target_lost"
                : "action_replaced");
        advanceExit();
        return snapshot();
      }
      clearFinished();
    }
    if (lifecycle == null) {
      Status rejected =
          start(
              body,
              residentId,
              residentGeneration,
              actionId,
              targetId,
              furniture,
              furnitureGeneration,
              durationSeconds,
              nowNanos);
      if (rejected != null) return rejected;
    }
    if (furniture == null || furniture != this.furniture || !validFurniture(this.furniture)) {
      requestStand("target_lost");
    } else if (body.isDead()) {
      requestStand("dead");
    } else if (interruptionReason != null && !interruptionReason.isBlank()) {
      requestStand(interruptionReason);
    }
    advance(nowNanos, Objects.requireNonNull(stopAtApproach));
    return snapshot();
  }

  /** Request cleanup when a controller is disposed; the lease remains held until exit is proven. */
  Status interrupt(String reason) {
    GameHooks.ownThread();
    if (lifecycle == null) return idleStatus();
    requestStand(reason == null || reason.isBlank() ? "cancelled" : reason);
    advanceExit();
    return snapshot();
  }

  private Status start(
      IsoPlayer body,
      String residentId,
      long residentGeneration,
      String actionId,
      String targetId,
      IsoObject furniture,
      long furnitureGeneration,
      int durationSeconds,
      long nowNanos) {
    if (body == null
        || residentId == null
        || residentId.isBlank()
        || actionId == null
        || actionId.isBlank()
        || targetId == null
        || targetId.isBlank()) return failed(actionId, targetId, "rest_target_required");
    if (furniture == null || !validFurniture(furniture))
      return failed(actionId, targetId, "rest_target_unavailable");
    if (durationSeconds < 0 || durationSeconds > 180)
      return failed(actionId, targetId, "rest_duration_1_to_180");

    this.body = body;
    this.furniture = furniture;
    this.targetId = targetId;
    this.owner =
        new ResidentSeatReservations.Owner(
            residentId, residentGeneration, actionId, targetId, furnitureGeneration);
    this.lifecycle = new ResidentRestLifecycle(minimumSeconds, maximumSeconds);
    this.requestedSeconds = durationSeconds;
    if (!reservations.reserve(furniture, owner)) return finishWithoutSeat("seat_reserved");
    leaseHeld = true;
    if (furniture.isFurnitureOccupied(body)) return finishWithoutSeat("seat_occupied");
    try {
      pose = findSeatPose(body, furniture);
    } catch (RuntimeException failure) {
      return finishWithoutSeat("seat_pose_unavailable");
    }
    if (pose == null) return finishWithoutSeat("seat_pose_unavailable");
    if (body.isDead()) {
      lifecycle.requestStand("dead");
      releaseBeforeEntry();
      return snapshot();
    }
    return null;
  }

  private void advance(long nowNanos, Runnable stopAtApproach) {
    if (lifecycle == null || lifecycle.phase() == ResidentRestLifecycle.Phase.DONE) return;
    if (lifecycle.phase() == ResidentRestLifecycle.Phase.APPROACH) {
      if (!atSeatPoseThen(stopAtApproach, this::beginNativeEntry)) return;
    }
    if (lifecycle.phase() == ResidentRestLifecycle.Phase.ENTER) {
      if (body.isCurrentState(PlayerSitOnFurnitureState.instance())
          && body.isSittingOnFurniture()
          && body.getSitOnFurnitureObject() == furniture) {
        lifecycle.entered(nowNanos);
      } else {
        lifecycle.uncertain("native_sit_entry_unconfirmed");
        return;
      }
    }
    if (lifecycle.phase() == ResidentRestLifecycle.Phase.REST) {
      if (!body.isCurrentState(PlayerSitOnFurnitureState.instance())
          || !body.isSittingOnFurniture()
          || body.getSitOnFurnitureObject() != furniture) {
        lifecycle.requestStand("native_sit_interrupted");
        advanceExit();
        return;
      }
      body.updateEnduranceWhileSitting();
      double endurance = body.getStats().get(CharacterStat.ENDURANCE);
      if (lifecycle.shouldStand(nowNanos, endurance, requestedSeconds))
        requestStand("rest_complete");
    }
    if (lifecycle.phase() == ResidentRestLifecycle.Phase.STAND) advanceExit();
  }

  /** Stop locomotion and enter native sitting only after the exact selected pose is reached. */
  private void beginNativeEntry() {
    if (furniture.isFurnitureOccupied(body)) {
      requestStand("seat_occupied");
      releaseBeforeEntry();
      return;
    }
    if (!lifecycle.beginEntry()) {
      lifecycle.uncertain("rest_entry_transition");
      return;
    }
    enterNativeState();
  }

  private void enterNativeState() {
    PlayerSitOnFurnitureState state = PlayerSitOnFurnitureState.instance();
    try {
      body.set(PlayerSitOnFurnitureState.DIR, pose.direction());
      body.set(PlayerSitOnFurnitureState.SIT_OBJECT, furniture);
      body.set(PlayerSitOnFurnitureState.BEFORE_SIT_DIR, pose.side());
      body.setSitOnFurnitureDirection(pose.direction());
      body.setSitOnFurnitureObject(furniture);
      body.setVariable("SitOnFurnitureDirection", pose.side());
      body.changeState(state);
      // Clients start the sitting animation from this action event, which the stock State packet
      // copies from the body's pending events. Pooled bodies skip the stock action-context update,
      // so clear it after sending or the Exit packet would replay it and seat the replica again.
      body.reportEvent(SIT_EVENT);
      try {
        ServerActors.sendResidentState(body, state, State.Stage.Enter);
      } finally {
        body.getActionContext().clearEvent(SIT_EVENT);
      }
    } catch (RuntimeException failure) {
      lifecycle.uncertain("native_sit_entry_failed");
    }
  }

  private void requestStand(String reason) {
    if (lifecycle == null || lifecycle.phase() == ResidentRestLifecycle.Phase.DONE) return;
    if (lifecycle.phase() == ResidentRestLifecycle.Phase.APPROACH) {
      lifecycle.requestStand(reason);
      releaseBeforeEntry();
      return;
    }
    lifecycle.requestStand(reason);
  }

  private void advanceExit() {
    if (lifecycle == null || lifecycle.phase() != ResidentRestLifecycle.Phase.STAND) return;
    PlayerSitOnFurnitureState state = PlayerSitOnFurnitureState.instance();
    if (body.isCurrentState(state)) {
      try {
        body.setVariable("forceGetUp", true);
        body.setVariable("pressedRunButton", true);
        body.setVariable("getUpQuick", true);
        body.changeState(IdleState.instance());
      } catch (RuntimeException failure) {
        if (body.isCurrentState(state)) {
          lifecycle.uncertain("native_sit_exit_failed");
          return;
        }
      }
    }
    if (body.isCurrentState(state)) {
      lifecycle.uncertain("native_sit_exit_unconfirmed");
      return;
    }
    try {
      if (!exitPacketSent) {
        body.set(PlayerSitOnFurnitureState.DIR, ownerDirection());
        body.set(PlayerSitOnFurnitureState.SIT_OBJECT, furniture);
        body.set(PlayerSitOnFurnitureState.BEFORE_SIT_DIR, pose.side());
        ServerActors.sendResidentState(body, state, State.Stage.Exit);
        exitPacketSent = true;
      }
      state.abortSitting(body);
    } catch (RuntimeException failure) {
      lifecycle.uncertain("native_sit_exit_cleanup_failed");
      return;
    }
    if (body.isCurrentState(state)
        || body.isSittingOnFurniture()
        || body.getSitOnFurnitureObject() != null) {
      lifecycle.uncertain("native_sit_exit_unconfirmed");
      return;
    }
    if (lifecycle.exited()) releaseLease();
  }

  private IsoDirections ownerDirection() {
    return pose.direction();
  }

  private void releaseBeforeEntry() {
    if (body.isCurrentState(PlayerSitOnFurnitureState.instance())
        || body.isSittingOnFurniture()
        || body.getSitOnFurnitureObject() == furniture) {
      lifecycle.uncertain("native_sit_entry_state_unexpected");
      return;
    }
    lifecycle.exited();
    releaseLease();
  }

  private void releaseLease() {
    if (leaseHeld) {
      if (!reservations.release(furniture, owner)) {
        lifecycle.uncertain("seat_lease_release_mismatch");
        return;
      }
      leaseHeld = false;
    }
  }

  private Status finishWithoutSeat(String reason) {
    lifecycle.requestStand(reason);
    lifecycle.exited();
    releaseLease();
    return snapshot();
  }

  private boolean sameAction(
      IsoPlayer body,
      String residentId,
      long residentGeneration,
      String actionId,
      String targetId,
      long furnitureGeneration) {
    return sameActionIdentity(body, residentId, residentGeneration, actionId, targetId)
        && owner.furnitureGeneration() == furnitureGeneration;
  }

  private boolean sameActionIdentity(
      IsoPlayer body,
      String residentId,
      long residentGeneration,
      String actionId,
      String targetId) {
    return this.body == body
        && owner != null
        && owner.residentId().equals(residentId)
        && owner.residentGeneration() == residentGeneration
        && owner.actionId().equals(actionId)
        && owner.targetId().equals(targetId);
  }

  private static boolean validFurniture(IsoObject object) {
    if (object == null || ServerMap.instance == null) return false;
    var square = object.getSquare();
    if (square == null || object.getObjectIndex() < 0) return false;
    return ServerMap.instance.getGridSquare(square.getX(), square.getY(), square.getZ()) == square
        && square.getObjects().contains(object);
  }

  private boolean atSeatPoseThen(Runnable stopAtApproach, Runnable enterNativeState) {
    if (pose == null) return false;
    return atSeatPoseThen(
        body.getX(),
        body.getY(),
        body.getZ(),
        pose.x(),
        pose.y(),
        pose.z(),
        stopAtApproach,
        enterNativeState);
  }

  /** Run both approach callbacks only after the native seat-pose tolerance is satisfied. */
  static boolean atSeatPoseThen(
      double actorX,
      double actorY,
      double actorZ,
      double poseX,
      double poseY,
      double poseZ,
      Runnable stopAtApproach,
      Runnable enterNativeState) {
    Objects.requireNonNull(stopAtApproach);
    Objects.requireNonNull(enterNativeState);
    if (!atSeatPose(actorX, actorY, actorZ, poseX, poseY, poseZ)) return false;
    stopAtApproach.run();
    enterNativeState.run();
    return true;
  }

  private static boolean atSeatPose(
      double actorX, double actorY, double actorZ, double poseX, double poseY, double poseZ) {
    return (int) Math.floor(actorZ) == (int) Math.floor(poseZ)
        && Math.hypot(actorX - poseX, actorY - poseY) <= 0.6;
  }

  private static SeatApproach findSeatPose(IsoPlayer body, IsoObject furniture) {
    SeatingManager manager = SeatingManager.getInstance();
    if (manager == null) return null;
    SeatApproach best = null;
    double bestDistance = Double.POSITIVE_INFINITY;
    String[] sides = {"Front", "Left", "Right"};
    IsoDirections[] directions = {
      IsoDirections.N, IsoDirections.E, IsoDirections.S, IsoDirections.W
    };
    for (IsoDirections direction : directions) {
      for (String side : sides) {
        Vector3f position = new Vector3f();
        if (!manager.getAdjacentPosition(
            body,
            furniture,
            direction.name(),
            side,
            "sitonfurniture",
            "SitOnFurniture" + side,
            position)) continue;
        var square =
            ServerMap.instance.getGridSquare(
                (int) Math.floor(position.x),
                (int) Math.floor(position.y),
                (int) Math.floor(position.z));
        if (square == null
            || !square.TreatAsSolidFloor()
            || !square.isFree(false)
            || square.HasStairs()) continue;
        double distance =
            Math.hypot(body.getX() - position.x, body.getY() - position.y)
                + Math.abs(body.getZ() - position.z) * 1000;
        if (distance < bestDistance) {
          bestDistance = distance;
          best = new SeatApproach(position.x, position.y, position.z, direction, side);
        }
      }
    }
    return best;
  }

  private Status snapshot() {
    if (lifecycle == null) return lastStatus == null ? idleStatus() : lastStatus;
    ResidentRestLifecycle.Phase phase = lifecycle.phase();
    String state =
        phase == ResidentRestLifecycle.Phase.DONE
            ? lifecycle.stopReason().isEmpty()
                    || Objects.equals(lifecycle.stopReason(), "rest_complete")
                ? "completed"
                : isFailure(lifecycle.stopReason()) ? "failed" : "cancelled"
            : phase == ResidentRestLifecycle.Phase.UNCERTAIN ? "uncertain" : "running";
    Status status =
        new Status(
            owner.actionId(),
            targetId,
            state,
            phase.name().toLowerCase(),
            lifecycle.stopReason(),
            pose == null ? 0 : pose.x(),
            pose == null ? 0 : pose.y(),
            pose == null ? 0 : pose.z(),
            leaseHeld);
    if (phase == ResidentRestLifecycle.Phase.DONE) lastStatus = status;
    return status;
  }

  private static Status failed(String actionId, String targetId, String reason) {
    return new Status(
        actionId == null ? "" : actionId,
        targetId == null ? "" : targetId,
        "failed",
        "done",
        reason,
        0,
        0,
        0,
        false);
  }

  private static Status idleStatus() {
    return new Status("", "", "idle", "approach", "", 0, 0, 0, false);
  }

  private static boolean isFailure(String reason) {
    return Objects.equals(reason, "target_lost")
        || Objects.equals(reason, "dead")
        || Objects.equals(reason, "seat_reserved")
        || Objects.equals(reason, "seat_occupied")
        || Objects.equals(reason, "seat_pose_unavailable")
        || Objects.equals(reason, "rest_target_required")
        || Objects.equals(reason, "rest_target_unavailable")
        || Objects.equals(reason, "rest_duration_1_to_180");
  }

  private void clearFinished() {
    if (lifecycle == null || lifecycle.phase() != ResidentRestLifecycle.Phase.DONE) return;
    body = null;
    furniture = null;
    owner = null;
    lifecycle = null;
    pose = null;
    targetId = "";
    requestedSeconds = 0;
    leaseHeld = false;
    exitPacketSent = false;
  }
}
