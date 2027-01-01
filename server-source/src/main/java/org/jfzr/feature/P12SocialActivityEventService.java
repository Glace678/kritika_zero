/* 【模块职责】承接战力榜(0xD347)、等级预约(0x69A9)、驻村活动(0x1B0B)与好友推荐(0x6326)活动逻辑。
 * 【上游入口与下游输出】P12EventSessionService 分派四条路由；读写 p12_level_reserve 等活动表与主存档钱包/库存。
 * 【线程模型与不变量】全部受 P12EventConfigStore 窗口控制；0xD347 严格只读，写入路由经 runAtomic 原子提交并按日/按账号去重。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更排行、预约或推荐规则后运行 P12C11EventRoutesRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.social.community.SocialBody;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Social and ranking activity event handlers for Wave 5 (0xD347, 0x69A9, 0x1B0B, 0x6326). */
public final class P12SocialActivityEventService {
  private static final Logger log = LoggerFactory.getLogger(P12SocialActivityEventService.class);

  public static final String EVENT_KEY_POWER_RANKING = "event:power_ranking";
  public static final String EVENT_KEY_LEVEL_RESERVE = "event:level_reserve";
  public static final String EVENT_KEY_PARKING_VILLAGE = "event:parking_village";
  public static final String EVENT_KEY_RECOMMEND_FRIEND = "event:recommend_friend";

  public static final String REWARD_ITEM_LEVEL_RESERVE = "Event_Bind_EnhanceStone";
  public static final String REWARD_ITEM_PARKING_VILLAGE = "Event_Bind_EnhanceStone";
  public static final String REWARD_ITEM_RECOMMEND_FRIEND = "Event_Bind_EnhanceStone";
  public static final long LEVEL_RESERVE_GOLD_REWARD = 1_000L;
  public static final long PARKING_VILLAGE_GOLD_REWARD = 600L;
  public static final long RECOMMEND_FRIEND_GOLD_REWARD = 1_000L;
  public static final int MIN_PARKING_VILLAGE_STAY_MINUTES = 1;
  public static final int MAX_PARKING_VILLAGE_STAY_MINUTES = 1440;
  public static final int TOP_RANK_LIMIT = 10;
  public static final int NEAR_RANK_RADIUS = 2;
  public static final int MAX_RESERVE_LEVEL = 100;

  public static final int RANK_ELEM_TYPE16 = OpcodeHash.hash16("Apple::PowerRankingInfo");
  public static final int RESERVE_ELEM_TYPE16 = OpcodeHash.hash16("Apple::LevelReserveInfo");

  private static final String DDL_LEVEL_RESERVE = """
      CREATE TABLE IF NOT EXISTS p12_level_reserve (
        character_id INTEGER NOT NULL,
        target_level INTEGER NOT NULL CHECK(target_level > 0),
        claimed INTEGER NOT NULL DEFAULT 0 CHECK(claimed IN (0, 1)),
        reserved_at INTEGER NOT NULL,
        PRIMARY KEY (character_id, target_level))""";

  private static final String DDL_PARKING_VILLAGE = """
      CREATE TABLE IF NOT EXISTS p12_parking_village_claim (
        character_id INTEGER NOT NULL,
        business_day TEXT NOT NULL,
        stay_minutes INTEGER NOT NULL DEFAULT 0 CHECK(stay_minutes >= 0),
        gold_granted INTEGER NOT NULL DEFAULT 0 CHECK(gold_granted >= 0),
        claimed_at INTEGER NOT NULL,
        PRIMARY KEY (character_id, business_day))""";

  private static final String DDL_RECOMMEND_FRIEND = """
      CREATE TABLE IF NOT EXISTS p12_recommend_friend (
        recommender_account_id INTEGER PRIMARY KEY,
        recommender_character_id INTEGER NOT NULL,
        target_character_id INTEGER NOT NULL,
        target_account_id INTEGER NOT NULL,
        target_name TEXT NOT NULL,
        gold_granted INTEGER NOT NULL DEFAULT 0 CHECK(gold_granted >= 0),
        created_at INTEGER NOT NULL)""";

  private static final WeakHashMap<Database, Boolean> SCHEMA_READY = new WeakHashMap<>();

  public record PowerRankEntry(int rank, int characterId, String name, int level, long power) {}

  public record LevelReserveEntry(int targetLevel, boolean claimed, long reservedAt) {}

  private record ActorRow(int characterId, long accountId, String name, int level) {}

  private record RewardSync(boolean goldUpdated, List<FeatureDb.InventoryChange> items) {}

  private P12SocialActivityEventService() {}

  public static void ensureSchema(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(DDL_LEVEL_RESERVE);
      statement.execute(DDL_PARKING_VILLAGE);
      statement.execute(DDL_RECOMMEND_FRIEND);
    }
  }

  private static void ensureSchemaCommitted(P12WaveStateDao stateDao) {
    SocialBody.require(stateDao != null && stateDao.database() != null, "missing state dao");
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

  public static boolean handle(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    return handle(stateDao, characterId, null, opcode, packet, overrides);
  }

  public static boolean handle(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    long nowMillis = System.currentTimeMillis();
    if (opcode == P12EventSessionService.OP_EVENT_POWER_RANKING) {
      handlePowerRanking(stateDao, characterId, packet, overrides, nowMillis);
      return true;
    }
    if (opcode == P12EventSessionService.OP_EVENT_LEVEL_RESERVE) {
      handleLevelReserve(stateDao, characterId, packet, overrides, nowMillis);
      return true;
    }
    if (opcode == P12EventSessionService.OP_EVENT_PARKING_VILLAGE) {
      handleParkingVillage(stateDao, characterId, clientSession, packet, overrides, nowMillis);
      return true;
    }
    if (opcode == P12EventSessionService.OP_EVENT_RECOMMEND_FRIEND) {
      handleRecommendFriend(stateDao, characterId, packet, overrides, nowMillis);
      return true;
    }
    return false;
  }

  static void handlePowerRanking(
      P12WaveStateDao stateDao,
      int characterId,
      Packet packet,
      Map<String, Object> overrides,
      long nowMillis) {
    SocialBody.require(stateDao != null && stateDao.database() != null, "missing state dao");
    SocialBody.require(characterId > 0 && packet != null, "invalid power ranking actor");
    parseOptionalInt(packet.body(), 0, 1000, "power ranking query");
    requireActive(stateDao, EVENT_KEY_POWER_RANKING, nowMillis);
    List<PowerRankEntry> allRanks = loadPowerRanksReadOnly(stateDao.database());
    List<byte[]> topItems = encodeRankSlice(allRanks, 0, Math.min(TOP_RANK_LIMIT, allRanks.size()));
    List<byte[]> nearItems = encodeNearRanks(allRanks, characterId);
    overrides.put("Result", 0);
    overrides.put("TopRanks", ContainerPayload.arrayOf(topItems, RANK_ELEM_TYPE16));
    overrides.put("NearRanks", ContainerPayload.arrayOf(nearItems, RANK_ELEM_TYPE16));
  }

  static void handleLevelReserve(
      P12WaveStateDao stateDao,
      int characterId,
      Packet packet,
      Map<String, Object> overrides,
      long nowMillis) {
    SocialBody.require(characterId > 0 && packet != null, "invalid level reserve actor");
    int requestedLevel = parseOptionalInt(packet.body(), 0, MAX_RESERVE_LEVEL, "level reserve");
    requireActive(stateDao, EVENT_KEY_LEVEL_RESERVE, nowMillis);
    ensureSchemaCommitted(stateDao);
    List<LevelReserveEntry> entries = stateDao.runAtomic(
        true, connection -> reserveLevelInTx(connection, characterId, requestedLevel, nowMillis));
    List<byte[]> wireItems = new ArrayList<>(entries.size());
    for (LevelReserveEntry entry : entries) {
      wireItems.add(
          new PacketWriter()
              .u32(entry.targetLevel())
              .u8(entry.claimed() ? 1 : 0)
              .u64(entry.reservedAt())
              .toByteArray());
    }
    overrides.put("ReserveInfos", ContainerPayload.arrayOf(wireItems, RESERVE_ELEM_TYPE16));
  }

  static void handleParkingVillage(
      P12WaveStateDao stateDao,
      int characterId,
      Packet packet,
      Map<String, Object> overrides,
      long nowMillis) {
    handleParkingVillage(stateDao, characterId, null, packet, overrides, nowMillis);
  }

  static void handleParkingVillage(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides,
      long nowMillis) {
    SocialBody.require(characterId > 0 && packet != null, "invalid parking village actor");
    parseOptionalInt(packet.body(), 0, MAX_PARKING_VILLAGE_STAY_MINUTES, "parking village stay");
    requireActive(stateDao, EVENT_KEY_PARKING_VILLAGE, nowMillis);
    int actualStayMinutes = resolveServerStayMinutes(clientSession, nowMillis);
    ensureSchemaCommitted(stateDao);
    String businessDay = DailyGrants.businessDay(Instant.ofEpochMilli(nowMillis)).toString();
    RewardSync sync = stateDao.runAtomic(
        true,
        connection ->
            claimParkingVillageInTx(
                connection, characterId, businessDay, actualStayMinutes, nowMillis));
    overrides.put("Result", 0);
    applyStockSync(overrides, sync);
  }

  public static boolean onCharacterLevelUp(
      P12WaveStateDao stateDao, int characterId, int newLevel, Map<String, Object> overrides) {
    if (stateDao == null || stateDao.database() == null || characterId <= 0 || newLevel <= 0) {
      return false;
    }
    if (!hasClaimableLevelReserveReadOnly(stateDao.database(), characterId, newLevel)) {
      return false;
    }
    try {
      RewardSync sync =
          stateDao.runAtomic(
              true, connection -> claimLevelReservesInTx(connection, characterId, newLevel));
      if (sync == null) {
        return false;
      }
      if (overrides != null) {
        applyStockSync(overrides, sync);
      }
      return true;
    } catch (BusinessRejectionException rejected) {
      log.warn(
          "[event] level reserve auto-claim deferred char={} level={} reason={}",
          characterId,
          newLevel,
          rejected.getMessage());
      return false;
    }
  }

  public static void flushLevelUpRewardSync(
      GameContext context, Session clientSession, Map<String, Object> overrides) {
    if (context == null || clientSession == null || overrides == null || overrides.isEmpty()) {
      return;
    }
    P12StockSyncSender.PostCommitSync postSync = new P12StockSyncSender.PostCommitSync();
    postSync.collect(overrides);
    postSync.flush(context, clientSession);
  }

  static void handleRecommendFriend(
      P12WaveStateDao stateDao,
      int characterId,
      Packet packet,
      Map<String, Object> overrides,
      long nowMillis) {
    SocialBody.require(characterId > 0 && packet != null, "invalid recommend friend actor");
    SocialBody body = new SocialBody(packet);
    String targetName = body.id();
    body.done();
    requireActive(stateDao, EVENT_KEY_RECOMMEND_FRIEND, nowMillis);
    ensureSchemaCommitted(stateDao);
    RewardSync sync = stateDao.runAtomic(
        true, connection -> recommendFriendInTx(connection, characterId, targetName, nowMillis));
    overrides.put("Result", 0);
    applyStockSync(overrides, sync);
  }

  private static List<PowerRankEntry> loadPowerRanksReadOnly(Database database) {
    try (Connection connection = database.open()) {
      if (!TradeModels.tableExists(connection, "game_character")) {
        return List.of();
      }
      boolean hasExp = TradeModels.columnExists(connection, "game_character", "exp");
      boolean hasDeleteAt = TradeModels.columnExists(connection, "game_character", "delete_at");
      String expExpr = hasExp ? "COALESCE(exp, 0)" : "0";
      String whereClause = hasDeleteAt ? " WHERE delete_at IS NULL" : "";
      String sql = "SELECT id, name, level, " + expExpr + " FROM game_character" + whereClause
          + " ORDER BY level DESC, " + expExpr + " DESC, id ASC LIMIT 200";
      List<PowerRankEntry> ranks = new ArrayList<>();
      try (PreparedStatement stmt = connection.prepareStatement(sql);
          ResultSet rows = stmt.executeQuery()) {
        int rank = 1;
        while (rows.next()) {
          int level = Math.max(0, rows.getInt(3));
          long exp = Math.max(0L, rows.getLong(4));
          long power = level * 1_000L + Math.min(exp, 999_999L);
          ranks.add(new PowerRankEntry(rank++, rows.getInt(1), rows.getString(2), level, power));
        }
      }
      return ranks;
    } catch (SQLException failure) {
      throw new IllegalStateException("Power ranking read failed", failure);
    }
  }

  private static List<byte[]> encodeNearRanks(List<PowerRankEntry> allRanks, int characterId) {
    int actorIdx = -1;
    for (int i = 0; i < allRanks.size(); i++) {
      if (allRanks.get(i).characterId() == characterId) {
        actorIdx = i;
        break;
      }
    }
    if (actorIdx < 0) {
      return List.of();
    }
    int from = Math.max(0, actorIdx - NEAR_RANK_RADIUS);
    int to = Math.min(allRanks.size(), actorIdx + NEAR_RANK_RADIUS + 1);
    return encodeRankSlice(allRanks, from, to);
  }

  private static List<byte[]> encodeRankSlice(List<PowerRankEntry> ranks, int from, int to) {
    List<byte[]> items = new ArrayList<>(Math.max(0, to - from));
    for (int i = from; i < to; i++) {
      PowerRankEntry entry = ranks.get(i);
      items.add(
          new PacketWriter()
              .u32(entry.rank())
              .u64(entry.characterId())
              .bytes(RoleListBuilder.wstr(entry.name() == null ? "" : entry.name()))
              .u32(entry.level())
              .u64(entry.power())
              .toByteArray());
    }
    return items;
  }

  private static List<LevelReserveEntry> reserveLevelInTx(
      Connection connection, int characterId, int requestedLevel, long nowMillis)
      throws SQLException {
    int targetLevel = resolveReserveLevel(connection, characterId, requestedLevel);
    String insertSql =
        "INSERT OR IGNORE INTO p12_level_reserve (character_id, target_level, claimed, reserved_at) "
            + "VALUES (?, ?, 0, ?)";
    try (PreparedStatement stmt = connection.prepareStatement(insertSql)) {
      stmt.setInt(1, characterId);
      stmt.setInt(2, targetLevel);
      stmt.setLong(3, nowMillis);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("level already reserved: " + targetLevel);
      }
    }
    return selectReservationsInTx(connection, characterId);
  }

  private static int resolveReserveLevel(Connection connection, int characterId, int requestedLevel)
      throws SQLException {
    ActorRow actor = findCharacterById(connection, characterId);
    SocialBody.require(actor != null, "unknown level reserve character");
    int currentLevel = Math.max(0, actor.level());
    SocialBody.require(currentLevel < MAX_RESERVE_LEVEL, "character already at max reserve level");
    if (requestedLevel > 0) {
      SocialBody.require(
          requestedLevel > currentLevel && requestedLevel <= MAX_RESERVE_LEVEL,
          "reserve target level must exceed current level");
      return requestedLevel;
    }
    return Math.min(MAX_RESERVE_LEVEL, currentLevel + 10);
  }

  private static boolean hasClaimableLevelReserveReadOnly(
      Database database, int characterId, int newLevel) {
    try (Connection connection = database.open()) {
      if (!TradeModels.tableExists(connection, "p12_level_reserve")) {
        return false;
      }
      String sql =
          "SELECT 1 FROM p12_level_reserve "
              + "WHERE character_id = ? AND target_level <= ? AND claimed = 0 LIMIT 1";
      try (PreparedStatement stmt = connection.prepareStatement(sql)) {
        stmt.setInt(1, characterId);
        stmt.setInt(2, newLevel);
        try (ResultSet rows = stmt.executeQuery()) {
          return rows.next();
        }
      }
    } catch (SQLException failure) {
      log.warn(
          "[event] level reserve lookup failed char={} level={}: {}",
          characterId,
          newLevel,
          failure.getMessage());
      return false;
    }
  }

  private static RewardSync claimLevelReservesInTx(
      Connection connection, int characterId, int newLevel) throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_level_reserve")) {
      return null;
    }
    List<Integer> claimableLevels = selectClaimableReserveLevelsInTx(connection, characterId, newLevel);
    if (claimableLevels.isEmpty()) {
      return null;
    }
    boolean goldUpdated = false;
    List<FeatureDb.InventoryChange> allItems = new ArrayList<>();
    String updateSql =
        "UPDATE p12_level_reserve SET claimed = 1 "
            + "WHERE character_id = ? AND target_level = ? AND claimed = 0";
    try (PreparedStatement update = connection.prepareStatement(updateSql)) {
      for (int targetLevel : claimableLevels) {
        update.setInt(1, characterId);
        update.setInt(2, targetLevel);
        if (update.executeUpdate() != 1) {
          throw new BusinessRejectionException("level reserve already claimed: " + targetLevel);
        }
        P12EventRewardBridge.RewardBundleSync granted =
            P12EventRewardBridge.grantRewardBundleStrictInTx(
                connection,
                characterId,
                LEVEL_RESERVE_GOLD_REWARD,
                REWARD_ITEM_LEVEL_RESERVE,
                1,
                "inventory full for level reserve reward");
        goldUpdated = goldUpdated || granted.goldUpdated();
        allItems.addAll(granted.changes());
      }
    }
    return new RewardSync(goldUpdated, List.copyOf(allItems));
  }

  private static List<Integer> selectClaimableReserveLevelsInTx(
      Connection connection, int characterId, int newLevel) throws SQLException {
    String sql =
        "SELECT target_level FROM p12_level_reserve "
            + "WHERE character_id = ? AND target_level <= ? AND claimed = 0 "
            + "ORDER BY target_level ASC";
    List<Integer> levels = new ArrayList<>();
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setInt(2, newLevel);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          levels.add(rows.getInt(1));
        }
      }
    }
    return levels;
  }

  private static int resolveServerStayMinutes(Session clientSession, long nowMillis) {
    SocialBody.require(
        clientSession != null
            && clientSession.villageEntry()
            && clientSession.villageEnteredAtMillis() > 0L,
        "character must stay in village for parking reward");
    long elapsedMillis = nowMillis - clientSession.villageEnteredAtMillis();
    long elapsedMinutes = elapsedMillis <= 0L ? 0L : elapsedMillis / 60_000L;
    return (int) Math.min(MAX_PARKING_VILLAGE_STAY_MINUTES, elapsedMinutes);
  }

  private static List<LevelReserveEntry> selectReservationsInTx(
      Connection connection, int characterId) throws SQLException {
    String sql =
        "SELECT target_level, claimed, reserved_at FROM p12_level_reserve "
            + "WHERE character_id = ? ORDER BY target_level ASC";
    List<LevelReserveEntry> result = new ArrayList<>();
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          result.add(new LevelReserveEntry(rows.getInt(1), rows.getInt(2) == 1, rows.getLong(3)));
        }
      }
    }
    return result;
  }

  private static RewardSync claimParkingVillageInTx(
      Connection connection, int characterId, String businessDay, int stayMinutes, long nowMillis)
      throws SQLException {
    SocialBody.require(
        stayMinutes >= MIN_PARKING_VILLAGE_STAY_MINUTES
            && stayMinutes <= MAX_PARKING_VILLAGE_STAY_MINUTES,
        "insufficient village stay minutes: " + stayMinutes);
    String insertSql =
        "INSERT OR IGNORE INTO p12_parking_village_claim "
            + "(character_id, business_day, stay_minutes, gold_granted, claimed_at) "
            + "VALUES (?, ?, ?, ?, ?)";
    try (PreparedStatement stmt = connection.prepareStatement(insertSql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, businessDay);
      stmt.setInt(3, stayMinutes);
      stmt.setLong(4, PARKING_VILLAGE_GOLD_REWARD);
      stmt.setLong(5, nowMillis);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("parking village reward already claimed today");
      }
    }
    return deliverActivityRewardInTx(
        connection, characterId, REWARD_ITEM_PARKING_VILLAGE, 1, PARKING_VILLAGE_GOLD_REWARD);
  }

  private static RewardSync recommendFriendInTx(
      Connection connection, int characterId, String targetName, long nowMillis)
      throws SQLException {
    SocialBody.require(TradeModels.tableExists(connection, "game_character"), "character table missing");
    ActorRow actor = findCharacterById(connection, characterId);
    SocialBody.require(actor != null, "unknown recommending character");
    ActorRow target = findCharacterByName(connection, targetName);
    SocialBody.require(target != null, "recommended friend not found: " + targetName);
    SocialBody.require(
        target.characterId() != actor.characterId() && target.accountId() != actor.accountId(),
        "self recommendation is prohibited");
    String insertSql =
        "INSERT OR IGNORE INTO p12_recommend_friend "
            + "(recommender_account_id, recommender_character_id, target_character_id, "
            + "target_account_id, target_name, gold_granted, created_at) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?)";
    try (PreparedStatement stmt = connection.prepareStatement(insertSql)) {
      stmt.setLong(1, actor.accountId());
      stmt.setInt(2, actor.characterId());
      stmt.setInt(3, target.characterId());
      stmt.setLong(4, target.accountId());
      stmt.setString(5, target.name());
      stmt.setLong(6, RECOMMEND_FRIEND_GOLD_REWARD);
      stmt.setLong(7, nowMillis);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("account already used friend recommendation");
      }
    }
    return deliverActivityRewardInTx(
        connection, characterId, REWARD_ITEM_RECOMMEND_FRIEND, 1, RECOMMEND_FRIEND_GOLD_REWARD);
  }

  private static ActorRow findCharacterById(Connection connection, int characterId)
      throws SQLException {
    return findCharacter(connection, "id = ?", characterId);
  }

  private static ActorRow findCharacterByName(Connection connection, String name)
      throws SQLException {
    return findCharacter(connection, "LOWER(name) = LOWER(?)", name);
  }

  private static ActorRow findCharacter(
      Connection connection, String predicate, Object value) throws SQLException {
    if (!TradeModels.tableExists(connection, "game_character")) {
      return null;
    }
    String whereDelete = TradeModels.columnExists(connection, "game_character", "delete_at")
        ? " AND delete_at IS NULL" : "";
    String sql = "SELECT id, account_id, name, level FROM game_character WHERE "
        + predicate + whereDelete + " LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setObject(1, value);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new ActorRow(rows.getInt(1), rows.getLong(2), rows.getString(3), rows.getInt(4));
      }
    }
  }

  private static RewardSync deliverActivityRewardInTx(
      Connection connection, int characterId, String itemId, int count, long goldReward)
      throws SQLException {
    P12EventRewardBridge.RewardBundleSync granted =
        P12EventRewardBridge.grantRewardBundleStrictInTx(
            connection,
            characterId,
            goldReward,
            itemId,
            count,
            "inventory full for activity reward");
    return new RewardSync(granted.goldUpdated(), granted.changes());
  }

  private static void applyStockSync(Map<String, Object> overrides, RewardSync sync) {
    if (sync.goldUpdated()) {
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    }
    if (!sync.items().isEmpty()) {
      overrides.put(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY, sync.items());
    }
  }

  private static void requireActive(P12WaveStateDao stateDao, String eventKey, long nowMillis) {
    if (!P12EventConfigStore.isEventActive(stateDao, eventKey, nowMillis)) {
      throw new BusinessRejectionException("social activity event not active: " + eventKey);
    }
  }

  private static int parseOptionalInt(byte[] body, int min, int max, String label) {
    if (body == null || body.length == 0) {
      return 0;
    }
    SocialBody.require(body.length == 4, "invalid " + label + " payload");
    int value = P12WireDecoders.readIntAt(body, 0);
    SocialBody.require(value >= min && value <= max, label + " out of range");
    return value;
  }
}
