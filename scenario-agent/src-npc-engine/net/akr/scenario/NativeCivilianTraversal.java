package net.akr.scenario;

import static net.akr.scenario.npc.core.CivilianNavigation.*;

import java.util.*;
import net.akr.scenario.npc.core.CivilianMovementPolicy;
import net.akr.scenario.npc.core.CivilianPool;
import net.akr.scenario.npc.core.CivilianTraversal;
import zombie.characters.IsoPlayer;

/**
 * Candidate walking/door executor. Full traversal is deliberately reported incomplete, not
 * emulated.
 */
public final class NativeCivilianTraversal implements CivilianTraversal.Port {
  enum CourtesyProgress {
    WAITING,
    MOVING,
    COMPLETE,
    BLOCKED,
    THREAT
  }

  private final CivilianPool.Token token;
  private final IsoPlayer body;
  private final NativeCivilianActors actors;
  private final NativeCivilianAvoidance avoidance;
  private CivilianTraversal.ActionKey active;
  private Step from, to;
  private long lastFrame;
  private double remaining, speed = 1.45;
  private boolean doorOpened, cautious;
  private final CivilianMovementPolicy.MovementPrediction prediction =
      new CivilianMovementPolicy.MovementPrediction();
  private boolean avoidanceLimited;

  public NativeCivilianTraversal(
      CivilianPool.Token token, IsoPlayer body, NativeCivilianActors actors) {
    this.token = token;
    this.body = body;
    this.actors = actors;
    avoidance = new NativeCivilianAvoidance(body);
  }

  public void speed(double value) {
    if (value != 1.45 && value != 2.6)
      throw new IllegalArgumentException("unqualified_animation_speed");
    speed = value;
  }

  public void frame() {
    prediction.reset();
    avoidanceLimited = false;
    actors.beginMovementFrame(body);
    actors.locomotionTick(body);
    long now = System.nanoTime();
    remaining = lastFrame == 0 ? 0 : Math.min(.25, (now - lastFrame) / 1e9);
    lastFrame = now;
  }

  public void endFrame() {
    try {
      actors.endMovementFrame(
          body, Math.min(prediction.distance(), actors.commandedSpeed(body) * .6));
    } finally {
      prediction.reset();
    }
  }

  public void forecast(Result route, int next, Result continuation, boolean stopping) {
    prediction.reset();
    cautious = active != null && to.action() == Action.DOOR;
    if (active == null || avoidanceLimited) return;
    double dx = to.at().x() + .5 - body.getX(),
        dy = to.at().y() + .5 - body.getY(),
        length = Math.hypot(dx, dy);
    if (length < .001) return;
    dx /= length;
    dy /= length;
    var previous =
        new Tile(
            (int) Math.floor(body.getX()),
            (int) Math.floor(body.getY()),
            (int) Math.floor(body.getZ()));
    for (var part : new Result[] {route, continuation}) {
      if (part == null) break;
      int start = part == route ? next : 1;
      for (int i = start;
          i < (stopping ? Math.min(start + 1, part.route().size()) : part.route().size());
          i++) {
        var target = part.route().get(i);
        double tx = target.at().x() + .5 - body.getX(), ty = target.at().y() + .5 - body.getY();
        double along = tx * dx + ty * dy;
        if (target.action() != Action.WALK
            || target.at().z() != (int) body.getZ()
            || along < 0
            || Math.abs(tx * dy - ty * dx) > .02) {
          cautious = prediction.distance() < 2;
          return;
        }
        // Prediction may cross collinear tile boundaries, never an unverified turn/door.
        if (!previous.equals(target.at())) {
          var edge = NativeCivilianGeometry.classify(body, previous, target.at());
          if (!edge.permitted() || edge.action() != Action.WALK) {
            cautious = true;
            return;
          }
        }
        double corridorDistance = Math.min(along, actors.commandedSpeed(body) * .6);
        float corridorX = (float) (body.getX() + dx * corridorDistance),
            corridorY = (float) (body.getY() + dy * corridorDistance);
        boolean corridorClear =
            corridorDistance > .01
                && avoidance.predictionClear(corridorX, corridorY, actors.commandedSpeed(body))
                && NativeCivilianActors.collisionClear(
                    body, corridorX, corridorY, (int) body.getZ());
        prediction.setVerified(actors.commandedSpeed(body) * .6, corridorDistance, corridorClear);
        if (!corridorClear) {
          cautious = true;
          return;
        }
        previous = target.at();
        if (stopping || along >= actors.commandedSpeed(body) * .6) return;
      }
    }
  }

  public void pause() {
    avoidance.release();
    lastFrame = System.nanoTime();
    remaining = 0;
    actors.stop(body);
    actors.locomotionTick(body);
  }

  float[] courtesyTarget(float requesterX, float requesterY) {
    if (active != null) return null;
    return avoidance.courtesyTarget(requesterX, requesterY);
  }

  /** A brief route-less WALK using this Actor's own frame, token and collision-checked port. */
  CourtesyProgress courtesyWalk(float tx, float ty) {
    GameHooks.ownThread();
    prediction.reset();
    if (active != null || body.isDead()) return CourtesyProgress.BLOCKED;
    frame();
    try {
      double distance = Math.hypot(tx - body.getX(), ty - body.getY());
      if (distance <= .08) {
        actors.stop(body);
        return CourtesyProgress.COMPLETE;
      }
      if (remaining <= 0) return CourtesyProgress.WAITING;
      double effective = actors.movementSpeed(body, NativeCivilianActors.Gait.WALK);
      double dt = Math.min(remaining, distance / Math.max(.001, effective));
      // The native WALK transition begins at zero velocity. Retain the intent while it
      // accelerates; a zero-length sweep cannot increase pre-existing body clearance.
      if (effective * dt <= .001) return CourtesyProgress.WAITING;
      var check = avoidance.courtesyClear(tx, ty, effective, dt);
      if (check == NativeCivilianAvoidance.CourtesyCheck.THREAT) return CourtesyProgress.THREAT;
      if (check != NativeCivilianAvoidance.CourtesyCheck.CLEAR) return CourtesyProgress.BLOCKED;
      if (!actors.walk(token, body, tx, ty, effective, dt)) {
        avoidance.reason = "courtesy_native:" + actors.movementFailure(body);
        return CourtesyProgress.BLOCKED;
      }
      prediction.verifyToward(
          body.getX(),
          body.getY(),
          tx,
          ty,
          effective * .6,
          (fromX, fromY, corridorX, corridorY) ->
              NativeCivilianActors.collisionClear(
                      body, (float) corridorX, (float) corridorY, (int) body.getZ())
                  && avoidance.courtesyPredictionClear((float) corridorX, (float) corridorY));
      return Math.hypot(tx - body.getX(), ty - body.getY()) <= .08
          ? CourtesyProgress.COMPLETE
          : CourtesyProgress.MOVING;
    } finally {
      endFrame();
    }
  }

  IsoPlayer blockedActor() {
    return avoidance.blockedActor();
  }

  String courtesyReason() {
    return avoidance.reason;
  }

  /** A stopped plain walk (or already-opened door step) has no pending native interaction. */
  boolean interruptibleWalkingWait() {
    return active != null
        && to != null
        && (to.action() == Action.WALK || to.action() == Action.DOOR && doorOpened)
        && actors.commandedSpeed(body) <= .01
        && avoidance.reason.startsWith("yield_");
  }

  boolean nativeActionActive() {
    return active != null;
  }

  public boolean at(Step step) {
    return Math.floor(body.getZ()) == step.at().z()
        && Math.hypot(body.getX() - step.at().x() - .5, body.getY() - step.at().y() - .5) < .01;
  }

  public boolean supported(Action action) {
    return NativeCivilianGeometry.executableActions().contains(action);
  }

  public boolean valid(Step from, Step to) {
    var p = NativeCivilianGeometry.classify(body, from.at(), to.at());
    return p.permitted()
        && (p.action() == to.action() || to.action() == Action.DOOR && p.action() == Action.WALK);
  }

  public void begin(CivilianTraversal.ActionKey key, Step from, Step to) {
    GameHooks.ownThread();
    if (!key.route().actor().equals(token)) throw new IllegalArgumentException("stale_actor");
    if (key.equals(active)) return;
    if (active != null) throw new IllegalStateException("native_action_owned");
    if (!supported(to.action()))
      throw new IllegalStateException("native_traversal_execution_pending:" + to.action());
    active = key;
    this.from = from;
    this.to = to;
    avoidance.segment(
        from.at().x() + .5f, from.at().y() + .5f, to.at().x() + .5f, to.at().y() + .5f);
    doorOpened = to.action() != Action.DOOR;
  }

  public CivilianTraversal.Outcome observe(CivilianTraversal.ActionKey key) {
    GameHooks.ownThread();
    if (!key.equals(active)) throw new IllegalArgumentException("stale_action");
    if (body.isDead()) return CivilianTraversal.Outcome.DEAD;
    if (!doorOpened) {
      var current = NativeCivilianGeometry.classify(body, from.at(), to.at());
      doorOpened =
          current.permitted() && current.action() == Action.WALK
              || NativeCivilianGeometry.openDoor(body, from.at(), to.at());
      if (!doorOpened) return CivilianTraversal.Outcome.BLOCKED;
    }
    if (Math.floor(body.getZ()) != to.at().z()) return CivilianTraversal.Outcome.BLOCKED;
    float tx = to.at().x() + .5f, ty = to.at().y() + .5f;
    if (Math.hypot(body.getX() - tx, body.getY() - ty) < .01) {
      avoidance.release();
      active = null;
      return CivilianTraversal.Outcome.COMPLETE;
    }
    if (remaining <= 0) return CivilianTraversal.Outcome.WORKING;
    double effective =
        actors.movementSpeed(
            body,
            speed > 1.6 && !cautious && to.action() == Action.WALK
                ? NativeCivilianActors.Gait.RUN
                : NativeCivilianActors.Gait.WALK);
    double distance = Math.hypot(body.getX() - tx, body.getY() - ty),
        dt = Math.min(remaining, distance / Math.max(.001, effective));
    remaining = Math.max(0, remaining - dt);
    var target = avoidance.choose(tx, ty, effective, dt, to.action() == Action.WALK);
    if (target.detour() || target.waiting() || !avoidance.predictionClear(tx, ty, effective)) {
      prediction.reset();
      cautious = true;
      avoidanceLimited = true;
    }
    if (target.waiting()) {
      actors.stop(body);
      return target.blocked()
          ? CivilianTraversal.Outcome.BLOCKED
          : CivilianTraversal.Outcome.WORKING;
    }
    if (!actors.walk(token, body, target.x(), target.y(), effective, dt))
      return CivilianTraversal.Outcome.BLOCKED;
    if (Math.hypot(body.getX() - tx, body.getY() - ty) < .01) {
      avoidance.release();
      active = null;
      return CivilianTraversal.Outcome.COMPLETE;
    }
    return CivilianTraversal.Outcome.WORKING;
  }

  java.util.Set<net.akr.scenario.npc.core.CivilianNavigation.Tile> blockedTiles() {
    return avoidance.blockedTiles();
  }

  public void stop(CivilianTraversal.ActionKey key) {
    GameHooks.ownThread();
    if (active != null && !key.equals(active)) throw new IllegalArgumentException("stale_action");
    avoidance.release();
    actors.stop(body);
    active = null;
  }

  String avoidanceReason() {
    return avoidance.reason;
  }

  public static Map<Action, String> qualification() {
    return Map.of(
        Action.WALK,
        "candidate: prior one-Actor movement evidence; new pool unvalidated",
        Action.DOOR,
        "candidate: native open and collision; unvalidated",
        Action.STAIRS,
        "blocked: native placement/state advancement gate",
        Action.WINDOW,
        "blocked: native state/animation execution and exactly-once effects gate",
        Action.LOW_FENCE,
        "blocked: native state/animation execution and exactly-once effects gate",
        Action.HIGH_WALL,
        "blocked: server outcome calculation uses local-player branches");
  }
}
