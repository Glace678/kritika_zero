/* 【模块职责】独占扩展模块 L020，统一编排 0x0E58、0x5584、0x8F32 与 0xF95E 实时推送及短窗口合帧。
 * 【上游入口与下游输出】供副本结算与日常待办变更只读挂钩调用；复用 BattlePassRewardService.buildSyncBattlePassPush 经 L020DailyBattlePassDispatcher 与 L020FramePrivacyGuard 下发。
 * 【线程模型与不变量】所有数据库查询严格只读；合帧窗口内同一会话保证 0x8F32 -> 0x0E58 -> 0x5584 -> 0xF95E 严格有序。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动合帧策略或只读快照逻辑后运行 L020DailyBattlePassPushTest 与 build.py 验证。
 */

package org.jfzr.expansion.l020;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.BattlePassRewardService;
import org.jfzr.feature.DailyMissionService;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

/** L020 expansion orchestrator for real-time daily todo (0x0E58/0x5584/0x8F32) and battle pass (0xF95E) pushes. */
public final class L020DailyBattlePassPushModule implements AutoCloseable {
  public static final int OP_ACTIVE_DAILY_TODO_CHANGED = ActiveDailyTodoCodec.OPCODE;
  public static final int OP_DAILY_TODO_COMPLETE = 0x5584;
  public static final int OP_ACCEPTED_DAILY_TODO = 0x8F32;
  public static final int OP_SYNC_BATTLE_PASS = BattlePassRewardService.S2C_SYNC_BATTLE_PASS;

  private final L020DailyBattlePassDispatcher dispatcher;
  private final Clock clock;

  public L020DailyBattlePassPushModule(BiConsumer<Session, Packet> sender) {
    this(new L020DailyBattlePassDispatcher(sender), Clock.systemUTC());
  }

  public L020DailyBattlePassPushModule(
      long windowMillis, Clock clock, BiConsumer<Session, Packet> sender, boolean autoSchedule) {
    this(new L020DailyBattlePassDispatcher(windowMillis, clock, sender, autoSchedule), clock);
  }

  public L020DailyBattlePassPushModule(
      long windowMillis,
      Clock clock,
      BiConsumer<Session, Packet> sender,
      boolean autoSchedule,
      L020FramePrivacyGuard privacyGuard) {
    this(
        new L020DailyBattlePassDispatcher(windowMillis, clock, sender, autoSchedule, privacyGuard),
        clock);
  }

  public L020DailyBattlePassPushModule(L020DailyBattlePassDispatcher dispatcher, Clock clock) {
    this.dispatcher = Objects.requireNonNull(dispatcher, "dispatcher");
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  public L020DailyBattlePassDispatcher dispatcher() {
    return dispatcher;
  }

  public L020FramePrivacyGuard privacyGuard() {
    return dispatcher.privacyGuard();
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

  /** Queues newly accepted daily todos (0x8F32) into the per-session coalescing window. */
  public void onDailyAccepted(Session session, List<DailyMissionService.State> acceptedStates) {
    if (session == null || session.characterId() <= 0 || acceptedStates == null || acceptedStates.isEmpty()) {
      return;
    }
    dispatcher.enqueueAccepted(session, acceptedStates);
  }

  /**
   * Queues daily todo progress changes (0x0E58), completions (0x5584), and read-only battle-pass
   * sync (0xF95E) when points changed, preserving strict per-session delivery ordering.
   */
  public void onDailyProgressChanged(
      Session session,
      String playerId,
      List<DailyMissionService.State> changedStates,
      List<String> completedIds,
      Instant completedAt,
      P12WaveStateDao stateDao,
      boolean pointsChanged) {
    if (session == null || session.characterId() <= 0) {
      return;
    }
    long characterId = session.characterId();
    Supplier<Packet> bpSupplier =
        pointsChanged && stateDao != null
            ? () -> buildBattlePassSyncPacket(stateDao, characterId)
            : null;
    dispatcher.enqueueDailyChange(
        session,
        playerId,
        changedStates,
        completedIds,
        completedAt == null ? clock.instant() : completedAt,
        bpSupplier);
  }

  /**
   * Read-only hook entrypoint for post-stage-clear settlement (registered in L020_wiring.md).
   */
  public void onStageCleared(
      GameContext gameContext,
      Session session,
      String playerId,
      List<DailyMissionService.State> changedStates,
      List<String> completedIds,
      boolean pointsChanged) {
    if (gameContext == null || session == null || session.characterId() <= 0) {
      return;
    }
    P12WaveStateDao stateDao =
        pointsChanged ? new P12WaveStateDao(gameContext.database()) : null;
    onDailyProgressChanged(
        session, playerId, changedStates, completedIds, clock.instant(), stateDao, pointsChanged);
  }

  /**
   * Read-only hook entrypoint for post-daily-claim points refresh (registered in L020_wiring.md).
   */
  public void onDailyTodoClaimed(
      GameContext gameContext,
      Session session,
      String playerId,
      List<DailyMissionService.State> changedStates,
      List<String> completedIds,
      Instant completedAt) {
    if (gameContext == null || session == null || session.characterId() <= 0) {
      return;
    }
    P12WaveStateDao stateDao = new P12WaveStateDao(gameContext.database());
    onDailyProgressChanged(
        session, playerId, changedStates, completedIds, completedAt, stateDao, true);
  }

  public int flushSession(Session session) {
    return session == null ? 0 : dispatcher.flushSession(session.id());
  }

  public int flushDue() {
    return dispatcher.flushDue();
  }

  public int flushAll() {
    return dispatcher.flushAll();
  }

  public void clearSession(Session session) {
    if (session != null) {
      dispatcher.clearSession(session.id());
    }
  }

  @Override
  public void close() {
    dispatcher.close();
  }
}
