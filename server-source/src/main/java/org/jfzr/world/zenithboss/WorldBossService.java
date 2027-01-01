/* 【模块职责】维护世界领主排期实例、共享血量池、伤害贡献榜和幂等奖励领取的 SQLite 事务。
 * 【上游入口与下游输出】供 WorldBossQueries 与路由层调用；输出实例视图、排行、领取结果及回执数据。
 * 【线程模型与不变量】所有变更走 WriteTxn(BEGIN IMMEDIATE)；已击杀或过期拒绝记伤，重复领奖严格幂等。
 * 【安全修改指南（供人类与轻量 AI 阅读）】勿信客户端上报的击杀状态或奖励数额；查询空态时不得建表或写库。
 */

package org.jfzr.world.zenithboss;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.WriteTxn;

public final class WorldBossService {
  static final ZoneOffset SERVER_ZONE = ZoneOffset.ofHours(8);

  public record BossInstance(
      long instanceId,
      int bossIndex,
      int bossLevel,
      String stageId,
      String npcId,
      long maxHp,
      long currentHp,
      String status,
      long windowStartEpoch,
      long windowEndEpoch,
      long finishCharacterId,
      String finishPlayerName,
      long finishGuildId,
      int finishClassType,
      long killedAtEpoch) {
    public boolean activeAt(Instant now) {
      long sec = now.getEpochSecond();
      return "ACTIVE".equals(status) && sec >= windowStartEpoch && sec < windowEndEpoch;
    }

    public boolean claimable() {
      return "KILLED".equals(status) || "EXPIRED".equals(status);
    }

    public String effectiveStatus(Instant now) {
      if ("ACTIVE".equals(status)) {
        long sec = now.getEpochSecond();
        if (sec < windowStartEpoch) {
          return "SCHEDULED";
        }
        if (sec >= windowEndEpoch) {
          return "EXPIRED";
        }
      }
      return status;
    }

    public boolean claimableAt(Instant now) {
      String effective = effectiveStatus(now);
      return "KILLED".equals(effective) || "EXPIRED".equals(effective);
    }
  }

  public record DamageEntry(
      int rank,
      long characterId,
      String playerName,
      long guildId,
      int classType,
      long totalDamage,
      int hitCount,
      double sharePercent) {}

  public record GuildDamageEntry(
      int rank,
      long guildId,
      long totalDamage,
      int memberCount,
      double sharePercent) {
    public GuildDamageEntry(int rank, long guildId, long totalDamage, int memberCount) {
      this(rank, guildId, totalDamage, memberCount, 0.0);
    }
  }

  record GuildMeta(String name, int level) {}

  public record PageResult<T>(
      List<T> items,
      int pageIndex,
      int pageSize,
      int pageCount,
      long totalCount) {
    public PageResult {
      items = List.copyOf(items);
    }
  }
  public record DamageResult(
      boolean applied,
      String reason,
      long appliedDamage,
      long remainingHp,
      boolean killedNow,
      String status) {}

  public record RewardClaimResult(
      boolean claimed,
      boolean alreadyClaimed,
      String reason,
      int rank,
      int finishBonusPoints,
      int rewardPoints,
      List<WorldBossCatalog.Item> items) {}

  private WorldBossService() {}

  public static void ensureSchema(Database db) throws SQLException {
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      ensureSchema(conn);
      tx.commit();
    }
  }

  public static void ensureSchema(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS wb_instances ("
              + "instance_id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "boss_index INTEGER NOT NULL, boss_level INTEGER NOT NULL,"
              + "stage_id TEXT NOT NULL, npc_id TEXT NOT NULL,"
              + "max_hp INTEGER NOT NULL CHECK(max_hp > 0),"
              + "current_hp INTEGER NOT NULL CHECK(current_hp >= 0),"
              + "status TEXT NOT NULL CHECK(status IN ('ACTIVE','KILLED','EXPIRED')),"
              + "window_start INTEGER NOT NULL, window_end INTEGER NOT NULL,"
              + "finish_character_id INTEGER NOT NULL DEFAULT 0,"
              + "finish_player_name TEXT NOT NULL DEFAULT '',"
              + "finish_guild_id INTEGER NOT NULL DEFAULT 0,"
              + "finish_class_type INTEGER NOT NULL DEFAULT 0,"
              + "killed_at INTEGER NOT NULL DEFAULT 0,"
              + "UNIQUE(boss_index, window_start))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS wb_damage_log ("
              + "instance_id INTEGER NOT NULL, character_id INTEGER NOT NULL,"
              + "player_name TEXT NOT NULL, guild_id INTEGER NOT NULL DEFAULT 0,"
              + "class_type INTEGER NOT NULL DEFAULT 0,"
              + "total_damage INTEGER NOT NULL DEFAULT 0 CHECK(total_damage >= 0),"
              + "hit_count INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL,"
              + "PRIMARY KEY(instance_id, character_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS wb_reward_claims ("
              + "instance_id INTEGER NOT NULL, character_id INTEGER NOT NULL,"
              + "rank_pos INTEGER NOT NULL, finish_bonus INTEGER NOT NULL,"
              + "reward_points INTEGER NOT NULL, reward_items TEXT NOT NULL,"
              + "claimed_at INTEGER NOT NULL, PRIMARY KEY(instance_id, character_id))");
    }
  }

  static boolean hasSchema(Connection conn) throws SQLException {
    return hasTable(conn, "wb_instances");
  }

  static boolean hasTable(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT count(*) FROM sqlite_master WHERE type='table' AND name=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) == 1;
      }
    }
  }

  static Map<Long, GuildMeta> loadGuildMeta(Connection conn, List<GuildDamageEntry> rows)
      throws SQLException {
    if (rows == null || rows.isEmpty() || !hasTable(conn, "game_guild")) {
      return Map.of();
    }
    List<Long> ids = new ArrayList<>(rows.size());
    for (GuildDamageEntry row : rows) {
      if (row.guildId() > 0L) {
        ids.add(row.guildId());
      }
    }
    if (ids.isEmpty()) {
      return Map.of();
    }
    String placeholders = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
    String sql =
        "SELECT id, COALESCE(guild_id, ''), COALESCE(level, 0) FROM game_guild WHERE id IN ("
            + placeholders + ")";
    Map<Long, GuildMeta> out = new HashMap<>(ids.size());
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < ids.size(); i++) {
        ps.setLong(i + 1, ids.get(i));
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String name = rs.getString(2);
          out.put(rs.getLong(1), new GuildMeta(name == null ? "" : name, rs.getInt(3)));
        }
      }
    }
    return out;
  }

  public static long computeScaledDamage(
      WorldBossCatalog catalog, long rawDamage, boolean isElemental) {
    if (rawDamage <= 0L) {
      return 0L;
    }
    if (catalog == null) {
      return rawDamage;
    }
    int divideFactor = Math.max(1, catalog.divideFactor());
    double bonusRate = isElemental ? catalog.elemental() : catalog.physical();
    if (!Double.isFinite(bonusRate) || bonusRate <= 0.0) {
      return 0L;
    }
    double scaled = ((double) rawDamage * bonusRate) / divideFactor;
    if (!Double.isFinite(scaled) || scaled <= 0.0) {
      return 0L;
    }
    if (scaled >= (double) Long.MAX_VALUE) {
      return Long.MAX_VALUE;
    }
    return Math.max(1L, (long) Math.floor(scaled));
  }

  public static DamageResult recordScaledDamage(
      Connection conn,
      WorldBossCatalog catalog,
      long instanceId,
      String charId,
      String guildId,
      long rawDamage,
      boolean isElemental,
      Instant now)
      throws SQLException {
    long characterId = parsePositiveLong(charId);
    long scaledDamage = computeScaledDamage(catalog, rawDamage, isElemental);
    if (conn == null || characterId <= 0L || scaledDamage <= 0L) {
      return new DamageResult(false, "invalid_damage", 0L, 0L, false, "REJECTED");
    }
    long parsedGuildId = parsePositiveLong(guildId);
    Instant clock = now == null ? Instant.now() : now;
    return applyDamageTx(conn, instanceId, characterId, "", parsedGuildId, 0, scaledDamage, clock);
  }

  public static DamageResult recordScaledDamage(
      Database db,
      WorldBossCatalog catalog,
      long instanceId,
      long characterId,
      String playerName,
      long guildId,
      int classType,
      long rawDamage,
      boolean isElemental,
      Instant now)
      throws SQLException {
    long scaledDamage = computeScaledDamage(catalog, rawDamage, isElemental);
    if (db == null || characterId <= 0L || scaledDamage <= 0L) {
      return new DamageResult(false, "invalid_damage", 0L, 0L, false, "REJECTED");
    }
    return recordDamage(
        db, instanceId, characterId, playerName, guildId, classType, scaledDamage,
        now == null ? Instant.now() : now);
  }

  public static Optional<BossInstance> ensureWindowAt(
      Database db, WorldBossCatalog catalog, Instant now) throws SQLException {
    if (db == null || catalog == null || !catalog.enabled()) {
      return Optional.empty();
    }
    Instant clock = now == null ? Instant.now() : now;
    Optional<WorldBossCatalog.Window> win = catalog.scheduledWindow(clock, SERVER_ZONE);
    if (win.isEmpty() || !win.get().contains(clock)) {
      expireOverdue(db, clock);
      return Optional.empty();
    }
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      Optional<BossInstance> res = ensureWindowAt(conn, catalog, clock);
      tx.commit();
      return res;
    }
  }

  public static Optional<BossInstance> ensureWindowAt(
      Connection conn, WorldBossCatalog catalog, Instant now) throws SQLException {
    if (conn == null || catalog == null || !catalog.enabled()) {
      return Optional.empty();
    }
    Instant clock = now == null ? Instant.now() : now;
    Optional<WorldBossCatalog.Window> win = catalog.scheduledWindow(clock, SERVER_ZONE);
    if (win.isEmpty() || !win.get().contains(clock)) {
      if (hasSchema(conn)) {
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
    ensureSchema(conn);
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

  private static long parsePositiveLong(String raw) {
    if (raw == null || raw.isBlank()) {
      return 0L;
    }
    try {
      long parsed = Long.parseLong(raw.trim());
      return parsed > 0L ? parsed : 0L;
    } catch (NumberFormatException invalid) {
      return 0L;
    }
  }

  public static Optional<BossInstance> spawnForWindow(
      Database db, WorldBossCatalog catalog, Instant now, int bossIndex, int bossLevel)
      throws SQLException {
    if (catalog == null || !catalog.enabled()) {
      return Optional.empty();
    }
    Optional<WorldBossCatalog.Window> win = catalog.scheduledWindow(now, SERVER_ZONE);
    if (win.isEmpty() || !win.get().contains(now)) {
      return Optional.empty();
    }
    WorldBossCatalog.Encounter enc = catalog.encounters().get(bossIndex);
    Long hp = catalog.health().get(bossLevel);
    if (enc == null || hp == null || hp <= 0L) {
      return Optional.empty();
    }
    WorldBossCatalog.Window w = win.get();
    return Optional.of(
        spawnInstance(
            db, bossIndex, bossLevel, enc.stage(), enc.npc(), hp, w.starts(), w.ends(), now));
  }

  public static BossInstance spawnInstance(
      Database db,
      int bossIndex,
      int bossLevel,
      String stageId,
      String npcId,
      long maxHp,
      Instant starts,
      Instant ends)
      throws SQLException {
    return spawnInstance(
        db, bossIndex, bossLevel, stageId, npcId, maxHp, starts, ends, Instant.now());
  }

  public static BossInstance spawnInstance(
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
      ensureSchema(conn);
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

  public static int expireOverdue(Database db, Instant now) throws SQLException {
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      if (!hasSchema(conn)) {
        return 0;
      }
      int updated = expireOverdueTx(conn, now.getEpochSecond());
      tx.commit();
      return updated;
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

  public static Optional<BossInstance> findById(Connection conn, long instanceId)
      throws SQLException {
    if (!hasSchema(conn)) {
      return Optional.empty();
    }
    try (PreparedStatement ps = conn.prepareStatement(SELECT_INST + "WHERE instance_id=?")) {
      ps.setLong(1, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Optional.of(mapInstance(rs)) : Optional.empty();
      }
    }
  }

  public static Optional<BossInstance> latestInstance(Connection conn) throws SQLException {
    return latestInstance(conn, Instant.now());
  }

  public static Optional<BossInstance> latestInstance(Connection conn, Instant now)
      throws SQLException {
    if (!hasSchema(conn)) {
      return Optional.empty();
    }
    long nowSec = now.getEpochSecond();
    String sql =
        SELECT_INST
            + "ORDER BY CASE"
            + " WHEN status='ACTIVE' AND window_start <= ? AND window_end > ? THEN 0"
            + " WHEN status IN ('KILLED','EXPIRED') OR (status='ACTIVE' AND window_end <= ?) THEN 1"
            + " ELSE 2 END ASC,"
            + " CASE WHEN status='ACTIVE' AND window_start > ? AND window_end > ?"
            + " THEN window_start ELSE -window_start END ASC,"
            + " CASE WHEN status='ACTIVE' AND window_start > ? AND window_end > ?"
            + " THEN instance_id ELSE -instance_id END ASC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, nowSec);
      ps.setLong(2, nowSec);
      ps.setLong(3, nowSec);
      ps.setLong(4, nowSec);
      ps.setLong(5, nowSec);
      ps.setLong(6, nowSec);
      ps.setLong(7, nowSec);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Optional.of(mapInstance(rs)) : Optional.empty();
      }
    }
  }

  public static Optional<BossInstance> latestUnclaimedRewardInstance(
      Connection conn, long characterId, Instant now) throws SQLException {
    if (!hasSchema(conn) || characterId <= 0L) {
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

  public static DamageResult recordDamage(
      Database db,
      long instanceId,
      long characterId,
      String playerName,
      long guildId,
      int classType,
      long rawDamage,
      Instant now)
      throws SQLException {
    if (characterId <= 0L || rawDamage <= 0L) {
      return new DamageResult(false, "invalid_damage", 0L, 0L, false, "REJECTED");
    }
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      DamageResult result = applyDamageTx(
          conn, instanceId, characterId, playerName, guildId, classType, rawDamage, now);
      tx.commit();
      return result;
    }
  }

  private static DamageResult applyDamageTx(
      Connection conn,
      long instanceId,
      long characterId,
      String playerName,
      long guildId,
      int classType,
      long rawDamage,
      Instant now)
      throws SQLException {
    Optional<BossInstance> opt = findById(conn, instanceId);
    if (opt.isEmpty()) {
      return new DamageResult(false, "not_found", 0L, 0L, false, "MISSING");
    }
    BossInstance inst = opt.get();
    if (!"ACTIVE".equals(inst.status())) {
      return new DamageResult(false, "not_active", 0L, inst.currentHp(), false, inst.status());
    }
    long sec = now.getEpochSecond();
    if (sec < inst.windowStartEpoch()) {
      return new DamageResult(false, "outside_window", 0L, inst.currentHp(), false, inst.status());
    }
    if (sec >= inst.windowEndEpoch()) {
      expireInstanceTx(conn, instanceId, sec);
      return new DamageResult(false, "outside_window", 0L, inst.currentHp(), false, "EXPIRED");
    }
    long applied = Math.min(rawDamage, inst.currentHp());
    long remaining = inst.currentHp() - applied;
    boolean killedNow = remaining == 0L;
    String nextStatus = killedNow ? "KILLED" : "ACTIVE";
    updateHp(conn, instanceId, remaining, nextStatus, killedNow, characterId, playerName, guildId, classType, sec);
    upsertDamage(conn, instanceId, characterId, playerName, guildId, classType, applied, now.toEpochMilli());
    return new DamageResult(true, killedNow ? "killed" : "applied", applied, remaining, killedNow, nextStatus);
  }

  private static void updateHp(
      Connection conn,
      long instanceId,
      long remaining,
      String nextStatus,
      boolean killedNow,
      long characterId,
      String playerName,
      long guildId,
      int classType,
      long sec)
      throws SQLException {
    String sql = killedNow
        ? "UPDATE wb_instances SET current_hp=?,status=?,finish_character_id=?,finish_player_name=?,"
            + "finish_guild_id=?,finish_class_type=?,killed_at=? WHERE instance_id=?"
        : "UPDATE wb_instances SET current_hp=?,status=? WHERE instance_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, remaining);
      ps.setString(2, nextStatus);
      if (killedNow) {
        ps.setLong(3, characterId);
        ps.setString(4, playerName == null ? "" : playerName);
        ps.setLong(5, guildId);
        ps.setInt(6, classType);
        ps.setLong(7, sec);
        ps.setLong(8, instanceId);
      } else {
        ps.setLong(3, instanceId);
      }
      ps.executeUpdate();
    }
  }

  private static void upsertDamage(
      Connection conn,
      long instanceId,
      long characterId,
      String playerName,
      long guildId,
      int classType,
      long applied,
      long millis)
      throws SQLException {
    String sql =
        "INSERT INTO wb_damage_log(instance_id,character_id,player_name,guild_id,class_type,total_damage,hit_count,updated_at)"
            + " VALUES(?,?,?,?,?,?,1,?) ON CONFLICT(instance_id,character_id) DO UPDATE SET"
            + " player_name=excluded.player_name,guild_id=excluded.guild_id,class_type=excluded.class_type,"
            + " total_damage=total_damage+excluded.total_damage,hit_count=hit_count+1,"
            + " updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setLong(2, characterId);
      ps.setString(3, playerName == null ? "" : playerName);
      ps.setLong(4, guildId);
      ps.setInt(5, classType);
      ps.setLong(6, applied);
      ps.setLong(7, millis);
      ps.executeUpdate();
    }
  }

  public static List<DamageEntry> leaderboard(Database db, long instanceId, int limit)
      throws SQLException {
    try (Connection conn = db.open()) {
      return leaderboard(conn, instanceId, limit);
    }
  }

  static List<DamageEntry> leaderboard(Connection conn, long instanceId, int limit)
      throws SQLException {
    if (!hasSchema(conn) || limit <= 0) {
      return List.of();
    }
    // The displayed rows and all contributors must be from the same SQLite snapshot.
    String sql =
        "SELECT character_id,player_name,guild_id,class_type,total_damage,hit_count,"
            + " SUM(total_damage) OVER () AS all_damage FROM wb_damage_log WHERE instance_id=?"
            + " ORDER BY total_damage DESC, updated_at ASC, character_id ASC LIMIT ?";
    List<DamageEntry> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setInt(2, limit);
      try (ResultSet rs = ps.executeQuery()) {
        int rank = 1;
        while (rs.next()) {
          long dmg = rs.getLong(5);
          long total = rs.getLong("all_damage");
          double pct = total > 0L ? (dmg * 100.0) / total : 0.0;
          out.add(new DamageEntry(rank++, rs.getLong(1), rs.getString(2), rs.getLong(3),
              rs.getInt(4), dmg, rs.getInt(6), pct));
        }
      }
    }
    return List.copyOf(out);
  }

  public static PageResult<DamageEntry> leaderboardPage(
      Database db, long instanceId, int pageIndex, int pageSize) throws SQLException {
    try (Connection conn = db.open()) {
      return leaderboardPage(conn, instanceId, pageIndex, pageSize);
    }
  }

  static PageResult<DamageEntry> leaderboardPage(
      Connection conn, long instanceId, int pageIndex, int pageSize) throws SQLException {
    int safePage = Math.max(1, pageIndex);
    int safeSize = Math.max(1, Math.min(100, pageSize));
    if (!hasSchema(conn)) {
      return new PageResult<>(List.of(), safePage, safeSize, 0, 0L);
    }
    long offset = (safePage - 1L) * safeSize;
    String sql =
        "WITH base AS ("
            + " SELECT character_id,player_name,guild_id,class_type,total_damage,hit_count,"
            + " ROW_NUMBER() OVER (ORDER BY total_damage DESC, updated_at ASC, character_id ASC) AS rn"
            + " FROM wb_damage_log WHERE instance_id=?"
            + "), summary AS ("
            + " SELECT COUNT(*) AS total_rows, COALESCE(SUM(total_damage), 0) AS all_damage FROM base"
            + ") SELECT s.total_rows, s.all_damage, b.rn,"
            + " b.character_id, b.player_name, b.guild_id, b.class_type, b.total_damage, b.hit_count"
            + " FROM summary s LEFT JOIN base b ON b.rn > ? AND b.rn <= ? ORDER BY b.rn ASC";
    List<DamageEntry> out = new ArrayList<>();
    long totalCount = 0L;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setLong(2, offset);
      ps.setLong(3, offset + safeSize);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          totalCount = rs.getLong(1);
          if (rs.getObject(3) == null) {
            continue;
          }
          long allDamage = rs.getLong(2);
          long dmg = rs.getLong(8);
          double pct = allDamage > 0L ? (dmg * 100.0) / allDamage : 0.0;
          int rank = (int) Math.min(Integer.MAX_VALUE, offset + out.size() + 1L);
          out.add(new DamageEntry(rank, rs.getLong(4), rs.getString(5), rs.getLong(6),
              rs.getInt(7), dmg, rs.getInt(9), pct));
        }
      }
    }
    return new PageResult<>(out, safePage, safeSize, computePageCount(totalCount, safeSize), totalCount);
  }

  public static PageResult<GuildDamageEntry> guildLeaderboardPage(
      Database db, long instanceId, int pageIndex, int pageSize) throws SQLException {
    try (Connection conn = db.open()) {
      return guildLeaderboardPage(conn, instanceId, pageIndex, pageSize);
    }
  }

  static PageResult<GuildDamageEntry> guildLeaderboardPage(
      Connection conn, long instanceId, int pageIndex, int pageSize) throws SQLException {
    int safePage = Math.max(1, pageIndex);
    int safeSize = Math.max(1, Math.min(100, pageSize));
    if (!hasSchema(conn)) {
      return new PageResult<>(List.of(), safePage, safeSize, 0, 0L);
    }
    long offset = (safePage - 1L) * safeSize;
    String sql =
        "WITH agg AS ("
            + " SELECT guild_id, SUM(total_damage) AS guild_damage, COUNT(*) AS member_count,"
            + " MAX(updated_at) AS last_updated_at FROM wb_damage_log"
            + " WHERE instance_id=? AND guild_id IS NOT NULL AND guild_id != '' AND guild_id > 0"
            + " AND total_damage > 0 GROUP BY guild_id"
            + "), ranked AS ("
            + " SELECT guild_id, guild_damage, member_count,"
            + " ROW_NUMBER() OVER (ORDER BY guild_damage DESC, last_updated_at ASC, guild_id ASC) AS rn"
            + " FROM agg"
            + "), summary AS ("
            + " SELECT COUNT(*) AS total_rows, COALESCE(SUM(guild_damage), 0) AS all_damage FROM agg"
            + ") SELECT s.total_rows, s.all_damage, r.rn, r.guild_id, r.guild_damage, r.member_count"
            + " FROM summary s LEFT JOIN ranked r ON r.rn > ? AND r.rn <= ? ORDER BY r.rn ASC";
    List<GuildDamageEntry> out = new ArrayList<>();
    long totalCount = 0L;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setLong(2, offset);
      ps.setLong(3, offset + safeSize);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          totalCount = rs.getLong(1);
          if (rs.getObject(3) == null) {
            continue;
          }
          long allDamage = rs.getLong(2);
          long dmg = rs.getLong(5);
          double pct = allDamage > 0L ? (dmg * 100.0) / allDamage : 0.0;
          int rank = (int) Math.min(Integer.MAX_VALUE, offset + out.size() + 1L);
          out.add(new GuildDamageEntry(rank, rs.getLong(4), dmg, rs.getInt(6), pct));
        }
      }
    }
    return new PageResult<>(out, safePage, safeSize, computePageCount(totalCount, safeSize), totalCount);
  }

  private static int computePageCount(long totalCount, int pageSize) {
    if (totalCount <= 0L) {
      return 0;
    }
    long pages = (totalCount + pageSize - 1L) / pageSize;
    return pages > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) pages;
  }

  static long totalDamage(Connection conn, long instanceId) throws SQLException {
    String sql = "SELECT coalesce(sum(total_damage),0) FROM wb_damage_log WHERE instance_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  static long playerDamage(Connection conn, long instanceId, long characterId) throws SQLException {
    if (!hasSchema(conn) || characterId <= 0L) {
      return 0L;
    }
    String sql = "SELECT total_damage FROM wb_damage_log WHERE instance_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  static long playerGuildId(Connection conn, long instanceId, long characterId)
      throws SQLException {
    if (!hasSchema(conn) || characterId <= 0L) {
      return 0L;
    }
    String sql = "SELECT guild_id FROM wb_damage_log WHERE instance_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  static boolean hasClaimed(Connection conn, long instanceId, long characterId) throws SQLException {
    if (!hasSchema(conn) || characterId <= 0L) {
      return false;
    }
    String sql = "SELECT count(*) FROM wb_reward_claims WHERE instance_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) == 1;
      }
    }
  }

  public static RewardClaimResult claimReward(
      Database db, long instanceId, long characterId, WorldBossCatalog catalog, Instant now)
      throws SQLException {
    if (characterId <= 0L) {
      return new RewardClaimResult(false, false, "invalid_character", 0, 0, 0, List.of());
    }
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      RewardClaimResult res = WorldBossRewards.claimTx(conn, instanceId, characterId, catalog, now);
      tx.commit();
      return res;
    } catch (RewardInventory.Full full) {
      return new RewardClaimResult(false, false, "inventory_full", 0, 0, 0, List.of());
    }
  }

  static boolean hasOverdueActive(Connection conn, long epochSec) throws SQLException {
    if (!hasSchema(conn)) {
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

  static long contributorCount(Connection conn, long instanceId) throws SQLException {
    if (!hasSchema(conn)) {
      return 0L;
    }
    String sql = "SELECT count(*) FROM wb_damage_log WHERE instance_id=? AND total_damage>0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  static long guildCount(Connection conn, long instanceId) throws SQLException {
    if (!hasSchema(conn)) {
      return 0L;
    }
    String sql =
        "SELECT count(DISTINCT guild_id) FROM wb_damage_log"
            + " WHERE instance_id=? AND guild_id IS NOT NULL AND guild_id != ''"
            + " AND guild_id>0 AND total_damage>0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  static List<GuildDamageEntry> guildLeaderboard(Connection conn, long instanceId, int limit)
      throws SQLException {
    if (!hasSchema(conn) || limit <= 0) {
      return List.of();
    }
    String sql =
        "SELECT guild_id, SUM(total_damage) AS guild_dmg, COUNT(*) AS members"
            + " FROM wb_damage_log WHERE instance_id=? AND guild_id IS NOT NULL AND guild_id != ''"
            + " AND guild_id>0 AND total_damage>0"
            + " GROUP BY guild_id ORDER BY guild_dmg DESC, MAX(updated_at) ASC, guild_id ASC LIMIT ?";
    List<GuildDamageEntry> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setInt(2, limit);
      try (ResultSet rs = ps.executeQuery()) {
        int rank = 1;
        while (rs.next()) {
          out.add(new GuildDamageEntry(rank++, rs.getLong(1), rs.getLong(2), rs.getInt(3)));
        }
      }
    }
    return List.copyOf(out);
  }

  static GuildDamageEntry guildRankFor(Connection conn, long instanceId, long guildId)
      throws SQLException {
    if (!hasSchema(conn) || guildId <= 0L) {
      return null;
    }
    for (GuildDamageEntry entry : guildLeaderboard(conn, instanceId, Integer.MAX_VALUE)) {
      if (entry.guildId() == guildId) {
        return entry;
      }
    }
    return null;
  }

  static boolean hasSupersededUnclaimedContribution(
      Connection conn, long latestInstanceId, long characterId, Instant now) throws SQLException {
    if (!hasSchema(conn) || characterId <= 0L || latestInstanceId <= 0L) {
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
