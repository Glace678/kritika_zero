// 【模块职责】L007 统一接线门面：收口竞猜调度、路由门禁、总账守恒巡检与组队小游戏生命周期清理。
// 【上游入口与下游输出】供 Bootstrap/P12WaveRouter/P12MarketAudit/PartyRuntimeService/PartyMiniGameService 1-2 行调用，委托 org.jfzr.expansion.l007 各组件。
// 【线程模型与不变量】installAll 返回幂等 AutoCloseable 句柄优雅停机无线程泄漏；0xC5DB/0x30A2/0xAB57 强制主城门禁；不双发强化石。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更签名或路由后同步更新 docs/expansion_wiring/L007_wiring.md 并运行 L007UnifiedWiringFacadeTest。
package org.jfzr.expansion.l007;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.GoldSender;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.PartyMiniGameService;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Single authoritative AutoCloseable wiring facade for all L007 betting and mini-game hooks. */
public final class L007UnifiedWiringFacade implements AutoCloseable {
  private static final Logger log = LoggerFactory.getLogger(L007UnifiedWiringFacade.class);

  public static final int OP_BETTING_ACTIVATED_LIST =
      L007BettingProtocolHandler.OP_C2S_ACTIVATED_LIST;
  public static final int OP_BETTING_REQUEST = L007BettingRiskGateway.OP_BETTING_REQUEST;
  public static final int OP_BETTING_REWARD = L007BettingRiskGateway.OP_BETTING_REWARD;
  public static final long DEFAULT_SCHEDULER_TICK_MS = 1000L;

  public record BettingAuditSummary(int checked, int violations, int legacyBypassCount) {
    public boolean passed() {
      return violations == 0;
    }
  }

  public enum MiniGameLifecycleEvent {
    MATCH_JOINED,
    MATCH_SETTLED,
    PLAYER_DISCONNECTED,
    PLAYER_KICKED,
    MATCH_TIMEOUT_CLOSED
  }

  public record MiniGameLifecycleOutcome(
      MiniGameLifecycleEvent event,
      long matchId,
      int characterId,
      boolean rewardEligible,
      L007EscapePenaltyLedger.EscapeResolution escapeResolution) {}

  private final L007BettingLifecycleEngine bettingEngine;
  private final boolean miniGameInstalled;
  private final AtomicBoolean closed = new AtomicBoolean(false);

  private L007UnifiedWiringFacade(
      L007BettingLifecycleEngine bettingEngine, boolean miniGameInstalled) {
    this.bettingEngine = bettingEngine;
    this.miniGameInstalled = miniGameInstalled;
  }

  /** Installs betting lifecycle engine and mini-game bootstrap; caller must close returned handle. */
  public static L007UnifiedWiringFacade installAll(GameContext gameContext, Database database) {
    return installAll(gameContext, database, DEFAULT_SCHEDULER_TICK_MS, null);
  }

  /** Installs L007 schedulers with custom tick interval and optional betting push sink. */
  public static L007UnifiedWiringFacade installAll(
      GameContext gameContext,
      Database database,
      long tickIntervalMs,
      BiConsumer<Integer, Packet> bettingPushSink) {
    Database effectiveDb = resolveDatabase(gameContext, database);
    if (effectiveDb == null) {
      throw new IllegalArgumentException("Database must not be null");
    }
    long safeTickMs = Math.max(50L, tickIntervalMs);
    P12WaveStateDao dao = buildDao(effectiveDb);
    BiConsumer<Integer, Packet> effectiveSink = resolveBettingPushSink(gameContext, bettingPushSink);
    L007BettingLifecycleEngine engine = new L007BettingLifecycleEngine(dao, effectiveSink);
    boolean miniGameReady = false;
    try {
      engine.start(safeTickMs);
      if (gameContext != null) {
        L007PartyMiniGameBootstrap.install(
            gameContext, dao, Math.max(250L, safeTickMs), System.currentTimeMillis());
        miniGameReady = true;
      }
      log.info(
          "[L007-facade] installed bettingEngine(tickMs={}) miniGameBootstrap={}",
          safeTickMs,
          miniGameReady);
      return new L007UnifiedWiringFacade(engine, miniGameReady);
    } catch (RuntimeException failure) {
      engine.close();
      if (miniGameReady) {
        L007PartyMiniGameBootstrap.shutdown();
      }
      throw failure;
    }
  }

  public L007BettingLifecycleEngine bettingEngine() {
    return bettingEngine;
  }

  public boolean isClosed() {
    return closed.get();
  }

  @Override
  public void close() {
    if (!closed.compareAndSet(false, true)) {
      return;
    }
    if (bettingEngine != null) {
      bettingEngine.close();
    }
    if (miniGameInstalled) {
      L007PartyMiniGameBootstrap.shutdown();
    }
    log.info("[L007-facade] shutdown complete");
  }

  /** Routes 0xC5DB, 0x30A2, and 0xAB57 after isSceneAllowed with internal town-only defense. */
  public static boolean tryHandleWave2Betting(
      GameContext context, Session clientSession, Packet packet) {
    if (context == null || clientSession == null || packet == null) {
      return false;
    }
    return dispatchWave2Betting(
        context,
        context.database(),
        clientSession,
        packet,
        reply -> context.sendPacket(clientSession, reply));
  }

  /** Database + replySink overload for isolated routing tests and non-GameContext callers. */
  public static boolean tryHandleWave2Betting(
      Database database, Session clientSession, Packet packet, Consumer<Packet> replySink) {
    return dispatchWave2Betting(null, database, clientSession, packet, replySink);
  }

  /** Runs strict L007 conservation patrol and legacy system:betting bypass scan inside a tx. */
  public static BettingAuditSummary runBettingAuditPatrol(Connection conn) throws SQLException {
    L007BettingAuditPatrol.AuditPatrolReport report = L007BettingAuditPatrol.runPatrol(conn);
    for (L007BettingAuditPatrol.LegacyBypassAlert alert : report.legacyBypassAlerts()) {
      log.error(
          "[market-audit] L007 legacy betting bypass: txId={} source={} sink={} amount={} op={} reason={}",
          alert.txId(),
          alert.sourceAccount(),
          alert.sinkAccount(),
          alert.amount(),
          alert.reasonOpcode(),
          alert.reason());
    }
    return new BettingAuditSummary(
        report.roundsChecked(), report.violations(), report.legacyBypassAlerts().size());
  }

  /** Resets anti-cheat shield state and triggers escape/party-sync departure outside party locks. */
  public static L007PartySyncLifecycleGuard.DepartureOutcome onPartyMemberRemoved(
      Database database, PartyRuntimeService partyService, long charId, boolean kicked) {
    int safeCharId = toSafeCharacterId(charId);
    if (safeCharId <= 0) {
      return noOpDeparture(0, kicked);
    }
    L007ActionAntiCheatShield.shared().resetCharacterState(safeCharId);
    if (database == null) {
      return noOpDeparture(safeCharId, kicked);
    }
    P12WaveStateDao dao = buildDao(database);
    return L007PartySyncLifecycleGuard.onPartyMemberLeft(dao, partyService, safeCharId, kicked);
  }

  /** Coordinates mini-game shield index cleanup and escape ledger without double-granting stones. */
  public static MiniGameLifecycleOutcome onMiniGameLifecycleEvent(
      Database database,
      MiniGameLifecycleEvent event,
      long matchId,
      long charId,
      long nowMillis) {
    int safeCharId = toSafeCharacterId(charId);
    long effectiveNow = nowMillis > 0L ? nowMillis : System.currentTimeMillis();
    if (event == null) {
      return new MiniGameLifecycleOutcome(
          null, matchId, safeCharId, false, L007EscapePenaltyLedger.EscapeResolution.none(safeCharId));
    }
    return switch (event) {
      case MATCH_JOINED -> handleMatchJoined(database, matchId, safeCharId, effectiveNow);
      case MATCH_SETTLED, MATCH_TIMEOUT_CLOSED ->
          handleMatchClosed(event, matchId, safeCharId);
      case PLAYER_DISCONNECTED ->
          handlePlayerRemovedFromMatch(
              database, event, matchId, safeCharId, L007EscapePenaltyLedger.REASON_DISCONNECT, false, effectiveNow);
      case PLAYER_KICKED ->
          handlePlayerRemovedFromMatch(
              database, event, matchId, safeCharId, L007EscapePenaltyLedger.REASON_PARTY_KICK, true, effectiveNow);
    };
  }

  /** Escape-ledger read-side check for reward eligibility (daily cap + 60s escape cooldown). */
  public static boolean canClaimMiniGameReward(Database database, long charId, long nowMillis) {
    int safeCharId = toSafeCharacterId(charId);
    if (database == null || safeCharId <= 0) {
      return false;
    }
    long effectiveNow = nowMillis > 0L ? nowMillis : System.currentTimeMillis();
    return L007EscapePenaltyLedger.canClaimReward(buildDao(database), safeCharId, effectiveNow);
  }

  /** In-transaction escape-ledger read-side check for {@code PartyMiniGameService.applyRewardCaps}. */
  public static boolean canClaimMiniGameRewardInTx(Connection conn, long charId, long nowMillis)
      throws SQLException {
    int safeCharId = toSafeCharacterId(charId);
    if (conn == null || safeCharId <= 0) {
      return false;
    }
    if (!TradeModels.tableExists(conn, "l007_pmg_escape_ledger")) {
      return true;
    }
    long effectiveNow = nowMillis > 0L ? nowMillis : System.currentTimeMillis();
    long accountId = L007EscapeLedgerStore.resolveAccountIdSafe(conn, safeCharId);
    long cooldownUntil = L007EscapeLedgerStore.queryLatestCooldownUntil(conn, safeCharId, accountId);
    if (cooldownUntil > effectiveNow) {
      return false;
    }
    String dayKey = L007EscapePenaltyLedger.businessDayKey(effectiveNow);
    LocalDate day = LocalDate.parse(dayKey);
    long dayStartMs = DailyGrants.dayStartEpochSecond(day) * 1000L;
    long dayEndMs = DailyGrants.nextDayStartEpochSecond(day) * 1000L;
    int rewarded =
        L007EscapeLedgerStore.countRewardedMatchesInDay(conn, safeCharId, accountId, dayStartMs, dayEndMs);
    int escaped = L007EscapeLedgerStore.countEscapesInDay(conn, safeCharId, accountId, dayKey);
    return rewarded + escaped < PartyMiniGameService.DAILY_REWARD_MATCH_LIMIT;
  }

  /** Pushes {@code 0x00A7} ({@code OnNoticeBettingRewardStatus}) on character login. */
  public static boolean pushBettingRewardStatusOnLogin(
      P12WaveStateDao stateDao, int characterId, Consumer<Packet> packetSink) {
    return L007BettingProtocolHandler.pushRewardStatusOnLogin(stateDao, characterId, packetSink);
  }

  public static boolean isWave2BettingOpcode(int opcode) {
    return opcode == OP_BETTING_ACTIVATED_LIST
        || opcode == OP_BETTING_REQUEST
        || opcode == OP_BETTING_REWARD;
  }

  private static boolean dispatchWave2Betting(
      GameContext context,
      Database database,
      Session clientSession,
      Packet packet,
      Consumer<Packet> replySink) {
    if (database == null || clientSession == null || packet == null) {
      return false;
    }
    int opcode = packet.opcode();
    if (!isWave2BettingOpcode(opcode) || clientSession.characterId() <= 0) {
      return false;
    }
    if (!clientSession.villageEntry()) {
      rejectWrongSceneBetting(opcode, clientSession, replySink);
      return true;
    }
    P12WaveStateDao dao = buildDao(database);
    if (opcode == OP_BETTING_ACTIVATED_LIST) {
      return L007BettingProtocolHandler.tryHandle(dao, clientSession, packet, replySink);
    }
    return dispatchRiskGatewayBetting(context, dao, opcode, clientSession, packet, replySink);
  }

  private static boolean dispatchRiskGatewayBetting(
      GameContext context,
      P12WaveStateDao dao,
      int opcode,
      Session clientSession,
      Packet packet,
      Consumer<Packet> replySink) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    int characterId = clientSession.characterId();
    boolean handled =
        opcode == OP_BETTING_REQUEST
            ? L007BettingRiskGateway.routeBettingRequest(dao, characterId, clientSession, packet, overrides)
            : L007BettingRiskGateway.routeBettingReward(dao, characterId, clientSession, packet, overrides);
    if (!handled) {
      return false;
    }
    if (context != null
        && Boolean.TRUE.equals(overrides.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY))) {
      GoldSender.sendVerbatim(context, clientSession);
    }
    sendEncodedReply(opcode, overrides, replySink);
    if (opcode == OP_BETTING_REWARD
        && Boolean.TRUE.equals(overrides.get("IsSucceeded"))
        && replySink != null) {
      L007BettingProtocolHandler.pushRewardStatusAfterClaim(dao, characterId, replySink);
    }
    return true;
  }

  private static void rejectWrongSceneBetting(
      int opcode, Session clientSession, Consumer<Packet> replySink) {
    log.warn(
        "[L007-facade] blocked wrong-scene betting op=0x{} inTown={} char={}",
        Integer.toHexString(opcode).toUpperCase(),
        clientSession.villageEntry(),
        clientSession.characterId());
    if (opcode == OP_BETTING_REQUEST) {
      sendEncodedReply(opcode, Map.of("Result", 1), replySink);
    } else if (opcode == OP_BETTING_REWARD) {
      sendEncodedReply(opcode, Map.of("IsSucceeded", false), replySink);
    }
  }

  private static void sendEncodedReply(
      int opcode, Map<String, Object> overrides, Consumer<Packet> replySink) {
    if (replySink == null) {
      return;
    }
    P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(opcode);
    if (schema != null && schema.emitsReply()) {
      replySink.accept(P12BinaryWireCodec.encodeReply(schema, overrides));
    }
  }

  private static MiniGameLifecycleOutcome handleMatchJoined(
      Database database, long matchId, int charId, long nowMillis) {
    if (charId > 0 && matchId > 0L) {
      L007ActionAntiCheatShield.shared().registerActiveMatch(charId, matchId);
    }
    boolean eligible = canClaimMiniGameReward(database, charId, nowMillis);
    return new MiniGameLifecycleOutcome(
        MiniGameLifecycleEvent.MATCH_JOINED,
        matchId,
        charId,
        eligible,
        L007EscapePenaltyLedger.EscapeResolution.none(charId));
  }

  private static MiniGameLifecycleOutcome handleMatchClosed(
      MiniGameLifecycleEvent event, long matchId, int charId) {
    if (matchId > 0L) {
      L007ActionAntiCheatShield.shared().clearMatchIndex(matchId);
      L007PartySyncLifecycleGuard.untrackMatch(matchId);
    }
    if (charId > 0) {
      L007ActionAntiCheatShield.shared().unregisterActiveMatch(charId);
    }
    return new MiniGameLifecycleOutcome(
        event, matchId, charId, true, L007EscapePenaltyLedger.EscapeResolution.none(charId));
  }

  private static MiniGameLifecycleOutcome handlePlayerRemovedFromMatch(
      Database database,
      MiniGameLifecycleEvent event,
      long matchId,
      int charId,
      String reason,
      boolean kicked,
      long nowMillis) {
    if (charId > 0) {
      L007ActionAntiCheatShield.shared().resetCharacterState(charId);
    }
    L007EscapePenaltyLedger.EscapeResolution resolution =
        L007EscapePenaltyLedger.EscapeResolution.none(charId);
    if (database != null && charId > 0) {
      resolution =
          L007EscapePenaltyLedger.handleMidMatchEscape(
              buildDao(database), null, matchId, charId, reason, kicked, nowMillis);
    }
    return new MiniGameLifecycleOutcome(event, matchId, charId, !resolution.escaped(), resolution);
  }

  private static Database resolveDatabase(GameContext gameContext, Database database) {
    if (database != null) {
      return database;
    }
    return gameContext == null ? null : gameContext.database();
  }

  private static P12WaveStateDao buildDao(Database database) {
    return new P12WaveStateDao(database, P12WaveRouter.batchEngineFor(database));
  }

  private static BiConsumer<Integer, Packet> resolveBettingPushSink(
      GameContext gameContext, BiConsumer<Integer, Packet> explicitSink) {
    if (explicitSink != null) {
      return explicitSink;
    }
    if (gameContext == null) {
      return (charId, pkt) -> {};
    }
    return (charId, pkt) -> pushToOnlineCharacter(gameContext, charId, pkt);
  }

  private static void pushToOnlineCharacter(GameContext gameContext, Integer charId, Packet pkt) {
    if (charId == null || charId <= 0 || pkt == null || gameContext.sessions() == null) {
      return;
    }
    for (Session session : gameContext.sessions().all()) {
      if (session != null && !session.isRevoked() && session.characterId() == charId) {
        gameContext.sendPacket(session, pkt);
      }
    }
  }

  private static int toSafeCharacterId(long charId) {
    if (charId <= 0L || charId > Integer.MAX_VALUE) {
      return 0;
    }
    return (int) charId;
  }

  private static L007PartySyncLifecycleGuard.DepartureOutcome noOpDeparture(
      int charId, boolean kicked) {
    return new L007PartySyncLifecycleGuard.DepartureOutcome(
        false, 0L, charId, kicked, L007EscapePenaltyLedger.EscapeResolution.none(charId));
  }
}
