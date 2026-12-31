/* 【模块职责】在角色硬删事务内前置拦截未领邮件/活跃托管，并显式清理无外键孤儿表及实例状态。
 * 【上游入口与下游输出】供 CharacterDao.purgeExpiredByLogin 接线调用；读写同一事务连接并输出清理统计与审计结果。
 * 【线程模型与不变量】依赖调用方 BEGIN IMMEDIATE 事务与 PRAGMA foreign_keys=true；绝不吞 SQLException，严格隔离同账号其他角色。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增无外键角色表时同步补充清理与审计清单，并运行 L055_PurgeOrphanFuzzTest。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.economy.EscrowGuard;
import org.jfzr.economy.TradeModels;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Atomic hard-delete guard for expired soft-deleted characters.
 *
 * <p>Blocks physical deletion when {@link EscrowGuard} reports unclaimed asset mail or active
 * escrow, then cleans dependent non-foreign-key tables before deleting {@code game_character}.
 */
public final class L055_PurgeOrphanCleanupGuard {
  private static final Logger log = LoggerFactory.getLogger(L055_PurgeOrphanCleanupGuard.class);

  private static final String SELECT_EXPIRED_SQL =
      "SELECT name FROM game_character WHERE id = ? AND account_id = ? "
          + "AND delete_at IS NOT NULL AND trim(delete_at) != '' AND delete_at <= ? LIMIT 1";

  private static final String DELETE_EXPIRED_SQL =
      "DELETE FROM game_character WHERE id = ? AND account_id = ? "
          + "AND delete_at IS NOT NULL AND trim(delete_at) != '' AND delete_at <= ?";

  private static final List<SingleColumnSpec> SINGLE_COLUMN_TABLES =
      List.of(
          new SingleColumnSpec("character_equipment", "character_id"),
          new SingleColumnSpec("character_inventory", "character_id"),
          new SingleColumnSpec("character_inventory_expansion", "character_id"),
          new SingleColumnSpec("character_protocol_identity", "character_id"),
          new SingleColumnSpec("character_protocol_customizing", "character_id"),
          new SingleColumnSpec("character_protocol_customizing_state", "character_id"),
          new SingleColumnSpec("character_protocol_skill", "character_id"),
          new SingleColumnSpec("character_protocol_value", "character_id"),
          new SingleColumnSpec("p12_mentor_registration", "character_id"),
          new SingleColumnSpec("p12_mentor_board", "author_id"),
          new SingleColumnSpec("p12_mentor_penalty", "character_id"),
          new SingleColumnSpec("p12_mentor_cooldown", "character_id"),
          new SingleColumnSpec("character_novice_guild", "character_id"),
          new SingleColumnSpec("guild_application", "character_id"),
          new SingleColumnSpec("guild_boss_member_progress", "character_id"));

  private static final List<DualColumnSpec> DUAL_COLUMN_TABLES =
      List.of(
          new DualColumnSpec("p12_mentor_reward_claim", "mentor_id", "apprentice_id"),
          new DualColumnSpec("p12_mentor_binding", "mentor_id", "apprentice_id"),
          new DualColumnSpec("guild_invitation", "character_id", "inviter_id"));

  private L055_PurgeOrphanCleanupGuard() {}

  public enum PurgeOutcome {
    PURGED,
    NOT_ELIGIBLE,
    BLOCKED_BY_ESCROW_OR_MAIL
  }

  public record PurgeGuardResult(
      PurgeOutcome outcome,
      int deletedCharacterRows,
      int cleanedOrphanRows,
      List<String> blockedSources,
      Map<String, Integer> cleanedByTable) {
    public PurgeGuardResult {
      Objects.requireNonNull(outcome, "outcome");
      blockedSources = blockedSources == null ? List.of() : List.copyOf(blockedSources);
      cleanedByTable = cleanedByTable == null
          ? Map.of()
          : Collections.unmodifiableMap(new LinkedHashMap<>(cleanedByTable));
    }

    public boolean purged() {
      return outcome == PurgeOutcome.PURGED;
    }

    public boolean blocked() {
      return outcome == PurgeOutcome.BLOCKED_BY_ESCROW_OR_MAIL;
    }
  }

  private record SingleColumnSpec(String table, String column) {}
  private record DualColumnSpec(String table, String firstColumn, String secondColumn) {}

  /** Executes escrow/mail pre-guard, non-FK orphan cleanup, and game_character deletion. */
  public static PurgeGuardResult purgeExpiredCharacterAtomically(
      Connection conn, long characterId, long accountId, String nowText) throws SQLException {
    validatePurgeInputs(conn, characterId, accountId, nowText);
    String characterName = findExpiredCharacterName(conn, characterId, accountId, nowText);
    if (characterName == null) {
      return new PurgeGuardResult(PurgeOutcome.NOT_ELIGIBLE, 0, 0, List.of(), Map.of());
    }
    List<String> activeEscrow = EscrowGuard.listActiveEscrowSources(conn, characterId);
    if (!activeEscrow.isEmpty()) {
      log.warn("Blocked expired character purge: characterId={} accountId={} sources={}",
          characterId, accountId, activeEscrow);
      return new PurgeGuardResult(
          PurgeOutcome.BLOCKED_BY_ESCROW_OR_MAIL, 0, 0, activeEscrow, Map.of());
    }
    Map<String, Integer> cleanedByTable = new LinkedHashMap<>();
    int totalOrphans = cleanAllNonFkTables(conn, characterId, characterName, cleanedByTable);
    int deletedMain = deleteExpiredCharacterRow(conn, characterId, accountId, nowText);
    PurgeOutcome outcome = deletedMain == 0 ? PurgeOutcome.NOT_ELIGIBLE : PurgeOutcome.PURGED;
    return new PurgeGuardResult(outcome, deletedMain, totalOrphans, List.of(), cleanedByTable);
  }

  /** Counts remaining rows for characterId across all existing tracked non-FK tables. */
  public static Map<String, Integer> auditOrphanRowsForCharacter(Connection conn, long characterId)
      throws SQLException {
    Objects.requireNonNull(conn, "connection");
    if (characterId <= 0L) {
      throw new IllegalArgumentException("Invalid character id: " + characterId);
    }
    Map<String, Integer> counts = new LinkedHashMap<>();
    if (TradeModels.tableExists(conn, "equipment_instance_status")) {
      counts.put("equipment_instance_status", countEquipmentInstanceStatusOrphans(conn, characterId));
    }
    if (hasTableAndColumn(conn, "solo_enhance_blessing", "character_id")
        && TradeModels.tableExists(conn, "character_inventory")) {
      counts.put(
          "solo_enhance_blessing",
          countSingleColumn(conn, "solo_enhance_blessing", "character_id", characterId));
    }
    for (SingleColumnSpec spec : SINGLE_COLUMN_TABLES) {
      if (hasTableAndColumn(conn, spec.table(), spec.column())) {
        counts.put(spec.table(), countSingleColumn(conn, spec.table(), spec.column(), characterId));
      }
    }
    if (TradeModels.tableExists(conn, "p12_friend_relation")) {
      counts.put("p12_friend_relation", countFriendRelationRows(conn, characterId));
    }
    if (TradeModels.tableExists(conn, "p12_mentor_milestone_log")) {
      counts.put("p12_mentor_milestone_log", countMentorMilestoneOrphans(conn, characterId));
    }
    for (DualColumnSpec spec : DUAL_COLUMN_TABLES) {
      if (hasTableAndDualColumns(conn, spec)) {
        counts.put(spec.table(), countDualColumn(conn, spec, characterId));
      }
    }
    return Collections.unmodifiableMap(counts);
  }

  private static void validatePurgeInputs(
      Connection conn, long characterId, long accountId, String nowText) {
    Objects.requireNonNull(conn, "connection");
    if (characterId <= 0L) {
      throw new IllegalArgumentException("Invalid character id: " + characterId);
    }
    if (accountId <= 0L) {
      throw new IllegalArgumentException("Invalid account id: " + accountId);
    }
    if (nowText == null || nowText.isBlank()) {
      throw new IllegalArgumentException("nowText must not be blank");
    }
  }

  private static String findExpiredCharacterName(
      Connection conn, long characterId, long accountId, String nowText) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(SELECT_EXPIRED_SQL)) {
      stmt.setLong(1, characterId);
      stmt.setLong(2, accountId);
      stmt.setString(3, nowText);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        String name = rows.getString(1);
        return name == null ? "" : name;
      }
    }
  }

  private static int deleteExpiredCharacterRow(
      Connection conn, long characterId, long accountId, String nowText) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(DELETE_EXPIRED_SQL)) {
      stmt.setLong(1, characterId);
      stmt.setLong(2, accountId);
      stmt.setString(3, nowText);
      return stmt.executeUpdate();
    }
  }

  private static int cleanAllNonFkTables(
      Connection conn,
      long characterId,
      String characterName,
      Map<String, Integer> cleanedByTable)
      throws SQLException {
    int total = 0;
    total += recordClean(cleanedByTable, "equipment_instance_status",
        cleanEquipmentInstanceStatus(conn, characterId));
    total += recordClean(cleanedByTable, "solo_enhance_blessing",
        cleanSoloEnhanceBlessing(conn, characterId));
    total += recordClean(cleanedByTable, "p12_mentor_milestone_log",
        cleanMentorMilestoneLog(conn, characterId));
    for (SingleColumnSpec spec : SINGLE_COLUMN_TABLES) {
      if (hasTableAndColumn(conn, spec.table(), spec.column())) {
        int removed = deleteBySingleColumn(conn, spec.table(), spec.column(), characterId);
        total += recordClean(cleanedByTable, spec.table(), removed);
      }
    }
    if (TradeModels.tableExists(conn, "p12_friend_relation")) {
      int removed = cleanFriendRelation(conn, characterId, characterName);
      total += recordClean(cleanedByTable, "p12_friend_relation", removed);
    }
    for (DualColumnSpec spec : DUAL_COLUMN_TABLES) {
      if (hasTableAndDualColumns(conn, spec)) {
        int removed = deleteByDualColumn(conn, spec, characterId);
        total += recordClean(cleanedByTable, spec.table(), removed);
      }
    }
    return total;
  }

  private static int recordClean(Map<String, Integer> cleanedByTable, String table, int removed) {
    if (removed < 0) {
      return 0;
    }
    cleanedByTable.put(table, removed);
    return removed;
  }

  private static int cleanEquipmentInstanceStatus(Connection conn, long characterId)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "equipment_instance_status")) {
      return -1;
    }
    int deleted = 0;
    if (hasTableAndColumn(conn, "character_equipment", "instance_id")
        && TradeModels.columnExists(conn, "character_equipment", "character_id")) {
      deleted += executeUpdate(conn,
          "DELETE FROM equipment_instance_status WHERE instance_id IN "
              + "(SELECT instance_id FROM character_equipment WHERE character_id = ? AND instance_id IS NOT NULL)",
          characterId);
    }
    if (hasTableAndColumn(conn, "character_inventory", "id")
        && TradeModels.columnExists(conn, "character_inventory", "character_id")) {
      deleted += executeUpdate(conn,
          "DELETE FROM equipment_instance_status WHERE instance_id IN "
              + "(SELECT id FROM character_inventory WHERE character_id = ?)",
          characterId);
    }
    return deleted;
  }

  private static int cleanSoloEnhanceBlessing(Connection conn, long characterId)
      throws SQLException {
    // solo_enhance_blessing declares REFERENCES character_inventory(id); skip when parent is absent.
    if (!hasTableAndColumn(conn, "solo_enhance_blessing", "character_id")
        || !TradeModels.tableExists(conn, "character_inventory")) {
      return -1;
    }
    return deleteBySingleColumn(conn, "solo_enhance_blessing", "character_id", characterId);
  }

  private static int cleanMentorMilestoneLog(Connection conn, long characterId)
      throws SQLException {
    if (!hasTableAndColumn(conn, "p12_mentor_milestone_log", "binding_id")) {
      return -1;
    }
    if (!hasTableAndColumn(conn, "p12_mentor_binding", "mentor_id")
        || !TradeModels.columnExists(conn, "p12_mentor_binding", "apprentice_id")) {
      return 0;
    }
    String sql =
        "DELETE FROM p12_mentor_milestone_log WHERE binding_id IN "
            + "(SELECT id FROM p12_mentor_binding WHERE mentor_id = ? OR apprentice_id = ?)";
    return executeUpdate(conn, sql, characterId, characterId);
  }

  private static int cleanFriendRelation(
      Connection conn, long characterId, String characterName) throws SQLException {
    int deleted = 0;
    if (TradeModels.columnExists(conn, "p12_friend_relation", "character_id")) {
      deleted += deleteBySingleColumn(conn, "p12_friend_relation", "character_id", characterId);
    }
    if (TradeModels.columnExists(conn, "p12_friend_relation", "target_character_id")) {
      deleted +=
          deleteBySingleColumn(conn, "p12_friend_relation", "target_character_id", characterId);
    }
    if (TradeModels.columnExists(conn, "p12_friend_relation", "friend_id")) {
      deleted += deleteBySingleColumn(conn, "p12_friend_relation", "friend_id", characterId);
    }
    if (characterName != null
        && !characterName.isBlank()
        && TradeModels.columnExists(conn, "p12_friend_relation", "target_name")) {
      String sql =
          "DELETE FROM p12_friend_relation WHERE target_name = ? AND NOT EXISTS ("
              + "SELECT 1 FROM game_character active "
              + "WHERE active.name = ? AND active.id != ? AND active.delete_at IS NULL)";
      try (PreparedStatement stmt = conn.prepareStatement(sql)) {
        stmt.setString(1, characterName);
        stmt.setString(2, characterName);
        stmt.setLong(3, characterId);
        deleted += stmt.executeUpdate();
      }
    }
    return deleted;
  }

  private static int countEquipmentInstanceStatusOrphans(Connection conn, long characterId)
      throws SQLException {
    boolean hasEquip =
        hasTableAndColumn(conn, "character_equipment", "instance_id")
            && TradeModels.columnExists(conn, "character_equipment", "character_id");
    boolean hasInv =
        hasTableAndColumn(conn, "character_inventory", "id")
            && TradeModels.columnExists(conn, "character_inventory", "character_id");
    if (!hasEquip && !hasInv) {
      return 0;
    }
    if (hasEquip && hasInv) {
      String sql =
          "SELECT COUNT(*) FROM equipment_instance_status s WHERE "
              + "s.instance_id IN (SELECT instance_id FROM character_equipment WHERE character_id = ? AND instance_id IS NOT NULL) "
              + "OR s.instance_id IN (SELECT id FROM character_inventory WHERE character_id = ?) "
              + "OR (NOT EXISTS (SELECT 1 FROM character_equipment e WHERE e.instance_id = s.instance_id) "
              + "AND NOT EXISTS (SELECT 1 FROM character_inventory i WHERE i.id = s.instance_id))";
      return queryCount(conn, sql, characterId, characterId);
    }
    if (hasEquip) {
      String sql =
          "SELECT COUNT(*) FROM equipment_instance_status s WHERE "
              + "s.instance_id IN (SELECT instance_id FROM character_equipment WHERE character_id = ? AND instance_id IS NOT NULL) "
              + "OR NOT EXISTS (SELECT 1 FROM character_equipment e WHERE e.instance_id = s.instance_id)";
      return queryCount(conn, sql, characterId);
    }
    String sql =
        "SELECT COUNT(*) FROM equipment_instance_status s WHERE "
            + "s.instance_id IN (SELECT id FROM character_inventory WHERE character_id = ?) "
            + "OR NOT EXISTS (SELECT 1 FROM character_inventory i WHERE i.id = s.instance_id)";
    return queryCount(conn, sql, characterId);
  }

  private static int countFriendRelationRows(Connection conn, long characterId)
      throws SQLException {
    int count = 0;
    if (TradeModels.columnExists(conn, "p12_friend_relation", "character_id")) {
      count += countSingleColumn(conn, "p12_friend_relation", "character_id", characterId);
    }
    if (TradeModels.columnExists(conn, "p12_friend_relation", "target_character_id")) {
      count += countSingleColumn(conn, "p12_friend_relation", "target_character_id", characterId);
    }
    if (TradeModels.columnExists(conn, "p12_friend_relation", "friend_id")) {
      count += countSingleColumn(conn, "p12_friend_relation", "friend_id", characterId);
    }
    return count;
  }

  private static int countMentorMilestoneOrphans(Connection conn, long characterId)
      throws SQLException {
    if (!hasTableAndColumn(conn, "p12_mentor_milestone_log", "binding_id")
        || !hasTableAndColumn(conn, "p12_mentor_binding", "mentor_id")
        || !TradeModels.columnExists(conn, "p12_mentor_binding", "apprentice_id")) {
      return 0;
    }
    String sql =
        "SELECT COUNT(*) FROM p12_mentor_milestone_log m WHERE "
            + "m.binding_id IN (SELECT id FROM p12_mentor_binding WHERE mentor_id = ? OR apprentice_id = ?) "
            + "OR NOT EXISTS (SELECT 1 FROM p12_mentor_binding b WHERE b.id = m.binding_id)";
    return queryCount(conn, sql, characterId, characterId);
  }

  private static boolean hasTableAndColumn(Connection conn, String table, String column)
      throws SQLException {
    return TradeModels.tableExists(conn, table) && TradeModels.columnExists(conn, table, column);
  }

  private static boolean hasTableAndDualColumns(Connection conn, DualColumnSpec spec)
      throws SQLException {
    return TradeModels.tableExists(conn, spec.table())
        && TradeModels.columnExists(conn, spec.table(), spec.firstColumn())
        && TradeModels.columnExists(conn, spec.table(), spec.secondColumn());
  }

  private static int deleteBySingleColumn(
      Connection conn, String table, String column, long characterId) throws SQLException {
    return executeUpdate(conn, "DELETE FROM " + table + " WHERE " + column + " = ?", characterId);
  }

  private static int deleteByDualColumn(Connection conn, DualColumnSpec spec, long characterId)
      throws SQLException {
    String sql =
        "DELETE FROM " + spec.table() + " WHERE " + spec.firstColumn() + " = ? OR " + spec.secondColumn() + " = ?";
    return executeUpdate(conn, sql, characterId, characterId);
  }

  private static int countSingleColumn(
      Connection conn, String table, String column, long characterId) throws SQLException {
    return queryCount(
        conn, "SELECT COUNT(*) FROM " + table + " WHERE " + column + " = ?", characterId);
  }

  private static int countDualColumn(Connection conn, DualColumnSpec spec, long characterId)
      throws SQLException {
    String sql =
        "SELECT COUNT(*) FROM " + spec.table() + " WHERE " + spec.firstColumn() + " = ? OR " + spec.secondColumn() + " = ?";
    return queryCount(conn, sql, characterId, characterId);
  }

  private static int executeUpdate(Connection conn, String sql, long... args) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        stmt.setLong(i + 1, args[i]);
      }
      return stmt.executeUpdate();
    }
  }

  private static int queryCount(Connection conn, String sql, long... args) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        stmt.setLong(i + 1, args[i]);
      }
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }
}
