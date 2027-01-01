// 【模块职责】验证未鉴定随机模板装零预写防主键冲突，以及已鉴定高阶装按原版 SDB 抽取随机词条。
// 【上游入口与下游输出】运行于隔离临时 SQLite 库与临时 SDB XML 目录，调用 MonsterLootDao.death/claim。
// 【线程模型与不变量】每组用例使用独立临时目录与确定性随机源；无匹配 SDB 池时不造假词条。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅使用合成测试数据，不访问真实存档或静态库。
package org.jfzr.data.dao;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.jfzr.balance.EnhanceService;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.NativeEquipmentOptions;
import org.jfzr.data.MonsterLootMigration;
import org.jfzr.economy.RepairAndOptionService;
import org.jfzr.game.PlayerStatusCalculator;
import org.jfzr.game.WornOptionAudit;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NpcClassifier;
import org.slf4j.LoggerFactory;

public final class MonsterEquipmentIdentifyAndAffixRegression {
  private static final String GRADE = "LEGEND";
  private static final String PART = "MAIN_WEAPON";
  private static final String ITEM_ID = "RndLegendSword60";
  private static final int ITEM_LEVEL = 60;
  private static final double BASE_WEIGHT = 2.5;
  private static final double BASE_ATTACK_FACTOR = 100.0;
  private static final double AFFIX_ATTACK_FACTOR = 10.0;
  private static final double AFFIX_CRIT_FACTOR = 2.0;
  private static final double AFFIX_SPEED_FACTOR = 1.5;

  private MonsterEquipmentIdentifyAndAffixRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("monster_equip_identify_affix_");
    try {
      verifyUnidentifiedDropHasZeroConflictOnIdentify(tempDir.resolve("case1_unidentified"));
      verifyMissingIdentifiedColumnDefaultsToSafeUnidentified(tempDir.resolve("case1b_no_col"));
      verifyIdentifiedHighGradeDropRollsSdbAffixes(tempDir.resolve("case2_sdb_affix"));
      verifyCase2aUnrelatedEmptyLevelRangeDoesNotZeroDrops(tempDir.resolve("case2a_empty_level"));
      verifyCase2bWildcardZeroLevelRangeMatchesAnyLevel(tempDir.resolve("case2b_wildcard_level"));
      verifyCase2cMixedAddAndMultiplyPoolResolvesAccurately(tempDir.resolve("case2c_mixed_multiply"));
      verifyCase2dEquipCategoryAndSpecificTablePriority(tempDir.resolve("case2d_cat_specific"));
      verifyCase2ePoolsOnlyCompatAndCorruptXmlWarns(tempDir.resolve("case2e_compat_warn"));
      verifyIdentifiedWithoutPoolKeepsBaseStatusesOnly(tempDir.resolve("case3_no_pool"));
      verifySoloBossPityUnidentifiedDropHasZeroConflict(tempDir.resolve("caseA_solo_unid"));
      verifySoloBossPityIdentifiedDropRollsCriticalAffix(tempDir.resolve("caseB_solo_id_crit"));
      verifySoloBossPitySourceSplitAndReidentify(tempDir.resolve("caseB2_solo_reidentify"));
      verifySoloBossPityIdentifiedWithoutPoolKeepsBaseOnly(tempDir.resolve("caseC_solo_nopool"));
      verifySoloBossPityMissingIdentifiedColumnDefaultsSafe(tempDir.resolve("caseD_solo_nocol"));
      verifyEndToEndReidentifyAndAudit(tempDir.resolve("case4_e2e_reidentify"));
      verifyLockedOptionReidentifyOnIdentifiedDrop(tempDir.resolve("case4c_locked_reidentify"));
      verifyLegacyGroundStatusMigrationAddsSourceColumn(tempDir.resolve("case5_legacy_migration"));
      System.out.println("PASS: MonsterEquipmentIdentifyAndAffixRegression all checks passed");
    } finally {
      NpcClassifier.bindDatabase(null);
      deleteRecursively(tempDir);
    }
  }

  private static void verifyUnidentifiedDropHasZeroConflictOnIdentify(Path dir) throws Exception {
    Files.createDirectories(dir);
    Path dbPath = dir.resolve("unidentified.db");
    try (var db = new Database(dbPath.toString())) {
      seedBaseSchema(db, true, "false", true);
      NpcClassifier.bindDatabase(db);
      var dao = new MonsterLootDao(db, new Random(101));
      var drops = dao.death(11L, "run-unid", "St60", "NORMAL", "sec1", 501, "Boss60", 10f, 0f, 10f);
      check(drops.size() == 1, "expected 1 dropped weapon, got " + drops.size());
      MonsterLootDao.Ground drop = drops.get(0);
      check(ITEM_ID.equals(drop.item().id()), "unexpected drop item: " + drop.item().id());
      check(drop.item().status().isEmpty(),
          "unidentified template drop must not prewrite status, got " + drop.item().status());
      check(scalar(db, "SELECT count(*) FROM monster_ground_status") == 0,
          "monster_ground_status must be empty for unidentified drop");

      var claim = dao.claim(11L, "run-unid", "sec1", drop.serial());
      check(claim.result() == 0 && !claim.replay() && claim.changes().size() == 1,
          "claim failed: result=" + claim.result());
      long instanceId = claim.changes().get(0).item().id();
      check(scalar(db, "SELECT count(*) FROM equipment_instance_status WHERE instance_id="
              + instanceId + " AND source='monster-loot'") == 0,
          "equipment_instance_status must have 0 monster-loot rows for unidentified gear");

      simulateIdentifyReplace(db, instanceId, "AttackPower", 320.0);
      check(scalar(db, "SELECT count(*) FROM equipment_instance_status WHERE instance_id="
              + instanceId + " AND kind='STATUS' AND status_key='AttackPower'"
              + " AND source='p3:SDB-identify'") == 1,
          "p3:SDB-identify AttackPower row must be persisted cleanly");
      System.out.println("  [OK] Case 1: unidentified drop->claim->identify has zero PK conflict");
    }
  }

  private static void verifyMissingIdentifiedColumnDefaultsToSafeUnidentified(Path dir)
      throws Exception {
    Files.createDirectories(dir);
    Path dbPath = dir.resolve("missing_col.db");
    try (var db = new Database(dbPath.toString())) {
      seedBaseSchema(db, false, null, true);
      NpcClassifier.bindDatabase(db);
      var dao = new MonsterLootDao(db, new Random(102));
      var drops = dao.death(11L, "run-nocol", "St60", "NORMAL", "sec1", 502, "Boss60", 10f, 0f, 10f);
      check(drops.size() == 1 && drops.get(0).item().status().isEmpty(),
          "missing EquipInfo_Identified column must default to unidentified zero-prewrite");
      System.out.println("  [OK] Case 1b: missing EquipInfo_Identified column defaults to safe empty status");
    }
  }

  private static void verifyIdentifiedHighGradeDropRollsSdbAffixes(Path dir) throws Exception {
    Files.createDirectories(dir);
    writeMinimalSdbIdentifyOptions(dir);
    Path dbPath = dir.resolve("identified_sdb.db");
    try (var db = new Database(dbPath.toString())) {
      seedBaseSchema(db, true, "true", true);
      NpcClassifier.bindDatabase(db);
      var dao = new MonsterLootDao(db, new Random(2026));
      Set<String> signatures = new HashSet<>();
      double expectedBaseAtk = BASE_WEIGHT * BASE_ATTACK_FACTOR;

      for (int i = 0; i < 10; i++) {
        var drops = dao.death(
            11L, "run-id-" + i, "St60", "NORMAL", "sec1", 600 + i, "Boss60", 10f, 0f, 10f);
        check(drops.size() == 1, "expected 1 weapon on roll " + i);
        Map<String, Double> stats = drops.get(0).item().status();
        check(!stats.isEmpty(), "identified drop must contain statuses");
        check(stats.containsKey("AttackPower"), "base AttackPower must be present");
        validateAffixBounds(stats, expectedBaseAtk);
        signatures.add(stats.toString());
      }
      check(signatures.size() > 1,
          "10 consecutive identified legendary drops must produce >1 distinct stat combos, got "
              + signatures.size());
      System.out.println("  [OK] Case 2: 10 identified legendary drops produced "
          + signatures.size() + " distinct SDB-bounded stat combos");
    }
  }

  private static void verifyCase2aUnrelatedEmptyLevelRangeDoesNotZeroDrops(Path dir)
      throws Exception {
    Path sdbDir = writeSdbFiles(dir,
        "<item><EquipPart value=\"RING\"/><Grade value=\"RARE\"/>"
            + "<EquipCategory value=\"\"/><Id value=\"\"/>"
            + "<OptionDetails type=\"array\"><item><LevelRange value=\"\"/>"
            + "<StatusCountRange value=\"(1, 1)\"/><Statuses type=\"array\">"
            + "<item><Id value=\"Critical\"/><IncreaseType value=\"ADD\"/>"
            + "<ValueRange value=\"(3, 3)\"/><Probability value=\"1.0\"/></item>"
            + "</Statuses></item></OptionDetails></item>"
            + "<item><EquipPart value=\"MAIN_WEAPON\"/><Grade value=\"LEGEND\"/>"
            + "<EquipCategory value=\"\"/><Id value=\"\"/>"
            + "<OptionDetails type=\"array\"><item><LevelRange value=\"(50, 70)\"/>"
            + "<StatusCountRange value=\"(1, 1)\"/><Statuses type=\"array\">"
            + "<item><Id value=\"Critical\"/><IncreaseType value=\"ADD\"/>"
            + "<ValueRange value=\"(12, 12)\"/><Probability value=\"1.0\"/></item>"
            + "</Statuses></item></OptionDetails></item>");
    var nativeOpts = NativeEquipmentOptions.loadOptionPoolsOnly(sdbDir);
    var nativeRoll = nativeOpts.roll(PART, GRADE, ITEM_LEVEL, "", "", false, 42L);
    check(nativeRoll.size() == 1 && "Critical".equals(nativeRoll.get(0).id()),
        "NativeEquipmentOptions must roll Critical despite unrelated empty LevelRange");

    Map<String, Double> stats = dropIdentifiedWeapon(dir.resolve("case2a.db"), "", "");
    double expectedCrit = 12.0 * AFFIX_CRIT_FACTOR;
    check(stats.containsKey("Critical") && Math.abs(stats.get("Critical") - expectedCrit) < 1e-6,
        "Case 2A: expected Critical=" + expectedCrit + ", got " + stats);
    System.out.println("  [OK] Case 2A: unrelated empty LevelRange does not zero drops");
  }

  private static void verifyCase2bWildcardZeroLevelRangeMatchesAnyLevel(Path dir) throws Exception {
    Path sdbDir = writeSdbFiles(dir,
        "<item><EquipPart value=\"MAIN_WEAPON\"/><Grade value=\"LEGEND\"/>"
            + "<EquipCategory value=\"\"/><Id value=\"\"/>"
            + "<OptionDetails type=\"array\"><item><LevelRange value=\"(0, 0)\"/>"
            + "<StatusCountRange value=\"(1, 1)\"/><Statuses type=\"array\">"
            + "<item><Id value=\"AttackSpeed\"/><IncreaseType value=\"ADD\"/>"
            + "<ValueRange value=\"(4, 4)\"/><Probability value=\"1.0\"/></item>"
            + "</Statuses></item></OptionDetails></item>");
    var nativeOpts = NativeEquipmentOptions.loadOptionPoolsOnly(sdbDir);
    var nativeRoll = nativeOpts.roll(PART, GRADE, ITEM_LEVEL, "", "", false, 43L);
    check(nativeRoll.size() == 1 && "AttackSpeed".equals(nativeRoll.get(0).id()),
        "NativeEquipmentOptions must match (0, 0) wildcard pool");

    Map<String, Double> stats = dropIdentifiedWeapon(dir.resolve("case2b.db"), "", "");
    double expectedSpeed = 4.0 * AFFIX_SPEED_FACTOR;
    check(stats.containsKey("AttackSpeed") && Math.abs(stats.get("AttackSpeed") - expectedSpeed) < 1e-6,
        "Case 2B: expected AttackSpeed=" + expectedSpeed + ", got " + stats);
    System.out.println("  [OK] Case 2B: (0, 0) wildcard LevelRange matches Lv60 equipment");
  }

  private static void verifyCase2cMixedAddAndMultiplyPoolResolvesAccurately(Path dir)
      throws Exception {
    Path sdbDir = writeSdbFiles(dir,
        "<item><EquipPart value=\"MAIN_WEAPON\"/><Grade value=\"LEGEND\"/>"
            + "<EquipCategory value=\"\"/><Id value=\"\"/>"
            + "<OptionDetails type=\"array\"><item><LevelRange value=\"(50, 70)\"/>"
            + "<StatusCountRange value=\"(3, 3)\"/><Statuses type=\"array\">"
            + "<item><Id value=\"AttackPower\"/><IncreaseType value=\"MULTIPLY\"/>"
            + "<ValueRange value=\"(1.5, 1.5)\"/><Probability value=\"1.0\"/></item>"
            + "<item><Id value=\"BossDamageRate\"/><IncreaseType value=\"MULTIPLY\"/>"
            + "<ValueRange value=\"(0.2, 0.2)\"/><Probability value=\"1.0\"/></item>"
            + "<item><Id value=\"Critical\"/><IncreaseType value=\"ADD\"/>"
            + "<ValueRange value=\"(10, 10)\"/><Probability value=\"1.0\"/></item>"
            + "</Statuses></item></OptionDetails></item>");
    var nativeOpts = NativeEquipmentOptions.loadOptionPoolsOnly(sdbDir);
    var nativeRoll = nativeOpts.roll(PART, GRADE, ITEM_LEVEL, "", "", false, 44L);
    check(nativeRoll.size() == 3, "NativeEquipmentOptions must retain mixed ADD/MULTIPLY pool");

    Path dbPath = dir.resolve("case2c.db");
    Map<String, Double> stats = dropIdentifiedWeapon(dbPath, "", "");
    double expectedBaseAtk = BASE_WEIGHT * BASE_ATTACK_FACTOR;
    double expectedAtk = expectedBaseAtk * 1.5 * AFFIX_ATTACK_FACTOR;
    double expectedCrit = 10.0 * AFFIX_CRIT_FACTOR;
    check(Math.abs(stats.getOrDefault("AttackPower", 0d) - expectedAtk) < 1e-6,
        "Case 2C: expected MULTIPLY AttackPower=" + expectedAtk + ", got " + stats);
    check(Math.abs(stats.getOrDefault("BossDamageRate", 0d) - 0.2) < 1e-6,
        "Case 2C: expected raw MULTIPLY BossDamageRate=0.2, got " + stats);
    check(Math.abs(stats.getOrDefault("Critical", 0d) - expectedCrit) < 1e-6,
        "Case 2C: expected ADD Critical=" + expectedCrit + ", got " + stats);
    try (var db = new Database(dbPath.toString())) {
      for (String key : List.of("AttackPower", "BossDamageRate", "Critical")) {
        check("p3:SDB-identify".equals(scalarText(db,
                "SELECT source FROM monster_ground_status WHERE status_key='" + key + "'")),
            "Case 2C: monster_ground_status " + key + " must have source='p3:SDB-identify'");
      }
    }
    System.out.println("  [OK] Case 2C: mixed ADD + MULTIPLY pool resolved accurately with p3:SDB-identify sources");
  }

  private static void verifyCase2dEquipCategoryAndSpecificTablePriority(Path dir) throws Exception {
    Path sdbDir = writeSdbFiles(dir,
        "<item><EquipPart value=\"MAIN_WEAPON\"/><Grade value=\"LEGEND\"/>"
            + "<EquipCategory value=\"\"/><Id value=\"\"/>"
            + "<OptionDetails type=\"array\"><item><LevelRange value=\"(50, 70)\"/>"
            + "<StatusCountRange value=\"(1, 1)\"/><Statuses type=\"array\">"
            + "<item><Id value=\"Critical\"/><IncreaseType value=\"ADD\"/>"
            + "<ValueRange value=\"(5, 5)\"/><Probability value=\"1.0\"/></item>"
            + "</Statuses></item></OptionDetails></item>"
            + "<item><EquipPart value=\"MAIN_WEAPON\"/><Grade value=\"LEGEND\"/>"
            + "<EquipCategory value=\"GREAT_SWORD\"/><Id value=\"\"/>"
            + "<OptionDetails type=\"array\"><item><LevelRange value=\"(50, 70)\"/>"
            + "<StatusCountRange value=\"(1, 1)\"/><Statuses type=\"array\">"
            + "<item><Id value=\"AttackSpeed\"/><IncreaseType value=\"ADD\"/>"
            + "<ValueRange value=\"(8, 8)\"/><Probability value=\"1.0\"/></item>"
            + "</Statuses></item></OptionDetails></item>"
            + "<item><EquipPart value=\"\"/><Grade value=\"\"/>"
            + "<EquipCategory value=\"\"/><Id value=\"SpecBossSword60\"/>"
            + "<OptionDetails type=\"array\"><item><LevelRange value=\"(0, 0)\"/>"
            + "<StatusCountRange value=\"(1, 1)\"/><Statuses type=\"array\">"
            + "<item><Id value=\"BossDamageRate\"/><IncreaseType value=\"MULTIPLY\"/>"
            + "<ValueRange value=\"(0.35, 0.35)\"/><Probability value=\"1.0\"/></item>"
            + "</Statuses></item></OptionDetails></item>");
    var nativeOpts = NativeEquipmentOptions.loadOptionPoolsOnly(sdbDir);
    check("AttackSpeed".equals(
            nativeOpts.roll(PART, GRADE, ITEM_LEVEL, "GREAT_SWORD", "", false, 45L).get(0).id()),
        "NativeEquipmentOptions must prioritize GREAT_SWORD category pool");
    check("BossDamageRate".equals(
            nativeOpts.roll(PART, GRADE, ITEM_LEVEL, "GREAT_SWORD", "SpecBossSword60", false, 46L)
                .get(0).id()),
        "NativeEquipmentOptions must prioritize SpecificIdentifyTableId pool");

    Map<String, Double> catStats = dropIdentifiedWeapon(dir.resolve("cat.db"), "GREAT_SWORD", "");
    check(Math.abs(catStats.getOrDefault("AttackSpeed", 0d) - 8.0 * AFFIX_SPEED_FACTOR) < 1e-6
            && !catStats.containsKey("Critical"),
        "Case 2D: GREAT_SWORD must hit category pool only, got " + catStats);

    Map<String, Double> specStats =
        dropIdentifiedWeapon(dir.resolve("spec.db"), "GREAT_SWORD", "SpecBossSword60");
    check(Math.abs(specStats.getOrDefault("BossDamageRate", 0d) - 0.35) < 1e-6
            && !specStats.containsKey("AttackSpeed"),
        "Case 2D: SpecificIdentifyTableId must take highest priority, got " + specStats);

    Map<String, Double> genericStats = dropIdentifiedWeapon(dir.resolve("generic.db"), "", "");
    check(Math.abs(genericStats.getOrDefault("Critical", 0d) - 5.0 * AFFIX_CRIT_FACTOR) < 1e-6
            && !genericStats.containsKey("AttackSpeed")
            && !genericStats.containsKey("BossDamageRate"),
        "Case 2D: uncategorized item must hit generic pool only, got " + genericStats);
    System.out.println("  [OK] Case 2D: EquipCategory & SpecificIdentifyTableId priority matches NativeEquipmentOptions");
  }

  private static void verifyCase2ePoolsOnlyCompatAndCorruptXmlWarns(Path dir) throws Exception {
    Path okDir = dir.resolve("pools_only");
    Path okSdb = writeSdbFiles(okDir,
        "<item><EquipPart value=\"MAIN_WEAPON\"/><Grade value=\"LEGEND\"/>"
            + "<EquipCategory value=\"\"/><Id value=\"\"/>"
            + "<OptionDetails type=\"array\"><item><LevelRange value=\"(50, 70)\"/>"
            + "<StatusCountRange value=\"(1, 1)\"/><Statuses type=\"array\">"
            + "<item><Id value=\"Critical\"/><IncreaseType value=\"ADD\"/>"
            + "<ValueRange value=\"(7, 7)\"/><Probability value=\"1.0\"/></item>"
            + "</Statuses></item></OptionDetails></item>");
    check(!Files.exists(okSdb.resolve("Item/IdentifyUnsealCostInfo.xml")),
        "IdentifyUnsealCostInfo.xml must be absent in pools-only fixture");
    Map<String, Double> okStats = dropIdentifiedWeapon(okDir.resolve("ok.db"), "", "");
    check(Math.abs(okStats.getOrDefault("Critical", 0d) - 7.0 * AFFIX_CRIT_FACTOR) < 1e-6,
        "Case 2E: pools-only directory without IdentifyUnsealCostInfo.xml must succeed, got " + okStats);

    Path badDir = dir.resolve("corrupt_xml");
    Path badSdb = Files.createDirectories(badDir.resolve("Resource/Common/Database"));
    Files.writeString(badSdb.resolve("IdentifyOptionList.xml"),
        "<root><list><item value=\"/Database/MissingOptionFile.xml\"/></list></root>");
    Logger lootLogger = (Logger) LoggerFactory.getLogger(MonsterLootEquipment.class);
    var appender = new ListAppender<ILoggingEvent>();
    appender.start();
    lootLogger.addAppender(appender);
    try {
      Map<String, Double> badStats = dropIdentifiedWeapon(badDir.resolve("bad.db"), "", "");
      double expectedBaseAtk = BASE_WEIGHT * BASE_ATTACK_FACTOR;
      check(badStats.size() == 1 && Math.abs(badStats.get("AttackPower") - expectedBaseAtk) < 1e-6,
          "Case 2E: corrupt/missing SDB XML must safely keep base stats only, got " + badStats);
      boolean sawWarn = appender.list.stream()
          .anyMatch(ev -> ev.getLevel() == Level.WARN
              && ev.getFormattedMessage().contains("IdentifyOptionList.xml"));
      check(sawWarn, "Case 2E: expected WARN log when IdentifyOptionList.xml fails to load");
    } finally {
      lootLogger.detachAppender(appender);
      appender.stop();
    }
    System.out.println("  [OK] Case 2E: pools-only loading works & corrupt XML emits WARN with safe fallback");
  }

  private static Path writeSdbFiles(Path dir, String partItemsXml) throws Exception {
    Path sdbDir = Files.createDirectories(dir.resolve("Resource/Common/Database"));
    Files.writeString(sdbDir.resolve("IdentifyOptionList.xml"),
        "<root><list><item value=\"/Database/IdentifyOptionLegend.xml\"/></list></root>");
    Files.writeString(sdbDir.resolve("IdentifyOptionLegend.xml"),
        "<root><list>" + partItemsXml + "</list></root>");
    return sdbDir;
  }

  private static Map<String, Double> dropIdentifiedWeapon(
      Path dbPath, String equipCategory, String specificTableId) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedBaseSchema(db, true, "true", true, equipCategory, specificTableId);
      NpcClassifier.bindDatabase(db);
      var dao = new MonsterLootDao(db, new Random(2026));
      var drops = dao.death(11L, "run-parity", "St60", "NORMAL", "sec1", 801, "Boss60", 10f, 0f, 10f);
      check(drops.size() == 1, "expected 1 weapon drop, got " + drops.size());
      return drops.get(0).item().status();
    }
  }

  private static void verifyIdentifiedWithoutPoolKeepsBaseStatusesOnly(Path dir) throws Exception {
    Files.createDirectories(dir);
    Path dbPath = dir.resolve("identified_nopool.db");
    try (var db = new Database(dbPath.toString())) {
      seedBaseSchema(db, true, "1", false);
      NpcClassifier.bindDatabase(db);
      var dao = new MonsterLootDao(db, new Random(303));
      var drops = dao.death(11L, "run-nopool", "St60", "NORMAL", "sec1", 701, "Boss60", 10f, 0f, 10f);
      check(drops.size() == 1, "expected 1 weapon without SDB pool");
      Map<String, Double> stats = drops.get(0).item().status();
      double expectedAtk = BASE_WEIGHT * BASE_ATTACK_FACTOR;
      check(stats.size() == 1 && stats.containsKey("AttackPower"),
          "without SDB pool must keep only base template status, got " + stats);
      check(Math.abs(stats.get("AttackPower") - expectedAtk) < 1e-6,
          "expected AttackPower=" + expectedAtk + " via item_status_by_level fallback, got " + stats);
      System.out.println("  [OK] Case 3: identified drop without SDB pool keeps exact base stats only");
    }
  }

  private static void verifySoloBossPityUnidentifiedDropHasZeroConflict(Path dir) throws Exception {
    Files.createDirectories(dir);
    Path dbPath = dir.resolve("solo_unidentified.db");
    try (var db = new Database(dbPath.toString(), soloEnabled())) {
      seedSoloBossSchema(db, true, "false");
      NpcClassifier.bindDatabase(db);
      var dao = new MonsterLootDao(db, new Random(401));
      var drops = dao.death(11L, "run-solo-unid", "St60", "NORMAL", "sec1", 801, "Boss60", 10f, 0f, 10f);
      MonsterLootDao.Ground drop = findItemDrop(drops, ITEM_ID);
      check(drop.item().status().isEmpty(),
          "solo boss pity unidentified drop must not prewrite status, got " + drop.item().status());
      check(scalar(db, "SELECT count(*) FROM monster_ground_status") == 0,
          "monster_ground_status must be empty for solo boss pity unidentified drop");

      var claim = dao.claim(11L, "run-solo-unid", "sec1", drop.serial());
      check(claim.result() == 0 && !claim.replay() && claim.changes().size() == 1,
          "solo boss pity claim failed: result=" + claim.result());
      long instanceId = claim.changes().get(0).item().id();
      check(scalar(db, "SELECT count(*) FROM equipment_instance_status WHERE instance_id="
              + instanceId + " AND source='monster-loot'") == 0,
          "equipment_instance_status must have 0 monster-loot rows for solo boss pity unidentified gear");

      simulateIdentifyReplace(db, instanceId, "AttackPower", 320.0);
      check(scalar(db, "SELECT count(*) FROM equipment_instance_status WHERE instance_id="
              + instanceId + " AND kind='STATUS' AND status_key='AttackPower'"
              + " AND source='p3:SDB-identify'") == 1,
          "p3:SDB-identify AttackPower row must be persisted cleanly for solo boss pity gear");
      System.out.println("  [OK] Case A: solo boss pity unidentified drop->claim->identify has zero PK conflict");
    }
  }

  private static void verifySoloBossPityIdentifiedDropRollsCriticalAffix(Path dir) throws Exception {
    Files.createDirectories(dir);
    writeSoloCriticalSdbIdentifyOptions(dir);
    Path dbPath = dir.resolve("solo_identified_crit.db");
    try (var db = new Database(dbPath.toString(), soloEnabled())) {
      seedSoloBossSchema(db, true, "true");
      NpcClassifier.bindDatabase(db);
      var dao = new MonsterLootDao(db, new Random(402));
      var drops = dao.death(11L, "run-solo-crit", "St60", "NORMAL", "sec1", 802, "Boss60", 10f, 0f, 10f);
      MonsterLootDao.Ground drop = findItemDrop(drops, ITEM_ID);
      Map<String, Double> stats = drop.item().status();
      double expectedBaseAtk = BASE_WEIGHT * BASE_ATTACK_FACTOR;
      check(stats.size() == 2 && stats.containsKey("AttackPower") && stats.containsKey("Critical"),
          "solo boss pity identified drop must contain base AttackPower and Critical affix, got " + stats);
      check(Math.abs(stats.get("AttackPower") - expectedBaseAtk) < 1e-6,
          "expected base AttackPower=" + expectedBaseAtk + ", got " + stats.get("AttackPower"));
      double crit = stats.get("Critical");
      check(crit >= 5.0 * AFFIX_CRIT_FACTOR - 1e-6 && crit <= 25.0 * AFFIX_CRIT_FACTOR + 1e-6,
          "solo boss pity Critical affix out of SDB range: " + crit);
      check("monster-loot".equals(scalarText(db,
              "SELECT source FROM monster_ground_status WHERE loot_id=" + drop.id()
                  + " AND status_key='AttackPower'")),
          "Case B: solo boss pity base AttackPower must have source='monster-loot'");
      check("p3:SDB-identify".equals(scalarText(db,
              "SELECT source FROM monster_ground_status WHERE loot_id=" + drop.id()
                  + " AND status_key='Critical'")),
          "Case B: solo boss pity Critical affix must have source='p3:SDB-identify'");
      System.out.println("  [OK] Case B: solo boss pity identified drop preserves AttackPower and rolls SDB Critical=" + crit);
    }
  }

  private static void verifySoloBossPitySourceSplitAndReidentify(Path dir) throws Exception {
    Path resDir = Files.createDirectories(dir.resolve("Resource"));
    writeReidentifySupportResources(resDir);
    writeSoloBossReidentifyPoolXml(resDir.resolve("Common/Database"));
    Path dbPath = dir.resolve("solo_pity_reidentify.db");
    try (var db = new Database(dbPath.toString(), soloEnabled())) {
      seedSoloBossReidentifySchema(db);
      NpcClassifier.bindDatabase(db);
      var dao = new MonsterLootDao(db, new Random(405));
      var drops = dao.death(11L, "run-solo-reid", "St60", "NORMAL", "sec1", 805, "Boss60", 10f, 0f, 10f);
      MonsterLootDao.Ground drop = findItemDrop(drops, ITEM_ID);
      var claim = dao.claim(11L, "run-solo-reid", "sec1", drop.serial());
      check(claim.result() == 0 && claim.changes().size() == 1, "solo pity claim failed: " + claim.result());
      long instanceId = claim.changes().get(0).item().id();
      int equipSlot = (int) scalar(db, "SELECT slot_index FROM character_inventory WHERE id=" + instanceId);
      double baseAtk = BASE_WEIGHT * BASE_ATTACK_FACTOR;

      check("monster-loot".equals(scalarText(db,
              "SELECT source FROM equipment_instance_status WHERE instance_id=" + instanceId
                  + " AND kind='STATUS' AND status_key='AttackPower'")),
          "Case B2: solo boss pity base AttackPower must have source='monster-loot'");
      check("p3:SDB-identify".equals(scalarText(db,
              "SELECT source FROM equipment_instance_status WHERE instance_id=" + instanceId
                  + " AND kind='STATUS' AND status_key='Critical'")),
          "Case B2: solo boss pity Critical affix must have source='p3:SDB-identify'");
      check("p3:SDB-identify".equals(scalarText(db,
              "SELECT option_choice FROM character_inventory WHERE id=" + instanceId)),
          "Case B2: solo boss pity character_inventory.option_choice must be 'p3:SDB-identify'");

      var service = new RepairAndOptionService(db, resDir);
      service.reidentifyBag(11L, 0, equipSlot, "Cat_Good_01", 3001L);
      check(scalar(db, "SELECT count(*) FROM equipment_instance_status WHERE instance_id="
              + instanceId + " AND status_key='Critical'") == 0,
          "Case B2: old Critical affix must be cleared after reidentify without stacking");
      check("monster-loot".equals(scalarText(db,
              "SELECT source FROM equipment_instance_status WHERE instance_id=" + instanceId
                  + " AND status_key='AttackPower'")),
          "Case B2: base AttackPower must remain source='monster-loot'");
      check(Math.abs(scalarDouble(db,
              "SELECT value FROM equipment_instance_status WHERE instance_id=" + instanceId
                  + " AND status_key='AttackPower'") - baseAtk) < 1e-6,
          "Case B2: base AttackPower value must remain unchanged");
      check("p3:SDB-identify".equals(scalarText(db,
              "SELECT source FROM equipment_instance_status WHERE instance_id=" + instanceId
                  + " AND status_key='MoveSpeed'")),
          "Case B2: reidentified MoveSpeed must have source='p3:SDB-identify'");
      check(scalar(db, "SELECT count(*) FROM equipment_instance_status WHERE instance_id=" + instanceId) == 2,
          "Case B2: expected exactly 2 status rows after reidentify");
      System.out.println("  [OK] Case B2: solo boss pity source split, option_choice sync, and reidentify verified");
    }
  }

  private static void writeSoloBossReidentifyPoolXml(Path dbDir) throws Exception {
    StringBuilder xml = new StringBuilder("<root><list>");
    for (String grade : List.of("LEGENDARY", "MYTH", "RARE", "HIGH")) {
      xml.append("<item><EquipPart value=\"").append(PART).append("\"/><Grade value=\"")
          .append(grade).append("\"/><EquipCategory value=\"\"/><Id value=\"\"/>")
          .append("<OptionDetails type=\"array\"><item><LevelRange value=\"(50, 70)\"/>")
          .append("<StatusCountRange value=\"(1, 1)\"/><EventOptionCountRange value=\"(0, 0)\"/>")
          .append("<MasteryStatusCountRange value=\"(0, 0)\"/><Statuses type=\"array\">")
          .append("<item><Id value=\"Critical\"/><IncreaseType value=\"ADD\"/>")
          .append("<ValueRange value=\"(10, 10)\"/><Probability value=\"1.0\"/></item>")
          .append("</Statuses></item></OptionDetails>")
          .append("<GoodOptionDetails type=\"array\"><item><LevelRange value=\"(50, 70)\"/>")
          .append("<StatusCountRange value=\"(1, 1)\"/><EventOptionCountRange value=\"(0, 0)\"/>")
          .append("<MasteryStatusCountRange value=\"(0, 0)\"/><Statuses type=\"array\">")
          .append("<item><Id value=\"MoveSpeed\"/><IncreaseType value=\"ADD\"/>")
          .append("<ValueRange value=\"(4, 4)\"/><Probability value=\"1.0\"/></item>")
          .append("</Statuses></item></GoodOptionDetails></item>");
    }
    xml.append("</list></root>");
    Files.writeString(dbDir.resolve("IdentifyOptionLegend.xml"), xml.toString());
  }

  private static void seedSoloBossReidentifySchema(Database db) throws Exception {
    seedE2eReidentifySchema(db);
    exec(db,
        "UPDATE game_character SET level=60 WHERE id=11",
        "ALTER TABLE game_character ADD COLUMN class_id INTEGER DEFAULT 1",
        "UPDATE game_character SET class_id=1 WHERE id=11",
        "CREATE TABLE class_equip_category(class_type INTEGER,category TEXT)",
        "INSERT INTO class_equip_category VALUES(1,'SWORD')",
        "CREATE TABLE solo_loot_pity(character_id INTEGER PRIMARY KEY,misses INTEGER NOT NULL)",
        "INSERT INTO solo_loot_pity VALUES(11, 100)",
        "ALTER TABLE ItemInfo ADD COLUMN EquipInfo_LimitLevel TEXT DEFAULT '(1, 100)'",
        "ALTER TABLE ItemInfo ADD COLUMN StatusCondition_key TEXT DEFAULT ''",
        "UPDATE ItemInfo SET Grade='LEGENDARY',EquipInfo_EquipCategory='SWORD',EquipInfo_LimitLevel='(1, 100)',StatusCondition_key='' WHERE Id='" + ITEM_ID + "'",
        "INSERT INTO ItemInfo(row_id,Id,src_file,EquipInfo_EquipPart,ItemLevel,EquipInfo_Identified,"
            + "EquipInfo_EquipCategory,EquipInfo_LimitLevel,StatusCondition_key,MaxStackCount,"
            + "MaxPossessionLimit,Grade,InventoryTab,EquipInfo_MaxDurability) VALUES"
            + "(5,'" + EnhanceService.MATERIAL + "','Item/Consume.xml','',1,'true','','','',999,0,'HIGH','CONSUME_TAB',0),"
            + "(6,'ep_1_manapotion_1','Item/Consume.xml','',1,'true','','','',999,0,'LOW','CONSUME_TAB',0)",
        "INSERT INTO ItemGrade VALUES('LEGENDARY','Item/ItemGrade.xml',5),"
            + "('MYTH','Item/ItemGrade.xml',5),('RARE','Item/ItemGrade.xml',5),('HIGH','Item/ItemGrade.xml',5)",
        "UPDATE item_detail SET grade='LEGENDARY' WHERE equip_id=1",
        "UPDATE monster_loot_npc SET definition_xml='<item><Rank value=\"BOSS\"/><ClassType value=\"WARRIOR\"/><Level value=\"60\"/>"
            + "<DropItemWhenDie value=\"true\"/><ItemDropInfo><DropByType value=\"NONE\"/></ItemDropInfo></item>' WHERE npc_id='Boss60'",
        "UPDATE monster_loot_npc_definition SET definition_xml='<item><Rank value=\"BOSS\"/><ClassType value=\"WARRIOR\"/><Level value=\"60\"/>"
            + "<DropItemWhenDie value=\"true\"/><ItemDropInfo><DropByType value=\"NONE\"/></ItemDropInfo></item>' WHERE npc_id='Boss60'");
  }

  private static void verifySoloBossPityIdentifiedWithoutPoolKeepsBaseOnly(Path dir) throws Exception {
    Files.createDirectories(dir);
    Path dbPath = dir.resolve("solo_identified_nopool.db");
    try (var db = new Database(dbPath.toString(), soloEnabled())) {
      seedSoloBossSchema(db, true, "true");
      NpcClassifier.bindDatabase(db);
      var dao = new MonsterLootDao(db, new Random(403));
      var drops = dao.death(11L, "run-solo-nopool", "St60", "NORMAL", "sec1", 803, "Boss60", 10f, 0f, 10f);
      MonsterLootDao.Ground drop = findItemDrop(drops, ITEM_ID);
      Map<String, Double> stats = drop.item().status();
      double expectedAtk = BASE_WEIGHT * BASE_ATTACK_FACTOR;
      check(stats.size() == 1 && stats.containsKey("AttackPower"),
          "solo boss pity without SDB pool must keep base AttackPower only, got " + stats);
      check(Math.abs(stats.get("AttackPower") - expectedAtk) < 1e-6,
          "expected base AttackPower=" + expectedAtk + ", got " + stats);
      System.out.println("  [OK] Case C: solo boss pity identified drop without SDB pool keeps base AttackPower only");
    }
  }

  private static void verifySoloBossPityMissingIdentifiedColumnDefaultsSafe(Path dir) throws Exception {
    Files.createDirectories(dir);
    writeSoloCriticalSdbIdentifyOptions(dir);
    Path dbPath = dir.resolve("solo_missing_col.db");
    try (var db = new Database(dbPath.toString(), soloEnabled())) {
      seedSoloBossSchema(db, false, null);
      NpcClassifier.bindDatabase(db);
      var dao = new MonsterLootDao(db, new Random(404));
      var drops = dao.death(11L, "run-solo-nocol", "St60", "NORMAL", "sec1", 804, "Boss60", 10f, 0f, 10f);
      MonsterLootDao.Ground drop = findItemDrop(drops, ITEM_ID);
      check(drop.item().status().isEmpty(),
          "solo boss pity with missing EquipInfo_Identified column must default to zero-prewrite, got "
              + drop.item().status());
      check(scalar(db, "SELECT count(*) FROM monster_ground_status") == 0,
          "monster_ground_status must be empty when EquipInfo_Identified column is missing");
      System.out.println("  [OK] Case D: solo boss pity missing EquipInfo_Identified defaults to safe zero-prewrite");
    }
  }

  private static SoloBalance soloEnabled() {
    return new SoloBalance(true, 12, 8, 12, 2, 12, 300);
  }

  private static MonsterLootDao.Ground findItemDrop(List<MonsterLootDao.Ground> drops, String itemId) {
    for (var drop : drops) {
      if (itemId.equals(drop.item().id())) {
        return drop;
      }
    }
    throw new AssertionError("expected drop for item " + itemId + ", got " + drops);
  }

  private static void writeSoloCriticalSdbIdentifyOptions(Path dir) throws Exception {
    Path sdbDir = Files.createDirectories(dir.resolve("Resource/Common/Database"));
    Files.writeString(sdbDir.resolve("IdentifyOptionList.xml"),
        "<root><list><item value=\"/Database/IdentifyOptionSoloBoss.xml\"/></list></root>");
    StringBuilder xml = new StringBuilder("<root><list>");
    for (String grade : List.of("LEGENDARY", "MYTH", "RARE", "HIGH")) {
      xml.append("<item><EquipPart value=\"").append(PART).append("\"/><Grade value=\"")
          .append(grade).append("\"/><EquipCategory value=\"\"/><Id value=\"\"/>")
          .append("<OptionDetails type=\"array\"><item><LevelRange value=\"(50, 70)\"/>")
          .append("<StatusCountRange value=\"(1, 1)\"/><EventOptionCountRange value=\"(0, 0)\"/>")
          .append("<MasteryStatusCountRange value=\"(0, 0)\"/><Statuses type=\"array\">")
          .append("<item><Id value=\"Critical\"/><IncreaseType value=\"ADD\"/>")
          .append("<ValueRange value=\"(5, 25)\"/><Probability value=\"1.0\"/></item>")
          .append("</Statuses></item></OptionDetails></item>");
    }
    xml.append("</list></root>");
    Files.writeString(sdbDir.resolve("IdentifyOptionSoloBoss.xml"), xml.toString());
  }

  private static void seedSoloBossSchema(
      Database db, boolean withIdentifiedColumn, String identifiedValue) throws Exception {
    String npcXml = "<item><Rank value=\"BOSS\"/><ClassType value=\"WARRIOR\"/><Level value=\"60\"/>"
        + "<DropItemWhenDie value=\"true\"/><ItemDropInfo><DropByType value=\"NONE\"/>"
        + "</ItemDropInfo></item>";
    String itemTable = withIdentifiedColumn
        ? "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT,"
            + "EquipInfo_EquipPart TEXT,ItemLevel INTEGER,EquipInfo_Identified TEXT,"
            + "EquipInfo_EquipCategory TEXT,EquipInfo_LimitLevel TEXT,StatusCondition_key TEXT,"
            + "MaxStackCount INTEGER,MaxPossessionLimit INTEGER,Grade TEXT,"
            + "InventoryTab TEXT,EquipInfo_MaxDurability INTEGER)"
        : "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT,"
            + "EquipInfo_EquipPart TEXT,ItemLevel INTEGER,"
            + "EquipInfo_EquipCategory TEXT,EquipInfo_LimitLevel TEXT,StatusCondition_key TEXT,"
            + "MaxStackCount INTEGER,MaxPossessionLimit INTEGER,Grade TEXT,"
            + "InventoryTab TEXT,EquipInfo_MaxDurability INTEGER)";
    String gearInsert = withIdentifiedColumn
        ? "INSERT INTO ItemInfo VALUES(1,'" + ITEM_ID + "','Item/Equipment_Random.xml','"
            + PART + "'," + ITEM_LEVEL + ",'" + identifiedValue
            + "','SWORD','(1, 100)','',1,0,'LEGENDARY','BAG',100)"
        : "INSERT INTO ItemInfo VALUES(1,'" + ITEM_ID + "','Item/Equipment_Random.xml','"
            + PART + "'," + ITEM_LEVEL
            + ",'SWORD','(1, 100)','',1,0,'LEGENDARY','BAG',100)";
    String stoneInsert = withIdentifiedColumn
        ? "INSERT INTO ItemInfo VALUES(2,'" + EnhanceService.MATERIAL
            + "','Item/Consume.xml','',1,'true','','','',999,0,'HIGH','BAG',0)"
        : "INSERT INTO ItemInfo VALUES(2,'" + EnhanceService.MATERIAL
            + "','Item/Consume.xml','',1,'','','',999,0,'HIGH','BAG',0)";
    String potionInsert = withIdentifiedColumn
        ? "INSERT INTO ItemInfo VALUES(3,'ep_1_manapotion_1','Item/Consume.xml','',1,'true','','','',999,0,'LOW','BAG',0)"
        : "INSERT INTO ItemInfo VALUES(3,'ep_1_manapotion_1','Item/Consume.xml','',1,'','','',999,0,'LOW','BAG',0)";

    exec(db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,gold INTEGER,level INTEGER,class_id INTEGER)",
        "INSERT INTO game_character VALUES(11, 1000, 60, 1)",
        "CREATE TABLE class_equip_category(class_type INTEGER,category TEXT)",
        "INSERT INTO class_equip_category VALUES(1,'SWORD')",
        "CREATE TABLE solo_loot_pity(character_id INTEGER PRIMARY KEY,misses INTEGER NOT NULL)",
        "INSERT INTO solo_loot_pity VALUES(11, 100)",
        itemTable,
        gearInsert,
        stoneInsert,
        potionInsert,
        "CREATE TABLE ItemGrade(Id TEXT,src_file TEXT,BonusItemLevel INTEGER)",
        "INSERT INTO ItemGrade VALUES('LEGENDARY','Item/ItemGrade.xml',5),"
            + "('MYTH','Item/ItemGrade.xml',5),('RARE','Item/ItemGrade.xml',5),('HIGH','Item/ItemGrade.xml',5)",
        "CREATE TABLE stage_settlement_template_status(item_id TEXT,status_key TEXT,weight REAL)",
        "INSERT INTO stage_settlement_template_status VALUES('" + ITEM_ID + "','AttackPower'," + BASE_WEIGHT + ")",
        "CREATE TABLE equipment_level_status(level INTEGER,status_key TEXT,factor REAL,source TEXT,"
            + "PRIMARY KEY(level,status_key))",
        "INSERT INTO equipment_level_status VALUES(" + (ITEM_LEVEL + 5) + ",'AttackPower',"
            + BASE_ATTACK_FACTOR + ",'test'),"
            + "(" + ITEM_LEVEL + ",'AttackPower'," + AFFIX_ATTACK_FACTOR + ",'test'),"
            + "(" + ITEM_LEVEL + ",'Critical'," + AFFIX_CRIT_FACTOR + ",'test')",
        "CREATE TABLE item_status_by_level(level INTEGER PRIMARY KEY,attack_power REAL)",
        "INSERT INTO item_status_by_level VALUES(" + (ITEM_LEVEL + 5) + "," + BASE_ATTACK_FACTOR + "),"
            + "(" + ITEM_LEVEL + "," + AFFIX_ATTACK_FACTOR + ")",
        "CREATE TABLE inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)",
        "INSERT INTO inventory_tab_map VALUES('BAG',1,'ACCOUNT')",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER,"
            + "slot_key INTEGER,slot_index INTEGER,item_serial INTEGER,item_serial_hi INTEGER,"
            + "item_id TEXT,item_row_id INTEGER,grade TEXT,durability INTEGER,stack_count INTEGER,"
            + "equipped INTEGER,tab INTEGER,option_choice TEXT,enhance_level INTEGER DEFAULT 0)",
        "CREATE TABLE equipment_instance_status(instance_id INTEGER,kind TEXT,status_key TEXT,"
            + "value REAL,source TEXT,PRIMARY KEY(instance_id,kind,status_key))",
        "CREATE TABLE character_quest(character_id INTEGER,quest_id TEXT,state TEXT)",
        "CREATE TABLE quest_rule_definition(quest_id TEXT,category TEXT,level INTEGER,definition_xml TEXT)",
        "CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Level INTEGER,"
            + "ItemDropRule_Id TEXT,ItemDropRule_EquipableItemLevelRange TEXT)",
        "INSERT INTO StageInfo VALUES(1,'St60',60,'R60','(60,60)')",
        "CREATE TABLE Npc(row_id INTEGER PRIMARY KEY,Id TEXT,RaceId TEXT,Ignorable TEXT,"
            + "AiScript TEXT,HpGaugeLine TEXT)",
        "INSERT INTO Npc VALUES(1,'Boss60','Demon','false','AI_Boss','5')",
        "CREATE TABLE monster_loot_rank(rank TEXT PRIMARY KEY,wire_rank INTEGER)",
        "INSERT INTO monster_loot_rank VALUES('BOSS',4)",
        "CREATE TABLE monster_loot_gold(key TEXT PRIMARY KEY,value REAL)",
        "INSERT INTO monster_loot_gold VALUES('Basis',10),('Increment',5),('WARRIOR',1),('BossRate',2)",
        "CREATE TABLE monster_loot_npc_definition(npc_id TEXT PRIMARY KEY,definition_xml TEXT)",
        "CREATE TABLE monster_loot_npc(npc_id TEXT PRIMARY KEY,definition_xml TEXT)",
        "INSERT INTO monster_loot_npc_definition VALUES('Boss60','" + npcXml + "')",
        "INSERT INTO monster_loot_npc VALUES('Boss60','" + npcXml + "')",
        "CREATE TABLE monster_loot_death(character_id INTEGER NOT NULL,run_id TEXT NOT NULL,"
            + "sector_id TEXT NOT NULL,npc_serial INTEGER NOT NULL,npc_id TEXT NOT NULL,"
            + "PRIMARY KEY(character_id,run_id,sector_id,npc_serial))",
        "CREATE TABLE monster_ground_loot(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL,run_id TEXT NOT NULL,sector_id TEXT NOT NULL,"
            + "npc_serial INTEGER NOT NULL,ordinal INTEGER NOT NULL,run_serial INTEGER,"
            + "item_id TEXT NOT NULL,quantity INTEGER NOT NULL,gold INTEGER NOT NULL,"
            + "grade TEXT NOT NULL,status_xml TEXT NOT NULL,x REAL NOT NULL,y REAL NOT NULL,"
            + "z REAL NOT NULL,npc_rank INTEGER NOT NULL,enhance_level INTEGER NOT NULL DEFAULT 0,"
            + "state TEXT NOT NULL DEFAULT 'GROUND',inventory_id INTEGER,"
            + "UNIQUE(character_id,run_id,sector_id,npc_serial,ordinal),"
            + "UNIQUE(character_id,run_id,run_serial))",
        "CREATE TABLE monster_ground_status(loot_id INTEGER NOT NULL REFERENCES"
            + " monster_ground_loot(id) ON DELETE CASCADE,status_key TEXT NOT NULL,"
            + "value REAL NOT NULL,source TEXT NOT NULL DEFAULT 'monster-loot',"
            + "PRIMARY KEY(loot_id,status_key))");
  }

  private static void validateAffixBounds(Map<String, Double> stats, double baseAtk) {
    Set<String> allowed = Set.of("AttackPower", "Critical", "AttackSpeed");
    int affixCount = 0;
    for (var entry : stats.entrySet()) {
      String key = entry.getKey();
      double value = entry.getValue();
      check(allowed.contains(key), "unexpected fabricated affix key: " + key);
      if ("AttackPower".equals(key)) {
        boolean baseOnly = Math.abs(value - baseAtk) < 1e-6;
        boolean withAffix = value >= baseAtk + 10.0 * AFFIX_ATTACK_FACTOR - 1e-6
            && value <= baseAtk + 50.0 * AFFIX_ATTACK_FACTOR + 1e-6;
        check(baseOnly || withAffix, "AttackPower out of SDB range: " + value);
        if (!baseOnly) {
          affixCount++;
        }
      } else if ("Critical".equals(key)) {
        check(value >= 5.0 * AFFIX_CRIT_FACTOR - 1e-6 && value <= 25.0 * AFFIX_CRIT_FACTOR + 1e-6,
            "Critical out of SDB range: " + value);
        affixCount++;
      } else if ("AttackSpeed".equals(key)) {
        check(value >= 1.0 * AFFIX_SPEED_FACTOR - 1e-6 && value <= 6.0 * AFFIX_SPEED_FACTOR + 1e-6,
            "AttackSpeed out of SDB range: " + value);
        affixCount++;
      }
    }
    check(affixCount >= 1 && affixCount <= 2,
        "expected 1..2 SDB affixes per StatusCountRange=(1,2), got " + affixCount + " in " + stats);
  }

  private static void writeMinimalSdbIdentifyOptions(Path dir) throws Exception {
    Path sdbDir = Files.createDirectories(dir.resolve("Resource/Common/Database"));
    Files.writeString(sdbDir.resolve("IdentifyOptionList.xml"),
        "<root><list><item value=\"/Database/IdentifyOptionLegend.xml\"/></list></root>");
    Files.writeString(sdbDir.resolve("IdentifyOptionLegend.xml"),
        "<root><list>"
            + "<item><EquipPart value=\"MAIN_WEAPON\"/><Grade value=\"LEGEND\"/>"
            + "<EquipCategory value=\"SPECIAL_ONLY\"/><Id value=\"\"/>"
            + "<OptionDetails type=\"array\"><item><LevelRange value=\"(1, 100)\"/>"
            + "<StatusCountRange value=\"(1, 1)\"/><EventOptionCountRange value=\"(0, 0)\"/>"
            + "<MasteryStatusCountRange value=\"(0, 0)\"/><Statuses type=\"array\">"
            + "<item><Id value=\"FakeCategoryStat\"/><IncreaseType value=\"ADD\"/>"
            + "<ValueRange value=\"(999, 999)\"/><Probability value=\"1.0\"/></item>"
            + "</Statuses></item></OptionDetails></item>"
            + "<item><EquipPart value=\"MAIN_WEAPON\"/><Grade value=\"LEGEND\"/>"
            + "<EquipCategory value=\"\"/><Id value=\"\"/>"
            + "<OptionDetails type=\"array\"><item><LevelRange value=\"(50, 70)\"/>"
            + "<StatusCountRange value=\"(1, 2)\"/><EventOptionCountRange value=\"(0, 0)\"/>"
            + "<MasteryStatusCountRange value=\"(0, 0)\"/><Statuses type=\"array\">"
            + "<item><Id value=\"AttackPower\"/><IncreaseType value=\"ADD\"/>"
            + "<ValueRange value=\"(10, 50)\"/><Probability value=\"1.0\"/></item>"
            + "<item><Id value=\"Critical\"/><IncreaseType value=\"ADD\"/>"
            + "<ValueRange value=\"(5, 25)\"/><Probability value=\"1.0\"/></item>"
            + "<item><Id value=\"AttackSpeed\"/><IncreaseType value=\"ADD\"/>"
            + "<ValueRange value=\"(1, 6)\"/><Probability value=\"1.0\"/></item>"
            + "</Statuses></item></OptionDetails></item>"
            + "</list></root>");
  }

  private static void simulateIdentifyReplace(
      Database db, long instanceId, String statusKey, double value) throws Exception {
    try (Connection conn = db.open()) {
      try (var del = conn.prepareStatement(
          "DELETE FROM equipment_instance_status WHERE instance_id=? AND kind='STATUS' AND source='p3:SDB-identify'")) {
        del.setLong(1, instanceId);
        del.executeUpdate();
      }
      try (var ins = conn.prepareStatement(
          "INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source)"
              + " VALUES(?,'STATUS',?,?,'p3:SDB-identify')")) {
        ins.setLong(1, instanceId);
        ins.setString(2, statusKey);
        ins.setDouble(3, value);
        check(ins.executeUpdate() == 1, "identify insert failed");
      }
    }
  }

  private static void seedBaseSchema(
      Database db, boolean withIdentifiedColumn, String identifiedValue, boolean seedAttackInEquipLevel)
      throws Exception {
    seedBaseSchema(db, withIdentifiedColumn, identifiedValue, seedAttackInEquipLevel, null, null);
  }

  private static void seedBaseSchema(
      Database db,
      boolean withIdentifiedColumn,
      String identifiedValue,
      boolean seedAttackInEquipLevel,
      String equipCategory,
      String specificTableId)
      throws Exception {
    String npcXml = "<item><Rank value=\"BOSS\"/><ClassType value=\"WARRIOR\"/><Level value=\"60\"/>"
        + "<DropItemWhenDie value=\"true\"/><ItemDropInfo><DropByType value=\"BY_DROP_RULE\"/>"
        + "</ItemDropInfo></item>";
    String ruleXml = "<item><SurelyDropInfo><Gold><DropCount value=\"(0,0)\"/></Gold>"
        + "<Equipable><DropCount value=\"(1,1)\"/>"
        + "<EquipPartProbabilities><item><EquipPart value=\"" + PART + "\"/><Probability value=\"100\"/></item></EquipPartProbabilities>"
        + "<GradeProbability><item><ItemGrade value=\"" + GRADE + "\"/><Probability value=\"100\"/></item></GradeProbability>"
        + "<CreateTypeProbabilities><RandomType value=\"100\"/><UniqueType value=\"0\"/></CreateTypeProbabilities>"
        + "<LevelRange value=\"(60,60)\"/></Equipable>"
        + "<Specific><DropCount value=\"(0,0)\"/><DropInfos/></Specific></SurelyDropInfo>"
        + "<RandomDropInfo><DropCount value=\"0\"/><DropNothingProbability value=\"100\"/></RandomDropInfo></item>";
    String extraCols = "";
    String extraVals = "";
    if (equipCategory != null || specificTableId != null) {
      String catVal = equipCategory == null ? "" : equipCategory;
      String specVal = specificTableId == null ? "" : specificTableId;
      extraCols = ",EquipInfo_EquipCategory TEXT,EquipInfo_SpecificIdentifyTableId TEXT";
      extraVals = ",'" + catVal + "','" + specVal + "'";
    }
    String itemTable = withIdentifiedColumn
        ? "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT,"
            + "EquipInfo_EquipPart TEXT,ItemLevel INTEGER,EquipInfo_Identified TEXT,"
            + "MaxStackCount INTEGER,MaxPossessionLimit INTEGER,Grade TEXT,"
            + "InventoryTab TEXT,EquipInfo_MaxDurability INTEGER" + extraCols + ")"
        : "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT,"
            + "EquipInfo_EquipPart TEXT,ItemLevel INTEGER,"
            + "MaxStackCount INTEGER,MaxPossessionLimit INTEGER,Grade TEXT,"
            + "InventoryTab TEXT,EquipInfo_MaxDurability INTEGER" + extraCols + ")";
    String itemInsert = withIdentifiedColumn
        ? "INSERT INTO ItemInfo VALUES(1,'" + ITEM_ID + "','Item/Equipment_Random.xml','"
            + PART + "'," + ITEM_LEVEL + ",'" + identifiedValue + "',1,0,'" + GRADE + "','BAG',100"
            + extraVals + ")"
        : "INSERT INTO ItemInfo VALUES(1,'" + ITEM_ID + "','Item/Equipment_Random.xml','"
            + PART + "'," + ITEM_LEVEL + ",1,0,'" + GRADE + "','BAG',100" + extraVals + ")";

    exec(db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,gold INTEGER)",
        "INSERT INTO game_character VALUES(11, 1000)",
        itemTable,
        itemInsert,
        "CREATE TABLE ItemGrade(Id TEXT,src_file TEXT,BonusItemLevel INTEGER)",
        "INSERT INTO ItemGrade VALUES('" + GRADE + "','Item/ItemGrade.xml',5)",
        "CREATE TABLE stage_settlement_template_status(item_id TEXT,status_key TEXT,weight REAL)",
        "INSERT INTO stage_settlement_template_status VALUES('" + ITEM_ID + "','AttackPower'," + BASE_WEIGHT + ")",
        "CREATE TABLE equipment_level_status(level INTEGER,status_key TEXT,factor REAL,source TEXT,"
            + "PRIMARY KEY(level,status_key))",
        "INSERT INTO equipment_level_status VALUES(" + ITEM_LEVEL + ",'Critical'," + AFFIX_CRIT_FACTOR + ",'test'),"
            + "(" + ITEM_LEVEL + ",'AttackSpeed'," + AFFIX_SPEED_FACTOR + ",'test')",
        "CREATE TABLE item_status_by_level(level INTEGER PRIMARY KEY,attack_power REAL)",
        "INSERT INTO item_status_by_level VALUES(" + (ITEM_LEVEL + 5) + "," + BASE_ATTACK_FACTOR + "),"
            + "(" + ITEM_LEVEL + "," + AFFIX_ATTACK_FACTOR + ")",
        "CREATE TABLE inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)",
        "INSERT INTO inventory_tab_map VALUES('BAG',1,'ACCOUNT')",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER,"
            + "slot_key INTEGER,slot_index INTEGER,item_serial INTEGER,item_serial_hi INTEGER,"
            + "item_id TEXT,item_row_id INTEGER,grade TEXT,durability INTEGER,stack_count INTEGER,"
            + "equipped INTEGER,tab INTEGER,option_choice TEXT,enhance_level INTEGER DEFAULT 0)",
        "CREATE TABLE equipment_instance_status(instance_id INTEGER,kind TEXT,status_key TEXT,"
            + "value REAL,source TEXT,PRIMARY KEY(instance_id,kind,status_key))",
        "CREATE TABLE character_quest(character_id INTEGER,quest_id TEXT,state TEXT)",
        "CREATE TABLE quest_rule_definition(quest_id TEXT,category TEXT,level INTEGER,definition_xml TEXT)",
        "CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Level INTEGER,"
            + "ItemDropRule_Id TEXT,ItemDropRule_EquipableItemLevelRange TEXT)",
        "INSERT INTO StageInfo VALUES(1,'St60',60,'R60','(60,60)')",
        "CREATE TABLE Npc(row_id INTEGER PRIMARY KEY,Id TEXT,RaceId TEXT,Ignorable TEXT,"
            + "AiScript TEXT,HpGaugeLine TEXT)",
        "INSERT INTO Npc VALUES(1,'Boss60','Demon','false','AI_Boss','5')",
        "CREATE TABLE monster_loot_rank(rank TEXT PRIMARY KEY,wire_rank INTEGER)",
        "INSERT INTO monster_loot_rank VALUES('BOSS',4)",
        "CREATE TABLE monster_loot_gold(key TEXT PRIMARY KEY,value REAL)",
        "INSERT INTO monster_loot_gold VALUES('Basis',10),('Increment',5),('WARRIOR',1),('BossRate',2)",
        "CREATE TABLE monster_loot_rule(rule_id TEXT,difficulty TEXT,rank TEXT,definition_xml TEXT)",
        "INSERT INTO monster_loot_rule VALUES('R60','NORMAL','BOSS','" + ruleXml + "')",
        "CREATE TABLE monster_loot_npc_definition(npc_id TEXT PRIMARY KEY,definition_xml TEXT)",
        "CREATE TABLE monster_loot_npc(npc_id TEXT PRIMARY KEY,definition_xml TEXT)",
        "INSERT INTO monster_loot_npc_definition VALUES('Boss60','" + npcXml + "')",
        "INSERT INTO monster_loot_npc VALUES('Boss60','" + npcXml + "')",
        "CREATE TABLE monster_loot_death(character_id INTEGER NOT NULL,run_id TEXT NOT NULL,"
            + "sector_id TEXT NOT NULL,npc_serial INTEGER NOT NULL,npc_id TEXT NOT NULL,"
            + "PRIMARY KEY(character_id,run_id,sector_id,npc_serial))",
        "CREATE TABLE monster_ground_loot(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL,run_id TEXT NOT NULL,sector_id TEXT NOT NULL,"
            + "npc_serial INTEGER NOT NULL,ordinal INTEGER NOT NULL,run_serial INTEGER,"
            + "item_id TEXT NOT NULL,quantity INTEGER NOT NULL,gold INTEGER NOT NULL,"
            + "grade TEXT NOT NULL,status_xml TEXT NOT NULL,x REAL NOT NULL,y REAL NOT NULL,"
            + "z REAL NOT NULL,npc_rank INTEGER NOT NULL,enhance_level INTEGER NOT NULL DEFAULT 0,"
            + "state TEXT NOT NULL DEFAULT 'GROUND',inventory_id INTEGER,"
            + "UNIQUE(character_id,run_id,sector_id,npc_serial,ordinal),"
            + "UNIQUE(character_id,run_id,run_serial))",
        "CREATE TABLE monster_ground_status(loot_id INTEGER NOT NULL REFERENCES"
            + " monster_ground_loot(id) ON DELETE CASCADE,status_key TEXT NOT NULL,"
            + "value REAL NOT NULL,source TEXT NOT NULL DEFAULT 'monster-loot',"
            + "PRIMARY KEY(loot_id,status_key))");
    if (seedAttackInEquipLevel) {
      exec(db,
          "INSERT INTO equipment_level_status VALUES(" + (ITEM_LEVEL + 5) + ",'AttackPower',"
              + BASE_ATTACK_FACTOR + ",'test'),"
              + "(" + ITEM_LEVEL + ",'AttackPower'," + AFFIX_ATTACK_FACTOR + ",'test')");
    }
  }

  private static void exec(Database db, String... statements) throws Exception {
    try (var conn = db.open(); var stmt = conn.createStatement()) {
      for (String sql : statements) {
        stmt.execute(sql);
      }
    }
  }

  private static void verifyEndToEndReidentifyAndAudit(Path dir) throws Exception {
    Path resDir = Files.createDirectories(dir.resolve("Resource"));
    writeReidentifySupportResources(resDir);
    writeIdentifyPoolXml(
        resDir.resolve("Common/Database"),
        "(1, 1)",
        "<item><Id value=\"Critical\"/><IncreaseType value=\"ADD\"/>"
            + "<ValueRange value=\"(10, 10)\"/><Probability value=\"1.0\"/></item>",
        "<item><Id value=\"AttackPower\"/><IncreaseType value=\"ADD\"/>"
            + "<ValueRange value=\"(15, 15)\"/><Probability value=\"1.0\"/></item>");

    Path dbPath = dir.resolve("e2e_reidentify.db");
    try (var db = new Database(dbPath.toString())) {
      seedE2eReidentifySchema(db);
      NpcClassifier.bindDatabase(db);
      var lootDao = new MonsterLootDao(db, new Random(404));
      var drops = lootDao.death(11L, "run-e2e", "St60", "NORMAL", "sec1", 801, "Boss60", 10f, 0f, 10f);
      check(drops.size() == 1, "expected 1 identified drop");
      var drop = drops.get(0);
      var claim = lootDao.claim(11L, "run-e2e", "sec1", drop.serial());
      check(claim.result() == 0 && claim.changes().size() == 1, "claim failed: " + claim.result());
      long instanceId = claim.changes().get(0).item().id();
      int equipSlot = (int) scalar(db, "SELECT slot_index FROM character_inventory WHERE id=" + instanceId);

      // Case A: source split on claim + zero BASE rows + option_choice synced
      double baseAtk = BASE_WEIGHT * BASE_ATTACK_FACTOR;
      check(scalar(db, "SELECT count(*) FROM equipment_instance_status WHERE instance_id="
              + instanceId + " AND kind='BASE'") == 0,
          "Case A: must have 0 kind='BASE' rows");
      check("monster-loot".equals(scalarText(db,
              "SELECT source FROM equipment_instance_status WHERE instance_id=" + instanceId
                  + " AND kind='STATUS' AND status_key='AttackPower'")),
          "Case A: non-overlapping base AttackPower must have source='monster-loot'");
      check("p3:SDB-identify".equals(scalarText(db,
              "SELECT source FROM equipment_instance_status WHERE instance_id=" + instanceId
                  + " AND kind='STATUS' AND status_key='Critical'")),
          "Case A: random affix Critical must have source='p3:SDB-identify'");
      check("p3:SDB-identify".equals(scalarText(db,
              "SELECT option_choice FROM character_inventory WHERE id=" + instanceId)),
          "Case A: character_inventory.option_choice must be 'p3:SDB-identify'");
      System.out.println("  [OK] Case A: source split (monster-loot vs p3:SDB-identify) & option_choice synced");

      // Case B: same-key reidentify (rolls AttackPower) -> zero PK conflict, old Critical removed, base preserved
      var service = new RepairAndOptionService(db, resDir);
      service.reidentifyBag(11L, 0, equipSlot, "Cat_Good_01", 1001L);
      check(scalar(db, "SELECT count(*) FROM equipment_instance_status WHERE instance_id="
              + instanceId + " AND status_key='Critical'") == 0,
          "Case B: old Critical affix must be removed");
      check("p3:SDB-identify".equals(scalarText(db,
              "SELECT source FROM equipment_instance_status WHERE instance_id=" + instanceId
                  + " AND kind='STATUS' AND status_key='AttackPower'")),
          "Case B: merged AttackPower must have source='p3:SDB-identify'");
      double mergedAtk = scalarDouble(db,
          "SELECT value FROM equipment_instance_status WHERE instance_id=" + instanceId
              + " AND status_key='AttackPower'");
      double expectedMergedAtk = baseAtk + 15.0 * AFFIX_ATTACK_FACTOR;
      check(Math.abs(mergedAtk - expectedMergedAtk) < 1e-6,
          "Case B: expected merged AttackPower=" + expectedMergedAtk + ", got " + mergedAtk);
      System.out.println("  [OK] Case B: same-key reidentify succeeded with zero PK conflict and exact merged AttackPower");

      // Case D (part 1): reidentify from merged AttackPower (p3:SDB-identify) to MoveSpeed -> base AttackPower restored!
      writeIdentifyPoolXml(
          resDir.resolve("Common/Database"),
          "(1, 1)",
          "<item><Id value=\"Critical\"/><IncreaseType value=\"ADD\"/>"
              + "<ValueRange value=\"(10, 10)\"/><Probability value=\"1.0\"/></item>",
          "<item><Id value=\"MoveSpeed\"/><IncreaseType value=\"ADD\"/>"
              + "<ValueRange value=\"(4, 4)\"/><Probability value=\"1.0\"/></item>");
      var serviceMove = new RepairAndOptionService(db, resDir);
      serviceMove.reidentifyBag(11L, 0, equipSlot, "Cat_Good_01", 1002L);
      check(scalar(db, "SELECT count(*) FROM equipment_instance_status WHERE instance_id="
              + instanceId + " AND status_key='Critical'") == 0,
          "Case D: Critical must remain absent");
      check("monster-loot".equals(scalarText(db,
              "SELECT source FROM equipment_instance_status WHERE instance_id=" + instanceId
                  + " AND status_key='AttackPower'")),
          "Case D: AttackPower must be restored as source='monster-loot'");
      check(Math.abs(scalarDouble(db,
              "SELECT value FROM equipment_instance_status WHERE instance_id=" + instanceId
                  + " AND status_key='AttackPower'") - baseAtk) < 1e-6,
          "Case D: restored AttackPower must equal exact base template value");
      check("p3:SDB-identify".equals(scalarText(db,
              "SELECT source FROM equipment_instance_status WHERE instance_id=" + instanceId
                  + " AND status_key='MoveSpeed'")),
          "Case D: new MoveSpeed must be persisted as source='p3:SDB-identify'");
      check(scalar(db, "SELECT count(*) FROM equipment_instance_status WHERE instance_id=" + instanceId) == 2,
          "Case D: expected exactly 2 rows (AttackPower + MoveSpeed)");
      System.out.println("  [OK] Case D: non-overlapping reidentify clears old affix and restores base AttackPower");

      // Case E: InventoryStatusSource, EquipmentLoadoutSnapshot, and WornOptionAudit zero duplication
      var equipDao = new EquipmentDao(db, resDir.toString());
      var bagMeta = equipDao.inventoryMetadata(11L, instanceId, 0, ItemHash.of(ITEM_ID));
      check(bagMeta != null && bagMeta.status() != null, "Case E: inventoryMetadata must exist");
      double dbMoveSpeed = scalarDouble(db,
          "SELECT value FROM equipment_instance_status WHERE instance_id=" + instanceId
              + " AND status_key='MoveSpeed'");
      check(bagMeta.status().size() == 2,
          "Case E: bag metadata must have exactly 2 stats, got " + bagMeta.status());
      check(Math.abs(bagMeta.status().get("AttackPower") - baseAtk) < 1e-4,
          "Case E: bag AttackPower mismatch: " + bagMeta.status());
      check(Math.abs(bagMeta.status().get("MoveSpeed") - dbMoveSpeed) < 1e-4,
          "Case E: bag MoveSpeed mismatch: " + bagMeta.status());

      exec(db,
          "UPDATE character_inventory SET equipped=1,slot_index=-1 WHERE id=" + instanceId,
          "INSERT INTO character_equipment(character_id,slot,equip_id,instance_id) VALUES(11,'MAIN_WEAPON',1," + instanceId + ")");
      var snapshot = equipDao.snapshot(11L);
      check(snapshot.items().size() == 1, "Case E: expected 1 worn item in snapshot");
      var worn = snapshot.items().get(0);
      check(worn.status().size() == 2,
          "Case E: worn snapshot must have exactly 2 stats, got " + worn.status());
      check(Math.abs(worn.status().get("AttackPower") - baseAtk) < 1e-4
              && Math.abs(worn.status().get("MoveSpeed") - dbMoveSpeed) < 1e-4,
          "Case E: worn snapshot stats mismatch: " + worn.status());
      var published = new PlayerStatusCalculator.Result(
          Map.of("AttackPower", baseAtk, "MoveSpeed", dbMoveSpeed), "panel-e2e");
      var audit = WornOptionAudit.audit(db, snapshot, published);
      check(!audit.hasAnomalies(),
          "Case E: WornOptionAudit must have 0 anomalies (no SNAPSHOT_MISMATCH), got " + audit.anomalies());
      System.out.println("  [OK] Case E: bag metadata, loadout snapshot, and WornOptionAudit verified zero duplication");
    }
  }

  private static void verifyLockedOptionReidentifyOnIdentifiedDrop(Path dir) throws Exception {
    Path resDir = Files.createDirectories(dir.resolve("Resource"));
    writeReidentifySupportResources(resDir);
    writeIdentifyPoolXml(
        resDir.resolve("Common/Database"),
        "(2, 2)",
        "<item><Id value=\"AttackSpeed\"/><IncreaseType value=\"ADD\"/>"
            + "<ValueRange value=\"(2, 2)\"/><Probability value=\"1.0\"/></item>"
            + "<item><Id value=\"Critical\"/><IncreaseType value=\"ADD\"/>"
            + "<ValueRange value=\"(10, 10)\"/><Probability value=\"1.0\"/></item>",
        "<item><Id value=\"AttackSpeed\"/><IncreaseType value=\"ADD\"/>"
            + "<ValueRange value=\"(5, 5)\"/><Probability value=\"1.0\"/></item>"
            + "<item><Id value=\"MoveSpeed\"/><IncreaseType value=\"ADD\"/>"
            + "<ValueRange value=\"(6, 6)\"/><Probability value=\"1.0\"/></item>");

    Path dbPath = dir.resolve("locked_reidentify.db");
    try (var db = new Database(dbPath.toString())) {
      seedE2eReidentifySchema(db);
      NpcClassifier.bindDatabase(db);
      double baseAtk = BASE_WEIGHT * BASE_ATTACK_FACTOR;
      var lootDao = new MonsterLootDao(db, new Random(505));
      var drops = lootDao.death(11L, "run-e2e-lock", "St60", "NORMAL", "sec1", 802, "Boss60", 10f, 0f, 10f);
      var claim = lootDao.claim(11L, "run-e2e-lock", "sec1", drops.get(0).serial());
      check(claim.result() == 0 && claim.changes().size() == 1, "Case C claim failed");
      long lockInstId = claim.changes().get(0).item().id();
      int lockSlot = (int) scalar(db, "SELECT slot_index FROM character_inventory WHERE id=" + lockInstId);
      double origSpeed = scalarDouble(db,
          "SELECT value FROM equipment_instance_status WHERE instance_id=" + lockInstId
              + " AND status_key='AttackSpeed' AND source='p3:SDB-identify'");
      var serviceLock = new RepairAndOptionService(db, resDir);
      var pending = serviceLock.reidentifyWithModifiers(
          11L, 0, lockSlot, "Cat_Good_01",
          new RepairAndOptionService.ReidentifyModifiers("Protect_Stone_01", "", Map.of(0, "Lock_Stone_01")),
          2001L);
      check(pending.lockedIndices().equals(List.of(0)),
          "Case C: expected lockedIndices=[0], got " + pending.lockedIndices());
      check(Math.abs(pending.candidateOptions().get("AttackSpeed") - origSpeed) < 1e-6,
          "Case C: locked AttackSpeed must keep original value " + origSpeed);
      var confirmed = serviceLock.confirmPendingReidentify(11L, lockInstId, true);
      check(confirmed != null && confirmed.confirmed(), "Case C: confirm must succeed");
      check(Math.abs(scalarDouble(db,
              "SELECT value FROM equipment_instance_status WHERE instance_id=" + lockInstId
                  + " AND status_key='AttackSpeed'") - origSpeed) < 1e-6,
          "Case C: confirmed locked AttackSpeed must remain unchanged");
      check(scalar(db, "SELECT count(*) FROM equipment_instance_status WHERE instance_id="
              + lockInstId + " AND status_key='Critical'") == 0,
          "Case C: unlocked Critical must be replaced");
      check(scalar(db, "SELECT count(*) FROM equipment_instance_status WHERE instance_id="
              + lockInstId + " AND status_key='MoveSpeed' AND source='p3:SDB-identify'") == 1,
          "Case C: unlocked slot must persist MoveSpeed");
      check(Math.abs(scalarDouble(db,
              "SELECT value FROM equipment_instance_status WHERE instance_id=" + lockInstId
                  + " AND status_key='AttackPower' AND source='monster-loot'") - baseAtk) < 1e-6,
          "Case C: base AttackPower must remain intact");
      System.out.println("  [OK] Case C: locked option reidentify & confirm preserved locked affix and base stat");
    }
  }

  private static void verifyLegacyGroundStatusMigrationAddsSourceColumn(Path dir) throws Exception {
    Files.createDirectories(dir);
    Path dbPath = dir.resolve("legacy_ground_status.db");
    try (var db = new Database(dbPath.toString())) {
      exec(db,
          "CREATE TABLE monster_loot_import(source TEXT PRIMARY KEY)",
          "INSERT INTO monster_loot_import VALUES('enabled-cn-v1')",
          "CREATE TABLE monster_loot_rule(rule_id TEXT,difficulty TEXT,rank TEXT,definition_xml TEXT,source TEXT)",
          "CREATE TABLE monster_loot_npc(npc_id TEXT PRIMARY KEY,definition_xml TEXT,source TEXT)",
          "CREATE TABLE monster_loot_npc_definition(npc_id TEXT PRIMARY KEY,definition_xml TEXT,source TEXT)",
          "CREATE TABLE monster_loot_gold(key TEXT PRIMARY KEY,value REAL)",
          "CREATE TABLE monster_loot_rank(rank TEXT PRIMARY KEY,wire_rank INTEGER,drop_count INTEGER)",
          "CREATE TABLE monster_loot_death(character_id INTEGER,run_id TEXT,sector_id TEXT,npc_serial INTEGER,npc_id TEXT)",
          "CREATE TABLE monster_ground_loot(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER,"
              + "run_id TEXT,sector_id TEXT,npc_serial INTEGER,ordinal INTEGER,run_serial INTEGER,"
              + "item_id TEXT,quantity INTEGER,gold INTEGER,grade TEXT,status_xml TEXT,x REAL,y REAL,z REAL,"
              + "npc_rank INTEGER,enhance_level INTEGER DEFAULT 0,state TEXT DEFAULT 'GROUND',inventory_id INTEGER)",
          "CREATE TABLE monster_ground_status(loot_id INTEGER,status_key TEXT,value REAL)",
          "INSERT INTO monster_ground_status VALUES(1,'AttackPower',250.0)");
      MonsterLootMigration.apply(db, dir.toString());
      check("monster-loot".equals(scalarText(db,
              "SELECT source FROM monster_ground_status WHERE loot_id=1 AND status_key='AttackPower'")),
          "legacy monster_ground_status row must default source='monster-loot' after migration");
      System.out.println("  [OK] Case 5: legacy monster_ground_status migration adds source column cleanly");
    }
  }

  private static void writeReidentifySupportResources(Path resDir) throws Exception {
    Path dbDir = Files.createDirectories(resDir.resolve("Common/Database"));
    Path itemDir = Files.createDirectories(dbDir.resolve("Item"));
    Path luaDir = Files.createDirectories(resDir.resolve("Common/Script/Formula"));
    Files.writeString(
        dbDir.resolve("GeneralInfo_CN.xml"),
        "<root><item><RepairFeeRateOfEquipmentPrice value=\"0.1\"/>"
            + "<WeaponDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<ArmorDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<AccessoryDurabilityDecreasePerHit value=\"0.1\"/></item></root>");
    Files.writeString(
        dbDir.resolve("IdentifyOptionList.xml"),
        "<root><list><item value=\"/Database/IdentifyOptionLegend.xml\"/></list></root>");
    Files.writeString(
        itemDir.resolve("IdentifyUnsealCostInfo.xml"),
        "<root><item><IdentifyCost/></item></root>");
    Files.writeString(luaDir.resolve("PriceTable.lua"), "PriceTable = {}\n");
    Files.writeString(luaDir.resolve("GetPrice.lua"), "function GetSellPrice(l,g) return 100 end\n");
    Files.writeString(
        luaDir.resolve("GetDisassembleFee.lua"), "function GetDisassembleFee(l,g) return 10 end\n");
    Files.writeString(
        luaDir.resolve("GetDisassembleOutputId.lua"),
        "function GetDisassembleOutputId(l,g) return 'Mat' end\n");
  }

  private static void writeIdentifyPoolXml(
      Path dbDir, String slotRange, String optionStatusesXml, String goodOptionStatusesXml)
      throws Exception {
    Files.writeString(
        dbDir.resolve("IdentifyOptionLegend.xml"),
        "<root><list><item><EquipPart value=\"MAIN_WEAPON\"/><Grade value=\"LEGEND\"/>"
            + "<EquipCategory value=\"\"/><Id value=\"\"/>"
            + "<OptionDetails type=\"array\"><item><LevelRange value=\"(50, 70)\"/>"
            + "<StatusCountRange value=\"" + slotRange + "\"/><EventOptionCountRange value=\"(0, 0)\"/>"
            + "<MasteryStatusCountRange value=\"(0, 0)\"/><Statuses type=\"array\">"
            + optionStatusesXml
            + "</Statuses></item></OptionDetails>"
            + "<GoodOptionDetails type=\"array\"><item><LevelRange value=\"(50, 70)\"/>"
            + "<StatusCountRange value=\"" + slotRange + "\"/><EventOptionCountRange value=\"(0, 0)\"/>"
            + "<MasteryStatusCountRange value=\"(0, 0)\"/><Statuses type=\"array\">"
            + goodOptionStatusesXml
            + "</Statuses></item></GoodOptionDetails>"
            + "</item></list></root>");
  }

  private static void seedE2eReidentifySchema(Database db) throws Exception {
    String npcXml = "<item><Rank value=\"BOSS\"/><ClassType value=\"WARRIOR\"/><Level value=\"60\"/>"
        + "<DropItemWhenDie value=\"true\"/><ItemDropInfo><DropByType value=\"BY_DROP_RULE\"/>"
        + "</ItemDropInfo></item>";
    String ruleXml = "<item><SurelyDropInfo><Gold><DropCount value=\"(0,0)\"/></Gold>"
        + "<Equipable><DropCount value=\"(1,1)\"/>"
        + "<EquipPartProbabilities><item><EquipPart value=\"" + PART + "\"/><Probability value=\"100\"/></item></EquipPartProbabilities>"
        + "<GradeProbability><item><ItemGrade value=\"" + GRADE + "\"/><Probability value=\"100\"/></item></GradeProbability>"
        + "<CreateTypeProbabilities><RandomType value=\"100\"/><UniqueType value=\"0\"/></CreateTypeProbabilities>"
        + "<LevelRange value=\"(60,60)\"/></Equipable>"
        + "<Specific><DropCount value=\"(0,0)\"/><DropInfos/></Specific></SurelyDropInfo>"
        + "<RandomDropInfo><DropCount value=\"0\"/><DropNothingProbability value=\"100\"/></RandomDropInfo></item>";
    exec(db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,gold INTEGER,level INTEGER DEFAULT 60)",
        "INSERT INTO game_character VALUES(11, 50000, 60)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT,"
            + "EquipInfo_EquipPart TEXT,ItemLevel INTEGER,EquipInfo_Identified TEXT,"
            + "EquipInfo_Status_key TEXT,EquipInfo_Status_value TEXT,"
            + "EquipInfo_SpecificIdentifyTableId TEXT,EquipInfo_EquipCategory TEXT,"
            + "EquipInfo_BaseStatusId TEXT,UsableInfo_UseEffect TEXT,"
            + "UsableInfo_Params_key TEXT,UsableInfo_Params_value TEXT,"
            + "UsableInfo_TargetLimitGrade TEXT,UsableInfo_TargetLimitItemLevel TEXT,"
            + "UsableInfo_LimitLevel TEXT,MaxStackCount INTEGER,MaxPossessionLimit INTEGER,"
            + "Grade TEXT,InventoryTab TEXT,EquipInfo_MaxDurability INTEGER)",
        "INSERT INTO ItemInfo VALUES"
            + "(1,'" + ITEM_ID + "','Item/Equipment_Random.xml','" + PART + "'," + ITEM_LEVEL
            + ",'true',NULL,NULL,'','','','','','','','','',1,0,'" + GRADE + "','EQUIPMENT_TAB',100),"
            + "(2,'Cat_Good_01','','',1,'',NULL,NULL,'','','','REIDENTIFY_ALL_GOOD','TargetItemType','ALL','(0,0)','(0,0)','(0,0)',99,0,'RARE','CONSUME_TAB',0),"
            + "(3,'Lock_Stone_01','','',1,'',NULL,NULL,'','','','REIDENTIFY_LOCK','','','(0,0)','(0,0)','(0,0)',99,0,'RARE','CONSUME_TAB',0),"
            + "(4,'Protect_Stone_01','','',1,'',NULL,NULL,'','','','REIDENTIFY_PROTECT','','','(0,0)','(0,0)','(0,0)',99,0,'RARE','CONSUME_TAB',0)",
        "CREATE TABLE item_detail(equip_id INTEGER PRIMARY KEY,item_def_id TEXT,item_level INTEGER,"
            + "grade TEXT,attack_power REAL,src_file TEXT)",
        "INSERT INTO item_detail VALUES(1,'" + ITEM_ID + "'," + ITEM_LEVEL + ",'" + GRADE
            + "',NULL,'Item/Equipment_Random.xml')",
        "CREATE TABLE weapon_display_config(equip_id INTEGER PRIMARY KEY,panel_attack_power REAL)",
        "CREATE TABLE ItemGrade(Id TEXT,src_file TEXT,BonusItemLevel INTEGER)",
        "INSERT INTO ItemGrade VALUES('" + GRADE + "','Item/ItemGrade.xml',5)",
        "CREATE TABLE stage_settlement_template_status(item_id TEXT,status_key TEXT,weight REAL)",
        "INSERT INTO stage_settlement_template_status VALUES('" + ITEM_ID + "','AttackPower'," + BASE_WEIGHT + ")",
        "CREATE TABLE equipment_level_status(level INTEGER,status_key TEXT,factor REAL,source TEXT,"
            + "PRIMARY KEY(level,status_key))",
        "INSERT INTO equipment_level_status VALUES"
            + "(" + (ITEM_LEVEL + 5) + ",'AttackPower'," + BASE_ATTACK_FACTOR + ",'test'),"
            + "(" + ITEM_LEVEL + ",'AttackPower'," + AFFIX_ATTACK_FACTOR + ",'test'),"
            + "(" + ITEM_LEVEL + ",'Critical'," + AFFIX_CRIT_FACTOR + ",'test'),"
            + "(" + ITEM_LEVEL + ",'AttackSpeed'," + AFFIX_SPEED_FACTOR + ",'test'),"
            + "(" + ITEM_LEVEL + ",'MoveSpeed',1.0,'test')",
        "CREATE TABLE item_status_by_level(level INTEGER PRIMARY KEY,attack_power REAL)",
        "INSERT INTO item_status_by_level VALUES(" + (ITEM_LEVEL + 5) + "," + BASE_ATTACK_FACTOR + "),"
            + "(" + ITEM_LEVEL + "," + AFFIX_ATTACK_FACTOR + ")",
        "CREATE TABLE inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)",
        "INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB',0,'ACCOUNT'),('CONSUME_TAB',1,'ACCOUNT')",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER,"
            + "slot_key INTEGER,slot_index INTEGER,item_serial INTEGER,item_serial_hi INTEGER,"
            + "item_id TEXT,item_row_id INTEGER,grade TEXT,durability INTEGER,stack_count INTEGER,"
            + "equipped INTEGER,tab INTEGER,option_choice TEXT,enhance_level INTEGER DEFAULT 0)",
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice,enhance_level) VALUES"
            + "(100,11,1,0,9001,0,'Cat_Good_01',2,'RARE',0,10,0,1,'',0),"
            + "(101,11,2,1,9002,0,'Lock_Stone_01',3,'RARE',0,10,0,1,'',0),"
            + "(102,11,3,2,9003,0,'Protect_Stone_01',4,'RARE',0,10,0,1,'',0)",
        "CREATE TABLE character_equipment(character_id INTEGER,slot TEXT,equip_id INTEGER,instance_id INTEGER)",
        "CREATE TABLE equipment_instance_status(instance_id INTEGER,kind TEXT,status_key TEXT,"
            + "value REAL,source TEXT,PRIMARY KEY(instance_id,kind,status_key))",
        "CREATE TABLE character_quest(character_id INTEGER,quest_id TEXT,state TEXT)",
        "CREATE TABLE quest_rule_definition(quest_id TEXT,category TEXT,level INTEGER,definition_xml TEXT)",
        "CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Level INTEGER,"
            + "ItemDropRule_Id TEXT,ItemDropRule_EquipableItemLevelRange TEXT)",
        "INSERT INTO StageInfo VALUES(1,'St60',60,'R60','(60,60)')",
        "CREATE TABLE Npc(row_id INTEGER PRIMARY KEY,Id TEXT,RaceId TEXT,Ignorable TEXT,"
            + "AiScript TEXT,HpGaugeLine TEXT)",
        "INSERT INTO Npc VALUES(1,'Boss60','Demon','false','AI_Boss','5')",
        "CREATE TABLE monster_loot_rank(rank TEXT PRIMARY KEY,wire_rank INTEGER)",
        "INSERT INTO monster_loot_rank VALUES('BOSS',4)",
        "CREATE TABLE monster_loot_gold(key TEXT PRIMARY KEY,value REAL)",
        "INSERT INTO monster_loot_gold VALUES('Basis',10),('Increment',5),('WARRIOR',1),('BossRate',2)",
        "CREATE TABLE monster_loot_rule(rule_id TEXT,difficulty TEXT,rank TEXT,definition_xml TEXT)",
        "INSERT INTO monster_loot_rule VALUES('R60','NORMAL','BOSS','" + ruleXml + "')",
        "CREATE TABLE monster_loot_npc_definition(npc_id TEXT PRIMARY KEY,definition_xml TEXT)",
        "CREATE TABLE monster_loot_npc(npc_id TEXT PRIMARY KEY,definition_xml TEXT)",
        "INSERT INTO monster_loot_npc_definition VALUES('Boss60','" + npcXml + "')",
        "INSERT INTO monster_loot_npc VALUES('Boss60','" + npcXml + "')",
        "CREATE TABLE monster_loot_death(character_id INTEGER NOT NULL,run_id TEXT NOT NULL,"
            + "sector_id TEXT NOT NULL,npc_serial INTEGER NOT NULL,npc_id TEXT NOT NULL,"
            + "PRIMARY KEY(character_id,run_id,sector_id,npc_serial))",
        "CREATE TABLE monster_ground_loot(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL,run_id TEXT NOT NULL,sector_id TEXT NOT NULL,"
            + "npc_serial INTEGER NOT NULL,ordinal INTEGER NOT NULL,run_serial INTEGER,"
            + "item_id TEXT NOT NULL,quantity INTEGER NOT NULL,gold INTEGER NOT NULL,"
            + "grade TEXT NOT NULL,status_xml TEXT NOT NULL,x REAL NOT NULL,y REAL NOT NULL,"
            + "z REAL NOT NULL,npc_rank INTEGER NOT NULL,enhance_level INTEGER NOT NULL DEFAULT 0,"
            + "state TEXT NOT NULL DEFAULT 'GROUND',inventory_id INTEGER,"
            + "UNIQUE(character_id,run_id,sector_id,npc_serial,ordinal),"
            + "UNIQUE(character_id,run_id,run_serial))",
        "CREATE TABLE monster_ground_status(loot_id INTEGER NOT NULL REFERENCES"
            + " monster_ground_loot(id) ON DELETE CASCADE,status_key TEXT NOT NULL,"
            + "value REAL NOT NULL,source TEXT NOT NULL DEFAULT 'monster-loot',"
            + "PRIMARY KEY(loot_id,status_key))");
  }

  private static String scalarText(Database db, String sql) throws Exception {
    try (var conn = db.open(); var stmt = conn.createStatement(); var rows = stmt.executeQuery(sql)) {
      check(rows.next(), "missing text row for: " + sql);
      return rows.getString(1);
    }
  }

  private static double scalarDouble(Database db, String sql) throws Exception {
    try (var conn = db.open(); var stmt = conn.createStatement(); var rows = stmt.executeQuery(sql)) {
      check(rows.next(), "missing double row for: " + sql);
      return rows.getDouble(1);
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (var conn = db.open(); var stmt = conn.createStatement(); var rows = stmt.executeQuery(sql)) {
      check(rows.next(), "missing scalar row for: " + sql);
      return rows.getLong(1);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
        }
      });
    }
  }
}
