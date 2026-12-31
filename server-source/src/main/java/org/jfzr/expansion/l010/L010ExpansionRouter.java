// 【模块职责】提供 L010 独占扩展模块的 0x4719 (RequestResetDailyTodo) C2S 上行路由入口与方向隔离边界。
// 【上游入口与下游输出】P4FeatureRouter 次日挂载后转发 C2S 0x4719；校验空载荷并交由 L010DailyTodoResetHandler 处理。
// 【线程模型与不变量】无会话可变状态；绝不将 0x4719 注册到任何 S2C 解码器，保持与 DpsStageInfosChange (0x4719) 严格隔离。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更校验或路由后运行 build.py、L010DailyTodoResetTest 与 ZenithDispatchRegression。

package org.jfzr.expansion.l010;

import java.time.Clock;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.WearSync;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Exclusive C2S uplink router for {@code DailyTodoSystem::RequestResetDailyTodo (0x4719)}.
 *
 * <p>Direction isolation invariant: {@code 0x4719} is shared with S2C {@code
 * ActorSystem::DpsStageInfosChange}. This router only accepts C2S uplink requests and never
 * registers {@code 0x4719} into any S2C decoder or scalar catalog.
 */
public final class L010ExpansionRouter {
  private static final Logger LOG = LoggerFactory.getLogger(L010ExpansionRouter.class);

  /** C2S {@code Apple::Protocol::ToServer::DailyTodoSystem::RequestResetDailyTodo}. */
  public static final int OP_REQUEST_RESET_DAILY_TODO = 0x4719;

  private L010ExpansionRouter() {}

  /** Returns the C2S opcodes owned by L010 for P4FeatureRouter registration. */
  public static int[] p4Opcodes() {
    return new int[] {OP_REQUEST_RESET_DAILY_TODO};
  }

  /** Handles C2S {@code 0x4719} using the system UTC clock (business day uses 06:00 CST). */
  public static boolean tryHandle(GameContext context, Session session, Packet packet) {
    return tryHandle(context, session, packet, Clock.systemUTC());
  }

  /** Handles C2S {@code 0x4719} with an explicit clock for deterministic testing. */
  public static boolean tryHandle(
      GameContext context, Session session, Packet packet, Clock clock) {
    if (packet == null || packet.opcode() != OP_REQUEST_RESET_DAILY_TODO) {
      return false;
    }
    if (context == null || context.database() == null || !context.database().solo().enabled()) {
      return false;
    }
    if (session == null || !WearSync.selected(context, session)) {
      return true;
    }
    if (!validateEmptyPayload(packet)) {
      L010DailyTodoResetHandler.sendFailure(context, session);
      return true;
    }
    L010DailyTodoResetHandler.handle(context, session, clock);
    return true;
  }

  /** Returns whether {@code opcode} belongs to the unified 10-opcode L010 P12 event surface. */
  public static boolean supportsP12(int opcode) {
    return L010ExpansionRouter_PR1002.supports(opcode);
  }

  /** Unified single P12 facade for all 10 online/keep-connection/period/effective event opcodes. */
  public static boolean tryHandleP12(
      P12WaveStateDao stateDao,
      Session session,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    return L010ExpansionRouter_PR1002.tryHandleP12(stateDao, session, opcode, packet, overrides);
  }

  /** Unified single P12 facade with explicit characterId and sessionToken. */
  public static boolean tryHandleP12(
      P12WaveStateDao stateDao,
      int characterId,
      String sessionToken,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    return L010ExpansionRouter_PR1002.tryHandleP12(
        stateDao, characterId, sessionToken, opcode, packet, overrides);
  }

  /** Unified single P12 facade with explicit characterId, accountId, and sessionToken. */
  public static boolean tryHandleP12(
      P12WaveStateDao stateDao,
      int characterId,
      long accountId,
      String sessionToken,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    return L010ExpansionRouter_PR1002.tryHandleP12(
        stateDao, characterId, accountId, sessionToken, opcode, packet, overrides);
  }

  private static boolean validateEmptyPayload(Packet packet) {
    try {
      NativeRequestEnvelope.payload(packet, 0, 0);
      return true;
    } catch (IllegalArgumentException rejected) {
      LOG.debug(
          "Rejected malformed C2S 0x4719 RequestResetDailyTodo bodyLength={} reason={}",
          packet.bodyLength(),
          rejected.getMessage());
      return false;
    }
  }
}
