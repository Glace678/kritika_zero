/* 【模块职责】独占扩展模块 L020，统一编排 0x0E58、0x5584、0x8F32 与 0xF95E 实时推送、隐私门禁及 SQLite 读库解耦。
 * 【上游入口与下游输出】供副本结算与日常待办领奖只读挂钩调用；在业务线程或独立只读执行器构建 0xF95E 后经 L020DailyBattlePassCoalescer 下发。
 * 【线程模型与不变量】所有数据库查询严格只读且禁止在 flushDue 定时器线程执行；合帧与切角纪元校验均 fail-closed，单会话严格保序 0x8F32 -> 0x0E58 -> 0x5584 -> 0xF95E。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动合帧策略、隐私校验或只读快照逻辑后运行 L020DailyBattlePassPushTest 与 build.py 验证。
 */

package org.jfzr.expansion.l020;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l020.L020FramePrivacyGuard.SessionAudience;
import org.jfzr.feature.BattlePassRewardService;
import org.jfzr.feature.DailyMissionService;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * L020 expansion orchestrator for real-time daily todo (0x0E58/0x5584/0x8F32) and battle pass
 * (0xF95E) pushes with race-free coalescing, audience privacy gating, and off-timer SQLite reads.
 */
public final class L020DailyBattlePassPushModule implements AutoCloseable {
  public static final int OP_ACTIVE_DAILY_TODO_CHANGED = ActiveDailyTodoCodec.OPCODE;
  public static final int OP_DAILY_TODO_COMPLETE = 0x5584;
  public static final int OP_ACCEPTED_DAILY_TODO = 0x8F32;
  public static final int OP_SYNC_BATTLE_PASS = BattlePassRewardService.S2C_SYNC_BATTLE_PASS;

  private static final Logger LOG = LoggerFactory.getLogger(L020DailyBattlePassPushModule.class);

  private final L020DailyBattlePassCoalescer coalescer;
  private final Clock clock;
  private final Executor battlePassExecutor;
  private final BiFunction<P12WaveStateDao, Long, Packet> battlePassBuilder;

  public L020DailyBattlePassPushModule(BiConsumer<Session, Packet> sender) {
    this(
        L020DailyBattlePassCoalescer.DEFAULT_WINDOW_MILLIS,
        Clock.systemUTC(),
        sender,
        new L020FramePrivacyGuard(),
        false,
        null,
        L020DailyBattlePassPushModule::buildBattlePassSyncPacket);
  }

  public L020DailyBattlePassPushModule(
      long windowMillis, Clock clock, BiConsumer<Session, Packet> sender, boolean autoSchedule) {
    this(
        windowMillis,
        clock,
        sender,
        new L020FramePrivacyGuard(),
        autoSchedule,
        null,
        L020DailyBattlePassPushModule::buildBattlePassSyncPacket);
  }

  public L020DailyBattlePassPushModule(
      long windowMillis,
      Clock clock,
      BiConsumer<Session, Packet> sender,
      L020FramePrivacyGuard privacyGuard,
      boolean autoSchedule,
      Executor battlePassExecutor,
      BiFunction<P12WaveStateDao, Long, Packet> battlePassBuilder) {
    this(
        new L020DailyBattlePassCoalescer(windowMillis, clock, sender, privacyGuard, autoSchedule),
        clock,
        battlePassExecutor,
        battlePassBuilder);
  }

  public L020DailyBattlePassPushModule(
      L020DailyBattlePassCoalescer coalescer,
      Clock clock,
      Executor battlePassExecutor,
      BiFunction<P12WaveStateDao, Long, Packet> battlePassBuilder) {
    this.coalescer = Objects.requireNonNull(coalescer, "coalescer");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.battlePassExecutor = battlePassExecutor;
    this.battlePassBuilder =
        battlePassBuilder == null
            ? L020DailyBattlePassPushModule::buildBattlePassSyncPacket
            : battlePassBuilder;
  }

  public L020DailyBattlePassCoalescer dispatcher() {
    return coalescer;
  }

  public L020DailyBattlePassCoalescer coalescer() {
    return coalescer;
  }

  public L020FramePrivacyGuard privacyGuard() {
    return coalescer.privacyGuard();
  }

  public SessionAudience bindSession(Session session) {
    return coalescer.bindSession(session);
  }

  public SessionAudience onCharacterSwitch(Session session) {
    return coalescer.onCharacterSwitch(session);
  }

  public void onSessionUnbind(Session session) {
    if (session != null) {
      coalescer.onSessionUnbind(session.id());
    }
  }

  public void onSessionUnbind(String sessionId) {
    coalescer.onSessionUnbind(sessionId);
  }

  public static Packet encodeActiveDailyTodoChanged(
      String playerId, List<DailyMissionService.State> changedStates) {
    return ActiveDailyTodoCodec.encode(playerId, changedStates);
  }

  public static ActiveDailyTodoCodec.DecodedChange decodeActiveDailyTodoChanged(Packet packet) {
    return ActiveDailyTodoCodec.decode(packet);
  }

  /** Read-only delegation to {@link BattlePassRewardService#buildSyncBattlePassPush}. */
  public static Packet buildBattlePassSyncPacket(P12WaveStateDao stateDao, long characterId) {
    Objects.requireNonNull(stateDao, "stateDao");
    return BattlePassRewardService.buildSyncBattlePassPush(stateDao, characterId);
  }

  /**
   * Queues newly accepted daily todos (0x8F32) into the per-session coalescing window. Only use for
   * server-side auto-accept flows; {@code DailyMissionSync.tryHandle} already directly sends 0x8F32
   * for manual {@code 0xff4c} accepts.
   */
  public boolean onDailyAccepted(Session session, List<DailyMissionService.State> acceptedStates) {
    if (session == null || session.characterId() <= 0 || acceptedStates == null || acceptedStates.isEmpty()) {
      return false;
    }
    return coalescer.enqueueAccepted(session, acceptedStates);
  }

  /**
   * Queues daily todo progress changes (0x0E58), completions (0x5584), and a pre-built battle-pass
   * sync packet (0xF95E) without performing any SQLite I/O inside the flush thread.
   */
  public boolean onDailyProgressChanged(
      Session session,
      String playerId,
      List<DailyMissionService.State> changedStates,
      List<String> completedIds,
      Instant completedAt,
      Packet prebuiltBattlePassPacket) {
    if (session == null || session.characterId() <= 0) {
      return false;
    }
    Instant effectiveTime = completedAt == null ? clock.instant() : completedAt;
    return coalescer.enqueueDailyChange(
        session, playerId, changedStates, completedIds, effectiveTime, prebuiltBattlePassPacket);
  }

  /**
   * Queues daily todo progress changes (0x0E58), completions (0x5584), and read-only battle-pass
   * sync (0xF95E) when points changed. Builds 0xF95E either on the caller's worker thread or on the
   * injected read-only {@link Executor}, never on the flush timer thread.
   */
  public boolean onDailyProgressChanged(
      Session session,
      String playerId,
      List<DailyMissionService.State> changedStates,
      List<String> completedIds,
      Instant completedAt,
      P12WaveStateDao stateDao,
      boolean pointsChanged) {
    if (session == null || session.characterId() <= 0) {
      return false;
    }
    SessionAudience audience = coalescer.captureActiveAudience(session);
    if (audience == null) {
      return false;
    }
    Instant effectiveTime = completedAt == null ? clock.instant() : completedAt;
    if (!pointsChanged || stateDao == null) {
      return coalescer.enqueueDailyChange(
          session, audience, playerId, changedStates, completedIds, effectiveTime, null, 0L);
    }
    if (battlePassExecutor != null) {
      coalescer.enqueueDailyChange(
          session, audience, playerId, changedStates, completedIds, effectiveTime, null, 0L);
      dispatchAsyncBattlePassRead(session, audience, stateDao);
      return true;
    }
    Packet prebuilt = battlePassBuilder.apply(stateDao, (long) audience.characterOid());
    return coalescer.enqueueDailyChange(
        session,
        audience,
        playerId,
        changedStates,
        completedIds,
        effectiveTime,
        prebuilt,
        coalescer.nextBattlePassSeq());
  }

  /**
   * Read-only hook entrypoint for post-stage-settlement commits (wired after {@code
   * StageSettlementSync.open} / {@code StageClearRewards.publishClearUpdates}).
   */
  public boolean onStageSettlementCommitted(
      GameContext gameContext, Session session, String playerId, boolean refreshBattlePass) {
    return onStageSettlementCommitted(
        gameContext, session, playerId, List.of(), List.of(), refreshBattlePass);
  }

  public boolean onStageSettlementCommitted(
      GameContext gameContext,
      Session session,
      String playerId,
      List<DailyMissionService.State> changedStates,
      List<String> completedIds,
      boolean pointsChanged) {
    if (gameContext == null || session == null || session.characterId() <= 0) {
      return false;
    }
    P12WaveStateDao stateDao =
        pointsChanged ? new P12WaveStateDao(gameContext.database()) : null;
    return onDailyProgressChanged(
        session, playerId, changedStates, completedIds, clock.instant(), stateDao, pointsChanged);
  }

  /** Compatibility alias delegating to {@link #onStageSettlementCommitted}. */
  public boolean onStageCleared(
      GameContext gameContext,
      Session session,
      String playerId,
      List<DailyMissionService.State> changedStates,
      List<String> completedIds,
      boolean pointsChanged) {
    return onStageSettlementCommitted(
        gameContext, session, playerId, changedStates, completedIds, pointsChanged);
  }

  /**
   * Read-only hook entrypoint for post-daily-claim battle-pass refresh. Never emits 0x5584 because
   * {@code DailyMissionSync.claimDailyMissions:L113} already sends 0x5584 directly.
   */
  public boolean onDailyTodoClaimed(GameContext gameContext, Session session) {
    return onDailyTodoClaimed(gameContext, session, "", List.of(), List.of(), clock.instant());
  }

  /**
   * Read-only hook entrypoint for post-daily-claim points refresh (registered in L020_wiring.md).
   * Always suppresses {@code completedIds} so 0x5584 is never duplicated after {@code
   * DailyMissionSync.claimDailyMissions:L113}.
   */
  public boolean onDailyTodoClaimed(
      GameContext gameContext,
      Session session,
      String playerId,
      List<DailyMissionService.State> changedStates,
      List<String> completedIds,
      Instant completedAt) {
    if (gameContext == null) {
      return false;
    }
    return onDailyTodoClaimed(
        new P12WaveStateDao(gameContext.database()),
        session,
        playerId,
        changedStates,
        completedIds,
        completedAt);
  }

  public boolean onDailyTodoClaimed(
      P12WaveStateDao stateDao,
      Session session,
      String playerId,
      List<DailyMissionService.State> changedStates,
      List<String> completedIds,
      Instant completedAt) {
    if (stateDao == null || session == null || session.characterId() <= 0) {
      return false;
    }
    return onDailyProgressChanged(
        session, playerId, changedStates, List.of(), completedAt, stateDao, true);
  }

  public int flushSession(Session session) {
    return session == null ? 0 : coalescer.flushSession(session.id());
  }

  public int flushDue() {
    return coalescer.flushDue();
  }

  public int flushAll() {
    return coalescer.flushAll();
  }

  public void clearSession(Session session) {
    if (session != null) {
      coalescer.clearSession(session.id());
    }
  }

  @Override
  public void close() {
    coalescer.close();
  }

  private void dispatchAsyncBattlePassRead(
      Session session, SessionAudience audience, P12WaveStateDao stateDao) {
    long seq = coalescer.nextBattlePassSeq();
    battlePassExecutor.execute(
        () -> {
          try {
            Packet packet = battlePassBuilder.apply(stateDao, (long) audience.characterOid());
            coalescer.enqueueBattlePassPacket(session, audience, packet, seq);
          } catch (RuntimeException ex) {
            LOG.warn(
                "L020 async battle-pass read failed session={} characterId={}",
                audience.sessionId(),
                audience.characterOid(),
                ex);
          }
        });
  }
}
