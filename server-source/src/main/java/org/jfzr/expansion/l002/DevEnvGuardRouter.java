// 【模块职责】统一承接 DevEnvSystem 5 条 *MemoryProfile 上行路由并提供 UnifiedOpcodeDispatcher 直绑入口。
// 【上游入口与下游输出】推荐经 UnifiedOpcodeDispatcher.Builder 直绑（保留 RequestGroup.Registrar 仅作 FeatureCommandRouter 适配器，禁经 Compatibility.run 调用）；委托 L002MemoryProfileGuard 执行拦截。
// 【线程模型与不变量】静态路由表只读不可变，默认守卫按系统属性初始化；命中 5 条 Opcode 一律返回 true 阻断透传。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更路由映射后核对 L002_wiring.md 并运行 L002MemoryProfileGuardTest。
package org.jfzr.expansion.l002;

import java.util.Objects;
import java.util.function.Function;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.gateway.RequestGroup;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Preparation;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Scope;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;

/** Unified zero-trust guard router for DevEnvSystem *MemoryProfile uplink opcodes. */
public final class DevEnvGuardRouter {
  public static final String ROUTE_NAME = "dev_env.memory_profile";

  public static final int OP_UI_MEMORY_PROFILE = 0x084B;
  public static final int OP_TOTAL_MEMORY_PROFILE = 0x0BE1;
  public static final int OP_LUA_AND_SOUND_MEMORY_PROFILE = 0x1659;
  public static final int OP_FILE_BUFFER_MEMORY_PROFILE = 0x1CDE;
  public static final int OP_CACHE_MEMORY_PROFILE = 0xC323;

  public static final int[] MEMORY_PROFILE_OPCODES =
      new int[] {
        OP_UI_MEMORY_PROFILE,
        OP_TOTAL_MEMORY_PROFILE,
        OP_LUA_AND_SOUND_MEMORY_PROFILE,
        OP_FILE_BUFFER_MEMORY_PROFILE,
        OP_CACHE_MEMORY_PROFILE
      };

  private static final L002MemoryProfileGuard DEFAULT_GUARD = new L002MemoryProfileGuard();

  private final L002MemoryProfileGuard memoryProfileGuard;

  public DevEnvGuardRouter() {
    this(DEFAULT_GUARD);
  }

  public DevEnvGuardRouter(L002MemoryProfileGuard memoryProfileGuard) {
    this.memoryProfileGuard = memoryProfileGuard == null ? DEFAULT_GUARD : memoryProfileGuard;
  }

  /**
   * Primary recommended registration entry point: binds all 5 {@code *MemoryProfile} opcodes
   * directly onto a {@link UnifiedOpcodeDispatcher.Builder}.
   */
  public static <T> void register(
      UnifiedOpcodeDispatcher.Builder<T> index, Function<T, GameContext> contextExtractor) {
    Objects.requireNonNull(index, "index");
    Objects.requireNonNull(contextExtractor, "contextExtractor");
    index.register(
        Scope.ALL,
        ROUTE_NAME,
        Preparation.IMMEDIATE,
        (host, session, packet) -> tryHandle(contextExtractor.apply(host), session, packet),
        MEMORY_PROFILE_OPCODES);
  }

  /**
   * Adapter-only overload for {@code FeatureCommandRouter} wiring via {@link
   * RequestGroup.Registrar}.
   *
   * <p>Do <strong>not</strong> invoke via {@link RequestGroup.Compatibility#run}: {@link
   * #ROUTE_NAME} is outside {@code RequestGroup.DOMAIN_POLICIES} and always hits {@code
   * ScenePolicy.DENY_ALL}. Prefer {@link #register(UnifiedOpcodeDispatcher.Builder, Function)}.
   */
  public static void register(RequestGroup.Registrar target) {
    Objects.requireNonNull(target, "target");
    target.bind(ROUTE_NAME, Scope.ALL, DevEnvGuardRouter::tryHandle, MEMORY_PROFILE_OPCODES);
  }

  public static boolean tryHandle(GameContext context, Session session, Packet packet) {
    if (packet == null || !isMemoryProfileOpcode(packet.opcode())) {
      return false;
    }
    Database db = context == null ? null : context.database();
    SessionManager sessions = context == null ? null : context.sessions();
    DEFAULT_GUARD.inspect(db, sessions, session, packet, System.currentTimeMillis());
    return true;
  }

  public boolean tryRoute(
      Database db, SessionManager sessions, Session session, Packet packet, long nowMs) {
    if (packet == null || !isMemoryProfileOpcode(packet.opcode())) {
      return false;
    }
    memoryProfileGuard.inspect(db, sessions, session, packet, nowMs);
    return true;
  }

  public L002MemoryProfileGuard.GuardOutcome routeOutcome(
      Database db, SessionManager sessions, Session session, Packet packet, long nowMs) {
    if (packet == null || !isMemoryProfileOpcode(packet.opcode())) {
      return null;
    }
    return memoryProfileGuard.inspect(db, sessions, session, packet, nowMs);
  }

  public static boolean isMemoryProfileOpcode(int opcode) {
    return switch (opcode) {
      case OP_UI_MEMORY_PROFILE,
          OP_TOTAL_MEMORY_PROFILE,
          OP_LUA_AND_SOUND_MEMORY_PROFILE,
          OP_FILE_BUFFER_MEMORY_PROFILE,
          OP_CACHE_MEMORY_PROFILE ->
          true;
      default -> false;
    };
  }

  public static String opcodeName(int opcode) {
    return switch (opcode) {
      case OP_UI_MEMORY_PROFILE -> "ToServer::DevEnvSystem::UiMemoryProfile";
      case OP_TOTAL_MEMORY_PROFILE -> "ToServer::DevEnvSystem::TotalMemoryProfile";
      case OP_LUA_AND_SOUND_MEMORY_PROFILE -> "ToServer::DevEnvSystem::LuaAndSoundMemoryProfile";
      case OP_FILE_BUFFER_MEMORY_PROFILE -> "ToServer::DevEnvSystem::FileBufferMemoryProfile";
      case OP_CACHE_MEMORY_PROFILE -> "ToServer::DevEnvSystem::CacheMemoryProfile";
      default -> "Unknown";
    };
  }
}
