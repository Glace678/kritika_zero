// 【模块职责】提供 L016 密室暗门/宝箱生命周期绑定器与面向原版事件的程序化触发入口。
// 【上游入口与下游输出】GameHandler 绑定生命周期监听器并通过原版事件回调触发；下游委托 L016SecretRoomCoordinator。
// 【线程模型与不变量】处理器映射使用 WeakHashMap 随 GameHandler 生命周期自动释放，无全局静态会话泄漏。
// 【安全修改指南（供人类与轻量 AI 阅读）】严禁注册未收录于权威协议表的虚构 C2S opcode，避免与原版协议或 0xD67A 既有路由冲突。

package org.jfzr.expansion.l016;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import org.jfzr.expansion.l016.L016SecretRoomCoordinator.ChestOpenRequest;
import org.jfzr.expansion.l016.L016SecretRoomCoordinator.ChestOpenResult;
import org.jfzr.expansion.l016.L016SecretRoomCoordinator.DoorTriggerResult;
import org.jfzr.expansion.l016.L016SecretRoomCoordinator.RewardSettlementCallback;
import org.jfzr.game.GameContext;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.handler.GameHandler;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.session.Session;

/** Lifecycle binding and native-event programmatic entrypoint for the L016 secret-room expansion. */
public final class L016SecretRoomRouter {
  private static final Map<GameHandler, L016SecretRoomCoordinator> COORDINATORS =
      Collections.synchronizedMap(new WeakHashMap<>());

  private L016SecretRoomRouter() {}

  public static PartyDungeonSync.DungeonEventListener bind(
      GameHandler handler, GameContext ctx, PartyRuntimeService partyService) {
    L016SecretRoomCoordinator coordinator =
        new L016SecretRoomCoordinator(
            ctx == null ? null : ctx.database(),
            partyService,
            new L016ChestLedgerStore(),
            new L016PartyRoomBroadcaster(ctx));
    if (handler != null) {
      COORDINATORS.put(handler, coordinator);
    }
    return coordinator;
  }

  /**
   * Preserved as an explicit no-op: L016 no longer registers fictional C2S opcodes into {@link
   * UnifiedOpcodeDispatcher} so native routing (such as {@code 0xD67A} and {@code 0x2997}) remains
   * conflict-free. Upstream native event handlers should invoke {@link #onNativeDoorEvent} and
   * {@link #onNativeChestOpen}.
   */
  public static void register(UnifiedOpcodeDispatcher.Builder<GameHandler> index) {
    // Explicit no-op: all L016 secret-room actions are driven by native protocol events.
  }

  public static L016SecretRoomCoordinator coordinatorOf(GameHandler handler) {
    return handler == null ? null : COORDINATORS.get(handler);
  }

  public static DoorTriggerResult onNativeDoorEvent(
      GameHandler handler, Session session, String sectorId) {
    if (handler == null || session == null) {
      return null;
    }
    L016SecretRoomCoordinator coordinator = COORDINATORS.get(handler);
    return coordinator == null ? null : coordinator.triggerSecretDoor(session, sectorId);
  }

  public static ChestOpenResult onNativeChestOpen(
      GameHandler handler,
      Session session,
      ChestOpenRequest request,
      RewardSettlementCallback rewardCallback) {
    if (handler == null || session == null) {
      return null;
    }
    L016SecretRoomCoordinator coordinator = COORDINATORS.get(handler);
    return coordinator == null
        ? null
        : coordinator.openSecretChest(session, request, rewardCallback);
  }
}
