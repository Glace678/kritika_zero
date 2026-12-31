// 【模块职责】维护独立表 l008_raid_contrib 的团本三维有效贡献账本与只读资格查询。
// 【上游入口与下游输出】战斗伤害/治疗/机制回调写入累加值，L008RaidSettlementCoordinator_PR1007 查询达标名单。
// 【线程模型与不变量】写操作走 P12WaveStateDao.runAtomic 防溢出；只读查询先查 sqlite_master 且绝不建表。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更表结构或资格过滤后运行 L008ContributionAndPendingLootTest_PR1007 验证。
package org.jfzr.expansion.l008;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;

/**
 * 独立 SQLite 三维贡献账本，记录伤害、有效治疗与机制交互积分，替代仅看 damage_dealt > 0 的旧判定。
 */
public final class L008RaidContributionLedger_PR1007 {
  public static final String TABLE_CONTRIB = "l008_raid_contrib";

  private static final String SCHEMA_DDL =
      "CREATE TABLE IF NOT EXISTS "
          + TABLE_CONTRIB
          + " ("
          + "raid_serial INTEGER NOT NULL, "
          + "character_id INTEGER NOT NULL, "
          + "damage_dealt INTEGER NOT NULL DEFAULT 0, "
          + "effective_heal INTEGER NOT NULL DEFAULT 0, "
          + "mechanic_score INTEGER NOT NULL DEFAULT 0, "
          + "active_ticks INTEGER NOT NULL DEFAULT 0, "
          + "updated_at INTEGER NOT NULL, "
          + "PRIMARY KEY (raid_serial, character_id))";

  public record ContributionRow(
      int raidSerial,
      int characterId,
      long damageDealt,
      long effectiveHeal,
      int mechanicScore,
      int activeTicks,
      long updatedAt) {}

  public record ContributionTotals(long totalDamage, long totalHeal, int totalMechanicScore) {}

  private L008RaidContributionLedger_PR1007() {}

  public static void ensureSchema(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(SCHEMA_DDL);
    }
  }

  public static void ensureSchema(P12WaveStateDao dao) {
    if (dao == null) {
      return;
    }
    dao.runAtomic(
        true,
        conn -> {
          ensureSchema(conn);
          return null;
        });
  }

  public static boolean recordDamage(
      P12WaveStateDao dao, int raidSerial, int characterId, long damage) {
    if (dao == null || raidSerial <= 0 || characterId <= 0 || damage <= 0L) {
      return false;
    }
    ensureSchema(dao);
    long now = System.currentTimeMillis();
    return dao.runAtomic(
        true,
        conn -> upsertLongMetric(conn, "damage_dealt", raidSerial, characterId, damage, now));
  }

  public static boolean recordEffectiveHeal(
      P12WaveStateDao dao, int raidSerial, int characterId, long effectiveHeal) {
    if (dao == null || raidSerial <= 0 || characterId <= 0 || effectiveHeal <= 0L) {
      return false;
    }
    ensureSchema(dao);
    long now = System.currentTimeMillis();
    return dao.runAtomic(
        true,
        conn ->
            upsertLongMetric(
                conn, "effective_heal", raidSerial, characterId, effectiveHeal, now));
  }

  public static boolean recordMechanicAction(
      P12WaveStateDao dao, int raidSerial, int characterId, int scoreDelta) {
    if (dao == null || raidSerial <= 0 || characterId <= 0 || scoreDelta <= 0) {
      return false;
    }
    ensureSchema(dao);
    long now = System.currentTimeMillis();
    return dao.runAtomic(
        true, conn -> upsertMechanicMetric(conn, raidSerial, characterId, scoreDelta, now));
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
    String sql =
        "SELECT raid_serial, character_id, damage_dealt, effective_heal, "
            + "mechanic_score, active_ticks, updated_at "
            + "FROM "
            + TABLE_CONTRIB
            + " WHERE raid_serial=? ORDER BY character_id ASC";
    List<ContributionRow> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(
              new ContributionRow(
                  rs.getInt(1),
                  rs.getInt(2),
                  rs.getLong(3),
                  rs.getLong(4),
                  rs.getInt(5),
                  rs.getInt(6),
                  rs.getLong(7)));
        }
      }
    }
    return List.copyOf(rows);
  }

  public static ContributionRow findContribution(
      P12WaveStateDao dao, int raidSerial, int characterId) {
    if (dao == null || raidSerial <= 0 || characterId <= 0) {
      return null;
    }
    return dao.runRead(conn -> findContribution(conn, raidSerial, characterId));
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
    if (conn == null || raidSerial <= 0 || !tableExists(conn, TABLE_CONTRIB)) {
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

  static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static ContributionRow findContribution(
      Connection conn, int raidSerial, int characterId) throws SQLException {
    if (!tableExists(conn, TABLE_CONTRIB)) {
      return null;
    }
    String sql =
        "SELECT raid_serial, character_id, damage_dealt, effective_heal, "
            + "mechanic_score, active_ticks, updated_at "
            + "FROM "
            + TABLE_CONTRIB
            + " WHERE raid_serial=? AND character_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new ContributionRow(
            rs.getInt(1),
            rs.getInt(2),
            rs.getLong(3),
            rs.getLong(4),
            rs.getInt(5),
            rs.getInt(6),
            rs.getLong(7));
      }
    }
  }

  private static List<ContributionRow> filterActiveMembers(
      Connection conn, int raidSerial, List<ContributionRow> rows) throws SQLException {
    if (rows.isEmpty() || !tableExists(conn, "raid_member")) {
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

  private static boolean upsertLongMetric(
      Connection conn, String column, int raidSerial, int characterId, long delta, long now)
      throws SQLException {
    String sql =
        "INSERT INTO "
            + TABLE_CONTRIB
            + "(raid_serial, character_id, "
            + column
            + ", active_ticks, updated_at) VALUES(?,?,?,1,?) "
            + "ON CONFLICT(raid_serial, character_id) DO UPDATE SET "
            + column
            + "=CASE WHEN "
            + column
            + " > (? - excluded."
            + column
            + ") THEN ? ELSE "
            + column
            + " + excluded."
            + column
            + " END, "
            + "active_ticks=CASE WHEN active_ticks >= ? THEN ? ELSE active_ticks + 1 END, "
            + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      ps.setLong(3, delta);
      ps.setLong(4, now);
      ps.setLong(5, Long.MAX_VALUE);
      ps.setLong(6, Long.MAX_VALUE);
      ps.setInt(7, Integer.MAX_VALUE);
      ps.setInt(8, Integer.MAX_VALUE);
      return ps.executeUpdate() > 0;
    }
  }

  private static boolean upsertMechanicMetric(
      Connection conn, int raidSerial, int characterId, int delta, long now) throws SQLException {
    String sql =
        "INSERT INTO "
            + TABLE_CONTRIB
            + "(raid_serial, character_id, mechanic_score, active_ticks, updated_at) "
            + "VALUES(?,?,?,1,?) "
            + "ON CONFLICT(raid_serial, character_id) DO UPDATE SET "
            + "mechanic_score=CASE WHEN mechanic_score > (? - excluded.mechanic_score) "
            + "THEN ? ELSE mechanic_score + excluded.mechanic_score END, "
            + "active_ticks=CASE WHEN active_ticks >= ? THEN ? ELSE active_ticks + 1 END, "
            + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      ps.setInt(3, delta);
      ps.setLong(4, now);
      ps.setInt(5, Integer.MAX_VALUE);
      ps.setInt(6, Integer.MAX_VALUE);
      ps.setInt(7, Integer.MAX_VALUE);
      ps.setInt(8, Integer.MAX_VALUE);
      return ps.executeUpdate() > 0;
    }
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
