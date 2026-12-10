package org.jfzr.data;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map.Entry;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.protocol.SdbSectorReader;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

public final class MonsterExperienceMigration {
  private MonsterExperienceMigration() {
  }

  private static String readNpcStatus(Path file) throws java.io.IOException {
    byte[] bytes = Files.readAllBytes(file);
    if (bytes.length >= 2 && bytes[0] == (byte) 0xff && bytes[1] == (byte) 0xfe) {
      return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16LE);
    }
    if (bytes.length >= 2 && bytes[0] == (byte) 0xfe && bytes[1] == (byte) 0xff) {
      return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16BE);
    }
    int bom = bytes.length >= 3 && bytes[0] == (byte) 0xef && bytes[1] == (byte) 0xbb && bytes[2] == (byte) 0xbf ? 3 : 0;
    return new String(bytes, bom, bytes.length - bom, StandardCharsets.ISO_8859_1);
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
          var4.execute(
            "CREATE TABLE IF NOT EXISTS monster_exp_curve(level INTEGER PRIMARY KEY,base_exp INTEGER NOT NULL CHECK(base_exp>=0),source TEXT NOT NULL)"
          );
          var4.execute(
            "CREATE TABLE IF NOT EXISTS monster_exp_multiplier(kind TEXT NOT NULL,name TEXT NOT NULL,multiplier REAL NOT NULL CHECK(multiplier>=0),source TEXT NOT NULL,PRIMARY KEY(kind,name))"
          );
          var4.execute(
            "CREATE TABLE IF NOT EXISTS monster_exp_level_diff(min_difference INTEGER NOT NULL,max_difference INTEGER NOT NULL,slope REAL NOT NULL,intercept REAL NOT NULL,source TEXT NOT NULL,PRIMARY KEY(min_difference,max_difference))"
          );
          var4.execute("CREATE TABLE IF NOT EXISTS monster_exp_setting(key TEXT PRIMARY KEY,value TEXT NOT NULL,source TEXT NOT NULL)");
          var4.execute("CREATE TABLE IF NOT EXISTS monster_exp_import(source TEXT PRIMARY KEY,imported_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
          var4.execute(
            "CREATE TABLE IF NOT EXISTS monster_exp_death(character_id INTEGER NOT NULL,run_id TEXT NOT NULL,stage_id TEXT NOT NULL,sector_id TEXT NOT NULL,npc_serial INTEGER NOT NULL,npc_id TEXT NOT NULL,npc_level INTEGER NOT NULL,amount INTEGER NOT NULL,reason TEXT NOT NULL,created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,PRIMARY KEY(character_id,run_id,stage_id,sector_id,npc_serial))"
          );

          boolean var5;
          try (ResultSet var6 = var4.executeQuery("SELECT 1 FROM monster_exp_import WHERE source='NpcStatus.lua + GeneralInfo_CN.xml v1'")) {
            var5 = var6.next();
          }

          if (!var5) {
            String var37 = readNpcStatus(var2.resolve("Common/Script/Formula/NpcStatus.lua"));
            Matcher var7 = Pattern.compile("(?m)^\\s*NpcStatus\\[\"Exp\"\\]\\[(\\d+)\\]\\s*=\\s*(\\d+)\\s*;").matcher(var37);
            int var8 = 0;

            try (PreparedStatement var9 = var3.prepareStatement("INSERT OR IGNORE INTO monster_exp_curve VALUES(?,?,'NpcStatus.lua/Exp[level]')")) {
              while (var7.find()) {
                var9.setInt(1, Integer.parseInt(var7.group(1)));
                var9.setLong(2, Long.parseLong(var7.group(2)));
                var9.addBatch();
                var8++;
              }

              var9.executeBatch();
            }

            if (var8 == 0) {
              throw new IllegalStateException("Missing NPC experience level table");
            }

            Matcher var38 = Pattern.compile("(?m)^\\s*NpcStatus\\[\"Exp\"\\]\\[\"([^\"]+)\"\\]\\s*=\\s*([0-9.]+)\\s*;").matcher(var37);

            try (PreparedStatement var10 = var3.prepareStatement("INSERT OR IGNORE INTO monster_exp_multiplier VALUES('CLASS',?,?,'NpcStatus.lua/Exp[class]')")) {
              while (var38.find()) {
                var10.setString(1, var38.group(1));
                var10.setDouble(2, Double.parseDouble(var38.group(2)));
                var10.addBatch();
              }

              var10.executeBatch();
            }

            Matcher var39 = Pattern.compile("(?m)^\\s*NpcStatus\\[\"Exp\"\\]\\.(Elite|Named|Champion|Boss)Rate\\s*=\\s*([0-9.]+)\\s*;").matcher(var37);

            try (PreparedStatement var11 = var3.prepareStatement(
                "INSERT OR IGNORE INTO monster_exp_multiplier VALUES('RANK',?,?,'NpcStatus.lua/Exp rank rate')"
              )) {
              while (var39.find()) {
                var11.setString(1, var39.group(1).toUpperCase(java.util.Locale.ROOT));
                var11.setDouble(2, Double.parseDouble(var39.group(2)));
                var11.addBatch();
              }

              var11.executeBatch();
            }

            var4.execute(
              "INSERT OR IGNORE INTO monster_exp_multiplier VALUES('RANK','NORMAL',1,'UpdateStatus.lua/GetNpcStatus normal-rank identity multiplier')"
            );
            NodeList var40 = QuestRulesDao.document(var2.resolve("Common/Database/GeneralInfo_CN.xml")).getElementsByTagName("GeneralInfo");
            if (var40.getLength() != 1) {
              throw new IllegalStateException("Missing China GeneralInfo");
            }

            QuestRulesDao.Value var12 = QuestRulesDao.read((Element)var40.item(0));

            try (PreparedStatement var13 = var3.prepareStatement(
                "INSERT OR IGNORE INTO monster_exp_level_diff VALUES(?,?,?,?,'GeneralInfo_CN.xml/StageLevelDiffExpRates')"
              )) {
              for (QuestRulesDao.Value var15 : var12.child("StageLevelDiffExpRates").children()) {
                double[] var16 = SdbSectorReader.parseVec(var15.value("LevelDiffRange"));
                if (var16 == null || var16.length != 2) {
                  throw new IllegalStateException("Invalid experience level-difference range");
                }

                var13.setInt(1, (int)var16[0]);
                var13.setInt(2, (int)var16[1]);
                var13.setDouble(3, Double.parseDouble(var15.value("Slope")));
                var13.setDouble(4, Double.parseDouble(var15.value("Intercept")));
                var13.addBatch();
              }

              var13.executeBatch();
            }

            double[] var41 = SdbSectorReader.parseVec(var12.value("StageLevelDiffExpRateLimit"));
            double[] var42 = SdbSectorReader.parseVec(var12.value("StageLevelDiffExpLimit"));
            if (var41 == null || var41.length != 2 || var42 == null || var42.length != 2) {
              throw new IllegalStateException("Missing experience bounds");
            }

            LinkedHashMap var43 = new LinkedHashMap();
            var43.put("rate_min", Double.toString(var41[0]));
            var43.put("rate_max", Double.toString(var41[1]));
            var43.put("grant_min", Long.toString((long)var42[0]));
            var43.put("grant_max", Long.toString((long)var42[1]));
            var43.put("dead_player_rate", var12.value("DeadPlayerGetExpRate"));

            try (PreparedStatement var44 = var3.prepareStatement("INSERT OR IGNORE INTO monster_exp_setting VALUES(?,?,'GeneralInfo_CN.xml')")) {
              for (Entry var18 : (java.lang.Iterable<Entry>)(java.lang.Iterable<?>)(var43.entrySet())) {
                var44.setString(1, (String)var18.getKey());
                var44.setString(2, (String)var18.getValue());
                var44.addBatch();
              }

              var44.executeBatch();
            }

            var4.execute("INSERT OR IGNORE INTO monster_exp_setting VALUES('npc_default_give_exp','true','00556A90 GiveExpWhenDie default=true')");
            var4.execute("INSERT OR IGNORE INTO monster_exp_setting VALUES('stage_default_give_exp','true','0080B560 EnableGiveExpWhenNpcDie default=true')");
            var4.execute("INSERT INTO monster_exp_import(source) VALUES('NpcStatus.lua + GeneralInfo_CN.xml v1')");
          }

          var3.commit();
        } catch (Exception var33) {
          var3.rollback();
          throw var33;
        }
      }
    } catch (Exception var36) {
      throw new IllegalStateException("Import monster experience rules failed", var36);
    }
  }
}
