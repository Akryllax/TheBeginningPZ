package net.akr.scenario;

import net.akr.scenario.protocol.RuntimeControl.CivilianEncounterCase;

/** Immutable private test definition. Native randomness is recorded, never forged into success. */
record EncounterDefinition(
    CivilianEncounterCase.Scenario scenario,
    int actors,
    long seed,
    int timeoutSeconds,
    int holdSeconds) {
  private static final int[] FOUR_STREET_SLOTS = {0, 8, 20, 28};

  EncounterDefinition {
    if (scenario == null || scenario == CivilianEncounterCase.Scenario.UNRECOGNIZED)
      throw new IllegalArgumentException("encounter_scenario");
    if (scenario == CivilianEncounterCase.Scenario.STRIDE_COMPARE) {
      if (actors != 2) throw new IllegalArgumentException("stride_two_actors");
    } else if (scenario == CivilianEncounterCase.Scenario.STREET_ROUTINE) {
      if (actors != 4 && actors != 32)
        throw new IllegalArgumentException("street_four_or_32_actors");
    } else if (scenario == CivilianEncounterCase.Scenario.FURNITURE_REST) {
      if (actors != 1) throw new IllegalArgumentException("furniture_rest_one_actor");
    } else if (actors != 1 && actors != 4) throw new IllegalArgumentException("encounter_actors");
    if (seed < 0
        || timeoutSeconds < 10
        || timeoutSeconds
            > (scenario == CivilianEncounterCase.Scenario.STREET_ROUTINE
                ? 1200
                : scenario == CivilianEncounterCase.Scenario.HOUSE_ROUTINE
                        || scenario == CivilianEncounterCase.Scenario.HOUSE_BLOCKED
                        || scenario == CivilianEncounterCase.Scenario.FURNITURE_REST
                    ? 300
                    : 120)
        || holdSeconds < 0
        || holdSeconds > 30) throw new IllegalArgumentException("encounter_limits");
    if (scenario != CivilianEncounterCase.Scenario.DEFENSE_ESCAPE
        && scenario != CivilianEncounterCase.Scenario.STRIDE_COMPARE
        && scenario != CivilianEncounterCase.Scenario.STREET_ROUTINE
        && scenario != CivilianEncounterCase.Scenario.HOUSE_ROUTINE
        && actors != 1) throw new IllegalArgumentException("single_actor_gate");
  }

  int streetSlot(int encounterSlot) {
    if (encounterSlot < 0 || encounterSlot >= actors)
      throw new IllegalArgumentException("encounter_slot");
    if (scenario == CivilianEncounterCase.Scenario.STREET_ROUTINE && actors == 4)
      return FOUR_STREET_SLOTS[encounterSlot];
    return encounterSlot;
  }

  static EncounterDefinition from(CivilianEncounterCase value) {
    return new EncounterDefinition(
        value.getScenario(),
        value.getActors(),
        value.getSeed(),
        value.getTimeoutSeconds() == 0 ? 120 : value.getTimeoutSeconds(),
        value.getHoldSeconds());
  }
}
