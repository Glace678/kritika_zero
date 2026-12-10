package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;

public final class QuestDao {
  public static final String AVAILABLE = "AVAILABLE";
  public static final String ACCEPTED = "ACCEPTED";
  public static final String COMPLETABLE = "COMPLETABLE";
  public static final String COMPLETED = "COMPLETED";
  public static final String GIVEN_UP = "GIVEN_UP";
  private final Database db;
  private final Map<String, String> popNpcCache = new ConcurrentHashMap<>();

  /** Rollback is the default on every exceptional exit, including a statement closing early. */
  private static final class Write implements AutoCloseable {
    private final Statement statement;
    private boolean committed;
    Write(Connection c) throws java.sql.SQLException {
      statement = c.createStatement();
      try { statement.execute("BEGIN IMMEDIATE"); }
      catch (java.sql.SQLException e) { statement.close(); throw e; }
    }
    void commit() throws java.sql.SQLException { statement.execute("COMMIT"); committed = true; }
    public void close() throws java.sql.SQLException {
      try { if (!committed) statement.execute("ROLLBACK"); } finally { statement.close(); }
    }
  }

  public QuestDao(Database var1) {
    this.db = var1;
    this.ensureSchema();
  }

  public List<String> acceptQuestsOfNpc(String var1) {
    ArrayList var2 = new ArrayList();
    if (var1 != null && !var1.isBlank()) {
      try {
        try (
          Connection var3 = this.db.open();
          PreparedStatement var4 = var3.prepareStatement("SELECT DISTINCT Id FROM Quest WHERE AcceptNpc = ? ORDER BY Id");
        ) {
          var4.setString(1, var1);

          try (ResultSet var5 = var4.executeQuery()) {
            while (var5.next()) {
              String var6 = var5.getString(1);
              if (var6 != null && !var6.isBlank()) {
                var2.add(var6);
              }
            }
          }
        }

        return var2;
      } catch (Exception var14) {
        throw new IllegalStateException("\u67e5 Quest.AcceptNpc \u5931\u8d25: " + var1, var14);
      }
    } else {
      return var2;
    }
  }

  public List<String> questsOfStage(String var1) {
    ArrayList var2 = new ArrayList();
    if (var1 != null && !var1.isBlank()) {
      try {
        try (
          Connection var3 = this.db.open();
          PreparedStatement var4 = var3.prepareStatement("SELECT DISTINCT Id FROM Quest WHERE StageIds LIKE ? ORDER BY Id");
        ) {
          var4.setString(1, "%" + var1 + "%");

          try (ResultSet var5 = var4.executeQuery()) {
            while (var5.next()) {
              String var6 = var5.getString(1);
              if (var6 != null && !var6.isBlank()) {
                var2.add(var6);
              }
            }
          }
        }

        return var2;
      } catch (Exception var14) {
        throw new IllegalStateException("\u67e5 Quest.StageIds \u5931\u8d25: " + var1, var14);
      }
    } else {
      return var2;
    }
  }

  public QuestDao.Def definition(String var1) {
    if (var1 != null && !var1.isBlank()) {
      try {
        QuestDao.Def var5;
        try (
          Connection var2 = this.db.open();
          PreparedStatement var3 = var2.prepareStatement(
            "SELECT Id, AcceptNpc, CompleteNpc, StageIds, row_id, Category, CompleteCondition_MinimumDifficulty, AcceptCondition_Classes FROM Quest WHERE Id = ? ORDER BY CASE WHEN src_file='Quest/Quest_CN.xml' THEN 0 WHEN src_file='Quest/Quest.xml' THEN 1 ELSE 2 END, row_id LIMIT 1"
          );
        ) {
          var3.setString(1, var1);

          try (ResultSet var4 = var3.executeQuery()) {
            var5 = var4.next()
              ? new QuestDao.Def(
                var4.getString(1),
                var4.getString(2),
                var4.getString(3),
                var4.getString(4),
                var4.getLong(5),
                var4.getString(6),
                var4.getString(7),
                var4.getString(8)
              )
              : null;
          }
        }

        return var5;
      } catch (Exception var13) {
        throw new IllegalStateException("\u67e5 Quest \u5b9a\u4e49\u5931\u8d25: " + var1, var13);
      }
    } else {
      return null;
    }
  }

  public String stateOf(long var1, String var3) {
    try {
      String var7;
      try (
        Connection var4 = this.db.open();
        PreparedStatement var5 = var4.prepareStatement("SELECT state FROM character_quest WHERE character_id = ? AND quest_id = ?");
      ) {
        var5.setLong(1, var1);
        var5.setString(2, var3);

        try (ResultSet var6 = var5.executeQuery()) {
          var7 = var6.next() ? var6.getString(1) : null;
        }
      }

      return var7;
    } catch (Exception var15) {
      throw new IllegalStateException("\u8bfb character_quest \u5931\u8d25: " + var1 + "/" + var3, var15);
    }
  }

  public void upsert(long var1, String var3, String var4, Integer var5, String var6) {
    try {
      try (
        Connection var7 = this.db.open();
        Write tx=new Write(var7);
        PreparedStatement var8 = var7.prepareStatement(
          "INSERT INTO character_quest(character_id, quest_id, state, state_num, source, accepted_at, completed_at, updated_at) VALUES(?,?,?,?,?,  CASE WHEN ? = 'ACCEPTED' THEN CURRENT_TIMESTAMP ELSE NULL END,  CASE WHEN ? = 'COMPLETED' THEN CURRENT_TIMESTAMP ELSE NULL END,  CURRENT_TIMESTAMP) ON CONFLICT(character_id, quest_id) DO UPDATE SET state = excluded.state, state_num = excluded.state_num, source = excluded.source, accepted_at = COALESCE(character_quest.accepted_at, excluded.accepted_at), completed_at = COALESCE(character_quest.completed_at, excluded.completed_at), updated_at = CURRENT_TIMESTAMP"
        );
      ) {
        var8.setLong(1, var1);
        var8.setString(2, var3);
        var8.setString(3, var4);
        if (var5 == null) {
          var8.setNull(4, 4);
        } else {
          var8.setInt(4, var5);
        }

        var8.setString(5, var6);
        var8.setString(6, var4);
        var8.setString(7, var4);
        var8.executeUpdate();
        tx.commit();
      }
    } catch (Exception var15) {
      throw new IllegalStateException("\u5199 character_quest \u5931\u8d25: " + var1 + "/" + var3, var15);
    }
  }

  public String firstMainQuestId(String var1) {
    String var2 = "SELECT t.Id FROM TutorialInfo t WHERE EXISTS (SELECT 1 FROM Quest q WHERE q.Id=t.Id AND q.Category='MAIN')"
      + (var1 != null && !var1.isBlank() ? " AND IFNULL(t.StageId,'')=?" : "")
      + " ORDER BY CAST(IFNULL(t._ordinal,'0') AS INTEGER), t.row_id LIMIT 1";

    try {
      String var6;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement(var2);
      ) {
        if (var1 != null && !var1.isBlank()) {
          var4.setString(1, var1);
        }

        try (ResultSet var5 = var4.executeQuery()) {
          var6 = var5.next() ? var5.getString(1) : null;
        }
      }

      return var6;
    } catch (Exception var14) {
      throw new IllegalStateException("\u67e5\u9996\u4e2a\u4e3b\u7ebf\u4efb\u52a1\u5931\u8d25: " + var1, var14);
    }
  }

  public String managedMainQuestId(long var1) {
    try {
      String var6;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement(
          "SELECT cq.quest_id FROM character_quest cq JOIN Quest q ON q.Id=cq.quest_id WHERE cq.character_id=? AND cq.state IN ('ACCEPTED','COMPLETABLE') AND q.Category='MAIN' ORDER BY CASE WHEN q.src_file='Quest/Quest_CN.xml' THEN 0 WHEN q.src_file='Quest/Quest.xml' THEN 1 ELSE 2 END, q.row_id LIMIT 1"
        );
      ) {
        var4.setLong(1, var1);

        try (ResultSet var5 = var4.executeQuery()) {
          var6 = var5.next() ? var5.getString(1) : null;
        }
      }

      return var6;
    } catch (Exception var14) {
      throw new IllegalStateException("\u67e5\u53d7\u7ba1\u63a7\u4e3b\u7ebf\u5931\u8d25: " + var1, var14);
    }
  }

  public List<String> allQuestIds() {
    ArrayList var1 = new ArrayList();

    try {
      try (
        Connection var2 = this.db.open();
        PreparedStatement var3 = var2.prepareStatement("SELECT DISTINCT Id FROM Quest ORDER BY Id");
        ResultSet var4 = var3.executeQuery();
      ) {
        while (var4.next()) {
          var1.add(var4.getString(1));
        }
      }

      return var1;
    } catch (Exception var13) {
      throw new IllegalStateException("\u8bfb Quest \u5168\u8868 id \u5931\u8d25", var13);
    }
  }

  public List<String> questsPrecedingOf(String var1) {
    ArrayList var2 = new ArrayList();
    if (var1 != null && !var1.isBlank()) {
      try {
        try (
          Connection var3 = this.db.open();
          PreparedStatement var4 = var3.prepareStatement("SELECT Id FROM Quest WHERE IFNULL(AcceptCondition_PrecedingQuests,'') LIKE ? ORDER BY row_id");
        ) {
          var4.setString(1, "%" + var1 + "%");

          try (ResultSet var5 = var4.executeQuery()) {
            while (var5.next()) {
              var2.add(var5.getString(1));
            }
          }
        }

        return var2;
      } catch (Exception var14) {
        throw new IllegalStateException("\u8bfb\u524d\u7f6e\u5173\u8054\u4efb\u52a1\u5931\u8d25: " + var1, var14);
      }
    } else {
      return var2;
    }
  }

  public int registerAvailable(long var1, int var3, List<String> var4) {
    return var4 != null && !var4.isEmpty() ? new QuestRuntimeDao(this.db).registerAvailable(var1, var4) : 0;
  }

  private static List<String> tokens(String var0) {
    ArrayList var1 = new ArrayList();
    if (var0 != null && !var0.isBlank()) {
      for (String var5 : var0.split("[|,]")) {
        String var6 = var5.trim();
        if (!var6.isEmpty()) {
          var1.add(var6);
        }
      }

      return var1;
    } else {
      return var1;
    }
  }

  public boolean markAvailableIfAbsent(long var1, String var3, int var4, String var5) {
    try {
      boolean var8;
      try (
        Connection var6 = this.db.open();
        Write tx=new Write(var6);
        PreparedStatement var7 = var6.prepareStatement(
          "INSERT OR IGNORE INTO character_quest(character_id, quest_id, state, state_num, progress, source, on_notice) VALUES(?,?,?,?,'',?,0)"
        );
      ) {
        var7.setLong(1, var1);
        var7.setString(2, var3);
        var7.setString(3, "AVAILABLE");
        var7.setInt(4, var4);
        var7.setString(5, var5);
        var8 = var7.executeUpdate() > 0;
        tx.commit();
      }

      return var8;
    } catch (Exception var14) {
      throw new IllegalStateException("\u767b\u8bb0 AVAILABLE \u5931\u8d25: " + var1 + "/" + var3, var14);
    }
  }

  public boolean giveUp(long var1, String var3) {
    try {
      boolean var17;
      try (
        Connection var4 = this.db.open();
        Write tx=new Write(var4);
        PreparedStatement var5 = var4.prepareStatement(
          "UPDATE character_quest SET state=?, on_notice=0, notice_order=NULL, updated_at=CURRENT_TIMESTAMP WHERE character_id=? AND quest_id=? AND state IN ('ACCEPTED','COMPLETABLE')"
        );
      ) {
        var5.setString(1, "AVAILABLE");
        var5.setLong(2, var1);
        var5.setString(3, var3);
        boolean var6 = var5.executeUpdate() > 0;
        if (var6) {
          try (PreparedStatement var7 = var4.prepareStatement("DELETE FROM character_quest_objective WHERE character_id=? AND quest_id=?")) {
            var7.setLong(1, var1);
            var7.setString(2, var3);
            var7.executeUpdate();
          }
        }

        var17 = var6;
        tx.commit();
      }

      return var17;
    } catch (Exception var16) {
      throw new IllegalStateException("\u653e\u5f03\u4efb\u52a1\u5931\u8d25: " + var1 + "/" + var3, var16);
    }
  }

  public void archiveCompleted(long var1, String var3, String var4, String var5) {
    try {
      try (Connection var6 = this.db.open(); Statement tx = var6.createStatement()) {
        tx.execute("BEGIN IMMEDIATE");

        try {
          try (PreparedStatement var7 = var6.prepareStatement(
              "INSERT OR REPLACE INTO character_quest_history(character_id, quest_id, state, reward, accepted_at, completed_at, submitted_at, source, archived_at) VALUES(?,?,'COMPLETED',?,  (SELECT accepted_at FROM character_quest WHERE character_id=? AND quest_id=?),  COALESCE((SELECT completed_at FROM character_quest WHERE character_id=? AND quest_id=?), CURRENT_TIMESTAMP),  CURRENT_TIMESTAMP, ?, CURRENT_TIMESTAMP)"
            )) {
            var7.setLong(1, var1);
            var7.setString(2, var3);
            var7.setString(3, var4);
            var7.setLong(4, var1);
            var7.setString(5, var3);
            var7.setLong(6, var1);
            var7.setString(7, var3);
            var7.setString(8, var5);
            var7.executeUpdate();
          }

          try (PreparedStatement var18 = var6.prepareStatement("DELETE FROM character_quest WHERE character_id=? AND quest_id=?")) {
            var18.setLong(1, var1);
            var18.setString(2, var3);
            var18.executeUpdate();
          }

          tx.execute("COMMIT");
        } catch (Exception var15) {
          try {
            tx.execute("ROLLBACK");
          } catch (Exception suppressed) {
            var15.addSuppressed(suppressed);
          }
          throw var15;
        }
      }
    } catch (Exception var17) {
      throw new IllegalStateException("\u5f52\u6863\u4efb\u52a1\u5931\u8d25: " + var1 + "/" + var3, var17);
    }
  }

  public List<String> completedHistory(long var1) {
    ArrayList var3 = new ArrayList();

    try {
      try (
        Connection var4 = this.db.open();
        PreparedStatement var5 = var4.prepareStatement("SELECT quest_id FROM character_quest_history WHERE character_id=? ORDER BY quest_id");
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
      throw new IllegalStateException("\u8bfb\u5b8c\u6210\u5386\u53f2\u5931\u8d25: " + var1, var15);
    }
  }

  public List<String> noticeList(long var1) {
    ArrayList var3 = new ArrayList();

    try {
      try (
        Connection var4 = this.db.open();
        PreparedStatement var5 = var4.prepareStatement(
          "SELECT quest_id FROM character_quest WHERE character_id=? AND on_notice<>0 AND state IN ('ACCEPTED','COMPLETABLE') ORDER BY COALESCE(notice_order, 0), quest_id"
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
      throw new IllegalStateException("\u8bfb\u8ffd\u8e2a\u5217\u8868\u5931\u8d25: " + var1, var15);
    }
  }

  public void setNotice(long var1, String var3, boolean var4, Integer var5) {
    try {
      try (
        Connection var6 = this.db.open();
        Write tx=new Write(var6);
        PreparedStatement var7 = var6.prepareStatement(
          "UPDATE character_quest SET on_notice=?, notice_order=?, updated_at=CURRENT_TIMESTAMP WHERE character_id=? AND quest_id=?"
        );
      ) {
        var7.setInt(1, var4 ? 1 : 0);
        if (var5 == null) {
          var7.setNull(2, 4);
        } else {
          var7.setInt(2, var5);
        }

        var7.setLong(3, var1);
        var7.setString(4, var3);
        var7.executeUpdate();
        tx.commit();
      }
    } catch (Exception var14) {
      throw new IllegalStateException("\u8bbe\u7f6e\u8ffd\u8e2a\u5931\u8d25: " + var1 + "/" + var3, var14);
    }
  }

  public String stateOrNull(long var1, String var3) {
    return this.stateOf(var1, var3);
  }

  public QuestDao.AcceptCondition acceptCondition(String var1) {
    try {
      QuestDao.AcceptCondition var21;
      try (
        Connection var2 = this.db.open();
        PreparedStatement var3 = var2.prepareStatement(
          "SELECT AcceptCondition_Level, AcceptCondition_PrecedingQuests FROM Quest WHERE Id = ? ORDER BY CASE WHEN src_file='Quest/Quest_CN.xml' THEN 0 WHEN src_file='Quest/Quest.xml' THEN 1 ELSE 2 END, row_id LIMIT 1"
        );
      ) {
        var3.setString(1, var1);

        try (ResultSet var4 = var3.executeQuery()) {
          if (!var4.next()) {
            return null;
          }

          Integer var5 = null;
          Integer var6 = null;
          String var7 = var4.getString(1);
          if (var7 != null && var7.indexOf(40) >= 0) {
            String var8 = var7.substring(var7.indexOf(40) + 1, var7.lastIndexOf(41));
            String[] var9 = var8.split(",");
            if (var9.length >= 2) {
              try {
                var5 = Integer.valueOf(var9[0].trim());
              } catch (Exception var15) {
              }

              try {
                var6 = Integer.valueOf(var9[1].trim());
              } catch (Exception var14) {
              }
            }
          }

          var21 = new QuestDao.AcceptCondition(var5, var6, var4.getString(2) == null ? "" : var4.getString(2));
        }
      }

      return var21;
    } catch (Exception var19) {
      throw new IllegalStateException("\u8bfb Quest \u53ef\u63a5\u6761\u4ef6\u5931\u8d25: " + var1, var19);
    }
  }

  public List<QuestDao.State> statesOf(long var1) {
    ArrayList var3 = new ArrayList();

    try {
      try (
        Connection var4 = this.db.open();
        PreparedStatement var5 = var4.prepareStatement(
          "SELECT quest_id, state FROM character_quest WHERE character_id = ? AND state IN ('ACCEPTED','COMPLETABLE') ORDER BY quest_id"
        );
      ) {
        var5.setLong(1, var1);

        try (ResultSet var6 = var5.executeQuery()) {
          while (var6.next()) {
            var3.add(new QuestDao.State(var6.getString(1), var6.getString(2)));
          }
        }
      }

      return var3;
    } catch (Exception var15) {
      throw new IllegalStateException("\u8bfb character_quest \u5931\u8d25: " + var1, var15);
    }
  }

  public List<String> acceptedQuests(long var1) {
    ArrayList var3 = new ArrayList();

    try {
      try (
        Connection var4 = this.db.open();
        PreparedStatement var5 = var4.prepareStatement(
          "SELECT quest_id FROM character_quest WHERE character_id = ? AND state IN ('ACCEPTED','COMPLETABLE') ORDER BY quest_id"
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
      throw new IllegalStateException("\u8bfb\u5df2\u63a5\u53d6\u4efb\u52a1\u5931\u8d25: " + var1, var15);
    }
  }

  public QuestDao.Segment frameSegment(String var1, String var2) {
    if (var1 != null && !var1.isBlank() && var2 != null) {
      try {
        QuestDao.Segment var6;
        try (
          Connection var3 = this.db.open();
          PreparedStatement var4 = var3.prepareStatement("SELECT frame_lo, frame_hi FROM quest_frame_segment WHERE quest_id = ? AND kind = ?");
        ) {
          var4.setString(1, var1);
          var4.setString(2, var2);

          try (ResultSet var5 = var4.executeQuery()) {
            var6 = var5.next() ? new QuestDao.Segment(var5.getInt(1), var5.getInt(2)) : null;
          }
        }

        return var6;
      } catch (Exception var14) {
        throw new IllegalStateException("\u8bfb quest_frame_segment \u5931\u8d25: " + var1 + "/" + var2, var14);
      }
    } else {
      return null;
    }
  }

  public String questOfferedByAny(List<String> var1) {
    if (var1 != null && !var1.isEmpty()) {
      for (String var3 : var1) {
        List var4 = this.acceptQuestsOfNpc(var3);
        if (!var4.isEmpty()) {
          return (String)var4.get(0);
        }
      }

      return null;
    } else {
      return null;
    }
  }

  private void ensureSchema() {
    try (var c=db.open(); var s=c.createStatement()) {
      var fields=questColumns(s);
      if(fields.contains("on_notice") && fields.contains("notice_order"))return;
      try(Write tx=new Write(c)){
        fields=questColumns(s); // recheck after acquiring the write lock
        if(!fields.contains("on_notice"))s.executeUpdate("ALTER TABLE character_quest ADD COLUMN on_notice INTEGER NOT NULL DEFAULT 0");
        if(!fields.contains("notice_order"))s.executeUpdate("ALTER TABLE character_quest ADD COLUMN notice_order INTEGER");
        tx.commit();
      }
    }catch(Exception e){throw new IllegalStateException("Quest schema migration failed",e);}
  }

  private static java.util.Set<String> questColumns(Statement s) throws java.sql.SQLException {
    java.util.Set<String> fields=new java.util.HashSet<>();
    try(var rows=s.executeQuery("PRAGMA table_info(character_quest)")){while(rows.next())fields.add(rows.getString("name"));}
    return fields;
  }

  public String npcForPopInfo(String var1, String var2, int var3) {
    return var1 != null && var2 != null && var3 >= 0
      ? this.popNpcCache
        .computeIfAbsent(
          var1 + ":" + var2 + ":" + var3,
          var4 -> {
            try {
              String var8;
              try (
                Connection var5 = this.db.open();
                PreparedStatement var6 = var5.prepareStatement(
                  "SELECT p.NpcId FROM PopInfo p JOIN Sector s ON p._parent_table='Sector' AND p._parent_row_id=CAST(s.row_id AS TEXT) JOIN StageInfo t ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS TEXT) WHERE t.Id=? AND s.Id=? AND CAST(p._ordinal AS INTEGER)=? ORDER BY t.row_id,s.row_id,p.row_id LIMIT 1"
                );
              ) {
                var6.setString(1, var1);
                var6.setString(2, var2);
                var6.setInt(3, var3);

                try (ResultSet var7 = var6.executeQuery()) {
                  var8 = var7.next() ? var7.getString(1) : null;
                }
              }

              return var8;
            } catch (Exception var16) {
              throw new IllegalStateException("Resolve quest NPC failed", var16);
            }
          }
        )
      : null;
  }

  public List<QuestDao.Objective> killConditions(QuestDao.Def var1) {
    ArrayList var2 = new ArrayList();

    try {
      List var15;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement(
          "SELECT Type, Key, Value, ApprovedStages FROM NpcCondition WHERE _parent_table='Quest' AND _parent_row_id=? ORDER BY CAST(_ordinal AS INTEGER), row_id"
        );
      ) {
        var4.setString(1, Long.toString(var1.rowId()));

        try (ResultSet var5 = var4.executeQuery()) {
          while (var5.next()) {
            int var6 = Integer.parseInt(var5.getString(3));
            var2.add(new QuestDao.Objective(var5.getString(1), var5.getString(2), var6, var6, var5.getString(4) == null ? var1.stageIds() : var5.getString(4)));
          }
        }

        var15 = List.copyOf(var2);
      }

      return var15;
    } catch (Exception var14) {
      throw new IllegalStateException("Read quest objectives: " + var1.questId(), var14);
    }
  }

  public boolean accept(long var1, QuestDao.Def var3) {
    List var4 = this.killConditions(var3);

    try {
      boolean var22;
      try (Connection var5 = this.db.open(); Statement tx = var5.createStatement()) {
        tx.execute("BEGIN IMMEDIATE");

        try {
          int var6;
          try (PreparedStatement var7 = var5.prepareStatement(
              "UPDATE character_quest SET state='ACCEPTED',state_num=3, accepted_at=CURRENT_TIMESTAMP, completed_at=NULL, source='quest-accept-0x04B2', updated_at=CURRENT_TIMESTAMP, quest_type=(SELECT z.zh FROM Quest d LEFT JOIN quest_category_zh z ON z.category=d.Category WHERE d.Id=quest_id ORDER BY CASE WHEN d.src_file='Quest/Quest_CN.xml' THEN 0 WHEN d.src_file='Quest/Quest.xml' THEN 1 ELSE 2 END, d.row_id LIMIT 1) WHERE character_id=? AND quest_id=? AND state IN ('AVAILABLE','GIVEN_UP') AND NOT EXISTS(SELECT 1 FROM character_quest_history WHERE character_id=? AND quest_id=?)"
            )) {
            var7.setLong(1, var1);
            var7.setString(2, var3.questId());
            var7.setLong(3, var1);
            var7.setString(4, var3.questId());
            var6 = var7.executeUpdate();
          }

          if (var6 != 0) {
            try (PreparedStatement var20 = var5.prepareStatement("DELETE FROM character_quest_objective WHERE character_id=? AND quest_id=?")) {
              var20.setLong(1, var1);
              var20.setString(2, var3.questId());
              var20.executeUpdate();
            }

            this.insertObjectives(var5, var1, var3.questId(), var4, false);

            try (PreparedStatement var21 = var5.prepareStatement(
                "UPDATE character_quest SET on_notice=1,notice_order=(SELECT COALESCE(MAX(notice_order),-1)+1 FROM character_quest WHERE character_id=? AND on_notice<>0) WHERE character_id=? AND quest_id=? AND (SELECT COUNT(*) FROM character_quest WHERE character_id=? AND on_notice<>0 AND state IN ('ACCEPTED','COMPLETABLE'))<8"
              )) {
              var21.setLong(1, var1);
              var21.setLong(2, var1);
              var21.setString(3, var3.questId());
              var21.setLong(4, var1);
              var21.executeUpdate();
            }
          }

          tx.execute("COMMIT");
          var22 = var6 != 0;
        } catch (Exception var17) {
          try {
            tx.execute("ROLLBACK");
          } catch (Exception suppressed) {
            var17.addSuppressed(suppressed);
          }
          throw var17;
        }
      }

      return var22;
    } catch (Exception var19) {
      throw new IllegalStateException("Accept quest failed", var19);
    }
  }

  private void insertObjectives(Connection var1, long var2, String var4, List<QuestDao.Objective> var5, boolean var6) throws Exception {
    for (QuestDao.Objective var8 : var5) {
      try (PreparedStatement var9 = var1.prepareStatement("INSERT INTO character_quest_objective VALUES(?,?,?,?,?,?,?) "
          + "ON CONFLICT(character_id,quest_id,condition_type,condition_key) DO NOTHING")) {
        var9.setLong(1, var2);
        var9.setString(2, var4);
        var9.setString(3, var8.type());
        var9.setString(4, var8.key());
        var9.setInt(5, var8.required());
        var9.setInt(6, var6 ? 0 : var8.required());
        var9.setString(7, var8.approvedStages());
        var9.executeUpdate();
      }
    }
  }

  public void initializeObjectives(long var1, String var3) {
    QuestDao.Def var4 = this.definition(var3);
    if (var4 != null) {
      List var5 = this.killConditions(var4);

      try {
        try (Connection var6 = this.db.open(); Statement tx = var6.createStatement()) {
          tx.execute("BEGIN IMMEDIATE");

          try {
            String var7 = null;

            try (PreparedStatement var8 = var6.prepareStatement("SELECT state FROM character_quest WHERE character_id=? AND quest_id=?")) {
              var8.setLong(1, var1);
              var8.setString(2, var3);

              try (ResultSet var9 = var8.executeQuery()) {
                if (var9.next()) {
                  var7 = var9.getString(1);
                }
              }
            }

            if ("ACCEPTED".equals(var7) || "COMPLETABLE".equals(var7)) {
              this.insertObjectives(var6, var1, var3, var5, "COMPLETABLE".equals(var7));
            }

            tx.execute("COMMIT");
          } catch (Exception var17) {
            try {
              tx.execute("ROLLBACK");
            } catch (Exception suppressed) {
              var17.addSuppressed(suppressed);
            }
            throw var17;
          }
        }
      } catch (Exception var19) {
        throw new IllegalStateException("Initialize quest objectives failed", var19);
      }
    }
  }

  public QuestDao.Snapshot snapshot(long var1) {
    ArrayList var3 = new ArrayList();
    ArrayList var4 = new ArrayList();
    ArrayList var5 = new ArrayList();
    String var6 = "";

    try {
      QuestDao.Snapshot var53;
      try (Connection var7 = this.db.open(); Statement read = var7.createStatement()) {
        read.execute("BEGIN"); // read-only snapshot: no write reservation

        try (PreparedStatement var8 = var7.prepareStatement(
            "SELECT quest_id,state,on_notice FROM character_quest WHERE character_id=? AND state IN ('ACCEPTED','COMPLETABLE') ORDER BY CASE WHEN EXISTS (SELECT 1 FROM Quest d WHERE d.Id=quest_id AND d.Category='MAIN') THEN 0 ELSE 1 END, COALESCE(notice_order,2147483647),quest_id"
          )) {
          var8.setLong(1, var1);

          try (ResultSet var9 = var8.executeQuery()) {
            while (var9.next()) {
              String var10 = var9.getString(1);
              ArrayList var11 = new ArrayList();

              try (PreparedStatement var12 = var7.prepareStatement(
                  "SELECT condition_type,condition_key,required_count,remaining_count,approved_stages FROM character_quest_objective WHERE character_id=? AND quest_id=? ORDER BY condition_type,condition_key"
                )) {
                var12.setLong(1, var1);
                var12.setString(2, var10);

                try (ResultSet var13 = var12.executeQuery()) {
                  while (var13.next()) {
                    var11.add(new QuestDao.Objective(var13.getString(1), var13.getString(2), var13.getInt(3), var13.getInt(4), var13.getString(5)));
                  }
                }
              }

              ArrayList var59 = new ArrayList();

              try (PreparedStatement var60 = var7.prepareStatement(
                  "SELECT target,MAX(CASE WHEN kind='CLEAR' THEN remaining_count ELSE 0 END),MAX(CASE WHEN kind='ENTER' THEN remaining_count ELSE 0 END) FROM character_quest_counter WHERE character_id=? AND quest_id=? AND remaining_count>0 AND target<>'*' GROUP BY target ORDER BY target"
                )) {
                var60.setLong(1, var1);
                var60.setString(2, var10);

                try (ResultSet var14 = var60.executeQuery()) {
                  while (var14.next()) {
                    var59.add(new QuestDao.StageObjective(var14.getString(1), var14.getInt(2), var14.getInt(3)));
                  }
                }
              }

              var3.add(new QuestDao.Active(var10, var9.getString(2), List.copyOf(var11), List.copyOf(var59)));
              QuestDao.Def var61 = this.definition(var10);
              boolean var62 = var61 != null && "MAIN".equals(var61.category());
              if (var9.getInt(3) != 0 && !var62 && var4.size() < 8) {
                var4.add(var10);
              }

              if (var6.isEmpty()) {
                try (PreparedStatement var15 = var7.prepareStatement("SELECT 1 FROM Quest WHERE Id=? AND Category='MAIN' LIMIT 1")) {
                  var15.setString(1, var10);

                  try (ResultSet var16 = var15.executeQuery()) {
                    if (var16.next()) {
                      var6 = var10;
                    }
                  }
                }
              }
            }
          }
        }

        try (PreparedStatement var50 = var7.prepareStatement(
            "SELECT quest_id,COALESCE(completed_at,submitted_at,archived_at) FROM character_quest_history WHERE character_id=? UNION SELECT quest_id,completed_at FROM character_quest WHERE character_id=? AND state='COMPLETED' ORDER BY quest_id"
          )) {
          var50.setLong(1, var1);
          var50.setLong(2, var1);

          try (ResultSet var54 = var50.executeQuery()) {
            while (var54.next()) {
              String var57 = var54.getString(2);
              Instant var58 = var57 == null ? Instant.EPOCH : LocalDateTime.parse(var57.replace(' ', 'T')).toInstant(ZoneOffset.UTC);
              var5.add(new QuestDao.Completed(var54.getString(1), var58));
            }
          }
        }

        if (var6.isEmpty()) {
          try (PreparedStatement var51 = var7.prepareStatement(
              "SELECT h.quest_id FROM character_quest_history h JOIN quest_rule_definition d ON d.quest_id=h.quest_id WHERE h.character_id=? AND d.category='MAIN' ORDER BY COALESCE(h.completed_at,h.submitted_at,h.archived_at) DESC,h.rowid DESC LIMIT 1"
            )) {
            var51.setLong(1, var1);

            try (ResultSet var55 = var51.executeQuery()) {
              if (var55.next()) {
                var6 = var55.getString(1);
              }
            }
          }
        }

        if (var6.isEmpty()) {
          try (PreparedStatement var52 = var7.prepareStatement(
              "SELECT ci.DefaultQuest FROM game_character ch JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id WHERE ch.id=? AND ci.DefaultQuest IS NOT NULL AND ci.DefaultQuest<>'' AND NOT EXISTS(SELECT 1 FROM character_quest_history h WHERE h.character_id=ch.id AND h.quest_id=ci.DefaultQuest) AND NOT EXISTS(SELECT 1 FROM character_quest q WHERE q.character_id=ch.id AND q.quest_id=ci.DefaultQuest AND q.state='COMPLETED') LIMIT 1"
            )) {
            var52.setLong(1, var1);

            try (ResultSet var56 = var52.executeQuery()) {
              if (var56.next()) {
                var6 = var56.getString(1);
              }
            }
          }
        }

        read.execute("COMMIT");
        var53 = new QuestDao.Snapshot(List.copyOf(var3), List.copyOf(var4), List.copyOf(var5), var6);
      }

      return var53;
    } catch (Exception var49) {
      throw new IllegalStateException("Read quest snapshot failed", var49);
    }
  }

  public void replaceNoticeList(long var1, List<String> var3) {
    if (var3.size() <= 8 && new HashSet(var3).size() == var3.size()) {
      try {
        try (Connection var4 = this.db.open(); Statement tx = var4.createStatement()) {
          tx.execute("BEGIN IMMEDIATE");

          try {
            try (PreparedStatement var5 = var4.prepareStatement("UPDATE character_quest SET on_notice=0,notice_order=NULL WHERE character_id=?")) {
              var5.setLong(1, var1);
              var5.executeUpdate();
            }

            for (int var18 = 0; var18 < var3.size(); var18++) {
              try (PreparedStatement var6 = var4.prepareStatement(
                  "UPDATE character_quest SET on_notice=1,notice_order=? WHERE character_id=? AND quest_id=? AND state IN ('ACCEPTED','COMPLETABLE')"
                )) {
                var6.setInt(1, var18);
                var6.setLong(2, var1);
                var6.setString(3, (String)var3.get(var18));
                if (var6.executeUpdate() != 1) {
                  throw new IllegalArgumentException("Inactive notice quest: " + (String)var3.get(var18));
                }
              }
            }

            tx.execute("COMMIT");
          } catch (Exception var14) {
            try {
              tx.execute("ROLLBACK");
            } catch (Exception suppressed) {
              var14.addSuppressed(suppressed);
            }
            throw var14;
          }
        }
      } catch (IllegalArgumentException var16) {
        throw var16;
      } catch (Exception var17) {
        throw new IllegalStateException("Save quest notices failed", var17);
      }
    } else {
      throw new IllegalArgumentException("Invalid quest notice list");
    }
  }

  public boolean recordKill(long var1, String var3, String var4, String var5) {
    try {
      boolean var21;
      try (Connection var6 = this.db.open(); Statement tx = var6.createStatement()) {
        tx.execute("BEGIN IMMEDIATE");

        try {
          int var7 = 0;

          try (PreparedStatement var8 = var6.prepareStatement(
              "UPDATE character_quest_objective SET remaining_count=remaining_count-1 WHERE character_id=? AND quest_id=? AND condition_type='ID' AND condition_key=? AND remaining_count>0 AND (COALESCE(approved_stages,'')='' OR instr('|' || approved_stages || '|','|' || ? || '|')>0) AND EXISTS(SELECT 1 FROM character_quest q WHERE q.character_id=? AND q.quest_id=? AND q.state='ACCEPTED')"
            )) {
            var8.setLong(1, var1);
            var8.setString(2, var3);
            var8.setString(3, var5);
            var8.setString(4, var4);
            var8.setLong(5, var1);
            var8.setString(6, var3);
            var7 = var8.executeUpdate();
          }

          if (var7 > 0) {
            // A kill can be only one of several simultaneous objectives. Never publish a
            // COMPLETABLE state before the inventory, difficulty and stage predicates agree.
            var rule=QuestRulesDao.find(var6,var3);
            if(rule!=null)QuestRuntimeDao.refresh(var6,var1,rule);
          }

          tx.execute("COMMIT");
          var21 = var7 > 0;
        } catch (Exception var16) {
          try {
            tx.execute("ROLLBACK");
          } catch (Exception suppressed) {
            var16.addSuppressed(suppressed);
          }
          throw var16;
        }
      }

      return var21;
    } catch (Exception var18) {
      throw new IllegalStateException("Record quest kill failed", var18);
    }
  }

  public boolean submit(long var1, String var3) {
    try {
      boolean var21;
      try (Connection var4 = this.db.open(); Statement tx = var4.createStatement()) {
        tx.execute("BEGIN IMMEDIATE");

        try {
          int var5;
          try (PreparedStatement var6 = var4.prepareStatement(
              "INSERT OR IGNORE INTO character_quest_history(character_id,quest_id,state,accepted_at,completed_at,submitted_at,source,quest_type) SELECT character_id,quest_id,'COMPLETED',accepted_at,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,'quest-submit-0x0138',(SELECT z.zh FROM Quest d LEFT JOIN quest_category_zh z ON z.category=d.Category WHERE d.Id=quest_id ORDER BY CASE WHEN d.src_file='Quest/Quest_CN.xml' THEN 0 WHEN d.src_file='Quest/Quest.xml' THEN 1 ELSE 2 END, d.row_id LIMIT 1) FROM character_quest WHERE character_id=? AND quest_id=? AND state='COMPLETABLE' AND EXISTS(SELECT 1 FROM character_quest_objective o WHERE o.character_id=? AND o.quest_id=?) AND NOT EXISTS(SELECT 1 FROM character_quest_objective o WHERE o.character_id=? AND o.quest_id=? AND o.remaining_count<>0)"
            )) {
            var6.setLong(1, var1);
            var6.setString(2, var3);
            var6.setLong(3, var1);
            var6.setString(4, var3);
            var6.setLong(5, var1);
            var6.setString(6, var3);
            var5 = var6.executeUpdate();
          }

          if (var5 > 0) {
            try (PreparedStatement var19 = var4.prepareStatement("DELETE FROM character_quest_objective WHERE character_id=? AND quest_id=?")) {
              var19.setLong(1, var1);
              var19.setString(2, var3);
              var19.executeUpdate();
            }

            try (PreparedStatement var20 = var4.prepareStatement("DELETE FROM character_quest WHERE character_id=? AND quest_id=? AND state='COMPLETABLE'")) {
              var20.setLong(1, var1);
              var20.setString(2, var3);
              var20.executeUpdate();
            }
          }

          tx.execute("COMMIT");
          var21 = var5 > 0;
        } catch (Exception var16) {
          try {
            tx.execute("ROLLBACK");
          } catch (Exception suppressed) {
            var16.addSuppressed(suppressed);
          }
          throw var16;
        }
      }

      return var21;
    } catch (Exception var18) {
      throw new IllegalStateException("Submit quest failed", var18);
    }
  }

  public static record AcceptCondition(Integer minLevel, Integer maxLevel, String preceding) {
  }

  public static record Active(String questId, String state, List<QuestDao.Objective> objectives, List<QuestDao.StageObjective> stages) {
    public Active(String var1, String var2, List<QuestDao.Objective> var3) {
      this(var1, var2, var3, List.of());
    }
  }

  public static record Completed(String questId, Instant completedAt) {
  }

  public static record Def(
    String questId, String acceptNpc, String completeNpc, String stageIds, long rowId, String category, String minimumDifficulty, String classes
  ) {
  }

  public static record Objective(String type, String key, int required, int remaining, String approvedStages) {
  }

  public static record Segment(int lo, int hi) {
  }

  public static record Snapshot(List<QuestDao.Active> active, List<String> notices, List<QuestDao.Completed> completed, String mainQuestId) {
    public List<QuestDao.State> states() {
      return this.active.stream().map(var0 -> new QuestDao.State(var0.questId(), var0.state())).toList();
    }
  }

  public static record StageObjective(String stage, int clear, int enter) {
  }

  public static record State(String questId, String state) {
  }
}
