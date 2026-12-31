/* 【模块职责】拦截 P12 在线/保活/周期/生效活动路由，以当日 06:00 CST 分片核算在线时长并原子发奖。
 * 【上游入口与下游输出】供 P12EventSessionService 挂载调用；委派 L010OnTimeSessionGuard 计费并调用发奖辅助。
 * 【线程模型与不变量】所有领奖与去重在单次 runAtomic(true) 事务内完成；单日时长上限 86400 秒，并发零双花。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更协议解析或发奖门禁后运行 L010OnTimeLifecycleTest 与 build.py。
 */

package org.jfzr.expansion.l010;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.expansion.l010.L010PeriodEventLedger.GrantSync;
import org.jfzr.expansion.l010.L010PeriodEventLedger.RewardConfig;
import org.jfzr.feature.P12EventConfigStore;
import org.jfzr.feature.P12OnTimeAndPeriodEventService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

/** Expansion L010 P12 interceptor enforcing daily-sharded, disconnect-pausing online duration. */
public final class L010ExpansionRouter_PR1002 {
  public static final int RESULT_OK = P12OnTimeAndPeriodEventService.RESULT_OK;
  public static final int RESULT_REJECTED = P12OnTimeAndPeriodEventService.RESULT_REJECTED;
  private static final L010ExpansionRouter_PR1002 DEFAULT_INSTANCE =
      new L010ExpansionRouter_PR1002(L010OnTimeSessionGuard.defaultInstance());

  private final L010OnTimeSessionGuard guard;
  private final L010PeriodEventRewardService periodRewardService;

  private record EventRequest(String eventKey, int rewardTier, boolean valid) {}

  public L010ExpansionRouter_PR1002(L010OnTimeSessionGuard guard) {
    this.guard = Objects.requireNonNull(guard, "guard");
    this.periodRewardService = new L010PeriodEventRewardService(this.guard);
  }

  public static L010ExpansionRouter_PR1002 defaultInstance() {
    return DEFAULT_INSTANCE;
  }

  public static boolean supports(int opcode) {
    return P12OnTimeAndPeriodEventService.supports(opcode)
        || L010PeriodEventRewardService.supports(opcode);
  }

  public static boolean tryHandleP12(
      P12WaveStateDao stateDao,
      Session session,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    return DEFAULT_INSTANCE.handleP12(stateDao, session, opcode, packet, overrides);
  }

  public static boolean tryHandleP12(
      P12WaveStateDao stateDao,
      int characterId,
      String sessionToken,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    return DEFAULT_INSTANCE.handleP12(
        stateDao, characterId, -1L, sessionToken, opcode, packet, overrides);
  }

  public static boolean tryHandleP12(
      P12WaveStateDao stateDao,
      int characterId,
      long accountId,
      String sessionToken,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    return DEFAULT_INSTANCE.handleP12(
        stateDao, characterId, accountId, sessionToken, opcode, packet, overrides);
  }

  public boolean handleP12(
      P12WaveStateDao stateDao,
      Session session,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (!supports(opcode)) {
      return false;
    }
    if (session == null || session.characterId() <= 0 || isBlank(session.id())) {
      rejectOpcode(opcode, overrides);
      return true;
    }
    return handleP12(
        stateDao, session.characterId(), session.accountId(), session.id(), opcode, packet, overrides);
  }

  public boolean handleP12(
      P12WaveStateDao stateDao,
      int characterId,
      String sessionToken,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    return handleP12(stateDao, characterId, -1L, sessionToken, opcode, packet, overrides);
  }

  public boolean handleP12(
      P12WaveStateDao stateDao,
      int characterId,
      long accountId,
      String sessionToken,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (!supports(opcode)) {
      return false;
    }
    if (stateDao == null
        || stateDao.database() == null
        || characterId <= 0
        || isBlank(sessionToken)
        || packet == null
        || overrides == null) {
      rejectOpcode(opcode, overrides);
      return true;
    }
    dispatchOpcode(stateDao, characterId, accountId, sessionToken, opcode, packet, overrides);
    return true;
  }

  private void dispatchOpcode(
      P12WaveStateDao stateDao,
      int characterId,
      long accountId,
      String sessionToken,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    switch (opcode) {
      case L010EventWireCodec.OP_REQUEST_PERIOD_EVENTS_REWARD,
          P12OnTimeAndPeriodEventService.OP_REQUEST_PERIOD_EVENTS_REWARD ->
          periodRewardService.handle(
              stateDao, characterId, accountId, sessionToken, opcode, packet, overrides);
      case P12OnTimeAndPeriodEventService.OP_ADD_ONTIME_EVENT,
          P12OnTimeAndPeriodEventService.OP_START_KEEP_CONNECTION_EVENT,
          P12OnTimeAndPeriodEventService.OP_ADD_EFFECTIVE_EVENT ->
          handleActivate(stateDao, characterId, sessionToken, packet, overrides);
      case P12OnTimeAndPeriodEventService.OP_REQUEST_ONTIME_EVENT ->
          handleRequestOnTimeEvents(stateDao, characterId, packet, overrides);
      case P12OnTimeAndPeriodEventService.OP_REMOVE_ONTIME_EVENT ->
          handleRemove(stateDao, characterId, sessionToken, packet, overrides, false);
      case P12OnTimeAndPeriodEventService.OP_REMOVE_EFFECTIVE_EVENT ->
          handleRemove(stateDao, characterId, sessionToken, packet, overrides, true);
      case P12OnTimeAndPeriodEventService.OP_END_KEEP_CONNECTION_EVENT ->
          handleRewardPath(stateDao, characterId, accountId, sessionToken, packet, overrides, true);
      case P12OnTimeAndPeriodEventService.OP_REQUEST_EVENT_REWARD ->
          handleRewardPath(stateDao, characterId, accountId, sessionToken, packet, overrides, false);
      default -> rejectOpcode(opcode, overrides);
    }
  }

  private void handleActivate(
      P12WaveStateDao stateDao,
      int characterId,
      String sessionToken,
      Packet packet,
      Map<String, Object> overrides) {
    EventRequest req = parseRequest(packet.body(), false);
    if (!req.valid()) {
      overrides.put("Result", RESULT_REJECTED);
      return;
    }
    ensureSchemas(stateDao);
    long nowMs = guard.nowMillis();
    long nowMono = guard.nowMonoNanos();
    boolean activated = stateDao.runAtomic(true, conn -> {
      long effectiveNow = P12EventConfigStore.monotonicNowMillis(nowMs);
      if (!P12EventConfigStore.isEventActiveInTx(conn, req.eventKey(), effectiveNow)) {
        return Boolean.FALSE;
      }
      guard.activateInTx(conn, characterId, req.eventKey(), sessionToken, effectiveNow, nowMono);
      return Boolean.TRUE;
    });
    overrides.put("Result", activated ? RESULT_OK : RESULT_REJECTED);
  }

  private void handleRequestOnTimeEvents(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    byte[] body = packet.body();
    String filterKey = null;
    if (body != null && body.length > 0) {
      EventRequest req = parseRequest(body, false);
      if (!req.valid()) {
        rejectOpcode(P12OnTimeAndPeriodEventService.OP_REQUEST_ONTIME_EVENT, overrides);
        return;
      }
      filterKey = req.eventKey();
    }
    List<String> registered =
        guard.queryActiveEventKeysTodayReadOnly(stateDao, characterId, filterKey, guard.nowMillis());
    overrides.put("Result", RESULT_OK);
    overrides.put("RegistOnTimeEvent", registered);
  }

  private void handleRemove(
      P12WaveStateDao stateDao,
      int characterId,
      String sessionToken,
      Packet packet,
      Map<String, Object> overrides,
      boolean replyEventId) {
    EventRequest req = parseRequest(packet.body(), false);
    if (!req.valid()) {
      int opcode = replyEventId
          ? P12OnTimeAndPeriodEventService.OP_REMOVE_EFFECTIVE_EVENT
          : P12OnTimeAndPeriodEventService.OP_REMOVE_ONTIME_EVENT;
      rejectOpcode(opcode, overrides);
      return;
    }
    ensureSchemas(stateDao);
    long nowMs = guard.nowMillis();
    long nowMono = guard.nowMonoNanos();
    boolean removed = stateDao.runAtomic(true,
        conn -> guard.removeInTx(conn, characterId, req.eventKey(), sessionToken, nowMs, nowMono));
    overrides.put("Result", removed ? RESULT_OK : RESULT_REJECTED);
    if (replyEventId) {
      overrides.put("EventId", removed ? req.eventKey() : "");
    }
  }

  private void handleRewardPath(
      P12WaveStateDao stateDao,
      int characterId,
      long accountId,
      String sessionToken,
      Packet packet,
      Map<String, Object> overrides,
      boolean endKeepConnection) {
    EventRequest req = parseRequest(packet.body(), true);
    if (!req.valid()) {
      rejectRewardWithPush(overrides, List.of());
      return;
    }
    ensureSchemas(stateDao);
    long nowMs = guard.nowMillis();
    long nowMono = guard.nowMonoNanos();
    try {
      GrantSync sync = stateDao.runAtomic(true, conn -> executeRewardInTx(
          conn, characterId, accountId, sessionToken, req, nowMs, nowMono, endKeepConnection));
      overrides.put("Result", RESULT_OK);
      applySyncOverrides(overrides, sync);
    } catch (BusinessRejectionException rejected) {
      rejectRewardWithPush(overrides, List.of(req.eventKey()));
    }
  }

  private GrantSync executeRewardInTx(
      Connection conn,
      int characterId,
      long accountId,
      String sessionToken,
      EventRequest req,
      long nowMs,
      long nowMono,
      boolean endKeepConnection) throws SQLException {
    long effectiveNow = P12EventConfigStore.monotonicNowMillis(nowMs);
    if (!P12EventConfigStore.isEventActiveInTx(conn, req.eventKey(), effectiveNow)) {
      throw new BusinessRejectionException("event inactive or expired: " + req.eventKey());
    }
    String businessDay = L010OnTimeSessionGuard.businessDayForMillis(effectiveNow);
    return endKeepConnection
        ? endKeepConnectionInTx(
            conn, characterId, accountId, sessionToken, req, businessDay, effectiveNow, nowMono)
        : claimRewardInTx(
            conn, characterId, accountId, sessionToken, req, businessDay, effectiveNow, nowMono);
  }

  private GrantSync endKeepConnectionInTx(
      Connection conn,
      int characterId,
      long accountId,
      String sessionToken,
      EventRequest req,
      String businessDay,
      long effectiveNow,
      long nowMono) throws SQLException {
    long totalSec = guard.pauseAndSettleInTx(
        conn, characterId, req.eventKey(), sessionToken, effectiveNow, nowMono);
    RewardConfig reward =
        L010PeriodEventLedger.selectRewardConfigInTx(conn, req.eventKey(), req.rewardTier());
    if (reward == null
        || totalSec < reward.minOnlineSeconds()
        || (reward.goldAmount() <= 0L && reward.itemCount() <= 0)) {
      return GrantSync.NONE;
    }
    L010PeriodEventLedger.verifyStockReadyInTx(conn, characterId);
    String scopeKey = L010PeriodEventLedger.resolveScopeKeyInTx(
        conn, req.eventKey(), characterId, accountId);
    if (!L010PeriodEventLedger.tryInsertClaimRowInTx(
        conn, scopeKey, characterId, req.eventKey(), req.rewardTier(), businessDay, effectiveNow)) {
      return GrantSync.NONE;
    }
    return L010PeriodEventLedger.deliverRewardInTx(conn, characterId, reward);
  }

  private GrantSync claimRewardInTx(
      Connection conn,
      int characterId,
      long accountId,
      String sessionToken,
      EventRequest req,
      String businessDay,
      long effectiveNow,
      long nowMono) throws SQLException {
    RewardConfig reward =
        L010PeriodEventLedger.selectRewardConfigInTx(conn, req.eventKey(), req.rewardTier());
    if (reward == null || (reward.goldAmount() <= 0L && reward.itemCount() <= 0)) {
      throw new BusinessRejectionException("missing configured reward for " + req.eventKey());
    }
    L010PeriodEventLedger.verifyOnlineDurationInTx(
        conn, guard, characterId, sessionToken, reward, effectiveNow, nowMono);
    L010PeriodEventLedger.verifyStockReadyInTx(conn, characterId);
    String scopeKey = L010PeriodEventLedger.resolveScopeKeyInTx(
        conn, req.eventKey(), characterId, accountId);
    if (!L010PeriodEventLedger.tryInsertClaimRowInTx(
        conn, scopeKey, characterId, req.eventKey(), req.rewardTier(), businessDay, effectiveNow)) {
      throw new BusinessRejectionException("already claimed on business day " + businessDay);
    }
    return L010PeriodEventLedger.deliverRewardInTx(conn, characterId, reward);
  }

  private static void ensureSchemas(P12WaveStateDao stateDao) {
    L010OnTimeSessionGuard.ensureSchema(stateDao);
    L010PeriodEventLedger.ensureSchema(stateDao);
  }

  private static void rejectRewardWithPush(
      Map<String, Object> overrides, List<String> failedEventIds) {
    overrides.put("Result", RESULT_REJECTED);
    Packet failedPacket = L010EventWireCodec.encodeSendEventsRewardFailed(failedEventIds);
    L010PeriodEventRewardService.appendPushPacket(overrides, failedPacket);
  }

  private static void applySyncOverrides(Map<String, Object> overrides, GrantSync sync) {
    if (sync.goldUpdated()) {
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    }
    if (!sync.slots().isEmpty()) {
      overrides.put(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY, sync.slots());
    }
  }

  private static void rejectOpcode(int opcode, Map<String, Object> overrides) {
    if (overrides == null) {
      return;
    }
    overrides.put("Result", RESULT_REJECTED);
    if (opcode == P12OnTimeAndPeriodEventService.OP_REQUEST_ONTIME_EVENT) {
      overrides.put("RegistOnTimeEvent", List.of());
    } else if (opcode == P12OnTimeAndPeriodEventService.OP_REMOVE_EFFECTIVE_EVENT) {
      overrides.put("EventId", "");
    }
  }

  private static EventRequest parseRequest(byte[] body, boolean allowTier) {
    if (body == null || body.length < 4) {
      return new EventRequest("", 0, false);
    }
    int codeUnits = (body[0] & 0xFF) | ((body[1] & 0xFF) << 8);
    int next = 2 + codeUnits * 2;
    if (codeUnits < 1 || next > body.length || body[next - 2] != 0 || body[next - 1] != 0) {
      return new EventRequest("", 0, false);
    }
    String key = new String(body, 2, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE);
    if (!isValidKey(key)) {
      return new EventRequest("", 0, false);
    }
    if (next == body.length) {
      return new EventRequest(key, 0, true);
    }
    if (allowTier && next + 4 == body.length) {
      int tier = readIntLe(body, next);
      return tier >= 0 ? new EventRequest(key, tier, true) : new EventRequest("", 0, false);
    }
    return new EventRequest("", 0, false);
  }

  private static int readIntLe(byte[] body, int offset) {
    return (body[offset] & 0xFF)
        | ((body[offset + 1] & 0xFF) << 8)
        | ((body[offset + 2] & 0xFF) << 16)
        | ((body[offset + 3] & 0xFF) << 24);
  }

  private static boolean isValidKey(String key) {
    return key != null
        && !key.isBlank()
        && key.equals(key.strip())
        && key.chars().noneMatch(Character::isISOControl);
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }
}
