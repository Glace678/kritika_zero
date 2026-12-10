package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.Database;

public final class GuildDao {
  private final Database db;

  public GuildDao(Database var1) {
    this.db = var1;
  }

  private <T> T transaction(GuildDao.Work<T> var1) {
    try {
      Object var4;
      try (Connection var2 = this.db.open()) {
        try (org.jfzr.feature.WriteTxn tx = new org.jfzr.feature.WriteTxn(var2)) {

        try {
          Object var3 = var1.run(var2);
          tx.commit();
          var4 = var3;
        } catch (Exception var6) {
          tx.rollback();
          throw var6;
        }
        }
      }

      return (T)var4;
    } catch (Exception var8) {
      throw new IllegalStateException("Guild transaction failed", var8);
    }
  }

  public String rule(String var1) {
    try {
      String var3;
      try (Connection var2 = this.db.open()) {
        var3 = rule(var2, var1);
      }

      return var3;
    } catch (Exception var7) {
      throw new IllegalStateException(var7);
    }
  }

  private static String rule(Connection var0, String var1) throws Exception {
    try (PreparedStatement var2 = var0.prepareStatement("SELECT value FROM guild_rule WHERE key=?")) {
      var2.setString(1, var1);

      try (ResultSet var3 = var2.executeQuery()) {
        if (var3.next()) {
          return var3.getString(1);
        }
      }
    }

    throw new IllegalStateException("Missing guild rule " + var1);
  }

  private static int number(Connection var0, String var1) throws Exception {
    return Integer.parseInt(rule(var0, var1));
  }

  public GuildDao.Guild current(long var1) {
    try {
      GuildDao.Guild var4;
      try (Connection var3 = this.db.open()) {
        var4 = current(var3, var1);
      }

      return var4;
    } catch (Exception var8) {
      throw new IllegalStateException(var8);
    }
  }

  private static GuildDao.Guild current(Connection var0, long var1) throws Exception {
    GuildDao.Guild var5;
    try (PreparedStatement var3 = var0.prepareStatement("SELECT g.* FROM game_guild g JOIN guild_member m ON m.guild_id=g.id WHERE m.character_id=?")) {
      var3.setLong(1, var1);

      try (ResultSet var4 = var3.executeQuery()) {
        var5 = var4.next() ? read(var4) : null;
      }
    }

    return var5;
  }

  public GuildDao.Guild find(long var1, String var3) {
    try {
      GuildDao.Guild var5;
      try (Connection var4 = this.db.open()) {
        var5 = find(var4, var1, var3);
      }

      return var5;
    } catch (Exception var9) {
      throw new IllegalStateException(var9);
    }
  }

  private static GuildDao.Guild find(Connection var0, long var1, String var3) throws Exception {
    GuildDao.Guild var6;
    try (PreparedStatement var4 = var0.prepareStatement("SELECT * FROM game_guild WHERE " + (var1 > 0L ? "id=?" : "guild_id=?"))) {
      if (var1 > 0L) {
        var4.setLong(1, var1);
      } else {
        var4.setString(1, var3);
      }

      try (ResultSet var5 = var4.executeQuery()) {
        var6 = var5.next() ? read(var5) : null;
      }
    }

    return var6;
  }

  private static GuildDao.Guild read(ResultSet var0) throws Exception {
    return new GuildDao.Guild(
      var0.getLong("id"),
      var0.getString("guild_id"),
      var0.getString("promotion"),
      var0.getLong("master_character_id"),
      var0.getInt("level"),
      var0.getInt("capacity"),
      var0.getInt("novice") != 0,
      var0.getInt("hidden") != 0,
      var0.getString("notice_title"),
      var0.getString("notice_content"),
      var0.getString("notice_writer"),
      var0.getLong("notice_time")
    );
  }

  private static long now() {
    return Instant.now().getEpochSecond();
  }

  private static void remove(Connection var0, long var1) throws Exception {
    try (PreparedStatement var3 = var0.prepareStatement("DELETE FROM guild_member WHERE character_id=?")) {
      var3.setLong(1, var1);
      var3.executeUpdate();
    }
  }

  private static void clearPending(Connection var0, long var1) throws Exception {
    for (String var4 : List.of("guild_application", "guild_invitation")) {
      try (PreparedStatement var5 = var0.prepareStatement("DELETE FROM " + var4 + " WHERE character_id=?")) {
        var5.setLong(1, var1);
        var5.executeUpdate();
      }
    }
  }

  private static void insertMember(Connection var0, long var1, GuildDao.Guild var3, String var4) throws Exception {
    try (PreparedStatement var5 = var0.prepareStatement("INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES(?,?,?,?)")) {
      var5.setLong(1, var1);
      var5.setLong(2, var3.oid);
      var5.setString(3, var4);
      var5.setLong(4, now());
      var5.executeUpdate();
    }

    clearPending(var0, var1);
  }

  public GuildDao.Transition reconcile(long var1) {
    return this.transaction(
      var2 -> {
        GuildDao.Guild var3 = current(var2, var1);

        int var4;
        try (PreparedStatement var5 = var2.prepareStatement("SELECT level FROM game_character WHERE id=?")) {
          var5.setLong(1, var1);

          try (ResultSet var6 = var5.executeQuery()) {
            if (!var6.next()) {
              return new GuildDao.Transition(var3, var3, false);
            }

            var4 = var6.getInt(1);
          }
        }

        int var24 = number(var2, "novice_leave_level");
        int var25 = number(var2, "novice_join_level");
        if (var4 >= var24) {
          if (var3 != null && var3.novice) {
            remove(var2, var1);
          }

          try (PreparedStatement var26 = var2.prepareStatement(
              "INSERT INTO character_novice_guild VALUES(?,'LEAVED',?) ON CONFLICT(character_id) DO UPDATE SET state='LEAVED',updated_at=excluded.updated_at WHERE state<>'LEAVED'"
            )) {
            var26.setLong(1, var1);
            var26.setLong(2, now());
            var26.executeUpdate();
          }
        } else if (var4 >= var25 && var3 == null) {
          boolean var27 = false;

          try (PreparedStatement var8 = var2.prepareStatement("SELECT state FROM character_novice_guild WHERE character_id=?")) {
            var8.setLong(1, var1);

            try (ResultSet var9 = var8.executeQuery()) {
              var27 = var9.next() && var9.getString(1).equals("LEAVED");
            }
          }

          if (!var27) {
            GuildDao.Guild var30 = find(var2, 0L, rule(var2, "novice_id"));
            if (var30 == null) {
              org.slf4j.LoggerFactory.getLogger(GuildDao.class).warn("Configured novice guild missing; enrollment deferred");
              return new GuildDao.Transition(var3, var3, false);
            }
            insertMember(var2, var1, var30, "NORMAL");

            try (PreparedStatement var31 = var2.prepareStatement("INSERT OR IGNORE INTO character_novice_guild VALUES(?,'JOINED',?)")) {
              var31.setLong(1, var1);
              var31.setLong(2, now());
              var31.executeUpdate();
            }
          }
        }

        GuildDao.Guild var29 = current(var2, var1);
        return new GuildDao.Transition(var3, var29, !Objects.equals(var3, var29));
      }
    );
  }

  public List<GuildDao.Guild> search(String var1, int var2, int var3, int var4, int var5) {
    try {
      ArrayList var19;
      try (Connection var6 = this.db.open()) {
        try (PreparedStatement var7 = var6.prepareStatement(
            "SELECT g.* FROM game_guild g LEFT JOIN game_character ch ON ch.id=g.master_character_id WHERE g.hidden=0 AND g.novice=0 AND g.level>=? AND (?<=0 OR g.level<=?) AND "
              + (var2 == 1 ? "g.promotion" : (var2 == 2 ? "COALESCE(ch.name,'')" : "g.guild_id"))
              + " LIKE ? ORDER BY "
              + switch (var5) {
                case 1 -> "g.guild_id DESC";
                case 2 -> "COALESCE(ch.name,'') ASC";
                case 3 -> "COALESCE(ch.name,'') DESC";
                case 4 -> "g.level ASC";
                case 5 -> "g.level DESC";
                case 6 -> "(SELECT count(*) FROM guild_member WHERE guild_id=g.id) ASC";
                case 7 -> "(SELECT count(*) FROM guild_member WHERE guild_id=g.id) DESC";
                default -> "g.guild_id ASC";
              }
          )) {
          var7.setInt(1, Math.max(0, var3));
          var7.setInt(2, var4);
          var7.setInt(3, var4);
          var7.setString(4, "%" + Objects.toString(var1, "") + "%");
          ArrayList var8 = new ArrayList();

          try (ResultSet var9 = var7.executeQuery()) {
            while (var9.next()) {
              var8.add(read(var9));
            }
          }

          var19 = var8;
        }
      }

      return var19;
    } catch (Exception var18) {
      throw new IllegalStateException(var18);
    }
  }

  public List<GuildDao.Member> members(long var1) {
    try {
      ArrayList var16;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement(
          "SELECT m.*,ch.name,ch.level,ci.Id AS class_code,COALESCE(ri.player_serial,ch.id) AS oid_player FROM guild_member m JOIN game_character ch ON ch.id=m.character_id LEFT JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id LEFT JOIN character_protocol_identity ri ON ri.character_id=ch.id WHERE m.guild_id=? GROUP BY ch.id ORDER BY CASE m.grade WHEN 'MASTER' THEN 0 WHEN 'MANAGER' THEN 1 ELSE 2 END,ch.id"
        );
      ) {
        var4.setLong(1, var1);
        ArrayList var5 = new ArrayList();

        try (ResultSet var6 = var4.executeQuery()) {
          while (var6.next()) {
            var5.add(
              new GuildDao.Member(
                var6.getLong("character_id"),
                var6.getLong("guild_id"),
                var6.getString("name"),
                var6.getInt("level"),
                var6.getString("class_code"),
                var6.getString("grade"),
                var6.getString("title"),
                var6.getString("memo"),
                var6.getLong("joined_at"),
                var6.getLong("contribution"),
                var6.getLong("coin"),
                var6.getLong("oid_player")
              )
            );
          }
        }

        var16 = var5;
      }

      return var16;
    } catch (Exception var15) {
      throw new IllegalStateException("Guild members read failed", var15);
    }
  }

  public List<GuildDao.Applicant> applicants(long var1) {
    try {
      ArrayList var16;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement(
          "SELECT a.character_id,ch.name,ch.level,ci.Id AS class_code,a.memo,COALESCE(ri.player_serial,ch.id) AS oid_player FROM guild_application a JOIN game_character ch ON ch.id=a.character_id LEFT JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id LEFT JOIN character_protocol_identity ri ON ri.character_id=ch.id WHERE a.guild_id=? GROUP BY ch.id ORDER BY a.created_at,ch.id"
        );
      ) {
        var4.setLong(1, var1);
        ArrayList var5 = new ArrayList();

        try (ResultSet var6 = var4.executeQuery()) {
          while (var6.next()) {
            var5.add(new GuildDao.Applicant(var6.getLong(1), var6.getString(2), var6.getString(4), var6.getInt(3), var6.getString(5), var6.getLong(6)));
          }
        }

        var16 = var5;
      }

      return var16;
    } catch (Exception var15) {
      throw new IllegalStateException(var15);
    }
  }

  public GuildDao.Change create(long var1, String var3, String var4) {
    return this.transaction(var4x -> {
      GuildDao.Guild var5 = current(var4x, var1);
      if (var5 != null) {
        return new GuildDao.Change(8, var5, var1, false);
      } else if (var3 == null || var3.isBlank() || !var3.equals(var3.strip()) || var3.codePoints().anyMatch(var0x -> !Character.isLetterOrDigit(var0x))) {
        return new GuildDao.Change(3, null, var1, false);
      } else if (var3.length() > number(var4x, "MaxGuildIdLength")) {
        return new GuildDao.Change(10, null, var1, false);
      } else if (var4.length() > number(var4x, "MaxPromotion")) {
        return new GuildDao.Change(11, null, var1, false);
      } else if (find(var4x, 0L, var3) != null) {
        return new GuildDao.Change(4, null, var1, false);
      } else {
        int var6;
        long var7;
        try (PreparedStatement var9 = var4x.prepareStatement("SELECT level,gold FROM game_character WHERE id=?")) {
          var9.setLong(1, var1);

          try (ResultSet var10 = var9.executeQuery()) {
            if (!var10.next()) {
              return new GuildDao.Change(1, null, var1, false);
            }

            var6 = var10.getInt(1);
            var7 = var10.getLong(2);
          }
        }

        if (var6 < number(var4x, "GuildCreatableLevel")) {
          return new GuildDao.Change(6, null, var1, false);
        } else {
          long var22 = (long)number(var4x, "CostToCreateGuild");
          if (var7 < var22) {
            return new GuildDao.Change(5, null, var1, false);
          } else {
            try (PreparedStatement var23 = var4x.prepareStatement("UPDATE game_character SET gold=gold-? WHERE id=? AND gold>=?")) {
              var23.setLong(1, var22);
              var23.setLong(2, var1);
              var23.setLong(3, var22);
              if (var23.executeUpdate() != 1) {
                throw new IllegalStateException("Guild create gold changed");
              }
            }

            try (PreparedStatement var24 = var4x.prepareStatement("INSERT INTO game_guild(guild_id,promotion,master_character_id,capacity) VALUES(?,?,?,?)")) {
              var24.setString(1, var3);
              var24.setString(2, var4);
              var24.setLong(3, var1);
              var24.setInt(4, number(var4x, "DefaultMaxGuildMember"));
              var24.executeUpdate();
            }

            GuildDao.Guild var25 = find(var4x, 0L, var3);
            insertMember(var4x, var1, var25, "MASTER");
            return new GuildDao.Change(0, var25, var1, true);
          }
        }
      }
    });
  }

  public int available(long var1, String var3) {
    GuildDao.Guild var4 = this.find(0L, var3);
    GuildDao.Guild var5 = this.current(var1);
    return var4 == null || var4.novice ? 1 : (var5 != null ? 3 : (this.members(var4.oid).size() >= var4.capacity ? 6 : 0));
  }

  public GuildDao.Change apply(long var1, long var3, String var5, String var6) {
    return this.transaction(
      var6x -> {
        GuildDao.Guild var7 = find(var6x, var3, var5);
        if (var7 == null || var7.novice || var7.hidden) {
          return new GuildDao.Change(1, var7, var1, false);
        } else if (!var5.isBlank() && !var7.id.equals(var5)) {
          return new GuildDao.Change(1, var7, var1, false);
        } else if (current(var6x, var1) != null) {
          return new GuildDao.Change(3, var7, var1, false);
        } else if (count(var6x, "guild_member", var7.oid) >= var7.capacity) {
          return new GuildDao.Change(6, var7, var1, false);
        } else if (count(var6x, "guild_application", var7.oid) >= number(var6x, "MaxApplicantCount")) {
          return new GuildDao.Change(4, var7, var1, false);
        } else {
          try (PreparedStatement var8 = var6x.prepareStatement(
              "INSERT INTO guild_application VALUES(?,?,?,?) ON CONFLICT(guild_id,character_id) DO UPDATE SET memo=excluded.memo"
            )) {
            var8.setLong(1, var7.oid);
            var8.setLong(2, var1);
            var8.setString(3, var6);
            var8.setLong(4, now());
            var8.executeUpdate();
          }

          return new GuildDao.Change(0, var7, var1, true);
        }
      }
    );
  }

  private static int count(Connection var0, String var1, long var2) throws Exception {
    int var6;
    try (PreparedStatement var4 = var0.prepareStatement("SELECT count(*) FROM " + var1 + " WHERE guild_id=?")) {
      var4.setLong(1, var2);

      try (ResultSet var5 = var4.executeQuery()) {
        var5.next();
        var6 = var5.getInt(1);
      }
    }

    return var6;
  }

  private static String grade(Connection var0, long var1, long var3) throws Exception {
    String var7;
    try (PreparedStatement var5 = var0.prepareStatement("SELECT grade FROM guild_member WHERE character_id=? AND guild_id=?")) {
      var5.setLong(1, var1);
      var5.setLong(2, var3);

      try (ResultSet var6 = var5.executeQuery()) {
        var7 = var6.next() ? var6.getString(1) : "";
      }
    }

    return var7;
  }

  public GuildDao.Change approve(long var1, String var3, long var4, boolean var6) {
    return this.transaction(
      var6x -> {
        GuildDao.Guild var7 = find(var6x, 0L, var3);
        if (var7 != null && !var7.novice) {
          if (!List.of("MASTER", "MANAGER").contains(grade(var6x, var1, var7.oid))) {
            return new GuildDao.Change(5, var7, 0L, false);
          } else {
            long var8 = 0L;

            try (PreparedStatement var10 = var6x.prepareStatement(
                "SELECT a.character_id FROM guild_application a LEFT JOIN character_protocol_identity ri ON ri.character_id=a.character_id WHERE a.guild_id=? AND COALESCE(ri.player_serial,a.character_id)=?"
              )) {
              var10.setLong(1, var7.oid);
              var10.setLong(2, var4);

              try (ResultSet var11 = var10.executeQuery()) {
                if (var11.next()) {
                  var8 = var11.getLong(1);
                }
              }
            }

            if (var8 == 0L) {
              return new GuildDao.Change(2, var7, 0L, false);
            } else if (var6 && current(var6x, var8) != null) {
              return new GuildDao.Change(3, var7, var8, false);
            } else if (var6 && count(var6x, "guild_member", var7.oid) >= var7.capacity) {
              return new GuildDao.Change(6, var7, var8, false);
            } else {
              if (var6) {
                insertMember(var6x, var8, var7, "NORMAL");
              } else {
                try (PreparedStatement var20 = var6x.prepareStatement("DELETE FROM guild_application WHERE guild_id=? AND character_id=?")) {
                  var20.setLong(1, var7.oid);
                  var20.setLong(2, var8);
                  var20.executeUpdate();
                }
              }

              return new GuildDao.Change(0, var7, var8, true);
            }
          }
        } else {
          return new GuildDao.Change(1, var7, 0L, false);
        }
      }
    );
  }

  public GuildDao.Change leave(long var1, String var3) {
    return this.transaction(var3x -> {
      GuildDao.Guild var4 = current(var3x, var1);
      if (var4 == null || !var4.id.equals(var3)) {
        return new GuildDao.Change(2, var4, var1, false);
      } else if (var4.novice) {
        if(!db.solo().enabled())return new GuildDao.Change(4,var4,var1,false);
        // Explicit solo withdrawal from the automatic novice guild; prevents rejoining on the next login.
        remove(var3x,var1);
        try(var q=var3x.prepareStatement("INSERT INTO character_novice_guild VALUES(?,'LEAVED',?) ON CONFLICT(character_id) DO UPDATE SET state='LEAVED',updated_at=excluded.updated_at")){
          q.setLong(1,var1);q.setLong(2,now());q.executeUpdate();
        }
        clearPending(var3x,var1);return new GuildDao.Change(0,var4,var1,true);
      } else if (var4.master == var1) {
        return new GuildDao.Change(3, var4, var1, false);
      } else {
        remove(var3x, var1);
        clearPending(var3x, var1);
        return new GuildDao.Change(0, var4, var1, true);
      }
    });
  }

  public GuildDao.Change breakup(long var1, String var3) {
    return this.transaction(var3x -> {
      GuildDao.Guild var4 = current(var3x, var1);
      if (var4 == null || !var4.id.equals(var3)) {
        return new GuildDao.Change(1, var4, var1, false);
      } else if (!var4.novice && var4.master == var1) {
        for (String var6 : List.of("guild_member", "guild_application", "guild_invitation")) {
          try (PreparedStatement var7 = var3x.prepareStatement("DELETE FROM " + var6 + " WHERE guild_id=?")) {
            var7.setLong(1, var4.oid);
            var7.executeUpdate();
          }
        }

        try (PreparedStatement var14 = var3x.prepareStatement("DELETE FROM game_guild WHERE id=?")) {
          var14.setLong(1, var4.oid);
          var14.executeUpdate();
        }

        return new GuildDao.Change(0, var4, var1, true);
      } else {
        return new GuildDao.Change(2, var4, var1, false);
      }
    });
  }

  public GuildDao.Change kick(long var1, String var3, String var4) {
    return this.transaction(
      var4x -> {
        GuildDao.Guild var5 = current(var4x, var1);
        if (var5 != null && var5.id.equals(var3)) {
          if (!var5.novice && List.of("MASTER", "MANAGER").contains(grade(var4x, var1, var5.oid))) {
            long var6 = 0L;
            String var8 = "";

            try (PreparedStatement var9 = var4x.prepareStatement(
                "SELECT m.character_id,m.grade FROM guild_member m JOIN game_character ch ON ch.id=m.character_id WHERE m.guild_id=? AND ch.name=?"
              )) {
              var9.setLong(1, var5.oid);
              var9.setString(2, var4);

              try (ResultSet var10 = var9.executeQuery()) {
                if (var10.next()) {
                  var6 = var10.getLong(1);
                  var8 = var10.getString(2);
                }
              }
            }

            if (var6 == 0L) {
              return new GuildDao.Change(2, var5, 0L, false);
            } else if (var6 != var1 && !var8.equals("MASTER") && (!grade(var4x, var1, var5.oid).equals("MANAGER") || !var8.equals("MANAGER"))) {
              remove(var4x, var6);
              return new GuildDao.Change(0, var5, var6, true);
            } else {
              return new GuildDao.Change(5, var5, var6, false);
            }
          } else {
            return new GuildDao.Change(5, var5, 0L, false);
          }
        } else {
          return new GuildDao.Change(1, var5, 0L, false);
        }
      }
    );
  }

  public int cancel(long var1, long var3, String var5) {
    return this.transaction(var5x -> {
      GuildDao.Guild var6 = find(var5x, var3, var5);
      if (var6 != null && !var6.novice) {
        try (PreparedStatement var7 = var5x.prepareStatement("DELETE FROM guild_application WHERE guild_id=? AND character_id=?")) {
          var7.setLong(1, var6.oid);
          var7.setLong(2, var1);
          var7.executeUpdate();
        }

        return 0;
      } else {
        return 1;
      }
    });
  }

  public Map<String, Object> dynamic(long var1) {
    this.reconcile(var1);
    GuildDao.Guild var3 = this.current(var1);
    String var4 = var3 == null
      ? "UNKNOWN"
      : this.members(var3.oid).stream().filter(var2 -> var2.character == var1).findFirst().map(GuildDao.Member::grade).orElse("UNKNOWN");
    String var5 = "NONE";

    try (
      Connection var6 = this.db.open();
      PreparedStatement var7 = var6.prepareStatement("SELECT state FROM character_novice_guild WHERE character_id=?");
    ) {
      var7.setLong(1, var1);

      try (ResultSet var8 = var7.executeQuery()) {
        if (var8.next()) {
          var5 = var8.getString(1);
        }
      }
    } catch (Exception var17) {
      throw new IllegalStateException(var17);
    }

    return Map.of("OidGuild", var3 == null ? 0L : var3.oid, "GradeInGuild", var4, "NoviceGuildJoin", var5);
  }

  public GuildDao.Change edit(long var1, String var3, String var4, String var5, String var6, String var7) {
    return this.transaction(
      var7x -> {
        GuildDao.Guild var8 = current(var7x, var1);
        if (var8 != null && var8.id.equals(var3) && !var8.novice) {
          String var9 = grade(var7x, var1, var8.oid);
          boolean var10 = var9.equals("MASTER");
          boolean var11 = var10 || var9.equals("MANAGER");
          if (var5.equals("notice")) {
            if (var11 && var6.length() <= number(var7x, "MaxNoticeTitle") && var7.length() <= number(var7x, "MaxNoticeContent")) {
              try (PreparedStatement var32 = var7x.prepareStatement(
                  "UPDATE game_guild SET notice_title=?,notice_content=?,notice_time=?,notice_writer=(SELECT name FROM game_character WHERE id=?) WHERE id=?"
                )) {
                var32.setString(1, var6);
                var32.setString(2, var7);
                var32.setLong(3, now());
                var32.setLong(4, var1);
                var32.setLong(5, var8.oid);
                var32.executeUpdate();
              }

              return new GuildDao.Change(0, find(var7x, var8.oid, ""), var1, true);
            } else {
              return new GuildDao.Change(3, var8, 0L, false);
            }
          } else if (var5.equals("promotion")) {
            if (var11 && var6.length() <= number(var7x, "MaxPromotion")) {
              try (PreparedStatement var31 = var7x.prepareStatement("UPDATE game_guild SET promotion=? WHERE id=?")) {
                var31.setString(1, var6);
                var31.setLong(2, var8.oid);
                var31.executeUpdate();
              }

              return new GuildDao.Change(0, find(var7x, var8.oid, ""), var1, true);
            } else {
              return new GuildDao.Change(3, var8, 0L, false);
            }
          } else {
            long var12 = 0L;
            String var14 = "";

            try (PreparedStatement var15 = var7x.prepareStatement(
                "SELECT ch.id,m.grade FROM guild_member m JOIN game_character ch ON ch.id=m.character_id WHERE m.guild_id=? AND ch.name=?"
              )) {
              var15.setLong(1, var8.oid);
              var15.setString(2, var4);

              try (ResultSet var16 = var15.executeQuery()) {
                if (var16.next()) {
                  var12 = var16.getLong(1);
                  var14 = var16.getString(2);
                }
              }
            }

            if (var12 == 0L) {
              return new GuildDao.Change(2, var8, 0L, false);
            } else {
              if (var5.equals("memo")) {
                if (var12 != var1 && !var11) {
                  return new GuildDao.Change(3, var8, var12, false);
                }

                try (PreparedStatement var33 = var7x.prepareStatement("UPDATE guild_member SET memo=? WHERE character_id=?")) {
                  var33.setString(1, var6);
                  var33.setLong(2, var12);
                  var33.executeUpdate();
                }
              } else {
                if (!var5.equals("grade")) {
                  throw new IllegalArgumentException("Unknown guild edit");
                }

                if (!var10 || var12 == var1 || var14.equals("MASTER") || !List.of("NORMAL", "MANAGER").contains(var6)) {
                  return new GuildDao.Change(3, var8, var12, false);
                }

                try (PreparedStatement var34 = var7x.prepareStatement("UPDATE guild_member SET grade=?,title=? WHERE character_id=?")) {
                  var34.setString(1, var6);
                  var34.setString(2, var7);
                  var34.setLong(3, var12);
                  var34.executeUpdate();
                }
              }

              return new GuildDao.Change(0, var8, var12, true);
            }
          }
        } else {
          return new GuildDao.Change(3, var8, 0L, false);
        }
      }
    );
  }

  public long character(String var1) {
    try {
      long var5;
      try (
        Connection var2 = this.db.open();
        PreparedStatement var3 = var2.prepareStatement("SELECT id FROM game_character WHERE name=?");
      ) {
        var3.setString(1, var1);

        try (ResultSet var4 = var3.executeQuery()) {
          var5 = var4.next() ? var4.getLong(1) : 0L;
        }
      }

      return var5;
    } catch (Exception var13) {
      throw new IllegalStateException(var13);
    }
  }

  private static long identity(Connection var0, long var1) throws Exception {
    long var5;
    try (PreparedStatement var3 = var0.prepareStatement("SELECT player_serial FROM character_protocol_identity WHERE character_id=?")) {
      var3.setLong(1, var1);

      try (ResultSet var4 = var3.executeQuery()) {
        var5 = var4.next() ? var4.getLong(1) : var1;
      }
    }

    return var5;
  }

  public GuildDao.Change invite(long var1, String var3, String var4, String var5) {
    return this.transaction(
      var5x -> {
        GuildDao.Guild var6 = current(var5x, var1);
        if (var6 != null && var6.id.equals(var3) && !var6.novice) {
          if (!List.of("MASTER", "MANAGER").contains(grade(var5x, var1, var6.oid))) {
            return new GuildDao.Change(5, var6, 0L, false);
          } else {
            long var7 = 0L;

            try (PreparedStatement var9 = var5x.prepareStatement("SELECT id FROM game_character WHERE name=?")) {
              var9.setString(1, var5);

              try (ResultSet var10 = var9.executeQuery()) {
                if (var10.next()) {
                  var7 = var10.getLong(1);
                }
              }
            }

            if (var7 == 0L) {
              return new GuildDao.Change(6, var6, 0L, false);
            } else if (current(var5x, var7) != null) {
              return new GuildDao.Change(11, var6, var7, false);
            } else {
              try (PreparedStatement var23 = var5x.prepareStatement("SELECT name FROM game_character WHERE id=?")) {
                var23.setLong(1, var1);

                try (ResultSet var25 = var23.executeQuery()) {
                  if (!var25.next() || !var25.getString(1).equals(var4)) {
                    return new GuildDao.Change(5, var6, var7, false);
                  }
                }
              }

              if (count(var5x, "guild_member", var6.oid) >= var6.capacity) {
                return new GuildDao.Change(8, var6, var7, false);
              } else {
                try (PreparedStatement var24 = var5x.prepareStatement(
                    "INSERT INTO guild_invitation VALUES(?,?,?,?) ON CONFLICT(guild_id,character_id) DO UPDATE SET inviter_id=excluded.inviter_id,created_at=excluded.created_at"
                  )) {
                  var24.setLong(1, var6.oid);
                  var24.setLong(2, var7);
                  var24.setLong(3, var1);
                  var24.setLong(4, now());
                  var24.executeUpdate();
                }

                return new GuildDao.Change(0, var6, var7, true);
              }
            }
          }
        } else {
          return new GuildDao.Change(3, var6, 0L, false);
        }
      }
    );
  }

  public GuildDao.Change acceptInvite(long var1, String var3, long var4, String var6, long var7, String var9, boolean var10) {
    return this.transaction(
      var10x -> {
        GuildDao.Guild var11 = find(var10x, var4, var3);
        if (var11 != null && !var11.novice && var11.id.equals(var3)) {
          try (PreparedStatement var12 = var10x.prepareStatement(
              "SELECT ch.name,i.inviter_id,(SELECT name FROM game_character WHERE id=i.inviter_id) AS inviter FROM guild_invitation i JOIN game_character ch ON ch.id=i.character_id WHERE i.guild_id=? AND i.character_id=?"
            )) {
            var12.setLong(1, var11.oid);
            var12.setLong(2, var1);

            try (ResultSet var13 = var12.executeQuery()) {
              if (!var13.next() || !var13.getString(1).equals(var9) || !var13.getString(3).equals(var6) || identity(var10x, var13.getLong(2)) != var7) {
                return new GuildDao.Change(5, var11, var1, false);
              }
            }
          }

          if (var10 && current(var10x, var1) != null) {
            return new GuildDao.Change(3, var11, var1, false);
          } else if (var10 && count(var10x, "guild_member", var11.oid) >= var11.capacity) {
            return new GuildDao.Change(6, var11, var1, false);
          } else {
            if (var10) {
              insertMember(var10x, var1, var11, "NORMAL");
            } else {
              try (PreparedStatement var22 = var10x.prepareStatement("DELETE FROM guild_invitation WHERE guild_id=? AND character_id=?")) {
                var22.setLong(1, var11.oid);
                var22.setLong(2, var1);
                var22.executeUpdate();
              }
            }

            return new GuildDao.Change(var10 ? 0 : 8, var11, var1, true);
          }
        } else {
          return new GuildDao.Change(1, var11, var1, false);
        }
      }
    );
  }

  public GuildDao.Change delegate(long var1, String var3, String var4, String var5) {
    return this.transaction(
      var5x -> {
        GuildDao.Guild var6 = current(var5x, var1);
        if (var6 != null && !var6.novice && var6.id.equals(var3) && var6.master == var1) {
          long var7 = 0L;

          try (PreparedStatement var9 = var5x.prepareStatement(
              "SELECT ch.id FROM guild_member m JOIN game_character ch ON ch.id=m.character_id WHERE m.guild_id=? AND ch.name=?"
            )) {
            var9.setLong(1, var6.oid);
            var9.setString(2, var5);

            try (ResultSet var10 = var9.executeQuery()) {
              if (var10.next()) {
                var7 = var10.getLong(1);
              }
            }
          }

          try (PreparedStatement var25 = var5x.prepareStatement("SELECT name FROM game_character WHERE id=?")) {
            var25.setLong(1, var1);

            try (ResultSet var28 = var25.executeQuery()) {
              if (!var28.next() || !var28.getString(1).equals(var4) || var7 == 0L || var7 == var1) {
                return new GuildDao.Change(1, var6, var7, false);
              }
            }
          }

          try (PreparedStatement var26 = var5x.prepareStatement(
              "UPDATE guild_member SET grade=CASE WHEN character_id=? THEN 'MASTER' ELSE 'NORMAL' END WHERE character_id IN (?,?) AND guild_id=?"
            )) {
            var26.setLong(1, var7);
            var26.setLong(2, var7);
            var26.setLong(3, var1);
            var26.setLong(4, var6.oid);
            var26.executeUpdate();
          }

          try (PreparedStatement var27 = var5x.prepareStatement("UPDATE game_guild SET master_character_id=? WHERE id=?")) {
            var27.setLong(1, var7);
            var27.setLong(2, var6.oid);
            var27.executeUpdate();
          }

          return new GuildDao.Change(0, find(var5x, var6.oid, ""), var7, true);
        } else {
          return new GuildDao.Change(1, var6, 0L, false);
        }
      }
    );
  }

  public static record Applicant(long character, String name, String classCode, int level, String memo, long oidPlayer) {
  }

  public static record Change(int result, GuildDao.Guild guild, long target, boolean changed) {
  }

  public static record Guild(
    long oid,
    String id,
    String promotion,
    long master,
    int level,
    int capacity,
    boolean novice,
    boolean hidden,
    String noticeTitle,
    String noticeContent,
    String noticeWriter,
    long noticeTime
  ) {
  }

  public static record Member(
    long character,
    long guild,
    String name,
    int level,
    String classCode,
    String grade,
    String title,
    String memo,
    long joined,
    long contribution,
    long coin,
    long oidPlayer
  ) {
  }

  public static record Transition(GuildDao.Guild before, GuildDao.Guild after, boolean changed) {
  }

  @FunctionalInterface
  private interface Work<T> {
    T run(Connection var1) throws Exception;
  }
}
