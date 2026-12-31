/* 【模块职责】零冲突创角原子性与职业性别匹配接线验收套件，覆盖全职业性别矩阵与五步建角故障回滚。
 * 【上游入口与下游输出】独立 main 执行；验证 PlayerManagement、AppearanceWireCheck、L055_CustomizingGenderGuard 与 L055_CreateAtomicityGuard。
 * 【线程模型与不变量】单线程隔离临时 SQLite 库，退出前清理临时目录；严禁触碰存量库，验证失败 0 残留且同账号兄弟角色完好。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更建角接线契约或职业性别矩阵后编译并运行本测试，退出码 0 方为通过。
 */

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.feature.AppearanceWireCheck;
import org.jfzr.protocol.CreateReplyBuilder;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.PlayerManagement;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.redteam.guards.L055_CreateAtomicityGuard;
import org.jfzr.redteam.guards.L055_CustomizingGenderGuard;

public final class L055_CreateLifecycleWiringFuzzTest {
  private static final String TEST_LOGIN = "l055_wiring_account";
  private static final String SIBLING_NAME = "L055WiringSibling";
  private static final byte[] OK_REPLY = new byte[] {0x04, (byte) 0xCE, 0x00, 0x00};

  private static final Map<String, Integer> CANONICAL_CLASS_GENDER =
      Map.ofEntries(
          Map.entry("WARRIOR", L055_CustomizingGenderGuard.GENDER_MALE),
          Map.entry("MAGICGUNNER", L055_CustomizingGenderGuard.GENDER_MALE),
          Map.entry("MONK", L055_CustomizingGenderGuard.GENDER_MALE),
          Map.entry("SIDECHARACTER4", L055_CustomizingGenderGuard.GENDER_MALE),
          Map.entry("THIEF", L055_CustomizingGenderGuard.GENDER_FEMALE),
          Map.entry("F_SCYTHE_00", L055_CustomizingGenderGuard.GENDER_FEMALE),
          Map.entry("F_LOLITA_00", L055_CustomizingGenderGuard.GENDER_FEMALE),
          Map.entry("F_WARRIOR", L055_CustomizingGenderGuard.GENDER_FEMALE),
          Map.entry("SIDECHARACTER1", L055_CustomizingGenderGuard.GENDER_FEMALE),
          Map.entry("SIDECHARACTER2", L055_CustomizingGenderGuard.GENDER_FEMALE),
          Map.entry("SIDECHARACTER3", L055_CustomizingGenderGuard.GENDER_FEMALE),
          Map.entry("SIDECHARACTER5", L055_CustomizingGenderGuard.GENDER_FEMALE));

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

  private static int checks = 0;

  private enum FaultStage {
    NONE,
    SILENT_GENDER_FAIL,
    EQUIPMENT_THROW,
    SKILL_THROW,
    CUSTOMIZING_THROW,
    BUILD_OK_NULL
  }

  private L055_CreateLifecycleWiringFuzzTest() {}

  public static void main(String[] args) throws Exception {
    runAll();
  }

  public static void runAll() throws Exception {
    checks = 0;
    verifyBaselineGapControl();
    verifyFullClassGenderMatrix();
    verifyWireCreatePacketGate();
    verifyFiveStepAtomicityWiring();
    System.out.println("PASS: L055_CreateLifecycleWiringFuzzTest (" + checks + " checks)");
  }

  private static void verifyBaselineGapControl() {
    require(AppearanceWireCheck.isValidCreateGender(1), "baseline accepts gender=1 without class");
    require(AppearanceWireCheck.isValidCreateGender(2), "baseline accepts gender=2 without class");
    require(
        !L055_CustomizingGenderGuard.validateGenderForClass(2, 1, "WARRIOR"),
        "guard blocks cross-gender female WARRIOR");
    require(
        !L055_CustomizingGenderGuard.validateGenderForClass(1, 2, "THIEF"),
        "guard blocks cross-gender male THIEF");
  }

  private static void verifyFullClassGenderMatrix() {
    require(CANONICAL_CLASS_GENDER.size() == 12, "canonical base class count must be 12");
    int classType = 1;
    for (Map.Entry<String, Integer> entry : CANONICAL_CLASS_GENDER.entrySet()) {
      verifySingleBaseClass(entry.getKey(), entry.getValue(), classType);
      classType++;
    }
    String[] illegalClasses = {
      null, "", "  ", "UNKNOWN", "BERSERKER", "SHADOW_MAGE", "CAT_ACROBAT", "NON_EXISTENT"
    };
    for (String badClass : illegalClasses) {
      require(
          !L055_CustomizingGenderGuard.validateGenderForClass(1, 1, badClass),
          "reject male for illegal class=" + badClass);
      require(
          !L055_CustomizingGenderGuard.validateGenderForClass(2, 1, badClass),
          "reject female for illegal class=" + badClass);
    }
  }

  private static void verifySingleBaseClass(String classCode, int expectedGender, int classType) {
    int oppositeGender = expectedGender == 1 ? 2 : 1;
    require(
        L055_CustomizingGenderGuard.expectedGenderForClass(classCode) == expectedGender,
        "expectedGenderForClass mismatch for " + classCode);
    require(
        L055_CustomizingGenderGuard.validateGenderForClass(expectedGender, classType, classCode),
        "allow canonical " + classCode + " gender=" + expectedGender);
    String lowerPadded = " " + classCode.toLowerCase(Locale.ROOT) + " ";
    require(
        L055_CustomizingGenderGuard.validateGenderForClass(expectedGender, classType, lowerPadded),
        "allow normalized " + lowerPadded);
    require(
        !L055_CustomizingGenderGuard.validateGenderForClass(oppositeGender, classType, classCode),
        "block opposite gender=" + oppositeGender + " for " + classCode);
    for (int badGender : new int[] {-1, 0, 3, 99}) {
      require(
          !L055_CustomizingGenderGuard.validateGenderForClass(badGender, classType, classCode),
          "block invalid gender=" + badGender + " for " + classCode);
    }
    for (int badType : new int[] {-1, 0, PlayerManagement.MAX_CLASS_TYPE + 1}) {
      require(
          !L055_CustomizingGenderGuard.validateGenderForClass(expectedGender, badType, classCode),
          "block invalid classType=" + badType + " for " + classCode);
    }
  }

  private static void verifyWireCreatePacketGate() {
    byte[] validWarrior = buildCreatePacket("WireHeroA", 0, 1, 2, 1, 2, 3);
    require(evaluateCreateGate(validWarrior, "WARRIOR"), "valid male WARRIOR passes gate");
    byte[] forgedFemaleWarrior = buildCreatePacket("WireHeroB", 1, 1, 2, 1, 2, 3);
    require(!evaluateCreateGate(forgedFemaleWarrior, "WARRIOR"), "forged female WARRIOR blocked");
    byte[] validScythe = buildCreatePacket("WireHeroC", 1, 6, 3, 1, 1, 1);
    require(evaluateCreateGate(validScythe, "F_SCYTHE_00"), "valid female F_SCYTHE_00 passes");
    byte[] forgedMaleScythe = buildCreatePacket("WireHeroD", 0, 6, 3, 1, 1, 1);
    require(!evaluateCreateGate(forgedMaleScythe, "F_SCYTHE_00"), "forged male F_SCYTHE_00 blocked");
    byte[] badWireGender = buildCreatePacket("WireHeroE", 99, 1, 2, 1, 2, 3);
    require(!evaluateCreateGate(badWireGender, "WARRIOR"), "invalid wire gender=99 blocked");
    byte[] negativeCustomizing = buildCreatePacket("WireHeroF", 0, 1, -5, -128, -1, 0);
    require(!evaluateCreateGate(negativeCustomizing, "WARRIOR"), "negative customizing blocked");
  }

  private static boolean evaluateCreateGate(byte[] payload, String classCode) {
    String name = PlayerManagement.readLeadingWString(payload);
    int classType = PlayerManagement.parseClassType(payload, name);
    int playerGender = PlayerManagement.parsePlayerGender(payload, name);
    PlayerManagement.Customizing customizing = PlayerManagement.parseCustomizing(payload, name);
    return L055_CustomizingGenderGuard.validateGenderForClass(playerGender, classType, classCode)
        && L055_CustomizingGenderGuard.validateCustomizing(customizing);
  }

  private static void verifyFiveStepAtomicityWiring() throws Exception {
    Path tempDir = Files.createTempDirectory("l055-wiring-fuzz-");
    try (Database db = new Database(tempDir.resolve("wiring.db").toString())) {
      db.applySchema();
      installCreationTables(db);
      seedAccount(db, TEST_LOGIN);
      CharacterDao characters = new CharacterDao(db);
      CharacterDao.Character sibling = seedSiblingCharacter(db, characters);

      verifyGateBlocksBeforeDbWrite(db, characters, sibling.id());
      verifyAllFaultStagesRollback(db, characters, sibling.id());
      verifyWiredHappyPaths(db, characters, sibling.id());
    } finally {
      deleteDirectoryQuietly(tempDir);
    }
  }

  private static void verifyGateBlocksBeforeDbWrite(
      Database db, CharacterDao characters, long siblingId) throws Exception {
    byte[] forged = buildCreatePacket("BlockedCross", 1, 1, 1, 1, 1, 1);
    byte[] reply = simulateWiredCreate(db, characters, 1, forged, "WARRIOR", FaultStage.NONE);
    require(
        Arrays.equals(reply, CreateReplyBuilder.buildNg(6)),
        "cross-gender gate failure must return CreateReplyBuilder.buildNg(6)");
    require(countAccountCharacters(db) == 1, "gate rejection must leave 0 new game_character rows");
    assertSiblingIntact(db, siblingId, "GateReject");
  }

  private static void verifyAllFaultStagesRollback(
      Database db, CharacterDao characters, long siblingId) throws Exception {
    FaultStage[] faults = {
      FaultStage.SILENT_GENDER_FAIL,
      FaultStage.EQUIPMENT_THROW,
      FaultStage.SKILL_THROW,
      FaultStage.CUSTOMIZING_THROW,
      FaultStage.BUILD_OK_NULL
    };
    byte[] expectedNg = CreateReplyBuilder.buildNg(6);
    require(expectedNg != null && expectedNg.length > 0, "buildNg(6) must be non-empty");
    for (int i = 0; i < faults.length; i++) {
      FaultStage fault = faults[i];
      String name = "WiringFault_" + i;
      byte[] packet = buildCreatePacket(name, 0, 1, 1, 1, 2, 3);
      byte[] reply = simulateWiredCreate(db, characters, 1, packet, "WARRIOR", fault);
      require(Arrays.equals(reply, expectedNg), fault + " must return buildNg(6)");
      require(countAccountCharacters(db) == 1, fault + " must leave only sibling in game_character");
      assertNoResidualRowsExceptSibling(db, siblingId, fault.name());
      assertSiblingIntact(db, siblingId, fault.name());
      assertSlotAndNameReusable(db, characters, 1, name, fault.name());
    }
  }

  private static void verifyWiredHappyPaths(
      Database db, CharacterDao characters, long siblingId) throws Exception {
    byte[] malePacket = buildCreatePacket("WiredWarrior", 0, 1, 2, 1, 2, 3);
    byte[] maleReply =
        simulateWiredCreate(db, characters, 1, malePacket, "WARRIOR", FaultStage.NONE);
    require(Arrays.equals(maleReply, OK_REPLY), "happy male WARRIOR must return OK_REPLY");

    byte[] femalePacket = buildCreatePacket("WiredScythe", 1, 6, 3, 2, 1, 0);
    byte[] femaleReply =
        simulateWiredCreate(db, characters, 2, femalePacket, "F_SCYTHE_00", FaultStage.NONE);
    require(Arrays.equals(femaleReply, OK_REPLY), "happy female F_SCYTHE_00 must return OK_REPLY");

    require(countAccountCharacters(db) == 3, "happy paths must persist 2 new + 1 sibling rows");
    CharacterDao.Character warrior = characters.findByName(TEST_LOGIN, "WiredWarrior");
    CharacterDao.Character scythe = characters.findByName(TEST_LOGIN, "WiredScythe");
    require(warrior != null && scythe != null, "created characters must be queryable");
    require(L055_CreateAtomicityGuard.verifyGenderPersisted(db, warrior.id(), 1), "warrior gender=1");
    require(L055_CreateAtomicityGuard.verifyGenderPersisted(db, scythe.id(), 2), "scythe gender=2");
    assertAllChildTablesPopulated(db, warrior.id(), "WiredWarrior");
    assertAllChildTablesPopulated(db, scythe.id(), "WiredScythe");
    assertSiblingIntact(db, siblingId, "HappyPaths");
  }

  private static byte[] simulateWiredCreate(
      Database db,
      CharacterDao characters,
      int freeSlot,
      byte[] packet,
      String classCode,
      FaultStage fault) {
    if (!evaluateCreateGate(packet, classCode)) {
      return CreateReplyBuilder.buildNg(6);
    }
    String name = PlayerManagement.readLeadingWString(packet);
    int classType = PlayerManagement.parseClassType(packet, name);
    int playerGender = PlayerManagement.parsePlayerGender(packet, name);
    CharacterDao.Character created =
        characters.create(TEST_LOGIN, freeSlot, name, classType, 1, null, null);
    if (created == null) {
      return CreateReplyBuilder.buildNg(6);
    }
    byte[] payload =
        L055_CreateAtomicityGuard.guardCreationSteps(
            db,
            created.id(),
            playerGender,
            () -> runCreationInitSteps(db, characters, created.id(), playerGender, fault),
            () -> fault == FaultStage.BUILD_OK_NULL ? null : OK_REPLY);
    return payload == null ? CreateReplyBuilder.buildNg(6) : payload;
  }

  private static void runCreationInitSteps(
      Database db, CharacterDao characters, long characterId, int playerGender, FaultStage fault) {
    if (fault == FaultStage.SILENT_GENDER_FAIL) {
      seedAllChildTables(db, characterId);
      return;
    }
    characters.updateGender(characterId, playerGender);
    insertEquipmentAndInventory(db, characterId);
    if (fault == FaultStage.EQUIPMENT_THROW) {
      throw new IllegalStateException("Injected equipment failure");
    }
    insertSkillTables(db, characterId);
    if (fault == FaultStage.SKILL_THROW) {
      throw new IllegalStateException("Injected skill failure");
    }
    insertCustomizingTables(db, characterId);
    if (fault == FaultStage.CUSTOMIZING_THROW) {
      throw new IllegalStateException("Injected customizing failure");
    }
    insertProtocolRemainingTables(db, characterId);
  }

  private static void assertSlotAndNameReusable(
      Database db, CharacterDao characters, int slot, String name, String label) throws Exception {
    CharacterDao.Character recreated = characters.create(TEST_LOGIN, slot, name, 1, 1, null, null);
    require(recreated != null, label + ": slot & name must be reusable after rollback");
    L055_CreateAtomicityGuard.rollbackPartialCharacter(db, recreated.id());
    require(countPrimaryRow(db, recreated.id()) == 0, label + ": cleanup recreated row failed");
  }

  private static void assertNoResidualRowsExceptSibling(
      Database db, long siblingId, String label) throws Exception {
    for (String table : MONITORED_CHILD_TABLES) {
      int leaked =
          countRows(db, "SELECT COUNT(*) FROM " + table + " WHERE character_id <> ?", siblingId);
      require(leaked == 0, label + ": leaked " + leaked + " rows in " + table);
    }
  }

  private static void assertAllChildTablesPopulated(
      Database db, long characterId, String label) throws Exception {
    for (String table : MONITORED_CHILD_TABLES) {
      int count =
          countRows(db, "SELECT COUNT(*) FROM " + table + " WHERE character_id = ?", characterId);
      require(count > 0, label + ": expected rows in " + table);
    }
  }

  private static void assertSiblingIntact(Database db, long siblingId, String label)
      throws Exception {
    require(countPrimaryRow(db, siblingId) == 1, label + ": sibling game_character damaged");
    require(
        L055_CreateAtomicityGuard.verifyGenderPersisted(db, siblingId, 1),
        label + ": sibling gender damaged");
    assertAllChildTablesPopulated(db, siblingId, label + "-sibling");
  }

  private static CharacterDao.Character seedSiblingCharacter(Database db, CharacterDao characters) {
    CharacterDao.Character sibling =
        characters.create(TEST_LOGIN, 0, SIBLING_NAME, 1, 1, null, null);
    require(sibling != null, "seed sibling character failed");
    characters.updateGender(sibling.id(), 1);
    seedAllChildTables(db, sibling.id());
    return sibling;
  }

  private static void seedAllChildTables(Database db, long characterId) {
    insertEquipmentAndInventory(db, characterId);
    insertSkillTables(db, characterId);
    insertCustomizingTables(db, characterId);
    insertProtocolRemainingTables(db, characterId);
  }

  private static void insertEquipmentAndInventory(Database db, long characterId) {
    execUpdate(
        db,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_id,equipped) VALUES(?,0,-1,2001,'StarterWeapon',1)",
        characterId);
    execUpdate(
        db,
        "INSERT INTO character_equipment(character_id,slot,equip_id,source) VALUES(?,'MAIN_WEAPON',201,'new-character')",
        characterId);
  }

  private static void insertSkillTables(Database db, long characterId) {
    execUpdate(
        db,
        "INSERT INTO character_skill(character_id,skill_id,level,source) VALUES(?,'Skill_Init_01',1,'Skill.initial')",
        characterId);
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

  private static void insertCustomizingTables(Database db, long characterId) {
    execUpdate(
        db,
        "INSERT INTO character_protocol_customizing(character_id,part_type,mesh_index,color1_index,color2_index,source) VALUES(?,'HEAD',1,2,3,'wiring')",
        characterId);
    execUpdate(
        db,
        "INSERT INTO character_protocol_customizing_state(character_id,skin_index,source) VALUES(?,2,'wiring')",
        characterId);
  }

  private static void insertProtocolRemainingTables(Database db, long characterId) {
    execUpdate(
        db,
        "INSERT INTO character_protocol_identity(character_id,player_serial,source) VALUES(?,?, 'wiring')",
        characterId,
        characterId);
    execUpdate(
        db,
        "INSERT INTO character_protocol_skill(character_id,skill_id) VALUES(?,'Skill_Init_01')",
        characterId);
    execUpdate(
        db,
        "INSERT INTO character_protocol_value(character_id,scope,field_path,value_type,value,source) VALUES(?,'create','k','int','1','wiring')",
        characterId);
  }

  private static byte[] buildCreatePacket(
      String name, int wireGender, int classType, int skin, int mesh, int c1, int c2) {
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(name))
        .u32(wireGender)
        .u32(classType)
        .fieldTag("CustomizingData")
        .fieldTag("Apple::CustomizingData")
        .fieldTag("CustomizingPartDatas")
        .u16(14652)
        .u32(1)
        .fieldTag("item_0")
        .fieldTag("Apple::CustomizingData::CustomizingPartData")
        .bytes(RoleListBuilder.wstr("HEAD"))
        .u8(mesh & 0xFF)
        .u8(c1 & 0xFF)
        .u8(c2 & 0xFF)
        .u32(skin)
        .toByteArray();
  }

  private static void seedAccount(Database db, String login) throws SQLException {
    try (Connection connection = db.open();
        PreparedStatement statement =
            connection.prepareStatement("INSERT INTO account(login) VALUES(?)")) {
      statement.setString(1, login);
      statement.executeUpdate();
    }
  }

  private static void installCreationTables(Database db) throws SQLException {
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
      throw new IllegalStateException("Wiring fixture SQL failed: " + sql, failure);
    }
  }

  private static int countPrimaryRow(Database db, long characterId) throws SQLException {
    return countRows(db, "SELECT COUNT(*) FROM game_character WHERE id = ?", characterId);
  }

  private static int countAccountCharacters(Database db) throws SQLException {
    try (Connection connection = db.open();
        PreparedStatement statement =
            connection.prepareStatement("SELECT COUNT(*) FROM game_character");
        ResultSet rows = statement.executeQuery()) {
      return rows.next() ? rows.getInt(1) : 0;
    }
  }

  private static int countRows(Database db, String sql, long param) throws SQLException {
    try (Connection connection = db.open();
        PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, param);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static void require(boolean condition, String message) {
    checks++;
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void deleteDirectoryQuietly(Path dir) throws Exception {
    try (var walk = Files.walk(dir)) {
      List<Path> paths = walk.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path path : paths) {
        Files.deleteIfExists(path);
      }
    }
  }
}
