package net.akr.scenario;

import java.util.ArrayList;
import java.util.List;
import net.akr.scenario.npc.core.ResidentRestLifecycle;
import net.akr.scenario.npc.core.ResidentSeatReservations;

/** Pure seat lease and rest deadline checks; these do not claim native game-state success. */
final class ResidentRestFixture {
  static void run() {
    seatLeaseUsesObjectAndActorGenerations();
    approachStopWaitsForSelectedNativePose();
    restDeadlineAndExitConfirmationAreBounded();
  }

  private static void seatLeaseUsesObjectAndActorGenerations() {
    var seats = new ResidentSeatReservations<Object>();
    Object chair = new Object();
    Object equalButDifferentChair = new Object();
    var owner = new ResidentSeatReservations.Owner("resident-a", 4, "rest-a", "chair-1", 2);
    var sameResidentNextAction =
        new ResidentSeatReservations.Owner("resident-a", 4, "rest-b", "chair-1", 2);
    var reusedActor = new ResidentSeatReservations.Owner("resident-a", 5, "rest-a", "chair-1", 2);
    var replacedFurniture =
        new ResidentSeatReservations.Owner("resident-a", 4, "rest-a", "chair-1", 3);

    check(seats.reserve(chair, owner), "first chair lease");
    check(seats.reserve(chair, owner), "same lease is idempotent");
    check(seats.available(chair, owner), "owner can reuse its lease");
    check(!seats.available(chair, sameResidentNextAction), "different action sees occupied lease");
    check(!seats.reserve(chair, sameResidentNextAction), "one action owns a chair at a time");
    check(!seats.release(chair, reusedActor), "reused Actor cannot release an old lease");
    check(!seats.release(chair, replacedFurniture), "stale furniture generation cannot release");
    check(!seats.owns(equalButDifferentChair, owner), "furniture keys use object identity");
    check(seats.release(chair, owner), "exact owner releases chair");
    check(seats.available(chair, null), "unreserved object is available to a new owner");
    check(seats.reserve(chair, reusedActor), "new generation can reserve after release");
    check(seats.size() == 1, "uncertain leases remain counted");
  }

  private static void approachStopWaitsForSelectedNativePose() {
    var events = new ArrayList<String>();
    check(
        !NativeResidentRest.atSeatPoseThen(
            20.48, 5.48, 0, 20, 5, 0, () -> events.add("stop"), () -> events.add("enter")),
        "diagonal entry at 0.678 tiles remains outside native pose tolerance");
    check(events.isEmpty(), "movement and native entry continue through the corner gap");

    check(
        NativeResidentRest.atSeatPoseThen(
            20.42, 5.42, 0, 20, 5, 0, () -> events.add("stop"), () -> events.add("enter")),
        "selected pose is ready inside the native 0.6 tolerance");
    check(events.equals(List.of("stop", "enter")), "locomotion stops before native seat entry");
    check(
        !NativeResidentRest.atSeatPoseThen(
            20.42,
            5.42,
            1,
            20,
            5,
            0,
            () -> events.add("wrong-floor-stop"),
            () -> events.add("wrong-floor-entry")),
        "approach readiness still requires the selected floor");
    check(events.equals(List.of("stop", "enter")), "wrong-floor approach has no native effects");
  }

  private static void restDeadlineAndExitConfirmationAreBounded() {
    var rest = new ResidentRestLifecycle();
    long started = 10_000_000_000L;
    check(rest.maximumSeconds(0) == 30, "configured default maximum");
    check(rest.maximumSeconds(180) == 30, "action duration stays under configured maximum");
    check(rest.maximumSeconds(1) == 8, "requested maximum cannot undercut minimum");
    check(rest.beginEntry(), "approach enters native state phase");
    check(rest.entered(started), "native sitting starts timer");
    check(
        !rest.shouldStand(started + 7_999_999_999L, 1, 30),
        "endurance does not skip minimum rest time");
    check(
        rest.shouldStand(started + 8_000_000_000L, .95, 30),
        "recovered endurance completes after minimum rest time");

    check(!rest.exited(), "exit cannot be confirmed before a stand request");
    check(rest.requestStand("danger"), "danger requests native exit");
    check(rest.phase() == ResidentRestLifecycle.Phase.STAND, "seat stays held through stand");
    check(rest.exited(), "native exit confirmation completes lifecycle");
    check(rest.phase() == ResidentRestLifecycle.Phase.DONE, "confirmed exit is terminal");

    var uncertain = new ResidentRestLifecycle();
    check(uncertain.beginEntry(), "uncertain fixture entry");
    check(uncertain.entered(started), "uncertain fixture seated");
    uncertain.requestStand("cancelled");
    uncertain.uncertain("native_exit_unconfirmed");
    check(uncertain.phase() == ResidentRestLifecycle.Phase.UNCERTAIN, "uncertain exit is retained");
    check(!uncertain.exited(), "uncertain exit never authorizes release");

    var negativeClock = new ResidentRestLifecycle();
    check(negativeClock.beginEntry(), "negative monotonic clock entry");
    check(negativeClock.entered(-10), "System.nanoTime may have a negative origin");
    check(
        negativeClock.shouldStand(7_999_999_990L, .96, 30),
        "elapsed time is measured from a negative monotonic origin");
  }

  private static void check(boolean condition, String message) {
    if (!condition) throw new AssertionError(message);
  }
}
