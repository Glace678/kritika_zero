// 【职责】用原创最小角色、升级曲线与无自动技能的普通 SQLite 库验证经验奖励。
// 【入口】调用真实 CharacterProgressionDao.grant；无需游戏密码、资源或原玩家数据。
// 【不变量】同一事件最多入账一次，跨级逐档扣经验和派技能点，满级保持原规则。
// 【复核】可同时对基线与候选 JAR 运行；逐项断言角色、技能点及事件明细。
package org.jfzr.data;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.MonsterExperienceDao;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.LevelRewardActions;
import org.jfzr.feature.ProgressionRewardGrantor;
import org.jfzr.protocol.NpcClassifier;

public final class Phase19ProgressionProof {
  private static void schema(Connection db) throws Exception {
    var sql = List.of(
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,class_id,level,exp,updated_at)",
        "CREATE TABLE character_progression(character_id INTEGER PRIMARY KEY,skill_points,updated_at)",
        "CREATE TABLE character_exp_event(character_id,event_key,amount,source,old_level,new_level,"
            + "old_exp,new_exp,old_sp,new_sp,base_amount,multiplier, UNIQUE(character_id,event_key))",
        "CREATE TABLE gameplay_setting(key PRIMARY KEY,value)",
        "CREATE TABLE character_exp_curve(level PRIMARY KEY,required_exp)",
        "CREATE TABLE skill_level_growth_rule(skill_id,enabled)",
        "CREATE TABLE Skill(Id,OwnerClassType,UsableClassTypeList,SkillType,SkillDetailInfo_MinLevelToLearn,"
            + "SkillDetailInfo_LearnInterval,SkillDetailInfo_MaxLevel,SkillDetailInfo_AutoLearnSkillLevel,"
            + "SkillDetailInfo_LimitedLevel,SkillDetailInfo_SpToLearn)",
        "CREATE TABLE ClassInfo(Id,ClassType)",
        "CREATE TABLE SkillPointInfo(row_id,Id)",
        "CREATE TABLE SkillPointPerLevelInfo(row_id,LevelRange,GainSkillPoint,_parent_table,_parent_row_id)",
        "INSERT INTO game_character VALUES(7,1,1,0,NULL)",
        "INSERT INTO gameplay_setting VALUES('progression.max_level','3'),('progression.experience_multiplier','2')",
        "INSERT INTO character_exp_curve VALUES(1,10),(2,20),(3,50)",
        "INSERT INTO ClassInfo VALUES('Fixture',1)",
        "INSERT INTO SkillPointInfo VALUES(1,'Fixture')",
        "INSERT INTO SkillPointPerLevelInfo VALUES(1,'(2,3)',4,'SkillPointInfo','1')");
    try (var statement = db.createStatement()) {
      for (String line : sql) {
        statement.execute(line);
      }
    }
  }

  private static void need(boolean condition, String what) {
    if (!condition) {
      throw new AssertionError(what);
    }
  }

  private static void run(Connection db) throws Exception {
    var first = CharacterProgressionDao.grant(db, 7, "own-quest", 15, "fixture");
    var level3 = new CharacterProgressionDao.State(3, 0, 8);
    need(first.applied() && first.amount() == 30 && first.after().equals(level3), "two level transitions");
    var duplicate = CharacterProgressionDao.grant(db, 7, "own-quest", 15, "fixture");
    need(!duplicate.applied() && duplicate.after().equals(level3), "repeat payout");
    var capped = CharacterProgressionDao.grant(db, 7, "next-quest", 100, "fixture");
    need(capped.after().equals(new CharacterProgressionDao.State(3, 50, 8)), "max-level cap");
    try (var statement = db.createStatement()) {
      statement.execute("DELETE FROM character_exp_curve WHERE level=3");
    }
    try {
      CharacterProgressionDao.grant(db, 7, "missing-curve", 1, "fixture");
      throw new AssertionError("missing curve silently credited");
    } catch (IllegalStateException expected) {
      need(expected.getMessage().contains("Missing experience curve"), "unexpected failure");
    }
    need(CharacterProgressionDao.state(db, 7).equals(capped.after()), "failed grant changed character");
    try (var query = db.createStatement(); var result = query.executeQuery(
        "SELECT COUNT(*),SUM(amount),SUM(base_amount),SUM(multiplier) FROM character_exp_event")) {
      need(result.next() && result.getInt(1) == 2 && result.getInt(2) == 230
          && result.getInt(3) == 115 && result.getInt(4) == 4, "event accounting");
    }
    System.out.println("PASS two levels, exact threshold, 8 SP, idempotent repeat, cap 50, "
        + "two ledger rows, missing curve unchanged");
  }

  private static void monsterRows(Connection db) throws Exception {
    var commands = List.of(
        "CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY,Id,StageType,Level,IsStageLevelByPlayer,EnableGiveExpWhenNpcDie)",
        "INSERT INTO StageInfo VALUES(1,'on','STAGE',1,'true','true'),(2,'off','STAGE',1,'false','false')",
        "CREATE TABLE monster_exp_setting(key PRIMARY KEY,value)",
        "INSERT INTO monster_exp_setting VALUES('stage_default_give_exp','true'),('npc_default_give_exp','true'),"
            + "('rate_min',0),('rate_max',2),('grant_min',1),('grant_max',10000),('dead_player_rate',0.5)",
        "CREATE TABLE monster_exp_curve(level PRIMARY KEY,base_exp)",
        "INSERT INTO monster_exp_curve VALUES(1,12)",
        "CREATE TABLE monster_exp_multiplier(kind,name,multiplier)",
        "INSERT INTO monster_exp_multiplier VALUES('CLASS','basic',1.7),('RANK','NORMAL',0.8)",
        "CREATE TABLE monster_exp_level_diff(min_difference,max_difference,slope,intercept)",
        "INSERT INTO monster_exp_level_diff VALUES(-200,200,0,1)",
        "CREATE TABLE monster_exp_death(character_id,run_id,stage_id,sector_id,npc_serial,npc_id,npc_level,"
            + "amount,reason,PRIMARY KEY(character_id,run_id,stage_id,npc_serial))",
        "CREATE TABLE monster_loot_npc_definition(npc_id PRIMARY KEY,definition_xml)",
        "CREATE TABLE Npc(row_id INTEGER PRIMARY KEY,Id,RaceId,Ignorable,AiScript,HpGaugeLine)");
    try (var statement = db.createStatement()) {
      for (String command : commands) {
        statement.execute(command);
      }
    }
    for (String id : List.of("base", "fixed", "disabled", "friend", "zero")) {
      String content = switch (id) {
        case "fixed" -> explicitExperience("9.75");
        case "disabled" -> "<GiveExpWhenDie value='false'/>";
        case "zero" -> explicitExperience("0");
        default -> "";
      };
      try (var insert = db.prepareStatement("INSERT INTO monster_loot_npc_definition VALUES(?,?)")) {
        insert.setString(1, id);
        insert.setString(2, "<item><Level value='1'/><ClassType value='basic'/>" + content + "</item>");
        insert.executeUpdate();
      }
      try (var insert = db.prepareStatement("INSERT INTO Npc(Id,RaceId,Ignorable,AiScript) VALUES(?,'actor',?,'walk')")) {
        insert.setString(1, id);
        insert.setString(2, id.equals("friend") ? "true" : "false");
        insert.executeUpdate();
      }
    }
  }

  private static String explicitExperience(String value) {
    return "<DefaultStatus><item type='pair'><key value='Exp'/><value value='" + value
        + "'/></item></DefaultStatus>";
  }

  private static void pay(MonsterExperienceDao dao, int serial, String stage, String npc,
      double bonus, boolean dead, long amount, String reason) {
    var first = dao.death(7, "ordinary", stage, "room", serial, npc, bonus, dead);
    var repeat = dao.death(7, "ordinary", stage, "room", serial, npc, bonus, dead);
    need(first.applied() && first.amount() == amount && first.reason().equals(reason),
        "incorrect native XP " + first);
    need(!repeat.applied() && repeat.amount() == 0 && repeat.reason().equals("REPLAY"), "repeat credited");
  }

  private static void setSql(Database db, String sql) throws Exception {
    try (var connection = db.open(); var statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  private static long count(Database db, String sql) throws Exception {
    try (var connection = db.open();
        var statement = connection.createStatement();
        var rows = statement.executeQuery(sql)) {
      need(rows.next(), "count missing");
      return rows.getLong(1);
    }
  }

  private static void dbRejected(Runnable request, String marker) {
    try {
      request.run();
      throw new AssertionError("SQLite write unexpectedly succeeded");
    } catch (IllegalStateException failure) {
      Throwable primary = failure.getCause();
      need(primary != null && primary.getMessage().contains(marker),
          "original SQLite write error lost: " + primary);
    }
  }

  private static void monsterGrants(Path file) throws Exception {
    try (var store = new Database(file.toString())) {
      try (var connection = store.open()) {
        schema(connection);
        monsterRows(connection);
      }
      NpcClassifier.bindSources(file.getParent().toString(), store);
      var dao = new MonsterExperienceDao(store);
      pay(dao, 1, "on", "base", 0.25, false, 40, "GRANTED");
      pay(dao, 2, "on", "fixed", 0, true, 8, "GRANTED");
      pay(dao, 3, "off", "base", 0, false, 0, "STAGE_DISABLED");
      pay(dao, 4, "on", "disabled", 0, false, 0, "NPC_DISABLED");
      pay(dao, 5, "on", "friend", 0, false, 0, "NOT_HOSTILE");
      pay(dao, 6, "on", "zero", 0, false, 0, "ZERO_REWARD");
      need(count(store, "SELECT COUNT(*) FROM monster_exp_death") == 6, "six original death rows");
      need(count(store, "SELECT SUM(amount) FROM character_exp_event") == 48, "original two grants");
      System.out.println("PASS native curves, configured/explicit amount, player death, "
          + "four exclusions and repeats");
      verifyRetry(store, dao);
    } finally {
      NpcClassifier.bindSources(file.getParent().toString(), null);
    }
  }

  private static void verifyRetry(Database store, MonsterExperienceDao dao) throws Exception {
    setSql(store, "CREATE TRIGGER xp_fault BEFORE INSERT ON monster_exp_death"
        + " BEGIN SELECT RAISE(ROLLBACK,'xp-receipt-write'); END");
    dbRejected(() -> dao.death(7, "ordinary", "on", "room", 7, "base", 0, false), "xp-receipt-write");
    need(count(store, "SELECT COUNT(*) FROM character_exp_event") == 2, "rolled-back XP event survived");
    setSql(store, "DROP TRIGGER xp_fault");
    pay(dao, 7, "on", "base", 0, false, 32, "GRANTED");
    var progression = new CharacterProgressionDao(store);
    setSql(store, "CREATE TRIGGER grant_fault BEFORE INSERT ON character_exp_event"
        + " BEGIN SELECT RAISE(ROLLBACK,'standalone-grant-write'); END");
    dbRejected(() -> progression.grant(7, "quest:retry", 2, "QUEST"), "standalone-grant-write");
    setSql(store, "DROP TRIGGER grant_fault");
    need(progression.grant(7, "quest:retry", 2, "QUEST").applied(), "failed standalone retry");
    need(!progression.grant(7, "quest:retry", 2, "QUEST").applied(), "standalone replay credited");
    need(count(store, "SELECT SUM(amount) FROM character_exp_event") == 84, "wrong final grant journal");
    System.out.println("PASS two real SQLite rollback failures preserved; both monetary-neutral XP retries once");
  }

  private static void ignoredDeath(Path file) throws Exception {
    need(!Files.exists(file), "refuse an existing database");
    try (var store = new Database(file.toString())) {
      try (var connection = store.open()) {
        schema(connection);
        monsterRows(connection);
      }
      NpcClassifier.bindSources(file.getParent().toString(), store);
      var dao = new MonsterExperienceDao(store);
      setSql(store, "CREATE TRIGGER xp_ignored BEFORE INSERT ON monster_exp_death BEGIN "
          + "UPDATE game_character SET exp=999 WHERE id=7; SELECT RAISE(IGNORE); END");
      dbRejected(() -> dao.death(7, "ordinary", "on", "room", 81, "base", 0, false),
          "Monster XP death receipt was not persisted");
      need(count(store, "SELECT COUNT(*) FROM monster_exp_death") == 0, "unrecorded death");
      need(count(store, "SELECT COUNT(*) FROM character_exp_event") == 0, "partial grant event");
      need(count(store, "SELECT level FROM game_character WHERE id=7") == 1, "partial level-up");
      need(count(store, "SELECT exp FROM game_character WHERE id=7") == 0, "ignored trigger side effect survived");
      setSql(store, "DROP TRIGGER xp_ignored");
      pay(dao, 81, "on", "base", 0, false, 32, "GRANTED");
      need(count(store, "SELECT COUNT(*) FROM monster_exp_death") == 1, "retry receipt");
      need(count(store, "SELECT SUM(amount) FROM character_exp_event") == 32, "retry paid once");
      need(count(store, "SELECT level FROM game_character WHERE id=7") == 3, "retry exact level");
      need(count(store, "SELECT exp FROM game_character WHERE id=7") == 2, "retry exact experience");
    } finally {
      NpcClassifier.bindSources(file.getParent().toString(), null);
    }
    System.out.println("XP_IGNORED_RECEIPT rollback grant/level/trigger, retry exactly 32 XP, replay zero");
  }

  private static void questCursorFailure(Path file, String mode) throws Exception {
    need(!Files.exists(file), "refuse an existing database");
    var solo = new org.jfzr.balance.SoloBalance(true, 0, 0, 0, 1, 150, 0);
    try (var store = new Database(file.toString(), solo)) {
      try (var connection = store.open()) {
        schema(connection);
        monsterRows(connection);
        org.jfzr.balance.SoloProgressionPolicy.init(connection, true);
      }
      seedOwnedSoloQuest(store, mode);
      NpcClassifier.bindSources(file.getParent().toString(), store);
      var dao = new MonsterExperienceDao(store);
      setSql(store, cursorTrigger(mode));
      dbRejected(() -> dao.death(7, "ordinary", "on", "room", 99, "base", 0, false),
          "Solo quest XP cursor was not persisted");
      long initial = mode.equals("update") ? 1 : 0;
      need(count(store, "SELECT COUNT(*) FROM solo_quest_cursor WHERE character_id=7") == initial,
          "cursor fault left a row");
      need(count(store, "SELECT COUNT(*) FROM character_exp_event") == 1, "partial grant event");
      need(count(store, "SELECT COUNT(*) FROM monster_exp_death") == 0, "partial death receipt");
      need(count(store, "SELECT exp FROM game_character WHERE id=7") == 0, "partial XP or trigger mutation");
      setSql(store, "DROP TRIGGER cursor_fault");
      pay(dao, 99, "on", "base", 0, false, 1532, "GRANTED");
      pay(dao, 100, "on", "base", 0, false, 32, "GRANTED");
      need(count(store, "SELECT last_event FROM solo_quest_cursor WHERE character_id=7") == 1,
          "quest cursor did not advance");
      need(count(store, "SELECT sum(amount) FROM character_exp_event") == 1564,
          "quest XP was repeated or lost");
      need(count(store, "SELECT last_event FROM solo_quest_cursor WHERE character_id=8") == 123,
          "unrelated synthetic character cursor changed");
    } finally {
      NpcClassifier.bindSources(file.getParent().toString(), null);
    }
    System.out.println("SOLO_CURSOR " + mode + " full rollback; actual death retry 1532, next 32, replay 0");
  }

  private static void seedOwnedSoloQuest(Database store, String mode) throws Exception {
    setSql(store, "UPDATE character_exp_curve SET required_exp=required_exp*1000");
    setSql(store, "CREATE TABLE quest_rule_definition(quest_id PRIMARY KEY,category,level)");
    setSql(store, "INSERT INTO quest_rule_definition VALUES('owned','MAIN',1)");
    setSql(store, "INSERT INTO character_exp_event(character_id,event_key,amount,source) "
        + "VALUES(7,'quest:owned:submit',0,'quest')");
    setSql(store, "INSERT INTO solo_quest_cursor VALUES(8,123)");
    if (mode.equals("update")) {
      setSql(store, "INSERT INTO solo_quest_cursor VALUES(7,0)");
    }
  }

  private static String cursorTrigger(String mode) {
    String prefix = "CREATE TRIGGER cursor_fault ";
    String action = switch (mode) {
      case "insert" -> "BEFORE INSERT ON solo_quest_cursor WHEN NEW.character_id=7 BEGIN "
          + "UPDATE game_character SET exp=999 WHERE id=7; SELECT RAISE(IGNORE); END";
      case "update" -> "BEFORE UPDATE ON solo_quest_cursor WHEN NEW.character_id=7 BEGIN "
          + "UPDATE game_character SET exp=999 WHERE id=7; SELECT RAISE(IGNORE); END";
      case "deleted" -> "AFTER INSERT ON solo_quest_cursor WHEN NEW.character_id=7 BEGIN "
          + "DELETE FROM solo_quest_cursor WHERE character_id=7; END";
      case "rewritten" -> "AFTER INSERT ON solo_quest_cursor WHEN NEW.character_id=7 BEGIN "
          + "UPDATE solo_quest_cursor SET last_event=0 WHERE character_id=7; END";
      default -> throw new IllegalArgumentException(mode);
    };
    return prefix + action;
  }

  private static void growthRules(Connection db) throws Exception {
    try (var statement = db.createStatement()) {
      statement.execute("INSERT INTO SkillPointPerLevelInfo VALUES(2,'(3,5)',7,'SkillPointInfo','1')");
      statement.execute("INSERT INTO SkillPointPerLevelInfo VALUES(3,'(6,75)',2,'SkillPointInfo','1')");
      need(CharacterProgressionDao.initialSp(db, 7, 75) == 162, "first original band wins at shared level");
      try {
        CharacterProgressionDao.initialSp(db, 7, 76);
        throw new AssertionError("gap silently assigned points");
      } catch (IllegalStateException expected) {
        need(expected.getMessage().contains("level 76"), "lost first missing level");
      }
      statement.execute("DROP TABLE SkillPointPerLevelInfo");
      need(CharacterProgressionDao.initialSp(db, 7, 1) == 0, "level one must not query growth rules");
    }
    System.out.println("PASS original row priority, exact 75-level total, first gap and no level-one lookup");
  }

  private static void verifyLevelRewardEndpoints() throws Exception {
    Path dir = Files.createTempDirectory("p19-level-rewards-");
    Path dbFile = dir.resolve("rewards.db");
    try (var store = new Database(dbFile.toString())) {
      seedLevelRewardFixture(store);
      verifyDailyBusinessDayAndConcurrency(store);
      verifyLevelPointValidation(store);
      verifyLevelMilestoneAtomicity(store);
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS 0x1F72/0x60ED/0x31BA UTC+8 business day, concurrency, point check, and atomic rollback");
  }

  private static void seedLevelRewardFixture(Database store) throws Exception {
    try (var conn = store.open(); var st = conn.createStatement()) {
      schema(conn);
      st.execute("ALTER TABLE game_character ADD COLUMN gold INTEGER NOT NULL DEFAULT 1000");
      st.execute("CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
      st.execute("CREATE TABLE character_inventory_expansion(character_id INT, paid_expand_level INT)");
      st.execute("CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
      st.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INT, "
          + "MaxPossessionLimit INT, Grade TEXT, EquipInfo_MaxDurability REAL, EquipInfo_EquipPart TEXT, ItemLevel TEXT, "
          + "UsableInfo_UseEffect TEXT, EquipInfo_InitialEnhanceLevel TEXT, EnhanceInfo_InitialEnhanceLevel TEXT)");
      st.execute("CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, slot_key INT, "
          + "slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, item_row_id INT, grade TEXT, durability REAL, "
          + "stack_count INT, equipped INT, tab INT, enhance_level INT DEFAULT 0, option_choice TEXT, UNIQUE(character_id, tab, slot_index))");
      st.execute("CREATE TABLE p8_levelup_reward(character_id INTEGER NOT NULL, reward_level INTEGER NOT NULL, "
          + "claimed_at INTEGER NOT NULL, PRIMARY KEY(character_id, reward_level))");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,32,0,'GeneralInfo_CN.xml')");
      st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME_TAB',1,'ROLE')");
      st.execute("INSERT INTO ItemInfo VALUES(1,'Event_Bind_EnhanceStone','CONSUME_TAB',99,0,'MIDDLE',0.0,'','18','','0','0')");
      st.execute("INSERT INTO game_character(id,class_id,level,exp,updated_at,gold) VALUES(8,1,40,0,NULL,1000)");
    }
  }

  private static void verifyDailyBusinessDayAndConcurrency(Database store) throws Exception {
    Instant beforeCut = Instant.parse("2026-12-28T21:59:59Z"); // UTC+8 2026-12-29 05:59:59 -> 2026-12-28
    Instant atCut = Instant.parse("2026-12-28T22:00:00Z"); // UTC+8 2026-12-29 06:00:00 -> 2026-12-29
    Instant utcMidnight = Instant.parse("2026-12-29T00:00:00Z"); // UTC+8 2026-12-29 08:00:00 -> 2026-12-29
    need(DailyGrants.businessDay(beforeCut).equals(LocalDate.of(2026, 12, 28)), "before 06:00 UTC+8 day");
    need(DailyGrants.businessDay(atCut).equals(LocalDate.of(2026, 12, 29)), "at 06:00 UTC+8 day");
    need(DailyGrants.businessDay(utcMidnight).equals(LocalDate.of(2026, 12, 29)), "at 08:00 UTC+8 day");
    expectIllegalArg(() -> LevelRewardActions.claimDailyLevelUp(store, 7, beforeCut), "un-leveled 0x1F72");
    try (var conn = store.open()) {
      ProgressionRewardGrantor.recordLevelUp(conn, 8, 1, DailyGrants.businessDay(atCut));
    }
    var boundaryClaim = LevelRewardActions.claimDailyLevelUp(store, 8, atCut);
    need(boundaryClaim.resultCode() == 0 && boundaryClaim.grant().newlyClaimed()
        && boundaryClaim.businessDay().equals("2026-12-29"), "0x1F72 boundary day key");
    var sameDayAfterUtcMidnight = LevelRewardActions.claimDailyLevelUp(store, 8, utcMidnight);
    need(sameDayAfterUtcMidnight.resultCode() != 0 && !sameDayAfterUtcMidnight.grant().newlyClaimed(),
        "0x1F72 must not double-claim across UTC 00:00");
    var progression = new CharacterProgressionDao(store);
    need(progression.grant(7, "lv-daily-race", 15, "fixture").after().level() == 3, "character 7 reached lv3");
    long goldBefore = count(store, "SELECT gold FROM game_character WHERE id=7");
    int threads = 6;
    var gate = new CountDownLatch(1);
    var pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<LevelRewardActions.DailyClaim>> futures = new ArrayList<>();
      Instant now = Instant.now();
      for (int i = 0; i < threads; i++) {
        futures.add(pool.submit(() -> {
          gate.await();
          return LevelRewardActions.claimDailyLevelUp(store, 7, now);
        }));
      }
      gate.countDown();
      int ok = 0;
      int dup = 0;
      for (var f : futures) {
        var claim = f.get(30, TimeUnit.SECONDS);
        if (claim.resultCode() == 0 && claim.grant().newlyClaimed()) {
          ok++;
        } else if (claim.resultCode() != 0 && !claim.grant().newlyClaimed()) {
          dup++;
        }
      }
      need(ok == 1 && dup == threads - 1, "concurrent 0x1F72 ok=" + ok + " dup=" + dup);
    } finally {
      pool.shutdownNow();
      need(pool.awaitTermination(10, TimeUnit.SECONDS), "pool stopped");
    }
    need(count(store, "SELECT gold FROM game_character WHERE id=7") == goldBefore + 650L,
        "concurrent 0x1F72 credited once");
  }

  private static void verifyLevelPointValidation(Database store) throws Exception {
    try (var conn = store.open(); var st = conn.createStatement()) {
      st.execute("INSERT INTO game_character(id,class_id,level,exp,updated_at,gold) VALUES(9,1,20,0,NULL,1000)");
    }
    expectIllegalArg(() -> LevelRewardActions.claimLevelUpPoint(store, 9), "0-point character 0x60ED");
    var first = LevelRewardActions.claimLevelUpPoint(store, 7);
    var second = LevelRewardActions.claimLevelUpPoint(store, 7);
    var dup = LevelRewardActions.claimLevelUpPoint(store, 7);
    need(first.resultCode() == 0 && first.grant().newlyClaimed() && "pt_10".equals(first.grant().rewardKey()),
        "first 0x60ED milestone");
    need(second.resultCode() == 0 && second.grant().newlyClaimed() && "pt_20".equals(second.grant().rewardKey()),
        "second 0x60ED milestone");
    need(dup.resultCode() != 0 && !dup.grant().newlyClaimed(), "duplicate 0x60ED non-zero error");
    expectIllegalArg(() -> ProgressionRewardGrantor.grantLevelPointReward(store, 7, 30), "over-threshold 0x60ED");
  }

  private static void verifyLevelMilestoneAtomicity(Database store) throws Exception {
    setSql(store, "UPDATE game_character SET gold=" + (Integer.MAX_VALUE - 100) + " WHERE id=7");
    long stonesBefore = count(store, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=7");
    expectIllegalArg(() -> LevelRewardActions.claimLevelRewardAtomic(store, 7, 2), "gold overflow 0x31BA");
    need(count(store, "SELECT COUNT(*) FROM progression_reward_claim WHERE character_id=7 AND reward_scope='LEVEL_UP'") == 0
        && count(store, "SELECT COUNT(*) FROM p8_levelup_reward WHERE character_id=7") == 0
        && count(store, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=7") == stonesBefore,
        "gold overflow rolled back 0x31BA completely");
    setSql(store, "UPDATE game_character SET gold=5000 WHERE id=7");
    setSql(store, "CREATE TRIGGER p8_abort BEFORE INSERT ON p8_levelup_reward BEGIN SELECT RAISE(ABORT,'p8-fail'); END");
    try {
      LevelRewardActions.claimLevelRewardAtomic(store, 7, 2);
      throw new AssertionError("p8_levelup_reward failure unexpectedly committed");
    } catch (SQLException expected) {
      need(expected.getMessage().contains("p8-fail"), "unexpected SQL error");
    } finally {
      setSql(store, "DROP TRIGGER p8_abort");
    }
    need(count(store, "SELECT COUNT(*) FROM progression_reward_claim WHERE character_id=7 AND reward_scope='LEVEL_UP'") == 0
        && count(store, "SELECT COUNT(*) FROM p8_levelup_reward WHERE character_id=7") == 0
        && count(store, "SELECT gold FROM game_character WHERE id=7") == 5000
        && count(store, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=7") == stonesBefore,
        "p8_levelup_reward ABORT rolled back progression_reward_claim, gold, and items");
    setSql(store, "CREATE TRIGGER p8_ignore BEFORE INSERT ON p8_levelup_reward BEGIN SELECT RAISE(IGNORE); END");
    try {
      LevelRewardActions.claimLevelRewardAtomic(store, 7, 2);
      throw new AssertionError("p8_levelup_reward IGNORE unexpectedly committed");
    } catch (SQLException expected) {
      need(expected.getMessage().contains("p8_levelup_reward"), "missing ignore detection");
    } finally {
      setSql(store, "DROP TRIGGER p8_ignore");
    }
    need(count(store, "SELECT COUNT(*) FROM progression_reward_claim WHERE character_id=7 AND reward_scope='LEVEL_UP'") == 0
        && count(store, "SELECT gold FROM game_character WHERE id=7") == 5000, "p8_levelup_reward IGNORE rolled back");
    var ok = LevelRewardActions.claimLevelRewardAtomic(store, 7, 2);
    var dup = LevelRewardActions.claimLevelRewardAtomic(store, 7, 2);
    need(ok.resultCode() == 0 && ok.grant().newlyClaimed() && ok.claimedLevels().equals(List.of(2)),
        "0x31BA retry committed");
    need(dup.resultCode() != 0 && !dup.grant().newlyClaimed() && dup.claimedLevels().equals(List.of(2)),
        "0x31BA duplicate returns non-zero");
    need(count(store, "SELECT COUNT(*) FROM p8_levelup_reward WHERE character_id=7 AND reward_level=2") == 1
        && count(store, "SELECT gold FROM game_character WHERE id=7") == 7000, "0x31BA tables and gold consistent");
    setSql(store, "INSERT INTO p8_levelup_reward(character_id,reward_level,claimed_at) VALUES(7,3,1)");
    var legacyDup = LevelRewardActions.claimLevelRewardAtomic(store, 7, 3);
    need(legacyDup.resultCode() != 0 && !legacyDup.grant().newlyClaimed()
        && legacyDup.claimedLevels().equals(List.of(2, 3))
        && count(store, "SELECT gold FROM game_character WHERE id=7") == 7000, "legacy p8_levelup_reward honored");
  }

  @FunctionalInterface
  private interface ThrowingCall {
    void run() throws Exception;
  }

  private static void expectIllegalArg(ThrowingCall call, String label) throws Exception {
    try {
      call.run();
      throw new AssertionError("Expected IllegalArgumentException: " + label);
    } catch (IllegalArgumentException expected) {
      // expected rejection
    }
  }


  private static void seedBattlePassFixture(Database store) throws Exception {
    var ddl = List.of(
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,name TEXT,class_id INT,level INT,gold INTEGER,exp INTEGER,updated_at INTEGER)",
        "CREATE TABLE character_inventory_expansion(character_id INT,paid_expand_level INT)",
        "CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INT,SlotSize INT,CashInventoryNumber INT,src_file TEXT)",
        "CREATE TABLE inventory_tab_map(code TEXT,tab_value INT,scope TEXT)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,InventoryTab TEXT,MaxStackCount INT,MaxPossessionLimit INT,Grade TEXT,EquipInfo_MaxDurability REAL)",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INT,slot_key INT,slot_index INT,item_serial INT,item_serial_hi INT,item_id TEXT,item_row_id INT,grade TEXT,durability REAL,stack_count INT,equipped INT,tab INT,enhance_level INT DEFAULT 0,option_choice TEXT,UNIQUE(character_id,tab,slot_index))",
        "INSERT INTO game_character VALUES(7,'Hero',1,20,1000,0,0)",
        "INSERT INTO InventoryExtendLevelInfo VALUES(1,32,0,'GeneralInfo_CN.xml')",
        "INSERT INTO inventory_tab_map VALUES('CONSUME_TAB',1,'ROLE')",
        "INSERT INTO ItemInfo VALUES(5,'Event_Bind_EnhanceStone','CONSUME_TAB',99,10,'MIDDLE',0.0)");
    for (String sql : ddl) {
      setSql(store, sql);
    }
  }

  private static java.util.Map<String, Object> claimBp(
      org.jfzr.data.dao.P12WaveStateDao dao, int characterId, int grade, int step) {
    byte[] body = new org.jfzr.protocol.PacketWriter().u32(grade).u32(step).toByteArray();
    var pkt = new org.jfzr.protocol.Packet(org.jfzr.feature.P12ProgressionMiscService.OP_REWARD_BATTLE_PASS, body);
    var session = new org.jfzr.session.Session("bp-proof", null, org.jfzr.session.Stage.GAME);
    session.playerSerial(701);
    var out = new java.util.LinkedHashMap<String, Object>();
    org.jfzr.feature.P12ProgressionMiscService.handleWave4(dao, characterId, session, "DailyTodoSystem", pkt, out);
    return out;
  }

  private static void battlePassAuthorityAndSync(Path file) throws Exception {
    need(!Files.exists(file), "refuse an existing database");
    try (var store = new Database(file.toString())) {
      seedBattlePassFixture(store);
      var dao = new org.jfzr.data.dao.P12WaveStateDao(store);
      var stepZero = claimBp(dao, 7, 1, 0);
      need(Integer.valueOf(org.jfzr.feature.BattlePassRewardService.RESULT_INVALID_REQUEST).equals(stepZero.get("Result"))
          && !stepZero.containsKey(org.jfzr.feature.P12StockSaveBridge.STOCK_GOLD_SYNC_KEY), "step=0 must fail");
      var lockedStep = claimBp(dao, 7, 1, 1);
      need(Integer.valueOf(org.jfzr.feature.BattlePassRewardService.RESULT_STEP_LOCKED).equals(lockedStep.get("Result")),
          "locked step must fail");
      org.jfzr.feature.BattlePassRewardService.advanceProgress(dao, 7, "S1", 3);
      var lockedGrade = claimBp(dao, 7, 2, 1);
      need(Integer.valueOf(org.jfzr.feature.BattlePassRewardService.RESULT_GRADE_LOCKED).equals(lockedGrade.get("Result")),
          "locked grade must fail");
      need(count(store, "SELECT COUNT(*) FROM progression_reward_claim") == 0
          && count(store, "SELECT gold FROM game_character WHERE id=7") == 1000
          && count(store, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=7") == 0,
          "rejected claims mutated DB");
      org.jfzr.feature.BattlePassRewardService.configureSeason(
          dao, "S1", false, org.jfzr.feature.BattlePassRewardService.MAX_STEP, 2);
      need(Integer.valueOf(org.jfzr.feature.BattlePassRewardService.RESULT_SEASON_INACTIVE)
          .equals(claimBp(dao, 7, 1, 1).get("Result")), "inactive season must fail");
      org.jfzr.feature.BattlePassRewardService.configureSeason(
          dao, "S1", true, org.jfzr.feature.BattlePassRewardService.MAX_STEP, 2);
      var ok = claimBp(dao, 7, 1, 2);
      need(Integer.valueOf(0).equals(ok.get("Result")) && Boolean.TRUE.equals(ok.get("RewardGranted"))
          && Boolean.TRUE.equals(ok.get(org.jfzr.feature.P12StockSaveBridge.STOCK_GOLD_SYNC_KEY))
          && ok.get(org.jfzr.feature.P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY) instanceof List<?> items && !items.isEmpty(),
          "valid claim must grant and mark gold+item sync");
      need(count(store, "SELECT gold FROM game_character WHERE id=7") == 1500
          && count(store, "SELECT SUM(stack_count) FROM character_inventory WHERE character_id=7") == 1,
          "valid claim DB balances mismatch");
      org.jfzr.feature.BattlePassRewardService.unlockGrade(dao, 7, "S1", 2, true);
      setSql(store, "INSERT INTO p12_cashshop_entitlement"
          + "(character_id,product_key,quantity,expires_at,updated_at) "
          + "VALUES(7,'battle_pass:S1:1',1," + (System.currentTimeMillis() + 3_600_000L) + ",unixepoch())");
      verifyBattlePassConcurrencyAndRollback(store, dao);
    }
    System.out.println("PASS battle-pass auth, step=0 block, season gate, concurrent dedup, rollback, and asset sync");
  }

  private static void verifyBattlePassConcurrencyAndRollback(
      Database store, org.jfzr.data.dao.P12WaveStateDao dao) throws Exception {
    var gate = new java.util.concurrent.CountDownLatch(1);
    var pool = java.util.concurrent.Executors.newFixedThreadPool(6);
    var futures = new java.util.ArrayList<java.util.concurrent.Future<java.util.Map<String, Object>>>();
    try {
      for (int i = 0; i < 6; i++) {
        futures.add(pool.submit(() -> {
          gate.await();
          return claimBp(dao, 7, 2, 3);
        }));
      }
      gate.countDown();
      int granted = 0;
      int duplicates = 0;
      for (var future : futures) {
        var res = future.get(30, java.util.concurrent.TimeUnit.SECONDS);
        if (Integer.valueOf(0).equals(res.get("Result"))) {
          need(Boolean.TRUE.equals(res.get(org.jfzr.feature.P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)), "sync missing");
          granted++;
        } else if (Integer.valueOf(org.jfzr.feature.BattlePassRewardService.RESULT_ALREADY_CLAIMED)
            .equals(res.get("Result"))) {
          need(!res.containsKey(org.jfzr.feature.P12StockSaveBridge.STOCK_GOLD_SYNC_KEY), "dup must not sync");
          duplicates++;
        }
      }
      need(granted == 1 && duplicates == 5, "concurrent claims granted=" + granted + " dup=" + duplicates);
    } finally {
      pool.shutdownNow();
    }
    need(count(store, "SELECT gold FROM game_character WHERE id=7") == 3000, "concurrent gold mismatch");
    setSql(store, "UPDATE game_character SET gold=" + (Integer.MAX_VALUE - 10) + " WHERE id=7");
    var overflow = claimBp(dao, 7, 1, 3);
    need(Integer.valueOf(org.jfzr.feature.BattlePassRewardService.RESULT_DELIVERY_FAILED).equals(overflow.get("Result"))
        && !overflow.containsKey(org.jfzr.feature.P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)
        && count(store, "SELECT COUNT(*) FROM progression_reward_claim WHERE reward_key='S1_g1_s3'") == 0,
        "gold overflow must roll back claim and item");
    setSql(store, "UPDATE game_character SET gold=3000 WHERE id=7");
    setSql(store, "UPDATE ItemInfo SET MaxPossessionLimit=3 WHERE Id='Event_Bind_EnhanceStone'");
    var bagFull = claimBp(dao, 7, 1, 3);
    need(Integer.valueOf(org.jfzr.feature.BattlePassRewardService.RESULT_DELIVERY_FAILED).equals(bagFull.get("Result"))
        && !bagFull.containsKey(org.jfzr.feature.P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)
        && count(store, "SELECT COUNT(*) FROM progression_reward_claim WHERE reward_key='S1_g1_s3'") == 0
        && count(store, "SELECT gold FROM game_character WHERE id=7") == 3000,
        "full inventory must roll back claim and gold");
    setSql(store, "UPDATE ItemInfo SET MaxPossessionLimit=10 WHERE Id='Event_Bind_EnhanceStone'");
    setSql(store, "CREATE TRIGGER bp_fault BEFORE INSERT ON progression_reward_claim "
        + "BEGIN SELECT RAISE(ROLLBACK,'bp-db-fault'); END");
    dbRejected(() -> claimBp(dao, 7, 1, 3), "bp-db-fault");
    setSql(store, "DROP TRIGGER bp_fault");
  }

  private static void verifyCrossSectorIdempotencyAndMigration() throws Exception {
    Path dir = Files.createTempDirectory("p19-poc2-xp-");
    Path dbFile = dir.resolve("poc2.db");
    Path legacyFile = dir.resolve("legacy.db");
    try {
      verifyPoc2CrossSectorReplay(dir, dbFile);
      verifyLegacyDuplicateMigration(dir, legacyFile);
    } finally {
      for (Path p : List.of(dbFile, legacyFile)) {
        Files.deleteIfExists(p);
        Files.deleteIfExists(p.resolveSibling(p.getFileName() + "-wal"));
        Files.deleteIfExists(p.resolveSibling(p.getFileName() + "-shm"));
      }
      Files.deleteIfExists(dir);
    }
  }

  private static void verifyPoc2CrossSectorReplay(Path dir, Path dbFile) throws Exception {
    try (var store = new Database(dbFile.toString())) {
      try (var connection = store.open(); var st = connection.createStatement()) {
        schema(connection);
        monsterRows(connection);
        st.execute("UPDATE gameplay_setting SET value='1' WHERE key='progression.experience_multiplier'");
        st.execute("UPDATE character_exp_curve SET required_exp=1000 WHERE level=1");
        st.execute("CREATE TABLE IF NOT EXISTS NamedNpc(row_id INTEGER PRIMARY KEY, Id TEXT, BaseNpcId TEXT, Rank TEXT, Ignorable TEXT)");
        try (var insert = connection.prepareStatement("INSERT INTO monster_loot_npc_definition VALUES(?,?)")) {
          insert.setString(1, "poc2");
          insert.setString(2, "<item><Level value='1'/><ClassType value='basic'/>" + explicitExperience("100") + "</item>");
          insert.executeUpdate();
        }
        st.execute("INSERT INTO Npc(Id,RaceId,Ignorable,AiScript) VALUES('poc2','actor','false','walk')");
      }
      NpcClassifier.bindSources(dir.toString(), store);
      var dao = new MonsterExperienceDao(store);
      var first = dao.death(7, "run-poc2", "on", "sec1", 5001, "poc2", 0.0, false);
      need(first.applied() && first.amount() == 100 && "GRANTED".equals(first.reason()),
          "PoC-2 first grant mismatch: " + first);
      var replay = dao.death(7, "run-poc2", "on", "sec2", 5001, "poc2", 0.0, false);
      need(!replay.applied() && replay.amount() == 0 && "REPLAY".equals(replay.reason()),
          "PoC-2 cross-sector replay must return REPLAY: " + replay);
      need(count(store, "SELECT exp FROM game_character WHERE id=7") == 100, "PoC-2 exp inflated");
      need(count(store, "SELECT COUNT(*) FROM monster_exp_death") == 1, "PoC-2 duplicate death row");
      need(count(store, "SELECT COUNT(*) FROM character_exp_event") == 1, "PoC-2 duplicate exp event");
      var otherMonster = dao.death(7, "run-poc2", "on", "sec2", 5002, "poc2", 0.0, false);
      need(otherMonster.applied() && otherMonster.amount() == 100, "different serial in sec2 must grant");
      var nextRun = dao.death(7, "run-poc2-next", "on", "sec1", 5001, "poc2", 0.0, false);
      need(nextRun.applied() && nextRun.amount() == 100, "same serial in new run must grant");
      expectIllegalArg(() -> dao.death(7, "run-poc2", "on", "sec1", 6001, "missing_npc", 0.0, false),
          "Missing XP NPC definition passthrough");
      expectIllegalArg(() -> dao.death(7, "run-poc2", "unknown_stage", "sec1", 6002, "poc2", 0.0, false),
          "Unknown XP stage passthrough");
    } finally {
      NpcClassifier.bindSources(dir.toString(), null);
    }
    System.out.println("PASS PoC-2 cross-sector replay blocked, eventKey narrowed, IllegalArgumentException passthrough");
  }

  private static void verifyLegacyDuplicateMigration(Path dir, Path legacyFile) throws Exception {
    try (var store = new Database(legacyFile.toString())) {
      try (var conn = store.open(); var st = conn.createStatement()) {
        st.execute("CREATE TABLE monster_exp_curve(level INTEGER PRIMARY KEY,base_exp INTEGER NOT NULL,source TEXT NOT NULL)");
        st.execute("CREATE TABLE monster_exp_multiplier(kind TEXT NOT NULL,name TEXT NOT NULL,multiplier REAL NOT NULL,source TEXT NOT NULL,PRIMARY KEY(kind,name))");
        st.execute("CREATE TABLE monster_exp_level_diff(min_difference INTEGER NOT NULL,max_difference INTEGER NOT NULL,slope REAL NOT NULL,intercept REAL NOT NULL,source TEXT NOT NULL,PRIMARY KEY(min_difference,max_difference))");
        st.execute("CREATE TABLE monster_exp_setting(key TEXT PRIMARY KEY,value TEXT NOT NULL,source TEXT NOT NULL)");
        st.execute("CREATE TABLE monster_exp_import(source TEXT PRIMARY KEY,imported_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
        st.execute("INSERT INTO monster_exp_import(source) VALUES('NpcStatus.lua + GeneralInfo_CN.xml v1')");
        st.execute("CREATE TABLE monster_exp_death(character_id INTEGER NOT NULL,run_id TEXT NOT NULL,"
            + "stage_id TEXT NOT NULL,sector_id TEXT NOT NULL,npc_serial INTEGER NOT NULL,npc_id TEXT NOT NULL,"
            + "npc_level INTEGER NOT NULL,amount INTEGER NOT NULL,reason TEXT NOT NULL,"
            + "created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,"
            + "PRIMARY KEY(character_id,run_id,stage_id,sector_id,npc_serial))");
        st.execute("INSERT INTO monster_exp_death(character_id,run_id,stage_id,sector_id,npc_serial,npc_id,npc_level,amount,reason) "
            + "VALUES(7,'legacy-run','on','sec1',5001,'poc2',1,100,'GRANTED'),"
            + "(7,'legacy-run','on','sec2',5001,'poc2',1,100,'GRANTED'),"
            + "(7,'legacy-run','on','sec2',5002,'poc2',1,100,'GRANTED')");
      }
      MonsterExperienceMigration.apply(store, dir.toString());
      MonsterExperienceMigration.apply(store, dir.toString());
      need(count(store, "SELECT COUNT(*) FROM monster_exp_death") == 2, "legacy duplicates not deduplicated");
      need(count(store, "SELECT COUNT(*) FROM monster_exp_death WHERE npc_serial=5001 AND sector_id='sec1'") == 1,
          "earliest rowid for serial 5001 must be retained");
      need(count(store, "SELECT COUNT(*) FROM sqlite_schema WHERE type='index' AND name='idx_monster_exp_death_run_serial'") == 1,
          "unique index missing after migration");
      try (var conn = store.open(); var st = conn.createStatement()) {
        st.executeUpdate("INSERT INTO monster_exp_death(character_id,run_id,stage_id,sector_id,npc_serial,npc_id,npc_level,amount,reason) "
            + "VALUES(7,'legacy-run','on','sec3',5001,'poc2',1,100,'GRANTED')");
        throw new AssertionError("unique index failed to reject cross-sector duplicate");
      } catch (SQLException expected) {
        need(expected.getMessage().contains("UNIQUE"), "expected UNIQUE constraint failure: " + expected);
      }
    }
    System.out.println("PASS legacy monster_exp_death duplicate cleanup and idempotent unique index migration");
  }

  public static void main(String[] args) throws Exception {
    if (args.length == 3 && args[0].equals("--solo-cursor")) {
      questCursorFailure(Path.of(args[1]), args[2]);
      return;
    }
    if (args.length == 2 && args[0].equals("--ignored-death")) {
      ignoredDeath(Path.of(args[1]));
      return;
    }
    try (var db = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      schema(db);
      run(db);
      growthRules(db);
    }
    verifyLevelRewardEndpoints();
    verifyCrossSectorIdempotencyAndMigration();
    P12EventDailyLimitProof.verify();
    if (args.length == 1) {
      Path file = Path.of(args[0]);
      need(!Files.exists(file), "refuse to use an existing player database");
      monsterGrants(file);
      ignoredDeath(file.resolveSibling(file.getFileName() + ".ignored"));
      battlePassAuthorityAndSync(file.resolveSibling(file.getFileName() + ".battlepass"));
    } else {
      Path tmp = Files.createTempDirectory("p19-bp-").resolve("battlepass.db");
      try {
        battlePassAuthorityAndSync(tmp);
      } finally {
        Files.deleteIfExists(tmp);
        Files.deleteIfExists(tmp.resolveSibling(tmp.getFileName() + "-wal"));
        Files.deleteIfExists(tmp.resolveSibling(tmp.getFileName() + "-shm"));
        Files.deleteIfExists(tmp.getParent());
      }
    }
  }
}
