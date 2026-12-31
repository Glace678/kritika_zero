/* 【模块职责】加固周期活动 0x40B8/0x566E 双号领奖，事务内复核窗口与双维度去重并统一推送 0x2DA1。
 * 【上游入口与下游输出】支持 P12 路由经 WorldBossQueries.PUSH_PACKETS_KEY 推送与 P4 经 sendPacket 直发 0x2DA1。
 * 【线程模型与不变量】每项活动独占 runAtomic(true) 写事务；窗口失效、重复领取或 Stock 异常整笔回滚零吞奖。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更发奖判定或推送逻辑后运行 L010PeriodEventRewardTest 全量回归。
 */

package org.jfzr.expansion.l010;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.expansion.l010.L010EventWireCodec.DecodedRewardRequest;
import org.jfzr.expansion.l010.L010PeriodEventLedger.GrantSync;
import org.jfzr.expansion.l010.L010PeriodEventLedger.RewardConfig;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.P12EventConfigStore;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.world.zenithboss.WorldBossQueries;

/** Hardened dual-opcode period event reward service with 0x2DA1 failure push and rollback safety. */
public final class L010PeriodEventRewardService {
  public static final int OP_REQUEST_PERIOD_EVENTS_REWARD =
      L010EventWireCodec.OP_REQUEST_PERIOD_EVENTS_REWARD;
  public static final int OP_REQUEST_PERIOD_EVENTS_REWARD_LEGACY =
      L010EventWireCodec.OP_REQUEST_PERIOD_EVENTS_REWARD_LEGACY;
  public static final int OP_SEND_EVENTS_REWARD_FAILED =
      L010EventWireCodec.OP_SEND_EVENTS_REWARD_FAILED;

  public static final int RESULT_OK = 0;
  public static final int RESULT_REJECTED = 1;

  private static final L010PeriodEventRewardService DEFAULT_INSTANCE =
      new L010PeriodEventRewardService(L010OnTimeSessionGuard.defaultInstance());

  private final Clock clock;
  private final L010OnTimeSessionGuard onTimeGuard;

  /** Deduplication scope for a period event in {@code l010_period_event_claim}. */
  public enum ClaimScope {
    ACCOUNT,
    CHARACTER
  }

  /** Structured result for callers and tests inspecting claimed/failed event IDs and syncs. */
  public record ClaimOutcome(
      int result,
      List<String> claimedEventIds,
      List<String> failedEventIds,
      Packet failedPushPacket,
      boolean goldUpdated,
      List<P12StockSaveBridge.InventorySlotSync> syncedSlots) {}

  public L010PeriodEventRewardService() {
    this(L010OnTimeSessionGuard.defaultInstance());
  }

  public L010PeriodEventRewardService(Clock clock) {
    this(new L010OnTimeSessionGuard(Objects.requireNonNull(clock, "clock"), System::nanoTime));
  }

  public L010PeriodEventRewardService(L010OnTimeSessionGuard onTimeGuard) {
    this.onTimeGuard = Objects.requireNonNull(onTimeGuard, "onTimeGuard");
    this.clock = onTimeGuard.clock();
  }

  public static L010PeriodEventRewardService defaultInstance() {
    return DEFAULT_INSTANCE;
  }

  public static boolean supports(int opcode) {
    return L010EventWireCodec.supportsRequestOpcode(opcode);
  }

  /** Configures whether a period event deduplicates per account or per character. */
  public static void configureEventScope(
      P12WaveStateDao stateDao, String eventKey, ClaimScope scope) {
    if (stateDao == null || !L010EventWireCodec.isValidKey(eventKey) || scope == null) {
      throw new IllegalArgumentException("Valid stateDao, eventKey, and ClaimScope are required");
    }
    L010PeriodEventLedger.upsertScope(stateDao, eventKey, scope, System.currentTimeMillis());
  }

  /** P12 channel entrypoint resolving account ID from stock character when needed. */
  public boolean handle(
      P12WaveStateDao stateDao, int characterId, int opcode,
      Packet packet, Map<String, Object> overrides) {
    return handle(stateDao, characterId, -1L, opcode, packet, overrides);
  }

  /** P12 channel entrypoint writing 0x2DA1 into {@link WorldBossQueries#PUSH_PACKETS_KEY}. */
  public boolean handle(
      P12WaveStateDao stateDao, int characterId, long accountId, int opcode,
      Packet packet, Map<String, Object> overrides) {
    return handle(stateDao, characterId, accountId, "", opcode, packet, overrides);
  }

  /** P12 channel entrypoint with explicit session token for live monotonic on-time reads. */
  public boolean handle(
      P12WaveStateDao stateDao, int characterId, long accountId, String sessionToken,
      int opcode, Packet packet, Map<String, Object> overrides) {
    if (!supports(opcode)) {
      return false;
    }
    execute(stateDao, characterId, accountId, sessionToken, packet, overrides, null);
    return true;
  }

  /** P4 channel entrypoint pushing 0x2DA1 directly through {@link GameContext#sendPacket}. */
  public ClaimOutcome handleP4(
      GameContext context, Session session, P12WaveStateDao stateDao, Packet packet) {
    if (packet == null || !supports(packet.opcode())) {
      throw new IllegalArgumentException("Unsupported period event reward opcode");
    }
    int characterId = session == null ? -1 : session.characterId();
    long accountId = session == null ? -1L : session.accountId();
    String sessionToken = session == null ? "" : session.id();
    Consumer<Packet> sender = (context != null && session != null)
        ? pushPacket -> context.sendPacket(session, pushPacket)
        : null;
    Map<String, Object> overrides = new LinkedHashMap<>();
    return execute(stateDao, characterId, accountId, sessionToken, packet, overrides, sender);
  }

  /** Channel-agnostic entrypoint supporting both P12 overrides and a direct packet sender. */
  public ClaimOutcome handleWithSender(
      P12WaveStateDao stateDao, int characterId, long accountId, Packet packet,
      Map<String, Object> overrides, Consumer<Packet> packetSender) {
    if (packet == null || !supports(packet.opcode())) {
      throw new IllegalArgumentException("Unsupported period event reward opcode");
    }
    return execute(stateDao, characterId, accountId, "", packet, overrides, packetSender);
  }

  private ClaimOutcome execute(
      P12WaveStateDao stateDao, int characterId, long accountId, String sessionToken,
      Packet packet, Map<String, Object> overrides, Consumer<Packet> packetSender) {
    if (stateDao == null || stateDao.database() == null || characterId <= 0 || packet == null) {
      return emitRejection(List.of(), overrides, packetSender);
    }
    DecodedRewardRequest request = L010EventWireCodec.decodePeriodRewardRequest(packet.body());
    if (!request.valid() || request.eventIds().isEmpty()) {
      return emitRejection(List.of(), overrides, packetSender);
    }
    L010PeriodEventLedger.ensureSchema(stateDao);
    return processBatch(
        stateDao, characterId, accountId, sessionToken, request, overrides, packetSender);
  }

  private ClaimOutcome processBatch(
      P12WaveStateDao stateDao, int characterId, long accountId, String sessionToken,
      DecodedRewardRequest request, Map<String, Object> overrides, Consumer<Packet> packetSender) {
    List<String> claimed = new ArrayList<>();
    List<String> failed = new ArrayList<>();
    List<P12StockSaveBridge.InventorySlotSync> allSlots = new ArrayList<>();
    boolean anyGoldUpdated = false;

    for (String eventKey : request.eventIds()) {
      GrantSync grantSync = tryClaimSingleEvent(
          stateDao, characterId, accountId, sessionToken, eventKey, request.rewardTier());
      if (grantSync == null) {
        failed.add(eventKey);
        continue;
      }
      claimed.add(eventKey);
      anyGoldUpdated = anyGoldUpdated || grantSync.goldUpdated();
      allSlots.addAll(grantSync.slots());
    }

    int result = failed.isEmpty() && !claimed.isEmpty() ? RESULT_OK : RESULT_REJECTED;
    Packet failedPacket = failed.isEmpty()
        ? null
        : L010EventWireCodec.encodeSendEventsRewardFailed(failed);
    applyOverridesAndPush(overrides, result, anyGoldUpdated, allSlots, failedPacket, packetSender);
    return new ClaimOutcome(
        result, List.copyOf(claimed), List.copyOf(failed),
        failedPacket, anyGoldUpdated, List.copyOf(allSlots));
  }

  private GrantSync tryClaimSingleEvent(
      P12WaveStateDao stateDao, int characterId, long accountId, String sessionToken,
      String eventKey, int rewardTier) {
    try {
      return stateDao.runAtomic(true, connection -> claimSingleInTx(
          connection, characterId, accountId, sessionToken, eventKey, rewardTier));
    } catch (BusinessRejectionException rejected) {
      return null;
    }
  }

  private GrantSync claimSingleInTx(
      Connection connection, int characterId, long accountId, String sessionToken,
      String eventKey, int rewardTier) throws SQLException {
    long effectiveNow = P12EventConfigStore.monotonicNowMillis(clock.millis());
    long nowMono = onTimeGuard.nowMonoNanos();
    if (!P12EventConfigStore.isEventActiveInTx(connection, eventKey, effectiveNow)) {
      throw new BusinessRejectionException("Period event inactive or expired: " + eventKey);
    }
    RewardConfig reward = L010PeriodEventLedger.selectRewardConfigInTx(
        connection, eventKey, rewardTier);
    if (reward == null || (reward.goldAmount() <= 0L && reward.itemCount() <= 0)) {
      throw new BusinessRejectionException("Missing configured reward for " + eventKey);
    }
    L010PeriodEventLedger.verifyOnlineDurationInTx(
        connection, onTimeGuard, characterId, sessionToken, reward, effectiveNow, nowMono);
    L010PeriodEventLedger.verifyStockReadyInTx(connection, characterId);

    String scopeKey = L010PeriodEventLedger.resolveScopeKeyInTx(
        connection, eventKey, characterId, accountId);
    String businessDayCst = DailyGrants.businessDay(Instant.ofEpochMilli(effectiveNow)).toString();
    boolean inserted = L010PeriodEventLedger.tryInsertClaimRowInTx(
        connection, scopeKey, characterId, eventKey, rewardTier, businessDayCst, effectiveNow);
    if (!inserted) {
      throw new BusinessRejectionException("Already claimed for scope " + scopeKey);
    }
    return L010PeriodEventLedger.deliverRewardInTx(connection, characterId, reward);
  }

  private ClaimOutcome emitRejection(
      List<String> failedIds, Map<String, Object> overrides, Consumer<Packet> packetSender) {
    Packet failedPacket = L010EventWireCodec.encodeSendEventsRewardFailed(failedIds);
    applyOverridesAndPush(overrides, RESULT_REJECTED, false, List.of(), failedPacket, packetSender);
    return new ClaimOutcome(
        RESULT_REJECTED, List.of(), List.copyOf(failedIds), failedPacket, false, List.of());
  }

  private static void applyOverridesAndPush(
      Map<String, Object> overrides, int result, boolean goldUpdated,
      List<P12StockSaveBridge.InventorySlotSync> syncedSlots,
      Packet failedPacket, Consumer<Packet> packetSender) {
    if (overrides != null) {
      overrides.put("Result", result);
      if (goldUpdated) {
        overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
      }
      if (!syncedSlots.isEmpty()) {
        overrides.put(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY, List.copyOf(syncedSlots));
      }
      if (failedPacket != null) {
        appendPushPacket(overrides, failedPacket);
      }
    }
    if (failedPacket != null && packetSender != null) {
      packetSender.accept(failedPacket);
    }
  }

  static void appendPushPacket(Map<String, Object> overrides, Packet pushPacket) {
    Object existing = overrides.get(WorldBossQueries.PUSH_PACKETS_KEY);
    List<Packet> packets = new ArrayList<>();
    if (existing instanceof List<?> currentList) {
      for (Object item : currentList) {
        if (item instanceof Packet existingPacket) {
          packets.add(existingPacket);
        }
      }
    }
    packets.add(pushPacket);
    overrides.put(WorldBossQueries.PUSH_PACKETS_KEY, List.copyOf(packets));
  }
}
