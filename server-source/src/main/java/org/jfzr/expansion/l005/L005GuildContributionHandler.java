// 【模块职责】实现 0xB263 公会贡献度排行查询、0xC267 原生回包/overrides 封装、0xBE91 增量通知编码与带校验的贡献度记账入口。
// 【上游入口与下游输出】由路由器或 P12SocialService 调用 0xB263 组装 0xC267 回包；记账入口原子更新 guild_member.contribution 与 guild_member_weekly_war。
// 【线程模型与不变量】只读查询先检 sqlite_master 且零写入；周贡献键与 GuildRankStore 统一为 RaidInstanceService.weekKey；0xBE91 仅编码 (PlayerId:wstring, DeltaPoint:u32)。
// 【安全修改指南（供人类与轻量 AI 阅读）】严禁修改存量共享文件或触碰 L004 公会 Boss/争霸榜单；变更后运行 org.jfzr.expansion.L005ContribAndAttendanceBoundaryTest。

package org.jfzr.expansion.l005;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.expansion.l020.L020GuildPushCodec;
import org.jfzr.expansion.l020.L020GuildPushCodec.NoticeGuildContribution;
import org.jfzr.feature.WriteTxn;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.GuildCompetitionWire;
import org.jfzr.pvp.GuildRankStore.MemberWarRankRow;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.session.Session;
import org.jfzr.world.zenithboss.WorldBossQueries;

public final class L005GuildContributionHandler {
  public static final int OP_REQUEST_CONTRIBUTION_RANK = 0xB263;
  public static final int OP_NOTICE_GUILD_CONTRIBUTION = L020GuildPushCodec.OP_NOTICE_GUILD_CONTRIBUTION;
  public static final int OP_MEMBER_INFO_CHANGED_BULK_INT = GuildCompetitionWire.S2C_MEMBER_INFO_CHANGED_BULK_INT;

  public static final int RESULT_OK = 0;
  public static final int RESULT_NO_GUILD = 1;
  public static final int MAX_RANK_LIMIT = 100;
  public static final long MAX_CONTRIB_DELTA = 1_000_000L;
  public static final long MAX_CONTRIB_CAP = 2_147_483_647L;

  private static final String TABLE_WEEKLY_WAR = "guild_member_weekly_war";
  private static final String ALIVE_PREDICATE = "(ch.delete_at IS NULL OR trim(ch.delete_at) = '')";
  private static final String DDL_WEEKLY_WAR =
      "CREATE TABLE IF NOT EXISTS guild_member_weekly_war ("
          + "week_key TEXT NOT NULL, guild_id INTEGER NOT NULL, "
          + "character_id INTEGER NOT NULL, "
          + "weekly_contribution_war_point INTEGER NOT NULL DEFAULT 0, "
          + "updated_at INTEGER NOT NULL, PRIMARY KEY (week_key, guild_id, character_id))";

  private L005GuildContributionHandler() {}

  public record ContributionRankEntry(
      int rank, long characterId, String characterName, long weeklyPoint, long totalContribution) {}

  public record ContributionRankSnapshot(
      int resultCode, long guildId, String weekKey, int myRank,
      long myWeeklyPoint, long myTotalContribution, List<ContributionRankEntry> entries) {}

  public record ContributionRecordResult(
      boolean accepted, String reason, long guildId, String weekKey,
      long newWeeklyPoint, long newTotalContribution) {}

  public record ContributionDeltaNotice(String playerId, long deltaPoint) {}

  private record VerifiedMember(long guildId, long currentContribution) {}

  private record SelfStanding(int rank, long weeklyPoint, long totalContribution) {}

  private record RankSchema(boolean hasWeekly, boolean hasChar, boolean hasDeleteAt) {
    static RankSchema probe(Connection conn) throws SQLException {
      boolean weekly = L005GuildAttendanceGuard.hasTable(conn, TABLE_WEEKLY_WAR);
      boolean chars = L005GuildAttendanceGuard.hasTable(conn, "game_character");
      boolean deleteAt = chars && L005GuildAttendanceGuard.hasCharacterDeleteAtColumn(conn);
      return new RankSchema(weekly, chars, deleteAt);
    }

    String charJoin() {
      return hasChar ? "LEFT JOIN game_character ch ON ch.id = m.character_id " : "";
    }

    String activeFilter() {
      return hasDeleteAt ? "AND " + ALIVE_PREDICATE + " " : "";
    }

    String weeklyExpr() {
      return hasWeekly ? "COALESCE(w.weekly_contribution_war_point, 0)" : "0";
    }

    String weeklyJoin() {
      return hasWeekly
          ? "LEFT JOIN guild_member_weekly_war w "
              + "ON w.week_key = ? AND w.guild_id = m.guild_id AND w.character_id = m.character_id "
          : "";
    }
  }

  public static String weeklyWarWeekKey(Instant instant) {
    Instant target = instant == null ? Instant.now() : instant;
    return RaidInstanceService.weekKey(Instant.ofEpochMilli(target.toEpochMilli()));
  }

  public static boolean tryHandle(GameContext context, Session session, Packet packet) {
    if (context == null || session == null || packet == null) {
      return false;
    }
    if (packet.opcode() != OP_REQUEST_CONTRIBUTION_RANK) {
      return false;
    }
    Instant now = Instant.now();
    if (session.characterId() <= 0L) {
      ContributionRankSnapshot rejected = emptySnapshot(RESULT_NO_GUILD, weeklyWarWeekKey(now));
      context.sendPacket(session, encodeContributionRankPacket(rejected));
      return true;
    }
    if (context.database() == null) {
      return false;
    }
    ContributionRankSnapshot snapshot = queryRank(context.database(), session.characterId(), now);
    context.sendPacket(session, encodeContributionRankPacket(snapshot));
    return true;
  }

  public static Packet handleContributionRank(Database database, long characterId, Instant instant) {
    return encodeContributionRankPacket(queryRank(database, characterId, instant));
  }

  public static ContributionRankSnapshot fillContributionRankOverrides(
      Database database, long characterId, Instant instant, Map<String, Object> overrides) {
    ContributionRankSnapshot snapshot = queryRank(database, characterId, instant);
    if (overrides != null) {
      overrides.put("Result", snapshot.resultCode());
      overrides.put("OidGuild", snapshot.guildId());
      overrides.put("MyRank", (long) snapshot.myRank());
      overrides.put("WeeklyContributionWarPoint", snapshot.myWeeklyPoint());
      overrides.put("RankCount", snapshot.entries().size());
      overrides.put(WorldBossQueries.PUSH_PACKETS_KEY, List.of(encodeContributionRankPacket(snapshot)));
    }
    return snapshot;
  }

  public static ContributionRankSnapshot queryRank(
      Database database, long characterId, Instant instant) {
    String weekKey = weeklyWarWeekKey(instant);
    if (database == null || characterId <= 0L) {
      return emptySnapshot(RESULT_NO_GUILD, weekKey);
    }
    try (Connection conn = database.open()) {
      long guildId = loadActiveGuildId(conn, characterId);
      if (guildId <= 0L) {
        return emptySnapshot(RESULT_NO_GUILD, weekKey);
      }
      RankSchema schema = RankSchema.probe(conn);
      List<ContributionRankEntry> entries = loadRankedMembers(conn, guildId, weekKey, schema);
      return buildSnapshot(conn, guildId, weekKey, characterId, entries, schema);
    } catch (SQLException failure) {
      throw new IllegalStateException("查询 0xB263 公会贡献度排行失败", failure);
    }
  }

  public static ContributionRecordResult recordContribution(
      Database database, long accountId, long characterId, long delta) {
    return recordContribution(database, accountId, characterId, delta, Instant.now());
  }

  public static ContributionRecordResult recordContribution(
      Database database, long accountId, long characterId, long delta, Instant instant) {
    Instant clockNow = instant == null ? Instant.now() : instant;
    String weekKey = weeklyWarWeekKey(clockNow);
    if (database == null || accountId <= 0L || characterId <= 0L) {
      return rejected("INVALID_ACTOR", weekKey);
    }
    if (delta <= 0L || delta > MAX_CONTRIB_DELTA) {
      return rejected("INVALID_DELTA", weekKey);
    }
    ensureWeeklyTable(database);
    return executeContributionTxn(database, accountId, characterId, delta, clockNow, weekKey);
  }

  public static Packet encodeContributionRankPacket(ContributionRankSnapshot snapshot) {
    if (snapshot == null) {
      throw new IllegalArgumentException("snapshot 不能为空");
    }
    List<ContributionRankEntry> list = snapshot.entries();
    int boundedCount = Math.min(list.size(), MAX_RANK_LIMIT);
    List<MemberWarRankRow> rows = new ArrayList<>(boundedCount);
    for (int i = 0; i < boundedCount; i++) {
      ContributionRankEntry entry = list.get(i);
      rows.add(new MemberWarRankRow(entry.characterId(), entry.weeklyPoint(), entry.characterName()));
    }
    return P12BinaryWireCodec.encodeS2c(
        OP_MEMBER_INFO_CHANGED_BULK_INT,
        Map.of(
            "ChangeName", GuildCompetitionWire.CHANGE_WEEKLY_CONTRIBUTION_WAR_POINT,
            "Members", GuildCompetitionWire.encodeContributionRankMap(rows)));
  }

  public static Packet encodeContributionNotice(String playerId, long deltaPoint) {
    return L020GuildPushCodec.encodeNoticeGuildContribution(
        new NoticeGuildContribution(playerId, deltaPoint));
  }

  public static ContributionDeltaNotice decodeContributionNotice(Packet packet) {
    NoticeGuildContribution decoded = L020GuildPushCodec.decodeNoticeGuildContribution(packet);
    return new ContributionDeltaNotice(decoded.playerId(), decoded.deltaPoint());
  }

  private static void ensureWeeklyTable(Database database) {
    try (Connection conn = database.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute(DDL_WEEKLY_WAR);
    } catch (SQLException failure) {
      throw new IllegalStateException("初始化 guild_member_weekly_war 表失败", failure);
    }
  }

  private static ContributionRecordResult executeContributionTxn(
      Database database, long accountId, long characterId, long delta, Instant clockNow, String weekKey) {
    try (Connection conn = database.open();
        WriteTxn tx = new WriteTxn(conn)) {
      VerifiedMember verified = verifyAccountMember(conn, accountId, characterId);
      if (verified == null) {
        return rejected("ACCOUNT_OR_GUILD_MISMATCH", weekKey);
      }
      long newTotal = incrementTotalContribution(conn, characterId, verified.guildId(), delta);
      long newWeekly = incrementWeeklyWarPoint(conn, weekKey, verified.guildId(), characterId, delta, clockNow);
      tx.commit();
      return new ContributionRecordResult(true, "RECORDED", verified.guildId(), weekKey, newWeekly, newTotal);
    } catch (SQLException failure) {
      throw new IllegalStateException("记录公会贡献度事务失败", failure);
    }
  }

  private static VerifiedMember verifyAccountMember(
      Connection conn, long accountId, long characterId) throws SQLException {
    if (!L005GuildAttendanceGuard.hasTable(conn, "game_character")
        || !L005GuildAttendanceGuard.hasTable(conn, "guild_member")
        || !L005GuildAttendanceGuard.hasTable(conn, "game_guild")) {
      return null;
    }
    String aliveFilter =
        L005GuildAttendanceGuard.hasCharacterDeleteAtColumn(conn) ? " AND " + ALIVE_PREDICATE : "";
    String sql =
        "SELECT m.guild_id, COALESCE(m.contribution, 0) FROM game_character ch "
            + "INNER JOIN guild_member m ON m.character_id = ch.id "
            + "INNER JOIN game_guild g ON g.id = m.guild_id "
            + "WHERE ch.id = ? AND ch.account_id = ?"
            + aliveFilter
            + " AND g.novice = 0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new VerifiedMember(rs.getLong(1), rs.getLong(2)) : null;
      }
    }
  }

  private static long incrementTotalContribution(
      Connection conn, long characterId, long guildId, long delta) throws SQLException {
    String sql =
        "UPDATE guild_member SET contribution = min("
            + MAX_CONTRIB_CAP
            + ", COALESCE(contribution, 0) + ?) WHERE character_id = ? AND guild_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, delta);
      ps.setLong(2, characterId);
      ps.setLong(3, guildId);
      ps.executeUpdate();
    }
    String readSql =
        "SELECT COALESCE(contribution, 0) FROM guild_member WHERE character_id = ? AND guild_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(readSql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long incrementWeeklyWarPoint(
      Connection conn, String weekKey, long guildId, long characterId, long delta, Instant clockNow)
      throws SQLException {
    long boundedDelta = Math.min(delta, MAX_CONTRIB_CAP);
    String upsert =
        "INSERT INTO guild_member_weekly_war("
            + "week_key, guild_id, character_id, weekly_contribution_war_point, updated_at) "
            + "VALUES(?, ?, ?, ?, ?) "
            + "ON CONFLICT(week_key, guild_id, character_id) DO UPDATE SET "
            + "weekly_contribution_war_point = min("
            + MAX_CONTRIB_CAP
            + ", COALESCE(weekly_contribution_war_point, 0) + excluded.weekly_contribution_war_point), "
            + "updated_at = excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(upsert)) {
      ps.setString(1, weekKey);
      ps.setLong(2, guildId);
      ps.setLong(3, characterId);
      ps.setLong(4, boundedDelta);
      ps.setLong(5, clockNow.toEpochMilli());
      ps.executeUpdate();
    }
    String readSql =
        "SELECT weekly_contribution_war_point FROM guild_member_weekly_war "
            + "WHERE week_key = ? AND guild_id = ? AND character_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(readSql)) {
      ps.setString(1, weekKey);
      ps.setLong(2, guildId);
      ps.setLong(3, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long loadActiveGuildId(Connection conn, long characterId) throws SQLException {
    if (!L005GuildAttendanceGuard.hasTable(conn, "guild_member")
        || !L005GuildAttendanceGuard.hasTable(conn, "game_guild")) {
      return 0L;
    }
    boolean hasChar = L005GuildAttendanceGuard.hasTable(conn, "game_character");
    String charJoin = hasChar ? "INNER JOIN game_character ch ON ch.id = m.character_id " : "";
    String aliveFilter =
        hasChar && L005GuildAttendanceGuard.hasCharacterDeleteAtColumn(conn)
            ? " AND " + ALIVE_PREDICATE
            : "";
    String sql =
        "SELECT m.guild_id FROM guild_member m "
            + "INNER JOIN game_guild g ON g.id = m.guild_id "
            + charJoin
            + "WHERE m.character_id = ? AND g.novice = 0"
            + aliveFilter;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static List<ContributionRankEntry> loadRankedMembers(
      Connection conn, long guildId, String weekKey, RankSchema schema) throws SQLException {
    String nameExpr = schema.hasChar() ? "COALESCE(ch.name, '')" : "''";
    String sql =
        "SELECT m.character_id, " + nameExpr + ", " + schema.weeklyExpr()
            + " AS weekly_pt, COALESCE(m.contribution, 0) AS total_contrib FROM guild_member m "
            + schema.charJoin() + schema.weeklyJoin()
            + "WHERE m.guild_id = ? " + schema.activeFilter()
            + "ORDER BY weekly_pt DESC, total_contrib DESC, m.character_id ASC LIMIT ?";
    List<ContributionRankEntry> entries = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int idx = 1;
      if (schema.hasWeekly()) {
        ps.setString(idx++, weekKey);
      }
      ps.setLong(idx++, guildId);
      ps.setInt(idx, MAX_RANK_LIMIT);
      try (ResultSet rs = ps.executeQuery()) {
        int rank = 1;
        while (rs.next()) {
          String rawName = rs.getString(2);
          entries.add(
              new ContributionRankEntry(
                  rank++, rs.getLong(1), rawName == null ? "" : rawName, rs.getLong(3), rs.getLong(4)));
        }
      }
    }
    return List.copyOf(entries);
  }

  private static ContributionRankSnapshot buildSnapshot(
      Connection conn, long guildId, String weekKey, long characterId,
      List<ContributionRankEntry> entries, RankSchema schema) throws SQLException {
    for (ContributionRankEntry entry : entries) {
      if (entry.characterId() == characterId) {
        return new ContributionRankSnapshot(
            RESULT_OK, guildId, weekKey, entry.rank(),
            entry.weeklyPoint(), entry.totalContribution(), entries);
      }
    }
    SelfStanding standing = queryOutOfTopStanding(conn, guildId, weekKey, characterId, schema);
    return new ContributionRankSnapshot(
        RESULT_OK, guildId, weekKey, standing.rank(),
        standing.weeklyPoint(), standing.totalContribution(), entries);
  }

  private static SelfStanding queryOutOfTopStanding(
      Connection conn, long guildId, String weekKey, long characterId, RankSchema schema)
      throws SQLException {
    String selfSql =
        "SELECT " + schema.weeklyExpr() + ", COALESCE(m.contribution, 0) FROM guild_member m "
            + schema.weeklyJoin() + "WHERE m.guild_id = ? AND m.character_id = ? LIMIT 1";
    long myWeekly;
    long myTotal;
    try (PreparedStatement ps = conn.prepareStatement(selfSql)) {
      int idx = 1;
      if (schema.hasWeekly()) {
        ps.setString(idx++, weekKey);
      }
      ps.setLong(idx++, guildId);
      ps.setLong(idx, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new SelfStanding(0, 0L, 0L);
        }
        myWeekly = rs.getLong(1);
        myTotal = rs.getLong(2);
      }
    }
    int rank = countRankAhead(conn, guildId, weekKey, characterId, myWeekly, myTotal, schema);
    return new SelfStanding(rank, myWeekly, myTotal);
  }

  private static int countRankAhead(
      Connection conn, long guildId, String weekKey, long characterId,
      long myWeekly, long myTotal, RankSchema schema) throws SQLException {
    String expr = schema.weeklyExpr();
    String rankSql =
        "SELECT COUNT(*) + 1 FROM guild_member m " + schema.charJoin() + schema.weeklyJoin()
            + "WHERE m.guild_id = ? " + schema.activeFilter()
            + "AND (" + expr + " > ? OR (" + expr + " = ? AND COALESCE(m.contribution, 0) > ?) "
            + "OR (" + expr + " = ? AND COALESCE(m.contribution, 0) = ? AND m.character_id < ?))";
    try (PreparedStatement ps = conn.prepareStatement(rankSql)) {
      int idx = 1;
      if (schema.hasWeekly()) {
        ps.setString(idx++, weekKey);
      }
      ps.setLong(idx++, guildId);
      ps.setLong(idx++, myWeekly);
      ps.setLong(idx++, myWeekly);
      ps.setLong(idx++, myTotal);
      ps.setLong(idx++, myWeekly);
      ps.setLong(idx++, myTotal);
      ps.setLong(idx, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static ContributionRankSnapshot emptySnapshot(int resultCode, String weekKey) {
    return new ContributionRankSnapshot(resultCode, 0L, weekKey, 0, 0L, 0L, List.of());
  }

  private static ContributionRecordResult rejected(String reason, String weekKey) {
    return new ContributionRecordResult(false, reason, 0L, weekKey, 0L, 0L);
  }
}
