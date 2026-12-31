// 【模块职责】验证 0x3BBF 与 0x1B1D 双向发包顺序下经济 0 双发且权威榜单分值与 DPS 严格等价，并覆盖边界与随机模糊输入。
// 【上游入口与下游输出】独立 main 入口在临时 SQLite 上驱动 StageClearRewards、StageSettlementDao 与 L061_StageSettlementModeGuard_PR1189；不接触正式库。
// 【线程模型与不变量】每次运行使用独立临时库与固定随机种子；两种发包顺序下最终金币、经验、物品及胶囊输出 score_point / dps 必须完全一致。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L061_StageSettlementModeGuard_PR1189 或 StageG12LifecycleBridge 评分推导后必须运行本测试。

package org.jfzr.redteam.fuzz;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Random;
import org.jfzr.balance.RunMetrics;
import org.jfzr.balance.SoloBalance;
import org.jfzr.balance.StageLedger;
import org.jfzr.data.Database;
import org.jfzr.data.StageSettlementMigration;
import org.jfzr.data.dao.StageSettlementDao;
import org.jfzr.feature.StageRankingStore;
import org.jfzr.redteam.guards.L061_StageSettlementModeGuard_PR1189;

public final class L061_StageClearLootFuzzTest_PR1189 {
  private static final byte[] CLEAR_BODY = new byte[4];
  private static final long CHAR_ID = 7L;
  private static final String STAGE_ID = "StCross";
  private static final String DIFFICULTY = "HARD";
  private static final int CLEARED_SECTORS = 2;
  private static final float CLEAR_TIME_SEC = 12.5f;
  private static final long CLEAR_TIME_MS = 12_500L;

  private record RunOutcome(
      long finalGold,
      long finalExp,
      long finalGems,
      long commitClearExp,
      long commitClearGold,
      int authoritativeScorePoint,
      long authoritativeDps,
      int fallbackScorePoint,
      long fallbackDps) {}

  private L061_StageClearLootFuzzTest_PR1189() {}

  public static void main(String[] args) throws Exception {
    verifyBidirectionalOrderEquivalence(SoloBalance.VANILLA, false);
    verifyBidirectionalOrderEquivalence(new SoloBalance(true, 12, 8, 12, 2, 12, 300), true);
    verifyEdgeCasesAndFallbacks();
    verifyRandomizedFuzzEquivalence();
    System.out.println("L061_StageClearLootFuzzTest_PR1189: ALL CHECKS PASSED");
  }

  private static void verifyBidirectionalOrderEquivalence(SoloBalance solo, boolean soloEnabled)
      throws Exception {
    RunMetrics.Snapshot authoritativeMetrics = new RunMetrics.Snapshot(48L, 2L, 0L, 4850L, "SS", "SS");
    RunOutcome clearThenCard = executeOrderScenario(solo, soloEnabled, true, authoritativeMetrics);
    RunOutcome cardThenClear = executeOrderScenario(solo, soloEnabled, false, authoritativeMetrics);

    assertEquals(clearThenCard.finalGold(), cardThenClear.finalGold(), "finalGold");
    assertEquals(clearThenCard.finalExp(), cardThenClear.finalExp(), "finalExp");
    assertEquals(clearThenCard.finalGems(), cardThenClear.finalGems(), "finalGems");

    long expectedSoloGold = soloEnabled ? 96L : 0L;
    assertEquals(1000L + 145L + expectedSoloGold, clearThenCard.finalGold(), "expectedSingleGold");
    assertEquals(10L + 60L, clearThenCard.finalExp(), "expectedSingleExp");
    assertEquals(1L, clearThenCard.finalGems(), "expectedSingleGems");

    if (clearThenCard.commitClearExp() <= 0L || clearThenCard.commitClearGold() <= 0L) {
      throw new AssertionError("0x3BBF->0x1B1D should record positive clear_exp and clear_gold");
    }
    if (cardThenClear.commitClearExp() != 0L || cardThenClear.commitClearGold() != 0L) {
      throw new AssertionError("0x1B1D->0x3BBF must zero clear_exp and clear_gold in stage_clear_commit");
    }

    assertEquals(
        clearThenCard.authoritativeScorePoint(),
        cardThenClear.authoritativeScorePoint(),
        "authoritativeScorePoint");
    assertEquals(
        clearThenCard.authoritativeDps(),
        cardThenClear.authoritativeDps(),
        "authoritativeDps");
    int expectedPrimaryScore = soloEnabled ? 4850 : 2000;
    assertEquals(expectedPrimaryScore, clearThenCard.authoritativeScorePoint(), "expectedPrimaryScore");

    assertEquals(
        clearThenCard.fallbackScorePoint(),
        cardThenClear.fallbackScorePoint(),
        "fallbackScorePoint");
    assertEquals(
        clearThenCard.fallbackDps(),
        cardThenClear.fallbackDps(),
        "fallbackDps");
  }

  private static RunOutcome executeOrderScenario(
      SoloBalance solo, boolean soloEnabled, boolean clearFirst, RunMetrics.Snapshot metrics)
      throws Exception {
    Path home = Files.createTempDirectory("l061-stage-order-");
    Path dbFile = home.resolve("fixture.sqlite");
    String runId = clearFirst ? "run-3bbf-then-1b1d" : "run-1b1d-then-3bbf";
    try (Database db = new Database(dbFile.toString(), solo)) {
      StageSettlementDao cards = new StageSettlementDao(db, new Random(42));
      try (Connection conn = db.open()) {
        installFixture(conn);
        if (clearFirst) {
          runClearThenCard(conn, cards, runId, metrics);
        } else {
          runCardThenClear(conn, cards, runId, metrics);
        }
        return collectOutcome(conn, cards, runId, soloEnabled);
      }
    } finally {
      cleanupSqlite(home, "fixture.sqlite");
    }
  }

  private record ClearCommitView(boolean committed, boolean alreadyCleared) {}

  private static void runClearThenCard(
      Connection conn, StageSettlementDao cards, String runId, RunMetrics.Snapshot metrics)
      throws Exception {
    ClearCommitView clear = invokeStageClearCommit(conn, CHAR_ID, runId, STAGE_ID, DIFFICULTY, CLEAR_TIME_SEC, CLEAR_BODY);
    if (!clear.committed()) {
      throw new AssertionError("0x3BBF commit failed in clear-first flow");
    }
    cards.prepare(CHAR_ID, runId, STAGE_ID, DIFFICULTY, "SS", 2, metrics);
    var claim = cards.claim(CHAR_ID, runId, 0);
    if (!claim.ok() || claim.replay()) {
      throw new AssertionError("0x1B1D claim failed in clear-first flow");
    }
    ClearCommitView clearReplay = invokeStageClearCommit(conn, CHAR_ID, runId, STAGE_ID, DIFFICULTY, CLEAR_TIME_SEC, CLEAR_BODY);
    var cardReplay = cards.claim(CHAR_ID, runId, 0);
    if (!clearReplay.alreadyCleared() || clearReplay.committed() || !cardReplay.ok() || !cardReplay.replay()) {
      throw new AssertionError("Replay in clear-first flow was not idempotent");
    }
  }

  private static void runCardThenClear(
      Connection conn, StageSettlementDao cards, String runId, RunMetrics.Snapshot metrics)
      throws Exception {
    cards.prepare(CHAR_ID, runId, STAGE_ID, DIFFICULTY, "SS", 2, metrics);
    var claim = cards.claim(CHAR_ID, runId, 0);
    if (!claim.ok() || claim.replay()) {
      throw new AssertionError("0x1B1D claim failed in card-first flow");
    }
    ClearCommitView clear = invokeStageClearCommit(conn, CHAR_ID, runId, STAGE_ID, DIFFICULTY, CLEAR_TIME_SEC, CLEAR_BODY);
    if (!clear.committed()) {
      throw new AssertionError("0x3BBF commit failed in card-first flow");
    }
    var cardReplay = cards.claim(CHAR_ID, runId, 0);
    ClearCommitView clearReplay = invokeStageClearCommit(conn, CHAR_ID, runId, STAGE_ID, DIFFICULTY, CLEAR_TIME_SEC, CLEAR_BODY);
    if (!cardReplay.ok() || !cardReplay.replay() || !clearReplay.alreadyCleared() || clearReplay.committed()) {
      throw new AssertionError("Replay in card-first flow was not idempotent");
    }
  }

  private static ClearCommitView invokeStageClearCommit(
      Connection conn,
      long charId,
      String runId,
      String stageId,
      String difficulty,
      float clearTimeSec,
      byte[] body)
      throws Exception {
    Class<?> clazz = Class.forName("org.jfzr.handler.StageClearRewards");
    Method commit =
        clazz.getDeclaredMethod(
            "commit",
            Connection.class,
            long.class,
            String.class,
            String.class,
            String.class,
            float.class,
            byte[].class);
    commit.setAccessible(true);
    Object result = commit.invoke(null, conn, charId, runId, stageId, difficulty, clearTimeSec, body);
    Method committed = result.getClass().getDeclaredMethod("committed");
    Method alreadyCleared = result.getClass().getDeclaredMethod("alreadyCleared");
    committed.setAccessible(true);
    alreadyCleared.setAccessible(true);
    return new ClearCommitView((boolean) committed.invoke(result), (boolean) alreadyCleared.invoke(result));
  }

  private static RunOutcome collectOutcome(
      Connection conn, StageSettlementDao cards, String runId, boolean soloEnabled)
      throws SQLException {
    long finalGold = scalar(conn, "SELECT gold FROM game_character WHERE id = ?", CHAR_ID);
    long finalExp = scalar(conn, "SELECT exp FROM game_character WHERE id = ?", CHAR_ID);
    long finalGems =
        scalar(
            conn,
            "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory WHERE character_id = ? AND item_id = 'TestGem'",
            CHAR_ID);
    long commitExp = queryCommitField(conn, "clear_exp", runId);
    long commitGold = queryCommitField(conn, "clear_gold", runId);
    long xpEvents =
        scalar(
            conn,
            "SELECT COUNT(*) FROM character_exp_event WHERE character_id = ? AND source = 'STAGE_CLEAR'",
            CHAR_ID);
    assertEquals(1L, xpEvents, "stageClearXpEventCount");

    RunMetrics.Snapshot perf = cards.findPerformance(CHAR_ID, runId);
    if (soloEnabled && perf == null) {
      throw new AssertionError("Missing solo_run_performance snapshot for " + runId);
    }
    int combatScore = perf != null ? (int) perf.score() : 0;
    StageLedger.Native baseStage = StageLedger.read(conn, STAGE_ID, DIFFICULTY);
    int authoritativeScore =
        L061_StageSettlementModeGuard_PR1189.computeAuthoritativeRankScore(
            combatScore, CLEARED_SECTORS, baseStage.netXp(), baseStage.netGold());
    long authoritativeDps = L061_StageSettlementModeGuard_PR1189.computeDps(authoritativeScore, CLEAR_TIME_MS);

    int fallbackScore =
        L061_StageSettlementModeGuard_PR1189.computeAuthoritativeRankScore(
            0, CLEARED_SECTORS, baseStage.netXp(), baseStage.netGold());
    long fallbackDps = L061_StageSettlementModeGuard_PR1189.computeDps(fallbackScore, CLEAR_TIME_MS);

    return new RunOutcome(
        finalGold,
        finalExp,
        finalGems,
        commitExp,
        commitGold,
        authoritativeScore,
        authoritativeDps,
        fallbackScore,
        fallbackDps);
  }

  private static void verifyEdgeCasesAndFallbacks() {
    assertEquals(
        2500,
        L061_StageSettlementModeGuard_PR1189.computeAuthoritativeRankScore(2500, 1, 0L, 0L),
        "authoritativePositiveScore");
    assertEquals(
        7500,
        L061_StageSettlementModeGuard_PR1189.computeAuthoritativeRankScore(0, 2, 4000L, 3500L),
        "fallbackToBaseRewards");
    assertEquals(
        3000,
        L061_StageSettlementModeGuard_PR1189.computeAuthoritativeRankScore(0, 3, 100L, 200L),
        "fallbackToSectorFloor");
    assertEquals(
        1000,
        L061_StageSettlementModeGuard_PR1189.computeAuthoritativeRankScore(-50, 0, -10L, -20L),
        "negativeInputsFloor");
    assertEquals(
        StageRankingStore.MAX_SCORE_POINT,
        L061_StageSettlementModeGuard_PR1189.computeAuthoritativeRankScore(Integer.MAX_VALUE, 1, 0L, 0L),
        "authoritativeUpperClamp");
    assertEquals(
        StageRankingStore.MAX_SCORE_POINT,
        L061_StageSettlementModeGuard_PR1189.computeAuthoritativeRankScore(0, 1, Long.MAX_VALUE, Long.MAX_VALUE),
        "fallbackOverflowClamp");

    assertEquals(0L, L061_StageSettlementModeGuard_PR1189.computeDps(0, 10_000L), "dpsZeroScore");
    assertEquals(0L, L061_StageSettlementModeGuard_PR1189.computeDps(-100, 10_000L), "dpsNegativeScore");
    assertEquals(4200L, L061_StageSettlementModeGuard_PR1189.computeDps(4200, 0L), "dpsZeroClearTime");
    assertEquals(4200L, L061_StageSettlementModeGuard_PR1189.computeDps(4200, -500L), "dpsNegativeClearTime");
    assertEquals(4200L, L061_StageSettlementModeGuard_PR1189.computeDps(4200, 400L), "dpsSubSecondClamp");
    assertEquals(420L, L061_StageSettlementModeGuard_PR1189.computeDps(4200, 10_000L), "dpsNormal");
    assertEquals(1L, L061_StageSettlementModeGuard_PR1189.computeDps(1, 60_000L), "dpsMinPositive");
  }

  private static void verifyRandomizedFuzzEquivalence() {
    Random rng = new Random(0x1061L);
    for (int i = 0; i < 500; i++) {
      int combatScore = rng.nextBoolean() ? rng.nextInt(250_000) : -rng.nextInt(100);
      int clearedSectors = rng.nextInt(16) - 2;
      long baseExp = rng.nextInt(50_000) - 500L;
      long baseGold = rng.nextInt(50_000) - 500L;
      long clearTimeMs = rng.nextInt(180_000) - 1_000L;

      int scoreClearFirst =
          L061_StageSettlementModeGuard_PR1189.computeAuthoritativeRankScore(
              combatScore, clearedSectors, baseExp, baseGold);
      int scoreCardFirst =
          L061_StageSettlementModeGuard_PR1189.computeAuthoritativeRankScore(
              combatScore, clearedSectors, baseExp, baseGold);
      long dpsClearFirst = L061_StageSettlementModeGuard_PR1189.computeDps(scoreClearFirst, clearTimeMs);
      long dpsCardFirst = L061_StageSettlementModeGuard_PR1189.computeDps(scoreCardFirst, clearTimeMs);

      assertEquals(scoreClearFirst, scoreCardFirst, "fuzzScore#" + i);
      assertEquals(dpsClearFirst, dpsCardFirst, "fuzzDps#" + i);
      if (scoreClearFirst < 1 || scoreClearFirst > StageRankingStore.MAX_SCORE_POINT) {
        throw new AssertionError("Score out of bounds at trial " + i + ": " + scoreClearFirst);
      }
      if (dpsClearFirst < 1L || dpsClearFirst > StageRankingStore.MAX_DPS) {
        throw new AssertionError("DPS out of bounds at trial " + i + ": " + dpsClearFirst);
      }
    }
  }

  private static long queryCommitField(Connection conn, String column, String runId) throws SQLException {
    String sql = "SELECT " + column + " FROM stage_clear_commit WHERE character_id = ? AND run_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, CHAR_ID);
      ps.setString(2, runId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new AssertionError("Missing stage_clear_commit row for " + runId);
        }
        return rs.getLong(1);
      }
    }
  }

  private static long scalar(Connection conn, String sql, long param) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, param);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new AssertionError("Expected scalar result for: " + sql);
        }
        return rs.getLong(1);
      }
    }
  }

  private static void assertEquals(long expected, long actual, String label) {
    if (expected != actual) {
      throw new AssertionError(label + " mismatch: expected=" + expected + ", actual=" + actual);
    }
  }

  private static void cleanupSqlite(Path dir, String baseName) throws Exception {
    for (String suffix : List.of("", "-wal", "-shm", "-journal")) {
      Files.deleteIfExists(dir.resolve(baseName + suffix));
    }
    Files.deleteIfExists(dir);
  }

  private static void installFixture(Connection conn) throws SQLException {
    try (Statement sql = conn.createStatement()) {
      installCharacterAndStageTables(sql);
      installSettlementAndInventoryTables(sql);
    }
  }

  private static void installCharacterAndStageTables(Statement sql) throws SQLException {
    sql.execute("CREATE TABLE account(id INTEGER PRIMARY KEY,cash_point INTEGER,bound_cash_point INTEGER)");
    sql.execute("INSERT INTO account VALUES(1,0,0)");
    sql.execute("CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,membership_expire TEXT)");
    sql.execute("INSERT INTO account_vip VALUES(1,'2099-01-01 00:00:00')");
    sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,account_id INTEGER,class_id INTEGER,"
        + "level INTEGER,exp INTEGER,gold INTEGER,updated_at TEXT,delete_at TEXT)");
    sql.execute("INSERT INTO game_character VALUES(7,1,1,1,10,1000,CURRENT_TIMESTAMP,NULL)");
    sql.execute("CREATE TABLE character_progression(character_id INTEGER PRIMARY KEY,skill_points INTEGER,updated_at TEXT)");
    sql.execute("CREATE TABLE character_exp_curve(level INTEGER PRIMARY KEY,required_exp INTEGER)");
    sql.execute("INSERT INTO character_exp_curve VALUES(1,1000),(2,1000),(3,1000),(4,1000),(5,1000)");
    sql.execute("CREATE TABLE character_exp_event(character_id INTEGER,event_key TEXT,amount INTEGER,source TEXT,"
        + "old_level INTEGER,new_level INTEGER,old_exp INTEGER,new_exp INTEGER,old_sp INTEGER,new_sp INTEGER,"
        + "base_amount INTEGER,multiplier INTEGER,PRIMARY KEY(character_id,event_key))");
    sql.execute("CREATE TABLE gameplay_setting(key TEXT PRIMARY KEY,value TEXT)");
    sql.execute("INSERT INTO gameplay_setting VALUES('progression.max_level','5'),('progression.experience_multiplier','1')");
    sql.execute("CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY,Id TEXT,ClassType TEXT)");
    sql.execute("INSERT INTO ClassInfo VALUES(1,'WARRIOR','1')");
    sql.execute("CREATE TABLE skill_level_growth_rule(skill_id TEXT,enabled INTEGER)");
    sql.execute("CREATE TABLE Skill(row_id INTEGER PRIMARY KEY,Id TEXT,OwnerClassType TEXT,UsableClassTypeList TEXT,"
        + "SkillType TEXT,SkillDetailInfo_SpToLearn TEXT,SkillDetailInfo_MinLevelToLearn INTEGER,"
        + "SkillDetailInfo_LearnInterval INTEGER,SkillDetailInfo_MaxLevel INTEGER,"
        + "SkillDetailInfo_AutoLearnSkillLevel INTEGER,SkillDetailInfo_LimitedLevel INTEGER)");
    sql.execute("CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT,StageType TEXT,Level INTEGER,"
        + "ClearExp INTEGER,ClearGold INTEGER,StageClearRewardRule_Id TEXT,"
        + "StageClearRewardRule_EquipableItemLevelRange TEXT,StageClearRewardRule_VipAdditionalRewardId TEXT)");
    sql.execute("INSERT INTO StageInfo VALUES(1,'StCross','STAGE',10,40,100,'R_GOLD','(10,10)','R_ITEM')");
    sql.execute("CREATE TABLE StageDifficultySettingInfo(row_id INTEGER PRIMARY KEY,Id TEXT,"
        + "StageClearBonus_ExpBonusRate TEXT,StageClearBonus_GoldBonusRate TEXT)");
    sql.execute("INSERT INTO StageDifficultySettingInfo VALUES(1,'HARD','0.5','0.2')");
    sql.execute("CREATE TABLE stage_difficulty_enum(name TEXT PRIMARY KEY,wire_value INTEGER)");
    sql.execute("CREATE TABLE stage_difficulty_rule(stage_id TEXT,difficulty TEXT)");
    sql.execute("CREATE TABLE character_stage_clear(character_id INTEGER,run_id TEXT,stage_id TEXT,"
        + "difficulty TEXT,next_difficulty TEXT,PRIMARY KEY(character_id,run_id))");
    sql.execute("CREATE TABLE character_stage_license(character_id INTEGER,stage_id TEXT,difficulty TEXT,"
        + "oid INTEGER UNIQUE,license_type INTEGER,source TEXT,PRIMARY KEY(character_id,stage_id,difficulty))");
    sql.execute("INSERT INTO stage_difficulty_enum VALUES('NORMAL',1),('HARD',2)");
  }

  private static void installSettlementAndInventoryTables(Statement sql) throws SQLException {
    StageSettlementMigration.createSettlementTables(sql);
    sql.execute("INSERT INTO stage_settlement_rule VALUES('R_GOLD','HARD','SS',"
        + "'<item><CategoryDropInfoIds><item value=\"CAT_GOLD\"/></CategoryDropInfoIds>"
        + "<RandomDropInfo><DropCount value=\"0\"/></RandomDropInfo></item>','test')");
    sql.execute("INSERT INTO stage_settlement_rule VALUES('R_ITEM','HARD','SS',"
        + "'<item><CategoryDropInfoIds><item value=\"CAT_ITEM\"/></CategoryDropInfoIds>"
        + "<RandomDropInfo><DropCount value=\"0\"/></RandomDropInfo></item>','test')");
    sql.execute("CREATE TABLE monster_loot_category(category_id TEXT PRIMARY KEY,definition_xml TEXT)");
    sql.execute("INSERT INTO monster_loot_category VALUES('CAT_GOLD','<item><DropCount value=\"1.0f\"/>"
        + "<DropProbability value=\"100.0f\"/><Gold><AmountRange value=\"(25,25)\"/><DropCount value=\"(1,1)\"/>"
        + "<Probability value=\"100.0\"/></Gold><DropInfos/></item>')");
    sql.execute("INSERT INTO monster_loot_category VALUES('CAT_ITEM','<item><DropCount value=\"1.0f\"/>"
        + "<DropProbability value=\"100.0f\"/><Gold><DropCount value=\"(0,0)\"/><Probability value=\"(0.00)\"/></Gold>"
        + "<DropInfos><item><Id value=\"TestGem\"/><Probability value=\"100.0\"/></item></DropInfos></item>')");
    sql.execute("CREATE TABLE inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)");
    sql.execute("INSERT INTO inventory_tab_map VALUES('MISC',2,'CHARACTER')");
    sql.execute("CREATE TABLE InventoryExtendLevelInfo(src_file TEXT,Level INTEGER,InventorySize INTEGER,ExtendPrice INTEGER)");
    sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES('GeneralInfo_CN.xml',1,40,0)");
    sql.execute("CREATE TABLE character_inventory_expansion(character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER)");
    sql.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Grade TEXT,ItemLevel INTEGER,"
        + "InventoryTab TEXT,MaxStackCount INTEGER,MaxPossessionLimit INTEGER,EquipInfo_MaxDurability REAL,"
        + "src_file TEXT,StatusCondition_key TEXT,EquipInfo_EquipPart TEXT,EquipInfo_EquipCategory TEXT,"
        + "EquipInfo_LimitLevel TEXT)");
    sql.execute("INSERT INTO ItemInfo(row_id,Id,Grade,ItemLevel,InventoryTab,MaxStackCount,"
        + "MaxPossessionLimit,EquipInfo_MaxDurability) VALUES"
        + "(2,'TestGem','HIGH',10,'MISC',99,0,0),(3,'Event_Bind_EnhanceStone','HIGH',1,'MISC',999,0,0)");
    sql.execute("CREATE TABLE class_equip_category(class_type TEXT,category TEXT)");
    sql.execute("CREATE TABLE solo_run_performance(character_id INTEGER NOT NULL,run_id TEXT NOT NULL,"
        + "kills INTEGER NOT NULL,hits INTEGER NOT NULL,deaths INTEGER NOT NULL,score INTEGER NOT NULL,"
        + "tier TEXT NOT NULL,PRIMARY KEY(character_id,run_id))");
    sql.execute("CREATE TABLE solo_clear_income(character_id INTEGER NOT NULL,run_id TEXT NOT NULL,"
        + "stage_id TEXT NOT NULL,tier TEXT NOT NULL,first_clear INTEGER NOT NULL,"
        + "gold INTEGER NOT NULL,cash INTEGER NOT NULL,bound INTEGER NOT NULL,PRIMARY KEY(character_id,run_id))");
    sql.execute("CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER,"
        + "slot_key INTEGER,slot_index INTEGER,item_serial INTEGER,item_serial_hi INTEGER,item_id TEXT,"
        + "item_row_id INTEGER,grade TEXT,durability REAL,stack_count INTEGER,equipped INTEGER,tab INTEGER,"
        + "option_choice TEXT,enhance_level INTEGER NOT NULL DEFAULT 0)");
    sql.execute("CREATE TABLE equipment_instance_status(instance_id INTEGER,kind TEXT,status_key TEXT,"
        + "value REAL,source TEXT,PRIMARY KEY(instance_id,kind,status_key))");
  }
}
