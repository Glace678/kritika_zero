/* 【模块职责】提供 L009 扩展包的统一装配门面、独立新路由注册(0x394F)、推送钩子协作、上线双水合与全局开关真源。
 * 【上游入口与下游输出】GameHandler/SocialRuntimeBridge/P12FriendMentorService 挂载调用；委派至师徒、静默闸门、隐私过滤、配额分片与好友三查模块。
 * 【线程模型与不变量】启动期绑定 GameContext 引用；主开关 jfzr.l009.enabled=false 优先于全部子开关，上线水合异常隔离不阻断登录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动门面签名须同步更新 docs/expansion_wiring/L009_wiring.md 并运行 L009ExtensionAssemblyTest。
 */

package org.jfzr.expansion.l009;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L009ExtensionRegistrar {
  public static final String PROP_ENABLED = "jfzr.l009.enabled";

  private static final Logger log = LoggerFactory.getLogger(L009ExtensionRegistrar.class);
  private static final AtomicReference<GameContext> BOUND_CONTEXT = new AtomicReference<>();

  private L009ExtensionRegistrar() {}

  public static boolean isEnabled() {
    String raw = System.getProperty(PROP_ENABLED);
    return raw == null || Boolean.parseBoolean(raw.trim());
  }

  /**
   * 仅向 UnifiedOpcodeDispatcher 注册不与存量路由冲突的新增 opcode（0x394F）。
   * 存量 0x1A76 / 0xA7D6 由 P12FriendMentorService 通过 {@link #delegateMentorBreak} 委托进入同一状态机。
   */
  public static void registerRoutes(UnifiedOpcodeDispatcher.Builder<GameHandler> index) {
    Objects.requireNonNull(index, "index");
    index.game(
        "expansion.l009.mentorBreak",
        (handler, session, packet) -> dispatchBoundRoute(session, packet),
        L009MentorBreakRouter.OP_C2S_BREAK_MENTOR_AGREE_IG5);
  }

  /**
   * 装配 L009 运行期推送钩子：始终装配师徒推送钩子，并在 P12SocialService 尚未绑定推送器时补齐社交推送钩子，
   * 与基线 SocialRuntimeBridge.bind(this) 协作且不覆盖其已有在线态查询。
   */
  public static void bootstrapHooks(GameContext ctx) {
    Objects.requireNonNull(ctx, "ctx");
    BOUND_CONTEXT.set(ctx);
    if (!isEnabled()) {
      return;
    }
    L009MentorPushBootstrap.install(ctx);
    if (!P12SocialService.hasSocialPacketPusher()) {
      L009SocialPushBootstrap.install(ctx);
    }
  }

  /**
   * 角色上线统一水合入口：只读水合师徒状态（0xBCA0）并分片推送黑名单（0x3BF5），两项异常彼此隔离。
   */
  public static boolean onCharacterOnline(GameContext ctx, Session session) {
    if (ctx != null) {
      BOUND_CONTEXT.compareAndSet(null, ctx);
    }
    if (!isEnabled() || session == null || session.characterId() <= 0) {
      return false;
    }
    GameContext effective = ctx != null ? ctx : BOUND_CONTEXT.get();
    if (effective == null) {
      return false;
    }
    P12WaveStateDao dao =
        new P12WaveStateDao(
            effective.database(), P12WaveRouter.batchEngineFor(effective.database()));
    boolean mentorHydrated =
        L009MentorLoginHydrator.onCharacterOnline(
            dao, session, packet -> effective.sendPacket(session, packet));
    int blockChunks = pushBlockListSafely(dao, session);
    return mentorHydrated || blockChunks > 0;
  }

  /**
   * 供 P12FriendMentorService 委托调用的防冲突师徒解约入口（覆盖 0x1A76 / 0xA7D6 / 0x394F）。
   */
  public static boolean delegateMentorBreak(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    if (!isEnabled()) {
      return false;
    }
    return L009MentorPeacefulBreakGuard.handleBreakOpcode(
        stateDao, characterId, clientSession, packet, overrides);
  }

  /**
   * 供 P12FriendMentorService 里程碑结算调用的师徒对级防重刷入口；主开关关闭时直接放行。
   */
  public static boolean tryClaimMentorPairMilestone(
      Connection conn, long mentorId, long apprenticeId, String clearKey, long nowEpochSecond)
      throws SQLException {
    if (!isEnabled()) {
      return true;
    }
    return L009MentorBreakGuardStore.tryClaimPairMilestone(
        conn, mentorId, apprenticeId, clearKey, nowEpochSecond);
  }

  public static L009BlacklistSilentGate silentGate() {
    return L009BlacklistSilentGate.fromSystemProperties();
  }

  public static L009PrivacyPresenceFilter privacyFilter() {
    return L009PrivacyPresenceFilter.shared();
  }

  public static boolean isFriendGuardEnabled() {
    return L009FriendQuotaAndFrameGuard.isEnabled();
  }

  public static boolean handleFriendQuery(GameContext ctx, Session session, Packet packet) {
    return L009FriendQueryHandler.handle(ctx, session, packet);
  }

  public static void resetForTest() {
    BOUND_CONTEXT.set(null);
    L009MentorPushBootstrap.uninstall();
    L009SocialPushBootstrap.uninstall();
    L009MentorPeacefulBreakGuard.setPushHook(null);
    L009MentorPeacefulBreakGuard.resetClock();
    L009MentorLoginHydrator.setClockForTest(null);
    L009PrivacyPresenceFilter.setEnabled(true);
    L009PrivacyPresenceFilter.shared().clearAllState();
  }

  private static int pushBlockListSafely(P12WaveStateDao dao, Session session) {
    try {
      return L009BlockListPartialPusher.pushAllForCharacter(dao, session);
    } catch (RuntimeException failure) {
      log.warn(
          "[L009] 上线黑名单 0x3BF5 分片水合跳过 char={}: {}",
          session.characterId(),
          failure.getMessage());
      return 0;
    }
  }

  private static void dispatchBoundRoute(Session session, Packet packet) {
    if (!isEnabled()) {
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
    L009MentorBreakRouter.handlePacket(
        dao, session, packet, reply -> ctx.sendPacket(session, reply));
  }
}
