/* 【模块职责】在创角后置步骤或回包构造失败时，以单一 SQLite 事务按角色 ID 原子补偿清理半成品记录。
 * 【上游入口与下游输出】供 CharacterLifecycle.createAtFreeSlot 接线调用；通过 Database 公开连接接口核验性别与清理关联表。
 * 【线程模型与不变量】无共享可变状态；严格按 characterId 精准删除，绝不按账号宽删，也不吞掉真实清理异常。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 python server-source/build.py 与 L055_CreateAtomicityFuzzTest。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import org.jfzr.data.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L055_CreateAtomicityGuard {
  private static final Logger log = LoggerFactory.getLogger(L055_CreateAtomicityGuard.class);

  private static final List<String> CHILD_TABLES =
      List.of(
          "character_protocol_customizing",
          "character_protocol_customizing_state",
          "character_protocol_identity",
          "character_protocol_skill",
          "character_protocol_value",
          "character_equipment",
          "character_inventory",
          "character_quick_slot_state",
          "character_item_quick_slot",
          "character_skill_growth_event",
          "character_skill");

  private L055_CreateAtomicityGuard() {}

  public static void rollbackPartialCharacter(Database db, long characterId) {
    Objects.requireNonNull(db, "db");
    if (characterId <= 0L) {
      throw new IllegalArgumentException("characterId must be positive: " + characterId);
    }
    try (Connection connection = db.open()) {
      connection.setAutoCommit(false);
      executeCompensationDelete(connection, characterId);
    } catch (SQLException | RuntimeException failure) {
      log.error("[L055] 创角补偿清理失败 characterId={}: {}", characterId, failure.toString(), failure);
      throw new IllegalStateException(
          "Rollback partial character failed: " + characterId, failure);
    }
  }

  public static boolean verifyGenderPersisted(Database db, long characterId, int expectedGender) {
    Objects.requireNonNull(db, "db");
    if (characterId <= 0L || (expectedGender != 1 && expectedGender != 2)) {
      return false;
    }
    String sql = "SELECT gender FROM game_character WHERE id = ?";
    try (Connection connection = db.open();
        PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() && rows.getInt(1) == expectedGender;
      }
    } catch (SQLException failure) {
      log.error("[L055] 核验角色性别落库失败 characterId={}: {}", characterId, failure.toString(), failure);
      throw new IllegalStateException(
          "Verify persisted gender failed: " + characterId, failure);
    }
  }

  public static byte[] guardCreationSteps(
      Database db,
      long characterId,
      int expectedGender,
      Runnable initSteps,
      Supplier<byte[]> replySupplier) {
    Objects.requireNonNull(db, "db");
    Objects.requireNonNull(initSteps, "initSteps");
    Objects.requireNonNull(replySupplier, "replySupplier");
    try {
      initSteps.run();
      if (!verifyGenderPersisted(db, characterId, expectedGender)) {
        log.warn(
            "[L055] 创角性别落库核验未通过（expected={}），触发补偿回滚 characterId={}",
            expectedGender,
            characterId);
        rollbackPartialCharacter(db, characterId);
        return null;
      }
      byte[] reply = replySupplier.get();
      if (reply == null) {
        log.warn("[L055] 创角成功应答包构造返回 null，触发补偿回滚 characterId={}", characterId);
        rollbackPartialCharacter(db, characterId);
        return null;
      }
      return reply;
    } catch (RuntimeException failure) {
      log.warn("[L055] 创角步骤异常，触发补偿回滚 characterId={}: {}", characterId, failure.toString());
      rollbackAfterFailure(db, characterId, failure);
      return null;
    }
  }

  private static void executeCompensationDelete(Connection connection, long characterId)
      throws SQLException {
    try {
      Set<String> presentTables = loadExistingTables(connection);
      for (String table : CHILD_TABLES) {
        if (presentTables.contains(table)) {
          deleteByCharacterId(connection, table, characterId);
        }
      }
      deletePrimaryCharacter(connection, characterId);
      connection.commit();
    } catch (SQLException | RuntimeException failure) {
      rollbackQuietly(connection, failure);
      throw failure;
    }
  }

  private static Set<String> loadExistingTables(Connection connection) throws SQLException {
    Set<String> tables = new HashSet<>();
    String sql = "SELECT lower(name) FROM sqlite_master WHERE type = 'table'";
    try (PreparedStatement query = connection.prepareStatement(sql);
        ResultSet rows = query.executeQuery()) {
      while (rows.next()) {
        tables.add(rows.getString(1));
      }
    }
    return tables;
  }

  private static void deleteByCharacterId(Connection connection, String table, long characterId)
      throws SQLException {
    String sql = "DELETE FROM " + table + " WHERE character_id = ?";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, characterId);
      statement.executeUpdate();
    }
  }

  private static void deletePrimaryCharacter(Connection connection, long characterId)
      throws SQLException {
    String sql = "DELETE FROM game_character WHERE id = ?";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, characterId);
      statement.executeUpdate();
    }
  }

  private static void rollbackQuietly(Connection connection, Throwable primary) {
    try {
      connection.rollback();
    } catch (SQLException rollbackFailure) {
      primary.addSuppressed(rollbackFailure);
    }
  }

  private static void rollbackAfterFailure(
      Database db, long characterId, RuntimeException primaryFailure) {
    try {
      rollbackPartialCharacter(db, characterId);
    } catch (RuntimeException rollbackFailure) {
      rollbackFailure.addSuppressed(primaryFailure);
      throw rollbackFailure;
    }
  }
}
