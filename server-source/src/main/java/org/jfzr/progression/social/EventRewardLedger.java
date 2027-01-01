/* 【模块职责】在活动事务内写入抽奖与礼物发奖台账，并在库存表就绪时调用 RewardInventory 发放真实道具。
 * 【上游入口与下游输出】供 EventRequests.recordEvent 在 runAtomic(true) 事务内调用，维护 p12_event_reward_ledger。
 * 【线程模型与不变量】不自行提交事务；发奖失败抛出 BusinessRejectionException 以连同计数一并回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动奖励项或降级条件后运行 ZenithSocialRegression 与 P12SessionPrefsAndMiscEventRegression。
 */

package org.jfzr.progression.social;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.DailyGrants;

/** Transactional ledger and real inventory reward grantor for 0x6008 and 0x1E9B. */
public final class EventRewardLedger {
  public static final String DEFAULT_REWARD_ITEM = "Event_Bind_EnhanceStone";
  public static final String STATUS_GRANTED = "GRANTED";
  public static final String STATUS_LEDGER_ONLY = "LEDGER_ONLY";

  private static final String TABLE_LEDGER = "p12_event_reward_ledger";
  private static final String COL_IDEMPOTENCY_KEY = "idempotency_key";

  private static final String CREATE_LEDGER_SQL =
      "CREATE TABLE IF NOT EXISTS p12_event_reward_ledger ("
          + "ledger_id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + "character_id INTEGER NOT NULL,"
          + "opcode INTEGER NOT NULL,"
          + "event_key TEXT NOT NULL,"
          + "recipient_oid INTEGER NOT NULL DEFAULT 0,"
          + "claim_count INTEGER NOT NULL,"
          + "reward_item_id TEXT NOT NULL DEFAULT '',"
          + "reward_qty INTEGER NOT NULL DEFAULT 0,"
          + "grant_status TEXT NOT NULL,"
          + "created_at INTEGER NOT NULL,"
          + "idempotency_key TEXT)";

  private static final String ALTER_ADD_IDEMPOTENCY_SQL =
      "ALTER TABLE p12_event_reward_ledger ADD COLUMN idempotency_key TEXT";

  private static final String CREATE_IDEMPOTENCY_INDEX_SQL =
      "CREATE UNIQUE INDEX IF NOT EXISTS uq_p12_event_reward_ledger_idempotency "
          + "ON p12_event_reward_ledger(character_id, opcode, event_key, idempotency_key)";

  private static final String INSERT_LEDGER_SQL =
      "INSERT OR IGNORE INTO p12_event_reward_ledger "
          + "(character_id, opcode, event_key, recipient_oid, claim_count, "
          + "reward_item_id, reward_qty, grant_status, created_at, idempotency_key) "
          + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

  private EventRewardLedger() {}

  /**
   * Ensures the reward ledger table exists, upgrades legacy tables by adding {@code idempotency_key}
   * if missing, and creates the unique idempotency index.
   */
  public static void ensureSchema(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(CREATE_LEDGER_SQL);
      if (!hasColumn(connection, TABLE_LEDGER, COL_IDEMPOTENCY_KEY)) {
        statement.execute(ALTER_ADD_IDEMPOTENCY_SQL);
      }
      statement.execute(CREATE_IDEMPOTENCY_INDEX_SQL);
    }
  }

  /**
   * Records a reward ledger entry inside the caller's active SQLite transaction using the pure
   * business-day default idempotency key ({@code DailyGrants.businessDay().toString()}) and grants
   * real inventory items. Guarantees at most one grant per {@code (characterId, opcode, eventKey)}
   * per business day regardless of {@code recipientOid} or {@code count}; callers needing multiple
   * legitimate grants on the same day must use the 8-argument overload with an explicit
   * server-generated idempotency key. Fails closed if the target or inventory schema is
   * unavailable.
   */
  public static void recordAndGrant(
      Connection connection,
      int characterId,
      int opcode,
      String eventKey,
      long recipientOid,
      int count,
      long nowMillis)
      throws SQLException {
    String defaultKey = DailyGrants.businessDay().toString();
    recordAndGrant(
        connection, characterId, opcode, eventKey, defaultKey, recipientOid, count, nowMillis);
  }

  /**
   * Atomically claims the idempotency slot in {@code p12_event_reward_ledger} and grants real
   * inventory items inside the caller's active SQLite transaction. Throws {@link
   * BusinessRejectionException} on duplicate idempotency key, invalid/deleted/banned target, or
   * unavailable inventory so the entire enclosing transaction rolls back.
   */
  public static void recordAndGrant(
      Connection connection,
      int characterId,
      int opcode,
      String eventKey,
      String idempotencyKey,
      long recipientOid,
      int count,
      long nowMillis)
      throws SQLException {
    validateGrantArgs(characterId, eventKey, idempotencyKey, count);
    ensureSchema(connection);
    long targetOwner = recipientOid > 0L ? recipientOid : characterId;
    if (!canGrantInventory(connection, targetOwner, DEFAULT_REWARD_ITEM)) {
      throw new BusinessRejectionException("event reward target or inventory unavailable");
    }
    int claimed =
        insertLedgerRow(
            connection,
            characterId,
            opcode,
            eventKey,
            recipientOid,
            count,
            DEFAULT_REWARD_ITEM,
            count,
            STATUS_GRANTED,
            nowMillis,
            idempotencyKey);
    if (claimed != 1) {
      throw new BusinessRejectionException("duplicate event reward claim");
    }
    grantInventoryItem(connection, targetOwner, DEFAULT_REWARD_ITEM, count);
  }

  private static void validateGrantArgs(
      int characterId, String eventKey, String idempotencyKey, int count) {
    if (characterId <= 0 || count <= 0) {
      throw new BusinessRejectionException("invalid event reward arguments");
    }
    if (eventKey == null || eventKey.isBlank()) {
      throw new BusinessRejectionException("missing event key");
    }
    if (idempotencyKey == null || idempotencyKey.isBlank()) {
      throw new BusinessRejectionException("missing idempotency key");
    }
  }

  private static boolean hasColumn(Connection connection, String table, String column)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement("PRAGMA table_info(" + table + ")");
        ResultSet rows = statement.executeQuery()) {
      while (rows.next()) {
        if (column.equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  private static boolean canGrantInventory(Connection connection, long ownerId, String itemId)
      throws SQLException {
    if (ownerId <= 0L || !hasFullInventorySchema(connection)) {
      return false;
    }
    return characterExists(connection, ownerId) && itemUsable(connection, itemId);
  }

  private static boolean hasFullInventorySchema(Connection connection) throws SQLException {
    return TradeModels.tableExists(connection, "account")
        && TradeModels.tableExists(connection, "game_character")
        && TradeModels.tableExists(connection, "character_inventory")
        && TradeModels.tableExists(connection, "ItemInfo")
        && TradeModels.tableExists(connection, "inventory_tab_map")
        && TradeModels.tableExists(connection, "InventoryExtendLevelInfo")
        && TradeModels.tableExists(connection, "character_inventory_expansion");
  }

  private static boolean characterExists(Connection connection, long ownerId) throws SQLException {
    String sql =
        "SELECT 1 FROM game_character ch "
            + "JOIN account a ON a.id = ch.account_id "
            + "WHERE ch.id = ? AND ch.delete_at IS NULL AND a.banned = 0 LIMIT 1";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, ownerId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static boolean itemUsable(Connection connection, String itemId) throws SQLException {
    String sql =
        "SELECT 1 FROM ItemInfo i JOIN inventory_tab_map m "
            + "ON m.code = i.InventoryTab AND m.code <> 'PENDING' "
            + "WHERE i.Id = ? LIMIT 1";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, itemId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static void grantInventoryItem(
      Connection connection, long ownerId, String itemId, int quantity) throws SQLException {
    try {
      RewardInventory.give(connection, ownerId, itemId, quantity);
    } catch (RewardInventory.Full | IllegalArgumentException rejected) {
      throw new BusinessRejectionException("event reward inventory rejected: " + rejected.getMessage());
    } catch (SQLException sqlFailure) {
      throw sqlFailure;
    } catch (Exception unexpected) {
      throw new IllegalStateException("event reward inventory grant failed", unexpected);
    }
  }

  private static int insertLedgerRow(
      Connection connection,
      int characterId,
      int opcode,
      String eventKey,
      long recipientOid,
      int claimCount,
      String rewardItemId,
      int rewardQty,
      String grantStatus,
      long createdAt,
      String idempotencyKey)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(INSERT_LEDGER_SQL)) {
      statement.setInt(1, characterId);
      statement.setInt(2, opcode);
      statement.setString(3, eventKey);
      statement.setLong(4, recipientOid);
      statement.setInt(5, claimCount);
      statement.setString(6, rewardItemId);
      statement.setInt(7, rewardQty);
      statement.setString(8, grantStatus);
      statement.setLong(9, createdAt);
      statement.setString(10, idempotencyKey);
      return statement.executeUpdate();
    }
  }
}
