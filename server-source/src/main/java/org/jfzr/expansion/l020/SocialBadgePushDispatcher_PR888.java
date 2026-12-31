/* 【模块职责】兼容封装每日待办与战令短窗口合帧调度器，底层完全委派至无竞态 L020DailyBattlePassCoalescer。
 * 【上游入口与下游输出】保留历史类名与方法签名供向后兼容；入队前预构建战令帧并经 L020FramePrivacyGuard 校验后投递。
 * 【线程模型与不变量】所有状态合并、摘除与清理均由 L020DailyBattlePassCoalescer 在 batches.compute 临界区内原子完成，零孤儿批次丢帧且默认不启隐藏守护线程。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新代码请直接使用 L020DailyBattlePassCoalescer；修改后运行 L020DailyBattlePassPushTest 验证。
 */

package org.jfzr.expansion.l020;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import org.jfzr.expansion.l020.L020FramePrivacyGuard.SessionAudience;
import org.jfzr.feature.DailyMissionService;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

/**
 * Backward-compatible facade over {@link L020DailyBattlePassCoalescer} eliminating the former
 * {@code batchFor}/{@code batches.remove} lost-frame race and timer-thread SQLite blocking.
 */
public final class SocialBadgePushDispatcher_PR888 implements AutoCloseable {
  public static final long DEFAULT_WINDOW_MILLIS = L020DailyBattlePassCoalescer.DEFAULT_WINDOW_MILLIS;

  private final L020DailyBattlePassCoalescer delegate;

  public SocialBadgePushDispatcher_PR888(BiConsumer<Session, Packet> sender) {
    this(DEFAULT_WINDOW_MILLIS, Clock.systemUTC(), sender, false);
  }

  public SocialBadgePushDispatcher_PR888(
      long windowMillis, Clock clock, BiConsumer<Session, Packet> sender, boolean autoSchedule) {
    this.delegate = new L020DailyBattlePassCoalescer(windowMillis, clock, sender, autoSchedule);
  }

  public long windowMillis() {
    return delegate.windowMillis();
  }

  public int pendingSessionCount() {
    return delegate.pendingSessionCount();
  }

  public L020FramePrivacyGuard privacyGuard() {
    return delegate.privacyGuard();
  }

  public SessionAudience bindSession(Session session) {
    return delegate.bindSession(session);
  }

  public SessionAudience onCharacterSwitch(Session session) {
    return delegate.onCharacterSwitch(session);
  }

  public void onSessionUnbind(String sessionId) {
    delegate.onSessionUnbind(sessionId);
  }

  public void enqueueAccepted(Session session, List<DailyMissionService.State> acceptedStates) {
    delegate.enqueueAccepted(session, acceptedStates);
  }

  public void enqueueDailyChange(
      Session session,
      String playerId,
      List<DailyMissionService.State> changedStates,
      List<String> completedIds,
      Instant completedAt,
      Supplier<Packet> battlePassSupplier) {
    Packet prebuilt = battlePassSupplier == null ? null : battlePassSupplier.get();
    delegate.enqueueDailyChange(
        session, playerId, changedStates, completedIds, completedAt, prebuilt);
  }

  public int flushSession(String sessionId) {
    return delegate.flushSession(sessionId);
  }

  public int flushDue() {
    return delegate.flushDue();
  }

  public int flushAll() {
    return delegate.flushAll();
  }

  public void clearSession(String sessionId) {
    delegate.clearSession(sessionId);
  }

  @Override
  public void close() {
    delegate.close();
  }
}
