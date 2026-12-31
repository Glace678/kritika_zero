// 【模块职责】提供 L008 团本踢人与简略信息守卫的路由注册入口及瞬时回退开关。
// 【上游入口与下游输出】次日由 GameHandler.buildRoutes 单行注册；按开关分派至 L008KickWireAdapter / L008SimpleInfoAuthGuard 或回退 P12WaveRouter。
// 【线程模型与不变量】启动阶段注册路由，运行期无状态；DAO 按 Database 缓存，关闭开关时零副作用回退存量逻辑。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更接线签名或开关名称前同步更新 docs/expansion_wiring/L008_wiring.md 与 L008KickOpcodeAndBroadcastTest。
package org.jfzr.expansion.l008;

import java.lang.reflect.Field;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class L008RaidExpansionModule {
  public static final String ENABLED_PROP = "jfzr.l008.kick.enabled";

  private static final Field GAME_HANDLER_CTX_FIELD = resolveGameHandlerCtxField();
  private static final ConcurrentHashMap<Database, P12WaveStateDao> DAO_CACHE =
      new ConcurrentHashMap<>();

  private L008RaidExpansionModule() {}

  public static boolean isEnabled() {
    return Boolean.parseBoolean(System.getProperty(ENABLED_PROP, "true"));
  }

  public static void registerRoutes(UnifiedOpcodeDispatcher.Builder<GameHandler> index) {
    registerRoutes(index, L008RaidExpansionModule::extractContext);
  }

  public static void registerRoutes(
      UnifiedOpcodeDispatcher.Builder<GameHandler> index,
      Function<GameHandler, GameContext> contextResolver) {
    Objects.requireNonNull(index, "index");
    Objects.requireNonNull(contextResolver, "contextResolver");
    index.game(
        "l008.raid.kick",
        (handler, session, packet) -> dispatchKick(contextResolver.apply(handler), session, packet),
        L008KickWireAdapter.OP_STD_KICK_MEMBER,
        L008KickWireAdapter.OP_STD_ANSWER_KICK,
        L008KickWireAdapter.OP_LEGACY_KICK_MEMBER,
        L008KickWireAdapter.OP_LEGACY_ANSWER_KICK,
        L008KickWireAdapter.OP_CANCEL_KICK);
    index.game(
        "l008.raid.simpleInfo",
        (handler, session, packet) ->
            dispatchSimpleInfo(contextResolver.apply(handler), session, packet),
        L008SimpleInfoAuthGuard.OP_REQ_SIMPLE_INFO);
  }

  public static void dispatchKick(GameContext ctx, Session session, Packet packet) {
    if (ctx == null || session == null || packet == null) {
      return;
    }
    if (!isEnabled()) {
      P12WaveRouter.tryHandle(ctx, session, packet);
      return;
    }
    P12WaveStateDao dao = resolveDao(ctx.database());
    L008KickWireAdapter.handlePacket(dao, session, packet, reply -> ctx.sendPacket(session, reply));
  }

  public static void dispatchSimpleInfo(GameContext ctx, Session session, Packet packet) {
    if (ctx == null || session == null || packet == null) {
      return;
    }
    if (!isEnabled()) {
      P12WaveRouter.tryHandle(ctx, session, packet);
      return;
    }
    P12WaveStateDao dao = resolveDao(ctx.database());
    L008SimpleInfoAuthGuard.handleSimpleInfo(
        dao, session, packet, reply -> ctx.sendPacket(session, reply));
  }

  private static P12WaveStateDao resolveDao(Database db) {
    return DAO_CACHE.computeIfAbsent(
        db, database -> new P12WaveStateDao(database, P12WaveRouter.batchEngineFor(database)));
  }

  private static GameContext extractContext(GameHandler handler) {
    if (handler == null || GAME_HANDLER_CTX_FIELD == null) {
      return null;
    }
    try {
      return (GameContext) GAME_HANDLER_CTX_FIELD.get(handler);
    } catch (IllegalAccessException failure) {
      throw new IllegalStateException("Unable to read GameHandler.ctx", failure);
    }
  }

  private static Field resolveGameHandlerCtxField() {
    try {
      Field field = GameHandler.class.getDeclaredField("ctx");
      field.setAccessible(true);
      return field;
    } catch (ReflectiveOperationException failure) {
      throw new ExceptionInInitializerError(failure);
    }
  }
}
