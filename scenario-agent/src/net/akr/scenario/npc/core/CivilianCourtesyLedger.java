package net.akr.scenario.npc.core;

import java.util.*;
import java.util.function.Predicate;

/** Bounded, generation-aware mailbox for brief route-less resident yielding. */
public final class CivilianCourtesyLedger {
  public static final int CAPACITY = 32;
  public static final long ARBITRATION_NANOS = 50_000_000L;

  public record Request(
      long id,
      CivilianPool.Token requester,
      CivilianPool.Token receiver,
      long routeRevision,
      int routeStep,
      String actionId,
      long createdAt,
      long expiresAt,
      float requesterX,
      float requesterY,
      int z) {
    public Request {
      Objects.requireNonNull(requester);
      Objects.requireNonNull(receiver);
      Objects.requireNonNull(actionId);
      if (id < 1
          || requester.equals(receiver)
          || routeRevision < 1
          || routeStep < 0
          || actionId.isBlank()
          || actionId.length() > 160
          || expiresAt <= createdAt
          || !Float.isFinite(requesterX)
          || !Float.isFinite(requesterY)) throw new IllegalArgumentException("courtesy_request");
    }
  }

  public enum Offer {
    ACCEPTED,
    REPLACED,
    EXISTING,
    BUSY,
    FULL,
    EXPIRED
  }

  private final Map<CivilianPool.Token, Request> pendingByReceiver = new HashMap<>();
  private final Map<CivilianPool.Token, Request> pendingByRequester = new HashMap<>();
  private final Map<CivilianPool.Token, Request> activeByReceiver = new HashMap<>();
  private final Map<CivilianPool.Token, Request> activeByRequester = new HashMap<>();

  /**
   * Adds one immutable request per requester/receiver. Repeated submission never moves expiry.
   * Equal-time contenders are resolved by stable requester identity, independent of tick order.
   */
  public Offer offer(Request request, long now) {
    expire(now);
    if (request.expiresAt() <= now || request.createdAt() > now) return Offer.EXPIRED;
    Request priorRequester = pendingByRequester.get(request.requester());
    if (priorRequester != null) {
      return sameIntent(priorRequester, request) ? Offer.EXISTING : Offer.BUSY;
    }
    if (activeByRequester.containsKey(request.requester())) return Offer.BUSY;
    if (activeByReceiver.containsKey(request.receiver())) return Offer.BUSY;
    Request incumbent = pendingByReceiver.get(request.receiver());
    if (incumbent != null && comparePriority(request, incumbent) >= 0) return Offer.BUSY;

    if (incumbent == null && pendingByReceiver.size() + activeByReceiver.size() >= CAPACITY)
      return Offer.FULL;
    if (incumbent != null) removePending(incumbent);
    pendingByReceiver.put(request.receiver(), request);
    pendingByRequester.put(request.requester(), request);
    return incumbent == null ? Offer.ACCEPTED : Offer.REPLACED;
  }

  /**
   * Claims only after the short arbitration window and while both exact generations remain live.
   */
  public Request claim(CivilianPool.Token receiver, long now, Predicate<Request> current) {
    expire(now);
    Request request = pendingByReceiver.get(receiver);
    if (request == null || now < saturatingAdd(request.createdAt(), ARBITRATION_NANOS)) return null;
    if (!current.test(request)) {
      removePending(request);
      return null;
    }
    removePending(request);
    activeByReceiver.put(receiver, request);
    activeByRequester.put(request.requester(), request);
    return request;
  }

  public Request active(CivilianPool.Token receiver, long now) {
    expire(now);
    return activeByReceiver.get(receiver);
  }

  public boolean complete(CivilianPool.Token receiver, long requestId) {
    Request active = activeByReceiver.get(receiver);
    if (active == null || active.id() != requestId) return false;
    activeByReceiver.remove(receiver);
    activeByRequester.remove(active.requester(), active);
    return true;
  }

  /** Expires pending and active requests at their original absolute deadline. */
  public List<Request> expire(long now) {
    if (pendingByReceiver.isEmpty() && activeByReceiver.isEmpty()) return List.of();
    var expired = new ArrayList<Request>(2);
    for (Request request : List.copyOf(pendingByReceiver.values()))
      if (request.expiresAt() <= now) {
        removePending(request);
        expired.add(request);
      }
    for (Request request : List.copyOf(activeByReceiver.values()))
      if (request.expiresAt() <= now) {
        activeByReceiver.remove(request.receiver());
        activeByRequester.remove(request.requester(), request);
        expired.add(request);
      }
    expired.sort(Comparator.comparingLong(Request::id));
    return List.copyOf(expired);
  }

  /** Clears every pending or executing request involving this exact Actor assignment. */
  public List<Request> cancel(CivilianPool.Token token) {
    var removed = new ArrayList<Request>(2);
    Request pending = pendingByReceiver.get(token);
    if (pending != null) {
      removePending(pending);
      removed.add(pending);
    }
    pending = pendingByRequester.get(token);
    if (pending != null) {
      removePending(pending);
      removed.add(pending);
    }
    for (Request active : List.copyOf(activeByReceiver.values()))
      if (active.requester().equals(token) || active.receiver().equals(token)) {
        activeByReceiver.remove(active.receiver());
        activeByRequester.remove(active.requester(), active);
        removed.add(active);
      }
    removed.sort(Comparator.comparingLong(Request::id));
    return List.copyOf(removed);
  }

  public Request pendingFor(CivilianPool.Token token) {
    Request request = pendingByRequester.get(token);
    return request != null ? request : pendingByReceiver.get(token);
  }

  /** Returns only the outgoing pending request for this exact assignment. */
  public Request pendingForRequester(CivilianPool.Token requester) {
    return pendingByRequester.get(requester);
  }

  public Request pendingForReceiver(CivilianPool.Token receiver) {
    return pendingByReceiver.get(receiver);
  }

  public Request activeForReceiver(CivilianPool.Token receiver) {
    return activeByReceiver.get(receiver);
  }

  public Request forToken(CivilianPool.Token token) {
    Request request = pendingFor(token);
    if (request != null) return request;
    request = activeByRequester.get(token);
    return request != null ? request : activeByReceiver.get(token);
  }

  public boolean hasPending(CivilianPool.Token token) {
    return pendingByRequester.containsKey(token) || pendingByReceiver.containsKey(token);
  }

  public int pendingCount() {
    return pendingByReceiver.size();
  }

  public int activeCount() {
    return activeByReceiver.size();
  }

  public int size() {
    return pendingByReceiver.size() + activeByReceiver.size();
  }

  private void removePending(Request request) {
    pendingByReceiver.remove(request.receiver(), request);
    pendingByRequester.remove(request.requester(), request);
  }

  private static boolean sameIntent(Request a, Request b) {
    return a.requester().equals(b.requester())
        && a.receiver().equals(b.receiver())
        && a.routeRevision() == b.routeRevision()
        && a.routeStep() == b.routeStep()
        && a.actionId().equals(b.actionId());
  }

  private static int comparePriority(Request a, Request b) {
    int order = Long.compare(a.createdAt(), b.createdAt());
    if (order != 0) return order;
    order = compareToken(a.requester(), b.requester());
    if (order != 0) return order;
    order = Long.compare(a.routeRevision(), b.routeRevision());
    return order != 0 ? order : Integer.compare(a.routeStep(), b.routeStep());
  }

  private static int compareToken(CivilianPool.Token a, CivilianPool.Token b) {
    int order = a.epoch().compareTo(b.epoch());
    if (order != 0) return order;
    order = Integer.compare(a.slot(), b.slot());
    if (order != 0) return order;
    order = Long.compare(a.generation(), b.generation());
    if (order != 0) return order;
    order = a.resident().compareTo(b.resident());
    return order != 0 ? order : Long.compare(a.residentGeneration(), b.residentGeneration());
  }

  private static long saturatingAdd(long a, long b) {
    return a > Long.MAX_VALUE - b ? Long.MAX_VALUE : a + b;
  }
}
