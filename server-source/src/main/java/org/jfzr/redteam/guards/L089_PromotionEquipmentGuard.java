/* 【模块职责】转职跨职业普通装备与 P3 时装事务内自动卸载、读侧职业白名单过滤及会话装备快照刷新。
 * 【上游入口与下游输出】供 CharacterPromotionDao、Phase3Gear 与 ClassPromotionSync 单行接入，读写原装备/背包表并同步会话。
 * 【线程模型与不变量】复用调用方 Connection 与外层 SQLite 事务边界，绝不自启事务；背包满载时抛错触发外层回滚，零丢物。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 python3 server-source/build.py 与 L089_ClassChangeSkillResetRaceTest 核验。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.BackpackSender;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.Phase3Gear;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.EquipmentSync;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.util.SlotKey;

public final class L089_PromotionEquipmentGuard {
  private static final int PACKET_SET_ITEM = 60812;

  private L089_PromotionEquipmentGuard() {}

  public record UnequippedItem(
      long instanceId, String sourceSlot, int bagTab, int bagSlot, String itemId) {}

  public record UnequipSummary(
      List<UnequippedItem> basicItems, List<UnequippedItem> p3Items) {
    public UnequipSummary {
      basicItems = List.copyOf(basicItems);
      p3Items = List.copyOf(p3Items);
    }

    public int totalUnequipped() {
      return basicItems.size() + p3Items.size();
    }
  }

  private record BasicCandidate(long instanceId, String slot, String itemId, String category) {}

  private record WornCandidate(
      int tab, int slot, long instanceId, String itemId, String category) {}

  /**
   * 在转职外层事务内卸载与目标职业不兼容的普通装备和 P3 时装。
   * 任意不兼容物品在目标背包页找不到空槽时抛出异常，由外层事务整体回滚。
   */
  public static UnequipSummary unequipIncompatibleGear(
      Connection db, long characterId, int targetClassType) throws Exception {
    if (db == null || characterId <= 0L) {
      throw new IllegalArgumentException("Invalid connection or characterId for promotion guard");
    }
    Set<String> allowed = readAllowedCategoriesByClassType(db, targetClassType);
    Map<Integer, Set<Integer>> occupiedByTab = new HashMap<>();
    List<UnequippedItem> basicReturned =
        unequipIncompatibleBasic(db, characterId, allowed, occupiedByTab);
    List<UnequippedItem> p3Returned =
        unequipIncompatibleP3(db, characterId, allowed, occupiedByTab);
    return new UnequipSummary(basicReturned, p3Returned);
  }

  /**
   * P3 时装读侧职业白名单过滤，阻断 Phase3Gear.bonuses 计算前职业残留时装属性与套装加成。
   */
  public static List<Phase3Gear.Worn> filterCompatibleWorn(
      Connection connection, long characterId, List<Phase3Gear.Worn> wornList) throws SQLException {
    if (wornList == null || wornList.isEmpty()) {
      return List.of();
    }
    if (connection == null || characterId <= 0L) {
      return List.of();
    }
    Set<String> allowed = readAllowedCategoriesByCharacter(connection, characterId);
    if (allowed == null) {
      return List.of();
    }
    List<Phase3Gear.Worn> compatible = new ArrayList<>(wornList.size());
    String sql = "SELECT EquipInfo_EquipCategory FROM ItemInfo WHERE row_id=? AND Id=? LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      for (Phase3Gear.Worn worn : wornList) {
        String category = readItemCategory(query, worn.row(), worn.id());
        if (isCategoryAllowed(allowed, category)) {
          compatible.add(worn);
        }
      }
    }
    return List.copyOf(compatible);
  }

  /**
   * 在转职同步推包前刷新会话装备快照，并下发变更后的背包槽与装备差异包。
   */
  public static EquipmentSnapshot refreshSessionEquipment(
      GameContext gameContext, Session clientSession, CharacterDao.Character character) {
    if (gameContext == null || clientSession == null || character == null) {
      return null;
    }
    EquipmentSnapshot previous = clientSession.equipmentSnapshot();
    EquipmentSnapshot refreshed = gameContext.equipment().snapshot(character.id());
    clientSession.equipmentSnapshot(refreshed);
    clientSession.equipmentPublishedRevision(refreshed.revision());
    if (previous != null) {
      publishUnequippedDeltas(gameContext, clientSession, character, previous, refreshed);
    }
    return refreshed;
  }

  private static List<UnequippedItem> unequipIncompatibleBasic(
      Connection db,
      long characterId,
      Set<String> allowed,
      Map<Integer, Set<Integer>> occupiedByTab)
      throws Exception {
    List<BasicCandidate> candidates = listIncompatibleBasic(db, characterId, allowed);
    if (candidates.isEmpty()) {
      return List.of();
    }
    int equipBagTab = resolveBagTab(db, "EQUIPMENT_TAB", "ROLE");
    int capacity = InventoryCapacityDao.capacity(db, characterId, equipBagTab);
    List<UnequippedItem> returned = new ArrayList<>(candidates.size());
    for (BasicCandidate item : candidates) {
      int freeSlot = allocateFreeSlot(db, characterId, equipBagTab, capacity, occupiedByTab);
      if (freeSlot < 0) {
        throw new IllegalStateException(
            "Insufficient inventory capacity in EQUIPMENT_TAB for promotion unequip: character="
                + characterId + " instance=" + item.instanceId());
      }
      removeBasicEquipmentRow(db, characterId, item.slot(), item.instanceId());
      returnInventoryToBag(db, characterId, item.instanceId(), equipBagTab, freeSlot);
      returned.add(
          new UnequippedItem(item.instanceId(), item.slot(), equipBagTab, freeSlot, item.itemId()));
    }
    return returned;
  }

  private static List<UnequippedItem> unequipIncompatibleP3(
      Connection db,
      long characterId,
      Set<String> allowed,
      Map<Integer, Set<Integer>> occupiedByTab)
      throws Exception {
    if (!TradeModels.tableExists(db, "p3_worn")) {
      return List.of();
    }
    List<WornCandidate> candidates = listIncompatibleP3(db, characterId, allowed);
    if (candidates.isEmpty()) {
      return List.of();
    }
    List<UnequippedItem> returned = new ArrayList<>(candidates.size());
    for (WornCandidate item : candidates) {
      String bagCode = item.tab() == 3 ? "PET_TAB" : "AVATAR_TAB";
      String bagScope = item.tab() == 3 ? "PET" : "AVATAR";
      int bagTab = resolveBagTab(db, bagCode, bagScope);
      int capacity = InventoryCapacityDao.capacity(db, characterId, bagTab);
      int freeSlot = allocateFreeSlot(db, characterId, bagTab, capacity, occupiedByTab);
      if (freeSlot < 0) {
        throw new IllegalStateException(
            "Insufficient inventory capacity in " + bagCode + " for promotion unequip: character="
                + characterId + " instance=" + item.instanceId());
      }
      removeP3WornRow(db, characterId, item.tab(), item.slot(), item.instanceId());
      returnInventoryToBag(db, characterId, item.instanceId(), bagTab, freeSlot);
      String slotTag = "P3:" + item.tab() + ":" + item.slot();
      returned.add(
          new UnequippedItem(item.instanceId(), slotTag, bagTab, freeSlot, item.itemId()));
    }
    return returned;
  }

  private static List<BasicCandidate> listIncompatibleBasic(
      Connection db, long characterId, Set<String> allowed) throws SQLException {
    String sql =
        "SELECT e.instance_id,e.slot,v.item_id,i.EquipInfo_EquipCategory"
            + " FROM character_equipment e"
            + " JOIN character_inventory v ON v.id=e.instance_id"
            + " AND v.character_id=e.character_id AND v.equipped=1"
            + " JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id"
            + " WHERE e.character_id=? ORDER BY e.slot";
    List<BasicCandidate> result = new ArrayList<>();
    try (PreparedStatement query = db.prepareStatement(sql)) {
      query.setLong(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          String category = rows.getString(4);
          if (!isCategoryAllowed(allowed, category)) {
            result.add(new BasicCandidate(
                rows.getLong(1), rows.getString(2), rows.getString(3), category));
          }
        }
      }
    }
    return result;
  }

  private static List<WornCandidate> listIncompatibleP3(
      Connection db, long characterId, Set<String> allowed) throws SQLException {
    String sql =
        "SELECT f.tab,f.slot,f.instance,v.item_id,i.EquipInfo_EquipCategory"
            + " FROM p3_worn f"
            + " JOIN character_inventory v ON v.id=f.instance"
            + " AND v.character_id=f.character_id AND v.equipped=1"
            + " JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id"
            + " WHERE f.character_id=? ORDER BY f.tab,f.slot";
    List<WornCandidate> result = new ArrayList<>();
    try (PreparedStatement query = db.prepareStatement(sql)) {
      query.setLong(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          String category = rows.getString(5);
          if (!isCategoryAllowed(allowed, category)) {
            result.add(new WornCandidate(
                rows.getInt(1), rows.getInt(2), rows.getLong(3), rows.getString(4), category));
          }
        }
      }
    }
    return result;
  }

  private static void removeBasicEquipmentRow(
      Connection db, long characterId, String slot, long instanceId) throws SQLException {
    String sql = "DELETE FROM character_equipment WHERE character_id=? AND slot=? AND instance_id=?";
    try (PreparedStatement delete = db.prepareStatement(sql)) {
      delete.setLong(1, characterId);
      delete.setString(2, slot);
      delete.setLong(3, instanceId);
      if (delete.executeUpdate() != 1) {
        throw new SQLException("Basic equipment row changed during promotion unequip");
      }
    }
  }

  private static void removeP3WornRow(
      Connection db, long characterId, int tab, int slot, long instanceId) throws SQLException {
    String sql = "DELETE FROM p3_worn WHERE character_id=? AND tab=? AND slot=? AND instance=?";
    try (PreparedStatement delete = db.prepareStatement(sql)) {
      delete.setLong(1, characterId);
      delete.setInt(2, tab);
      delete.setInt(3, slot);
      delete.setLong(4, instanceId);
      if (delete.executeUpdate() != 1) {
        throw new SQLException("P3 worn row changed during promotion unequip");
      }
    }
  }

  private static void returnInventoryToBag(
      Connection db, long characterId, long instanceId, int bagTab, int bagSlot)
      throws SQLException {
    String sql =
        "UPDATE character_inventory SET equipped=0,tab=?,slot_index=?,slot_key=?"
            + " WHERE id=? AND character_id=? AND equipped=1";
    try (PreparedStatement update = db.prepareStatement(sql)) {
      update.setInt(1, bagTab);
      update.setInt(2, bagSlot);
      update.setInt(3, SlotKey.of(bagSlot));
      update.setLong(4, instanceId);
      update.setLong(5, characterId);
      if (update.executeUpdate() != 1) {
        throw new SQLException("Equipped inventory instance missing during promotion unequip");
      }
    }
  }

  private static int resolveBagTab(Connection db, String code, String scope) throws SQLException {
    String sql = "SELECT tab_value FROM inventory_tab_map WHERE code=? AND scope=? LIMIT 1";
    try (PreparedStatement query = db.prepareStatement(sql)) {
      query.setString(1, code);
      query.setString(2, scope);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("Absent inventory tab mapping: " + code + "/" + scope);
        }
        return rows.getInt(1);
      }
    }
  }

  private static int allocateFreeSlot(
      Connection db,
      long characterId,
      int bagTab,
      int capacity,
      Map<Integer, Set<Integer>> occupiedByTab)
      throws SQLException {
    Set<Integer> occupied = occupiedByTab.get(bagTab);
    if (occupied == null) {
      occupied = readOccupiedSlots(db, characterId, bagTab);
      occupiedByTab.put(bagTab, occupied);
    }
    for (int slot = 0; slot < capacity; slot++) {
      if (occupied.add(slot)) {
        return slot;
      }
    }
    return -1;
  }

  private static Set<Integer> readOccupiedSlots(Connection db, long characterId, int bagTab)
      throws SQLException {
    String sql =
        "SELECT slot_index FROM character_inventory"
            + " WHERE character_id=? AND tab=? AND equipped=0 AND slot_index>=0";
    Set<Integer> occupied = new HashSet<>();
    try (PreparedStatement query = db.prepareStatement(sql)) {
      query.setLong(1, characterId);
      query.setInt(2, bagTab);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          occupied.add(rows.getInt(1));
        }
      }
    }
    return occupied;
  }

  private static Set<String> readAllowedCategoriesByClassType(Connection db, int classType)
      throws SQLException {
    String sql =
        "SELECT EquipCategories FROM ClassInfo WHERE CAST(ClassType AS INTEGER)=?"
            + " ORDER BY row_id LIMIT 1";
    try (PreparedStatement query = db.prepareStatement(sql)) {
      query.setInt(1, classType);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("Unknown target class type in ClassInfo: " + classType);
        }
        return parseCategories(rows.getString(1));
      }
    }
  }

  private static Set<String> readAllowedCategoriesByCharacter(Connection db, long characterId)
      throws SQLException {
    String sql =
        "SELECT cl.EquipCategories FROM game_character ch"
            + " JOIN ClassInfo cl ON CAST(cl.ClassType AS INTEGER)=ch.class_id"
            + " WHERE ch.id=? ORDER BY cl.row_id LIMIT 1";
    try (PreparedStatement query = db.prepareStatement(sql)) {
      query.setLong(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return parseCategories(rows.getString(1));
      }
    }
  }

  private static String readItemCategory(PreparedStatement query, long rowId, String itemId)
      throws SQLException {
    query.setLong(1, rowId);
    query.setString(2, itemId);
    try (ResultSet rows = query.executeQuery()) {
      return rows.next() ? rows.getString(1) : null;
    }
  }

  private static Set<String> parseCategories(String raw) {
    if (raw == null || raw.isBlank()) {
      return Set.of();
    }
    Set<String> allowed = new HashSet<>();
    for (String token : raw.split("\\|")) {
      String trimmed = token.trim();
      if (!trimmed.isEmpty()) {
        allowed.add(trimmed);
      }
    }
    return Set.copyOf(allowed);
  }

  private static boolean isCategoryAllowed(Set<String> allowed, String category) {
    if (category == null || category.isBlank()) {
      return true;
    }
    return allowed.contains(category.trim());
  }

  private static void publishUnequippedDeltas(
      GameContext gameContext,
      Session clientSession,
      CharacterDao.Character character,
      EquipmentSnapshot previous,
      EquipmentSnapshot refreshed) {
    List<EquipmentSnapshot.Item> removed = new ArrayList<>();
    for (EquipmentSnapshot.Item oldItem : previous.items()) {
      EquipmentSnapshot.Item currentItem = refreshed.item(oldItem.slot());
      if (currentItem == null || currentItem.inventoryId() != oldItem.inventoryId()) {
        removed.add(oldItem);
      }
    }
    if (removed.isEmpty()) {
      return;
    }
    sendReturnedBagDefinitions(gameContext, clientSession, character.id(), removed);
    if (clientSession.playerSerial() == 0) {
      return;
    }
    for (EquipmentSnapshot.Item oldItem : removed) {
      gameContext.sendPacket(
          clientSession,
          EquipmentSync.delta(
              refreshed, character.name(), clientSession.playerSerial(), oldItem.slot(), false));
    }
  }

  private static void sendReturnedBagDefinitions(
      GameContext gameContext,
      Session clientSession,
      long characterId,
      List<EquipmentSnapshot.Item> removed) {
    String sql =
        "SELECT id,tab,slot_index,item_row_id,item_id,stack_count,option_choice"
            + " FROM character_inventory"
            + " WHERE id=? AND character_id=? AND equipped=0 AND slot_index>=0 LIMIT 1";
    try (Connection connection = gameContext.database().open();
        PreparedStatement query = connection.prepareStatement(sql)) {
      for (EquipmentSnapshot.Item item : removed) {
        sendSingleBagDefinition(gameContext, clientSession, connection, query, characterId, item);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Sync unequipped promotion inventory failed", failure);
    }
  }

  private static void sendSingleBagDefinition(
      GameContext gameContext,
      Session clientSession,
      Connection connection,
      PreparedStatement query,
      long characterId,
      EquipmentSnapshot.Item item)
      throws SQLException {
    query.setLong(1, item.inventoryId());
    query.setLong(2, characterId);
    try (ResultSet rows = query.executeQuery()) {
      if (!rows.next()) {
        return;
      }
      FeatureDb.InvRow bagRow =
          new FeatureDb.InvRow(
              rows.getLong(1),
              rows.getInt(3),
              rows.getInt(2),
              rows.getLong(4),
              rows.getString(5),
              rows.getInt(6),
              false,
              rows.getString(7));
      byte[] payload = BackpackSender.buildCommittedDefinition(connection, bagRow);
      gameContext.sendPacket(clientSession, new Packet(PACKET_SET_ITEM, payload));
    }
  }
}
