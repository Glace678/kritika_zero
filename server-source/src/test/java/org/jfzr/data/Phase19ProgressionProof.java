// 【职责】用原创最小角色、升级曲线与无自动技能的普通 SQLite 库验证经验奖励。
// 【入口】调用真实 CharacterProgressionDao.grant；无需游戏密码、资源或原玩家数据。
// 【不变量】同一事件最多入账一次，跨级逐档扣经验和派技能点，满级保持原规则。
// 【复核】可同时对基线与候选 JAR 运行；逐项断言角色、技能点及事件明细。
package org.jfzr.data;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.MonsterExperienceDao;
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
            + "amount,reason,PRIMARY KEY(character_id,run_id,stage_id,sector_id,npc_serial))",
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
      org.jfzr.feature.BattlePassRewardService.configureSeason(dao, "S1", false, 100, 2);
      need(Integer.valueOf(org.jfzr.feature.BattlePassRewardService.RESULT_SEASON_INACTIVE)
          .equals(claimBp(dao, 7, 1, 1).get("Result")), "inactive season must fail");
      org.jfzr.feature.BattlePassRewardService.configureSeason(dao, "S1", true, 100, 2);
      var ok = claimBp(dao, 7, 1, 2);
      need(Integer.valueOf(0).equals(ok.get("Result")) && Boolean.TRUE.equals(ok.get("RewardGranted"))
          && Boolean.TRUE.equals(ok.get(org.jfzr.feature.P12StockSaveBridge.STOCK_GOLD_SYNC_KEY))
          && ok.get(org.jfzr.feature.P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY) instanceof List<?> items && !items.isEmpty(),
          "valid claim must grant and mark gold+item sync");
      need(count(store, "SELECT gold FROM game_character WHERE id=7") == 2500
          && count(store, "SELECT SUM(stack_count) FROM character_inventory WHERE character_id=7") == 1,
          "valid claim DB balances mismatch");
      org.jfzr.feature.BattlePassRewardService.unlockGrade(dao, 7, "S1", 2, true);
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
    need(count(store, "SELECT gold FROM game_character WHERE id=7") == 5250, "concurrent gold mismatch");
    setSql(store, "UPDATE game_character SET gold=" + (Integer.MAX_VALUE - 10) + " WHERE id=7");
    var overflow = claimBp(dao, 7, 1, 3);
    need(Integer.valueOf(org.jfzr.feature.BattlePassRewardService.RESULT_DELIVERY_FAILED).equals(overflow.get("Result"))
        && !overflow.containsKey(org.jfzr.feature.P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)
        && count(store, "SELECT COUNT(*) FROM progression_reward_claim WHERE reward_key='S1_g1_s3'") == 0,
        "gold overflow must roll back claim and item");
    setSql(store, "UPDATE game_character SET gold=5250 WHERE id=7");
    setSql(store, "UPDATE ItemInfo SET MaxPossessionLimit=3 WHERE Id='Event_Bind_EnhanceStone'");
    var bagFull = claimBp(dao, 7, 1, 3);
    need(Integer.valueOf(org.jfzr.feature.BattlePassRewardService.RESULT_DELIVERY_FAILED).equals(bagFull.get("Result"))
        && !bagFull.containsKey(org.jfzr.feature.P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)
        && count(store, "SELECT COUNT(*) FROM progression_reward_claim WHERE reward_key='S1_g1_s3'") == 0
        && count(store, "SELECT gold FROM game_character WHERE id=7") == 5250,
        "full inventory must roll back claim and gold");
    setSql(store, "UPDATE ItemInfo SET MaxPossessionLimit=10 WHERE Id='Event_Bind_EnhanceStone'");
    setSql(store, "CREATE TRIGGER bp_fault BEFORE INSERT ON progression_reward_claim "
        + "BEGIN SELECT RAISE(ROLLBACK,'bp-db-fault'); END");
    dbRejected(() -> claimBp(dao, 7, 1, 3), "bp-db-fault");
    setSql(store, "DROP TRIGGER bp_fault");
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
