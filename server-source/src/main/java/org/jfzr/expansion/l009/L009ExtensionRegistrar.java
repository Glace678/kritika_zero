/* 【模块职责】提供 L009 扩展模块的统一路由注册、钩子装配与角色上线入口（师徒水合 + 0x3BF5 黑名单分片推送）。
 * 【上游入口与下游输出】GameHandler.buildRoutes 与服务初始化挂载调用；委派至 L009MentorBreakRouter/PushBootstrap/LoginHydrator 与 L009BlockListPartialPusher。
 * 【线程模型与不变量】启动期绑定 GameContext 引用与不可变分派表；支持 -Djfzr.l009.enabled=false 一键降级，上线钩子异常隔离不阻断登录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动签名须同步更新 docs/expansion_wiring/L009_wiring.md 并运行 L009MentorBreakProtocolTest 与 L009FriendQueriesAndPushTest。
 */

package org.jfzr.expansion.l009;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L009ExtensionRegistrar {
  private static final Logger log = LoggerFactory.getLogger(L009ExtensionRegistrar.class);
  private static final AtomicReference<GameContext> BOUND_CONTEXT = new AtomicReference<>();

  private L009ExtensionRegistrar() {}

  public static void registerRoutes(UnifiedOpcodeDispatcher.Builder<GameHandler> index) {
    Objects.requireNonNull(index, "index");
    index.game(
        "expansion.l009.mentorBreak",
        (handler, session, packet) -> dispatchBoundRoute(session, packet),
        L009MentorBreakRouter.OP_C2S_BREAK_MENTOR_AGREE_IG5,
        L009MentorBreakRouter.OP_C2S_BREAK_MENTOR_AGREE_LEGACY,
        L009MentorBreakRouter.OP_C2S_BREAK_MENTOR);
  }

  public static void bootstrapHooks(GameContext ctx) {
    Objects.requireNonNull(ctx, "ctx");
    BOUND_CONTEXT.set(ctx);
    L009MentorPushBootstrap.install(ctx);
  }

  public static boolean onCharacterOnline(GameContext ctx, Session session) {
    if (ctx != null) {
      BOUND_CONTEXT.compareAndSet(null, ctx);
    }
    GameContext effective = ctx != null ? ctx : BOUND_CONTEXT.get();
    if (effective == null || session == null) {
      return false;
    }
    P12WaveStateDao dao = new P12WaveStateDao(effective.database());
    return onCharacterOnline(dao, session, packet -> effective.sendPacket(session, packet));
  }

  public static boolean onCharacterOnline(
      P12WaveStateDao dao, Session session, Consumer<Packet> sender) {
    if (dao == null || session == null) {
      return false;
    }
    boolean mentorHydrated = L009MentorLoginHydrator.onCharacterOnline(dao, session, sender);
    int pushedBlockChunks = pushBlockListSafely(dao, session);
    return mentorHydrated || pushedBlockChunks > 0;
  }

  public static void resetForTest() {
    BOUND_CONTEXT.set(null);
    L009MentorPushBootstrap.uninstall();
  }

  private static int pushBlockListSafely(P12WaveStateDao dao, Session session) {
    if (!L009FriendQueryHandler.isEnabled() || session.characterId() <= 0) {
      return 0;
    }
    try {
      return L009BlockListPartialPusher.pushAllForCharacter(dao, session);
    } catch (RuntimeException failure) {
      log.warn(
          "[L009] 上线黑名单 0x3BF5 分片推送跳过 char={}: {}",
          session.characterId(),
          failure.getMessage());
      return 0;
    }
  }

  private static void dispatchBoundRoute(Session session, Packet packet) {
    if (!L009MentorBreakRouter.isEnabled()) {
      return;
    }
    GameContext ctx = BOUND_CONTEXT.get();
    if (ctx == null) {
      log.warn(
          "[L009] 路由收到 op=0x{} 但尚未调用 bootstrapHooks(ctx)，跳过处理",
          Integer.toHexString(packet.opcode()).toUpperCase());
      return;
    }
    P12WaveStateDao dao =
        new P12WaveStateDao(ctx.database(), P12WaveRouter.batchEngineFor(ctx.database()));
    L009MentorBreakRouter.handlePacket(dao, session, packet, reply -> ctx.sendPacket(session, reply));
  }
}
