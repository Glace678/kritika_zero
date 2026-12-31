/* 【模块职责】提供 L086 零冲突同步与键隔离守卫：连续签到进度键隔离、拼图配置键对齐、轮盘/拼图背包同步键补齐、战令 0xF95E 推送解码及遗留台账外部预建表与严格失败校验。
 * 【上游入口与下游输出】供次日单行接入 P12AttendanceRouletteService、P12PuzzleEventService、P12WaveRouter 与 EventRewardLedger；仅读取公开常量并写入 overrides/Packet。
 * 【线程模型与不变量】无状态纯函数与按 Database 缓存的幂等 DDL 构成；不触碰 Astra 禁区文件，不改变既有奖励数值，空/非法十六进制绝不抛出未捕获异常。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更键规则、同步键或推送解码后运行 python3 server-source/build.py 与 org.jfzr.redteam.race.L086_SyncDropKeyMismatchRaceTest。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.WeakHashMap;
import java.util.function.Consumer;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.BattlePassRewardService;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.P12AttendanceRouletteService;
import org.jfzr.feature.P12PuzzleEventService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.progression.social.EventRewardLedger;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

/**
 * Zero-conflict guard capsule for L086 sync-drop, progress-key overwrite, puzzle config-key
 * mismatch, BattlePass 0xF95E push wiring, and legacy {@link EventRewardLedger} DDL/strictness.
 */
public final class L086_SyncAndKeyIsolationGuard {
  public static final String CONTINUOUS_ATTEND_BASE_KEY = "continuous_attend";
  public static final String LEDGER_IDEMPOTENT_INDEX = "uq_p12_event_reward_ledger_idempotent";

  private static final String DDL_REWARD_LEDGER =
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
          + "created_at INTEGER NOT NULL)";

  private static final String DDL_REWARD_LEDGER_UNIQUE_INDEX =
      "CREATE UNIQUE INDEX IF NOT EXISTS "
          + LEDGER_IDEMPOTENT_INDEX
          + " ON p12_event_reward_ledger("
          + "character_id, opcode, event_key, recipient_oid, created_at)";

  private static final WeakHashMap<Database, Boolean> LEDGER_SCHEMA_READY = new WeakHashMap<>();

  private L086_SyncAndKeyIsolationGuard() {}

  /**
   * Returns an isolated {@code p12_event_progress.event_key} for attendance streaks. Preserves
   * {@code "continuous_attend"} for {@code DEFAULT} roulette events to keep legacy player streaks
   * intact, and namespaces secondary attendance events ({@code 0x4D29}) as {@code
   * "continuous_attend:<eventId>"}.
   */
  public static String continuousAttendProgressKey(String eventId) {
    if (eventId == null || eventId.isBlank()) {
      return CONTINUOUS_ATTEND_BASE_KEY;
    }
    String trimmed = eventId.trim();
    if (P12AttendanceRouletteService.DEFAULT_EVENT_ID.equals(trimmed)) {
      return CONTINUOUS_ATTEND_BASE_KEY;
    }
    return CONTINUOUS_ATTEND_BASE_KEY + ":" + trimmed;
  }

  /**
   * Normalizes a puzzle event ID into the canonical {@code "puzzle:<eventId>"} config key used by
   * {@link P12PuzzleEventService#configureEventWindow}.
   */
  public static String puzzleConfigKey(String eventId) {
    return P12PuzzleEventService.eventConfigKey(eventId);
  }

  /**
   * Applies roulette stock inventory and gold sync markers to {@code overrides}, matching the
   * contract of {@code P12EventRewardSupport.applyStockSyncOverrides} consumed by {@code
   * P12StockSyncSender.PostCommitSync}.
   */
  public static void applyRouletteInventorySync(
      Map<String, Object> overrides,
      List<FeatureDb.InventoryChange> changes,
      boolean goldUpdated) {
    if (overrides == null) {
      return;
    }
    if (changes != null && !changes.isEmpty()) {
      overrides.put(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY, List.copyOf(changes));
    }
    if (goldUpdated) {
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    }
  }

  /** Converts {@link FeatureDb.InventoryChange} rows into {@link InventorySlotSync} descriptors. */
  public static List<InventorySlotSync> toInventorySlotSyncs(
      List<FeatureDb.InventoryChange> changes) {
    if (changes == null || changes.isEmpty()) {
      return List.of();
    }
    List<InventorySlotSync> slots = new ArrayList<>(changes.size());
    for (FeatureDb.InventoryChange change : changes) {
      if (change != null && change.item() != null) {
        slots.add(new InventorySlotSync(change.item().tab(), change.item().slot(), change.added()));
      }
    }
    return List.copyOf(slots);
  }

  /** Writes {@link P12StockSaveBridge#STOCK_INVENTORY_SYNC_KEY} for puzzle attendance rewards. */
  public static void applyPuzzleInventorySync(
      Map<String, Object> overrides, List<InventorySlotSync> syncedSlots) {
    if (overrides == null || syncedSlots == null || syncedSlots.isEmpty()) {
      return;
    }
    overrides.put(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY, List.copyOf(syncedSlots));
  }

  /**
   * Decodes {@link BattlePassRewardService#OVERRIDE_SYNC_BP_PUSH_HEX} into a {@code 0xF95E}
   * {@link Packet} when non-empty and valid even-length hexadecimal; returns empty otherwise.
   */
  public static Optional<Packet> decodeBattlePassSyncPush(Map<String, Object> overrides) {
    if (overrides == null) {
      return Optional.empty();
    }
    Object rawHex = overrides.get(BattlePassRewardService.OVERRIDE_SYNC_BP_PUSH_HEX);
    if (!(rawHex instanceof String hexText)) {
      return Optional.empty();
    }
    String trimmed = hexText.trim();
    if (!isValidEvenHex(trimmed)) {
      return Optional.empty();
    }
    byte[] body = HexFormat.of().parseHex(trimmed);
    return Optional.of(new Packet(BattlePassRewardService.S2C_SYNC_BATTLE_PASS, body));
  }

  /**
   * Emits the decoded {@code 0xF95E} BattlePass sync push packet to {@code replySink} only for live
   * sessions with a non-null Netty channel.
   */
  public static boolean emitBattlePassSyncPush(
      Session clientSession, Map<String, Object> overrides, Consumer<Packet> replySink) {
    if (replySink == null || clientSession == null || clientSession.channel() == null) {
      return false;
    }
    Optional<Packet> pushPacket = decodeBattlePassSyncPush(overrides);
    if (pushPacket.isEmpty()) {
      return false;
    }
    replySink.accept(pushPacket.get());
    return true;
  }

  /**
   * Pre-creates {@code p12_event_reward_ledger} and its unique idempotency index in an independent
   * transaction outside the caller's business write transaction.
   */
  public static void ensureLedgerSchemaOutsideTx(P12WaveStateDao stateDao) {
    Objects.requireNonNull(stateDao, "stateDao");
    Database database = Objects.requireNonNull(stateDao.database(), "stateDao.database()");
    synchronized (LEDGER_SCHEMA_READY) {
      if (Boolean.TRUE.equals(LEDGER_SCHEMA_READY.get(database))) {
        return;
      }
      stateDao.runAtomic(
          true,
          connection -> {
            ensureLedgerSchema(connection);
            return Boolean.TRUE;
          });
      LEDGER_SCHEMA_READY.put(database, Boolean.TRUE);
    }
  }

  /**
   * Fails closed with {@link BusinessRejectionException} if the stock inventory schema, character
   * row, or item catalog entry is missing, preventing silent {@code STATUS_LEDGER_ONLY} fallback.
   */
  public static void requireGrantableLedgerInventory(
      Connection connection, long ownerId, String itemId) throws SQLException {
    if (connection == null || ownerId <= 0L || itemId == null || itemId.isBlank()) {
      throw new BusinessRejectionException("invalid legacy event ledger grant parameters");
    }
    if (!hasFullInventorySchema(connection)) {
      throw new BusinessRejectionException("inventory schema unavailable; refusing LEDGER_ONLY");
    }
    if (!characterExists(connection, ownerId)) {
      throw new BusinessRejectionException("target character missing; refusing LEDGER_ONLY");
    }
    if (!itemUsable(connection, itemId)) {
      throw new BusinessRejectionException("reward item unavailable; refusing LEDGER_ONLY");
    }
  }

  /** Rejects {@link EventRewardLedger#STATUS_LEDGER_ONLY} or non-positive reward quantities. */
  public static void requireStrictGrantStatus(String grantStatus, int rewardQty) {
    if (!EventRewardLedger.STATUS_GRANTED.equals(grantStatus) || rewardQty <= 0) {
      throw new BusinessRejectionException(
          "strict ledger guard rejected non-granted status: " + grantStatus);
    }
  }

  private static void ensureLedgerSchema(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(DDL_REWARD_LEDGER);
      statement.execute(DDL_REWARD_LEDGER_UNIQUE_INDEX);
    }
  }

  private static boolean isValidEvenHex(String value) {
    int length = value.length();
    if (length == 0 || (length & 1) != 0) {
      return false;
    }
    for (int i = 0; i < length; i++) {
      char ch = value.charAt(i);
      boolean digit = ch >= '0' && ch <= '9';
      boolean upper = ch >= 'A' && ch <= 'F';
      boolean lower = ch >= 'a' && ch <= 'f';
      if (!digit && !upper && !lower) {
        return false;
      }
    }
    return true;
  }

  private static boolean hasFullInventorySchema(Connection connection) throws SQLException {
    return TradeModels.tableExists(connection, "game_character")
        && TradeModels.tableExists(connection, "character_inventory")
        && TradeModels.tableExists(connection, "ItemInfo")
        && TradeModels.tableExists(connection, "inventory_tab_map")
        && TradeModels.tableExists(connection, "InventoryExtendLevelInfo")
        && TradeModels.tableExists(connection, "character_inventory_expansion");
  }

  private static boolean characterExists(Connection connection, long ownerId) throws SQLException {
    try (PreparedStatement stmt =
        connection.prepareStatement("SELECT 1 FROM game_character WHERE id = ? LIMIT 1")) {
      stmt.setLong(1, ownerId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static boolean itemUsable(Connection connection, String itemId) throws SQLException {
    String sql =
        "SELECT 1 FROM ItemInfo i JOIN inventory_tab_map m "
            + "ON m.code = i.InventoryTab AND m.code <> 'PENDING' WHERE i.Id = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setString(1, itemId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }
}
