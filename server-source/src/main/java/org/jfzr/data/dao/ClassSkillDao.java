package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.Map.Entry;
import org.jfzr.data.Database;

public final class ClassSkillDao {
  private final Database db;

  public ClassSkillDao(Database var1) {
    this.db = var1;
  }

  public ClassSkillDao.SkillState stateOf(long var1, String var3) {
    TreeMap var4 = new TreeMap();

    try (
      Connection var5 = this.db.open();
      PreparedStatement var6 = var5.prepareStatement(
        "SELECT cs.skill_id,cs.level FROM character_skill cs WHERE cs.character_id=? AND cs.level>0 AND cs.skill_id NOT LIKE 'RoleSkill_%' ORDER BY cs.skill_id"
      );
    ) {
      var6.setLong(1, var1);

      try (ResultSet var7 = var6.executeQuery()) {
        while (var7.next()) {
          var4.put(var7.getString(1), var7.getInt(2));
        }
      }
    } catch (Exception var16) {
      throw new IllegalStateException("Read character skill state failed", var16);
    }

    if (var4.isEmpty()) {
      for (String var19 : this.initialSkillIds(var3, 1)) {
        var4.put(var19, 1);
      }
    }

    List var18 = List.copyOf(var4.keySet());
    Map var20 = this.skillTypesOf(var18);
    return new ClassSkillDao.SkillState(
      var18,
      var18.stream().map(var4::get).toList(),
      var18.stream().map(var1x -> !"ACTIVE".equals(var20.get(var1x)) && !"SPECIAL".equals(var20.get(var1x)) ? 0 : 1).toList()
    );
  }

  public void ensureInitialSkills(long var1, String var3) {
    ArrayList var4 = new ArrayList<>(this.initialSkillIds(var3, 1));
    LinkedHashMap var5 = new LinkedHashMap();
    List var6 = this.defaultQuickSlotSkills(var3);

    for (int var7 = 0; var7 < var6.size(); var7++) {
      var5.put((String)var6.get(var7), var7 + 1);
      if (!var4.contains(var6.get(var7))) {
        var4.add((String)var6.get(var7));
      }
    }

    try {
      try (Connection var22 = this.db.open(); java.sql.Statement tx = var22.createStatement()) {
        tx.execute("BEGIN IMMEDIATE");

        try {
          try (PreparedStatement var8 = var22.prepareStatement("SELECT 1 FROM character_skill WHERE character_id=? LIMIT 1")) {
            var8.setLong(1, var1);

            try (ResultSet var9 = var8.executeQuery()) {
              if (var9.next()) {
                repairInitialSkillRows(var22, var1, var4);
                initializeMissingDefaultSlots(var22, var1, var5);
                SkillGrowthDao.synchronize(var22, var1);
                tx.execute("COMMIT");
                return;
              }
            }
          }

          try (PreparedStatement var23 = var22.prepareStatement(
              "INSERT OR IGNORE INTO character_skill(character_id,skill_id,level,source,slot_order,created_at,updated_at) VALUES(?,?,1,'Skill.initial',?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)"
            )) {
            for (String var10 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var4)) {
              var23.setLong(1, var1);
              var23.setString(2, var10);
              Integer var11 = (Integer)var5.get(var10);
              if (var11 == null) {
                var23.setNull(3, 4);
              } else {
                var23.setInt(3, var11);
              }

              var23.addBatch();
            }

            var23.executeBatch();
          }

          SkillGrowthDao.synchronize(var22, var1);
          initializeMissingDefaultSlots(var22, var1, var5);
          tx.execute("COMMIT");
        } catch (Exception var19) {
          try {
            tx.execute("ROLLBACK");
          } catch (Exception suppressed) {
            var19.addSuppressed(suppressed);
          }
          throw var19;
        }
      }
    } catch (Exception var21) {
      throw new IllegalStateException("Initialize character skills failed", var21);
    }
  }

  private static void repairInitialSkillRows(Connection var0, long var1, List<String> var3) throws Exception {
    try (PreparedStatement var4 = var0.prepareStatement(
        "SELECT 1 FROM character_quick_slot_state WHERE character_id=? UNION ALL SELECT 1 FROM character_skill WHERE character_id=? AND source NOT IN ('initial','Skill.initial','skill-auto-growth') LIMIT 1"
      )) {
      var4.setLong(1, var1);
      var4.setLong(2, var1);

      try (ResultSet var5 = var4.executeQuery()) {
        if (var5.next()) {
          return;
        }
      }
    }

    try (PreparedStatement var14 = var0.prepareStatement(
        "INSERT OR IGNORE INTO character_skill(character_id,skill_id,level,source,created_at,updated_at) VALUES(?,?,1,'Skill.initial',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)"
      )) {
      for (String var6 : var3) {
        var14.setLong(1, var1);
        var14.setString(2, var6);
        var14.addBatch();
      }

      var14.executeBatch();
    }
  }

  private List<String> defaultQuickSlotSkills(String var1) {
    ArrayList var2 = new ArrayList();

    try {
      ArrayList var15;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement("SELECT skill_id FROM promotion_default_quick_slot WHERE class_id=? ORDER BY slot");
      ) {
        var4.setString(1, var1);

        try (ResultSet var5 = var4.executeQuery()) {
          while (var5.next()) {
            var2.add(var5.getString(1));
          }
        }

        var15 = var2;
      }

      return var15;
    } catch (Exception var14) {
      throw new IllegalStateException("Read default quick slots failed", var14);
    }
  }

  private static void initializeMissingDefaultSlots(Connection var0, long var1, Map<String, Integer> var3) throws Exception {
    try (PreparedStatement var4 = var0.prepareStatement("SELECT 1 FROM character_quick_slot_state WHERE character_id=?")) {
      var4.setLong(1, var1);

      try (ResultSet var5 = var4.executeQuery()) {
        if (var5.next()) {
          return;
        }
      }
    }

    boolean var27;
    try (PreparedStatement var28 = var0.prepareStatement(
        "SELECT 1 FROM character_skill WHERE character_id=? AND slot_order IS NOT NULL UNION ALL SELECT 1 FROM character_item_quick_slot WHERE character_id=? LIMIT 1"
      )) {
      var28.setLong(1, var1);
      var28.setLong(2, var1);

      try (ResultSet var6 = var28.executeQuery()) {
        var27 = var6.next();
      }
    }

    if (!var27) {
      for (String var32 : var3.keySet()) {
        try (PreparedStatement var7 = var0.prepareStatement("SELECT 1 FROM character_skill WHERE character_id=? AND skill_id=? AND updated_at>created_at")) {
          var7.setLong(1, var1);
          var7.setString(2, var32);

          try (ResultSet var8 = var7.executeQuery()) {
            if (var8.next()) {
              var27 = true;
              break;
            }
          }
        }
      }
    }

    if (!var27) {
      for (Entry var33 : var3.entrySet()) {
        try (PreparedStatement var34 = var0.prepareStatement("UPDATE character_skill SET slot_order=? WHERE character_id=? AND skill_id=? AND level>0")) {
          var34.setInt(1, (Integer)var33.getValue());
          var34.setLong(2, var1);
          var34.setString(3, (String)var33.getKey());
          var34.executeUpdate();
        }
      }
    }

    try (PreparedStatement var31 = var0.prepareStatement("INSERT INTO character_quick_slot_state(character_id) VALUES(?)")) {
      var31.setLong(1, var1);
      var31.executeUpdate();
    }
  }

  public List<ClassSkillDao.Skill> listByClass(String var1) {
    if (var1 != null && !var1.isBlank()) {
      ArrayList var2 = new ArrayList();

      try {
        try (
          Connection var3 = this.db.open();
          PreparedStatement var4 = var3.prepareStatement(
            "SELECT class_code, skill_id, skill_hash, source, sort_idx FROM class_skill WHERE class_code = ? ORDER BY source, sort_idx"
          );
        ) {
          var4.setString(1, var1);

          try (ResultSet var5 = var4.executeQuery()) {
            while (var5.next()) {
              var2.add(new ClassSkillDao.Skill(var5.getString(1), var5.getString(2), parseHash(var5.getString(3)), var5.getString(4), var5.getInt(5)));
            }
          }
        }

        return var2;
      } catch (Exception var14) {
        throw new IllegalStateException("\u8bfb\u804c\u4e1a\u6280\u80fd\u5931\u8d25: " + var1, var14);
      }
    } else {
      return List.of();
    }
  }

  public List<ClassSkillDao.Skill> listDefaults(String var1) {
    ArrayList var2 = new ArrayList();

    for (ClassSkillDao.Skill var4 : this.listByClass(var1)) {
      if ("default".equalsIgnoreCase(var4.source())) {
        var2.add(var4);
      }
    }

    return var2;
  }

  public Map<String, List<String>> defaultSkillNamesByClass() {
    LinkedHashMap<String, List<String>> var1 = new LinkedHashMap<>();

    try {
      try (
        Connection var2 = this.db.open();
        PreparedStatement var3 = var2.prepareStatement("SELECT class_code, skill_id FROM class_skill WHERE source = 'default' ORDER BY class_code, sort_idx");
        ResultSet var4 = var3.executeQuery();
      ) {
        while (var4.next()) {
          var1.computeIfAbsent(var4.getString(1), var0 -> new ArrayList<>()).add(var4.getString(2));
        }
      }

      return var1;
    } catch (Exception var13) {
      throw new IllegalStateException("\u8bfb\u804c\u4e1a\u521d\u59cb\u6280\u80fd\u5931\u8d25", var13);
    }
  }

  public String findSpecial(String var1, String var2) {
    List var3 = this.listBlanksafe(var1);
    String var4 = null;
    String var5 = null;
    String var6 = var1 == null ? "" : var1.toLowerCase();

    for (ClassSkillDao.Skill var8 : (java.lang.Iterable<ClassSkillDao.Skill>)(java.lang.Iterable<?>)(var3)) {
      String var9 = var8.skillId();
      if (var9 != null) {
        boolean var10;
        if ("mastery".equals(var2)) {
          var10 = var9.contains("AtkMastery") || var9.contains("NormalAtkMastery");
        } else {
          if (!"dodge".equals(var2)) {
            continue;
          }

          var10 = var9.contains("DodgeAction");
        }

        if (var10) {
          if (!var9.toLowerCase().startsWith(var6) && !var9.toLowerCase().contains(var6)) {
            if (var5 == null) {
              var5 = var9;
            }
          } else if (var4 == null) {
            var4 = var9;
          }
        }
      }
    }

    return var4 != null ? var4 : var5;
  }

  private List<ClassSkillDao.Skill> listBlanksafe(String var1) {
    return var1 != null && !var1.isBlank() ? this.listByClass(var1) : List.of();
  }

  private static int parseHash(String var0) {
    if (var0 != null && !var0.isBlank()) {
      var0 = var0.trim();

      try {
        return !var0.startsWith("0x") && !var0.startsWith("0X") ? Integer.parseInt(var0) : Integer.parseInt(var0.substring(2), 16);
      } catch (NumberFormatException var2) {
        return 0;
      }
    } else {
      return 0;
    }
  }

  public List<String> initialSkillIds(String var1, int var2) {
    if (var1 != null && !var1.isBlank()) {
      ArrayList var3 = new ArrayList();

      try {
        try (
          Connection var4 = this.db.open();
          PreparedStatement var5 = var4.prepareStatement(
            "SELECT DISTINCT Id FROM Skill WHERE ( OwnerClassType = ? OR ('|' || UsableClassTypeList || '|' LIKE '%|' || ? || '|%') ) AND CAST(SkillDetailInfo_MinLevelToLearn AS INTEGER) <= ? ORDER BY CAST(SkillDetailInfo_MinLevelToLearn AS INTEGER), Id"
          );
        ) {
          var5.setString(1, var1);
          var5.setString(2, var1);
          var5.setInt(3, var2);

          try (ResultSet var6 = var5.executeQuery()) {
            while (var6.next()) {
              var3.add(var6.getString(1));
            }
          }
        }

        return var3;
      } catch (Exception var15) {
        throw new IllegalStateException("\u8bfb\u521d\u59cb\u6280\u80fd\u5931\u8d25: " + var1, var15);
      }
    } else {
      return List.of();
    }
  }

  public String findSpecialFromSkillTable(String var1, String var2) {
    if (var1 != null && !var1.isBlank()) {
      String var3 = "mastery".equals(var2) ? "%Mastery%" : ("dodge".equals(var2) ? "%Dodge%" : null);
      if (var3 == null) {
        return null;
      } else {
        try {
          String var7;
          try (
            Connection var4 = this.db.open();
            PreparedStatement var5 = var4.prepareStatement(
              "SELECT Id FROM Skill WHERE OwnerClassType = ? AND Id LIKE ? ORDER BY CAST(SkillDetailInfo_MinLevelToLearn AS INTEGER), LENGTH(Id) DESC LIMIT 1"
            );
          ) {
            var5.setString(1, var1);
            var5.setString(2, var3);

            try (ResultSet var6 = var5.executeQuery()) {
              var7 = var6.next() ? var6.getString(1) : null;
            }
          }

          return var7;
        } catch (Exception var15) {
          return null;
        }
      }
    } else {
      return null;
    }
  }

  public List<String> slotSkillIds(String var1, int var2) {
    if (var1 != null && !var1.isBlank()) {
      ArrayList var3 = new ArrayList();

      try {
        try (
          Connection var4 = this.db.open();
          PreparedStatement var5 = var4.prepareStatement(
            "SELECT DISTINCT Id FROM Skill WHERE OwnerClassType IS NOT NULL AND ( '|' || UsableClassTypeList || '|' LIKE '%|' || ? || '|%' ) AND CAST(SkillDetailInfo_MinLevelToLearn AS INTEGER) <= ? AND lower(IsCatalapisSkill) = 'true' ORDER BY OwnerClassType, Id"
          );
        ) {
          var5.setString(1, var1);
          var5.setInt(2, var2);

          try (ResultSet var6 = var5.executeQuery()) {
            while (var6.next()) {
              var3.add(var6.getString(1));
            }
          }
        }

        return var3;
      } catch (Exception var15) {
        throw new IllegalStateException("\u8bfb\u69fd\u4f4d\u6280\u80fd\u5931\u8d25: " + var1, var15);
      }
    } else {
      return List.of();
    }
  }

  public static boolean isSystemSkill(String var0) {
    if (var0 == null) {
      return true;
    } else {
      return var0.startsWith("RoleSkill_") ? true : var0.equals("BurstCharge") || var0.equals("NormalAtkMastery") || var0.equals("NonOvercomeMastery");
    }
  }

  public String ownerClassOf(String var1) {
    if (var1 != null && !var1.isBlank()) {
      try {
        String var5;
        try (
          Connection var2 = this.db.open();
          PreparedStatement var3 = var2.prepareStatement("SELECT OwnerClassType FROM Skill WHERE Id = ?");
        ) {
          var3.setString(1, var1);

          try (ResultSet var4 = var3.executeQuery()) {
            var5 = var4.next() ? var4.getString(1) : null;
          }
        }

        return var5;
      } catch (Exception var13) {
        return null;
      }
    } else {
      return null;
    }
  }

  public List<String> transferSkillIds(long var1, String var3) {
    ArrayList var4 = new ArrayList();
    if (var3 != null && !var3.isBlank()) {
      try {
        try (
          Connection var5 = this.db.open();
          PreparedStatement var6 = var5.prepareStatement(
            "SELECT cs.skill_id, s.OwnerClassType FROM character_skill cs LEFT JOIN Skill s ON s.Id = cs.skill_id WHERE cs.character_id = ? AND cs.skill_id NOT LIKE 'RoleSkill_%' ORDER BY cs.skill_id"
          );
        ) {
          var6.setLong(1, var1);

          try (ResultSet var7 = var6.executeQuery()) {
            while (var7.next()) {
              String var8 = var7.getString(2);
              if (var8 != null && !var8.equals(var3) && !"UNKNOWN".equals(var8)) {
                var4.add(var7.getString(1));
              }
            }
          }
        }

        return var4;
      } catch (Exception var16) {
        throw new IllegalStateException("\u8bfb\u8f6c\u804c\u6280\u80fd\u5931\u8d25: " + var1, var16);
      }
    } else {
      return var4;
    }
  }

  public Map<String, String> skillTypesOf(List<String> var1) {
    HashMap var2 = new HashMap();
    if (var1 != null && !var1.isEmpty()) {
      StringBuilder var3 = new StringBuilder("SELECT Id, SkillType FROM Skill WHERE Id IN (");

      for (int var4 = 0; var4 < var1.size(); var4++) {
        var3.append(var4 == 0 ? "?" : ",?");
      }

      var3.append(')');

      try {
        try (
          Connection var16 = this.db.open();
          PreparedStatement var5 = var16.prepareStatement(var3.toString());
        ) {
          for (int var6 = 0; var6 < var1.size(); var6++) {
            var5.setString(var6 + 1, (String)var1.get(var6));
          }

          try (ResultSet var17 = var5.executeQuery()) {
            while (var17.next()) {
              var2.put(var17.getString(1), var17.getString(2));
            }
          }
        }

        return var2;
      } catch (Exception var15) {
        throw new IllegalStateException("\u8bfb\u6280\u80fd\u7c7b\u578b\u5931\u8d25", var15);
      }
    } else {
      return var2;
    }
  }

  public List<String> slotOrderSkills(long var1) {
    ArrayList var3 = new ArrayList();

    try {
      try (
        Connection var4 = this.db.open();
        PreparedStatement var5 = var4.prepareStatement(
          "SELECT skill_id FROM character_skill WHERE character_id = ? AND slot_order IS NOT NULL ORDER BY slot_order, skill_id"
        );
      ) {
        var5.setLong(1, var1);

        try (ResultSet var6 = var5.executeQuery()) {
          while (var6.next()) {
            var3.add(var6.getString(1));
          }
        }
      }

      return var3;
    } catch (Exception var15) {
      throw new IllegalStateException("\u8bfb\u6280\u80fd\u680f\u4f4d\u987a\u5e8f\u5931\u8d25: " + var1, var15);
    }
  }

  public void setSlotOrder(long var1, String var3, int var4) {
    if (var3 != null && !var3.isBlank()) {
      if (var4 <= 32) {
        Integer var5 = var4 >= 1 ? var4 : null;

        try {
          try (Connection var6 = this.db.open(); java.sql.Statement tx = var6.createStatement()) {
            tx.execute("BEGIN IMMEDIATE");
            try {
              Integer var7 = null;

              try (PreparedStatement var8 = var6.prepareStatement("SELECT slot_order FROM character_skill WHERE character_id = ? AND skill_id = ?")) {
                var8.setLong(1, var1);
                var8.setString(2, var3);

                try (ResultSet var9 = var8.executeQuery()) {
                  if (var9.next()) {
                    var7 = (Integer)var9.getObject(1);
                  }
                }
              }

              String var26 = null;
              if (var5 != null) {
                try (PreparedStatement var27 = var6.prepareStatement(
                    "SELECT skill_id FROM character_skill WHERE character_id = ? AND slot_order = ? AND skill_id <> ?"
                  )) {
                  var27.setLong(1, var1);
                  var27.setInt(2, var5);
                  var27.setString(3, var3);

                  try (ResultSet var10 = var27.executeQuery()) {
                    if (var10.next()) {
                      var26 = var10.getString(1);
                    }
                  }
                }
              }

              try (PreparedStatement var28 = var6.prepareStatement("UPDATE character_skill SET slot_order = NULL WHERE character_id = ? AND skill_id = ?")) {
                var28.setLong(1, var1);
                var28.setString(2, var3);
                var28.executeUpdate();
              }

              if (var26 != null) {
                this.applySlot(var6, var1, var26, var7);
              }

              this.applySlot(var6, var1, var3, var5);
              tx.execute("COMMIT");
            } catch (Exception inner) {
              try {
                tx.execute("ROLLBACK");
              } catch (Exception suppressed) {
                inner.addSuppressed(suppressed);
              }
              throw inner;
            }
          }
        } catch (Exception var25) {
          throw new IllegalStateException("\u5199\u6280\u80fd\u680f\u4f4d\u5931\u8d25: " + var1 + "/" + var3 + "/" + var4, var25);
        }
      }
    }
  }

  private void applySlot(Connection var1, long var2, String var4, Integer var5) throws SQLException {
    if (var5 == null) {
      try (PreparedStatement var6 = var1.prepareStatement(
          "UPDATE character_skill SET slot_order = NULL, updated_at = CURRENT_TIMESTAMP WHERE character_id = ? AND skill_id = ?"
        )) {
        var6.setLong(1, var2);
        var6.setString(2, var4);
        var6.executeUpdate();
      }
    } else {
      try (PreparedStatement var13 = var1.prepareStatement(
          "UPDATE character_skill SET slot_order = ?, updated_at = CURRENT_TIMESTAMP WHERE character_id = ? AND skill_id = ?"
        )) {
        var13.setInt(1, var5);
        var13.setLong(2, var2);
        var13.setString(3, var4);
        var13.executeUpdate();
      }
    }
  }

  public void clearSlotOrder(long var1, String var3) {
    try {
      try (Connection var4 = this.db.open(); java.sql.Statement tx = var4.createStatement()) {
        tx.execute("BEGIN IMMEDIATE");

        try {
          try (PreparedStatement var5 = var4.prepareStatement(
              "UPDATE character_skill SET slot_order = NULL, updated_at = CURRENT_TIMESTAMP WHERE character_id = ? AND skill_id = ?"
            )) {
            var5.setLong(1, var1);
            var5.setString(2, var3);
            var5.executeUpdate();
          }

          tx.execute("COMMIT");
        } catch (Exception inner) {
          try {
            tx.execute("ROLLBACK");
          } catch (Exception suppressed) {
            inner.addSuppressed(suppressed);
          }
          throw inner;
        }
      }
    } catch (Exception var12) {
      throw new IllegalStateException("\u6e05\u6280\u80fd\u680f\u4f4d\u5931\u8d25: " + var1 + "/" + var3, var12);
    }
  }

  public Map<Integer, String> slotOrderMap(long var1) {
    TreeMap var3 = new TreeMap();

    try {
      try (
        Connection var4 = this.db.open();
        PreparedStatement var5 = var4.prepareStatement(
          "SELECT slot_order, skill_id FROM character_skill WHERE character_id = ? AND slot_order IS NOT NULL ORDER BY slot_order"
        );
      ) {
        var5.setLong(1, var1);

        try (ResultSet var6 = var5.executeQuery()) {
          while (var6.next()) {
            var3.put(var6.getInt(1), var6.getString(2));
          }
        }
      }

      return var3;
    } catch (Exception var15) {
      throw new IllegalStateException("\u8bfb\u6280\u80fd\u69fd\u4f4d\u6620\u5c04\u5931\u8d25: " + var1, var15);
    }
  }

  public String clearSlotAt(long var1, int var3) {
    if (var3 < 1) {
      return null;
    } else {
      try {
        String var20;
        try (Connection var4 = this.db.open(); java.sql.Statement tx = var4.createStatement()) {
          tx.execute("BEGIN IMMEDIATE");
          try {
            String var5 = null;

            try (PreparedStatement var6 = var4.prepareStatement("SELECT skill_id FROM character_skill WHERE character_id = ? AND slot_order = ?")) {
              var6.setLong(1, var1);
              var6.setInt(2, var3);

              try (ResultSet var7 = var6.executeQuery()) {
                if (var7.next()) {
                  var5 = var7.getString(1);
                }
              }
            }

            if (var5 != null) {
              try (PreparedStatement var19 = var4.prepareStatement(
                  "UPDATE character_skill SET slot_order = NULL, updated_at = CURRENT_TIMESTAMP WHERE character_id = ? AND skill_id = ?"
                )) {
                var19.setLong(1, var1);
                var19.setString(2, var5);
                var19.executeUpdate();
              }
            }

            tx.execute("COMMIT");
            var20 = var5;
          } catch (Exception inner) {
            try {
              tx.execute("ROLLBACK");
            } catch (Exception suppressed) {
              inner.addSuppressed(suppressed);
            }
            throw inner;
          }
        }

        return var20;
      } catch (Exception var18) {
        throw new IllegalStateException("\u6e05\u7a7a\u69fd\u4f4d\u5931\u8d25: " + var1 + "/" + var3, var18);
      }
    }
  }

  public static record Skill(String classCode, String skillId, int skillHash, String source, int sortIdx) {
  }

  public static record SkillState(List<String> ids, List<Integer> levels, List<Integer> activeFlags) {
  }
}
