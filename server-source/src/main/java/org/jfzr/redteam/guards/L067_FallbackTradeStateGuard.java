// 【模块职责】为回退交易状态机提供修订号锁、冷静期下限钳位、状态跃迁、自托管、在线连接 fail-closed 及容量表列兼容守卫。
// 【上游入口与下游输出】供 P12SocialService、TradeOfferEdits、TradeEscrowBook、TradeSettlements、StockInventoryTransactions 单行接线调用。
// 【线程模型与不变量】无状态纯函数，线程安全；冷静期恒 >= 1000ms，PRAGMA 探测使用 try-with-resources 且不破坏外层事务。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整状态白名单或容量探测后，执行 build.py 与 L067_StockTradeSchemaCompatTest 验证。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.InventoryDao;

/**
 * Pure, non-intrusive guard capsule closing the L067 security gap between the in-memory fallback
 * trade state machine and the live {@code TradeTransactionService} path.
 */
public final class L067_FallbackTradeStateGuard {
  public static final long MIN_CONFIRM_COOLDOWN_MS = 1000L;

  private L067_FallbackTradeStateGuard() {}

  /**
   * Fails closed when a live network session attempts to execute trade operations while
   * {@code P12StockSaveBridge} is disabled, preventing silent fallback that skips
   * {@code TradeWire.decode}. Offline unit tests ({@code hasChannel == false}) remain permitted.
   */
  public static void assertLiveChannelNeverFallback(
      boolean hasChannel, boolean stockBridgeEnabled) {
    if (hasChannel && !stockBridgeEnabled) {
      throw new IllegalStateException(
          "Live channel trade cannot fall back while P12StockSaveBridge is disabled");
    }
  }

  /**
   * Clamps any configured confirmation cooldown to at least {@value #MIN_CONFIRM_COOLDOWN_MS} ms,
   * blocking {@code -Djfzr.trade.confirmCooldownMs=0} or negative overrides.
   */
  public static long clampConfirmCooldownMs(long configuredMs) {
    return Math.max(MIN_CONFIRM_COOLDOWN_MS, configuredMs);
  }

  /**
   * Enforces optimistic revision matching and the clamped confirmation cooldown for both first and
   * second confirmation steps.
   */
  public static void assertCooldownAndRevision(
      long updatedMs, long nowMs, long cooldownMs, int actualRev, int expectedRev) {
    if (actualRev < 0 || expectedRev < 0 || actualRev != expectedRev) {
      throw new IllegalStateException(
          "Trade revision mismatch: expected=" + expectedRev + " actual=" + actualRev);
    }
    long effectiveCooldownMs = clampConfirmCooldownMs(cooldownMs);
    if (updatedMs <= 0L) {
      return;
    }
    if (nowMs < updatedMs) {
      throw new IllegalStateException(
          "Trade confirmation timestamp precedes last offer update: nowMs="
              + nowMs
              + " updatedMs="
              + updatedMs);
    }
    long elapsedMs = nowMs - updatedMs;
    if (elapsedMs < effectiveCooldownMs) {
      long remainingMs = effectiveCooldownMs - elapsedMs;
      throw new IllegalStateException(
          "Trade confirmation cooldown active: remainingMs=" + remainingMs);
    }
  }

  /**
   * Permits item placement only by an active trade participant while the trade is in {@code OPEN}
   * or {@code ESCROW} state, blocking {@code PENDING} state corruption and outsider tampering.
   */
  public static void assertPutItemAllowed(String status, boolean isParticipant) {
    if (!isParticipant) {
      throw new SecurityException("Non-participant is not allowed to put trade item");
    }
    boolean editable = "OPEN".equals(status) || "ESCROW".equals(status);
    if (!editable) {
      throw new IllegalStateException(
          "Trade putItem is only allowed in OPEN or ESCROW status, got: " + status);
    }
  }

  /**
   * Blocks self-escrow registration ({@code initiatorId == partnerId}), non-positive character IDs,
   * and overwriting a partner's existing active trade index.
   */
  public static void assertPartnerRegistrationSafe(
      int initiatorId, int partnerId, boolean partnerAlreadyInTrade) {
    if (initiatorId <= 0 || partnerId <= 0) {
      throw new IllegalArgumentException(
          "Trade participants must have positive character IDs: initiator="
              + initiatorId
              + " partner="
              + partnerId);
    }
    if (initiatorId == partnerId) {
      throw new IllegalStateException(
          "Self-escrow trade registration is forbidden for characterId=" + initiatorId);
    }
    if (partnerAlreadyInTrade) {
      throw new IllegalStateException(
          "Partner already holds an active trade index: partnerId=" + partnerId);
    }
  }

  /**
   * Rejects trade index removal when the current state no longer matches the observed snapshot or
   * has concurrently advanced to {@code LOCKED} or {@code COMMITTED}.
   */
  public static void assertRemovalMatchesSnapshot(String expectedStatus, String currentStatus) {
    if (expectedStatus == null || currentStatus == null) {
      throw new IllegalStateException(
          "Trade removal snapshot status must not be null: expected="
              + expectedStatus
              + " current="
              + currentStatus);
    }
    if ("LOCKED".equals(currentStatus) || "COMMITTED".equals(currentStatus)) {
      throw new IllegalStateException(
          "Cannot remove trade index once status reached " + currentStatus);
    }
    if (!expectedStatus.equals(currentStatus)) {
      throw new IllegalStateException(
          "Trade removal snapshot mismatch: expected="
              + expectedStatus
              + " current="
              + currentStatus);
    }
  }

  /**
   * Probes {@code inventory_tab_map} via {@code PRAGMA table_info(inventory_tab_map)} to verify
   * both the table and its {@code scope} column exist (case-insensitive). Uses try-with-resources
   * and never alters the caller's transaction state.
   */
  public static boolean hasInventoryTabMapScopeColumn(Connection connection) throws SQLException {
    if (connection == null) {
      throw new IllegalArgumentException("Connection must not be null");
    }
    try (Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery("PRAGMA table_info(inventory_tab_map)")) {
      while (rows.next()) {
        if ("scope".equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  /**
   * Resolves tab capacity safely across both full and simplified schemas: delegates to {@link
   * InventoryCapacityDao#capacity(Connection, long, int)} only when {@code inventory_tab_map.scope}
   * is present, otherwise falls back to {@link InventoryDao#SLOT_COUNT}.
   */
  public static int resolveTabCapacitySafely(Connection connection, int characterId, int tab)
      throws SQLException {
    if (!hasInventoryTabMapScopeColumn(connection)) {
      return InventoryDao.SLOT_COUNT;
    }
    try {
      int capacity = InventoryCapacityDao.capacity(connection, characterId, tab);
      return capacity > 0 ? capacity : InventoryDao.SLOT_COUNT;
    } catch (SQLException failure) {
      throw failure;
    } catch (Exception failure) {
      throw new SQLException("Failed to resolve inventory capacity", failure);
    }
  }
}
