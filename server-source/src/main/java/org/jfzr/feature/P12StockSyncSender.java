/* 【模块职责】在 P12 写事务提交后向在线会话推送金币、60812 背包槽位与角色经验等级更新。
 * 【上游入口与下游输出】由 P12WaveRouter.tryHandle 调用，读取最新库存并通过 BackpackSender、GoldSender 与 ProgressionSync 发包。
 * 【线程模型与不变量】仅在写事务提交后执行只读查询并下发协议帧，不修改数据库状态。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 60812 或 9317 同步时对照 TownShopSync、ProgressionSync 并运行回归。
 */

package org.jfzr.feature;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.economy.RebuyWire;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.ProgressionSync;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class P12StockSyncSender {
  private static final Logger log = LoggerFactory.getLogger(P12StockSyncSender.class);

  private P12StockSyncSender() {}

  static final class PostCommitSync {
    private boolean walletDirty;
    private final List<P12StockSaveBridge.InventorySlotSync> syncedSlots = new ArrayList<>();
    private final List<FeatureDb.InventoryChange> acquiredItems = new ArrayList<>();
    private CharacterProgressionDao.Change progressionChange;
    private String rebuyVendor;

    void collect(Map<String, Object> overrides) {
      if (overrides == null) {
        return;
      }
      if (Boolean.TRUE.equals(overrides.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY))) {
        walletDirty = true;
      }
      if (overrides.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY) instanceof List<?> slots) {
        for (Object entry : slots) {
          if (entry instanceof P12StockSaveBridge.InventorySlotSync slotSync) {
            syncedSlots.add(slotSync);
          }
        }
      }
      if (overrides.get(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY) instanceof List<?> items) {
        for (Object entry : items) {
          if (entry instanceof FeatureDb.InventoryChange change) {
            acquiredItems.add(change);
          }
        }
      }
      if (overrides.get(P12StockSaveBridge.PROGRESSION_SYNC_KEY)
          instanceof CharacterProgressionDao.Change change
          && change.applied()) {
        progressionChange = change;
      }
      if (overrides.get(P12StockSaveBridge.STOCK_REBUY_VENDOR_SYNC_KEY) instanceof String vendor
          && !vendor.isBlank()) {
        rebuyVendor = vendor;
      }
    }

    void flush(GameContext context, Session clientSession) {
      syncAfterCommit(context, clientSession, walletDirty, syncedSlots);
      publishRebuyAfterCommit(context, clientSession, rebuyVendor);
      if (!acquiredItems.isEmpty()) {
        P12WaveHandlers.syncStockAssets(context, clientSession, false, acquiredItems);
      }
      if (progressionChange != null && clientSession.characterId() > 0) {
        ProgressionSync.publish(context, clientSession, progressionChange);
      }
    }
  }

  private static void publishRebuyAfterCommit(
      GameContext context, Session clientSession, String rebuyVendor) {
    if (rebuyVendor == null
        || rebuyVendor.isBlank()
        || !context.database().solo().enabled()) {
      return;
    }
    try {
      RebuyWire.publish(context, clientSession, rebuyVendor);
    } catch (SQLException | IllegalArgumentException failure) {
      log.error(
          "Failed to publish 0x1561 rebuy list for character {} vendor {}",
          clientSession.characterId(),
          rebuyVendor,
          failure);
    }
  }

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
