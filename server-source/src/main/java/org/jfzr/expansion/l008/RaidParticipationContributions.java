// 32-bit raid participation thresholds and active-roster policy. The shared ledger owns storage.
package org.jfzr.expansion.l008;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;

public final class RaidParticipationContributions {
  public record ContributionRow(
      int raidSerial,
      int characterId,
      long damageDealt,
      long effectiveHeal,
      int mechanicScore,
      int activeTicks,
      long updatedAt) {}

  public record ContributionTotals(long totalDamage, long totalHeal, int totalMechanicScore) {}

  private RaidParticipationContributions() {}

  public static List<ContributionRow> loadContributions(P12WaveStateDao dao, int raidSerial) {
    if (dao == null || raidSerial <= 0) {
      return List.of();
    }
    return dao.runRead(conn -> loadContributions(conn, raidSerial));
  }

  public static List<ContributionRow> loadContributions(Connection conn, int raidSerial)
      throws SQLException {
    return L008RaidContributionLedger.loadContributions(conn, raidSerial).stream()
        .map(RaidParticipationContributions::forParticipation).toList();
  }

  public static ContributionRow findContribution(P12WaveStateDao dao, int raidSerial, int characterId) {
    if (dao == null || raidSerial <= 0 || characterId <= 0) {
      return null;
    }
    return dao.runRead(conn -> {
      var row = L008RaidContributionLedger.findContribution(conn, raidSerial, characterId);
      return row == null ? null : forParticipation(row);
    });
  }

  private static ContributionRow forParticipation(L008RaidContributionLedger.ContributionRow row) {
    int score = Math.clamp(row.mechanicScore(), Integer.MIN_VALUE, Integer.MAX_VALUE);
    return new ContributionRow(row.raidSerial(), row.characterId(), row.damageDealt(), row.effectiveHeal(),
        score, row.activeTicks(), row.updatedAt());
  }

  public static boolean isEligibleContributor(
      P12WaveStateDao dao, int raidSerial, int characterId) {
    return isEligibleContributor(dao, raidSerial, characterId, L008ContributionPolicy_PR1007.DEFAULT);
  }

  public static boolean isEligibleContributor(
      P12WaveStateDao dao, int raidSerial, int characterId, L008ContributionPolicy_PR1007 policy) {
    if (dao == null || raidSerial <= 0 || characterId <= 0) {
      return false;
    }
    L008ContributionPolicy_PR1007 effectivePolicy =
        policy == null ? L008ContributionPolicy_PR1007.DEFAULT : policy;
    return dao.runRead(
        conn -> loadEligibleContributorIds(conn, raidSerial, effectivePolicy).contains(characterId));
  }

  public static List<Integer> loadEligibleContributorIds(
      P12WaveStateDao dao, int raidSerial, L008ContributionPolicy_PR1007 policy) {
    if (dao == null || raidSerial <= 0) {
      return List.of();
    }
    L008ContributionPolicy_PR1007 effectivePolicy =
        policy == null ? L008ContributionPolicy_PR1007.DEFAULT : policy;
    return dao.runRead(conn -> loadEligibleContributorIds(conn, raidSerial, effectivePolicy));
  }

  public static List<Integer> loadEligibleContributorIds(
      Connection conn, int raidSerial, L008ContributionPolicy_PR1007 policy) throws SQLException {
    if (conn == null || raidSerial <= 0 || !L008RaidContributionLedger.tableExists(conn, L008RaidContributionLedger.TABLE_CONTRIB)) {
      return List.of();
    }
    L008ContributionPolicy_PR1007 effectivePolicy =
        policy == null ? L008ContributionPolicy_PR1007.DEFAULT : policy;
    List<ContributionRow> rows = filterActiveMembers(conn, raidSerial, loadContributions(conn, raidSerial));
    if (rows.isEmpty()) {
      return List.of();
    }
    ContributionTotals totals = summarizeTotals(rows);
    List<Integer> eligible = new ArrayList<>();
    for (ContributionRow row : rows) {
      if (effectivePolicy.isEligible(
          row.damageDealt(),
          totals.totalDamage(),
          row.effectiveHeal(),
          totals.totalHeal(),
          row.mechanicScore())) {
        eligible.add(row.characterId());
      }
    }
    return List.copyOf(eligible);
  }

  static ContributionTotals summarizeTotals(List<ContributionRow> rows) {
    long totalDamage = 0L;
    long totalHeal = 0L;
    int totalMechanic = 0;
    for (ContributionRow row : rows) {
      totalDamage = saturatingAdd(totalDamage, Math.max(0L, row.damageDealt()));
      totalHeal = saturatingAdd(totalHeal, Math.max(0L, row.effectiveHeal()));
      totalMechanic = saturatingAddInt(totalMechanic, Math.max(0, row.mechanicScore()));
    }
    return new ContributionTotals(totalDamage, totalHeal, totalMechanic);
  }

  private static List<ContributionRow> filterActiveMembers(
      Connection conn, int raidSerial, List<ContributionRow> rows) throws SQLException {
    if (rows.isEmpty() || !L008RaidContributionLedger.tableExists(conn, "raid_member")) {
      return rows;
    }
    Set<Integer> activeMembers = loadActiveRaidMembers(conn, raidSerial);
    if (activeMembers == null) {
      return rows;
    }
    List<ContributionRow> filtered = new ArrayList<>(rows.size());
    for (ContributionRow row : rows) {
      if (activeMembers.contains(row.characterId())) {
        filtered.add(row);
      }
    }
    return filtered;
  }

  private static Set<Integer> loadActiveRaidMembers(Connection conn, int raidSerial)
      throws SQLException {
    String sql = "SELECT character_id, member_state FROM raid_member WHERE raid_serial=?";
    Set<Integer> active = new HashSet<>();
    boolean anyRow = false;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          anyRow = true;
          if (rs.getInt(2) == 1) {
            active.add(rs.getInt(1));
          }
        }
      }
    }
    return anyRow ? active : null;
  }

  private static long saturatingAdd(long a, long b) {
    if (a > Long.MAX_VALUE - b) {
      return Long.MAX_VALUE;
    }
    return a + b;
  }

  private static int saturatingAddInt(int a, int b) {
    if (a > Integer.MAX_VALUE - b) {
      return Integer.MAX_VALUE;
    }
    return a + b;
  }
}
