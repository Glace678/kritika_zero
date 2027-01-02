// 【模块职责】验证 0xCC18 宝石合成在 JewelSocketSchema 中的 ItemInfo 元数据解析、缺项 fail-closed 与负槽过滤。
// 【上游入口与下游输出】通过 JewelSocketService / P12WaveHandlers 驱动 0xCC18，核对 SQLite 落库与 InventorySlotSync。
// 【线程模型与不变量】每个用例使用独立临时 SQLite 库与 XML 夹具；测试结束后恢复 JewelRuleCatalog 状态并清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整宝石产出元数据解析或叠堆过滤逻辑后，用 java -ea 运行本回归。

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.util.InventoryTabIndex;

public final class JewelSocketOutputMetadataAndSlotFilterRegression {
  private static final int JEWEL_TAB = InventoryTabIndex.of("JEWEL_TAB");
  private static final int MATERIAL_TAB = InventoryTabIndex.of("MATERIAL_TAB");
  private static int assertions;

  private JewelSocketOutputMetadataAndSlotFilterRegression() {}

  public static void main(String[] args) throws Exception {
    try {
      verifyNewStackResolvesItemInfoMetadata();
      verifyMissingItemInfoEntryFailsClosedAndRollsBack();
      verifyNegativeSlotIgnoredWhenStackingAndSyncing();
      verifyNegativeOnlySlotAllocatesValidNewSlot();
      verifyMinimalDbWithoutItemInfoRemainsCompatible();
      System.out.println(
          "PASS JewelSocketOutputMetadataAndSlotFilterRegression assertions=" + assertions);
    } finally {
      JewelRuleCatalog.clearTestOverride();
      JewelRuleCatalog.clearCache();
      System.clearProperty(JewelRuleCatalog.DATABASE_DIR_PROP);
    }
  }

  private static void verifyNewStackResolvesItemInfoMetadata() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-jewel-meta-ok-");
    Path dbPath = dir.resolve("meta-ok.db");
    Path xmlRoot = writeCombineXmlFixture(dir);
    JewelRuleCatalog.setTestOverride(JewelRuleCatalog.loadFromDirectory(xmlRoot));
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, Grade TEXT)");
        st.execute("INSERT INTO ItemInfo(row_id, Id, Grade) VALUES (77, 'Jewel_Ruby_Lv2', 'EPIC')");
      }
      insertCharacter(db, 1001, "MetaHero", 10_000L);
      insertItem(db, 1001, JEWEL_TAB, 0, "Jewel_Ruby_Lv1", 2);
      insertItem(db, 1001, MATERIAL_TAB, 0, "Mat_Catalyst_01", 1);

      Map<String, Object> reply = invokeCombine(db, 1001, "MetaHero", JEWEL_TAB, 0, MATERIAL_TAB, 0);
      check(intVal(reply, "Result") == 0, "用例 1：有 ItemInfo 表的新堆叠合成返回 Result=0");
      check("Jewel_Ruby_Lv2".equals(reply.get("OutputJewelId")) && longVal(reply, "StackCount") == 1L,
          "用例 1：返回正确 OutputJewelId 与 StackCount");

      try (Connection conn = db.open();
          PreparedStatement ps = conn.prepareStatement(
              "SELECT item_row_id, grade, slot_index, stack_count FROM character_inventory "
                  + "WHERE character_id = ? AND item_id = 'Jewel_Ruby_Lv2'")) {
        ps.setInt(1, 1001);
        try (ResultSet rs = ps.executeQuery()) {
          check(rs.next(), "用例 1：成功写入 Jewel_Ruby_Lv2 新行");
          check(rs.getLong(1) == 77L, "用例 1：item_row_id == 77");
          check("EPIC".equals(rs.getString(2)), "用例 1：grade == EPIC");
          check(rs.getInt(3) >= 0 && rs.getInt(4) == 1, "用例 1：新行槽位非负且堆叠为 1");
          check(!rs.next(), "用例 1：仅写入 1 条产出记录");
        }
      }
    } finally {
      JewelRuleCatalog.clearTestOverride();
      cleanupDir(dir);
    }
  }

  private static void verifyMissingItemInfoEntryFailsClosedAndRollsBack() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-jewel-meta-missing-");
    Path dbPath = dir.resolve("meta-missing.db");
    Path xmlRoot = writeCombineXmlFixture(dir);
    JewelRuleCatalog.setTestOverride(JewelRuleCatalog.loadFromDirectory(xmlRoot));
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, Grade TEXT)");
        st.execute("INSERT INTO ItemInfo(row_id, Id, Grade) VALUES (11, 'Jewel_Ruby_Lv1', 'RARE')");
      }
      insertCharacter(db, 1002, "FailClosedHero", 10_000L);
      insertItem(db, 1002, JEWEL_TAB, 0, "Jewel_Ruby_Lv1", 2);
      insertItem(db, 1002, MATERIAL_TAB, 0, "Mat_Catalyst_01", 1);

      Map<String, Object> reply =
          invokeCombine(db, 1002, "FailClosedHero", JEWEL_TAB, 0, MATERIAL_TAB, 0);
      check(intVal(reply, "Result") == 1, "用例 2：ItemInfo 缺少产出 Id 返回 Result=1");
      check("".equals(reply.get("OutputJewelId")) && longVal(reply, "StackCount") == 0L,
          "用例 2：被拒后返回空产出");
      check(!reply.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
          "用例 2：被拒后不发送库存同步");
      check(queryGold(db, 1002) == 10_000L, "用例 2：金币整事务回滚不变");
      check(queryStack(db, 1002, "Jewel_Ruby_Lv1") == 2, "用例 2：输入宝石整事务回滚不变");
      check(queryStack(db, 1002, "Mat_Catalyst_01") == 1, "用例 2：催化材料整事务回滚不变");
      check(queryStack(db, 1002, "Jewel_Ruby_Lv2") == 0, "用例 2：未铸造孤儿产出宝石");
    } finally {
      JewelRuleCatalog.clearTestOverride();
      cleanupDir(dir);
    }
  }

  private static void verifyNegativeSlotIgnoredWhenStackingAndSyncing() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-jewel-neg-slot-");
    Path dbPath = dir.resolve("neg-slot.db");
    Path xmlRoot = writeCombineXmlFixture(dir);
    JewelRuleCatalog.setTestOverride(JewelRuleCatalog.loadFromDirectory(xmlRoot));
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db);
      insertCharacter(db, 1003, "NegSlotHero", 10_000L);
      insertItem(db, 1003, JEWEL_TAB, 0, "Jewel_Ruby_Lv1", 2);
      insertItem(db, 1003, MATERIAL_TAB, 0, "Mat_Catalyst_01", 1);
      long negRowId = insertItem(db, 1003, JEWEL_TAB, -1, "Jewel_Ruby_Lv2", 5);
      long posRowId = insertItem(db, 1003, JEWEL_TAB, 3, "Jewel_Ruby_Lv2", 2);

      Map<String, Object> reply =
          invokeCombine(db, 1003, "NegSlotHero", JEWEL_TAB, 0, MATERIAL_TAB, 0);
      check(intVal(reply, "Result") == 0, "用例 3：存在负槽时合成成功");
      check(queryStackById(db, negRowId) == 5, "用例 3：slot_index=-1 行堆叠保持 5 不变");
      check(queryStackById(db, posRowId) == 3, "用例 3：slot_index=3 行堆叠 +1 变为 3");

      @SuppressWarnings("unchecked")
      List<InventorySlotSync> syncs =
          (List<InventorySlotSync>) reply.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY);
      check(syncs != null && !syncs.isEmpty(), "用例 3：返回了 InventorySlotSync 列表");
      boolean syncedSlot3 = false;
      for (InventorySlotSync sync : syncs) {
        check(sync.slot() >= 0, "用例 3：InventorySlotSync 槽位非负 actual=" + sync.slot());
        if (sync.tab() == JEWEL_TAB && sync.slot() == 3) {
          syncedSlot3 = true;
        }
      }
      check(syncedSlot3, "用例 3：InventorySlotSync 包含合法槽位 slot=3");
    } finally {
      JewelRuleCatalog.clearTestOverride();
      cleanupDir(dir);
    }
  }

  private static void verifyNegativeOnlySlotAllocatesValidNewSlot() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-jewel-neg-only-");
    Path dbPath = dir.resolve("neg-only.db");
    Path xmlRoot = writeCombineXmlFixture(dir);
    JewelRuleCatalog.setTestOverride(JewelRuleCatalog.loadFromDirectory(xmlRoot));
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, Grade TEXT)");
        st.execute("INSERT INTO ItemInfo(row_id, Id, Grade) VALUES (88, 'Jewel_Ruby_Lv2', 'LEGEND')");
      }
      insertCharacter(db, 1004, "NegOnlyHero", 10_000L);
      insertItem(db, 1004, JEWEL_TAB, 0, "Jewel_Ruby_Lv1", 2);
      insertItem(db, 1004, MATERIAL_TAB, 0, "Mat_Catalyst_01", 1);
      long negRowId = insertItem(db, 1004, JEWEL_TAB, -1, "Jewel_Ruby_Lv2", 4);

      Map<String, Object> reply =
          invokeCombine(db, 1004, "NegOnlyHero", JEWEL_TAB, 0, MATERIAL_TAB, 0);
      check(intVal(reply, "Result") == 0, "边界用例：仅有负槽时合成成功并分配新槽");
      check(queryStackById(db, negRowId) == 4, "边界用例：slot_index=-1 行保持不变");
      try (Connection conn = db.open();
          PreparedStatement ps = conn.prepareStatement(
              "SELECT item_row_id, grade, slot_index, stack_count FROM character_inventory "
                  + "WHERE character_id = ? AND item_id = 'Jewel_Ruby_Lv2' AND slot_index >= 0")) {
        ps.setInt(1, 1004);
        try (ResultSet rs = ps.executeQuery()) {
          check(rs.next(), "边界用例：分配了非负新槽行");
          check(rs.getLong(1) == 88L && "LEGEND".equals(rs.getString(2)),
              "边界用例：新槽行写入 ItemInfo 真实 row_id=88 与 grade=LEGEND");
          check(rs.getInt(3) >= 0 && rs.getInt(4) == 1, "边界用例：新槽位非负且堆叠为 1");
        }
      }
    } finally {
      JewelRuleCatalog.clearTestOverride();
      cleanupDir(dir);
    }
  }

  private static void verifyMinimalDbWithoutItemInfoRemainsCompatible() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-jewel-no-iteminfo-");
    Path dbPath = dir.resolve("no-iteminfo.db");
    Path xmlRoot = writeCombineXmlFixture(dir);
    JewelRuleCatalog.setTestOverride(JewelRuleCatalog.loadFromDirectory(xmlRoot));
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db);
      insertCharacter(db, 1005, "MinimalHero", 10_000L);
      insertItem(db, 1005, JEWEL_TAB, 0, "Jewel_Ruby_Lv1", 2);
      insertItem(db, 1005, MATERIAL_TAB, 0, "Mat_Catalyst_01", 1);

      Map<String, Object> reply =
          invokeCombine(db, 1005, "MinimalHero", JEWEL_TAB, 0, MATERIAL_TAB, 0);
      check(intVal(reply, "Result") == 0, "用例 4：无 ItemInfo 表时合成向后兼容成功");
      try (Connection conn = db.open();
          PreparedStatement ps = conn.prepareStatement(
              "SELECT item_row_id, grade, stack_count FROM character_inventory "
                  + "WHERE character_id = ? AND item_id = 'Jewel_Ruby_Lv2'")) {
        ps.setInt(1, 1005);
        try (ResultSet rs = ps.executeQuery()) {
          check(rs.next(), "用例 4：无 ItemInfo 表成功发放 Jewel_Ruby_Lv2");
          check(rs.getLong(1) == 0L && "RARE".equals(rs.getString(2)) && rs.getInt(3) == 1,
              "用例 4：无 ItemInfo 表安全回退默认 item_row_id=0 与 grade=RARE");
        }
      }
    } finally {
      JewelRuleCatalog.clearTestOverride();
      cleanupDir(dir);
    }
  }

  private static Map<String, Object> invokeCombine(
      Database db, int charId, String account, int jewelTab, int jewelSlot, int matTab, int matSlot) {
    Session session = new Session("jewel-meta-test-" + charId, null, null);
    session.characterId(charId);
    session.account(account);
    P12WaveStateDao dao = new P12WaveStateDao(db);
    Map<String, Object> overrides = new LinkedHashMap<>();
    JewelSocketService.upgradeJewelItem(
        dao,
        charId,
        session,
        new Packet(
            P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM,
            JewelSocketService.encodeCombineRequest(jewelTab, jewelSlot, matTab, matSlot)),
        overrides);
    return overrides;
  }

  private static Path writeCombineXmlFixture(Path baseDir) throws Exception {
    Path dbDir = baseDir.resolve("Database");
    Path itemDir = dbDir.resolve("Item");
    Files.createDirectories(itemDir);
    Files.writeString(
        itemDir.resolve("EquipmentJewelSocketInfo.xml"),
        "<EquipmentJewelSocketInfo/>\n");
    Files.writeString(
        itemDir.resolve("JewelInfo.xml"),
        "<JewelInfo/>\n");
    Files.writeString(
        itemDir.resolve("EnchantJewelCombineInfo.xml"),
        """
        <EnchantJewelCombineInfo>
          <Recipe RecipeId="Combine_Ruby_1_to_2" InputJewelId="Jewel_Ruby_Lv1" InputCount="2"
                  MaterialItemId="Mat_Catalyst_01" MaterialCount="1" GoldCost="1200"
                  OutputJewelId="Jewel_Ruby_Lv2" OutputCount="1" OutputTab="JEWEL_TAB"/>
        </EnchantJewelCombineInfo>
        """);
    return dbDir;
  }

  private static void seedStockTables(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, name TEXT, account_id INTEGER NOT NULL, "
              + "level INTEGER NOT NULL DEFAULT 60, class_id INTEGER NOT NULL DEFAULT 1, "
              + "gold INTEGER NOT NULL, dia INTEGER NOT NULL, updated_at TEXT)");
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0, "
              + "item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, "
              + "grade TEXT DEFAULT 'RARE', durability REAL DEFAULT 100.0, "
              + "stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0, "
              + "tab INTEGER NOT NULL DEFAULT 0, expire_time TEXT)");
    }
  }

  private static void insertCharacter(Database db, int id, String name, long gold) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO game_character(id, name, account_id, gold, dia) VALUES (?, ?, ?, ?, 0)")) {
      ps.setInt(1, id);
      ps.setString(2, name);
      ps.setInt(3, id);
      ps.setLong(4, gold);
      ps.executeUpdate();
    }
  }

  private static long insertItem(
      Database db, int charId, int tab, int slot, String itemId, int stack) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, "
                + "item_serial_hi, item_id, item_row_id, stack_count, equipped, tab) "
                + "VALUES (?, ?, ?, ?, 0, ?, 0, ?, 0, ?)",
            Statement.RETURN_GENERATED_KEYS)) {
      ps.setInt(1, charId);
      ps.setInt(2, 21346 + slot);
      ps.setInt(3, slot);
      ps.setLong(4, charId * 1000L + tab * 100L + (slot + 10));
      ps.setString(5, itemId);
      ps.setInt(6, stack);
      ps.setInt(7, tab);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        return keys.next() ? keys.getLong(1) : 0L;
      }
    }
  }

  private static long queryGold(Database db, int charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static int queryStack(Database db, int charId, String itemId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
                + "WHERE character_id = ? AND item_id = ?")) {
      ps.setInt(1, charId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int queryStackById(Database db, long rowId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT stack_count FROM character_inventory WHERE id = ?")) {
      ps.setLong(1, rowId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int intVal(Map<String, Object> map, String key) {
    Object value = map.get(key);
    return value instanceof Number number ? number.intValue() : -1;
  }

  private static long longVal(Map<String, Object> map, String key) {
    Object value = map.get(key);
    return value instanceof Number number ? number.longValue() : -1L;
  }

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("JewelSocketOutputMetadataAndSlotFilterRegression failed: " + label);
    }
  }

  private static void cleanupDir(Path dir) {
    P12WaveRouter.shutdownAllBatchEngines();
    try (var walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder()).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // temp directory cleanup best-effort
        }
      });
    } catch (Exception ignored) {
      // temp directory cleanup best-effort
    }
  }
}
