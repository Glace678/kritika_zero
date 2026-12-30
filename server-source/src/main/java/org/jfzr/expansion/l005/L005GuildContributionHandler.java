// 【模块职责】实现 0xB263 公会贡献度排行查询、S2C 回包编解码与带账号/角色校验的贡献度记账入口。
// 【上游入口与下游输出】由路由器拦截 0xB263 调用 tryHandle 下发 0xBE91 回包；记账入口原子更新 guild_member.contribution 与 guild_member_weekly_war。
// 【线程模型与不变量】只读查询先检 sqlite_master 且零写入；周贡献键严格复用东八区周四 06:00 业务周；回包列表上限 100 条。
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
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class L005GuildContributionHandler {
  public static final int OP_REQUEST_CONTRIBUTION_RANK = 0xB263;
  public static final int OP_NOTICE_GUILD_CONTRIBUTION = 0xBE91;

  public static final int RESULT_OK = 0;
  public static final int RESULT_NO_GUILD = 1;
  public static final int MAX_RANK_LIMIT = 100;
  public static final long MAX_CONTRIB_DELTA = 1_000_000L;

  private static final String TABLE_WEEKLY_WAR = "guild_member_weekly_war";
  private static final String DDL_WEEKLY_WAR =
      "CREATE TABLE IF NOT EXISTS guild_member_weekly_war ("
          + "week_key TEXT NOT NULL, guild_id INTEGER NOT NULL, "
          + "character_id INTEGER NOT NULL, "
          + "weekly_contribution_war_point INTEGER NOT NULL DEFAULT 0, "
          + "updated_at INTEGER NOT NULL, PRIMARY KEY (week_key, guild_id, character_id))";

  private L005GuildContributionHandler() {}

  public record ContributionRankEntry(
      int rank,
      long characterId,
      String characterName,
      long weeklyPoint,
      long totalContribution) {}

  public record ContributionRankSnapshot(
      int resultCode,
      long guildId,
      String weekKey,
      int myRank,
      long myWeeklyPoint,
      long myTotalContribution,
      List<ContributionRankEntry> entries) {}

  public record ContributionRecordResult(
      boolean accepted,
      String reason,
      long guildId,
      String weekKey,
      long newWeeklyPoint,
      long newTotalContribution) {}

  private record VerifiedMember(long guildId, long currentContribution) {}

  public static boolean tryHandle(GameContext context, Session session, Packet packet) {
    if (context == null || session == null || packet == null) {
      return false;
    }
    if (packet.opcode() != OP_REQUEST_CONTRIBUTION_RANK) {
      return false;
    }
    if (session.characterId() <= 0 || context.database() == null) {
      return false;
    }
    ContributionRankSnapshot snapshot =
        queryRank(context.database(), session.characterId(), Instant.now());
    context.sendPacket(session, encodeReply(snapshot));
    return true;
  }

  public static Packet handleContributionRank(
      Database database, long characterId, Instant instant) {
    return encodeReply(queryRank(database, characterId, instant));
  }

  public static ContributionRankSnapshot queryRank(
      Database database, long characterId, Instant instant) {
    String weekKey = L005GuildAttendanceGuard.businessWeekKey(instant);
    if (database == null || characterId <= 0L) {
      return emptySnapshot(RESULT_NO_GUILD, weekKey);
    }
    try (Connection conn = database.open()) {
      long guildId = loadActiveGuildId(conn, characterId);
      if (guildId <= 0L) {
        return emptySnapshot(RESULT_NO_GUILD, weekKey);
      }
      List<ContributionRankEntry> entries = loadRankedMembers(conn, guildId, weekKey);
      return buildSnapshot(guildId, weekKey, characterId, entries);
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
    String weekKey = L005GuildAttendanceGuard.businessWeekKey(clockNow);
    if (database == null || accountId <= 0L || characterId <= 0L) {
      return rejected("INVALID_ACTOR", weekKey);
    }
    if (delta <= 0L || delta > MAX_CONTRIB_DELTA) {
      return rejected("INVALID_DELTA", weekKey);
    }
    ensureWeeklyTable(database);
    return executeContributionTxn(database, accountId, characterId, delta, clockNow, weekKey);
  }

  public static Packet encodeReply(ContributionRankSnapshot snapshot) {
    if (snapshot == null) {
      throw new IllegalArgumentException("snapshot 不能为空");
    }
    List<ContributionRankEntry> list = snapshot.entries();
    int boundedCount = Math.min(list.size(), MAX_RANK_LIMIT);
    PacketWriter writer = new PacketWriter();
    writer.u32(snapshot.resultCode());
    writer.u64(snapshot.guildId());
    writer.lenPrefixedUtf8(snapshot.weekKey());
    writer.u32(snapshot.myRank());
    writer.u64(snapshot.myWeeklyPoint());
    writer.u64(snapshot.myTotalContribution());
    writer.u32(boundedCount);
    for (int i = 0; i < boundedCount; i++) {
      ContributionRankEntry entry = list.get(i);
      writer.u32(entry.rank());
      writer.u64(entry.characterId());
      writer.lenPrefixedUtf8(entry.characterName());
      writer.u64(entry.weeklyPoint());
      writer.u64(entry.totalContribution());
    }
    return new Packet(OP_NOTICE_GUILD_CONTRIBUTION, writer.toByteArray());
  }

  public static ContributionRankSnapshot decodeReply(Packet packet) {
    if (packet == null || packet.opcode() != OP_NOTICE_GUILD_CONTRIBUTION) {
      throw new IllegalArgumentException("非法公会贡献榜回包 opcode");
    }
    PacketReader reader = new PacketReader(packet.body());
    int resultCode = (int) reader.u32();
    long guildId = reader.u64();
    String weekKey = reader.lenPrefixedUtf8();
    int myRank = (int) reader.u32();
    long myWeekly = reader.u64();
    long myTotal = reader.u64();
    int count = (int) Math.min(reader.u32(), MAX_RANK_LIMIT);
    List<ContributionRankEntry> entries = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      int rank = (int) reader.u32();
      long cid = reader.u64();
      String name = reader.lenPrefixedUtf8();
      long weekly = reader.u64();
      long total = reader.u64();
      entries.add(new ContributionRankEntry(rank, cid, name, weekly, total));
    }
    return new ContributionRankSnapshot(
        resultCode, guildId, weekKey, myRank, myWeekly, myTotal, List.copyOf(entries));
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
      Database database,
      long accountId,
      long characterId,
      long delta,
      Instant clockNow,
      String weekKey) {
    try (Connection conn = database.open();
        WriteTxn tx = new WriteTxn(conn)) {
      VerifiedMember verified = verifyAccountMember(conn, accountId, characterId);
      if (verified == null) {
        return rejected("ACCOUNT_OR_GUILD_MISMATCH", weekKey);
      }
      long newTotal = incrementTotalContribution(conn, characterId, verified.guildId(), delta);
      long newWeekly =
          incrementWeeklyWarPoint(conn, weekKey, verified.guildId(), characterId, delta, clockNow);
      tx.commit();
      return new ContributionRecordResult(
          true, "RECORDED", verified.guildId(), weekKey, newWeekly, newTotal);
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
    String sql =
        "SELECT m.guild_id, m.contribution "
            + "FROM game_character ch "
            + "INNER JOIN guild_member m ON m.character_id = ch.id "
            + "INNER JOIN game_guild g ON g.id = m.guild_id "
            + "WHERE ch.id = ? AND ch.account_id = ? AND ch.delete_at IS NULL AND g.novice = 0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new VerifiedMember(rs.getLong(1), rs.getLong(2));
      }
    }
  }

  private static long incrementTotalContribution(
      Connection conn, long characterId, long guildId, long delta) throws SQLException {
    String sql =
        "UPDATE guild_member SET contribution = min(2147483647, contribution + ?) "
            + "WHERE character_id = ? AND guild_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, delta);
      ps.setLong(2, characterId);
      ps.setLong(3, guildId);
      ps.executeUpdate();
    }
    String readSql = "SELECT contribution FROM guild_member WHERE character_id = ? AND guild_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(readSql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long incrementWeeklyWarPoint(
      Connection conn,
      String weekKey,
      long guildId,
      long characterId,
      long delta,
      Instant clockNow)
      throws SQLException {
    String upsert =
        "INSERT INTO guild_member_weekly_war("
            + "week_key, guild_id, character_id, weekly_contribution_war_point, updated_at) "
            + "VALUES(?, ?, ?, ?, ?) "
            + "ON CONFLICT(week_key, guild_id, character_id) DO UPDATE SET "
            + "weekly_contribution_war_point = "
            + "weekly_contribution_war_point + excluded.weekly_contribution_war_point, "
            + "updated_at = excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(upsert)) {
      ps.setString(1, weekKey);
      ps.setLong(2, guildId);
      ps.setLong(3, characterId);
      ps.setLong(4, delta);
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
    boolean hasCharTable = L005GuildAttendanceGuard.hasTable(conn, "game_character");
    String sql =
        hasCharTable
            ? "SELECT m.guild_id FROM guild_member m "
                + "INNER JOIN game_character ch ON ch.id = m.character_id "
                + "WHERE m.character_id = ? AND ch.delete_at IS NULL"
            : "SELECT guild_id FROM guild_member WHERE character_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static List<ContributionRankEntry> loadRankedMembers(
      Connection conn, long guildId, String weekKey) throws SQLException {
    boolean hasWeekly = L005GuildAttendanceGuard.hasTable(conn, TABLE_WEEKLY_WAR);
    boolean hasChar = L005GuildAttendanceGuard.hasTable(conn, "game_character");
    String sql = buildRankQuerySql(hasWeekly, hasChar);
    List<ContributionRankEntry> entries = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int idx = 1;
      if (hasWeekly) {
        ps.setString(idx++, weekKey);
      }
      ps.setLong(idx++, guildId);
      ps.setInt(idx, MAX_RANK_LIMIT);
      try (ResultSet rs = ps.executeQuery()) {
        int rank = 1;
        while (rs.next()) {
          String rawName = rs.getString(2);
          String safeName = rawName == null ? "" : rawName;
          entries.add(
              new ContributionRankEntry(
                  rank++, rs.getLong(1), safeName, rs.getLong(3), rs.getLong(4)));
        }
      }
    }
    return List.copyOf(entries);
  }

  private static String buildRankQuerySql(boolean hasWeekly, boolean hasChar) {
    String nameExpr = hasChar ? "COALESCE(ch.name, '')" : "''";
    String charJoin = hasChar ? "LEFT JOIN game_character ch ON ch.id = m.character_id " : "";
    String activeFilter = hasChar ? "AND (ch.delete_at IS NULL) " : "";
    String weeklyExpr = hasWeekly ? "COALESCE(w.weekly_contribution_war_point, 0)" : "0";
    String weeklyJoin =
        hasWeekly
            ? "LEFT JOIN guild_member_weekly_war w "
                + "ON w.week_key = ? AND w.guild_id = m.guild_id AND w.character_id = m.character_id "
            : "";
    return "SELECT m.character_id, "
        + nameExpr
        + ", "
        + weeklyExpr
        + " AS weekly_pt, COALESCE(m.contribution, 0) AS total_contrib "
        + "FROM guild_member m "
        + charJoin
        + weeklyJoin
        + "WHERE m.guild_id = ? "
        + activeFilter
        + "ORDER BY weekly_pt DESC, total_contrib DESC, m.character_id ASC "
        + "LIMIT ?";
  }

  private static ContributionRankSnapshot buildSnapshot(
      long guildId, String weekKey, long characterId, List<ContributionRankEntry> entries) {
    int myRank = 0;
    long myWeekly = 0L;
    long myTotal = 0L;
    for (ContributionRankEntry entry : entries) {
      if (entry.characterId() == characterId) {
        myRank = entry.rank();
        myWeekly = entry.weeklyPoint();
        myTotal = entry.totalContribution();
        break;
      }
    }
    return new ContributionRankSnapshot(
        RESULT_OK, guildId, weekKey, myRank, myWeekly, myTotal, entries);
  }

  private static ContributionRankSnapshot emptySnapshot(int resultCode, String weekKey) {
    return new ContributionRankSnapshot(resultCode, 0L, weekKey, 0, 0L, 0L, List.of());
  }

  private static ContributionRecordResult rejected(String reason, String weekKey) {
    return new ContributionRecordResult(false, reason, 0L, weekKey, 0L, 0L);
  }
}
