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
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.data.dao.QuestRulesDao;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

public final class NpcVitalMigration {
  private NpcVitalMigration() {
  }

  public static void apply(Database var0, String var1) {
    Path var2 = (var1 != null && !var1.isBlank() ? Path.of(var1) : var0.file().getParent().resolve("../../Resource")).toAbsolutePath().normalize();

    try {
      try (
        Connection var3 = var0.open();
        Statement var4 = var3.createStatement();
      ) {
        var3.setAutoCommit(false);

        try {
          var4.execute("CREATE TABLE IF NOT EXISTS npc_vital_import(source TEXT PRIMARY KEY)");
          var4.execute("CREATE TABLE IF NOT EXISTS npc_vital_level(level INTEGER NOT NULL,kind TEXT NOT NULL,value REAL NOT NULL,PRIMARY KEY(level,kind))");
          var4.execute("CREATE TABLE IF NOT EXISTS npc_vital_class(class_type TEXT PRIMARY KEY,rate REAL NOT NULL)");
          var4.execute(
            "CREATE TABLE IF NOT EXISTS npc_vital_default(npc_id TEXT PRIMARY KEY,hit_counter REAL,absolute_hp REAL,hp_rate REAL NOT NULL,little_hp INTEGER NOT NULL,source TEXT NOT NULL)"
          );
          var4.execute("CREATE TABLE IF NOT EXISTS npc_vital_race(race_id TEXT PRIMARY KEY,hp_rate REAL NOT NULL)");
          var4.execute("CREATE TABLE IF NOT EXISTS npc_vital_policy(key TEXT PRIMARY KEY,value REAL NOT NULL)");

          try (ResultSet var5 = var4.executeQuery("SELECT 1 FROM npc_vital_import WHERE source='npc-life-v1'")) {
            if (var5.next()) {
              var3.commit();
              return;
            }
          }

          String var45 = read(var2.resolve("Common/Script/Formula/NpcStatus.lua"));
          Matcher var6 = Pattern.compile("NpcStatus\\[\"MaxHp\"\\]\\[(\\d+)\\]\\.(Basis|EliteRate|NamedRate|ChampionRate|BossRate)\\s*=\\s*([0-9.eE+-]+)\\s*;")
            .matcher(var45);
          int var7 = 0;

          try (PreparedStatement var8 = var3.prepareStatement("INSERT OR IGNORE INTO npc_vital_level VALUES(?,?,?)")) {
            while (var6.find()) {
              var8.setInt(1, Integer.parseInt(var6.group(1)));
              var8.setString(2, var6.group(2));
              var8.setDouble(3, Double.parseDouble(var6.group(3)));
              var8.addBatch();
              var7++;
            }

            var8.executeBatch();
          }

          if (var7 == 0) {
            throw new IllegalStateException("Missing native NPC HP curve");
          }

          Matcher var46 = Pattern.compile("NpcStatus\\[\"MaxHp\"\\]\\[\"([^\"]+)\"\\]\\s*=\\s*([0-9.eE+-]+)\\s*;").matcher(var45);

          try (PreparedStatement var9 = var3.prepareStatement("INSERT OR IGNORE INTO npc_vital_class VALUES(?,?)")) {
            while (var46.find()) {
              var9.setString(1, var46.group(1));
              var9.setDouble(2, Double.parseDouble(var46.group(2)));
              var9.addBatch();
            }

            var9.executeBatch();
          }

          Matcher var47 = Pattern.compile("actor:SetMaxHp\\(\\s*stat\\s*\\*\\s*([0-9.eE+-]+)\\s*\\)")
            .matcher(read(var2.resolve("Common/Script/Formula/UpdateStatus.lua")));
          if (!var47.find()) {
            throw new IllegalStateException("Missing HasLittleHp multiplier");
          }

          try (PreparedStatement var10 = var3.prepareStatement("INSERT OR IGNORE INTO npc_vital_policy VALUES('little_hp_rate',?)")) {
            var10.setDouble(1, Double.parseDouble(var47.group(1)));
            var10.executeUpdate();
          }

          LinkedHashMap var48 = new LinkedHashMap();

          try (ResultSet var11 = var4.executeQuery("SELECT Id,src_file FROM Npc WHERE COALESCE(_parent_type,'')='' ORDER BY row_id")) {
            while (var11.next()) {
              var48.putIfAbsent(var11.getString(1), var11.getString(2));
            }
          }

          try (PreparedStatement var49 = var3.prepareStatement("INSERT OR IGNORE INTO npc_vital_default VALUES(?,?,?,?,?,?)")) {
            for (String var13 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(new LinkedHashSet(var48.values()))) {
              Path var14 = var2.resolve("Common/Database").resolve(var13).normalize();
              if (!var14.startsWith(var2.resolve("Common/Database"))) {
                throw new IllegalArgumentException("NPC source escapes database root");
              }

              NodeList var15 = QuestRulesDao.document(var14).getElementsByTagName("item");

              for (int var16 = 0; var16 < var15.getLength(); var16++) {
                Element var17 = (Element)var15.item(var16);
                if ("Apple::Sdb::Npc".equals(var17.getAttribute("type"))) {
                  QuestRulesDao.Value var18 = QuestRulesDao.read(var17);
                  String var19 = var18.value("Id");
                  if (var13.equals(var48.get(var19))) {
                    Map var20 = var18.child("DefaultStatus").pairs();
                    Map var21 = var18.child("AbsoulteStatusValue").pairs();
                    Map var22 = var18.child("IncreaseStatusRate").pairs();
                    var49.setString(1, var19);
                    nullable(var49, 2, (String)var20.get("Destructibleobject_hp"));
                    nullable(var49, 3, (String)var21.get("MaxHp"));
                    var49.setDouble(4, number((String)var22.get("MaxHp"), 1.0));
                    var49.setInt(5, "true".equalsIgnoreCase((String)var20.get("HasLittleHp")) ? 1 : 0);
                    var49.setString(6, var13);
                    var49.addBatch();
                  }
                }
              }
            }

            var49.executeBatch();
          }

          LinkedHashMap var50 = new LinkedHashMap();

          try (ResultSet var51 = var4.executeQuery("SELECT Id,src_file FROM RaceInfo ORDER BY row_id")) {
            while (var51.next()) {
              var50.putIfAbsent(var51.getString(1), var51.getString(2));
            }
          }

          try (PreparedStatement var52 = var3.prepareStatement("INSERT OR IGNORE INTO npc_vital_race VALUES(?,?)")) {
            for (String var54 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(new LinkedHashSet(var50.values()))) {
              NodeList var55 = QuestRulesDao.document(var2.resolve("Common/Database").resolve(var54)).getElementsByTagName("item");

              for (int var56 = 0; var56 < var55.getLength(); var56++) {
                QuestRulesDao.Value var57 = QuestRulesDao.read((Element)var55.item(var56));
                String var58 = var57.value("Id");
                if (var54.equals(var50.get(var58))) {
                  var52.setString(1, var58);
                  var52.setDouble(2, number(var57.child("StatusIncreaseRate").pairs().get("MaxHp"), 1.0));
                  var52.addBatch();
                }
              }
            }

            var52.executeBatch();
          }

          var4.execute("INSERT INTO npc_vital_import VALUES('npc-life-v1')");
          var3.commit();
        } catch (Exception var41) {
          var3.rollback();
          throw var41;
        }
      }
    } catch (Exception var44) {
      throw new IllegalStateException("Import NPC life definitions failed", var44);
    }
  }

  private static void nullable(PreparedStatement var0, int var1, String var2) throws Exception {
    if (var2 != null && !var2.isBlank()) {
      var0.setDouble(var1, number(var2, 0.0));
    } else {
      var0.setNull(var1, 7);
    }
  }

  private static double number(String var0, double var1) {
    return var0 != null && !var0.isBlank() ? Double.parseDouble(var0.trim().replaceAll("[fFdD]$", "")) : var1;
  }

  private static String read(Path var0) throws Exception {
    byte[] var1 = Files.readAllBytes(var0);
    return new String(var1, var1.length > 1 && var1[0] == -1 && var1[1] == -2 ? StandardCharsets.UTF_16LE : StandardCharsets.UTF_8);
  }
}
