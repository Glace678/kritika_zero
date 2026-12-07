package org.jfzr.data;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.stream.Stream;
import org.jfzr.data.dao.QuestRulesDao;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

public final class PromotionMigration {
  private PromotionMigration() {
  }

  public static void apply(Database var0, String var1) {
    try {
      try (
        Connection var2 = var0.open();
        Statement var3 = var2.createStatement();
        InputStream var4 = PromotionMigration.class.getResourceAsStream("/promotion_defaults.sql");
      ) {
        if (var4 == null) {
          throw new IllegalStateException("Missing promotion schema");
        }

        var2.setAutoCommit(false);

        try {
          for (String var6 : Database.splitStatements(new String(var4.readAllBytes(), StandardCharsets.UTF_8))) {
            var3.execute(var6);
          }

          // Some advanced classes intentionally have no new-character DefaultStage.
          // Preserve the actual base-class route for characters whose tutorial state has
          // no stored route yet. Do not complete the tutorial or replace a saved village.
          String preserveRoute = """
              INSERT INTO character_progress(character_id,tutorial_stage)
              SELECT %s.character_id, ci.DefaultStage FROM %s ClassInfo ci
               WHERE ci.Id=%s.old_class AND EXISTS(SELECT 1 FROM StageInfo st WHERE st.Id=ci.DefaultStage)
               %s
              ON CONFLICT(character_id) DO UPDATE SET tutorial_stage=excluded.tutorial_stage
               WHERE character_progress.tutorial_done=0 AND coalesce(character_progress.tutorial_stage,'')=''
              """;
          var3.execute("CREATE TRIGGER IF NOT EXISTS track4_keep_original_route AFTER INSERT ON character_class_change BEGIN " +
             preserveRoute.formatted("NEW","","NEW","ORDER BY ci.row_id LIMIT 1") + "; END");
          var3.execute(preserveRoute.formatted("h","character_class_change h CROSS JOIN","h",
             "AND h.rowid=(SELECT min(first.rowid) FROM character_class_change first WHERE first.character_id=h.character_id)"));

          boolean var47;
          try (ResultSet var48 = var3.executeQuery("SELECT 1 FROM gameplay_import_state WHERE source='promotion-local-npc-v1'")) {
            var47 = var48.next();
          }

          if (!var47) {
            Path var49 = (var1 != null && !var1.isBlank() ? Path.of(var1) : var0.file().getParent().resolve("../../Resource"))
              .toAbsolutePath()
              .normalize()
              .resolve("Common/Database");
            HashMap var7 = new HashMap();

            try (Stream<Path> var8 = Files.list(var49.resolve("Action/QuestNpc"))) {
              for (Path var10 : (java.lang.Iterable<Path>)(java.lang.Iterable<?>)(var8.filter(var0x -> var0x.toString().endsWith(".xml")).toList())) {
                NodeList var11 = QuestRulesDao.document(var10).getElementsByTagName("item");

                for (int var12 = 0; var12 < var11.getLength(); var12++) {
                  Element var13 = (Element)var11.item(var12);
                  if (var13.getAttribute("type").equals("Apple::Sdb::ActionInfo::State")) {
                    QuestRulesDao.Value var14 = QuestRulesDao.read(var13);
                    if (var14.value("Id").equals("SummonFixedNpc")) {
                      String var15 = var14.child("Params").pairs().get("Id");
                      if (var15 != null) {
                        var7.put(var15, var49.relativize(var10).toString());
                      }
                    }
                  }
                }
              }
            }

            ArrayList var55 = new ArrayList();

            try (ResultSet var58 = var3.executeQuery("SELECT quest_id FROM quest_rule_definition WHERE definition_xml LIKE '%<ChangeClass%'")) {
              while (var58.next()) {
                var55.add(var58.getString(1));
              }
            }

            for (String var63 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var55)) {
              QuestRulesDao.Rule var66 = QuestRulesDao.find(var2, var63);
              String var69 = var66.root().value("AcceptNpc");
              if (var7.containsKey(var69) && var69.equals(var66.root().value("CompleteNpc"))) {
                for (String var74 : var66.root().child("StageIds").strings()) {
                  try (PreparedStatement var76 = var2.prepareStatement(
                      "INSERT OR IGNORE INTO promotion_local_npc SELECT ?,?,?,? WHERE EXISTS(SELECT 1 FROM StageInfo WHERE Id=? AND StageSelectUIType='TRAIN')"
                    )) {
                    var76.setString(1, var63);
                    var76.setString(2, var74);
                    var76.setString(3, var69);
                    var76.setString(4, (String)var7.get(var69));
                    var76.setString(5, var74);
                    var76.executeUpdate();
                  }
                }
              }
            }

            var3.execute(
              "INSERT INTO gameplay_import_state VALUES('promotion-local-npc-v1','Canonical promotion TRAIN stages plus proven SummonFixedNpc action states')"
            );
          }

          try (ResultSet var50 = var3.executeQuery("SELECT DISTINCT stage_id,npc_id,source FROM promotion_local_npc")) {
            while (var50.next()) {
              String var52 = var50.getString(1);
              String var56 = var50.getString(2);
              String var60 = var50.getString(3);
              String var64 = var60.replace('\\', '/');
              String var67 = var64.substring(var64.lastIndexOf(47) + 1, var64.length() - 4);

              try (PreparedStatement var70 = var2.prepareStatement(
                  "INSERT OR IGNORE INTO promotion_trial_mentor SELECT ?,n.Id,?,? FROM Npc n JOIN PopInfo p ON p.NpcId=n.Id JOIN Sector s ON CAST(p._parent_row_id AS INTEGER)=s.row_id JOIN StageInfo t ON CAST(s._parent_row_id AS INTEGER)=t.row_id WHERE n.ActionListId=? AND t.Id=? AND p._parent_type='Apple::Sdb::Sector'"
                )) {
                var70.setString(1, var52);
                var70.setString(2, var56);
                var70.setString(3, var60);
                var70.setString(4, var67);
                var70.setString(5, var52);
                var70.executeUpdate();
              }
            }
          }

          boolean var51;
          try (ResultSet var53 = var3.executeQuery("SELECT 1 FROM gameplay_import_state WHERE source='promotion-default-slots-v1'")) {
            var51 = var53.next();
          }

          if (!var51) {
            Path var54 = (var1 != null && !var1.isBlank() ? Path.of(var1) : var0.file().getParent().resolve("../../Resource"))
              .toAbsolutePath()
              .normalize()
              .resolve("Common/Database");
            HashSet var57 = new HashSet();

            try (ResultSet var61 = var3.executeQuery("SELECT DISTINCT src_file FROM ClassInfo")) {
              while (var61.next()) {
                var57.add(var61.getString(1));
              }
            }

            for (String var65 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var57)) {
              NodeList var68 = QuestRulesDao.document(var54.resolve(var65)).getElementsByTagName("item");

              for (int var71 = 0; var71 < var68.getLength(); var71++) {
                Element var73 = (Element)var68.item(var71);
                if (var73.getAttribute("type").equals("Apple::Sdb::ClassInfo")) {
                  QuestRulesDao.Value var75 = QuestRulesDao.read(var73);

                  for (QuestRulesDao.Value var16 : var75.child("DefaultQuickSlot").children()) {
                    QuestRulesDao.Value var17 = var16.child("value");
                    if (var17.value("QuickSlotType").equals("SKILL")) {
                      try (PreparedStatement var18 = var2.prepareStatement("INSERT OR IGNORE INTO promotion_default_quick_slot VALUES(?,?,?,?)")) {
                        var18.setString(1, var75.value("Id"));
                        var18.setInt(2, Integer.parseInt(var16.value("key")));
                        var18.setString(3, var17.value("Command"));
                        var18.setString(4, var65);
                        var18.executeUpdate();
                      }
                    }
                  }
                }
              }
            }

            var3.execute(
              "INSERT INTO gameplay_import_state VALUES('promotion-default-slots-v1','Complete canonical ClassInfo.DefaultQuickSlot associative arrays')"
            );
          }

          var2.commit();
        } catch (Exception var42) {
          var2.rollback();
          throw var42;
        }
      }
    } catch (Exception var46) {
      throw new IllegalStateException("Migrate promotion rules failed", var46);
    }
  }
}
