/* 【模块职责】维护防流失特殊限时竞速状态机、真实发奖与 06:00 CST 按日去重。
 * 【上游入口与下游输出】P12EventSessionService 委派 0x15A9/0xE2DB，调用 Store 与库存/金币完成原子结算。
 * 【线程模型与不变量】DDL 在事务外幂等执行；领奖与过期在 runAtomic(true) 内原子提交，已 CLAIMED 不可回退。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动窗口、奖励或日切后运行 P12PreventLeavingTimeAttackRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.social.community.SocialBody;

/** PreventLeavingSystem special time attack state machine, reward grantor, and 06:00 CST dedup. */
public final class P12PreventLeavingTimeAttackService {
  public static final String EVENT_KEY_PREVENT_LEAVING = "prevent_leaving_time_attack";
  public static final String STATE_KEY_COMPAT = P12PreventLeavingTimeAttackStore.STATE_KEY_COMPAT;
  public static final String STATE_ACTIVE = "ACTIVE";
  public static final String STATE_READY = "READY";
  public static final String STATE_CLAIMED = "CLAIMED";
  public static final String STATE_EXPIRED = "EXPIRED";

  public static final String DEFAULT_REWARD_ITEM = "Event_Bind_EnhanceStone";
  public static final int DEFAULT_REWARD_COUNT = 2;
  public static final long DEFAULT_REWARD_GOLD = 1000L;
  public static final long DEFAULT_CHALLENGE_WINDOW_MS = 3_600_000L;
  public static final long DEFAULT_ONLINE_QUALIFY_MS = 300_000L;

  /** Persisted snapshot of one character's prevent-leaving time attack row for a CST business day. */
  public record TimeAttackState(
      int characterId,
      String businessDayCst,
      String state,
      long startedAtMs,
      long expireAtMs,
      long claimedAtMs) {}

  private record ClaimOutcome(
      boolean goldUpdated, List<P12StockSaveBridge.InventorySlotSync> syncedSlots) {}

  private P12PreventLeavingTimeAttackService() {}

  public static void ensureSchema(Connection connection) throws SQLException {
    P12PreventLeavingTimeAttackStore.ensureSchema(connection);
  }

  public static void ensureSchema(P12WaveStateDao stateDao) {
    P12PreventLeavingTimeAttackStore.ensureSchemaCommitted(stateDao);
  }

  public static void handle(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    handle(stateDao, characterId, clientSession, packet, overrides, System.currentTimeMillis());
  }

  static void handle(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides,
      long nowMillis) {
    SocialBody.require(characterId > 0 && packet != null, "invalid prevent leaving actor");
    new SocialBody(packet).done();
    int opcode = packet.opcode();
    if (opcode == P12EventSessionService.OP_PREVENT_LEAVING_REWARD) {
      handleClaimReward(stateDao, characterId, clientSession, overrides, nowMillis);
      return;
    }
    if (opcode == P12EventSessionService.OP_PREVENT_LEAVING_EXPIRE) {
      handleExpire(stateDao, characterId, nowMillis);
      return;
    }
    throw new BusinessRejectionException(
        "unregistered prevent leaving opcode: 0x" + Integer.toHexString(opcode));
  }

  public static TimeAttackState startChallenge(
      P12WaveStateDao stateDao, int characterId, long durationMillis, long nowMillis) {
    return initializeState(stateDao, characterId, STATE_ACTIVE, durationMillis, nowMillis);
  }

  public static TimeAttackState markReady(
      P12WaveStateDao stateDao, int characterId, long durationMillis, long nowMillis) {
    return initializeState(stateDao, characterId, STATE_READY, durationMillis, nowMillis);
  }

  public static TimeAttackState loadState(
      P12WaveStateDao stateDao, int characterId, long nowMillis) {
    P12PreventLeavingTimeAttackStore.ensureSchemaCommitted(stateDao);
    String businessDay = businessDayCst(nowMillis);
    return stateDao.runAtomic(
        false,
        connection ->
            P12PreventLeavingTimeAttackStore.selectState(connection, characterId, businessDay));
  }

  private static TimeAttackState initializeState(
      P12WaveStateDao stateDao,
      int characterId,
      String targetState,
      long durationMillis,
      long nowMillis) {
    SocialBody.require(characterId > 0 && durationMillis > 0L, "invalid time attack init args");
    requireEventActive(stateDao, nowMillis);
    P12PreventLeavingTimeAttackStore.ensureSchemaCommitted(stateDao);
    String businessDay = businessDayCst(nowMillis);
    long expireAtMs = Math.addExact(nowMillis, durationMillis);
    return stateDao.runAtomic(
        true,
        connection ->
            upsertActiveOrReadyInTx(
                connection, characterId, businessDay, targetState, nowMillis, expireAtMs));
  }

  private static TimeAttackState upsertActiveOrReadyInTx(
      Connection connection,
      int characterId,
      String businessDay,
      String targetState,
      long nowMillis,
      long expireAtMs)
      throws SQLException {
    TimeAttackState current =
        P12PreventLeavingTimeAttackStore.selectState(connection, characterId, businessDay);
    if (current == null) {
      P12PreventLeavingTimeAttackStore.insertState(
          connection, characterId, businessDay, targetState, nowMillis, expireAtMs, 0L);
      P12PreventLeavingTimeAttackStore.syncCompatState(
          connection, characterId, targetState, 1, nowMillis);
      return new TimeAttackState(characterId, businessDay, targetState, nowMillis, expireAtMs, 0L);
    }
    if (STATE_CLAIMED.equals(current.state()) || STATE_EXPIRED.equals(current.state())) {
      throw new BusinessRejectionException("time attack already closed for business day");
    }
    if (STATE_READY.equals(targetState) && STATE_ACTIVE.equals(current.state())) {
      SocialBody.require(
          current.expireAtMs() <= 0L || nowMillis <= current.expireAtMs(), "time attack expired");
      P12PreventLeavingTimeAttackStore.markReadyInTx(connection, characterId, businessDay);
      P12PreventLeavingTimeAttackStore.syncCompatState(
          connection, characterId, STATE_READY, 1, nowMillis);
      return new TimeAttackState(
          characterId,
          businessDay,
          STATE_READY,
          current.startedAtMs(),
          current.expireAtMs(),
          current.claimedAtMs());
    }
    return current;
  }

  private static void handleClaimReward(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Map<String, Object> overrides,
      long nowMillis) {
    requireEventActive(stateDao, nowMillis);
    P12PreventLeavingTimeAttackStore.ensureSchemaCommitted(stateDao);
    String businessDay = businessDayCst(nowMillis);
    boolean onlineQualified = isOnlineQualified(clientSession, nowMillis);
    ClaimOutcome outcome =
        stateDao.runAtomic(
            true,
            connection ->
                claimRewardInTx(connection, characterId, businessDay, onlineQualified, nowMillis));
    overrides.put("Result", 0);
    if (outcome.goldUpdated()) {
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    }
    if (!outcome.syncedSlots().isEmpty()) {
      overrides.put(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY, outcome.syncedSlots());
    }
  }

  private static ClaimOutcome claimRewardInTx(
      Connection connection,
      int characterId,
      String businessDay,
      boolean onlineQualified,
      long nowMillis)
      throws SQLException {
    TimeAttackState state =
        P12PreventLeavingTimeAttackStore.selectState(connection, characterId, businessDay);
    if (state == null) {
      state = lazyInitReadyInTx(connection, characterId, businessDay, onlineQualified, nowMillis);
    }
    SocialBody.require(STATE_READY.equals(state.state()), "challenge not ready or already closed");
    SocialBody.require(
        state.expireAtMs() <= 0L || nowMillis <= state.expireAtMs(), "time attack expired");
    ClaimOutcome granted = grantRewardsInTx(connection, characterId);
    P12PreventLeavingTimeAttackStore.markClaimedInTx(
        connection, characterId, businessDay, nowMillis);
    P12PreventLeavingTimeAttackStore.syncCompatState(
        connection, characterId, STATE_CLAIMED, 1, nowMillis);
    return granted;
  }

  private static TimeAttackState lazyInitReadyInTx(
      Connection connection,
      int characterId,
      String businessDay,
      boolean onlineQualified,
      long nowMillis)
      throws SQLException {
    String compat = P12PreventLeavingTimeAttackStore.readCompatState(connection, characterId);
    boolean eligible = STATE_READY.equals(compat) || onlineQualified;
    SocialBody.require(eligible, "time attack challenge not ready");
    long expireAtMs = Math.addExact(nowMillis, DEFAULT_CHALLENGE_WINDOW_MS);
    P12PreventLeavingTimeAttackStore.insertState(
        connection, characterId, businessDay, STATE_READY, nowMillis, expireAtMs, 0L);
    return new TimeAttackState(characterId, businessDay, STATE_READY, nowMillis, expireAtMs, 0L);
  }

  private static ClaimOutcome grantRewardsInTx(Connection connection, int characterId)
      throws SQLException {
    if (!P12PreventLeavingTimeAttackStore.hasStockCharacter(connection, characterId)) {
      return new ClaimOutcome(false, List.of());
    }
    boolean goldUpdated = false;
    if (DEFAULT_REWARD_GOLD > 0L) {
      StockLedgerRows.adjustCharacterWallet(connection, characterId, DEFAULT_REWARD_GOLD, 0L);
      goldUpdated = true;
    }
    List<P12StockSaveBridge.InventorySlotSync> syncedSlots = List.of();
    if (P12PreventLeavingTimeAttackStore.canGrantStockItem(connection, DEFAULT_REWARD_ITEM)) {
      syncedSlots = deliverStockItem(connection, characterId);
    }
    return new ClaimOutcome(goldUpdated, syncedSlots);
  }

  private static List<P12StockSaveBridge.InventorySlotSync> deliverStockItem(
      Connection connection, int characterId) throws SQLException {
    try {
      List<FeatureDb.InventoryChange> changes =
          RewardInventory.give(connection, characterId, DEFAULT_REWARD_ITEM, DEFAULT_REWARD_COUNT);
      List<P12StockSaveBridge.InventorySlotSync> slots = new ArrayList<>(changes.size());
      for (FeatureDb.InventoryChange change : changes) {
        slots.add(
            new P12StockSaveBridge.InventorySlotSync(
                change.item().tab(), change.item().slot(), change.added()));
      }
      return List.copyOf(slots);
    } catch (RewardInventory.Full full) {
      throw new BusinessRejectionException("inventory full for prevent leaving reward");
    } catch (SQLException sqlFailure) {
      throw sqlFailure;
    } catch (Exception failure) {
      throw new BusinessRejectionException(
          "prevent leaving reward grant failed: " + failure.getMessage());
    }
  }

  private static void handleExpire(P12WaveStateDao stateDao, int characterId, long nowMillis) {
    P12PreventLeavingTimeAttackStore.ensureSchemaCommitted(stateDao);
    String businessDay = businessDayCst(nowMillis);
    stateDao.runAtomic(true, connection -> expireInTx(connection, characterId, businessDay, nowMillis));
  }

  private static boolean expireInTx(
      Connection connection, int characterId, String businessDay, long nowMillis)
      throws SQLException {
    TimeAttackState state =
        P12PreventLeavingTimeAttackStore.selectState(connection, characterId, businessDay);
    if (state == null) {
      String compat = P12PreventLeavingTimeAttackStore.readCompatState(connection, characterId);
      boolean canExpireCompat = STATE_READY.equals(compat) || STATE_ACTIVE.equals(compat);
      SocialBody.require(canExpireCompat, "challenge not active or ready");
      P12PreventLeavingTimeAttackStore.insertState(
          connection, characterId, businessDay, STATE_EXPIRED, nowMillis, nowMillis, 0L);
      P12PreventLeavingTimeAttackStore.syncCompatState(
          connection, characterId, STATE_EXPIRED, 0, nowMillis);
      return true;
    }
    SocialBody.require(!STATE_CLAIMED.equals(state.state()), "claimed time attack cannot expire");
    P12PreventLeavingTimeAttackStore.markExpiredInTx(
        connection, characterId, businessDay, nowMillis);
    P12PreventLeavingTimeAttackStore.syncCompatState(
        connection, characterId, STATE_EXPIRED, 0, nowMillis);
    return true;
  }

  private static void requireEventActive(P12WaveStateDao stateDao, long nowMillis) {
    SocialBody.require(
        P12EventConfigStore.isEventActive(stateDao, EVENT_KEY_PREVENT_LEAVING, nowMillis),
        "prevent leaving event inactive");
  }

  private static boolean isOnlineQualified(Session clientSession, long nowMillis) {
    if (clientSession == null || clientSession.connectedAt() == null) {
      return false;
    }
    long connectedAtMs = clientSession.connectedAt().toEpochMilli();
    return nowMillis >= connectedAtMs && (nowMillis - connectedAtMs) >= DEFAULT_ONLINE_QUALIFY_MS;
  }

  private static String businessDayCst(long nowMillis) {
    return DailyGrants.businessDay(Instant.ofEpochMilli(nowMillis)).toString();
  }
}
