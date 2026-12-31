// 【模块职责】基于账号共享解锁权威校验，执行角色独享纹章强化(0x2267)、成长(0xAA10)与重置(0x70E6)。
// 【上游入口与下游输出】由次日接线入口及测试调用，读 p4_account_collection，写目标角色 p9_traits 并刷新角色层版本戳。
// 【线程模型与不变量】每次写操作在 BEGIN IMMEDIATE 事务内原子校验并提交；仅影响当前角色进阶，不污染同账号其他角色。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改进阶边界后复跑 L013CrestOwnershipTest 与 L013PassiveCacheIsolationTest。
package org.jfzr.expansion.l013;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Objects;
import org.jfzr.data.Database;

/**
 * Character-scoped crest progression executor gated by {@link L013CrestOwnershipResolver} and
 * synchronized with {@link L013ScopedPassiveCache}.
 */
public final class L013CrestProgressionService {
  public static final int OPCODE_ENHANCE_CREST = 0x2267;
  public static final int OPCODE_GROWTH_CREST = 0xAA10;
  public static final int OPCODE_GROWTH_RESET_CREST = 0x70E6;

  private static final String ENSURE_TRAITS_SQL =
      "CREATE TABLE IF NOT EXISTS p9_traits("
          + "owner INTEGER,k TEXT,v INTEGER NOT NULL CHECK(v>=0),PRIMARY KEY(owner,k))";
  private static final String UPSERT_TRAIT_SQL =
      "INSERT INTO p9_traits(owner,k,v) VALUES(?,?,?) "
          + "ON CONFLICT(owner,k) DO UPDATE SET v=v+excluded.v";
  private static final String READ_TRAIT_SQL =
      "SELECT coalesce(sum(v),0) FROM p9_traits WHERE owner=? AND k=?";
  private static final String DELETE_TRAIT_SQL =
      "DELETE FROM p9_traits WHERE owner=? AND k=?";

  public record ProgressionResult(
      int opcode, long accountId, long characterId, String crestId, int delta, int newLevel) {}

  private L013CrestProgressionService() {}

  public static void ensureSchema(Database db) throws SQLException {
    Objects.requireNonNull(db, "db");
    try (Connection connection = db.open();
        Statement statement = connection.createStatement()) {
      statement.execute(ENSURE_TRAITS_SQL);
    }
  }

  public static ProgressionResult enhanceCrest(
      Database db,
      long characterId,
      String crestId,
      int materialCount,
      L013ScopedPassiveCache cache)
      throws SQLException {
    Objects.requireNonNull(db, "db");
    if (materialCount <= 0) {
      throw new IllegalArgumentException("Enhancement materialCount must be positive");
    }
    return mutateTrait(
        db, OPCODE_ENHANCE_CREST, characterId, crestId, "enhance:", materialCount, cache);
  }

  public static ProgressionResult growCrest(
      Database db,
      long characterId,
      String crestId,
      int tier,
      int amount,
      L013ScopedPassiveCache cache)
      throws SQLException {
    Objects.requireNonNull(db, "db");
    if (tier < 0 || tier > 3 || amount <= 0 || amount > 10) {
      throw new IllegalArgumentException(
          "Invalid growth parameters: tier=" + tier + ", amount=" + amount);
    }
    return mutateTrait(db, OPCODE_GROWTH_CREST, characterId, crestId, "growth:", amount, cache);
  }

  public static ProgressionResult resetCrestGrowth(
      Database db, long characterId, String crestId, L013ScopedPassiveCache cache)
      throws SQLException {
    Objects.requireNonNull(db, "db");
    long accountId;
    int deleted;
    try (Connection connection = db.open()) {
      beginImmediate(connection);
      try {
        L013CrestOwnershipResolver.OwnershipDecision decision =
            L013CrestOwnershipResolver.requireUnlocked(connection, characterId, crestId);
        accountId = decision.accountId();
        deleted = deleteTrait(connection, characterId, "growth:" + decision.crestId());
        commit(connection);
      } catch (SQLException | RuntimeException failure) {
        rollbackQuietly(connection, failure);
        throw failure;
      }
    }
    notifyCharacterCache(cache, accountId, characterId);
    return new ProgressionResult(
        OPCODE_GROWTH_RESET_CREST, accountId, characterId, crestId.strip(), deleted, 0);
  }

  private static ProgressionResult mutateTrait(
      Database db,
      int opcode,
      long characterId,
      String crestId,
      String keyPrefix,
      int delta,
      L013ScopedPassiveCache cache)
      throws SQLException {
    long accountId;
    int newLevel;
    String normalizedCrest;
    try (Connection connection = db.open()) {
      beginImmediate(connection);
      try {
        L013CrestOwnershipResolver.OwnershipDecision decision =
            L013CrestOwnershipResolver.requireUnlocked(connection, characterId, crestId);
        accountId = decision.accountId();
        normalizedCrest = decision.crestId();
        String traitKey = keyPrefix + normalizedCrest;
        upsertTrait(connection, characterId, traitKey, delta);
        newLevel = readTrait(connection, characterId, traitKey);
        commit(connection);
      } catch (SQLException | RuntimeException failure) {
        rollbackQuietly(connection, failure);
        throw failure;
      }
    }
    notifyCharacterCache(cache, accountId, characterId);
    return new ProgressionResult(opcode, accountId, characterId, normalizedCrest, delta, newLevel);
  }

  private static void notifyCharacterCache(
      L013ScopedPassiveCache cache, long accountId, long characterId) {
    if (cache != null) {
      cache.onCharacterCrestChanged(accountId, characterId);
    }
  }

  private static void upsertTrait(
      Connection connection, long characterId, String key, int delta) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(UPSERT_TRAIT_SQL)) {
      ps.setLong(1, characterId);
      ps.setString(2, key);
      ps.setInt(3, delta);
      ps.executeUpdate();
    }
  }

  private static int readTrait(Connection connection, long characterId, String key)
      throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(READ_TRAIT_SQL)) {
      ps.setLong(1, characterId);
      ps.setString(2, key);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int deleteTrait(Connection connection, long characterId, String key)
      throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(DELETE_TRAIT_SQL)) {
      ps.setLong(1, characterId);
      ps.setString(2, key);
      return ps.executeUpdate();
    }
  }

  private static void beginImmediate(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute("BEGIN IMMEDIATE");
    }
  }

  private static void commit(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute("COMMIT");
    }
  }

  private static void rollbackQuietly(Connection connection, Throwable primary) {
    try (Statement statement = connection.createStatement()) {
      statement.execute("ROLLBACK");
    } catch (SQLException rollbackError) {
      primary.addSuppressed(rollbackError);
    }
  }
}
