// 【模块职责】回归验证 Loop G09 限时/永久称号生命周期、战力投影边界安全与创角/重登快照数据库投影。
// 【上游入口与下游输出】独立运行于临时 SQLite 库，验证 TitleSelection、StageCombatPowerCalculator 与 RoleSnapshotProjector。
// 【线程模型与不变量】单线程隔离临时库，不修改生产存档，结束后自动清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建后用 javac + java 直接执行，全项 PASS 方可交付。

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.QuestAuxiliaryDao;
import org.jfzr.feature.TitleSelection;
import org.jfzr.game.StageCombatPowerCalculator;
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
    System.out.println("PASS combat power: native parity, missing tables, new class, level clamp, no-overflow");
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
      long claimedToday =
          LocalDate.now(ZoneId.of("Asia/Shanghai"))
              .atTime(8, 0)
              .atZone(ZoneId.of("Asia/Shanghai"))
              .toEpochSecond();
      exec(
          db,
          "INSERT INTO p4_daily_mission VALUES(1,'M1','2026-12-28',"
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

      // Wire round-trip via RolePartialNativeCodec (opcode 8002).
      byte[] encoded8002 =
          RolePartialNativeCodec.encode(
              8002,
              RoleProtocolDefaults.map(
                  "AccountId", "acc1", "PlayerId", "hero1", "SelectedTitles", selectedWire));
      var decoded8002 = RolePartialNativeCodec.decode(8002, encoded8002);
      check(decoded8002.opcode() == 8002, "opcode 8002 must round-trip cleanly");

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

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("loop-g09-reg-");
    try {
      testTitleLifecycleAndRenewal(tempDir);
      testCombatPowerPrecisionAndBounds(tempDir);
      testSnapshotProjectionAndReloginParity(tempDir);
      testDailyTodoBusinessDayAndWeeklyRewardsProjection(tempDir);
      System.out.println("ALL LOOP G09 REGRESSION CHECKS PASSED");
    } finally {
      try (var stream = Files.walk(tempDir)) {
        stream.sorted(java.util.Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
      }
    }
  }
}
