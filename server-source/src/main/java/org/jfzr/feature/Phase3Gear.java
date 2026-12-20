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
    try (Statement statement = connection.createStatement()) {
      statement.execute(
          "CREATE TABLE IF NOT EXISTS p3_worn(character_id INTEGER NOT NULL REFERENCES"
              + " game_character(id) ON DELETE CASCADE,tab INTEGER NOT NULL,slot INTEGER NOT"
              + " NULL,instance INTEGER NOT NULL UNIQUE REFERENCES character_inventory(id) ON"
              + " DELETE CASCADE,visible INTEGER NOT NULL DEFAULT 1 CHECK(visible IN(0,1)),PRIMARY"
              + " KEY(character_id,tab,slot))");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS p3_dye(instance INTEGER NOT NULL REFERENCES"
              + " character_inventory(id) ON DELETE CASCADE,channel INTEGER NOT NULL CHECK(channel"
              + " BETWEEN 0 AND 3),color INTEGER NOT NULL,PRIMARY KEY(instance,channel))");
    }
  }

  private static void installInventoryRevisionTriggers(java.sql.Statement statement)
      throws SQLException {
    for (String op : List.of("INSERT", "UPDATE", "DELETE")) {
      String ref = op.equals("DELETE") ? "OLD" : "NEW";
      String worn = op.equals("UPDATE") ? "OLD.equipped=1 OR NEW.equipped=1" : ref + ".equipped=1";
      statement.execute(
          "CREATE TRIGGER IF NOT EXISTS p3_rev_inv_"
              + op
              + " AFTER "
              + op
              + " ON character_inventory WHEN "
              + worn
              + " BEGIN INSERT INTO p3_status_revision SELECT "
              + ref
              + ".character_id,1 WHERE EXISTS(SELECT 1 FROM game_character WHERE id="
              + ref
              + ".character_id) ON CONFLICT(character_id) DO UPDATE SET revision=revision+1;"
              + " END");
      statement.execute(
          "CREATE TRIGGER IF NOT EXISTS p3_rev_inst_"
              + op
              + " AFTER "
              + op
              + " ON equipment_instance_status BEGIN INSERT INTO p3_status_revision SELECT"
              + " character_id,1 FROM character_inventory WHERE id="
              + ref
              + ".instance_id AND equipped=1 ON CONFLICT(character_id) DO UPDATE SET"
              + " revision=revision+1; END");
    }
  }

  static void revisions(Connection connection) throws SQLException {
    try (var statement = connection.createStatement()) {
      statement.execute(
          "CREATE TABLE IF NOT EXISTS p3_status_revision(character_id INTEGER PRIMARY KEY"
              + " REFERENCES game_character(id) ON DELETE CASCADE,revision INTEGER NOT NULL)");
      // All SQL identifiers are constants; also covers durable updates from other tracks.
      for (String table :
          List.of(
              "p3_worn",
              "character_skill",
              "character_quest_permanent_stat",
              "guild_member",
              "character_equipment")) {
        for (String op : List.of("INSERT", "UPDATE", "DELETE")) {
          String ref = op.equals("DELETE") ? "OLD" : "NEW";
          statement.execute(
              "CREATE TRIGGER IF NOT EXISTS p3_rev_"
                  + table
                  + "_"
                  + op
                  + " AFTER "
                  + op
                  + " ON "
                  + table
                  + " BEGIN INSERT INTO p3_status_revision SELECT "
                  + ref
                  + ".character_id,1 WHERE EXISTS(SELECT 1 FROM game_character WHERE id="
                  + ref
                  + ".character_id) ON CONFLICT(character_id) DO UPDATE SET revision=revision+1;"
                  + " END");
        }
      }
      installInventoryRevisionTriggers(statement);
      statement.execute(
          "CREATE TRIGGER IF NOT EXISTS p3_rev_guild_level AFTER UPDATE OF level ON game_guild WHEN"
              + " OLD.level<>NEW.level BEGIN INSERT INTO p3_status_revision SELECT character_id,1"
              + " FROM guild_member WHERE guild_id=NEW.id ON CONFLICT(character_id) DO UPDATE SET"
              + " revision=revision+1; END");
    }
  }

  public record Revision(long sequence, int vipPoints, String expiry, boolean active) {}

  public static Revision revision(Database database, long cid) throws SQLException {
    try (var connection = database.open();
        var findGameCharacter =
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
    var wornList = new ArrayList<Worn>();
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
                + " f.character_id=? ORDER BY f.tab,f.slot")) {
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

  public static Change change(
      Database db, long cid, EquipmentActionCodec.Request req, boolean equip) {
    int tab = tab(req.equipTab()), slot = req.equipSlot();
    String part = part(tab, slot), bag = tab == 3 ? "PET_TAB" : "AVATAR_TAB";
    if (!bag.equals(req.inventoryTab())) {
      throw new IllegalArgumentException("Bag tab mismatch");
    }

    try (Connection connection = db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      int bt = ownedBagTab(connection, bag, tab, tab != 3 && FeatureSchema.nativeAvatarBag(db));
      int bs = req.inventorySlot();
      if (bs < 0 || bs >= InventoryCapacityDao.capacity(connection, cid, bt)) {
        throw new IllegalArgumentException("Inventory capacity exceeded");
      }

      FeatureDb.InvRow src = bag(connection, cid, bt, bs);
      var old =
          worn(connection, cid).stream()
              .filter(inputWorn -> inputWorn.tab() == tab && inputWorn.slot() == slot)
              .findFirst()
              .orElse(null);
      if (equip) {
        if (src == null || src.count() != 1) {
          throw new IllegalArgumentException("Missing single inventory instance");
        }

        verifyWearCandidate(connection, cid, src, tab, part, bag);
        try (var updateCharacterInventory =
            connection.prepareStatement(
                "UPDATE character_inventory SET equipped=1,slot_key=0,slot_index=-1 WHERE id=? AND"
                    + " character_id=? AND equipped=0 AND tab=? AND slot_index=? AND"
                    + " (coalesce(expire_time,'')='' OR"
                    + " julianday(expire_time)>julianday('now'))")) {
          updateCharacterInventory.setLong(1, src.id());
          updateCharacterInventory.setLong(2, cid);
          updateCharacterInventory.setInt(3, bt);
          updateCharacterInventory.setInt(4, bs);
          if (updateCharacterInventory.executeUpdate() != 1) {
            throw new IllegalArgumentException("Expired or changed item");
          }
        }
      } else if (src != null || old == null) {
        throw new IllegalArgumentException("Unequip requires empty owned destination");
      }

      if (old != null) {
        returnWornItem(connection, cid, tab, slot, old, bt, bs);
      }
      if (equip) {
        try (var insertP =
            connection.prepareStatement(
                "INSERT INTO p3_worn(character_id,tab,slot,instance) VALUES(?,?,?,?)")) {
          insertP.setLong(1, cid);
          insertP.setInt(2, tab);
          insertP.setInt(3, slot);
          insertP.setLong(4, src.id());
          insertP.executeUpdate();
        }
      }

      var answer = new Change(bt, bs, bag(connection, cid, bt, bs));
      tx.commit();
      return answer;
    } catch (RuntimeException runtimeException) {
      throw runtimeException;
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

  private static void applyAvatarSetRows(
      java.sql.PreparedStatement findEquipmentSetInfo, Set<String> parts, Map<String, Double> stats)
      throws SQLException {
    try (var rows = findEquipmentSetInfo.executeQuery()) {
      while (rows.next()) {
        var eligible = new HashSet<>(parts);
        if (rows.getString(5) != null) {
          eligible.retainAll(List.of(rows.getString(5).split("\\|")));
        }
        if (eligible.size() >= rows.getInt(1) && "ADD".equals(rows.getString(3))) {
          stats.merge(rows.getString(2), rows.getDouble(4), Double::sum);
        }
      }
    }
  }

  private static void applyAvatarSetBonuses(
      Connection connection, Map<String, Set<String>> counts, Map<String, Double> stats)
      throws SQLException {
    if (!counts.isEmpty()) {
      try (var findEquipmentSetInfo =
          connection.prepareStatement(
              "SELECT e.MinEquipedCount,s.Id,s.IncreaseType,s.Value,t.EquipParts FROM"
                  + " EquipmentSetInfo t JOIN EquipEffectInfo e ON"
                  + " e._parent_table='EquipmentSetInfo' AND e._parent_row_id=CAST(t.row_id AS"
                  + " TEXT) JOIN IncreaseStatus s ON s._parent_table='EquipEffectInfo' AND"
                  + " s._parent_row_id=CAST(e.row_id AS TEXT) WHERE t.Id=? AND"
                  + " t.src_file='Item/EquipmentSetAvatarInfo_CN.xml' ORDER BY"
                  + " e.row_id,s.row_id")) {
        for (var ce : counts.entrySet()) {
          findEquipmentSetInfo.setString(1, ce.getKey());
          applyAvatarSetRows(findEquipmentSetInfo, ce.getValue(), stats);
        }
      }
    }
  }

  public static Map<String, Double> bonuses(Connection connection, List<Worn> wear)
      throws SQLException {
    var stats = new TreeMap<String, Double>();
    var counts = new HashMap<String, Set<String>>();
    for (var currentWorn : wear) {
      if (currentWorn.tab() == 2) {
        continue;
      }

      if (currentWorn.keys() != null) {
        String[] ks = currentWorn.keys().split("\\|"),
            vs = Objects.toString(currentWorn.values(), "").split("\\|");
        if (ks.length != vs.length) {
          throw new SQLException("Invalid worn status map");
        }
        for (int i = 0; i < ks.length; i++) {
          double value = Double.parseDouble(vs[i]);
          if (!Double.isFinite(value)) {
            throw new SQLException("Nonfinite status");
          }
          stats.merge(ks[i], value, Double::sum);
        }
      }
      if (currentWorn.tab() == 1 && !currentWorn.set().isBlank()) {
        counts
            .computeIfAbsent(currentWorn.set(), unused -> new HashSet<>())
            .add(part(1, currentWorn.slot()));
      }
    }
    applyAvatarSetBonuses(connection, counts, stats);
    return Map.copyOf(stats);
  }

  public static Map<String, Double> bonuses(Database db, long cid) {
    try (var connection = db.open()) {
      return bonuses(connection, worn(connection, cid));
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Worn status", sqlFailure);
    }
  }
}
