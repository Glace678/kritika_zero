/* 【模块职责】承接 Wave 4 QuestSystem 五条辅助协议(0x1B6D/0x32B1/0x64AD/0x90A7/0xB46D)的真实校验、幂等发奖与失败推包构造。
 * 【上游入口与下游输出】由 P12ProgressionMiscService 委派进入；单事务核验任务/对局表，发放库存/金币并输出同步键与 0x0CE1/0x1860 失败包。
 * 【线程模型与不变量】所有写操作在 P12WaveStateDao.runAtomic 单次 BEGIN IMMEDIATE 事务内完成；空包、非法包或校验失败严格回滚且零假计数。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 python3 server-source/build.py、QuestWave4AuxiliaryRegression、P12AllWavesRegression 与 PhaseDProgressionRegression。
 */

package org.jfzr.feature;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.QuestEligibilityRules;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.SdbSectorReader;
import org.jfzr.session.Session;
import org.jfzr.social.community.SocialBody;
import org.jfzr.world.zenithboss.WorldBossQueries;

/**
 * Authoritative Wave 4 auxiliary service for QuestSystem routes ({@code 0x1B6D}, {@code 0x32B1},
 * {@code 0x64AD}, {@code 0x90A7}, {@code 0xB46D}) and failure push builders ({@code 0x0CE1},
 * {@code 0x1860}).
 */
public final class QuestWave4AuxiliaryService {
  public static final String FAILURE_PUSH_PACKET_KEY = "_p12QuestFailurePushPacket";
  public static final String SCOPE_DAILY_PVP_QUEST = "DAILY_PVP_QUEST";
  public static final String STATE_KEY_VILLAGE_TELEPORT = "quest_village_teleport";
  public static final String STATE_KEY_EVENT_ACTIVATED = "quest_event_activated";
  public static final String EVENT_REGET_ACCEPT = "REGET_ACCEPT";
  public static final String EVENT_ACCEPTING_ITEM = "ACCEPTING_ITEM";
  public static final long DAILY_PVP_REWARD_GOLD = 2000L;
  public static final String DAILY_PVP_REWARD_ITEM = "Event_Bind_EnhanceStone";

  public static final int FAIL_INVALID_REQUEST = 1;
  public static final int FAIL_QUEST_NOT_FOUND = 2;
  public static final int FAIL_NO_ACCEPTING_ITEM = 3;
  public static final int FAIL_POSSESSION_LIMIT_OR_FULL = 4;
  public static final int FAIL_ALREADY_CLAIMED = 5;

  private static final int MAX_EVENT_QUEST_IDS = 128;
  private static final String CYCLE_ONCE = "ONCE";

  private QuestWave4AuxiliaryService() {}

  public static Packet buildRequestQuestAcceptingItemFailedPush(int resultType) {
    LinkedHashMap<String, Object> values = new LinkedHashMap<>();
    values.put("ResultType", resultType);
    return P12BinaryWireCodec.encodeS2c(
        P12ProgressionMiscService.S2C_QUEST_ACCEPTING_ITEM_FAILED, values);
  }

  public static Packet buildRegetAcceptRewardFailedPush() {
    return P12BinaryWireCodec.encodeS2c(
        P12ProgressionMiscService.S2C_QUEST_REGET_ACCEPT_REWARD_FAILED, Map.of());
  }

  public static void handle(
      P12WaveStateDao stateDao, int characterId, Session clientSession,
      Packet packet, Map<String, Object> overrides) {
    SocialBody.require(
        stateDao != null && characterId > 0 && clientSession != null && packet != null,
        "invalid quest aux context");
    Packet business = SocialBody.businessPacket(clientSession, packet);
    SocialBody.require(clientSession.characterId() == characterId, "character mismatch");
    byte[] body = business.body();
    SocialBody.require(body != null && body.length > 0, "empty quest aux payload");
    switch (business.opcode()) {
      case P12ProgressionMiscService.OP_QUEST_REGET_ACCEPT_REWARD ->
          handleRegetAcceptReward(stateDao, characterId, business, overrides);
      case P12ProgressionMiscService.OP_QUEST_REQUEST_ACCEPTING_ITEM ->
          handleRequestAcceptingItem(stateDao, characterId, business, overrides);
      case P12ProgressionMiscService.OP_QUEST_DAILY_PVP_REWARD ->
          handleDailyPvpReward(stateDao, characterId, business, overrides);
      case P12ProgressionMiscService.OP_QUEST_TELEPORT_VILLAGE ->
          handleTeleportToVillage(stateDao, characterId, business, overrides);
      case P12ProgressionMiscService.OP_QUEST_EVENT_ACTIVATED ->
          handleEventActivatedQuests(stateDao, characterId, business, overrides);
      default -> throw new BusinessRejectionException(
          "unsupported quest aux opcode: 0x" + Integer.toHexString(business.opcode()));
    }
  }

  private static void handleRegetAcceptReward(
      P12WaveStateDao stateDao, int characterId, Packet business, Map<String, Object> overrides) {
    try {
      String questId = parseSingleId(business.body());
      List<FeatureDb.InventoryChange> granted = stateDao.runAtomic(
          true, conn -> regetAcceptRewardAtomic(conn, characterId, questId));
      overrides.put("QuestId", questId);
      overrides.put(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY, List.copyOf(granted));
    } catch (BusinessRejectionException rejected) {
      appendFailurePush(overrides, buildRegetAcceptRewardFailedPush());
      throw rejected;
    }
  }

  private static List<FeatureDb.InventoryChange> regetAcceptRewardAtomic(
      Connection conn, int characterId, String questId) throws SQLException {
    boolean ready = hasCharacterRow(conn, characterId)
        && tablesExist(conn, "character_quest", "quest_rule_definition",
            "character_quest_reward_event", "character_inventory");
    SocialBody.require(ready, "quest tables or character missing");
    SocialBody.require(
        exists(conn, "SELECT 1 FROM character_quest WHERE character_id=? AND quest_id=? AND state='ACCEPTED' LIMIT 1",
            characterId, questId),
        "quest not accepted");
    QuestRulesDao.Rule rule = loadQuestRule(conn, questId);
    SocialBody.require(rule != null, "quest definition not found");
    Map<String, String> rewardItems = rule.reward("ACCEPT").child("ItemsToGive").pairs();
    SocialBody.require(!rewardItems.isEmpty(), "quest has no accept reward items");
    verifyNotExceedingPossession(conn, characterId, rewardItems, null);
    Map<String, String> missingItems = computeMissingItems(conn, characterId, rewardItems);
    String cycle = resolveRegetAcceptCycle(conn, characterId, questId, rule);
    SocialBody.require(
        insertQuestRewardReceipt(conn, characterId, questId, EVENT_REGET_ACCEPT, cycle),
        "accept reward already re-claimed");
    return grantItemsMap(conn, characterId, missingItems, null);
  }

  private static void handleRequestAcceptingItem(
      P12WaveStateDao stateDao, int characterId, Packet business, Map<String, Object> overrides) {
    int[] failCode = {FAIL_INVALID_REQUEST};
    try {
      String questId = parseSingleId(business.body());
      List<FeatureDb.InventoryChange> granted = stateDao.runAtomic(
          true, conn -> requestAcceptingItemAtomic(conn, characterId, questId, failCode));
      overrides.put("QuestId", questId);
      overrides.put(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY, List.copyOf(granted));
    } catch (BusinessRejectionException rejected) {
      appendFailurePush(overrides, buildRequestQuestAcceptingItemFailedPush(failCode[0]));
      throw rejected;
    }
  }

  private static List<FeatureDb.InventoryChange> requestAcceptingItemAtomic(
      Connection conn, int characterId, String questId, int[] failCode) throws SQLException {
    boolean ready = hasCharacterRow(conn, characterId)
        && tablesExist(conn, "quest_rule_definition", "character_inventory",
            "character_quest_reward_event");
    requireWithCode(ready, failCode, FAIL_INVALID_REQUEST, "quest tables or character missing");
    QuestRulesDao.Rule rule = loadQuestRule(conn, questId);
    requireWithCode(rule != null, failCode, FAIL_QUEST_NOT_FOUND, "quest definition not found");
    verifyAcceptingItemEligibility(conn, characterId, rule, failCode);
    Map<String, String> items = resolveAcceptingItems(rule);
    requireWithCode(!items.isEmpty(), failCode, FAIL_NO_ACCEPTING_ITEM, "no accepting item defined");
    verifyNotExceedingPossession(conn, characterId, items, failCode);
    Map<String, String> missingItems = computeMissingItems(conn, characterId, items);
    String cycle = resolveRewardCycle(rule);
    requireWithCode(
        insertQuestRewardReceipt(conn, characterId, questId, EVENT_ACCEPTING_ITEM, cycle),
        failCode, FAIL_ALREADY_CLAIMED, "accepting item already claimed");
    return grantItemsMap(conn, characterId, missingItems, failCode);
  }

  private static void handleDailyPvpReward(
      P12WaveStateDao stateDao, int characterId, Packet business, Map<String, Object> overrides) {
    validateDailyPvpPayload(business.body());
    LocalDate day = DailyGrants.businessDay();
    long startSec = DailyGrants.dayStartEpochSecond(day);
    long endSec = DailyGrants.nextDayStartEpochSecond(day);
    long nowSec = System.currentTimeMillis() / 1000L;
    List<FeatureDb.InventoryChange> granted = stateDao.runAtomic(
        true, conn -> claimDailyPvpAtomic(conn, characterId, day.toString(), startSec, endSec, nowSec));
    overrides.put("BusinessDay", day.toString());
    overrides.put("GoldGranted", DAILY_PVP_REWARD_GOLD);
    overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    if (!granted.isEmpty()) {
      overrides.put(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY, List.copyOf(granted));
    }
  }

  private static List<FeatureDb.InventoryChange> claimDailyPvpAtomic(
      Connection conn, int characterId, String dayKey, long startSec, long endSec, long nowSec)
      throws SQLException {
    SocialBody.require(hasCharacterRow(conn, characterId), "character not found");
    SocialBody.require(hasDailyPvpMatch(conn, characterId, startSec, endSec), "no pvp match today");
    boolean grantItem = isItemUsable(conn, DAILY_PVP_REWARD_ITEM);
    String summary = grantItem ? DAILY_PVP_REWARD_ITEM + "x1" : "";
    int inserted = executeUpdate(
        conn,
        "INSERT OR IGNORE INTO progression_reward_claim"
            + "(character_id, reward_scope, reward_key, items_summary, gold_granted, claimed_at) "
            + "VALUES (?, ?, ?, ?, ?, ?)",
        characterId, SCOPE_DAILY_PVP_QUEST, dayKey, summary, DAILY_PVP_REWARD_GOLD, nowSec);
    SocialBody.require(inserted == 1, "daily pvp reward already claimed");
    int credited = executeUpdate(
        conn,
        "UPDATE game_character SET gold = gold + ? WHERE id = ? AND gold BETWEEN 0 AND ?",
        DAILY_PVP_REWARD_GOLD, characterId, Integer.MAX_VALUE - DAILY_PVP_REWARD_GOLD);
    SocialBody.require(credited == 1, "character wallet cannot accept reward");
    return grantItem ? grantItemsMap(conn, characterId, Map.of(DAILY_PVP_REWARD_ITEM, "1"), null) : List.of();
  }

  private static void handleTeleportToVillage(
      P12WaveStateDao stateDao, int characterId, Packet business, Map<String, Object> overrides) {
    String[] parsed = parseTeleportPayload(business.body());
    long nowMillis = System.currentTimeMillis();
    stateDao.runAtomic(true, conn -> {
      SocialBody.require(hasCharacterRow(conn, characterId), "character not found");
      boolean active = TradeModels.tableExists(conn, "character_quest")
          && exists(conn,
              "SELECT 1 FROM character_quest WHERE character_id=? AND quest_id=? "
                  + "AND state IN ('ACCEPTED','COMPLETABLE') LIMIT 1",
              characterId, parsed[0]);
      SocialBody.require(active, "quest not active for village teleport");
      String stateValue = parsed[1].isBlank() ? parsed[0] : parsed[0] + "@" + parsed[1];
      upsertProgressionState(conn, characterId, STATE_KEY_VILLAGE_TELEPORT, stateValue, 1, nowMillis);
      return null;
    });
    overrides.put("QuestId", parsed[0]);
    overrides.put("VillageId", parsed[1]);
  }

  private static void handleEventActivatedQuests(
      P12WaveStateDao stateDao, int characterId, Packet business, Map<String, Object> overrides) {
    List<String> requested = parseQuestIdList(business.body());
    long nowMillis = System.currentTimeMillis();
    List<String> validIds = stateDao.runAtomic(true, conn -> {
      SocialBody.require(hasCharacterRow(conn, characterId), "character not found");
      SocialBody.require(
          TradeModels.tableExists(conn, "quest_rule_definition"), "quest definition table missing");
      LinkedHashSet<String> valid = new LinkedHashSet<>();
      for (String questId : requested) {
        if (exists(conn, "SELECT 1 FROM quest_rule_definition WHERE quest_id=? LIMIT 1", questId)) {
          valid.add(questId);
        }
      }
      SocialBody.require(!valid.isEmpty(), "no valid event quests");
      List<String> filtered = List.copyOf(valid);
      upsertProgressionState(
          conn, characterId, STATE_KEY_EVENT_ACTIVATED, String.join(",", filtered),
          filtered.size(), nowMillis);
      return filtered;
    });
    overrides.put("ActivatedQuestCount", validIds.size());
  }

  private static Map<String, String> resolveAcceptingItems(QuestRulesDao.Rule rule) {
    Map<String, String> items = rule.accept().child("Items").pairs();
    if (!items.isEmpty()) {
      return items;
    }
    return rule.accept().child("AcceptingItems").pairs();
  }

  private static String resolveRegetAcceptCycle(
      Connection conn, int characterId, String questId, QuestRulesDao.Rule rule)
      throws SQLException {
    String sql = "SELECT cycle FROM character_quest_reward_event "
        + "WHERE character_id=? AND quest_id=? AND event='ACCEPT' ORDER BY rowid DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, questId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          String acceptCycle = rs.getString(1);
          if (acceptCycle != null && !acceptCycle.isBlank()) {
            return acceptCycle;
          }
        }
      }
    }
    try {
      return QuestEligibilityRules.cycle(conn, characterId, rule);
    } catch (SQLException sqlEx) {
      throw sqlEx;
    } catch (Exception ex) {
      throw new SQLException("failed to resolve quest cycle", ex);
    }
  }

  private static String resolveRewardCycle(QuestRulesDao.Rule rule) {
    String category = rule.category() == null ? "" : rule.category().trim().toUpperCase(Locale.ROOT);
    boolean dailyOrRepeatable = rule.repeatCount() > 0
        || "DAILY".equals(category)
        || "LIMIT_DAILY".equals(category)
        || "REPEAT".equals(category);
    if (dailyOrRepeatable) {
      return DailyGrants.businessDay().toString();
    }
    if ("WEEKLY".equals(category)) {
      return DailyGrants.businessWeek(DailyGrants.businessDay()).toString();
    }
    return CYCLE_ONCE;
  }

  private static void verifyAcceptingItemEligibility(
      Connection conn, int characterId, QuestRulesDao.Rule rule, int[] failCode)
      throws SQLException {
    if (TradeModels.tableExists(conn, "character_quest")) {
      boolean active = exists(
          conn,
          "SELECT 1 FROM character_quest WHERE character_id=? AND quest_id=? "
              + "AND state IN ('ACCEPTED','COMPLETABLE') LIMIT 1",
          characterId, rule.id());
      requireWithCode(!active, failCode, FAIL_INVALID_REQUEST, "quest already active");
    }
    boolean blockCompleted = rule.repeatCount() <= 0 || isTruth(rule.accept().value("InacceptableWhenCompleted"));
    if (blockCompleted) {
      requireWithCode(
          !isQuestCompleted(conn, characterId, rule.id()),
          failCode, FAIL_INVALID_REQUEST, "quest already completed");
    }
    verifyCharacterLevelAndClass(conn, characterId, rule, failCode);
    verifyQuestDependencies(conn, characterId, rule.accept(), failCode);
  }

  private static void verifyCharacterLevelAndClass(
      Connection conn, int characterId, QuestRulesDao.Rule rule, int[] failCode)
      throws SQLException {
    int level;
    int classId;
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT level, class_id FROM game_character WHERE id=? LIMIT 1")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        requireWithCode(rs.next(), failCode, FAIL_INVALID_REQUEST, "character not found");
        level = rs.getInt(1);
        classId = rs.getInt(2);
      }
    }
    String levelRange = rule.accept().value("Level");
    if (levelRange != null && !levelRange.isBlank()) {
      double[] bounds = SdbSectorReader.parseVec(levelRange);
      boolean ok = bounds != null && bounds.length == 2 && bounds[0] <= bounds[1]
          && level >= bounds[0] && level <= bounds[1];
      requireWithCode(ok, failCode, FAIL_INVALID_REQUEST, "character level out of quest range");
    } else if (rule.level() > 0) {
      requireWithCode(level >= rule.level(), failCode, FAIL_INVALID_REQUEST, "character level too low");
    }
    List<String> classes = rule.accept().child("Classes").strings();
    if (!classes.isEmpty()) {
      String classCode = resolveClassCode(conn, classId);
      requireWithCode(
          classCode != null && classes.contains(classCode),
          failCode, FAIL_INVALID_REQUEST, "character class not eligible");
    }
  }

  private static void verifyQuestDependencies(
      Connection conn, int characterId, QuestRulesDao.Value accept, int[] failCode)
      throws SQLException {
    for (String prior : accept.child("PrecedingQuests").strings()) {
      requireWithCode(
          isQuestCompleted(conn, characterId, prior),
          failCode, FAIL_INVALID_REQUEST, "preceding quest not completed: " + prior);
    }
    List<String> anyPrior = accept.child("PrecedingQuestsTypeOr").strings();
    if (!anyPrior.isEmpty()) {
      boolean matched = false;
      for (String alt : anyPrior) {
        if (isQuestCompleted(conn, characterId, alt)) {
          matched = true;
          break;
        }
      }
      requireWithCode(matched, failCode, FAIL_INVALID_REQUEST, "preceding quest (or) not completed");
    }
    for (String exclusive : accept.child("InacceptableQuests").strings()) {
      requireWithCode(
          !isQuestActiveOrCompleted(conn, characterId, exclusive),
          failCode, FAIL_INVALID_REQUEST, "exclusive quest active or completed: " + exclusive);
    }
  }

  private static String resolveClassCode(Connection conn, int classId) throws SQLException {
    if (!TradeModels.tableExists(conn, "ClassInfo")) {
      return null;
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "SELECT Id FROM ClassInfo WHERE CAST(ClassType AS INTEGER)=? ORDER BY row_id LIMIT 1")) {
      ps.setInt(1, classId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static boolean isQuestCompleted(Connection conn, int characterId, String questId)
      throws SQLException {
    if (TradeModels.tableExists(conn, "character_quest")
        && exists(
            conn,
            "SELECT 1 FROM character_quest WHERE character_id=? AND quest_id=? AND state='COMPLETED' LIMIT 1",
            characterId, questId)) {
      return true;
    }
    return TradeModels.tableExists(conn, "character_quest_history")
        && exists(
            conn,
            "SELECT 1 FROM character_quest_history WHERE character_id=? AND quest_id=? LIMIT 1",
            characterId, questId);
  }

  private static boolean isQuestActiveOrCompleted(Connection conn, int characterId, String questId)
      throws SQLException {
    if (TradeModels.tableExists(conn, "character_quest")
        && exists(
            conn,
            "SELECT 1 FROM character_quest WHERE character_id=? AND quest_id=? "
                + "AND state IN ('ACCEPTED','COMPLETABLE','COMPLETED') LIMIT 1",
            characterId, questId)) {
      return true;
    }
    return TradeModels.tableExists(conn, "character_quest_history")
        && exists(
            conn,
            "SELECT 1 FROM character_quest_history WHERE character_id=? AND quest_id=? LIMIT 1",
            characterId, questId);
  }

  private static boolean isTruth(String raw) {
    return raw != null && ("true".equalsIgnoreCase(raw.trim()) || "1".equals(raw.trim()));
  }

  private static Map<String, String> computeMissingItems(
      Connection conn, int characterId, Map<String, String> items) throws SQLException {
    Map<String, String> missing = new LinkedHashMap<>();
    for (Map.Entry<String, String> entry : items.entrySet()) {
      int requiredQty = parsePositiveCount(entry.getValue());
      long held = readAccountWideItemCount(conn, characterId, entry.getKey());
      long deficit = requiredQty - held;
      if (deficit > 0) {
        missing.put(entry.getKey(), Long.toString(deficit));
      }
    }
    return missing;
  }

  private static void verifyNotExceedingPossession(
      Connection conn, int characterId, Map<String, String> items, int[] failCode)
      throws SQLException {
    for (Map.Entry<String, String> entry : items.entrySet()) {
      int requiredQty = parsePositiveCount(entry.getValue());
      requireWithCode(requiredQty > 0, failCode, FAIL_NO_ACCEPTING_ITEM, "invalid item quantity");
      long held = readAccountWideItemCount(conn, characterId, entry.getKey());
      requireWithCode(
          held < requiredQty, failCode, FAIL_POSSESSION_LIMIT_OR_FULL, "already holds accepting item");
    }
  }

  private static List<FeatureDb.InventoryChange> grantItemsMap(
      Connection conn, int characterId, Map<String, String> items, int[] failCode)
      throws SQLException {
    List<FeatureDb.InventoryChange> granted = new ArrayList<>();
    for (Map.Entry<String, String> entry : items.entrySet()) {
      int qty = parsePositiveCount(entry.getValue());
      requireWithCode(qty > 0, failCode, FAIL_INVALID_REQUEST, "invalid reward quantity");
      try {
        granted.addAll(RewardInventory.give(conn, characterId, entry.getKey(), qty));
      } catch (RewardInventory.Full full) {
        setFailCode(failCode, FAIL_POSSESSION_LIMIT_OR_FULL);
        throw new BusinessRejectionException("inventory full or possession limit exceeded");
      } catch (SQLException sqlEx) {
        throw sqlEx;
      } catch (Exception ex) {
        setFailCode(failCode, FAIL_INVALID_REQUEST);
        throw new BusinessRejectionException("reward item grant failed: " + entry.getKey());
      }
    }
    return granted;
  }

  private static boolean hasDailyPvpMatch(
      Connection conn, int characterId, long startSec, long endSec) throws SQLException {
    long startMs = startSec * 1000L;
    long endMs = endSec * 1000L;
    if (TradeModels.tableExists(conn, "pvp_match_history")) {
      return exists(
          conn,
          "SELECT 1 FROM pvp_match_history WHERE (winner_id=? OR loser_id=?) "
              + "AND ((settled_at>=? AND settled_at<?) OR (settled_at>=? AND settled_at<?)) LIMIT 1",
          characterId, characterId, startSec, endSec, startMs, endMs);
    }
    return TradeModels.tableExists(conn, "p12_pvp_match")
        && exists(
            conn,
            "SELECT 1 FROM p12_pvp_match WHERE character_id=? AND (wins + losses)>0 "
                + "AND ((updated_at>=? AND updated_at<?) OR (updated_at>=? AND updated_at<?)) LIMIT 1",
            characterId, startSec, endSec, startMs, endMs);
  }

  private static boolean tablesExist(Connection conn, String... tables) throws SQLException {
    for (String table : tables) {
      if (!TradeModels.tableExists(conn, table)) {
        return false;
      }
    }
    return true;
  }

  private static boolean hasCharacterRow(Connection conn, int characterId) throws SQLException {
    return TradeModels.tableExists(conn, "game_character")
        && exists(conn, "SELECT 1 FROM game_character WHERE id=?", characterId);
  }

  private static boolean isItemUsable(Connection conn, String itemId) throws SQLException {
    return tablesExist(conn, "ItemInfo", "inventory_tab_map", "character_inventory")
        && exists(
            conn,
            "SELECT 1 FROM ItemInfo i JOIN inventory_tab_map m ON m.code=i.InventoryTab "
                + "AND m.code<>'PENDING' WHERE i.Id=? LIMIT 1",
            itemId);
  }

  private static boolean insertQuestRewardReceipt(
      Connection conn, int characterId, String questId, String event, String cycle)
      throws SQLException {
    return executeUpdate(
        conn,
        "INSERT OR IGNORE INTO character_quest_reward_event"
            + "(character_id, quest_id, event, cycle, selected_item) VALUES (?, ?, ?, ?, '')",
        characterId, questId, event, cycle) == 1;
  }

  private static void upsertProgressionState(
      Connection conn, int characterId, String stateKey, String stateValue,
      int levelValue, long updatedAt) throws SQLException {
    executeUpdate(
        conn,
        "INSERT INTO p12_progression_state"
            + "(character_id, state_key, state_value, level_value, updated_at) VALUES (?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id, state_key) DO UPDATE SET state_value=excluded.state_value, "
            + "level_value=excluded.level_value, updated_at=excluded.updated_at",
        characterId, stateKey, stateValue, levelValue, updatedAt);
  }

  private static boolean exists(Connection conn, String sql, Object... params) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      bindParams(ps, params);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static int executeUpdate(Connection conn, String sql, Object... params)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      bindParams(ps, params);
      return ps.executeUpdate();
    }
  }

  private static void bindParams(PreparedStatement ps, Object... params) throws SQLException {
    for (int i = 0; i < params.length; i++) {
      ps.setObject(i + 1, params[i]);
    }
  }

  private static QuestRulesDao.Rule loadQuestRule(Connection conn, String questId) throws SQLException {
    try {
      return QuestRulesDao.find(conn, questId);
    } catch (SQLException sqlEx) {
      throw sqlEx;
    } catch (Exception ex) {
      throw new BusinessRejectionException("invalid quest definition xml: " + questId);
    }
  }

  private static long readAccountWideItemCount(Connection conn, int characterId, String itemId)
      throws SQLException {
    long accountId = requireCharacterAccountId(conn, characterId);
    String charFilter = accountCharactersSubquery(conn);
    long total = sumAccountBags(conn, accountId, characterId, itemId, charFilter);
    total = Math.addExact(total, sumAccountBanks(conn, accountId, characterId, itemId, charFilter));
    total = Math.addExact(total, sumAccountMailItems(conn, accountId, characterId, itemId, charFilter));
    total = Math.addExact(total, sumAccountEscrowItems(conn, accountId, characterId, itemId, charFilter));
    return Math.addExact(total, sumAccountAuctionItems(conn, accountId, characterId, itemId, charFilter));
  }

  private static long requireCharacterAccountId(Connection conn, int characterId)
      throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT account_id FROM game_character WHERE id=? LIMIT 1")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        SocialBody.require(rs.next(), "character not found");
        return rs.getLong(1);
      }
    }
  }

  private static String accountCharactersSubquery(Connection conn) throws SQLException {
    if (TradeModels.columnExists(conn, "game_character", "delete_at")) {
      return "(SELECT id FROM game_character WHERE (account_id=? AND delete_at IS NULL) OR id=?)";
    }
    return "(SELECT id FROM game_character WHERE account_id=? OR id=?)";
  }

  private static long sumAccountBags(
      Connection conn, long accountId, int characterId, String itemId, String charFilter)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "character_inventory")) {
      return 0L;
    }
    String sql = "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
        + "WHERE item_id=? AND character_id IN " + charFilter;
    return queryLong(conn, sql, itemId, accountId, characterId);
  }

  private static long sumAccountBanks(
      Connection conn, long accountId, int characterId, String itemId, String charFilter)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "p8_bank_item")) {
      return 0L;
    }
    String sql = "SELECT COALESCE(SUM(stack_count),0) FROM p8_bank_item "
        + "WHERE item_id=? AND ((category=0 AND owner_id IN " + charFilter
        + ") OR (category<>0 AND owner_id=?))";
    return queryLong(conn, sql, itemId, accountId, characterId, accountId);
  }

  private static long sumAccountMailItems(
      Connection conn, long accountId, int characterId, String itemId, String charFilter)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "track2_mail")) {
      return 0L;
    }
    long total = 0L;
    boolean hasAttachments = TradeModels.tableExists(conn, "mail_attachments");
    if (hasAttachments) {
      total = Math.addExact(
          total, sumHeldMailAttachments(conn, accountId, characterId, itemId, charFilter));
    }
    String excludeEscrowed = hasAttachments
        ? " AND NOT EXISTS (SELECT 1 FROM mail_attachments a WHERE a.mail_id=m.id AND a.state='HELD')"
        : "";
    String legacySql = "SELECT COALESCE(SUM(m.quantity),0) FROM track2_mail m "
        + "WHERE m.claimed=0 AND m.deleted=0 AND m.item=? AND m.owner IN " + charFilter
        + excludeEscrowed;
    return Math.addExact(total, queryLong(conn, legacySql, itemId, accountId, characterId));
  }

  private static long sumHeldMailAttachments(
      Connection conn, long accountId, int characterId, String itemId, String charFilter)
      throws SQLException {
    if (TradeModels.tableExists(conn, "mail_currency_meta")) {
      String sql = "SELECT COALESCE(SUM(a.stack_count),0) FROM mail_attachments a "
          + "JOIN track2_mail m ON m.id=a.mail_id "
          + "LEFT JOIN mail_currency_meta meta ON meta.mail_id=m.id "
          + "WHERE a.state='HELD' AND a.item_id=? "
          + "AND (m.owner IN " + charFilter + " OR meta.sender_id IN " + charFilter + ")";
      return queryLong(conn, sql, itemId, accountId, characterId, accountId, characterId);
    }
    String sql = "SELECT COALESCE(SUM(a.stack_count),0) FROM mail_attachments a "
        + "JOIN track2_mail m ON m.id=a.mail_id "
        + "WHERE a.state='HELD' AND a.item_id=? AND m.owner IN " + charFilter;
    return queryLong(conn, sql, itemId, accountId, characterId);
  }

  private static long sumAccountEscrowItems(
      Connection conn, long accountId, int characterId, String itemId, String charFilter)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "trade_escrow_items")) {
      return 0L;
    }
    String sql = "SELECT COALESCE(SUM(stack_count),0) FROM trade_escrow_items "
        + "WHERE state='HELD' AND item_id=? AND owner_id IN " + charFilter;
    return queryLong(conn, sql, itemId, accountId, characterId);
  }

  private static long sumAccountAuctionItems(
      Connection conn, long accountId, int characterId, String itemId, String charFilter)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "auction_listings")) {
      return 0L;
    }
    String sql = "SELECT COALESCE(SUM(stack_count),0) FROM auction_listings "
        + "WHERE status='ACTIVE' AND item_id=? AND seller_id IN " + charFilter;
    return queryLong(conn, sql, itemId, accountId, characterId);
  }

  private static long queryLong(Connection conn, String sql, Object... params)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      bindParams(ps, params);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static String parseSingleId(byte[] body) {
    PacketReader reader = new PacketReader(body);
    String value = readWStringId(reader);
    SocialBody.require(reader.remaining() == 0, "unexpected trailing bytes");
    return value;
  }

  private static void validateDailyPvpPayload(byte[] body) {
    if (body.length == 4) {
      SocialBody.require((int) new PacketReader(body).u32() >= 0, "negative daily pvp param");
      return;
    }
    parseSingleId(body);
  }

  private static String[] parseTeleportPayload(byte[] body) {
    PacketReader reader = new PacketReader(body);
    String questId = readWStringId(reader);
    String villageId = reader.remaining() > 0 ? readWStringId(reader) : "";
    SocialBody.require(reader.remaining() == 0, "unexpected trailing bytes in teleport");
    return new String[] {questId, villageId};
  }

  private static List<String> parseQuestIdList(byte[] body) {
    List<String> counted = tryParseCountPrefixedIds(body);
    if (counted != null) {
      return counted;
    }
    PacketReader reader = new PacketReader(body);
    List<String> ids = new ArrayList<>();
    while (reader.remaining() > 0 && ids.size() < MAX_EVENT_QUEST_IDS) {
      ids.add(readWStringId(reader));
    }
    SocialBody.require(!ids.isEmpty() && reader.remaining() == 0, "invalid event quest list");
    return ids;
  }

  private static List<String> tryParseCountPrefixedIds(byte[] body) {
    if (body.length < 6) {
      return null;
    }
    PacketReader reader = new PacketReader(body);
    long count = reader.u32();
    if (count <= 0L || count > MAX_EVENT_QUEST_IDS) {
      return null;
    }
    try {
      List<String> ids = new ArrayList<>((int) count);
      for (int i = 0; i < count; i++) {
        ids.add(readWStringId(reader));
      }
      return reader.remaining() == 0 ? ids : null;
    } catch (BusinessRejectionException notCountPrefixed) {
      return null;
    }
  }

  private static String readWStringId(PacketReader reader) {
    SocialBody.require(reader.remaining() >= 2, "missing wstring length");
    int units = reader.u16();
    SocialBody.require(units > 0 && reader.remaining() >= units * 2, "incomplete wstring");
    byte[] raw = reader.bytes((units - 1) * 2);
    SocialBody.require(reader.u16() == 0, "unterminated wstring");
    try {
      String text = StandardCharsets.UTF_16LE.newDecoder().decode(ByteBuffer.wrap(raw)).toString();
      SocialBody.require(text.indexOf(0) < 0, "embedded null in wstring");
      SocialBody.require(!text.isBlank() && text.equals(text.strip()), "blank or padded id");
      SocialBody.require(text.chars().noneMatch(Character::isISOControl), "control char in id");
      return text;
    } catch (CharacterCodingException malformed) {
      throw new BusinessRejectionException("malformed UTF-16LE wstring");
    }
  }

  private static int parsePositiveCount(String raw) {
    if (raw == null || raw.isBlank()) {
      return 0;
    }
    try {
      int value = Integer.parseInt(raw.trim());
      return value > 0 ? value : 0;
    } catch (NumberFormatException invalid) {
      return 0;
    }
  }

  private static void appendFailurePush(Map<String, Object> overrides, Packet pushPacket) {
    if (overrides == null || pushPacket == null) {
      return;
    }
    overrides.put(FAILURE_PUSH_PACKET_KEY, pushPacket);
    Object existing = overrides.get(WorldBossQueries.PUSH_PACKETS_KEY);
    if (existing instanceof List<?> existingList) {
      List<Object> combined = new ArrayList<>(existingList.size() + 1);
      combined.addAll(existingList);
      combined.add(pushPacket);
      overrides.put(WorldBossQueries.PUSH_PACKETS_KEY, combined);
      return;
    }
    overrides.put(WorldBossQueries.PUSH_PACKETS_KEY, List.of(pushPacket));
  }

  private static void setFailCode(int[] failCode, int code) {
    if (failCode != null) {
      failCode[0] = code;
    }
  }

  private static void requireWithCode(boolean valid, int[] failCode, int code, String reason) {
    if (!valid) {
      setFailCode(failCode, code);
      throw new BusinessRejectionException(reason);
    }
  }
}
