/*
 * 【模块职责】导入转职规则、考官和快捷栏默认配置，并保留旧教程路线。
 * 【上游入口与下游输出】GameplayMigration 从 promotion_defaults.sql、Action/QuestNpc 与职业原表写转职目录。
 * 【线程模型与不变量】资源与 SQL 导入及兼容补录在同一事务，已有标记的目录不重扫。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用合成职业、考官和旧教程状态交叉验证，不触碰实际角色升级。
 */
package org.jfzr.data;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.stream.Stream;
import org.jfzr.data.dao.QuestRulesDao;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

public final class PromotionMigration {
  private PromotionMigration() {}

  public static void apply(Database database, String applyKey) {
    try (Connection connection = database.open();
        Statement statement = connection.createStatement();
        InputStream input =
            PromotionMigration.class.getResourceAsStream("/promotion_defaults.sql"); ) {
      if (input == null) {
        throw new IllegalStateException("Missing promotion schema");
      }

      connection.setAutoCommit(false);

      try {
        for (String text :
            Database.splitStatements(new String(input.readAllBytes(), StandardCharsets.UTF_8))) {
          statement.execute(text);
        }

        preserveOriginalTutorialRoute(statement);
        boolean enabled;
        try (ResultSet rows =
            statement.executeQuery(
                "SELECT 1 FROM gameplay_import_state WHERE source='promotion-local-npc-v1'")) {
          enabled = rows.next();
        }

        if (!enabled) {
          importLocalPromotionMentors(database, applyKey, connection, statement);
        }

        matchCanonicalTrialMentors(connection, statement);

        boolean currentEnabled;
        try (ResultSet rows2 =
            statement.executeQuery(
                "SELECT 1 FROM gameplay_import_state WHERE source='promotion-default-slots-v1'")) {
          currentEnabled = rows2.next();
        }

        if (!currentEnabled) {
          importDefaultQuickSlots(database, applyKey, connection, statement);
        }

        connection.commit();
      } catch (Exception failure) {
        connection.rollback();
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Migrate promotion rules failed", currentFailure);
    }
  }

  private static void preserveOriginalTutorialRoute(Statement statement) throws Exception {
    // Some advanced classes intentionally have no new-character DefaultStage.
    // Preserve the actual base-class route for characters whose tutorial state has
    // no stored route yet. Do not complete the tutorial or replace a saved village.
    String preserveRoute =
        """
        INSERT INTO character_progress(character_id,tutorial_stage)
        SELECT %s.character_id, ci.DefaultStage FROM %s ClassInfo ci
         WHERE ci.Id=%s.old_class AND EXISTS(SELECT 1 FROM StageInfo st WHERE st.Id=ci.DefaultStage)
         %s
        ON CONFLICT(character_id) DO UPDATE SET tutorial_stage=excluded.tutorial_stage
         WHERE character_progress.tutorial_done=0 AND coalesce(character_progress.tutorial_stage,'')=''
        """;
    statement.execute(
        "CREATE TRIGGER IF NOT EXISTS track4_keep_original_route AFTER INSERT ON"
            + " character_class_change BEGIN "
            + preserveRoute.formatted("NEW", "", "NEW", "ORDER BY ci.row_id LIMIT 1")
            + "; END");
    statement.execute(
        preserveRoute.formatted(
            "h",
            "character_class_change h CROSS JOIN",
            "h",
            "AND h.rowid=(SELECT min(first.rowid) FROM character_class_change first WHERE"
                + " first.character_id=h.character_id)"));
  }

  private static void importLocalPromotionMentors(
      Database database, String applyKey, Connection connection, Statement statement)
      throws Exception {
    Path path =
        (applyKey != null && !applyKey.isBlank()
                ? Path.of(applyKey)
                : database.file().getParent().resolve("../../Resource"))
            .toAbsolutePath()
            .normalize()
            .resolve("Common/Database");
    var lookup = new HashMap<String, String>();
    loadSummonNpcActions(path, lookup);
    if (lookup.isEmpty()) {
      // Optional evidence is not a default mentor grant; retry once the local assets are present.
      return;
    }

    var entries = new ArrayList<String>();

    try (ResultSet currentRows =
        statement.executeQuery(
            "SELECT quest_id FROM quest_rule_definition WHERE definition_xml LIKE"
                + " '%<ChangeClass%'")) {
      while (currentRows.next()) {
        entries.add(currentRows.getString(1));
      }
    }

    if (insertLocalPromotionMentors(connection, lookup, entries) == 0) {
      // A valid but unrelated resource must not permanently suppress a later matching import.
      return;
    }

    statement.execute(
        "INSERT INTO gameplay_import_state VALUES('promotion-local-npc-v1','Canonical"
            + " promotion TRAIN stages plus proven SummonFixedNpc action states')");
  }

  private static void loadSummonNpcActions(Path path, HashMap<String, String> lookup) throws Exception {
    Path directory = path.resolve("Action/QuestNpc");
    Stream<Path> listing;
    try {
      listing = Files.list(directory);
    } catch (NoSuchFileException missing) {
      if (Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) {
        return;
      }
      throw missing;
    }

    try (listing) {
      for (Path file : listing.filter(input -> input.toString().endsWith(".xml")).toList()) {
        NodeList items = QuestRulesDao.document(file).getElementsByTagName("item");
        for (int index = 0; index < items.getLength(); index++) {
          Element element = (Element) items.item(index);
          if (!element.getAttribute("type").equals("Apple::Sdb::ActionInfo::State")) {
            continue;
          }

          QuestRulesDao.Value state = QuestRulesDao.read(element);
          if (!state.value("Id").equals("SummonFixedNpc")) {
            continue;
          }

          String id = state.child("Params").pairs().get("Id");
          if (id != null && !id.isBlank()) {
            lookup.put(id, path.relativize(file).toString());
          }
        }
      }
    }
  }

  private static int insertLocalPromotionMentors(
      Connection connection, HashMap<String, String> lookup, List<String> entries) throws Exception {
    int inserted = 0;
    for (String currentText : entries) {
      QuestRulesDao.Rule rule = QuestRulesDao.find(connection, currentText);
      String localValue = rule.root().value("AcceptNpc");
      if (lookup.containsKey(localValue) && localValue.equals(rule.root().value("CompleteNpc"))) {
        for (String localText : rule.root().child("StageIds").strings()) {
          inserted += insertTrainStageMentor(connection, lookup, currentText, localText, localValue);
        }
      }
    }
    return inserted;
  }

  private static int insertTrainStageMentor(
      Connection connection,
      HashMap<String, String> lookup,
      String currentText,
      String localText,
      String localValue)
      throws Exception {
    try (PreparedStatement insertPromotionLocalNpc =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO promotion_local_npc SELECT ?,?,?,? WHERE"
                + " EXISTS(SELECT 1 FROM StageInfo WHERE Id=? AND"
                + " StageSelectUIType='TRAIN')")) {
      insertPromotionLocalNpc.setString(1, currentText);
      insertPromotionLocalNpc.setString(2, localText);
      insertPromotionLocalNpc.setString(3, localValue);
      insertPromotionLocalNpc.setString(4, lookup.get(localValue));
      insertPromotionLocalNpc.setString(5, localText);
      return insertPromotionLocalNpc.executeUpdate();
    }
  }

  private static void matchCanonicalTrialMentors(Connection connection, Statement statement)
      throws Exception {
    try (ResultSet localRows =
        statement.executeQuery("SELECT DISTINCT stage_id,npc_id,source FROM promotion_local_npc")) {
      while (localRows.next()) {
        String text2 = localRows.getString(1);
        String text3 = localRows.getString(2);
        String text4 = localRows.getString(3);
        String text5 = text4.replace('\\', '/');
        String text6 = text5.substring(text5.lastIndexOf(47) + 1, text5.length() - 4);

        try (PreparedStatement insertPromotionTrialMentor =
            connection.prepareStatement(
                "INSERT OR IGNORE INTO promotion_trial_mentor SELECT ?,n.Id,?,? FROM Npc n JOIN"
                    + " PopInfo p ON p.NpcId=n.Id JOIN Sector s ON CAST(p._parent_row_id AS"
                    + " INTEGER)=s.row_id JOIN StageInfo t ON CAST(s._parent_row_id AS"
                    + " INTEGER)=t.row_id WHERE n.ActionListId=? AND t.Id=? AND"
                    + " p._parent_type='Apple::Sdb::Sector'")) {
          insertPromotionTrialMentor.setString(1, text2);
          insertPromotionTrialMentor.setString(2, text3);
          insertPromotionTrialMentor.setString(3, text4);
          insertPromotionTrialMentor.setString(4, text6);
          insertPromotionTrialMentor.setString(5, text2);
          insertPromotionTrialMentor.executeUpdate();
        }
      }
    }
  }

  private static void importDefaultQuickSlots(
      Database database, String applyKey, Connection connection, Statement statement)
      throws Exception {
    Path localPath =
        (applyKey != null && !applyKey.isBlank()
                ? Path.of(applyKey)
                : database.file().getParent().resolve("../../Resource"))
            .toAbsolutePath()
            .normalize()
            .resolve("Common/Database");
    HashSet members = new HashSet();

    try (ResultSet rows3 = statement.executeQuery("SELECT DISTINCT src_file FROM ClassInfo")) {
      while (rows3.next()) {
        members.add(rows3.getString(1));
      }
    }

    for (String text7 : (java.lang.Iterable<String>) (java.lang.Iterable<?>) (members)) {
      NodeList currentNodeList =
          QuestRulesDao.document(localPath.resolve(text7)).getElementsByTagName("item");

      for (int currentIndex = 0; currentIndex < currentNodeList.getLength(); currentIndex++) {
        Element currentElement = (Element) currentNodeList.item(currentIndex);
        if (currentElement.getAttribute("type").equals("Apple::Sdb::ClassInfo")) {
          QuestRulesDao.Value value2 = QuestRulesDao.read(currentElement);

          insertDefaultSkillSlots(connection, value2, text7);
        }
      }
    }

    statement.execute(
        "INSERT INTO gameplay_import_state VALUES('promotion-default-slots-v1','Complete"
            + " canonical ClassInfo.DefaultQuickSlot associative arrays')");
  }

  private static void insertDefaultSkillSlots(
      Connection connection, QuestRulesDao.Value value2, String text7) throws Exception {
    for (QuestRulesDao.Value value3 : value2.child("DefaultQuickSlot").children()) {
      QuestRulesDao.Value value4 = value3.child("value");
      if (value4.value("QuickSlotType").equals("SKILL")) {
        try (PreparedStatement insertPromotionDefaultQuickSlot =
            connection.prepareStatement(
                "INSERT OR IGNORE INTO promotion_default_quick_slot VALUES(?,?,?,?)")) {
          insertPromotionDefaultQuickSlot.setString(1, value2.value("Id"));
          insertPromotionDefaultQuickSlot.setInt(2, Integer.parseInt(value3.value("key")));
          insertPromotionDefaultQuickSlot.setString(3, value4.value("Command"));
          insertPromotionDefaultQuickSlot.setString(4, text7);
          insertPromotionDefaultQuickSlot.executeUpdate();
        }
      }
    }
  }
}
