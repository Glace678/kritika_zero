/* 【模块职责】在 SAVEPOINT 内先清理无外键关联表孤儿行，再按 row.deleteAt() 精确乐观锁硬删到期角色。
 * 【上游入口与下游输出】供 CharacterDao.purgeSingleExpiredRow 接线调用；复用外层 BEGIN IMMEDIATE 事务并输出单行与批量清理结果。
 * 【线程模型与不变量】依赖调用方事务与外键约束；严禁绑定 nowText 替代 row.deleteAt()，存在在途非邮件托管时跳过硬删，绝不吞异常。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更清理清单或乐观锁条件后运行 L055_PurgeRegressionFuzzTest 核验全量场景与 0 孤儿行。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.jfzr.economy.EscrowGuard;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Zero-conflict capsule fixing the {@code delete_at = ?} parameter-binding defect and performing
 * same-savepoint non-FK orphan cleanup before hard-deleting an expired character.
 */
public final class L055_PurgeBindingOrphanGuard {
  private static final Logger log = LoggerFactory.getLogger(L055_PurgeBindingOrphanGuard.class);
  private static final String SAVEPOINT_NAME = "sp_purge_char";

  private static final String FIND_EXPIRED_SQL =
      "SELECT ch.id, ch.account_id, ch.delete_at FROM game_character ch "
          + "JOIN account a ON a.id = ch.account_id "
          + "WHERE LOWER(a.login) = LOWER(?) AND ch.delete_at IS NOT NULL AND trim(ch.delete_at) != ''";

  private static final String SELECT_EXACT_MATCH_SQL =
      "SELECT name FROM game_character WHERE id = ? AND account_id = ? AND delete_at = ? LIMIT 1";

  private static final String DELETE_EXACT_MATCH_SQL =
      "DELETE FROM game_character WHERE id = ? AND account_id = ? AND delete_at = ?";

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

  private L055_PurgeBindingOrphanGuard() {}

  public record ExpiredCandidate(long characterId, long accountId, String deleteAt) {}

  public enum PurgeStatus {
    PURGED,
    SKIPPED_NON_MAIL_ESCROW,
    NOT_MATCHED_OR_NOT_EXPIRED,
    FAILED_ROLLED_BACK
  }

  public record SinglePurgeResult(
      PurgeStatus status,
      int deletedRows,
      int cleanedOrphanRows,
      List<String> activeNonMailEscrows,
      Map<String, Integer> cleanedByTable) {
    public SinglePurgeResult {
      Objects.requireNonNull(status, "status");
      activeNonMailEscrows =
          activeNonMailEscrows == null ? List.of() : List.copyOf(activeNonMailEscrows);
      cleanedByTable =
          cleanedByTable == null
              ? Map.of()
              : Collections.unmodifiableMap(new LinkedHashMap<>(cleanedByTable));
    }

    public boolean purged() {
      return status == PurgeStatus.PURGED && deletedRows > 0;
    }
  }

  public record BatchPurgeSummary(
      int expiredCandidates, int purgedCount, int skippedEscrowCount, int totalCleanedOrphans) {}

  private record SingleColumnSpec(String table, String column) {}

  private record DualColumnSpec(String table, String firstColumn, String secondColumn) {}

  /**
   * Finds all expired characters for {@code login} at {@code now} and purges each inside its own
   * savepoint using exact {@code row.deleteAt()} optimistic-lock binding.
   */
  public static BatchPurgeSummary purgeExpiredByLogin(
      Connection conn, Statement tx, String login, LocalDateTime now) throws SQLException {
    Objects.requireNonNull(conn, "connection");
    Objects.requireNonNull(tx, "tx");
    Objects.requireNonNull(now, "now");
    if (login == null || login.isBlank()) {
      return new BatchPurgeSummary(0, 0, 0, 0);
    }
    List<ExpiredCandidate> expired = findExpiredCandidates(conn, login, now);
    int purged = 0;
    int skipped = 0;
    int cleanedOrphans = 0;
    for (ExpiredCandidate row : expired) {
      SinglePurgeResult result =
          purgeSingleExpiredRowInSavepoint(
              conn, tx, login, row.characterId(), row.accountId(), row.deleteAt(), now);
      if (result.purged()) {
        purged += result.deletedRows();
        cleanedOrphans += result.cleanedOrphanRows();
      } else if (result.status() == PurgeStatus.SKIPPED_NON_MAIL_ESCROW) {
        skipped++;
      }
    }
    return new BatchPurgeSummary(expired.size(), purged, skipped, cleanedOrphans);
  }

  /**
   * Executes non-mail escrow guard, same-savepoint unclaimed mail return, non-FK orphan cleanup,
   * and exact {@code id = ? AND account_id = ? AND delete_at = ?} deletion bound to
   * {@code expectedDeleteAt}.
   */
  public static SinglePurgeResult purgeSingleExpiredRowInSavepoint(
      Connection conn,
      Statement tx,
      String login,
      long characterId,
      long accountId,
      String expectedDeleteAt,
      LocalDateTime now)
      throws SQLException {
    validateInputs(conn, tx, characterId, accountId, expectedDeleteAt, now);
    if (LocalDateTime.parse(expectedDeleteAt).isAfter(now)) {
      return new SinglePurgeResult(
          PurgeStatus.NOT_MATCHED_OR_NOT_EXPIRED, 0, 0, List.of(), Map.of());
    }
    List<String> nonMailEscrows = EscrowGuard.listActiveNonMailEscrowSources(conn, characterId);
    if (!nonMailEscrows.isEmpty()) {
      log.warn(
          "跳过到期角色硬删：账号='{}' characterId={} 存在在途非邮件托管={}",
          login,
          characterId,
          nonMailEscrows);
      return new SinglePurgeResult(
          PurgeStatus.SKIPPED_NON_MAIL_ESCROW, 0, 0, nonMailEscrows, Map.of());
    }
    return executeSavepointPurge(conn, tx, login, characterId, accountId, expectedDeleteAt);
  }

  /** Read-only audit of remaining non-FK orphan rows for {@code characterId}. */
  public static Map<String, Integer> auditNonFkOrphanRows(Connection conn, long characterId)
      throws SQLException {
    return L055_PurgeOrphanCleanupGuard.auditOrphanRowsForCharacter(conn, characterId);
  }

  private static SinglePurgeResult executeSavepointPurge(
      Connection conn,
      Statement tx,
      String login,
      long characterId,
      long accountId,
      String expectedDeleteAt)
      throws SQLException {
    tx.execute("SAVEPOINT " + SAVEPOINT_NAME);
    try {
      String name = findExactMatchName(conn, characterId, accountId, expectedDeleteAt);
      if (name == null) {
        tx.execute("RELEASE SAVEPOINT " + SAVEPOINT_NAME);
        return new SinglePurgeResult(
            PurgeStatus.NOT_MATCHED_OR_NOT_EXPIRED, 0, 0, List.of(), Map.of());
      }
      if (TradeModels.tableExists(conn, "track2_mail")) {
        MailService.returnUnclaimedPlayerMailForCharacter(conn, characterId);
      }
      Map<String, Integer> cleanedByTable = new LinkedHashMap<>();
      int orphans = cleanNonFkTables(conn, characterId, name, cleanedByTable);
      int removed = deleteExactRow(conn, characterId, accountId, expectedDeleteAt);
      if (removed == 0) {
        rollbackSavepointQuietly(tx, new IllegalStateException("optimistic delete returned 0"));
        return new SinglePurgeResult(
            PurgeStatus.NOT_MATCHED_OR_NOT_EXPIRED, 0, 0, List.of(), Map.of());
      }
      tx.execute("RELEASE SAVEPOINT " + SAVEPOINT_NAME);
      return new SinglePurgeResult(PurgeStatus.PURGED, removed, orphans, List.of(), cleanedByTable);
    } catch (SQLException failure) {
      rollbackSavepointQuietly(tx, failure);
      log.error(
          "到期角色孤儿清理或物理删除失败，已回滚保存点：账号='{}' characterId={}",
          login,
          characterId,
          failure);
      return new SinglePurgeResult(PurgeStatus.FAILED_ROLLED_BACK, 0, 0, List.of(), Map.of());
    }
  }

  private static List<ExpiredCandidate> findExpiredCandidates(
      Connection conn, String login, LocalDateTime now) throws SQLException {
    List<ExpiredCandidate> expired = new ArrayList<>();
    try (PreparedStatement query = conn.prepareStatement(FIND_EXPIRED_SQL)) {
      query.setString(1, login.trim().toLowerCase(Locale.ROOT));
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          String rawDeleteAt = rows.getString(3);
          if (!LocalDateTime.parse(rawDeleteAt).isAfter(now)) {
            expired.add(new ExpiredCandidate(rows.getLong(1), rows.getLong(2), rawDeleteAt));
          }
        }
      }
    }
    return expired;
  }

  private static void validateInputs(
      Connection conn,
      Statement tx,
      long characterId,
      long accountId,
      String expectedDeleteAt,
      LocalDateTime now) {
    Objects.requireNonNull(conn, "connection");
    Objects.requireNonNull(tx, "tx");
    Objects.requireNonNull(now, "now");
    if (characterId <= 0L) {
      throw new IllegalArgumentException("Invalid characterId: " + characterId);
    }
    if (accountId <= 0L) {
      throw new IllegalArgumentException("Invalid accountId: " + accountId);
    }
    if (expectedDeleteAt == null || expectedDeleteAt.isBlank()) {
      throw new IllegalArgumentException("expectedDeleteAt must not be blank");
    }
  }

  private static String findExactMatchName(
      Connection conn, long characterId, long accountId, String expectedDeleteAt)
      throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(SELECT_EXACT_MATCH_SQL)) {
      stmt.setLong(1, characterId);
      stmt.setLong(2, accountId);
      stmt.setString(3, expectedDeleteAt);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        String name = rows.getString(1);
        return name == null ? "" : name;
      }
    }
  }

  private static int deleteExactRow(
      Connection conn, long characterId, long accountId, String expectedDeleteAt)
      throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(DELETE_EXACT_MATCH_SQL)) {
      stmt.setLong(1, characterId);
      stmt.setLong(2, accountId);
      stmt.setString(3, expectedDeleteAt);
      return stmt.executeUpdate();
    }
  }

  private static int cleanNonFkTables(
      Connection conn, long characterId, String characterName, Map<String, Integer> cleanedByTable)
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
        int removed = executeUpdate(
            conn, "DELETE FROM " + spec.table() + " WHERE " + spec.column() + " = ?", characterId);
        total += recordClean(cleanedByTable, spec.table(), removed);
      }
    }
    if (TradeModels.tableExists(conn, "p12_friend_relation")) {
      total += recordClean(
          cleanedByTable, "p12_friend_relation", cleanFriendRelation(conn, characterId, characterName));
    }
    for (DualColumnSpec spec : DUAL_COLUMN_TABLES) {
      if (hasTableAndDualColumns(conn, spec)) {
        String sql = "DELETE FROM " + spec.table() + " WHERE " + spec.firstColumn()
            + " = ? OR " + spec.secondColumn() + " = ?";
        total += recordClean(cleanedByTable, spec.table(), executeUpdate(conn, sql, characterId, characterId));
      }
    }
    return total;
  }

  private static int cleanEquipmentInstanceStatus(Connection conn, long characterId)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "equipment_instance_status")) {
      return -1;
    }
    int deleted = 0;
    if (hasTableAndColumn(conn, "character_equipment", "instance_id")
        && TradeModels.columnExists(conn, "character_equipment", "character_id")) {
      deleted += executeUpdate(
          conn,
          "DELETE FROM equipment_instance_status WHERE instance_id IN "
              + "(SELECT instance_id FROM character_equipment WHERE character_id = ? AND instance_id IS NOT NULL)",
          characterId);
    }
    if (hasTableAndColumn(conn, "character_inventory", "id")
        && TradeModels.columnExists(conn, "character_inventory", "character_id")) {
      deleted += executeUpdate(
          conn,
          "DELETE FROM equipment_instance_status WHERE instance_id IN "
              + "(SELECT id FROM character_inventory WHERE character_id = ?)",
          characterId);
    }
    return deleted;
  }

  private static int cleanSoloEnhanceBlessing(Connection conn, long characterId)
      throws SQLException {
    if (!hasTableAndColumn(conn, "solo_enhance_blessing", "character_id")
        || !TradeModels.tableExists(conn, "character_inventory")) {
      return -1;
    }
    return executeUpdate(conn, "DELETE FROM solo_enhance_blessing WHERE character_id = ?", characterId);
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
      deleted += executeUpdate(conn, "DELETE FROM p12_friend_relation WHERE character_id = ?", characterId);
    }
    if (TradeModels.columnExists(conn, "p12_friend_relation", "target_character_id")) {
      deleted += executeUpdate(conn, "DELETE FROM p12_friend_relation WHERE target_character_id = ?", characterId);
    }
    if (TradeModels.columnExists(conn, "p12_friend_relation", "friend_id")) {
      deleted += executeUpdate(conn, "DELETE FROM p12_friend_relation WHERE friend_id = ?", characterId);
    }
    if (characterName != null
        && !characterName.isBlank()
        && TradeModels.columnExists(conn, "p12_friend_relation", "target_name")) {
      deleted += deleteIncomingFriendByName(conn, characterId, characterName);
    }
    return deleted;
  }

  private static int deleteIncomingFriendByName(
      Connection conn, long characterId, String characterName) throws SQLException {
    String sql =
        "DELETE FROM p12_friend_relation WHERE target_name = ? AND NOT EXISTS ("
            + "SELECT 1 FROM game_character active "
            + "WHERE active.name = ? AND active.id != ? AND active.delete_at IS NULL)";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, characterName);
      stmt.setString(2, characterName);
      stmt.setLong(3, characterId);
      return stmt.executeUpdate();
    }
  }

  private static int recordClean(Map<String, Integer> cleanedByTable, String table, int removed) {
    if (removed < 0) {
      return 0;
    }
    cleanedByTable.put(table, removed);
    return removed;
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

  private static int executeUpdate(Connection conn, String sql, long... args) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        stmt.setLong(i + 1, args[i]);
      }
      return stmt.executeUpdate();
    }
  }

  private static void rollbackSavepointQuietly(Statement tx, Throwable primary) {
    try {
      tx.execute("ROLLBACK TO SAVEPOINT " + SAVEPOINT_NAME);
      tx.execute("RELEASE SAVEPOINT " + SAVEPOINT_NAME);
    } catch (SQLException suppressed) {
      primary.addSuppressed(suppressed);
    }
  }
}
