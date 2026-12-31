// 【模块职责】协调团本与非团本复活前置冷却校验、两阶段配额预占回滚、令牌授权、血量同步与自动团灭闭环。
// 【上游入口与下游输出】CombatActionRouter 委派 OP_COMBAT_REVIVE 至 handle；下游调用 L008RaidReviveStore、ReviveDao 与 P12CombatReports。
// 【线程模型与不变量】配额与个人资源严格两阶段守恒，失败自动回滚；冷却由服务端权威时钟裁定，绝不信任客户端 instant 置位。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改状态机或回包链路后运行 L008ReviveQuotaTest 与基线复活回归。

package org.jfzr.expansion.l008;

import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntConsumer;
import java.util.function.IntUnaryOperator;
import java.util.function.LongSupplier;
import org.jfzr.data.Database;
import org.jfzr.data.dao.ConsumableUseDao$Resources;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.ReviveDao;
import org.jfzr.feature.GoldSender;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.ConsumableResourceSync;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.ReviveCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.session.Session;
import org.jfzr.world.stage.StageGraph;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Two-phase raid revive coordinator enforcing server-authoritative cooldowns, SQLite atomic
 * raid/phase quotas, personal resource conservation, rebirth authorization, and auto-wipe.
 */
public final class L008RaidReviveCoordinator {
  private static final Logger log = LoggerFactory.getLogger(L008RaidReviveCoordinator.class);
  private static final int SYSTEM_NOTICE_OPCODE = 3695;
  private static final int COMMIT_MAX_ATTEMPTS = 3;
  private static final ConcurrentHashMap<Database, L008RaidReviveCoordinator> DEFAULT_INSTANCES =
      new ConcurrentHashMap<>();

  public enum Status {
    SUCCESS,
    QUOTA_EXHAUSTED,
    PHASE_QUOTA_EXHAUSTED,
    COOLDOWN_ACTIVE,
    NO_PERSONAL_RESOURCE,
    RAID_WIPED,
    DUPLICATE_CLAIM,
    INVALID_REQUEST
  }

  public record ReviveDecision(
      Status status,
      ReviveDao.Receipt receipt,
      long blockExpirationMs,
      byte[] responsePayload,
      boolean wipeTriggered,
      String message) {
    public boolean succeeded() {
      return status == Status.SUCCESS;
    }
  }

  private static final class CooldownState {
    volatile long lastDeathMs;
    volatile long cooldownUntilMs;
  }

  private final Database database;
  private final P12WaveStateDao waveDao;
  private final L008RaidReviveStore store;
  private final L008RaidRevivePolicy policy;
  private final LongSupplier clockMs;
  private final ConcurrentHashMap<Integer, CooldownState> cooldowns = new ConcurrentHashMap<>();
  private volatile PartyDungeonSync partyDungeonSync;
  private volatile IntUnaryOperator partySerialResolver;
  private volatile IntConsumer wipeNotifier;

  public L008RaidReviveCoordinator(Database db, P12WaveStateDao dao) {
    this(db, dao, L008RaidRevivePolicy.defaults(), System::currentTimeMillis);
  }

  public L008RaidReviveCoordinator(
      Database db, P12WaveStateDao dao, L008RaidRevivePolicy inputPolicy, LongSupplier clock) {
    if (db == null || dao == null || inputPolicy == null || clock == null) {
      throw new IllegalArgumentException("Coordinator dependencies must not be null");
    }
    this.database = db;
    this.waveDao = dao;
    this.store = new L008RaidReviveStore(dao);
    this.policy = inputPolicy;
    this.clockMs = clock;
  }

  public L008RaidReviveStore store() {
    return store;
  }

  public L008RaidRevivePolicy policy() {
    return policy;
  }

  public void bindPartyDungeonSync(PartyDungeonSync sync) {
    this.partyDungeonSync = sync;
  }

  public void bindPartyRuntimeService(PartyRuntimeService service) {
    if (service == null) {
      this.partyDungeonSync = null;
      this.partySerialResolver = null;
      return;
    }
    this.partyDungeonSync = service.dungeonSync();
    this.partySerialResolver =
        charId -> {
          var info = service.getMyPartyInfo(charId);
          return info == null ? 0 : info.partySerial();
        };
  }

  public void bindPartySerialResolver(IntUnaryOperator resolver) {
    this.partySerialResolver = resolver;
  }

  public void setWipeNotifier(IntConsumer notifier) {
    this.wipeNotifier = notifier;
  }

  /** Static router entry point compatible with {@code CombatActionRouter.register}. */
  public static void handle(GameContext ctx, Session clientSession, byte[] bytes) {
    if (ctx == null || clientSession == null || ctx.database() == null) {
      return;
    }
    L008RaidReviveCoordinator coordinator = forDatabase(ctx.database());
    int partySerial = coordinator.resolvePartySerial(clientSession.characterId());
    coordinator.handlePacket(ctx, clientSession, bytes, partySerial);
  }

  public static L008RaidReviveCoordinator forDatabase(Database db) {
    return DEFAULT_INSTANCES.computeIfAbsent(
        db,
        key -> new L008RaidReviveCoordinator(
            key, new P12WaveStateDao(key, P12WaveRouter.batchEngineFor(key))));
  }

  public L008RaidReviveStore.QuotaSnapshot initializeRaidPhase(
      int raidSerial, int phaseNumber, int raidLimit, int phaseLimit) {
    return store.initQuota(raidSerial, phaseNumber, raidLimit, phaseLimit, clockMs.getAsLong());
  }

  /**
   * Records death timestamp for server-authoritative revive cooldowns. Shares {@code deathOrdinal}
   * semantics with {@link L008P12ReportGuard}, which authoritatively increments {@code deathOrdinal}
   * on {@code OP_LOCAL_DEAD} to prevent double-incrementing rebirth token ordinals.
   */
  public void recordPlayerDeath(int characterId) {
    if (characterId <= 0) {
      return;
    }
    CooldownState state = cooldowns.computeIfAbsent(characterId, ignored -> new CooldownState());
    state.lastDeathMs = clockMs.getAsLong();
  }

  /**
   * Records a player death inside a raid and evaluates auto-wipe conditions (quota exhausted with
   * zero alive members, or stage deaths reaching {@code StageGraph.fatalPlayerDeaths}).
   * Note: {@code deathOrdinal} is authoritatively advanced by {@link L008P12ReportGuard} on
   * {@code OP_LOCAL_DEAD}; this hook intentionally does not increment it again.
   */
  public boolean onPlayerDeath(
      int raidSerial,
      int phaseNumber,
      int characterId,
      int aliveMemberCount,
      long totalStageDeaths,
      int fatalPlayerDeaths) {
    recordPlayerDeath(characterId);
    if (raidSerial <= 0) {
      return false;
    }
    return evaluateWipeCondition(
        raidSerial, phaseNumber, aliveMemberCount, totalStageDeaths, fatalPlayerDeaths);
  }

  public boolean evaluateWipeCondition(
      int raidSerial,
      int phaseNumber,
      int aliveMemberCount,
      long totalStageDeaths,
      int fatalPlayerDeaths) {
    if (raidSerial <= 0) {
      return false;
    }
    L008RaidReviveStore.QuotaSnapshot snap = store.readQuotaSnapshot(raidSerial, phaseNumber);
    boolean fatalReached = fatalPlayerDeaths > 0 && totalStageDeaths >= fatalPlayerDeaths;
    boolean quotaDepletedAndDead =
        snap != null && snap.raidUsed() >= snap.raidLimit() && aliveMemberCount <= 0;
    if (!fatalReached && !quotaDepletedAndDead) {
      return false;
    }
    return triggerWipe(raidSerial);
  }

  /** Handles live {@code OP_COMBAT_REVIVE (0xBF61)} packets with full session and wire sync. */
  public ReviveDecision handlePacket(
      GameContext ctx, Session clientSession, byte[] bytes, int partySerial) {
    ReviveCodec.Request request = ReviveCodec.read(bytes);
    if (!isEligibleSession(clientSession, request)) {
      return rejected(Status.INVALID_REQUEST, "无效的复活请求。");
    }
    var role = ctx.characters().findById(clientSession.characterId());
    if (role == null || !role.name().equals(request.target()) || request.worldBoss()) {
      return rejected(Status.INVALID_REQUEST, "复活目标不匹配。");
    }
    ConsumableUseDao$Resources resources = ConsumableResourceSync.current(ctx, clientSession);
    if (!hasValidResources(resources)) {
      return rejected(Status.INVALID_REQUEST, "角色资源状态异常。");
    }
    L008RaidReviveStore.ActiveRaidInfo activeRaid =
        store.findActiveRaidReadOnly(clientSession.characterId());
    int raidSerial = activeRaid == null ? 0 : activeRaid.raidSerial();
    int phaseNumber = activeRaid == null ? 0 : activeRaid.currentPhase();
    if (raidSerial > 0 && store.readQuotaSnapshot(raidSerial, phaseNumber) == null) {
      initializeRaidPhase(
          raidSerial, phaseNumber, policy.defaultRaidLimit(), policy.defaultPhaseLimit());
    }
    int effectivePartySerial =
        partySerial > 0 ? partySerial : resolvePartySerial(clientSession.characterId());
    long deathCount = clientSession.stageRoom().metrics().deathCount();
    int fatalPlayerDeaths = readFatalPlayerDeaths(ctx, clientSession);
    if (raidSerial > 0 && fatalPlayerDeaths > 0 && deathCount >= fatalPlayerDeaths) {
      evaluateWipeCondition(raidSerial, phaseNumber, 0, deathCount, fatalPlayerDeaths);
      ReviveDecision wiped =
          rejected(Status.RAID_WIPED, "团本已达致死阵亡上限，触发团灭，无法继续复活。");
      publishPacketOutcome(ctx, clientSession, resources, effectivePartySerial, wiped);
      return wiped;
    }
    ReviveDecision decision =
        tryClaimRevive(
            raidSerial,
            phaseNumber,
            clientSession.characterId(),
            role.name(),
            clientSession.dungeonRunId(),
            deathCount,
            request.instant(),
            clientSession);
    publishPacketOutcome(ctx, clientSession, resources, effectivePartySerial, decision);
    return decision;
  }

  /**
   * Core two-phase atomic revive claim: cooldown check -> raid quota reserve (if in raid) ->
   * {@link ReviveDao#claim} -> commit or compensate rollback -> encode {@code 0x4B14} and authorize
   * rebirth token.
   */
  public ReviveDecision tryClaimRevive(
      int raidSerial,
      int phaseNumber,
      int characterId,
      String targetName,
      String runId,
      long deathOrdinal,
      boolean instant,
      Session clientSession) {
    if (characterId <= 0 || targetName == null || targetName.isBlank()
        || runId == null || runId.isBlank() || deathOrdinal < 1L) {
      return rejected(Status.INVALID_REQUEST, "复活参数无效。");
    }
    if (raidSerial > 0 && store.isRaidWiped(raidSerial)) {
      return rejected(Status.RAID_WIPED, "团本已触发团灭，无法继续复活。");
    }
    long nowMs = clockMs.getAsLong();
    if (isCooldownActive(raidSerial, characterId, instant, nowMs)) {
      return rejected(Status.COOLDOWN_ACTIVE, "复活冷却尚未结束。");
    }
    if (raidSerial > 0) {
      L008RaidReviveStore.ReserveOutcome reserve =
          store.reserveQuota(
              raidSerial,
              phaseNumber,
              characterId,
              runId,
              deathOrdinal,
              nowMs,
              L008RaidReviveStore.DEFAULT_RESERVATION_TTL_MS,
              policy.reviveCooldownMs());
      if (reserve != L008RaidReviveStore.ReserveOutcome.RESERVED) {
        return mapReserveFailure(reserve);
      }
    }
    return completePersonalClaim(
        raidSerial, phaseNumber, characterId, targetName, runId, deathOrdinal, nowMs, clientSession);
  }

  private ReviveDecision completePersonalClaim(
      int raidSerial,
      int phaseNumber,
      int characterId,
      String targetName,
      String runId,
      long deathOrdinal,
      long nowMs,
      Session clientSession) {
    ReviveDao.Receipt receipt;
    try {
      receipt = new ReviveDao(database).claim(characterId, runId, deathOrdinal);
    } catch (RuntimeException failure) {
      rollbackIfRaid(raidSerial, phaseNumber, characterId, runId, deathOrdinal, nowMs);
      throw failure;
    }
    if (!receipt.allowed()) {
      rollbackIfRaid(raidSerial, phaseNumber, characterId, runId, deathOrdinal, nowMs);
      return rejected(Status.NO_PERSONAL_RESOURCE, "当前没有可用的复活次数或复活石。");
    }
    long cooldownWindowMs = raidSerial > 0 ? policy.reviveCooldownMs() : policy.nonRaidCooldownMs();
    long blockExpirationMs = nowMs + cooldownWindowMs;
    if (raidSerial > 0) {
      commitReservationWithRetry(raidSerial, characterId, runId, deathOrdinal, blockExpirationMs);
    }
    updateCooldownAfterRevive(characterId, blockExpirationMs);
    if (clientSession != null) {
      L008RebirthTokenRegistry.issueToken(clientSession);
      P12CombatReports.authorizeRebirth(clientSession);
    }
    long remaining = (long) receipt.freeLeft() + receipt.daily() + receipt.owned();
    int clampedRemaining = (int) Math.min(Integer.MAX_VALUE, Math.max(0L, remaining));
    byte[] payload = L008ReviveCodecExt.successWithBlockExpiration(
        targetName, targetName, clampedRemaining, blockExpirationMs);
    return new ReviveDecision(Status.SUCCESS, receipt, blockExpirationMs, payload, false, "");
  }

  private void publishPacketOutcome(
      GameContext ctx,
      Session clientSession,
      ConsumableUseDao$Resources resources,
      int partySerial,
      ReviveDecision decision) {
    if (!decision.succeeded()) {
      ctx.sendPacket(
          clientSession, new Packet(SYSTEM_NOTICE_OPCODE, RoleListBuilder.wstr(decision.message())));
      return;
    }
    ctx.sendRaw(clientSession, new Packet(ReviveCodec.RESULT, decision.responsePayload()));
    ConsumableResourceSync.publish(
        ctx,
        clientSession,
        new ConsumableUseDao$Resources(
            resources.maxHp(), resources.maxMp(), resources.maxHp(), resources.maxMp()));
    GoldSender.sendField(ctx, clientSession, 6, decision.receipt().daily());
    GoldSender.sendField(ctx, clientSession, 7, decision.receipt().owned());
    syncPartyVitalsIfBound(partySerial, clientSession.characterId(), resources);
  }

  private void syncPartyVitalsIfBound(
      int partySerial, int characterId, ConsumableUseDao$Resources resources) {
    PartyDungeonSync sync = this.partyDungeonSync;
    if (sync == null || partySerial <= 0 || characterId <= 0 || resources == null) {
      return;
    }
    long maxHp = Math.max(1L, Math.round(resources.maxHp()));
    int maxMp = (int) Math.max(0L, Math.min(Integer.MAX_VALUE, Math.round(resources.maxMp())));
    sync.syncMemberVitals(partySerial, characterId, maxHp, maxHp, maxMp, maxMp);
  }

  private boolean isCooldownActive(int raidSerial, int characterId, boolean instant, long nowMs) {
    CooldownState state = cooldowns.get(characterId);
    if (state != null) {
      long lastDeath = state.lastDeathMs;
      if (lastDeath > 0L && nowMs - lastDeath < policy.minReviveDelayMs(instant)) {
        return true;
      }
      if (nowMs < state.cooldownUntilMs) {
        return true;
      }
    }
    if (raidSerial > 0) {
      long persistedUntil = store.latestCooldownUntilMs(raidSerial, characterId);
      if (nowMs < persistedUntil) {
        return true;
      }
    }
    return false;
  }

  private void updateCooldownAfterRevive(int characterId, long blockExpirationMs) {
    CooldownState state = cooldowns.computeIfAbsent(characterId, ignored -> new CooldownState());
    state.cooldownUntilMs = Math.max(state.cooldownUntilMs, blockExpirationMs);
    state.lastDeathMs = 0L;
  }

  private void commitReservationWithRetry(
      int raidSerial, int characterId, String runId, long deathOrdinal, long blockExpirationMs) {
    RuntimeException lastFailure = null;
    for (int attempt = 1; attempt <= COMMIT_MAX_ATTEMPTS; attempt++) {
      try {
        store.commitReservation(raidSerial, characterId, runId, deathOrdinal, blockExpirationMs);
        return;
      } catch (RuntimeException ex) {
        lastFailure = ex;
        log.warn(
            "[l008] commitReservation attempt {}/{} failed raid={} char={} run={} ordinal={}: {}",
            attempt,
            COMMIT_MAX_ATTEMPTS,
            raidSerial,
            characterId,
            runId,
            deathOrdinal,
            ex.getMessage());
      }
    }
    log.error(
        "[l008] commitReservation exhausted retries after ReviveDao.claim succeeded; "
            + "keeping RESERVED for solo_revive_history reconciliation raid={} char={} run={} ordinal={}",
        raidSerial,
        characterId,
        runId,
        deathOrdinal,
        lastFailure);
  }

  private void rollbackIfRaid(
      int raidSerial,
      int phaseNumber,
      int characterId,
      String runId,
      long deathOrdinal,
      long nowMs) {
    if (raidSerial <= 0) {
      return;
    }
    try {
      store.rollbackReservation(raidSerial, phaseNumber, characterId, runId, deathOrdinal, nowMs);
    } catch (RuntimeException ex) {
      log.warn(
          "[l008] rollbackReservation failed raid={} phase={} char={} run={} ordinal={}: {}",
          raidSerial,
          phaseNumber,
          characterId,
          runId,
          deathOrdinal,
          ex.getMessage());
    }
  }

  private int resolvePartySerial(int characterId) {
    IntUnaryOperator resolver = this.partySerialResolver;
    if (resolver == null || characterId <= 0) {
      return 0;
    }
    return Math.max(0, resolver.applyAsInt(characterId));
  }

  private boolean triggerWipe(int raidSerial) {
    boolean transitioned = store.markWipeTriggered(raidSerial, clockMs.getAsLong());
    if (!transitioned) {
      return false;
    }
    RaidInstanceService.failRaid(waveDao, raidSerial);
    IntConsumer notifier = this.wipeNotifier;
    if (notifier != null) {
      notifier.accept(raidSerial);
    }
    return true;
  }

  private static int readFatalPlayerDeaths(GameContext ctx, Session session) {
    if (ctx == null || ctx.stageInfos() == null || ctx.stageInfos().catalog() == null) {
      return 0;
    }
    String stageId = session.currentStage();
    if (stageId == null || stageId.isBlank()) {
      return 0;
    }
    StageGraph graph = ctx.stageInfos().catalog().stage(stageId);
    return graph == null ? 0 : graph.fatalPlayerDeaths();
  }

  private static ReviveDecision mapReserveFailure(L008RaidReviveStore.ReserveOutcome outcome) {
    return switch (outcome) {
      case RAID_WIPED -> rejected(Status.RAID_WIPED, "团本已触发团灭，无法继续复活。");
      case QUOTA_EXHAUSTED -> rejected(Status.QUOTA_EXHAUSTED, "全团复活配额已耗尽。");
      case PHASE_QUOTA_EXHAUSTED -> rejected(Status.PHASE_QUOTA_EXHAUSTED, "当前阶段复活配额已耗尽。");
      case DUPLICATE_CLAIM -> rejected(Status.DUPLICATE_CLAIM, "本次死亡已完成复活结算。");
      default -> rejected(Status.INVALID_REQUEST, "团本复活配额尚未初始化。");
    };
  }

  private static ReviveDecision rejected(Status status, String message) {
    return new ReviveDecision(status, null, 0L, null, status == Status.RAID_WIPED, message);
  }

  private static boolean isEligibleSession(Session session, ReviveCodec.Request request) {
    return request != null
        && session != null
        && session.characterId() > 0
        && !session.villageEntry()
        && session.dungeonRunId() != null
        && session.playerSerial() != 0
        && session.combatPlayerHp() == 0.0
        && session.stageRoom() != null
        && session.stageRoom().combat() != null
        && session.stageRoom().metrics() != null
        && !session.stageRoom().combat().settlementDone()
        && !P12CombatReports.stateOf(session).stageFailed;
  }

  private static boolean hasValidResources(ConsumableUseDao$Resources resources) {
    return resources != null
        && Double.isFinite(resources.maxHp())
        && resources.maxHp() > 0.0
        && Double.isFinite(resources.maxMp())
        && resources.maxMp() >= 0.0;
  }
}
