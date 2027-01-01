// 【模块职责】回归验证 L015AppearanceValidator 的静态目录白名单、非玩家骨架拦截、驼峰跨职业/性别校验、VehicleId 解析与穿戴过期语义。
// 【上下游】直接调用 L015AppearanceValidator 与 L015AppearanceCollectionHandler，在隔离临时 SQLite 库中运行。
// 【线程模型与不变量】独立临时库无外部副作用；全部断言通过且退出码为 0。
// 【验证入口】编译 server-source 后运行 java -ea -cp ... org.jfzr.expansion.L015AppearanceValidatorTest。

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Collectors;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.expansion.l015.L015AppearanceCollectionHandler;
import org.jfzr.expansion.l015.L015AppearanceCollectionHandler.DispatchResult;
import org.jfzr.expansion.l015.L015AppearanceCollectionStore;
import org.jfzr.expansion.l015.L015AppearanceValidator;
import org.jfzr.expansion.l015.L015AppearanceValidator.CharacterProfile;
import org.jfzr.expansion.l015.L015AppearanceValidator.ResolvedTransformItem;
import org.jfzr.feature.Phase3Gear;

public final class L015AppearanceValidatorTest {
  private static final long BASE_NOW = 1_750_000_000L;
  private static int assertions;

  private L015AppearanceValidatorTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l015-validator-test-");
    try (Database db = openTestDb(tempDir)) {
      seedFixtures(db);
      testWhitelistAndCamelCaseCompatibility(db);
      testHandlerRejectsMaliciousWithoutWriteOrBroadcast(db);
      testVehicleIdResolution(db);
      testWornGhostAndIso8601ExpiryFilter(db);
      testTimestampTimezoneBoundaries();
    } finally {
      deleteRecursively(tempDir);
    }
    System.out.println("L015AppearanceValidatorTest PASS (" + assertions + " assertions)");
  }

  private static void testWhitelistAndCamelCaseCompatibility(Database db) throws Exception {
    try (Connection conn = db.open()) {
      CharacterProfile warriorMale = L015AppearanceValidator.loadCharacterProfile(conn, 101L);
      CharacterProfile mageFemale = L015AppearanceValidator.loadCharacterProfile(conn, 102L);

      expectRejected(
          () -> L015AppearanceValidator.verifyClassAndGenderCompatibility(
              conn, warriorMale, "NPC_Boss_Kirenos", null),
          "NPC_Boss_Kirenos rejected for male warrior");
      expectRejected(
          () -> L015AppearanceValidator.verifyClassAndGenderCompatibility(
              conn, warriorMale, "NPCBossKirenos", null),
          "CamelCase NPCBossKirenos rejected");
      expectRejected(
          () -> L015AppearanceValidator.verifyClassAndGenderCompatibility(
              conn, warriorMale, "NPC_Poisoned_Boss", null),
          "Poisoned ItemInfo NPC_Poisoned_Boss still rejected");
      expectRejected(
          () -> L015AppearanceValidator.verifyClassAndGenderCompatibility(
              conn, warriorMale, "Monster_Goblin_01", null),
          "Monster skeleton rejected");
      expectRejected(
          () -> L015AppearanceValidator.verifyClassAndGenderCompatibility(
              conn, warriorMale, "Unknown_Uncataloged_01", null),
          "Unknown uncataloged appearance rejected");
      expectRejected(
          () -> L015AppearanceValidator.verifyClassAndGenderCompatibility(
              conn, warriorMale, "MageFemale01", null),
          "CamelCase MageFemale01 rejected for male warrior");
      expectRejected(
          () -> L015AppearanceValidator.verifyClassAndGenderCompatibility(
              conn, warriorMale, "MageMale01", null),
          "CamelCase MageMale01 rejected for male warrior (cross-class)");
      expectRejected(
          () -> L015AppearanceValidator.verifyClassAndGenderCompatibility(
              conn, warriorMale, "WarriorFemale01", null),
          "CamelCase WarriorFemale01 rejected for male warrior (cross-gender)");
      expectRejected(
          () -> L015AppearanceValidator.verifyClassAndGenderCompatibility(
              conn, warriorMale, "ElementalistArmor01", null),
          "Advanced cross-class ElementalistArmor01 rejected for warrior");

      L015AppearanceValidator.verifyClassAndGenderCompatibility(
          conn, warriorMale, "WarriorMale01", null);
      assertions++;
      L015AppearanceValidator.verifyClassAndGenderCompatibility(
          conn, warriorMale, "Mount_Dragon", "MountTicket");
      assertions++;
      L015AppearanceValidator.verifyClassAndGenderCompatibility(
          conn, mageFemale, "MageFemale01", null);
      assertions++;
      expectRejected(
          () -> L015AppearanceValidator.verifyClassAndGenderCompatibility(
              conn, mageFemale, "WarriorMale01", null),
          "WarriorMale01 rejected for female mage");
    }
  }

  private static void testHandlerRejectsMaliciousWithoutWriteOrBroadcast(Database db)
      throws Exception {
    L015AppearanceCollectionStore.ensureSchema(db);
    DispatchResult npcRes =
        L015AppearanceCollectionHandler.handleRegisterSlot(
            db, 101L, "NPC_Boss_Kirenos", 0, 0, BASE_NOW);
    check(!npcRes.accepted() && npcRes.status() == 1, "handler rejects NPC_Boss_Kirenos");
    check(npcRes.aoiBroadcastPacket() == null, "rejected NPC_Boss_Kirenos emits no AOI broadcast");

    DispatchResult mageRes =
        L015AppearanceCollectionHandler.handleRegisterSlot(
            db, 101L, "MageFemale01", 0, 1, BASE_NOW);
    check(!mageRes.accepted() && mageRes.status() == 1, "handler rejects MageFemale01");
    check(mageRes.aoiBroadcastPacket() == null, "rejected MageFemale01 emits no AOI broadcast");

    check(
        scalar(db, "SELECT count(*) FROM l015_appearance_slots WHERE owner=?", 101L) == 0L,
        "malicious requests wrote zero rows to l015_appearance_slots");
  }

  private static void testVehicleIdResolution(Database db) throws Exception {
    try (Connection conn = db.open()) {
      ResolvedTransformItem resolved =
          L015AppearanceValidator.resolveTransformItem(conn, "MountTicket", false);
      check(
          "Mount_Dragon".equals(resolved.appearanceId()),
          "VehicleId resolves MountTicket to Mount_Dragon instead of itemId fallback");
      check(
          resolved.registerType() == L015AppearanceCollectionStore.REGISTER_TYPE_VEHICLE,
          "VehicleId item defaults registerType to REGISTER_TYPE_VEHICLE");
    }
  }

  private static void testWornGhostAndIso8601ExpiryFilter(Database db) throws Exception {
    long owner = 101L;
    exec(
        db,
        "INSERT INTO character_inventory"
            + "(id,character_id,slot_key,slot_index,item_serial,item_id,stack_count,equipped,expire_time,tab) VALUES"
            + "(7001,?,0,0,9701,'GhostCostume',1,0,'',2),"
            + "(7003,?,1,1,9703,'PermanentNullCostume',1,1,NULL,2),"
            + "(7004,?,2,2,9704,'PermanentEmptyCostume',1,1,'',2),"
            + "(7005,?,3,3,9705,'ValidIsoZCostume',1,1,'2099-01-01T00:00:00Z',2),"
            + "(7006,?,4,4,9706,'ValidOffsetPlusCostume',1,1,'2099-01-01T08:00:00+08:00',2),"
            + "(7007,?,5,5,9707,'ValidOffsetMinusCostume',1,1,'2099-01-01T00:00:00-05:00',2),"
            + "(7008,?,6,6,9708,'ExpiredIsoZCostume',1,1,'2020-01-01T00:00:00Z',2),"
            + "(7009,?,7,7,9709,'ExpiredOffsetCostume',1,1,'2020-01-01T08:00:00+08:00',2),"
            + "(7010,?,8,8,9710,'ValidNaiveUtcCostume',1,1,'2099-01-01 00:00:00',2),"
            + "(7011,?,9,9,9711,'MalformedCostume',1,1,'not-a-timestamp',2)",
        owner, owner, owner, owner, owner, owner, owner, owner, owner, owner);

    List<Phase3Gear.Worn> input =
        List.of(
            worn(7001L, "GhostCostume"),
            worn(7002L, "DeletedCostume"),
            worn(7003L, "PermanentNullCostume"),
            worn(7004L, "PermanentEmptyCostume"),
            worn(7005L, "ValidIsoZCostume"),
            worn(7006L, "ValidOffsetPlusCostume"),
            worn(7007L, "ValidOffsetMinusCostume"),
            worn(7008L, "ExpiredIsoZCostume"),
            worn(7009L, "ExpiredOffsetCostume"),
            worn(7010L, "ValidNaiveUtcCostume"),
            worn(7011L, "MalformedCostume"));

    try (Connection conn = db.open()) {
      List<Phase3Gear.Worn> filtered =
          L015AppearanceValidator.filterActiveWornVisuals(conn, owner, input, BASE_NOW);
      Set<String> keptIds =
          filtered.stream().map(Phase3Gear.Worn::id).collect(Collectors.toSet());
      check(!keptIds.contains("GhostCostume"), "equipped=0 GhostCostume filtered out");
      check(!keptIds.contains("DeletedCostume"), "deleted inventory row filtered out");
      check(!keptIds.contains("ExpiredIsoZCostume"), "expired ISO-8601 Z costume filtered out");
      check(!keptIds.contains("ExpiredOffsetCostume"), "expired offset costume filtered out");
      check(!keptIds.contains("MalformedCostume"), "malformed expire_time fail-closed filtered out");
      check(keptIds.contains("PermanentNullCostume"), "equipped NULL expire_time kept");
      check(keptIds.contains("PermanentEmptyCostume"), "equipped empty expire_time kept");
      check(keptIds.contains("ValidIsoZCostume"), "equipped valid ISO-8601 Z costume kept");
      check(keptIds.contains("ValidOffsetPlusCostume"), "equipped valid +08:00 costume kept");
      check(keptIds.contains("ValidOffsetMinusCostume"), "equipped valid -05:00 costume kept");
      check(keptIds.contains("ValidNaiveUtcCostume"), "equipped valid naive UTC costume kept");
      check(keptIds.size() == 6, "exact 6 valid equipped costumes kept");
    }
  }

  private static void testTimestampTimezoneBoundaries() {
    long exactSec = Instant.parse("2025-06-15T12:00:00Z").getEpochSecond();
    check(
        L015AppearanceValidator.isTimestampExpired("2025-06-15T12:00:00Z", exactSec),
        "exact Z boundary is expired (<= now)");
    check(
        !L015AppearanceValidator.isTimestampExpired("2025-06-15T12:00:01Z", exactSec),
        "1s after Z boundary is active");
    check(
        L015AppearanceValidator.isTimestampExpired("2025-06-15T20:00:00+08:00", exactSec),
        "exact +08:00 boundary equals UTC and is expired");
    check(
        !L015AppearanceValidator.isTimestampExpired("2025-06-15T20:00:01+08:00", exactSec),
        "1s after +08:00 boundary is active");
    check(
        L015AppearanceValidator.isTimestampExpired("2025-06-15T07:00:00-05:00", exactSec),
        "exact -05:00 boundary equals UTC and is expired");
    check(
        !L015AppearanceValidator.isTimestampExpired("2025-06-15T07:00:01-05:00", exactSec),
        "1s after -05:00 boundary is active");
    check(
        L015AppearanceValidator.isTimestampExpired("2025-06-15 12:00:00", exactSec),
        "exact naive UTC boundary is expired");
    check(
        !L015AppearanceValidator.isTimestampExpired("2025-06-15 12:00:01", exactSec),
        "1s after naive UTC boundary is active");
    check(
        L015AppearanceValidator.isTimestampExpired("garbage", exactSec),
        "malformed timestamp is fail-closed expired");
  }

  private static Phase3Gear.Worn worn(long instanceId, String itemId) {
    return new Phase3Gear.Worn(
        2, 0, instanceId, instanceId, itemId, "HIGH", 100f, instanceId, 0, true, "", "", "", "");
  }

  private static Database openTestDb(Path dir) throws Exception {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dir.resolve("l015_validator.db").toString(), SoloBalance.from(props));
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT)");
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT,"
              + " class_id INTEGER NOT NULL, gender INTEGER NOT NULL DEFAULT 1)");
      st.execute(
          "CREATE TABLE ClassInfo("
              + "row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT, BaseClass TEXT, EquipCategories TEXT)");
      st.execute(
          "CREATE TABLE ItemInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, EquipInfo_EquipCategory TEXT,"
              + " UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT)");
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
              + " item_serial INTEGER NOT NULL, item_id TEXT NOT NULL,"
              + " stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0,"
              + " expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE p4_account_collection("
              + "account_id INTEGER NOT NULL, category TEXT NOT NULL, collection_id TEXT NOT NULL,"
              + " PRIMARY KEY(account_id, category, collection_id))");
      st.execute(
          "CREATE TABLE p14_permanent_vehicle("
              + "account_id INTEGER NOT NULL, vehicle_id TEXT NOT NULL, source_uid INTEGER NOT NULL,"
              + " PRIMARY KEY(account_id, vehicle_id))");
    }
    return db;
  }

  private static void seedFixtures(Database db) throws Exception {
    exec(db, "INSERT INTO account(id,login) VALUES(1001,'validator_tester')");
    exec(
        db,
        "INSERT INTO ClassInfo(row_id,ClassType,Id,BaseClass,EquipCategories) VALUES"
            + "(1,1,'WARRIOR','WARRIOR','SWORD|WARRIOR_AVATAR'),"
            + "(2,2,'ROGUE','ROGUE','DAGGER|ROGUE_AVATAR'),"
            + "(3,3,'MAGE','MAGE','STAFF|MAGE_AVATAR'),"
            + "(4,4,'ELEMENTALIST','MAGE','STAFF|MAGE_AVATAR')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,name,class_id,gender) VALUES"
            + "(101,1001,'MaleWarrior',1,1),"
            + "(102,1001,'FemaleMage',3,2)");
    exec(
        db,
        "INSERT INTO ItemInfo(row_id,Id,EquipInfo_EquipCategory,UsableInfo_Params_key,UsableInfo_Params_value) VALUES"
            + "(1,'WarriorMale01','','',''),"
            + "(2,'MageFemale01','','',''),"
            + "(3,'MageMale01','','',''),"
            + "(4,'WarriorFemale01','','',''),"
            + "(5,'ElementalistArmor01','','',''),"
            + "(6,'MountTicket','','VehicleId','Mount_Dragon'),"
            + "(7,'NPC_Poisoned_Boss','','','')");
    exec(
        db,
        "INSERT INTO p4_account_collection(account_id,category,collection_id) VALUES"
            + "(1001,'TRANSFORM','NPC_Boss_Kirenos'),"
            + "(1001,'TRANSFORM','MageFemale01')");
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void expectRejected(ThrowingRunnable action, String label) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      assertions++;
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + label);
  }

  private static long scalar(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "scalar result present");
        return rs.getLong(1);
      }
    }
  }

  private static void exec(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("L015AppearanceValidatorTest assertion failed: " + label);
    }
    assertions++;
  }

  private static void deleteRecursively(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      stream
          .sorted((a, b) -> b.compareTo(a))
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (Exception ex) {
                  System.err.println("Failed to clean temp path " + p + ": " + ex.getMessage());
                }
              });
    }
  }
}
