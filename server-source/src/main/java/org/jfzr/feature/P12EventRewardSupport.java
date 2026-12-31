/* 【模块职责】为五条 P12 活动路由提供配置窗口只读判定、06:00 CST 日限次占坑、真实背包/金币发奖与台账写入。
 * 【上游入口与下游输出】供 P12ConfiguredEventService 在 runAtomic(true) 事务内调用，操作 p12_* 活动表、RewardInventory 与钱包。
 * 【线程模型与不变量】DDL 由 ensureSchema 在事务外幂等提交；只读判定绝不建表或写入；发奖失败抛 BusinessRejectionException 整单回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动日切、限次或发奖回滚后运行 P12ConfiguredEventServiceRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.social.community.FriendLedger;

/** Shared schema, config-window, daily-quota, and real inventory/gold helpers for P12 events. */
final class P12EventRewardSupport {
  static final String STATUS_GRANTED = "GRANTED";
  static final String DEFAULT_REWARD_ITEM = "Event_Bind_EnhanceStone";
  static final String TARGET_STOCK_ITEMS_SYNC_KEY = "_p12TargetStockItemsSync";

  record TargetInventorySync(long targetOwner, List<FeatureDb.InventoryChange> changes) {}

  record PresentParticipant(long characterId, long accountId, String name, int level) {}

  private static final String DDL_SCHOOL_ATTENDANCE = """
      CREATE TABLE IF NOT EXISTS p14_school_attendance(
        account_id INTEGER NOT NULL,
        event_id TEXT NOT NULL,
        server_day TEXT NOT NULL,
        PRIMARY KEY(account_id,event_id,server_day)) WITHOUT ROWID
      """;

  private static final String DDL_DAILY_PARTICIPATION = """
      CREATE TABLE IF NOT EXISTS p12_event_daily_participation(
        character_id INTEGER NOT NULL,
        event_key TEXT NOT NULL,
        business_day TEXT NOT NULL,
        play_count INTEGER NOT NULL DEFAULT 0 CHECK(play_count >= 0),
        updated_at INTEGER NOT NULL,
        PRIMARY KEY(character_id,event_key,business_day)) WITHOUT ROWID
      """;

  private static final String DDL_REWARD_LEDGER = """
      CREATE TABLE IF NOT EXISTS p12_event_reward_ledger(
        ledger_id INTEGER PRIMARY KEY AUTOINCREMENT,
        character_id INTEGER NOT NULL,
        opcode INTEGER NOT NULL,
        event_key TEXT NOT NULL,
        recipient_oid INTEGER NOT NULL DEFAULT 0,
        claim_count INTEGER NOT NULL,
        reward_item_id TEXT NOT NULL DEFAULT '',
        reward_qty INTEGER NOT NULL DEFAULT 0,
        grant_status TEXT NOT NULL,
        created_at INTEGER NOT NULL)
      """;

  private static final String SQL_DAILY_CONSUME = """
      INSERT INTO p12_event_daily_participation(
        character_id,event_key,business_day,play_count,updated_at)
      VALUES(?,?,?,?,?)
      ON CONFLICT(character_id,event_key,business_day) DO UPDATE SET
        play_count = play_count + excluded.play_count,
        updated_at = excluded.updated_at
      WHERE play_count + excluded.play_count <= ?
      """;

  private static final String SQL_PROGRESS_UPSERT = """
      INSERT INTO p12_event_progress(character_id,event_key,progress_value,updated_at)
      VALUES(?,?,?,?)
      ON CONFLICT(character_id,event_key) DO UPDATE SET
        progress_value = progress_value + excluded.progress_value,
        updated_at = excluded.updated_at
      WHERE typeof(progress_value)='integer'
        AND progress_value BETWEEN 0 AND 2147483647 - excluded.progress_value
      RETURNING progress_value
      """;

  private static final String SQL_INSERT_LEDGER = """
      INSERT INTO p12_event_reward_ledger(
        character_id,opcode,event_key,recipient_oid,claim_count,
        reward_item_id,reward_qty,grant_status,created_at)
      VALUES(?,?,?,?,?,?,?,?,?)
      """;

  private static final WeakHashMap<Database, Boolean> SCHEMA_READY = new WeakHashMap<>();

  private P12EventRewardSupport() {}

  static void ensureSchema(P12WaveStateDao stateDao) {
    Objects.requireNonNull(stateDao, "stateDao");
    Database database = stateDao.database();
    synchronized (SCHEMA_READY) {
      if (Boolean.TRUE.equals(SCHEMA_READY.get(database))) {
        return;
      }
      stateDao.runAtomic(true, connection -> {
        try (Statement statement = connection.createStatement()) {
          statement.execute(DDL_SCHOOL_ATTENDANCE);
          statement.execute(DDL_DAILY_PARTICIPATION);
          statement.execute(DDL_REWARD_LEDGER);
        }
        return Boolean.TRUE;
      });
      SCHEMA_READY.put(database, Boolean.TRUE);
    }
  }

  static int loadDailyPlayCount(
      Connection connection, long entityId, String eventKey, String businessDay)
      throws SQLException {
    String sql =
        "SELECT play_count FROM p12_event_daily_participation "
            + "WHERE character_id = ? AND event_key = ? AND business_day = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, entityId);
      stmt.setString(2, eventKey);
      stmt.setString(3, businessDay);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  static boolean consumeDailyQuota(
      Connection connection,
      long entityId,
      String eventKey,
      String businessDay,
      int amount,
      int dailyLimit,
      long nowMillis)
      throws SQLException {
    if (amount <= 0 || dailyLimit <= 0 || amount > dailyLimit) {
      return false;
    }
    try (PreparedStatement stmt = connection.prepareStatement(SQL_DAILY_CONSUME)) {
      stmt.setLong(1, entityId);
      stmt.setString(2, eventKey);
      stmt.setString(3, businessDay);
      stmt.setInt(4, amount);
      stmt.setLong(5, nowMillis);
      stmt.setInt(6, dailyLimit);
      return stmt.executeUpdate() == 1;
    }
  }

  static int incrementProgress(
      Connection connection, int characterId, String eventKey, int step, long nowMillis)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_event_progress")) {
      return step;
    }
    try (PreparedStatement stmt = connection.prepareStatement(SQL_PROGRESS_UPSERT)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, eventKey);
      stmt.setInt(3, step);
      stmt.setLong(4, nowMillis);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("activity counter overflow");
        }
        return rows.getInt(1);
      }
    }
  }

  static boolean hasFullInventorySchema(Connection connection) throws SQLException {
    return P12EventRewardBridge.hasFullRewardSchema(connection);
  }

  static boolean hasStockCharacter(Connection connection, long ownerId) throws SQLException {
    return P12EventRewardBridge.hasStockCharacter(connection, ownerId);
  }

  static PresentParticipant loadActivePresentParticipant(Connection connection, long characterId)
      throws SQLException {
    if (characterId <= 0L
        || !TradeModels.tableExists(connection, "game_character")
        || !TradeModels.columnExists(connection, "game_character", "account_id")) {
      throw new BusinessRejectionException("present participant schema unavailable");
    }
    String nameExpr = TradeModels.columnExists(connection, "game_character", "name") ? "name" : "''";
    String levelExpr = TradeModels.columnExists(connection, "game_character", "level") ? "level" : "0";
    String deleteFilter =
        TradeModels.columnExists(connection, "game_character", "delete_at")
            ? " AND delete_at IS NULL"
            : "";
    String sql =
        "SELECT account_id, " + nameExpr + ", " + levelExpr
            + " FROM game_character WHERE id = ?" + deleteFilter + " LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("present participant unavailable: " + characterId);
        }
        long accountId = rows.getLong(1);
        String name = rows.getString(2);
        int level = Math.max(0, rows.getInt(3));
        if (accountId <= 0L) {
          throw new BusinessRejectionException("present participant missing account: " + characterId);
        }
        requireAccountNotBanned(connection, accountId);
        return new PresentParticipant(characterId, accountId, name == null ? "" : name, level);
      }
    }
  }

  private static void requireAccountNotBanned(Connection connection, long accountId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "account")
        || !TradeModels.columnExists(connection, "account", "banned")) {
      return;
    }
    try (PreparedStatement stmt =
        connection.prepareStatement("SELECT banned FROM account WHERE id = ? LIMIT 1")) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next() || rows.getInt(1) != 0) {
          throw new BusinessRejectionException("present participant account unavailable");
        }
      }
    }
  }

  static void requireValidPresentRelation(
      Connection connection, PresentParticipant sender, PresentParticipant target)
      throws SQLException {
    if (sender.characterId() == target.characterId() || sender.accountId() == target.accountId()) {
      return;
    }
    boolean hasFriendTable =
        TradeModels.tableExists(connection, "p12_friend_relation")
            && TradeModels.columnExists(connection, "game_character", "name");
    if (hasFriendTable
        && FriendLedger.isBlockedBetweenAccounts(
            connection, sender.accountId(), target.accountId())) {
      throw new BusinessRejectionException("present recipient blocked");
    }
    if (isReciprocalFriend(connection, hasFriendTable, sender, target)
        || isReciprocalBestFriend(connection, sender, target)) {
      return;
    }
    throw new BusinessRejectionException("present recipient must be same account or friend");
  }

  private static boolean isReciprocalFriend(
      Connection connection,
      boolean hasFriendTable,
      PresentParticipant sender,
      PresentParticipant target)
      throws SQLException {
    if (!hasFriendTable || sender.name().isBlank() || target.name().isBlank()) {
      return false;
    }
    String sql =
        "SELECT 1 FROM p12_friend_relation me "
            + "JOIN p12_friend_relation peer "
            + "  ON peer.character_id = ? AND peer.target_name = ? AND peer.relation_type = 'FRIEND' "
            + "WHERE me.character_id = ? AND me.target_name = ? AND me.relation_type = 'FRIEND' "
            + "LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, target.characterId());
      stmt.setString(2, sender.name());
      stmt.setLong(3, sender.characterId());
      stmt.setString(4, target.name());
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static boolean isReciprocalBestFriend(
      Connection connection, PresentParticipant sender, PresentParticipant target)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_best_friend_relation")
        || !TradeModels.tableExists(connection, "account")
        || !TradeModels.columnExists(connection, "account", "login")) {
      return false;
    }
    String sql =
        "SELECT 1 FROM p12_best_friend_relation me "
            + "JOIN game_character meCh ON meCh.id = me.character_id "
            + "JOIN account targetAcc ON targetAcc.id = ? AND me.target_login = targetAcc.login "
            + "JOIN p12_best_friend_relation peer ON 1 = 1 "
            + "JOIN game_character peerCh ON peerCh.id = peer.character_id AND peerCh.account_id = ? "
            + "JOIN account senderAcc ON senderAcc.id = ? AND peer.target_login = senderAcc.login "
            + "WHERE meCh.account_id = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, target.accountId());
      stmt.setLong(2, target.accountId());
      stmt.setLong(3, sender.accountId());
      stmt.setLong(4, sender.accountId());
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  static String findFirstUsableItem(Connection connection, String... candidates)
      throws SQLException {
    if (!P12EventRewardBridge.hasFullRewardSchema(connection)) {
      return "";
    }
    String sql =
        "SELECT 1 FROM ItemInfo i JOIN inventory_tab_map m "
            + "ON m.code = i.InventoryTab AND m.code <> 'PENDING' WHERE i.Id = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      for (String candidate : candidates) {
        if (candidate == null || candidate.isBlank()) {
          continue;
        }
        stmt.setString(1, candidate);
        try (ResultSet rows = stmt.executeQuery()) {
          if (rows.next()) {
            return candidate;
          }
        }
      }
    }
    return "";
  }

  static List<FeatureDb.InventoryChange> grantItemStrict(
      Connection connection, long ownerId, String itemId, int quantity) throws SQLException {
    if (ownerId <= 0L || itemId == null || itemId.isBlank() || quantity <= 0) {
      throw new BusinessRejectionException("invalid event item reward parameters");
    }
    return P12EventRewardBridge.grantRewardItemChangesInTx(
        connection, ownerId, itemId, quantity, null, "event reward inventory rejected: full");
  }

  static boolean grantGoldStrict(Connection connection, int characterId, long goldDelta)
      throws SQLException {
    return P12EventRewardBridge.grantGoldStrictInTx(connection, characterId, goldDelta);
  }

  static void insertRewardLedger(
      Connection connection,
      int characterId,
      int opcode,
      String eventKey,
      long recipientOid,
      int claimCount,
      String itemId,
      int rewardQty,
      String grantStatus,
      long createdAt)
      throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(SQL_INSERT_LEDGER)) {
      stmt.setInt(1, characterId);
      stmt.setInt(2, opcode);
      stmt.setString(3, eventKey);
      stmt.setLong(4, recipientOid);
      stmt.setInt(5, claimCount);
      stmt.setString(6, itemId);
      stmt.setInt(7, rewardQty);
      stmt.setString(8, grantStatus);
      stmt.setLong(9, createdAt);
      stmt.executeUpdate();
    }
  }

  static void applyStockSyncOverrides(
      Map<String, Object> overrides,
      List<FeatureDb.InventoryChange> changes,
      boolean goldUpdated) {
    if (changes != null && !changes.isEmpty()) {
      overrides.put(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY, List.copyOf(changes));
    }
    if (goldUpdated) {
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    }
  }

  static int recordSchoolAttendance(
      Connection connection, long accountId, String eventId, String businessDay)
      throws SQLException {
    String insert =
        "INSERT INTO p14_school_attendance(account_id,event_id,server_day) VALUES(?,?,?) "
            + "ON CONFLICT(account_id,event_id,server_day) DO NOTHING";
    int inserted;
    try (PreparedStatement stmt = connection.prepareStatement(insert)) {
      stmt.setLong(1, accountId);
      stmt.setString(2, eventId);
      stmt.setString(3, businessDay);
      inserted = stmt.executeUpdate();
    }
    if (inserted != 1) {
      throw new BusinessRejectionException("already attended on current business day");
    }
    String select =
        "SELECT count(*) FROM p14_school_attendance WHERE account_id = ? AND event_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(select)) {
      stmt.setLong(1, accountId);
      stmt.setString(2, eventId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next() || rows.getLong(1) > Integer.MAX_VALUE) {
          throw new BusinessRejectionException("bad attendance count");
        }
        return rows.getInt(1);
      }
    }
  }

  static org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload encodeU32Array(
      List<Integer> values) {
    List<byte[]> items = new java.util.ArrayList<>(values.size());
    for (int value : values) {
      items.add(new org.jfzr.protocol.PacketWriter().u32(value).toByteArray());
    }
    return org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload.arrayOf(items, 0);
  }
}
