package net.akr.scenario.npc.core;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;

/** Identity-based leases for native furniture objects; an uncertain owner keeps its seat. */
public final class ResidentSeatReservations<T> {
  /** Exact actor/action binding used to reject stale completion and release callbacks. */
  public record Owner(
      String residentId,
      long residentGeneration,
      String actionId,
      String targetId,
      long furnitureGeneration) {
    public Owner {
      if (residentId == null
          || residentId.isBlank()
          || actionId == null
          || actionId.isBlank()
          || targetId == null
          || targetId.isBlank()) throw new IllegalArgumentException("seat_owner_identity");
      if (residentGeneration < 0 || furnitureGeneration < 0)
        throw new IllegalArgumentException("seat_owner_generation");
    }
  }

  private final Map<T, Owner> owners = new IdentityHashMap<>();

  /** Reserve a furniture instance for one exact resident action. */
  public boolean reserve(T furniture, Owner owner) {
    Objects.requireNonNull(furniture, "furniture");
    Objects.requireNonNull(owner, "owner");
    Owner current = owners.get(furniture);
    if (current != null) return current.equals(owner);
    owners.put(furniture, owner);
    return true;
  }

  /** True only while this exact actor generation and action hold the furniture instance. */
  public boolean owns(T furniture, Owner owner) {
    return furniture != null && owner != null && owner.equals(owners.get(furniture));
  }

  /** True when no action owns this exact object, or when the caller owns its current lease. */
  public boolean available(T furniture, Owner owner) {
    if (furniture == null) return false;
    Owner current = owners.get(furniture);
    return current == null || current.equals(owner);
  }

  /** Release only the exact lease; stale actions cannot release a replacement actor's seat. */
  public boolean release(T furniture, Owner owner) {
    if (!owns(furniture, owner)) return false;
    owners.remove(furniture);
    return true;
  }

  /** Number of held seat leases, including leases retained while native exit is uncertain. */
  public int size() {
    return owners.size();
  }
}
