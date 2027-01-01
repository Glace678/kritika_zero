// 【模块职责】提供 L016 密室暗门/宝箱协议路由与 GameHandler 次日 2 行一键挂载入口。
// 【上游入口与下游输出】GameHandler 注册 0xF971/0xF972 路由并绑定生命周期监听器；下游委托 L016SecretRoomCoordinator。
// 【线程模型与不变量】处理器映射使用 WeakHashMap 随 GameHandler 生命周期自动释放，无全局静态会话泄漏。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅使用 0xF971/0xF972 扩展协议号，严禁与原版或 P12 opcode 冲突。

package org.jfzr.expansion.l016;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import org.jfzr.expansion.l016.L016SecretRoomCoordinator.ChestOpenRequest;
import org.jfzr.game.GameContext;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.handler.GameHandler;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;

/**
 * Route registration and lifecycle binding entrypoint for the L016 secret-room expansion.
 *
 * @deprecated Uses non-native prototype opcodes {@code 0xF971}/{@code 0xF972} and UTF-8 framing.
 *     Use {@link L016ExpansionModule} and {@link L016SecretRoomEngine} instead.
 */
@Deprecated(forRemoval = true)
public final class L016SecretRoomRouter {
  public static final int OP_C2S_TRIGGER_SECRET_DOOR = 0xF971;
  public static final int OP_C2S_OPEN_SECRET_CHEST = 0xF972;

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

  public static void register(UnifiedOpcodeDispatcher.Builder<GameHandler> index) {
    if (index == null) {
      return;
    }
    index.game(
        "expansion.l016.secretRoom",
        L016SecretRoomRouter::handlePacket,
        OP_C2S_TRIGGER_SECRET_DOOR,
        OP_C2S_OPEN_SECRET_CHEST);
  }

  public static L016SecretRoomCoordinator coordinatorOf(GameHandler handler) {
    return handler == null ? null : COORDINATORS.get(handler);
  }

  static void handlePacket(GameHandler handler, Session session, Packet packet) {
    if (handler == null || session == null || packet == null) {
      return;
    }
    L016SecretRoomCoordinator coordinator = COORDINATORS.get(handler);
    if (coordinator == null) {
      return;
    }
    PacketReader reader = new PacketReader(packet.body());
    if (packet.opcode() == OP_C2S_TRIGGER_SECRET_DOOR) {
      String sectorId = readLenPrefixedUtf8(reader);
      coordinator.triggerSecretDoor(session, sectorId);
      return;
    }
    if (packet.opcode() == OP_C2S_OPEN_SECRET_CHEST) {
      ChestOpenRequest request = decodeChestOpenRequest(reader);
      coordinator.openSecretChest(session, request, null);
    }
  }

  private static ChestOpenRequest decodeChestOpenRequest(PacketReader reader) {
    String sectorId = readLenPrefixedUtf8(reader);
    String chestId = readLenPrefixedUtf8(reader);
    String itemId = readLenPrefixedUtf8(reader);
    int quantity = reader.remaining() >= 4 ? (int) reader.u32() : 0;
    return new ChestOpenRequest(sectorId, chestId, itemId, quantity);
  }

  private static String readLenPrefixedUtf8(PacketReader reader) {
    if (reader.remaining() < 2) {
      return "";
    }
    int len = reader.u16();
    if (len <= 0 || len > reader.remaining()) {
      return "";
    }
    return new String(reader.bytes(len), java.nio.charset.StandardCharsets.UTF_8);
  }
}
