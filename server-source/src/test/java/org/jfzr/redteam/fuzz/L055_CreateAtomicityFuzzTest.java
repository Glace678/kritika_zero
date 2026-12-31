/* 【模块职责】在隔离临时 SQLite 库中对 L055_CreateAtomicityGuard 执行 4 类故障注入与正常路径回归验证。
 * 【上游入口与下游输出】可独立 main 执行，也可由 CharacterCreateDeleteFuzzTest 汇总触发；仅读写临时目录数据库。
 * 【线程模型与不变量】每次运行使用全新临时文件并清理退出；不触碰真实存档，验证同账号存量角色 100% 不受影响。
 * 【安全修改指南（供人类与轻量 AI 阅读）】编译后以 java -cp 运行，断言失败直接抛出异常并返回非零退出码。
 */

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Random;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.redteam.guards.L055_CreateAtomicityGuard;

public final class L055_CreateAtomicityFuzzTest {
  private static final String TEST_LOGIN = "l055_fuzz_account";
  private static final String SIBLING_NAME = "L055SiblingHero";
  private static final int CLASS_WARRIOR = 1;
  private static final byte[] VALID_REPLY = new byte[] {0x04, (byte) 0xCE, 0x00, 0x01};

  private static final List<String> MONITORED_CHILD_TABLES =
      List.of(
          "character_protocol_customizing",
          "character_protocol_customizing_state",
          "character_protocol_identity",
          "character_protocol_skill",
          "character_protocol_value",
          "character_equipment",
          "character_inventory",
          "character_quick_slot_state",
          "character_item_quick_slot",
          "character_skill_growth_event",
          "character_skill");

  private L055_CreateAtomicityFuzzTest() {}

  public static void main(String[] args) throws Exception {
    runAll();
  }

  public static void runAll() throws Exception {
    Path tempDir = Files.createTempDirectory("l055-atomicity-fuzz-");
    try {
      runFullSchemaSuite(tempDir.resolve("full.db"));
      runMinimalSchemaSuite(tempDir.resolve("minimal.db"));
      System.out.println("L055_CreateAtomicityFuzzTest: ALL SCENARIOS PASSED");
    } finally {
      deleteDirectoryQuietly(tempDir);
    }
  }

  private static void runFullSchemaSuite(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      installCreationMigrationTables(db);
      seedAccount(db, TEST_LOGIN);

      CharacterDao characters = new CharacterDao(db);
      CharacterDao.Character sibling = seedSiblingCharacter(db, characters);

      testFault1SilentGenderFailure(db, characters, sibling.id());
      testFault2SaveCustomizingException(db, characters, sibling.id());
      testFault3EquipmentAndSkillExceptions(db, characters, sibling.id());
      testFault4BuildOkReturnsNull(db, characters, sibling.id());
      testHappyPathPreservesAllData(db, characters, sibling.id());
      testRandomizedFaultInjectionRounds(db, characters, sibling.id());
    }
  }

  private static void runMinimalSchemaSuite(Path dbPath) throws Exception {
    Database closedDb;
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      seedAccount(db, TEST_LOGIN);
      CharacterDao characters = new CharacterDao(db);
      CharacterDao.Character created =
          characters.create(TEST_LOGIN, 0, "MinimalOnlyHero", CLASS_WARRIOR, 1, null, null);
      require(created != null, "Minimal schema character creation failed");
      insertSkillRow(db, created.id(), "Skill_Min_01");

      L055_CreateAtomicityGuard.rollbackPartialCharacter(db, created.id());
      require(countPrimaryRow(db, created.id()) == 0, "Minimal rollback must delete game_character");
      require(countChildRows(db, "character_skill", created.id()) == 0, "Minimal rollback must delete character_skill");
      closedDb = db;
    }

    boolean threwOnClosed = false;
    try {
      L055_CreateAtomicityGuard.rollbackPartialCharacter(closedDb, 1L);
    } catch (IllegalStateException expected) {
      threwOnClosed = true;
    }
    require(threwOnClosed, "Rollback failure on closed Database must throw IllegalStateException");
  }

  private static void testFault1SilentGenderFailure(
      Database db, CharacterDao characters, long siblingId) throws Exception {
    String name = "FaultGenderHero";
    CharacterDao.Character created =
        characters.create(TEST_LOGIN, 1, name, CLASS_WARRIOR, 1, null, null);
    require(created != null, "Fault1 seed character failed");

    byte[] reply =
        L055_CreateAtomicityGuard.guardCreationSteps(
            db,
            created.id(),
            1,
            () -> {
              // Simulate CharacterDao.updateGender silently swallowing an exception (gender stays 0).
              seedAllChildTables(db, created.id());
            },
            () -> VALID_REPLY);

    require(reply == null, "Fault1 must return null reply");
    assertCharacterCompletelyCleaned(db, created.id(), "Fault1");
    assertSiblingIntact(db, siblingId, "Fault1");
    assertImmediateRecreationSucceeds(db, characters, 1, name, "Fault1");
  }

  private static void testFault2SaveCustomizingException(
      Database db, CharacterDao characters, long siblingId) throws Exception {
    String name = "FaultCustomizingHero";
    CharacterDao.Character created =
        characters.create(TEST_LOGIN, 1, name, CLASS_WARRIOR, 1, null, null);
    require(created != null, "Fault2 seed character failed");

    byte[] reply =
        L055_CreateAtomicityGuard.guardCreationSteps(
            db,
            created.id(),
            2,
            () -> {
              characters.updateGender(created.id(), 2);
              seedEquipmentAndSkillTables(db, created.id());
              insertCustomizingPart(db, created.id());
              throw new IllegalStateException("Save customizing skin index failed");
            },
            () -> VALID_REPLY);

    require(reply == null, "Fault2 must return null reply");
    assertCharacterCompletelyCleaned(db, created.id(), "Fault2");
    assertSiblingIntact(db, siblingId, "Fault2");
    assertImmediateRecreationSucceeds(db, characters, 1, name, "Fault2");
  }

  private static void testFault3EquipmentAndSkillExceptions(
      Database db, CharacterDao characters, long siblingId) throws Exception {
    String equipName = "FaultEquipHero";
    CharacterDao.Character equipChar =
        characters.create(TEST_LOGIN, 1, equipName, CLASS_WARRIOR, 1, null, null);
    require(equipChar != null, "Fault3-equip seed character failed");

    byte[] equipReply =
        L055_CreateAtomicityGuard.guardCreationSteps(
            db,
            equipChar.id(),
            1,
            () -> {
              characters.updateGender(equipChar.id(), 1);
              insertEquipmentAndInventory(db, equipChar.id());
              throw new IllegalStateException("Create default equipment failed");
            },
            () -> VALID_REPLY);

    require(equipReply == null, "Fault3-equip must return null reply");
    assertCharacterCompletelyCleaned(db, equipChar.id(), "Fault3-equip");
    assertSiblingIntact(db, siblingId, "Fault3-equip");
    assertImmediateRecreationSucceeds(db, characters, 1, equipName, "Fault3-equip");

    String skillName = "FaultSkillHero";
    CharacterDao.Character skillChar =
        characters.create(TEST_LOGIN, 1, skillName, CLASS_WARRIOR, 1, null, null);
    require(skillChar != null, "Fault3-skill seed character failed");

    byte[] skillReply =
        L055_CreateAtomicityGuard.guardCreationSteps(
            db,
            skillChar.id(),
            2,
            () -> {
              characters.updateGender(skillChar.id(), 2);
              insertEquipmentAndInventory(db, skillChar.id());
              insertSkillRow(db, skillChar.id(), "Skill_Init_01");
              throw new IllegalStateException("Initialize character skills failed");
            },
            () -> VALID_REPLY);

    require(skillReply == null, "Fault3-skill must return null reply");
    assertCharacterCompletelyCleaned(db, skillChar.id(), "Fault3-skill");
    assertSiblingIntact(db, siblingId, "Fault3-skill");
    assertImmediateRecreationSucceeds(db, characters, 1, skillName, "Fault3-skill");
  }

  private static void testFault4BuildOkReturnsNull(
      Database db, CharacterDao characters, long siblingId) throws Exception {
    String name = "FaultBuildOkNullHero";
    CharacterDao.Character created =
        characters.create(TEST_LOGIN, 1, name, CLASS_WARRIOR, 1, null, null);
    require(created != null, "Fault4 seed character failed");

    byte[] reply =
        L055_CreateAtomicityGuard.guardCreationSteps(
            db,
            created.id(),
            1,
            () -> {
              characters.updateGender(created.id(), 1);
              seedAllChildTables(db, created.id());
            },
            () -> null);

    require(reply == null, "Fault4 must return null reply");
    assertCharacterCompletelyCleaned(db, created.id(), "Fault4");
    assertSiblingIntact(db, siblingId, "Fault4");
    assertImmediateRecreationSucceeds(db, characters, 1, name, "Fault4");
  }

  private static void testHappyPathPreservesAllData(
      Database db, CharacterDao characters, long siblingId) throws Exception {
    String name = "HealthyCreateHero";
    CharacterDao.Character created =
        characters.create(TEST_LOGIN, 2, name, CLASS_WARRIOR, 1, null, null);
    require(created != null, "HappyPath seed character failed");

    byte[] reply =
        L055_CreateAtomicityGuard.guardCreationSteps(
            db,
            created.id(),
            2,
            () -> {
              characters.updateGender(created.id(), 2);
              seedAllChildTables(db, created.id());
            },
            () -> VALID_REPLY);

    require(reply == VALID_REPLY, "HappyPath must return exact reply bytes");
    require(countPrimaryRow(db, created.id()) == 1, "HappyPath must preserve game_character");
    require(
        L055_CreateAtomicityGuard.verifyGenderPersisted(db, created.id(), 2),
        "HappyPath must preserve persisted gender");
    for (String table : MONITORED_CHILD_TABLES) {
      require(countChildRows(db, table, created.id()) > 0, "HappyPath must preserve " + table);
    }
    assertSiblingIntact(db, siblingId, "HappyPath");
  }

  private static void testRandomizedFaultInjectionRounds(
      Database db, CharacterDao characters, long siblingId) throws Exception {
    Random random = new Random(20261230L);
    for (int round = 0; round < 20; round++) {
      int mode = random.nextInt(4);
      int gender = random.nextBoolean() ? 1 : 2;
      String name = "FuzzRoundHero_" + round;
      CharacterDao.Character created =
          characters.create(TEST_LOGIN, 3, name, CLASS_WARRIOR, 1, null, null);
      require(created != null, "Fuzz round " + round + " create failed");

      byte[] reply = runFuzzFaultMode(db, characters, created.id(), gender, mode);
      require(reply == null, "Fuzz round " + round + " must return null");
      assertCharacterCompletelyCleaned(db, created.id(), "FuzzRound-" + round);
      assertSiblingIntact(db, siblingId, "FuzzRound-" + round);
    }
  }

  private static byte[] runFuzzFaultMode(
      Database db, CharacterDao characters, long characterId, int gender, int mode) {
    return L055_CreateAtomicityGuard.guardCreationSteps(
        db,
        characterId,
        gender,
        () -> {
          if (mode == 0) {
            seedAllChildTables(db, characterId);
            return;
          }
          characters.updateGender(characterId, gender);
          if (mode == 1) {
            seedEquipmentAndSkillTables(db, characterId);
            insertCustomizingPart(db, characterId);
            throw new IllegalStateException("Injected customizing failure");
          }
          if (mode == 2) {
            insertEquipmentAndInventory(db, characterId);
            throw new IllegalStateException("Injected equipment/skill failure");
          }
          seedAllChildTables(db, characterId);
        },
        () -> mode == 3 ? null : VALID_REPLY);
  }

  private static void assertImmediateRecreationSucceeds(
      Database db, CharacterDao characters, int slot, String name, String label) throws Exception {
    CharacterDao.Character recreated =
        characters.create(TEST_LOGIN, slot, name, CLASS_WARRIOR, 1, null, null);
    require(recreated != null, label + ": recreating same slot & name must succeed");
    require(recreated.slot() == slot, label + ": recreated slot mismatch");
    require(name.equals(recreated.name()), label + ": recreated name mismatch");
    L055_CreateAtomicityGuard.rollbackPartialCharacter(db, recreated.id());
    assertCharacterCompletelyCleaned(db, recreated.id(), label + "-cleanup");
  }

  private static void assertCharacterCompletelyCleaned(
      Database db, long characterId, String label) throws Exception {
    require(
        countPrimaryRow(db, characterId) == 0,
        label + ": game_character still has row for characterId=" + characterId);
    for (String table : MONITORED_CHILD_TABLES) {
      int count = countChildRows(db, table, characterId);
      require(
          count == 0,
          label + ": table " + table + " leaked " + count + " rows for characterId=" + characterId);
    }
  }

  private static void assertSiblingIntact(Database db, long siblingId, String label)
      throws Exception {
    require(countPrimaryRow(db, siblingId) == 1, label + ": sibling game_character damaged");
    require(
        L055_CreateAtomicityGuard.verifyGenderPersisted(db, siblingId, 1),
        label + ": sibling gender damaged");
    for (String table : MONITORED_CHILD_TABLES) {
      require(
          countChildRows(db, table, siblingId) > 0,
          label + ": sibling rows damaged in " + table);
    }
  }

  private static CharacterDao.Character seedSiblingCharacter(Database db, CharacterDao characters) {
    CharacterDao.Character sibling =
        characters.create(TEST_LOGIN, 0, SIBLING_NAME, CLASS_WARRIOR, 1, null, null);
    require(sibling != null, "Sibling character creation failed");
    characters.updateGender(sibling.id(), 1);
    seedAllChildTables(db, sibling.id());
    return sibling;
  }

  private static void seedAllChildTables(Database db, long characterId) {
    seedEquipmentAndSkillTables(db, characterId);
    insertCustomizingPart(db, characterId);
    execUpdate(
        db,
        "INSERT INTO character_protocol_customizing_state(character_id,skin_index,source) VALUES(?,2,'fuzz')",
        characterId);
    execUpdate(
        db,
        "INSERT INTO character_protocol_identity(character_id,player_serial,source) VALUES(?,?, 'fuzz')",
        characterId,
        characterId);
    execUpdate(
        db,
        "INSERT INTO character_protocol_skill(character_id,skill_id) VALUES(?,'Skill_Init_01')",
        characterId);
    execUpdate(
        db,
        "INSERT INTO character_protocol_value(character_id,scope,field_path,value_type,value,source) VALUES(?,'create','k','int','1','fuzz')",
        characterId);
  }

  private static void seedEquipmentAndSkillTables(Database db, long characterId) {
    insertEquipmentAndInventory(db, characterId);
    insertSkillRow(db, characterId, "Skill_Init_01");
    execUpdate(
        db,
        "INSERT INTO character_quick_slot_state(character_id,initialized,manually_changed) VALUES(?,1,0)",
        characterId);
    execUpdate(
        db,
        "INSERT INTO character_item_quick_slot(character_id,skill_tab,slot,item_id) VALUES(?,0,1,'Item_Potion')",
        characterId);
    execUpdate(
        db,
        "INSERT INTO character_skill_growth_event(character_id,skill_id,old_level,new_level) VALUES(?,'Skill_Init_01',0,1)",
        characterId);
  }

  private static void insertEquipmentAndInventory(Database db, long characterId) {
    execUpdate(
        db,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_id,equipped) VALUES(?,0,-1,1001,'StarterSword',1)",
        characterId);
    execUpdate(
        db,
        "INSERT INTO character_equipment(character_id,slot,equip_id,source) VALUES(?,'MAIN_WEAPON',101,'new-character')",
        characterId);
  }

  private static void insertCustomizingPart(Database db, long characterId) {
    execUpdate(
        db,
        "INSERT INTO character_protocol_customizing(character_id,part_type,mesh_index,color1_index,color2_index,source) VALUES(?,'HAIR',1,2,3,'fuzz')",
        characterId);
  }

  private static void insertSkillRow(Database db, long characterId, String skillId) {
    execUpdate(
        db,
        "INSERT INTO character_skill(character_id,skill_id,level,source) VALUES(?,?,1,'Skill.initial')",
        characterId,
        skillId);
  }

  private static void seedAccount(Database db, String login) throws SQLException {
    try (Connection connection = db.open();
        PreparedStatement statement =
            connection.prepareStatement("INSERT INTO account(login) VALUES(?)")) {
      statement.setString(1, login);
      statement.executeUpdate();
    }
  }

  private static void installCreationMigrationTables(Database db) throws SQLException {
    String[] statements = {
      "CREATE TABLE IF NOT EXISTS character_protocol_identity(character_id INTEGER PRIMARY KEY,player_serial INTEGER NOT NULL UNIQUE CHECK(player_serial>0),source TEXT NOT NULL,created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)",
      "CREATE TABLE IF NOT EXISTS character_protocol_customizing(character_id INTEGER NOT NULL,part_type TEXT NOT NULL,mesh_index INTEGER NOT NULL,color1_index INTEGER NOT NULL,color2_index INTEGER NOT NULL,source TEXT NOT NULL,PRIMARY KEY(character_id,part_type))",
      "CREATE TABLE IF NOT EXISTS character_protocol_customizing_state(character_id INTEGER PRIMARY KEY,skin_index INTEGER NOT NULL,source TEXT NOT NULL)",
      "CREATE TABLE IF NOT EXISTS character_protocol_skill(oid INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,skill_id TEXT NOT NULL,bonus_point INTEGER NOT NULL DEFAULT 0,bonus_cooldown REAL NOT NULL DEFAULT 0,catalapis_consume_count INTEGER NOT NULL DEFAULT 0,overclock_point INTEGER NOT NULL DEFAULT 0,UNIQUE(character_id,skill_id))",
      "CREATE TABLE IF NOT EXISTS character_protocol_value(character_id INTEGER NOT NULL,scope TEXT NOT NULL,field_path TEXT NOT NULL,value_type TEXT NOT NULL,value TEXT NOT NULL,source TEXT NOT NULL,PRIMARY KEY(character_id,scope,field_path))",
      "CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER NOT NULL,slot TEXT NOT NULL,equip_id INTEGER NOT NULL,source TEXT,note TEXT,updated_at TEXT DEFAULT CURRENT_TIMESTAMP,instance_id INTEGER,PRIMARY KEY(character_id,slot))",
      "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,enhance_level INTEGER NOT NULL DEFAULT 0,created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,expire_time TEXT,tab INTEGER NOT NULL DEFAULT 0)",
      "CREATE TABLE IF NOT EXISTS character_quick_slot_state(character_id INTEGER PRIMARY KEY,initialized INTEGER NOT NULL DEFAULT 1,manually_changed INTEGER NOT NULL DEFAULT 0)",
      "CREATE TABLE IF NOT EXISTS character_item_quick_slot(character_id INTEGER NOT NULL,skill_tab INTEGER NOT NULL DEFAULT 0,slot INTEGER NOT NULL,item_id TEXT NOT NULL,PRIMARY KEY(character_id,skill_tab,slot))",
      "CREATE TABLE IF NOT EXISTS character_skill_growth_event(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,skill_id TEXT NOT NULL,old_level INTEGER,new_level INTEGER NOT NULL,created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)"
    };
    try (Connection connection = db.open();
        Statement stmt = connection.createStatement()) {
      for (String sql : statements) {
        stmt.execute(sql);
      }
    }
  }

  private static void execUpdate(Database db, String sql, Object... args) {
    try (Connection connection = db.open();
        PreparedStatement statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        statement.setObject(i + 1, args[i]);
      }
      statement.executeUpdate();
    } catch (SQLException failure) {
      throw new IllegalStateException("Test fixture SQL failed: " + sql, failure);
    }
  }

  private static int countPrimaryRow(Database db, long characterId) throws SQLException {
    return countRows(db, "SELECT COUNT(*) FROM game_character WHERE id = ?", characterId);
  }

  private static int countChildRows(Database db, String table, long characterId)
      throws SQLException {
    return countRows(db, "SELECT COUNT(*) FROM " + table + " WHERE character_id = ?", characterId);
  }

  private static int countRows(Database db, String sql, long characterId) throws SQLException {
    try (Connection connection = db.open();
        PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, characterId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteDirectoryQuietly(Path dir) {
    try (var walk = Files.walk(dir)) {
      walk.sorted((a, b) -> b.compareTo(a))
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ignored) {
                  // Best-effort cleanup of temp directory.
                }
              });
    } catch (Exception ignored) {
      // Best-effort cleanup of temp directory.
    }
  }
}
