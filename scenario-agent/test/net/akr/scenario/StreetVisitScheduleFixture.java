package net.akr.scenario;

import net.akr.scenario.npc.core.StreetVisitSchedule;

/** Detached fairness checks for the bounded street-resident planning window. */
final class StreetVisitScheduleFixture {
  static void run() {
    for (int count : new int[] {4, 16, 32}) {
      int cursor = 0;
      int[] firstOpportunities = new int[count];
      for (int frame = 0; frame < count; frame++) {
        boolean[] visited = new boolean[count];
        int heavyVisited = 0;
        int budget = 1; // Model shared planning work becoming unavailable after one candidate.
        int firstCandidate = -1;
        for (int visit = 0; visit < count; visit++) {
          int resident = StreetVisitSchedule.indexAt(cursor, visit, count);
          assert !visited[resident] : "resident visited twice in one frame";
          visited[resident] = true;
          if (!StreetVisitSchedule.heavyAt(visit, count)) continue;
          heavyVisited++;
          if (budget > 0) {
            firstCandidate = resident;
            firstOpportunities[resident]++;
            budget--;
          }
        }
        for (boolean wasVisited : visited) assert wasVisited : "resident skipped in one frame";
        assert heavyVisited == Math.min(8, count) : "heavy-work cap changed";
        assert firstCandidate == cursor : "rotating first candidate was not served";
        cursor = StreetVisitSchedule.advance(cursor, count);
      }
      for (int opportunities : firstOpportunities)
        assert opportunities == 1 : "resident missed first opportunity within count frames";
    }
  }

  private StreetVisitScheduleFixture() {}
}
