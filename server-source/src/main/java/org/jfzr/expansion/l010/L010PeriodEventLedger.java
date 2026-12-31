/* 【模块职责】管理 l010_period_event_claim 独立账本、账号/角色维度配置与 Stock 强前置发奖事务操作。
 * 【上游入口与下游输出】L010PeriodEventRewardService 在 runAtomic 写事务内调用；只读 p12_event_reward_config，绝不魔改奖励数值。
 * 【线程模型与不变量】DDL 在事务外幂等提交；Stock 未就绪或发奖失败立即抛 BusinessRejectionException 触发整笔回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整账本主键、维度或 Stock 校验后运行 L010PeriodEventRewardTest。
 */

package org.jfzr.expansion.l010;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.expansion.l010.L010PeriodEventRewardService.ClaimScope;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.P12StockSaveBridge;

/** Package-private ledger and atomic stock reward delivery helper for L010 period events. */
final class L010PeriodEventLedger {
  static final String TABLE_CLAIM = "l010_period_event_claim";
  static final String TABLE_SCOPE = "l010_period_event_scope";
  private static final String TABLE_REWARD_CFG = "p12_event_reward_config";
  private static final String TABLE_LEGACY_CLAIM = "p12_event_period_claim";
  private static final String TABLE_CONN_TIME = "l010_connection_time_ledger";

  private static final String DDL_CLAIM =
      "CREATE TABLE IF NOT EXISTS l010_period_event_claim ("
          + "scope_key TEXT NOT NULL, "
          + "event_key TEXT NOT NULL, "
          + "reward_tier INTEGER NOT NULL DEFAULT 0 CHECK(reward_tier >= 0), "
          + "business_day_cst TEXT NOT NULL, "
          + "claimed_at INTEGER NOT NULL, "
          + "PRIMARY KEY (scope_key, event_key, reward_tier, business_day_cst))";

  private static final String DDL_SCOPE =
      "CREATE TABLE IF NOT EXISTS l010_period_event_scope ("
          + "event_key TEXT PRIMARY KEY, "
          + "claim_scope TEXT NOT NULL CHECK(claim_scope IN ('ACCOUNT', 'CHARACTER')), "
          + "updated_at INTEGER NOT NULL)";

  private static final WeakHashMap<Database, Boolean> SCHEMA_READY = new WeakHashMap<>();

  private L010PeriodEventLedger() {}

  record RewardConfig(
      String eventKey, int rewardTier, String itemId, int itemCount,
      long goldAmount, int minOnlineSeconds) {}

  record GrantSync(boolean goldUpdated, List<P12StockSaveBridge.InventorySlotSync> slots) {
    static final GrantSync NONE = new GrantSync(false, List.of());
  }

  static void ensureSchema(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(DDL_CLAIM);
      statement.execute(DDL_SCOPE);
    }
  }

  static void ensureSchema(P12WaveStateDao stateDao) {
    Objects.requireNonNull(stateDao, "stateDao");
    Database database = stateDao.database();
    synchronized (SCHEMA_READY) {
      if (Boolean.TRUE.equals(SCHEMA_READY.get(database))) {
        return;
      }
      stateDao.runAtomic(true, connection -> {
        ensureSchema(connection);
        return Boolean.TRUE;
      });
      SCHEMA_READY.put(database, Boolean.TRUE);
    }
  }

  static void upsertScope(P12WaveStateDao stateDao, String eventKey, ClaimScope scope, long now) {
    ensureSchema(stateDao);
    String sql =
        "INSERT INTO l010_period_event_scope (event_key, claim_scope, updated_at) "
            + "VALUES (?, ?, ?) ON CONFLICT(event_key) DO UPDATE SET "
            + "claim_scope = excluded.claim_scope, updated_at = excluded.updated_at";
    stateDao.runAtomic(true, connection -> {
      try (PreparedStatement statement = connection.prepareStatement(sql)) {
        statement.setString(1, eventKey);
        statement.setString(2, scope.name());
        statement.setLong(3, now);
        statement.executeUpdate();
      }
      return Boolean.TRUE;
    });
  }

  static String resolveScopeKeyInTx(
      Connection connection, String eventKey, int characterId, long explicitAccountId)
      throws SQLException {
    ClaimScope scope = selectScopeInTx(connection, eventKey);
    if (scope == ClaimScope.CHARACTER) {
      return "CHR:" + characterId;
    }
    long accountId = explicitAccountId > 0L
        ? explicitAccountId
        : lookupCharacterAccountId(connection, characterId);
    if (accountId <= 0L) {
      throw new BusinessRejectionException("Missing accountId for account-scoped event " + eventKey);
    }
    return "ACC:" + accountId;
  }

  static RewardConfig selectRewardConfigInTx(
      Connection connection, String eventKey, int rewardTier) throws SQLException {
    if (!TradeModels.tableExists(connection, TABLE_REWARD_CFG)) {
      return null;
    }
    String sql =
        "SELECT item_id, item_count, gold_amount, min_online_seconds "
            + "FROM p12_event_reward_config WHERE event_key = ? AND reward_tier = ?";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, eventKey);
      statement.setInt(2, rewardTier);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new RewardConfig(
            eventKey, rewardTier, rows.getString(1), rows.getInt(2),
            rows.getLong(3), rows.getInt(4));
      }
    }
  }

  static void verifyOnlineDurationInTx(
      Connection connection,
      L010OnTimeSessionGuard onTimeGuard,
      int characterId,
      String sessionToken,
      RewardConfig reward,
      long nowMs,
      long nowMono) throws SQLException {
    if (reward.minOnlineSeconds() <= 0) {
      return;
    }
    long onlineSeconds = readEffectiveOnlineSeconds(
        connection, onTimeGuard, characterId, reward.eventKey(), sessionToken, nowMs, nowMono);
    if (onlineSeconds < reward.minOnlineSeconds()) {
      throw new BusinessRejectionException("Online duration below threshold for " + reward.eventKey());
    }
  }

  static void verifyStockReadyInTx(Connection connection, int characterId) throws SQLException {
    if (!P12StockSaveBridge.isEnabled()) {
      throw new BusinessRejectionException("Stock save bridge is disabled");
    }
    if (!hasStockCharacter(connection, characterId)) {
      throw new BusinessRejectionException("Stock character table or row not ready");
    }
    if (!hasStockInventory(connection)) {
      throw new BusinessRejectionException("Stock inventory tables not ready");
    }
  }

  static boolean tryInsertClaimRowInTx(
      Connection connection, String scopeKey, int characterId, String eventKey, int rewardTier,
      String businessDayCst, long claimedAt) throws SQLException {
    if (hasLegacyClaimRowInTx(
        connection, scopeKey, characterId, eventKey, rewardTier, businessDayCst)) {
      return false;
    }
    String sql =
        "INSERT OR IGNORE INTO l010_period_event_claim "
            + "(scope_key, event_key, reward_tier, business_day_cst, claimed_at) "
            + "VALUES (?, ?, ?, ?, ?)";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, scopeKey);
      statement.setString(2, eventKey);
      statement.setInt(3, rewardTier);
      statement.setString(4, businessDayCst);
      statement.setLong(5, claimedAt);
      return statement.executeUpdate() == 1;
    }
  }

  static GrantSync deliverRewardInTx(
      Connection connection, int characterId, RewardConfig reward) throws SQLException {
    boolean goldUpdated = false;
    if (reward.goldAmount() > 0L) {
      creditGoldCas(connection, characterId, reward.goldAmount());
      goldUpdated = true;
    }
    List<P12StockSaveBridge.InventorySlotSync> syncedSlots = List.of();
    if (reward.itemCount() > 0 && !reward.itemId().isEmpty()) {
      syncedSlots = grantItems(connection, characterId, reward.itemId(), reward.itemCount());
    }
    return new GrantSync(goldUpdated, syncedSlots);
  }

  private static ClaimScope selectScopeInTx(Connection connection, String eventKey)
      throws SQLException {
    String sql = "SELECT claim_scope FROM l010_period_event_scope WHERE event_key = ?";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, eventKey);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return ClaimScope.CHARACTER;
        }
        return "ACCOUNT".equals(rows.getString(1)) ? ClaimScope.ACCOUNT : ClaimScope.CHARACTER;
      }
    }
  }

  private static long lookupCharacterAccountId(Connection connection, int characterId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "game_character")
        || !TradeModels.columnExists(connection, "game_character", "account_id")) {
      return -1L;
    }
    String sql = "SELECT account_id FROM game_character WHERE id = ?";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? rows.getLong(1) : -1L;
      }
    }
  }

  static long readEffectiveOnlineSeconds(
      Connection connection,
      L010OnTimeSessionGuard onTimeGuard,
      int characterId,
      String eventKey,
      String sessionToken,
      long nowMs,
      long nowMono) throws SQLException {
    L010OnTimeSessionGuard guard =
        onTimeGuard != null ? onTimeGuard : L010OnTimeSessionGuard.defaultInstance();
    long onTimeSeconds = guard.effectiveOnlineSecondsInTx(
        connection, characterId, eventKey, sessionToken, nowMs, nowMono);
    long connSeconds = readConnectionTimeDailySeconds(
        connection, characterId, L010OnTimeSessionGuard.businessDayForMillis(nowMs));
    return Math.max(onTimeSeconds, connSeconds);
  }

  private static long readConnectionTimeDailySeconds(
      Connection connection, int characterId, String businessDayCst) throws SQLException {
    if (!TradeModels.tableExists(connection, TABLE_CONN_TIME)) {
      return 0L;
    }
    String sql =
        "SELECT daily_seconds FROM l010_connection_time_ledger "
            + "WHERE character_id = ? AND business_day_cst = ?";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, businessDayCst);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return 0L;
        }
        return L010OnTimeSessionGuard.clampDailySeconds(rows.getLong(1), 0L);
      }
    }
  }

  private static boolean hasLegacyClaimRowInTx(
      Connection connection, String scopeKey, int characterId, String eventKey,
      int rewardTier, String businessDayCst) throws SQLException {
    if (!TradeModels.tableExists(connection, TABLE_LEGACY_CLAIM)) {
      return false;
    }
    if (hasLegacyCharacterClaim(connection, characterId, eventKey, rewardTier, businessDayCst)) {
      return true;
    }
    if (scopeKey == null || !scopeKey.startsWith("ACC:")) {
      return false;
    }
    long accountId = parseAccountScope(scopeKey);
    if (accountId <= 0L
        || !TradeModels.tableExists(connection, "game_character")
        || !TradeModels.columnExists(connection, "game_character", "account_id")) {
      return false;
    }
    String sql =
        "SELECT 1 FROM p12_event_period_claim c "
            + "JOIN game_character g ON g.id = c.character_id "
            + "WHERE g.account_id = ? AND c.event_key = ? AND c.reward_tier = ? "
            + "AND c.business_day_cst = ? LIMIT 1";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, accountId);
      statement.setString(2, eventKey);
      statement.setInt(3, rewardTier);
      statement.setString(4, businessDayCst);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static boolean hasLegacyCharacterClaim(
      Connection connection, int characterId, String eventKey,
      int rewardTier, String businessDayCst) throws SQLException {
    String sql =
        "SELECT 1 FROM p12_event_period_claim "
            + "WHERE character_id = ? AND event_key = ? AND reward_tier = ? "
            + "AND business_day_cst = ? LIMIT 1";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, eventKey);
      statement.setInt(3, rewardTier);
      statement.setString(4, businessDayCst);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static long parseAccountScope(String scopeKey) {
    try {
      return Long.parseLong(scopeKey.substring(4));
    } catch (NumberFormatException ignored) {
      return -1L;
    }
  }

  private static boolean hasStockCharacter(Connection connection, int characterId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "game_character")
        || !TradeModels.columnExists(connection, "game_character", "gold")) {
      return false;
    }
    String sql =
        "SELECT 1 FROM game_character WHERE id = ? "
            + "AND typeof(gold) = 'integer' AND gold BETWEEN 0 AND 2147483647";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static boolean hasStockInventory(Connection connection) throws SQLException {
    return TradeModels.tableExists(connection, "character_inventory")
        && TradeModels.tableExists(connection, "character_inventory_expansion")
        && TradeModels.tableExists(connection, "InventoryExtendLevelInfo")
        && TradeModels.tableExists(connection, "ItemInfo")
        && TradeModels.tableExists(connection, "inventory_tab_map");
  }

  private static void creditGoldCas(Connection connection, int characterId, long goldDelta)
      throws SQLException {
    long currentGold = readCharacterGold(connection, characterId);
    long nextGold;
    try {
      nextGold = Math.addExact(currentGold, goldDelta);
    } catch (ArithmeticException overflow) {
      throw new BusinessRejectionException("Wallet arithmetic overflow");
    }
    if (nextGold < 0L || nextGold > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("Wallet ceiling exceeded");
    }
    String updateSql =
        "UPDATE game_character SET gold = ?, updated_at = datetime('now') "
            + "WHERE id = ? AND gold = ?";
    try (PreparedStatement statement = connection.prepareStatement(updateSql)) {
      statement.setLong(1, nextGold);
      statement.setInt(2, characterId);
      statement.setLong(3, currentGold);
      if (statement.executeUpdate() != 1) {
        throw new BusinessRejectionException("Concurrent wallet mutation detected");
      }
    }
  }

  private static long readCharacterGold(Connection connection, int characterId)
      throws SQLException {
    String sql =
        "SELECT gold FROM game_character WHERE id = ? "
            + "AND typeof(gold) = 'integer' AND gold BETWEEN 0 AND 2147483647";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Unknown stock character: " + characterId);
        }
        return rows.getLong(1);
      }
    }
  }

  private static List<P12StockSaveBridge.InventorySlotSync> grantItems(
      Connection connection, int characterId, String itemId, int itemCount) throws SQLException {
    List<P12StockSaveBridge.InventorySlotSync> syncedSlots = new ArrayList<>();
    try {
      for (FeatureDb.InventoryChange change :
          RewardInventory.give(connection, characterId, itemId, itemCount)) {
        syncedSlots.add(new P12StockSaveBridge.InventorySlotSync(
            change.item().tab(), change.item().slot(), change.added()));
      }
      return List.copyOf(syncedSlots);
    } catch (RewardInventory.Full full) {
      throw new BusinessRejectionException("Inventory full for period event reward");
    } catch (SQLException sqlFailure) {
      throw sqlFailure;
    } catch (Exception failure) {
      throw new BusinessRejectionException("Period event item grant failed: " + failure.getMessage());
    }
  }
}
