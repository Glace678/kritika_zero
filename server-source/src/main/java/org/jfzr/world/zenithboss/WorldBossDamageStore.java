// 【职责】在调用者写事务内更新世界领主血量和角色贡献。
// 【上下游】WorldBossService 传入活动窗口与本次伤害，输出更新后的状态。
// 【不变量】血量、击杀与贡献同一事务，原舍入与窗口判定保持不变。
// 【修改指南】根据普通命中、击杀、过期和事务失败回归再改写入次序。
package org.jfzr.world.zenithboss;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Optional;

import org.jfzr.world.zenithboss.WorldBossService.BossInstance;
import org.jfzr.world.zenithboss.WorldBossService.DamageResult;

final class WorldBossDamageStore {
  private WorldBossDamageStore() {}

  static long computeScaledDamage(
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

  static DamageResult recordScaledDamage(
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

  static DamageResult applyDamageTx(
      Connection conn,
      long instanceId,
      long characterId,
      String playerName,
      long guildId,
      int classType,
      long rawDamage,
      Instant now)
      throws SQLException {
    Optional<BossInstance> opt = WorldBossService.findById(conn, instanceId);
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
      WorldBossService.expireInstanceTx(conn, instanceId, sec);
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
}
