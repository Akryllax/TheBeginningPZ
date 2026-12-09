package net.akr.scenario;

import java.io.*;
import java.net.*;
import java.nio.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import net.akr.scenario.bridge.ProtocolCodec;
import net.akr.scenario.protocol.NpcControl.*;

/** Multiplexed bounded IPC. Only detached messages cross threads; engine access stays local. */
final class PlannerTransport implements Runnable {
  static final int MAX_FRAME = 256 * 1024;

  private static Map<Object, Object> immutableMap(Map<?, ?> source) {
    var copy = new LinkedHashMap<Object, Object>();
    source.forEach((key, value) -> copy.put(key, immutable(value)));
    return Collections.unmodifiableMap(copy);
  }

  private static Object immutable(Object value) {
    if (value instanceof Map<?, ?> map) return immutableMap(map);
    if (value instanceof List<?> list)
      return list.stream().map(PlannerTransport::immutable).toList();
    return value;
  }

  record Sample(long request, long capturedAt, Map<Object, Object> observations) {}

  record Reply(long request, long revision, Map<Object, Object> plans) {}

  record FuturePlanKey(String residentId, long generation) {}

  record FuturePlanSample(
      long id, long capturedAt, FuturePlanKey key, Map<Object, Object> request, Object permitKey) {
    FuturePlanSample {
      request = immutableMap(request);
    }
  }

  record FuturePlanReply(long request, FuturePlanKey key, Map<Object, Object> result) {}

  final AtomicReference<Sample> pending = new AtomicReference<>();
  final AtomicReference<Reply> ready = new AtomicReference<>();
  final ArrayBlockingQueue<Sample> observations = new ArrayBlockingQueue<>(128);
  final ArrayBlockingQueue<Reply> replies = new ArrayBlockingQueue<>(128);
  final ArrayBlockingQueue<FuturePlanSample> futurePlans = new ArrayBlockingQueue<>(2);
  private final Object futureLifecycleLock = new Object();
  private final Map<FuturePlanKey, FuturePlanSample> futureOwned = new HashMap<>();
  private final Map<Long, FuturePlanSample> futureById = new HashMap<>();
  private final Map<FuturePlanKey, FuturePlanReply> futureReplies = new HashMap<>();
  private final Set<Long> futureCancelled = new HashSet<>();
  private final Set<Long> futureCancellationPending = new HashSet<>();
  private final Set<Long> futureDispatched = new HashSet<>();
  private final AtomicLong futureSequence = new AtomicLong();

  private final Object speculativeLock = new Object();
  private final IdentityHashMap<Object, Boolean> speculativeOwners = new IdentityHashMap<>();
  private volatile int requestedSpeculativeLimit = 1;
  private volatile int workerSpeculativeLimit;
  private volatile int speculativeLimit;
  private final Set<Object> reconnectHeldPermits =
      Collections.newSetFromMap(new IdentityHashMap<>());
  volatile boolean futurePlansSupported;

  record PathSample(long id, long capturedAt, NavigationRequest query) {}

  final ArrayBlockingQueue<PathSample> paths = new ArrayBlockingQueue<>(128);
  final Map<Long, NavigationResult> pathReplies = new ConcurrentHashMap<>();
  final Map<Long, NavigationResult> pathProgress = new ConcurrentHashMap<>();
  final Set<Long> pathOwned = ConcurrentHashMap.newKeySet();
  final Set<Long> pathCancelled = new HashSet<>();
  private final Set<Long> pathCancellationPending = new HashSet<>();
  private final Set<Long> pathDispatched = new HashSet<>();
  private final Map<Long, Object> pathPermitKeys = new HashMap<>();
  // Keep ownership changes atomic with result/progress publication; the critical sections do no
  // I/O.
  private final Object pathLifecycleLock = new Object();
  private final AtomicLong pathSequence = new AtomicLong();
  volatile String mapIdentity = "";
  volatile boolean independent;
  volatile Status workerStatus = Status.getDefaultInstance();

  /** Request a server-side share of the global path/future speculative ceiling. */
  void configureSpeculativeLimit(int limit) {
    if (limit < 0 || limit > 2) throw new IllegalArgumentException("speculative_limit_0_to_2");
    requestedSpeculativeLimit = limit;
    updateSpeculativeLimit();
  }

  private void updateSpeculativeLimit() {
    int actual =
        Math.max(0, Math.min(requestedSpeculativeLimit, Math.min(2, workerSpeculativeLimit)));
    synchronized (speculativeLock) {
      speculativeLimit = actual;
    }
  }

  void negotiateSpeculativeLimit(int serverLimit) {
    if (serverLimit < 0 || serverLimit > 2)
      throw new IllegalArgumentException("server_speculative_limit_0_to_2");
    workerSpeculativeLimit = serverLimit;
    updateSpeculativeLimit();
  }

  /** Reserve one shared future/path speculative slot; active work never uses this gate. */
  boolean tryAcquireSpeculative(Object key) {
    Objects.requireNonNull(key);
    synchronized (speculativeLock) {
      if (speculativeOwners.containsKey(key)) return true;
      if (speculativeLimit == 0 || speculativeOwners.size() >= speculativeLimit) return false;
      speculativeOwners.put(key, Boolean.TRUE);
      return true;
    }
  }

  void releaseSpeculative(Object key) {
    if (key == null) return;
    synchronized (speculativeLock) {
      if (!reconnectHeldPermits.contains(key)) speculativeOwners.remove(key);
    }
  }

  private void holdSpeculativeUntilReconnect(Object key) {
    if (key == null) return;
    synchronized (speculativeLock) {
      if (speculativeOwners.containsKey(key)) reconnectHeldPermits.add(key);
    }
  }

  private void releaseReconnectHeldPermits() {
    synchronized (speculativeLock) {
      for (Object key : reconnectHeldPermits) speculativeOwners.remove(key);
      reconnectHeldPermits.clear();
    }
  }

  private void holdPathPermitUntilReconnect(long id) {
    synchronized (pathLifecycleLock) {
      holdSpeculativeUntilReconnect(pathPermitKeys.get(id));
    }
  }

  /** Submit one detached next-outing proposal through the shared speculative admission gate. */
  long submitFuturePlan(Map<Object, Object> request, long now) {
    Objects.requireNonNull(request);
    if (!futurePlansSupported || !health.equals("ready")) return 0;
    if (!(request.get("guard") instanceof Map<?, ?> guard)
        || !(guard.get("source") instanceof Map<?, ?> source)
        || !(guard.get("predicted_terminal") instanceof Map<?, ?>)) return 0;
    if (!(source.get("resident_id") instanceof String residentId)
        || !(source.get("generation") instanceof Number generationValue)) return 0;
    var key = new FuturePlanKey(residentId, generationValue.longValue());
    if (key.residentId().isEmpty() || key.generation() == 0) return 0;
    synchronized (futureLifecycleLock) {
      if (futureOwned.containsKey(key) || futureOwned.size() >= 2) return 0;
      long id = futureSequence.incrementAndGet();
      Object permitKey = new Object();
      if (!tryAcquireSpeculative(permitKey)) return 0;
      var sample = new FuturePlanSample(id, now, key, request, permitKey);
      if (!futurePlans.offer(sample)) {
        releaseSpeculative(permitKey);
        return 0;
      }
      futureOwned.put(key, sample);
      futureById.put(id, sample);
      return id;
    }
  }

  FuturePlanReply pollFuturePlan(String residentId, long generation) {
    return pollFuturePlan(residentId, generation, -1);
  }

  FuturePlanReply pollFuturePlan(String residentId, long generation, long expectedRequest) {
    var key = new FuturePlanKey(residentId, generation);
    synchronized (futureLifecycleLock) {
      var reply = futureReplies.get(key);
      if (reply != null) {
        futureReplies.remove(key);
        var owner = futureOwned.get(key);
        if (owner != null && owner.id() == reply.request()) futureOwned.remove(key);
        futureById.remove(reply.request());
        if (expectedRequest >= 0 && reply.request() != expectedRequest)
          return new FuturePlanReply(
              reply.request(), reply.key(), Map.of("reason", "future_request_mismatch"));
      }
      return reply;
    }
  }

  void cancelFuturePlan(String residentId, long generation) {
    var key = new FuturePlanKey(residentId, generation);
    synchronized (futureLifecycleLock) {
      var sample = futureOwned.get(key);
      if (sample == null) return;
      if (futureReplies.remove(key) != null) {
        futureOwned.remove(key);
        futureById.remove(sample.id());
        futureDispatched.remove(sample.id());
        futureCancelled.remove(sample.id());
        futureCancellationPending.remove(sample.id());
        releaseSpeculative(sample.permitKey());
        return;
      }
      if (futurePlans.remove(sample)) {
        futureOwned.remove(key);
        futureById.remove(sample.id());
        futureCancelled.remove(sample.id());
        futureDispatched.remove(sample.id());
        futureCancellationPending.remove(sample.id());
        releaseSpeculative(sample.permitKey());
      } else if (futureDispatched.contains(sample.id())) {
        if (futureCancelled.add(sample.id())) futureCancellationPending.add(sample.id());
      } else {
        // The IO loop has dequeued it but has not published the request to the socket yet.
        futureOwned.remove(key);
        futureById.remove(sample.id());
        releaseSpeculative(sample.permitKey());
      }
    }
  }

  String metrics() {
    Status s = workerStatus;
    return "workers="
        + s.getActiveWorkers()
        + "/"
        + s.getWorkers()
        + " queued="
        + s.getQueue()
        + " map_hits="
        + s.getMapHits()
        + " misses="
        + s.getMapMisses()
        + " loads="
        + s.getMapLoads()
        + " evictions="
        + s.getMapEvictions()
        + " cache_bytes="
        + s.getMapCacheBytes()
        + " loading_bytes="
        + s.getMapLoadingBytes()
        + " errors="
        + s.getMapErrors();
  }

  final ResidentReceipts receipts;

  /** Reserve a bounded completion slot before publishing an immutable path request. */
  long submitPath(NavigationRequest query, long now) {
    synchronized (pathLifecycleLock) {
      if (!health.equals("ready") || mapIdentity.isEmpty() || pathOwned.size() >= 128) return 0;
      long id = pathSequence.incrementAndGet();
      Object permitKey = null;
      if (query.getSpeculative()) {
        permitKey = new Object();
        if (!tryAcquireSpeculative(permitKey)) return 0;
      }
      pathOwned.add(id);
      if (permitKey != null) pathPermitKeys.put(id, permitKey);
      if (!paths.offer(new PathSample(id, now, query))) {
        pathOwned.remove(id);
        pathPermitKeys.remove(id);
        releaseSpeculative(permitKey);
        return 0;
      }
      return id;
    }
  }

  NavigationResult pollPath(long id) {
    synchronized (pathLifecycleLock) {
      var result = pathReplies.remove(id);
      if (result != null) {
        pathOwned.remove(id);
        pathProgress.remove(id);
      }
      return result;
    }
  }

  void cancelPath(long id) {
    synchronized (pathLifecycleLock) {
      if (id == 0 || !pathOwned.remove(id)) return;
      pathReplies.remove(id);
      pathProgress.remove(id);
      if (pathDispatched.contains(id)) {
        // Keep the shared lease until the worker's original request is terminal.
        pathCancelled.add(id);
        pathCancellationPending.add(id);
        return;
      }
      paths.removeIf(sample -> sample.id() == id);
      pathCancellationPending.remove(id);
      pathCancelled.remove(id);
      releaseSpeculative(pathPermitKeys.remove(id));
    }
  }

  void completePath(PathSample sample, NavigationResult result) {
    synchronized (pathLifecycleLock) {
      long id = sample.id();
      boolean publish = pathOwned.contains(id);
      pathDispatched.remove(id);
      pathCancellationPending.remove(id);
      pathCancelled.remove(id);
      pathProgress.remove(id);
      releaseSpeculative(pathPermitKeys.remove(id));
      if (publish) pathReplies.put(id, result);
    }
  }

  void publishPathProgress(long id, NavigationResult result) {
    synchronized (pathLifecycleLock) {
      if (pathOwned.contains(id)) pathProgress.put(id, result);
    }
  }

  private boolean takePathCancellation(long id) {
    synchronized (pathLifecycleLock) {
      return pathCancellationPending.remove(id);
    }
  }

  private void clearPathCancellation(long id) {
    synchronized (pathLifecycleLock) {
      pathCancellationPending.remove(id);
      pathCancelled.remove(id);
    }
  }

  private PathSample pollActivePath() {
    synchronized (pathLifecycleLock) {
      for (var iterator = paths.iterator(); iterator.hasNext(); ) {
        var sample = iterator.next();
        if (!sample.query().getSpeculative()) {
          iterator.remove();
          return sample;
        }
      }
      return null;
    }
  }

  private boolean takeFutureCancellation(long id) {
    synchronized (futureLifecycleLock) {
      return futureCancellationPending.remove(id);
    }
  }

  private void completeFuturePlan(FuturePlanSample sample, Map<Object, Object> result) {
    synchronized (futureLifecycleLock) {
      futureById.remove(sample.id());
      futureDispatched.remove(sample.id());
      futureCancellationPending.remove(sample.id());
      boolean cancelled = futureCancelled.remove(sample.id());
      releaseSpeculative(sample.permitKey());
      if (futureOwned.get(sample.key()) == sample && cancelled) {
        futureOwned.remove(sample.key());
      } else if (futureOwned.get(sample.key()) == sample)
        futureReplies.put(sample.key(), new FuturePlanReply(sample.id(), sample.key(), result));
    }
  }

  private void holdFuturePermitUntilReconnect(FuturePlanSample sample) {
    holdSpeculativeUntilReconnect(sample.permitKey());
  }

  private boolean dispatchPath(
      PathSample sample, long wireId, Outbox outgoing, Map<Long, Sent> outstanding, long now)
      throws IOException {
    synchronized (pathLifecycleLock) {
      if (!pathOwned.contains(sample.id())) return false;
      pathDispatched.add(sample.id());
      try {
        outgoing.add(envelope(wireId).setNavigation(sample.query()).build());
        outstanding.put(wireId, new Sent(null, sample, null, null, false, now));
        return true;
      } catch (IOException failure) {
        pathDispatched.remove(sample.id());
        completePath(sample, pathFailure(sample, "outbound_queue_full"));
        throw failure;
      }
    }
  }

  private boolean dispatchFuturePlan(
      FuturePlanSample sample, long wireId, Outbox outgoing, Map<Long, Sent> outstanding, long now)
      throws IOException {
    synchronized (futureLifecycleLock) {
      if (futureOwned.get(sample.key()) != sample) return false;
      futureDispatched.add(sample.id());
      try {
        outgoing.add(
            envelope(wireId).setFuturePlanRequest(encodeFuturePlan(sample.request())).build());
        outstanding.put(wireId, new Sent(null, null, sample, null, false, now));
        return true;
      } catch (IOException failure) {
        futureDispatched.remove(sample.id());
        completeFuturePlan(sample, futureFailure(sample, "outbound_queue_full"));
        throw failure;
      }
    }
  }

  private static FuturePlanRequest encodeFuturePlan(Map<Object, Object> request)
      throws IOException {
    try {
      return (FuturePlanRequest) ProtocolCodec.encode("FuturePlanRequest", request);
    } catch (Exception failure) {
      throw new IOException("Future plan request encoding failed", failure);
    }
  }

  private Map<Object, Object> futureFailure(FuturePlanSample sample, String reason) {
    var failure = new LinkedHashMap<Object, Object>();
    failure.put("guard", sample.request().get("guard"));
    failure.put("reason", reason);
    return failure;
  }

  private NavigationResult pathFailure(PathSample sample, String reason) {
    var q = sample.query();
    return NavigationResult.newBuilder()
        .setResidentId(q.getResidentId())
        .setGeneration(q.getGeneration())
        .setActionRevision(q.getActionRevision())
        .setOverlayRevision(q.getOverlayRevision())
        .setPlanRevision(q.getPlanRevision())
        .setMapId(q.getMapId())
        .setState("UNAVAILABLE")
        .setReason(reason)
        .build();
  }

  private record Sent(
      Sample sample,
      PathSample path,
      FuturePlanSample future,
      ResidentReceipts.Outcome receipt,
      boolean legacy,
      long at) {}

  final String world, epoch, registryHash;
  final Path socket;
  volatile String health = "connecting", lastError = "";

  /** Bind a reconnecting worker channel to one world, epoch and rules registry. */
  PlannerTransport(Path socket, String world, String epoch, String registryHash) {
    this(socket, world, epoch, registryHash, ResidentPlannerBridge.outcomes);
  }

  PlannerTransport(
      Path socket, String world, String epoch, String registryHash, ResidentReceipts receipts) {
    this.socket = socket;
    this.world = world;
    this.epoch = epoch;
    this.registryHash = registryHash;
    this.receipts = receipts;
  }

  Envelope.Builder envelope(long id) {
    return Envelope.newBuilder()
        .setProtocolVersion(1)
        .setWorld(world)
        .setServerEpoch(epoch)
        .setRequestId(id);
  }

  /** Exchange independent requests and receipts without waiting for any individual solver. */
  public void run() {
    while (!Thread.currentThread().isInterrupted()) {
      Map<Long, Sent> outstanding = new LinkedHashMap<>();
      try (SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
        channel.configureBlocking(false);
        channel.connect(UnixDomainSocketAddress.of(socket));
        long deadline = System.nanoTime() + 1_000_000_000L;
        while (!channel.finishConnect()) {
          if (Thread.currentThread().isInterrupted() || System.nanoTime() > deadline)
            throw new IOException("Connect timeout/interrupted");
          LockSupport.parkNanos(1_000_000);
        }
        write(
            channel,
            envelope(0)
                .setHello(
                    Handshake.newBuilder()
                        .setBuild(net.akr.scenario.compat.BuildProfile.BUILD)
                        .setModVersion("0.2.0")
                        .setRegistryHash(registryHash)
                        .setMaxFrameBytes(MAX_FRAME)
                        .setMaxResidents(128)
                        .addCapabilities("independent_plans_v1")
                        .addCapabilities("pedestrian_navigation_v1")
                        .addCapabilities("future_plans_v1")
                        .addCapabilities("cancel_v1"))
                .build());
        Envelope hello = read(channel);
        validate(hello, 0);
        if (!hello.hasHello() || hello.getHello().getMaxFrameBytes() > MAX_FRAME)
          throw new IOException("Unsupported handshake");
        independent = hello.getHello().getCapabilitiesList().contains("independent_plans_v1");
        mapIdentity =
            hello.getHello().getCapabilitiesList().contains("pedestrian_navigation_v1")
                ? hello.getHello().getPedestrianMapId()
                : "";
        futurePlansSupported = hello.getHello().getCapabilitiesList().contains("future_plans_v1");
        negotiateSpeculativeLimit(
            futurePlansSupported ? hello.getHello().getMaxSpeculativeJobs() : 0);
        // A previous session's jobs were cancelled and drained before this HELLO was answered.
        releaseReconnectHeldPermits();
        health = "ready";
        lastError = "";
        var outgoing = new Outbox();
        long wireRequest = 0;
        boolean pathTurn = false;
        ByteBuffer header = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN), body = null;
        long partialSince = 0;
        Map<Long, Long> cancelledAcks = new HashMap<>();
        Map<Long, PlanBatch.Builder> legacyParts = new HashMap<>();
        while (!Thread.currentThread().isInterrupted()) {
          long now = System.nanoTime();
          // Cancellation is independent of query completion; dropped callers retain no reply slot.
          for (var entry : List.copyOf(outstanding.entrySet())) {
            var sent = entry.getValue();
            if (sent.path() != null && takePathCancellation(sent.path().id())) {
              long id = ++wireRequest;
              outgoing.add(
                  envelope(id)
                      .setCancel(CancelRequest.newBuilder().setRequestId(entry.getKey()))
                      .build());
              cancelledAcks.put(id, entry.getKey());
            }
            if (sent.future() != null && takeFutureCancellation(sent.future().id())) {
              long id = ++wireRequest;
              outgoing.add(
                  envelope(id)
                      .setCancel(CancelRequest.newBuilder().setRequestId(entry.getKey()))
                      .build());
              cancelledAcks.put(id, entry.getKey());
            }
            if (now - sent.at() > (sent.path() == null ? 5_000_000_000L : 32_000_000_000L))
              throw new IOException("IPC request deadline");
          }
          if (outstanding.size() < (independent ? 120 : 1)) {
            var receipt = receipts.peek();
            boolean receiptPending =
                outstanding.values().stream().anyMatch(v -> v.receipt() != null);
            if (receipt != null && !receiptPending) {
              var k = receipt.key();
              long id = ++wireRequest;
              outgoing.add(
                  envelope(id)
                      .setReceipt(
                          Receipt.newBuilder()
                              .setResidentId(k.resident())
                              .setGeneration(k.generation())
                              .setPlanRevision(k.planRevision())
                              .setActionId(k.action())
                              .setState(receipt.state())
                              .setReason(receipt.reason()))
                      .build());
              outstanding.put(id, new Sent(null, null, null, receipt, false, now));
            } else {
              Sample sample = observations.poll();
              boolean legacy = false;
              if (sample == null) {
                sample = pending.getAndSet(null);
                legacy = true;
              }
              if (sample != null) {
                if (now - sample.capturedAt() < 5_000_000_000L) {
                  var obs =
                      (ObservationBatch)
                          ProtocolCodec.encode("ObservationBatch", sample.observations());
                  long id = ++wireRequest;
                  outgoing.add(envelope(id).setObservations(obs).build());
                  outstanding.put(id, new Sent(sample, null, null, null, legacy, now));
                }
              } else {
                PathSample path = pollActivePath();
                FuturePlanSample future = null;
                if (path == null) {
                  if (pathTurn) path = paths.poll();
                  else future = futurePlans.poll();
                  pathTurn = !pathTurn;
                  if (path == null && future == null) {
                    path = paths.poll();
                    if (path == null) future = futurePlans.poll();
                  }
                }
                if (path != null) {
                  if (mapIdentity.isEmpty() || now - path.capturedAt() > 5_000_000_000L)
                    completePath(path, pathFailure(path, "path_queue_expired"));
                  else {
                    long id = ++wireRequest;
                    dispatchPath(path, id, outgoing, outstanding, now);
                  }
                } else if (future != null) {
                  if (now - future.capturedAt() > 5_000_000_000L)
                    completeFuturePlan(future, futureFailure(future, "future_plan_queue_expired"));
                  else {
                    long id = ++wireRequest;
                    dispatchFuturePlan(future, id, outgoing, outstanding, now);
                  }
                }
              }
            }
          }
          outgoing.flush(channel, now);
          // Incremental framing: an idle or partially delivered reply never prevents new sends.
          ByteBuffer target = body == null ? header : body;
          int count = channel.read(target);
          if (count < 0) throw new EOFException();
          if (count > 0 && partialSince == 0) partialSince = now;
          if (!target.hasRemaining()) {
            if (body == null) {
              header.flip();
              int size = header.getInt();
              header.clear();
              if (size <= 0 || size > MAX_FRAME) throw new IOException("Frame limit");
              body = ByteBuffer.allocate(size);
            } else {
              var input = com.google.protobuf.CodedInputStream.newInstance(body.array());
              input.setRecursionLimit(12);
              input.setSizeLimit(MAX_FRAME);
              Envelope response = Envelope.parseFrom(input);
              body = null;
              partialSince = 0;
              validate(response, response.getRequestId());
              if (response.hasStatus()) workerStatus = response.getStatus();
              Long cancelTarget = cancelledAcks.remove(response.getRequestId());
              if (cancelTarget != null) {
                if (!response.hasStatus()
                    || !response.getStatus().getDetail().equals("cancel_observed"))
                  throw new IOException("Cancellation acknowledgment not observed");
                // The service acknowledges the flag, not native job completion. Keep the original
                // request (and its speculative lease) until that request reaches a terminal reply.
                continue;
              }
              Sent sent = outstanding.remove(response.getRequestId());
              if (sent == null) throw new IOException("Unknown reply identity");
              if (sent.receipt() != null) {
                if (!response.hasStatus()
                    || !response.getStatus().getDetail().equals("receipt_observed"))
                  throw new IOException("Receipt not acknowledged");
                receipts.acknowledge(sent.receipt());
              } else if (sent.path() != null) {
                if (response.hasNavigationResult()
                    && Set.of("SOLVING", "WAITING_MAP")
                        .contains(response.getNavigationResult().getState())) {
                  outstanding.put(response.getRequestId(), sent);
                  publishPathProgress(sent.path().id(), response.getNavigationResult());
                  continue;
                }
                completePath(
                    sent.path(),
                    response.hasNavigationResult()
                        ? response.getNavigationResult()
                        : pathFailure(
                            sent.path(),
                            response.hasStatus()
                                ? response.getStatus().getDetail()
                                : "invalid_reply"));
                clearPathCancellation(sent.path().id());
              } else if (sent.future() != null) {
                if (response.hasFuturePlanResult()) {
                  var result = response.getFuturePlanResult();
                  var decoded = ProtocolCodec.decode("FuturePlanResult", result);
                  if (!Objects.equals(decoded.get("guard"), sent.future().request().get("guard")))
                    throw new IOException("Mismatched future plan guard");
                  completeFuturePlan(sent.future(), decoded);
                } else if (response.hasStatus()) {
                  completeFuturePlan(
                      sent.future(),
                      futureFailure(sent.future(), response.getStatus().getDetail()));
                } else throw new IOException("Invalid future plan reply");
              } else if (response.hasPlans()) {
                if (response.getPlans().getObservationRevision()
                    != ((Number) sent.sample().observations().get("revision")).longValue())
                  throw new IOException("Mismatched plan revision");
                PlanBatch plans = response.getPlans();
                boolean partial = independent && !plans.getComplete();
                if (partial) outstanding.put(response.getRequestId(), sent);
                if (sent.legacy()) {
                  var combined =
                      legacyParts.computeIfAbsent(
                          response.getRequestId(),
                          k ->
                              PlanBatch.newBuilder()
                                  .setObservationRevision(
                                      response.getPlans().getObservationRevision()));
                  combined.addAllPlans(plans.getPlansList()).setRulesHash(plans.getRulesHash());
                  if (partial) continue;
                  plans = combined.build();
                  legacyParts.remove(response.getRequestId());
                }
                var reply =
                    new Reply(
                        sent.sample().request(),
                        plans.getObservationRevision(),
                        ProtocolCodec.decode("PlanBatch", plans));
                if (sent.legacy()) ready.set(reply);
                else if (!replies.offer(reply)) throw new IOException("Completion queue full");
              } else
                lastError =
                    response.hasStatus() ? response.getStatus().getDetail() : "invalid_plan_reply";
            }
          }
          if (partialSince != 0 && now - partialSince > 2_000_000_000L)
            throw new IOException("Partial frame timeout");
          if (count == 0) LockSupport.parkNanos(1_000_000L);
        }
      } catch (Exception failure) {
        health = "planner_unavailable";
        mapIdentity = "";
        lastError = failure.getClass().getSimpleName() + ":" + failure.getMessage();
        // Completed same-epoch replies survive a disconnect; consumers validate revisions.
        for (var sent : outstanding.values()) {
          if (sent.path() != null) {
            holdPathPermitUntilReconnect(sent.path().id());
            completePath(sent.path(), pathFailure(sent.path(), "worker_disconnected"));
          }
          if (sent.future() != null) {
            holdFuturePermitUntilReconnect(sent.future());
            completeFuturePlan(sent.future(), futureFailure(sent.future(), "worker_disconnected"));
          }
        }
        LockSupport.parkNanos(1_000_000_000L);
      }
    }
  }

  /** Reject stale or malformed worker envelopes before plans reach the game thread. */
  void validate(Envelope e, long request) throws IOException {
    if (e.getProtocolVersion() != 1
        || !world.equals(e.getWorld())
        || !epoch.equals(e.getServerEpoch())
        || e.getRequestId() != request)
      throw new IOException("Protocol/world/epoch/request mismatch");
  }

  /** Bounded outbound frames; each pump yields immediately under socket backpressure. */
  static final class Outbox {
    private final Deque<ByteBuffer> frames = new ArrayDeque<>();
    private int bytes;
    private long stalledSince;

    void add(Envelope envelope) throws IOException {
      int size = envelope.getSerializedSize() + 4;
      if (frames.size() >= 128 || bytes + size > 16 * 1024 * 1024)
        throw new IOException("Outbound queue full");
      frames.add(frame(envelope));
      bytes += size;
    }

    void flush(java.nio.channels.WritableByteChannel channel, long now) throws IOException {
      // Limit each pump so incoming acks and cancellations remain serviceable.
      for (int i = 0; i < 8 && !frames.isEmpty(); i++) {
        var frame = frames.peek();
        int written = channel.write(frame);
        bytes -= written;
        if (written > 0) stalledSince = 0;
        if (!frame.hasRemaining()) frames.remove();
        else if (written == 0) {
          if (stalledSince == 0) stalledSince = now;
          if (now - stalledSince > 2_000_000_000L)
            throw new IOException("Outbound progress timeout");
          return;
        }
      }
    }
  }

  private static ByteBuffer frame(Envelope e) throws IOException {
    int size = e.getSerializedSize();
    if (size == 0 || size > MAX_FRAME) throw new IOException("Frame limit");
    return ByteBuffer.allocate(size + 4)
        .order(ByteOrder.BIG_ENDIAN)
        .putInt(size)
        .put(e.toByteArray())
        .flip();
  }

  /** Write one size-bounded, length-prefixed protobuf envelope. */
  static void write(SocketChannel channel, Envelope e) throws IOException {
    transfer(channel, frame(e), true);
  }

  /** Read and parse one complete size-bounded protobuf envelope. */
  static Envelope read(SocketChannel channel) throws IOException {
    ByteBuffer header = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN);
    transfer(channel, header, false);
    header.flip();
    int size = header.getInt();
    if (size <= 0 || size > MAX_FRAME) throw new IOException("Frame limit");
    ByteBuffer body = ByteBuffer.allocate(size);
    transfer(channel, body, false);
    var input = com.google.protobuf.CodedInputStream.newInstance(body.array());
    input.setRecursionLimit(12);
    input.setSizeLimit(MAX_FRAME);
    Envelope result = Envelope.parseFrom(input);
    if (!input.isAtEnd()) throw new IOException("Trailing frame data");
    return result;
  }

  static void transfer(SocketChannel c, ByteBuffer b, boolean output) throws IOException {
    long until = System.nanoTime() + 2_000_000_000L;
    while (b.hasRemaining()) {
      if (Thread.currentThread().isInterrupted())
        throw new InterruptedIOException("IPC interrupted");
      int n = output ? c.write(b) : c.read(b);
      if (n < 0) throw new EOFException();
      if (System.nanoTime() > until) throw new IOException("IPC timeout");
      if (n == 0) LockSupport.parkNanos(1_000_000);
    }
  }
}
