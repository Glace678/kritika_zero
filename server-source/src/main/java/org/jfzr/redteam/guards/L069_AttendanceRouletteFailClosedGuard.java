/* 【模块职责】并发锁期提供签到转盘严格 fail-closed 发奖守卫胶囊，阻断缺表/缺角色/缺道具时的静默降级。
 * 【上游入口与下游输出】实现 P12AttendanceRouletteService.RewardGrantor 契约，经 P12EventRewardBridge.grantRewardBundleStrictInTx 原子发奖并写台账。
 * 【线程模型与不变量】无状态工具类，在调用方 SQLite 写事务连接内执行；任何前置校验或发奖失败一律抛出 BusinessRejectionException 触发整单回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 python3 server-source/build.py 与 org.jfzr.redteam.fuzz.L069_AttendanceRouletteFailClosedTest。
 */

package org.jfzr.redteam.guards;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12AttendanceRouletteService;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;

/**
 * Fail-closed reward grantor capsule for {@link P12AttendanceRouletteService}.
 *
 * <p>Delegates directly to {@code P12EventRewardBridge.grantRewardBundleStrictInTx} so missing
 * {@code game_character}/inventory tables, missing character rows, missing {@code ItemInfo}
 * definitions, or full inventory always throw {@link BusinessRejectionException} and roll back
 * {@code p12_attendance_roulette} atomically without silent {@code LEDGER_ONLY}/{@code STOCK_WALLET}
 * degradation.
 */
public final class L069_AttendanceRouletteFailClosedGuard {
  public static final String DELIVERY_MODE_STRICT = "STOCK_INVENTORY_AND_WALLET";
  private static final String FULL_INVENTORY_MESSAGE = "inventory full for attendance reward";

  private static final Method GRANT_BUNDLE_STRICT_METHOD = resolveGrantBundleStrictMethod();
  private static final Method GOLD_UPDATED_ACCESSOR = resolveSyncAccessor("goldUpdated");
  private static final Method SYNCED_SLOTS_ACCESSOR = resolveSyncAccessor("syncedSlots");

  private L069_AttendanceRouletteFailClosedGuard() {}

  /**
   * Executes strict fail-closed attendance roulette reward delivery inside the caller's write
   * transaction. Matches {@link P12AttendanceRouletteService.RewardGrantor} directly.
   */
  public static P12AttendanceRouletteService.GrantOutcome grantRewardStrictInTx(
      Connection connection,
      int characterId,
      String eventId,
      String attendDate,
      int roulettePosition,
      P12AttendanceRouletteService.RouletteReward reward,
      long nowMillis)
      throws SQLException {
    validateInputs(connection, characterId, eventId, attendDate, reward);
    Object bundleSync =
        invokeGrantBundleStrict(
            connection, characterId, reward.gold(), reward.itemId(), reward.count());
    boolean goldUpdated = readGoldUpdated(bundleSync);
    List<InventorySlotSync> syncedSlots = readSyncedSlots(bundleSync);
    insertRewardLedger(
        connection,
        characterId,
        eventId,
        attendDate,
        roulettePosition,
        reward,
        DELIVERY_MODE_STRICT,
        nowMillis);
    return new P12AttendanceRouletteService.GrantOutcome(
        DELIVERY_MODE_STRICT, goldUpdated, syncedSlots);
  }

  private static void validateInputs(
      Connection connection,
      int characterId,
      String eventId,
      String attendDate,
      P12AttendanceRouletteService.RouletteReward reward) {
    if (connection == null || characterId <= 0) {
      throw new BusinessRejectionException("invalid attendance reward actor or connection");
    }
    if (eventId == null || eventId.isBlank() || attendDate == null || attendDate.isBlank()) {
      throw new BusinessRejectionException("invalid attendance reward event key or date");
    }
    if (reward == null || reward.count() <= 0 || reward.gold() < 0L) {
      throw new BusinessRejectionException("invalid attendance roulette reward descriptor");
    }
  }

  private static Method resolveGrantBundleStrictMethod() {
    try {
      Class<?> bridgeClass = Class.forName("org.jfzr.feature.P12EventRewardBridge");
      Method method =
          bridgeClass.getDeclaredMethod(
              "grantRewardBundleStrictInTx",
              Connection.class,
              int.class,
              long.class,
              String.class,
              int.class,
              String.class);
      method.setAccessible(true);
      return method;
    } catch (ReflectiveOperationException failure) {
      throw new ExceptionInInitializerError(failure);
    }
  }

  private static Method resolveSyncAccessor(String accessorName) {
    try {
      Class<?> syncClass = Class.forName("org.jfzr.feature.P12EventRewardBridge$RewardBundleSync");
      Method method = syncClass.getDeclaredMethod(accessorName);
      method.setAccessible(true);
      return method;
    } catch (ReflectiveOperationException failure) {
      throw new ExceptionInInitializerError(failure);
    }
  }

  private static Object invokeGrantBundleStrict(
      Connection connection, int characterId, long goldDelta, String itemId, int itemCount)
      throws SQLException {
    try {
      return GRANT_BUNDLE_STRICT_METHOD.invoke(
          null, connection, characterId, goldDelta, itemId, itemCount, FULL_INVENTORY_MESSAGE);
    } catch (InvocationTargetException wrapped) {
      Throwable cause = wrapped.getCause();
      if (cause instanceof SQLException sql) {
        throw sql;
      }
      if (cause instanceof RuntimeException runtime) {
        throw runtime;
      }
      throw new SQLException("P12EventRewardBridge.grantRewardBundleStrictInTx failed", cause);
    } catch (IllegalAccessException failure) {
      throw new SQLException(
          "Unable to access P12EventRewardBridge.grantRewardBundleStrictInTx", failure);
    }
  }

  private static boolean readGoldUpdated(Object bundleSync) throws SQLException {
    try {
      return Boolean.TRUE.equals(GOLD_UPDATED_ACCESSOR.invoke(bundleSync));
    } catch (ReflectiveOperationException failure) {
      throw new SQLException("Unable to read RewardBundleSync.goldUpdated", failure);
    }
  }

  @SuppressWarnings("unchecked")
  private static List<InventorySlotSync> readSyncedSlots(Object bundleSync) throws SQLException {
    try {
      Object raw = SYNCED_SLOTS_ACCESSOR.invoke(bundleSync);
      return raw instanceof List<?> list ? (List<InventorySlotSync>) list : List.of();
    } catch (ReflectiveOperationException failure) {
      throw new SQLException("Unable to read RewardBundleSync.syncedSlots", failure);
    }
  }

  private static void insertRewardLedger(
      Connection connection,
      int characterId,
      String eventId,
      String attendDate,
      int roulettePosition,
      P12AttendanceRouletteService.RouletteReward reward,
      String deliveryMode,
      long grantedAt)
      throws SQLException {
    String sql =
        """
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
