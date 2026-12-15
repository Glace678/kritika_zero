/*
 * 【模块职责】初始化关卡结算规则和回执表结构。
 * 【上游入口与下游输出】GameplayMigration 从掉落规则和装备模板读取结算条件，配置由 StageSettlementDao 消费。
 * 【线程模型与不变量】建表、规则与来源标记同事务；非有限数值不写入。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用合成资源测非有限掉落字段，区别规则导入和实际领取。
 */
package org.jfzr.data;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Map.Entry;
import org.jfzr.data.dao.QuestRulesDao;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

public final class StageSettlementMigration {
  private StageSettlementMigration() {}

  public static void apply(Database inputDatabase, String applyKey) {
    Path path =
        (applyKey != null && !applyKey.isBlank()
                ? Path.of(applyKey)
                : inputDatabase.file().getParent().resolve("../../Resource"))
            .toAbsolutePath()
            .normalize()
            .resolve("Common/Database");

    try (Connection connection = inputDatabase.open();
        Statement statement = connection.createStatement(); ) {
      connection.setAutoCommit(false);

      try {
        createSettlementTables(statement);
        boolean enabled;
        try (ResultSet rows =
            statement.executeQuery(
                "SELECT 1 FROM stage_settlement_import WHERE source='clear-drop-canonical-v1'")) {
          enabled = rows.next();
        }

        if (!enabled) {
          importStageSettlementSources(connection, statement, path);
        }

        connection.commit();
      } catch (Exception failure) {
        connection.rollback();
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Migrate stage settlement failed", currentFailure);
    }
  }

  private static double number(String numberKey) {
    double doubleValue = Double.parseDouble(numberKey.trim().replaceAll("[fFdD]$", ""));
    if (!Double.isFinite(doubleValue)) {
      throw new IllegalArgumentException("Nonfinite clear-drop value");
    } else {
      return doubleValue;
    }
  }

  private static void createSettlementTables(Statement statement) throws Exception {
    statement.execute(
        "CREATE TABLE IF NOT EXISTS stage_settlement_rule(rule_id TEXT NOT NULL,difficulty TEXT"
            + " NOT NULL,clear_rank TEXT NOT NULL,definition_xml TEXT NOT NULL,source TEXT NOT"
            + " NULL,PRIMARY KEY(rule_id,difficulty,clear_rank))");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS stage_settlement_import(source TEXT PRIMARY KEY)");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS stage_settlement_receipt(character_id INTEGER NOT"
            + " NULL,run_id TEXT NOT NULL,card_index INTEGER NOT NULL,body BLOB NOT"
            + " NULL,PRIMARY KEY(character_id,run_id))");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS stage_settlement_policy(key TEXT PRIMARY KEY,value TEXT NOT"
            + " NULL,source TEXT NOT NULL)");
    statement.execute(
        "INSERT OR IGNORE INTO stage_settlement_policy"
            + " VALUES('default_clear_rank','SS','2026-11-09 user-confirmed temporary"
            + " configurable SS policy; no authoritative score formula yet')");
    statement.execute(
        "INSERT OR IGNORE INTO stage_settlement_policy"
            + " VALUES('normal_reward_count','1','user-confirmed one normal reward per card"
            + " choice')");
    statement.execute(
        "INSERT OR IGNORE INTO stage_settlement_policy"
            + " VALUES('membership_reward_count','2','user-confirmed normal plus one"
            + " active-membership reward per card choice')");
    statement.execute(
        "INSERT OR IGNORE INTO stage_settlement_policy"
            + " VALUES('missing_vip_rule','BASE_RULE','user-confirmed two rewards; missing"
            + " additional reference uses an independent base-rule draw')");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS stage_settlement_run(character_id INTEGER NOT NULL,run_id"
            + " TEXT NOT NULL,stage_id TEXT NOT NULL,difficulty TEXT NOT NULL,clear_rank TEXT"
            + " NOT NULL,rule_id TEXT NOT NULL,stage_level INTEGER NOT NULL,vip_active INTEGER"
            + " NOT NULL,reward_count INTEGER NOT NULL,card_count INTEGER NOT NULL,chosen_index"
            + " INTEGER,created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,claimed_at"
            + " TEXT,PRIMARY KEY(character_id,run_id))");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS stage_settlement_reward(character_id INTEGER NOT"
            + " NULL,run_id TEXT NOT NULL,card_index INTEGER NOT NULL,reward_index INTEGER NOT"
            + " NULL,reward_type INTEGER NOT NULL,kind TEXT NOT NULL,item_id TEXT NOT"
            + " NULL,item_row_id INTEGER NOT NULL,quantity INTEGER NOT NULL,gold INTEGER NOT"
            + " NULL,grade TEXT NOT NULL,item_level INTEGER NOT NULL,inventory_id"
            + " INTEGER,PRIMARY KEY(character_id,run_id,card_index,reward_index))");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS stage_settlement_reward_status(character_id INTEGER NOT"
            + " NULL,run_id TEXT NOT NULL,card_index INTEGER NOT NULL,reward_index INTEGER NOT"
            + " NULL,status_key TEXT NOT NULL,value REAL NOT NULL,PRIMARY"
            + " KEY(character_id,run_id,card_index,reward_index,status_key))");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS stage_settlement_template_status(item_id TEXT NOT"
            + " NULL,status_key TEXT NOT NULL,weight REAL NOT NULL,source TEXT NOT NULL,PRIMARY"
            + " KEY(item_id,status_key))");
  }

  private static void importStageSettlementSources(
      Connection connection, Statement statement, Path path) throws Exception {
    importStageDropRules(connection, statement, path);
    importEquipmentTemplateStatuses(connection, path);
    statement.execute("INSERT INTO stage_settlement_import VALUES('clear-drop-canonical-v1')");
  }

  private static void importStageDropRules(Connection connection, Statement statement, Path path)
      throws Exception {
    HashSet members = new HashSet();

    try (ResultSet currentRows =
        statement.executeQuery(
            "SELECT DISTINCT StageClearRewardRule_Id FROM StageInfo WHERE"
                + " StageClearRewardRule_Id IS NOT NULL AND StageClearRewardRule_Id<>''")) {
      while (currentRows.next()) {
        members.add(currentRows.getString(1));
      }
    }

    try (ResultSet localRows =
        statement.executeQuery(
            "SELECT DISTINCT StageClearRewardRule_VipAdditionalRewardId FROM StageInfo WHERE"
                + " StageClearRewardRule_VipAdditionalRewardId IS NOT NULL AND"
                + " StageClearRewardRule_VipAdditionalRewardId<>''")) {
      while (localRows.next()) {
        members.add(localRows.getString(1));
      }
    }

    Node node =
        QuestRulesDao.document(path.resolve("DropRuleInfos.xml"))
            .getElementsByTagName("ItemDropRuleInfos")
            .item(0);

    try (PreparedStatement insertStageSettlementRule =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO stage_settlement_rule VALUES(?,?,?,?,?)")) {
      for (Node currentNode = node.getFirstChild();
          currentNode != null;
          currentNode = currentNode.getNextSibling()) {
        if (!(currentNode instanceof Element)) {
          continue;
        }

        Element element = (Element) currentNode;
        String text = element.getAttribute("value").replace("/Database/", "");
        if (!text.isBlank()) {
          batchSettlementRuleFile(insertStageSettlementRule, path, members, text);
        }
      }

      insertStageSettlementRule.executeBatch();
    }
  }

  private static void importEquipmentTemplateStatuses(Connection connection, Path path)
      throws Exception {
    NodeList currentNodeList =
        QuestRulesDao.document(path.resolve("Item/Equipment_Random.xml"))
            .getElementsByTagName("item");

    try (PreparedStatement insertStageSettlementTemplateStatus =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO stage_settlement_template_status VALUES(?,?,?,?)")) {
      for (int currentIndex = 0; currentIndex < currentNodeList.getLength(); currentIndex++) {
        Element localElement = (Element) currentNodeList.item(currentIndex);
        if (localElement.getAttribute("type").equals("Apple::ItemInfo")) {
          QuestRulesDao.Value localValue = QuestRulesDao.read(localElement);
          String value2 = localValue.value("Id");

          for (Entry entry : localValue.child("EquipInfo").child("Status").pairs().entrySet()) {
            insertStageSettlementTemplateStatus.setString(1, value2);
            insertStageSettlementTemplateStatus.setString(2, (String) entry.getKey());
            insertStageSettlementTemplateStatus.setDouble(3, number((String) entry.getValue()));
            insertStageSettlementTemplateStatus.setString(4, "Item/Equipment_Random.xml");
            insertStageSettlementTemplateStatus.addBatch();
          }
        }
      }

      insertStageSettlementTemplateStatus.executeBatch();
    }
  }

  private static void batchSettlementRuleFile(
      PreparedStatement insertStageSettlementRule, Path path, HashSet members, String text)
      throws Exception {
    Path currentPath = path.resolve(text).normalize();
    if (!currentPath.startsWith(path)) {
      throw new IllegalArgumentException("Clear drop source escapes database root");
    }

    NodeList nodeList = QuestRulesDao.document(currentPath).getElementsByTagName("item");

    for (int index = 0; index < nodeList.getLength(); index++) {
      Element currentElement = (Element) nodeList.item(index);
      if (currentElement.getAttribute("type").equals("Apple::Sdb::ItemDropRule")) {
        QuestRulesDao.Value currentValue = QuestRulesDao.read(currentElement);
        if (members.contains(currentValue.value("DropRuleName"))) {
          insertStageSettlementRule.setString(1, currentValue.value("DropRuleName"));
          insertStageSettlementRule.setString(2, currentValue.value("Difficulty"));
          insertStageSettlementRule.setString(3, currentValue.value("Rank"));
          insertStageSettlementRule.setString(4, QuestRulesDao.xml(currentElement));
          insertStageSettlementRule.setString(5, text);
          insertStageSettlementRule.addBatch();
        }
      }
    }
  }
}
