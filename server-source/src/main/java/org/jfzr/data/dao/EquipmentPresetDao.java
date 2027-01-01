// 【模块职责】保存五套普通装备预设，用真实 UID 在一个事务中恢复装备和空槽。
// 【上游入口与下游输出】由已核实账户与角色的单机调用端经 EquipmentActionDao 保存或应用。
// 【线程模型与不变量】在同一 SQLite 写事务内解析全部装备、容量和职业约束；任何失败全部回滚。
// 【安全修改指南】仅 BASIC 装备，不映射未经验证的幻化、快速栏、技能页或原生网络命令。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.EquipmentActionCodec;

/** Single-player ordinary-slot persistence; the caller supplies the selected owner's identity. */
public final class EquipmentPresetDao {
  private static final int SLOT_COUNT = 5;
  private static final String FEATURE = "jfzr.p14.ordinaryEquipmentPresets";
  private static final String SELECT_WORN_JOIN = """
      FROM equipment_slot_map m
      JOIN inventory_tab_map t ON t.code=m.inventory_tab
      LEFT JOIN character_equipment e ON e.character_id=? AND e.slot=m.slot
      LEFT JOIN character_inventory i
           ON i.id=e.instance_id AND i.character_id=e.character_id AND i.equipped=1
      """;
  private static final String SELECT_WORN_WHERE = """
      WHERE m.equip_tab='BASIC' AND m.enabled=1 AND m.tab_index=0
            AND t.code='EQUIPMENT_TAB' AND t.scope='ROLE'
      ORDER BY m.slot_index
      """;
  private static final String EXPIRE_VALID_CLAUSE =
      "coalesce(i.expire_time,'')='' OR julianday(i.expire_time)>julianday('now')";
  private final Database db;
  private final EquipmentActionDao equipment;

  public EquipmentPresetDao(Database db) {
    this.db = db;
    equipment = new EquipmentActionDao(db);
  }

  public record Owner(long account, long character) {}

  public record Slot(int slot, long uid) {}

  enum PreviewAction { KEEP, EQUIP, CLEAR, MISSING }

  record PreviewRow(String slot, String current, String desired, PreviewAction action) {}

  private record Worn(
      int slot, int tab, long uid, String name, String item, boolean expired,
      boolean unidentified) {}

  /** Replace one preset with exactly the currently worn ordinary instances. */
  public List<Slot> save(Owner owner, int preset) throws Exception {
    checkScope(owner, preset);
    try (var connection = db.open(); var txn = new WriteTxn(connection)) {
      requireOwner(connection, owner);
      var worn = worn(connection, owner.character());
      install(connection);
      saveHeader(connection, owner.character(), preset);
      dropSlots(connection, owner.character(), preset);
      List<Slot> selected = saveSlots(connection, owner.character(), preset, worn);
      verifyReplacement(connection, owner.character(), preset, selected);
      txn.commit();
      return selected;
    }
  }

  /** Apply a previously stored snapshot. A missing item or full bag leaves the entire set unchanged. */
  public List<EquipmentActionDao.Change> apply(Owner owner, int preset) throws Exception {
    checkScope(owner, preset);
    try (var connection = db.open(); var txn = new WriteTxn(connection)) {
      requireOwner(connection, owner);
      requirePreset(connection, owner.character(), preset);
      var target = saved(connection, owner.character(), preset);
      var current = worn(connection, owner.character());
      var changes = changeOccupied(connection, owner.character(), current, target);
      clearUnrequested(connection, owner.character(), current, target, changes);
      txn.commit();
      return List.copyOf(changes);
    }
  }

  private void checkScope(Owner owner, int preset) {
    if (!db.solo().enabled() || !Boolean.getBoolean(FEATURE)) {
      throw new IllegalStateException("Ordinary equipment presets are disabled");
    }
    validateSelection(owner, preset);
  }

  static void validateSelection(Owner owner, int preset) {
    if (owner.account() <= 0 || owner.character() <= 0 || preset < 1 || preset > SLOT_COUNT) {
      throw new IllegalArgumentException("Invalid character or equipment preset");
    }
  }

  /** 从已停服的只读连接查看已保存预设；不模拟包容量或后续写事务。 */
  static List<PreviewRow> previewOffline(Connection connection, Owner owner, int preset) throws Exception {
    validateSelection(owner, preset);
    requireOwner(connection, owner);
    requirePreset(connection, owner.character(), preset);
    var target = saved(connection, owner.character(), preset);
    boolean hasExpireTime = hasExpireTimeColumn(connection);
    boolean hasIdentify = hasIdentifyColumns(connection);
    var current = worn(connection, owner.character(), hasExpireTime, hasIdentify);
    validateTargetSlots(current, target);
    var preview = new ArrayList<PreviewRow>();
    for (var item : current) {
      preview.add(previewSlot(
          connection, owner.character(), item, target.getOrDefault(item.slot(), 0L),
          hasExpireTime, hasIdentify));
    }
    return List.copyOf(preview);
  }

  private static PreviewRow previewSlot(
      Connection connection, long character, Worn item, long target,
      boolean hasExpireTime, boolean hasIdentify)
      throws Exception {
    if (target == item.uid()) {
      if (item.expired() || item.unidentified()) {
        return new PreviewRow(item.name(), item.item(), null, PreviewAction.CLEAR);
      }
      return new PreviewRow(item.name(), item.item(), item.item(), PreviewAction.KEEP);
    }
    if (target == 0L) {
      return new PreviewRow(item.name(), item.item(), null, PreviewAction.CLEAR);
    }
    try {
      EquipmentActionDao.ownedRequest(
          connection, character, new EquipmentActionDao.PairSlot(item.slot(), target));
    } catch (IllegalArgumentException unavailable) {
      return new PreviewRow(item.name(), item.item(), null, PreviewAction.MISSING);
    }
    String expireFilter = hasExpireTime ? " AND (" + EXPIRE_VALID_CLAUSE + ")" : "";
    String identifyCols = hasIdentify ? ",def.EquipInfo_Identified,i.option_choice" : ",NULL,NULL";
    String identifyJoin = hasIdentify ? " LEFT JOIN ItemInfo def ON def.row_id=i.item_row_id" : "";
    String sql = "SELECT i.item_id" + identifyCols
        + " FROM character_inventory i" + identifyJoin
        + " WHERE i.character_id=? AND i.equipped=0"
        + " AND (i.item_serial & 4294967295)=? AND (i.item_serial_hi & 4294967295)=?"
        + expireFilter;
    try (var read = connection.prepareStatement(sql)) {
      read.setLong(1, character);
      read.setLong(2, target & 0xffffffffL);
      read.setLong(3, target >>> 32);
      try (var rows = read.executeQuery()) {
        return previewBagRow(rows, item);
      }
    }
  }

  private static PreviewRow previewBagRow(java.sql.ResultSet rows, Worn item) throws SQLException {
    if (rows.next()) {
      String itemId = rows.getString(1);
      boolean identified =
          EquipmentActionDao.isEquipmentIdentified(rows.getString(2), rows.getString(3));
      if (itemId != null && !itemId.isEmpty() && identified && !rows.next()) {
        return new PreviewRow(item.name(), item.item(), itemId, PreviewAction.EQUIP);
      }
    }
    return new PreviewRow(item.name(), item.item(), null, PreviewAction.MISSING);
  }

  static void requireOwner(Connection connection, Owner owner) throws SQLException {
    String sql = "SELECT 1 FROM game_character WHERE account_id=? AND id=? AND delete_at IS NULL";
    try (var check = connection.prepareStatement(sql)) {
      check.setLong(1, owner.account());
      check.setLong(2, owner.character());
      try (var rows = check.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("No selected owned character");
        }
      }
    }
  }

  private static boolean hasExpireTimeColumn(Connection connection) throws SQLException {
    return org.jfzr.economy.TradeModels.columnExists(connection, "character_inventory", "expire_time");
  }

  private static boolean hasIdentifyColumns(Connection connection) throws SQLException {
    return EquipmentActionDao.hasIdentificationColumns(connection)
        && org.jfzr.economy.TradeModels.columnExists(connection, "ItemInfo", "row_id")
        && org.jfzr.economy.TradeModels.columnExists(
            connection, "character_inventory", "item_row_id");
  }

  private static List<Worn> worn(Connection connection, long character) throws SQLException {
    return worn(
        connection, character, hasExpireTimeColumn(connection), hasIdentifyColumns(connection));
  }

  private static List<Worn> worn(
      Connection connection, long character, boolean hasExpireTime, boolean hasIdentify)
      throws SQLException {
    String expiredExpr = hasExpireTime
        ? "CASE WHEN i.id IS NULL OR " + EXPIRE_VALID_CLAUSE + " THEN 0 ELSE 1 END"
        : "0";
    String identifyCols = hasIdentify
        ? ",def.EquipInfo_Identified,i.option_choice"
        : ",NULL,NULL";
    String identifyJoin = hasIdentify
        ? " LEFT JOIN ItemInfo def ON def.row_id=i.item_row_id\n"
        : "";
    String sql = "SELECT m.slot_index,t.tab_value,e.instance_id,i.id,i.stack_count,"
        + "i.item_serial,i.item_serial_hi,m.slot,i.item_id," + expiredExpr + identifyCols + " "
        + SELECT_WORN_JOIN + identifyJoin + SELECT_WORN_WHERE;
    try (var find = connection.prepareStatement(sql)) {
      find.setLong(1, character);
      try (var rows = find.executeQuery()) {
        return readWornRows(rows);
      }
    }
  }

  private static List<Worn> readWornRows(java.sql.ResultSet rows) throws SQLException {
    var result = new ArrayList<Worn>();
    var uids = new HashSet<Long>();
    while (rows.next()) {
      long uid = wornUid(rows);
      if (uid != 0L && !uids.add(uid)) {
        throw new IllegalStateException("Worn equipment has a duplicate UID");
      }
      boolean expired = uid != 0L && rows.getInt(10) != 0;
      boolean unidentified = uid != 0L
          && !EquipmentActionDao.isEquipmentIdentified(rows.getString(11), rows.getString(12));
      result.add(new Worn(
          rows.getInt(1), rows.getInt(2), uid, rows.getString(8), rows.getString(9),
          expired, unidentified));
    }
    if (result.isEmpty()) {
      throw new IllegalStateException("Ordinary equipment slots are not loaded");
    }
    return List.copyOf(result);
  }

  private static long wornUid(java.sql.ResultSet rows) throws SQLException {
    long equipped = rows.getLong(3);
    if (rows.wasNull() || equipped <= 0L) {
      return 0L;
    }
    long uid = (rows.getLong(6) & 0xffffffffL) | (rows.getLong(7) << 32);
    if (equipped != rows.getLong(4) || rows.getInt(5) != 1 || uid == 0L) {
      throw new IllegalStateException("Ordinary worn equipment lacks a stable UID");
    }
    return uid;
  }

  private static void install(Connection connection) throws SQLException {
    try (var schema = connection.createStatement()) {
      schema.execute("""
          CREATE TABLE IF NOT EXISTS p14_ordinary_preset (
            character_id INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
            preset INTEGER NOT NULL CHECK(preset BETWEEN 1 AND 5), PRIMARY KEY(character_id,preset))
          """);
      schema.execute("""
          CREATE TABLE IF NOT EXISTS p14_ordinary_preset_slot (
            character_id INTEGER NOT NULL, preset INTEGER NOT NULL, slot INTEGER NOT NULL,
            uid INTEGER NOT NULL CHECK(uid<>0), PRIMARY KEY(character_id,preset,slot),
            UNIQUE(character_id,preset,uid),
            FOREIGN KEY(character_id,preset)
              REFERENCES p14_ordinary_preset(character_id,preset) ON DELETE CASCADE)
          """);
    }
  }

  private static void saveHeader(Connection connection, long character, int preset) throws SQLException {
    try (var write = connection.prepareStatement(
        "INSERT OR IGNORE INTO p14_ordinary_preset(character_id,preset) VALUES(?,?)")) {
      bind(write, character, preset);
      if (write.executeUpdate() == 0) {
        // An existing header is a normal no-op; an ignored first insertion is not a saved preset.
        requireHeader(connection, character, preset);
      }
    }
  }

  private static void verifyReplacement(Connection connection, long character, int preset, List<Slot> expected)
      throws SQLException {
    var actual = saved(connection, character, preset);
    if (actual.size() != expected.size()
        || expected.stream().anyMatch(slot -> !java.util.Objects.equals(actual.get(slot.slot()), slot.uid()))) {
      throw new SQLException("Stored equipment preset differs from its requested replacement");
    }
  }

  private static void dropSlots(Connection connection, long character, int preset) throws SQLException {
    try (var remove = connection.prepareStatement(
        "DELETE FROM p14_ordinary_preset_slot WHERE character_id=? AND preset=?")) {
      bind(remove, character, preset);
      remove.executeUpdate();
    }
  }

  private static List<Slot> saveSlots(Connection connection, long character, int preset, List<Worn> worn)
      throws SQLException {
    var result = new ArrayList<Slot>();
    String sql = "INSERT INTO p14_ordinary_preset_slot(character_id,preset,slot,uid) VALUES(?,?,?,?)";
    try (var add = connection.prepareStatement(sql)) {
      bind(add, character, preset);
      for (var item : worn) {
        if (item.uid() == 0L || item.expired() || item.unidentified()) {
          continue;
        }
        add.setInt(3, item.slot());
        add.setLong(4, item.uid());
        add.executeUpdate();
        result.add(new Slot(item.slot(), item.uid()));
      }
    }
    return List.copyOf(result);
  }

  private static void requirePreset(Connection connection, long character, int preset) throws SQLException {
    if (!hasTable(connection)) {
      throw new IllegalArgumentException("Equipment preset is not saved");
    }
    requireHeader(connection, character, preset);
  }

  private static void requireHeader(Connection connection, long character, int preset) throws SQLException {
    try (var read = connection.prepareStatement(
        "SELECT 1 FROM p14_ordinary_preset WHERE character_id=? AND preset=?")) {
      bind(read, character, preset);
      try (var rows = read.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Equipment preset is not saved");
        }
      }
    }
  }

  private static boolean hasTable(Connection connection) throws SQLException {
    try (var read = connection.createStatement();
         var rows = read.executeQuery("SELECT 1 FROM sqlite_schema WHERE name='p14_ordinary_preset'")) {
      return rows.next();
    }
  }

  private static Map<Integer, Long> saved(Connection connection, long character, int preset)
      throws SQLException {
    String sql = "SELECT slot,uid FROM p14_ordinary_preset_slot WHERE character_id=? AND preset=?";
    var selected = new HashMap<Integer, Long>();
    try (var read = connection.prepareStatement(sql)) {
      bind(read, character, preset);
      try (var rows = read.executeQuery()) {
        while (rows.next()) {
          selected.put(rows.getInt(1), rows.getLong(2));
        }
      }
    }
    return Map.copyOf(selected);
  }

  private static void bind(java.sql.PreparedStatement stmt, long character, int preset) throws SQLException {
    stmt.setLong(1, character);
    stmt.setInt(2, preset);
  }

  private static void validateTargetSlots(List<Worn> current, Map<Integer, Long> target) {
    if (!current.stream().map(Worn::slot).toList().containsAll(target.keySet())) {
      throw new IllegalArgumentException("Saved equipment slot is no longer available");
    }
  }

  private ArrayList<EquipmentActionDao.Change> changeOccupied(
      Connection connection, long character, List<Worn> current, Map<Integer, Long> target) throws Exception {
    validateTargetSlots(current, target);
    var result = new ArrayList<EquipmentActionDao.Change>();
    for (var item : current) {
      Long uid = target.get(item.slot());
      if (uid == null) {
        continue;
      }
      if (uid != item.uid()) {
        var request = EquipmentActionDao.ownedRequest(
            connection, character, new EquipmentActionDao.PairSlot(item.slot(), uid));
        result.add(equipment.apply(connection, request, character, true));
      } else if (item.expired() || item.unidentified()) {
        unequipToBag(connection, character, item, result);
      }
    }
    return result;
  }

  private void clearUnrequested(Connection connection, long character, List<Worn> current,
      Map<Integer, Long> target, ArrayList<EquipmentActionDao.Change> result) throws Exception {
    for (var item : current) {
      if (item.uid() != 0L && !target.containsKey(item.slot())) {
        unequipToBag(connection, character, item, result);
      }
    }
  }

  private void unequipToBag(Connection connection, long character, Worn item,
      ArrayList<EquipmentActionDao.Change> result) throws Exception {
    int slot = firstFree(connection, character, item.tab());
    var request = new EquipmentActionCodec.Request("BASIC", item.slot(), "EQUIPMENT_TAB", slot);
    result.add(equipment.apply(connection, request, character, false));
  }

  private static int firstFree(Connection connection, long character, int tab) throws Exception {
    int capacity = InventoryCapacityDao.capacity(connection, character, tab);
    var occupied = new HashSet<Integer>();
    String sql = "SELECT slot_index FROM character_inventory WHERE character_id=? AND tab=? AND equipped=0";
    try (var read = connection.prepareStatement(sql)) {
      read.setLong(1, character);
      read.setInt(2, tab);
      try (var rows = read.executeQuery()) {
        while (rows.next()) {
          occupied.add(rows.getInt(1));
        }
      }
    }
    for (int index = 0; index < capacity; index++) {
      if (!occupied.contains(index)) {
        return index;
      }
    }
    throw new IllegalArgumentException("Equipment bag has no room for the saved layout");
  }
}
