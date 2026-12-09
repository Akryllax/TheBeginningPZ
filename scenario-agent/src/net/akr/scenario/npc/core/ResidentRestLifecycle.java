package net.akr.scenario.npc.core;

/** Pure timing and exit-confirmation state for the native furniture-rest action. */
public final class ResidentRestLifecycle {
  public static final int DEFAULT_MINIMUM_SECONDS = 8;
  public static final int DEFAULT_MAXIMUM_SECONDS = 30;
  public static final double RECOVERED_ENDURANCE = 0.95;

  public enum Phase {
    APPROACH,
    ENTER,
    REST,
    STAND,
    DONE,
    UNCERTAIN
  }

  private final int minimumSeconds;
  private final int maximumSeconds;
  private Phase phase = Phase.APPROACH;
  private long enteredAt;
  private String stopReason = "";

  public ResidentRestLifecycle() {
    this(DEFAULT_MINIMUM_SECONDS, DEFAULT_MAXIMUM_SECONDS);
  }

  public ResidentRestLifecycle(int minimumSeconds, int maximumSeconds) {
    if (minimumSeconds < 1 || maximumSeconds < minimumSeconds || maximumSeconds > 180)
      throw new IllegalArgumentException("resident_rest_seconds_1_to_180");
    this.minimumSeconds = minimumSeconds;
    this.maximumSeconds = maximumSeconds;
  }

  public Phase phase() {
    return phase;
  }

  public String stopReason() {
    return stopReason;
  }

  public int maximumSeconds(int requestedSeconds) {
    if (requestedSeconds <= 0) return maximumSeconds;
    return Math.max(minimumSeconds, Math.min(maximumSeconds, requestedSeconds));
  }

  public boolean beginEntry() {
    if (phase != Phase.APPROACH) return false;
    phase = Phase.ENTER;
    return true;
  }

  /** Confirm the native sitting state and start its bounded rest timer. */
  public boolean entered(long nowNanos) {
    if (phase != Phase.ENTER) return false;
    phase = Phase.REST;
    enteredAt = nowNanos;
    return true;
  }

  /** Request a native stand transition; reservation remains held until {@link #exited()}. */
  public boolean requestStand(String reason) {
    if (phase == Phase.DONE || phase == Phase.UNCERTAIN || phase == Phase.STAND) return false;
    stopReason = reason == null ? "" : reason;
    phase = Phase.STAND;
    return true;
  }

  /** Mark failed state observation without releasing the reservation. */
  public void uncertain(String reason) {
    if (phase == Phase.DONE) return;
    if (stopReason.isEmpty()) stopReason = reason == null ? "native_state_uncertain" : reason;
    phase = Phase.UNCERTAIN;
  }

  /** Confirm the native stand/exit and make the seat lease safe to release. */
  public boolean exited() {
    if (phase != Phase.STAND) return false;
    phase = Phase.DONE;
    return true;
  }

  /** Decide when a confirmed seated resident should stand. */
  public boolean shouldStand(long nowNanos, double endurance, int requestedSeconds) {
    if (phase != Phase.REST || nowNanos < enteredAt || !Double.isFinite(endurance)) return false;
    long elapsed = nowNanos - enteredAt;
    long minimum = minimumSeconds * 1_000_000_000L;
    long maximum = maximumSeconds(requestedSeconds) * 1_000_000_000L;
    return elapsed >= maximum || elapsed >= minimum && endurance >= RECOVERED_ENDURANCE;
  }
}
