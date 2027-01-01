// 【模块职责】维护原装备标签映射和状态修订追踪。
// 【上游入口与下游输出】FeatureSchema 安装相关结构，RoleListBuilder、GameBatch 与 PlayerStatusCalculator 读取。
// 【线程模型与不变量】装备状态变动由 SQLite 触发器推进修订；投影不是新装备。
// 【安全修改指南（供人类与轻量 AI 阅读）】改标签或触发器后覆盖穿脱、洗练和角色隔离。

package org.jfzr.feature;

import java.sql.*;
import java.util.*;
import java.util.regex.Pattern;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.protocol.EquipmentActionCodec;
import org.jfzr.util.SlotKey;

/** Separate native wear tabs: do not alias avatar HEAD with the BASIC helmet or the pet bag. */
public final class Phase3Gear {
  private Phase3Gear() {}

  // Per-tab slot initializer from the pinned client: not the global EquipPart enum.
  private static final List<String> AVATAR =
      List.of(
          "FACE",
          "HEAD",
          "UPPERACC",
          "HAND",
          "UPPER",
          "BACK",
          "FOOT",
          "LOWER",
          "LOWERACC",
          "EVENT",
          "EVENT",
          "EVENT",
          "EVENT",
          "EVENT_WEAPON",
          "FOOTPRINT");
  private static final Pattern LEVEL = Pattern.compile("\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\)");

  public static boolean supports(String tab) {
    return "AVATAR".equals(tab) || "AVATAR_LOOK".equals(tab) || "PET".equals(tab);
  }

  public static int tab(String name) {
    return switch (name) {
      case "AVATAR" -> 1;
      case "AVATAR_LOOK" -> 2;
      case "PET" -> 3;
      default -> throw new IllegalArgumentException("Unknown wear tab");
    };
  }

  static String part(int tab, int slot) {
    if ((tab == 1 || tab == 2) && slot >= 0 && slot < AVATAR.size()) {
      return AVATAR.get(slot);
    }

    if (tab == 3 && slot == 0) {
      return "PET";
    }
    // only the proven primary active pet slot
    throw new IllegalArgumentException("Unsupported wear slot");
  }

  static void schema(Connection connection) throws SQLException {
    GearRevisionSchema.schema(connection);
  }

  static void revisions(Connection connection) throws SQLException {
    GearRevisionSchema.revisions(connection);
  }

  public record Revision(long sequence, int vipPoints, String expiry, boolean active) {}

  public static Revision revision(Database database, long cid) throws SQLException {
    try (var connection = database.open()) {
      boolean hasRev = org.jfzr.economy.TradeModels.tableExists(connection, "p3_status_revision");
      boolean hasVip = org.jfzr.economy.TradeModels.tableExists(connection, "account_vip");
      if (!hasRev || !hasVip) {
        try (var find = connection.prepareStatement("SELECT 1 FROM game_character WHERE id=?")) {
          find.setLong(1, cid);
          try (var rs = find.executeQuery()) {
            return rs.next() ? new Revision(0L, 0, null, false) : null;
          }
        }
      }
      try (var findGameCharacter =
            connection.prepareStatement(
                "SELECT coalesce(r.revision,0),coalesce(v.vip_point,0),v.membership_expire FROM"
                    + " game_character ch LEFT JOIN p3_status_revision r ON r.character_id=ch.id"
                    + " LEFT JOIN account_vip v ON v.account_id=ch.account_id WHERE ch.id=?")) {
        findGameCharacter.setLong(1, cid);
        try (var rs = findGameCharacter.executeQuery()) {
          if (!rs.next()) {
            return null;
          }
          var expiry = rs.getString(3);
          var ts = FeaturePackets.parseExpire(expiry);
          return new Revision(
              rs.getLong(1),
              rs.getInt(2),
              expiry,
              ts != null && ts.isAfter(java.time.LocalDateTime.now()));
        }
      }
    }
  }

  public record Worn(
      int tab,
      int slot,
      long instance,
      long row,
      String id,
      String grade,
      float durability,
      long serial,
      int enhance,
      boolean visible,
      String pet,
      String set,
      String keys,
      String values) {}

  public static List<Worn> worn(Database db, long cid) {
    try (Connection connection = db.open()) {
      return worn(connection, cid);
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read wear state", sqlFailure);
    }
  }

  private static List<Worn> worn(Connection connection, long cid) throws SQLException {
    return worn(connection, cid, true);
  }

  private static List<Worn> worn(Connection connection, long cid, boolean activeOnly)
      throws SQLException {
    var wornList = new ArrayList<Worn>();
    String expireCondition =
        activeOnly ? WardrobeStatusBonuses.activeExpireCondition(connection, "v") : "";
    try (var findP =
        connection.prepareStatement(
            "SELECT"
                + " f.tab,f.slot,v.id,i.row_id,i.Id,v.grade,v.durability,v.item_serial,"
                + "v.item_serial_hi,v.enhance_level,coalesce(p.visible,f.visible),"
                + "coalesce(i.EquipInfo_PetInfoId,''),coalesce(i.EquipInfo_EquipmentSetInfo"
                + "Id,''),i.EquipInfo_Status_key,i.EquipInfo_Status_value"
                + " FROM p3_worn f JOIN character_inventory v ON v.id=f.instance AND"
                + " v.character_id=f.character_id AND v.equipped=1 JOIN ItemInfo i ON"
                + " i.row_id=v.item_row_id AND i.Id=v.item_id LEFT JOIN p4_avatar_visibility p ON"
                + " p.character_id=f.character_id AND p.tab=f.tab AND p.slot=f.slot WHERE"
                + " f.character_id=?" + expireCondition + " ORDER BY f.tab,f.slot")) {
      findP.setLong(1, cid);
      try (var rows = findP.executeQuery()) {
        while (rows.next()) {
          wornList.add(
              new Worn(
                  rows.getInt(1),
                  rows.getInt(2),
                  rows.getLong(3),
                  rows.getLong(4),
                  rows.getString(5),
                  rows.getString(6),
                  rows.getFloat(7),
                  (rows.getLong(8) & 0xffffffffL) | (rows.getLong(9) << 32),
                  rows.getInt(10),
                  rows.getInt(11) != 0,
                  rows.getString(12),
                  rows.getString(13),
                  rows.getString(14),
                  rows.getString(15)));
        }
      }
    }
    return List.copyOf(wornList);
  }

  public record Change(int tab, int bagSlot, FeatureDb.InvRow oldItem) {}

  private static void verifyWearCandidate(
      Connection connection, long cid, FeatureDb.InvRow src, int tab, String part, String bag)
      throws SQLException {
    try (var findItemInfo =
        connection.prepareStatement(
            "SELECT"
                + " i.EquipInfo_EquipPart,i.EquipInfo_EquipCategory,i.EquipInfo_LimitLevel,"
                + "i.StatusCondition_key,ch.level,cl.EquipCategories,i.EquipInfo_PetInfoId,"
                + "i.InventoryTab"
                + " FROM ItemInfo i JOIN game_character ch ON ch.id=? JOIN ClassInfo cl ON"
                + " CAST(cl.ClassType AS INTEGER)=ch.class_id WHERE i.row_id=? AND i.Id=? ORDER BY"
                + " cl.row_id LIMIT 1")) {
      findItemInfo.setLong(1, cid);
      findItemInfo.setLong(2, src.itemRowId());
      findItemInfo.setString(3, src.itemId());
      try (var currentRows = findItemInfo.executeQuery()) {
        if (!currentRows.next()
            || !part.equals(currentRows.getString(1))
            || !bag.equals(currentRows.getString(8))) {
          throw new IllegalArgumentException("Equip part or bag mismatch");
        }

        if (!Arrays.asList(Objects.toString(currentRows.getString(6), "").split("\\|"))
            .contains(currentRows.getString(2))) {
          throw new IllegalArgumentException("Class cannot equip this item");
        }

        var lv = LEVEL.matcher(Objects.toString(currentRows.getString(3), ""));
        if (!lv.matches()
            || currentRows.getInt(5) < Integer.parseInt(lv.group(1))
            || currentRows.getInt(5) > Integer.parseInt(lv.group(2))) {
          throw new IllegalArgumentException("Bad level");
        }

        if (!Objects.toString(currentRows.getString(4), "").isBlank()
            || (tab == 3 && Objects.toString(currentRows.getString(7), "").isBlank())) {
          throw new IllegalArgumentException("Unverified item restrictions");
        }
      }
    }
  }

  private static void returnWornItem(
      Connection connection, long cid, int tab, int slot, Worn old, int bt, int bs)
      throws SQLException {
    try (var deleteP =
        connection.prepareStatement(
            "DELETE FROM p3_worn WHERE character_id=? AND tab=? AND slot=? AND instance=?")) {
      deleteP.setLong(1, cid);
      deleteP.setInt(2, tab);
      deleteP.setInt(3, slot);
      deleteP.setLong(4, old.instance());
      if (deleteP.executeUpdate() != 1) {
        throw new SQLException("Worn item changed");
      }
    }
    try (var currentUpdateCharacterInventory =
        connection.prepareStatement(
            "UPDATE character_inventory SET equipped=0,slot_index=?,slot_key=?,tab=? WHERE id=? AND"
                + " character_id=? AND equipped=1")) {
      currentUpdateCharacterInventory.setInt(1, bs);
      currentUpdateCharacterInventory.setInt(2, SlotKey.of(bs));
      currentUpdateCharacterInventory.setInt(3, bt);
      currentUpdateCharacterInventory.setLong(4, old.instance());
      currentUpdateCharacterInventory.setLong(5, cid);
      if (currentUpdateCharacterInventory.executeUpdate() != 1) {
        throw new SQLException("Lost worn instance");
      }
    }
  }

  private static int ownedBagTab(Connection connection, String bag, int tab, boolean nativeAvatar)
      throws SQLException {
    int bt;
    try (var findInventoryTabMap =
        connection.prepareStatement(
            "SELECT tab_value FROM inventory_tab_map WHERE code=? AND scope=?")) {
      findInventoryTabMap.setString(1, bag);
      findInventoryTabMap.setString(2, tab == 3 ? "PET" : "AVATAR");
      try (var rows = findInventoryTabMap.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Absent inventory tab");
        }
        bt = rows.getInt(1);
        if (nativeAvatar && (bt != 4 || rows.next())) {
          throw new IllegalArgumentException("Conflicting native wardrobe bag tab");
        }
      }
    }
    if (nativeAvatar) {
      verifyNativeAvatarMapping(connection);
    }
    return bt;
  }

  private static void verifyNativeAvatarMapping(Connection db) throws SQLException {
    try (var sql = db.createStatement();
        var rows = sql.executeQuery("SELECT count(*) FROM inventory_tab_map WHERE code='AVATAR_TAB'")) {
      if (!rows.next() || rows.getInt(1) != 1) {
        throw new IllegalArgumentException("Ambiguous native wardrobe bag tab");
      }
    }
  }

  private static void equipBagItem(Connection connection, long characterId, FeatureDb.InvRow item,
      int tab, String part, String bagName, int bagTab, int bagSlot) throws SQLException {
    if (item == null || item.count() != 1) {
      throw new IllegalArgumentException("Missing single inventory instance");
    }
    verifyWearCandidate(connection, characterId, item, tab, part, bagName);
    String sql = "UPDATE character_inventory SET equipped=1,slot_key=0,slot_index=-1 WHERE id=? AND"
        + " character_id=? AND equipped=0 AND tab=? AND slot_index=?"
        + WardrobeStatusBonuses.activeExpireCondition(connection, "");
    try (var markEquipped = connection.prepareStatement(sql)) {
      markEquipped.setLong(1, item.id());
      markEquipped.setLong(2, characterId);
      markEquipped.setInt(3, bagTab);
      markEquipped.setInt(4, bagSlot);
      if (markEquipped.executeUpdate() != 1) {
        throw new IllegalArgumentException("Expired or changed item");
      }
    }
  }

  private static void saveWornSlot(Connection connection, long characterId, int tab,
      int slot, long instance) throws SQLException {
    String sql = "INSERT INTO p3_worn(character_id,tab,slot,instance) VALUES(?,?,?,?)";
    try (var save = connection.prepareStatement(sql)) {
      save.setLong(1, characterId);
      save.setInt(2, tab);
      save.setInt(3, slot);
      save.setLong(4, instance);
      if (save.executeUpdate() != 1) {
        throw new SQLException("Worn slot was not saved");
      }
    }
  }

  public static Change change(
      Database db, long characterId, EquipmentActionCodec.Request request, boolean equip) {
    int tab = tab(request.equipTab());
    int slot = request.equipSlot();
    String part = part(tab, slot);
    String bagName = tab == 3 ? "PET_TAB" : "AVATAR_TAB";
    if (!bagName.equals(request.inventoryTab())) {
      throw new IllegalArgumentException("Bag tab mismatch");
    }

    try (var connection = db.open(); var tx = new WriteTxn(connection)) {
      int bagTab = ownedBagTab(connection, bagName, tab, tab != 3 && FeatureSchema.nativeAvatarBag(db));
      int bagSlot = request.inventorySlot();
      if (bagSlot < 0 || bagSlot >= InventoryCapacityDao.capacity(connection, characterId, bagTab)) {
        throw new IllegalArgumentException("Inventory capacity exceeded");
      }
      var item = bag(connection, characterId, bagTab, bagSlot);
      var old = worn(connection, characterId, false).stream()
          .filter(worn -> worn.tab() == tab && worn.slot() == slot)
          .findFirst().orElse(null);
      if (equip) {
        equipBagItem(connection, characterId, item, tab, part, bagName, bagTab, bagSlot);
      } else if (item != null || old == null) {
        throw new IllegalArgumentException("Unequip requires empty owned destination");
      }
      if (old != null) {
        returnWornItem(connection, characterId, tab, slot, old, bagTab, bagSlot);
      }
      if (equip) {
        saveWornSlot(connection, characterId, tab, slot, item.id());
      }
      var answer = new Change(bagTab, bagSlot, bag(connection, characterId, bagTab, bagSlot));
      tx.commit();
      return answer;
    } catch (RuntimeException businessFailure) {
      throw businessFailure;
    } catch (Exception failure) {
      throw new IllegalStateException("Wear transaction", failure);
    }
  }

  private static FeatureDb.InvRow bag(Connection connection, long who, int tab, int slot)
      throws SQLException {
    try (var findCharacterInventory =
        connection.prepareStatement(
            "SELECT id,item_row_id,item_id,stack_count,option_choice FROM character_inventory WHERE"
                + " character_id=? AND tab=? AND slot_index=? AND equipped=0")) {
      findCharacterInventory.setLong(1, who);
      findCharacterInventory.setInt(2, tab);
      findCharacterInventory.setInt(3, slot);
      try (var rows = findCharacterInventory.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        var invRow =
            new FeatureDb.InvRow(
                rows.getLong(1),
                slot,
                tab,
                rows.getLong(2),
                rows.getString(3),
                rows.getInt(4),
                false,
                rows.getString(5));
        if (rows.next()) {
          throw new SQLException("Duplicate bag slot");
        }
        return invRow;
      }
    }
  }

  public static void visibility(
      Database db, long cid, Map<Integer, Map<Integer, Boolean>> request) {
    if (cid <= 0 || request.isEmpty() || request.size() > 2) {
      throw new IllegalArgumentException("Invalid wardrobe update");
    }

    try (var connection = db.open();
        var tx = new WriteTxn(connection);
        var save =
            connection.prepareStatement(
                """
                INSERT INTO p4_avatar_visibility(character_id,tab,slot,visible)
                SELECT id,?,?,? FROM game_character WHERE id=? AND delete_at IS NULL
                ON CONFLICT(character_id,tab,slot) DO UPDATE SET visible=excluded.visible
                """);
        var wear =
            connection.prepareStatement(
                "UPDATE p3_worn SET visible=? WHERE character_id=? AND tab=? AND slot=?")) {
      for (var group : request.entrySet()) {
        int tab = group.getKey();
        if ((tab != 1 && tab != 2) || group.getValue().isEmpty() || group.getValue().size() > 15) {
          throw new IllegalArgumentException("Invalid avatar preference tab");
        }
        for (var entry : group.getValue().entrySet()) {
          int slot = entry.getKey();
          part(tab, slot);
          boolean visible = entry.getValue();
          save.setInt(1, tab);
          save.setInt(2, slot);
          save.setBoolean(3, visible);
          save.setLong(4, cid);
          if (save.executeUpdate() != 1) {
            throw new IllegalArgumentException("No owned character");
          }

          wear.setBoolean(1, visible);
          wear.setLong(2, cid);
          wear.setInt(3, tab);
          wear.setInt(4, slot);
          wear.executeUpdate();
        }
      }
      tx.commit();
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Avatar visibility", sqlFailure);
    }
  }

  public static Map<String, Double> bonuses(Connection connection, List<Worn> wear)
      throws SQLException {
    return WardrobeStatusBonuses.bonuses(connection, wear);
  }

  public static Map<String, Double> bonuses(Database db, long cid) {
    try (var connection = db.open()) {
      return bonuses(connection, worn(connection, cid));
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Worn status", sqlFailure);
    }
  }
}
