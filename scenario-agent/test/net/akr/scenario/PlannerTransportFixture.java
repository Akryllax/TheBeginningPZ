package net.akr.scenario;

import java.net.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import net.akr.scenario.protocol.NpcControl.*;

/** Real framed IPC: a lost ack must retry the identical terminal outcome after reconnect. */
final class PlannerTransportFixture {
  static void run() throws Exception {
    pathCancellationPublicationRace();
    backpressure();
    Path folder = RuntimeTestPaths.directory("pt-"), socket = folder.resolve("p.sock");
    var journal = new ResidentReceipts();
    var key = new ResidentReceipts.Key("resident", 2, 3, "walk-1");
    journal.finish(key, "completed", "arrived");
    var transport = new PlannerTransport(socket, "world", "epoch", "registry", journal);
    Thread client = new Thread(transport, "planner-retry-fixture");
    var hold = new CountDownLatch(1);
    var accepted = new CompletableFuture<Void>();
    try (var listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
      listener.bind(UnixDomainSocketAddress.of(socket));
      Thread server =
          Thread.ofVirtual()
              .start(
                  () -> {
                    try {
                      Receipt first = null;
                      for (int connection = 0; connection < 2; connection++)
                        try (var channel = listener.accept()) {
                          channel.configureBlocking(false);
                          var hello = PlannerTransport.read(channel);
                          PlannerTransport.write(
                              channel, hello.toBuilder().setHello(hello.getHello()).build());
                          var request = PlannerTransport.read(channel);
                          if (!request.hasReceipt() || request.getRequestId() != 1)
                            throw new AssertionError("fresh session receipt identity");
                          if (connection == 0) {
                            first = request.getReceipt();
                            continue;
                          }
                          if (!first.equals(request.getReceipt()) || journal.size() != 1)
                            throw new AssertionError("lost ack discarded outcome");
                          PlannerTransport.write(
                              channel,
                              request.toBuilder()
                                  .setStatus(
                                      Status.newBuilder()
                                          .setHealth("ready")
                                          .setDetail("receipt_observed"))
                                  .build());
                          accepted.complete(null);
                          hold.await(3, TimeUnit.SECONDS);
                        }
                    } catch (Throwable failure) {
                      accepted.completeExceptionally(failure);
                    }
                  });
      client.start();
      accepted.get(8, TimeUnit.SECONDS);
      long deadline = System.nanoTime() + 1_000_000_000L;
      while (journal.size() != 0 && System.nanoTime() < deadline) Thread.sleep(2);
      if (journal.size() != 0) throw new AssertionError("ack did not release journal slot");
      client.interrupt();
      hold.countDown();
      client.join(3000);
      server.join(3000);
      if (client.isAlive() || server.isAlive())
        throw new AssertionError("transport fixture leaked threads");
    } finally {
      client.interrupt();
      hold.countDown();
      client.join(3000);
      Files.deleteIfExists(socket);
      Files.deleteIfExists(folder);
    }
    System.out.println(
        "Planner transport: lost acknowledgment, reconnect, identical receipt retry and"
            + " acknowledged release passed");
    sharedSpeculativePermit();
    futurePlanWire();
    sentCancellationRetainsSpeculativePermit();
  }

  private static Map<Object, Object> futurePlanRequestMap() {
    var origin = new LinkedHashMap<Object, Object>(Map.of("x", 10d, "y", 20d, "z", 0d));
    var source = signature("resident", 1, 4, 2, origin, 3);
    var terminalOrigin = new LinkedHashMap<Object, Object>(Map.of("x", 30d, "y", 40d, "z", 0d));
    var terminal = signature("resident", 1, 7, 2, terminalOrigin, 5);
    var guard =
        new LinkedHashMap<Object, Object>(
            Map.of(
                "source", source,
                "predicted_terminal", terminal,
                "predecessor_action_id", "outing:4:last"));
    var candidate = new LinkedHashMap<Object, Object>();
    candidate.put("revision", 8d);
    candidate.put("online_players", 1d);
    candidate.put("phase", "calm");
    var resident = new LinkedHashMap<Object, Object>();
    resident.put("id", "resident");
    resident.put("generation", 1d);
    resident.put("revision", 7d);
    resident.put("plan_revision", 2d);
    resident.put("position", terminalOrigin);
    resident.put("home", terminalOrigin);
    resident.put("health", 100d);
    resident.put("materialized", true);
    resident.put("infection", "healthy");
    var execution = new LinkedHashMap<Object, Object>();
    execution.put("routine_enabled", true);
    execution.put("goal", "civilian_outing");
    execution.put("status", "needs_plan");
    execution.put("routine_phase", 0d);
    execution.put("activity", terminalOrigin);
    var rest =
        new LinkedHashMap<Object, Object>(
            Map.of(
                "kind",
                4d,
                "target",
                terminalOrigin,
                "target_id",
                "seat:1",
                "duration_seconds",
                30d));
    execution.put("routine_steps", new LinkedHashMap<>(Map.of(1d, rest)));
    resident.put("execution", execution);
    candidate.put("residents", new LinkedHashMap<>(Map.of(1d, resident)));
    return new LinkedHashMap<>(Map.of("guard", guard, "candidate", candidate));
  }

  private static Map<Object, Object> signature(
      String resident,
      long generation,
      long facts,
      long plan,
      Map<Object, Object> origin,
      long geometry) {
    return new LinkedHashMap<>(
        Map.of(
            "resident_id", resident,
            "generation", (double) generation,
            "facts_revision", (double) facts,
            "plan_revision", (double) plan,
            "expected_origin", origin,
            "geometry_revision", (double) geometry));
  }

  private static void sharedSpeculativePermit() {
    var transport =
        new PlannerTransport(null, "world", "epoch", "registry", new ResidentReceipts());
    transport.health = "ready";
    transport.mapIdentity = "a".repeat(64);
    transport.futurePlansSupported = true;
    transport.negotiateSpeculativeLimit(1);
    transport.configureSpeculativeLimit(1);
    var nativeLease = new Object();
    if (!transport.tryAcquireSpeculative(nativeLease))
      throw new AssertionError("native speculative lease denied");
    var query =
        NavigationRequest.newBuilder().setSpeculative(true).setMapId(transport.mapIdentity).build();
    if (transport.submitPath(query, 0) != 0)
      throw new AssertionError("streamed path bypassed shared speculative limit");
    transport.releaseSpeculative(nativeLease);
    long path = transport.submitPath(query, 0);
    if (path == 0 || transport.submitFuturePlan(futurePlanRequestMap(), 0) != 0)
      throw new AssertionError("future plan did not share streamed path permit");
    transport.cancelPath(path);
    transport.paths.clear();
    transport.pathCancelled.clear();
    long future = transport.submitFuturePlan(futurePlanRequestMap(), 0);
    if (future == 0 || transport.tryAcquireSpeculative(nativeLease))
      throw new AssertionError("native path bypassed future plan permit");
    transport.cancelFuturePlan("resident", 1);
    if (!transport.tryAcquireSpeculative(nativeLease))
      throw new AssertionError("cancel did not release shared permit");
    transport.releaseSpeculative(nativeLease);
  }

  private static void futurePlanWire() throws Exception {
    Path folder = RuntimeTestPaths.directory("pf-"), socket = folder.resolve("p.sock");
    var transport =
        new PlannerTransport(socket, "world", "epoch", "registry", new ResidentReceipts());
    transport.configureSpeculativeLimit(1);
    var serverDone = new CompletableFuture<Void>();
    Thread client = new Thread(transport, "planner-future-plan-fixture");
    try (var listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
      listener.bind(UnixDomainSocketAddress.of(socket));
      Thread server =
          Thread.ofVirtual()
              .start(
                  () -> {
                    try (var channel = listener.accept()) {
                      channel.configureBlocking(false);
                      var hello = PlannerTransport.read(channel);
                      PlannerTransport.write(
                          channel,
                          hello.toBuilder()
                              .setHello(
                                  hello.getHello().toBuilder()
                                      .addCapabilities("future_plans_v1")
                                      .setMaxSpeculativeJobs(1))
                              .build());
                      var request = PlannerTransport.read(channel);
                      if (!request.hasFuturePlanRequest())
                        throw new AssertionError("future plan used active observations message");
                      var plan =
                          Plan.newBuilder()
                              .setResidentId("resident")
                              .setBasedOnRevision(7)
                              .setGeneration(1)
                              .setPlanRevision(8)
                              .setGoal("civilian_outing")
                              .addActions(Action.newBuilder().setKind(ActionKind.WALK));
                      PlannerTransport.write(
                          channel,
                          request.toBuilder()
                              .setFuturePlanResult(
                                  FuturePlanResult.newBuilder()
                                      .setGuard(request.getFuturePlanRequest().getGuard())
                                      .setPlan(plan))
                              .build());
                      serverDone.complete(null);
                    } catch (Throwable failure) {
                      serverDone.completeExceptionally(failure);
                    }
                  });
      client.start();
      long deadline = System.nanoTime() + 2_000_000_000L;
      while (!transport.health.equals("ready") && System.nanoTime() < deadline) Thread.sleep(1);
      long submitted = transport.submitFuturePlan(futurePlanRequestMap(), System.nanoTime());
      if (submitted == 0) throw new AssertionError("future plan request admission failed");
      serverDone.get(3, TimeUnit.SECONDS);
      PlannerTransport.FuturePlanReply reply = null;
      deadline = System.nanoTime() + 1_000_000_000L;
      while (reply == null && System.nanoTime() < deadline) {
        reply = transport.pollFuturePlan("resident", 1);
        Thread.sleep(1);
      }
      if (reply == null || !(reply.result().get("plan") instanceof Map<?, ?>))
        throw new AssertionError("future plan reply was not retained under resident generation");
      if (!transport.replies.isEmpty())
        throw new AssertionError("future plan leaked into active plan completion queue");
      client.interrupt();
      client.join(3000);
      server.join(3000);
    } finally {
      client.interrupt();
      client.join(3000);
      Files.deleteIfExists(socket);
      Files.deleteIfExists(folder);
    }
    System.out.println(
        "Planner transport: future plan capability, guard echo and keyed result passed");
  }

  private static void sentCancellationRetainsSpeculativePermit() throws Exception {
    verifySentCancellation(false);
    verifySentCancellation(true);
  }

  private static void verifySentCancellation(boolean futurePlan) throws Exception {
    Path folder = RuntimeTestPaths.directory(futurePlan ? "pfc-" : "pnc-");
    Path socket = folder.resolve("p.sock");
    var transport =
        new PlannerTransport(socket, "world", "epoch", "registry", new ResidentReceipts());
    transport.configureSpeculativeLimit(1);
    var requestSeen = new CompletableFuture<Envelope>();
    var cancelSeen = new CompletableFuture<Envelope>();
    var acknowledgmentSent = new CompletableFuture<Void>();
    var terminalSent = new CompletableFuture<Void>();
    var releaseTerminal = new CountDownLatch(1);
    Thread client = new Thread(transport, "planner-sent-cancel-fixture");
    try (var listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
      listener.bind(UnixDomainSocketAddress.of(socket));
      Thread server =
          Thread.ofVirtual()
              .start(
                  () -> {
                    try (var channel = listener.accept()) {
                      channel.configureBlocking(false);
                      var hello = PlannerTransport.read(channel);
                      PlannerTransport.write(
                          channel,
                          hello.toBuilder()
                              .setHello(
                                  hello.getHello().toBuilder()
                                      .addCapabilities("future_plans_v1")
                                      .addCapabilities("pedestrian_navigation_v1")
                                      .setPedestrianMapId("a".repeat(64))
                                      .setMaxSpeculativeJobs(1))
                              .build());
                      var request = PlannerTransport.read(channel);
                      requestSeen.complete(request);
                      var cancel = PlannerTransport.read(channel);
                      cancelSeen.complete(cancel);
                      if (!cancel.hasCancel()
                          || cancel.getCancel().getRequestId() != request.getRequestId())
                        throw new AssertionError(
                            "cancel target did not match exact outstanding id");
                      PlannerTransport.write(
                          channel,
                          transport
                              .envelope(cancel.getRequestId())
                              .setStatus(
                                  Status.newBuilder()
                                      .setHealth("ready")
                                      .setDetail("cancel_observed"))
                              .build());
                      acknowledgmentSent.complete(null);
                      if (!releaseTerminal.await(3, TimeUnit.SECONDS))
                        throw new AssertionError("terminal release timed out");
                      if (futurePlan)
                        PlannerTransport.write(
                            channel,
                            request.toBuilder()
                                .setStatus(Status.newBuilder().setDetail("cancelled"))
                                .build());
                      else
                        PlannerTransport.write(
                            channel,
                            request.toBuilder()
                                .setNavigationResult(
                                    NavigationResult.newBuilder()
                                        .setState("UNAVAILABLE")
                                        .setReason("cancelled"))
                                .build());
                      terminalSent.complete(null);
                    } catch (Throwable failure) {
                      requestSeen.completeExceptionally(failure);
                      cancelSeen.completeExceptionally(failure);
                      acknowledgmentSent.completeExceptionally(failure);
                      terminalSent.completeExceptionally(failure);
                    }
                  });
      client.start();
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
      while (!transport.health.equals("ready") && System.nanoTime() < deadline) Thread.sleep(1);
      if (!transport.health.equals("ready")) throw new AssertionError("transport did not connect");

      long localId;
      if (futurePlan) {
        localId = transport.submitFuturePlan(futurePlanRequestMap(), System.nanoTime());
      } else {
        var query =
            NavigationRequest.newBuilder()
                .setResidentId("resident")
                .setGeneration(1)
                .setSpeculative(true)
                .setMapId(transport.mapIdentity)
                .build();
        localId = transport.submitPath(query, System.nanoTime());
      }
      if (localId == 0) throw new AssertionError("speculative request was not admitted");
      var original = requestSeen.get(3, TimeUnit.SECONDS);
      if (futurePlan && !original.hasFuturePlanRequest())
        throw new AssertionError("expected future plan request");
      if (!futurePlan && !original.hasNavigation())
        throw new AssertionError("expected streamed navigation request");
      if (futurePlan) transport.cancelFuturePlan("resident", 1);
      else transport.cancelPath(localId);
      var cancel = cancelSeen.get(3, TimeUnit.SECONDS);
      if (cancel.getCancel().getRequestId() != original.getRequestId())
        throw new AssertionError("cancellation was correlated to a different request");
      acknowledgmentSent.get(3, TimeUnit.SECONDS);

      Object contender = new Object();
      if (transport.tryAcquireSpeculative(contender))
        throw new AssertionError("cancel_observed released a still-running worker lease");
      if (futurePlan && transport.submitFuturePlan(futurePlanRequestMap(), System.nanoTime()) != 0)
        throw new AssertionError("cancelled future ownership was released before terminal result");

      releaseTerminal.countDown();
      terminalSent.get(3, TimeUnit.SECONDS);
      deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
      boolean acquired = false;
      while (!acquired && System.nanoTime() < deadline) {
        acquired = transport.tryAcquireSpeculative(contender);
        if (!acquired) Thread.sleep(1);
      }
      if (!acquired)
        throw new AssertionError("terminal result did not release the speculative lease");
      transport.releaseSpeculative(contender);
      client.interrupt();
      client.join(3000);
      if (client.isAlive()) throw new AssertionError("transport fixture client leaked");
    } finally {
      releaseTerminal.countDown();
      client.interrupt();
      client.join(3000);
      Files.deleteIfExists(socket);
      Files.deleteIfExists(folder);
    }
  }

  /** Cancellation must remove or prevent both path progress and completion publications. */
  static void pathCancellationPublicationRace() throws Exception {
    var transport =
        new PlannerTransport(null, "world", "epoch", "registry", new ResidentReceipts());
    transport.health = "ready";
    transport.mapIdentity = "map";
    var query = NavigationRequest.newBuilder().setResidentId("race").build();
    var progress = NavigationResult.newBuilder().setState("WAITING_MAP").build();
    var completion = NavigationResult.newBuilder().setState("NO_PATH").build();
    final int batchSize = 128, batches = 256;
    var phase = new CyclicBarrier(3);
    var racers = Executors.newFixedThreadPool(2);
    Future<?> publisher =
        racers.submit(
            () -> {
              try {
                for (int batch = 0; batch < batches; batch++) {
                  phase.await(5, TimeUnit.SECONDS);
                  long first = (long) batch * batchSize + 1;
                  for (long id = first; id < first + batchSize; id++) {
                    transport.publishPathProgress(id, progress);
                    transport.completePath(
                        new PlannerTransport.PathSample(id, 0, query), completion);
                  }
                  phase.await(5, TimeUnit.SECONDS);
                }
              } catch (Exception failure) {
                throw new CompletionException(failure);
              }
            });
    Future<?> canceller =
        racers.submit(
            () -> {
              try {
                for (int batch = 0; batch < batches; batch++) {
                  phase.await(5, TimeUnit.SECONDS);
                  long first = (long) batch * batchSize + 1;
                  for (long id = first; id < first + batchSize; id++) transport.cancelPath(id);
                  phase.await(5, TimeUnit.SECONDS);
                }
              } catch (Exception failure) {
                throw new CompletionException(failure);
              }
            });
    try {
      for (int batch = 0; batch < batches; batch++) {
        long first = (long) batch * batchSize + 1;
        for (int i = 0; i < batchSize; i++)
          if (transport.submitPath(query, 0) != first + i)
            throw new AssertionError("bounded path admission failed during race fixture");
        phase.await(5, TimeUnit.SECONDS);
        phase.await(5, TimeUnit.SECONDS);
        if (!transport.pathOwned.isEmpty()
            || !transport.pathReplies.isEmpty()
            || !transport.pathProgress.isEmpty())
          throw new AssertionError("cancelled path retained ownership or a published result");
        transport.paths.clear();
        transport.pathCancelled.clear();
      }
      publisher.get(5, TimeUnit.SECONDS);
      canceller.get(5, TimeUnit.SECONDS);
    } finally {
      racers.shutdownNow();
    }
  }

  /** Socket backpressure yields immediately, retains frames, and has a bounded deadline. */
  static void backpressure() throws Exception {
    var queue = new PlannerTransport.Outbox();
    var envelope = Envelope.newBuilder().setRequestId(1).build();
    queue.add(envelope);
    var blocked =
        new WritableByteChannel() {
          public int write(java.nio.ByteBuffer buffer) {
            return 0;
          }

          public boolean isOpen() {
            return true;
          }

          public void close() {}
        };
    queue.flush(blocked, 1);
    try {
      queue.flush(blocked, 2_000_000_002L);
      throw new AssertionError("outbound stall not bounded");
    } catch (java.io.IOException expected) {
    }
    var bytes = new java.io.ByteArrayOutputStream();
    queue.flush(Channels.newChannel(bytes), 2_000_000_003L);
    var frame = java.nio.ByteBuffer.wrap(bytes.toByteArray());
    if (frame.getInt() != envelope.getSerializedSize()
        || !Envelope.parseFrom(frame.slice()).equals(envelope))
      throw new AssertionError("backpressure lost or corrupted frame");
    for (int i = 0; i < 128; i++) queue.add(envelope);
    try {
      queue.add(envelope);
      throw new AssertionError("unbounded outbound frames");
    } catch (java.io.IOException expected) {
    }
  }

  /** A deliberately held path may not block an independent plan or terminal receipt. */
  static void multiplex() throws Exception {
    Path folder = RuntimeTestPaths.directory("pm-"), socket = folder.resolve("p.sock");
    var journal = new ResidentReceipts();
    var transport = new PlannerTransport(socket, "world", "epoch", "registry", journal);
    var pathSeen = new CountDownLatch(1);
    var finishPath = new CountDownLatch(1);
    var serverDone = new CompletableFuture<Void>();
    Thread client = new Thread(transport, "planner-multiplex-fixture");
    try (var listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
      listener.bind(UnixDomainSocketAddress.of(socket));
      Thread server =
          Thread.ofVirtual()
              .start(
                  () -> {
                    try (var channel = listener.accept()) {
                      channel.configureBlocking(false);
                      var hello = PlannerTransport.read(channel);
                      PlannerTransport.write(
                          channel,
                          hello.toBuilder()
                              .setHello(
                                  hello.getHello().toBuilder().setPedestrianMapId("a".repeat(64)))
                              .build());
                      var path = PlannerTransport.read(channel);
                      if (!path.hasNavigation())
                        throw new AssertionError("expected held path first");
                      pathSeen.countDown();
                      PlannerTransport.write(
                          channel,
                          path.toBuilder()
                              .setNavigationResult(
                                  NavigationResult.newBuilder().setState("WAITING_MAP"))
                              .build());
                      boolean receipt = false, plan = false;
                      while (!receipt || !plan) {
                        var request = PlannerTransport.read(channel);
                        if (request.hasReceipt()) {
                          receipt = true;
                          PlannerTransport.write(
                              channel,
                              request.toBuilder()
                                  .setStatus(
                                      Status.newBuilder()
                                          .setHealth("ready")
                                          .setDetail("receipt_observed"))
                                  .build());
                        } else if (request.hasObservations()) {
                          plan = true;
                          PlannerTransport.write(
                              channel,
                              request.toBuilder()
                                  .setPlans(
                                      PlanBatch.newBuilder()
                                          .setObservationRevision(
                                              request.getObservations().getRevision())
                                          .setComplete(true))
                                  .build());
                        } else throw new AssertionError("unexpected independent request");
                      }
                      if (!finishPath.await(3, TimeUnit.SECONDS))
                        throw new AssertionError("caller blocked on path");
                      PlannerTransport.write(
                          channel,
                          path.toBuilder()
                              .setNavigationResult(
                                  NavigationResult.newBuilder()
                                      .setState("NO_PATH")
                                      .setReason("fixture_complete"))
                              .build());
                      serverDone.complete(null);
                    } catch (Throwable failure) {
                      serverDone.completeExceptionally(failure);
                    }
                  });
      client.start();
      long deadline = System.nanoTime() + 2_000_000_000L;
      while (!transport.health.equals("ready") && System.nanoTime() < deadline) Thread.sleep(1);
      long id =
          transport.submitPath(
              NavigationRequest.newBuilder().setResidentId("slow").setMapId("a".repeat(64)).build(),
              System.nanoTime());
      if (id == 0 || !pathSeen.await(2, TimeUnit.SECONDS))
        throw new AssertionError("path not submitted");
      journal.finish(new ResidentReceipts.Key("resident", 1, 1, "walk"), "completed", "arrived");
      transport.observations.offer(
          new PlannerTransport.Sample(
              10,
              System.nanoTime(),
              new java.util.LinkedHashMap<>(java.util.Map.of("revision", 10L))));
      deadline = System.nanoTime() + 2_000_000_000L;
      while ((journal.size() != 0 || transport.replies.isEmpty()) && System.nanoTime() < deadline)
        Thread.sleep(1);
      if (journal.size() != 0 || transport.replies.isEmpty() || transport.pollPath(id) != null)
        throw new AssertionError("slow path blocked independent work");
      finishPath.countDown();
      serverDone.get(3, TimeUnit.SECONDS);
      deadline = System.nanoTime() + 1_000_000_000L;
      NavigationResult result = null;
      while (result == null && System.nanoTime() < deadline) {
        result = transport.pollPath(id);
        Thread.sleep(1);
      }
      if (result == null || !result.getReason().equals("fixture_complete"))
        throw new AssertionError("terminal path reply lost");
      client.interrupt();
      client.join(3000);
      server.join(3000);
    } finally {
      finishPath.countDown();
      client.interrupt();
      client.join(3000);
      Files.deleteIfExists(socket);
      Files.deleteIfExists(folder);
    }
    System.out.println(
        "Planner multiplex: held map query, independent plan/receipt, progress and final reply"
            + " passed");
  }
}
