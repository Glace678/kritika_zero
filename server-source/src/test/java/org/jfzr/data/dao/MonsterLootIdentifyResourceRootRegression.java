// 【模块职责】验证怪物与单人 Boss 掉落的资源根目录显式透传、系统属性优先级、非法路径防护与缺失告警去重。
// 【上游入口与下游输出】在隔离临时目录中驱动 MonsterLootDao.death 与 MonsterLootSync.drain，校验落库属性与 Logback 告警。
// 【线程模型与不变量】每项用例使用独立临时目录与数据库，并在 finally 中还原全部系统属性与静态绑定。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅使用合成测试数据，严禁读取宿主机真实存档或静态资源。
package org.jfzr.data.dao;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import org.jfzr.balance.EnhanceService;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.game.MonsterLootSync;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.slf4j.LoggerFactory;

public final class MonsterLootIdentifyResourceRootRegression {
  private static final String GRADE = "LEGEND";
  private static final String PART = "MAIN_WEAPON";
  private static final String ITEM_ID = "RndLegendSword60";
  private static final int ITEM_LEVEL = 60;
  private static final double BASE_WEIGHT = 2.5;
  private static final double BASE_ATTACK_FACTOR = 100.0;
  private static final double AFFIX_CRIT_FACTOR = 2.0;
  private static final double AFFIX_SPEED_FACTOR = 1.5;
  private static final double EXPECTED_BASE_ATK = BASE_WEIGHT * BASE_ATTACK_FACTOR;

  private static final String PROP_CONFIG = "jfzr.config";
  private static final String PROP_TEST_RESOURCES = "jfzr.test.resources";
  private static final String PROP_RESOURCE_ROOT = "jfzr.resourceRoot";
  private static final String PROP_RESOURCE_DOT_ROOT = "jfzr.resource.root";

  private MonsterLootIdentifyResourceRootRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("monster_loot_resource_root_");
    try {
      verifyCase1ExplicitResourceRootPriority(tempDir.resolve("case1_explicit"));
      verifyCase2CamelCasePropertyPriority(tempDir.resolve("case2_camel_prop"));
      verifyCase3BackwardCompatibleFallbacks(tempDir.resolve("case3_compat_fallbacks"));
      verifyCase4DeduplicatedWarnAndRecoveryReset(tempDir.resolve("case4_warn_dedup"));
      verifyCase5InvalidPathCharactersGuarded(tempDir.resolve("case5_invalid_path"));
      verifyCase6UnidentifiedDropDoesNotWarn(tempDir.resolve("case6_unidentified_nowarn"));
      System.out.println("PASS: MonsterLootIdentifyResourceRootRegression all 6 checks passed");
    } finally {
      NpcClassifier.bindDatabase(null);
      deleteRecursively(tempDir);
    }
  }

  private static void verifyCase1ExplicitResourceRootPriority(Path dir) throws Exception {
    Path dbDir = Files.createDirectories(dir.resolve("db_area"));
    Path explicitRes = Files.createDirectories(dir.resolve("explicit_res"));
    Path propRes = Files.createDirectories(dir.resolve("prop_res"));
    Path drainRes = Files.createDirectories(dir.resolve("drain_res"));

    // Decoy in DB parent (AttackSpeed=2) and in system property (AttackSpeed=4),
    // while explicit resourceRoot carries Critical=15.
    writeSingleAffixPool(dbDir, GRADE, "AttackSpeed", 2.0);
    writeSingleAffixPool(propRes, GRADE, "AttackSpeed", 4.0);
    writeSingleAffixPool(explicitRes, GRADE, "Critical", 15.0);
    writeSingleAffixPool(explicitRes, "LEGENDARY", "Critical", 18.0);
    writeSingleAffixPool(drainRes, GRADE, "Critical", 21.0);

    try (var ignored = withProperties(Map.of(
        PROP_TEST_RESOURCES, propRes.toString(),
        PROP_RESOURCE_ROOT, propRes.toString(),
        PROP_RESOURCE_DOT_ROOT, propRes.toString()))) {
      // 1a. Normal drop via MonsterLootDao(db, random, explicitRoot)
      Path normalDbPath = dbDir.resolve("normal.db");
      try (var db = new Database(normalDbPath.toString())) {
        seedNormalSchema(db, "true");
        NpcClassifier.bindDatabase(db);
        var dao = new MonsterLootDao(db, new Random(101), explicitRes);
        var drops = dao.death(11L, "run-c1-normal", "St60", "NORMAL", "sec1", 501, "Boss60", 10f, 0f, 10f);
        check(drops.size() == 1, "Case 1a: expected 1 drop, got " + drops.size());
        Map<String, Double> stats = drops.get(0).item().status();
        checkApprox(stats.get("AttackPower"), EXPECTED_BASE_ATK, "Case 1a base AttackPower");
        checkApprox(stats.get("Critical"), 15.0 * AFFIX_CRIT_FACTOR, "Case 1a explicit Critical");
        check(!stats.containsKey("AttackSpeed"), "Case 1a must not use DB-parent/prop decoy: " + stats);
      }

      // 1b. Solo boss pity drop via MonsterLootDao(db, random, explicitRoot)
      Path soloDbPath = dbDir.resolve("solo.db");
      try (var db = new Database(soloDbPath.toString(), soloEnabled())) {
        seedSoloBossSchema(db, "true");
        NpcClassifier.bindDatabase(db);
        var dao = new MonsterLootDao(db, new Random(102), explicitRes);
        var drops = dao.death(11L, "run-c1-solo", "St60", "NORMAL", "sec1", 502, "Boss60", 10f, 0f, 10f);
        MonsterLootDao.Ground gearDrop = findItemDrop(drops, ITEM_ID);
        Map<String, Double> stats = gearDrop.item().status();
        checkApprox(stats.get("AttackPower"), EXPECTED_BASE_ATK, "Case 1b solo base AttackPower");
        checkApprox(stats.get("Critical"), 18.0 * AFFIX_CRIT_FACTOR, "Case 1b solo explicit Critical");
      }
    }

    // 1c. Runtime MonsterLootSync.drain with GameContext holding ServerConfig loaded via -Djfzr.config
    Path drainDbDir = Files.createDirectories(dir.resolve("drain_db"));
    Path drainDbPath = drainDbDir.resolve("drain.db");
    Path cfgFile = dir.resolve("server-c1.properties");
    String escapedRoot = drainRes.toString().replace("\\", "\\\\");
    String escapedDb = drainDbPath.toString().replace("\\", "\\\\");
    Files.writeString(cfgFile,
        "bind.address=127.0.0.1\n"
            + "port.worldstatus=24333\n"
            + "port.gateway=24332\n"
            + "port.game=24331\n"
            + "db.path=" + escapedDb + "\n"
            + "resource.root=" + escapedRoot + "\n"
            + "log.level=INFO\n");

    try (var ignored = withProperties(Map.of(
        PROP_CONFIG, cfgFile.toString(),
        PROP_TEST_RESOURCES, "",
        PROP_RESOURCE_ROOT, "",
        PROP_RESOURCE_DOT_ROOT, ""))) {
      ServerConfig cfg = ServerConfig.load();
      check(drainRes.toString().equals(cfg.effectiveResourceRoot()),
          "Case 1c: ServerConfig.effectiveResourceRoot mismatch: " + cfg.effectiveResourceRoot());
      var db = new Database(drainDbPath.toString(), SoloBalance.VANILLA);
      var channel = new EmbeddedChannel();
      GameContext ctx = null;
      try {
        seedDrainContextSchema(db);
        ctx = newGameContext(cfg, db);
        var session = newCombatSession("drain-c1", channel, 11, 1001, "run-c1-drain", "St60", "sec1");
        session.questNpc(7001, "Boss60");
        session.lootPosition(7001, new float[] {10f, 0f, 10f});
        session.noteQuestDeath(7001);
        MonsterLootSync.drain(ctx, session);

        var ground = new MonsterLootDao(db).ground(11L, "run-c1-drain", "sec1");
        check(ground.size() == 1, "Case 1c: expected 1 ground drop from drain, got " + ground.size());
        Map<String, Double> stats = ground.get(0).item().status();
        checkApprox(stats.get("AttackPower"), EXPECTED_BASE_ATK, "Case 1c drain base AttackPower");
        checkApprox(stats.get("Critical"), 21.0 * AFFIX_CRIT_FACTOR, "Case 1c drain config Critical");
      } finally {
        channel.finishAndReleaseAll();
        if (ctx != null) {
          ctx.close();
        } else {
          db.close();
        }
      }
    }
    System.out.println("  [OK] Case 1: explicit resourceRoot & MonsterLootSync.drain override DB parent & props");
  }

  private static void verifyCase2CamelCasePropertyPriority(Path dir) throws Exception {
    Path dbDir = Files.createDirectories(dir.resolve("isolated_db"));
    Path camelRes = Files.createDirectories(dir.resolve("camel_res"));
    Path dotRes = Files.createDirectories(dir.resolve("dot_res"));
    writeSingleAffixPool(camelRes, GRADE, "Critical", 11.0);
    writeSingleAffixPool(dotRes, GRADE, "AttackSpeed", 9.0);

    // 2a. Only -Djfzr.resourceRoot set
    try (var ignored = withProperties(Map.of(
        PROP_TEST_RESOURCES, "",
        PROP_RESOURCE_ROOT, camelRes.toString(),
        PROP_RESOURCE_DOT_ROOT, ""))) {
      Map<String, Double> stats = dropNormalIdentified(dbDir.resolve("camel_only.db"), null);
      checkApprox(stats.get("Critical"), 11.0 * AFFIX_CRIT_FACTOR, "Case 2a camelCase Critical");
      check(!stats.containsKey("AttackSpeed"), "Case 2a unexpected AttackSpeed: " + stats);
    }

    // 2b. Both -Djfzr.resourceRoot and -Djfzr.resource.root set -> camelCase wins
    try (var ignored = withProperties(Map.of(
        PROP_TEST_RESOURCES, "",
        PROP_RESOURCE_ROOT, camelRes.toString(),
        PROP_RESOURCE_DOT_ROOT, dotRes.toString()))) {
      Map<String, Double> stats = dropNormalIdentified(dbDir.resolve("camel_vs_dot.db"), null);
      checkApprox(stats.get("Critical"), 11.0 * AFFIX_CRIT_FACTOR, "Case 2b camelCase wins Critical");
      check(!stats.containsKey("AttackSpeed"), "Case 2b dot property must not win: " + stats);
    }
    System.out.println("  [OK] Case 2: -Djfzr.resourceRoot resolves and takes precedence over -Djfzr.resource.root");
  }

  private static void verifyCase3BackwardCompatibleFallbacks(Path dir) throws Exception {
    Path testRes = Files.createDirectories(dir.resolve("test_res"));
    Path camelRes = Files.createDirectories(dir.resolve("camel_res"));
    Path dotRes = Files.createDirectories(dir.resolve("dot_res"));
    Path dbParentRoot = Files.createDirectories(dir.resolve("parent_root"));
    Path nestedDbDir = Files.createDirectories(dbParentRoot.resolve("a/b/c"));

    writeSingleAffixPool(testRes, GRADE, "Critical", 7.0);
    writeSingleAffixPool(camelRes, GRADE, "AttackSpeed", 3.0);
    writeSingleAffixPool(dotRes, GRADE, "AttackSpeed", 5.0);
    writeSingleAffixPool(dbParentRoot, GRADE, "Critical", 13.0);

    // 3a. -Djfzr.test.resources takes precedence over -Djfzr.resourceRoot
    try (var ignored = withProperties(Map.of(
        PROP_TEST_RESOURCES, testRes.toString(),
        PROP_RESOURCE_ROOT, camelRes.toString(),
        PROP_RESOURCE_DOT_ROOT, dotRes.toString()))) {
      Map<String, Double> stats = dropNormalIdentified(dir.resolve("c3_test_prop.db"), null);
      checkApprox(stats.get("Critical"), 7.0 * AFFIX_CRIT_FACTOR, "Case 3a jfzr.test.resources Critical");
    }

    // 3b. -Djfzr.resource.root fallback works when higher props are unset
    try (var ignored = withProperties(Map.of(
        PROP_TEST_RESOURCES, "",
        PROP_RESOURCE_ROOT, "",
        PROP_RESOURCE_DOT_ROOT, dotRes.toString()))) {
      Map<String, Double> stats = dropNormalIdentified(dir.resolve("c3_dot_prop.db"), null);
      checkApprox(stats.get("AttackSpeed"), 5.0 * AFFIX_SPEED_FACTOR, "Case 3b jfzr.resource.root Speed");
    }

    // 3c. DB parent directory (3 levels up) works without system properties
    try (var ignored = withProperties(Map.of(
        PROP_TEST_RESOURCES, "",
        PROP_RESOURCE_ROOT, "",
        PROP_RESOURCE_DOT_ROOT, ""))) {
      Map<String, Double> stats = dropNormalIdentified(nestedDbDir.resolve("c3_parent3.db"), null);
      checkApprox(stats.get("Critical"), 13.0 * AFFIX_CRIT_FACTOR, "Case 3c DB parent depth-3 Critical");
    }
    System.out.println("  [OK] Case 3: jfzr.test.resources, jfzr.resource.root, and DB parent 0..3 fallbacks preserved");
  }

  private static void verifyCase4DeduplicatedWarnAndRecoveryReset(Path dir) throws Exception {
    Path dbDir = Files.createDirectories(dir.resolve("db_area"));
    Path resDir = Files.createDirectories(dir.resolve("dynamic_res"));
    Path dbPath = dbDir.resolve("dedup_warn.db");

    Logger lootLogger = (Logger) LoggerFactory.getLogger(MonsterLootEquipment.class);
    var appender = new ListAppender<ILoggingEvent>();
    appender.start();
    lootLogger.addAppender(appender);
    try (var ignored = withProperties(Map.of(
        PROP_TEST_RESOURCES, "",
        PROP_RESOURCE_ROOT, "",
        PROP_RESOURCE_DOT_ROOT, ""));
        var db = new Database(dbPath.toString())) {
      seedNormalSchema(db, "true");
      NpcClassifier.bindDatabase(db);
      var dao = new MonsterLootDao(db, new Random(404), resDir);

      // 5 consecutive drops with missing IdentifyOptionList.xml -> exactly 1 WARN
      for (int i = 0; i < 5; i++) {
        var drops = dao.death(11L, "run-miss-" + i, "St60", "NORMAL", "sec1", 600 + i, "Boss60", 10f, 0f, 10f);
        check(drops.size() == 1, "Case 4: expected 1 drop on miss " + i);
        Map<String, Double> stats = drops.get(0).item().status();
        check(stats.size() == 1, "Case 4: missing XML must keep base stats only, got " + stats);
        checkApprox(stats.get("AttackPower"), EXPECTED_BASE_ATK, "Case 4 miss base AttackPower");
      }
      long warnAfterFive = countMissingRootWarns(appender);
      check(warnAfterFive == 1L,
          "Case 4: 5 missing drops must emit exactly 1 WARN, got " + warnAfterFive);

      // Write valid IdentifyOptionList.xml -> affixes recover and alert state resets
      Path sdbDir = writeSingleAffixPool(resDir, GRADE, "Critical", 16.0);
      var recoveredDrops = dao.death(11L, "run-recover", "St60", "NORMAL", "sec1", 701, "Boss60", 10f, 0f, 10f);
      Map<String, Double> recoveredStats = recoveredDrops.get(0).item().status();
      checkApprox(recoveredStats.get("Critical"), 16.0 * AFFIX_CRIT_FACTOR, "Case 4 recovered Critical");
      check(countMissingRootWarns(appender) == 1L,
          "Case 4: recovery drop must not emit new WARN");

      // Delete IdentifyOptionList.xml again -> must re-emit 1 new WARN (total 2)
      Files.delete(sdbDir.resolve("IdentifyOptionList.xml"));
      var missingAgain = dao.death(11L, "run-miss-again", "St60", "NORMAL", "sec1", 702, "Boss60", 10f, 0f, 10f);
      Map<String, Double> againStats = missingAgain.get(0).item().status();
      check(againStats.size() == 1, "Case 4: re-missing XML must keep base stats only, got " + againStats);
      long warnAfterDelete = countMissingRootWarns(appender);
      check(warnAfterDelete == 2L,
          "Case 4: deletion after recovery must re-emit 1 WARN (total 2), got " + warnAfterDelete);
    } finally {
      lootLogger.detachAppender(appender);
      appender.stop();
    }
    System.out.println("  [OK] Case 4: missing IdentifyOptionList.xml deduplicates WARN and resets on recovery");
  }

  private static void verifyCase5InvalidPathCharactersGuarded(Path dir) throws Exception {
    Path dbDir = Files.createDirectories(dir.resolve("invalid_path_db"));
    Path fallbackRes = Files.createDirectories(dir.resolve("fallback_res"));
    writeSingleAffixPool(fallbackRes, GRADE, "AttackSpeed", 6.0);

    Logger lootLogger = (Logger) LoggerFactory.getLogger(MonsterLootEquipment.class);
    var appender = new ListAppender<ILoggingEvent>();
    appender.start();
    lootLogger.addAppender(appender);
    try (var ignored = withProperties(Map.of(
        PROP_TEST_RESOURCES, "",
        PROP_RESOURCE_ROOT, "bad\0path",
        PROP_RESOURCE_DOT_ROOT, fallbackRes.toString()))) {
      Map<String, Double> stats = dropNormalIdentified(dbDir.resolve("invalid_with_fallback.db"), null);
      checkApprox(stats.get("AttackSpeed"), 6.0 * AFFIX_SPEED_FACTOR, "Case 5 fallback AttackSpeed");
      boolean sawInvalidWarn = appender.list.stream()
          .anyMatch(ev -> ev.getLevel() == Level.WARN
              && ev.getFormattedMessage().contains("jfzr.resourceRoot"));
      check(sawInvalidWarn, "Case 5: invalid system property path must emit WARN");
    } finally {
      lootLogger.detachAppender(appender);
      appender.stop();
    }
    System.out.println("  [OK] Case 5: invalid path characters in system property warn and fall back safely");
  }

  private static void verifyCase6UnidentifiedDropDoesNotWarn(Path dir) throws Exception {
    Path dbDir = Files.createDirectories(dir.resolve("unidentified_db"));
    Path missingRes = Files.createDirectories(dir.resolve("empty_res"));
    Path dbPath = dbDir.resolve("unidentified.db");

    Logger lootLogger = (Logger) LoggerFactory.getLogger(MonsterLootEquipment.class);
    var appender = new ListAppender<ILoggingEvent>();
    appender.start();
    lootLogger.addAppender(appender);
    try (var ignored = withProperties(Map.of(
        PROP_TEST_RESOURCES, "",
        PROP_RESOURCE_ROOT, "",
        PROP_RESOURCE_DOT_ROOT, ""));
        var db = new Database(dbPath.toString())) {
      seedNormalSchema(db, "false");
      NpcClassifier.bindDatabase(db);
      var dao = new MonsterLootDao(db, new Random(606), missingRes);
      var drops = dao.death(11L, "run-unid", "St60", "NORMAL", "sec1", 901, "Boss60", 10f, 0f, 10f);
      check(drops.size() == 1 && drops.get(0).item().status().isEmpty(),
          "Case 6: unidentified drop must have empty status, got " + drops);
      long warnCount = appender.list.stream().filter(ev -> ev.getLevel() == Level.WARN).count();
      check(warnCount == 0L, "Case 6: unidentified drop must emit 0 WARN logs, got " + warnCount);
    } finally {
      lootLogger.detachAppender(appender);
      appender.stop();
    }
    System.out.println("  [OK] Case 6: unidentified equipment drop emits 0 WARN logs when XML is missing");
  }

  private static long countMissingRootWarns(ListAppender<ILoggingEvent> appender) {
    return appender.list.stream()
        .filter(ev -> ev.getLevel() == Level.WARN
            && ev.getFormattedMessage().contains("IdentifyOptionList.xml"))
        .count();
  }

  private static Map<String, Double> dropNormalIdentified(Path dbPath, Path explicitRoot)
      throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedNormalSchema(db, "true");
      NpcClassifier.bindDatabase(db);
      var dao = explicitRoot == null
          ? new MonsterLootDao(db, new Random(2026))
          : new MonsterLootDao(db, new Random(2026), explicitRoot);
      var drops = dao.death(11L, "run-drop", "St60", "NORMAL", "sec1", 801, "Boss60", 10f, 0f, 10f);
      check(drops.size() == 1, "expected 1 weapon drop, got " + drops.size());
      return drops.get(0).item().status();
    }
  }

  private static Path writeSingleAffixPool(
      Path rootDir, String grade, String statusId, double value) throws Exception {
    Path sdbDir = Files.createDirectories(rootDir.resolve("Common/Database"));
    String fileName = "IdentifyOption_" + grade + ".xml";
    Path listPath = sdbDir.resolve("IdentifyOptionList.xml");
    String existingList = Files.exists(listPath) ? Files.readString(listPath) : "";
    String entry = "<item value=\"/Database/" + fileName + "\"/>";
    if (!existingList.contains(entry)) {
      String entries = existingList.isEmpty()
          ? entry
          : existingList.replace("<root><list>", "").replace("</list></root>", "") + entry;
      Files.writeString(listPath, "<root><list>" + entries + "</list></root>");
    }
    Files.writeString(sdbDir.resolve(fileName),
        "<root><list><item><EquipPart value=\"" + PART + "\"/><Grade value=\"" + grade + "\"/>"
            + "<EquipCategory value=\"\"/><Id value=\"\"/>"
            + "<OptionDetails type=\"array\"><item><LevelRange value=\"(50, 70)\"/>"
            + "<StatusCountRange value=\"(1, 1)\"/><EventOptionCountRange value=\"(0, 0)\"/>"
            + "<MasteryStatusCountRange value=\"(0, 0)\"/><Statuses type=\"array\">"
            + "<item><Id value=\"" + statusId + "\"/><IncreaseType value=\"ADD\"/>"
            + "<ValueRange value=\"(" + value + ", " + value + ")\"/><Probability value=\"1.0\"/></item>"
            + "</Statuses></item></OptionDetails></item></list></root>");
    return sdbDir;
  }

  private static SoloBalance soloEnabled() {
    var props = new Properties();
    props.setProperty("solo.balance.enabled", "true");
    props.setProperty("solo.loot.bossPityLimit", "1");
    return SoloBalance.from(props);
  }

  private static MonsterLootDao.Ground findItemDrop(
      List<MonsterLootDao.Ground> drops, String itemId) {
    return drops.stream()
        .filter(drop -> itemId.equals(drop.item().id()))
        .findFirst()
        .orElseThrow(() -> new AssertionError("missing expected drop " + itemId + " in " + drops));
  }

  private static GameContext newGameContext(ServerConfig cfg, Database db) throws Exception {
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(cfg, db);
  }

  private static Session newCombatSession(
      String id, EmbeddedChannel channel, int charId, int playerSerial,
      String runId, String stage, String sector) {
    var session = new Session(id, channel, Stage.GAME);
    session.characterId(charId);
    session.playerSerial(playerSerial);
    session.villageEntry(false);
    session.dungeonRunId(runId);
    session.currentStage(stage);
    session.dungeonDifficulty(0);
    session.combatSector(sector);
    session.combatPlayerHp(100.0);
    return session;
  }

  private static void seedNormalSchema(Database db, String identifiedValue) throws Exception {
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
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,gold INTEGER)",
        "INSERT INTO game_character VALUES(11, 1000)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT,"
            + "EquipInfo_EquipPart TEXT,ItemLevel INTEGER,EquipInfo_Identified TEXT,"
            + "MaxStackCount INTEGER,MaxPossessionLimit INTEGER,Grade TEXT,"
            + "InventoryTab TEXT,EquipInfo_MaxDurability INTEGER)",
        "INSERT INTO ItemInfo VALUES(1,'" + ITEM_ID + "','Item/Equipment_Random.xml','"
            + PART + "'," + ITEM_LEVEL + ",'" + identifiedValue + "',1,0,'" + GRADE + "','BAG',100)",
        "CREATE TABLE ItemGrade(Id TEXT,src_file TEXT,BonusItemLevel INTEGER)",
        "INSERT INTO ItemGrade VALUES('" + GRADE + "','Item/ItemGrade.xml',5)",
        "CREATE TABLE stage_settlement_template_status(item_id TEXT,status_key TEXT,weight REAL)",
        "INSERT INTO stage_settlement_template_status VALUES('" + ITEM_ID + "','AttackPower'," + BASE_WEIGHT + ")",
        "CREATE TABLE equipment_level_status(level INTEGER,status_key TEXT,factor REAL,source TEXT,"
            + "PRIMARY KEY(level,status_key))",
        "INSERT INTO equipment_level_status VALUES"
            + "(" + (ITEM_LEVEL + 5) + ",'AttackPower'," + BASE_ATTACK_FACTOR + ",'test'),"
            + "(" + ITEM_LEVEL + ",'Critical'," + AFFIX_CRIT_FACTOR + ",'test'),"
            + "(" + ITEM_LEVEL + ",'AttackSpeed'," + AFFIX_SPEED_FACTOR + ",'test')",
        "CREATE TABLE item_status_by_level(level INTEGER PRIMARY KEY,attack_power REAL)",
        "INSERT INTO item_status_by_level VALUES(" + (ITEM_LEVEL + 5) + "," + BASE_ATTACK_FACTOR + ")",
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

  private static void seedSoloBossSchema(Database db, String identifiedValue) throws Exception {
    String npcXml = "<item><Rank value=\"BOSS\"/><ClassType value=\"WARRIOR\"/><Level value=\"60\"/>"
        + "<DropItemWhenDie value=\"true\"/><ItemDropInfo><DropByType value=\"BY_NPC_ITEM_LIST\"/>"
        + "<ItemDropCount value=\"0\"/><DropNothingProbability value=\"100\"/><Items/></ItemDropInfo></item>";
    exec(db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,gold INTEGER,level INTEGER,class_id INTEGER)",
        "INSERT INTO game_character VALUES(11, 1000, 60, 1)",
        "CREATE TABLE class_equip_category(class_type INTEGER,category TEXT)",
        "INSERT INTO class_equip_category VALUES(1,'SWORD')",
        "CREATE TABLE solo_loot_pity(character_id INTEGER PRIMARY KEY,misses INTEGER NOT NULL)",
        "INSERT INTO solo_loot_pity VALUES(11, 100)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT,"
            + "EquipInfo_EquipPart TEXT,ItemLevel INTEGER,EquipInfo_Identified TEXT,"
            + "EquipInfo_EquipCategory TEXT,EquipInfo_LimitLevel TEXT,StatusCondition_key TEXT,"
            + "MaxStackCount INTEGER,MaxPossessionLimit INTEGER,Grade TEXT,"
            + "InventoryTab TEXT,EquipInfo_MaxDurability INTEGER)",
        "INSERT INTO ItemInfo VALUES(1,'" + ITEM_ID + "','Item/Equipment_Random.xml','"
            + PART + "'," + ITEM_LEVEL + ",'" + identifiedValue
            + "','SWORD','(1, 100)','',1,0,'LEGENDARY','BAG',100)",
        "INSERT INTO ItemInfo VALUES(2,'" + EnhanceService.MATERIAL
            + "','Item/Consume.xml','',1,'true','','','',999,0,'HIGH','BAG',0)",
        "INSERT INTO ItemInfo VALUES(3,'ep_1_manapotion_1','Item/Consume.xml','',1,'true','','','',999,0,'LOW','BAG',0)",
        "CREATE TABLE ItemGrade(Id TEXT,src_file TEXT,BonusItemLevel INTEGER)",
        "INSERT INTO ItemGrade VALUES('LEGENDARY','Item/ItemGrade.xml',5),"
            + "('MYTH','Item/ItemGrade.xml',5),('RARE','Item/ItemGrade.xml',5),('HIGH','Item/ItemGrade.xml',5)",
        "CREATE TABLE stage_settlement_template_status(item_id TEXT,status_key TEXT,weight REAL)",
        "INSERT INTO stage_settlement_template_status VALUES('" + ITEM_ID + "','AttackPower'," + BASE_WEIGHT + ")",
        "CREATE TABLE equipment_level_status(level INTEGER,status_key TEXT,factor REAL,source TEXT,"
            + "PRIMARY KEY(level,status_key))",
        "INSERT INTO equipment_level_status VALUES"
            + "(" + (ITEM_LEVEL + 5) + ",'AttackPower'," + BASE_ATTACK_FACTOR + ",'test'),"
            + "(" + ITEM_LEVEL + ",'Critical'," + AFFIX_CRIT_FACTOR + ",'test')",
        "CREATE TABLE item_status_by_level(level INTEGER PRIMARY KEY,attack_power REAL)",
        "INSERT INTO item_status_by_level VALUES(" + (ITEM_LEVEL + 5) + "," + BASE_ATTACK_FACTOR + ")",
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

  private static void seedDrainContextSchema(Database db) throws Exception {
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
    db.applySchema();
    exec(db,
        "INSERT INTO account(id,login,password_hash) VALUES(1,'c14_drain','x')",
        "INSERT INTO game_character(id,account_id,slot_index,name,gold) VALUES(11,1,0,'c14_drain',1000)",
        "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT,"
            + "EquipInfo_EquipPart TEXT,ItemLevel INTEGER,EquipInfo_Identified TEXT,"
            + "MaxStackCount INTEGER,MaxPossessionLimit INTEGER,Grade TEXT,"
            + "InventoryTab TEXT,EquipInfo_MaxDurability INTEGER,"
            + "EquipInfo_Status_key TEXT DEFAULT '',EquipInfo_Status_value TEXT DEFAULT '')",
        "INSERT OR REPLACE INTO ItemInfo(row_id,Id,src_file,EquipInfo_EquipPart,ItemLevel,"
            + "EquipInfo_Identified,MaxStackCount,MaxPossessionLimit,Grade,InventoryTab,"
            + "EquipInfo_MaxDurability) VALUES(1,'" + ITEM_ID + "','Item/Equipment_Random.xml','"
            + PART + "'," + ITEM_LEVEL + ",'true',1,0,'" + GRADE + "','BAG',100)",
        "CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY,attack_power REAL)",
        "CREATE TABLE IF NOT EXISTS ItemGrade(Id TEXT,src_file TEXT,BonusItemLevel INTEGER)",
        "INSERT OR REPLACE INTO ItemGrade VALUES('" + GRADE + "','Item/ItemGrade.xml',5)",
        "CREATE TABLE IF NOT EXISTS stage_settlement_template_status(item_id TEXT,status_key TEXT,weight REAL)",
        "INSERT OR REPLACE INTO stage_settlement_template_status VALUES('" + ITEM_ID + "','AttackPower'," + BASE_WEIGHT + ")",
        "CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER,status_key TEXT,factor REAL,source TEXT,"
            + "PRIMARY KEY(level,status_key))",
        "INSERT OR REPLACE INTO equipment_level_status VALUES"
            + "(" + (ITEM_LEVEL + 5) + ",'AttackPower'," + BASE_ATTACK_FACTOR + ",'test'),"
            + "(" + ITEM_LEVEL + ",'Critical'," + AFFIX_CRIT_FACTOR + ",'test')",
        "CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER PRIMARY KEY,attack_power REAL)",
        "INSERT OR REPLACE INTO item_status_by_level VALUES(" + (ITEM_LEVEL + 5) + "," + BASE_ATTACK_FACTOR + ")",
        "CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Level INTEGER,"
            + "ItemDropRule_Id TEXT,ItemDropRule_EquipableItemLevelRange TEXT)",
        "INSERT OR REPLACE INTO StageInfo VALUES(1,'St60',60,'R60','(60,60)')",
        "CREATE TABLE IF NOT EXISTS stage_difficulty_enum(wire_value INTEGER PRIMARY KEY,name TEXT)",
        "INSERT OR REPLACE INTO stage_difficulty_enum VALUES(0,'NORMAL')",
        "CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT,category TEXT,level INTEGER,definition_xml TEXT)",
        "CREATE TABLE IF NOT EXISTS Npc(row_id INTEGER PRIMARY KEY,Id TEXT,RaceId TEXT,Ignorable TEXT,"
            + "AiScript TEXT,HpGaugeLine TEXT)",
        "INSERT OR REPLACE INTO Npc VALUES(1,'Boss60','Demon','false','AI_Boss','5')",
        "CREATE TABLE IF NOT EXISTS monster_loot_rank(rank TEXT PRIMARY KEY,wire_rank INTEGER)",
        "INSERT OR REPLACE INTO monster_loot_rank VALUES('BOSS',4)",
        "CREATE TABLE IF NOT EXISTS monster_loot_gold(key TEXT PRIMARY KEY,value REAL)",
        "INSERT OR REPLACE INTO monster_loot_gold VALUES('Basis',10),('Increment',5),('WARRIOR',1),('BossRate',2)",
        "CREATE TABLE IF NOT EXISTS monster_loot_rule(rule_id TEXT,difficulty TEXT,rank TEXT,definition_xml TEXT)",
        "INSERT OR REPLACE INTO monster_loot_rule VALUES('R60','NORMAL','BOSS','" + ruleXml + "')",
        "CREATE TABLE IF NOT EXISTS monster_loot_npc_definition(npc_id TEXT PRIMARY KEY,definition_xml TEXT)",
        "CREATE TABLE IF NOT EXISTS monster_loot_npc(npc_id TEXT PRIMARY KEY,definition_xml TEXT)",
        "INSERT OR REPLACE INTO monster_loot_npc_definition VALUES('Boss60','" + npcXml + "')",
        "INSERT OR REPLACE INTO monster_loot_npc VALUES('Boss60','" + npcXml + "')",
        "CREATE TABLE IF NOT EXISTS monster_loot_death(character_id INTEGER NOT NULL,run_id TEXT NOT NULL,"
            + "sector_id TEXT NOT NULL,npc_serial INTEGER NOT NULL,npc_id TEXT NOT NULL,"
            + "PRIMARY KEY(character_id,run_id,sector_id,npc_serial))",
        "CREATE TABLE IF NOT EXISTS monster_ground_loot(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL,run_id TEXT NOT NULL,sector_id TEXT NOT NULL,"
            + "npc_serial INTEGER NOT NULL,ordinal INTEGER NOT NULL,run_serial INTEGER,"
            + "item_id TEXT NOT NULL,quantity INTEGER NOT NULL,gold INTEGER NOT NULL,"
            + "grade TEXT NOT NULL,status_xml TEXT NOT NULL,x REAL NOT NULL,y REAL NOT NULL,"
            + "z REAL NOT NULL,npc_rank INTEGER NOT NULL,enhance_level INTEGER NOT NULL DEFAULT 0,"
            + "state TEXT NOT NULL DEFAULT 'GROUND',inventory_id INTEGER,"
            + "UNIQUE(character_id,run_id,sector_id,npc_serial,ordinal),"
            + "UNIQUE(character_id,run_id,run_serial))",
        "CREATE TABLE IF NOT EXISTS monster_ground_status(loot_id INTEGER NOT NULL REFERENCES"
            + " monster_ground_loot(id) ON DELETE CASCADE,status_key TEXT NOT NULL,"
            + "value REAL NOT NULL,source TEXT NOT NULL DEFAULT 'monster-loot',"
            + "PRIMARY KEY(loot_id,status_key))");
  }

  private static AutoCloseable withProperties(Map<String, String> overrides) {
    var previous = new java.util.LinkedHashMap<String, String>();
    for (var entry : overrides.entrySet()) {
      previous.put(entry.getKey(), System.getProperty(entry.getKey()));
      if (entry.getValue() == null || entry.getValue().isEmpty()) {
        System.clearProperty(entry.getKey());
      } else {
        System.setProperty(entry.getKey(), entry.getValue());
      }
    }
    return () -> {
      for (var entry : previous.entrySet()) {
        if (entry.getValue() == null) {
          System.clearProperty(entry.getKey());
        } else {
          System.setProperty(entry.getKey(), entry.getValue());
        }
      }
    };
  }

  private static void exec(Database db, String... statements) throws Exception {
    try (Connection conn = db.open(); var stmt = conn.createStatement()) {
      for (String sql : statements) {
        stmt.execute(sql);
      }
    }
  }

  private static void checkApprox(Double actual, double expected, String label) {
    check(actual != null && Math.abs(actual - expected) < 1e-6,
        label + ": expected " + expected + ", got " + actual);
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
