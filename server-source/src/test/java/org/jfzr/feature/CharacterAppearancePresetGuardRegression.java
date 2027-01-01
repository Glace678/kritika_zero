// 【模块职责】验证外观预设入口的活跃角色门禁、只读快照安全性与 TextSanitizer 控制字符拦截。
// 【上游入口与下游输出】直接调用 CharacterAppearanceService 与 AppearancePreset，使用临时 SQLite 数据库验证断言。
// 【线程模型与不变量】单线程独立临时库执行，零外部网络依赖，断言软删/不存在角色不建表、不删行、不透传控制字符。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更外观预设门禁或名称校验后直接编译并运行本类。

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;

/** Focused regression suite for CharacterAppearanceService preset active-character guards and name sanitization. */
public final class CharacterAppearancePresetGuardRegression {
  private static int checks;

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("appearance-preset-guard-");
    try {
      Path catalogRoot = writeMinimalCatalog(work.resolve("catalog"));
      AppearanceCatalog catalog = AppearanceCatalog.load(catalogRoot);
      testPreTableGuardsAndReadOnlySnapshot(work.resolve("pre-table.db"), catalog);
      testNameSanitizationAndModelInvariant(work.resolve("sanitize.db"), catalog);
      testPostTableActiveSoftDeletedAndCorruptedRows(work.resolve("post-table.db"), catalog);
      System.out.println("PASS: CharacterAppearancePresetGuardRegression (" + checks + " checks)");
    } finally {
      deleteTree(work);
    }
  }

  private static void testPreTableGuardsAndReadOnlySnapshot(Path dbPath, AppearanceCatalog catalog)
      throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedMinimalDb(db, catalog);
      var service = new CharacterAppearanceService();

      require(service.listPresets(db, 1L).isEmpty(), "active character listPresets before table returns empty");
      require(!service.deletePreset(db, 1L, 0), "active character deletePreset before table returns false");
      service.clearPresets(db, 1L);
      require(!hasPresetTable(db), "active list/delete/clear before table must not create table");

      for (long blockedId : new long[] {2L, 999L}) {
        String kind = blockedId == 2L ? "soft-deleted" : "unknown";
        expectThrows(IllegalArgumentException.class, () -> service.listPresets(db, blockedId),
            kind + " character blocked on listPresets before table");
        expectThrows(IllegalArgumentException.class, () -> service.savePreset(db, blockedId, 0, "Valid"),
            kind + " character blocked on savePreset before table");
        expectThrows(IllegalArgumentException.class, () -> service.applyPreset(db, blockedId, 0),
            kind + " character blocked on applyPreset before table");
        expectThrows(IllegalArgumentException.class, () -> service.deletePreset(db, blockedId, 0),
            kind + " character blocked on deletePreset before table");
        expectThrows(IllegalArgumentException.class, () -> service.clearPresets(db, blockedId),
            kind + " character blocked on clearPresets before table");
      }
      require(!hasPresetTable(db), "blocked preset operations must not create p5_appearance_preset");
    }

    try (var roDb = Database.readOnlySnapshot(dbPath, SoloBalance.VANILLA)) {
      var service = new CharacterAppearanceService();
      require(service.listPresets(roDb, 1L).isEmpty(), "read-only snapshot listPresets active before table");
      expectThrows(IllegalArgumentException.class, () -> service.listPresets(roDb, 2L),
          "read-only snapshot listPresets rejects soft-deleted character before table");
      expectThrows(IllegalArgumentException.class, () -> service.listPresets(roDb, 999L),
          "read-only snapshot listPresets rejects unknown character before table");
    }
  }

  private static void testNameSanitizationAndModelInvariant(Path dbPath, AppearanceCatalog catalog)
      throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedMinimalDb(db, catalog);
      var service = new CharacterAppearanceService();

      List<String> disallowedNames =
          List.of(
              "",
              "   ",
              "a".repeat(33),
              "\u0000Preset",
              "Pre\u0000set",
              "Preset\u0000",
              "\nPreset",
              "Pre\r\nset",
              "Preset\r",
              "\tPreset",
              "Pre\tset",
              "Preset\t",
              "\u001b[31mRed",
              "Red\u001b[0m",
              "\u001bPreset",
              "Preset\u001b",
              "\u0000\r\n\u001b[31mBad",
              "\u200BPreset",
              "Pre\u200Bset",
              "Pre\u202Eset",
              "Pre\uFEFFset",
              "Pre\u2028set",
              "Pre\u2029set");

      expectThrows(IllegalArgumentException.class, () -> service.savePreset(db, 1L, 0, null),
          "savePreset rejects null name");
      expectThrows(IllegalArgumentException.class,
          () -> new CharacterAppearanceService.AppearancePreset(0, null, Map.of(), Map.of(), List.of()),
          "AppearancePreset constructor rejects null name");

      for (String bad : disallowedNames) {
        expectThrows(IllegalArgumentException.class, () -> service.savePreset(db, 1L, 0, bad),
            "savePreset rejects disallowed name");
        expectThrows(IllegalArgumentException.class,
            () -> new CharacterAppearanceService.AppearancePreset(0, bad, Map.of(), Map.of(), List.of()),
            "AppearancePreset constructor rejects disallowed name");
      }
      require(!hasPresetTable(db), "rejected preset names must not create table");

      var trimmed = service.savePreset(db, 1L, 0, " DefaultClean ");
      require("DefaultClean".equals(trimmed.name()), "ASCII leading/trailing spaces trimmed");
      var cjk = service.savePreset(db, 1L, 1, " 城镇外观 Alpha 01 ");
      require("城镇外观 Alpha 01".equals(cjk.name()), "CJK + ASCII + inner space accepted");
      var exact32 = service.savePreset(db, 1L, 2, "  " + "a".repeat(32) + "  ");
      require(exact32.name().length() == 32, "32-char trimmed name accepted");
      require(service.listPresets(db, 1L).size() == 3, "valid presets persisted");
    }
  }

  private static void testPostTableActiveSoftDeletedAndCorruptedRows(
      Path dbPath, AppearanceCatalog catalog) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedMinimalDb(db, catalog);
      var service = new CharacterAppearanceService();
      service.savePreset(db, 1L, 0, "MainTown");
      service.savePreset(db, 1L, 1, "RaidLook");
      require(service.listPresets(db, 1L).size() == 2, "active character 1 has 2 presets");
      require(service.listPresets(db, 3L).isEmpty(), "active character 3 isolated from character 1");
    }

    try (var roDb = Database.readOnlySnapshot(dbPath, SoloBalance.VANILLA)) {
      var service = new CharacterAppearanceService();
      require(service.listPresets(roDb, 1L).size() == 2, "read-only snapshot reads persisted presets");
      require(service.listPresets(roDb, 3L).isEmpty(), "read-only snapshot isolates active character 3");
      expectThrows(IllegalArgumentException.class, () -> service.listPresets(roDb, 2L),
          "read-only snapshot rejects soft-deleted character after table exists");
      expectThrows(IllegalArgumentException.class, () -> service.listPresets(roDb, 999L),
          "read-only snapshot rejects unknown character after table exists");
    }

    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      var service = new CharacterAppearanceService();
      // Soft-delete character 1 while it still owns persisted preset rows
      sql(db, "UPDATE game_character SET delete_at='2026-01-01T00:00:00Z' WHERE id=1");
      expectThrows(IllegalArgumentException.class, () -> service.listPresets(db, 1L),
          "newly soft-deleted character rejected on listPresets");
      expectThrows(IllegalArgumentException.class, () -> service.savePreset(db, 1L, 2, "Nope"),
          "newly soft-deleted character rejected on savePreset");
      expectThrows(IllegalArgumentException.class, () -> service.applyPreset(db, 1L, 0),
          "newly soft-deleted character rejected on applyPreset");
      expectThrows(IllegalArgumentException.class, () -> service.deletePreset(db, 1L, 0),
          "newly soft-deleted character rejected on deletePreset");
      expectThrows(IllegalArgumentException.class, () -> service.clearPresets(db, 1L),
          "newly soft-deleted character rejected on clearPresets");
      require(countPresetRows(db, 1L) == 2,
          "rejected deletePreset/clearPresets on soft-deleted character leave existing rows intact");

      // Legacy corrupted row for active character 3 is blocked on read/apply, but still cleanable on delete/clear
      try (var conn = db.open();
          var ps =
              conn.prepareStatement(
                  "INSERT INTO p5_appearance_preset"
                      + "(character_id,preset_id,name,avatar_visibility_spec,hidden_equipments_spec)"
                      + " VALUES(?,?,?,'','')")) {
        ps.setLong(1, 3L);
        ps.setInt(2, 0);
        ps.setString(3, "Bad\u001b[31mName");
        ps.executeUpdate();
        ps.setInt(2, 1);
        ps.setString(3, "Bad\u0000Two");
        ps.executeUpdate();
      }
      expectThrows(IllegalArgumentException.class, () -> service.listPresets(db, 3L),
          "listPresets rejects corrupted legacy row containing control chars");
      expectThrows(IllegalArgumentException.class, () -> service.applyPreset(db, 3L, 0),
          "applyPreset rejects corrupted legacy row containing control chars");
      require(service.deletePreset(db, 3L, 0), "active character deletePreset cleans corrupted row 0");
      require(countPresetRows(db, 3L) == 1, "one corrupted row remains for character 3");
      service.clearPresets(db, 3L);
      require(countPresetRows(db, 3L) == 0 && service.listPresets(db, 3L).isEmpty(),
          "active character clearPresets cleans remaining corrupted rows");
    }
  }

  private static void seedMinimalDb(Database db, AppearanceCatalog catalog) throws Exception {
    sql(db,
        "CREATE TABLE EquipmentSetInfo(row_id INTEGER PRIMARY KEY,Id TEXT,EquipParts TEXT,src_file TEXT)",
        "CREATE TABLE EquipEffectInfo(row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,MinEquipedCount INTEGER)",
        "CREATE TABLE IncreaseStatus(row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,Id TEXT,IncreaseType TEXT,Value REAL)",
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,account_id INTEGER,name TEXT,delete_at TEXT)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Grade TEXT,Dyeable TEXT,"
            + "EquipInfo_EquipPart TEXT,EquipInfo_PetInfoId TEXT,EquipInfo_EquipmentSetInfoId TEXT,"
            + "EquipInfo_Status_key TEXT,EquipInfo_Status_value TEXT)",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,slot_key INTEGER,"
            + "slot_index INTEGER,item_serial INTEGER,item_serial_hi INTEGER DEFAULT 0,item_row_id INTEGER,"
            + "item_id TEXT,tab INTEGER,equipped INTEGER,grade TEXT DEFAULT 'RARE',durability REAL DEFAULT 100.0,"
            + "enhance_level INTEGER DEFAULT 0)",
        "CREATE TABLE game_guild(id INTEGER PRIMARY KEY,novice INTEGER,level INTEGER)",
        "CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY,guild_id INTEGER)",
        "CREATE TABLE track2_mail(id INTEGER PRIMARY KEY)",
        "CREATE TABLE character_fatigue(character_id INTEGER,business_day TEXT,base_spent INTEGER,membership_spent INTEGER)",
        "INSERT INTO game_character VALUES(1,1,'ActiveHero',NULL),"
            + "(2,1,'DeletedHero','2026-01-01T00:00:00Z'),"
            + "(3,1,'SecondHero',NULL)");
    try (var conn = db.open()) {
      GearRevisionSchema.schema(conn);
      WearPreferences.schema(conn);
      SoloGuildProgress.schema(conn);
    }
    SoloGuildProgress.configure(db, catalog);
  }

  private static boolean hasPresetTable(Database db) throws Exception {
    try (var conn = db.open();
        var ps =
            conn.prepareStatement(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name='p5_appearance_preset'");
        var rows = ps.executeQuery()) {
      return rows.next();
    }
  }

  private static int countPresetRows(Database db, long characterId) throws Exception {
    try (var conn = db.open();
        var ps = conn.prepareStatement("SELECT COUNT(*) FROM p5_appearance_preset WHERE character_id=?")) {
      ps.setLong(1, characterId);
      try (var rows = ps.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static Path writeMinimalCatalog(Path root) throws Exception {
    Path itemDir = root.resolve("Common/Database/Item");
    Files.createDirectories(itemDir);
    Files.writeString(itemDir.resolve("AvatarDyeColorInfo.xml"), """
        <Root><AvatarDyeColorInfo>
          <ColorInfoList><item><key value="0"/><value value="(1.0, 1.0, 1.0, 1.0)"/></item></ColorInfoList>
        </AvatarDyeColorInfo></Root>
        """);
    Files.writeString(root.resolve("Common/Database/GuildInfo.xml"), """
        <Root><GuildInfo>
          <MaxLevel value="1"/><XpTable><item value="0"/></XpTable>
          <ConnectionGainGuildXp value="5"/><SpentFatigueGainGuildXp value="1"/>
          <SpGainPerLevelUp value="1"/><Skills><item><Id value="G1"/></item></Skills>
        </GuildInfo></Root>
        """);
    return root;
  }

  private static void sql(Database db, String... statements) throws Exception {
    try (var conn = db.open(); var st = conn.createStatement()) {
      for (String s : statements) {
        st.execute(s);
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void expectThrows(
      Class<? extends Throwable> expected, ThrowingRunnable action, String label) {
    checks++;
    try {
      action.run();
    } catch (Throwable caught) {
      if (expected.isInstance(caught)) {
        return;
      }
      throw new AssertionError("FAIL " + label + ": unexpected " + caught, caught);
    }
    throw new AssertionError("FAIL " + label + ": expected " + expected.getSimpleName());
  }

  private static void require(boolean ok, String label) {
    checks++;
    if (!ok) {
      throw new AssertionError("FAIL: " + label);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    }
  }
}
