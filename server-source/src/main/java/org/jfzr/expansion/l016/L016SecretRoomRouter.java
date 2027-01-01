// 【模块职责】提供 L016 密室暗门/宝箱协议路由与 GameHandler 次日 2 行一键挂载入口。
// 【上游入口与下游输出】GameHandler 注册 0xF971/0xF972 路由并绑定生命周期监听器；下游委托 L016SecretRoomCoordinator。
// 【线程模型与不变量】处理器映射使用 WeakHashMap 随 GameHandler 生命周期自动释放，无全局静态会话泄漏。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅使用 0xF971/0xF972 扩展协议号，严禁与原版或 P12 opcode 冲突。

package org.jfzr.expansion.l016;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.expansion.l016.L016ChestLootLedger.ClaimRequest;
import org.jfzr.expansion.l016.L016SecretRoomCoordinator.ChestOpenRequest;
import org.jfzr.expansion.l016.L016SecretRoomCoordinator.RewardSettlementCallback;
import org.jfzr.expansion.l016.L016StageEasterEggCatalog.ChestRule;
import org.jfzr.expansion.l016.L016StageEasterEggCatalog.LootEntry;
import org.jfzr.game.GameContext;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.handler.GameHandler;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;

/** Route registration and lifecycle binding entrypoint for the L016 secret-room expansion. */
public final class L016SecretRoomRouter {
  public static final int OP_C2S_TRIGGER_SECRET_DOOR = 0xF971;
  public static final int OP_C2S_OPEN_SECRET_CHEST = 0xF972;

  private static final Map<GameHandler, L016SecretRoomCoordinator> COORDINATORS =
      Collections.synchronizedMap(new WeakHashMap<>());

  private L016SecretRoomRouter() {}

  public static PartyDungeonSync.DungeonEventListener bind(
      GameHandler handler, GameContext ctx, PartyRuntimeService partyService) {
    L016SecretRoomCoordinator coordinator =
        createCoordinator(
            ctx == null ? null : ctx.database(),
            partyService,
            new L016ChestLedgerStore(),
            new L016PartyRoomBroadcaster(ctx));
    if (handler != null) {
      COORDINATORS.put(handler, coordinator);
    }
    return coordinator;
  }

  public static L016SecretRoomCoordinator createCoordinator(
      Database database,
      PartyRuntimeService partyService,
      L016ChestLedgerStore ledgerStore,
      L016PartyRoomBroadcaster broadcaster) {
    L016StageEasterEggCatalog catalog = L016StageEasterEggCatalog.load(database);
    L016ChestLootLedger lootLedger = new L016ChestLootLedger();
    RewardSettlementCallback defaultCallback = defaultSettlementCallback(catalog, lootLedger);
    return new L016SecretRoomCoordinator(
        database, partyService, ledgerStore, broadcaster, catalog, defaultCallback);
  }

  public static RewardSettlementCallback defaultSettlementCallback(
      L016StageEasterEggCatalog catalog, L016ChestLootLedger lootLedger) {
    L016ChestLootLedger effectiveLedger =
        lootLedger == null ? new L016ChestLootLedger() : lootLedger;
    return (conn, runKey, request, opener) -> {
      String stageId = opener == null ? "" : opener.currentStage();
      ChestRule rule =
          catalog == null
              ? null
              : catalog.findChest(stageId, request.sectorId(), request.chestId());
      List<LootEntry> drops =
          (rule != null && rule.drops() != null && !rule.drops().isEmpty())
              ? rule.drops()
              : List.of(
                  new LootEntry(request.itemId(), request.quantity(), 0L, "COMMON", 0, 1, 0.0F));
      int sourceSerial = rule != null ? rule.sourceSerial() : 0;
      float[] pos = opener == null ? null : opener.scenePosition();
      float x = (pos != null && pos.length >= 3 && Float.isFinite(pos[0])) ? pos[0] : 0.0F;
      float y = (pos != null && pos.length >= 3 && Float.isFinite(pos[1])) ? pos[1] : 0.0F;
      float z = (pos != null && pos.length >= 3 && Float.isFinite(pos[2])) ? pos[2] : 0.0F;
      String openerRunId = opener == null ? null : opener.dungeonRunId();
      String lootRunId =
          (openerRunId != null && !openerRunId.isBlank()) ? openerRunId : runKey.sharedRunKey();
      ClaimRequest claimReq =
          new ClaimRequest(
              runKey.sharedRunKey(),
              lootRunId,
              request.sectorId(),
              "CHEST",
              request.chestId(),
              opener == null ? 0L : opener.characterId(),
              sourceSerial,
              x,
              y,
              z);
      effectiveLedger.claimAndPersistDrops(conn, claimReq, drops);
    };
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

  public static void handlePacket(GameHandler handler, Session session, Packet packet) {
    if (handler == null || session == null || packet == null) {
      return;
    }
    handlePacket(COORDINATORS.get(handler), session, packet);
  }

  public static void handlePacket(
      L016SecretRoomCoordinator coordinator, Session session, Packet packet) {
    if (coordinator == null || session == null || packet == null) {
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
    // Keep wire-format compatibility by consuming legacy client itemId/quantity fields,
    // but discard client-supplied loot values so authoritative server catalog always governs.
    readLenPrefixedUtf8(reader);
    if (reader.remaining() >= 4) {
      reader.u32();
    }
    return new ChestOpenRequest(sectorId, chestId, "", 0);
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
