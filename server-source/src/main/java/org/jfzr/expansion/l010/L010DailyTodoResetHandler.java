// 【模块职责】保留 L010 每日任务重置协议常量、业务日口径与 0x8671/0x0069 辅助封包契约。
// 【上游入口与下游输出】供 L010ExpansionRouter 与测试复用常量与辅助回包；废弃的 handle 统一转发至 L010DailyTodoResetService。
// 【线程模型与不变量】纯无状态常量与辅助方法；彻底消除直接调用存量 DailyMissionService.resetDaily 的无扣费路径。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更常量或回包格式后运行 build.py、L010DailyTodoResetTest 与 L010DailyTodoWorkflowTest。

package org.jfzr.expansion.l010;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.DailyMissionService;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

/**
 * Protocol constants and {@code 0x8671}/{@code 0x0069} reply helpers for L010 daily-todo reset.
 *
 * <p>All reset execution is unified under {@link L010DailyTodoResetService} via {@link
 * L010ExpansionRouter}.
 */
public final class L010DailyTodoResetHandler {
  /** S2C {@code Apple::Protocol::FromServer::DailyTodoSystem::ResetDailyTodoResult}. */
  public static final int OP_RESET_DAILY_TODO_RESULT =
      L010DailyTodoWireCodec.OPCODE_RESET_DAILY_TODO_RESULT;

  /** S2C {@code Apple::Protocol::FromServer::DailyTodoSystem::UpdateDailyTodoAchievement}. */
  public static final int OP_UPDATE_DAILY_TODO_ACHIEVEMENT =
      L010DailyTodoWireCodec.OPCODE_UPDATE_ACHIEVEMENT;

  public static final int RESULT_OK = 0;
  public static final int RESULT_REJECTED = 1;

  private L010DailyTodoResetHandler() {}

  /** Read-only reuse of {@link DailyGrants#businessDay(Instant)} (06:00 CST boundary). */
  public static LocalDate businessDay(Instant instant) {
    return DailyGrants.businessDay(Objects.requireNonNull(instant, "instant"));
  }

  /**
   * @deprecated Route {@code 0x4719} through {@link L010ExpansionRouter#tryHandle} instead.
   *     Forwards to {@link L010DailyTodoResetService} with paid reset and {@code 0x0E58} push.
   */
  @Deprecated
  public static void handle(GameContext context, Session session) {
    handle(context, session, Clock.systemUTC());
  }

  /**
   * @deprecated Route {@code 0x4719} through {@link L010ExpansionRouter#tryHandle} instead.
   *     Forwards to {@link L010DailyTodoResetService} with paid reset and {@code 0x0E58} push.
   */
  @Deprecated
  public static void handle(GameContext context, Session session, Clock clock) {
    L010ExpansionRouter.handleReset(context, session, clock);
  }

  /** Sends a rejected {@code 0x8671 (ResetDailyTodoResult)} packet without mutating state. */
  public static void sendFailure(GameContext context, Session session) {
    context.sendPacket(session, resetResultPacket(RESULT_REJECTED));
  }

  /** Builds S2C {@code 0x8671 (ResetDailyTodoResult)} payload. */
  public static Packet resetResultPacket(int resultCode) {
    return L010DailyTodoWireCodec.encodeResetResult(resultCode);
  }

  /** Builds S2C {@code 0x0069 (UpdateDailyTodoAchievement)} payload. */
  public static Packet achievementPacket(DailyMissionService.Achievement achievement) {
    return L010DailyTodoWireCodec.encodeAchievement(achievement);
  }
}
