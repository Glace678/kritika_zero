/* 【模块职责】在 P12 股票写事务提交后向在线会话推送金币余额与 60812 背包槽位更新。
 * 【上游入口与下游输出】由 P12WaveRouter.tryHandle 调用，读取最新库存并通过 BackpackSender 与 GoldSender 发包。
 * 【线程模型与不变量】仅在写事务提交后执行只读查询并下发协议帧，不修改数据库状态。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 60812 包编码时对照 TownShopSync.sendSoldSlot 并运行回归。
 */

package org.jfzr.feature;

import java.util.List;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

final class P12StockSyncSender {
  private P12StockSyncSender() {}

  static void syncAfterCommit(
      GameContext context,
      Session clientSession,
      boolean walletDirty,
      List<P12StockSaveBridge.InventorySlotSync> syncedSlots) {
    if (!syncedSlots.isEmpty() && clientSession.characterId() > 0) {
      List<FeatureDb.InvRow> rows =
          new FeatureDb(context.database()).inventory(clientSession.characterId());
      for (P12StockSaveBridge.InventorySlotSync slot : syncedSlots) {
        sendSlot(context, clientSession, rows, slot);
      }
    }
    if (walletDirty) {
      GoldSender.sendVerbatim(context, clientSession);
    }
  }

  private static void sendSlot(
      GameContext context,
      Session clientSession,
      List<FeatureDb.InvRow> rows,
      P12StockSaveBridge.InventorySlotSync slot) {
    FeatureDb.InvRow current = findUnequipped(rows, slot.tab(), slot.slot());
    if (slot.acquiredDelta() > 0) {
      if (current != null) {
        byte[] acquired =
            BackpackSender.buildAcquired(
                new FeatureDb.InventoryChange(current, slot.acquiredDelta()));
        context.sendPacket(clientSession, new Packet(60812, acquired));
      }
      return;
    }
    byte[] update =
        current == null
            ? BackpackSender.buildEmpty(slot.tab(), slot.slot())
            : BackpackSender.buildDefinition(current, current.count());
    context.sendPacket(clientSession, new Packet(60812, update));
  }

  private static FeatureDb.InvRow findUnequipped(List<FeatureDb.InvRow> rows, int tab, int slot) {
    for (FeatureDb.InvRow row : rows) {
      if (!row.equipped() && row.tab() == tab && row.slot() == slot) {
        return row;
      }
    }
    return null;
  }
}
