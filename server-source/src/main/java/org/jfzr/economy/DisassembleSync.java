// 【模块职责】核对原生分解请求中的背包选择并发布清空和产物。
// 【上游入口与下游输出】路由交给 DisassembleService；角色库存提供槽位、物品和品质核对。
// 【线程模型与不变量】只处理当前角色选择，已装备项不能用客户端声明替代数据库状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】改选择编码须验证重复槽和所有权，不绕过服务事务。

package org.jfzr.economy;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.game.GameContext;
import org.jfzr.game.QuestSync;
import org.jfzr.feature.*;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.session.Session;

/**
 * Application entry point for a verified local UI selector. Never derive item identity or a grant
 * from client data.
 */
public final class DisassembleSync {
  private static final Map<GameContext, SalvageFormulas> FORMULAS = new WeakHashMap<>();

  private static synchronized SalvageFormulas readFormulas(GameContext ctx) throws IOException {
    var existing = FORMULAS.get(ctx);
    if (existing != null) {
      return existing;
    }

    var built = new SalvageFormulas(Path.of(ctx.config().effectiveResourceRoot()));
    FORMULAS.put(ctx, built);
    return built;
  }

  public static DisassembleService.Result apply(
      GameContext ctx, Session clientSession, List<DisassembleService.Slot> slots)
      throws Exception {
    int owner = EconomySession.owner(ctx, clientSession, true);
    var result = applyAndPublishBag(ctx, clientSession, owner, slots, false);
    publishQuestProgress(ctx, clientSession, owner, result);
    return result;
  }

  private static DisassembleService.Result applyAndPublishBag(
      GameContext ctx, Session clientSession, int owner, List<DisassembleService.Slot> slots, boolean pet)
      throws Exception {
    var service = new DisassembleService(ctx.database(), readFormulas(ctx), ThreadLocalRandom.current());
    DisassembleService.Result result;
    if (pet) {
      result = service.executePet(owner, slots);
    } else {
      result = service.execute(owner, slots);
    }
    if (EconomySession.same(clientSession, owner)) {
      for (var loc : result.removed()) {
        ctx.sendPacket(
            clientSession, new Packet(60812, BackpackSender.buildEmpty(loc.tab(), loc.index())));
      }

      EconomySession.grants(ctx, clientSession, result.grants());
      GoldSender.send(ctx, clientSession, result.wallet());
    }
    return result;
  }

  /**
   * Native 0x6F6B -> 0x4BD5 + 0xBDF0 handler (exact JFZR.exe ItemTransformSystem state machine).
   */
  public static DisassembleService.Result applyNative(
      GameContext ctx, Session clientSession, Phase8EconomyCodec.DisassemblyRequest req)
      throws Exception {
    boolean pet = req.disassemblyType() == Phase8EconomyCodec.DISASSEMBLY_PET
        && Boolean.getBoolean("jfzr.p14.nativePetDisassembly");
    if (!pet && req.disassemblyType() != Phase8EconomyCodec.DISASSEMBLY_EQUIPMENT) {
      throw new IllegalArgumentException("Unsupported native disassembly type");
    }
    if (pet && req.items().stream().anyMatch(item -> item.stackCount() != 1)) {
      throw new IllegalArgumentException("Pet selection must contain single items");
    }
    int owner = EconomySession.owner(ctx, clientSession, true);
    // Capture labels before deletion so the individual result still describes the selected item.
    var labels = itemLabels(ctx, owner);
    var slots = req.items().stream()
        .map(item -> new DisassembleService.Slot(item.tabCategory(), item.slotIndex()))
        .toList();
    var result = applyAndPublishBag(ctx, clientSession, owner, slots, pet);
    if (EconomySession.same(clientSession, owner)) {
      publishNativeResult(ctx, clientSession, req.disassemblyType(), slots, labels, result);
    }
    if (!pet) {
      publishQuestProgress(ctx, clientSession, owner, result);
    }
    return result;
  }

  private record ItemLabel(String id, String grade) {}

  private static Map<DisassembleService.Slot, ItemLabel> itemLabels(GameContext ctx, int owner)
      throws java.sql.SQLException {
    var labels = new HashMap<DisassembleService.Slot, ItemLabel>();
    String sql = "SELECT tab,slot_index,item_id,COALESCE(grade,'') FROM character_inventory "
        + "WHERE character_id=? AND equipped=0";
    try (var connection = ctx.database().open(); var query = connection.prepareStatement(sql)) {
      query.setLong(1, owner);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          labels.put(new DisassembleService.Slot(rows.getInt(1), rows.getInt(2)),
              new ItemLabel(Objects.toString(rows.getString(3), ""),
                  Objects.toString(rows.getString(4), "")));
        }
      }
    }
    return labels;
  }

  private static void publishNativeResult(GameContext ctx, Session session, int type,
      List<DisassembleService.Slot> slots, Map<DisassembleService.Slot, ItemLabel> labels,
      DisassembleService.Result result) {
    var totals = new LinkedHashMap<String, Integer>();
    for (var grant : result.grants()) {
      totals.merge(grant.item().itemId(), grant.added(), Math::addExact);
    }
    var yields = totals.entrySet().stream()
        .map(entry -> new Phase8EconomyCodec.DisassemblyYield(entry.getKey(), entry.getValue()))
        .toList();
    var each = new ArrayList<Phase8EconomyCodec.DisassemblyEach>();
    var indices = new ArrayList<Integer>();
    for (int i = 0; i < slots.size(); i++) {
      var slot = slots.get(i);
      indices.add(slot.index());
      var label = labels.getOrDefault(slot, new ItemLabel("", ""));
      each.add(new Phase8EconomyCodec.DisassemblyEach(
          label.id(), 1, label.grade(), i == 0 ? yields : List.of()));
    }
    ctx.sendPacket(session, Phase8EconomyCodec.disassemblyResult(0, yields, each, type, indices));
    ctx.sendPacket(session, Phase8EconomyCodec.disassemblyFinished(true));
  }

  private static void publishQuestProgress(
      GameContext ctx, Session session, int owner, DisassembleService.Result result) {
    if (!EconomySession.same(session, owner)) {
      return;
    }
    Set<String> grantedItems = new HashSet<>();
    for (var grant : result.grants()) {
      if (grant.added() > 0) {
        grantedItems.add(grant.item().itemId());
      }
    }
    if (!grantedItems.isEmpty()) {
      new QuestSync(ctx).publishInventoryQuestChanges(session, owner, grantedItems);
    }
  }

  private DisassembleSync() {}
}
