// 【职责】办理公会首领召唤、开启关卡与战况响应。
// 【上下游】GuildExpeditionService 保留原入口，本模块只管具体业务。
// 【不变量】沿用原金币消耗、召唤条件、关卡等级与租期。
// 【修改指南】先核对正常 SQLite 落盘与原 P12 报文，再改行为。
package org.jfzr.pvp;

import static org.jfzr.pvp.GuildExpeditionService.AUTH_KEY_SIEGE;
import static org.jfzr.pvp.GuildExpeditionService.DEFAULT_BOSS_LOCK_LEASE_MS;
import static org.jfzr.pvp.GuildExpeditionService.OP_GET_GUILD_BOSS_INFOS;
import static org.jfzr.pvp.GuildExpeditionService.OP_GET_GUILD_BOSS_REWARD_INFO;
import static org.jfzr.pvp.GuildExpeditionService.OP_IS_BOSS_STAGE_STARTABLE;
import static org.jfzr.pvp.GuildExpeditionService.OP_REWARD_GUILD_BOSS;
import static org.jfzr.pvp.GuildExpeditionService.OP_START_BOSS_STAGE;
import static org.jfzr.pvp.GuildExpeditionService.OP_SUMMON_GUILD_BOSS;
import static org.jfzr.pvp.GuildExpeditionService.SPAWN_INFO_TYPE16;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.game.GuildSync;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.GuildBossProgress.BossSpawnRow;
import org.jfzr.pvp.GuildBossProgress.GuildActor;
import org.jfzr.pvp.GuildExpeditionService.BossStageSpec;
import org.jfzr.session.Session;

final class GuildBossStages {
  private GuildBossStages() {}

  static void handleGuildBossPacket(
      P12WaveStateDao dao, int characterId, Session session, Packet packet,
      Map<String, Object> overrides) {
    long nowMs = System.currentTimeMillis();
    switch (packet.opcode()) {
      case OP_SUMMON_GUILD_BOSS ->
          handleSummonGuildBoss(dao, characterId, packet.body(), nowMs, overrides);
      case OP_GET_GUILD_BOSS_INFOS ->
          handleGetGuildBossInfos(dao, characterId, nowMs, overrides);
      case OP_IS_BOSS_STAGE_STARTABLE ->
          handleIsBossStageStartable(dao, characterId, nowMs, overrides);
      case OP_START_BOSS_STAGE ->
          handleStartBossStage(dao, characterId, session, nowMs, DEFAULT_BOSS_LOCK_LEASE_MS, overrides);
      case OP_GET_GUILD_BOSS_REWARD_INFO ->
          GuildBossProgress.handleGetGuildBossRewardInfo(dao, characterId, overrides);
      case OP_REWARD_GUILD_BOSS ->
          GuildBossProgress.handleRewardGuildBoss(dao, characterId, packet.body(), nowMs, overrides);
      default -> overrides.put("Result", 1);
    }
  }

  private static void handleSummonGuildBoss(
      P12WaveStateDao dao, int characterId, byte[] body, long nowMs, Map<String, Object> overrides) {
    int requestedStage = GuildBossProgress.readOptionalU32(body);
    long[] syncedGuildId = {0L};
    int result = dao.runAtomic(true, conn -> {
      GuildActor actor = GuildBossProgress.loadGuildActor(conn, characterId, "");
      overrides.put("OidGuild", actor == null ? 0L : (long) actor.guildId());
      if (actor == null) {
        return 1;
      }
      if (actor.novice()) {
        return 2;
      }
      if (!GuildManagementAuthority.hasAuthority(conn, actor.guildId(), actor.grade(), AUTH_KEY_SIEGE)) {
        return 5;
      }
      GuildExpeditionSchema.ensureGuildBossSchema(conn);
      BossSpawnRow existing = GuildBossProgress.loadBossSpawn(conn, actor.guildId());
      if (existing != null && "ACTIVE".equals(existing.state()) && existing.remainingHp() > 0L) {
        return 6;
      }
      int stageLevel = resolveSummonStage(requestedStage, existing, actor.guildLevel());
      BossStageSpec spec = GuildExpeditionService.bossStageSpec(stageLevel);
      if (spec == null) {
        return 1;
      }
      if (actor.guildLevel() < spec.minGuildLevel()) {
        return 3;
      }
      if (!debitCharacterGold(conn, characterId, spec.summonGoldCost())) {
        return 4;
      }
      upsertActiveBossSpawn(conn, actor.guildId(), spec, nowMs);
      syncedGuildId[0] = actor.guildId();
      return 0;
    });
    overrides.put("Result", result);
    if (result == 0 && syncedGuildId[0] > 0L) {
      GuildSync.refreshGuild(dao.database(), syncedGuildId[0]);
    }
  }

  private static int resolveSummonStage(
      int requestedStage, BossSpawnRow existing, int guildLevel) {
    if (requestedStage > 0) {
      return requestedStage;
    }
    if (existing != null && "CLEARED".equals(existing.state())) {
      int next = existing.stageLevel() + 1;
      BossStageSpec nextSpec = GuildExpeditionService.bossStageSpec(next);
      if (nextSpec != null && guildLevel >= nextSpec.minGuildLevel()) {
        return next;
      }
    }
    return 1;
  }

  static boolean debitCharacterGold(Connection conn, int characterId, long cost)
      throws SQLException {
    if (cost <= 0L) {
      return true;
    }
    if (!PvpMatchService.hasTable(conn, "game_character")) {
      return false;
    }
    String sql = "UPDATE game_character SET gold=gold-? WHERE id=? AND gold>=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, cost);
      ps.setInt(2, characterId);
      ps.setLong(3, cost);
      return ps.executeUpdate() == 1;
    }
  }

  private static void upsertActiveBossSpawn(
      Connection conn, int guildId, BossStageSpec spec, long nowMs) throws SQLException {
    String sql = "INSERT INTO guild_boss_spawn("
        + "guild_id,stage_level,boss_id,boss_max_hp,boss_remaining_hp,state,"
        + "playing_character_id,playing_player_id,lock_expires_at,spawned_at) "
        + "VALUES(?,?,?,?,?,'ACTIVE',0,'',0,?) "
        + "ON CONFLICT(guild_id) DO UPDATE SET "
        + "stage_level=excluded.stage_level, boss_id=excluded.boss_id, "
        + "boss_max_hp=excluded.boss_max_hp, boss_remaining_hp=excluded.boss_remaining_hp, "
        + "state='ACTIVE', playing_character_id=0, playing_player_id='', "
        + "lock_expires_at=0, spawned_at=excluded.spawned_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, spec.stageLevel());
      ps.setString(3, spec.bossId());
      ps.setLong(4, spec.maxHp());
      ps.setLong(5, spec.maxHp());
      ps.setLong(6, nowMs);
      ps.executeUpdate();
    }
  }

  private static void handleGetGuildBossInfos(
      P12WaveStateDao dao, int characterId, long nowMs, Map<String, Object> overrides) {
    GuildActor actor;
    BossSpawnRow spawn;
    try (Connection conn = dao.database().open()) {
      actor = GuildBossProgress.loadGuildActor(conn, characterId, "");
      spawn = actor != null && !actor.novice() && PvpMatchService.hasTable(conn, "guild_boss_spawn")
          ? GuildBossProgress.loadBossSpawn(conn, actor.guildId())
          : null;
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query guild boss info", failure);
    }
    overrides.put("OidGuild", actor == null ? 0L : (long) actor.guildId());
    overrides.put("Result", 0);
    if (spawn == null || !"ACTIVE".equals(spawn.state()) || spawn.remainingHp() <= 0L) {
      overrides.put("PlayingPlayerId", "");
      overrides.put("SpawnInfos", ContainerPayload.arrayOf(List.of(), SPAWN_INFO_TYPE16));
      return;
    }
    String playingId = spawn.playingPlayerId();
    if (spawn.playingCharacterId() > 0 && spawn.lockExpiresAt() > 0L && spawn.lockExpiresAt() <= nowMs) {
      GuildBossProgress.releaseGuildBossLock(dao, actor.guildId(), 0, nowMs);
      playingId = "";
    }
    overrides.put("PlayingPlayerId", playingId);
    overrides.put("SpawnInfos", ContainerPayload.arrayOf(List.of(encodeSpawnInfo(spawn)), SPAWN_INFO_TYPE16));
  }

  private static byte[] encodeSpawnInfo(BossSpawnRow spawn) {
    PacketWriter writer = new PacketWriter();
    writer.u32(spawn.stageLevel());
    writer.bytes(RoleListBuilder.wstr(spawn.bossId()));
    writer.u64(spawn.maxHp());
    writer.u64(spawn.remainingHp());
    writer.u64(spawn.spawnedAt());
    return writer.toByteArray();
  }

  private static void handleIsBossStageStartable(
      P12WaveStateDao dao, int characterId, long nowMs, Map<String, Object> overrides) {
    try (Connection conn = dao.database().open()) {
      GuildActor actor = GuildBossProgress.loadGuildActor(conn, characterId, "");
      overrides.put("OidGuild", actor == null ? 0L : (long) actor.guildId());
      if (actor == null || actor.novice() || !PvpMatchService.hasTable(conn, "guild_boss_spawn")) {
        overrides.put("Startable", false);
        return;
      }
      BossSpawnRow spawn = GuildBossProgress.loadBossSpawn(conn, actor.guildId());
      boolean active = spawn != null && "ACTIVE".equals(spawn.state()) && spawn.remainingHp() > 0L;
      boolean unlocked = spawn != null && (spawn.playingCharacterId() == 0
          || spawn.playingCharacterId() == characterId
          || spawn.lockExpiresAt() <= nowMs);
      overrides.put("Startable", active && unlocked);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to check guild boss startable state", failure);
    }
  }

  static boolean startBossStage(
      P12WaveStateDao dao, int characterId, String fallbackName, long nowMs, long leaseMs) {
    Map<String, Object> ignored = new java.util.LinkedHashMap<>();
    Session synthetic = new Session("boss-start-" + characterId, null, null);
    synthetic.account(fallbackName == null ? "" : fallbackName);
    handleStartBossStage(dao, characterId, synthetic, nowMs, leaseMs, ignored);
    return Integer.valueOf(0).equals(ignored.get("Result"));
  }

  private static void handleStartBossStage(
      P12WaveStateDao dao, int characterId, Session session, long nowMs, long leaseMs,
      Map<String, Object> overrides) {
    String fallbackName = session != null && session.account() != null ? session.account() : "";
    long safeLease = Math.max(1_000L, leaseMs);
    long[] syncedGuildId = {0L};
    boolean acquired = dao.runAtomic(true, conn -> {
      GuildActor actor = GuildBossProgress.loadGuildActor(conn, characterId, fallbackName);
      overrides.put("OidGuild", actor == null ? 0L : (long) actor.guildId());
      if (actor == null || actor.novice() || !PvpMatchService.hasTable(conn, "guild_boss_spawn")) {
        return false;
      }
      String sql = "UPDATE guild_boss_spawn "
          + "SET playing_character_id=?, playing_player_id=?, lock_expires_at=? "
          + "WHERE guild_id=? AND state='ACTIVE' AND boss_remaining_hp>0 "
          + "AND (playing_character_id=0 OR playing_character_id=? OR lock_expires_at<=?)";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        ps.setString(2, actor.playerName());
        ps.setLong(3, nowMs + safeLease);
        ps.setInt(4, actor.guildId());
        ps.setInt(5, characterId);
        ps.setLong(6, nowMs);
        if (ps.executeUpdate() == 1) {
          overrides.put("PlayingPlayerId", actor.playerName());
          syncedGuildId[0] = actor.guildId();
          return true;
        }
      }
      return false;
    });
    if (acquired) {
      overrides.put("Result", 0);
      if (syncedGuildId[0] > 0L) {
        GuildSync.refreshGuild(dao.database(), syncedGuildId[0]);
      }
      return;
    }
    overrides.put("Result", 1);
    overrides.put("zenith.suppressUnresolvedReply", true);
  }
}
