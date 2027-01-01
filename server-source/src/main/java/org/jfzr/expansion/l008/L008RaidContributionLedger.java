// 【模块职责】维护独立 SQLite 三维有效贡献账本（l008_raid_contrib），记录伤害、有效治疗与机制交互。
// 【上游入口与下游输出】战斗事件回调写入贡献；L008RaidSettlementCoordinator 只读评估有效贡献者名单。
// 【线程模型与不变量】写入全部走 runAtomic 且饱和防溢出；只读查询绝不建表，未达标者无法绕过门槛。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更表结构或判定逻辑后运行 L008ContributionAndPendingLootTest。
package org.jfzr.expansion.l008;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;

public final class L008RaidContributionLedger {
  public static final String TABLE_CONTRIB = "l008_raid_contrib";

  private static final String DDL_CONTRIB =
      "CREATE TABLE IF NOT EXISTS l008_raid_contrib ("
          + "raid_serial INTEGER NOT NULL, "
          + "character_id INTEGER NOT NULL, "
          + "damage_dealt INTEGER NOT NULL DEFAULT 0, "
          + "effective_heal INTEGER NOT NULL DEFAULT 0, "
          + "mechanic_score INTEGER NOT NULL DEFAULT 0, "
          + "active_ticks INTEGER NOT NULL DEFAULT 0, "
          + "updated_at INTEGER NOT NULL, "
          + "PRIMARY KEY (raid_serial, character_id))";

  private static final String SQL_UPSERT_DAMAGE = upsert("damage_dealt", Long.MAX_VALUE);
  private static final String SQL_UPSERT_HEAL = upsert("effective_heal", Long.MAX_VALUE);
  private static final String SQL_UPSERT_MECHANIC = upsert("mechanic_score", Long.MAX_VALUE);
  private static final String SQL_UPSERT_INT_MECHANIC = upsert("mechanic_score", Integer.MAX_VALUE);
  private static final String COLUMNS =
      "raid_serial, character_id, damage_dealt, effective_heal, mechanic_score, active_ticks, updated_at";

  // The legacy participation rules expose 32-bit mechanic scores. A narrower writer must
  // not lower an already higher total written by the 64-bit raid rules on this same ledger.
  private static String upsert(String column, long maximum) {
    return "INSERT INTO l008_raid_contrib(raid_serial,character_id," + column
        + ",active_ticks,updated_at) VALUES(?,?,?,1,?) "
        + "ON CONFLICT(raid_serial,character_id) DO UPDATE SET " + column + "=CASE "
        + "WHEN " + column + ">=" + maximum + " THEN " + column
        + " WHEN " + column + ">" + maximum + "-excluded." + column + " THEN " + maximum
        + " ELSE " + column + "+excluded." + column + " END, "
        + "active_ticks=CASE WHEN active_ticks>=2147483647 THEN 2147483647 ELSE active_ticks+1 END, "
        + "updated_at=excluded.updated_at";
  }

  private L008RaidContributionLedger() {}

  public record ContributionRow(
      int raidSerial,
      int characterId,
      long damageDealt,
      long effectiveHeal,
      long mechanicScore,
      int activeTicks,
      long updatedAt) {}

  public record RaidTotals(long totalDamage, long totalEffectiveHeal, long totalMechanicScore) {}

  public record ContributionEvaluation(
      int characterId,
      boolean eligible,
      double damageShare,
      double healShare,
      long damageDealt,
      long effectiveHeal,
      long mechanicScore,
      String reason) {}

  public static void ensureSchema(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(DDL_CONTRIB);
    }
  }

  public static void ensureSchema(P12WaveStateDao dao) {
    if (dao != null) {
      dao.runAtomic(true, conn -> {
        ensureSchema(conn);
        return null;
      });
    }
  }

  public static boolean recordCappedMechanicAction(
      P12WaveStateDao dao, int raidSerial, int characterId, int delta) {
    return recordDelta(dao, raidSerial, characterId, delta, SQL_UPSERT_INT_MECHANIC);
  }

  public static boolean recordDamage(
      P12WaveStateDao dao, int raidSerial, int characterId, long damage) {
    return recordDelta(dao, raidSerial, characterId, damage, SQL_UPSERT_DAMAGE);
  }

  public static boolean recordEffectiveHeal(
      P12WaveStateDao dao, int raidSerial, int characterId, long healAmount) {
    return recordDelta(dao, raidSerial, characterId, healAmount, SQL_UPSERT_HEAL);
  }

  public static boolean recordMechanicAction(
      P12WaveStateDao dao, int raidSerial, int characterId, long scoreDelta) {
    return recordDelta(dao, raidSerial, characterId, scoreDelta, SQL_UPSERT_MECHANIC);
  }

  public static boolean recordDamage(
      Connection conn, int raidSerial, int characterId, long damage, long nowMs)
      throws SQLException {
    return recordDelta(conn, raidSerial, characterId, damage, nowMs, SQL_UPSERT_DAMAGE);
  }

  public static boolean recordEffectiveHeal(
      Connection conn, int raidSerial, int characterId, long healAmount, long nowMs)
      throws SQLException {
    return recordDelta(conn, raidSerial, characterId, healAmount, nowMs, SQL_UPSERT_HEAL);
  }

  public static boolean recordMechanicAction(
      Connection conn, int raidSerial, int characterId, long scoreDelta, long nowMs)
      throws SQLException {
    return recordDelta(conn, raidSerial, characterId, scoreDelta, nowMs, SQL_UPSERT_MECHANIC);
  }

  private static boolean recordDelta(
      P12WaveStateDao dao, int raidSerial, int characterId, long delta, String sql) {
    if (dao == null || raidSerial <= 0 || characterId <= 0 || delta <= 0L) {
      return false;
    }
    long nowMs = System.currentTimeMillis();
    return dao.runAtomic(true, conn -> recordDelta(conn, raidSerial, characterId, delta, nowMs, sql));
  }

  private static boolean recordDelta(
      Connection conn, int raidSerial, int characterId, long delta, long nowMs, String sql)
      throws SQLException {
    if (conn == null || raidSerial <= 0 || characterId <= 0 || delta <= 0L) {
      return false;
    }
    ensureSchema(conn);
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      ps.setLong(3, delta);
      ps.setLong(4, nowMs);
      return ps.executeUpdate() > 0;
    }
  }

  public static List<ContributionRow> loadContributions(P12WaveStateDao dao, int raidSerial) {
    if (dao == null || raidSerial <= 0) {
      return List.of();
    }
    return dao.runRead(conn -> loadContributions(conn, raidSerial));
  }

  public static List<ContributionRow> loadContributions(Connection conn, int raidSerial)
      throws SQLException {
    if (conn == null || raidSerial <= 0 || !tableExists(conn, TABLE_CONTRIB)) {
      return List.of();
    }
    String sql = "SELECT " + COLUMNS
        + " FROM l008_raid_contrib WHERE raid_serial=? ORDER BY character_id";
    List<ContributionRow> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(readRow(rs));
        }
      }
    }
    return List.copyOf(rows);
  }

  static ContributionRow findContribution(Connection conn, int raidSerial, int characterId)
      throws SQLException {
    if (!tableExists(conn, TABLE_CONTRIB)) {
      return null;
    }
    String sql = "SELECT " + COLUMNS + " FROM l008_raid_contrib WHERE raid_serial=? AND character_id=?";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setInt(1, raidSerial);
      query.setInt(2, characterId);
      try (ResultSet row = query.executeQuery()) {
        return row.next() ? readRow(row) : null;
      }
    }
  }

  private static ContributionRow readRow(ResultSet row) throws SQLException {
    return new ContributionRow(row.getInt(1), row.getInt(2), row.getLong(3), row.getLong(4),
        row.getLong(5), row.getInt(6), row.getLong(7));
  }

  public static RaidTotals computeTotals(List<ContributionRow> rows) {
    long totalDamage = 0L;
    long totalHeal = 0L;
    long totalMechanic = 0L;
    for (ContributionRow row : rows) {
      totalDamage = saturatedAdd(totalDamage, Math.max(0L, row.damageDealt()));
      totalHeal = saturatedAdd(totalHeal, Math.max(0L, row.effectiveHeal()));
      totalMechanic = saturatedAdd(totalMechanic, Math.max(0L, row.mechanicScore()));
    }
    return new RaidTotals(totalDamage, totalHeal, totalMechanic);
  }

  public static boolean isEligible(P12WaveStateDao dao, int raidSerial, int characterId) {
    return isEligible(dao, raidSerial, characterId, L008ContributionPolicy.DEFAULT);
  }

  public static boolean isEligible(
      P12WaveStateDao dao, int raidSerial, int characterId, L008ContributionPolicy policy) {
    return evaluateMember(dao, raidSerial, characterId, policy).eligible();
  }

  public static ContributionEvaluation evaluateMember(
      P12WaveStateDao dao, int raidSerial, int characterId, L008ContributionPolicy policy) {
    if (dao == null || raidSerial <= 0 || characterId <= 0) {
      return new ContributionEvaluation(
          characterId, false, 0.0, 0.0, 0L, 0L, 0L, "INVALID_PARAMETERS");
    }
    return dao.runRead(conn -> evaluateMember(conn, raidSerial, characterId, policy));
  }

  public static ContributionEvaluation evaluateMember(
      Connection conn, int raidSerial, int characterId, L008ContributionPolicy policy)
      throws SQLException {
    L008ContributionPolicy effectivePolicy = policy == null ? L008ContributionPolicy.DEFAULT : policy;
    if (conn == null || raidSerial <= 0 || characterId <= 0) {
      return new ContributionEvaluation(
          characterId, false, 0.0, 0.0, 0L, 0L, 0L, "INVALID_PARAMETERS");
    }
    Set<Integer> activeMembers = loadActiveRaidMemberIds(conn, raidSerial);
    if (activeMembers != null && !activeMembers.contains(characterId)) {
      return new ContributionEvaluation(
          characterId, false, 0.0, 0.0, 0L, 0L, 0L, "NOT_ACTIVE_RAID_MEMBER");
    }
    List<ContributionRow> rows = loadContributions(conn, raidSerial);
    RaidTotals totals = computeTotals(rows);
    for (ContributionRow row : rows) {
      if (row.characterId() == characterId) {
        return evaluateRow(row, totals, effectivePolicy);
      }
    }
    return new ContributionEvaluation(characterId, false, 0.0, 0.0, 0L, 0L, 0L, "NO_CONTRIBUTION");
  }

  public static List<Integer> loadEligibleMemberIds(
      Connection conn, int raidSerial, L008ContributionPolicy policy) throws SQLException {
    L008ContributionPolicy effectivePolicy = policy == null ? L008ContributionPolicy.DEFAULT : policy;
    if (conn == null || raidSerial <= 0) {
      return List.of();
    }
    List<ContributionRow> rows = loadContributions(conn, raidSerial);
    if (rows.isEmpty()) {
      return List.of();
    }
    Set<Integer> activeMembers = loadActiveRaidMemberIds(conn, raidSerial);
    RaidTotals totals = computeTotals(rows);
    List<Integer> eligible = new ArrayList<>();
    for (ContributionRow row : rows) {
      if (activeMembers != null && !activeMembers.contains(row.characterId())) {
        continue;
      }
      if (evaluateRow(row, totals, effectivePolicy).eligible()) {
        eligible.add(row.characterId());
      }
    }
    return List.copyOf(eligible);
  }

  private static ContributionEvaluation evaluateRow(
      ContributionRow row, RaidTotals totals, L008ContributionPolicy policy) {
    double damageShare = share(row.damageDealt(), totals.totalDamage());
    double healShare = share(row.effectiveHeal(), totals.totalEffectiveHeal());
    boolean qualified =
        policy.isQualified(
            row.damageDealt(), damageShare, row.effectiveHeal(), healShare, row.mechanicScore());
    String reason =
        policy.evaluateReason(
            row.damageDealt(), damageShare, row.effectiveHeal(), healShare, row.mechanicScore());
    return new ContributionEvaluation(
        row.characterId(),
        qualified,
        damageShare,
        healShare,
        row.damageDealt(),
        row.effectiveHeal(),
        row.mechanicScore(),
        reason);
  }

  private static Set<Integer> loadActiveRaidMemberIds(Connection conn, int raidSerial)
      throws SQLException {
    if (!tableExists(conn, "raid_member")) {
      return null;
    }
    String sql =
        "SELECT character_id FROM raid_member WHERE raid_serial = ? AND member_state = 1 "
            + "ORDER BY character_id ASC";
    Set<Integer> active = new LinkedHashSet<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          active.add(rs.getInt(1));
        }
      }
    }
    return active;
  }

  static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static double share(long value, long total) {
    if (value <= 0L || total <= 0L) {
      return 0.0;
    }
    return (double) value / (double) total;
  }

  private static long saturatedAdd(long current, long delta) {
    if (delta <= 0L) {
      return current;
    }
    if (Long.MAX_VALUE - current < delta) {
      return Long.MAX_VALUE;
    }
    return current + delta;
  }
}
