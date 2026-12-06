package org.jfzr.data;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map.Entry;
import org.jfzr.data.dao.QuestRulesDao;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

public final class MonsterLootCatalogMigration {
  private MonsterLootCatalogMigration() {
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
          var4.execute("CREATE TABLE IF NOT EXISTS monster_loot_category(category_id TEXT PRIMARY KEY,definition_xml TEXT NOT NULL,source TEXT NOT NULL)");
          var4.execute(
            "CREATE TABLE IF NOT EXISTS monster_loot_npc_retired(npc_id TEXT PRIMARY KEY,definition_xml TEXT NOT NULL,source TEXT NOT NULL,reason TEXT NOT NULL)"
          );
          boolean var5 = false;

          try (ResultSet var6 = var4.executeQuery("PRAGMA table_info(monster_ground_loot)")) {
            while (var6.next()) {
              if (var6.getString("name").equals("enhance_level")) {
                var5 = true;
              }
            }
          }

          if (!var5) {
            var4.execute("ALTER TABLE monster_ground_loot ADD COLUMN enhance_level INTEGER NOT NULL DEFAULT 0");
          }

          try (ResultSet var38 = var4.executeQuery("SELECT 1 FROM monster_loot_import WHERE source='active-cn-extra-v2'")) {
            if (var38.next()) {
              var3.commit();
              return;
            }
          }

          QuestRulesDao.Value var39 = QuestRulesDao.read(QuestRulesDao.document(var2.resolve("DBList.xml")).getDocumentElement()).child("DatabaseList");
          String var7 = relative(var39.value("CategoryDropInfoPath"));
          if (!var7.endsWith("_CN.xml")) {
            throw new IllegalStateException("Category catalog is not the configured CN source");
          }

          try (PreparedStatement var8 = var3.prepareStatement("INSERT OR IGNORE INTO monster_loot_category VALUES(?,?,?)")) {
            NodeList var9 = QuestRulesDao.document(resolve(var2, var7)).getElementsByTagName("item");

            for (int var10 = 0; var10 < var9.getLength(); var10++) {
              Element var11 = (Element)var9.item(var10);
              if (var11.getAttribute("type").equals("Apple::Sdb::CategoryDropInfo")) {
                var8.setString(1, QuestRulesDao.read(var11).value("Id"));
                var8.setString(2, QuestRulesDao.xml(var11));
                var8.setString(3, var7);
                var8.addBatch();
              }
            }

            var8.executeBatch();
          }

          Node var40 = QuestRulesDao.document(resolve(var2, relative(var39.value("NpcDropInfoListFilePath")))).getElementsByTagName("NpcDropInfoList").item(0);
          LinkedHashSet var41 = new LinkedHashSet();

          for (Node var44 = var40.getFirstChild(); var44 != null; var44 = var44.getNextSibling()) {
            if (var44 instanceof Element var42) {
              var41.add(relative(var42.getAttribute("value")));
            }
          }

          LinkedHashMap var43 = new LinkedHashMap();

          try (ResultSet var45 = var4.executeQuery("SELECT npc_id,source FROM monster_loot_npc")) {
            while (var45.next()) {
              if (!var41.contains(var45.getString(2))) {
                var43.put(var45.getString(1), var45.getString(2));
              }
            }
          }

          HashMap var46 = new HashMap();

          for (String var13 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(new LinkedHashSet(var43.values()))) {
            NodeList var14 = QuestRulesDao.document(resolve(var2, var13)).getElementsByTagName("item");

            for (int var15 = 0; var15 < var14.getLength(); var15++) {
              Element var16 = (Element)var14.item(var15);
              if (var16.getAttribute("type").equals("Apple::Sdb::NpcDropInfo")) {
                var46.put(var13 + "\n" + QuestRulesDao.read(var16).value("Id"), QuestRulesDao.xml(var16));
              }
            }
          }

          for (Entry var49 : (java.lang.Iterable<Entry>)(java.lang.Iterable<?>)(var43.entrySet())) {
            String var51 = (String)var46.get((String)var49.getValue() + "\n" + (String)var49.getKey());
            if (var51 != null) {
              try (PreparedStatement var53 = var3.prepareStatement(
                  "INSERT OR IGNORE INTO monster_loot_npc_retired SELECT npc_id,definition_xml,source,'disabled by active NpcDropInfoList.xml; original unedited import' FROM monster_loot_npc WHERE npc_id=? AND source=? AND definition_xml=?"
                )) {
                var53.setString(1, (String)var49.getKey());
                var53.setString(2, (String)var49.getValue());
                var53.setString(3, var51);
                var53.executeUpdate();
              }

              try (PreparedStatement var54 = var3.prepareStatement("DELETE FROM monster_loot_npc WHERE npc_id=? AND source=? AND definition_xml=?")) {
                var54.setString(1, (String)var49.getKey());
                var54.setString(2, (String)var49.getValue());
                var54.setString(3, var51);
                var54.executeUpdate();
              }
            }
          }

          try (PreparedStatement var48 = var3.prepareStatement("INSERT OR IGNORE INTO monster_loot_npc VALUES(?,?,?)")) {
            for (String var52 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var41)) {
              NodeList var55 = QuestRulesDao.document(resolve(var2, var52)).getElementsByTagName("item");

              for (int var56 = 0; var56 < var55.getLength(); var56++) {
                Element var17 = (Element)var55.item(var56);
                if (var17.getAttribute("type").equals("Apple::Sdb::NpcDropInfo")) {
                  var48.setString(1, QuestRulesDao.read(var17).value("Id"));
                  var48.setString(2, QuestRulesDao.xml(var17));
                  var48.setString(3, var52);
                  var48.addBatch();
                }
              }
            }

            var48.executeBatch();
          }

          var4.execute("INSERT INTO monster_loot_import VALUES('active-cn-extra-v2')");
          var3.commit();
        } catch (Exception var34) {
          var3.rollback();
          throw var34;
        }
      }
    } catch (Exception var37) {
      throw new IllegalStateException("Import active CN loot catalogs failed", var37);
    }
  }

  private static String relative(String var0) {
    if (var0 != null && var0.startsWith("/Database/")) {
      return var0.substring("/Database/".length());
    } else {
      throw new IllegalArgumentException("Invalid active loot source");
    }
  }

  private static Path resolve(Path var0, String var1) {
    Path var2 = var0.resolve(var1).normalize();
    if (!var2.startsWith(var0)) {
      throw new IllegalArgumentException("Loot source escapes database root");
    } else {
      return var2;
    }
  }
}
