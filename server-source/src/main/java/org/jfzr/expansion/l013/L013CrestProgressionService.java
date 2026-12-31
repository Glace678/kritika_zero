// 【模块职责】兼容适配层：不再作为独立写路径，将强化(0x2267)、成长(0xAA10)与重置(0x70E6)统一收拢至账号级 l013_crest_advancement 存储。
// 【上游入口与下游输出】线上唯一入口为 L013CrestAdvancementHandler.handleOnline；本类仅保留轻量签名并委派 L013CrestStore 落盘与同账号 p9_traits 镜像同步。
// 【线程模型与不变量】每次写操作在 BEGIN IMMEDIATE 事务内原子校验并提交，以 (account_id, crest_id) 为唯一事实来源，同账号全角色共享一致状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后复跑 L013CrestOwnershipTest、L013CrestAdvancementTest 与 L013PassiveCacheIsolationTest。
package org.jfzr.expansion.l013;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.expansion.l013.L013CrestStore.CrestState;

/**
 * Compatibility adapter over account-scoped {@link L013CrestStore} ({@code l013_crest_advancement})
 * gated by {@link L013CrestOwnershipResolver} and synchronized with {@link L013ScopedPassiveCache}.
 *
 * <p>This class is no longer an independent online write path; online routing for {@code 0x2267},
 * {@code 0xAA10}, and {@code 0x70E6} must go exclusively through {@link
 * L013CrestAdvancementHandler#handleOnline}.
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
      L013CrestStore.ensureSchema(connection);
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
    return mutateAccountCrest(
        db, OPCODE_ENHANCE_CREST, characterId, crestId, -1, materialCount, cache);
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
    return mutateAccountCrest(db, OPCODE_GROWTH_CREST, characterId, crestId, tier, amount, cache);
  }

  public static ProgressionResult resetCrestGrowth(
      Database db, long characterId, String crestId, L013ScopedPassiveCache cache)
      throws SQLException {
    Objects.requireNonNull(db, "db");
    return mutateAccountCrest(db, OPCODE_GROWTH_RESET_CREST, characterId, crestId, -1, 0, cache);
  }

  private static ProgressionResult mutateAccountCrest(
      Database db,
      int opcode,
      long characterId,
      String crestId,
      int tier,
      int amount,
      L013ScopedPassiveCache cache)
      throws SQLException {
    long accountId;
    int delta;
    int newLevel;
    String normalizedCrest;
    try (Connection connection = db.open()) {
      beginImmediate(connection);
      try {
        L013CrestStore.ensureSchema(connection);
        L013CrestOwnershipResolver.OwnershipDecision decision =
            L013CrestOwnershipResolver.requireUnlocked(connection, characterId, crestId);
        accountId = decision.accountId();
        normalizedCrest = decision.crestId();
        int[] outcome =
            accountId > 0
                ? applyViaAccountStore(connection, accountId, characterId, normalizedCrest, opcode, tier, amount)
                : applyLegacyTraitOnly(connection, characterId, normalizedCrest, opcode, amount);
        delta = outcome[0];
        newLevel = outcome[1];
        commit(connection);
      } catch (SQLException | RuntimeException failure) {
        rollbackQuietly(connection, failure);
        throw failure;
      }
    }
    notifyCharacterCache(cache, accountId, characterId);
    return new ProgressionResult(opcode, accountId, characterId, normalizedCrest, delta, newLevel);
  }

  private static int[] applyViaAccountStore(
      Connection connection,
      long accountId,
      long characterId,
      String crestId,
      int opcode,
      int tier,
      int amount)
      throws SQLException {
    CrestState before = L013CrestStore.loadState(connection, accountId, crestId, 1);
    long nowSec = Instant.now().getEpochSecond();
    if (opcode == OPCODE_ENHANCE_CREST) {
      int nextEnhance = Math.addExact(before.enhanceLevel(), amount);
      CrestState after =
          new CrestState(
              accountId, crestId, before.starTier(), nextEnhance, L013CrestStore.copySlots(before.slotGrowths()));
      L013CrestStore.saveState(connection, characterId, after, nowSec);
      return new int[] {amount, nextEnhance};
    }
    if (opcode == OPCODE_GROWTH_CREST) {
      int[] nextSlots = L013CrestStore.copySlots(before.slotGrowths());
      nextSlots[tier] = Math.addExact(nextSlots[tier], amount);
      CrestState after =
          new CrestState(accountId, crestId, before.starTier(), before.enhanceLevel(), nextSlots);
      L013CrestStore.saveState(connection, characterId, after, nowSec);
      return new int[] {amount, after.totalGrowth()};
    }
    int resetFlag = before.totalGrowth() > 0 ? 1 : 0;
    CrestState after =
        new CrestState(
            accountId, crestId, before.starTier(), before.enhanceLevel(), new int[L013CrestCurveTable.SLOT_COUNT]);
    L013CrestStore.saveState(connection, characterId, after, nowSec);
    return new int[] {resetFlag, 0};
  }

  private static int[] applyLegacyTraitOnly(
      Connection connection, long characterId, String crestId, int opcode, int amount)
      throws SQLException {
    if (opcode == OPCODE_GROWTH_RESET_CREST) {
      int deleted = deleteTrait(connection, characterId, "growth:" + crestId);
      return new int[] {deleted, 0};
    }
    String key = (opcode == OPCODE_ENHANCE_CREST ? "enhance:" : "growth:") + crestId;
    upsertTrait(connection, characterId, key, amount);
    return new int[] {amount, readTrait(connection, characterId, key)};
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
