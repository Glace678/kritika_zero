/* 【模块职责】维护连续签到轮盘的自然日去重、连续天数、12格指针与原子发奖状态机。
 * 【上游入口与下游输出】P12EventSessionService 将 0x06D8/0x1725/0x175A 委派本类，读写 p12_attendance_roulette 与发奖台账。
 * 【线程模型与不变量】建表在独立幂等事务中提交；同角色同活动每自然日最多签到一次，发奖失败整笔回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更日期分界或格位规则后运行 P12AttendanceRouletteRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.LocalDate;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.Packet;
import org.jfzr.social.community.SocialBody;

/** Natural-day deduplicated continuous attendance roulette service (0x06D8 / 0x1725 / 0x175A). */
public final class P12AttendanceRouletteService {
  public static final String TABLE_NAME = "p12_attendance_roulette";
  public static final String DEFAULT_EVENT_ID = "DEFAULT";
  public static final int ROULETTE_SLOTS = 12;
  public static final int RESULT_OK = 0;
  public static final int RESULT_REJECTED = 1;
  public static final int RESULT_ALREADY_ATTENDED = 2;
  public static final int RESULT_REWARD_FAILED = 3;

  private static final String DEFAULT_REWARD_ITEM_ID = "Event_Bind_EnhanceStone";
  private static final int DEFAULT_REWARD_COUNT = 1;
  private static final String ALREADY_ATTENDED_REASON = "attend_roulette:already_attended_today";
  private static final String REWARD_FAILED_REASON = "attend_roulette:reward_grant_failed";

  private static final String CREATE_TABLE_SQL =
      "CREATE TABLE IF NOT EXISTS p12_attendance_roulette ("
          + "character_id INTEGER NOT NULL,"
          + "event_id TEXT NOT NULL,"
          + "last_attend_date TEXT NOT NULL,"
          + "continuous_days INTEGER NOT NULL DEFAULT 0 CHECK(continuous_days >= 0),"
          + "total_days INTEGER NOT NULL DEFAULT 0 CHECK(total_days >= 0),"
          + "roulette_position INTEGER NOT NULL DEFAULT 0 CHECK(roulette_position >= 0),"
          + "updated_at INTEGER NOT NULL,"
          + "PRIMARY KEY (character_id, event_id))";

  private static final String SELECT_ROW_SQL =
      "SELECT last_attend_date, continuous_days, total_days, roulette_position "
          + "FROM p12_attendance_roulette WHERE character_id = ? AND event_id = ?";

  private static final String UPSERT_ROW_SQL =
      "INSERT INTO p12_attendance_roulette "
          + "(character_id, event_id, last_attend_date, continuous_days, total_days, roulette_position, updated_at) "
          + "VALUES (?, ?, ?, ?, ?, ?, ?) "
          + "ON CONFLICT(character_id, event_id) DO UPDATE SET "
          + "last_attend_date = excluded.last_attend_date,"
          + "continuous_days = excluded.continuous_days,"
          + "total_days = excluded.total_days,"
          + "roulette_position = excluded.roulette_position,"
          + "updated_at = excluded.updated_at";

  private static final String INSERT_LEDGER_SQL =
      "INSERT INTO p12_idempotency_ledger "
          + "(character_id, idem_key, operation, result_code, created_at) "
          + "VALUES (?, ?, ?, 0, ?)";

  private static final WeakHashMap<Database, Boolean> SCHEMA_READY = new WeakHashMap<>();
  private static final P12AttendanceRouletteService SYSTEM_DEFAULT =
      new P12AttendanceRouletteService(Clock.systemDefaultZone());

  private final Clock clock;

  public record AttendanceRow(
      String lastAttendDate, int continuousDays, int totalDays, int roulettePosition) {}

  private record SpinOutcome(
      int continuousDays, int totalDays, int roulettePosition, String itemId, int count) {}

  public P12AttendanceRouletteService(Clock clock) {
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  public static P12AttendanceRouletteService systemDefault() {
    return SYSTEM_DEFAULT;
  }

  public static void ensureSchema(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(CREATE_TABLE_SQL);
    }
  }

  public static void ensureSchema(P12WaveStateDao stateDao) {
    Objects.requireNonNull(stateDao, "stateDao");
    Database database = stateDao.database();
    synchronized (SCHEMA_READY) {
      if (Boolean.TRUE.equals(SCHEMA_READY.get(database))) {
        return;
      }
      stateDao.runAtomic(
          true,
          connection -> {
            ensureSchema(connection);
            return null;
          });
      SCHEMA_READY.put(database, Boolean.TRUE);
    }
  }

  public void playAttendRoulette(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    validateRequest(stateDao, characterId, packet);
    ensureSchema(stateDao);
    LocalDate today = LocalDate.now(clock);
    String todayKey = today.toString();
    String yesterdayKey = today.minusDays(1).toString();
    int[] existingPosition = {0};
    try {
      SpinOutcome outcome =
          stateDao.runAtomic(
              true,
              connection ->
                  executeSpinInTx(
                      connection, characterId, todayKey, yesterdayKey, existingPosition));
      overrides.put("Result", RESULT_OK);
      overrides.put("AttendRoulettePosition", outcome.roulettePosition());
      overrides.put("ItemId", outcome.itemId());
      overrides.put("Count", outcome.count());
    } catch (BusinessRejectionException rejected) {
      applySpinRejection(rejected, existingPosition[0], overrides);
    }
  }

  public void queryContinuousAttendInfo(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    validateRequest(stateDao, characterId, packet);
    AttendanceRow row = readRowReadOnly(stateDao, characterId, DEFAULT_EVENT_ID);
    int effectiveContinuous = computeEffectiveContinuous(row, LocalDate.now(clock));
    int position = row == null ? 0 : row.roulettePosition();
    overrides.put("Result", RESULT_OK);
    overrides.put("ContinuousAttendCount", effectiveContinuous);
    overrides.put("AttendRoulettePosition", position);
  }

  public void queryAttendCount(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    validateRequest(stateDao, characterId, packet);
    AttendanceRow row = readRowReadOnly(stateDao, characterId, DEFAULT_EVENT_ID);
    overrides.put("AttendCount", row == null ? 0 : row.totalDays());
  }

  private SpinOutcome executeSpinInTx(
      Connection connection,
      int characterId,
      String todayKey,
      String yesterdayKey,
      int[] existingPosition)
      throws SQLException {
    AttendanceRow current = loadRow(connection, characterId, DEFAULT_EVENT_ID);
    if (current != null) {
      existingPosition[0] = current.roulettePosition();
      if (todayKey.equals(current.lastAttendDate())) {
        throw new BusinessRejectionException(ALREADY_ATTENDED_REASON);
      }
    }
    int nextContinuous = computeNextContinuous(current, yesterdayKey);
    int nextTotal = current == null ? 1 : Math.addExact(current.totalDays(), 1);
    int nextPosition = nextContinuous % ROULETTE_SLOTS;
    long nowMillis = clock.millis();
    upsertRow(
        connection,
        characterId,
        DEFAULT_EVENT_ID,
        todayKey,
        nextContinuous,
        nextTotal,
        nextPosition,
        nowMillis);
    grantSlotReward(
        connection,
        characterId,
        todayKey,
        nextPosition,
        DEFAULT_REWARD_ITEM_ID,
        DEFAULT_REWARD_COUNT,
        nowMillis);
    return new SpinOutcome(
        nextContinuous, nextTotal, nextPosition, DEFAULT_REWARD_ITEM_ID, DEFAULT_REWARD_COUNT);
  }

  private static int computeNextContinuous(AttendanceRow current, String yesterdayKey) {
    if (current != null && yesterdayKey.equals(current.lastAttendDate())) {
      return Math.addExact(current.continuousDays(), 1);
    }
    return 1;
  }

  private static int computeEffectiveContinuous(AttendanceRow row, LocalDate today) {
    if (row == null || row.lastAttendDate() == null || row.lastAttendDate().isBlank()) {
      return 0;
    }
    LocalDate lastDate = LocalDate.parse(row.lastAttendDate());
    if (lastDate.equals(today) || lastDate.equals(today.minusDays(1))) {
      return row.continuousDays();
    }
    return 0;
  }

  private static void applySpinRejection(
      BusinessRejectionException rejected, int existingPosition, Map<String, Object> overrides) {
    if (ALREADY_ATTENDED_REASON.equals(rejected.getMessage())) {
      overrides.put("Result", RESULT_ALREADY_ATTENDED);
      overrides.put("AttendRoulettePosition", existingPosition);
      overrides.put("ItemId", "");
      overrides.put("Count", 0);
      return;
    }
    if (REWARD_FAILED_REASON.equals(rejected.getMessage())) {
      overrides.put("Result", RESULT_REWARD_FAILED);
      overrides.put("AttendRoulettePosition", existingPosition);
      overrides.put("ItemId", "");
      overrides.put("Count", 0);
      return;
    }
    throw rejected;
  }

  private static void validateRequest(P12WaveStateDao stateDao, int characterId, Packet packet) {
    SocialBody.require(stateDao != null && characterId > 0 && packet != null, "invalid request");
    new SocialBody(packet).done();
  }

  private static AttendanceRow readRowReadOnly(
      P12WaveStateDao stateDao, int characterId, String eventId) {
    try (Connection connection = stateDao.database().open()) {
      if (!TradeModels.tableExists(connection, TABLE_NAME)) {
        return null;
      }
      return loadRow(connection, characterId, eventId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read p12_attendance_roulette", failure);
    }
  }

  private static AttendanceRow loadRow(Connection connection, int characterId, String eventId)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(SELECT_ROW_SQL)) {
      statement.setInt(1, characterId);
      statement.setString(2, eventId);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new AttendanceRow(
            rows.getString(1), rows.getInt(2), rows.getInt(3), rows.getInt(4));
      }
    }
  }

  private static void upsertRow(
      Connection connection,
      int characterId,
      String eventId,
      String todayKey,
      int continuousDays,
      int totalDays,
      int roulettePosition,
      long nowMillis)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(UPSERT_ROW_SQL)) {
      statement.setInt(1, characterId);
      statement.setString(2, eventId);
      statement.setString(3, todayKey);
      statement.setInt(4, continuousDays);
      statement.setInt(5, totalDays);
      statement.setInt(6, roulettePosition);
      statement.setLong(7, nowMillis);
      if (statement.executeUpdate() != 1) {
        throw new SQLException("p12_attendance_roulette upsert affected 0 rows");
      }
    }
  }

  private static void grantSlotReward(
      Connection connection,
      int characterId,
      String todayKey,
      int position,
      String itemId,
      int count,
      long nowMillis)
      throws SQLException {
    String idemKey = "attend_roulette:" + DEFAULT_EVENT_ID + ":" + todayKey;
    String operation = "pos=" + position + ";item=" + itemId + ";count=" + count;
    try (PreparedStatement ledger = connection.prepareStatement(INSERT_LEDGER_SQL)) {
      ledger.setInt(1, characterId);
      ledger.setString(2, idemKey);
      ledger.setString(3, operation);
      ledger.setLong(4, nowMillis);
      if (ledger.executeUpdate() != 1) {
        throw new SQLException("p12_idempotency_ledger insert affected 0 rows");
      }
    }
    if (!canGrantToInventory(connection, itemId)) {
      return;
    }
    try {
      RewardInventory.give(connection, characterId, itemId, count);
    } catch (Exception failure) {
      throw new BusinessRejectionException(REWARD_FAILED_REASON);
    }
  }

  private static boolean canGrantToInventory(Connection connection, String itemId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "character_inventory")
        || !TradeModels.tableExists(connection, "ItemInfo")
        || !TradeModels.tableExists(connection, "inventory_tab_map")) {
      return false;
    }
    String sql =
        "SELECT m.scope FROM ItemInfo i "
            + "JOIN inventory_tab_map m ON m.code = i.InventoryTab AND m.code <> 'PENDING' "
            + "WHERE i.Id = ? ORDER BY i.row_id LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, itemId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return false;
        }
        if ("ROLE".equals(rows.getString(1))) {
          return TradeModels.tableExists(connection, "game_character")
              && TradeModels.tableExists(connection, "InventoryExtendLevelInfo");
        }
        return true;
      }
    }
  }
}
