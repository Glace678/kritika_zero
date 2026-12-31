/* 【模块职责】管理 L004 独立世界 Boss 公会快照表 l004_wb_guild_snapshot 的惰性建表、冻结与只读查询。
 * 【上游入口与下游输出】由 L004WorldBossSnapshotReader 调用；只读访问 wb_damage_log/game_guild，冻结已结算场次快照。
 * 【线程模型与不变量】未结算或空库绝不建表；已结算场次经 WriteTxn 幂等固化后不可变，严格按 wb_damage_log.guild_id 归属。
 * 【安全修改指南（供人类与轻量 AI 阅读）】禁止关联 guild_member 做动态重归属；修改后运行 L004WorldBossSnapshotTest。
 */

package org.jfzr.expansion.l004;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.expansion.l004.L004PageGuard.L004PageRequest;
import org.jfzr.expansion.l004.L004PageGuard.PageWindow;
import org.jfzr.expansion.l004.L004WorldBossModels.GuildSnapshotEntry;
import org.jfzr.expansion.l004.L004WorldBossModels.GuildSnapshotPage;
import org.jfzr.feature.WriteTxn;
import org.jfzr.world.zenithboss.WorldBossService;

public final class L004WorldBossSnapshotStore {
  public static final String SNAPSHOT_TABLE = "l004_wb_guild_snapshot";

  private static final String CREATE_TABLE_SQL =
      "CREATE TABLE IF NOT EXISTS " + SNAPSHOT_TABLE + " ("
          + "instance_id INTEGER NOT NULL,"
          + "rank_pos INTEGER NOT NULL,"
          + "guild_id INTEGER NOT NULL,"
          + "guild_name TEXT NOT NULL DEFAULT '',"
          + "guild_level INTEGER NOT NULL DEFAULT 0,"
          + "total_damage INTEGER NOT NULL CHECK(total_damage > 0),"
          + "member_count INTEGER NOT NULL CHECK(member_count > 0),"
          + "first_achieved_at INTEGER NOT NULL,"
          + "frozen_at INTEGER NOT NULL,"
          + "PRIMARY KEY(instance_id, guild_id))";

  private static final String CREATE_INDEX_SQL =
      "CREATE INDEX IF NOT EXISTS idx_l004_wb_guild_snapshot_rank "
          + "ON " + SNAPSHOT_TABLE + "(instance_id, rank_pos)";

  private L004WorldBossSnapshotStore() {}

  public static boolean hasSnapshotTable(Connection conn) throws SQLException {
    return hasTable(conn, SNAPSHOT_TABLE);
  }

  public static boolean hasFrozenSnapshot(Connection conn, long instanceId) throws SQLException {
    if (instanceId <= 0L || !hasSnapshotTable(conn)) {
      return false;
    }
    String sql = "SELECT 1 FROM " + SNAPSHOT_TABLE + " WHERE instance_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  public static List<GuildSnapshotEntry> readGuildRankings(
      Database db, WorldBossService.BossInstance instance, Instant now) throws SQLException {
    if (db == null || instance == null) {
      return List.of();
    }
    Instant clock = now == null ? Instant.now() : now;
    if (!instance.claimableAt(clock)) {
      try (Connection conn = db.open()) {
        return aggregateLiveGuildRankings(conn, instance.instanceId());
      }
    }
    return readOrFreezeSettledSnapshot(db, instance.instanceId(), clock);
  }

  public static GuildSnapshotPage readGuildRankingsPage(
      Database db, WorldBossService.BossInstance instance, L004PageRequest request, Instant now)
      throws SQLException {
    int safeSize = request == null
        ? L004PageGuard.DEFAULT_PAGE_SIZE
        : L004PageGuard.clampPageSize(request.requestedPageSize());
    if (db == null || instance == null) {
      return GuildSnapshotPage.empty(safeSize);
    }
    Instant clock = now == null ? Instant.now() : now;
    if (!instance.claimableAt(clock)) {
      return readLiveGuildPage(db, instance.instanceId(), request, safeSize);
    }
    return readSettledGuildPage(db, instance.instanceId(), request, safeSize, clock);
  }

  private static GuildSnapshotPage readLiveGuildPage(
      Database db, long instanceId, L004PageRequest request, int safeSize) throws SQLException {
    try (Connection conn = db.open()) {
      if (instanceId <= 0L || !hasTable(conn, "wb_damage_log")) {
        return GuildSnapshotPage.empty(safeSize);
      }
      long total = countLiveGuilds(conn, instanceId);
      if (total <= 0L) {
        return GuildSnapshotPage.empty(safeSize);
      }
      PageWindow window = L004PageGuard.resolve(request, total);
      long totalPages = L004PageGuard.computeTotalPages(total, window.pageSize());
      List<GuildSnapshotEntry> rows = aggregateLiveGuildPage(conn, instanceId, window);
      return new GuildSnapshotPage(rows, window, total, totalPages);
    }
  }

  private static GuildSnapshotPage readSettledGuildPage(
      Database db, long instanceId, L004PageRequest request, int safeSize, Instant clock)
      throws SQLException {
    if (instanceId <= 0L) {
      return GuildSnapshotPage.empty(safeSize);
    }
    boolean needsFreeze;
    try (Connection conn = db.open()) {
      needsFreeze = !hasFrozenSnapshot(conn, instanceId);
      if (needsFreeze && !hasTable(conn, "wb_damage_log")) {
        return GuildSnapshotPage.empty(safeSize);
      }
    }
    if (needsFreeze) {
      freezeSettledSnapshot(db, instanceId, clock);
    }
    try (Connection conn = db.open()) {
      if (!hasFrozenSnapshot(conn, instanceId)) {
        return GuildSnapshotPage.empty(safeSize);
      }
      long total = countFrozenRows(conn, instanceId);
      if (total <= 0L) {
        return GuildSnapshotPage.empty(safeSize);
      }
      PageWindow window = L004PageGuard.resolve(request, total);
      long totalPages = L004PageGuard.computeTotalPages(total, window.pageSize());
      List<GuildSnapshotEntry> rows = readFrozenPage(conn, instanceId, window);
      return new GuildSnapshotPage(rows, window, total, totalPages);
    }
  }

  public static List<GuildSnapshotEntry> readOrFreezeSettledSnapshot(
      Database db, long instanceId, Instant now) throws SQLException {
    if (db == null || instanceId <= 0L) {
      return List.of();
    }
    try (Connection conn = db.open()) {
      if (hasFrozenSnapshot(conn, instanceId)) {
        return readFrozenRows(conn, instanceId);
      }
      if (!hasTable(conn, "wb_damage_log")) {
        return List.of();
      }
    }
    return freezeSettledSnapshot(db, instanceId, now == null ? Instant.now() : now);
  }

  private static List<GuildSnapshotEntry> freezeSettledSnapshot(
      Database db, long instanceId, Instant now) throws SQLException {
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      ensureSnapshotSchema(conn);
      if (hasFrozenSnapshot(conn, instanceId)) {
        List<GuildSnapshotEntry> existing = readFrozenRows(conn, instanceId);
        tx.commit();
        return existing;
      }
      List<GuildSnapshotEntry> aggregated = aggregateLiveGuildRankings(conn, instanceId);
      if (!aggregated.isEmpty()) {
        insertFrozenRows(conn, instanceId, aggregated, now.getEpochSecond());
      }
      tx.commit();
      return aggregated;
    }
  }

  private static void ensureSnapshotSchema(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(CREATE_TABLE_SQL);
      st.execute(CREATE_INDEX_SQL);
    }
  }

  private static void insertFrozenRows(
      Connection conn, long instanceId, List<GuildSnapshotEntry> entries, long frozenAt)
      throws SQLException {
    String sql = "INSERT OR IGNORE INTO " + SNAPSHOT_TABLE
        + "(instance_id, rank_pos, guild_id, guild_name, guild_level,"
        + " total_damage, member_count, first_achieved_at, frozen_at)"
        + " VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (GuildSnapshotEntry entry : entries) {
        ps.setLong(1, instanceId);
        ps.setInt(2, entry.rank());
        ps.setLong(3, entry.guildId());
        ps.setString(4, entry.guildName());
        ps.setInt(5, entry.guildLevel());
        ps.setLong(6, entry.totalDamage());
        ps.setInt(7, entry.memberCount());
        ps.setLong(8, entry.firstAchievedAt());
        ps.setLong(9, frozenAt);
        ps.addBatch();
      }
      ps.executeBatch();
    }
  }

  private static List<GuildSnapshotEntry> readFrozenRows(Connection conn, long instanceId)
      throws SQLException {
    String sql = "SELECT rank_pos, guild_id, guild_name, guild_level,"
        + " total_damage, member_count, first_achieved_at"
        + " FROM " + SNAPSHOT_TABLE
        + " WHERE instance_id=?"
        + " ORDER BY total_damage DESC, first_achieved_at ASC, guild_id ASC";
    List<GuildSnapshotEntry> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(new GuildSnapshotEntry(
              rs.getInt(1),
              rs.getLong(2),
              rs.getString(3),
              rs.getInt(4),
              rs.getLong(5),
              rs.getInt(6),
              rs.getLong(7)));
        }
      }
    }
    return List.copyOf(out);
  }

  static List<GuildSnapshotEntry> aggregateLiveGuildRankings(Connection conn, long instanceId)
      throws SQLException {
    if (instanceId <= 0L || !hasTable(conn, "wb_damage_log")) {
      return List.of();
    }
    boolean hasGuildTable = hasTable(conn, "game_guild");
    String sql = buildAggregateSql(hasGuildTable);
    List<GuildSnapshotEntry> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        int rank = 1;
        while (rs.next()) {
          out.add(new GuildSnapshotEntry(
              rank++,
              rs.getLong(1),
              rs.getString(2),
              rs.getInt(3),
              rs.getLong(4),
              rs.getInt(5),
              rs.getLong(6)));
        }
      }
    }
    return List.copyOf(out);
  }

  private static String buildAggregateSql(boolean hasGuildTable) {
    if (!hasGuildTable) {
      return "SELECT d.guild_id, '' AS guild_name, 0 AS guild_level,"
          + " SUM(d.total_damage) AS total_damage,"
          + " COUNT(DISTINCT d.character_id) AS member_count,"
          + " MIN(d.updated_at) AS first_achieved_at"
          + " FROM wb_damage_log d"
          + " WHERE d.instance_id=? AND d.guild_id>0 AND d.total_damage>0"
          + " GROUP BY d.guild_id"
          + " ORDER BY total_damage DESC, first_achieved_at ASC, d.guild_id ASC";
    }
    return "SELECT d.guild_id, COALESCE(g.guild_id, '') AS guild_name,"
        + " COALESCE(g.level, 0) AS guild_level,"
        + " SUM(d.total_damage) AS total_damage,"
        + " COUNT(DISTINCT d.character_id) AS member_count,"
        + " MIN(d.updated_at) AS first_achieved_at"
        + " FROM wb_damage_log d"
        + " LEFT JOIN game_guild g ON g.id = d.guild_id"
        + " WHERE d.instance_id=? AND d.guild_id>0 AND d.total_damage>0"
        + " GROUP BY d.guild_id, g.guild_id, g.level"
        + " ORDER BY total_damage DESC, first_achieved_at ASC, d.guild_id ASC";
  }

  private static long countFrozenRows(Connection conn, long instanceId) throws SQLException {
    String sql = "SELECT COUNT(*) FROM " + SNAPSHOT_TABLE + " WHERE instance_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static List<GuildSnapshotEntry> readFrozenPage(
      Connection conn, long instanceId, PageWindow window) throws SQLException {
    String sql = "SELECT rank_pos, guild_id, guild_name, guild_level,"
        + " total_damage, member_count, first_achieved_at"
        + " FROM " + SNAPSHOT_TABLE
        + " WHERE instance_id=?"
        + " ORDER BY total_damage DESC, first_achieved_at ASC, guild_id ASC LIMIT ? OFFSET ?";
    List<GuildSnapshotEntry> out = new ArrayList<>(window.pageSize());
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setInt(2, window.pageSize());
      ps.setLong(3, window.offset());
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(new GuildSnapshotEntry(
              rs.getInt(1),
              rs.getLong(2),
              rs.getString(3),
              rs.getInt(4),
              rs.getLong(5),
              rs.getInt(6),
              rs.getLong(7)));
        }
      }
    }
    return List.copyOf(out);
  }

  private static long countLiveGuilds(Connection conn, long instanceId) throws SQLException {
    String sql = "SELECT COUNT(DISTINCT d.guild_id) FROM wb_damage_log d"
        + " WHERE d.instance_id=? AND d.guild_id>0 AND d.total_damage>0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static List<GuildSnapshotEntry> aggregateLiveGuildPage(
      Connection conn, long instanceId, PageWindow window) throws SQLException {
    boolean hasGuildTable = hasTable(conn, "game_guild");
    String sql = buildAggregateSql(hasGuildTable) + " LIMIT ? OFFSET ?";
    List<GuildSnapshotEntry> out = new ArrayList<>(window.pageSize());
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setInt(2, window.pageSize());
      ps.setLong(3, window.offset());
      try (ResultSet rs = ps.executeQuery()) {
        int rank = window.rankStart();
        while (rs.next()) {
          out.add(new GuildSnapshotEntry(
              rank++,
              rs.getLong(1),
              rs.getString(2),
              rs.getInt(3),
              rs.getLong(4),
              rs.getInt(5),
              rs.getLong(6)));
        }
      }
    }
    return List.copyOf(out);
  }

  static boolean hasTable(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }
}
