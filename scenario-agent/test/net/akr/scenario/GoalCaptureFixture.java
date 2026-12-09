package net.akr.scenario;

import static net.akr.scenario.npc.core.CivilianNavigation.*;

import java.util.*;
import net.akr.scenario.npc.core.CivilianGraphCapture;
import net.akr.scenario.npc.core.CivilianPool;

/** Goal-bounded loaded-graph capture and pruning checks. */
final class GoalCaptureFixture {
  private static final class GridSource implements CivilianGraphCapture.Source {
    private final Map<Tile, List<Edge>> fixedEdges;
    private final boolean openGrid;
    private long revision = 1;
    int reads;

    GridSource() {
      fixedEdges = Map.of();
      openGrid = true;
    }

    GridSource(Map<Tile, List<Edge>> edges) {
      fixedEdges = Map.copyOf(edges);
      openGrid = false;
    }

    public long revision() {
      return revision;
    }

    public double danger(Tile tile) {
      return 0;
    }

    public List<Edge> edges(Tile tile) {
      reads++;
      if (!openGrid) return fixedEdges.getOrDefault(tile, List.of());
      var edges = new ArrayList<Edge>(8);
      for (int dy = -1; dy <= 1; dy++)
        for (int dx = -1; dx <= 1; dx++)
          if (dx != 0 || dy != 0)
            edges.add(
                new Edge(
                    new Tile(tile.x() + dx, tile.y() + dy, tile.z()),
                    Action.WALK,
                    Math.hypot(dx, dy)));
      return edges;
    }
  }

  static void run() {
    earlyGoalStopsCapture();
    unreachableGoalExhaustsBound();
    diagonalEdgesRequireCapturedSupports();
    staleGoalCaptureIsRejected();
    System.out.println(
        "Goal graph capture: early target, bounded no-path, diagonal pruning and stale checks"
            + " passed");
  }

  private static void earlyGoalStopsCapture() {
    var start = new Tile(0, 0, 0);
    var goal = new Tile(2, 0, 0);
    var source = new GridSource();
    var capture = new CivilianGraphCapture(source, start, 6, goal);
    while (!capture.complete()) check(capture.advance(8) <= 8, "goal capture budget");

    check(
        capture.goalReached() && capture.completedEarly(), "goal observed before exhaustive scan");
    check(capture.pendingCount() == 0, "goal completion clears queued branches");
    check(capture.processedCount() == source.reads, "processed diagnostic counts source reads");
    check(capture.processedCount() < 13 * 13, "nearby goal avoids full open-radius scan");
    var graph = capture.result();
    check(graph.edges().containsKey(goal), "goal outgoing edges were captured");
    checkCapturedTargets(graph);
    check(
        search(graph, start, goal).status() == Status.FOUND,
        "early-captured graph retains a route to goal");

    var exhaustiveSource = new GridSource();
    var exhaustive = new CivilianGraphCapture(exhaustiveSource, start, 6);
    while (!exhaustive.complete()) exhaustive.advance(32);
    check(exhaustive.processedCount() == 13 * 13, "legacy constructor still exhausts radius");
  }

  private static void unreachableGoalExhaustsBound() {
    var start = new Tile(0, 0, 0);
    var goal = new Tile(10, 10, 0);
    var source = new GridSource();
    var capture = new CivilianGraphCapture(source, start, 2, goal);
    while (!capture.complete()) capture.advance(3);

    check(!capture.goalReached(), "unreachable goal never completes early");
    check(capture.visitedCount() == 25, "unreachable goal discovers whole bounded square");
    check(capture.processedCount() == 25 && source.reads == 25, "unreachable graph is exhausted");
    check(capture.result().edges().size() == 25, "exhaustive graph retains bounded nodes");
  }

  private static void diagonalEdgesRequireCapturedSupports() {
    var origin = new Tile(0, 0, 0);
    var east = new Tile(1, 0, 0);
    var north = new Tile(0, 1, 0);
    var goal = new Tile(1, 1, 0);
    var tail = new Tile(2, 1, 0);
    var supportedSource =
        new GridSource(
            Map.of(
                origin,
                List.of(walk(origin, east), walk(origin, north), walk(origin, goal)),
                east,
                List.of(walk(east, goal)),
                north,
                List.of(walk(north, goal)),
                goal,
                List.of(walk(goal, tail))));
    var supported = new CivilianGraphCapture(supportedSource, origin, 2, goal);
    while (!supported.complete()) supported.advance(1);
    var supportedGraph = supported.result();
    check(supportedGraph.edges().containsKey(goal), "supported diagonal captures goal");
    check(!supportedGraph.edges().containsKey(tail), "goal outgoing branch is not expanded");
    check(
        search(supportedGraph, origin, goal).status() == Status.FOUND,
        "diagonal remains when all four cardinal support edges were captured");

    var unsupportedSource = new GridSource(Map.of(origin, List.of(walk(origin, goal))));
    var unsupported = new CivilianGraphCapture(unsupportedSource, origin, 2, goal);
    while (!unsupported.complete()) unsupported.advance(1);
    var unsupportedGraph = unsupported.result();
    check(unsupportedGraph.edges().containsKey(goal), "unsupported diagonal endpoints captured");
    check(
        unsupportedGraph.edges().get(origin).isEmpty(),
        "diagonal without four captured cardinal support edges is pruned");
    check(
        search(unsupportedGraph, origin, goal).status() == Status.NO_PATH,
        "pruned diagonal cannot create an invalid route");
    checkCapturedTargets(unsupportedGraph);
  }

  private static void staleGoalCaptureIsRejected() {
    var origin = new Tile(0, 0, 0);
    var goal = new Tile(1, 0, 0);
    var source = new GridSource(Map.of(origin, List.of(walk(origin, goal))));
    var capture = new CivilianGraphCapture(source, origin, 2, goal);
    check(
        capture.advance(1) == 1 && capture.pendingCount() == 1, "first square remains incremental");
    source.revision++;
    check(capture.advance(1) == 0 && capture.complete(), "revision change cancels queued capture");
    try {
      capture.result();
      throw new AssertionError("stale goal capture returned graph");
    } catch (IllegalStateException expected) {
      check(expected.getMessage().equals("stale_geometry"), "stale reason is preserved");
    }
  }

  private static Edge walk(Tile from, Tile to) {
    return new Edge(to, Action.WALK, from.distance(to));
  }

  private static Result search(Graph graph, Tile start, Tile goal) {
    var key =
        new Key(
            new CivilianPool.Token("goal-capture", 4096, 1, "resident", 1), 1, graph.revision());
    var search = new Search(key, graph, start, goal, Set.of(Action.WALK));
    while (search.result().status() == Status.PENDING) search.advance(32, graph.revision());
    return search.result();
  }

  private static void checkCapturedTargets(Graph graph) {
    for (var entry : graph.edges().entrySet())
      for (Edge edge : entry.getValue())
        check(graph.edges().containsKey(edge.to()), "result edge targets a captured node");
  }

  private static void check(boolean condition, String reason) {
    if (!condition) throw new AssertionError(reason);
  }
}
