// 【模块职责】回归验证 Loop G09 限时/永久称号生命周期、战力投影边界安全与创角/重登快照数据库投影。
// 【上游入口与下游输出】独立运行于临时 SQLite 库，验证 TitleSelection、StageCombatPowerCalculator 与 RoleSnapshotProjector。
// 【线程模型与不变量】单线程隔离临时库，不修改生产存档，结束后自动清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建后用 javac + java 直接执行，全项 PASS 方可交付。

import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.QuestAuxiliaryDao;
import org.jfzr.data.dao.VipEffectsDao;
import org.jfzr.feature.Phase3Gear;
import org.jfzr.feature.TitleSelection;
import org.jfzr.game.GameContext;
import org.jfzr.game.StageCombatPowerCalculator;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.RolePartialNativeCodec;
import org.jfzr.protocol.RoleProtocolDefaults;
import org.jfzr.protocol.RoleSnapshotProjector;

public final class LoopG09TitleSnapshotCombatPowerRegression {
  private static void check(boolean condition, String detail) {
    if (!condition) {
      throw new AssertionError("FAILED: " + detail);
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rows = st.executeQuery(sql)) {
      return rows.next() ? rows.getLong(1) : -1L;
    }
  }

  private static Database openSoloDb(Path dbPath) {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.phase4.enabled", "true");
    return new Database(dbPath.toString(), SoloBalance.from(props));
  }

  private static Database openNonSoloDb(Path dbPath) {
    return new Database(dbPath.toString(), SoloBalance.VANILLA);
  }

  private static void seedTitleSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, delete_at TEXT)");
    exec(db, "INSERT INTO game_character(id, delete_at) VALUES(1, NULL),(2, NULL)");
    exec(
        db,
        "CREATE TABLE quest_title_definition(title_id TEXT PRIMARY KEY, definition_xml TEXT NOT NULL)");
    exec(
        db,
        "CREATE TABLE character_quest_title("
            + "oid INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL,"
            + "title_id TEXT NOT NULL,"
            + "source_quest TEXT NOT NULL,"
            + "UNIQUE(character_id, title_id))");
    exec(
        db,
        "CREATE TABLE p4_selected_title("
            + "character_id INTEGER NOT NULL,"
            + "slot INTEGER NOT NULL CHECK(slot BETWEEN 0 AND 4),"
            + "oid INTEGER NOT NULL REFERENCES character_quest_title(oid) ON DELETE CASCADE,"
            + "PRIMARY KEY(character_id, slot),"
            + "UNIQUE(character_id, oid))");
    exec(
        db,
        "CREATE TABLE TitleSubGroupInfo(row_id INT, Id TEXT, TitleList TEXT, src_file TEXT)");
    exec(
        db,
        "CREATE TABLE TitleGroupInfo(row_id INT, Id TEXT, TitleSubGroupList TEXT, src_file TEXT)");
    exec(
        db,
        "INSERT INTO TitleSubGroupInfo VALUES(1,'SG_1','Title_Perm|Title_Timed|Title_Other','Title/TitleSubGroupInfo_CN.xml')");
    exec(
        db,
        "INSERT INTO TitleGroupInfo VALUES(1,'G_1','SG_1','Title/TitleGroupInfo_CN.xml')");
    exec(
        db,
        "INSERT INTO quest_title_definition VALUES('Title_Perm',"
            + "'<item><Status type=\"associative_array\">"
            + "<item type=\"pair\"><key value=\"AttackPower\"/><value value=\"120\"/></item>"
            + "<item type=\"pair\"><key value=\"Strength\"/><value value=\"25\"/></item>"
            + "</Status></item>')");
    exec(
        db,
        "INSERT INTO quest_title_definition VALUES('Title_Timed',"
            + "'<item><EventOptionList type=\"array\">"
            + "<item type=\"wstring\" value=\"Rare_Drop_05\"/></EventOptionList>"
            + "<PeriodOption><Days value=\"3\"/>"
            + "<Status type=\"associative_array\">"
            + "<item type=\"pair\"><key value=\"AttackPower\"/><value value=\"80\"/></item>"
            + "<item type=\"pair\"><key value=\"CriticalRating\"/><value value=\"50\"/></item>"
            + "</Status></PeriodOption>"
            + "<Status type=\"associative_array\">"
            + "<item type=\"pair\"><key value=\"AttackPower\"/><value value=\"20\"/></item>"
            + "</Status></item>')");
    exec(
        db,
        "INSERT INTO quest_title_definition VALUES('Title_Other',"
            + "'<item><Status type=\"associative_array\">"
            + "<item type=\"pair\"><key value=\"AttackPower\"/><value value=\"50\"/></item>"
            + "</Status></item>')");
    exec(
        db,
        "INSERT INTO character_quest_title(character_id, title_id, source_quest) VALUES"
            + "(1, 'Title_Perm', 'Q1'),"
            + "(1, 'Title_Timed', 'Q2'),"
            + "(2, 'Title_Other', 'Q3')");
    try (Connection conn = db.open()) {
      QuestAuxiliaryDao.ensureExtSchema(conn);
    }
  }

  private static void testTitleLifecycleAndRenewal(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("title-lifecycle.db");
    long baseNow = 1_750_000_000L;
    long timedExpiry = baseNow + 3600L;

    try (Database db = openSoloDb(dbPath)) {
      seedTitleSchema(db);
      exec(
          db,
          "INSERT INTO character_quest_title_meta(character_id, title_id, event_options, expires_at)"
              + " VALUES(1, 'Title_Timed', 'Rare_Drop_05', "
              + timedExpiry
              + ")");

      // 1. Equip permanent + active timed title and verify bonus aggregation.
      TitleSelection.setAt(db, 1L, 0, "Title_Perm", baseNow);
      TitleSelection.setAt(db, 1L, 1, "Title_Timed", baseNow);
      var bonusesBefore = TitleSelection.bonusesAt(db, 1L, baseNow + 100L);
      check(
          Double.compare(bonusesBefore.get("AttackPower"), 220.0) == 0
              && Double.compare(bonusesBefore.get("Strength"), 25.0) == 0
              && Double.compare(bonusesBefore.get("CriticalRating"), 50.0) == 0,
          "permanent + active timed title bonuses should sum native Status + PeriodOption.Status");

      // 2. Ownership & mutual exclusion checks.
      boolean crossOwnerRejected = false;
      try {
        TitleSelection.setAt(db, 1L, 2, "Title_Other", baseNow);
      } catch (IllegalArgumentException expected) {
        crossOwnerRejected = true;
      }
      check(crossOwnerRejected, "equipping another character's title must be rejected");

      TitleSelection.setAt(db, 1L, 3, "Title_Perm", baseNow);
      var moved = TitleSelection.selectedAt(db, 1L, baseNow);
      check(
          moved.size() == 2 && moved.get(0).slot() == 1 && moved.get(1).slot() == 3,
          "moving Title_Perm to slot 3 must remove it from slot 0 (mutual exclusion)");

      // 3. Auto-unequip on expiration: expired timed title must be deleted from p4_selected_title
      //    and contribute zero bonuses.
      var summaryAfterExpiry = TitleSelection.bonusSummary(db, 1L, timedExpiry);
      check(
          summaryAfterExpiry.expiredUnequipped().equals(List.of("Title_Timed"))
              && summaryAfterExpiry.equipped().size() == 1
              && summaryAfterExpiry.equipped().get(0).id().equals("Title_Perm")
              && Double.compare(summaryAfterExpiry.totalBonuses().get("AttackPower"), 120.0) == 0
              && !summaryAfterExpiry.totalBonuses().containsKey("CriticalRating"),
          "expired timed title must auto-unequip and stop granting bonuses");
      check(
          queryLong(db, "SELECT count(*) FROM p4_selected_title WHERE character_id=1") == 1L,
          "expired slot must be deleted from p4_selected_title");

      // 4. Attempting to equip an expired title must be rejected.
      boolean expiredEquipRejected = false;
      try {
        TitleSelection.setAt(db, 1L, 1, "Title_Timed", timedExpiry + 10L);
      } catch (IllegalArgumentException expected) {
        expiredEquipRejected = true;
      }
      check(expiredEquipRejected, "equipping an expired title must be rejected");

      // 5. Renewal stacking rules:
      //    (a) Renewing expired timed title restarts from now.
      long renewedAfterExpiry =
          TitleSelection.renewAt(db, 1L, "Title_Timed", 1000L, timedExpiry + 500L);
      check(
          renewedAfterExpiry == timedExpiry + 1500L,
          "renewing expired title must start from nowEpochSec");
      //    (b) Renewing active timed title stacks on existing expiry.
      long stacked = TitleSelection.renewAt(db, 1L, "Title_Timed", 2000L, timedExpiry + 600L);
      check(
          stacked == timedExpiry + 3500L,
          "renewing active timed title must stack on existing expires_at");
      //    (c) Now re-equipping renewed title succeeds.
      TitleSelection.setAt(db, 1L, 1, "Title_Timed", timedExpiry + 600L);
      check(
          TitleSelection.selectedAt(db, 1L, timedExpiry + 600L).size() == 2,
          "renewed title must be equippable again");
      //    (d) Permanent title never downgrades to timed.
      long permRenew = TitleSelection.renewAt(db, 1L, "Title_Perm", 600L, timedExpiry + 600L);
      check(permRenew == 0L, "permanent title must remain permanent after renew");
      //    (e) Overflow clamp on huge duration.
      long clamped =
          TitleSelection.renewAt(db, 1L, "Title_Timed", Long.MAX_VALUE, timedExpiry + 600L);
      check(clamped == Long.MAX_VALUE, "renewal addition must clamp instead of overflowing");
      //    (f) Upgrading timed title to permanent with duration=0.
      long upgraded = TitleSelection.renewAt(db, 1L, "Title_Timed", 0L, timedExpiry + 600L);
      check(upgraded == 0L, "duration=0 renewal must upgrade timed title to permanent");
    }
    System.out.println("PASS title lifecycle: expiry, auto-unequip, renewal stacking, mutual exclusion, bonuses");
  }

  private static void testRenewalGuardsAndMissingMetaTimedTitle(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("title-guards-missing-meta.db");
    long baseNow = 1_755_000_000L;

    try (Database db = openSoloDb(dbPath)) {
      seedTitleSchema(db);
      exec(
          db,
          "INSERT INTO quest_title_definition VALUES('Title_EmptyPeriod',"
              + "'<item><PeriodOption/><Status type=\"associative_array\">"
              + "<item type=\"pair\"><key value=\"AttackPower\"/><value value=\"10\"/></item>"
              + "</Status></item>')");
      exec(db, "INSERT INTO game_character(id, delete_at) VALUES(3, '2026-01-01 00:00:00')");
      exec(
          db,
          "INSERT INTO character_quest_title(character_id, title_id, source_quest) VALUES"
              + "(1, 'Title_EmptyPeriod', 'Q4'),"
              + "(3, 'Title_Perm', 'Q5'),"
              + "(3, 'Title_Timed', 'Q6')");
      exec(
          db,
          "INSERT INTO character_quest_title_meta(character_id, title_id, event_options, expires_at)"
              + " VALUES(3, 'Title_Timed', 'Rare_Drop_05', "
              + (baseNow + 7200L)
              + ")");

      // 1. Soft-deleted character is rejected by isOwnedActiveAt and renewAt.
      check(
          !TitleSelection.isOwnedActiveAt(db, 3L, "Title_Perm", baseNow),
          "deleted character must not be reported as owning active permanent title");
      check(
          !TitleSelection.isOwnedActiveAt(db, 3L, "Title_Timed", baseNow),
          "deleted character must not be reported as owning active timed title");
      boolean deletedRenewRejected = false;
      try {
        TitleSelection.renewAt(db, 3L, "Title_Timed", 1000L, baseNow);
      } catch (IllegalArgumentException expected) {
        deletedRenewRejected = true;
      }
      check(deletedRenewRejected, "renewAt must reject soft-deleted character");
      check(
          queryLong(
                  db,
                  "SELECT expires_at FROM character_quest_title_meta"
                      + " WHERE character_id=3 AND title_id='Title_Timed'")
              == baseNow + 7200L,
          "rejected renewAt for deleted character must not mutate meta");

      // 2. Relative-duration timed title with missing meta row must NOT be treated as permanent.
      check(
          !TitleSelection.isOwnedActiveAt(db, 1L, "Title_Timed", baseNow),
          "missing-meta relative timed title must be inactive/expired, not permanent");
      boolean missingMetaEquipRejected = false;
      try {
        TitleSelection.setAt(db, 1L, 1, "Title_Timed", baseNow);
      } catch (IllegalArgumentException expected) {
        missingMetaEquipRejected = true;
      }
      check(missingMetaEquipRejected, "equipping missing-meta relative timed title must fail");
      long recoveredExpiry = TitleSelection.renewAt(db, 1L, "Title_Timed", 3600L, baseNow);
      check(
          recoveredExpiry == baseNow + 3600L,
          "renewAt on missing-meta relative timed title must initialize now + duration");
      check(
          TitleSelection.isOwnedActiveAt(db, 1L, "Title_Timed", baseNow),
          "renewed relative timed title must become active");
      TitleSelection.setAt(db, 1L, 1, "Title_Timed", baseNow);

      // 3. Explicit duration=0 upgrade on missing-meta relative timed title still upgrades to permanent.
      exec(
          db,
          "DELETE FROM character_quest_title_meta WHERE character_id=1 AND title_id='Title_Timed'");
      check(
          !TitleSelection.isOwnedActiveAt(db, 1L, "Title_Timed", baseNow),
          "after removing meta row, relative timed title must again be inactive");
      long explicitPerm = TitleSelection.renewAt(db, 1L, "Title_Timed", 0L, baseNow);
      check(explicitPerm == 0L, "duration=0 renewal must still upgrade missing-meta timed title to permanent");
      check(
          TitleSelection.isOwnedActiveAt(db, 1L, "Title_Timed", baseNow + 999_999L),
          "upgraded title must remain permanently active");

      // 4. Empty <PeriodOption/> title without meta row remains permanent.
      check(
          TitleSelection.isOwnedActiveAt(db, 1L, "Title_EmptyPeriod", baseNow),
          "empty PeriodOption title must be treated as permanent");
      long emptyPeriodRenew = TitleSelection.renewAt(db, 1L, "Title_EmptyPeriod", 600L, baseNow);
      check(emptyPeriodRenew == 0L, "empty PeriodOption permanent title must never downgrade");
    }

    // 5. Non-solo mode rejects renewAt without writing to DB.
    try (Database nonSoloDb = openNonSoloDb(dbPath)) {
      exec(
          nonSoloDb,
          "DELETE FROM character_quest_title_meta WHERE character_id=1 AND title_id='Title_Timed'");
      boolean nonSoloRejected = false;
      try {
        TitleSelection.renewAt(nonSoloDb, 1L, "Title_Timed", 1000L, baseNow);
      } catch (IllegalArgumentException expected) {
        nonSoloRejected = true;
      }
      check(nonSoloRejected, "renewAt must reject when solo mode is disabled");
      check(
          queryLong(
                  nonSoloDb,
                  "SELECT count(*) FROM character_quest_title_meta"
                      + " WHERE character_id=1 AND title_id='Title_Timed'")
              == 0L,
          "rejected non-solo renewAt must not write meta row");
    }
    System.out.println("PASS title guards & missing-meta timed title: solo guard, deleted owner, missing meta recovery, empty PeriodOption");
  }

  private static void testCombatPowerPrecisionAndBounds(Path tempDir) throws Exception {
    // Part A: Missing tables fallback (empty DB)
    Path emptyDbPath = tempDir.resolve("cp-empty.db");
    try (Database emptyDb = openSoloDb(emptyDbPath)) {
      var calc = new StageCombatPowerCalculator(emptyDb);
      var bd =
          calc.calculateBreakdown(
              "BRAND_NEW_CLASS",
              99,
              Map.of(
                  "AttackPower", 1000.0,
                  "AttackSpeed", 1.0,
                  "CriticalRating", 1000.0,
                  "CriticalDamageRate", 1.5,
                  "DamagePlusRate", 0.2));
      check(
          bd.usedFallback() && Float.isFinite(bd.totalCombatPower()) && bd.totalCombatPower() > 0.0F,
          "missing tables + new class must fall back safely without throwing");
      check(calc.calculate("BRAND_NEW_CLASS", 99, null) == 0.0F, "null stats must yield 0");
      check(calc.calculate("BRAND_NEW_CLASS", 99, Map.of()) == 0.0F, "empty gear stats must yield 0");
    }

    // Part B: Full native tables parity + high-tier overflow safety
    Path fullDbPath = tempDir.resolve("cp-full.db");
    try (Database db = openSoloDb(fullDbPath)) {
      exec(
          db,
          "CREATE TABLE stage_combat_power_setting(key TEXT PRIMARY KEY, value REAL NOT NULL)");
      exec(
          db,
          "INSERT INTO stage_combat_power_setting VALUES"
              + "('percent',100.0),('primary_step',20.0),('primary_linear',0.0005),"
              + "('primary_step_bonus',0.03),('attack_factor',1.0),"
              + "('critical_BaseProbability',1.0),('critical_DeltaPerValueDiff',1.0),"
              + "('critical_Min',0.0),('critical_Max',6.0)");
      exec(db, "CREATE TABLE ClassInfo(row_id INT, Id TEXT, BaseStatusId TEXT)");
      exec(db, "INSERT INTO ClassInfo VALUES(1, 'WARRIOR', 'Strength')");
      exec(
          db,
          "CREATE TABLE stage_combat_power_critical_requirement(level INTEGER PRIMARY KEY, required_rating REAL NOT NULL)");
      exec(
          db,
          "INSERT INTO stage_combat_power_critical_requirement VALUES(1, 1000.0),(70, 2200.0)");

      var calc = new StageCombatPowerCalculator(db);
      Map<String, Double> normalStats =
          Map.of(
              "AttackPower", 10000.0,
              "Strength", 100.0,
              "AttackSpeed", 1.2,
              "CriticalRating", 2200.0,
              "CriticalBonusRate", 0.1,
              "CriticalDamageRate", 1.5,
              "CriticalDamageRatePlusToMonster", 0.2,
              "DamagePlusRate", 0.25);
      var normal = calc.calculateBreakdown("WARRIOR", 70, normalStats);
      // Hand-calculated native formula:
      // baseAttack = 10000
      // primaryStepBonus = floor(100/20)*0.03 + 100*0.0005 = 0.15 + 0.05 = 0.20
      // primaryAdjustedAttack = 10000 + floor(0.20*10000) = 12000
      // critBase = 1.0 + (2200-2200)/2200*1.0 = 1.0; scaledCritProb = (1.0+0.1)*100 = 110
      // combinedCritDmg = (1.5+0.2)*100 = 170
      // expectedCrit = (170 - 100)*110/100 + 100 = 177.0
      // damageFactor = (25 + 100)/100 = 1.25
      // total = 177.0 * 12000 * 1.2 / 100 * 1.25 = 31860.0
      check(!normal.usedFallback() && !normal.clamped(), "normal tier should not use fallback/clamp");
      check(
          Math.abs(normal.totalCombatPower() - 31860.0F) < 0.01F,
          "normal native formula parity expected 31860.0, got " + normal.totalCombatPower());

      // Out-of-range level (e.g. level 95 above max 70) clamps to nearest level 70.
      var overLevel = calc.calculateBreakdown("WARRIOR", 95, normalStats);
      check(
          overLevel.usedFallback()
              && Math.abs(overLevel.totalCombatPower() - normal.totalCombatPower()) < 0.01F,
          "over-cap level must clamp to max critical requirement level");

      // High enhancement / high attack tier that previously overflowed signed 32-bit int to negative!
      Map<String, Double> highTier =
          Map.of(
              "AttackPower", 1_500_000_000.0,
              "Strength", 10_000.0,
              "AttackSpeed", 2.0,
              "CriticalRating", 50_000.0,
              "CriticalDamageRate", 3.0,
              "DamagePlusRate", 5.0);
      var highBd = calc.calculateBreakdown("WARRIOR", 70, highTier);
      check(
          Float.isFinite(highBd.totalCombatPower())
              && highBd.totalCombatPower() > 1.0e10F
              && highBd.primaryAdjustedAttack() > 1.5e9,
          "high-tier enhancement must not overflow int to negative");

      // Extreme overflow clamps cleanly to Float.MAX_VALUE.
      Map<String, Double> extreme =
          Map.of(
              "AttackPower", 1.0e35,
              "Strength", 1.0e6,
              "AttackSpeed", 100.0,
              "CriticalDamageRate", 100.0,
              "DamagePlusRate", 100.0);
      var extremeBd = calc.calculateBreakdown("WARRIOR", 70, extreme);
      check(
          extremeBd.clamped() && extremeBd.totalCombatPower() == Float.MAX_VALUE,
          "extreme overflow must clamp to Float.MAX_VALUE");

      // NaN / negative stats do not poison combat power.
      var dirty = new HashMap<String, Double>();
      dirty.put("AttackPower", Double.NaN);
      dirty.put("Strength", Double.POSITIVE_INFINITY);
      dirty.put("AttackSpeed", -5.0);
      dirty.put("DamagePlusRate", Double.NEGATIVE_INFINITY);
      check(calc.calculate("WARRIOR", 70, dirty) == 0.0F, "NaN/Inf/negative stats must not produce NaN");
    }
    testCombatPowerFallbackKeySetAndCritCurve(tempDir);
    System.out.println("PASS combat power: native parity, missing tables, new class, level clamp, no-overflow");
  }

  private static void testCombatPowerFallbackKeySetAndCritCurve(Path tempDir) throws Exception {
    // Missing attack_factor + 2 extra unrelated keys + dirty rows must still report usedFallback = true.
    Path missingKeyDbPath = tempDir.resolve("cp-missing-key.db");
    try (Database db = openSoloDb(missingKeyDbPath)) {
      exec(db, "CREATE TABLE stage_combat_power_setting(key TEXT, value REAL)");
      exec(
          db,
          "INSERT INTO stage_combat_power_setting VALUES"
              + "('percent',100.0),('primary_step',20.0),('primary_linear',0.0005),"
              + "('primary_step_bonus',0.03),"
              + "('critical_BaseProbability',1.0),('critical_DeltaPerValueDiff',1.0),"
              + "('critical_Min',0.0),('critical_Max',6.0),"
              + "('extra_unused_1',42.0),('extra_unused_2',99.0),"
              + "(NULL,1.0),('attack_factor',9e999)");
      exec(db, "CREATE TABLE ClassInfo(row_id INT, Id TEXT, BaseStatusId TEXT)");
      exec(db, "INSERT INTO ClassInfo VALUES(1, 'WARRIOR', 'Strength')");
      exec(
          db,
          "CREATE TABLE stage_combat_power_critical_requirement(level INTEGER PRIMARY KEY, required_rating REAL NOT NULL)");
      exec(db, "INSERT INTO stage_combat_power_critical_requirement VALUES(70, 2200.0)");

      var calc = new StageCombatPowerCalculator(db);
      var bd =
          calc.calculateBreakdown(
              "WARRIOR",
              70,
              Map.of(
                  "AttackPower", 1000.0,
                  "AttackSpeed", 1.0,
                  "CriticalRating", 2200.0,
                  "CriticalDamageRate", 2.0));
      check(
          bd.usedFallback(),
          "missing attack_factor (or non-finite value) with extra keys must report usedFallback=true");
      check(
          Math.abs(bd.totalCombatPower() - 2000.0F) < 0.01F,
          "missing attack_factor should fall back to default 1.0, got " + bd.totalCombatPower());
    }

    // Missing stage_combat_power_critical_requirement table must use positive level curve [1000, 3000],
    // preventing 0-crit characters from inflating to 2x combat power.
    Path missingCritDbPath = tempDir.resolve("cp-missing-crit-table.db");
    try (Database db = openSoloDb(missingCritDbPath)) {
      exec(
          db,
          "CREATE TABLE stage_combat_power_setting(key TEXT PRIMARY KEY, value REAL NOT NULL)");
      exec(
          db,
          "INSERT INTO stage_combat_power_setting VALUES"
              + "('percent',100.0),('primary_step',20.0),('primary_linear',0.0005),"
              + "('primary_step_bonus',0.03),('attack_factor',1.0),"
              + "('critical_BaseProbability',1.0),('critical_DeltaPerValueDiff',1.0),"
              + "('critical_Min',0.0),('critical_Max',6.0)");
      exec(db, "CREATE TABLE ClassInfo(row_id INT, Id TEXT, BaseStatusId TEXT)");
      exec(db, "INSERT INTO ClassInfo VALUES(1, 'WARRIOR', 'Strength')");

      var calc = new StageCombatPowerCalculator(db);
      Map<String, Double> zeroCritStats =
          Map.of(
              "AttackPower", 1000.0,
              "AttackSpeed", 1.0,
              "CriticalRating", 0.0,
              "CriticalDamageRate", 2.0,
              "DamagePlusRate", 0.0);
      var zeroCrit = calc.calculateBreakdown("WARRIOR", 70, zeroCritStats);
      check(zeroCrit.usedFallback(), "missing critical requirement table must set usedFallback=true");
      check(
          Math.abs(zeroCrit.expectedCriticalFactor() - 100.0) < 0.001,
          "0-crit expectedCriticalFactor must be 100.0, got " + zeroCrit.expectedCriticalFactor());
      check(
          Math.abs(zeroCrit.totalCombatPower() - 1000.0F) < 0.01F,
          "0-crit totalCombatPower must be 1000.0 (not 2000.0), got " + zeroCrit.totalCombatPower());

      // Edge levels (<= 0 and > 150) clamp to [1, 150] -> [1000.0, 3000.0].
      Map<String, Double> rating1000Stats =
          Map.of(
              "AttackPower", 1000.0,
              "AttackSpeed", 1.0,
              "CriticalRating", 1000.0,
              "CriticalDamageRate", 2.0,
              "DamagePlusRate", 0.0);
      var lowLvl = calc.calculateBreakdown("WARRIOR", 0, rating1000Stats);
      var lvl1 = calc.calculateBreakdown("WARRIOR", 1, rating1000Stats);
      var highLvl = calc.calculateBreakdown("WARRIOR", 999, rating1000Stats);
      var lvl150 = calc.calculateBreakdown("WARRIOR", 150, rating1000Stats);
      check(
          Math.abs(lowLvl.expectedCriticalFactor() - 200.0) < 0.001
              && Math.abs(lowLvl.totalCombatPower() - lvl1.totalCombatPower()) < 0.01F,
          "level <= 0 must clamp to level 1 (required=1000.0)");
      check(
          Math.abs(highLvl.expectedCriticalFactor() - (100.0 + 100.0 / 3.0)) < 0.01
              && Math.abs(highLvl.totalCombatPower() - lvl150.totalCombatPower()) < 0.01F,
          "level > 150 must clamp to level 150 (required=3000.0)");

      // Empty stage_combat_power_critical_requirement table also falls back to positive curve.
      exec(
          db,
          "CREATE TABLE stage_combat_power_critical_requirement(level INTEGER PRIMARY KEY, required_rating REAL NOT NULL)");
      var emptyCritTable = calc.calculateBreakdown("WARRIOR", 70, zeroCritStats);
      check(
          emptyCritTable.usedFallback()
              && Math.abs(emptyCritTable.expectedCriticalFactor() - 100.0) < 0.001
              && Math.abs(emptyCritTable.totalCombatPower() - 1000.0F) < 0.01F,
          "empty critical requirement table must also fall back to positive curve");
    }
  }

  private static void testSnapshotProjectionAndReloginParity(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("snapshot-relogin.db");
    long now = 1_760_000_000L;
    long futureExpiry = now + 7200L;
    long pastExpiry = now - 60L;

    try (Database db = openSoloDb(dbPath)) {
      seedTitleSchema(db);
      exec(db, "CREATE TABLE quest_equip_part_enum(name TEXT PRIMARY KEY, wire_value INT)");
      exec(
          db,
          "CREATE TABLE character_quest_equip_unlock(character_id INT, equip_part TEXT, source_quest TEXT, PRIMARY KEY(character_id, equip_part))");
      exec(db, "INSERT INTO quest_equip_part_enum VALUES('DICE',19),('BELT',20)");
      exec(
          db,
          "INSERT INTO character_quest_equip_unlock VALUES(1,'DICE','Q1'),(1,'BELT','Q2')");
      exec(
          db,
          "CREATE TABLE p4_daily_mission("
              + "owner INTEGER NOT NULL, mission TEXT NOT NULL, period TEXT NOT NULL,"
              + "accepted_at INTEGER NOT NULL, claimed_at INTEGER, points INTEGER NOT NULL DEFAULT 0,"
              + "PRIMARY KEY(owner, mission, period))");
      java.time.LocalDate bizDay =
          java.time.ZonedDateTime.now(ZoneId.of("Asia/Shanghai")).minusHours(6).toLocalDate();
      long claimedToday =
          bizDay
              .atTime(8, 0)
              .atZone(ZoneId.of("Asia/Shanghai"))
              .toEpochSecond();
      exec(
          db,
          "INSERT INTO p4_daily_mission VALUES(1,'M1','"
              + bizDay
              + "',"
              + claimedToday
              + ","
              + claimedToday
              + ",3)");
      exec(
          db,
          "INSERT INTO character_quest_title_meta(character_id, title_id, event_options, expires_at)"
              + " VALUES(1, 'Title_Timed', 'Rare_Drop_05', "
              + futureExpiry
              + ")");
      TitleSelection.setAt(db, 1L, 0, "Title_Perm", now);
      TitleSelection.setAt(db, 1L, 2, "Title_Timed", now);
    }

    // Reopen fresh Database handle to simulate relogin and verify DB snapshot projection!
    try (Database reloginDb = openSoloDb(dbPath)) {
      var selectedWire = RoleSnapshotProjector.selectedTitleValuesAt(reloginDb, 1L, now);
      check(selectedWire.size() == 5, "selected titles wire list must have 5 slots");
      @SuppressWarnings("unchecked")
      Map<String, Object> slot0 = (Map<String, Object>) selectedWire.get(0).get("Value");
      @SuppressWarnings("unchecked")
      Map<String, Object> slot2 = (Map<String, Object>) selectedWire.get(2).get("Value");
      check(
          "Title_Perm".equals(slot0.get("TitleId"))
              && Long.valueOf(RoleSnapshotProjector.PERMANENT_TITLE_EXPIRATION_MICROS)
                  .equals(slot0.get("ExpirationTime")),
          "permanent title must project permanent expiration micros on relogin");
      long expectedMicros = RoleSnapshotProjector.appleMicrosFromEpochSec(futureExpiry);
      check(
          "Title_Timed".equals(slot2.get("TitleId"))
              && Long.valueOf(expectedMicros).equals(slot2.get("ExpirationTime")),
          "timed title must project real DB expiration micros on relogin");
      @SuppressWarnings("unchecked")
      List<Map<String, Object>> slot2BaseStatus = (List<Map<String, Object>>) slot2.get("Status");
      @SuppressWarnings("unchecked")
      Map<String, Object> slot2Period = (Map<String, Object>) slot2.get("PeriodOption");
      @SuppressWarnings("unchecked")
      List<Map<String, Object>> slot2PeriodStatus =
          (List<Map<String, Object>>) slot2Period.get("Status");
      check(
          slot2BaseStatus.size() == 1
              && "AttackPower".equals(slot2BaseStatus.get(0).get("Key"))
              && Double.compare(((Number) slot2BaseStatus.get(0).get("Value")).doubleValue(), 20.0)
                  == 0,
          "8002 Status must carry native baseStatus only");
      check(
          slot2PeriodStatus.size() == 2
              && Long.valueOf(expectedMicros).equals(slot2Period.get("ExpirationTime")),
          "8002 PeriodOption must carry native periodStatus and real expiration micros");

      // Wire round-trip via RolePartialNativeCodec (opcode 8002).
      byte[] encoded8002 =
          RolePartialNativeCodec.encode(
              8002,
              RoleProtocolDefaults.map(
                  "AccountId", "acc1", "PlayerId", "hero1", "SelectedTitles", selectedWire));
      var decoded8002 = RolePartialNativeCodec.decode(8002, encoded8002);
      check(decoded8002.opcode() == 8002, "opcode 8002 must round-trip cleanly");

      // 0x23b5 wire payload check for both permanent and timed active titles.
      var activeViews = RoleSnapshotProjector.activeOwnedTitleViews(reloginDb, 1L, now);
      check(activeViews.size() == 2, "activeOwnedTitleViews must return both active titles");
      DecodedActiveTitle permWire =
          decodeActiveTitlePayload(RoleSnapshotProjector.activeTitlePayload(activeViews.get(0)));
      check(
          "Title_Perm".equals(permWire.titleId())
              && "G_1".equals(permWire.group())
              && "SG_1".equals(permWire.subgroup())
              && permWire.expirationMicros()
                  == RoleSnapshotProjector.PERMANENT_TITLE_EXPIRATION_MICROS
              && permWire.periodExpirationMicros() == 0L
              && permWire.periodStatus().isEmpty()
              && Float.compare(permWire.baseStatus().get("AttackPower"), 120.0F) == 0
              && Float.compare(permWire.baseStatus().get("Strength"), 25.0F) == 0,
          "0x23b5 permanent title must encode permanent expiration, zero period expiration, and baseStatus");
      DecodedActiveTitle timedWire =
          decodeActiveTitlePayload(RoleSnapshotProjector.activeTitlePayload(activeViews.get(1)));
      check(
          "Title_Timed".equals(timedWire.titleId())
              && timedWire.expirationMicros() == expectedMicros
              && timedWire.periodExpirationMicros() == expectedMicros
              && timedWire.baseStatus().size() == 1
              && Float.compare(timedWire.baseStatus().get("AttackPower"), 20.0F) == 0
              && timedWire.periodStatus().size() == 2
              && Float.compare(timedWire.periodStatus().get("AttackPower"), 80.0F) == 0
              && Float.compare(timedWire.periodStatus().get("CriticalRating"), 50.0F) == 0,
          "0x23b5 timed title must encode real expiration micros and PeriodOption.Status");

      // Active owned titles filter excludes expired titles.
      var activeBefore = RoleSnapshotProjector.activeOwnedTitles(reloginDb, 1L, now);
      check(activeBefore.size() == 2, "both permanent and unexpired timed titles must be active");
      exec(
          reloginDb,
          "UPDATE character_quest_title_meta SET expires_at="
              + pastExpiry
              + " WHERE character_id=1 AND title_id='Title_Timed'");
      var activeAfter = RoleSnapshotProjector.activeOwnedTitles(reloginDb, 1L, now);
      check(
          activeAfter.size() == 1 && activeAfter.get(0).id().equals("Title_Perm"),
          "expired timed title must be excluded from active owned titles");

      // SelectedTitles on relogin after expiry auto-prunes slot 2.
      var selectedAfterExpiry = RoleSnapshotProjector.selectedTitleValuesAt(reloginDb, 1L, now);
      @SuppressWarnings("unchecked")
      Map<String, Object> slot2After =
          (Map<String, Object>) selectedAfterExpiry.get(2).get("Value");
      check(
          "".equals(slot2After.get("TitleId")),
          "expired timed title slot must be empty on relogin snapshot");

      // Unlocked equip slots and daily todo achievement reflect real DB values.
      var unlocked = RoleSnapshotProjector.unlockedEquipSlotList(reloginDb, 1L);
      check(unlocked.size() == 1, "unlocked equip slots must project real DB rows");
      var daily = RoleSnapshotProjector.dailyTodoAchievement(reloginDb, 1L);
      check(
          Long.valueOf(3L).equals(daily.get("DayPoint"))
              && Long.valueOf(3L).equals(daily.get("WeekPoint")),
          "daily todo achievement must project real DB claimed points");
    }
    System.out.println("PASS snapshot projection: relogin title expiry, opcode 8002 round-trip, unlocked slots, daily points");
  }

  private record DecodedActiveTitle(
      String group,
      String subgroup,
      String titleId,
      long oid,
      Map<String, Float> baseStatus,
      Map<String, Float> periodStatus,
      long periodExpirationMicros,
      long expirationMicros) {}

  private static String readWstr(PacketReader reader) {
    int codeUnits = reader.u16();
    byte[] raw = reader.bytes(codeUnits * 2);
    String decoded = new String(raw, StandardCharsets.UTF_16LE);
    return decoded.endsWith("\u0000") ? decoded.substring(0, decoded.length() - 1) : decoded;
  }

  private static Map<String, Float> readStatusMap(PacketReader reader) {
    check(reader.u16() == OpcodeHash.hash16("Status"), "expected Status fieldTag");
    check(reader.u16() == OpcodeHash.hash16("associative_array"), "expected associative_array tag");
    long count = reader.u32();
    var map = new LinkedHashMap<String, Float>();
    for (long i = 0; i < count; i++) {
      String key = readWstr(reader);
      float value = Float.intBitsToFloat((int) reader.u32());
      map.put(key, value);
    }
    return map;
  }

  private static DecodedActiveTitle decodeActiveTitlePayload(byte[] payload) {
    var reader = new PacketReader(payload);
    check(reader.u32() == 0L, "0x23b5 header u32 must be 0");
    String group = readWstr(reader);
    String subgroup = readWstr(reader);
    check(reader.u16() == OpcodeHash.hash16("Title"), "expected Title tag");
    check(reader.u16() == OpcodeHash.hash16("Apple::Title"), "expected Apple::Title tag");
    String titleId = readWstr(reader);
    long oid = reader.u64();
    Map<String, Float> baseStatus = readStatusMap(reader);
    check(reader.u16() == OpcodeHash.hash16("EventOptions"), "expected EventOptions tag");
    check(reader.u16() == OpcodeHash.hash16("array"), "expected array tag");
    check(reader.u32() == 0L, "expected empty EventOptions");
    check(reader.u16() == OpcodeHash.hash16("PeriodOption"), "expected PeriodOption tag");
    check(
        reader.u16() == OpcodeHash.hash16("Apple::Title::PeriodOptionInfo"),
        "expected PeriodOptionInfo tag");
    Map<String, Float> periodStatus = readStatusMap(reader);
    check(reader.u16() == OpcodeHash.hash16("EventOptions"), "expected Period EventOptions tag");
    check(reader.u16() == OpcodeHash.hash16("array"), "expected Period array tag");
    check(reader.u32() == 0L, "expected empty Period EventOptions");
    check(reader.u16() == OpcodeHash.hash16("ExpirationTime"), "expected Period ExpirationTime");
    check(reader.u16() == OpcodeHash.hash16("Apple::DateTime"), "expected Period DateTime tag");
    long periodExpiration = reader.u64();
    check(reader.u16() == OpcodeHash.hash16("ExpirationTime"), "expected Title ExpirationTime");
    check(reader.u16() == OpcodeHash.hash16("Apple::DateTime"), "expected Title DateTime tag");
    long expiration = reader.u64();
    check(reader.remaining() == 0, "0x23b5 payload must have no trailing bytes");
    return new DecodedActiveTitle(
        group, subgroup, titleId, oid, baseStatus, periodStatus, periodExpiration, expiration);
  }

  private static void testExpiryClampAndMissingMetaFallback(Path tempDir) throws Exception {
    long permMicros = RoleSnapshotProjector.PERMANENT_TITLE_EXPIRATION_MICROS;
    check(
        RoleSnapshotProjector.appleMicrosFromEpochSec(-100L) == permMicros,
        "negative epochSec must clamp to permanent micros");
    check(
        RoleSnapshotProjector.appleMicrosFromEpochSec(0L) == permMicros,
        "zero epochSec must clamp to permanent micros");
    check(
        RoleSnapshotProjector.appleMicrosFromEpochSec(RoleSnapshotProjector.MAX_SAFE_EPOCH_SEC)
            == permMicros,
        "MAX_SAFE_EPOCH_SEC must clamp to permanent micros");
    check(
        RoleSnapshotProjector.appleMicrosFromEpochSec(Long.MAX_VALUE) == permMicros,
        "Long.MAX_VALUE must clamp to permanent micros without throwing DateTimeException");
    long normalMicros = RoleSnapshotProjector.appleMicrosFromEpochSec(1_760_007_200L);
    check(
        normalMicros > 0L && normalMicros < permMicros,
        "normal future epochSec must yield finite positive micros below permanent upper bound");

    // Saturated renewal (Long.MAX_VALUE) must project safely through 8002 and 0x23b5.
    Path saturatedDbPath = tempDir.resolve("saturated-expiry.db");
    long now = 1_760_000_000L;
    try (Database db = openSoloDb(saturatedDbPath)) {
      seedTitleSchema(db);
      exec(
          db,
          "INSERT INTO character_quest_title_meta(character_id, title_id, event_options, expires_at)"
              + " VALUES(1, 'Title_Timed', 'Rare_Drop_05', "
              + (now + 3600L)
              + ")");
      long saturated = TitleSelection.renewAt(db, 1L, "Title_Timed", Long.MAX_VALUE, now);
      check(saturated == Long.MAX_VALUE, "renewAt must saturate to Long.MAX_VALUE");
      TitleSelection.setAt(db, 1L, 0, "Title_Timed", now);

      var selectedWire = RoleSnapshotProjector.selectedTitleValuesAt(db, 1L, now);
      @SuppressWarnings("unchecked")
      Map<String, Object> slot0 = (Map<String, Object>) selectedWire.get(0).get("Value");
      check(
          "Title_Timed".equals(slot0.get("TitleId"))
              && Long.valueOf(permMicros).equals(slot0.get("ExpirationTime")),
          "saturated expiry title must project clamped permanent micros in 8002 without crashing");
      byte[] encoded8002 =
          RolePartialNativeCodec.encode(
              8002,
              RoleProtocolDefaults.map(
                  "AccountId", "acc1", "PlayerId", "hero1", "SelectedTitles", selectedWire));
      check(
          RolePartialNativeCodec.decode(8002, encoded8002).opcode() == 8002,
          "saturated expiry 8002 packet must encode and decode cleanly");

      var views = RoleSnapshotProjector.activeOwnedTitleViews(db, 1L, now);
      var timedView =
          views.stream().filter(v -> "Title_Timed".equals(v.id())).findFirst().orElseThrow();
      DecodedActiveTitle decoded =
          decodeActiveTitlePayload(RoleSnapshotProjector.activeTitlePayload(timedView));
      check(
          decoded.expirationMicros() == permMicros && decoded.periodExpirationMicros() == permMicros,
          "saturated expiry 0x23b5 payload must clamp micros without crashing");
    }

    // Fallback when optional character_quest_title_meta table does not exist.
    Path noMetaDbPath = tempDir.resolve("no-meta-table.db");
    try (Database db = openSoloDb(noMetaDbPath)) {
      seedTitleSchema(db);
      exec(db, "DROP TABLE character_quest_title_meta");
      var views = RoleSnapshotProjector.activeOwnedTitleViews(db, 1L, now);
      var legacyTitles = RoleSnapshotProjector.activeOwnedTitles(db, 1L, now);
      check(
          views.size() == 1 && legacyTitles.size() == 1,
          "single-connection activeOwnedTitles must expire missing-meta timed titles while retaining permanent titles");
    }
    System.out.println("PASS expiry clamp, 0x23b5 wire decode, and missing meta table fallback");
  }

  private static void testDailyTodoBusinessDayAndWeeklyRewardsProjection(Path tempDir)
      throws Exception {
    ZoneId shanghai = ZoneId.of("Asia/Shanghai");
    Instant thursdayEarlyMorning =
        ZonedDateTime.of(2026, 12, 31, 1, 0, 0, 0, shanghai).toInstant();
    Instant thursdayAfterCutoff =
        ZonedDateTime.of(2026, 12, 31, 6, 0, 0, 0, shanghai).toInstant();

    // Missing p4_daily_mission table must fall back conservatively to all 0L without throwing.
    Path emptyDbPath = tempDir.resolve("daily-empty.db");
    try (Database emptyDb = openSoloDb(emptyDbPath)) {
      var missing = RoleSnapshotProjector.dailyTodoAchievementAt(emptyDb, 1L, thursdayEarlyMorning);
      check(
          Long.valueOf(0L).equals(missing.get("DayPoint"))
              && Long.valueOf(0L).equals(missing.get("WeekPoint"))
              && Long.valueOf(0L).equals(missing.get("WeekReward"))
              && Long.valueOf(0L).equals(missing.get("UserResetCount"))
              && Long.valueOf(0L).equals(missing.get("IsWeeklyRewardReceived")),
          "missing p4_daily_mission table must return all 0L");
    }

    // Seed p4_daily_mission spanning prior week, current business week (W:2026-12-24), and
    // cross-midnight business day (2026-12-30) queried at Thursday 01:00 Asia/Shanghai.
    Path dbPath = tempDir.resolve("daily-business-day.db");
    try (Database db = openSoloDb(dbPath)) {
      exec(
          db,
          "CREATE TABLE p4_daily_mission("
              + "owner INTEGER NOT NULL, mission TEXT NOT NULL, period TEXT NOT NULL,"
              + "accepted_at INTEGER NOT NULL, claimed_at INTEGER, points INTEGER NOT NULL DEFAULT 0,"
              + "PRIMARY KEY(owner, mission, period))");
      long prevWeekBeforeCutoff =
          ZonedDateTime.of(2026, 12, 24, 5, 59, 0, 0, shanghai).toEpochSecond();
      long earlierThisWeek = ZonedDateTime.of(2026, 12, 25, 10, 0, 0, 0, shanghai).toEpochSecond();
      long sameBusinessDayBeforeMidnight =
          ZonedDateTime.of(2026, 12, 30, 23, 30, 0, 0, shanghai).toEpochSecond();
      long sameBusinessDayAfterMidnight =
          ZonedDateTime.of(2026, 12, 31, 0, 30, 0, 0, shanghai).toEpochSecond();

      exec(
          db,
          "INSERT INTO p4_daily_mission VALUES"
              + "(1,'M_PREV','2026-12-23',"
              + prevWeekBeforeCutoff
              + ","
              + prevWeekBeforeCutoff
              + ",5),"
              + "(1,'M_WEEK','2026-12-25',"
              + earlierThisWeek
              + ","
              + earlierThisWeek
              + ",4),"
              + "(1,'M_DAY1','2026-12-30',"
              + sameBusinessDayBeforeMidnight
              + ","
              + sameBusinessDayBeforeMidnight
              + ",2),"
              + "(1,'M_DAY2','2026-12-30',"
              + sameBusinessDayAfterMidnight
              + ","
              + sameBusinessDayAfterMidnight
              + ",2),"
              + "(1,'WEEKLY_BOX:1','W:2026-12-24',"
              + earlierThisWeek
              + ","
              + earlierThisWeek
              + ",0),"
              + "(1,'WEEKLY_BOX:2','W:2026-12-24',"
              + earlierThisWeek
              + ",NULL,0),"
              + "(1,'USER_RESET:1','2026-12-30',"
              + sameBusinessDayAfterMidnight
              + ","
              + sameBusinessDayAfterMidnight
              + ",0),"
              + "(1,'USER_RESET:2','2026-12-30',"
              + sameBusinessDayAfterMidnight
              + ",NULL,0),"
              + "(2,'M_OTHER','2026-12-30',"
              + sameBusinessDayAfterMidnight
              + ","
              + sameBusinessDayAfterMidnight
              + ",5),"
              + "(2,'WEEKLY_BOX:1','W:2026-12-24',"
              + earlierThisWeek
              + ","
              + earlierThisWeek
              + ",0)");

      var early = RoleSnapshotProjector.dailyTodoAchievementAt(db, 1L, thursdayEarlyMorning);
      check(
          Long.valueOf(4L).equals(early.get("DayPoint"))
              && Long.valueOf(7L).equals(early.get("WeekPoint"))
              && Long.valueOf(1L).equals(early.get("WeekReward"))
              && Long.valueOf(1L).equals(early.get("UserResetCount"))
              && Long.valueOf(1L).equals(early.get("IsWeeklyRewardReceived")),
          "Thursday 01:00 must align to business day 2026-12-30 & week W:2026-12-24 with real rewards, got "
              + early);

      // Verify DayPoint cap at 5L.
      exec(
          db,
          "INSERT INTO p4_daily_mission VALUES(1,'M_DAY3','2026-12-30',"
              + sameBusinessDayAfterMidnight
              + ","
              + sameBusinessDayAfterMidnight
              + ",3)");
      var capped = RoleSnapshotProjector.dailyTodoAchievementAt(db, 1L, thursdayEarlyMorning);
      check(
          Long.valueOf(5L).equals(capped.get("DayPoint"))
              && Long.valueOf(7L).equals(capped.get("WeekPoint")),
          "DayPoint and WeekPoint must remain capped at 5L and 7L");

      // Verify opcode 16947 wire round-trip with non-zero weekly reward & reset fields.
      byte[] encoded16947 =
          RolePartialNativeCodec.encode(
              16947,
              RoleProtocolDefaults.map(
                  "AccountId", "acc1", "PlayerId", "hero1", "DailyTodoAchievement", early));
      var decoded16947 = RolePartialNativeCodec.decode(16947, encoded16947);
      check(decoded16947.opcode() == 16947, "opcode 16947 must round-trip cleanly");

      // At 06:00 Thursday cutoff, business day rolls to 2026-12-31 and week rolls to W:2026-12-31.
      var afterCutoff = RoleSnapshotProjector.dailyTodoAchievementAt(db, 1L, thursdayAfterCutoff);
      check(
          Long.valueOf(0L).equals(afterCutoff.get("DayPoint"))
              && Long.valueOf(0L).equals(afterCutoff.get("WeekPoint"))
              && Long.valueOf(0L).equals(afterCutoff.get("WeekReward"))
              && Long.valueOf(0L).equals(afterCutoff.get("UserResetCount"))
              && Long.valueOf(0L).equals(afterCutoff.get("IsWeeklyRewardReceived")),
          "Thursday 06:00 cutoff must roll into new business day & week");

      // Invalid characterId <= 0 returns all 0L.
      var invalidOwner = RoleSnapshotProjector.dailyTodoAchievementAt(db, 0L, thursdayEarlyMorning);
      check(
          Long.valueOf(0L).equals(invalidOwner.get("DayPoint"))
              && Long.valueOf(0L).equals(invalidOwner.get("WeekReward")),
          "characterId <= 0 must return all 0L");
    }

    // Solo disabled returns all 0L.
    try (Database disabledDb = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      var disabled =
          RoleSnapshotProjector.dailyTodoAchievementAt(disabledDb, 1L, thursdayEarlyMorning);
      check(
          Long.valueOf(0L).equals(disabled.get("DayPoint"))
              && Long.valueOf(0L).equals(disabled.get("WeekPoint"))
              && Long.valueOf(0L).equals(disabled.get("WeekReward"))
              && Long.valueOf(0L).equals(disabled.get("UserResetCount"))
              && Long.valueOf(0L).equals(disabled.get("IsWeeklyRewardReceived")),
          "solo-disabled DB must return all 0L");
    }
    System.out.println("PASS daily todo achievement: 06:00 business-day cutoff, weekly rewards, reset counts, fallbacks");
  }

  private static void testRenewAtAdvancesStatusRevision(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("title-renew-revision.db");
    long now = 1_765_000_000L;
    try (Database db = openSoloDb(dbPath)) {
      seedTitleSchema(db);
      exec(
          db,
          "CREATE TABLE p3_status_revision("
              + "character_id INTEGER PRIMARY KEY REFERENCES game_character(id) ON DELETE CASCADE,"
              + "revision INTEGER NOT NULL)");
      exec(
          db,
          "CREATE TABLE account_vip("
              + "account_id INTEGER PRIMARY KEY,"
              + "vip_point INTEGER,"
              + "membership_expire TEXT)");
      exec(db, "ALTER TABLE game_character ADD COLUMN account_id INTEGER DEFAULT 1");
      exec(
          db,
          "INSERT INTO character_quest_title_meta(character_id, title_id, event_options, expires_at)"
              + " VALUES(1, 'Title_Timed', 'Rare_Drop_05', "
              + (now + 1800L)
              + ")");

      Phase3Gear.Revision revBefore = Phase3Gear.revision(db, 1L);
      check(revBefore != null && revBefore.sequence() == 0L, "initial revision must be 0");

      long nextExpiry = TitleSelection.renewAt(db, 1L, "Title_Timed", 3600L, now);
      check(nextExpiry == now + 5400L, "renewAt must stack expiry");
      Phase3Gear.Revision revAfterFirst = Phase3Gear.revision(db, 1L);
      check(
          revAfterFirst != null
              && revAfterFirst.sequence() == revBefore.sequence() + 1L
              && !revAfterFirst.equals(revBefore),
          "renewAt must strictly increment p3_status_revision and change Phase3Gear.revision()");

      long secondExpiry = TitleSelection.renewAt(db, 1L, "Title_Timed", 600L, now);
      check(secondExpiry == now + 6000L, "second renewAt must stack expiry");
      Phase3Gear.Revision revAfterSecond = Phase3Gear.revision(db, 1L);
      check(
          revAfterSecond != null && revAfterSecond.sequence() == revAfterFirst.sequence() + 1L,
          "consecutive renewAt must increment p3_status_revision by 1 each time");

      // Rejected renewAt must not bump revision.
      boolean rejected = false;
      try {
        TitleSelection.renewAt(db, 1L, "Title_Other", 600L, now);
      } catch (IllegalArgumentException expected) {
        rejected = true;
      }
      check(rejected, "renewAt on unowned title must be rejected");
      Phase3Gear.Revision revAfterReject = Phase3Gear.revision(db, 1L);
      check(
          revAfterReject != null && revAfterReject.sequence() == revAfterSecond.sequence(),
          "rejected renewAt must not bump p3_status_revision");
    }
    System.out.println("PASS title renew revision: renewAt strictly increments p3_status_revision and Phase3Gear.revision()");
  }

  private static void testBonusSummaryConcurrentReplaceAndRenew(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("title-bonus-summary-concurrent.db");
    long baseNow = 1_765_000_000L;
    long expiredAt = baseNow - 60L;

    try (Database db = openSoloDb(dbPath)) {
      seedTitleSchema(db);
      exec(
          db,
          "INSERT INTO quest_title_definition VALUES('Title_Timed_2',"
              + "'<item><PeriodOption><Days value=\"3\"/>"
              + "<Status type=\"associative_array\">"
              + "<item type=\"pair\"><key value=\"AttackPower\"/><value value=\"40\"/></item>"
              + "</Status></PeriodOption></item>')");
      exec(
          db,
          "INSERT INTO character_quest_title(character_id, title_id, source_quest)"
              + " VALUES(1, 'Title_Timed_2', 'Q7')");
      exec(
          db,
          "INSERT INTO character_quest_title_meta(character_id, title_id, event_options, expires_at)"
              + " VALUES(1, 'Title_Timed', 'Rare_Drop_05', "
              + (baseNow + 3600L)
              + "),(1, 'Title_Timed_2', '', "
              + (baseNow + 3600L)
              + ")");

      long permOid =
          queryLong(
              db,
              "SELECT oid FROM character_quest_title WHERE character_id=1 AND title_id='Title_Perm'");
      long timedOid =
          queryLong(
              db,
              "SELECT oid FROM character_quest_title WHERE character_id=1 AND title_id='Title_Timed'");

      // Case 1: Slot 0 has expired Title_Timed; concurrent writer replaces slot 0 with Title_Perm
      // while bonusSummary is between its read-only pre-check and WriteTxn.
      TitleSelection.setAt(db, 1L, 0, "Title_Timed", baseNow);
      exec(
          db,
          "UPDATE character_quest_title_meta SET expires_at="
              + expiredAt
              + " WHERE character_id=1 AND title_id='Title_Timed'");

      var case1Summary =
          runBonusSummaryWhileWriterHoldsTxn(
              db,
              baseNow,
              writerConn -> {
                try (Statement st = writerConn.createStatement()) {
                  st.execute(
                      "UPDATE p4_selected_title SET oid="
                          + permOid
                          + " WHERE character_id=1 AND slot=0");
                }
              });
      check(
          queryLong(db, "SELECT oid FROM p4_selected_title WHERE character_id=1 AND slot=0")
              == permOid,
          "concurrently replaced valid permanent title in slot 0 must not be deleted by stale expiry cleanup");
      check(
          case1Summary.expiredUnequipped().isEmpty()
              && case1Summary.equipped().size() == 1
              && "Title_Perm".equals(case1Summary.equipped().get(0).id())
              && Double.compare(case1Summary.totalBonuses().get("AttackPower"), 120.0) == 0,
          "bonusSummary must return fresh post-recheck active permanent title");

      // Case 2: Slot 0 has expired Title_Timed; concurrent writer renews Title_Timed before
      // bonusSummary enters WriteTxn.
      exec(db, "DELETE FROM p4_selected_title WHERE character_id=1");
      exec(
          db,
          "INSERT INTO p4_selected_title(character_id, slot, oid) VALUES(1, 0, " + timedOid + ")");
      var case2Summary =
          runBonusSummaryWhileWriterHoldsTxn(
              db,
              baseNow,
              writerConn -> {
                try (Statement st = writerConn.createStatement()) {
                  st.execute(
                      "UPDATE character_quest_title_meta SET expires_at="
                          + (baseNow + 7200L)
                          + " WHERE character_id=1 AND title_id='Title_Timed'");
                }
              });
      check(
          queryLong(db, "SELECT oid FROM p4_selected_title WHERE character_id=1 AND slot=0")
              == timedOid,
          "concurrently renewed title in slot 0 must not be deleted by stale expiry cleanup");
      check(
          case2Summary.expiredUnequipped().isEmpty()
              && case2Summary.equipped().size() == 1
              && "Title_Timed".equals(case2Summary.equipped().get(0).id())
              && Double.compare(case2Summary.totalBonuses().get("AttackPower"), 100.0) == 0
              && Double.compare(case2Summary.totalBonuses().get("CriticalRating"), 50.0) == 0,
          "bonusSummary must return fresh post-recheck renewed timed title");

      // Case 3: Slot 0 & slot 1 are both expired; concurrent writer replaces slot 0 with Title_Perm
      // while slot 1 remains expired. Only slot 1 should be deleted.
      exec(db, "DELETE FROM p4_selected_title WHERE character_id=1");
      exec(
          db,
          "UPDATE character_quest_title_meta SET expires_at="
              + (baseNow + 3600L)
              + " WHERE character_id=1 AND title_id IN ('Title_Timed','Title_Timed_2')");
      TitleSelection.setAt(db, 1L, 0, "Title_Timed", baseNow);
      TitleSelection.setAt(db, 1L, 1, "Title_Timed_2", baseNow);
      exec(
          db,
          "UPDATE character_quest_title_meta SET expires_at="
              + expiredAt
              + " WHERE character_id=1 AND title_id IN ('Title_Timed','Title_Timed_2')");

      var case3Summary =
          runBonusSummaryWhileWriterHoldsTxn(
              db,
              baseNow,
              writerConn -> {
                try (Statement st = writerConn.createStatement()) {
                  st.execute(
                      "UPDATE p4_selected_title SET oid="
                          + permOid
                          + " WHERE character_id=1 AND slot=0");
                }
              });
      check(
          queryLong(db, "SELECT count(*) FROM p4_selected_title WHERE character_id=1") == 1L
              && queryLong(db, "SELECT oid FROM p4_selected_title WHERE character_id=1 AND slot=0")
                  == permOid,
          "only still-expired slot 1 should be deleted; replaced slot 0 must remain");
      check(
          case3Summary.expiredUnequipped().equals(List.of("Title_Timed_2"))
              && case3Summary.equipped().size() == 1
              && "Title_Perm".equals(case3Summary.equipped().get(0).id()),
          "bonusSummary must report only still-expired Title_Timed_2 and keep Title_Perm equipped");
    }
    System.out.println(
        "PASS title bonusSummary concurrent replace/renew: WriteTxn recheck & (character_id, slot, oid) delete");
  }

  @FunctionalInterface
  private interface SqlConsumer {
    void accept(Connection conn) throws Exception;
  }

  private static TitleSelection.BonusSummary runBonusSummaryWhileWriterHoldsTxn(
      Database db, long nowEpochSec, SqlConsumer writerAction) throws Exception {
    var summaryRef = new AtomicReference<TitleSelection.BonusSummary>();
    var errorRef = new AtomicReference<Throwable>();
    var readerStarted = new CountDownLatch(1);

    try (Connection writerConn = db.open();
        Statement writerSt = writerConn.createStatement()) {
      writerSt.execute("BEGIN IMMEDIATE");
      try {
        writerAction.accept(writerConn);

        Thread reader =
            new Thread(
                () -> {
                  readerStarted.countDown();
                  try {
                    summaryRef.set(TitleSelection.bonusSummary(db, 1L, nowEpochSec));
                  } catch (Throwable t) {
                    errorRef.set(t);
                  }
                },
                "title-bonus-summary-race-reader");
        reader.start();
        check(readerStarted.await(5, TimeUnit.SECONDS), "reader thread failed to start");
        // Allow reader's read-only pre-check scanSelected() to observe the pre-commit expired
        // snapshot and block on WriteTxn's BEGIN IMMEDIATE before we commit.
        Thread.sleep(150L);
        writerSt.execute("COMMIT");
        reader.join(5000L);
        check(!reader.isAlive(), "reader thread did not finish in time");
      } catch (Exception e) {
        try {
          writerSt.execute("ROLLBACK");
        } catch (Exception ignored) {
          // Best-effort rollback on failure.
        }
        throw e;
      }
    }
    if (errorRef.get() != null) {
      throw new AssertionError("reader thread failed", errorRef.get());
    }
    return summaryRef.get();
  }

  private static ServerConfig buildTestConfig(Path dbPath, Path resDir, SoloBalance solo) {
    ServerConfig base = ServerConfig.load();
    return new ServerConfig(
        base.bindAddress(),
        base.worldStatusPort(),
        base.gatewayPort(),
        base.gamePort(),
        dbPath.toString(),
        resDir.toAbsolutePath().toString(),
        base.frameMode(),
        base.frameDumpLimit(),
        base.worldName(),
        base.worldStatusText(),
        base.advertiseHost(),
        base.logLevel(),
        base.worldStatusReplyEnabled(),
        base.worldStatusReplyOp(),
        base.handshakeReplyEnabled(),
        base.loginBatchReplayEnabled(),
        base.loginBatchReplyIndices(),
        base.autoAdvanceEnabled(),
        base.autoAdvanceSec(),
        base.roleListFrom(),
        base.roleListTo(),
        base.keepAliveSec(),
        base.keepAliveEnabled(),
        base.worldStatusPushHex(),
        solo);
  }

  private static GameContext createTestGameContext(ServerConfig config, Database db)
      throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void writeMinimalFormulaFixtures(Path resRoot, int baseAttackPower)
      throws Exception {
    Path formulaDir = Files.createDirectories(resRoot.resolve("Common/Script/Formula"));
    Files.writeString(
        formulaDir.resolve("PlayerStatus.lua"),
        "PlayerStatus[\"WARRIOR\"][\"MaxHp\"].Basis = 100;\n"
            + "PlayerStatus[\"WARRIOR\"][\"MaxHp\"].Increment = 10;\n"
            + "PlayerStatus[\"WARRIOR\"][\"AttackPower\"].Basis = "
            + baseAttackPower
            + ";\n"
            + "PlayerStatus[\"WARRIOR\"][\"AttackPower\"].Increment = 0;\n"
            + "PlayerStatus[\"WARRIOR\"][\"AttackSpeed\"].Basis = 1;\n"
            + "PlayerStatus[\"WARRIOR\"][\"AttackSpeed\"].Increment = 0;\n"
            + "PlayerStatus[\"WARRIOR\"][\"Strength\"].Basis = 20;\n"
            + "PlayerStatus[\"WARRIOR\"][\"Strength\"].Increment = 0;\n",
        StandardCharsets.UTF_8);
    Files.writeString(
        formulaDir.resolve("UpdateStatus.lua"),
        "local hasFloatStatusList = { \"AttackPower\", \"AttackSpeed\", \"Strength\", \"CriticalRating\" }\n"
            + "function CommonStatusInit(actor)\n"
            + "actor:SetFloat(\"AttackPower\", "
            + baseAttackPower
            + ");\n"
            + "actor:SetFloat(\"AttackSpeed\", 1.0);\n"
            + "end\n"
            + "function CalculatePlayerStatus(actor)\n"
            + "actor:SetFloat(\"AttackPower\", "
            + baseAttackPower
            + ");\n"
            + "end\n",
        StandardCharsets.UTF_8);
  }

  private static void seedCombatPowerContextDb(Database db, long futureExpiry) throws Exception {
    db.applySchema();
    for (String sql :
        List.of(
            "CREATE TABLE IF NOT EXISTS p3_status_revision("
                + "character_id INTEGER PRIMARY KEY REFERENCES game_character(id) ON DELETE CASCADE,"
                + "revision INTEGER NOT NULL)",
            "CREATE TABLE IF NOT EXISTS quest_title_definition("
                + "title_id TEXT PRIMARY KEY, definition_xml TEXT NOT NULL)",
            "CREATE TABLE IF NOT EXISTS character_quest_title("
                + "oid INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "character_id INTEGER NOT NULL,"
                + "title_id TEXT NOT NULL,"
                + "source_quest TEXT NOT NULL,"
                + "UNIQUE(character_id, title_id))",
            "CREATE TABLE IF NOT EXISTS p4_selected_title("
                + "character_id INTEGER NOT NULL,"
                + "slot INTEGER NOT NULL CHECK(slot BETWEEN 0 AND 4),"
                + "oid INTEGER NOT NULL REFERENCES character_quest_title(oid) ON DELETE CASCADE,"
                + "PRIMARY KEY(character_id, slot),"
                + "UNIQUE(character_id, oid))",
            "CREATE TRIGGER IF NOT EXISTS p4_rev_title_DELETE AFTER DELETE ON p4_selected_title"
                + " BEGIN INSERT INTO p3_status_revision SELECT old.character_id,1"
                + " WHERE EXISTS(SELECT 1 FROM game_character WHERE id=old.character_id)"
                + " ON CONFLICT(character_id) DO UPDATE SET revision=revision+1; END",
            "CREATE TRIGGER IF NOT EXISTS p4_rev_title_INSERT AFTER INSERT ON p4_selected_title"
                + " BEGIN INSERT INTO p3_status_revision SELECT new.character_id,1"
                + " WHERE EXISTS(SELECT 1 FROM game_character WHERE id=new.character_id)"
                + " ON CONFLICT(character_id) DO UPDATE SET revision=revision+1; END",
            "CREATE TABLE IF NOT EXISTS TitleSubGroupInfo(row_id INT, Id TEXT, TitleList TEXT, src_file TEXT)",
            "CREATE TABLE IF NOT EXISTS TitleGroupInfo(row_id INT, Id TEXT, TitleSubGroupList TEXT, src_file TEXT)",
            "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT, BaseStatusId TEXT)",
            "CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)",
            "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY, character_id INTEGER,"
                + "item_id TEXT, stack_count INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER DEFAULT 0,"
                + "slot_index INTEGER DEFAULT 0, expire_time TEXT DEFAULT '', item_row_id INTEGER DEFAULT 0,"
                + "item_serial INTEGER DEFAULT 0, item_serial_hi INTEGER DEFAULT 0, grade INTEGER DEFAULT 0,"
                + "durability INTEGER DEFAULT 0, enhance_level INTEGER DEFAULT 0)",
            "CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER, slot TEXT, equip_id INTEGER, instance_id INTEGER)",
            "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER, status_key TEXT, value INTEGER)",
            "CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER, membership_expire TEXT, vip_point INTEGER)",
            "CREATE TABLE IF NOT EXISTS vip_effect_status(status_key TEXT, status_value REAL, vip_step TEXT, step_level INTEGER)",
            "CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER, min_point INTEGER, tier TEXT, sub INTEGER)",
            "CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT PRIMARY KEY, value REAL NOT NULL)",
            "CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INTEGER PRIMARY KEY, required_rating REAL NOT NULL)")) {
      exec(db, sql);
    }
    try (Connection conn = db.open()) {
      QuestAuxiliaryDao.ensureExtSchema(conn);
    }
    exec(
        db,
        "INSERT OR REPLACE INTO stage_combat_power_setting VALUES"
            + "('percent',100.0),('primary_step',20.0),('primary_linear',0.0005),"
            + "('primary_step_bonus',0.03),('attack_factor',1.0),"
            + "('critical_BaseProbability',1.0),('critical_DeltaPerValueDiff',1.0),"
            + "('critical_Min',0.0),('critical_Max',6.0)");
    exec(
        db,
        "INSERT OR REPLACE INTO stage_combat_power_critical_requirement VALUES(1,1000.0),(60,1800.0)");
    exec(db, "INSERT OR REPLACE INTO ClassInfo VALUES(1, 1, 'WARRIOR', 'Strength')");
    exec(
        db,
        "INSERT OR REPLACE INTO DefaultStatusData VALUES"
            + "(1,'AttackPower','Float',''),(2,'MaxHp','Int64',''),"
            + "(3,'AttackSpeed','Float',''),(4,'Strength','Float',''),"
            + "(5,'CriticalRating','Float','')");
    exec(db, "INSERT OR REPLACE INTO account(id, login, password_hash) VALUES(1, 'g09_user', 'x')");
    exec(
        db,
        "INSERT OR REPLACE INTO game_character(id, account_id, slot_index, name, class_id, level, exp, gold)"
            + " VALUES(1, 1, 0, 'G09Hero', 1, 60, 0, 1000)");
    exec(
        db,
        "INSERT OR REPLACE INTO TitleSubGroupInfo VALUES(1,'SG_1','Title_Perm|Title_Timed','Title/TitleSubGroupInfo_CN.xml')");
    exec(
        db,
        "INSERT OR REPLACE INTO TitleGroupInfo VALUES(1,'G_1','SG_1','Title/TitleGroupInfo_CN.xml')");
    exec(
        db,
        "INSERT OR REPLACE INTO quest_title_definition VALUES('Title_Perm',"
            + "'<item><Status type=\"associative_array\">"
            + "<item type=\"pair\"><key value=\"AttackPower\"/><value value=\"120\"/></item>"
            + "</Status></item>')");
    exec(
        db,
        "INSERT OR REPLACE INTO quest_title_definition VALUES('Title_Timed',"
            + "'<item><PeriodOption><Days value=\"3\"/>"
            + "<Status type=\"associative_array\">"
            + "<item type=\"pair\"><key value=\"AttackPower\"/><value value=\"800\"/></item>"
            + "<item type=\"pair\"><key value=\"CriticalRating\"/><value value=\"400\"/></item>"
            + "</Status></PeriodOption>"
            + "<Status type=\"associative_array\">"
            + "<item type=\"pair\"><key value=\"AttackPower\"/><value value=\"200\"/></item>"
            + "</Status></item>')");
    exec(
        db,
        "INSERT INTO character_quest_title(character_id, title_id, source_quest) VALUES"
            + "(1, 'Title_Perm', 'Q1'), (1, 'Title_Timed', 'Q2')");
    exec(
        db,
        "INSERT INTO character_quest_title_meta(character_id, title_id, event_options, expires_at)"
            + " VALUES(1, 'Title_Timed', '', "
            + futureExpiry
            + ")");
  }

  private static RoleBusinessFrames.Snapshot snapshotWithVillageDps(
      CharacterDao.Character character, Object villageDps) {
    Map<String, Object> dynamic = new LinkedHashMap<>();
    if (villageDps != null) {
      dynamic.put("VillageDps", villageDps);
      if (villageDps instanceof Number num && Double.isFinite(num.doubleValue())) {
        dynamic.put("MaxVillageDps", Math.max(0L, num.longValue()));
      }
    }
    return new RoleBusinessFrames.Snapshot(
        "g09_user",
        character,
        new EquipmentSnapshot(character.id(), List.of(), "equip-0", Map.of()),
        "WARRIOR",
        "",
        "",
        1001L,
        Map.of(),
        java.util.Collections.unmodifiableMap(dynamic),
        Map.of(),
        Map.of(),
        List.of(),
        List.of(),
        Map.of(),
        new VipEffectsDao.Active(0, "", false, Map.of()));
  }

  private static void testSharedSnapshotCombatPowerAfterTitleExpiry(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("shared-snapshot-cp.db");
    Path resDir = tempDir.resolve("shared-snapshot-res");
    writeMinimalFormulaFixtures(resDir, 1000);
    long now = Instant.now().getEpochSecond();
    long futureExpiry = now + 3600L;
    var character =
        new CharacterDao.Character(
            1L, 1L, 0, "G09Hero", 1, 60, 0L, 1000L, 0L, new int[0], new int[0]);

    try (Database db = openSoloDb(dbPath)) {
      seedCombatPowerContextDb(db, futureExpiry);
      TitleSelection.setAt(db, 1L, 0, "Title_Perm", now);
      TitleSelection.setAt(db, 1L, 1, "Title_Timed", now);
      ServerConfig cfg = buildTestConfig(dbPath, resDir, db.solo());
      GameContext ctx = createTestGameContext(cfg, db);
      try {
        long beforeExpiryDps = RoleSnapshotProjector.combatPower(ctx, null, character);
        check(beforeExpiryDps > 0L, "active timed title combat power must be positive");
        // 构造携带过期前 VillageDps 的共享不可变快照，模拟进城/换区帧序列复用同一 view.role。
        RoleBusinessFrames.Snapshot sharedSnapshot =
            snapshotWithVillageDps(character, beforeExpiryDps);

        // 场景 A：称号到期后依次调用 enrichDynamicInfo（模拟 15724）与 combatPower（模拟 5132/0x140C）。
        exec(
            db,
            "UPDATE character_quest_title_meta SET expires_at="
                + (now - 60L)
                + " WHERE character_id=1 AND title_id='Title_Timed'");
        Map<String, Object> dynamic15724 =
            RoleSnapshotProjector.enrichDynamicInfo(ctx, sharedSnapshot);
        long dps15724 = ((Number) dynamic15724.get("VillageDps")).longValue();
        long dps5132 = RoleSnapshotProjector.combatPower(ctx, sharedSnapshot, character);
        long dpsRepeat = RoleSnapshotProjector.combatPower(ctx, sharedSnapshot, character);
        check(
            dps15724 > 0L && dps15724 < beforeExpiryDps,
            "15724 enrichDynamicInfo must drop below pre-expiry combat power, before="
                + beforeExpiryDps
                + ", after="
                + dps15724);
        check(
            dps5132 == dps15724 && dpsRepeat == dps15724,
            "subsequent 5132 combatPower on shared snapshot must match post-expiry 15724 without bouncing back, expected="
                + dps15724
                + ", got 5132="
                + dps5132
                + ", repeat="
                + dpsRepeat);
        check(
            Long.valueOf(beforeExpiryDps).equals(sharedSnapshot.dynamicInfo().get("VillageDps")),
            "shared snapshot dynamicInfo must remain unmutated");

        // 场景 B：重新佩戴限时称号并再次到期，先调用 selectedTitlesPacket（模拟 8002）清理过期槽位，
        // 再对同一共享快照调用 enrichDynamicInfo（15724）与 combatPower（5132/0x140C）。
        TitleSelection.renewAt(db, 1L, "Title_Timed", 3600L, now);
        TitleSelection.setAt(db, 1L, 1, "Title_Timed", now);
        long reEquippedDps = RoleSnapshotProjector.combatPower(ctx, sharedSnapshot, character);
        check(
            reEquippedDps == beforeExpiryDps,
            "re-equipped active timed title must restore pre-expiry combat power, expected="
                + beforeExpiryDps
                + ", got="
                + reEquippedDps);
        exec(
            db,
            "UPDATE character_quest_title_meta SET expires_at="
                + (now - 120L)
                + " WHERE character_id=1 AND title_id='Title_Timed'");
        var pkt8002 = RoleSnapshotProjector.selectedTitlesPacket(ctx, sharedSnapshot);
        check(pkt8002.opcode() == 8002, "selectedTitlesPacket must emit opcode 8002");
        Map<String, Object> dynamicAfter8002 =
            RoleSnapshotProjector.enrichDynamicInfo(ctx, sharedSnapshot);
        long dpsAfter8002Enrich = ((Number) dynamicAfter8002.get("VillageDps")).longValue();
        long dpsAfter8002Packet =
            RoleSnapshotProjector.combatPower(ctx, sharedSnapshot, character);
        check(
            dpsAfter8002Enrich == dps15724 && dpsAfter8002Packet == dps15724,
            "8002 -> 15724 -> 5132 on shared snapshot must consistently report post-expiry combat power, expected="
                + dps15724
                + ", got 15724="
                + dpsAfter8002Enrich
                + ", 5132="
                + dpsAfter8002Packet);
      } finally {
        ctx.close();
        NpcClassifier.bindDatabase(null);
      }
    }

    // 场景 C：裸库/零攻击计算路径返回 0.0F 时，保留对共享快照非负有限 VillageDps 的回退能力。
    Path zeroDbPath = tempDir.resolve("shared-snapshot-zero-cp.db");
    Path zeroResDir = tempDir.resolve("shared-snapshot-zero-res");
    writeMinimalFormulaFixtures(zeroResDir, 0);
    try (Database zeroDb = openSoloDb(zeroDbPath)) {
      seedCombatPowerContextDb(zeroDb, futureExpiry);
      ServerConfig zeroCfg = buildTestConfig(zeroDbPath, zeroResDir, zeroDb.solo());
      GameContext zeroCtx = createTestGameContext(zeroCfg, zeroDb);
      try {
        var fallbackSnap = snapshotWithVillageDps(character, 12345L);
        check(
            RoleSnapshotProjector.combatPower(zeroCtx, fallbackSnap, character) == 12345L,
            "zero computed combat power must fall back to finite non-negative snapshot VillageDps");
        var negativeSnap = snapshotWithVillageDps(character, -50L);
        var nanSnap = snapshotWithVillageDps(character, Double.NaN);
        check(
            RoleSnapshotProjector.combatPower(zeroCtx, negativeSnap, character) == 0L
                && RoleSnapshotProjector.combatPower(zeroCtx, nanSnap, character) == 0L,
            "negative or non-finite snapshot VillageDps fallback must clamp to 0L");
      } finally {
        zeroCtx.close();
        NpcClassifier.bindDatabase(null);
      }
    }
    System.out.println(
        "PASS shared snapshot combatPower: 15724->5132 and 8002->15724->5132 stay consistent after title expiry, zero-compute fallback preserved");
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("loop-g09-reg-");
    try {
      testTitleLifecycleAndRenewal(tempDir);
      testRenewalGuardsAndMissingMetaTimedTitle(tempDir);
      testRenewAtAdvancesStatusRevision(tempDir);
      testBonusSummaryConcurrentReplaceAndRenew(tempDir);
      testCombatPowerPrecisionAndBounds(tempDir);
      testSnapshotProjectionAndReloginParity(tempDir);
      testExpiryClampAndMissingMetaFallback(tempDir);
      testDailyTodoBusinessDayAndWeeklyRewardsProjection(tempDir);
      testSharedSnapshotCombatPowerAfterTitleExpiry(tempDir);
      System.out.println("ALL LOOP G09 REGRESSION CHECKS PASSED");
    } finally {
      try (var stream = Files.walk(tempDir)) {
        stream.sorted(java.util.Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
      }
    }
  }
}
