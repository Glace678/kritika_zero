// 【模块职责】提供账号级公会业务日签到护栏与东八区周四 06:00 业务日/周适配器。
// 【上游入口与下游输出】由 GuildSync 或扩展路由触发签到，只读复用 DailyGrants 业务日契约，联检 p3_guild_attendance 并遵守 database.solo().enabled() 写入隔离签到表与 p3_guild_xp。
// 【线程模型与不变量】建表在写事务外幂等执行；签到以 (account_id, guild_id, business_day) 主键去重且事务内联检旧表，防双发 XP、退会重进与小号删建刷经验。
// 【安全修改指南（供人类与轻量 AI 阅读）】严禁修改 DailyTimer.java 或 SoloGuildProgress.java；修改边界或 SQL 后运行 org.jfzr.expansion.L005ContribAndAttendanceBoundaryTest。

package org.jfzr.expansion.l005;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.feature.AppearanceCatalog;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.SoloGuildProgress;
import org.jfzr.feature.WriteTxn;

public final class L005GuildAttendanceGuard {
  public static final String TABLE_ACCOUNT_ATTENDANCE = "l005_guild_account_attendance";
  public static final int DEFAULT_FALLBACK_LOGIN_XP = 10;

  private static final String DDL_ACCOUNT_ATTENDANCE =
      "CREATE TABLE IF NOT EXISTS l005_guild_account_attendance ("
          + "account_id INTEGER NOT NULL, "
          + "guild_id INTEGER NOT NULL, "
          + "business_day TEXT NOT NULL, "
          + "first_character_id INTEGER NOT NULL, "
          + "attended_at INTEGER NOT NULL, "
          + "PRIMARY KEY (account_id, guild_id, business_day))";

  private L005GuildAttendanceGuard() {}

  public record AttendanceResult(
      boolean granted,
      String reason,
      long accountId,
      long guildId,
      String businessDay,
      int xpDelta) {}

  private record EligibleMember(long accountId, long guildId) {}

  public static LocalDate businessDay(Instant instant) {
    Instant target = instant == null ? Instant.now() : instant;
    return DailyGrants.businessDay(target);
  }

  public static LocalDate businessWeek(Instant instant) {
    Instant target = instant == null ? Instant.now() : instant;
    return DailyGrants.businessWeek(target);
  }

  public static String businessWeekKey(Instant instant) {
    return businessWeek(instant).toString();
  }

  public static String currentBusinessWeekKey() {
    return businessWeekKey(Instant.now());
  }

  public static boolean isNewBusinessDay(Instant previous, Instant current) {
    Objects.requireNonNull(previous, "previous");
    Objects.requireNonNull(current, "current");
    return !businessDay(previous).equals(businessDay(current));
  }

  public static boolean isNewBusinessWeek(Instant previous, Instant current) {
    Objects.requireNonNull(previous, "previous");
    Objects.requireNonNull(current, "current");
    return !businessWeek(previous).equals(businessWeek(current));
  }

  public static void ensureSchema(Database database) {
    if (database == null) {
      return;
    }
    try (Connection conn = database.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute(DDL_ACCOUNT_ATTENDANCE);
    } catch (SQLException failure) {
      throw new IllegalStateException("初始化 L005 账号级公会签到表失败", failure);
    }
  }

  public static boolean hasAttended(
      Database database, long accountId, long guildId, Instant instant) {
    if (database == null || accountId <= 0L || guildId <= 0L) {
      return false;
    }
    String dayKey = businessDay(instant).toString();
    try (Connection conn = database.open()) {
      if (!hasTable(conn, TABLE_ACCOUNT_ATTENDANCE)) {
        return false;
      }
      return existsAttendanceRow(conn, accountId, guildId, dayKey);
    } catch (SQLException failure) {
      throw new IllegalStateException("查询 L005 账号级公会签到状态失败", failure);
    }
  }

  public static AttendanceResult tryAttend(Database database, long characterId) {
    return tryAttend(database, characterId, Instant.now(), DEFAULT_FALLBACK_LOGIN_XP);
  }

  public static AttendanceResult tryAttend(Database database, long characterId, Instant instant) {
    return tryAttend(database, characterId, instant, DEFAULT_FALLBACK_LOGIN_XP);
  }

  public static AttendanceResult tryAttend(
      Database database, long characterId, Instant instant, int fallbackLoginXp) {
    Instant clockNow = instant == null ? Instant.now() : instant;
    String dayKey = businessDay(clockNow).toString();
    if (database == null || characterId <= 0L) {
      return rejected("INVALID_INPUT", 0L, 0L, dayKey);
    }
    int loginXp = resolveLoginXp(database, fallbackLoginXp);
    if (loginXp <= 0) {
      return rejected("DISABLED_OR_ZERO_XP", 0L, 0L, dayKey);
    }
    ensureSchema(database);
    return executeAttendanceTxn(database, characterId, clockNow, dayKey, loginXp);
  }

  private static AttendanceResult executeAttendanceTxn(
      Database database, long characterId, Instant clockNow, String dayKey, int loginXp) {
    try (Connection conn = database.open();
        WriteTxn tx = new WriteTxn(conn)) {
      EligibleMember member = findEligibleMember(conn, characterId);
      if (member == null) {
        return rejected("NOT_ELIGIBLE_MEMBER", 0L, 0L, dayKey);
      }
      boolean inserted = insertAccountAttendance(conn, member, characterId, dayKey, clockNow);
      if (!inserted) {
        return rejected("ALREADY_ATTENDED_TODAY", member.accountId(), member.guildId(), dayKey);
      }
      if (existsLegacyAttendance(conn, characterId, dayKey)) {
        tx.commit();
        return rejected("ALREADY_ATTENDED_LEGACY", member.accountId(), member.guildId(), dayKey);
      }
      syncLegacyAttendanceIfPresent(conn, characterId, dayKey);
      addGuildXpIfPresent(conn, member.guildId(), loginXp);
      tx.commit();
      return new AttendanceResult(
          true, "GRANTED", member.accountId(), member.guildId(), dayKey, loginXp);
    } catch (SQLException failure) {
      throw new IllegalStateException("执行 L005 账号级公会签到事务失败", failure);
    }
  }

  private static int resolveLoginXp(Database database, int fallbackLoginXp) {
    if (database == null || database.solo() == null || !database.solo().enabled()) {
      return 0;
    }
    AppearanceCatalog catalog = SoloGuildProgress.catalog(database);
    if (catalog != null) {
      return Math.max(0, catalog.loginXp);
    }
    return Math.max(0, fallbackLoginXp);
  }

  private static EligibleMember findEligibleMember(Connection conn, long characterId)
      throws SQLException {
    if (!hasTable(conn, "game_character")
        || !hasTable(conn, "guild_member")
        || !hasTable(conn, "game_guild")) {
      return null;
    }
    String aliveFilter =
        hasCharacterDeleteAtColumn(conn)
            ? " AND (ch.delete_at IS NULL OR trim(ch.delete_at) = '')"
            : "";
    String sql =
        "SELECT ch.account_id, m.guild_id "
            + "FROM game_character ch "
            + "INNER JOIN guild_member m ON m.character_id = ch.id "
            + "INNER JOIN game_guild g ON g.id = m.guild_id "
            + "WHERE ch.id = ?"
            + aliveFilter
            + " AND ch.account_id > 0 AND g.novice = 0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new EligibleMember(rs.getLong(1), rs.getLong(2));
      }
    }
  }

  private static boolean insertAccountAttendance(
      Connection conn,
      EligibleMember member,
      long characterId,
      String dayKey,
      Instant clockNow)
      throws SQLException {
    String sql =
        "INSERT OR IGNORE INTO l005_guild_account_attendance("
            + "account_id, guild_id, business_day, first_character_id, attended_at) "
            + "VALUES(?, ?, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, member.accountId());
      ps.setLong(2, member.guildId());
      ps.setString(3, dayKey);
      ps.setLong(4, characterId);
      ps.setLong(5, clockNow.toEpochMilli());
      return ps.executeUpdate() == 1;
    }
  }

  private static boolean existsLegacyAttendance(
      Connection conn, long characterId, String dayKey) throws SQLException {
    if (!hasTable(conn, "p3_guild_attendance")) {
      return false;
    }
    String sql = "SELECT 1 FROM p3_guild_attendance WHERE cid = ? AND day = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, dayKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void syncLegacyAttendanceIfPresent(
      Connection conn, long characterId, String dayKey) throws SQLException {
    if (!hasTable(conn, "p3_guild_attendance")) {
      return;
    }
    String sql = "INSERT OR IGNORE INTO p3_guild_attendance(cid, day) VALUES(?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, dayKey);
      ps.executeUpdate();
    }
  }

  private static void addGuildXpIfPresent(Connection conn, long guildId, int loginXp)
      throws SQLException {
    if (!hasTable(conn, "p3_guild_xp")) {
      return;
    }
    String sql =
        "INSERT INTO p3_guild_xp(gid, xp) VALUES(?, ?) "
            + "ON CONFLICT(gid) DO UPDATE SET xp = min(2147483647, xp + excluded.xp)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, guildId);
      ps.setInt(2, loginXp);
      ps.executeUpdate();
    }
  }

  private static boolean existsAttendanceRow(
      Connection conn, long accountId, long guildId, String dayKey) throws SQLException {
    String sql =
        "SELECT 1 FROM l005_guild_account_attendance "
            + "WHERE account_id = ? AND guild_id = ? AND business_day = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setLong(2, guildId);
      ps.setString(3, dayKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static boolean hasTable(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static boolean hasCharacterDeleteAtColumn(Connection conn) throws SQLException {
    if (!hasTable(conn, "game_character")) {
      return false;
    }
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(game_character)")) {
      while (rs.next()) {
        if ("delete_at".equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  private static AttendanceResult rejected(
      String reason, long accountId, long guildId, String dayKey) {
    return new AttendanceResult(false, reason, accountId, guildId, dayKey, 0);
  }
}
