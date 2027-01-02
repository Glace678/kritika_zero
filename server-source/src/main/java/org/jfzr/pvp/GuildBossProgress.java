// 【职责】读取首领状态与成员进度、处理伤害和领取奖励。
// 【上下游】GuildExpeditionService 保留原入口，本模块只管具体业务。
// 【不变量】保留首领的参战租期、奖励金额、个人周上限和原存档。
// 【修改指南】先核对正常 SQLite 落盘与原 P12 报文，再改行为。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.game.GuildSync;
import org.jfzr.pvp.GuildExpeditionService.BossBattleOutcome;
import org.jfzr.pvp.GuildExpeditionService.BossStageSpec;

final class GuildBossProgress {
  private GuildBossProgress() {}

  record GuildActor(
      int guildId, int guildLevel, boolean novice, String grade, String playerName) {}

  record BossSpawnRow(
      int guildId, int stageLevel, String bossId, long maxHp, long remainingHp,
      String state, int playingCharacterId, String playingPlayerId,
      long lockExpiresAt, long spawnedAt) {}

  static long bossPoint(P12WaveStateDao dao, long guildId, long characterId) {
    if (dao == null || guildId <= 0L || characterId <= 0L) {
      return 0L;
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "guild_boss_member_progress")) {
        return 0L;
      }
      String sql = "SELECT boss_point FROM guild_boss_member_progress WHERE guild_id=? AND character_id=?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, guildId);
        ps.setLong(2, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? Math.max(0L, rs.getLong(1)) : 0L;
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read guild boss point", failure);
    }
  }

  static BossBattleOutcome recordGuildBossBattleResult(
      P12WaveStateDao dao, int guildId, int characterId, long damage, long nowMs) {
    if (dao == null || guildId <= 0 || characterId <= 0 || damage < 0L) {
      throw new BusinessRejectionException("Invalid guild boss battle result");
    }
    BossBattleOutcome outcome =
        dao.runAtomic(true, conn -> settleBossBattleAtomic(conn, guildId, characterId, damage, nowMs));
    GuildSync.refreshAfterBossPointChange(dao.database(), outcome.guildId());
    return outcome;
  }

  static boolean releaseGuildBossLock(
      P12WaveStateDao dao, int guildId, int characterId, long nowMs) {
    if (dao == null || guildId <= 0) {
      return false;
    }
    return dao.runAtomic(true, conn -> {
      if (!PvpMatchService.hasTable(conn, "guild_boss_spawn")) {
        return false;
      }
      String sql = "UPDATE guild_boss_spawn SET playing_character_id=0, playing_player_id='', "
          + "lock_expires_at=0 WHERE guild_id=? AND playing_character_id>0 "
          + "AND (playing_character_id=? OR (lock_expires_at>0 AND lock_expires_at<=?))";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, guildId);
        ps.setInt(2, characterId);
        ps.setLong(3, nowMs);
        return ps.executeUpdate() > 0;
      }
    });
  }

  static BossBattleOutcome settleBossBattleAtomic(
      Connection conn, int guildId, int characterId, long damage, long nowMs) throws SQLException {
    GuildExpeditionSchema.ensureGuildBossSchema(conn);
    GuildExpeditionRuns.requireGuildMember(conn, guildId, characterId);
    BossSpawnRow spawn = loadBossSpawn(conn, guildId);
    if (spawn == null || !"ACTIVE".equals(spawn.state()) || spawn.remainingHp() <= 0L) {
      throw new BusinessRejectionException("No active guild boss for guild " + guildId);
    }
    boolean heldByOther = spawn.playingCharacterId() > 0
        && spawn.playingCharacterId() != characterId
        && spawn.lockExpiresAt() > nowMs;
    if (heldByOther) {
      throw new BusinessRejectionException("Guild boss stage is locked by another member");
    }
    long effective = Math.min(damage, spawn.remainingHp());
    long nextHp = spawn.remainingHp() - effective;
    boolean defeated = nextHp == 0L;
    BossStageSpec spec = GuildExpeditionService.bossStageSpec(spawn.stageLevel());
    long damagePts = effective > 0L ? Math.max(1L, effective / 10_000L) : 0L;
    long clearPts = defeated && spec != null ? spec.clearBossPoint() : 0L;
    long deltaPts = damagePts + clearPts;
    updateBossAfterBattle(conn, guildId, nextHp, defeated);
    creditBossProgress(conn, guildId, characterId, deltaPts, defeated ? spawn.stageLevel() : 0, nowMs);
    if (defeated) {
      propagateGuildClearLevel(conn, guildId, spawn.stageLevel(), nowMs);
    }
    return new BossBattleOutcome(guildId, spawn.stageLevel(), nextHp, defeated, deltaPts);
  }

  private static void updateBossAfterBattle(
      Connection conn, int guildId, long nextHp, boolean defeated) throws SQLException {
    String sql = "UPDATE guild_boss_spawn SET boss_remaining_hp=?, state=?, "
        + "playing_character_id=0, playing_player_id='', lock_expires_at=0 WHERE guild_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, nextHp);
      ps.setString(2, defeated ? "CLEARED" : "ACTIVE");
      ps.setInt(3, guildId);
      ps.executeUpdate();
    }
  }

  private static void creditBossProgress(
      Connection conn, int guildId, int characterId, long deltaPts, int clearedStage, long nowMs)
      throws SQLException {
    String sql = "INSERT INTO guild_boss_member_progress("
        + "guild_id,character_id,boss_point,rewarded_level,highest_cleared_stage_level,"
        + "last_reward_reacquisitionable,updated_at) VALUES(?,?,?,0,?,0,?) "
        + "ON CONFLICT(guild_id,character_id) DO UPDATE SET "
        + "boss_point=boss_point+excluded.boss_point, "
        + "highest_cleared_stage_level=MAX(highest_cleared_stage_level,excluded.highest_cleared_stage_level), "
        + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, characterId);
      ps.setLong(3, deltaPts);
      ps.setInt(4, clearedStage);
      ps.setLong(5, nowMs);
      ps.executeUpdate();
    }
  }

  private static void propagateGuildClearLevel(
      Connection conn, int guildId, int clearedStage, long nowMs) throws SQLException {
    String sql = "UPDATE guild_boss_member_progress "
        + "SET highest_cleared_stage_level=MAX(highest_cleared_stage_level,?), "
        + "updated_at=? WHERE guild_id=? AND boss_point>0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, clearedStage);
      ps.setLong(2, nowMs);
      ps.setInt(3, guildId);
      ps.executeUpdate();
    }
  }

  static void handleGetGuildBossRewardInfo(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    overrides.put("RewardedLevel", 0L);
    overrides.put("BossPoint", 0L);
    overrides.put("HighestClearedStageLevel", 0L);
    overrides.put("LastRewardReacquisitionable", false);
    String weekKey = GuildExpeditionService.siegeCycleKey(System.currentTimeMillis());
    try (Connection conn = dao.database().open()) {
      GuildActor actor = loadGuildActor(conn, characterId, "");
      overrides.put("OidGuild", actor == null ? 0L : (long) actor.guildId());
      if (actor == null || actor.novice()) {
        return;
      }
      long rewardedLevel = 0L;
      if (PvpMatchService.hasTable(conn, "guild_boss_member_progress")) {
        String sql = "SELECT rewarded_level, boss_point, highest_cleared_stage_level, "
            + "last_reward_reacquisitionable FROM guild_boss_member_progress "
            + "WHERE guild_id=? AND character_id=?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
          ps.setInt(1, actor.guildId());
          ps.setInt(2, characterId);
          try (ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
              rewardedLevel = Math.max(0L, rs.getLong(1));
              overrides.put("BossPoint", Math.max(0L, rs.getLong(2)));
              overrides.put("HighestClearedStageLevel", Math.max(0L, rs.getLong(3)));
              overrides.put("LastRewardReacquisitionable", rs.getInt(4) != 0);
            }
          }
        }
      }
      if (PvpMatchService.hasTable(conn, "guild_boss_character_weekly_reward")) {
        rewardedLevel = Math.max(rewardedLevel,
            loadCharacterWeeklyBossRewardedLevel(conn, characterId, weekKey));
      }
      overrides.put("RewardedLevel", rewardedLevel);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read guild boss reward info", failure);
    }
  }

  static void handleRewardGuildBoss(
      P12WaveStateDao dao, int characterId, byte[] body, long nowMs, Map<String, Object> overrides) {
    int requestedLevel = readOptionalU32(body);
    long[] syncedGuildId = {0L};
    String weekKey = GuildExpeditionService.siegeCycleKey(nowMs);
    boolean claimed;
    try {
      claimed = dao.runAtomic(true, conn -> {
        GuildActor actor = loadGuildActor(conn, characterId, "");
        overrides.put("OidGuild", actor == null ? 0L : (long) actor.guildId());
        if (actor == null || actor.novice()) {
          return false;
        }
        GuildExpeditionSchema.ensureGuildBossSchema(conn);
        long[] progress = loadMemberBossProgress(conn, actor.guildId(), characterId);
        int guildRewarded = (int) progress[0];
        int highestCleared = (int) progress[1];
        long bossPoint = progress[2];
        if (bossPoint <= 0L) {
          return false;
        }
        int weeklyRewarded = loadCharacterWeeklyBossRewardedLevel(conn, characterId, weekKey);
        int effectiveRewarded = Math.max(guildRewarded, weeklyRewarded);
        int nextLevel = effectiveRewarded + 1;
        if (requestedLevel > 0 && requestedLevel != nextLevel) {
          return false;
        }
        BossStageSpec spec = GuildExpeditionService.bossStageSpec(nextLevel);
        if (spec == null || nextLevel > highestCleared) {
          return false;
        }
        if (!advanceCharacterWeeklyBossReward(conn, characterId, weekKey, nextLevel, actor.guildId(), nowMs)) {
          return false;
        }
        if (!advanceMemberBossRewardLevel(conn, actor.guildId(), characterId, nextLevel, nowMs)) {
          throw new BusinessRejectionException("MEMBER_BOSS_REWARD_CONFLICT");
        }
        PvpMatchStore.creditWalletIfPresent(conn, characterId, spec.rewardGold(), 0L);
        overrides.put("RewardedLevel", (long) nextLevel);
        syncedGuildId[0] = actor.guildId();
        return true;
      });
    } catch (BusinessRejectionException rejected) {
      claimed = false;
    }
    if (claimed) {
      overrides.put("Result", 0);
      if (syncedGuildId[0] > 0L) {
        GuildSync.refreshGuild(dao.database(), syncedGuildId[0]);
      }
      return;
    }
    overrides.put("Result", 1);
    overrides.put("zenith.suppressUnresolvedReply", true);
  }

  private static long[] loadMemberBossProgress(Connection conn, int guildId, int characterId)
      throws SQLException {
    String sql = "SELECT rewarded_level, highest_cleared_stage_level, boss_point "
        + "FROM guild_boss_member_progress WHERE guild_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next()
            ? new long[] {rs.getInt(1), rs.getInt(2), rs.getLong(3)}
            : new long[] {0L, 0L, 0L};
      }
    }
  }

  private static int loadCharacterWeeklyBossRewardedLevel(
      Connection conn, int characterId, String weekKey) throws SQLException {
    String sql = "SELECT max_rewarded_level FROM guild_boss_character_weekly_reward "
        + "WHERE character_id=? AND week_key=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, weekKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Math.max(0, rs.getInt(1)) : 0;
      }
    }
  }

  private static boolean advanceCharacterWeeklyBossReward(
      Connection conn, int characterId, String weekKey, int nextLevel, int guildId, long nowMs)
      throws SQLException {
    String sql = "INSERT INTO guild_boss_character_weekly_reward("
        + "character_id,week_key,max_rewarded_level,last_guild_id,updated_at) "
        + "VALUES(?,?,?,?,?) ON CONFLICT(character_id,week_key) DO UPDATE SET "
        + "max_rewarded_level=excluded.max_rewarded_level, "
        + "last_guild_id=excluded.last_guild_id, "
        + "updated_at=excluded.updated_at "
        + "WHERE guild_boss_character_weekly_reward.max_rewarded_level < excluded.max_rewarded_level";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, weekKey);
      ps.setInt(3, nextLevel);
      ps.setInt(4, guildId);
      ps.setLong(5, nowMs);
      return ps.executeUpdate() == 1;
    }
  }

  private static boolean advanceMemberBossRewardLevel(
      Connection conn, int guildId, int characterId, int nextLevel, long nowMs)
      throws SQLException {
    String sql = "UPDATE guild_boss_member_progress "
        + "SET rewarded_level=?, last_reward_reacquisitionable=0, updated_at=? "
        + "WHERE guild_id=? AND character_id=? AND boss_point>0 "
        + "AND rewarded_level<? AND highest_cleared_stage_level>=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, nextLevel);
      ps.setLong(2, nowMs);
      ps.setInt(3, guildId);
      ps.setInt(4, characterId);
      ps.setInt(5, nextLevel);
      ps.setInt(6, nextLevel);
      return ps.executeUpdate() == 1;
    }
  }

  static GuildActor loadGuildActor(Connection conn, int characterId, String fallbackName)
      throws SQLException {
    if (characterId <= 0 || !PvpMatchService.hasTable(conn, "guild_member")
        || !PvpMatchService.hasTable(conn, "game_guild")) {
      return null;
    }
    String sql = "SELECT g.id, g.level, g.novice, m.grade FROM guild_member m "
        + "JOIN game_guild g ON g.id = m.guild_id WHERE m.character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        String name = resolveCharacterName(conn, characterId, fallbackName);
        return new GuildActor(
            rs.getInt(1), rs.getInt(2), rs.getInt(3) != 0, rs.getString(4), name);
      }
    }
  }

  private static String resolveCharacterName(Connection conn, int characterId, String fallbackName)
      throws SQLException {
    if (PvpMatchService.hasTable(conn, "game_character") && GuildExpeditionService.hasColumn(conn, "game_character", "name")) {
      try (PreparedStatement ps = conn.prepareStatement("SELECT name FROM game_character WHERE id=?")) {
        ps.setInt(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next() && rs.getString(1) != null && !rs.getString(1).isBlank()) {
            return rs.getString(1);
          }
        }
      }
    }
    return fallbackName == null ? "" : fallbackName;
  }

  static BossSpawnRow loadBossSpawn(Connection conn, int guildId) throws SQLException {
    String sql = "SELECT guild_id, stage_level, boss_id, boss_max_hp, boss_remaining_hp, state, "
        + "playing_character_id, playing_player_id, lock_expires_at, spawned_at "
        + "FROM guild_boss_spawn WHERE guild_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new BossSpawnRow(
            rs.getInt(1), rs.getInt(2), rs.getString(3), rs.getLong(4), rs.getLong(5),
            rs.getString(6), rs.getInt(7), rs.getString(8), rs.getLong(9), rs.getLong(10));
      }
    }
  }

  static int readOptionalU32(byte[] body) {
    if (body == null || body.length < 4) {
      return 0;
    }
    int raw = (body[0] & 0xFF)
        | ((body[1] & 0xFF) << 8)
        | ((body[2] & 0xFF) << 16)
        | ((body[3] & 0xFF) << 24);
    return Math.max(0, raw);
  }
}
