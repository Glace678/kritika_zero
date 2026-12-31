// 【模块职责】已废弃的 PR994 兼容壳；前置拦截入口已永久关闭，dispatch 全部委托至权威总路由 L012CardProtocolRouter。
// 【上下游】仅供旧测试兼容调用；严禁挂载于 FeatureCommandRouter.endgameRequest 绕过 Phase9GameplayRouter 安全门。
// 【线程模型与不变量】无状态纯委托；tryHandle 恒返回 false，所有业务与三轨回包统一经 L012CardProtocolRouter 执行。
// 【安全修改指南（供人类与轻量 AI 阅读）】新代码请直接调用 L012CardProtocolRouter；变更后运行 L012PendingDrawClosureTest。
package org.jfzr.expansion.l012;

import java.time.Clock;
import java.util.Set;
import java.util.random.RandomGenerator;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

/**
 * Deprecated PR994 router facade. Pre-router interception ({@link #tryHandle}) is permanently
 * disabled so all online traffic stays behind {@code Phase9GameplayRouter} security gates.
 *
 * @deprecated Use {@link L012CardProtocolRouter} directly.
 */
@Deprecated
public final class L012CardProtocolRouter_PR994 {
  public static final int OP_MAKE_RANDOM_CARD = L012CardProtocolRouter.OP_MAKE_RANDOM_CARD;
  public static final int OP_REDRAW_CARD = L012CardProtocolRouter.OP_REDRAW_CARD;
  public static final int OP_DECISION_CARD = L012CardProtocolRouter.OP_DECISION_CARD;
  public static final int OP_DECISION_ALL_CARD = L012CardProtocolRouter.OP_DECISION_ALL_CARD;

  private static final Set<Integer> LEGACY_OPCODES =
      Set.of(OP_MAKE_RANDOM_CARD, OP_REDRAW_CARD, OP_DECISION_CARD, OP_DECISION_ALL_CARD);

  private L012CardProtocolRouter_PR994() {}

  public static boolean isEnabled() {
    return false;
  }

  public static boolean supports(int opcode) {
    return LEGACY_OPCODES.contains(opcode);
  }

  /** Permanently disabled to prevent bypassing {@code Phase9GameplayRouter} security gates. */
  public static boolean tryHandle(
      GameContext ctx, Session session, Packet packet, SqliteWriteBatchEngine lane) {
    return false;
  }

  /** Permanently disabled to prevent bypassing {@code Phase9GameplayRouter} security gates. */
  public static boolean tryHandle(
      GameContext ctx, Session session, Packet packet, SqliteWriteBatchEngine lane, Clock clock) {
    return false;
  }

  public static Packet dispatch(Database db, long characterId, Packet packet, Clock clock)
      throws Exception {
    return L012CardProtocolRouter.dispatchPacket(db, characterId, packet, clock);
  }

  public static Packet dispatch(
      Database db,
      SqliteWriteBatchEngine lane,
      long characterId,
      Packet packet,
      Clock clock,
      RandomGenerator rng)
      throws Exception {
    return L012CardProtocolRouter.dispatchPacket(
        db,
        lane,
        characterId,
        packet,
        null,
        clock,
        rng,
        L012CardSyncAndCacheHook.defaultHook(),
        null,
        null);
  }
}
