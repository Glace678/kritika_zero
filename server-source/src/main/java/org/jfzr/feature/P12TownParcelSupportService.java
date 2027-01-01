/* 【模块职责】处理城镇便利四条协议（0xC82A 包裹箱、0xE1A6 经验支援、0x1926 召唤准备、0x5018 道具召唤）。
 * 【上游入口与下游输出】由 P12InventoryTransformService 委托调用，按外部静态表在单事务内原子更新库存与独立业务表并同步 60812。
 * 【线程模型与不变量】所有库存扣减/发放与业务状态落库在单次 runAtomic 事务内完成；缺表或越界一律 fail-closed 回滚且零写入。
 * 【安全修改指南（供人类与轻量 AI 阅读）】严禁硬编码奖励表或修改 MailService/宠物分支；改动后运行 P12TownConvenienceRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.Function;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class P12TownParcelSupportService {
  public static final String RESOURCE_DIR_PROP = "jfzr.resource.dir";
  public static final String PARCEL_BOX_TABLE_FILE = "parcel_box_items.tsv";
  public static final String EXP_SUPPORT_TABLE_FILE = "exp_support_rewards.tsv";
  public static final String SUMMON_NPC_TABLE_FILE = "summon_npc_items.tsv";
  public static final int S2C_EXP_SUPPORT_COUNT_CHANGED = 0x5B62;
  public static final int S2C_SYNC_EXP_SUPPORT_INFO = 0xFF30;
  public static final int S2C_SUMMON_NPC_BY_ITEM = 0xD66C;
  public static final String SUMMON_NPC_PUSH_KEY = "_p12SummonNpcPush";
  public static final String EXP_SUPPORT_COUNT_PUSH_KEY = "_p12ExpSupportCountPush";
  public static final String EXP_SUPPORT_SYNC_PUSH_KEY = "_p12ExpSupportSyncPush";

  private static final Logger log = LoggerFactory.getLogger(P12TownParcelSupportService.class);
  private static final String SUB_PATH_PREFIX = "Common/Database";
  private static final WeakHashMap<Database, SchemaGuard> SCHEMA_GUARDS = new WeakHashMap<>();

  private static final String EXP_SUPPORT_STATE_DDL =
      "CREATE TABLE IF NOT EXISTS p12_exp_support_state ("
          + "character_id INTEGER PRIMARY KEY, point INTEGER NOT NULL DEFAULT 0, "
          + "received_count INTEGER NOT NULL DEFAULT 0, receivable_count INTEGER NOT NULL DEFAULT 0, "
          + "updated_at INTEGER NOT NULL DEFAULT 0)";

  private static final String[] SCHEMA_DDLS = {
    "CREATE TABLE IF NOT EXISTS p12_parcel_box_log ("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
        + "target_player TEXT NOT NULL, tab_index INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
        + "item_id TEXT NOT NULL, sent_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS p12_parcel_box_delivery ("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
        + "target_character_id INTEGER NOT NULL, target_player TEXT NOT NULL, "
        + "item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0, "
        + "stack_count INTEGER NOT NULL, granted_uid INTEGER NOT NULL, "
        + "delivered_at INTEGER NOT NULL)",
    EXP_SUPPORT_STATE_DDL,
    "CREATE TABLE IF NOT EXISTS p12_npc_summon_state ("
        + "character_id INTEGER PRIMARY KEY, prepared_tab INTEGER NOT NULL DEFAULT -1, "
        + "prepared_slot INTEGER NOT NULL DEFAULT -1, prepared_item_id TEXT NOT NULL DEFAULT '', "
        + "prepared_npc_id TEXT NOT NULL DEFAULT '', summon_count INTEGER NOT NULL DEFAULT 0, "
        + "last_npc_id TEXT NOT NULL DEFAULT '', updated_at INTEGER NOT NULL DEFAULT 0)",
    "CREATE TABLE IF NOT EXISTS p12_npc_summon_daily ("
        + "character_id INTEGER NOT NULL, npc_id TEXT NOT NULL, day_key TEXT NOT NULL, "
        + "summon_count INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, "
        + "PRIMARY KEY (character_id, npc_id, day_key))",
    "CREATE TABLE IF NOT EXISTS p12_npc_summon_instance ("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
        + "npc_id TEXT NOT NULL, item_id TEXT NOT NULL, day_key TEXT NOT NULL, "
        + "daily_seq INTEGER NOT NULL, revive_limit INTEGER NOT NULL, "
        + "summoned_at INTEGER NOT NULL)"
  };

  private static volatile CachedTable<String, ParcelBoxRule> parcelCache;
  private static volatile CachedTable<Integer, ExpSupportRule> expSupportCache;
  private static volatile CachedTable<String, SummonNpcRule> summonNpcCache;

  private P12TownParcelSupportService() {}

  private enum TableMode { ISOLATED_COMPAT, MISSING_FAIL_CLOSED, STOCK_AUTHORITATIVE }

  private record CachedTable<K, V>(Path path, long mtimeMillis, Map<K, V> entries) {}
  private record ParcelBoxRule(String itemId, int consumeCount) {}
  private record ExpSupportRule(
      int stepIndex, String rewardItemId, int rewardCount, int targetTab, long expAmount) {}
  private record SummonNpcRule(String itemId, String npcId, int maxChallengeCount, int reviveLimitCount) {}
  private record ItemMeta(long rowId, String grade) {}
  private record SlotItem(long rowId, String itemId, int stackCount, int tab) {}
  private record ParcelRequest(String targetPlayer, int tabIndex, int slotIndex, boolean valid) {}
  private record SlotRequest(int tabIndex, int slotIndex, boolean present, boolean valid) {}
  private record SummonSnapshot(int prepTab, int prepSlot, String prepItemId, int summonCount) {}
  private record ParcelCommit(
      P12StockSaveBridge.InventorySlotSync senderSync,
      P12StockSaveBridge.TargetInventorySlotSync recipientSync) {}
  private record ExpSupportCommit(
      long point,
      int received,
      int receivable,
      P12StockSaveBridge.InventorySlotSync sync,
      CharacterProgressionDao.Change expChange) {}
  private record SummonCommit(int tab, int slot, int remainingChallenge, int reviveLimit, String npcId) {}

  private static final class SchemaGuard {
    private volatile boolean committed;

    void ensure(P12WaveStateDao stateDao) {
      if (committed) {
        return;
      }
      synchronized (this) {
        if (committed) {
          return;
        }
        stateDao.runAtomic(true, conn -> {
          try (Statement stmt = conn.createStatement()) {
            for (String ddl : SCHEMA_DDLS) {
              stmt.execute(ddl);
            }
          }
          return null;
        });
        committed = true;
      }
    }
  }

  public static void ensureSchema(P12WaveStateDao stateDao) {
    if (stateDao == null || stateDao.database() == null) {
      return;
    }
    SchemaGuard guard;
    synchronized (SCHEMA_GUARDS) {
      guard = SCHEMA_GUARDS.computeIfAbsent(stateDao.database(), ignored -> new SchemaGuard());
    }
    guard.ensure(stateDao);
  }

  static void recordExpSupportProgressInTx(
      Connection conn, int characterId, long pointDelta, int receivableDelta, long nowMillis)
      throws SQLException {
    if (conn == null || characterId <= 0 || pointDelta < 0L || receivableDelta < 0) {
      throw new BusinessRejectionException("Invalid exp support progress delta");
    }
    if (pointDelta == 0L && receivableDelta == 0) {
      return;
    }
    if (!TradeModels.tableExists(conn, "p12_exp_support_state")) {
      try (Statement stmt = conn.createStatement()) {
        stmt.execute(EXP_SUPPORT_STATE_DDL);
      }
    }
    String sql =
        "INSERT INTO p12_exp_support_state "
            + "(character_id, point, received_count, receivable_count, updated_at) "
            + "VALUES (?, ?, 0, ?, ?) ON CONFLICT(character_id) DO UPDATE SET "
            + "point = point + excluded.point, "
            + "receivable_count = receivable_count + excluded.receivable_count, "
            + "updated_at = excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setLong(2, pointDelta);
      ps.setInt(3, receivableDelta);
      ps.setLong(4, nowMillis);
      ps.executeUpdate();
    }
  }

  static void handleSendParcelBox(
      P12WaveStateDao stateDao, int characterId, Session session, Packet packet, Map<String, Object> overrides) {
    ParcelRequest req = decodeParcelRequest(packet == null ? null : packet.body());
    overrides.put("PlayerId", req.valid() ? req.targetPlayer() : resolvePlayerId(stateDao, characterId, session));
    TableMode mode = prepareMode(stateDao, session);
    if (mode == TableMode.ISOLATED_COMPAT) {
      overrides.put("Result", 0);
      return;
    }
    if (mode != TableMode.STOCK_AUTHORITATIVE || characterId <= 0 || !req.valid()) {
      overrides.put("Result", 1);
      return;
    }
    try {
      ParcelCommit commit =
          stateDao.runAtomic(true, conn -> sendParcelInTx(conn, characterId, req, System.currentTimeMillis()));
      overrides.put("Result", 0);
      overrides.put(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY, List.of(commit.senderSync()));
      overrides.put(P12StockSaveBridge.STOCK_TARGET_INVENTORY_SYNC_KEY, List.of(commit.recipientSync()));
    } catch (BusinessRejectionException rejected) {
      log.debug("[town-parcel] Rejected characterId={}: {}", characterId, rejected.getMessage());
      overrides.put("Result", 1);
    }
  }

  static void handleRequestExpSupportItem(
      P12WaveStateDao stateDao, int characterId, Session session, Packet packet, Map<String, Object> overrides) {
    TableMode mode = prepareMode(stateDao, session);
    if (mode == TableMode.ISOLATED_COMPAT) {
      overrides.put("Result", 0);
      overrides.put("RewardReceivedCount", 0L);
      overrides.put("RewardReceivableCount", 0L);
      return;
    }
    if (mode != TableMode.STOCK_AUTHORITATIVE || characterId <= 0) {
      overrides.put("Result", 1);
      overrides.put("RewardReceivedCount", 0L);
      overrides.put("RewardReceivableCount", 0L);
      return;
    }
    try {
      ExpSupportCommit res =
          stateDao.runAtomic(true, conn -> claimExpSupportInTx(conn, characterId, System.currentTimeMillis()));
      overrides.put("Result", 0);
      overrides.put("RewardReceivedCount", (long) res.received());
      overrides.put("RewardReceivableCount", (long) res.receivable());
      overrides.put(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY, List.of(res.sync()));
      if (res.expChange() != null && res.expChange().applied()) {
        overrides.put(P12StockSaveBridge.PROGRESSION_SYNC_KEY, res.expChange());
      }
      overrides.put(EXP_SUPPORT_COUNT_PUSH_KEY, buildExpSupportCountChangedPush(res.receivable()));
      overrides.put(EXP_SUPPORT_SYNC_PUSH_KEY, buildSyncExpSupportInfoPush(res.point(), res.received(), res.receivable()));
    } catch (BusinessRejectionException rejected) {
      log.debug("[town-exp] Rejected characterId={}: {}", characterId, rejected.getMessage());
      long[] counts = loadExpSupportCounts(stateDao, characterId);
      overrides.put("Result", 1);
      overrides.put("RewardReceivedCount", counts[0]);
      overrides.put("RewardReceivableCount", counts[1]);
    }
  }

  static void handleSummonNpcPrepare(
      P12WaveStateDao stateDao, int characterId, Session session, Packet packet, Map<String, Object> overrides) {
    SlotRequest req = decodeSlotRequest(packet == null ? null : packet.body());
    overrides.put("PlayerId", resolvePlayerId(stateDao, characterId, session));
    overrides.put("TabIndex", req.tabIndex());
    overrides.put("SlotIndex", req.slotIndex());
    TableMode mode = prepareMode(stateDao, session);
    if (mode == TableMode.ISOLATED_COMPAT) {
      overrides.put("Result", 0);
      return;
    }
    if (mode != TableMode.STOCK_AUTHORITATIVE || characterId <= 0 || !req.present() || !req.valid()) {
      overrides.put("Result", 1);
      return;
    }
    try {
      stateDao.runAtomic(true, conn -> prepareSummonInTx(conn, characterId, req, System.currentTimeMillis()));
      overrides.put("Result", 0);
    } catch (BusinessRejectionException rejected) {
      log.debug("[town-summon-prep] Rejected characterId={}: {}", characterId, rejected.getMessage());
      overrides.put("Result", 1);
    }
  }

  static void handleSummonNpcByItem(
      P12WaveStateDao stateDao, int characterId, Session session, Packet packet, Map<String, Object> overrides) {
    SlotRequest req = decodeSlotRequest(packet == null ? null : packet.body());
    TableMode mode = prepareMode(stateDao, session);
    if (mode == TableMode.ISOLATED_COMPAT) {
      overrides.put("Result", 0);
      return;
    }
    if (mode != TableMode.STOCK_AUTHORITATIVE || characterId <= 0 || (req.present() && !req.valid())) {
      overrides.put("Result", 1);
      putSummonFailurePush(stateDao, characterId, session, overrides);
      return;
    }
    try {
      SummonCommit res =
          stateDao.runAtomic(true, conn -> summonNpcInTx(conn, characterId, req, System.currentTimeMillis()));
      String playerId = resolvePlayerId(stateDao, characterId, session);
      overrides.put("Result", 0);
      overrides.put(
          P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY,
          List.of(new P12StockSaveBridge.InventorySlotSync(res.tab(), res.slot(), 0)));
      overrides.put(
          SUMMON_NPC_PUSH_KEY,
          buildSummonNpcByItemPush(0, res.remainingChallenge(), res.reviveLimit(), playerId, res.npcId()));
    } catch (BusinessRejectionException rejected) {
      log.debug("[town-summon] Rejected characterId={}: {}", characterId, rejected.getMessage());
      overrides.put("Result", 1);
      putSummonFailurePush(stateDao, characterId, session, overrides);
    }
  }

  private static void putSummonFailurePush(
      P12WaveStateDao stateDao, int characterId, Session session, Map<String, Object> overrides) {
    if (session == null
        || session.channel() == null
        || !session.villageEntry()
        || session.characterId() <= 0
        || session.combatPlayerHp() <= 0.0) {
      return;
    }
    String playerId = resolvePlayerId(stateDao, characterId, session);
    overrides.put(SUMMON_NPC_PUSH_KEY, buildSummonNpcByItemPush(1, 0L, 0L, playerId, ""));
  }

  public static Packet buildExpSupportCountChangedPush(long newRewardReceivableCount) {
    LinkedHashMap<String, Object> values = new LinkedHashMap<>();
    values.put("NewRewardReceivableCount", Math.max(0L, newRewardReceivableCount));
    return P12BinaryWireCodec.encodeS2c(S2C_EXP_SUPPORT_COUNT_CHANGED, values);
  }

  public static Packet buildSyncExpSupportInfoPush(
      long point, long rewardReceivedCount, long rewardReceivableCount) {
    LinkedHashMap<String, Object> values = new LinkedHashMap<>();
    values.put("Point", Math.max(0L, point));
    values.put("RewardReceivedCount", Math.max(0L, rewardReceivedCount));
    values.put("RewardReceivableCount", Math.max(0L, rewardReceivableCount));
    return P12BinaryWireCodec.encodeS2c(S2C_SYNC_EXP_SUPPORT_INFO, values);
  }

  public static Packet buildSummonNpcByItemPush(
      int result, long remainingChallengeCount, long reviveLimitCount, String playerId, String npcId) {
    LinkedHashMap<String, Object> values = new LinkedHashMap<>();
    values.put("Result", result);
    values.put("RemainingChallengeCount", Math.max(0L, remainingChallengeCount));
    values.put("NpcSummonStageReviveLimitCount", Math.max(0L, reviveLimitCount));
    values.put("PlayerId", playerId == null ? "" : playerId);
    values.put("NpcId", npcId == null ? "" : npcId);
    return P12BinaryWireCodec.encodeS2c(S2C_SUMMON_NPC_BY_ITEM, values);
  }

  private static ParcelCommit sendParcelInTx(
      Connection conn, int characterId, ParcelRequest req, long nowMillis) throws SQLException {
    requireCharacterExists(conn, characterId);
    int targetCharacterId = resolveTargetCharacterIdInTx(conn, characterId, req.targetPlayer());
    SlotItem slot = requireInventorySlot(conn, characterId, req.tabIndex(), req.slotIndex());
    ParcelBoxRule rule = loadParcelRules().get(slot.itemId());
    if (rule == null || slot.stackCount() < rule.consumeCount()) {
      throw new BusinessRejectionException("Parcel box rule missing or insufficient stack: " + slot.itemId());
    }
    validateParcelItemEligibleInTx(conn, slot);
    ItemMeta meta = resolveItemMetaInTx(conn, slot.itemId());
    deductSlotInTx(conn, characterId, slot, rule.consumeCount());
    var granted = StockInventoryTransactions.grantInventoryItemWithSlotInTx(
        conn, targetCharacterId, slot.itemId(), meta.rowId(), meta.grade(), rule.consumeCount(), slot.tab(), 0);
    persistParcelDeliveryInTx(conn, characterId, targetCharacterId, req, slot, meta, rule, granted.uid(), nowMillis);
    var senderSync = new P12StockSaveBridge.InventorySlotSync(slot.tab(), req.slotIndex(), 0);
    var recipientSync = new P12StockSaveBridge.TargetInventorySlotSync(
        targetCharacterId,
        new P12StockSaveBridge.InventorySlotSync(granted.tab(), granted.slot(), rule.consumeCount()));
    return new ParcelCommit(senderSync, recipientSync);
  }

  private static void validateParcelItemEligibleInTx(Connection conn, SlotItem slot)
      throws SQLException {
    validateNotExpiredInTx(conn, slot);
    validateNotInstanceBoundInTx(conn, slot);
    validateItemInfoBindTypeInTx(conn, slot.itemId());
  }

  private static void validateNotExpiredInTx(Connection conn, SlotItem slot) throws SQLException {
    if (!TradeModels.columnExists(conn, "character_inventory", "expire_time")) {
      return;
    }
    String sql =
        "SELECT CASE WHEN COALESCE(trim(expire_time), '') = '' THEN 0 "
            + "WHEN julianday(expire_time) > julianday('now') THEN 0 ELSE 1 END "
            + "FROM character_inventory WHERE id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, slot.rowId());
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next() && rs.getInt(1) != 0) {
          throw new BusinessRejectionException("Expired item cannot be sent by parcel: " + slot.itemId());
        }
      }
    }
  }

  private static void validateNotInstanceBoundInTx(Connection conn, SlotItem slot) throws SQLException {
    if (!TradeModels.columnExists(conn, "character_inventory", "is_bound")) {
      return;
    }
    String sql = "SELECT COALESCE(is_bound, 0) FROM character_inventory WHERE id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, slot.rowId());
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next() && rs.getInt(1) != 0) {
          throw new BusinessRejectionException("Bound item instance cannot be sent by parcel: " + slot.itemId());
        }
      }
    }
  }

  private static void validateItemInfoBindTypeInTx(Connection conn, String itemId) throws SQLException {
    if (!TradeModels.tableExists(conn, "ItemInfo")
        || !TradeModels.columnExists(conn, "ItemInfo", "BindType")) {
      return;
    }
    String sql = "SELECT BindType FROM ItemInfo WHERE Id = ? ORDER BY row_id LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return;
        }
        String bindType = rs.getString(1);
        if (!isParcelBindTypeAllowed(bindType)) {
          throw new BusinessRejectionException("Item BindType forbids parcel transfer: " + itemId + " (" + bindType + ")");
        }
      }
    }
  }

  private static boolean isParcelBindTypeAllowed(String bindType) {
    if (bindType == null || bindType.isBlank()) {
      return false;
    }
    String normalized = bindType.trim();
    return "NONE".equalsIgnoreCase(normalized) || "BIND_ON_EQUIP".equalsIgnoreCase(normalized);
  }

  private static int resolveTargetCharacterIdInTx(
      Connection conn, int senderId, String targetName) throws SQLException {
    boolean hasDeleteAt = TradeModels.columnExists(conn, "game_character", "delete_at");
    String sql = hasDeleteAt
        ? "SELECT id FROM game_character WHERE name = ? AND delete_at IS NULL LIMIT 1"
        : "SELECT id FROM game_character WHERE name = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, targetName);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("Target character not found: " + targetName);
        }
        int targetId = rs.getInt(1);
        if (targetId <= 0 || targetId == senderId) {
          throw new BusinessRejectionException("Invalid parcel target character: " + targetId);
        }
        return targetId;
      }
    }
  }

  private static ItemMeta resolveItemMetaInTx(Connection conn, String itemId) throws SQLException {
    if (!TradeModels.tableExists(conn, "ItemInfo")) {
      return new ItemMeta(0L, "NORMAL");
    }
    boolean hasGrade = TradeModels.columnExists(conn, "ItemInfo", "Grade");
    String sql = hasGrade
        ? "SELECT row_id, Grade FROM ItemInfo WHERE Id = ? ORDER BY row_id LIMIT 1"
        : "SELECT row_id, 'NORMAL' FROM ItemInfo WHERE Id = ? ORDER BY row_id LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new ItemMeta(0L, "NORMAL");
        }
        long rowId = Math.max(0L, rs.getLong(1));
        String grade = rs.getString(2);
        String resolvedGrade = (grade == null || grade.isBlank()) ? "NORMAL" : grade.trim();
        return new ItemMeta(rowId, resolvedGrade);
      }
    }
  }

  private static void persistParcelDeliveryInTx(
      Connection conn,
      int characterId,
      int targetCharacterId,
      ParcelRequest req,
      SlotItem slot,
      ItemMeta meta,
      ParcelBoxRule rule,
      long grantedUid,
      long nowMillis)
      throws SQLException {
    String logSql = "INSERT INTO p12_parcel_box_log "
        + "(character_id, target_player, tab_index, slot_index, item_id, sent_at) VALUES (?, ?, ?, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(logSql)) {
      ps.setInt(1, characterId);
      ps.setString(2, req.targetPlayer());
      ps.setInt(3, slot.tab());
      ps.setInt(4, req.slotIndex());
      ps.setString(5, slot.itemId());
      ps.setLong(6, nowMillis);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("Failed to persist parcel box log");
      }
    }
    String deliverySql = "INSERT INTO p12_parcel_box_delivery "
        + "(character_id, target_character_id, target_player, item_id, item_row_id, "
        + "stack_count, granted_uid, delivered_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(deliverySql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, targetCharacterId);
      ps.setString(3, req.targetPlayer());
      ps.setString(4, slot.itemId());
      ps.setLong(5, meta.rowId());
      ps.setInt(6, rule.consumeCount());
      ps.setLong(7, grantedUid);
      ps.setLong(8, nowMillis);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("Failed to persist parcel box delivery");
      }
    }
  }

  private static ExpSupportCommit claimExpSupportInTx(
      Connection conn, int characterId, long nowMillis) throws SQLException {
    requireCharacterExists(conn, characterId);
    Map<Integer, ExpSupportRule> rules = loadExpSupportRules();
    long[] state = loadExpSupportRowInTx(conn, characterId);
    int received = (int) state[1];
    int receivable = (int) state[2];
    if (rules.isEmpty() || receivable <= 0) {
      throw new BusinessRejectionException("Missing exp support table or zero receivable count");
    }
    ExpSupportRule rule = rules.get(received + 1);
    if (rule == null) {
      throw new BusinessRejectionException("Missing exp support rule for step " + (received + 1));
    }
    ItemMeta meta = resolveItemMetaInTx(conn, rule.rewardItemId());
    var granted = StockInventoryTransactions.grantInventoryItemWithSlotInTx(
        conn, characterId, rule.rewardItemId(), meta.rowId(), meta.grade(), rule.rewardCount(), rule.targetTab(), 0);
    String sql = "UPDATE p12_exp_support_state SET received_count = ?, receivable_count = ?, updated_at = ? "
        + "WHERE character_id = ? AND receivable_count >= 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, received + 1);
      ps.setInt(2, receivable - 1);
      ps.setLong(3, nowMillis);
      ps.setInt(4, characterId);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("Concurrent exp support update");
      }
    }
    CharacterProgressionDao.Change expChange = null;
    if (rule.expAmount() > 0L) {
      expChange = StageGradedRewardExp.applyInTx(
          conn, characterId, "exp_support", rule.stepIndex(), rule.expAmount());
    }
    var sync = new P12StockSaveBridge.InventorySlotSync(granted.tab(), granted.slot(), rule.rewardCount());
    return new ExpSupportCommit(state[0], received + 1, receivable - 1, sync, expChange);
  }

  private static Void prepareSummonInTx(
      Connection conn, int characterId, SlotRequest req, long nowMillis) throws SQLException {
    requireCharacterExists(conn, characterId);
    SlotItem slot = requireInventorySlot(conn, characterId, req.tabIndex(), req.slotIndex());
    SummonNpcRule rule = loadSummonNpcRules().get(slot.itemId());
    if (rule == null) {
      throw new BusinessRejectionException("Missing summon NPC rule for item: " + slot.itemId());
    }
    String sql = "INSERT INTO p12_npc_summon_state "
        + "(character_id, prepared_tab, prepared_slot, prepared_item_id, prepared_npc_id, updated_at) "
        + "VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT(character_id) DO UPDATE SET "
        + "prepared_tab = excluded.prepared_tab, prepared_slot = excluded.prepared_slot, "
        + "prepared_item_id = excluded.prepared_item_id, prepared_npc_id = excluded.prepared_npc_id, "
        + "updated_at = excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, slot.tab());
      ps.setInt(3, req.slotIndex());
      ps.setString(4, slot.itemId());
      ps.setString(5, rule.npcId());
      ps.setLong(6, nowMillis);
      ps.executeUpdate();
    }
    return null;
  }

  private static SummonCommit summonNpcInTx(
      Connection conn, int characterId, SlotRequest req, long nowMillis) throws SQLException {
    requireCharacterExists(conn, characterId);
    SummonSnapshot snap = loadSummonSnapshotInTx(conn, characterId);
    int tab = req.present() ? req.tabIndex() : snap.prepTab();
    int slotIndex = req.present() ? req.slotIndex() : snap.prepSlot();
    if (tab < 0 || slotIndex < 0) {
      throw new BusinessRejectionException("No summon NPC slot or prepared snapshot");
    }
    SlotItem slot = requireInventorySlot(conn, characterId, tab, slotIndex);
    if (!req.present() && !snap.prepItemId().isEmpty() && !snap.prepItemId().equals(slot.itemId())) {
      throw new BusinessRejectionException("Prepared summon item changed in slot");
    }
    SummonNpcRule rule = loadSummonNpcRules().get(slot.itemId());
    if (rule == null) {
      throw new BusinessRejectionException("Missing summon NPC rule for item: " + slot.itemId());
    }
    String dayKey = dayKeyFor(nowMillis);
    int dailyCount = loadDailySummonCountInTx(conn, characterId, rule.npcId(), dayKey);
    if (dailyCount >= rule.maxChallengeCount()) {
      throw new BusinessRejectionException("Daily summon challenge limit reached for npc: " + rule.npcId());
    }
    deductSlotInTx(conn, characterId, slot, 1);
    int nextDailyCount = dailyCount + 1;
    int nextTotalCount = snap.summonCount() + 1;
    persistDailySummonCountInTx(conn, characterId, rule.npcId(), dayKey, nextDailyCount, nowMillis);
    persistSummonInstanceInTx(conn, characterId, rule, slot.itemId(), dayKey, nextDailyCount, nowMillis);
    persistSummonCommitInTx(conn, characterId, nextTotalCount, rule.npcId(), nowMillis);
    return new SummonCommit(
        slot.tab(), slotIndex, Math.max(0, rule.maxChallengeCount() - nextDailyCount), rule.reviveLimitCount(), rule.npcId());
  }

  private static String dayKeyFor(long nowMillis) {
    return Instant.ofEpochMilli(nowMillis).atZone(ZoneId.systemDefault()).toLocalDate().toString();
  }

  private static int loadDailySummonCountInTx(
      Connection conn, int characterId, String npcId, String dayKey) throws SQLException {
    String sql = "SELECT summon_count FROM p12_npc_summon_daily "
        + "WHERE character_id = ? AND npc_id = ? AND day_key = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, npcId);
      ps.setString(3, dayKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Math.max(0, rs.getInt(1)) : 0;
      }
    }
  }

  private static void persistDailySummonCountInTx(
      Connection conn, int characterId, String npcId, String dayKey, int nextCount, long nowMillis)
      throws SQLException {
    String sql = "INSERT INTO p12_npc_summon_daily "
        + "(character_id, npc_id, day_key, summon_count, updated_at) VALUES (?, ?, ?, ?, ?) "
        + "ON CONFLICT(character_id, npc_id, day_key) DO UPDATE SET "
        + "summon_count = excluded.summon_count, updated_at = excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, npcId);
      ps.setString(3, dayKey);
      ps.setInt(4, nextCount);
      ps.setLong(5, nowMillis);
      ps.executeUpdate();
    }
  }

  private static void persistSummonInstanceInTx(
      Connection conn,
      int characterId,
      SummonNpcRule rule,
      String itemId,
      String dayKey,
      int dailySeq,
      long nowMillis)
      throws SQLException {
    String sql = "INSERT INTO p12_npc_summon_instance "
        + "(character_id, npc_id, item_id, day_key, daily_seq, revive_limit, summoned_at) "
        + "VALUES (?, ?, ?, ?, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, rule.npcId());
      ps.setString(3, itemId);
      ps.setString(4, dayKey);
      ps.setInt(5, dailySeq);
      ps.setInt(6, rule.reviveLimitCount());
      ps.setLong(7, nowMillis);
      ps.executeUpdate();
    }
  }

  private static SummonSnapshot loadSummonSnapshotInTx(Connection conn, int characterId) throws SQLException {
    String sql = "SELECT prepared_tab, prepared_slot, prepared_item_id, summon_count "
        + "FROM p12_npc_summon_state WHERE character_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new SummonSnapshot(-1, -1, "", 0);
        }
        String itemId = rs.getString(3);
        return new SummonSnapshot(rs.getInt(1), rs.getInt(2), itemId == null ? "" : itemId, rs.getInt(4));
      }
    }
  }

  private static void persistSummonCommitInTx(
      Connection conn, int characterId, int nextCount, String npcId, long nowMillis) throws SQLException {
    String sql = "INSERT INTO p12_npc_summon_state "
        + "(character_id, prepared_tab, prepared_slot, prepared_item_id, prepared_npc_id, "
        + "summon_count, last_npc_id, updated_at) VALUES (?, -1, -1, '', '', ?, ?, ?) "
        + "ON CONFLICT(character_id) DO UPDATE SET prepared_tab = -1, prepared_slot = -1, "
        + "prepared_item_id = '', prepared_npc_id = '', summon_count = excluded.summon_count, "
        + "last_npc_id = excluded.last_npc_id, updated_at = excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, nextCount);
      ps.setString(3, npcId);
      ps.setLong(4, nowMillis);
      ps.executeUpdate();
    }
  }

  private static TableMode prepareMode(P12WaveStateDao stateDao, Session session) {
    if (stateDao == null || stateDao.database() == null) {
      return TableMode.MISSING_FAIL_CLOSED;
    }
    boolean liveSession = session != null && session.channel() != null;
    TableMode mode = stateDao.runRead(conn -> {
      boolean hasChar = TradeModels.tableExists(conn, "game_character");
      boolean hasInv = TradeModels.tableExists(conn, "character_inventory");
      if (!hasChar && !hasInv) {
        return liveSession ? TableMode.MISSING_FAIL_CLOSED : TableMode.ISOLATED_COMPAT;
      }
      return (hasChar && hasInv) ? TableMode.STOCK_AUTHORITATIVE : TableMode.MISSING_FAIL_CLOSED;
    });
    if (mode == TableMode.STOCK_AUTHORITATIVE) {
      ensureSchema(stateDao);
    }
    return mode;
  }

  private static void requireCharacterExists(Connection conn, int characterId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM game_character WHERE id = ? LIMIT 1")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("Unknown character: " + characterId);
        }
      }
    }
  }

  private static SlotItem requireInventorySlot(
      Connection conn, int characterId, int tabIndex, int slotIndex) throws SQLException {
    boolean hasTab = StockLedgerRows.hasColumn(conn, "character_inventory", "tab");
    String sql = hasTab
        ? "SELECT id, item_id, stack_count, tab FROM character_inventory "
            + "WHERE character_id = ? AND tab = ? AND slot_index = ? AND equipped = 0 LIMIT 2"
        : "SELECT id, item_id, stack_count, 0 FROM character_inventory "
            + "WHERE character_id = ? AND slot_index = ? AND equipped = 0 LIMIT 2";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, hasTab ? tabIndex : slotIndex);
      if (hasTab) {
        ps.setInt(3, slotIndex);
      }
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("No unequipped item at tab=" + tabIndex + ", slot=" + slotIndex);
        }
        long rowId = rs.getLong(1);
        String itemId = rs.getString(2);
        int stack = rs.getInt(3);
        int tab = rs.getInt(4);
        if (itemId == null || itemId.isBlank() || stack <= 0 || rs.next()) {
          throw new BusinessRejectionException("Invalid or ambiguous inventory slot");
        }
        return new SlotItem(rowId, itemId.trim(), stack, tab);
      }
    }
  }

  private static void deductSlotInTx(Connection conn, int characterId, SlotItem slot, int take) throws SQLException {
    String sql = take < slot.stackCount()
        ? "UPDATE character_inventory SET stack_count = stack_count - ? "
            + "WHERE id = ? AND character_id = ? AND equipped = 0 AND stack_count >= ?"
        : "DELETE FROM character_inventory "
            + "WHERE id = ? AND character_id = ? AND equipped = 0 AND stack_count = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      if (take < slot.stackCount()) {
        ps.setInt(1, take);
        ps.setLong(2, slot.rowId());
        ps.setInt(3, characterId);
        ps.setInt(4, take);
      } else {
        ps.setLong(1, slot.rowId());
        ps.setInt(2, characterId);
        ps.setInt(3, slot.stackCount());
      }
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("Concurrent inventory mutation on row " + slot.rowId());
      }
    }
  }

  private static long[] loadExpSupportRowInTx(Connection conn, int characterId) throws SQLException {
    String sql = "SELECT point, received_count, receivable_count FROM p12_exp_support_state WHERE character_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new long[] {rs.getLong(1), rs.getLong(2), rs.getLong(3)} : new long[] {0L, 0L, 0L};
      }
    }
  }

  private static long[] loadExpSupportCounts(P12WaveStateDao stateDao, int characterId) {
    return stateDao.runRead(conn -> {
      long[] row = loadExpSupportRowInTx(conn, characterId);
      return new long[] {row[1], row[2]};
    });
  }

  private static String resolvePlayerId(P12WaveStateDao stateDao, int characterId, Session session) {
    String stockName = P12StockSaveBridge.resolveCharacterName(stateDao, characterId);
    if (!stockName.isEmpty()) {
      return stockName;
    }
    return session != null && session.account() != null ? session.account() : "";
  }

  private static ParcelRequest decodeParcelRequest(byte[] body) {
    if (body == null || body.length < 10) {
      return new ParcelRequest("", 0, 0, false);
    }
    String target = P12WireDecoders.tryReadWideStringAt(body, 0).trim();
    int next = P12WireDecoders.nextWideStringOffset(body, 0);
    if (target.isEmpty() || next < 0 || (body.length != next + 6 && body.length != next + 8)) {
      return new ParcelRequest(target, 0, 0, false);
    }
    int tab = P12WireDecoders.readIntAt(body, next);
    int slot = body.length == next + 8 ? P12WireDecoders.readIntAt(body, next + 4) : readI16(body, next + 4);
    return new ParcelRequest(target, tab, slot, tab >= 0 && slot >= 0 && slot <= Short.MAX_VALUE);
  }

  private static SlotRequest decodeSlotRequest(byte[] body) {
    if (body == null || body.length == 0) {
      return new SlotRequest(0, 0, false, false);
    }
    if (body.length != 6 && body.length != 8) {
      return new SlotRequest(0, 0, true, false);
    }
    int tab = P12WireDecoders.readIntAt(body, 0);
    int slot = body.length == 8 ? P12WireDecoders.readIntAt(body, 4) : readI16(body, 4);
    boolean valid = tab >= 0 && slot >= 0 && slot <= Short.MAX_VALUE;
    return new SlotRequest(tab, slot, true, valid);
  }

  private static int readI16(byte[] body, int offset) {
    return (short) ((body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8));
  }

  private static Map<String, ParcelBoxRule> loadParcelRules() {
    parcelCache = loadCachedTable(PARCEL_BOX_TABLE_FILE, parcelCache, P12TownParcelSupportService::parseParcelLines);
    return parcelCache == null ? Map.of() : parcelCache.entries();
  }

  private static Map<Integer, ExpSupportRule> loadExpSupportRules() {
    expSupportCache = loadCachedTable(EXP_SUPPORT_TABLE_FILE, expSupportCache, P12TownParcelSupportService::parseExpLines);
    return expSupportCache == null ? Map.of() : expSupportCache.entries();
  }

  private static Map<String, SummonNpcRule> loadSummonNpcRules() {
    summonNpcCache = loadCachedTable(SUMMON_NPC_TABLE_FILE, summonNpcCache, P12TownParcelSupportService::parseSummonLines);
    return summonNpcCache == null ? Map.of() : summonNpcCache.entries();
  }

  private static <K, V> CachedTable<K, V> loadCachedTable(
      String fileName, CachedTable<K, V> snapshot, Function<List<String>, Map<K, V>> parser) {
    String dirProp = System.getProperty(RESOURCE_DIR_PROP, "").trim();
    if (dirProp.isEmpty()) {
      return null;
    }
    Path root = Path.of(dirProp);
    Path direct = root.resolve(fileName);
    Path path = Files.isRegularFile(direct) ? direct : root.resolve(SUB_PATH_PREFIX).resolve(fileName);
    if (!Files.isRegularFile(path)) {
      return null;
    }
    try {
      long mtime = Files.getLastModifiedTime(path).toMillis();
      if (snapshot != null && snapshot.path().equals(path) && snapshot.mtimeMillis() == mtime) {
        return snapshot;
      }
      Map<K, V> parsed = parser.apply(Files.readAllLines(path, StandardCharsets.UTF_8));
      return parsed == null ? null : new CachedTable<>(path, mtime, parsed);
    } catch (IOException failure) {
      log.warn("[town-table] Failed loading {}: {}", path, failure.getMessage());
      return null;
    }
  }

  private static List<String[]> splitTsvRows(List<String> lines, int cols, String headerKey) {
    return splitTsvRows(lines, cols, cols, headerKey);
  }

  private static List<String[]> splitTsvRows(
      List<String> lines, int minCols, int maxCols, String headerKey) {
    List<String[]> rows = new ArrayList<>();
    for (String line : lines) {
      String raw = line.trim();
      if (raw.isEmpty() || raw.startsWith("#")) {
        continue;
      }
      String[] parts = raw.split("\t", -1);
      if (parts.length < minCols || parts.length > maxCols) {
        return null;
      }
      if (headerKey.equalsIgnoreCase(parts[0].trim())) {
        continue;
      }
      rows.add(parts);
    }
    return rows;
  }

  private static Map<String, ParcelBoxRule> parseParcelLines(List<String> lines) {
    List<String[]> rows = splitTsvRows(lines, 2, "item_id");
    if (rows == null) {
      return null;
    }
    Map<String, ParcelBoxRule> out = new HashMap<>();
    for (String[] c : rows) {
      String itemId = c[0].trim();
      int count = parseInt(c[1].trim(), 1);
      if (itemId.isEmpty() || count < 1 || out.putIfAbsent(itemId, new ParcelBoxRule(itemId, count)) != null) {
        return null;
      }
    }
    return Map.copyOf(out);
  }

  private static Map<Integer, ExpSupportRule> parseExpLines(List<String> lines) {
    List<String[]> rows = splitTsvRows(lines, 4, 5, "step_index");
    if (rows == null) {
      return null;
    }
    Map<Integer, ExpSupportRule> out = new HashMap<>();
    for (String[] c : rows) {
      int step = parseInt(c[0].trim(), 1);
      String rewardItem = c[1].trim();
      int count = parseInt(c[2].trim(), 1);
      int tab = parseInt(c[3].trim(), 0);
      long expAmount = c.length >= 5 ? parseLong(c[4].trim(), 0L) : 0L;
      if (step < 1 || rewardItem.isEmpty() || count < 1 || tab < 0 || expAmount < 0L) {
        return null;
      }
      if (out.putIfAbsent(step, new ExpSupportRule(step, rewardItem, count, tab, expAmount)) != null) {
        return null;
      }
    }
    return Map.copyOf(out);
  }

  private static Map<String, SummonNpcRule> parseSummonLines(List<String> lines) {
    List<String[]> rows = splitTsvRows(lines, 4, "item_id");
    if (rows == null) {
      return null;
    }
    Map<String, SummonNpcRule> out = new HashMap<>();
    for (String[] c : rows) {
      String itemId = c[0].trim();
      String npcId = c[1].trim();
      int maxChallenge = parseInt(c[2].trim(), 1);
      int reviveLimit = parseInt(c[3].trim(), 0);
      if (itemId.isEmpty() || npcId.isEmpty() || maxChallenge < 1 || reviveLimit < 0) {
        return null;
      }
      if (out.putIfAbsent(itemId, new SummonNpcRule(itemId, npcId, maxChallenge, reviveLimit)) != null) {
        return null;
      }
    }
    return Map.copyOf(out);
  }

  private static int parseInt(String text, int minAllowed) {
    try {
      int value = Integer.parseInt(text);
      return value >= minAllowed ? value : -1;
    } catch (NumberFormatException invalid) {
      return -1;
    }
  }

  private static long parseLong(String text, long minAllowed) {
    try {
      long value = Long.parseLong(text);
      return value >= minAllowed ? value : -1L;
    } catch (NumberFormatException invalid) {
      return -1L;
    }
  }
}
