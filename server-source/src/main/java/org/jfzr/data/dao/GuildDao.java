// 【模块职责】保留角色公会原有入口、记录与即时 SQLite 写事务。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;

public final class GuildDao {
  public static final long DEFAULT_SKILL_DURATION_MS = 30L * 24L * 60L * 60L * 1000L;
  public static final long DEFAULT_RENAME_COOLDOWN_MS = 7L * 24L * 60L * 60L * 1000L;
  static final int DEFAULT_SEARCH_LIMIT = 100;
  static final int MAX_SEARCH_LIMIT = 200;
  private static final int DEFAULT_MAX_GUILD_ID_LENGTH = 12;
  static final String ALIVE_CHARACTER_PREDICATE = "delete_at IS NULL";
  private static final WeakHashMap<Database, Boolean> DELETE_AT_COLUMN_CACHE =
      new WeakHashMap<>();
  private static final ThreadLocal<Database> ACTIVE_DATABASE = new ThreadLocal<>();
  private static final AtomicLong DELETE_AT_PROBE_COUNT = new AtomicLong();
  private static final String DDL_SKILL_STATE =
      "CREATE TABLE IF NOT EXISTS guild_skill_state("
          + "guild_id INTEGER NOT NULL, skill_id TEXT NOT NULL, "
          + "level INTEGER NOT NULL CHECK(level >= 0), sp_cost INTEGER NOT NULL DEFAULT 0, "
          + "expiration_time_ms INTEGER NOT NULL DEFAULT 0, buff_active INTEGER NOT NULL DEFAULT 1, "
          + "updated_at INTEGER NOT NULL, PRIMARY KEY(guild_id, skill_id))";
  private static final String DDL_RENAME_COOLDOWN =
      "CREATE TABLE IF NOT EXISTS guild_rename_cooldown("
          + "guild_id INTEGER PRIMARY KEY, last_renamed_at INTEGER NOT NULL, "
          + "block_expiration_ms INTEGER NOT NULL)";
  private static final String DDL_INDEX_APPLICATION_CHARACTER =
      "CREATE INDEX IF NOT EXISTS idx_guild_application_character"
          + " ON guild_application(character_id)";
  private static final String DDL_INDEX_INVITATION_CHARACTER =
      "CREATE INDEX IF NOT EXISTS idx_guild_invitation_character"
          + " ON guild_invitation(character_id)";

  final Database db;
  private final PendingIndexState pendingIndexes;

  public GuildDao(Database inputDb) {
    this.db = inputDb;
    this.pendingIndexes = inputDb == null ? null : PendingIndexState.forDatabase(inputDb);
  }

  static String alivePredicate(Connection connection, String alias) throws SQLException {
    return alivePredicate(ACTIVE_DATABASE.get(), connection, alias);
  }

  static String alivePredicate(Database database, Connection connection, String alias)
      throws SQLException {
    if (!hasDeleteAtColumn(database, connection)) {
      return "1=1";
    }
    if (alias == null || alias.isEmpty()) {
      return ALIVE_CHARACTER_PREDICATE;
    }
    return alias + ".delete_at IS NULL";
  }

  private static boolean hasDeleteAtColumn(Database database, Connection connection)
      throws SQLException {
    if (database != null) {
      synchronized (DELETE_AT_COLUMN_CACHE) {
        if (Boolean.TRUE.equals(DELETE_AT_COLUMN_CACHE.get(database))) {
          return true;
        }
      }
    }
    boolean exists = hasDeleteAtColumn(connection);
    if (exists && database != null) {
      synchronized (DELETE_AT_COLUMN_CACHE) {
        DELETE_AT_COLUMN_CACHE.put(database, Boolean.TRUE);
      }
    }
    return exists;
  }

  private static boolean hasDeleteAtColumn(Connection connection) throws SQLException {
    DELETE_AT_PROBE_COUNT.incrementAndGet();
    return hasColumn(connection, "game_character", "delete_at");
  }

  static long deleteAtProbeCount() {
    return DELETE_AT_PROBE_COUNT.get();
  }

  static boolean hasValidMaster(Connection connection, long guildId, long masterId)
      throws SQLException {
    if (masterId <= 0L) {
      return false;
    }
    String sql = hasTable(connection, "game_character")
        ? "SELECT 1 FROM guild_member m JOIN game_character ch ON ch.id=m.character_id"
            + " WHERE m.guild_id=? AND m.character_id=?"
        : "SELECT 1 FROM guild_member m WHERE m.guild_id=? AND m.character_id=?";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, guildId);
      query.setLong(2, masterId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  static long findSuccessor(Connection connection, long guildId) throws SQLException {
    String sql = hasTable(connection, "game_character")
        ? "SELECT m.character_id FROM guild_member m JOIN game_character ch ON ch.id=m.character_id"
            + " WHERE m.guild_id=? AND " + alivePredicate(connection, "ch")
            + " ORDER BY CASE m.grade WHEN 'MANAGER' THEN 0 ELSE 1 END, m.joined_at ASC, m.character_id ASC LIMIT 1"
        : "SELECT m.character_id FROM guild_member m WHERE m.guild_id=?"
            + " ORDER BY CASE m.grade WHEN 'MANAGER' THEN 0 ELSE 1 END, m.joined_at ASC, m.character_id ASC LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, guildId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  static void promoteSuccessor(
      Connection connection, long guildId, long successorId, long oldMasterId) throws SQLException {
    try (PreparedStatement memberUpdate = connection.prepareStatement(
        "UPDATE guild_member SET grade='MASTER' WHERE guild_id=? AND character_id=?")) {
      memberUpdate.setLong(1, guildId);
      memberUpdate.setLong(2, successorId);
      if (memberUpdate.executeUpdate() != 1) {
        throw new SQLException("Failed to promote guild master successor");
      }
    }
    try (PreparedStatement guildUpdate = connection.prepareStatement(
        "UPDATE game_guild SET master_character_id=? WHERE id=?")) {
      guildUpdate.setLong(1, successorId);
      guildUpdate.setLong(2, guildId);
      if (guildUpdate.executeUpdate() != 1) {
        throw new SQLException("Failed to update guild master");
      }
    }
    if (oldMasterId > 0L) {
      GuildInvitations.revokeByInviter(connection, guildId, oldMasterId);
    }
  }

  static boolean hasAnyMember(Connection connection, long guildId) throws SQLException {
    try (PreparedStatement query = connection.prepareStatement(
        "SELECT 1 FROM guild_member WHERE guild_id=? LIMIT 1")) {
      query.setLong(1, guildId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  <T> T transaction(GuildDao.Work<T> work) {
    Database previous = ACTIVE_DATABASE.get();
    ACTIVE_DATABASE.set(db);
    if (pendingIndexes != null) {
      pendingIndexes.ensure(db);
    }
    try (Connection connection = db.open(); var tx = new org.jfzr.feature.WriteTxn(connection)) {
      T value = work.run(connection);
      tx.commit();
      return value;
    } catch (Exception failure) {
      throw new IllegalStateException("Guild transaction failed", failure);
    } finally {
      if (previous == null) {
        ACTIVE_DATABASE.remove();
      } else {
        ACTIVE_DATABASE.set(previous);
      }
    }
  }

  private static boolean createPendingIndexes(Connection connection) throws SQLException {
    boolean hasApplication = hasTable(connection, "guild_application");
    boolean hasInvitation = hasTable(connection, "guild_invitation");
    if (!hasApplication && !hasInvitation) {
      return false;
    }
    try (Statement statement = connection.createStatement()) {
      if (hasApplication) {
        statement.execute(DDL_INDEX_APPLICATION_CHARACTER);
      }
      if (hasInvitation) {
        statement.execute(DDL_INDEX_INVITATION_CHARACTER);
      }
    }
    return hasApplication && hasInvitation;
  }

  private static final class PendingIndexState {
    private static final WeakHashMap<Database, PendingIndexState> DATABASES = new WeakHashMap<>();
    private volatile boolean committed;

    static synchronized PendingIndexState forDatabase(Database database) {
      return DATABASES.computeIfAbsent(database, ignored -> new PendingIndexState());
    }

    void ensure(Database database) {
      if (!committed) {
        ensureOnce(database);
      }
    }

    private synchronized void ensureOnce(Database database) {
      if (committed) {
        return;
      }
      try (Connection connection = database.open();
          var tx = new org.jfzr.feature.WriteTxn(connection)) {
        boolean ready = createPendingIndexes(connection);
        tx.commit();
        if (ready) {
          committed = true;
        }
      } catch (Exception failure) {
        throw new IllegalStateException("Guild pending index initialization failed", failure);
      }
    }
  }

  public String rule(String ruleKey) {
    return GuildDirectory.rule(this, ruleKey);
  }

  public GuildDao.Guild current(long currentId) {
    return GuildDirectory.current(this, currentId);
  }

  public GuildDao.Guild find(long findId, String findKey) {
    return GuildDirectory.find(this, findId, findKey);
  }

  public GuildDao.Transition reconcile(long reconcileId) {
    return GuildMembership.reconcile(this, reconcileId);
  }

  public List<GuildDao.Guild> search(String searchKey, int searchIndex, int inputSearchIndex,
      int localSearchIndex, int searchIndex2) {
    return search(
        searchKey,
        searchIndex,
        inputSearchIndex,
        localSearchIndex,
        searchIndex2,
        DEFAULT_SEARCH_LIMIT);
  }

  List<GuildDao.Guild> search(String searchKey, int searchIndex, int inputSearchIndex,
      int localSearchIndex, int searchIndex2, int limit) {
    int boundedLimit = Math.max(1, Math.min(limit, MAX_SEARCH_LIMIT));
    try (Connection connection = db.open()) {
      String sql = buildSearchSql(connection, searchIndex, searchIndex2);
      try (PreparedStatement findGameGuild = connection.prepareStatement(sql)) {
        findGameGuild.setInt(1, Math.max(0, inputSearchIndex));
        findGameGuild.setInt(2, localSearchIndex);
        findGameGuild.setInt(3, localSearchIndex);
        findGameGuild.setString(4, "%" + Objects.toString(searchKey, "") + "%");
        findGameGuild.setInt(5, boundedLimit);
        var matches = new ArrayList<GuildDao.Guild>();
        try (ResultSet rows = findGameGuild.executeQuery()) {
          while (rows.next()) {
            matches.add(readSearchRow(rows));
          }
        }
        return matches;
      }
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }
  }

  static String buildSearchSql(Connection connection, int searchIndex, int searchIndex2)
      throws SQLException {
    String searchColumn = switch (searchIndex) {
      case 1 -> "g.promotion";
      case 2 -> "COALESCE(ch.name,'')";
      default -> "g.guild_id";
    };
    String aliveCh = alivePredicate(connection, "ch");
    String memberCountJoin = "";
    if (searchIndex2 == 6 || searchIndex2 == 7) {
      String aliveMember = alivePredicate(connection, "gc");
      memberCountJoin =
          " LEFT JOIN (SELECT gm.guild_id, COUNT(*) AS member_count FROM guild_member gm"
              + " JOIN game_character gc ON gc.id = gm.character_id WHERE "
              + aliveMember
              + " GROUP BY gm.guild_id) mc ON mc.guild_id = g.id";
    }
    String orderBy = switch (searchIndex2) {
      case 1 -> "g.guild_id DESC";
      case 2 -> "COALESCE(ch.name,'') ASC";
      case 3 -> "COALESCE(ch.name,'') DESC";
      case 4 -> "g.level ASC";
      case 5 -> "g.level DESC";
      case 6 -> "COALESCE(mc.member_count, 0) ASC, g.guild_id ASC";
      case 7 -> "COALESCE(mc.member_count, 0) DESC, g.guild_id ASC";
      default -> "g.guild_id ASC";
    };
    return "SELECT g.id, g.guild_id, g.promotion, g.master_character_id, g.level, g.capacity,"
        + " g.novice, g.hidden FROM game_guild g LEFT JOIN game_character ch"
        + " ON ch.id=g.master_character_id AND " + aliveCh
        + memberCountJoin
        + " WHERE g.hidden=0 AND g.novice=0 AND g.level>=? AND (?<=0 OR g.level<=?) AND "
        + searchColumn + " LIKE ? ORDER BY " + orderBy + " LIMIT ?";
  }

  private static GuildDao.Guild readSearchRow(ResultSet rows) throws SQLException {
    return new GuildDao.Guild(
        rows.getLong("id"),
        rows.getString("guild_id"),
        rows.getString("promotion"),
        rows.getLong("master_character_id"),
        rows.getInt("level"),
        rows.getInt("capacity"),
        rows.getInt("novice") != 0,
        rows.getInt("hidden") != 0,
        "",
        "",
        "",
        0L);
  }

  public record FloatingLabel(String player, String guild, String nickname) {}

  public List<FloatingLabel> floatingLabels(List<String> names) {
    if (names.isEmpty()) {
      return List.of();
    }
    try (var connection = db.open()) {
      connection.setAutoCommit(false);
      var labels = new ArrayList<FloatingLabel>();
      for (int start = 0; start < names.size(); start += 200) {
        int end = Math.min(names.size(), start + 200);
        appendLabels(db, connection, names.subList(start, end), labels);
      }
      connection.commit();
      return List.copyOf(labels);
    } catch (Exception failure) {
      throw new IllegalStateException("Cannot read guild labels", failure);
    }
  }

  private static void appendLabels(
      Database database, Connection connection, List<String> names, List<FloatingLabel> labels)
      throws Exception {
    var values = new java.util.StringJoiner(",");
    for (int index = 0; index < names.size(); index++) {
      values.add("(" + index + ",?)");
    }
    String alive = alivePredicate(database, connection, "");
    String sql = "WITH requested(seq,name) AS (VALUES " + values + ") "
        + "SELECT r.name, g.id, g.guild_id, g.novice, m.title "
        + "FROM requested r JOIN game_character c ON c.id=("
        + "SELECT id FROM game_character WHERE name=r.name AND " + alive + " ORDER BY id ASC LIMIT 1) "
        + "LEFT JOIN guild_member m ON m.character_id=c.id "
        + "LEFT JOIN game_guild g ON g.id=m.guild_id "
        + "WHERE c.id>0 ORDER BY r.seq";
    try (var query = connection.prepareStatement(sql)) {
      for (int index = 0; index < names.size(); index++) {
        query.setString(index + 1, names.get(index));
      }
      readLabels(connection, query, labels);
    }
  }

  private static void readLabels(
      Connection connection, PreparedStatement query, List<FloatingLabel> labels) throws Exception {
    String noviceName = null;
    try (var rows = query.executeQuery()) {
      while (rows.next()) {
        String player = rows.getString(1);
        if (rows.getObject(2) == null) {
          labels.add(new FloatingLabel(player, "", ""));
          continue;
        }
        String guild = rows.getString(3);
        if (rows.getInt(4) != 0) {
          if (noviceName == null) {
            noviceName = GuildDirectory.rule(connection, "novice_name");
          }
          guild = noviceName;
        }
        labels.add(new FloatingLabel(player, guild, rows.getString(5)));
      }
    }
  }

  public int memberCount(long guildId) {
    try (var connection = db.open()) {
      String sql = "SELECT count(*) FROM guild_member m JOIN game_character c ON c.id=m.character_id"
          + " WHERE m.guild_id=? AND " + alivePredicate(db, connection, "c");
      try (var query = connection.prepareStatement(sql)) {
        query.setLong(1, guildId);
        try (var rows = query.executeQuery()) {
          rows.next();
          return rows.getInt(1);
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot count guild members", failure);
    }
  }

  public long bossPoint(long guildId, long characterId) {
    if (guildId <= 0L || characterId <= 0L) {
      return 0L;
    }
    try (var connection = db.open()) {
      if (!hasTable(connection, "guild_boss_member_progress")) {
        return 0L;
      }
      String sql = "SELECT boss_point FROM guild_boss_member_progress WHERE guild_id=? AND character_id=?";
      try (var query = connection.prepareStatement(sql)) {
        query.setLong(1, guildId);
        query.setLong(2, characterId);
        try (var rows = query.executeQuery()) {
          return rows.next() ? Math.max(0L, rows.getLong(1)) : 0L;
        }
      }
    } catch (java.sql.SQLException failure) {
      throw new IllegalStateException("Cannot read guild boss point", failure);
    }
  }

  public List<GuildDao.Member> members(long membersId) {
    try (Connection connection = db.open()) {
      String sql =
          "SELECT m.*,ch.name,ch.level,ci.Id AS class_code,COALESCE(ri.player_serial,ch.id) AS oid_player"
              + " FROM guild_member m JOIN game_character ch ON ch.id=m.character_id"
              + " LEFT JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id"
              + " LEFT JOIN character_protocol_identity ri ON ri.character_id=ch.id"
              + " WHERE m.guild_id=? AND " + alivePredicate(db, connection, "ch")
              + " GROUP BY ch.id ORDER BY CASE m.grade WHEN 'MASTER' THEN 0 WHEN 'MANAGER' THEN 1 ELSE 2 END,ch.id";
      try (PreparedStatement findGuildMember = connection.prepareStatement(sql)) {
        findGuildMember.setLong(1, membersId);
        var matches = new ArrayList<GuildDao.Member>();
        try (ResultSet rows = findGuildMember.executeQuery()) {
          while (rows.next()) {
            matches.add(new GuildDao.Member(
                rows.getLong("character_id"), rows.getLong("guild_id"),
                rows.getString("name"), rows.getInt("level"), rows.getString("class_code"),
                rows.getString("grade"), rows.getString("title"), rows.getString("memo"),
                rows.getLong("joined_at"), rows.getLong("contribution"),
                rows.getLong("coin"), rows.getLong("oid_player")));
          }
        }
        return matches;
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Guild members read failed", failure);
    }
  }

  public List<GuildDao.Applicant> applicants(long applicantsId) {
    try (Connection connection = db.open()) {
      String sql =
          "SELECT a.character_id,ch.name,ch.level,ci.Id AS class_code,a.memo,COALESCE(ri.player_serial,ch.id) AS oid_player"
              + " FROM guild_application a JOIN game_character ch ON ch.id=a.character_id"
              + " LEFT JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id"
              + " LEFT JOIN character_protocol_identity ri ON ri.character_id=ch.id"
              + " WHERE a.guild_id=? AND " + alivePredicate(db, connection, "ch")
              + " GROUP BY ch.id ORDER BY a.created_at,ch.id";
      try (PreparedStatement findGuildApplication = connection.prepareStatement(sql)) {
        findGuildApplication.setLong(1, applicantsId);
        var matches = new ArrayList<GuildDao.Applicant>();
        try (ResultSet rows = findGuildApplication.executeQuery()) {
          while (rows.next()) {
            matches.add(new GuildDao.Applicant(
                rows.getLong(1), rows.getString(2), rows.getString(4),
                rows.getInt(3), rows.getString(5), rows.getLong(6)));
          }
        }
        return matches;
      }
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }
  }

  public GuildDao.Change create(long createId, String createKey, String inputCreateKey) {
    return GuildMembership.create(this, createId, createKey, inputCreateKey);
  }

  public int available(long availableId, String availableKey) {
    return GuildDirectory.available(this, availableId, availableKey);
  }

  public GuildDao.Change apply(
      long applyId, long inputApplyId, String applyKey, String inputApplyKey) {
    return GuildMembership.apply(this, applyId, inputApplyId, applyKey, inputApplyKey);
  }

  public GuildDao.Change approve(
      long approveId, String approveKey, long inputApproveId, boolean enabled) {
    return GuildMembership.approve(this, approveId, approveKey, inputApproveId, enabled);
  }

  public GuildDao.Change leave(long leaveId, String leaveKey) {
    return GuildGovernance.leave(this, leaveId, leaveKey);
  }

  public GuildDao.Dissolution breakup(long breakupId, String breakupKey) {
    return GuildGovernance.breakup(this, breakupId, breakupKey);
  }

  public GuildDao.Change kick(long kickId, String kickKey, String inputKickKey) {
    return GuildGovernance.kick(this, kickId, kickKey, inputKickKey);
  }

  public GuildDao.Change cancel(long cancelId, long inputCancelId, String cancelKey) {
    return GuildGovernance.cancel(this, cancelId, inputCancelId, cancelKey);
  }

  public Map<String, Object> dynamic(long dynamicId) {
    return GuildGovernance.dynamic(this, dynamicId);
  }

  public GuildDao.Change edit(long editId, String editKey, String inputEditKey, String inputKey,
      String localEditKey, String editKey2) {
    return GuildGovernance.edit(
        this, editId, editKey, inputEditKey, inputKey, localEditKey, editKey2);
  }

  public long character(String characterKey) {
    try (Connection connection = db.open()) {
      String sql = "SELECT id FROM game_character WHERE name=? AND "
          + alivePredicate(db, connection, "") + " ORDER BY id ASC LIMIT 1";
      try (PreparedStatement findGameCharacter = connection.prepareStatement(sql)) {
        findGameCharacter.setString(1, characterKey);
        try (ResultSet rows = findGameCharacter.executeQuery()) {
          return rows.next() ? rows.getLong(1) : 0L;
        }
      }
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }
  }

  public GuildDao.Change invite(
      long inviteId, String inviteKey, String inputInviteKey, String localInviteKey) {
    return GuildInvitations.invite(this, inviteId, inviteKey, inputInviteKey, localInviteKey);
  }

  public GuildDao.Change acceptInvite(long acceptInviteId, String acceptInviteKey,
      long inputAcceptInviteId, String inputAcceptInviteKey, long localAcceptInviteId,
      String localAcceptInviteKey, boolean enabled) {
    return GuildInvitations.acceptInvite(this, acceptInviteId, acceptInviteKey, inputAcceptInviteId,
        inputAcceptInviteKey, localAcceptInviteId, localAcceptInviteKey, enabled);
  }

  public GuildDao.Change delegate(
      long delegateId, String delegateKey, String inputDelegateKey, String localDelegateKey) {
    return GuildGovernance.delegate(
        this, delegateId, delegateKey, inputDelegateKey, localDelegateKey);
  }

  public static boolean hasTable(Connection connection, String tableName) throws SQLException {
    if (tableName == null || tableName.isBlank()) {
      return false;
    }
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, tableName);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  public static boolean hasColumn(Connection connection, String tableName, String columnName)
      throws SQLException {
    if (tableName == null || tableName.isBlank() || columnName == null || columnName.isBlank()) {
      return false;
    }
    if (!hasTable(connection, tableName)) {
      return false;
    }
    try (PreparedStatement query = connection.prepareStatement("PRAGMA table_info(" + tableName + ")");
        ResultSet rows = query.executeQuery()) {
      while (rows.next()) {
        if (columnName.equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  public static void ensureLifecycleSchema(Connection connection) throws SQLException {
    try (Statement stmt = connection.createStatement()) {
      stmt.execute(DDL_SKILL_STATE);
      stmt.execute(DDL_RENAME_COOLDOWN);
    }
  }

  public static List<SkillStateRow> readSkillStates(Connection connection, long guildId)
      throws SQLException {
    if (guildId <= 0L || !hasTable(connection, "guild_skill_state")) {
      return null;
    }
    String sql = "SELECT skill_id, level, sp_cost, expiration_time_ms, buff_active "
        + "FROM guild_skill_state WHERE guild_id=? ORDER BY skill_id ASC";
    List<SkillStateRow> list = new ArrayList<>();
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          list.add(new SkillStateRow(
              rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getLong(4), rs.getInt(5) != 0));
        }
      }
    }
    return list.isEmpty() ? null : List.copyOf(list);
  }

  public static RenameResult renameGuild(
      Connection conn, long characterId, String requestedGuildId, String newGuildId, long nowMs)
      throws SQLException {
    ActorGuild actor = loadActorGuild(conn, characterId);
    if (actor == null) {
      return new RenameResult(1, "", 0L);
    }
    long existingBlock = loadRenameBlockExpiration(conn, actor.oid());
    if (actor.novice() || actor.master() != characterId || !"MASTER".equals(actor.grade())) {
      return new RenameResult(2, actor.id(), existingBlock);
    }
    if (requestedGuildId != null && !requestedGuildId.isBlank() && !actor.id().equals(requestedGuildId)) {
      return new RenameResult(1, actor.id(), existingBlock);
    }
    if (!isValidGuildName(conn, newGuildId)) {
      return new RenameResult(3, actor.id(), existingBlock);
    }
    if (existingBlock > nowMs) {
      return new RenameResult(5, actor.id(), existingBlock);
    }
    if (guildNameExists(conn, newGuildId)) {
      return new RenameResult(4, actor.id(), existingBlock);
    }
    try (PreparedStatement up = conn.prepareStatement("UPDATE game_guild SET guild_id=? WHERE id=?")) {
      up.setString(1, newGuildId);
      up.setLong(2, actor.oid());
      up.executeUpdate();
    }
    long nextBlock = nowMs + renameCooldownMs(conn);
    String cdSql = "INSERT INTO guild_rename_cooldown(guild_id,last_renamed_at,block_expiration_ms) "
        + "VALUES(?,?,?) ON CONFLICT(guild_id) DO UPDATE SET "
        + "last_renamed_at=excluded.last_renamed_at, block_expiration_ms=excluded.block_expiration_ms";
    try (PreparedStatement cd = conn.prepareStatement(cdSql)) {
      cd.setLong(1, actor.oid());
      cd.setLong(2, nowMs);
      cd.setLong(3, nextBlock);
      cd.executeUpdate();
    }
    return new RenameResult(0, newGuildId, nextBlock);
  }

  public static ActorGuild loadOfficerGuild(
      Connection conn, long characterId, String requestedGuildId) throws SQLException {
    ActorGuild actor = loadActorGuild(conn, characterId);
    if (actor == null || actor.novice()) {
      return null;
    }
    if (!"MASTER".equals(actor.grade()) && !"MANAGER".equals(actor.grade())) {
      return null;
    }
    if (requestedGuildId != null && !requestedGuildId.isBlank() && !actor.id().equals(requestedGuildId)) {
      return null;
    }
    return actor;
  }

  public static ActorGuild loadActorGuild(Connection conn, long characterId) throws SQLException {
    if (characterId <= 0L || !hasTable(conn, "game_guild") || !hasTable(conn, "guild_member")) {
      return null;
    }
    boolean hasChar = hasTable(conn, "game_character");
    String charJoin = hasChar ? "LEFT JOIN game_character ch ON ch.id=m.character_id" : "";
    String nameExpr = hasChar ? "COALESCE(ch.name,'')" : "''";
    String sql = "SELECT g.id, g.guild_id, COALESCE(g.master_character_id,0), g.level, g.novice, "
        + "m.grade, " + nameExpr + " FROM guild_member m JOIN game_guild g ON g.id=m.guild_id "
        + charJoin + " WHERE m.character_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new ActorGuild(
            rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getInt(4),
            rs.getInt(5) != 0, rs.getString(6), rs.getString(7));
      }
    }
  }

  public static long skillDurationMs(Connection conn) throws SQLException {
    int days = readRuleInt(conn, "GuildSkillExpirationDays", 0);
    return days > 0 ? days * 86_400_000L : DEFAULT_SKILL_DURATION_MS;
  }

  private static long loadRenameBlockExpiration(Connection conn, long guildId) throws SQLException {
    if (!hasTable(conn, "guild_rename_cooldown")) {
      return 0L;
    }
    String sql = "SELECT block_expiration_ms FROM guild_rename_cooldown WHERE guild_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static boolean isValidGuildName(Connection conn, String name) throws SQLException {
    if (name == null || name.isBlank() || !name.equals(name.strip())) {
      return false;
    }
    if (name.codePoints().anyMatch(cp -> !Character.isLetterOrDigit(cp))) {
      return false;
    }
    int maxLen = readRuleInt(conn, "MaxGuildIdLength", DEFAULT_MAX_GUILD_ID_LENGTH);
    return name.length() <= maxLen;
  }

  private static boolean guildNameExists(Connection conn, String name) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM game_guild WHERE guild_id=? LIMIT 1")) {
      ps.setString(1, name);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static long renameCooldownMs(Connection conn) throws SQLException {
    int days = readRuleInt(conn, "GuildRenameCooldownDays", 0);
    return days > 0 ? days * 86_400_000L : DEFAULT_RENAME_COOLDOWN_MS;
  }

  private static int readRuleInt(Connection conn, String key, int fallback) throws SQLException {
    if (!hasTable(conn, "guild_rule")) {
      return fallback;
    }
    try (PreparedStatement ps = conn.prepareStatement("SELECT value FROM guild_rule WHERE key=?")) {
      ps.setString(1, key);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Integer.parseInt(rs.getString(1).trim()) : fallback;
      }
    } catch (NumberFormatException ignored) {
      return fallback;
    }
  }

  public record ActorGuild(
      long oid, String id, long master, int level, boolean novice, String grade, String playerName) {}

  public record SkillStateRow(
      String skillId, int level, int spCost, long expirationTimeMs, boolean buffActive) {}

  public record SkillLifecycleResult(
      int result, String guildId, String playerId, long expirationTimeMs) {}

  public record RenameResult(int result, String guildId, long blockExpirationMs) {}

  public GuildDao.ExpeditionEligibility expeditionEligibility(long characterId, int minLevel) {
    GuildDao.Guild guild = current(characterId);
    if (guild == null) {
      return new GuildDao.ExpeditionEligibility(null, "", false, 1);
    }
    String grade = "";
    try (var connection = db.open();
        var ps = connection.prepareStatement(
            "SELECT grade FROM guild_member WHERE character_id=? AND guild_id=?")) {
      ps.setLong(1, characterId);
      ps.setLong(2, guild.oid());
      try (var rs = ps.executeQuery()) {
        if (rs.next()) {
          grade = rs.getString(1) == null ? "" : rs.getString(1);
        }
      }
    } catch (java.sql.SQLException failure) {
      throw new IllegalStateException("Cannot read guild member grade", failure);
    }
    if (guild.novice()) {
      return new GuildDao.ExpeditionEligibility(guild, grade, false, 2);
    }
    if (guild.level() < minLevel) {
      return new GuildDao.ExpeditionEligibility(guild, grade, false, 3);
    }
    return new GuildDao.ExpeditionEligibility(guild, grade, true, 0);
  }

  public static record ExpeditionEligibility(
      GuildDao.Guild guild, String grade, boolean eligible, int resultCode) {}

  public static record Applicant(
      long character, String name, String classCode, int level, String memo, long oidPlayer) {}

  public static record Change(int result, GuildDao.Guild guild, long target, boolean changed) {}

  public static record DissolvedMember(long character, String name) {}

  public static record Dissolution(
      int result, GuildDao.Guild guild, long target, boolean changed,
      List<DissolvedMember> members) {}

  public static record Guild(long oid, String id, String promotion, long master, int level,
      int capacity, boolean novice, boolean hidden, String noticeTitle, String noticeContent,
      String noticeWriter, long noticeTime) {}

  public static record Member(long character, long guild, String name, int level, String classCode,
      String grade, String title, String memo, long joined, long contribution, long coin,
      long oidPlayer) {}

  public static record Transition(GuildDao.Guild before, GuildDao.Guild after, boolean changed) {}

  @FunctionalInterface
  interface Work<T> {
    T run(Connection connection) throws Exception;
  }
}
