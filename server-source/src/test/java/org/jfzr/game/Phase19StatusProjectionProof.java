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
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class Phase19StatusProjectionProof {
  private static final int OP_INCREASE_BASE_STATUS = 0x3028;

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
      System.out.println("Equipment: optional unknown/text/non-finite fields omitted; "
          + "independent real stats retained PASS");
      combatPower(db);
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
            <Id value="TIER_FIXED_BASE"/>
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
      try (Database db = new Database(dbPath.toString())) {
        seedBaseStatusDedupFixture(db);
        Map<String, String> types = Map.of("STR", "Float");
        EquipmentDao dao = new EquipmentDao(db, resourceRoot.toString());
        StatusItemProjection projection = new StatusItemProjection(db);

        // 1. Un-progressed item must still project static baseStatus STR=10.
        EquipmentSnapshot staticSnap = dao.snapshot(1002);
        Map<String, Double> staticStats = new HashMap<>();
        projection.apply(staticStats, Map.of(), types, staticSnap.items().get(0), 0);
        double expectedStatic = StatusItemProjection.effectiveItemStatus(db, staticSnap.items().get(0), 0, "STR", 10f);
        if (Math.abs(staticStats.getOrDefault("STR", 0.0) - expectedStatic) > 0.001) {
          throw new AssertionError("Un-progressed static baseStatus STR expected " + expectedStatic + ", got " + staticStats);
        }

        // 2. Progress item via 0x3028 from STR=10 to STR=15, then equip and project.
        Session session = new Session("dedup-test", null, null);
        session.characterId(1001);
        session.playerSerial(1001);
        session.account("dedup-tester");
        byte[] body = new PacketWriter().u32(0).u16(1).u32(0).u16(0).toByteArray();
        List<Packet> sink = new ArrayList<>();
        boolean handled = P12WaveRouter.dispatch(db, session, new Packet(OP_INCREASE_BASE_STATUS, body), sink::add);
        Map<String, Object> reply =
            P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(OP_INCREASE_BASE_STATUS), sink.get(0).body());
        if (!handled || ((Number) reply.get("Result")).intValue() != 0) {
          throw new AssertionError("0x3028 increase failed in dedup proof: " + reply);
        }
        exec(db, "UPDATE character_inventory SET equipped = 1, slot_index = -1 WHERE id = 6001");
        exec(db, "INSERT INTO character_equipment(character_id, slot, equip_id, instance_id) VALUES (1001, 'MAIN_WEAPON', 1, 6001)");

        EquipmentSnapshot progSnap = dao.snapshot(1001);
        EquipmentSnapshot.Item progItem = progSnap.items().get(0);
        if (!progItem.baseStatus().isEmpty()) {
          throw new AssertionError("Progressed item static baseStatus must be deduplicated: " + progItem.baseStatus());
        }
        Map<String, Double> progStats = new HashMap<>();
        projection.apply(progStats, Map.of(), types, progItem, 0);
        double expectedProg = StatusItemProjection.effectiveItemStatus(db, progItem, 0, "STR", 15f);
        if (Math.abs(progStats.getOrDefault("STR", 0.0) - expectedProg) > 0.001) {
          throw new AssertionError("Progressed item STR must be single 15 (not 10+15=25), expected " + expectedProg + ", got " + progStats);
        }

        // 3. Item with level-scaled primary STR=50*2=100 plus baseStatus STR=10 -> after 0x3028 to 15 must project 115.
        byte[] scaledBody = new PacketWriter().u32(0).u16(1).u32(0).u16(1).toByteArray();
        sink.clear();
        P12WaveRouter.dispatch(db, session, new Packet(OP_INCREASE_BASE_STATUS, scaledBody), sink::add);
        Map<String, Object> scaledReply =
            P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(OP_INCREASE_BASE_STATUS), sink.get(0).body());
        if (((Number) scaledReply.get("Result")).intValue() != 0) {
          throw new AssertionError("0x3028 on scaled primary stat item failed: " + scaledReply);
        }
        exec(db, "UPDATE character_inventory SET equipped = 1, slot_index = -1 WHERE id = 6003");
        exec(db, "INSERT INTO character_equipment(character_id, slot, equip_id, instance_id) VALUES (1001, 'SUB_WEAPON', 2, 6003)");

        EquipmentSnapshot combinedSnap = dao.snapshot(1001);
        EquipmentSnapshot.Item scaledItem = combinedSnap.item("SUB_WEAPON");
        Map<String, Double> scaledStats = new HashMap<>();
        projection.apply(scaledStats, Map.of(), types, scaledItem, 0);
        double expectedScaled = StatusItemProjection.effectiveItemStatus(db, scaledItem, 0, "STR", 115f);
        if (Math.abs(scaledStats.getOrDefault("STR", 0.0) - expectedScaled) > 0.001) {
          throw new AssertionError("Scaled primary STR(100) + progressed base STR(15) expected " + expectedScaled + ", got " + scaledStats);
        }

        P12WaveRouter.shutdownBatchEngine(db);
        System.out.println("Equipment: P12_BASE_STATUS deduplicated against static baseStatus while preserving scaled primary stats PASS");
      }
    } finally {
      if (prevRoot == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", prevRoot);
      }
    }
  }

  private static void seedBaseStatusDedupFixture(Database db) throws Exception {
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
      st.execute("CREATE TABLE character_skill(character_id INTEGER NOT NULL)");
      st.execute("CREATE TABLE character_quest_permanent_stat(character_id INTEGER NOT NULL)");
      st.execute("CREATE TABLE guild_member(character_id INTEGER NOT NULL, guild_id INTEGER NOT NULL)");
      st.execute("CREATE TABLE game_guild(id INTEGER PRIMARY KEY, level INTEGER NOT NULL DEFAULT 1)");

      st.execute("INSERT INTO game_character(id, gold, dia) VALUES (1001, 50000, 0)");
      st.execute("INSERT INTO game_character(id, gold, dia) VALUES (1002, 50000, 0)");
      st.execute("INSERT INTO equipment_level_status(level, status_key, factor) VALUES (60, 'STR', 2.0)");
      st.execute("INSERT INTO ItemInfo(row_id, Id, InventoryTab, EquipInfo_EquipPart, EquipInfo_BaseStatusId, EquipInfo_MaxDurability) VALUES (1, 'WEAPON_FIXED_BASE', 'EQUIPMENT_TAB', 'MAIN_WEAPON', 'TIER_FIXED_BASE', '100')");
      st.execute("INSERT INTO ItemInfo(row_id, Id, InventoryTab, EquipInfo_EquipPart, EquipInfo_Status_key, EquipInfo_Status_value, EquipInfo_BaseStatusId, EquipInfo_MaxDurability) VALUES (2, 'WEAPON_SCALED_STR', 'EQUIPMENT_TAB', 'SUB_WEAPON', 'STR', '50', 'TIER_FIXED_BASE', '100')");
      st.execute("INSERT INTO item_detail(equip_id, item_def_id, item_level, grade) VALUES (1, 'WEAPON_FIXED_BASE', 60, 'RARE')");
      st.execute("INSERT INTO item_detail(equip_id, item_def_id, item_level, grade) VALUES (2, 'WEAPON_SCALED_STR', 60, 'RARE')");
      st.execute("INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, item_row_id, stack_count, equipped, tab) VALUES (6001, 1001, 0, 20001, 'WEAPON_FIXED_BASE', 1, 1, 0, 0)");
      st.execute("INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, item_row_id, stack_count, equipped, tab) VALUES (6002, 1002, -1, 20002, 'WEAPON_FIXED_BASE', 1, 1, 1, 0)");
      st.execute("INSERT INTO character_equipment(character_id, slot, equip_id, instance_id) VALUES (1002, 'MAIN_WEAPON', 1, 6002)");
      st.execute("INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, item_row_id, stack_count, equipped, tab) VALUES (6003, 1001, 1, 20003, 'WEAPON_SCALED_STR', 2, 1, 0, 0)");
      st.execute("INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, tab) VALUES (6010, 1001, 0, 20010, 'MAT_BASE_UP', 5, 0, 1)");
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void combatPower(Database db) throws Exception {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, BaseStatusId TEXT)");
      sql.execute("INSERT INTO ClassInfo VALUES (1,'Fixture','Strength'),(2,'Fixture','Other'),(3,'NoPrimary',NULL)");
      sql.execute("CREATE TABLE stage_combat_power_setting(key TEXT PRIMARY KEY,value REAL NOT NULL,source TEXT NOT NULL)");
      sql.execute("CREATE TABLE stage_combat_power_critical_requirement(level INTEGER PRIMARY KEY,required_rating REAL NOT NULL,source TEXT NOT NULL)");
      sql.execute("INSERT INTO stage_combat_power_critical_requirement VALUES (1,10,'fixture')");
      sql.execute("""
          INSERT INTO stage_combat_power_setting VALUES
          ('percent',100,'fixture'),('attack_factor',1,'fixture'),('primary_step',10,'fixture'),
          ('primary_step_bonus',0.1,'fixture'),('primary_linear',0,'fixture'),
          ('critical_BaseProbability',0.1,'fixture'),('critical_DeltaPerValueDiff',0.2,'fixture'),
          ('critical_Min',0,'fixture'),('critical_Max',1,'fixture')
          """);
    }
    var power = new StageCombatPowerCalculator(db);
    var stats = Map.of("AttackPower", 100d, "AttackSpeed", 1d, "CriticalRating", 10d,
        "CriticalDamageRate", 1.5d, "Strength", 20d, "Other", 50d);
    assertPower(126f, power.calculate("Fixture", 1, stats));
    assertPower(105f, power.calculate("NoPrimary", 1, stats));
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("UPDATE stage_combat_power_setting SET value=2 WHERE key='attack_factor'");
    }
    assertPower(252f, power.calculate("Fixture", 1, stats));
    expectPowerFailure(power, "Unknown", 1, stats, "Unknown combat power class");
    expectPowerFailure(power, "Fixture", 2, stats, "Missing critical rating requirement for level2");
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("DELETE FROM stage_combat_power_setting");
    }
    expectPowerFailure(power, "Fixture", 1, stats, "Missing combat power settingpercent");
    System.out.println("Combat power: class ordering, null primary, fresh catalogue and missing rules PASS");
  }

  private static void assertPower(float expected, float actual) {
    if (Float.floatToIntBits(expected) != Float.floatToIntBits(actual)) {
      throw new AssertionError("combat power changed: " + expected + " vs " + actual);
    }
  }

  private static void expectPowerFailure(StageCombatPowerCalculator power, String role, int level,
      Map<String, Double> stats, String details) {
    try {
      power.calculate(role, level, stats);
    } catch (IllegalStateException expected) {
      if (expected.getCause() != null && details.equals(expected.getCause().getMessage())) {
        return;
      }
      throw expected;
    }
    throw new AssertionError("Missing authored combat rule did not fail: " + details);
  }

}
