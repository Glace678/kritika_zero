package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.Map.Entry;
import org.jfzr.data.Database;

public final class QuestAuxiliaryDao {
  private final Database db;

  public QuestAuxiliaryDao(Database var1) {
    this.db = var1;
  }

  public static void grant(Connection var0, long var1, String var3, QuestRulesDao.Value var4) throws Exception {
    String var5 = var4.value("Title");
    if (!var5.isBlank()) {
      definition(var0, var5);

      try (PreparedStatement var6 = var0.prepareStatement("INSERT OR IGNORE INTO character_quest_title(character_id,title_id,source_quest) VALUES(?,?,?)")) {
        var6.setLong(1, var1);
        var6.setString(2, var5);
        var6.setString(3, var3);
        var6.executeUpdate();
      }
    }

    long var24 = var4.number("TierAttackPower", 0L);
    if (var24 >= 0L && var24 <= 2147483647L) {
      if (var24 > 0L) {
        try (PreparedStatement var8 = var0.prepareStatement(
            "INSERT INTO character_quest_permanent_stat VALUES(?,'TierAttackPower',?) ON CONFLICT(character_id,status_key) DO UPDATE SET value=value+excluded.value"
          )) {
          var8.setLong(1, var1);
          var8.setLong(2, var24);
          var8.executeUpdate();
        }
      }

      for (String var9 : var4.child("UnlockBasicEquipSlots").strings()) {
        try (PreparedStatement var10 = var0.prepareStatement("SELECT 1 FROM quest_equip_part_enum WHERE name=?")) {
          var10.setString(1, var9);

          try (ResultSet var11 = var10.executeQuery()) {
            if (!var11.next()) {
              throw new UnsupportedOperationException("Unverified quest equipment part: " + var9);
            }
          }
        }

        try (PreparedStatement var26 = var0.prepareStatement("INSERT OR IGNORE INTO character_quest_equip_unlock VALUES(?,?,?)")) {
          var26.setLong(1, var1);
          var26.setString(2, var9);
          var26.setString(3, var3);
          var26.executeUpdate();
        }
      }
    } else {
      throw new IllegalArgumentException("Invalid quest TierAttackPower");
    }
  }

  private static QuestRulesDao.Value definition(Connection var0, String var1) throws Exception {
    QuestRulesDao.Value var5;
    try (PreparedStatement var2 = var0.prepareStatement("SELECT definition_xml FROM quest_title_definition WHERE title_id=?")) {
      var2.setString(1, var1);

      try (ResultSet var3 = var2.executeQuery()) {
        if (!var3.next()) {
          throw new IllegalArgumentException("Missing title definition: " + var1);
        }

        QuestRulesDao.Value var4 = QuestRulesDao.parse(var3.getString(1));
        if (!var4.child("EventOptionList").empty() || !var4.child("PeriodOption").empty()) {
          throw new UnsupportedOperationException("Unverified optional title reward: " + var1);
        }

        var5 = var4;
      }
    }

    return var5;
  }

  public List<QuestAuxiliaryDao.Title> titles(long var1, String var3) {
    try {
      List var31;
      try (
        Connection var4 = this.db.open();
        PreparedStatement var5 = var4.prepareStatement(
          "SELECT oid,title_id FROM character_quest_title WHERE character_id=? AND (?='' OR source_quest=?) ORDER BY oid"
        );
      ) {
        var5.setLong(1, var1);
        var5.setString(2, var3);
        var5.setString(3, var3);
        ArrayList var6 = new ArrayList();

        try (ResultSet var7 = var5.executeQuery()) {
          while (var7.next()) {
            String var8 = var7.getString(2);
            String var9 = "";
            String var10 = "";
            TreeMap var11 = new TreeMap();

            for (Entry var13 : definition(var4, var8).child("Status").pairs().entrySet()) {
              var11.put((String)var13.getKey(), Float.parseFloat((String)var13.getValue()));
            }

            try (PreparedStatement var32 = var4.prepareStatement(
                "SELECT Id FROM TitleSubGroupInfo WHERE instr('|'||TitleList||'|','|'||?||'|')>0 ORDER BY CASE WHEN src_file='Title/TitleSubGroupInfo_CN.xml' THEN 0 ELSE 1 END,row_id LIMIT 1"
              )) {
              var32.setString(1, var8);

              try (ResultSet var34 = var32.executeQuery()) {
                if (var34.next()) {
                  var9 = var34.getString(1);
                }
              }
            }

            try (PreparedStatement var33 = var4.prepareStatement(
                "SELECT Id FROM TitleGroupInfo WHERE instr('|'||TitleSubGroupList||'|','|'||?||'|')>0 ORDER BY CASE WHEN src_file='Title/TitleGroupInfo_CN.xml' THEN 0 ELSE 1 END,row_id LIMIT 1"
              )) {
              var33.setString(1, var9);

              try (ResultSet var35 = var33.executeQuery()) {
                if (var35.next()) {
                  var10 = var35.getString(1);
                }
              }
            }

            if (var10.isBlank() || var9.isBlank()) {
              throw new IllegalStateException("Missing title group membership: " + var8);
            }

            var6.add(new QuestAuxiliaryDao.Title(var7.getLong(1), var8, var10, var9, Map.copyOf(var11)));
          }
        }

        var31 = List.copyOf(var6);
      }

      return var31;
    } catch (Exception var30) {
      throw new IllegalStateException("Read character quest titles failed", var30);
    }
  }

  public Map<String, Long> statuses(long var1) {
    try {
      Map var16;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement("SELECT status_key,value FROM character_quest_permanent_stat WHERE character_id=?");
      ) {
        var4.setLong(1, var1);
        TreeMap var5 = new TreeMap();

        try (ResultSet var6 = var4.executeQuery()) {
          while (var6.next()) {
            var5.put(var6.getString(1), var6.getLong(2));
          }
        }

        var16 = Map.copyOf(var5);
      }

      return var16;
    } catch (Exception var15) {
      throw new IllegalStateException("Read permanent quest stats failed", var15);
    }
  }

  public Map<String, Integer> unlocked(long var1) {
    try {
      LinkedHashMap var16;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement(
          "SELECT e.equip_part,m.wire_value FROM character_quest_equip_unlock e JOIN quest_equip_part_enum m ON m.name=e.equip_part WHERE e.character_id=? ORDER BY m.wire_value"
        );
      ) {
        var4.setLong(1, var1);
        LinkedHashMap var5 = new LinkedHashMap();

        try (ResultSet var6 = var4.executeQuery()) {
          while (var6.next()) {
            var5.put(var6.getString(1), var6.getInt(2));
          }
        }

        var16 = var5;
      }

      return var16;
    } catch (Exception var15) {
      throw new IllegalStateException("Read quest equipment unlocks failed", var15);
    }
  }

  public static record Title(long oid, String id, String group, String subgroup, Map<String, Float> status) {
  }
}
