// 【模块职责】同步本地公会经验成长并读取公会外观目录。
// 【上游入口与下游输出】FeatureSchema 安装；由 character_fatigue 和成员关系推进 p3_guild_xp。
// 【线程模型与不变量】经验基于实际差额和成员映射；同角色重复唤醒不应额外增长。
// 【安全修改指南（供人类与轻量 AI 阅读）】改触发器测重复增量、成员退出和他会公会隔离。

package org.jfzr.feature;

import java.sql.*;
import java.time.LocalDate;
import java.util.*;
import org.jfzr.data.Database;

/** Guild points come only from committed daily login receipts or real fatigue spending. */
public final class SoloGuildProgress {
  private SoloGuildProgress() {}

  private static final String TABLE_ACCOUNT_ATTENDANCE = "p3_guild_account_attendance";
  private static final String DDL_ACCOUNT_ATTENDANCE =
      "CREATE TABLE IF NOT EXISTS "
          + TABLE_ACCOUNT_ATTENDANCE
          + "(account_id INTEGER NOT NULL,guild_id INTEGER NOT NULL,day TEXT NOT NULL,"
          + "PRIMARY KEY(account_id,guild_id,day))";

  private record AttendanceAccountTarget(long accountId, long guildId) {}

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
      statement.execute(DDL_ACCOUNT_ATTENDANCE);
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
      saveGuildRules(connection, rules);
      saveGuildThresholds(connection, rules.thresholds);
      tx.commit();
      CATALOGS.put(database, rules);
    }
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
    attend(database, cid, DailyGrants.businessDay());
  }

  public static void attend(Database database, long cid, LocalDate businessDay) {
    String dayKey = Objects.requireNonNull(businessDay, "businessDay").toString();
    if (database == null || cid <= 0L) {
      return;
    }
    var rules = catalog(database);
    if (rules == null || !database.solo().enabled()) {
      return;
    }

    boolean hasAccountId;
    boolean hasDeleteAt;
    try (var connection = database.open()) {
      hasAccountId = hasCharacterColumn(connection, "account_id");
      hasDeleteAt = hasAccountId && hasCharacterColumn(connection, "delete_at");
      if (hasAccountId) {
        ensureAccountAttendanceSchema(connection);
        if (!isEligibleForAccountAttendance(connection, cid, dayKey, hasDeleteAt)) {
          return;
        }
      } else if (!isEligibleForLegacyAttendance(connection, cid, dayKey)) {
        return;
      }
    } catch (SQLException ex) {
      throw new IllegalStateException("Guild eligibility", ex);
    }

    if (hasAccountId) {
      commitAccountAttendance(database, cid, dayKey, hasDeleteAt, rules.loginXp);
    } else {
      commitLegacyAttendance(database, cid, dayKey, rules.loginXp);
    }
  }

  private static void ensureAccountAttendanceSchema(Connection connection) throws SQLException {
    if (org.jfzr.data.dao.GuildDao.hasTable(connection, TABLE_ACCOUNT_ATTENDANCE)) {
      return;
    }
    try (var statement = connection.createStatement()) {
      statement.execute(DDL_ACCOUNT_ATTENDANCE);
    }
  }

  private static boolean hasCharacterColumn(Connection connection, String column)
      throws SQLException {
    try (Statement stmt = connection.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(game_character)")) {
      while (rs.next()) {
        if (column.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }

  private static boolean isEligibleForAccountAttendance(
      Connection connection, long cid, String dayKey, boolean hasDeleteAt) throws SQLException {
    String deleteFilter = hasDeleteAt ? " AND ch.delete_at IS NULL" : "";
    String sql =
        "SELECT 1 FROM game_character ch JOIN guild_member m ON m.character_id=ch.id"
            + " JOIN game_guild g ON g.id=m.guild_id AND g.novice=0"
            + " WHERE ch.id=?" + deleteFilter + " AND ch.account_id>0"
            + " AND NOT EXISTS(SELECT 1 FROM " + TABLE_ACCOUNT_ATTENDANCE
            + " WHERE account_id=ch.account_id AND guild_id=m.guild_id AND day=?)";
    try (var findGuildMember = connection.prepareStatement(sql)) {
      findGuildMember.setLong(1, cid);
      findGuildMember.setString(2, dayKey);
      try (var rs = findGuildMember.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean isEligibleForLegacyAttendance(
      Connection connection, long cid, String dayKey) throws SQLException {
    String sql =
        "SELECT 1 FROM guild_member m JOIN game_guild g ON g.id=m.guild_id AND g.novice=0"
            + " WHERE m.character_id=? AND NOT EXISTS(SELECT 1 FROM p3_guild_attendance"
            + " WHERE cid=m.character_id AND day=?)";
    try (var findGuildMember = connection.prepareStatement(sql)) {
      findGuildMember.setLong(1, cid);
      findGuildMember.setString(2, dayKey);
      try (var rs = findGuildMember.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static AttendanceAccountTarget loadEligibleAccountTarget(
      Connection connection, long cid, boolean hasDeleteAt) throws SQLException {
    String deleteFilter = hasDeleteAt ? " AND ch.delete_at IS NULL" : "";
    String sql =
        "SELECT ch.account_id, m.guild_id FROM game_character ch"
            + " JOIN guild_member m ON m.character_id=ch.id"
            + " JOIN game_guild g ON g.id=m.guild_id AND g.novice=0"
            + " WHERE ch.id=?" + deleteFilter + " AND ch.account_id>0 LIMIT 1";
    try (var ps = connection.prepareStatement(sql)) {
      ps.setLong(1, cid);
      try (var rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new AttendanceAccountTarget(rs.getLong(1), rs.getLong(2));
      }
    }
  }

  private static void commitAccountAttendance(
      Database database, long cid, String dayKey, boolean hasDeleteAt, int loginXp) {
    try (var currentConnection = database.open();
        var tx = new WriteTxn(currentConnection)) {
      AttendanceAccountTarget target =
          loadEligibleAccountTarget(currentConnection, cid, hasDeleteAt);
      if (target == null) {
        return;
      }
      if (insertAccountAttendance(currentConnection, target, dayKey)) {
        syncLegacyAttendanceIfPresent(currentConnection, cid, dayKey);
        addAttendanceXp(currentConnection, cid, loginXp);
      }
      tx.commit();
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Guild attendance", sqlFailure);
    }
  }

  private static boolean insertAccountAttendance(
      Connection connection, AttendanceAccountTarget target, String dayKey) throws SQLException {
    String sql =
        "INSERT OR IGNORE INTO " + TABLE_ACCOUNT_ATTENDANCE
            + "(account_id,guild_id,day) VALUES(?,?,?)";
    try (var insert = connection.prepareStatement(sql)) {
      insert.setLong(1, target.accountId());
      insert.setLong(2, target.guildId());
      insert.setString(3, dayKey);
      return insert.executeUpdate() == 1;
    }
  }

  private static void syncLegacyAttendanceIfPresent(
      Connection connection, long cid, String dayKey) throws SQLException {
    if (!org.jfzr.data.dao.GuildDao.hasTable(connection, "p3_guild_attendance")) {
      return;
    }
    try (var insert =
        connection.prepareStatement("INSERT OR IGNORE INTO p3_guild_attendance(cid,day) VALUES(?,?)")) {
      insert.setLong(1, cid);
      insert.setString(2, dayKey);
      insert.executeUpdate();
    }
  }

  private static void commitLegacyAttendance(
      Database database, long cid, String dayKey, int loginXp) {
    try (var currentConnection = database.open();
        var tx = new WriteTxn(currentConnection);
        var insertP =
            currentConnection.prepareStatement(
                "INSERT OR IGNORE INTO p3_guild_attendance(cid,day) SELECT ?,? WHERE"
                    + " EXISTS(SELECT 1 FROM guild_member m JOIN game_guild g ON g.id=m.guild_id"
                    + " WHERE m.character_id=? AND g.novice=0)")) {
      insertP.setLong(1, cid);
      insertP.setString(2, dayKey);
      insertP.setLong(3, cid);
      if (insertP.executeUpdate() == 1) {
        addAttendanceXp(currentConnection, cid, loginXp);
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
        int cost = rs.getInt(6);
        int rank =
            cost > 0
                ? Math.max(
                    0,
                    Math.min(
                        rs.getInt(5),
                        Math.multiplyExact(Math.max(0, rs.getInt(3) - 1), rs.getInt(4)) / cost))
                : 0;
        return new Progress(rs.getInt(1), rs.getString(2), rank, Math.multiplyExact(rank, cost));
      }
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Guild progress", sqlFailure);
    }
  }

  private static final String GUILD_SKILL_BONUS_SQL =
      "SELECT t.SkillLevelRange,v.Id,v.IncreaseType,v.Value FROM Skill k JOIN"
          + " IncreaseStatusInfo t ON t._parent_table='Skill' AND"
          + " t._parent_row_id=CAST(k.row_id AS TEXT) JOIN IncreaseStatus v ON"
          + " v._parent_table='IncreaseStatusInfo' AND v._parent_row_id=CAST(t.row_id AS"
          + " TEXT) WHERE k.src_file='Skill/Guild.xml' AND k.Id=?";

  private static boolean hasBonusTables(Connection connection) throws SQLException {
    return org.jfzr.data.dao.GuildDao.hasTable(connection, "Skill")
        && org.jfzr.data.dao.GuildDao.hasTable(connection, "IncreaseStatusInfo")
        && org.jfzr.data.dao.GuildDao.hasTable(connection, "IncreaseStatus");
  }

  private static Map<String, Double> rankedGuildBonuses(
      Connection connection, Progress currentProgress) throws SQLException {
    if (!hasBonusTables(connection)) {
      return Map.of();
    }
    var result = new TreeMap<String, Double>();
    try (var findSkill = connection.prepareStatement(GUILD_SKILL_BONUS_SQL)) {
      appendSkillBonuses(findSkill, currentProgress.skill, currentProgress.rank, result);
    }
    return Map.copyOf(result);
  }

  private static Map<String, Double> activeSkillBonuses(
      Connection connection, List<org.jfzr.data.dao.GuildDao.SkillStateRow> rows, long nowMs)
      throws SQLException {
    List<org.jfzr.data.dao.GuildDao.SkillStateRow> active = new ArrayList<>();
    for (var row : rows) {
      if (row.level() > 0 && row.buffActive() && row.expirationTimeMs() > nowMs) {
        active.add(row);
      }
    }
    if (active.isEmpty() || !hasBonusTables(connection)) {
      return Map.of();
    }
    var result = new TreeMap<String, Double>();
    try (var findSkill = connection.prepareStatement(GUILD_SKILL_BONUS_SQL)) {
      for (var row : active) {
        appendSkillBonuses(findSkill, row.skillId(), row.level(), result);
      }
    }
    return Map.copyOf(result);
  }

  private static void appendSkillBonuses(
      Connection connection, String skillId, int rank, Map<String, Double> result)
      throws SQLException {
    try (var findSkill =
        connection.prepareStatement(
            "SELECT t.SkillLevelRange,v.Id,v.IncreaseType,v.Value FROM Skill k JOIN"
                + " IncreaseStatusInfo t ON t._parent_table='Skill' AND"
                + " t._parent_row_id=CAST(k.row_id AS TEXT) JOIN IncreaseStatus v ON"
                + " v._parent_table='IncreaseStatusInfo' AND v._parent_row_id=CAST(t.row_id AS"
                + " TEXT) WHERE k.src_file='Skill/Guild.xml' AND k.Id=?")) {
      findSkill.setString(1, skillId);
      try (var currentRows = findSkill.executeQuery()) {
        while (currentRows.next()) {
          mergeGuildBonus(currentRows, rank, result);
        }
      }
    }
  }

  private static void appendSkillBonuses(
      PreparedStatement findSkill, String skillId, int rank, Map<String, Double> result)
      throws SQLException {
    findSkill.setString(1, skillId);
    try (var currentRows = findSkill.executeQuery()) {
      while (currentRows.next()) {
        mergeGuildBonus(currentRows, rank, result);
      }
    }
  }

  private static void mergeGuildBonus(ResultSet row, int rank, Map<String, Double> result)
      throws SQLException {
    if (!"ADD".equals(row.getString(3)) || !matchesSkillLevelRange(row.getString(1), rank)) {
      return;
    }
    String statId = row.getString(2);
    if (statId != null && !statId.isBlank()) {
      result.merge(statId, row.getDouble(4), Double::sum);
    }
  }

  private static boolean matchesSkillLevelRange(String range, int rank) {
    if (range == null || range.isBlank()) {
      return false;
    }
    String[] bounds = range.replace("(", "").replace(")", "").split(",");
    if (bounds.length != 2) {
      return false;
    }
    Integer min = parseIntStrict(bounds[0].trim());
    Integer max = parseIntStrict(bounds[1].trim());
    return min != null && max != null && rank >= min && rank <= max;
  }

  private static Integer parseIntStrict(String text) {
    if (text.isEmpty() || text.length() > 11 || !text.matches("-?\\d+")) {
      return null;
    }
    long parsed = Long.parseLong(text);
    return parsed >= Integer.MIN_VALUE && parsed <= Integer.MAX_VALUE ? (int) parsed : null;
  }

  private static long findFormalGuildId(Connection connection, long cid) throws SQLException {
    if (!org.jfzr.data.dao.GuildDao.hasTable(connection, "guild_member")
        || !org.jfzr.data.dao.GuildDao.hasTable(connection, "game_guild")) {
      return 0L;
    }
    String sql =
        "SELECT m.guild_id FROM guild_member m JOIN game_guild g ON g.id=m.guild_id"
            + " WHERE m.character_id=? AND g.novice=0 LIMIT 1";
    try (var findGuildMember = connection.prepareStatement(sql)) {
      findGuildMember.setLong(1, cid);
      try (var rows = findGuildMember.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  public static Map<String, Double> bonuses(Database database, long cid) {
    return bonuses(database, cid, System.currentTimeMillis());
  }

  public static Map<String, Double> bonuses(Database database, long cid, long nowMs) {
    if (database == null || cid <= 0L) {
      return Map.of();
    }

    try (var connection = database.open()) {
      if (!org.jfzr.data.dao.GuildDao.hasTable(connection, "guild_member")) {
        return Map.of();
      }
      long gid;
      try (var findGuildMember =
          connection.prepareStatement("SELECT guild_id FROM guild_member WHERE character_id=?")) {
        findGuildMember.setLong(1, cid);
        try (var rows = findGuildMember.executeQuery()) {
          if (!rows.next()) {
            return Map.of();
          }
          gid = rows.getLong(1);
        }
      }
      List<org.jfzr.data.dao.GuildDao.SkillStateRow> skillStates =
          org.jfzr.data.dao.GuildDao.readSkillStates(connection, gid);
      if (skillStates != null) {
        return activeSkillStateBonuses(connection, skillStates, nowMs);
      }
      if (catalog(database) == null || !database.solo().enabled()) {
        return Map.of();
      }
      var currentProgress = get(database, gid);
      if (currentProgress.rank == 0) {
        return Map.of();
      }
      var rows = org.jfzr.data.dao.GuildDao.readSkillStates(connection, gid);
      if (rows != null) {
        return activeSkillBonuses(connection, rows, nowMs);
      }
      if (catalog(database) == null || !database.solo().enabled()) {
        return Map.of();
      }
      return currentProgress.rank == 0
          ? Map.of()
          : rankedGuildBonuses(connection, currentProgress);
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Guild panel", sqlFailure);
    }
  }

  private static Map<String, Double> activeSkillStateBonuses(
      Connection connection, List<org.jfzr.data.dao.GuildDao.SkillStateRow> rows, long nowMs)
      throws SQLException {
    if (!org.jfzr.data.dao.GuildDao.hasTable(connection, "Skill")
        || !org.jfzr.data.dao.GuildDao.hasTable(connection, "IncreaseStatusInfo")
        || !org.jfzr.data.dao.GuildDao.hasTable(connection, "IncreaseStatus")) {
      return Map.of();
    }
    var result = new TreeMap<String, Double>();
    for (var row : rows) {
      boolean active = row.level() > 0 && row.buffActive()
          && (row.expirationTimeMs() == 0L || row.expirationTimeMs() > nowMs);
      if (active) {
        appendSkillBonuses(connection, row.skillId(), row.level(), result);
      }
    }
    return Map.copyOf(result);
  }

  public record SkillSnapshot(
      int xp, List<Map<String, Object>> skills, int usedSp,
      long skillExpirationTimeMs, List<Map<String, Object>> buffs) {}

  private record SkillSpec(int maxLevel, int spToLearn, int minGuildLevel, int learnInterval) {}

  public static SkillSnapshot skillSnapshot(Database database, long oid, long nowMs) {
    Progress fallback = get(database, oid);
    if (oid <= 0L) {
      return new SkillSnapshot(fallback.xp(), List.of(), 0, 0L, List.of());
    }
    try (Connection conn = database.open()) {
      List<org.jfzr.data.dao.GuildDao.SkillStateRow> rows =
          org.jfzr.data.dao.GuildDao.readSkillStates(conn, oid);
      if (rows == null) {
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> wire = (List<Map<String, Object>>) fallback.wire();
        return new SkillSnapshot(fallback.xp(), wire, fallback.spent(), 0L, List.of());
      }
      return buildSkillSnapshot(fallback.xp(), rows, nowMs);
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Guild skill snapshot", sqlFailure);
    }
  }

  private static SkillSnapshot buildSkillSnapshot(
      int xp, List<org.jfzr.data.dao.GuildDao.SkillStateRow> rows, long nowMs) {
    List<Map<String, Object>> skills = new ArrayList<>();
    List<Map<String, Object>> buffs = new ArrayList<>();
    int usedSp = 0;
    long maxExpMs = 0L;
    for (var row : rows) {
      if (row.level() <= 0) {
        continue;
      }
      skills.add(Map.of("Value", Map.of("Id", row.skillId(), "Level", row.level())));
      usedSp += Math.max(0, row.spCost());
      if (row.buffActive() && row.expirationTimeMs() > nowMs) {
        maxExpMs = Math.max(maxExpMs, row.expirationTimeMs());
        long appleMicros = toAppleMicros(row.expirationTimeMs());
        buffs.add(Map.of(
            "Key", org.jfzr.protocol.OpcodeHash.hash(row.skillId()),
            "Value", Map.of("Level", (long) row.level(), "ExpirationDate", appleMicros)));
      }
    }
    return new SkillSnapshot(xp, List.copyOf(skills), usedSp, maxExpMs, List.copyOf(buffs));
  }

  public static long toAppleMicros(long epochMs) {
    if (epochMs <= 0L) {
      return 0L;
    }
    var utc = java.time.LocalDateTime.ofInstant(
        java.time.Instant.ofEpochMilli(epochMs), java.time.ZoneOffset.UTC);
    return org.jfzr.protocol.LoginProtocolCodec.appleMicroseconds(utc);
  }

  public static org.jfzr.data.dao.GuildDao.SkillLifecycleResult learnSkill(
      Connection conn, long characterId, String requestedGuildId, String skillId, long nowMs)
      throws SQLException {
    var actor = org.jfzr.data.dao.GuildDao.loadOfficerGuild(conn, characterId, requestedGuildId);
    if (actor == null || skillId == null || skillId.isBlank()) {
      return failLifecycle(actor);
    }
    SkillSpec spec = loadSkillSpec(conn, skillId);
    if (spec == null) {
      return new org.jfzr.data.dao.GuildDao.SkillLifecycleResult(2, actor.id(), actor.playerName(), 0L);
    }
    var current = loadSingleSkill(conn, actor.oid(), skillId);
    int nextLevel = (current == null ? 0 : current.level()) + 1;
    int reqGuildLv = Math.max(1, spec.minGuildLevel()) + (nextLevel - 1) * Math.max(0, spec.learnInterval());
    if (nextLevel > spec.maxLevel() || actor.level() < reqGuildLv) {
      return new org.jfzr.data.dao.GuildDao.SkillLifecycleResult(3, actor.id(), actor.playerName(), 0L);
    }
    int stepCost = Math.max(1, spec.spToLearn());
    if (Math.addExact(sumUsedSp(conn, actor.oid()), stepCost) > totalGuildSp(conn, actor.level())) {
      return new org.jfzr.data.dao.GuildDao.SkillLifecycleResult(4, actor.id(), actor.playerName(), 0L);
    }
    long baseExp = current == null ? 0L : current.expirationTimeMs();
    long nextExp = baseExp > nowMs ? baseExp : nowMs + org.jfzr.data.dao.GuildDao.skillDurationMs(conn);
    int nextSpCost = Math.addExact(current == null ? 0 : current.spCost(), stepCost);
    upsertSkillState(conn, actor.oid(), skillId, nextLevel, nextSpCost, nextExp, 1, nowMs);
    return new org.jfzr.data.dao.GuildDao.SkillLifecycleResult(0, actor.id(), actor.playerName(), nextExp);
  }

  public static org.jfzr.data.dao.GuildDao.SkillLifecycleResult extendSkillExpiration(
      Connection conn, long characterId, String requestedGuildId, String skillId, long nowMs)
      throws SQLException {
    var actor = org.jfzr.data.dao.GuildDao.loadOfficerGuild(conn, characterId, requestedGuildId);
    if (actor == null) {
      return failLifecycle(org.jfzr.data.dao.GuildDao.loadActorGuild(conn, characterId));
    }
    String targetSkill = resolveTargetSkill(actor.id(), requestedGuildId, skillId);
    var targets = loadExtendTargets(conn, actor.oid(), targetSkill);
    if (targets.isEmpty()) {
      return new org.jfzr.data.dao.GuildDao.SkillLifecycleResult(
          2, actor.id(), actor.playerName(), maxActiveExpiration(conn, actor.oid(), nowMs));
    }
    long unitCost = org.jfzr.data.dao.GuildDao.skillExtendGoldCost(conn);
    if (unitCost > 0L) {
      long totalCost = unitCost > Long.MAX_VALUE / targets.size()
          ? Long.MAX_VALUE : unitCost * targets.size();
      if (!org.jfzr.data.dao.GuildDao.debitCharacterGold(conn, characterId, totalCost)) {
        return new org.jfzr.data.dao.GuildDao.SkillLifecycleResult(
            5, actor.id(), actor.playerName(), maxActiveExpiration(conn, actor.oid(), nowMs));
      }
    }
    long extendMs = org.jfzr.data.dao.GuildDao.skillDurationMs(conn);
    long maxNewExp = 0L;
    for (var row : targets) {
      long newExp = Math.max(nowMs, row.expirationTimeMs()) + extendMs;
      upsertSkillState(conn, actor.oid(), row.skillId(), row.level(), row.spCost(), newExp, 1, nowMs);
      maxNewExp = Math.max(maxNewExp, newExp);
    }
    return new org.jfzr.data.dao.GuildDao.SkillLifecycleResult(0, actor.id(), actor.playerName(), maxNewExp);
  }

  public static org.jfzr.data.dao.GuildDao.SkillLifecycleResult expireGuildSkills(
      Connection conn, long characterId, String requestedGuildId, String skillId, long nowMs)
      throws SQLException {
    var actor = org.jfzr.data.dao.GuildDao.loadOfficerGuild(conn, characterId, requestedGuildId);
    if (actor == null) {
      return failLifecycle(null);
    }
    String targetSkill = resolveTargetSkill(actor.id(), requestedGuildId, skillId);
    boolean filterSkill = targetSkill != null && !targetSkill.isBlank();
    String sql = filterSkill
        ? "UPDATE guild_skill_state SET buff_active=0, updated_at=? "
            + "WHERE guild_id=? AND skill_id=? AND buff_active=1 AND expiration_time_ms>0 AND expiration_time_ms<=?"
        : "UPDATE guild_skill_state SET buff_active=0, updated_at=? "
            + "WHERE guild_id=? AND buff_active=1 AND expiration_time_ms>0 AND expiration_time_ms<=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, nowMs);
      ps.setLong(2, actor.oid());
      if (filterSkill) {
        ps.setString(3, targetSkill);
        ps.setLong(4, nowMs);
      } else {
        ps.setLong(3, nowMs);
      }
      ps.executeUpdate();
    }
    return new org.jfzr.data.dao.GuildDao.SkillLifecycleResult(
        0, actor.id(), actor.playerName(), maxActiveExpiration(conn, actor.oid(), nowMs));
  }

  private static String resolveTargetSkill(String guildId, String requestedGuildId, String skillId) {
    if ((requestedGuildId == null || requestedGuildId.isBlank()) && guildId.equals(skillId)) {
      return "";
    }
    return skillId;
  }

  public static org.jfzr.data.dao.GuildDao.SkillLifecycleResult resetGuildSkills(
      Connection conn, long characterId, String requestedGuildId, long nowMs) throws SQLException {
    var actor = org.jfzr.data.dao.GuildDao.loadOfficerGuild(conn, characterId, requestedGuildId);
    if (actor == null) {
      return failLifecycle(null);
    }
    long resetCost = org.jfzr.data.dao.GuildDao.skillResetGoldCost(conn);
    if (resetCost > 0L && !org.jfzr.data.dao.GuildDao.debitCharacterGold(conn, characterId, resetCost)) {
      return new org.jfzr.data.dao.GuildDao.SkillLifecycleResult(
          5, actor.id(), actor.playerName(), 0L);
    }
    String sql = "UPDATE guild_skill_state SET level=0, sp_cost=0, expiration_time_ms=0, "
        + "buff_active=0, updated_at=? WHERE guild_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, nowMs);
      ps.setLong(2, actor.oid());
      ps.executeUpdate();
    }
    return new org.jfzr.data.dao.GuildDao.SkillLifecycleResult(0, actor.id(), actor.playerName(), 0L);
  }

  private static org.jfzr.data.dao.GuildDao.SkillLifecycleResult failLifecycle(
      org.jfzr.data.dao.GuildDao.ActorGuild actor) {
    String guildId = actor == null ? "" : actor.id();
    String player = actor == null ? "" : actor.playerName();
    return new org.jfzr.data.dao.GuildDao.SkillLifecycleResult(1, guildId, player, 0L);
  }

  private static SkillSpec loadSkillSpec(Connection conn, String skillId) throws SQLException {
    if (!org.jfzr.data.dao.GuildDao.hasTable(conn, "Skill")) {
      return null;
    }
    String minExpr = hasSkillColumn(conn, "SkillDetailInfo_MinLevelToLearn")
        ? "COALESCE(CAST(SkillDetailInfo_MinLevelToLearn AS INTEGER),1)" : "1";
    String intExpr = hasSkillColumn(conn, "SkillDetailInfo_LearnInterval")
        ? "COALESCE(CAST(SkillDetailInfo_LearnInterval AS INTEGER),0)" : "0";
    String sql = "SELECT COALESCE(CAST(SkillDetailInfo_MaxLevel AS INTEGER),0), "
        + "COALESCE(CAST(SkillDetailInfo_SpToLearn AS INTEGER),0), " + minExpr + ", " + intExpr
        + " FROM Skill WHERE src_file='Skill/Guild.xml' AND Id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, skillId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next() || rs.getInt(1) <= 0) {
          return null;
        }
        return new SkillSpec(rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getInt(4));
      }
    }
  }

  private static boolean hasSkillColumn(Connection conn, String column) throws SQLException {
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(Skill)")) {
      while (rs.next()) {
        if (column.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }

  private static org.jfzr.data.dao.GuildDao.SkillStateRow loadSingleSkill(
      Connection conn, long guildId, String skillId) throws SQLException {
    String sql = "SELECT skill_id, level, sp_cost, expiration_time_ms, buff_active "
        + "FROM guild_skill_state WHERE guild_id=? AND skill_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, guildId);
      ps.setString(2, skillId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new org.jfzr.data.dao.GuildDao.SkillStateRow(
            rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getLong(4), rs.getInt(5) != 0);
      }
    }
  }

  private static List<org.jfzr.data.dao.GuildDao.SkillStateRow> loadExtendTargets(
      Connection conn, long guildId, String skillId) throws SQLException {
    boolean filter = skillId != null && !skillId.isBlank();
    String sql = filter
        ? "SELECT skill_id, level, sp_cost, expiration_time_ms, buff_active "
            + "FROM guild_skill_state WHERE guild_id=? AND skill_id=? AND level>0"
        : "SELECT skill_id, level, sp_cost, expiration_time_ms, buff_active "
            + "FROM guild_skill_state WHERE guild_id=? AND level>0 ORDER BY skill_id ASC";
    List<org.jfzr.data.dao.GuildDao.SkillStateRow> list = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, guildId);
      if (filter) {
        ps.setString(2, skillId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          list.add(new org.jfzr.data.dao.GuildDao.SkillStateRow(
              rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getLong(4), rs.getInt(5) != 0));
        }
      }
    }
    return list;
  }

  private static int sumUsedSp(Connection conn, long guildId) throws SQLException {
    String sql = "SELECT COALESCE(SUM(sp_cost),0) FROM guild_skill_state WHERE guild_id=? AND level>0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int totalGuildSp(Connection conn, int guildLevel) throws SQLException {
    int spPerLevel = 1;
    if (org.jfzr.data.dao.GuildDao.hasTable(conn, "p3_guild_rule")) {
      try (Statement st = conn.createStatement();
          ResultSet rs = st.executeQuery("SELECT sp FROM p3_guild_rule WHERE id=1")) {
        if (rs.next()) {
          spPerLevel = Math.max(0, rs.getInt(1));
        }
      }
    }
    return Math.multiplyExact(Math.max(0, guildLevel - 1), spPerLevel);
  }

  private static void upsertSkillState(
      Connection conn, long guildId, String skillId, int level, int spCost,
      long expirationTimeMs, int buffActive, long updatedAt) throws SQLException {
    String sql = "INSERT INTO guild_skill_state("
        + "guild_id,skill_id,level,sp_cost,expiration_time_ms,buff_active,updated_at) "
        + "VALUES(?,?,?,?,?,?,?) ON CONFLICT(guild_id,skill_id) DO UPDATE SET "
        + "level=excluded.level, sp_cost=excluded.sp_cost, "
        + "expiration_time_ms=excluded.expiration_time_ms, buff_active=excluded.buff_active, "
        + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, guildId);
      ps.setString(2, skillId);
      ps.setInt(3, level);
      ps.setInt(4, spCost);
      ps.setLong(5, expirationTimeMs);
      ps.setInt(6, buffActive);
      ps.setLong(7, updatedAt);
      ps.executeUpdate();
    }
  }

  private static long maxActiveExpiration(Connection conn, long guildId, long nowMs)
      throws SQLException {
    String sql = "SELECT COALESCE(MAX(expiration_time_ms),0) FROM guild_skill_state "
        + "WHERE guild_id=? AND level>0 AND buff_active=1 AND expiration_time_ms>?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, guildId);
      ps.setLong(2, nowMs);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }
}
