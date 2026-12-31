/* 【模块职责】维护 p12_attendance_roulette 自然日去重、连续签到天数、轮盘位置与原子发奖。
 * 【上游入口与下游输出】P12EventSessionService 委派 0x06D8/0x1725/0x175A，写独立表及库存/货币或台账。
 * 【线程模型与不变量】DDL 在独立幂等 ensureSchema 提交；业务读写经 runAtomic(true) 原子提交或整笔回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改日期规则或发奖逻辑后运行 P12AttendanceRouletteRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.protocol.Packet;
import org.jfzr.social.community.SocialBody;

/** Natural-day deduplicated attendance roulette state machine and atomic reward grantor. */
public final class P12AttendanceRouletteService {
  public static final String EVENT_KEY_PREFIX = "attendance_roulette:";
  public static final String DEFAULT_EVENT_ID = "DEFAULT";
  public static final String REGULAR_EVENT_ID = "REGULAR_ATTENDANCE";
  public static final int ROULETTE_SLOTS = 12;
  public static final int RESULT_OK = 0;
  public static final int RESULT_REJECTED = 1;
  public static final int RESULT_ALREADY_ATTENDED_TODAY = 2;

  private static final String TABLE_STATE = "p12_attendance_roulette";
  private static final String DEFAULT_REWARD_ITEM = "Event_Bind_EnhanceStone";

  private static final String DDL_STATE = """
      CREATE TABLE IF NOT EXISTS p12_attendance_roulette (
        character_id INTEGER NOT NULL,
        event_id TEXT NOT NULL,
        last_attend_date TEXT NOT NULL,
        continuous_days INTEGER NOT NULL CHECK(continuous_days >= 0),
        total_days INTEGER NOT NULL CHECK(total_days >= 0),
        roulette_position INTEGER NOT NULL CHECK(roulette_position >= 0 AND roulette_position < 12),
        updated_at INTEGER NOT NULL,
        PRIMARY KEY (character_id, event_id))
      """;

  private static final String DDL_REWARD_LOG = """
      CREATE TABLE IF NOT EXISTS p12_attendance_roulette_reward_log (
        character_id INTEGER NOT NULL,
        event_id TEXT NOT NULL,
        attend_date TEXT NOT NULL,
        roulette_position INTEGER NOT NULL,
        item_id TEXT NOT NULL,
        item_count INTEGER NOT NULL CHECK(item_count > 0),
        gold_granted INTEGER NOT NULL DEFAULT 0 CHECK(gold_granted >= 0),
        delivery_mode TEXT NOT NULL,
        granted_at INTEGER NOT NULL,
        PRIMARY KEY (character_id, event_id, attend_date))
      """;

  private static final RouletteReward[] SLOT_REWARDS = {
    new RouletteReward(DEFAULT_REWARD_ITEM, 2, 1200L),
    new RouletteReward(DEFAULT_REWARD_ITEM, 1, 500L),
    new RouletteReward(DEFAULT_REWARD_ITEM, 1, 600L),
    new RouletteReward(DEFAULT_REWARD_ITEM, 2, 700L),
    new RouletteReward(DEFAULT_REWARD_ITEM, 1, 800L),
    new RouletteReward(DEFAULT_REWARD_ITEM, 2, 900L),
    new RouletteReward(DEFAULT_REWARD_ITEM, 3, 1000L),
    new RouletteReward(DEFAULT_REWARD_ITEM, 1, 650L),
    new RouletteReward(DEFAULT_REWARD_ITEM, 2, 750L),
    new RouletteReward(DEFAULT_REWARD_ITEM, 2, 850L),
    new RouletteReward(DEFAULT_REWARD_ITEM, 3, 950L),
    new RouletteReward(DEFAULT_REWARD_ITEM, 3, 1100L)
  };

  private static final WeakHashMap<Database, Boolean> SCHEMA_READY = new WeakHashMap<>();
  private static final P12AttendanceRouletteService DEFAULT_INSTANCE =
      new P12AttendanceRouletteService(Clock.systemUTC());

  private final Clock clock;
  private final RewardGrantor rewardGrantor;

  /** Deterministic slot reward descriptor for one of the 12 roulette positions. */
  public record RouletteReward(String itemId, int count, long gold) {}

  /** Persisted row snapshot from {@code p12_attendance_roulette}. */
  public record AttendanceState(
      int characterId,
      String eventId,
      String lastAttendDate,
      int continuousDays,
      int totalDays,
      int roulettePosition,
      long updatedAt) {}

  /** Result of a single reward delivery inside the roulette write transaction. */
  public record GrantOutcome(
      String deliveryMode, boolean stockGoldUpdated, List<InventorySlotSync> syncedSlots) {
    public GrantOutcome {
      syncedSlots = syncedSlots == null ? List.of() : List.copyOf(syncedSlots);
    }

    public GrantOutcome(String deliveryMode, boolean stockGoldUpdated) {
      this(deliveryMode, stockGoldUpdated, List.of());
    }
  }

  /** Atomic reward delivery callback executed inside {@link P12WaveStateDao#runAtomic}. */
  @FunctionalInterface
  public interface RewardGrantor {
    GrantOutcome grant(
        Connection connection,
        int characterId,
        String eventId,
        String attendDate,
        int roulettePosition,
        RouletteReward reward,
        long nowMillis)
        throws SQLException;
  }

  private record ItemDelivery(String deliveryMode, List<InventorySlotSync> syncedSlots) {}

  private record SpinOutcome(
      boolean duplicate,
      int roulettePosition,
      RouletteReward reward,
      boolean stockGoldUpdated,
      List<InventorySlotSync> syncedSlots) {}

  public P12AttendanceRouletteService() {
    this(Clock.systemUTC(), P12AttendanceRouletteService::grantRewardDefault);
  }

  public P12AttendanceRouletteService(Clock clock) {
    this(clock, P12AttendanceRouletteService::grantRewardDefault);
  }

  public P12AttendanceRouletteService(Clock clock, RewardGrantor rewardGrantor) {
    this.clock = Objects.requireNonNull(clock, "clock");
    this.rewardGrantor = Objects.requireNonNull(rewardGrantor, "rewardGrantor");
  }

  public static P12AttendanceRouletteService defaultInstance() {
    return DEFAULT_INSTANCE;
  }

  public static boolean handleDefault(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    return DEFAULT_INSTANCE.handle(stateDao, characterId, opcode, packet, overrides);
  }

  public static void ensureSchema(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(DDL_STATE);
      statement.execute(DDL_REWARD_LOG);
    }
  }

  public static void ensureSchema(P12WaveStateDao stateDao) {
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

  private static String normalizeEventId(String eventId) {
    return eventId == null || eventId.isBlank() ? DEFAULT_EVENT_ID : eventId.trim();
  }

  public static String eventKey(String eventId) {
    return EVENT_KEY_PREFIX + normalizeEventId(eventId);
  }

  public static String progressKeyForEvent(String eventId) {
    String normalized = normalizeEventId(eventId);
    return DEFAULT_EVENT_ID.equals(normalized)
        ? "continuous_attend"
        : "continuous_attend:" + normalized;
  }

  public static void configureEventWindow(
      P12WaveStateDao dao, boolean enabled, long startAtMillis, long endAtMillis) {
    configureEventWindow(dao, DEFAULT_EVENT_ID, enabled, startAtMillis, endAtMillis);
  }

  public static void configureEventWindow(
      P12WaveStateDao dao, String eventId, boolean enabled, long startAtMillis, long endAtMillis) {
    P12EventConfigStore.configureWindow(dao, eventKey(eventId), enabled, startAtMillis, endAtMillis);
  }

  public static RouletteReward rewardForPosition(int position) {
    return SLOT_REWARDS[Math.floorMod(position, ROULETTE_SLOTS)];
  }

  public boolean handle(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (opcode == P12EventSessionService.OP_EVENT_ATTENDANCE) {
      claimRegularAttendance(stateDao, characterId, packet, overrides);
      return true;
    }
    if (opcode == P12EventSessionService.OP_EVENT_ATTEND_ROULETTE) {
      playRoulette(stateDao, characterId, packet, overrides);
      return true;
    }
    if (opcode == P12EventSessionService.OP_EVENT_CONTINUOUS_ATTEND) {
      queryContinuousAttendInfo(stateDao, characterId, packet, overrides);
      return true;
    }
    if (opcode == P12EventSessionService.OP_EVENT_ATTEND_COUNT) {
      queryAttendCount(stateDao, characterId, packet, overrides);
      return true;
    }
    return false;
  }

  public void claimRegularAttendance(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    SocialBody.require(stateDao != null && characterId > 0 && packet != null, "invalid attendance request");
    String eventId = parseAttendanceEventId(packet);
    long effectiveNowMillis = P12EventConfigStore.monotonicNowMillis(clock.millis());
    if (!P12EventConfigStore.isEventActive(stateDao, eventKey(eventId), effectiveNowMillis)) {
      throw new BusinessRejectionException("attendance roulette event is not active");
    }
    ensureSchema(stateDao);
    LocalDate today = DailyGrants.businessDay(Instant.ofEpochMilli(effectiveNowMillis));
    SpinOutcome outcome = stateDao.runAtomic(true, connection ->
        executeSpinInTx(connection, characterId, eventId, today, effectiveNowMillis));
    if (outcome.duplicate()) {
      throw new BusinessRejectionException("already attended today: " + eventId);
    }
    overrides.put("Result", RESULT_OK);
    if (outcome.stockGoldUpdated()) {
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    }
    P12EventRewardBridge.markInventorySync(overrides, outcome.syncedSlots());
  }

  private static String parseAttendanceEventId(Packet packet) {
    if (packet.bodyLength() == 0) {
      return REGULAR_EVENT_ID;
    }
    SocialBody body = new SocialBody(packet);
    String eventId = body.id();
    body.done();
    return eventId;
  }

  public void playRoulette(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    validateRequest(stateDao, characterId, packet);
    long effectiveNowMillis = P12EventConfigStore.monotonicNowMillis(clock.instant().toEpochMilli());
    if (!P12EventConfigStore.isEventActive(stateDao, eventKey(DEFAULT_EVENT_ID), effectiveNowMillis)) {
      throw new BusinessRejectionException("attendance roulette event is not active");
    }
    ensureSchema(stateDao);
    LocalDate today = DailyGrants.businessDay(Instant.ofEpochMilli(effectiveNowMillis));
    SpinOutcome outcome = stateDao.runAtomic(true, connection ->
        executeSpinInTx(connection, characterId, DEFAULT_EVENT_ID, today, effectiveNowMillis));
    if (outcome.duplicate()) {
      overrides.put("Result", RESULT_ALREADY_ATTENDED_TODAY);
      overrides.put("AttendRoulettePosition", outcome.roulettePosition());
      overrides.put("ItemId", "");
      overrides.put("Count", 0);
      return;
    }
    overrides.put("Result", RESULT_OK);
    overrides.put("AttendRoulettePosition", outcome.roulettePosition());
    overrides.put("ItemId", outcome.reward().itemId());
    overrides.put("Count", outcome.reward().count());
    if (outcome.stockGoldUpdated()) {
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    }
    P12EventRewardBridge.markInventorySync(overrides, outcome.syncedSlots());
  }

  public void queryContinuousAttendInfo(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    validateRequest(stateDao, characterId, packet);
    AttendanceState state = loadStateReadOnly(stateDao, characterId, DEFAULT_EVENT_ID);
    int effectiveContinuous =
        computeEffectiveContinuousDays(state, DailyGrants.businessDay(clock.instant()));
    overrides.put("Result", RESULT_OK);
    overrides.put("ContinuousAttendCount", effectiveContinuous);
    overrides.put("AttendRoulettePosition", state == null ? 0 : state.roulettePosition());
  }

  public void queryAttendCount(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    validateRequest(stateDao, characterId, packet);
    AttendanceState state = loadStateReadOnly(stateDao, characterId, DEFAULT_EVENT_ID);
    overrides.put("AttendCount", state == null ? 0 : state.totalDays());
  }

  public AttendanceState loadStateReadOnly(P12WaveStateDao stateDao, int characterId, String eventId) {
    SocialBody.require(stateDao != null && characterId > 0, "invalid attendance actor");
    try (Connection connection = stateDao.database().open()) {
      if (!TradeModels.tableExists(connection, TABLE_STATE)) {
        return null;
      }
      return selectState(connection, characterId, eventId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Attendance roulette read failed", failure);
    }
  }

  private SpinOutcome executeSpinInTx(
      Connection connection,
      int characterId,
      String eventId,
      LocalDate today,
      long nowMillis)
      throws SQLException {
    if (!P12EventConfigStore.isEventActiveInTx(connection, eventKey(eventId), nowMillis)) {
      throw new BusinessRejectionException("attendance roulette event is not active");
    }
    AttendanceState existing = selectState(connection, characterId, eventId);
    if (existing != null) {
      LocalDate lastAttendDate = parseAttendDateStrict(existing.lastAttendDate());
      if (!today.isAfter(lastAttendDate)) {
        return new SpinOutcome(true, existing.roulettePosition(), null, false, List.of());
      }
    }
    String todayKey = today.toString();
    String yesterdayKey = today.minusDays(1).toString();
    int nextContinuous = computeNextContinuousDays(existing, yesterdayKey);
    int nextTotal = computeNextTotalDays(existing);
    int nextPosition = existing == null ? 1 : (existing.roulettePosition() + 1) % ROULETTE_SLOTS;
    upsertState(connection, characterId, eventId, todayKey, nextContinuous, nextTotal, nextPosition, nowMillis);
    if (TradeModels.tableExists(connection, "p12_event_progress")) {
      String progressKey = progressKeyForEvent(eventId);
      try (PreparedStatement sync = connection.prepareStatement(
          "INSERT INTO p12_event_progress(character_id,event_key,progress_value,updated_at) VALUES(?,?,?,?) "
              + "ON CONFLICT(character_id,event_key) DO UPDATE SET progress_value=excluded.progress_value,updated_at=excluded.updated_at")) {
        sync.setInt(1, characterId);
        sync.setString(2, progressKey);
        sync.setInt(3, nextContinuous);
        sync.setLong(4, nowMillis);
        sync.executeUpdate();
      }
    }
    RouletteReward reward = rewardForPosition(nextPosition);
    GrantOutcome grant =
        rewardGrantor.grant(connection, characterId, eventId, todayKey, nextPosition, reward, nowMillis);
    return new SpinOutcome(
        false, nextPosition, reward, grant.stockGoldUpdated(), grant.syncedSlots());
  }

  private static LocalDate parseAttendDateStrict(String rawDate) {
    if (rawDate == null || rawDate.isBlank()) {
      throw new IllegalStateException("Corrupted last_attend_date: empty");
    }
    try {
      return LocalDate.parse(rawDate);
    } catch (DateTimeParseException failure) {
      throw new IllegalStateException("Corrupted last_attend_date: " + rawDate, failure);
    }
  }

  private static void validateRequest(P12WaveStateDao stateDao, int characterId, Packet packet) {
    SocialBody.require(stateDao != null && characterId > 0 && packet != null, "invalid attendance request");
    new SocialBody(packet).done();
  }

  private static int computeEffectiveContinuousDays(AttendanceState state, LocalDate today) {
    if (state == null || state.lastAttendDate().isEmpty()) {
      return 0;
    }
    String todayKey = today.toString();
    String yesterdayKey = today.minusDays(1).toString();
    if (todayKey.equals(state.lastAttendDate()) || yesterdayKey.equals(state.lastAttendDate())) {
      return state.continuousDays();
    }
    return 0;
  }

  private static int computeNextContinuousDays(AttendanceState existing, String yesterdayKey) {
    if (existing == null || !yesterdayKey.equals(existing.lastAttendDate())) {
      return 1;
    }
    SocialBody.require(existing.continuousDays() < Integer.MAX_VALUE, "continuous attendance overflow");
    return existing.continuousDays() + 1;
  }

  private static int computeNextTotalDays(AttendanceState existing) {
    if (existing == null) {
      return 1;
    }
    SocialBody.require(existing.totalDays() < Integer.MAX_VALUE, "total attendance overflow");
    return existing.totalDays() + 1;
  }

  private static AttendanceState selectState(
      Connection connection, int characterId, String eventId) throws SQLException {
    String sql = """
        SELECT last_attend_date, continuous_days, total_days, roulette_position, updated_at
        FROM p12_attendance_roulette WHERE character_id = ? AND event_id = ?
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, eventId);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new AttendanceState(
            characterId, eventId, rows.getString(1), rows.getInt(2), rows.getInt(3),
            rows.getInt(4), rows.getLong(5));
      }
    }
  }

  private static void upsertState(
      Connection connection,
      int characterId,
      String eventId,
      String attendDate,
      int continuousDays,
      int totalDays,
      int roulettePosition,
      long updatedAt)
      throws SQLException {
    String sql = """
        INSERT INTO p12_attendance_roulette
          (character_id, event_id, last_attend_date, continuous_days, total_days, roulette_position, updated_at)
        VALUES (?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT(character_id, event_id) DO UPDATE SET
          last_attend_date = excluded.last_attend_date,
          continuous_days = excluded.continuous_days,
          total_days = excluded.total_days,
          roulette_position = excluded.roulette_position,
          updated_at = excluded.updated_at
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, eventId);
      statement.setString(3, attendDate);
      statement.setInt(4, continuousDays);
      statement.setInt(5, totalDays);
      statement.setInt(6, roulettePosition);
      statement.setLong(7, updatedAt);
      if (statement.executeUpdate() != 1) {
        throw new SQLException("Failed to persist p12_attendance_roulette state");
      }
    }
  }

  private static GrantOutcome grantRewardDefault(
      Connection connection,
      int characterId,
      String eventId,
      String attendDate,
      int roulettePosition,
      RouletteReward reward,
      long nowMillis)
      throws SQLException {
    boolean stockGoldUpdated = false;
    String deliveryMode = "LEDGER_ONLY";
    List<InventorySlotSync> syncedSlots = List.of();
    if (hasStockCharacter(connection, characterId)) {
      if (reward.gold() > 0L) {
        StockLedgerRows.adjustCharacterWallet(connection, characterId, reward.gold(), 0L);
        stockGoldUpdated = true;
      }
      ItemDelivery delivery = deliverStockItemIfAvailable(connection, characterId, reward);
      deliveryMode = delivery.deliveryMode();
      syncedSlots = delivery.syncedSlots();
    }
    insertRewardLedger(
        connection, characterId, eventId, attendDate, roulettePosition, reward, deliveryMode, nowMillis);
    return new GrantOutcome(deliveryMode, stockGoldUpdated, syncedSlots);
  }

  private static boolean hasStockCharacter(Connection connection, int characterId) throws SQLException {
    return P12StockSaveBridge.isEnabled()
        && TradeModels.tableExists(connection, "game_character")
        && TradeModels.columnExists(connection, "game_character", "gold")
        && StockLedgerRows.hasStockCharacter(connection, characterId);
  }

  private static ItemDelivery deliverStockItemIfAvailable(
      Connection connection, int characterId, RouletteReward reward) throws SQLException {
    if (!canGrantStockItem(connection, reward.itemId())) {
      return new ItemDelivery("STOCK_WALLET", List.of());
    }
    try {
      List<InventorySlotSync> syncedSlots =
          P12EventRewardBridge.toAcquiredSlots(
              RewardInventory.give(connection, characterId, reward.itemId(), reward.count()));
      return new ItemDelivery("STOCK_INVENTORY_AND_WALLET", syncedSlots);
    } catch (RewardInventory.Full full) {
      throw new BusinessRejectionException("inventory full for attendance reward");
    } catch (SQLException sqlFailure) {
      throw sqlFailure;
    } catch (Exception failure) {
      throw new BusinessRejectionException("attendance reward grant failed: " + failure.getMessage());
    }
  }

  private static boolean canGrantStockItem(Connection connection, String itemId) throws SQLException {
    if (itemId == null || itemId.isBlank()) {
      return false;
    }
    if (!TradeModels.tableExists(connection, "character_inventory")
        || !TradeModels.tableExists(connection, "character_inventory_expansion")
        || !TradeModels.tableExists(connection, "InventoryExtendLevelInfo")
        || !TradeModels.tableExists(connection, "ItemInfo")
        || !TradeModels.tableExists(connection, "inventory_tab_map")) {
      return false;
    }
    String sql = """
        SELECT 1 FROM ItemInfo i
        JOIN inventory_tab_map m ON m.code = i.InventoryTab AND m.code <> 'PENDING'
        WHERE i.Id = ? LIMIT 1
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, itemId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static void insertRewardLedger(
      Connection connection,
      int characterId,
      String eventId,
      String attendDate,
      int roulettePosition,
      RouletteReward reward,
      String deliveryMode,
      long grantedAt)
      throws SQLException {
    String sql = """
        INSERT INTO p12_attendance_roulette_reward_log
          (character_id, event_id, attend_date, roulette_position, item_id, item_count,
           gold_granted, delivery_mode, granted_at)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, eventId);
      statement.setString(3, attendDate);
      statement.setInt(4, roulettePosition);
      statement.setString(5, reward.itemId());
      statement.setInt(6, reward.count());
      statement.setLong(7, reward.gold());
      statement.setString(8, deliveryMode);
      statement.setLong(9, grantedAt);
      if (statement.executeUpdate() != 1) {
        throw new SQLException("Failed to persist attendance reward ledger");
      }
    }
  }
}
