package org.jfzr.data;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map.Entry;
import org.jfzr.data.dao.QuestRulesDao;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

public final class GuideQuestRulesMigration {
  private static final String IMPORT = "guide-enabled-rules-v1";

  private GuideQuestRulesMigration() {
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
      ) {
        var3.setAutoCommit(false);

        try {
          try (PreparedStatement var5 = var3.prepareStatement("SELECT 1 FROM gameplay_import_state WHERE source=?")) {
            var5.setString(1, "guide-enabled-rules-v1");

            try (ResultSet var6 = var5.executeQuery()) {
              if (var6.next()) {
                var3.commit();
                return;
              }
            }
          }

          LinkedHashMap var37 = new LinkedHashMap();
          NodeList var38 = QuestRulesDao.document(var2.resolve("QuestList.xml")).getElementsByTagName("item");

          try (PreparedStatement var7 = var3.prepareStatement("SELECT 1 FROM Quest WHERE Id=? AND src_file=? AND Category='GUIDE' LIMIT 1")) {
            for (int var8 = 0; var8 < var38.getLength(); var8++) {
              String var9 = ((Element)var38.item(var8)).getAttribute("value");
              if (!var9.isBlank()) {
                if (!var9.startsWith("/Database/")) {
                  throw new IllegalArgumentException("Unsupported quest source path: " + var9);
                }

                String var10 = var9.substring("/Database/".length());
                Path var11 = var2.resolve(var10).normalize();
                if (!var11.startsWith(var2)) {
                  throw new IllegalArgumentException("Quest source escapes database root");
                }

                NodeList var12 = QuestRulesDao.document(var11).getElementsByTagName("item");

                for (int var13 = 0; var13 < var12.getLength(); var13++) {
                  Element var14 = (Element)var12.item(var13);
                  if ("Apple::StaticDatabase::Quest".equals(var14.getAttribute("type"))) {
                    QuestRulesDao.Value var15 = QuestRulesDao.read(var14);
                    if ("GUIDE".equals(var15.value("Category")) && !var15.value("Id").isBlank()) {
                      var7.setString(1, var15.value("Id"));
                      var7.setString(2, var10);

                      try (ResultSet var16 = var7.executeQuery()) {
                        if (!var16.next()) {
                          throw new IllegalStateException("Enabled guide is missing its imported Quest record: " + var15.value("Id"));
                        }
                      }

                      var37.putIfAbsent(var15.value("Id"), new GuideQuestRulesMigration.SourceRule(var15, QuestRulesDao.xml(var14), var10));
                    }
                  }
                }
              }
            }
          }

          if (var37.isEmpty()) {
            throw new IllegalStateException("No enabled GUIDE definitions found");
          }

          try (PreparedStatement var39 = var3.prepareStatement("INSERT OR IGNORE INTO quest_rule_definition VALUES(?,?,?,?,?)")) {
            for (Entry var42 : (java.lang.Iterable<Entry>)(java.lang.Iterable<?>)(var37.entrySet())) {
              GuideQuestRulesMigration.SourceRule var43 = (GuideQuestRulesMigration.SourceRule)var42.getValue();
              var39.setString(1, (String)var42.getKey());
              var39.setString(2, "GUIDE");
              var39.setInt(3, (int)var43.rule().number("Level", 1L));
              var39.setString(4, var43.xml());
              var39.setString(5, var43.path());
              var39.addBatch();
            }

            var39.executeBatch();
          }

          try (PreparedStatement var40 = var3.prepareStatement("INSERT INTO gameplay_import_state(source,stamp) VALUES(?,?)")) {
            var40.setString(1, "guide-enabled-rules-v1");
            var40.setString(2, "ISSUE-048: missing GUIDE trees from enabled QuestList sources only");
            var40.executeUpdate();
          }

          var3.commit();
        } catch (Exception var33) {
          var3.rollback();
          throw var33;
        }
      }
    } catch (Exception var36) {
      throw new IllegalStateException("Import enabled guide quest rules failed", var36);
    }
  }

  private static record SourceRule(QuestRulesDao.Value rule, String xml, String path) {
  }
}
