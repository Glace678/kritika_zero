// 【模块职责】验证 TownShopSync 单件出售（0xBE87）整堆售空时复用 InventoryActionDao 清理全部扩展物品辅表，部分出售保留辅表，最小库安全跳过缺表。
// 【上游入口与下游输出】经 TownShopSync.sell 触发 updateSoldInventory；核对 character_inventory、10 张物品辅表及 p12_equipment_given_name 计数与金币结算。
// 【线程模型与不变量】每个用例使用独立临时 SQLite 库，整堆售空仅清零目标实例且不伤及同角色或他角色其他实例，部分出售不删辅表。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 TownShopSync.updateSoldInventory 或 InventoryActionDao 辅表清单后，编译并运行本回归。

package org.jfzr.hardening;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.game.TownShopSync;
import org.jfzr.protocol.InventoryItemBusiness;

public final class L137TownShopAuxCleanupTest {
  private static final String VENDOR = "Ep01VillageMerchant_L137Aux";
  private static final String ITEM_EQUIP = "L137Aux_Blade";
  private static final String ITEM_STACK = "L137Aux_Potion";
  private static final long INITIAL_GOLD = 10_000L;
  private static final long EQUIP_PRICE = 600L;
  private static final long STACK_PRICE = 150L;

  private static final String[][] AUX_BY_ID_QUERIES = {
    {"equipment_instance_status", "SELECT count(*) FROM equipment_instance_status WHERE instance_id=?"},
    {"economy_enhance_pity", "SELECT count(*) FROM economy_enhance_pity WHERE instance_id=?"},
    {"p3_dye", "SELECT count(*) FROM p3_dye WHERE instance=?"},
    {"character_item_enchants", "SELECT count(*) FROM character_item_enchants WHERE inventory_id=?"}
  };

  private static final String[][] AUX_BY_OWNER_QUERIES = {
    {"solo_enhance_blessing", "SELECT count(*) FROM solo_enhance_blessing WHERE character_id=? AND instance_id=?"},
    {"p12_item_jewel_sockets", "SELECT count(*) FROM p12_item_jewel_sockets WHERE character_id=? AND item_row_id=?"},
    {"p12_item_star_engrave", "SELECT count(*) FROM p12_item_star_engrave WHERE character_id=? AND item_row_id=?"},
    {"p12_item_star_engrave_pieces", "SELECT count(*) FROM p12_item_star_engrave_pieces WHERE character_id=? AND item_row_id=?"},
    {"p12_base_status_state", "SELECT count(*) FROM p12_base_status_state WHERE character_id=? AND instance_id=?"},
    {"p12_dice_reforge_state", "SELECT count(*) FROM p12_dice_reforge_state WHERE character_id=? AND instance_id=?"}
  };

  private static final String LEGACY_FALLBACK_FLAG = "jfzr.ledger.legacyFallback";
  private static int checks;

  private L137TownShopAuxCleanupTest() {}

  public static void main(String[] args) throws Exception {
    String previousFallback = System.getProperty(LEGACY_FALLBACK_FLAG);
    System.setProperty(LEGACY_FALLBACK_FLAG, "true");
    try {
      verifyFullSaleCleansAllAuxTablesAndPreservesOthers();
      verifyPartialSalePreservesAllAuxTables();
      verifyMinimalSchemaFullSaleSkipsMissingAuxTables();
    } finally {
      if (previousFallback == null) {
        System.clearProperty(LEGACY_FALLBACK_FLAG);
      } else {
        System.setProperty(LEGACY_FALLBACK_FLAG, previousFallback);
      }
    }
    System.out.println("PASS L137TownShopAuxCleanupTest checks=" + checks);
  }

  private static void verifyFullSaleCleansAllAuxTablesAndPreservesOthers() throws Exception {
    Path work = Files.createTempDirectory("l137-townshop-aux-full-");
    try (Database db = openTempDb(work, true)) {
      seedBaseSchema(db, work, true);
      createAllAuxTables(db);
      long targetId = 42L;
      long siblingId = 43L;
      long otherCharId = 44L;
      insertInventoryRow(db, targetId, 1L, 0, 0, 5042L, 1L, 101, ITEM_EQUIP, 1);
      insertInventoryRow(db, siblingId, 1L, 0, 1, 5043L, 1L, 101, ITEM_EQUIP, 1);
      insertInventoryRow(db, otherCharId, 2L, 0, 0, 5044L, 1L, 101, ITEM_EQUIP, 1);
      seedAllAuxRows(db, 1L, targetId, fullSerial(5042L, 1L));
      seedAllAuxRows(db, 1L, siblingId, fullSerial(5043L, 1L));
      seedAllAuxRows(db, 2L, otherCharId, fullSerial(5044L, 1L));

      long gold = TownShopSync.sell(db, 1L, VENDOR, 0, 0, 1);
      check(gold == INITIAL_GOLD + EQUIP_PRICE, "full sale gold mismatch: " + gold);

      try (Connection conn = db.open()) {
        check(scalar(conn, "SELECT count(*) FROM character_inventory WHERE id=?", targetId) == 0L,
            "sold target row must be deleted from character_inventory");
        assertAllAuxCounts(conn, 1L, targetId, fullSerial(5042L, 1L), 0L, "full-sale target");
        assertAllAuxCounts(conn, 1L, siblingId, fullSerial(5043L, 1L), 1L, "same-char sibling");
        assertAllAuxCounts(conn, 2L, otherCharId, fullSerial(5044L, 1L), 1L, "other-char item");
      }
    } finally {
      deleteTree(work);
    }
  }

  private static void verifyPartialSalePreservesAllAuxTables() throws Exception {
    Path work = Files.createTempDirectory("l137-townshop-aux-partial-");
    try (Database db = openTempDb(work, true)) {
      seedBaseSchema(db, work, true);
      createAllAuxTables(db);
      long stackId = 52L;
      insertInventoryRow(db, stackId, 1L, 0, 2, 6052L, 2L, 102, ITEM_STACK, 5);
      seedAllAuxRows(db, 1L, stackId, fullSerial(6052L, 2L));

      long gold = TownShopSync.sell(db, 1L, VENDOR, 0, 2, 2);
      check(gold == INITIAL_GOLD + (STACK_PRICE * 2L), "partial sale gold mismatch: " + gold);

      try (Connection conn = db.open()) {
        check(scalar(conn, "SELECT stack_count FROM character_inventory WHERE id=?", stackId) == 3L,
            "partial sale must decrement stack_count to 3");
        assertAllAuxCounts(conn, 1L, stackId, fullSerial(6052L, 2L), 1L, "partial-sale stack");
      }
    } finally {
      deleteTree(work);
    }
  }

  private static void verifyMinimalSchemaFullSaleSkipsMissingAuxTables() throws Exception {
    Path work = Files.createTempDirectory("l137-townshop-aux-minimal-");
    try (Database db = openTempDb(work, false)) {
      seedBaseSchema(db, work, false);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status("
            + "instance_id INTEGER, kind TEXT, status_key TEXT, value REAL, source TEXT)");
      }
      long itemId = 62L;
      insertInventoryRow(db, itemId, 1L, 0, 0, 7062L, 0L, 101, ITEM_EQUIP, 1);
      exec(db, "INSERT INTO equipment_instance_status VALUES(?,'OPTION','ATK',30.0,'ROLL')", itemId);

      long gold = TownShopSync.sell(db, 1L, VENDOR, 0, 0, 1);
      check(gold == INITIAL_GOLD + EQUIP_PRICE, "minimal schema full sale gold mismatch: " + gold);

      try (Connection conn = db.open()) {
        check(scalar(conn, "SELECT count(*) FROM character_inventory WHERE id=?", itemId) == 0L,
            "minimal schema full sale must delete character_inventory row");
        check(scalar(conn, "SELECT count(*) FROM equipment_instance_status WHERE instance_id=?", itemId) == 0L,
            "minimal schema full sale must clean existing equipment_instance_status row");
      }
    } finally {
      deleteTree(work);
    }
  }

  private static Database openTempDb(Path work, boolean soloEnabled) {
    Properties props = new Properties();
    props.setProperty("solo.enabled", Boolean.toString(soloEnabled));
    return new Database(work.resolve("fixture.sqlite").toString(), SoloBalance.from(props));
  }

  private static void seedBaseSchema(Database db, Path work, boolean bindSnapshot) throws Exception {
    db.applySchema();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      ensureColumn(conn, "game_character", "dia", "dia INTEGER NOT NULL DEFAULT 0");
      createCatalogTables(st);
      createInventoryTable(st);
      insertBaseRows(st);
    }
    if (bindSnapshot) {
      InventoryItemBusiness.bind(db, new EquipmentDao(db, work.toString()));
    }
  }

  private static void createCatalogTables(Statement st) throws SQLException {
    st.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS ShopInfo(row_id INTEGER PRIMARY KEY, IsCanonical INTEGER)");
    st.execute("CREATE TABLE IF NOT EXISTS FixedNpcInfo("
        + "row_id INTEGER PRIMARY KEY, Id TEXT, Shop_table TEXT, Shop_row_id INTEGER)");
    st.execute("CREATE TABLE IF NOT EXISTS ItemInfo("
        + "row_id INTEGER PRIMARY KEY, Id TEXT, SellPrice INTEGER, PriceCategory TEXT, "
        + "Grade TEXT, ItemLevel INTEGER, CanSellTotheShop TEXT, MaxStackCount INTEGER, "
        + "InventoryTab TEXT DEFAULT 'EQUIP', EquipInfo_MaxDurability REAL DEFAULT 100.0, "
        + "EquipInfo_EquipPart TEXT DEFAULT 'NONE', src_file TEXT DEFAULT '', "
        + "EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL DEFAULT 0.0)");
    st.execute("CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER, status_key TEXT, factor REAL)");
    st.execute("CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER PRIMARY KEY, attack_power REAL)");
  }

  private static void createInventoryTable(Statement st) throws SQLException {
    st.execute("CREATE TABLE IF NOT EXISTS character_inventory("
        + "id INTEGER PRIMARY KEY, character_id INTEGER, item_row_id INTEGER, item_id TEXT, "
        + "tab INTEGER NOT NULL DEFAULT 0, slot_key INTEGER, slot_index INTEGER, "
        + "item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, stack_count INTEGER, "
        + "grade TEXT, durability REAL, enhance_level INTEGER DEFAULT 0, "
        + "equipped INTEGER NOT NULL DEFAULT 0, option_choice TEXT, expire_time TEXT, "
        + "created_at INTEGER DEFAULT 0)");
  }

  private static void insertBaseRows(Statement st) throws SQLException {
    st.execute("INSERT INTO ClassInfo(row_id, ClassType, Id) VALUES(1, 1, 'F_WARRIOR')");
    st.execute("INSERT INTO ShopInfo(row_id, IsCanonical) VALUES(10, 1)");
    st.execute("INSERT INTO FixedNpcInfo(row_id, Id, Shop_table, Shop_row_id) "
        + "VALUES(1, '" + VENDOR + "', 'ShopInfo', 10)");
    st.execute("INSERT INTO ItemInfo(row_id, Id, SellPrice, PriceCategory, Grade, ItemLevel, "
        + "CanSellTotheShop, MaxStackCount, InventoryTab, EquipInfo_EquipPart) VALUES"
        + "(101, '" + ITEM_EQUIP + "', " + EQUIP_PRICE + ", 'EQUIPMENT', 'RARE', 40, 'true', 1, 'EQUIP', 'WEAPON'),"
        + "(102, '" + ITEM_STACK + "', " + STACK_PRICE + ", 'NORMAL', 'COMMON', 1, 'true', 99, 'EQUIP', 'NONE')");
    st.execute("INSERT INTO account(id, login, password_hash) VALUES(1, 'l137-aux-1', ''),(2, 'l137-aux-2', '')");
    st.execute("INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold, dia) VALUES"
        + "(1, 1, 0, 'L137AuxOne', 1, 70, " + INITIAL_GOLD + ", 0),"
        + "(2, 2, 0, 'L137AuxTwo', 1, 70, " + INITIAL_GOLD + ", 0)");
  }

  private static void createAllAuxTables(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status("
          + "instance_id INTEGER, kind TEXT, status_key TEXT, value REAL, source TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS economy_enhance_pity("
          + "instance_id INTEGER PRIMARY KEY, item_uid INTEGER NOT NULL, "
          + "level INTEGER NOT NULL, misses INTEGER NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS p3_dye("
          + "instance INTEGER NOT NULL, channel INTEGER NOT NULL, color INTEGER NOT NULL, "
          + "PRIMARY KEY(instance, channel))");
      st.execute("CREATE TABLE IF NOT EXISTS character_item_enchants("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
          + "inventory_id INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
          + "enchant_id TEXT NOT NULL, scroll_item_id TEXT NOT NULL, "
          + "grade TEXT NOT NULL DEFAULT 'RARE', stat_key TEXT NOT NULL DEFAULT 'ATK', "
          + "increase_type TEXT NOT NULL DEFAULT 'ADD', stat_value REAL NOT NULL DEFAULT 10.0, "
          + "relative_rate REAL NOT NULL DEFAULT 0.0, applied_at INTEGER NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS solo_enhance_blessing("
          + "instance_id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, misses INTEGER NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS p12_item_jewel_sockets("
          + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
          + "socket_count INTEGER NOT NULL DEFAULT 1, primary_socket_shape_id TEXT NOT NULL DEFAULT '', "
          + "secondary_socket_shape_id TEXT NOT NULL DEFAULT '', primary_jewel_id TEXT NOT NULL DEFAULT '', "
          + "secondary_jewel_id TEXT NOT NULL DEFAULT '', updated_at INTEGER NOT NULL, "
          + "PRIMARY KEY(character_id, item_row_id))");
      st.execute("CREATE TABLE IF NOT EXISTS p12_item_star_engrave("
          + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
          + "star_level INTEGER NOT NULL DEFAULT 1, updated_at INTEGER NOT NULL, "
          + "PRIMARY KEY(character_id, item_row_id))");
      st.execute("CREATE TABLE IF NOT EXISTS p12_item_star_engrave_pieces("
          + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
          + "piece_slot INTEGER NOT NULL, active INTEGER NOT NULL DEFAULT 1, "
          + "attempt_count INTEGER NOT NULL DEFAULT 1, updated_at INTEGER NOT NULL, "
          + "PRIMARY KEY(character_id, item_row_id, piece_slot))");
      st.execute("CREATE TABLE IF NOT EXISTS p12_base_status_state("
          + "character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL, "
          + "base_status_id TEXT NOT NULL, current_value REAL NOT NULL DEFAULT 10.0, "
          + "PRIMARY KEY(character_id, instance_id))");
      st.execute("CREATE TABLE IF NOT EXISTS p12_dice_reforge_state("
          + "character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL, "
          + "option_slot INTEGER NOT NULL, event_option_id TEXT NOT NULL, "
          + "PRIMARY KEY(character_id, instance_id, option_slot))");
      st.execute("CREATE TABLE IF NOT EXISTS p12_equipment_given_name("
          + "character_id INTEGER NOT NULL, item_serial INTEGER NOT NULL, "
          + "given_name TEXT NOT NULL, PRIMARY KEY(character_id, item_serial))");
    }
  }

  private static void insertInventoryRow(
      Database db, long id, long charId, int tab, int slot, long serial, long serialHi,
      int itemRowId, String itemId, int stackCount) throws SQLException {
    exec(db, "INSERT INTO character_inventory("
        + "id, character_id, item_row_id, item_id, tab, slot_key, slot_index, "
        + "item_serial, item_serial_hi, stack_count, grade, durability, enhance_level, equipped) "
        + "VALUES(?,?,?,?,?,?,?,?,?,?,'RARE',100.0,7,0)",
        id, charId, itemRowId, itemId, tab, slot, slot, serial, serialHi, stackCount);
  }

  private static void seedAllAuxRows(Database db, long charId, long instanceId, long serial)
      throws SQLException {
    exec(db, "INSERT INTO equipment_instance_status VALUES(?,'OPTION','ATK',55.0,'ROLL')", instanceId);
    exec(db, "INSERT INTO economy_enhance_pity VALUES(?,?,9,3)", instanceId, 9000L + instanceId);
    exec(db, "INSERT INTO p3_dye VALUES(?,0,1122867)", instanceId);
    exec(db, "INSERT INTO character_item_enchants("
        + "character_id,inventory_id,slot_index,enchant_id,scroll_item_id,applied_at) "
        + "VALUES(?,?,0,'ENCH_ATK','Scroll_01',1000)", charId, instanceId);
    exec(db, "INSERT INTO solo_enhance_blessing VALUES(?,?,2)", instanceId, charId);
    exec(db, "INSERT INTO p12_item_jewel_sockets VALUES(?,?,1,'CIRCLE','','Jewel_01','',1000)",
        charId, instanceId);
    exec(db, "INSERT INTO p12_item_star_engrave VALUES(?,?,3,1000)", charId, instanceId);
    exec(db, "INSERT INTO p12_item_star_engrave_pieces VALUES(?,?,0,1,2,1000)", charId, instanceId);
    exec(db, "INSERT INTO p12_base_status_state VALUES(?,?,'ATK',24.5)", charId, instanceId);
    exec(db, "INSERT INTO p12_dice_reforge_state VALUES(?,?,0,'OPT_CRIT')", charId, instanceId);
    exec(db, "INSERT INTO p12_equipment_given_name VALUES(?,?,'NamedBlade')", charId, serial);
  }

  private static void assertAllAuxCounts(
      Connection conn, long charId, long instanceId, long serial, long expected, String label)
      throws SQLException {
    for (String[] entry : AUX_BY_ID_QUERIES) {
      long actual = scalar(conn, entry[1], instanceId);
      check(actual == expected, label + " " + entry[0] + " expected=" + expected + " got=" + actual);
    }
    for (String[] entry : AUX_BY_OWNER_QUERIES) {
      long actual = scalar(conn, entry[1], charId, instanceId);
      check(actual == expected, label + " " + entry[0] + " expected=" + expected + " got=" + actual);
    }
    long givenName = scalar(conn,
        "SELECT count(*) FROM p12_equipment_given_name WHERE character_id=? AND item_serial=?",
        charId, serial);
    check(givenName == expected,
        label + " p12_equipment_given_name expected=" + expected + " got=" + givenName);
  }

  private static long fullSerial(long lo, long hi) {
    return (lo & 0xFFFFFFFFL) | (hi << 32);
  }

  private static void ensureColumn(
      Connection conn, String table, String column, String declaration) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT count(*) FROM pragma_table_info('" + table + "') WHERE name=?")) {
      ps.setString(1, column);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next() && rs.getInt(1) == 0) {
          try (Statement alter = conn.createStatement()) {
            alter.execute("ALTER TABLE " + table + " ADD COLUMN " + declaration);
          }
        }
      }
    }
  }

  private static void exec(Database db, String sql, Object... params) throws SQLException {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setObject(i + 1, params[i]);
      }
      ps.executeUpdate();
    }
  }

  private static long scalar(Connection conn, String sql, Object... params) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setObject(i + 1, params[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
    checks++;
  }

  private static void deleteTree(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
