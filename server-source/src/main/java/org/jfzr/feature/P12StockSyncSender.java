/* 【模块职责】在 P12 写事务提交后向在线会话推送金币、60812 背包槽位与角色经验等级更新。
 * 【上游入口与下游输出】由 P12WaveRouter.tryHandle 调用，读取最新库存并通过 BackpackSender、GoldSender 与 ProgressionSync 发包。
 * 【线程模型与不变量】仅在写事务提交后执行只读查询并下发协议帧，不修改数据库状态。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 60812 或 9317 同步时对照 TownShopSync、ProgressionSync 并运行回归。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.combat.SkillBlessings;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.economy.TradeModels;
import org.jfzr.game.GameContext;
import org.jfzr.game.TownTravelSync;
import org.jfzr.protocol.ActorEquipmentStatusSync;
import org.jfzr.protocol.ClassPromotionSync;
import org.jfzr.protocol.EquipmentSync;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.ProgressionSync;
import org.jfzr.protocol.QuickSlotBuilder;
import org.jfzr.session.Session;

final class P12StockSyncSender {
  private P12StockSyncSender() {}

  static final class PostCommitSync {
    private boolean walletDirty;
    private boolean cashDirty;
    private final List<P12StockSaveBridge.InventorySlotSync> syncedSlots = new ArrayList<>();
    private final List<FeatureDb.InventoryChange> acquiredItems = new ArrayList<>();
    private CharacterProgressionDao.Change progressionChange;
    private P12StockSaveBridge.VillageTravelSync villageTravel;
    private long equipStatusRefreshTargetId;
    private P12StockSaveBridge.SkillTabSync skillTabSync;

    void collect(Map<String, Object> overrides) {
      if (overrides == null) {
        return;
      }
      if (Boolean.TRUE.equals(overrides.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY))) {
        walletDirty = true;
      }
      if (Boolean.TRUE.equals(overrides.get(P12StockSaveBridge.STOCK_CASH_SYNC_KEY))) {
        cashDirty = true;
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
      if (overrides.get(P12StockSaveBridge.TELEPORT_VILLAGE_SYNC_KEY)
          instanceof P12StockSaveBridge.VillageTravelSync travel) {
        villageTravel = travel;
      }
      if (overrides.get(P12StockSaveBridge.SKILL_TAB_SYNC_KEY)
          instanceof P12StockSaveBridge.SkillTabSync tabSync) {
        skillTabSync = tabSync;
      }
      collectEquipStatusRefresh(overrides.get(P12StockSaveBridge.STOCK_EQUIP_STATUS_REFRESH_KEY));
    }

    private void collectEquipStatusRefresh(Object refreshFlag) {
      if (refreshFlag instanceof Number targetId && targetId.longValue() > 0L) {
        equipStatusRefreshTargetId = targetId.longValue();
      } else if (Boolean.TRUE.equals(refreshFlag)) {
        equipStatusRefreshTargetId = -1L;
      }
    }

    void flush(GameContext context, Session clientSession) {
      syncAfterCommit(context, clientSession, walletDirty, cashDirty, syncedSlots);
      if (!acquiredItems.isEmpty()) {
        P12WaveHandlers.syncStockAssets(context, clientSession, false, acquiredItems);
      }
      if (progressionChange != null && clientSession.characterId() > 0) {
        ProgressionSync.publish(context, clientSession, progressionChange);
      }
      if (equipStatusRefreshTargetId != 0L && context != null && clientSession != null
          && clientSession.characterId() > 0) {
        refreshEquippedStatus(context, clientSession, equipStatusRefreshTargetId);
      }
      if (skillTabSync != null && context != null && clientSession != null
          && clientSession.characterId() > 0) {
        publishSkillTabRefresh(context, clientSession, skillTabSync);
      }
      if (villageTravel != null && context != null && clientSession != null) {
        TownTravelSync.completeVillageTravel(
            context, clientSession, villageTravel.targetVillage(), villageTravel.startingSector());
      }
    }
  }

  record ActiveSkillSnapshot(
      Map<String, Integer> skills, Map<Integer, String> quickSlots, int skillPoints) {}

  static ActiveSkillSnapshot readActiveSkillSnapshot(Connection connection, int characterId)
      throws SQLException {
    Map<String, Integer> skills = new LinkedHashMap<>();
    Map<Integer, String> quickSlots = new LinkedHashMap<>();
    if (TradeModels.tableExists(connection, "character_skill")) {
      String sql =
          "SELECT skill_id, level, slot_order FROM character_skill"
              + " WHERE character_id = ? ORDER BY skill_id";
      try (PreparedStatement stmt = connection.prepareStatement(sql)) {
        stmt.setInt(1, characterId);
        try (ResultSet rows = stmt.executeQuery()) {
          while (rows.next()) {
            String skillId = rows.getString(1);
            skills.put(skillId, rows.getInt(2));
            int slot = rows.getInt(3);
            if (!rows.wasNull() && slot >= 1) {
              quickSlots.put(slot, skillId);
            }
          }
        }
      }
    }
    int sp = 0;
    if (TradeModels.tableExists(connection, "character_progression")) {
      try (PreparedStatement stmt =
          connection.prepareStatement(
              "SELECT skill_points FROM character_progression WHERE character_id = ?")) {
        stmt.setInt(1, characterId);
        try (ResultSet rows = stmt.executeQuery()) {
          if (rows.next()) {
            sp = Math.max(0, rows.getInt(1));
          }
        }
      }
    }
    return new ActiveSkillSnapshot(skills, quickSlots, sp);
  }

  static P12StockSaveBridge.SkillTabSync buildSkillTabSync(
      int newTab, ActiveSkillSnapshot before, ActiveSkillSnapshot after) {
    Set<String> removedSkills = new LinkedHashSet<>();
    for (String skillId : before.skills().keySet()) {
      if (!after.skills().containsKey(skillId)) {
        removedSkills.add(skillId);
      }
    }
    Set<Integer> clearedSlots = new LinkedHashSet<>();
    for (Integer slot : before.quickSlots().keySet()) {
      if (!after.quickSlots().containsKey(slot)) {
        clearedSlots.add(slot);
      }
    }
    return new P12StockSaveBridge.SkillTabSync(
        newTab,
        before.skillPoints(),
        after.skillPoints(),
        removedSkills,
        after.skills(),
        clearedSlots,
        after.quickSlots());
  }

  private static void publishSkillTabRefresh(
      GameContext context, Session clientSession, P12StockSaveBridge.SkillTabSync sync) {
    int characterId = clientSession.characterId();
    SkillBlessings.clearForCharacter(characterId);
    int playerSerial = clientSession.playerSerial();
    for (String removedSkill : sync.removedSkills()) {
      context.sendPacket(
          clientSession,
          new Packet(
              6821,
              ClassPromotionSync.skillLevel(
                  context.database(), characterId, removedSkill, 0, playerSerial, sync.newTab())));
    }
    for (Map.Entry<String, Integer> entry : sync.activeSkills().entrySet()) {
      context.sendPacket(
          clientSession,
          new Packet(
              6821,
              ClassPromotionSync.skillLevel(
                  context.database(),
                  characterId,
                  entry.getKey(),
                  entry.getValue(),
                  playerSerial,
                  sync.newTab())));
    }
    for (int slot : sync.clearedQuickSlots()) {
      byte[] payload = QuickSlotBuilder.build(slot, QuickSlotBuilder.TYPE_SKILL, null);
      if (payload != null) {
        context.sendPacket(clientSession, new Packet(6267, payload));
      }
    }
    for (Map.Entry<Integer, String> entry : sync.activeQuickSlots().entrySet()) {
      byte[] payload = QuickSlotBuilder.build(entry.getKey(), QuickSlotBuilder.TYPE_SKILL, entry.getValue());
      if (payload != null) {
        context.sendPacket(clientSession, new Packet(6267, payload));
      }
    }
    CharacterDao.Character role = context.characters().findById((long) characterId);
    if (role != null) {
      context.sendRaw(
          clientSession,
          new Packet(
              9317,
              ProgressionSync.playerInfo(
                  role.name(), ProgressionSync.SP, sync.newSp(), sync.oldSp(), 0)));
    }
  }

  private static void refreshEquippedStatus(
      GameContext context, Session clientSession, long targetInstanceId) {
    EquipmentSnapshot snap = context.equipment().snapshot(clientSession.characterId());
    clientSession.equipmentSnapshot(snap);
    if (targetInstanceId > 0L && clientSession.playerSerial() != 0) {
      EquipmentSnapshot.Item worn = findWornItem(snap, targetInstanceId);
      var role = worn == null ? null : context.characters().findById(clientSession.characterId());
      if (worn != null && role != null) {
        context.sendPacket(
            clientSession,
            EquipmentSync.delta(snap, role.name(), clientSession.playerSerial(), worn.slot(), true));
        clientSession.equipmentPublishedRevision(snap.revision());
      }
    }
    ActorEquipmentStatusSync.publish(context, clientSession);
  }

  private static EquipmentSnapshot.Item findWornItem(EquipmentSnapshot snap, long instanceId) {
    if (snap == null) {
      return null;
    }
    for (EquipmentSnapshot.Item item : snap.items()) {
      if (item.inventoryId() == instanceId) {
        return item;
      }
    }
    return null;
  }

  static void syncAfterCommit(
      GameContext context,
      Session clientSession,
      boolean walletDirty,
      List<P12StockSaveBridge.InventorySlotSync> syncedSlots) {
    syncAfterCommit(context, clientSession, walletDirty, false, syncedSlots);
  }

  static void syncAfterCommit(
      GameContext context,
      Session clientSession,
      boolean walletDirty,
      boolean cashDirty,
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
    if (cashDirty) {
      sendCashInfo(context, clientSession);
    }
  }

  static void sendCashInfo(GameContext context, Session clientSession) {
    if (context == null || clientSession == null) {
      return;
    }
    long accountId = clientSession.accountId();
    if (accountId <= 0L && clientSession.characterId() > 0) {
      CharacterDao.Character character =
          context.characters().findById((long) clientSession.characterId());
      if (character != null) {
        accountId = character.accountId();
      }
    }
    if (accountId <= 0L) {
      return;
    }
    FeatureDb featureDb = new FeatureDb(context.database());
    int cashPoint = featureDb.cashPoint(accountId);
    int boundCashPoint = featureDb.boundCashPoint(accountId);
    context.sendPacket(
        clientSession,
        new Packet(FeaturePackets.OP_CASH_INFO, FeaturePackets.cashInfo(cashPoint, boundCashPoint)));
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
