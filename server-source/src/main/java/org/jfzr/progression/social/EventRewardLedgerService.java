/* 【模块职责】为 0x6008 幸运抽奖与 0x1E9B 活动礼物提供同事务计数、发奖台账与真实背包发放。
 * 【上游入口与下游输出】供 EventRequests 调用；写入 p12_event_progress、p12_event_reward_ledger 及 RewardInventory。
 * 【线程模型与不变量】台账建表在业务 runAtomic 外独立幂等提交；任一步骤失败整笔回滚，确保计数与库存一致。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动发奖或降级条件后运行 P12SessionPrefsAndMiscEventRegression、ZenithSocialRegression 与 P12AllWavesRegression。
 */

package org.jfzr.progression.social;

import static org.jfzr.social.community.SocialBody.require;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;

/**
 * Atomic event progress, anti-duplicate reward ledger, and real inventory reward grantor for
 * 0x6008 (ChooseLuckyDraw) and 0x1E9B (RequestSetRewardEventPresentReady).
 */
public final class EventRewardLedgerService {
  public static final String DEFAULT_REWARD_ITEM_ID = "Event_Bind_EnhanceStone";
  public static final String STATUS_GRANTED = "GRANTED";
  public static final String STATUS_LEDGER_ONLY = "LEDGER_ONLY";

  private static final String LEDGER_SCHEMA_SQL =
      "CREATE TABLE IF NOT EXISTS p12_event_reward_ledger ("
          + "ledger_id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + "character_id INTEGER NOT NULL,"
          + "opcode INTEGER NOT NULL,"
          + "event_key TEXT NOT NULL,"
          + "target_oid INTEGER NOT NULL DEFAULT 0,"
          + "grant_count INTEGER NOT NULL CHECK(grant_count > 0),"
          + "progress_after INTEGER NOT NULL,"
          + "reward_item_id TEXT NOT NULL DEFAULT '',"
          + "reward_quantity INTEGER NOT NULL DEFAULT 0,"
          + "grant_status TEXT NOT NULL,"
          + "created_at INTEGER NOT NULL,"
          + "UNIQUE(character_id, opcode, event_key, progress_after))";

  private static final String INCREMENT_PROGRESS_SQL =
      "INSERT INTO p12_event_progress(character_id,event_key,progress_value,updated_at) "
          + "VALUES(?,?,?,?) "
          + "ON CONFLICT(character_id,event_key) DO UPDATE SET "
          + "progress_value=progress_value+excluded.progress_value,updated_at=excluded.updated_at "
          + "WHERE typeof(progress_value)='integer' "
          + "AND progress_value BETWEEN 0 AND 2147483647-excluded.progress_value";

  private static final String INSERT_LEDGER_SQL =
      "INSERT INTO p12_event_reward_ledger"
          + "(character_id,opcode,event_key,target_oid,grant_count,progress_after,"
          + "reward_item_id,reward_quantity,grant_status,created_at) "
          + "VALUES(?,?,?,?,?,?,?,?,?,?)";

  private static final WeakHashMap<Database, SchemaGate> SCHEMA_GATES = new WeakHashMap<>();

  public record RewardReceipt(
      int progressAfter, String rewardItemId, int rewardQuantity, String grantStatus) {}

  private EventRewardLedgerService() {}

  private static final class SchemaGate {
    private volatile boolean committed;

    void ensure(P12WaveStateDao dao) {
      if (!committed) {
        initOnce(dao);
      }
    }

    private synchronized void initOnce(P12WaveStateDao dao) {
      if (committed) {
        return;
      }
      dao.runAtomic(true, connection -> {
        try (Statement statement = connection.createStatement()) {
          statement.execute(LEDGER_SCHEMA_SQL);
        }
        return true;
      });
      committed = true;
    }
  }

  private static synchronized SchemaGate gateFor(Database database) {
    return SCHEMA_GATES.computeIfAbsent(database, ignored -> new SchemaGate());
  }

  /** Idempotently initializes p12_event_reward_ledger outside the business transaction. */
  public static void ensureSchema(P12WaveStateDao dao) {
    if (dao == null || dao.database() == null) {
      return;
    }
    gateFor(dao.database()).ensure(dao);
  }

  /**
   * Atomically increments p12_event_progress, grants real inventory items when stock tables exist,
   * and writes a unique reward ledger row. Rolls back all mutations on overflow or grant failure.
   */
  public static RewardReceipt recordAndGrant(
      P12WaveStateDao dao,
      int characterId,
      int opcode,
      String eventKey,
      long targetOid,
      int count) {
    ensureSchema(dao);
    long now = System.currentTimeMillis();
    return dao.runAtomic(true, connection -> {
      int progressAfter = incrementProgress(connection, characterId, eventKey, count, now);
      boolean canGrant = canGrantStockInventory(connection, characterId, DEFAULT_REWARD_ITEM_ID);
      String itemId = "";
      int quantity = 0;
      String status = STATUS_LEDGER_ONLY;
      if (canGrant) {
        grantInventoryReward(connection, characterId, DEFAULT_REWARD_ITEM_ID, count);
        itemId = DEFAULT_REWARD_ITEM_ID;
        quantity = count;
        status = STATUS_GRANTED;
      }
      insertLedgerRow(
          connection, characterId, opcode, eventKey, targetOid, count, progressAfter,
          itemId, quantity, status, now);
      return new RewardReceipt(progressAfter, itemId, quantity, status);
    });
  }

  /** Counts persisted ledger rows for a character and opcode (read-only). */
  public static int countLedgerRows(P12WaveStateDao dao, int characterId, int opcode) {
    if (dao == null || dao.database() == null) {
      return 0;
    }
    try (Connection connection = dao.database().open()) {
      if (!TradeModels.tableExists(connection, "p12_event_reward_ledger")) {
        return 0;
      }
      String sql =
          "SELECT COUNT(*) FROM p12_event_reward_ledger WHERE character_id=? AND opcode=?";
      try (PreparedStatement statement = connection.prepareStatement(sql)) {
        statement.setInt(1, characterId);
        statement.setInt(2, opcode);
        try (ResultSet rows = statement.executeQuery()) {
          return rows.next() ? rows.getInt(1) : 0;
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read event reward ledger count", failure);
    }
  }

  private static int incrementProgress(
      Connection connection, int characterId, String eventKey, int count, long now)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(INCREMENT_PROGRESS_SQL)) {
      statement.setInt(1, characterId);
      statement.setString(2, eventKey);
      statement.setInt(3, count);
      statement.setLong(4, now);
      require(statement.executeUpdate() == 1, "activity counter overflow");
    }
    String select =
        "SELECT progress_value FROM p12_event_progress WHERE character_id=? AND event_key=?";
    try (PreparedStatement statement = connection.prepareStatement(select)) {
      statement.setInt(1, characterId);
      statement.setString(2, eventKey);
      try (ResultSet rows = statement.executeQuery()) {
        require(rows.next(), "missing event progress row");
        return rows.getInt(1);
      }
    }
  }

  private static boolean canGrantStockInventory(
      Connection connection, int characterId, String itemId) throws SQLException {
    if (!hasStockInventoryTables(connection)) {
      return false;
    }
    if (!characterExists(connection, characterId)) {
      return false;
    }
    return itemUsable(connection, itemId);
  }

  private static boolean hasStockInventoryTables(Connection connection) throws SQLException {
    return TradeModels.tableExists(connection, "game_character")
        && TradeModels.tableExists(connection, "character_inventory")
        && TradeModels.tableExists(connection, "character_inventory_expansion")
        && TradeModels.tableExists(connection, "ItemInfo")
        && TradeModels.tableExists(connection, "inventory_tab_map");
  }

  private static boolean characterExists(Connection connection, int characterId)
      throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement("SELECT 1 FROM game_character WHERE id=?")) {
      statement.setInt(1, characterId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static boolean itemUsable(Connection connection, String itemId) throws SQLException {
    String sql =
        "SELECT 1 FROM ItemInfo i JOIN inventory_tab_map m "
            + "ON m.code=i.InventoryTab AND m.code<>'PENDING' WHERE i.Id=? LIMIT 1";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, itemId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static void grantInventoryReward(
      Connection connection, int characterId, String itemId, int count) throws SQLException {
    try {
      RewardInventory.give(connection, characterId, itemId, count);
    } catch (RewardInventory.Full full) {
      throw new BusinessRejectionException("inventory full during event reward grant");
    } catch (SQLException sqlFailure) {
      throw sqlFailure;
    } catch (Exception failure) {
      throw new BusinessRejectionException("event reward grant failed: " + failure.getMessage());
    }
  }

  private static void insertLedgerRow(
      Connection connection,
      int characterId,
      int opcode,
      String eventKey,
      long targetOid,
      int count,
      int progressAfter,
      String itemId,
      int quantity,
      String status,
      long now)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(INSERT_LEDGER_SQL)) {
      statement.setInt(1, characterId);
      statement.setInt(2, opcode);
      statement.setString(3, eventKey);
      statement.setLong(4, targetOid);
      statement.setInt(5, count);
      statement.setInt(6, progressAfter);
      statement.setString(7, itemId);
      statement.setInt(8, quantity);
      statement.setString(9, status);
      statement.setLong(10, now);
      require(statement.executeUpdate() == 1, "event reward ledger write failed");
    }
  }
}
