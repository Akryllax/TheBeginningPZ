package net.akr.scenario;

import java.util.*;
import net.akr.scenario.npc.core.CivilianCourtesyLedger;
import net.akr.scenario.npc.core.CivilianPool;

/** Detached request-mailbox checks; no engine movement is inferred from this fixture. */
final class ResidentCourtesyFixture {
  private static final long TTL = 1_000_000_000L;

  static void run() {
    expiryIsAbsolute();
    staleTokensAndActionsAreRejected();
    arbitrationIsStableAndBounded();
    crossRoleArbitrationIsReceiverScoped();
    cancellationUsesExactAssignments();
  }

  private static void expiryIsAbsolute() {
    var ledger = new CivilianCourtesyLedger();
    var requester = token(1, 1, "requester");
    var receiver = token(2, 1, "receiver");
    long start = 10_000_000_000L;
    var original = request(1, requester, receiver, 4, 2, "walk-4", start, start + TTL);
    check(ledger.offer(original, start) == CivilianCourtesyLedger.Offer.ACCEPTED, "first offer");
    var duplicate =
        request(2, requester, receiver, 4, 2, "walk-4", start + 500_000_000L, start + TTL * 4);
    check(
        ledger.offer(duplicate, duplicate.createdAt()) == CivilianCourtesyLedger.Offer.EXISTING,
        "duplicate preserves original request");
    check(
        ledger.pendingFor(requester).expiresAt() == original.expiresAt(),
        "duplicate cannot extend absolute expiry");
    check(ledger.expire(original.expiresAt() - 1).isEmpty(), "request lives until its deadline");
    var expired = ledger.expire(original.expiresAt());
    check(
        expired.size() == 1 && expired.getFirst().id() == original.id(),
        "deadline expires request");
    check(ledger.pendingCount() == 0, "expired request releases mailbox");
  }

  private static void staleTokensAndActionsAreRejected() {
    long start = 20_000_000_000L;
    var requester = token(3, 4, "requester");
    var receiver = token(4, 8, "receiver");
    var ledger = new CivilianCourtesyLedger();
    var request = request(3, requester, receiver, 12, 5, "walk-current", start, start + TTL);
    check(
        ledger.offer(request, start) == CivilianCourtesyLedger.Offer.ACCEPTED,
        "stale fixture offer");
    var reusedReceiver = token(4, 9, "replacement");
    check(
        ledger.claim(
                reusedReceiver, start + CivilianCourtesyLedger.ARBITRATION_NANOS + 1, r -> true)
            == null,
        "reused slot generation cannot claim old response");
    check(
        ledger.claim(receiver, start + CivilianCourtesyLedger.ARBITRATION_NANOS + 1, r -> false)
            == null,
        "changed route/action revision invalidates pending response");
    check(ledger.pendingCount() == 0, "stale action clears mailbox");
    check(
        ledger.offer(request, request.expiresAt()) == CivilianCourtesyLedger.Offer.EXPIRED,
        "already-expired request is not accepted");
  }

  private static void arbitrationIsStableAndBounded() {
    long start = 30_000_000_000L;
    var ledger = new CivilianCourtesyLedger();
    var receiver = token(20, 1, "receiver");
    var laterPriority = request(10, token(8, 1, "z"), receiver, 1, 0, "walk", start, start + TTL);
    var earlierPriority = request(11, token(7, 1, "a"), receiver, 1, 0, "walk", start, start + TTL);
    check(
        ledger.offer(laterPriority, start) == CivilianCourtesyLedger.Offer.ACCEPTED,
        "initial contender");
    check(
        ledger.offer(earlierPriority, start) == CivilianCourtesyLedger.Offer.REPLACED,
        "stable winner replaces");
    check(ledger.pendingCount() == 1, "one pending request per receiver");
    check(
        ledger.claim(receiver, start + CivilianCourtesyLedger.ARBITRATION_NANOS - 1, r -> true)
            == null,
        "receiver waits for arbitration window");
    var winner =
        ledger.claim(receiver, start + CivilianCourtesyLedger.ARBITRATION_NANOS, r -> true);
    check(
        winner != null && winner.requester().equals(earlierPriority.requester()),
        "token order wins tie");
    check(ledger.activeCount() == 1, "claim is held as an active lease");
    check(
        ledger.offer(
                request(
                    12,
                    earlierPriority.requester(),
                    token(21, 1, "other-receiver"),
                    2,
                    0,
                    "next-action",
                    start,
                    start + TTL),
                start)
            == CivilianCourtesyLedger.Offer.BUSY,
        "active requester cannot open another mailbox slot");

    var full = new CivilianCourtesyLedger();
    for (int i = 1; i <= CivilianCourtesyLedger.CAPACITY; i++) {
      var pending =
          request(
              i,
              token(100 + i, 1, "r" + i),
              token(200 + i, 1, "v" + i),
              1,
              0,
              "action",
              start,
              start + TTL);
      check(
          full.offer(pending, start) == CivilianCourtesyLedger.Offer.ACCEPTED, "bounded slot " + i);
    }
    var overflow =
        request(
            100,
            token(999, 1, "overflow-requester"),
            token(998, 1, "overflow-receiver"),
            1,
            0,
            "action",
            start,
            start + TTL);
    check(full.offer(overflow, start) == CivilianCourtesyLedger.Offer.FULL, "mailbox hard cap");
    check(full.pendingCount() == CivilianCourtesyLedger.CAPACITY, "mailbox remains bounded");
    var firstReceiver = token(201, 1, "v1");
    check(
        full.claim(firstReceiver, start + CivilianCourtesyLedger.ARBITRATION_NANOS, r -> true)
            != null,
        "first request can become active");
    check(
        full.size() == CivilianCourtesyLedger.CAPACITY, "active leases count toward the hard cap");
    check(
        full.offer(overflow, start) == CivilianCourtesyLedger.Offer.FULL,
        "active request cannot free capacity");
  }

  private static void cancellationUsesExactAssignments() {
    long start = 40_000_000_000L;
    var ledger = new CivilianCourtesyLedger();
    var requester = token(30, 4, "requester");
    var receiver = token(31, 5, "receiver");
    var pending = request(20, requester, receiver, 2, 1, "walk", start, start + TTL);
    ledger.offer(pending, start);
    check(
        ledger.cancel(token(30, 3, "old-requester")).isEmpty(),
        "old requester generation cannot cancel");
    var removed = ledger.cancel(requester);
    check(
        removed.size() == 1 && ledger.pendingCount() == 0,
        "requester unregister clears exact pending");

    var active = request(21, requester, receiver, 2, 1, "walk", start, start + TTL);
    ledger.offer(active, start);
    check(
        ledger.claim(receiver, start + CivilianCourtesyLedger.ARBITRATION_NANOS, r -> true) != null,
        "active request claim");
    check(!ledger.complete(receiver, active.id() + 1), "wrong completion id is ignored");
    check(
        ledger.cancel(token(31, 4, "old-receiver")).isEmpty(),
        "old receiver generation cannot cancel");
    check(
        ledger.cancel(receiver).size() == 1 && ledger.activeCount() == 0,
        "receiver unregister clears active");
  }

  private static void crossRoleArbitrationIsReceiverScoped() {
    long start = 35_000_000_000L;
    var ledger = new CivilianCourtesyLedger();
    var a = token(5, 1, "a");
    var b = token(10, 1, "b");
    var c = token(20, 1, "c");
    var d = token(4, 1, "d");
    var aToB = request(30, a, b, 1, 0, "a-walk", start, start + TTL);
    var bToC = request(31, b, c, 2, 0, "b-walk", start, start + TTL);
    var dToB = request(32, d, b, 1, 0, "d-walk", start, start + TTL);
    check(
        ledger.offer(aToB, start) == CivilianCourtesyLedger.Offer.ACCEPTED,
        "receiver request A to B");
    check(ledger.offer(bToC, start) == CivilianCourtesyLedger.Offer.ACCEPTED, "requester B to C");
    check(
        ledger.offer(dToB, start) == CivilianCourtesyLedger.Offer.REPLACED,
        "B arbitration replaces only incoming request");
    check(
        ledger.pendingForReceiver(b).requester().equals(d),
        "receiver index selects the replaced B request");
    check(
        ledger.pendingForRequester(b).receiver().equals(c),
        "cross-role outgoing request remains intact");
    check(ledger.pendingForRequester(a) == null, "displaced requester is released");
    check(ledger.pendingCount() == 2, "cross-role requests remain independently bounded");
  }

  private static CivilianPool.Token token(int slot, long generation, String id) {
    return new CivilianPool.Token("epoch", slot, generation, id, 1);
  }

  private static CivilianCourtesyLedger.Request request(
      long id,
      CivilianPool.Token requester,
      CivilianPool.Token receiver,
      long revision,
      int step,
      String action,
      long created,
      long expires) {
    return new CivilianCourtesyLedger.Request(
        id, requester, receiver, revision, step, action, created, expires, 100, 200, 0);
  }

  private static void check(boolean ok, String message) {
    if (!ok) throw new AssertionError(message);
  }
}
