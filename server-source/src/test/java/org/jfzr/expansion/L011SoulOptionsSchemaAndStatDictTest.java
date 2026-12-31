// 【模块职责】验证 L011 l011_soul_options 权威表结构、双向建表顺序、旧库自动迁移、原生属性词典量纲与词条唯一性守卫。
// 【上游入口与下游输出】在隔离临时 SQLite 与最小公式目录中联动 L011SoulOptionStore、L011SoulEquipSetStore、L011SoulWireCodec、L011SoulPassiveBonusEngine 与战力计算器。
// 【线程模型与不变量】单线程隔离临时库，不触碰生产库；全绿打印 PASS 摘要并清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前先执行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py。
package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.expansion.l011.L011SoulBonusCache;
import org.jfzr.expansion.l011.L011SoulEquipSetStore;
import org.jfzr.expansion.l011.L011SoulOptionStore;
import org.jfzr.expansion.l011.L011SoulPassiveBonusEngine;
import org.jfzr.expansion.l011.L011SoulWireCodec;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.game.PlayerStatusCalculator;
import org.jfzr.game.StageCombatPowerCalculator;
import org.jfzr.protocol.Packet;

public final class L011SoulOptionsSchemaAndStatDictTest {
  private static final long OWNER_ID = 101L;
  private static final String CLASS_CODE = "WARRIOR";
  private static final int CHAR_LEVEL = 60;
  private static final double EPS = 1e-9;

  private static final Set<String> EXPECTED_NATIVE_KEYS =
      Set.of(
          "AttackPower",
          "MagicAttackPower",
          "CriticalRating",
          "CriticalDamageRate",
          "MaxHp",
          "Armor",
          "AttackSpeed",
          "DamagePlusRate");

  private static final Set<String> LEGACY_INVALID_KEYS =
      Set.of("MagicPower", "CritRate", "CriticalDamage", "Defense", "ElementalDamage");

  @FunctionalInterface
  private interface Action {
    void run() throws Exception;
  }

  private static int assertions;

  private L011SoulOptionsSchemaAndStatDictTest() {}

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }

  private static void checkApprox(double actual, double expected, String msg) {
    if (Math.abs(actual - expected) > EPS) {
      throw new AssertionError("FAIL: " + msg + " expected=" + expected + " actual=" + actual);
    }
    assertions++;
  }

  private static void rejectsIllegalArg(Action action, String msg) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      assertions++;
      return;
    } catch (Exception unexpected) {
      throw new AssertionError("Unexpected exception for " + msg + ": " + unexpected, unexpected);
    }
    throw new AssertionError("Should throw IllegalArgumentException: " + msg);
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l011-schema-stat-test-");
    try {
      Path resRoot = prepareMinimalResources(tmpDir.resolve("res"));
      testBidirectionalDdlOrder(tmpDir.resolve("forward.db"), true);
      testBidirectionalDdlOrder(tmpDir.resolve("reverse.db"), false);
      testLegacyOptIndexMigration(tmpDir.resolve("legacy-opt.db"));
      testLegacyEquipStoreSchemaMigration(tmpDir.resolve("legacy-equip.db"));
      testStatDictionaryPrecisionAndCombatPower(tmpDir.resolve("stat-cp.db"), resRoot);
      testBoundsDedupDeactivateAndCacheInvalidation(tmpDir.resolve("guards.db"));
      System.out.println("PASS L011SoulOptionsSchemaAndStatDictTest assertions=" + assertions);
    } finally {
      L011SoulPassiveBonusEngine.setEnabled(true);
      L011SoulBonusCache.invalidateAll();
      deleteRecursive(tmpDir);
    }
  }

  private static void testBidirectionalDdlOrder(Path dbFile, boolean optionStoreFirst)
      throws Exception {
    String label = optionStoreFirst ? "forward(install->ensureSchema)" : "reverse(ensureSchema->install)";
    try (Database db = openTestDb(dbFile)) {
      seedBaseTables(db);
      if (optionStoreFirst) {
        L011SoulOptionStore.install(db);
        L011SoulEquipSetStore.ensureSchema(db);
      } else {
        L011SoulEquipSetStore.ensureSchema(db);
        L011SoulOptionStore.install(db);
      }
      L011SoulBonusCache.invalidateAll();

      Set<String> cols = tableColumnsLower(db, "l011_soul_options");
      check(cols.contains("option_index") && cols.contains("active"), label + " has authoritative cols");
      check(!cols.contains("opt_index"), label + " does not have legacy opt_index");

      List<L011SoulOptionStore.SoulOption> rolled =
          L011SoulOptionStore.identifyAndPersistOptions(db, OWNER_ID, 1001L, "RARE", new Random(11L));
      check(rolled.size() >= 2 && rolled.size() <= 3, label + " rolled 2-3 RARE options");

      // Replace slot 0 with a known native key not already occupying another slot
      String replaceKey = pickUnusedKey(rolled, 0);
      L011SoulEquipSetStore.upsertSoulOption(db, OWNER_ID, 1001L, 0, replaceKey, 55.0, true);
      L011SoulEquipSetStore.equipSoul(db, OWNER_ID, 0, 0, 1001L, 2, 6);

      Packet pE61A =
          L011SoulWireCodec.projectPartialListPlayersEquipSouls(db, "acc1", "HeroA", OWNER_ID);
      var decodedE61A = L011SoulWireCodec.decodePartialListPlayersEquipSouls(pE61A.body());
      check(decodedE61A.equipSouls().size() == 1, label + " 0xE61A projects 1 equipped soul");
      check(
          decodedE61A.equipSouls().getFirst().identifiedOptions().size() == rolled.size(),
          label + " 0xE61A carries persisted options");

      Packet p08E5 = L011SoulWireCodec.projectChangeSoulEquipSets(db, "HeroA", 99, OWNER_ID);
      var decoded08E5 = L011SoulWireCodec.decodeChangeSoulEquipSets(p08E5.body());
      check(!decoded08E5.soulEquipSets().isEmpty(), label + " 0x08E5 projects non-empty sets");

      Map<String, Double> bonuses = L011SoulPassiveBonusEngine.bonuses(db, OWNER_ID);
      check(!bonuses.isEmpty(), label + " passive bonus engine returns non-empty bonuses");
      check(
          bonuses.equals(L011SoulPassiveBonusEngine.computeUncachedBonuses(db, OWNER_ID)),
          label + " cached bonuses match DB truth");
    }
  }

  private static void testLegacyOptIndexMigration(Path dbFile) throws Exception {
    try (Database db = openTestDb(dbFile)) {
      seedBaseTables(db);
      // Create legacy l011_soul_options with opt_index and no active column
      execSql(
          db,
          "CREATE TABLE l011_soul_options("
              + "owner INTEGER, oid INTEGER, opt_index INTEGER,"
              + " stat_key TEXT NOT NULL, stat_value REAL NOT NULL,"
              + " PRIMARY KEY(owner, oid, opt_index))",
          "INSERT INTO l011_soul_options VALUES"
              + " (101, 1001, 0, 'AttackPower', 30.0),"
              + " (101, 1001, 1, 'AttackPower', 99.0),"
              + " (101, 1001, 2, 'CriticalRating', 45.0),"
              + " (101, 1001, 3, 'DamagePlusRate', 0.025),"
              + " (101, 1001, 4, 'MaxHp', 200.0)");

      // Test outer-transaction non-commit behavior: rollback inside outer txn reverts migration
      try (Connection conn = db.open()) {
        conn.setAutoCommit(false);
        L011SoulOptionStore.install(conn);
        conn.rollback();
        conn.setAutoCommit(true);
      }
      check(
          tableColumnsLower(db, "l011_soul_options").contains("opt_index"),
          "rolled-back outer transaction preserves legacy table");

      // Now run actual migration in auto-commit mode and verify idempotency
      L011SoulOptionStore.install(db);
      L011SoulOptionStore.install(db);
      L011SoulEquipSetStore.ensureSchema(db);
      L011SoulBonusCache.invalidateAll();

      Set<String> cols = tableColumnsLower(db, "l011_soul_options");
      check(cols.contains("option_index") && cols.contains("active"), "migrated table has option_index & active");
      check(!cols.contains("opt_index"), "migrated table removed legacy opt_index");

      List<L011SoulOptionStore.SoulOption> migrated =
          L011SoulOptionStore.loadOptions(db, OWNER_ID, 1001L);
      check(migrated.size() == 3, "legacy 5 rows deduplicated and truncated to 3");
      check(
          migrated.get(0).optIndex() == 0
              && "AttackPower".equals(migrated.get(0).statKey())
              && migrated.get(0).statValue() == 30.0,
          "row 0 preserved first AttackPower=30.0");
      check(
          migrated.get(1).optIndex() == 1
              && "CriticalRating".equals(migrated.get(1).statKey())
              && migrated.get(1).statValue() == 45.0,
          "row 1 re-indexed CriticalRating=45.0");
      check(
          migrated.get(2).optIndex() == 2
              && "DamagePlusRate".equals(migrated.get(2).statKey())
              && Math.abs(migrated.get(2).statValue() - 0.025) < EPS,
          "row 2 re-indexed DamagePlusRate=0.025");
      check(
          scalar(db, "SELECT count(*) FROM l011_soul_options WHERE owner=101 AND oid=1001 AND active=1") == 3L,
          "all migrated rows defaulted to active=1");

      // Verify revision trigger exists after migration
      long revBefore = scalar(db, "SELECT revision FROM p3_status_revision WHERE character_id=101");
      execSql(db, "UPDATE l011_soul_options SET stat_value=35.0 WHERE owner=101 AND oid=1001 AND option_index=0");
      long revAfter = scalar(db, "SELECT revision FROM p3_status_revision WHERE character_id=101");
      check(revAfter > revBefore, "p3_status_revision trigger active after migration");

      // Verify downstream projection and bonus engine
      L011SoulEquipSetStore.equipSoul(db, OWNER_ID, 0, 0, 1001L, 2, 6);
      Packet pE61A =
          L011SoulWireCodec.projectPartialListPlayersEquipSouls(db, "acc1", "HeroA", OWNER_ID);
      var decoded = L011SoulWireCodec.decodePartialListPlayersEquipSouls(pE61A.body());
      check(decoded.equipSouls().getFirst().identifiedOptions().size() == 3, "0xE61A reads 3 migrated options");

      Map<String, Double> bonuses = L011SoulPassiveBonusEngine.bonuses(db, OWNER_ID);
      // RARE stone base AttackPower=140 + migrated 35 = 175; CriticalRating=70 + 45 = 115; DamagePlusRate=0.025
      checkApprox(bonuses.get("AttackPower"), 175.0, "migrated AttackPower bonus");
      checkApprox(bonuses.get("CriticalRating"), 115.0, "migrated CriticalRating bonus");
      checkApprox(bonuses.get("DamagePlusRate"), 0.025, "migrated DamagePlusRate bonus");
    }
  }

  private static void testLegacyEquipStoreSchemaMigration(Path dbFile) throws Exception {
    try (Database db = openTestDb(dbFile)) {
      seedBaseTables(db);
      // Simulate old L011SoulEquipSetStore table lacking UNIQUE(owner, oid, stat_key) and < 3 check
      execSql(
          db,
          "CREATE TABLE l011_soul_options("
              + "owner INTEGER NOT NULL, oid INTEGER NOT NULL,"
              + " option_index INTEGER NOT NULL CHECK(option_index>=0),"
              + " stat_key TEXT NOT NULL, stat_value REAL NOT NULL,"
              + " active INTEGER NOT NULL DEFAULT 1 CHECK(active IN (0,1)),"
              + " PRIMARY KEY(owner,oid,option_index))",
          "INSERT INTO l011_soul_options VALUES"
              + " (101, 1001, 0, 'Armor', 20.0, 1),"
              + " (101, 1001, 1, 'Armor', 40.0, 1),"
              + " (101, 1001, 5, 'MaxHp', 300.0, 0)");

      L011SoulEquipSetStore.ensureSchema(db);
      check(
          scalar(db, "SELECT count(*) FROM l011_soul_options WHERE owner=101 AND oid=1001") == 2L,
          "old equip-store schema deduplicated to 2 rows");
      check(
          scalar(db, "SELECT active FROM l011_soul_options WHERE owner=101 AND oid=1001 AND stat_key='MaxHp'") == 0L,
          "existing active=0 preserved during migration");
      List<L011SoulOptionStore.SoulOption> activeOnly =
          L011SoulOptionStore.loadOptions(db, OWNER_ID, 1001L);
      check(activeOnly.size() == 1 && "Armor".equals(activeOnly.getFirst().statKey()), "loadOptions filters active=1");
    }
  }

  private static void testStatDictionaryPrecisionAndCombatPower(Path dbFile, Path resRoot)
      throws Exception {
    check(
        L011SoulOptionStore.supportedStatKeys().equals(EXPECTED_NATIVE_KEYS),
        "supportedStatKeys matches exact 8 native keys");
    for (String k : EXPECTED_NATIVE_KEYS) {
      check(L011SoulOptionStore.isSupportedStatKey(k), "isSupportedStatKey true for " + k);
    }
    for (String bad : LEGACY_INVALID_KEYS) {
      check(!L011SoulOptionStore.isSupportedStatKey(bad), "isSupportedStatKey false for legacy " + bad);
    }
    check(!L011SoulOptionStore.isSupportedStatKey(null), "isSupportedStatKey false for null");
    check(!L011SoulOptionStore.isSupportedStatKey("   "), "isSupportedStatKey false for blank");

    Random rng = new Random(20261231L);
    Set<String> observed = new HashSet<>();
    for (String grade : List.of("LOW", "MIDDLE", "RARE", "LEGEND")) {
      for (int i = 0; i < 250; i++) {
        List<L011SoulOptionStore.SoulOption> opts = L011SoulOptionStore.rollOptionsForGrade(grade, rng);
        check(!opts.isEmpty() && opts.size() <= L011SoulOptionStore.MAX_OPTIONS, grade + " option count in [1,3]");
        Set<String> perRoll = new HashSet<>();
        for (L011SoulOptionStore.SoulOption opt : opts) {
          String k = opt.statKey();
          double v = opt.statValue();
          check(EXPECTED_NATIVE_KEYS.contains(k), "rolled key is native: " + k);
          check(!LEGACY_INVALID_KEYS.contains(k), "rolled key is not legacy: " + k);
          check(perRoll.add(k), "no duplicate stat_key within single roll: " + k);
          check(v > 0.0, "rolled value strictly positive for " + k + ": " + v);
          observed.add(k);
          if ("AttackSpeed".equals(k)) {
            check(v <= 0.0700 + EPS, "AttackSpeed <= 0.0700, got " + v);
          } else if ("CriticalDamageRate".equals(k)) {
            check(v <= 0.0800 + EPS, "CriticalDamageRate <= 0.0800, got " + v);
          } else if ("DamagePlusRate".equals(k)) {
            check(v <= 0.0700 + EPS, "DamagePlusRate <= 0.0700, got " + v);
          }
        }
      }
    }
    check(observed.equals(EXPECTED_NATIVE_KEYS), "all 8 native stat keys observed in sampling");

    // End-to-end StageCombatPowerCalculator verification with rolled LEGEND options & max float ratios
    try (Database db = openTestDb(dbFile)) {
      seedBaseTables(db);
      L011SoulEquipSetStore.ensureSchema(db);
      L011SoulBonusCache.invalidateAll();

      PlayerStatusCalculator statusCalc = new PlayerStatusCalculator(db, resRoot.toString());
      StageCombatPowerCalculator cpCalc = new StageCombatPowerCalculator(db);
      EquipmentSnapshot emptyEquip = new EquipmentSnapshot(OWNER_ID, List.of(), "empty-v1");

      Map<String, Double> baseStats = statusCalc.calculate(CLASS_CODE, CHAR_LEVEL, emptyEquip).values();
      float cpBase = cpCalc.calculateAuthoritative(CLASS_CODE, CHAR_LEVEL, baseStats);
      check(cpBase > 0.0f, "baseline combat power positive");

      L011SoulOptionStore.identifyAndPersistOptions(db, OWNER_ID, 1001L, "LEGEND", new Random(77L));
      L011SoulEquipSetStore.upsertSoulOption(db, OWNER_ID, 1002L, 0, "AttackSpeed", 0.0700, true);
      L011SoulEquipSetStore.upsertSoulOption(db, OWNER_ID, 1002L, 1, "CriticalDamageRate", 0.0800, true);
      L011SoulEquipSetStore.upsertSoulOption(db, OWNER_ID, 1002L, 2, "DamagePlusRate", 0.0700, true);
      L011SoulEquipSetStore.equipSoul(db, OWNER_ID, 0, 0, 1001L, 2, 6);
      L011SoulEquipSetStore.equipSoul(db, OWNER_ID, 0, 1, 1002L, 2, 6);

      Map<String, Double> soulBonuses = L011SoulPassiveBonusEngine.bonuses(db, OWNER_ID);
      Map<String, Double> merged = L011SoulPassiveBonusEngine.applyBonuses(baseStats, soulBonuses);
      float cpAfter = cpCalc.calculateAuthoritative(CLASS_CODE, CHAR_LEVEL, merged);
      StageCombatPowerCalculator.Breakdown bd = cpCalc.calculateBreakdown(CLASS_CODE, CHAR_LEVEL, merged);
      check(cpAfter > cpBase, "soul options produce smooth positive combat power growth");
      check(!bd.clamped(), "combat power is not clamped");
      check(bd.attackSpeedFactor() < 2.0, "AttackSpeed factor stays in realistic multiplier range: " + bd.attackSpeedFactor());
    }
  }

  private static void testBoundsDedupDeactivateAndCacheInvalidation(Path dbFile) throws Exception {
    try (Database db = openTestDb(dbFile)) {
      seedBaseTables(db);
      L011SoulEquipSetStore.ensureSchema(db);
      L011SoulBonusCache.invalidateAll();

      // 1. optionIndex bounds: -1 and 3 must throw IllegalArgumentException
      rejectsIllegalArg(
          () -> L011SoulEquipSetStore.upsertSoulOption(db, OWNER_ID, 1001L, -1, "AttackPower", 10.0, true),
          "upsertSoulOption optionIndex=-1");
      rejectsIllegalArg(
          () -> L011SoulEquipSetStore.upsertSoulOption(db, OWNER_ID, 1001L, 3, "AttackPower", 10.0, true),
          "upsertSoulOption optionIndex=3");

      // 2. saveOptions duplicate stat_key rejected without altering existing rows
      try (Connection conn = db.open()) {
        L011SoulOptionStore.saveOptions(
            conn,
            OWNER_ID,
            1001L,
            List.of(new L011SoulOptionStore.SoulOption(0, "AttackPower", 25.0)));
        rejectsIllegalArg(
            () ->
                L011SoulOptionStore.saveOptions(
                    conn,
                    OWNER_ID,
                    1001L,
                    List.of(
                        new L011SoulOptionStore.SoulOption(0, "AttackPower", 30.0),
                        new L011SoulOptionStore.SoulOption(1, " AttackPower ", 40.0))),
            "saveOptions duplicate stat_key with whitespace");
        List<L011SoulOptionStore.SoulOption> intact =
            L011SoulOptionStore.loadOptions(conn, OWNER_ID, 1001L);
        check(
            intact.size() == 1 && intact.getFirst().statValue() == 25.0,
            "rejected saveOptions leaves existing rows intact");
      }

      // 3. upsertSoulOption duplicate stat_key at different option_index rejected & rolled back
      long revBefore = scalar(db, "SELECT revision FROM p3_status_revision WHERE character_id=101");
      rejectsIllegalArg(
          () -> L011SoulEquipSetStore.upsertSoulOption(db, OWNER_ID, 1001L, 1, "AttackPower", 99.0, true),
          "upsertSoulOption duplicate stat_key at index 1");
      check(
          scalar(db, "SELECT revision FROM p3_status_revision WHERE character_id=101") == revBefore,
          "rejected upsertSoulOption rolled back revision");
      check(
          L011SoulOptionStore.loadOptions(db, OWNER_ID, 1001L).size() == 1,
          "rejected upsertSoulOption inserted no row");

      // 4. active=false hides option from loadOptions and L011SoulPassiveBonusEngine.bonuses
      L011SoulEquipSetStore.equipSoul(db, OWNER_ID, 0, 0, 1001L, 2, 6);
      L011SoulEquipSetStore.upsertSoulOption(db, OWNER_ID, 1001L, 1, "DamagePlusRate", 0.03, true);
      checkApprox(
          L011SoulPassiveBonusEngine.bonuses(db, OWNER_ID).getOrDefault("DamagePlusRate", 0.0),
          0.03,
          "active option included in bonuses");
      L011SoulEquipSetStore.upsertSoulOption(db, OWNER_ID, 1001L, 1, "DamagePlusRate", 0.03, false);
      check(
          L011SoulOptionStore.loadOptions(db, OWNER_ID, 1001L).size() == 1,
          "inactive option excluded from loadOptions");
      checkApprox(
          L011SoulPassiveBonusEngine.bonuses(db, OWNER_ID).getOrDefault("DamagePlusRate", 0.0),
          0.0,
          "inactive option excluded from L011SoulPassiveBonusEngine.bonuses");

      // 5. identifyAndPersistOptions(db, ...) invalidates L011SoulBonusCache
      L011SoulEquipSetStore.equipSoul(db, OWNER_ID, 0, 1, 1002L, 2, 6);
      L011SoulPassiveBonusEngine.bonuses(db, OWNER_ID); // populate cache
      long missesBefore = L011SoulBonusCache.misses();
      List<L011SoulOptionStore.SoulOption> identified =
          L011SoulOptionStore.identifyAndPersistOptions(db, OWNER_ID, 1002L, "LOW", new Random(5L));
      check(identified.size() == 1, "identified 1 LOW option on equipped soul 1002");
      Map<String, Double> refreshed = L011SoulPassiveBonusEngine.bonuses(db, OWNER_ID);
      check(
          L011SoulBonusCache.misses() == missesBefore + 1,
          "identifyAndPersistOptions invalidated L011SoulBonusCache");
      check(
          refreshed.equals(L011SoulPassiveBonusEngine.computeUncachedBonuses(db, OWNER_ID)),
          "refreshed bonuses match DB truth after identifyAndPersistOptions");
    }
  }

  private static String pickUnusedKey(List<L011SoulOptionStore.SoulOption> existing, int skipIdx) {
    Set<String> used = new HashSet<>();
    for (int i = 0; i < existing.size(); i++) {
      if (i != skipIdx) {
        used.add(existing.get(i).statKey());
      }
    }
    for (String key : EXPECTED_NATIVE_KEYS) {
      if (!used.contains(key)) {
        return key;
      }
    }
    throw new IllegalStateException("No unused native key found");
  }

  private static Database openTestDb(Path dbFile) {
    return new Database(dbFile.toString(), new SoloBalance(true, 0, 0, 0, 1, 1, 0));
  }

  private static void seedBaseTables(Database db) throws Exception {
    execSql(
        db,
        "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT, BaseStatusId TEXT)",
        "CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)",
        "CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT PRIMARY KEY, value REAL NOT NULL)",
        "CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INTEGER PRIMARY KEY, required_rating REAL NOT NULL)",
        "CREATE TABLE IF NOT EXISTS SoulInfo(Id TEXT PRIMARY KEY, Grade TEXT, SeriesKey TEXT, SetId TEXT)");
    db.applySchema();
    execSql(
        db,
        "CREATE TABLE IF NOT EXISTS account(id INTEGER PRIMARY KEY, login TEXT UNIQUE NOT NULL)",
        "CREATE TABLE IF NOT EXISTS game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
            + " name TEXT UNIQUE NOT NULL, class_id INTEGER NOT NULL DEFAULT 1,"
            + " level INTEGER NOT NULL DEFAULT 60, gold INTEGER NOT NULL DEFAULT 10000)",
        "CREATE TABLE IF NOT EXISTS p3_status_revision(character_id INTEGER PRIMARY KEY, revision INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS p4_account_collection(account_id INTEGER NOT NULL, category TEXT NOT NULL,"
            + " collection_id TEXT NOT NULL, PRIMARY KEY(account_id,category,collection_id))",
        "CREATE TABLE IF NOT EXISTS p4_selected_title(character_id INTEGER NOT NULL, title_id TEXT NOT NULL,"
            + " slot INTEGER NOT NULL DEFAULT 0, expires_at INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(character_id,slot))",
        "CREATE TABLE IF NOT EXISTS quest_title_definition(title_id TEXT PRIMARY KEY, definition_xml TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS character_quest_title(oid INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " character_id INTEGER NOT NULL, title_id TEXT NOT NULL, source_quest TEXT NOT NULL,"
            + " UNIQUE(character_id,title_id))",
        "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER NOT NULL,"
            + " status_key TEXT NOT NULL, value INTEGER NOT NULL DEFAULT 0,"
            + " PRIMARY KEY(character_id,status_key))",
        "CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY, vip_point INTEGER NOT NULL DEFAULT 0, membership_expire TEXT)",
        "CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER PRIMARY KEY, min_point INTEGER NOT NULL DEFAULT 0, tier TEXT NOT NULL DEFAULT 'BRONZE', sub INTEGER NOT NULL DEFAULT 1)",
        "CREATE TABLE IF NOT EXISTS vip_effect_status(vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)");
    Phase9Endgame.install(db);
    execSql(
        db,
        "INSERT INTO account(id,login) VALUES(1,'acc1')",
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES(101,1,0,'HeroA',1,60,50000)",
        "INSERT OR REPLACE INTO p3_status_revision(character_id,revision) VALUES(101,1)",
        "INSERT OR REPLACE INTO account_vip(account_id,vip_point,membership_expire) VALUES(1,0,NULL)",
        "INSERT OR REPLACE INTO vip_level_rule(level,min_point,tier,sub) VALUES(1,0,'BRONZE',1)",
        "INSERT INTO ClassInfo VALUES(1,1,'WARRIOR','AttackPower')",
        "INSERT INTO DefaultStatusData VALUES"
            + " (1,'AttackPower','Int','(0,9999999)'),"
            + " (2,'MagicAttackPower','Int','(0,9999999)'),"
            + " (3,'MaxHp','Int','(0,9999999)'),"
            + " (4,'MaxMp','Int','(0,9999999)'),"
            + " (5,'HitRating','Int','(0,9999999)'),"
            + " (6,'EvadeRating','Int','(0,9999999)'),"
            + " (7,'HpRegenerateSpeed','Float','(0,999999)'),"
            + " (8,'MpRegenerateSpeed','Float','(0,999999)'),"
            + " (9,'Armor','Int','(0,9999999)'),"
            + " (10,'MoveSpeed','Float','(0,10)'),"
            + " (11,'AttackSpeed','Float','(0,10)'),"
            + " (12,'RiseSpeed','Float','(0,10)'),"
            + " (13,'HitRecoverySpeed','Float','(0,10)'),"
            + " (14,'Resist_Fire','Float','(-1000,1000)'),"
            + " (15,'Resist_Ice','Float','(-1000,1000)'),"
            + " (16,'Resist_Poison','Float','(-1000,1000)'),"
            + " (17,'Resist_Elec','Float','(-1000,1000)'),"
            + " (18,'Resist_Dark','Float','(-1000,1000)'),"
            + " (19,'CriticalRating','Int','(0,9999999)'),"
            + " (20,'EvadeCriticalRating','Int','(0,9999999)'),"
            + " (21,'DamageFloatingRange','Float','(0,1)'),"
            + " (22,'MaxAp','Int','(0,9999999)'),"
            + " (23,'ApRegenerateSpeed','Float','(0,999999)'),"
            + " (24,'CriticalDamageRate','Float','(0,100)'),"
            + " (25,'CriticalDamageRatePlusToMonster','Float','(0,100)'),"
            + " (26,'CriticalBonusRate','Float','(0,10)'),"
            + " (27,'DamagePlusRate','Float','(-10,100)'),"
            + " (28,'DamagePlus','Float','(0,9999999)'),"
            + " (29,'DamageMinusRate','Float','(-10,10)'),"
            + " (30,'DamageMinus','Float','(0,9999999)'),"
            + " (31,'TierAttackPower','Float','(0,9999999)')",
        "INSERT INTO stage_combat_power_setting VALUES"
            + " ('percent',100.0),('primary_step',20.0),('primary_linear',0.0005),"
            + " ('primary_step_bonus',0.03),('attack_factor',1.0),"
            + " ('critical_BaseProbability',1.0),('critical_DeltaPerValueDiff',1.0),"
            + " ('critical_Min',0.0),('critical_Max',6.0)",
        "INSERT INTO stage_combat_power_critical_requirement VALUES(60,1800.0)",
        "INSERT INTO SoulInfo VALUES"
            + " ('Soul_Fire_Alpha','RARE','SERIES_FIRE','SET_ELEMENTAL'),"
            + " ('Soul_Ice_Alpha','LEGEND','SERIES_ICE','SET_ELEMENTAL')",
        "INSERT INTO p9_souls(oid,owner,kind,identified,equipped,lvl) VALUES"
            + " (1001,101,'Soul_Fire_Alpha',1,0,0),"
            + " (1002,101,'Soul_Ice_Alpha',1,0,0)");
  }

  private static Path prepareMinimalResources(Path resRoot) throws Exception {
    Path formulaDir = Files.createDirectories(resRoot.resolve("Common/Script/Formula"));
    Path dbDir = Files.createDirectories(resRoot.resolve("Common/Database"));
    Path repoFormulaDir = Path.of("resource-minimal/Common/Script/Formula").toAbsolutePath().normalize();
    if (!Files.isDirectory(repoFormulaDir)) {
      repoFormulaDir = Path.of("../resource-minimal/Common/Script/Formula").toAbsolutePath().normalize();
    }
    try (var stream = Files.list(repoFormulaDir)) {
      for (Path src : stream.toList()) {
        if (Files.isRegularFile(src)) {
          Files.copy(src, formulaDir.resolve(src.getFileName()));
        }
      }
    }
    Files.writeString(
        dbDir.resolve("PetCollectionInfo_CN.xml"),
        "<allm><Collections></Collections></allm>");
    return resRoot;
  }

  private static Set<String> tableColumnsLower(Database db, String table) throws Exception {
    Set<String> cols = new HashSet<>();
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rs.next()) {
        cols.add(rs.getString(2).toLowerCase());
      }
    }
    return cols;
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "missing scalar row for " + sql);
      return rs.getLong(1);
    }
  }

  private static void execSql(Database db, String... sqls) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      for (String sql : sqls) {
        st.execute(sql);
      }
    }
  }

  private static void deleteRecursive(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    }
  }
}
