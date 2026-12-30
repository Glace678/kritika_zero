// 【职责】确认可选错误物品字段不会阻断同一件装备其他已知数值。
// 【输入】新建临时 SQLite 与自编装备，不读取玩家资料或发放物品。
// 【边界】核对原数值类型、金钱与所有者代码不变，未知字段不得贡献战斗能力。
// 【入口】运行 main 并指定一个新的临时数据库文件。
package org.jfzr.game;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class Phase19StatusProjectionProof {
  public static void main(String[] args) throws Exception {
    Path path = Path.of(args[0]);
    if (Files.exists(path)) {
      throw new IllegalArgumentException("new fixture required");
    }
    try (var db = new Database(path.toString())) {
      var stats = new HashMap<String, Double>();
      var types = Map.of("Armor", "Float", "Broken", "Float", "Flavor", "wstring", "AttackPower", "Float");
      var item = new EquipmentSnapshot.Item("HELMET", 1, 2, "Teaching", null, 0, 1, 1, "LOW", 1,
          1, Map.of("Armor", 6f, "Flavor", 50f, "Broken", Float.NaN),
          Map.of("UnknownBase", 1000f, "AttackPower", 4f), 1, 0, Map.of());
      new StatusItemProjection(db).apply(stats, Map.of(), types, item, 0);
      double armor = StatusItemProjection.effectiveItemStatus(db, item, 0, "Armor", 6f);
      double attack = StatusItemProjection.effectiveItemStatus(db, item, 0, "AttackPower", 4f);
      if (!stats.equals(Map.of("Armor", armor, "AttackPower", attack))) {
        throw new AssertionError("unsupported optional field changed the panel: " + stats);
      }
      System.out.println("Equipment: optional unknown/text/non-finite fields omitted; independent real stats retained PASS");
    }
    verifyBaseStatusPanelDeduplication();
  }

  private static void verifyBaseStatusPanelDeduplication() throws Exception {
    Path tempRoot = Files.createTempDirectory("phase19-base-status-dedup");
    Path dbPath = tempRoot.resolve("dedup.db");
    Path resourceRoot = tempRoot.resolve("Resource");
    Path itemDir = resourceRoot.resolve("Common/Database/Item");
    Files.createDirectories(itemDir);
    Files.writeString(
        itemDir.resolve("BaseStatusOptionInfo.xml"),
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <allm>
          <item type="Apple::Sdb::BaseStatusOptionDetail">
            <Id value="TIER_FIXED_STR"/>
            <Statuses>
              <item><Id value="STR"/><ValueRange value="(10,10)"/></item>
            </Statuses>
            <IncreaseStep value="5"/>
            <MaxValue value="20"/>
            <MaxSteps value="2"/>
            <IncreaseGoldCost value="1000"/>
            <IncreaseMaterialItemId value="MAT_BASE_UP"/>
            <IncreaseMaterialCount value="1"/>
            <CooldownSeconds value="3600"/>
          </item>
        </allm>
        """);

    String prevRoot = System.getProperty("jfzr.resourceRoot");
    try {
      System.setProperty("jfzr.resourceRoot", resourceRoot.toString());
      try (var db = new Database(dbPath.toString())) {
        seedDeduplicationDb(db);
        var types = Map.of("STR", "Float");
        var projection = new StatusItemProjection(db);

        // 1. Unprogressed weapon with fixed EquipInfo_BaseStatusId (STR=10) projects STR=10.
        double beforeStr = projectSingleEquippedStr(db, resourceRoot, projection, types, 1001L, 1, 7001L);
        if (Math.abs(beforeStr - 10.0) > 0.001) {
          throw new AssertionError("Unprogressed baseStatus STR expected 10.0, got " + beforeStr);
        }

        // 2. Increase via 0x3028 (10 -> 15): panel STR must be strictly 15.0 (not 10 + 15 = 25).
        runIncrease(db, 1001, 0, 0);
        double afterStr = projectSingleEquippedStr(db, resourceRoot, projection, types, 1001L, 1, 7001L);
        if (Math.abs(afterStr - 15.0) > 0.001) {
          throw new AssertionError("Progressed baseStatus STR expected 15.0 (deduplicated), got " + afterStr);
        }

        // 3. Weapon with BOTH static primary STR=100 and fixed baseStatus STR=10 -> 110 before, 115 after.
        double primaryBefore = projectSingleEquippedStr(db, resourceRoot, projection, types, 1001L, 2, 7002L);
        if (Math.abs(primaryBefore - 110.0) > 0.001) {
          throw new AssertionError("Static primary + unprogressed baseStatus STR expected 110.0, got " + primaryBefore);
        }
        runIncrease(db, 1001, 0, 1);
        double primaryAfter = projectSingleEquippedStr(db, resourceRoot, projection, types, 1001L, 2, 7002L);
        if (Math.abs(primaryAfter - 115.0) > 0.001) {
          throw new AssertionError("Static primary + progressed baseStatus STR expected 115.0, got " + primaryAfter);
        }
        P12WaveRouter.shutdownBatchEngine(db);
      }
      System.out.println("Equipment: P12_BASE_STATUS panel deduplication and static primary stat preservation PASS");
    } finally {
      if (prevRoot == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", prevRoot);
      }
    }
  }

  private static void seedDeduplicationDb(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, updated_at TEXT)");
      st.execute("CREATE TABLE character_inventory(id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL DEFAULT 1, item_serial_hi INTEGER DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 1, grade TEXT DEFAULT 'RARE', durability REAL DEFAULT 100, stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0, expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE character_equipment(character_id INTEGER NOT NULL, slot TEXT NOT NULL, equip_id INTEGER NOT NULL, instance_id INTEGER, PRIMARY KEY(character_id, slot))");
      st.execute("CREATE TABLE item_detail(equip_id INTEGER PRIMARY KEY, item_def_id TEXT NOT NULL, item_level INTEGER, grade TEXT, attack_power REAL, src_file TEXT)");
      st.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, src_file TEXT, InventoryTab TEXT, EquipInfo_EquipPart TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, EquipInfo_BaseStatusId TEXT, EquipInfo_MaxDurability TEXT)");
      st.execute("CREATE TABLE weapon_display_config(equip_id INTEGER PRIMARY KEY, panel_attack_power REAL NOT NULL)");
      st.execute("CREATE TABLE equipment_level_status(level INTEGER NOT NULL, status_key TEXT NOT NULL, factor REAL NOT NULL, PRIMARY KEY(level, status_key))");
      st.execute("CREATE TABLE item_status_by_level(level INTEGER PRIMARY KEY, attack_power REAL)");
      st.execute("CREATE TABLE equipment_instance_status(instance_id INTEGER NOT NULL, kind TEXT NOT NULL CHECK(kind IN ('STATUS','BASE','ENHANCE')), status_key TEXT NOT NULL, value REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(instance_id, kind, status_key))");
      st.execute("INSERT INTO game_character(id, gold, dia) VALUES (1001, 50000, 0)");
      st.execute("INSERT INTO ItemInfo(row_id, Id, InventoryTab, EquipInfo_EquipPart, EquipInfo_BaseStatusId, EquipInfo_MaxDurability) VALUES (1, 'WEAPON_FIXED_BASE', 'EQUIPMENT_TAB', 'MAIN_WEAPON', 'TIER_FIXED_STR', '100')");
      st.execute("INSERT INTO ItemInfo(row_id, Id, InventoryTab, EquipInfo_EquipPart, EquipInfo_Status_key, EquipInfo_Status_value, EquipInfo_BaseStatusId, EquipInfo_MaxDurability) VALUES (2, 'WEAPON_FIXED_PRIMARY', 'EQUIPMENT_TAB', 'MAIN_WEAPON', 'STR', '100', 'TIER_FIXED_STR', '100')");
      st.execute("INSERT INTO item_detail(equip_id, item_def_id, item_level, grade) VALUES (1, 'WEAPON_FIXED_BASE', 1, 'RARE')");
      st.execute("INSERT INTO item_detail(equip_id, item_def_id, item_level, grade) VALUES (2, 'WEAPON_FIXED_PRIMARY', 1, 'RARE')");
      st.execute("INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, item_row_id, stack_count, equipped, tab) VALUES (7001, 1001, 0, 17001, 'WEAPON_FIXED_BASE', 1, 1, 0, 0)");
      st.execute("INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, item_row_id, stack_count, equipped, tab) VALUES (7002, 1001, 1, 17002, 'WEAPON_FIXED_PRIMARY', 2, 1, 0, 0)");
      st.execute("INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, tab) VALUES (7003, 1001, 0, 17003, 'MAT_BASE_UP', 10, 0, 1)");
    }
  }

  private static double projectSingleEquippedStr(
      Database db,
      Path resourceRoot,
      StatusItemProjection projection,
      Map<String, String> types,
      long charId,
      int equipId,
      long instanceId)
      throws Exception {
    int origSlot = instanceId == 7001L ? 0 : 1;
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("UPDATE character_inventory SET equipped = 1, slot_index = -1 WHERE id = " + instanceId);
      st.execute("INSERT OR REPLACE INTO character_equipment(character_id, slot, equip_id, instance_id) VALUES (" + charId + ", 'MAIN_WEAPON', " + equipId + ", " + instanceId + ")");
    }
    try {
      EquipmentDao dao = new EquipmentDao(db, resourceRoot.toString());
      EquipmentSnapshot snapshot = dao.snapshot(charId);
      var stats = new HashMap<String, Double>();
      projection.apply(stats, Map.of(), types, snapshot.items().get(0), 0);
      return stats.getOrDefault("STR", 0.0);
    } finally {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("DELETE FROM character_equipment WHERE character_id = " + charId + " AND instance_id = " + instanceId);
        st.execute("UPDATE character_inventory SET equipped = 0, slot_index = " + origSlot + " WHERE id = " + instanceId);
      }
    }
  }

  private static void runIncrease(Database db, int charId, int tab, int slot) {
    Session session = new Session("phase19-dedup-" + charId, null, null);
    session.characterId(charId);
    session.playerSerial(charId);
    session.account("dedup-tester");
    byte[] body = new PacketWriter().u32(0).u16(1).u32(tab).u16(slot).toByteArray();
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(
        db, session, new Packet(P12InventoryTransformService.OP_INCREASE_BASE_STATUS, body), sink::add);
    if (!handled || sink.size() != 1) {
      throw new AssertionError("Expected 1 reply for 0x3028");
    }
    Map<String, Object> reply = P12BinaryWireCodec.decodeReply(
        P12BinaryWireCodec.route(P12InventoryTransformService.OP_INCREASE_BASE_STATUS), sink.get(0).body());
    if (((Number) reply.get("Result")).intValue() != 0) {
      throw new AssertionError("0x3028 failed unexpectedly: " + reply);
    }
  }
}
