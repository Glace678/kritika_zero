// 【职责】维护世界领主开放、预告和领取窗口的实际 SQLite 顺序。
// 【上下游】WorldBossService 提供对外入口；奖励卡单独先看角色待领，再预告最近一场。
// 【不变量】激活中的窗口优先；普通面板优先往期结算，未待领奖卡优先下一场。
// 【修改指南】复测赛程重叠、合法领取和跨期开窗，勿用一个全局排序代替各入口契约。
package org.jfzr.world.zenithboss;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Optional;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;

import org.jfzr.world.zenithboss.WorldBossService.BossInstance;

final class WorldBossWindows {
  private WorldBossWindows() {}

  static Optional<BossInstance> ensureWindowAt(
      Connection conn, WorldBossCatalog catalog, Instant now) throws SQLException {
    if (conn == null || catalog == null || !catalog.enabled()) {
      return Optional.empty();
    }
    Instant clock = now == null ? Instant.now() : now;
    Optional<WorldBossCatalog.Window> win = catalog.scheduledWindow(clock, WorldBossService.SERVER_ZONE);
    if (win.isEmpty() || !win.get().contains(clock)) {
      if (WorldBossService.hasSchema(conn)) {
        expireOverdueTx(conn, clock.getEpochSecond());
      }
      return Optional.empty();
    }
    Optional<Integer> firstBoss = catalog.encounters().keySet().stream().min(Integer::compareTo);
    Optional<Integer> firstLevel = catalog.health().keySet().stream().min(Integer::compareTo);
    if (firstBoss.isEmpty() || firstLevel.isEmpty()) {
      return Optional.empty();
    }
    int bossIndex = firstBoss.get();
    int bossLevel = firstLevel.get();
    WorldBossCatalog.Encounter enc = catalog.encounters().get(bossIndex);
    Long hp = catalog.health().get(bossLevel);
    if (enc == null || hp == null || hp <= 0L) {
      return Optional.empty();
    }
    WorldBossService.ensureSchema(conn);
    expireOverdueTx(conn, clock.getEpochSecond());
    long ws = win.get().starts().getEpochSecond();
    long we = win.get().ends().getEpochSecond();
    Optional<BossInstance> existing = findByWindow(conn, bossIndex, ws);
    if (existing.isPresent() && existing.get().windowEndEpoch() == we) {
      return existing;
    }
    if (hasOverlappingActive(conn, ws, we)) {
      return latestInstance(conn, clock);
    }
    insertInstance(conn, bossIndex, bossLevel, enc.stage(), enc.npc(), hp, ws, we);
    return findByWindow(conn, bossIndex, ws);
  }

  static BossInstance spawnInstance(
      Database db,
      int bossIndex,
      int bossLevel,
      String stageId,
      String npcId,
      long maxHp,
      Instant starts,
      Instant ends,
      Instant now)
      throws SQLException {
    if (bossIndex < 0
        || bossLevel < 1
        || maxHp <= 0L
        || starts == null
        || ends == null
        || now == null
        || !ends.isAfter(starts)
        || !ends.isAfter(now)) {
      throw new IllegalArgumentException("Invalid world boss spawn parameters");
    }
    long ws = starts.getEpochSecond();
    long we = ends.getEpochSecond();
    long nowSec = now.getEpochSecond();
    if (we <= ws || we <= nowSec) {
      throw new IllegalArgumentException("Invalid world boss spawn parameters");
    }
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      WorldBossService.ensureSchema(conn);
      expireOverdueTx(conn, nowSec);
      Optional<BossInstance> existing = findByWindow(conn, bossIndex, ws);
      if (existing.isPresent()) {
        if (existing.get().windowEndEpoch() == we) {
          tx.commit();
          return existing.get();
        }
        throw new IllegalStateException("Conflicting world boss window for same start time");
      }
      if (hasOverlappingActive(conn, ws, we)) {
        throw new IllegalStateException("Overlapping active world boss window");
      }
      insertInstance(conn, bossIndex, bossLevel, stageId, npcId, maxHp, ws, we);
      BossInstance inst = findByWindow(conn, bossIndex, ws).orElseThrow();
      tx.commit();
      return inst;
    }
  }

  private static void insertInstance(
      Connection conn,
      int bossIndex,
      int bossLevel,
      String stageId,
      String npcId,
      long maxHp,
      long ws,
      long we)
      throws SQLException {
    String ins =
        "INSERT INTO wb_instances"
            + "(boss_index,boss_level,stage_id,npc_id,max_hp,current_hp,status,window_start,window_end)"
            + " VALUES(?,?,?,?,?,?,'ACTIVE',?,?)";
    try (PreparedStatement ps = conn.prepareStatement(ins)) {
      ps.setInt(1, bossIndex);
      ps.setInt(2, bossLevel);
      ps.setString(3, stageId == null ? "" : stageId);
      ps.setString(4, npcId == null ? "" : npcId);
      ps.setLong(5, maxHp);
      ps.setLong(6, maxHp);
      ps.setLong(7, ws);
      ps.setLong(8, we);
      if (ps.executeUpdate() != 1) {
        throw new IllegalStateException("Failed to insert world boss instance");
      }
    }
  }

  private static boolean hasOverlappingActive(Connection conn, long ws, long we)
      throws SQLException {
    String sql =
        "SELECT instance_id, boss_index, window_start, window_end FROM wb_instances"
            + " WHERE status='ACTIVE' AND window_start < ? AND window_end > ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, we);
      ps.setLong(2, ws);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static int expireOverdueTx(Connection conn, long epochSec) throws SQLException {
    String sql = "UPDATE wb_instances SET status='EXPIRED' WHERE status='ACTIVE' AND window_end<=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, epochSec);
      return ps.executeUpdate();
    }
  }

  static boolean expireInstanceTx(Connection conn, long instanceId, long epochSec)
      throws SQLException {
    String sql =
        "UPDATE wb_instances SET status='EXPIRED'"
            + " WHERE instance_id=? AND status='ACTIVE' AND window_end<=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setLong(2, epochSec);
      return ps.executeUpdate() > 0;
    }
  }

  private static BossInstance mapInstance(ResultSet rs) throws SQLException {
    return new BossInstance(
        rs.getLong(1), rs.getInt(2), rs.getInt(3), rs.getString(4), rs.getString(5),
        rs.getLong(6), rs.getLong(7), rs.getString(8), rs.getLong(9), rs.getLong(10),
        rs.getLong(11), rs.getString(12), rs.getLong(13), rs.getInt(14), rs.getLong(15));
  }

  private static final String SELECT_INST =
      "SELECT instance_id,boss_index,boss_level,stage_id,npc_id,max_hp,current_hp,status,"
          + "window_start,window_end,finish_character_id,finish_player_name,finish_guild_id,"
          + "finish_class_type,killed_at FROM wb_instances ";

  private static Optional<BossInstance> findByWindow(Connection conn, int bossIndex, long ws)
      throws SQLException {
    String sql = SELECT_INST + "WHERE boss_index=? AND window_start=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, bossIndex);
      ps.setLong(2, ws);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Optional.of(mapInstance(rs)) : Optional.empty();
      }
    }
  }

  static Optional<BossInstance> findById(Connection conn, long instanceId)
      throws SQLException {
    if (!WorldBossService.hasSchema(conn)) {
      return Optional.empty();
    }
    try (PreparedStatement ps = conn.prepareStatement(SELECT_INST + "WHERE instance_id=?")) {
      ps.setLong(1, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Optional.of(mapInstance(rs)) : Optional.empty();
      }
    }
  }

  static Optional<BossInstance> latestInstance(Connection conn, Instant now) throws SQLException {
    return visible(conn, now, false);
  }

  static Optional<BossInstance> nextRewardPreview(Connection conn, Instant now) throws SQLException {
    // The panel already looked for this character's pending reward. No pending reward: show the next event.
    return visible(conn, now, true);
  }

  private static Optional<BossInstance> visible(Connection conn, Instant now, boolean previewUpcoming)
      throws SQLException {
    if (!WorldBossService.hasSchema(conn)) return Optional.empty();
    String secondChoice = previewUpcoming
        ? " WHEN status='ACTIVE' AND window_start>?1 AND window_end>?1 THEN 1"
        : " WHEN status IN ('KILLED','EXPIRED') OR (status='ACTIVE' AND window_end<=?1) THEN 1";
    String ordered = SELECT_INST
        + "ORDER BY CASE WHEN status='ACTIVE' AND window_start<=?1 AND window_end>?1 THEN 0"
        + secondChoice + " ELSE 2 END,"
        + " CASE WHEN status='ACTIVE' AND window_start>?1 AND window_end>?1"
        + " THEN window_start ELSE -window_start END,"
        + " CASE WHEN status='ACTIVE' AND window_start>?1 AND window_end>?1"
        + " THEN instance_id ELSE -instance_id END LIMIT 1";
    try (var query = conn.prepareStatement(ordered)) {
      query.setLong(1, now.getEpochSecond());
      try (var row = query.executeQuery()) {
        return row.next() ? Optional.of(mapInstance(row)) : Optional.empty();
      }
    }
  }

  static Optional<BossInstance> latestUnclaimedRewardInstance(
      Connection conn, long characterId, Instant now) throws SQLException {
    if (!WorldBossService.hasSchema(conn) || characterId <= 0L) {
      return Optional.empty();
    }
    String sql =
        SELECT_INST
            + "i WHERE (i.status IN ('KILLED','EXPIRED')"
            + " OR (i.status='ACTIVE' AND i.window_end <= ?))"
            + " AND EXISTS (SELECT 1 FROM wb_damage_log d"
            + " WHERE d.instance_id=i.instance_id AND d.character_id=? AND d.total_damage > 0)"
            + " AND NOT EXISTS (SELECT 1 FROM wb_reward_claims c"
            + " WHERE c.instance_id=i.instance_id AND c.character_id=?)"
            + " ORDER BY i.instance_id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, now.getEpochSecond());
      ps.setLong(2, characterId);
      ps.setLong(3, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Optional.of(mapInstance(rs)) : Optional.empty();
      }
    }
  }

  static boolean hasOverdueActive(Connection conn, long epochSec) throws SQLException {
    if (!WorldBossService.hasSchema(conn)) {
      return false;
    }
    String sql = "SELECT 1 FROM wb_instances WHERE status='ACTIVE' AND window_end<=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, epochSec);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static boolean hasSupersededUnclaimedContribution(
      Connection conn, long latestInstanceId, long characterId, Instant now) throws SQLException {
    if (!WorldBossService.hasSchema(conn) || characterId <= 0L || latestInstanceId <= 0L) {
      return false;
    }
    String sql =
        "SELECT 1 FROM wb_damage_log d"
            + " JOIN wb_instances i ON i.instance_id=d.instance_id"
            + " LEFT JOIN wb_reward_claims c"
            + " ON c.instance_id=d.instance_id AND c.character_id=d.character_id"
            + " WHERE d.character_id=? AND d.total_damage>0 AND d.instance_id<?"
            + " AND c.character_id IS NULL"
            + " AND (i.status IN ('KILLED','EXPIRED') OR i.window_end<=?) LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, latestInstanceId);
      ps.setLong(3, now.getEpochSecond());
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }
}
