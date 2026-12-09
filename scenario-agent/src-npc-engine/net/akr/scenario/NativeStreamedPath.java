package net.akr.scenario;

import static net.akr.scenario.npc.core.CivilianNavigation.*;

import java.util.*;
import net.akr.scenario.npc.core.CivilianNavigationDiagnostics;
import net.akr.scenario.protocol.NpcControl;
import zombie.characters.IsoPlayer;

/** Detached C++ proposal followed by incremental, game-thread native edge validation. */
final class NativeStreamedPath {
  private static final String FAILURE_TRACE_PROPERTY = "akr.scenario.streamedPath.failureTrace";
  private static final int DIAGNOSTIC_LIMIT = 4;

  record RejectedCandidate(
      Key key,
      long planRevision,
      String stage,
      String reason,
      String obstacle,
      Tile goal,
      Tile from,
      Tile to,
      List<Tile> excerpt) {}

  private final PlannerTransport transport;
  private final IsoPlayer actor;
  private final Key key;
  private final Tile start, goal;
  private final long planRevision, began;
  private final List<NpcControl.NavigationEdge> overlays = new ArrayList<>();
  private final List<CivilianNavigationDiagnostics.FailedEdge> feedbackEdges;
  private final List<NpcControl.NavigationTile> liveTiles = new ArrayList<>();
  private final List<Tile> captureTiles = new ArrayList<>();
  private final boolean traceFailures = Boolean.getBoolean(FAILURE_TRACE_PROPERTY);
  private final List<String> edgeDiagnostics = traceFailures ? new ArrayList<>() : List.of();
  private final List<String> correctionDiagnostics = traceFailures ? new ArrayList<>() : List.of();
  private final ArrayDeque<RejectedCandidate> rejectedCandidates = new ArrayDeque<>();
  private int captureCursor, captureEdge;
  private int liveEdges;
  private boolean captured;
  private final List<Step> validated = new ArrayList<>();
  private NpcControl.NavigationResult candidate;
  private long request;
  private final boolean speculative;
  private Result result;
  private int cursor, corrections;
  private String stage = "QUEUED", reason = "";
  private long progress, nativeProgressAt;
  private long lastRequest;
  private NpcControl.NavigationRequest lastQuery;
  private String workerState = "NOT_SUBMITTED";
  private String admissionFailure = "";
  private NpcControl.NavigationResult workerObservation;
  private String validationFailure = "";
  private Tile failedFrom, failedTo;
  private String failedObstacle = "";

  NativeStreamedPath(
      PlannerTransport transport,
      IsoPlayer actor,
      Key key,
      Tile start,
      Tile goal,
      long planRevision,
      long now) {
    this(transport, actor, key, start, goal, planRevision, now, false, List.of());
  }

  NativeStreamedPath(
      PlannerTransport transport,
      IsoPlayer actor,
      Key key,
      Tile start,
      Tile goal,
      long planRevision,
      long now,
      boolean speculative) {
    this(transport, actor, key, start, goal, planRevision, now, speculative, List.of());
  }

  NativeStreamedPath(
      PlannerTransport transport,
      IsoPlayer actor,
      Key key,
      Tile start,
      Tile goal,
      long planRevision,
      long now,
      boolean speculative,
      List<CivilianNavigationDiagnostics.FailedEdge> feedbackEdges) {
    this.speculative = speculative;
    this.feedbackEdges = List.copyOf(feedbackEdges);
    this.transport = transport;
    this.actor = actor;
    this.key = key;
    this.start = start;
    this.goal = goal;
    this.planRevision = planRevision;
    began = now;
    stage = "CAPTURING";
    var distinct = new LinkedHashSet<Tile>();
    for (Tile center : List.of(start, goal)) {
      int radius = center.equals(goal) ? 2 : 1;
      for (int dy = -radius; dy <= radius; dy++)
        for (int dx = -radius; dx <= radius; dx++)
          if (center.equals(goal) || dx == 0 || dy == 0)
            distinct.add(new Tile(center.x() + dx, center.y() + dy, center.z()));
    }
    captureTiles.addAll(distinct);
  }

  private static NpcControl.Point point(Tile p) {
    return NpcControl.Point.newBuilder().setX(p.x() + .5).setY(p.y() + .5).setZ(p.z()).build();
  }

  private static Tile tile(NpcControl.Point p) {
    return new Tile((int) Math.floor(p.getX()), (int) Math.floor(p.getY()), p.getZ());
  }

  private void submit(long now) {
    candidate = null;
    validated.clear();
    failedFrom = failedTo = null;
    failedObstacle = "";
    cursor = 0;
    stage = "QUEUED";
    var q =
        NpcControl.NavigationRequest.newBuilder()
            .setResidentId(key.actor().resident())
            .setGeneration(key.actor().generation())
            .setActionRevision(key.actionRevision())
            .setOverlayRevision(key.mapRevision())
            .setPlanRevision(planRevision)
            .setSpeculative(speculative)
            .setMapId(transport.mapIdentity)
            .setStart(point(start))
            .setGoal(point(goal))
            .addAllOverlays(overlays)
            .addAllTiles(liveTiles)
            .build();
    lastQuery = q;
    request = transport.submitPath(q, now);
    lastRequest = request;
    workerObservation = null;
    workerState = request == 0 ? "ADMISSION_REJECTED" : "QUEUED";
    admissionFailure = request == 0 ? "worker_admission" : "";
    if (request == 0) finish(Status.BUDGET_EXHAUSTED, "worker_admission");
  }

  private void finish(Status status, String why) {
    String failedStage = stage;
    if (status != Status.FOUND)
      rejectCandidate(
          failedStage,
          why,
          failedObstacle,
          failedFrom,
          failedTo,
          failedFrom == null ? -1 : Math.max(0, cursor - 1));
    reason = why;
    stage = status.toString();
    result =
        new Result(
            key,
            status,
            status == Status.FOUND ? List.copyOf(validated) : List.of(),
            candidate == null ? 0 : candidate.getExpansions(),
            0);
    if (status != Status.FOUND) traceFailure(status, why);
  }

  private void rejectCandidate(
      String rejectedStage, String why, String obstacle, Tile from, Tile to, int edgeIndex) {
    var points = new ArrayList<Tile>();
    if (candidate != null)
      for (int i = 0; i < candidate.getStepsCount() && i < 128; i++)
        points.add(tile(candidate.getSteps(i).getPosition()));
    var excerpt = CivilianNavigationDiagnostics.excerpt(points, edgeIndex, from, to);
    rejectedCandidates.addLast(
        new RejectedCandidate(
            key,
            planRevision,
            compact(rejectedStage, 64),
            compact(why, 320),
            compact(obstacle, 128),
            goal,
            from,
            to,
            excerpt));
    while (rejectedCandidates.size() > DIAGNOSTIC_LIMIT) rejectedCandidates.removeFirst();
  }

  private void includeFeedbackEdges() {
    for (var edge : feedbackEdges) {
      overlays.add(
          NpcControl.NavigationEdge.newBuilder()
              .setFrom(point(edge.from()))
              .setTo(point(edge.to()))
              .setAction(0)
              .build());
    }
  }

  /** Emit one replayable request/result record only after a failed path. */
  private void traceFailure(Status status, String why) {
    if (!traceFailures) return;
    var q = lastQuery;
    var w = workerObservation;
    var line =
        new StringBuilder(2048).append("[NativeStreamedPathFailure] request=").append(lastRequest);
    line.append(" actor=")
        .append(compact(q == null ? key.actor().resident() : q.getResidentId(), 128))
        .append('#')
        .append(q == null ? key.actor().generation() : q.getGeneration())
        .append(" action=")
        .append(q == null ? key.actionRevision() : q.getActionRevision())
        .append(" overlay=")
        .append(q == null ? key.mapRevision() : q.getOverlayRevision())
        .append(" plan=")
        .append(q == null ? planRevision : q.getPlanRevision())
        .append(" map=")
        .append(compact(q == null ? transport.mapIdentity : q.getMapId(), 128))
        .append(" start=")
        .append(start.x())
        .append(',')
        .append(start.y())
        .append(',')
        .append(start.z())
        .append(" goal=")
        .append(goal.x())
        .append(',')
        .append(goal.y())
        .append(',')
        .append(goal.z())
        .append(" speculative=")
        .append(speculative)
        .append(" status=")
        .append(status)
        .append(" reason=")
        .append(compact(why, 128))
        .append(" worker=")
        .append(w == null ? workerState : compact(w.getState(), 64))
        .append(" worker_reason=")
        .append(compact(w == null ? admissionFailure : w.getReason(), 128))
        .append(" expansions=")
        .append(w == null ? 0 : w.getExpansions())
        .append(" query_b64=")
        .append(q == null ? "none" : encoded(q.toByteArray()))
        .append(" worker_b64=")
        .append(w == null ? "none" : encoded(w.toByteArray()))
        .append(" capture_edges=")
        .append(edgeDiagnostics)
        .append(" corrections=")
        .append(correctionDiagnostics);
    if (!validationFailure.isEmpty()) line.append(" validation_failure=").append(validationFailure);
    System.out.println(line);
  }

  private static String encoded(byte[] bytes) {
    return bytes.length > PlannerTransport.MAX_FRAME
        ? "oversize:" + bytes.length
        : Base64.getEncoder().encodeToString(bytes);
  }

  private static String compact(String value, int limit) {
    if (value == null) return "";
    var out = new StringBuilder(Math.min(value.length(), limit));
    for (int i = 0; i < value.length() && i < limit; i++) {
      char c = value.charAt(i);
      out.append(Character.isLetterOrDigit(c) || "_.:-".indexOf(c) >= 0 ? c : '_');
    }
    return out.toString();
  }

  private static String edgeTrace(
      Tile from, Tile to, String code, String action, boolean permitted, String why) {
    return from.x()
        + ","
        + from.y()
        + ","
        + from.z()
        + ">"
        + to.x()
        + ","
        + to.y()
        + ","
        + to.z()
        + ":"
        + code
        + "/"
        + action
        + "/"
        + permitted
        + "/"
        + compact(why, 64);
  }

  /** A single native classification may overrun the deadline; no loop starts after it. */
  void advance(long now, long deadline) {
    if (result != null) return;
    if (now - began > 30_000_000_000L) {
      cancel();
      finish(Status.BUDGET_EXHAUSTED, "preparation_deadline");
      return;
    }
    if (!captured) {
      while (captureCursor < captureTiles.size() && System.nanoTime() < deadline) {
        Tile tile = captureTiles.get(captureCursor++);
        var square = zombie.network.ServerMap.instance.getGridSquare(tile.x(), tile.y(), tile.z());
        if (square != null)
          liveTiles.add(
              NpcControl.NavigationTile.newBuilder()
                  .setPosition(point(tile))
                  .setWalkable(
                      square.TreatAsSolidFloor() && square.isFree(false) && !square.HasStairs())
                  .build());
        progress++;
      }
      if (captureCursor < captureTiles.size()) return;
      while (captureEdge < captureTiles.size() * 4 && System.nanoTime() < deadline) {
        Tile from = captureTiles.get(captureEdge / 4);
        int direction = captureEdge++ % 4;
        Tile to =
            new Tile(
                from.x() + (direction == 0 ? 1 : direction == 1 ? -1 : 0),
                from.y() + (direction == 2 ? 1 : direction == 3 ? -1 : 0),
                from.z());
        var passage = NativeCivilianGeometry.classify(actor, from, to);
        boolean submitted = !"unloaded".equals(passage.reason());
        int action =
            passage.permitted() && passage.action() == Action.WALK
                ? 1
                : passage.permitted() && passage.action() == Action.DOOR ? 2 : 0;
        if (traceFailures)
          edgeDiagnostics.add(
              edgeTrace(
                  from,
                  to,
                  submitted ? Integer.toString(action) : "-",
                  passage.action() == null ? "-" : passage.action().name(),
                  passage.permitted(),
                  passage.reason()));
        if (submitted) {
          overlays.add(
              NpcControl.NavigationEdge.newBuilder()
                  .setFrom(point(from))
                  .setTo(point(to))
                  .setAction(action)
                  .build());
        }
        progress++;
      }
      if (captureEdge < captureTiles.size() * 4) return;
      includeFeedbackEdges();
      liveEdges = overlays.size();
      captured = true;
      submit(now);
      if (result != null) return;
    }
    if (candidate == null) {
      candidate = transport.pollPath(request);
      if (candidate == null) {
        var update = transport.pathProgress.get(request);
        stage = update == null ? "QUEUED" : update.getState();
        if (update != null) {
          workerObservation = update;
          workerState = update.getState();
          progress = Math.max(progress, update.getExpansions());
        }
        return;
      }
      workerObservation = candidate;
      workerState = candidate.getState();
      stage = candidate.getState();
      request = 0;
      if (!candidate.getResidentId().equals(key.actor().resident())
          || candidate.getGeneration() != key.actor().generation()
          || candidate.getActionRevision() != key.actionRevision()
          || candidate.getOverlayRevision() != key.mapRevision()
          || candidate.getPlanRevision() != planRevision
          || !candidate.getMapId().equals(transport.mapIdentity)) {
        finish(Status.STALE, "worker_identity");
        return;
      }
      if (!candidate.getState().equals("FOUND")) {
        finish(
            candidate.getState().equals("NO_PATH") ? Status.NO_PATH : Status.BUDGET_EXHAUSTED,
            candidate.getState() + ":" + candidate.getReason());
        return;
      }
      if (candidate.getStepsCount() < 1
          || candidate.getStepsCount() > 128
          || !tile(candidate.getSteps(0).getPosition()).equals(start)) {
        finish(Status.STALE, "worker_route_shape");
        return;
      }
      validated.add(new Step(start, Action.WALK));
      cursor = 1;
      stage = "VALIDATING";
      nativeProgressAt = now;
      progress += candidate.getExpansions();
    }
    if (now - nativeProgressAt > 5_000_000_000L) {
      finish(Status.BUDGET_EXHAUSTED, "validation_no_progress");
      return;
    }
    while (cursor < candidate.getStepsCount() && System.nanoTime() < deadline) {
      Tile from = validated.getLast().at(), to = tile(candidate.getSteps(cursor).getPosition());
      var passage = NativeCivilianGeometry.classify(actor, from, to);
      if (!passage.permitted()
          || !NativeCivilianGeometry.executableActions().contains(passage.action())) {
        failedFrom = from;
        failedTo = to;
        failedObstacle = passage.reason();
        if (traceFailures)
          validationFailure =
              edgeTrace(
                  from,
                  to,
                  "0",
                  passage.action() == null ? "-" : passage.action().name(),
                  passage.permitted(),
                  passage.reason());
        if (passage.reason().equals("unloaded")) {
          finish(Status.STALE, "execution_chunk_unloaded");
          return;
        }
        if (++corrections > 16 || overlays.size() - liveEdges >= 32) {
          finish(Status.NO_PATH, "live_overlay_limit");
          return;
        }
        if (traceFailures) correctionDiagnostics.add(validationFailure);
        rejectCandidate(
            "VALIDATING",
            "native_edge_rejected:" + passage.reason(),
            passage.reason(),
            from,
            to,
            cursor - 1);
        // Include both directions: static routes must not repeatedly propose a closed passage.
        overlays.add(
            NpcControl.NavigationEdge.newBuilder()
                .setFrom(point(from))
                .setTo(point(to))
                .setAction(0)
                .build());
        overlays.add(
            NpcControl.NavigationEdge.newBuilder()
                .setFrom(point(to))
                .setTo(point(from))
                .setAction(0)
                .build());
        submit(now);
        return;
      }
      validated.add(new Step(to, passage.action()));
      cursor++;
      nativeProgressAt = now;
      progress++;
    }
    if (cursor == candidate.getStepsCount()) finish(Status.FOUND, "");
  }

  List<RejectedCandidate> drainRejectedCandidates() {
    var drained = List.copyOf(rejectedCandidates);
    rejectedCandidates.clear();
    return drained;
  }

  void cancel() {
    transport.cancelPath(request);
    request = 0;
  }

  boolean continuation() {
    return candidate != null && candidate.getContinuation();
  }

  Result result() {
    return result;
  }

  long progress() {
    return progress;
  }

  String stage() {
    return stage;
  }

  String reason() {
    return reason;
  }
}
