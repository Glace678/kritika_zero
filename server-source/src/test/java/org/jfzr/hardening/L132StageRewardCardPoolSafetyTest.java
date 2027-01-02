// 【模块职责】定向验证翻牌装备采样的 CreateType 空池回退、模板/页签 SQL 过滤及等级因子回退安全边界。
// 【上游入口与下游输出】在隔离临时 SQLite 上调用 StageSettlementDao.prepareOpen，核对翻牌奖励、词条与通关许可事务。
// 【线程模型与不变量】每个用例独占临时库并在退出前清理；不触碰真实存档、生产库或表结构迁移。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 StageRewardCardDraws 后运行本类 main，确认三类安全边界与失败闭环全部通过。
package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.StageSettlementMigration;
import org.jfzr.data.dao.StageSettlementDao;

public final class L132StageRewardCardPoolSafetyTest {
  private static final long CHAR_ID = 1L;
  private static final String STAGE_ID = "L132PoolStage";
  private static final String RULE_ID = "R_L132_POOL";
  private static final String DIFFICULTY = "NORMAL";
  private static final String CLEAR_RANK = "SS";
  private static final int CARD_COUNT = 4;

  private L132StageRewardCardPoolSafetyTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l132-reward-card-pool-");
    try {
      verifyFallbackToUniqueWhenRandomEmpty(tempDir.resolve("case1_unique_fallback.db"));
      verifyFallbackToRandomWhenUniqueEmpty(tempDir.resolve("case2_random_fallback.db"));
      verifyZeroAlternateWeightFailsClosed(tempDir.resolve("case3_zero_weight.db"));
      verifyTemplateAndInventoryTabFiltering(tempDir.resolve("case4_sql_filters.db"));
      verifyTemplateStatusFactorFallbacks(tempDir.resolve("case5_factor_fallbacks.db"));
      verifyMissingFactorFailsClosed(tempDir.resolve("case6_missing_factor.db"));
      System.out.println("PASS: L132StageRewardCardPoolSafetyTest 全部 6 组翻牌装备池安全用例通过");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyFallbackToUniqueWhenRandomEmpty(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedBaseFixture(db, "(50,60)", equipRuleXml(50, 50, "WEAPON", "LEGEND"));
      exec(db, "INSERT INTO ItemInfo VALUES(10,'UniqueBlade','Item/Equipment_Unique.xml',"
          + "'WEAPON',55,'LEGEND','EQUIPMENT_TAB','false','false','')");

      var dao = new StageSettlementDao(db, new Random(20270101L));
      for (int i = 0; i < 15; i++) {
        String runId = "run-u-" + i;
        var open = dao.prepareOpen(CHAR_ID, runId, STAGE_ID, DIFFICULTY, CLEAR_RANK, CARD_COUNT, null, null);
        require(open.licenseRecorded(), "通关许可应成功登记: " + runId);
        require(open.run().cards().size() == CARD_COUNT, "应生成 4 张翻牌");
        for (var card : open.run().cards()) {
          var reward = card.rewards().getFirst();
          require("ITEM".equals(reward.kind()) && "UniqueBlade".equals(reward.itemId()),
              "RandomType 为空时应稳定回退至 UniqueBlade, 实际=" + reward);
        }
      }
      System.out.println("  [OK] Case 1: RandomType=50/UniqueType=50 且仅 UniqueType 有候选时 prepareOpen 100% 成功");
    }
  }

  private static void verifyFallbackToRandomWhenUniqueEmpty(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedBaseFixture(db, "(50,60)", equipRuleXml(50, 50, "WEAPON", "RARE"));
      exec(db, "INSERT INTO ItemInfo VALUES(20,'RandomBlade','Item/Equipment_Random.xml',"
          + "'WEAPON',55,'COMMON','EQUIPMENT_TAB','false','true','')");
      exec(db, "INSERT INTO stage_settlement_template_status VALUES('RandomBlade','Defence',2.0,'test')");
      exec(db, "INSERT INTO equipment_level_status VALUES('Defence',60,10.0)");

      var dao = new StageSettlementDao(db, new Random(20270102L));
      for (int i = 0; i < 15; i++) {
        String runId = "run-r-" + i;
        var open = dao.prepareOpen(CHAR_ID, runId, STAGE_ID, DIFFICULTY, CLEAR_RANK, CARD_COUNT, null, null);
        require(open.licenseRecorded(), "通关许可应成功登记: " + runId);
        for (var card : open.run().cards()) {
          var reward = card.rewards().getFirst();
          require("ITEM".equals(reward.kind()) && "RandomBlade".equals(reward.itemId()),
              "UniqueType 为空时应稳定回退至 RandomBlade, 实际=" + reward);
          require(Math.abs(reward.statuses().getOrDefault("Defence", 0.0) - 20.0) < 1e-6,
              "回退 RandomType 时应按 actualRandomType 计算模板属性, 实际=" + reward.statuses());
        }
      }
      System.out.println("  [OK] Case 2: RandomType=50/UniqueType=50 且仅 RandomType 有候选时稳定回退并计算模板词条");
    }
  }

  private static void verifyZeroAlternateWeightFailsClosed(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedBaseFixture(db, "(50,60)", equipRuleXml(100, 0, "WEAPON", "LEGEND"));
      exec(db, "INSERT INTO ItemInfo VALUES(30,'UniqueOnlyBlade','Item/Equipment_Unique.xml',"
          + "'WEAPON',55,'LEGEND','EQUIPMENT_TAB','false','false','')");

      var dao = new StageSettlementDao(db, new Random(20270103L));
      boolean threwConfig = false;
      try {
        dao.prepareOpen(CHAR_ID, "run-zero-alt", STAGE_ID, DIFFICULTY, CLEAR_RANK, CARD_COUNT, null, null);
      } catch (StageSettlementDao.RewardConfigurationException expected) {
        threwConfig = true;
      }
      require(threwConfig, "另一侧权重为 0 时不得越权回退，应抛出 RewardConfigurationException");
      System.out.println("  [OK] Case 3: 另一侧权重为 0 时保持严格失败闭环，不越权回退");
    }
  }

  private static void verifyTemplateAndInventoryTabFiltering(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedBaseFixture(db, "(50,60)", equipRuleXml(100, 0, "ARMOR", "RARE"));
      exec(db, "INSERT INTO ItemInfo VALUES(40,'NoStatusTemplate','Item/Equipment_Random.xml',"
          + "'ARMOR',55,'COMMON','EQUIPMENT_TAB','false','true','')");
      exec(db, "INSERT INTO ItemInfo VALUES(41,'CondTemplate','Item/Equipment_Random.xml',"
          + "'ARMOR',55,'COMMON','EQUIPMENT_TAB','false','true','COND_SPECIAL')");
      exec(db, "INSERT INTO ItemInfo VALUES(42,'ValidTemplate','Item/Equipment_Random.xml',"
          + "'ARMOR',55,'COMMON','EQUIPMENT_TAB','false','true','   ')");
      exec(db, "INSERT INTO stage_settlement_template_status VALUES('CondTemplate','Defence',1.0,'test')");
      exec(db, "INSERT INTO stage_settlement_template_status VALUES('ValidTemplate','Defence',1.0,'test')");
      exec(db, "INSERT INTO equipment_level_status VALUES('Defence',60,5.0)");

      var dao = new StageSettlementDao(db, new Random(20270104L));
      for (int i = 0; i < 10; i++) {
        var open = dao.prepareOpen(
            CHAR_ID, "run-tpl-" + i, STAGE_ID, DIFFICULTY, CLEAR_RANK, CARD_COUNT, null, null);
        for (var card : open.run().cards()) {
          String itemId = card.rewards().getFirst().itemId();
          require("ValidTemplate".equals(itemId),
              "模板池不得选中无属性模板或非空 StatusCondition_key 模板, 实际=" + itemId);
        }
      }

      exec(db, "UPDATE stage_settlement_rule SET definition_xml='"
          + equipRuleXml(0, 100, "ARMOR", "RARE").replace("'", "''") + "' WHERE rule_id='" + RULE_ID + "'");
      exec(db, "INSERT INTO ItemInfo VALUES(50,'WrongTabConsume','Item/Equipment_Unique.xml',"
          + "'ARMOR',55,'RARE','CONSUMABLE_TAB','false','false','')");
      exec(db, "INSERT INTO ItemInfo VALUES(51,'EmptyTabItem','Item/Equipment_Unique.xml',"
          + "'ARMOR',55,'RARE','','false','false','')");
      exec(db, "INSERT INTO ItemInfo VALUES(52,'ValidEquipTabItem','Item/Equipment_Unique.xml',"
          + "'ARMOR',55,'RARE','EQUIPMENT_TAB','false','false','')");

      for (int i = 0; i < 10; i++) {
        var open = dao.prepareOpen(
            CHAR_ID, "run-tab-" + i, STAGE_ID, DIFFICULTY, CLEAR_RANK, CARD_COUNT, null, null);
        for (var card : open.run().cards()) {
          String itemId = card.rewards().getFirst().itemId();
          require("ValidEquipTabItem".equals(itemId),
              "UniqueType 池不得选中非 EQUIPMENT_TAB 条目, 实际=" + itemId);
        }
      }
      System.out.println("  [OK] Case 4: 模板池严格过滤无属性与条件受限条目，UniqueType 严格过滤非装备页签条目");
    }
  }

  private static void verifyTemplateStatusFactorFallbacks(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedBaseFixture(db, "(60,70)", equipRuleXml(100, 0, "WEAPON", "LEGEND"));
      // ItemLevel(65) + BonusItemLevel(15) = 80, 超出 equipment_level_status 最大等级 60 与 item_status_by_level 最大等级 70
      exec(db, "INSERT INTO ItemInfo VALUES(60,'OvercapTemplate','Item/Equipment_Random.xml',"
          + "'WEAPON',65,'COMMON','EQUIPMENT_TAB','false','true','')");
      exec(db, "INSERT INTO stage_settlement_template_status VALUES('OvercapTemplate','Defence',2.0,'test')");
      exec(db, "INSERT INTO stage_settlement_template_status VALUES('OvercapTemplate','AttackPower',1.5,'test')");
      exec(db, "INSERT INTO equipment_level_status VALUES('Defence',50,8.0),('Defence',60,12.5)");
      exec(db, "INSERT INTO item_status_by_level VALUES(60,300.0),(70,420.0)");

      var dao = new StageSettlementDao(db, new Random(20270105L));
      var open = dao.prepareOpen(CHAR_ID, "run-overcap", STAGE_ID, DIFFICULTY, CLEAR_RANK, CARD_COUNT, null, null);
      require(open.licenseRecorded(), "超上限等级因子回退后通关许可应成功落盘");
      for (var card : open.run().cards()) {
        var reward = card.rewards().getFirst();
        Map<String, Double> statuses = reward.statuses();
        require(Math.abs(statuses.getOrDefault("Defence", -1.0) - 25.0) < 1e-6,
            "Defence 应回退至 equipment_level_status 最大可用等级因子 12.5 * 2.0 = 25.0, 实际=" + statuses);
        require(Math.abs(statuses.getOrDefault("AttackPower", -1.0) - 630.0) < 1e-6,
            "AttackPower 应回查 item_status_by_level 最大可用等级 420.0 * 1.5 = 630.0, 实际=" + statuses);
      }
      System.out.println("  [OK] Case 5: 超上限等级与仅存于 item_status_by_level 的 AttackPower 均精准回退");
    }
  }

  private static void verifyMissingFactorFailsClosed(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedBaseFixture(db, "(60,70)", equipRuleXml(100, 0, "WEAPON", "LEGEND"));
      exec(db, "INSERT INTO ItemInfo VALUES(70,'BrokenFactorTemplate','Item/Equipment_Random.xml',"
          + "'WEAPON',65,'COMMON','EQUIPMENT_TAB','false','true','')");
      exec(db, "INSERT INTO stage_settlement_template_status VALUES('BrokenFactorTemplate','UnknownStat',1.0,'test')");

      var dao = new StageSettlementDao(db, new Random(20270106L));
      boolean threwConfig = false;
      try {
        dao.prepareOpen(CHAR_ID, "run-missing-factor", STAGE_ID, DIFFICULTY, CLEAR_RANK, CARD_COUNT, null, null);
      } catch (StageSettlementDao.RewardConfigurationException expected) {
        threwConfig = true;
      }
      require(threwConfig, "全表缺失状态因子时应保持失败闭环并抛出 RewardConfigurationException");
      System.out.println("  [OK] Case 6: 全表缺失状态因子时拒绝编造数值并抛出 RewardConfigurationException");
    }
  }

  private static void seedBaseFixture(Database db, String levelRange, String ruleXml) throws Exception {
    db.applySchema();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      StageSettlementMigration.createSettlementTables(st);
      for (String sql : List.of(
          "CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY, membership_expire TEXT)",
          "CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT,"
              + " StageClearRewardRule_Id TEXT, StageClearRewardRule_EquipableItemLevelRange TEXT,"
              + " Level INTEGER, StageClearRewardRule_VipAdditionalRewardId TEXT)",
          "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT,"
              + " EquipInfo_EquipPart TEXT, ItemLevel INTEGER, Grade TEXT, InventoryTab TEXT,"
              + " NoDropFromStageClear TEXT, EquipInfo_IsTemplateItem TEXT, StatusCondition_key TEXT)",
          "CREATE TABLE IF NOT EXISTS ItemGrade(row_id INTEGER PRIMARY KEY, src_file TEXT,"
              + " Id TEXT, BonusItemLevel INTEGER)",
          "CREATE TABLE IF NOT EXISTS equipment_level_status(status_key TEXT NOT NULL,"
              + " level INTEGER NOT NULL, factor REAL NOT NULL, PRIMARY KEY(status_key, level))",
          "CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER PRIMARY KEY,"
              + " attack_power REAL NOT NULL)",
          "CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY,"
              + " wire_value INTEGER NOT NULL)",
          "CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT NOT NULL,"
              + " difficulty TEXT NOT NULL, PRIMARY KEY(stage_id, difficulty))",
          "CREATE TABLE IF NOT EXISTS character_stage_clear(character_id INTEGER NOT NULL,"
              + " run_id TEXT NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL,"
              + " next_difficulty TEXT, PRIMARY KEY(character_id, run_id))",
          "CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER NOT NULL,"
              + " stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, oid INTEGER NOT NULL DEFAULT 1,"
              + " license_type INTEGER NOT NULL DEFAULT 0, source TEXT,"
              + " PRIMARY KEY(character_id, stage_id, difficulty))")) {
        st.execute(sql);
      }
      st.execute("INSERT OR REPLACE INTO account(id,login,password_hash,cash_point) VALUES(1,'l132_pool','x',0)");
      st.execute("INSERT OR REPLACE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold)"
          + " VALUES(" + CHAR_ID + ",1,0,'PoolHero',1,65,0,0)");
      st.execute("INSERT OR REPLACE INTO StageInfo VALUES(1,'" + STAGE_ID + "','" + RULE_ID
          + "','" + levelRange + "',65,'')");
      st.execute("INSERT OR REPLACE INTO ItemGrade VALUES(1,'Item/ItemGrade.xml','RARE',5),"
          + "(2,'Item/ItemGrade.xml','LEGEND',15)");
      st.execute("INSERT OR REPLACE INTO stage_difficulty_enum VALUES('NORMAL',1),('HARD',2)");
      st.execute("INSERT OR REPLACE INTO stage_difficulty_rule VALUES('" + STAGE_ID + "','NORMAL'),"
          + "('" + STAGE_ID + "','HARD')");
      st.execute("INSERT OR REPLACE INTO character_stage_license(character_id,stage_id,difficulty,oid,license_type,source)"
          + " VALUES(" + CHAR_ID + ",'" + STAGE_ID + "','NORMAL',1,0,'SEED')");
    }
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "INSERT OR REPLACE INTO stage_settlement_rule(rule_id,difficulty,clear_rank,definition_xml,source)"
                + " VALUES(?,?,?,?,'test')")) {
      ps.setString(1, RULE_ID);
      ps.setString(2, DIFFICULTY);
      ps.setString(3, CLEAR_RANK);
      ps.setString(4, ruleXml);
      ps.executeUpdate();
    }
  }

  private static String equipRuleXml(int randomWeight, int uniqueWeight, String part, String grade) {
    return "<Reward>"
        + "<RandomDropInfo>"
        + "<DropCount value=\"1\"/>"
        + "<DropNothingProbability value=\"0\"/>"
        + "<Gold><Probability value=\"0\"/><AmountRange value=\"(0,0)\"/></Gold>"
        + "<Equipable>"
        + "<Probability value=\"100\"/>"
        + "<EquipPartProbabilities><Item><EquipPart value=\"" + part + "\"/><Probability value=\"100\"/></Item></EquipPartProbabilities>"
        + "<GradeProbability><Item><ItemGrade value=\"" + grade + "\"/><Probability value=\"100\"/></Item></GradeProbability>"
        + "<CreateTypeProbabilities><RandomType value=\"" + randomWeight + "\"/><UniqueType value=\"" + uniqueWeight + "\"/></CreateTypeProbabilities>"
        + "</Equipable>"
        + "<DropInfos/>"
        + "</RandomDropInfo>"
        + "</Reward>";
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path path : stream.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
