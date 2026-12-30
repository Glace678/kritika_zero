package org.jfzr.feature;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ActorInventoryNativeCodec;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class BaseStatusProgressionRegression {
  private static final int CHAR_ID = 1001;
  private static final int OTHER_CHAR_ID = 2002;
  private static final long WEAPON_INSTANCE_ID = 5001L;

  public static void main(String[] args) throws Exception {
    Path tempRoot = Files.createTempDirectory("base-status-progression-reg");
    Path dbPath = tempRoot.resolve("stock.db");
    Path resourceRoot = tempRoot.resolve("Resource");
    String prevResourceRoot = System.getProperty("jfzr.resourceRoot");
    try {
      writeXmlFixtures(resourceRoot);
      System.setProperty("jfzr.resourceRoot", resourceRoot.toString());
      try (Database db = new Database(dbPath.toString())) {
        seedStockSchema(db);
        Session session = makeSession(CHAR_ID, "tester");

        verifyIndependentDdlAndInsufficientRollback(db, session);
        verifyIncreaseClosedLoopAndCap(db, session, resourceRoot);
        verifyOverrideClosedLoopAndConflictGuard(db, session, resourceRoot);
        verifyChangeCooldownAndWhitelist(db, session);
        verifyNonOwnerAndMalformedRejected(db, session);
        verifyNonEquipmentEquippedAndExpiredRejected(db, session);
        verifyMissingXmlFailClosed(db, session, tempRoot.resolve("EmptyResource"));
        verifyInventorySlotSyncAndWire60812(tempRoot.resolve("sync.db"), resourceRoot);
        P12WaveRouter.shutdownBatchEngine(db);
      }
      System.out.println("BaseStatusProgressionRegression PASS");
    } finally {
      if (prevResourceRoot == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", prevResourceRoot);
      }
    }
  }

  private static void verifyIndependentDdlAndInsufficientRollback(Database db, Session session)
      throws Exception {
    exec(db, "UPDATE game_character SET gold = 100 WHERE id = " + CHAR_ID);
    Map<String, Object> rejected =
        dispatchDecode(db, session, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 0));
    check(asInt(rejected.get("Result")) != 0, "Insufficient gold must fail-closed");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID) == 100L,
        "Gold must roll back on rejection");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5002") == 5L,
        "Material must roll back on rejection");
    check(queryLong(db, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p12_base_status_state'") == 1L,
        "Independent DDL must survive business rollback");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_base_status_state") == 0L,
        "No state rows after rolled-back attempt");

    exec(db, "UPDATE game_character SET gold = 50000 WHERE id = " + CHAR_ID);
  }

  private static void verifyIncreaseClosedLoopAndCap(
      Database db, Session session, Path resourceRoot) throws Exception {
    long revBefore = queryRevision(db, CHAR_ID);
    Map<String, Object> r1 =
        dispatchDecode(db, session, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 0));
    check(asInt(r1.get("Result")) == 0, "First 0x3028 must succeed");
    check(Math.abs(((Number) r1.get("Value")).floatValue() - 15.0f) < 0.001f,
        "First 0x3028 Value expected 15.0, got " + r1.get("Value"));
    check(queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID) == 49000L,
        "0x3028 must deduct 1000 gold");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5002") == 4L,
        "0x3028 must deduct 1 increase material");
    check(queryLong(db, "SELECT COUNT(*) FROM equipment_instance_status WHERE instance_id = 5001 AND kind = 'BASE'") == 0L,
        "Must never write kind='BASE'");
    check(queryLong(db, "SELECT COUNT(*) FROM equipment_instance_status WHERE instance_id = 5001 AND kind = 'STATUS' AND source = 'P12_BASE_STATUS' AND status_key = 'STR'") == 1L,
        "Must persist resolved final value as kind='STATUS' source='P12_BASE_STATUS'");

    verifyEquippedSnapshot(db, resourceRoot, "STR", 15.0f, null);
    check(queryRevision(db, CHAR_ID) > revBefore, "GearRevisionSchema trigger must bump p3_status_revision on equip");

    Map<String, Object> r2 =
        dispatchDecode(db, session, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 0));
    check(asInt(r2.get("Result")) == 0, "Second 0x3028 must succeed");
    check(Math.abs(((Number) r2.get("Value")).floatValue() - 20.0f) < 0.001f,
        "Second 0x3028 Value expected 20.0, got " + r2.get("Value"));

    long goldAtCap = queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID);
    long matAtCap = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5002");
    Map<String, Object> r3 =
        dispatchDecode(db, session, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 0));
    check(asInt(r3.get("Result")) != 0, "Third 0x3028 exceeding maxSteps=2 must fail-closed");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID) == goldAtCap,
        "Cap rejection must not deduct gold");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5002") == matAtCap,
        "Cap rejection must not deduct material");
  }

  private static void verifyOverrideClosedLoopAndConflictGuard(
      Database db, Session session, Path resourceRoot) throws Exception {
    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID);
    Map<String, Object> res =
        dispatchDecode(
            db, session, P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, overrideSlotBody(0, 0, 1, 2));
    check(asInt(res.get("Result")) == 0, "0x3161 override must succeed");
    check("INT".equals(res.get("StatusId")), "0x3161 StatusId expected INT, got " + res.get("StatusId"));
    check(Math.abs(((Number) res.get("Value")).floatValue() - 40.0f) < 0.001f,
        "0x3161 Value expected 40.0, got " + res.get("Value"));
    check(queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID) == goldBefore - 1500L,
        "0x3161 must deduct 1500 gold");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5004") == 1L,
        "0x3161 must consume 1 override stone");

    verifyEquippedSnapshot(db, resourceRoot, "INT", 40.0f, "STR");

    exec(
        db,
        "INSERT INTO equipment_instance_status(instance_id, kind, status_key, value, source) "
            + "VALUES (5001, 'STATUS', 'VIT', 99.0, 'IDENTIFICATION')");
    long goldBeforeConflict = queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID);
    Map<String, Object> conflict =
        dispatchDecode(
            db, session, P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, overrideSlotBody(0, 0, 1, 3));
    check(asInt(conflict.get("Result")) != 0,
        "Override colliding with foreign IDENTIFICATION status_key must fail-closed");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID) == goldBeforeConflict,
        "Conflict rejection must roll back gold");
    check(queryLong(db, "SELECT COUNT(*) FROM equipment_instance_status WHERE instance_id = 5001 AND status_key = 'VIT' AND source = 'IDENTIFICATION'") == 1L,
        "Foreign IDENTIFICATION row must remain intact");
  }

  private static void verifyChangeCooldownAndWhitelist(Database db, Session session)
      throws Exception {
    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID);
    Map<String, Object> bad =
        dispatchDecode(db, session, P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(0, 0, "HACK_STAT"));
    check(asInt(bad.get("Result")) != 0, "Non-whitelist BaseStatusId must fail-closed");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID) == goldBefore,
        "Non-whitelist rejection must not deduct gold");

    Map<String, Object> ok =
        dispatchDecode(db, session, P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(0, 0, "AGI"));
    check(asInt(ok.get("Result")) == 0, "Whitelisted 0xEF6B AGI must succeed");
    check("AGI".equals(ok.get("ChangedBaseStatusId")),
        "0xEF6B ChangedBaseStatusId expected AGI, got " + ok.get("ChangedBaseStatusId"));
    long blockExp = ((Number) ok.get("BlockExpiration")).longValue();
    check(blockExp > 0L, "0xEF6B BlockExpiration must be > 0, got " + blockExp);
    check(queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID) == goldBefore - 2000L,
        "0xEF6B must deduct 2000 gold");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5003") == 2L,
        "0xEF6B must deduct 1 change material");

    long goldAfterChange = queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID);
    Map<String, Object> onCooldown =
        dispatchDecode(db, session, P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(0, 0, "STR"));
    check(asInt(onCooldown.get("Result")) != 0, "0xEF6B during cooldown must fail-closed");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID) == goldAfterChange,
        "Cooldown rejection must not deduct gold");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5003") == 2L,
        "Cooldown rejection must not deduct material");
  }

  private static void verifyNonOwnerAndMalformedRejected(Database db, Session session)
      throws Exception {
    Session other = makeSession(OTHER_CHAR_ID, "intruder");

    Map<String, Object> nonOwner =
        dispatchDecode(db, other, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 0));
    check(asInt(nonOwner.get("Result")) != 0, "Non-owner equipment access must fail-closed");

    Map<String, Object> emptyInc =
        dispatchDecode(db, session, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, new byte[0]);
    Map<String, Object> truncOvr =
        dispatchDecode(db, session, P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, new byte[] {1, 2, 3});
    Map<String, Object> emptyChg =
        dispatchDecode(db, session, P12InventoryTransformService.OP_CHANGE_BASE_STATUS, new byte[0]);
    check(asInt(emptyInc.get("Result")) != 0, "Empty 0x3028 must reject safely");
    check(asInt(truncOvr.get("Result")) != 0, "Truncated 0x3161 must reject safely");
    check(asInt(emptyChg.get("Result")) != 0, "Empty 0xEF6B must reject safely");
  }

  private static void verifyNonEquipmentEquippedAndExpiredRejected(Database db, Session session)
      throws Exception {
    exec(db, "UPDATE game_character SET gold = 50000 WHERE id = " + CHAR_ID);
    exec(db, "UPDATE character_inventory SET stack_count = 5 WHERE id = 5002");
    exec(db, "UPDATE character_inventory SET stack_count = 3 WHERE id = 5003");
    exec(db, "UPDATE character_inventory SET stack_count = 2 WHERE id = 5004");
    exec(db, "UPDATE character_inventory SET equipped = 1, slot_index = 1 WHERE id = 5011");
    exec(
        db,
        "INSERT OR REPLACE INTO character_equipment(character_id, slot, equip_id, instance_id) "
            + "VALUES (1001, 'SUB_WEAPON', 3, 5011)");

    assertTargetRejectedAllOps(db, session, 5010L, 1, 10, "Consumable stack HP_Potion");
    assertTargetRejectedAllOps(db, session, 5011L, 0, 1, "Equipped weapon");
    assertTargetRejectedAllOps(db, session, 5012L, 0, 2, "Expired weapon");
    assertTargetRejectedAllOps(db, session, 5013L, 0, 3, "Stacked weapon");

    Map<String, Object> futureOk =
        dispatchDecode(db, session, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 4));
    check(asInt(futureOk.get("Result")) == 0, "Unexpired timed equipment must still succeed for 0x3028");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_base_status_state WHERE instance_id = 5014") == 1L,
        "Unexpired timed equipment must persist state");
  }

  private static void assertTargetRejectedAllOps(
      Database db, Session session, long instanceId, int tab, int slot, String label)
      throws Exception {
    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID);
    long upMatBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5002");
    long chgMatBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5003");
    long stoneBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5004");

    Map<String, Object> rInc =
        dispatchDecode(db, session, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(tab, slot));
    Map<String, Object> rOvr =
        dispatchDecode(
            db, session, P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, overrideSlotBody(tab, slot, 1, 2));
    Map<String, Object> rChg =
        dispatchDecode(db, session, P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(tab, slot, "AGI"));

    check(asInt(rInc.get("Result")) != 0, label + " must be rejected by 0x3028");
    check(asInt(rOvr.get("Result")) != 0, label + " must be rejected by 0x3161");
    check(asInt(rChg.get("Result")) != 0, label + " must be rejected by 0xEF6B");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID) == goldBefore,
        label + " rejection must not deduct gold");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5002") == upMatBefore,
        label + " rejection must not consume increase material");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5003") == chgMatBefore,
        label + " rejection must not consume change material");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5004") == stoneBefore,
        label + " rejection must not consume override stone");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_base_status_state WHERE instance_id = " + instanceId) == 0L,
        label + " must not write p12_base_status_state");
    check(queryLong(db, "SELECT COUNT(*) FROM equipment_instance_status WHERE instance_id = " + instanceId) == 0L,
        label + " must not write equipment_instance_status");
  }

  private static void verifyEquippedSnapshot(
      Database db, Path resourceRoot, String expectedKey, float expectedVal, String absentKey)
      throws Exception {
    exec(db, "UPDATE character_inventory SET equipped = 1, slot_index = -1 WHERE id = " + WEAPON_INSTANCE_ID);
    exec(
        db,
        "INSERT OR REPLACE INTO character_equipment(character_id, slot, equip_id, instance_id) "
            + "VALUES (1001, 'MAIN_WEAPON', 1, " + WEAPON_INSTANCE_ID + ")");
    try {
      EquipmentDao equipmentDao = new EquipmentDao(db, resourceRoot.toString());
      EquipmentSnapshot snapshot = equipmentDao.snapshot(CHAR_ID);
      check(snapshot.items().size() == 1, "Snapshot must load 1 equipped weapon without IllegalStateException");
      Float val = snapshot.items().get(0).status().get(expectedKey);
      check(val != null && Math.abs(val - expectedVal) < 0.001f,
          "Snapshot must reflect updated " + expectedKey + "=" + expectedVal + ", got " + val);
      if (absentKey != null) {
        check(snapshot.items().get(0).status().get(absentKey) == null,
            "Old P12_BASE_STATUS " + absentKey + " entry must be cleaned");
      }
    } finally {
      exec(db, "DELETE FROM character_equipment WHERE character_id = 1001 AND instance_id = " + WEAPON_INSTANCE_ID);
      exec(db, "UPDATE character_inventory SET equipped = 0, slot_index = 0 WHERE id = " + WEAPON_INSTANCE_ID);
    }
  }

  private static void verifyMissingXmlFailClosed(Database db, Session session, Path emptyDir)
      throws Exception {
    Files.createDirectories(emptyDir);
    System.setProperty("jfzr.resourceRoot", emptyDir.toString());
    exec(db, "UPDATE p12_base_status_state SET increase_steps = 0, block_expiration_ms = 0");
    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID);

    Map<String, Object> rInc =
        dispatchDecode(db, session, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 0));
    Map<String, Object> rOvr =
        dispatchDecode(db, session, P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, overrideSlotBody(0, 0, 1, 2));
    Map<String, Object> rChg =
        dispatchDecode(db, session, P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(0, 0, "STR"));

    check(asInt(rInc.get("Result")) != 0, "Missing XML must fail-closed for 0x3028");
    check(asInt(rOvr.get("Result")) != 0, "Missing XML must fail-closed for 0x3161");
    check(asInt(rChg.get("Result")) != 0, "Missing XML must fail-closed for 0xEF6B");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID) == goldBefore,
        "Missing XML must not deduct gold");
  }

  private static void writeXmlFixtures(Path resourceRoot) throws Exception {
    Path itemUpper = resourceRoot.resolve("Common/Database/Item");
    Path itemLower = resourceRoot.resolve("Common/Database/item");
    Files.createDirectories(itemUpper);
    Files.createDirectories(itemLower);

    String baseXml =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <allm>
          <item type="Apple::Sdb::BaseStatusOptionDetail">
            <Id value="BASE_OPT_STR"/>
            <Statuses>
              <item><Id value="STR"/><ValueRange value="(10,50)"/></item>
            </Statuses>
            <IncreaseStep value="5"/>
            <MaxValue value="50"/>
            <MaxSteps value="2"/>
            <IncreaseGoldCost value="1000"/>
            <IncreaseMaterialItemId value="MAT_BASE_UP"/>
            <IncreaseMaterialCount value="1"/>
            <ChangeGoldCost value="2000"/>
            <ChangeMaterialItemId value="MAT_BASE_CHG"/>
            <ChangeMaterialCount value="1"/>
            <CooldownSeconds value="3600"/>
          </item>
          <item type="Apple::Sdb::BaseStatusOptionDetail">
            <Id value="BASE_OPT_AGI"/>
            <Statuses>
              <item><Id value="AGI"/><ValueRange value="(12,60)"/></item>
              <item><Id value="INT"/><ValueRange value="(12,60)"/></item>
              <item><Id value="VIT"/><ValueRange value="(12,60)"/></item>
            </Statuses>
            <IncreaseStep value="4"/>
            <MaxValue value="60"/>
            <MaxSteps value="3"/>
            <IncreaseGoldCost value="1000"/>
            <IncreaseMaterialItemId value="MAT_BASE_UP"/>
            <IncreaseMaterialCount value="1"/>
            <ChangeGoldCost value="2000"/>
            <ChangeMaterialItemId value="MAT_BASE_CHG"/>
            <ChangeMaterialCount value="1"/>
            <CooldownSeconds value="3600"/>
          </item>
        </allm>
        """;
    Files.writeString(itemUpper.resolve("BaseStatusOptionInfo.xml"), baseXml);

    String overrideXml =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <allm>
          <item type="Apple::Sdb::OverrideItemBaseStatusInfo">
            <ItemId value="STONE_INT_40"/>
            <StatusId value="INT"/>
            <ValueRange value="(30,50)"/>
            <Value value="40"/>
            <GoldCost value="1500"/>
            <MaterialCount value="1"/>
          </item>
          <item type="Apple::Sdb::OverrideItemBaseStatusInfo">
            <ItemId value="STONE_VIT_35"/>
            <StatusId value="VIT"/>
            <ValueRange value="(20,40)"/>
            <Value value="35"/>
            <GoldCost value="1500"/>
            <MaterialCount value="1"/>
          </item>
        </allm>
        """;
    Files.writeString(itemLower.resolve("OverrideItemBaseStatusInfo.xml"), overrideXml);
  }

  private static void seedStockSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL DEFAULT 0, "
              + "dia INTEGER NOT NULL DEFAULT 0, updated_at TEXT)");
      st.execute(
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, "
              + "slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL DEFAULT 1, item_serial_hi INTEGER DEFAULT 0, "
              + "item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 1, grade TEXT DEFAULT 'RARE', "
              + "durability REAL DEFAULT 100, stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, "
              + "enhance_level INTEGER NOT NULL DEFAULT 0, expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE character_equipment(character_id INTEGER NOT NULL, slot TEXT NOT NULL, "
              + "equip_id INTEGER NOT NULL, instance_id INTEGER, PRIMARY KEY(character_id, slot))");
      st.execute(
          "CREATE TABLE item_detail(equip_id INTEGER PRIMARY KEY, item_def_id TEXT NOT NULL, "
              + "item_level INTEGER, grade TEXT, attack_power REAL, src_file TEXT)");
      st.execute(
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, src_file TEXT, "
              + "InventoryTab TEXT, EquipInfo_EquipPart TEXT, "
              + "EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, EquipInfo_BaseStatusId TEXT, "
              + "EquipInfo_MaxDurability TEXT)");
      st.execute(
          "CREATE TABLE weapon_display_config(equip_id INTEGER PRIMARY KEY, panel_attack_power REAL NOT NULL)");
      st.execute(
          "CREATE TABLE equipment_level_status(level INTEGER NOT NULL, status_key TEXT NOT NULL, "
              + "factor REAL NOT NULL, PRIMARY KEY(level, status_key))");
      st.execute(
          "CREATE TABLE item_status_by_level(level INTEGER PRIMARY KEY, attack_power REAL)");
      st.execute(
          "CREATE TABLE equipment_instance_status(instance_id INTEGER NOT NULL, "
              + "kind TEXT NOT NULL CHECK(kind IN ('STATUS','BASE','ENHANCE')), "
              + "status_key TEXT NOT NULL, value REAL NOT NULL, source TEXT NOT NULL, "
              + "PRIMARY KEY(instance_id, kind, status_key))");
      st.execute(
          "CREATE TABLE character_skill(character_id INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE character_quest_permanent_stat(character_id INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE guild_member(character_id INTEGER NOT NULL, guild_id INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE game_guild(id INTEGER PRIMARY KEY, level INTEGER NOT NULL DEFAULT 1)");

      GearRevisionSchema.schema(conn);
      GearRevisionSchema.revisions(conn);

      st.execute("INSERT INTO game_character(id, gold, dia) VALUES (1001, 50000, 100)");
      st.execute("INSERT INTO game_character(id, gold, dia) VALUES (2002, 50000, 100)");
      st.execute(
          "INSERT INTO ItemInfo(row_id, Id, InventoryTab, EquipInfo_EquipPart, EquipInfo_MaxDurability) "
              + "VALUES (1, 'WEAPON_TEST_01', 'EQUIPMENT_TAB', 'MAIN_WEAPON', '100')");
      st.execute(
          "INSERT INTO ItemInfo(row_id, Id, InventoryTab, EquipInfo_EquipPart) "
              + "VALUES (2, 'HP_Potion', 'CONSUME_TAB', '')");
      st.execute(
          "INSERT INTO ItemInfo(row_id, Id, InventoryTab, EquipInfo_EquipPart, EquipInfo_MaxDurability) "
              + "VALUES (3, 'WEAPON_EQUIPPED_01', 'EQUIPMENT_TAB', 'MAIN_WEAPON', '100')");
      st.execute(
          "INSERT INTO ItemInfo(row_id, Id, InventoryTab, EquipInfo_EquipPart, EquipInfo_MaxDurability) "
              + "VALUES (4, 'WEAPON_EXPIRED_01', 'EQUIPMENT_TAB', 'MAIN_WEAPON', '100')");
      st.execute(
          "INSERT INTO ItemInfo(row_id, Id, InventoryTab, EquipInfo_EquipPart, EquipInfo_MaxDurability) "
              + "VALUES (5, 'WEAPON_FUTURE_01', 'EQUIPMENT_TAB', 'MAIN_WEAPON', '100')");
      st.execute("INSERT INTO item_detail(equip_id, item_def_id, item_level, grade) VALUES (1, 'WEAPON_TEST_01', 60, 'RARE')");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, item_row_id, stack_count, equipped, tab) "
              + "VALUES (5001, 1001, 0, 10001, 'WEAPON_TEST_01', 1, 1, 0, 0)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, item_row_id, stack_count, equipped, tab) "
              + "VALUES (5010, 1001, 10, 10010, 'HP_Potion', 2, 99, 0, 1)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, item_row_id, stack_count, equipped, tab) "
              + "VALUES (5011, 1001, 1, 10011, 'WEAPON_EQUIPPED_01', 3, 1, 1, 0)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, item_row_id, stack_count, equipped, expire_time, tab) "
              + "VALUES (5012, 1001, 2, 10012, 'WEAPON_EXPIRED_01', 4, 1, 0, '2000-01-01 00:00:00', 0)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, item_row_id, stack_count, equipped, tab) "
              + "VALUES (5013, 1001, 3, 10013, 'WEAPON_TEST_01', 1, 2, 0, 0)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, item_row_id, stack_count, equipped, expire_time, tab) "
              + "VALUES (5014, 1001, 4, 10014, 'WEAPON_FUTURE_01', 5, 1, 0, '2099-01-01 00:00:00', 0)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, tab) "
              + "VALUES (5002, 1001, 0, 10002, 'MAT_BASE_UP', 5, 0, 1)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, tab) "
              + "VALUES (5003, 1001, 1, 10003, 'MAT_BASE_CHG', 3, 0, 1)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, tab) "
              + "VALUES (5004, 1001, 2, 10004, 'STONE_INT_40', 2, 0, 1)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, tab) "
              + "VALUES (5005, 1001, 3, 10005, 'STONE_VIT_35', 1, 0, 1)");
    }
  }

  private static Session makeSession(int characterId, String account) {
    Session session = new Session("base-status-test-" + characterId, null, null);
    session.characterId(characterId);
    session.playerSerial(characterId);
    session.account(account);
    return session;
  }

  private static byte[] increaseBody(int tab, int slot) {
    return new PacketWriter().u32(0).u16(1).u32(tab).u16(slot).toByteArray();
  }

  private static byte[] overrideSlotBody(int targetTab, int targetSlot, int stoneTab, int stoneSlot) {
    return new PacketWriter()
        .u32(0)
        .u16(1)
        .u32(targetTab)
        .u16(targetSlot)
        .u32(stoneTab)
        .u16(stoneSlot)
        .toByteArray();
  }

  private static byte[] changeBody(int tab, int slot, String statusId) {
    return new PacketWriter()
        .u32(0)
        .u16(1)
        .u32(tab)
        .u16(slot)
        .bytes(RoleListBuilder.wstr(statusId))
        .toByteArray();
  }

  private static Map<String, Object> dispatchDecode(
      Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled && sink.size() == 1, "Expected 1 reply for opcode 0x" + Integer.toHexString(opcode));
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static long queryRevision(Database db, int characterId) throws Exception {
    long rev = queryLong(db, "SELECT revision FROM p3_status_revision WHERE character_id = " + characterId);
    return Math.max(0L, rev);
  }

  private static int asInt(Object value) {
    return ((Number) value).intValue();
  }

  private static void verifyInventorySlotSyncAndWire60812(Path dbPath, Path resourceRoot)
      throws Exception {
    Path syncResourceRoot = dbPath.getParent().resolve("sync-resources");
    writeXmlFixtures(syncResourceRoot);
    Path baseXmlPath = syncResourceRoot.resolve("Common/Database/Item/BaseStatusOptionInfo.xml");
    String updatedXml = Files.readString(baseXmlPath)
        .replaceFirst("<ChangeMaterialCount value=\"1\"/>", "<ChangeMaterialCount value=\"2\"/>");
    Files.writeString(baseXmlPath, updatedXml);
    System.setProperty("jfzr.resourceRoot", syncResourceRoot.toString());
    EmbeddedChannel channel = new EmbeddedChannel();
    try (Database db = new Database(dbPath.toString());
        GameContext ctx = openGameContext(dbPath, db)) {
      try {
        seedStockSchema(db);
        exec(db, "DROP TABLE game_character");
        exec(db, "CREATE TABLE game_character("
            + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL DEFAULT 1, slot_index INTEGER NOT NULL DEFAULT 0, "
            + "name TEXT DEFAULT 'tester', class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 60, "
            + "exp INTEGER NOT NULL DEFAULT 0, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, "
            + "part_head INTEGER DEFAULT 0, part_upper INTEGER DEFAULT 0, part_lower INTEGER DEFAULT 0, "
            + "part_hand INTEGER DEFAULT 0, part_foot INTEGER DEFAULT 0, part_face INTEGER DEFAULT 0, part_eye INTEGER DEFAULT 0, "
            + "color_head INTEGER DEFAULT 0, color_upper INTEGER DEFAULT 0, color_lower INTEGER DEFAULT 0, "
            + "color_hand INTEGER DEFAULT 0, color_foot INTEGER DEFAULT 0, color_face INTEGER DEFAULT 0, color_eye INTEGER DEFAULT 0, "
            + "updated_at TEXT)");
        exec(db, "INSERT INTO game_character(id, gold, dia) VALUES (1001, 50000, 100)");
        exec(db, "ALTER TABLE character_inventory ADD COLUMN option_choice TEXT");
        exec(db, "ALTER TABLE ItemInfo ADD COLUMN ItemLevel INTEGER");
        exec(db, "UPDATE character_inventory SET stack_count = 1 WHERE id = 5003");
        exec(db, "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, tab) "
            + "VALUES (5006, 1001, 6, 10006, 'MAT_BASE_CHG', 2, 0, 1)");
        Session online = new Session("base-online-1001", channel, Stage.GAME);
        online.characterId(CHAR_ID);
        online.playerSerial(CHAR_ID);
        online.account("tester");

        // 1. 0x3028 increase: partial deduction at (tab=1, slot=0: 5 -> 4)
        drainPackets(channel);
        check(P12WaveRouter.tryHandle(ctx, online,
            new Packet(P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 0))),
            "online 0x3028 tryHandle succeeds");
        List<Packet> incInv = drainPackets(channel).stream().filter(p -> p.opcode() == 60812).toList();
        check(incInv.size() == 1, "0x3028 emits 1 60812 frame");
        assertSlotSync60812(incInv.get(0), 1, 0, 4);

        // 2. 0x3161 override by slot: partial deduction at (tab=1, slot=2: 2 -> 1)
        drainPackets(channel);
        check(P12WaveRouter.tryHandle(ctx, online,
            new Packet(P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, overrideSlotBody(0, 0, 1, 2))),
            "online 0x3161 slot override tryHandle succeeds");
        List<Packet> ovSlotInv = drainPackets(channel).stream().filter(p -> p.opcode() == 60812).toList();
        check(ovSlotInv.size() == 1, "0x3161 slot override emits 1 60812 frame");
        assertSlotSync60812(ovSlotInv.get(0), 1, 2, 1);

        // 3. 0x3161 override by itemId: full depletion at (tab=1, slot=3: 1 -> deleted)
        byte[] overrideById = new PacketWriter()
            .u32(0).u16(1).u32(0).u16(0).bytes(RoleListBuilder.wstr("STONE_VIT_35")).toByteArray();
        drainPackets(channel);
        check(P12WaveRouter.tryHandle(ctx, online,
            new Packet(P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, overrideById)),
            "online 0x3161 itemId override tryHandle succeeds");
        List<Packet> ovIdInv = drainPackets(channel).stream().filter(p -> p.opcode() == 60812).toList();
        check(ovIdInv.size() == 1, "0x3161 itemId override emits 1 60812 empty frame");
        assertSlotSync60812(ovIdInv.get(0), 1, 3, 0);

        // 4. 0xEF6B change: cross-slot deduction (tab=1, slot=1: 1->deleted, tab=1, slot=6: 2->1)
        drainPackets(channel);
        check(P12WaveRouter.tryHandle(ctx, online,
            new Packet(P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(0, 0, "STR"))),
            "online 0xEF6B cross-slot tryHandle succeeds");
        List<Packet> chgInv = drainPackets(channel).stream().filter(p -> p.opcode() == 60812).toList();
        check(chgInv.size() == 2, "0xEF6B cross-slot emits 2 60812 frames");
        assertSlotSync60812(chgInv.get(0), 1, 1, 0);
        assertSlotSync60812(chgInv.get(1), 1, 6, 1);

        // 5. Cooldown rejection emits no STOCK_INVENTORY_SYNC_KEY and zero 60812 frames
        P12WaveStateDao dao = new P12WaveStateDao(db);
        Map<String, Object> failOverrides = new LinkedHashMap<>();
        BaseStatusProgressionService.handleChange(
            dao, CHAR_ID, online,
            new Packet(P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(0, 0, "INT")),
            failOverrides);
        check(Integer.valueOf(1).equals(failOverrides.get("Result")), "cooldown 0xEF6B fails");
        check(!failOverrides.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
            "failed 0xEF6B omits STOCK_INVENTORY_SYNC_KEY");
        drainPackets(channel);
        P12WaveRouter.tryHandle(ctx, online,
            new Packet(P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(0, 0, "INT")));
        check(drainPackets(channel).stream().noneMatch(p -> p.opcode() == 60812),
            "failed 0xEF6B emits zero 60812 frames");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static GameContext openGameContext(Path dbPath, Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS character_quest("
          + "character_id INTEGER, quest_id TEXT, on_notice INTEGER NOT NULL DEFAULT 0, notice_order INTEGER)");
    }
    String prevDb = System.getProperty("jfzr.db.path");
    System.setProperty("jfzr.db.path", dbPath.toString());
    try {
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      return ctor.newInstance(ServerConfig.load(), db);
    } finally {
      if (prevDb == null) {
        System.clearProperty("jfzr.db.path");
      } else {
        System.setProperty("jfzr.db.path", prevDb);
      }
    }
  }

  private static List<Packet> drainPackets(EmbeddedChannel ch) {
    ch.runPendingTasks();
    List<Packet> out = new ArrayList<>();
    Object msg;
    while ((msg = ch.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] raw = new byte[buf.readableBytes()];
          buf.readBytes(raw);
          int pos = 0;
          while (pos + FrameCodec.HEADER_LEN <= raw.length) {
            int len = (raw[pos] & 0xFF) | ((raw[pos + 1] & 0xFF) << 8);
            int op = (raw[pos + 4] & 0xFF) | ((raw[pos + 5] & 0xFF) << 8);
            out.add(new Packet(op, Arrays.copyOfRange(raw, pos + FrameCodec.HEADER_LEN, pos + len)));
            pos += len;
          }
        } finally {
          buf.release();
        }
      }
    }
    return out;
  }

  @SuppressWarnings("unchecked")
  private static void assertSlotSync60812(Packet packet, int expectedTab, int expectedSlot, int expectedStack) {
    Map<String, Object> decoded = ActorInventoryNativeCodec.decode(60812, packet.body()).values();
    check(((Number) decoded.get("TabIndex")).intValue() == expectedTab, "60812 TabIndex=" + expectedTab);
    check(((Number) decoded.get("SlotIndex")).intValue() == expectedSlot, "60812 SlotIndex=" + expectedSlot);
    Map<String, Object> itemInfo = (Map<String, Object>) decoded.get("ItemInfo");
    if (expectedStack == 0) {
      check(((Number) itemInfo.get("ItemHash")).longValue() == 0L, "60812 empty slot ItemHash=0");
    } else {
      check(((Number) itemInfo.get("StackCount")).intValue() == expectedStack, "60812 StackCount=" + expectedStack);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }
}
