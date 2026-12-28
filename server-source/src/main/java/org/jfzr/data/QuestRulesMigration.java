/* 【模块职责】启动时补齐启用任务的完整规则树；不改角色、任务进度或奖励。
 * 【上游入口与下游输出】GameplayMigration.apply 传入资源根，写 quest_rule_definition 与静态导入标记。
 * 【线程模型与不变量】启动线程单事务；旧标记不代表规则完整，原记录不覆盖，失败整批回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更清单、摘要或默认值时运行 QuestCorpusRegression 的重复与回滚用例。
 */

package org.jfzr.data;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.SQLException;
import java.util.HashSet;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.world.quest.QuestReferenceIndex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Element;

public final class QuestRulesMigration {
  private static final Logger LOG = LoggerFactory.getLogger(QuestRulesMigration.class);
  private static final String LEGACY_KEY = "quest-runtime-v1";

  private QuestRulesMigration() {}

  public static void apply(Database database, String resourceRoot) {
    Path root = database.file().getParent().resolve("../../Resource");
    if (resourceRoot != null && !resourceRoot.isBlank()) {
      root = Path.of(resourceRoot);
    }
    Path source = root.toAbsolutePath().normalize().resolve("Common/Database");
    warmReference(source);
    try (Connection connection = database.open()) {
      connection.setAutoCommit(false);
      try {
        installSchema(connection);
        boolean seeded = QuestCatalogMigration.stamp(connection, LEGACY_KEY) != null;
        // Earlier installed servers can run entirely from a preseeded database and resource-minimal.
        if (!seeded || Files.exists(source.resolve("QuestList.xml"))) {
          QuestCatalogMigration.reconcile(source, connection, seeded);
        }
        if (!seeded || Files.isRegularFile(source.resolve("QuestRewardByLevel.xml"))) {
          importRewardCurve(source, connection);
        }
        if (!seeded || Files.isRegularFile(source.resolve("QuestSetting.xml"))) {
          importLimit(source, connection);
        }
        if (!seeded) {
          QuestCatalogMigration.mark(connection, LEGACY_KEY, "QuestList enabled canonical definitions");
        }
        connection.commit();
      } catch (Exception failure) {
        org.jfzr.data.dao.TransactionRollback.connection(connection, failure);
        throw failure;
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Import complete quest rules failed", failure);
    }
  }

  private static void warmReference(Path source) {
    try {
      var selected = QuestReferenceIndex.configured(source);
      if (selected.isPresent()) {
        var snapshot = selected.get();
        LOG.info("Quest reference only: files={} inMemory={} differences={}",
            snapshot.verifiedFiles(), snapshot.binaryQuests().size(), snapshot.differences());
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Cannot verify explicitly selected quest reference", failure);
    }
  }

  private static void installSchema(Connection connection) throws Exception {
    try (Statement statement = connection.createStatement();
        InputStream input = QuestRulesMigration.class.getResourceAsStream("/quest_runtime_defaults.sql")) {
      if (input == null) {
        throw new IllegalStateException("Missing quest runtime schema");
      }
      String sql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
      for (String item : Database.splitStatements(sql)) {
        statement.execute(item);
      }
    }
    requireSetting(connection, "quest.batch_main_level_gap");
  }

  private static void importLimit(Path source, Connection connection) throws Exception {
    var root = QuestRulesDao.document(source.resolve("QuestSetting.xml")).getDocumentElement();
    String limit = QuestRulesDao.read(root).child("QuestSettingInfo").value("MaximumNumberOfAcceptedQuests");
    if (Integer.parseInt(limit) <= 0) {
      throw new IllegalArgumentException("Invalid MaximumNumberOfAcceptedQuests");
    }
    if (hasSetting(connection, "quest.max_accepted")) {
      return;
    }
    try (var setting = connection.prepareStatement("INSERT OR IGNORE INTO gameplay_setting VALUES(?,?,?)")) {
      setting.setString(1, "quest.max_accepted");
      setting.setString(2, limit);
      setting.setString(3, "QuestSetting.xml");
      setting.executeUpdate();
    }
    requireSetting(connection, "quest.max_accepted");
  }

  private static boolean hasSetting(Connection connection, String key) throws SQLException {
    try (var query = connection.prepareStatement("SELECT 1 FROM gameplay_setting WHERE key=?")) {
      query.setString(1, key);
      try (var row = query.executeQuery()) {
        return row.next();
      }
    }
  }

  private static void requireSetting(Connection connection, String key) throws SQLException {
    if (!hasSetting(connection, key)) {
      throw new SQLException("Quest setting was not stored: " + key);
    }
  }

  private static HashSet<Integer> installedLevels(Connection connection) throws SQLException {
    var levels = new HashSet<Integer>();
    try (var query = connection.createStatement();
        var rows = query.executeQuery("SELECT level FROM quest_reward_by_level")) {
      while (rows.next()) {
        levels.add(rows.getInt(1));
      }
    }
    return levels;
  }

  private static void importRewardCurve(Path root, Connection connection) throws Exception {
    var document = QuestRulesDao.document(root.resolve("QuestRewardByLevel.xml"));
    var rewards = (Element) document.getElementsByTagName("Rewards").item(0);
    var installed = installedLevels(connection);
    var expected = new HashSet<Integer>();
    try (PreparedStatement insert =
        connection.prepareStatement("INSERT OR IGNORE INTO quest_reward_by_level VALUES(?,?,?,?)")) {
      for (var row : QuestRulesDao.read(rewards).children()) {
        int level = Integer.parseInt(row.value("key"));
        expected.add(level);
        if (!installed.add(level)) {
          continue;
        }
        var reward = row.child("value");
        insert.setInt(1, level);
        insert.setLong(2, reward.number("Exp", 0L));
        insert.setLong(3, reward.number("Gold", 0L));
        insert.setString(4, "QuestRewardByLevel.xml");
        insert.addBatch();
      }
      insert.executeBatch();
    }
    if (!installedLevels(connection).containsAll(expected)) {
      throw new SQLException("Quest reward curve import incomplete");
    }
  }
}
