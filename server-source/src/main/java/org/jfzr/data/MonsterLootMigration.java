package org.jfzr.data;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.data.dao.QuestRulesDao;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

public final class MonsterLootMigration {
  private MonsterLootMigration() {
  }

  public static void apply(Database var0, String var1) {
    Path var2 = (var1 != null && !var1.isBlank() ? Path.of(var1) : var0.file().getParent().resolve("../../Resource")).toAbsolutePath().normalize();
    Path var3 = var2.resolve("Common/Database");

    try {
      try (
        Connection var4 = var0.open();
        Statement var5 = var4.createStatement();
      ) {
        var4.setAutoCommit(false);

        try {
          var5.execute("CREATE TABLE IF NOT EXISTS monster_loot_import(source TEXT PRIMARY KEY)");
          var5.execute(
            "CREATE TABLE IF NOT EXISTS monster_loot_rule(rule_id TEXT NOT NULL,difficulty TEXT NOT NULL,rank TEXT NOT NULL,definition_xml TEXT NOT NULL,source TEXT NOT NULL,PRIMARY KEY(rule_id,difficulty,rank))"
          );
          var5.execute("CREATE TABLE IF NOT EXISTS monster_loot_npc(npc_id TEXT PRIMARY KEY,definition_xml TEXT NOT NULL,source TEXT NOT NULL)");
          var5.execute("CREATE TABLE IF NOT EXISTS monster_loot_npc_definition(npc_id TEXT PRIMARY KEY,definition_xml TEXT NOT NULL,source TEXT NOT NULL)");
          var5.execute("CREATE TABLE IF NOT EXISTS monster_loot_gold(key TEXT PRIMARY KEY,value REAL NOT NULL)");
          var5.execute("CREATE TABLE IF NOT EXISTS monster_loot_rank(rank TEXT PRIMARY KEY,wire_rank INTEGER NOT NULL,drop_count INTEGER NOT NULL)");
          var5.execute(
            "CREATE TABLE IF NOT EXISTS monster_loot_death(character_id INTEGER NOT NULL,run_id TEXT NOT NULL,sector_id TEXT NOT NULL,npc_serial INTEGER NOT NULL,npc_id TEXT NOT NULL,PRIMARY KEY(character_id,run_id,sector_id,npc_serial))"
          );
          var5.execute(
            "CREATE TABLE IF NOT EXISTS monster_ground_loot(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,run_id TEXT NOT NULL,sector_id TEXT NOT NULL,npc_serial INTEGER NOT NULL,ordinal INTEGER NOT NULL,item_id TEXT NOT NULL,quantity INTEGER NOT NULL,gold INTEGER NOT NULL,grade TEXT NOT NULL,status_xml TEXT NOT NULL,x REAL NOT NULL,y REAL NOT NULL,z REAL NOT NULL,npc_rank INTEGER NOT NULL,state TEXT NOT NULL DEFAULT 'GROUND',inventory_id INTEGER,created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,UNIQUE(character_id,run_id,sector_id,npc_serial,ordinal))"
          );
          var5.execute(
            "CREATE TABLE IF NOT EXISTS monster_ground_status(loot_id INTEGER NOT NULL,status_key TEXT NOT NULL,value REAL NOT NULL,PRIMARY KEY(loot_id,status_key))"
          );

          try (ResultSet var6 = var5.executeQuery("SELECT 1 FROM monster_loot_import WHERE source='enabled-cn-v1'")) {
            if (var6.next()) {
              var4.commit();
              return;
            }
          }

          Node var39 = QuestRulesDao.document(var3.resolve("DropRuleInfos.xml")).getElementsByTagName("ItemDropRuleInfos").item(0);

          try (PreparedStatement var7 = var4.prepareStatement("INSERT OR IGNORE INTO monster_loot_rule VALUES(?,?,?,?,?)")) {
            for (Node var9 = var39.getFirstChild(); var9 != null; var9 = var9.getNextSibling()) {
              if (var9 instanceof Element var8) {
                String var10 = var8.getAttribute("value").replace("/Database/", "");
                if (!var10.isBlank()) {
                  if (var10.contains("_KR") || var10.equals("Item/DropRules.xml")) {
                    throw new IllegalStateException("CN drop manifest includes a foreign or obsolete rule source");
                  }

                  Path var11 = var3.resolve(var10).normalize();
                  if (!var11.startsWith(var3)) {
                    throw new IllegalArgumentException("Drop path escapes database root");
                  }

                  NodeList var12 = QuestRulesDao.document(var11).getElementsByTagName("item");

                  for (int var13 = 0; var13 < var12.getLength(); var13++) {
                    Element var14 = (Element)var12.item(var13);
                    if (var14.getAttribute("type").equals("Apple::Sdb::ItemDropRule")) {
                      QuestRulesDao.Value var15 = QuestRulesDao.read(var14);
                      var7.setString(1, var15.value("DropRuleName"));
                      var7.setString(2, var15.value("Difficulty"));
                      var7.setString(3, var15.value("Rank"));
                      var7.setString(4, QuestRulesDao.xml(var14));
                      var7.setString(5, var10);
                      var7.addBatch();
                    }
                  }
                }
              }
            }

            var7.executeBatch();
          }

          LinkedHashMap var40 = new LinkedHashMap();

          try (ResultSet var41 = var5.executeQuery("SELECT Id,src_file FROM NpcDropInfo ORDER BY row_id")) {
            while (var41.next()) {
              var40.putIfAbsent(var41.getString(1), var41.getString(2));
            }
          }

          try (PreparedStatement var42 = var4.prepareStatement("INSERT OR IGNORE INTO monster_loot_npc VALUES(?,?,?)")) {
            for (String var49 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(new LinkedHashSet(var40.values()))) {
              NodeList var52 = QuestRulesDao.document(var3.resolve(var49)).getElementsByTagName("item");

              for (int var56 = 0; var56 < var52.getLength(); var56++) {
                Element var59 = (Element)var52.item(var56);
                if (var59.getAttribute("type").equals("Apple::Sdb::NpcDropInfo")) {
                  String var62 = QuestRulesDao.read(var59).value("Id");
                  if (var49.equals(var40.get(var62))) {
                    var42.setString(1, var62);
                    var42.setString(2, QuestRulesDao.xml(var59));
                    var42.setString(3, var49);
                    var42.addBatch();
                  }
                }
              }
            }

            var42.executeBatch();
          }

          var40.clear();

          try (ResultSet var43 = var5.executeQuery("SELECT Id,src_file FROM Npc WHERE COALESCE(_parent_type,'')='' ORDER BY row_id")) {
            while (var43.next()) {
              var40.putIfAbsent(var43.getString(1), var43.getString(2));
            }
          }

          try (PreparedStatement var44 = var4.prepareStatement("INSERT OR IGNORE INTO monster_loot_npc_definition VALUES(?,?,?)")) {
            for (String var50 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(new LinkedHashSet(var40.values()))) {
              NodeList var53 = QuestRulesDao.document(var3.resolve(var50)).getElementsByTagName("item");

              for (int var57 = 0; var57 < var53.getLength(); var57++) {
                Element var60 = (Element)var53.item(var57);
                if (var60.getAttribute("type").equals("Apple::Sdb::Npc")) {
                  String var63 = QuestRulesDao.read(var60).value("Id");
                  if (var50.equals(var40.get(var63))) {
                    var44.setString(1, var63);
                    var44.setString(2, QuestRulesDao.xml(var60));
                    var44.setString(3, var50);
                    var44.addBatch();
                  }
                }
              }
            }

            var44.executeBatch();
          }

          byte[] var45 = Files.readAllBytes(var2.resolve("Common/Script/Formula/NpcStatus.lua"));
          String var48 = new String(var45, var45.length > 1 && var45[0] == -1 && var45[1] == -2 ? StandardCharsets.UTF_16LE : StandardCharsets.ISO_8859_1);
          Matcher var51 = Pattern.compile(
              "NpcStatus\\[\"Gold\"\\](?:\\.(Basis|Increment|EliteRate|NamedRate|ChampionRate|BossRate)|\\[\"([^\"]+)\"\\])\\s*=\\s*([0-9.eE+-]+)\\s*;"
            )
            .matcher(var48);

          try (PreparedStatement var54 = var4.prepareStatement("INSERT OR IGNORE INTO monster_loot_gold VALUES(?,?)")) {
            while (var51.find()) {
              var54.setString(1, var51.group(1) == null ? var51.group(2) : var51.group(1));
              var54.setDouble(2, Double.parseDouble(var51.group(3)));
              var54.addBatch();
            }

            var54.executeBatch();
          }

          NodeList var55 = QuestRulesDao.document(var3.resolve("Rank/Ranks.xml")).getElementsByTagName("item");
          int var58 = 0;

          try (PreparedStatement var61 = var4.prepareStatement("INSERT OR IGNORE INTO monster_loot_rank VALUES(?,?,?)")) {
            for (int var64 = 0; var64 < var55.getLength(); var64++) {
              Element var65 = (Element)var55.item(var64);
              if (var65.getAttribute("type").equals("Apple::Sdb::Rank")) {
                QuestRulesDao.Value var16 = QuestRulesDao.read(var65);
                var61.setString(1, var16.value("Id"));
                var61.setInt(2, var58++);
                var61.setInt(3, (int)var16.number("ItemDropCount", 1L));
                var61.addBatch();
              }
            }

            var61.executeBatch();
          }

          var5.execute("INSERT INTO monster_loot_import VALUES('enabled-cn-v1')");
          var4.commit();
        } catch (Exception var35) {
          var4.rollback();
          throw var35;
        }
      }
    } catch (Exception var38) {
      throw new IllegalStateException("Migrate CN monster loot failed", var38);
    }
  }
}
