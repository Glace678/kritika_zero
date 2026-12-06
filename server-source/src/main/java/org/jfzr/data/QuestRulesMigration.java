package org.jfzr.data;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import org.jfzr.data.dao.QuestRulesDao;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

public final class QuestRulesMigration {
  private QuestRulesMigration() {
  }

  public static void apply(Database var0, String var1) {
    Path var2 = (var1 != null && !var1.isBlank() ? Path.of(var1) : var0.file().getParent().resolve("../../Resource"))
      .toAbsolutePath()
      .normalize()
      .resolve("Common/Database");

    try {
      try (
        Connection var3 = var0.open();
        Statement var4 = var3.createStatement();
        InputStream var5 = QuestRulesMigration.class.getResourceAsStream("/quest_runtime_defaults.sql");
      ) {
        if (var5 == null) {
          throw new IllegalStateException("Missing quest runtime schema");
        }

        var3.setAutoCommit(false);

        try {
          for (String var7 : Database.splitStatements(new String(var5.readAllBytes(), StandardCharsets.UTF_8))) {
            var4.execute(var7);
          }

          if (!imported(var3, "quest-runtime-v1")) {
            LinkedHashMap var38 = new LinkedHashMap();

            try (ResultSet var39 = var4.executeQuery(
                "SELECT Id,src_file FROM Quest ORDER BY CASE WHEN src_file='Quest/Quest_CN.xml' THEN 0 WHEN src_file='Quest/Quest.xml' THEN 1 ELSE 2 END,row_id"
              )) {
              while (var39.next()) {
                if (var39.getString(1) != null) {
                  var38.putIfAbsent(var39.getString(1), var39.getString(2));
                }
              }
            }

            Document var40 = QuestRulesDao.document(var2.resolve("QuestList.xml"));
            NodeList var8 = var40.getElementsByTagName("item");

            try (PreparedStatement var9 = var3.prepareStatement("INSERT OR IGNORE INTO quest_rule_definition VALUES(?,?,?,?,?)")) {
              for (int var10 = 0; var10 < var8.getLength(); var10++) {
                String var11 = ((Element)var8.item(var10)).getAttribute("value").replace("/Database/", "");
                if (!var11.isBlank()) {
                  Path var12 = var2.resolve(var11).normalize();
                  if (!var12.startsWith(var2)) {
                    throw new IllegalArgumentException("Quest source escapes database root");
                  }

                  Document var13 = QuestRulesDao.document(var12);
                  NodeList var14 = var13.getElementsByTagName("item");

                  for (int var15 = 0; var15 < var14.getLength(); var15++) {
                    Element var16 = (Element)var14.item(var15);
                    if (var16.getAttribute("type").equals("Apple::StaticDatabase::Quest")) {
                      QuestRulesDao.Value var17 = QuestRulesDao.read(var16);
                      String var18 = var17.value("Id");
                      String var19 = var17.value("Category");
                      if (!var18.isBlank() && !var19.isBlank() && var11.equals(var38.get(var18))) {
                        var9.setString(1, var18);
                        var9.setString(2, var19);
                        var9.setInt(3, (int)var17.number("Level", 1L));
                        var9.setString(4, QuestRulesDao.xml(var16));
                        var9.setString(5, var11);
                        var9.addBatch();
                      }
                    }
                  }
                }
              }

              var9.executeBatch();
            }

            Document var41 = QuestRulesDao.document(var2.resolve("QuestRewardByLevel.xml"));
            Element var42 = (Element)var41.getElementsByTagName("Rewards").item(0);

            try (PreparedStatement var43 = var3.prepareStatement("INSERT OR IGNORE INTO quest_reward_by_level VALUES(?,?,?,?)")) {
              for (QuestRulesDao.Value var48 : QuestRulesDao.read(var42).children()) {
                QuestRulesDao.Value var49 = var48.child("value");
                var43.setInt(1, Integer.parseInt(var48.value("key")));
                var43.setLong(2, var49.number("Exp", 0L));
                var43.setLong(3, var49.number("Gold", 0L));
                var43.setString(4, "QuestRewardByLevel.xml");
                var43.addBatch();
              }

              var43.executeBatch();
            }

            QuestRulesDao.Value var44 = QuestRulesDao.read(QuestRulesDao.document(var2.resolve("QuestSetting.xml")).getDocumentElement())
              .child("QuestSettingInfo");

            try (PreparedStatement var46 = var3.prepareStatement("INSERT OR IGNORE INTO gameplay_setting VALUES(?,?,?)")) {
              var46.setString(1, "quest.max_accepted");
              var46.setString(2, var44.value("MaximumNumberOfAcceptedQuests"));
              var46.setString(3, "QuestSetting.xml");
              var46.executeUpdate();
            }

            try (PreparedStatement var47 = var3.prepareStatement("INSERT INTO gameplay_import_state VALUES(?,?)")) {
              var47.setString(1, "quest-runtime-v1");
              var47.setString(2, "QuestList enabled canonical definitions, complete trees");
              var47.executeUpdate();
            }
          }

          var3.commit();
        } catch (Exception var33) {
          var3.rollback();
          throw var33;
        }
      }
    } catch (Exception var37) {
      throw new IllegalStateException("Import complete quest rules failed", var37);
    }
  }

  private static boolean imported(Connection var0, String var1) throws Exception {
    boolean var4;
    try (PreparedStatement var2 = var0.prepareStatement("SELECT 1 FROM gameplay_import_state WHERE source=?")) {
      var2.setString(1, var1);

      try (ResultSet var3 = var2.executeQuery()) {
        var4 = var3.next();
      }
    }

    return var4;
  }
}
