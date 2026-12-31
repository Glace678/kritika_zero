// 【模块职责】提供 L010 独占扩展模块的 0x4719/0xD3DA C2S 统一路由入口、规则缓存与方向隔离边界。
// 【上游入口与下游输出】P4FeatureRouter 挂载后转发 C2S 0x4719 与 0xD3DA；校验后委派 L010DailyTodoResetService 执行扣费重抽/领奖与 0x0E58 推送。
// 【线程模型与不变量】按 resourceRoot 有界 LRU 缓存不可变规则与重置策略；绝不将 0x4719 注册到任何 S2C 解码器，保持与 DpsStageInfosChange (0x4719) 严格隔离。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更校验或路由后运行 build.py、L010DailyTodoResetTest 与 L010DailyTodoWorkflowTest。

package org.jfzr.expansion.l010;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.feature.DailyMissionRules;
import org.jfzr.feature.WearSync;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Exclusive C2S uplink router for {@code DailyTodoSystem::RequestResetDailyTodo (0x4719)} and
 * {@code DailyTodoSystem::RequestDailyTodoComplete (0xD3DA)}, delegating both opcodes to {@link
 * L010DailyTodoResetService}.
 *
 * <p>Direction isolation invariant: {@code 0x4719} is shared with S2C {@code
 * ActorSystem::DpsStageInfosChange}. This router only accepts C2S uplink requests and never
 * registers {@code 0x4719} into any S2C decoder or scalar catalog.
 */
public final class L010ExpansionRouter {
  private static final Logger LOG = LoggerFactory.getLogger(L010ExpansionRouter.class);
  private static final int MAX_CACHED_CATALOGS = 8;

  /** C2S {@code Apple::Protocol::ToServer::DailyTodoSystem::RequestResetDailyTodo}. */
  public static final int OP_REQUEST_RESET_DAILY_TODO =
      L010DailyTodoWireCodec.OPCODE_REQUEST_RESET_DAILY_TODO;

  /** C2S {@code Apple::Protocol::ToServer::DailyTodoSystem::RequestDailyTodoComplete}. */
  public static final int OP_REQUEST_DAILY_TODO_COMPLETE = 0xD3DA;

  private record CachedCatalog(
      DailyMissionRules rules, L010DailyTodoConfig.ResetPolicy resetPolicy) {}

  private static final Map<Path, CachedCatalog> CATALOGS =
      new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Path, CachedCatalog> eldest) {
          return size() > MAX_CACHED_CATALOGS;
        }
      };

  private L010ExpansionRouter() {}

  /** Returns the C2S DailyTodo opcodes owned by L010 for P4FeatureRouter registration. */
  public static int[] p4Opcodes() {
    return new int[] {OP_REQUEST_RESET_DAILY_TODO, OP_REQUEST_DAILY_TODO_COMPLETE};
  }

  /** Returns whether the given C2S opcode is owned by the L010 DailyTodo router. */
  public static boolean supports(int opcode) {
    return opcode == OP_REQUEST_RESET_DAILY_TODO || opcode == OP_REQUEST_DAILY_TODO_COMPLETE;
  }

  /**
   * Creates an {@link L010DailyTodoResetService} backed by the bounded {@code resourceRoot} cache
   * using the system UTC clock. Returns {@code null} if rules cannot be loaded.
   */
  public static L010DailyTodoResetService serviceFor(GameContext context) {
    return serviceFor(context, Clock.systemUTC());
  }

  /**
   * Creates an {@link L010DailyTodoResetService} backed by the bounded {@code resourceRoot} cache
   * with an explicit clock. Returns {@code null} if rules cannot be loaded.
   */
  public static L010DailyTodoResetService serviceFor(GameContext context, Clock clock) {
    if (context == null || context.database() == null || context.config() == null) {
      return null;
    }
    String rawRoot = context.config().effectiveResourceRoot();
    if (rawRoot == null || rawRoot.isBlank()) {
      return null;
    }
    Clock effectiveClock = clock == null ? Clock.systemUTC() : clock;
    try {
      Path root = Path.of(rawRoot).toAbsolutePath().normalize();
      CachedCatalog catalog = loadCatalog(root);
      return new L010DailyTodoResetService(
          context.database(), catalog.rules(), catalog.resetPolicy(), effectiveClock);
    } catch (IOException failure) {
      LOG.warn("L010 daily todo rules unavailable", failure);
      return null;
    }
  }

  /** Handles C2S {@code 0x4719} and {@code 0xD3DA} using the system UTC clock (06:00 CST day). */
  public static boolean tryHandle(GameContext context, Session session, Packet packet) {
    return tryHandle(context, session, packet, Clock.systemUTC());
  }

  /** Handles C2S {@code 0x4719} and {@code 0xD3DA} with an explicit clock for testing. */
  public static boolean tryHandle(
      GameContext context, Session session, Packet packet, Clock clock) {
    if (packet == null || !supports(packet.opcode())) {
      return false;
    }
    if (context == null || context.database() == null || !context.database().solo().enabled()) {
      return false;
    }
    if (session == null || !WearSync.selected(context, session)) {
      return true;
    }
    int opcode = packet.opcode();
    if (opcode == OP_REQUEST_RESET_DAILY_TODO && !validateEmptyPayload(packet)) {
      L010DailyTodoResetHandler.sendFailure(context, session);
      return true;
    }
    L010DailyTodoResetService service = serviceFor(context, clock);
    if (service == null) {
      if (opcode == OP_REQUEST_RESET_DAILY_TODO) {
        L010DailyTodoResetHandler.sendFailure(context, session);
      }
      return true;
    }
    try {
      service.tryHandle(context, session, packet);
    } catch (IllegalArgumentException | IndexOutOfBoundsException rejected) {
      LOG.debug(
          "Rejected L010 DailyTodo request opcode=0x{} bodyLength={} reason={}",
          Integer.toHexString(opcode),
          packet.bodyLength(),
          rejected.getMessage());
      if (opcode == OP_REQUEST_RESET_DAILY_TODO) {
        L010DailyTodoResetHandler.sendFailure(context, session);
      }
    } catch (Exception failure) {
      LOG.warn(
          "L010 DailyTodo request failed opcode=0x{} owner={}",
          Integer.toHexString(opcode),
          session.characterId(),
          failure);
      if (opcode == OP_REQUEST_RESET_DAILY_TODO) {
        L010DailyTodoResetHandler.sendFailure(context, session);
      }
    }
    return true;
  }

  static void handleReset(GameContext context, Session session, Clock clock) {
    if (context == null || session == null) {
      return;
    }
    L010DailyTodoResetService service = serviceFor(context, clock);
    if (service == null) {
      L010DailyTodoResetHandler.sendFailure(context, session);
      return;
    }
    try {
      service.handleResetDailyTodo(
          context, session, session.characterId(), L010DailyTodoResetService.PaymentMode.AUTO);
    } catch (IllegalArgumentException rejected) {
      LOG.debug(
          "L010 daily todo reset rejected owner={} reason={}",
          session.characterId(),
          rejected.getMessage());
      L010DailyTodoResetHandler.sendFailure(context, session);
    } catch (Exception failure) {
      LOG.warn("L010 daily todo reset failed owner={}", session.characterId(), failure);
      L010DailyTodoResetHandler.sendFailure(context, session);
    }
  }

  private static CachedCatalog loadCatalog(Path resourceRoot) throws IOException {
    synchronized (CATALOGS) {
      CachedCatalog cached = CATALOGS.get(resourceRoot);
      if (cached != null) {
        return cached;
      }
      DailyMissionRules rules = DailyMissionRules.load(resourceRoot);
      L010DailyTodoConfig.ResetPolicy policy = L010DailyTodoConfig.load(resourceRoot);
      CachedCatalog loaded = new CachedCatalog(rules, policy);
      CATALOGS.put(resourceRoot, loaded);
      return loaded;
    }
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
