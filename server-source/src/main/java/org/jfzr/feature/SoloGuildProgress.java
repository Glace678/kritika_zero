// 【模块职责】同步本地公会经验成长并读取公会外观目录。
// 【上游入口与下游输出】FeatureSchema 安装；由 character_fatigue 和成员关系推进 p3_guild_xp。
// 【线程模型与不变量】经验基于实际差额和成员映射；同角色重复唤醒不应额外增长。
// 【安全修改指南（供人类与轻量 AI 阅读）】改触发器测重复增量、成员退出和他会公会隔离。

package org.jfzr.feature;

import java.sql.*;
import java.util.*;
import org.jfzr.data.Database;

/** Guild points come only from committed daily login receipts or real fatigue spending. */
public final class SoloGuildProgress {
  private SoloGuildProgress() {}

  private static final Map<Database, AppearanceCatalog> CATALOGS =
      Collections.synchronizedMap(new WeakHashMap<>());

  public static AppearanceCatalog catalog(Database database) {
    return CATALOGS.get(database);
  }

  /** Attach the same authored rule catalogue without replaying migrations or writes. */
  public static void attachSnapshotCatalog(Database database, java.nio.file.Path root)
      throws Exception {
    if (!database.isReadOnlySnapshot()) {
      throw new IllegalArgumentException("Expected a stopped read-only database");
    }
    var rules = AppearanceCatalog.load(root);
    try (var connection = database.open();
        var statement = connection.createStatement();
        var rows = statement.executeQuery("SELECT fatigue,sp,skill FROM p3_guild_rule WHERE id=1")) {
      if (!rows.next() || rows.getInt(1) != rules.fatigueXp || rows.getInt(2) != rules.spPerLevel
          || !rules.soloPassive.equals(rows.getString(3)) || rows.next()) {
        throw new IllegalStateException("Snapshot does not have the matching catalog rules");
      }
    }
    CATALOGS.put(database, rules);
  }

  static void schema(Connection connection) throws SQLException {
    try (var statement = connection.createStatement()) {
      statement.execute(
          "CREATE TABLE IF NOT EXISTS p3_guild_rule(id INTEGER PRIMARY KEY CHECK(id=1),fatigue"
              + " INTEGER NOT NULL,sp INTEGER NOT NULL,skill TEXT NOT NULL)");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS p3_guild_level(level INTEGER PRIMARY KEY,threshold INTEGER"
              + " NOT NULL UNIQUE)");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS p3_guild_xp(gid INTEGER PRIMARY KEY REFERENCES game_guild(id)"
              + " ON DELETE CASCADE,xp INTEGER NOT NULL CHECK(xp BETWEEN 0 AND 2147483647))");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS p3_guild_attendance(cid INTEGER NOT NULL REFERENCES"
              + " game_character(id) ON DELETE CASCADE, day TEXT NOT NULL,PRIMARY KEY(cid,day))");
      String body =
          " INSERT INTO p3_guild_xp(gid,xp) SELECT g.id, (@DELTA@)*r.fatigue FROM guild_member m"
              + " JOIN game_guild g ON g.id=m.guild_id CROSS JOIN p3_guild_rule r WHERE"
              + " m.character_id=NEW.character_id AND g.novice=0 AND (@DELTA@)>0 ON CONFLICT(gid)"
              + " DO UPDATE SET xp=min(2147483647,xp+excluded.xp); END";
      statement.execute(
          "CREATE TRIGGER IF NOT EXISTS p3_guild_fatigue_i AFTER INSERT ON character_fatigue BEGIN"
              + body.replace("@DELTA@", "NEW.base_spent+NEW.membership_spent"));
      statement.execute(
          "CREATE TRIGGER IF NOT EXISTS p3_guild_fatigue_u AFTER UPDATE OF"
              + " business_day,base_spent,membership_spent ON character_fatigue BEGIN"
              + body.replace(
                  "@DELTA@",
                  "NEW.base_spent+NEW.membership_spent-CASE WHEN NEW.business_day=OLD.business_day"
                      + " THEN OLD.base_spent+OLD.membership_spent ELSE 0 END"));
      for (String op : List.of("INSERT", "UPDATE OF xp")) {
        statement.execute(
            "CREATE TRIGGER IF NOT EXISTS p3_guild_level_"
                + op.charAt(0)
                + " AFTER "
                + op
                + " ON p3_guild_xp BEGIN UPDATE game_guild SET level=max(level,coalesce((SELECT"
                + " max(level) FROM p3_guild_level WHERE threshold<=NEW.xp),1)) WHERE id=NEW.gid;"
                + " END");
      }
    }
  }

  static void configure(Database database, AppearanceCatalog rules) throws SQLException {
    try (var connection = database.open();
        var tx = new WriteTxn(connection)) {
      boolean changed = !matchesGuildRule(connection, rules);
      if (changed) {
        saveGuildRules(connection, rules);
      }
      if (!matchesGuildThresholds(connection, rules.thresholds)) {
        saveGuildThresholds(connection, rules.thresholds);
        changed = true;
      }
      if (changed && !(matchesGuildRule(connection, rules)
          && matchesGuildThresholds(connection, rules.thresholds))) {
        throw new SQLException("Guild catalog readback differs");
      }
      tx.commit();
      CATALOGS.put(database, rules);
    }
  }

  private static boolean matchesGuildRule(Connection connection, AppearanceCatalog rules)
      throws SQLException {
    String sql = "SELECT 1 FROM p3_guild_rule WHERE id=1 AND fatigue=? AND sp=? AND skill=?";
    try (var query = connection.prepareStatement(sql)) {
      query.setInt(1, rules.fatigueXp);
      query.setInt(2, rules.spPerLevel);
      query.setString(3, rules.soloPassive);
      try (var row = query.executeQuery()) {
        return row.next();
      }
    }
  }

  private static boolean matchesGuildThresholds(Connection connection, List<Integer> thresholds)
      throws SQLException {
    String sql = "SELECT level,threshold FROM p3_guild_level WHERE level BETWEEN 1 AND ? "
        + "AND typeof(threshold)='integer' ORDER BY level";
    try (var query = connection.prepareStatement(sql)) {
      query.setInt(1, thresholds.size());
      try (var rows = query.executeQuery()) {
        return matchesGuildRows(rows, thresholds);
      }
    }
  }

  private static boolean matchesGuildRows(ResultSet rows, List<Integer> thresholds) throws SQLException {
    for (int i = 0; i < thresholds.size(); i++) {
      if (!rows.next() || rows.getInt(1) != i + 1 || rows.getLong(2) != thresholds.get(i)) {
        return false;
      }
    }
    return !rows.next();
  }

  private static void saveGuildRules(Connection connection, AppearanceCatalog rules) throws SQLException {
    try (var insert = connection.prepareStatement(
        "INSERT INTO p3_guild_rule VALUES(1,?,?,?) ON CONFLICT(id) DO UPDATE SET"
            + " fatigue=excluded.fatigue,sp=excluded.sp,skill=excluded.skill")) {
      insert.setInt(1, rules.fatigueXp);
      insert.setInt(2, rules.spPerLevel);
      insert.setString(3, rules.soloPassive);
      if (insert.executeUpdate() != 1) {
        throw new SQLException("Guild rule was not saved");
      }
    }
  }

  private static void saveGuildThresholds(Connection connection, List<Integer> thresholds)
      throws SQLException {
    try (var insert = connection.prepareStatement(
        "INSERT INTO p3_guild_level VALUES(?,?) ON CONFLICT(level) DO UPDATE SET"
            + " threshold=excluded.threshold")) {
      for (int i = 0; i < thresholds.size(); i++) {
        insert.setInt(1, i + 1);
        insert.setInt(2, thresholds.get(i));
        if (insert.executeUpdate() != 1) {
          throw new SQLException("Guild level threshold was not saved");
        }
      }
    }
  }

  public static void attend(Database database, long cid) {
    var rules = catalog(database);
    if (rules == null || !database.solo().enabled()) {
      return;
    }

    try (var connection = database.open();
        var findGuildMember =
            connection.prepareStatement(
                "SELECT 1 FROM guild_member m JOIN game_guild g ON g.id=m.guild_id AND g.novice=0"
                    + " WHERE m.character_id=? AND NOT EXISTS(SELECT 1 FROM p3_guild_attendance"
                    + " WHERE cid=m.character_id AND day=date('now'))")) {
      findGuildMember.setLong(1, cid);
      try (var rs = findGuildMember.executeQuery()) {
        if (!rs.next()) {
          return;
        }
      }
    } catch (SQLException ex) {
      throw new IllegalStateException("Guild eligibility", ex);
    }
    try (var currentConnection = database.open();
        var tx = new WriteTxn(currentConnection);
        var insertP =
            currentConnection.prepareStatement(
                "INSERT OR IGNORE INTO p3_guild_attendance(cid,day) SELECT ?,date('now') WHERE"
                    + " EXISTS(SELECT 1 FROM guild_member m JOIN game_guild g ON g.id=m.guild_id"
                    + " WHERE m.character_id=? AND g.novice=0)")) {
      insertP.setLong(1, cid);
      insertP.setLong(2, cid);
      if (insertP.executeUpdate() == 1) {
        addAttendanceXp(currentConnection, cid, rules.loginXp);
      }
      tx.commit();
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Guild attendance", sqlFailure);
    }
  }

  private static void addAttendanceXp(Connection connection, long character, int xp) throws SQLException {
    try (var insert = connection.prepareStatement(
        "INSERT INTO p3_guild_xp SELECT guild_id,? FROM guild_member WHERE character_id=?"
            + " ON CONFLICT(gid) DO UPDATE SET xp=min(2147483647,xp+excluded.xp)")) {
      insert.setInt(1, xp);
      insert.setLong(2, character);
      if (insert.executeUpdate() != 1) {
        throw new SQLException("Daily guild attendance XP was not saved");
      }
    }
  }

  public record Progress(int xp, String skill, int rank, int spent) {
    public List<?> wire() {
      return rank == 0 ? List.of() : List.of(Map.of("Value", Map.of("Id", skill, "Level", rank)));
    }
  }

  public static Progress get(Database database, long oid) {
    if (oid <= 0 || catalog(database) == null || !database.solo().enabled()) {
      return new Progress(0, "", 0, 0);
    }

    try (var connection = database.open();
        var findGameGuild =
            connection.prepareStatement(
                "SELECT"
                    + " coalesce(x.xp,0),r.skill,g.level,r.sp,k.SkillDetailInfo_MaxLevel,"
                    + "k.SkillDetailInfo_SpToLearn"
                    + " FROM game_guild g CROSS JOIN p3_guild_rule r JOIN Skill k ON"
                    + " k.src_file='Skill/Guild.xml' AND k.Id=r.skill LEFT JOIN p3_guild_xp x ON"
                    + " x.gid=g.id WHERE g.id=? AND g.novice=0")) {
      findGameGuild.setLong(1, oid);
      try (var rs = findGameGuild.executeQuery()) {
        if (!rs.next()) {
          return new Progress(0, "", 0, 0);
        }
        int cost = rs.getInt(6),
            rank =
                cost > 0
                    ? Math.min(
                        rs.getInt(5),
                        Math.multiplyExact(Math.max(0, rs.getInt(3) - 1), rs.getInt(4)) / cost)
                    : 0;
        return new Progress(rs.getInt(1), rs.getString(2), rank, rank * cost);
      }
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Guild progress", sqlFailure);
    }
  }

  private static Map<String, Double> rankedGuildBonuses(
      Connection connection, Progress currentProgress) throws SQLException {
    var result = new TreeMap<String, Double>();
    try (var findSkill =
        connection.prepareStatement(
            "SELECT t.SkillLevelRange,v.Id,v.IncreaseType,v.Value FROM Skill k JOIN"
                + " IncreaseStatusInfo t ON t._parent_table='Skill' AND"
                + " t._parent_row_id=CAST(k.row_id AS TEXT) JOIN IncreaseStatus v ON"
                + " v._parent_table='IncreaseStatusInfo' AND v._parent_row_id=CAST(t.row_id AS"
                + " TEXT) WHERE k.src_file='Skill/Guild.xml' AND k.Id=?")) {
      findSkill.setString(1, currentProgress.skill);
      try (var currentRows = findSkill.executeQuery()) {
        while (currentRows.next()) {
          mergeGuildBonus(currentRows, currentProgress.rank, result);
        }
      }
    }
    return Map.copyOf(result);
  }

  private static void mergeGuildBonus(ResultSet row, int rank, Map<String, Double> result)
      throws SQLException {
    String[] bounds = row.getString(1).replace("(", "").replace(")", "").split(",");
    if (rank >= Integer.parseInt(bounds[0].trim())
        && rank <= Integer.parseInt(bounds[1].trim()) && "ADD".equals(row.getString(3))) {
      result.merge(row.getString(2), row.getDouble(4), Double::sum);
    }
  }

  public static Map<String, Double> bonuses(Database database, long cid) {
    if (catalog(database) == null || !database.solo().enabled()) {
      return Map.of();
    }

    try (var connection = database.open();
        var findGuildMember =
            connection.prepareStatement("SELECT guild_id FROM guild_member WHERE character_id=?")) {
      findGuildMember.setLong(1, cid);
      long gid;
      try (var rows = findGuildMember.executeQuery()) {
        if (!rows.next()) {
          return Map.of();
        }
        gid = rows.getLong(1);
      }
      var currentProgress = get(database, gid);
      if (currentProgress.rank == 0) {
        return Map.of();
      }
      return rankedGuildBonuses(connection, currentProgress);
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Guild panel", sqlFailure);
    }
  }
}
