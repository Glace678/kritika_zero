// 【职责】根据战斗种类记账：首领、攻城、竞技、远征、公会金库。
// 【上下游】GuildExpeditionService 保留原入口，本模块只管具体业务。
// 【不变量】每个结算 ID 及奖励入账仍属于同一事务。
// 【修改指南】先核对正常 SQLite 落盘与原 P12 报文，再改行为。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.pvp.GuildExpeditionService.BossBattleOutcome;
import org.jfzr.pvp.GuildExpeditionService.CombatSettlementReceipt;
import org.jfzr.pvp.GuildExpeditionService.DiamondSplitResult;
import org.jfzr.pvp.GuildExpeditionService.MemberShare;

final class GuildBattleSettlement {
  private GuildBattleSettlement() {}

  private static boolean tryClaimSettlementId(
      Connection conn, String scopedId, String type, int guildId, int characterId, long nowMs)
      throws SQLException {
    String sql = "INSERT OR IGNORE INTO guild_settlement_idempotency("
        + "settlement_id,settlement_type,guild_id,character_id,result_json,created_at) "
        + "VALUES(?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, scopedId);
      ps.setString(2, type);
      ps.setInt(3, guildId);
      ps.setInt(4, characterId);
      ps.setString(5, "OK");
      ps.setLong(6, nowMs);
      return ps.executeUpdate() == 1;
    }
  }

  static CombatSettlementReceipt settleGuildBossBattle(
      P12WaveStateDao dao, String battleId, int guildId, int characterId,
      long damage, long treasuryDiaBonus, long weeklyWarPointDelta, long nowMs) {
    if (dao == null || battleId == null || battleId.isBlank()
        || guildId <= 0 || characterId <= 0 || damage < 0L) {
      return new CombatSettlementReceipt(
          false, false, battleId == null ? "" : battleId, "GUILD_BOSS",
          guildId, characterId, 0L, "Invalid guild boss settlement parameters");
    }
    long ts = nowMs > 0L ? nowMs : System.currentTimeMillis();
    String scopedId = "BOSS:" + battleId.trim();
    try {
      return dao.runAtomic(true, conn -> {
        GuildExpeditionSchema.ensureSchema(conn);
        GuildExpeditionSchema.ensureGuildBossSchema(conn);
        if (!tryClaimSettlementId(conn, scopedId, "GUILD_BOSS", guildId, characterId, ts)) {
          return new CombatSettlementReceipt(
              true, true, battleId, "GUILD_BOSS", guildId, characterId, 0L, "DUPLICATE");
        }
        BossBattleOutcome outcome = GuildBossProgress.settleBossBattleAtomic(conn, guildId, characterId, damage, ts);
        if (treasuryDiaBonus > 0L) {
          GuildTreasuryLedger.change(conn, guildId, treasuryDiaBonus, ts);
        }
        if (weeklyWarPointDelta > 0L) {
          String weekKey = RaidInstanceService.weekKey(Instant.ofEpochMilli(ts));
          GuildRankStore.addMemberWeeklyWarPointAtomic(
              conn, weekKey, guildId, characterId, weeklyWarPointDelta, ts);
        }
        return new CombatSettlementReceipt(
            true, false, battleId, "GUILD_BOSS", guildId, characterId,
            outcome.bossPointDelta(), outcome.defeated() ? "BOSS_DEFEATED" : "DAMAGE_RECORDED");
      });
    } catch (BusinessRejectionException rejected) {
      return new CombatSettlementReceipt(
          false, false, battleId, "GUILD_BOSS", guildId, characterId, 0L,
          rejected.getMessage() == null ? "Rejected" : rejected.getMessage());
    }
  }

  static CombatSettlementReceipt settleSiegeZoneBattle(
      P12WaveStateDao dao, String battleId, int guildId, int zoneId, boolean isAttackWin,
      List<Integer> attendeeCharacterIds, long treasuryDiaReward, long memberWarPointDelta,
      long nowMs) {
    if (dao == null || battleId == null || battleId.isBlank() || guildId <= 0 || zoneId <= 0) {
      return new CombatSettlementReceipt(
          false, false, battleId == null ? "" : battleId, "GUILD_SIEGE",
          guildId, 0, 0L, "Invalid siege settlement parameters");
    }
    long ts = nowMs > 0L ? nowMs : System.currentTimeMillis();
    long nowSec = ts / 1000L;
    String scopedId = "SIEGE:" + battleId.trim();
    List<Integer> safeAttendees = attendeeCharacterIds == null ? List.of() : attendeeCharacterIds;
    try {
      return dao.runAtomic(true, conn -> {
        GuildExpeditionSchema.ensureSchema(conn);
        if (!tryClaimSettlementId(conn, scopedId, "GUILD_SIEGE", guildId, 0, ts)) {
          return new CombatSettlementReceipt(
              true, true, battleId, "GUILD_SIEGE", guildId, 0, 0L, "DUPLICATE");
        }
        // This transaction already prepared the siege tables; attendees only require membership and row updates.
        GuildSiegePresence.occupySiegeZoneAtomic(conn, guildId, zoneId, isAttackWin, nowSec);
        String weekKey = RaidInstanceService.weekKey(Instant.ofEpochMilli(ts));
        long recorded = 0L;
        for (Integer charId : safeAttendees) {
          if (charId == null || charId <= 0) {
            continue;
          }
          GuildSiegePresence.recordSiegeAttendanceAtomic(conn, guildId, charId, zoneId, nowSec);
          if (memberWarPointDelta > 0L) {
            GuildRankStore.addMemberWeeklyWarPointAtomic(
                conn, weekKey, guildId, charId, memberWarPointDelta, ts);
          }
          recorded++;
        }
        if (treasuryDiaReward > 0L) {
          GuildTreasuryLedger.change(conn, guildId, treasuryDiaReward, ts);
        }
        return new CombatSettlementReceipt(
            true, false, battleId, "GUILD_SIEGE", guildId, 0, recorded, "OCCUPIED");
      });
    } catch (BusinessRejectionException rejected) {
      return new CombatSettlementReceipt(
          false, false, battleId, "GUILD_SIEGE", guildId, 0, 0L,
          rejected.getMessage() == null ? "Rejected" : rejected.getMessage());
    }
  }

  static CombatSettlementReceipt settleCompetitionRound(
      P12WaveStateDao dao, String roundId, String seasonKey, long guildId, long opponentGuildId,
      int roundNo, String stageId, long clearTimeMs, int myScore, int opponentScore,
      int resultCode, String victoryGuild, int ratingDelta, int warPointDelta,
      int actorCharacterId, String players, long nowMs) {
    if (dao == null || roundId == null || roundId.isBlank()
        || guildId <= 0L || stageId == null || stageId.isBlank()) {
      return new CombatSettlementReceipt(
          false, false, roundId == null ? "" : roundId, "GUILD_COMPETITION",
          (int) Math.max(0L, guildId), actorCharacterId, 0L, "Invalid competition round parameters");
    }
    long ts = nowMs > 0L ? nowMs : System.currentTimeMillis();
    String scopedId = "COMP:" + roundId.trim();
    int intGuildId = Math.toIntExact(guildId);
    try {
      return dao.runAtomic(true, conn -> {
        GuildExpeditionSchema.ensureSchema(conn);
        GuildCompetitionStore.ensureSchema(conn);
        if (actorCharacterId > 0) {
          GuildExpeditionRuns.requireGuildMember(conn, intGuildId, actorCharacterId);
        }
        if (!tryClaimSettlementId(
            conn, scopedId, "GUILD_COMPETITION", intGuildId, Math.max(0, actorCharacterId), ts)) {
          return new CombatSettlementReceipt(
              true, true, roundId, "GUILD_COMPETITION", intGuildId,
              Math.max(0, actorCharacterId), 0L, "DUPLICATE");
        }
        GuildCompetitionService.settleRoundAtomic(
            conn, seasonKey, guildId, opponentGuildId, roundNo, stageId, clearTimeMs,
            myScore, opponentScore, resultCode, victoryGuild, ratingDelta, warPointDelta,
            actorCharacterId, players, ts);
        return new CombatSettlementReceipt(
            true, false, roundId, "GUILD_COMPETITION", intGuildId,
            Math.max(0, actorCharacterId), Math.max(0L, clearTimeMs), "SETTLED");
      });
    } catch (BusinessRejectionException rejected) {
      return new CombatSettlementReceipt(
          false, false, roundId, "GUILD_COMPETITION", intGuildId,
          Math.max(0, actorCharacterId), 0L,
          rejected.getMessage() == null ? "Rejected" : rejected.getMessage());
    }
  }

  static CombatSettlementReceipt settleExpeditionCombat(
      P12WaveStateDao dao, String settlementId, long runId, int actorCharacterId, long diamondPool,
      String stageId, long clearDurationMs, String players, long treasuryDiaBonus, long nowMs) {
    if (dao == null || settlementId == null || settlementId.isBlank()
        || runId <= 0L || diamondPool < 0L) {
      return new CombatSettlementReceipt(
          false, false, settlementId == null ? "" : settlementId, "GUILD_EXPEDITION",
          0, actorCharacterId, 0L, "Invalid expedition settlement parameters");
    }
    long ts = nowMs > 0L ? nowMs : System.currentTimeMillis();
    String scopedId = "EXPED:" + settlementId.trim();
    try {
      return dao.runAtomic(true, conn -> {
        GuildExpeditionSchema.ensureSchema(conn);
        int guildId = 0;
        int stageHash = 0;
        long clearTimeSec = 0L;
        try (PreparedStatement ps = conn.prepareStatement(
            "SELECT guild_id, stage_hash, clear_time_sec FROM guild_expedition_run WHERE run_id=?")) {
          ps.setLong(1, runId);
          try (ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
              guildId = rs.getInt(1);
              stageHash = rs.getInt(2);
              clearTimeSec = rs.getLong(3);
            }
          }
        }
        if (!tryClaimSettlementId(
            conn, scopedId, "GUILD_EXPEDITION", guildId, Math.max(0, actorCharacterId), ts)) {
          return new CombatSettlementReceipt(
              true, true, settlementId, "GUILD_EXPEDITION", guildId,
              Math.max(0, actorCharacterId), 0L, "DUPLICATE");
        }
        DiamondSplitResult split =
            GuildExpeditionRuns.settleAtomic(conn, runId, diamondPool, actorCharacterId > 0 ? actorCharacterId : null);
        long resolvedDurationMs = clearDurationMs > 0L ? clearDurationMs : clearTimeSec * 1000L;
        if (guildId > 0 && resolvedDurationMs > 0L) {
          GuildRankStore.recordStageClearAtomic(
              conn, guildId, stageHash, stageId, resolvedDurationMs, players, ts);
        }
        String weekKey = RaidInstanceService.weekKey(Instant.ofEpochMilli(ts));
        for (MemberShare share : split.shares()) {
          long warPts = Math.max(1L, share.damageDealt() / 100L);
          GuildRankStore.addMemberWeeklyWarPointAtomic(
              conn, weekKey, guildId, share.characterId(), warPts, ts);
        }
        if (guildId > 0 && treasuryDiaBonus > 0L) {
          GuildTreasuryLedger.change(conn, guildId, treasuryDiaBonus, ts);
        }
        return new CombatSettlementReceipt(
            true, false, settlementId, "GUILD_EXPEDITION", guildId,
            Math.max(0, actorCharacterId), split.diamondPool(), "CLEARED");
      });
    } catch (BusinessRejectionException rejected) {
      return new CombatSettlementReceipt(
          false, false, settlementId, "GUILD_EXPEDITION", 0, Math.max(0, actorCharacterId), 0L,
          rejected.getMessage() == null ? "Rejected" : rejected.getMessage());
    }
  }

  static CombatSettlementReceipt depositTreasuryDiaIdempotent(
      P12WaveStateDao dao, String settlementId, int guildId, long amount, long nowMs) {
    if (dao == null || settlementId == null || settlementId.isBlank()
        || guildId <= 0 || amount <= 0L) {
      return new CombatSettlementReceipt(
          false, false, settlementId == null ? "" : settlementId, "GUILD_TREASURY",
          guildId, 0, 0L, "Invalid treasury deposit parameters");
    }
    long ts = nowMs > 0L ? nowMs : System.currentTimeMillis();
    String scopedId = "TREASURY:" + settlementId.trim();
    return dao.runAtomic(true, conn -> {
      GuildExpeditionSchema.ensureSchema(conn);
      if (!tryClaimSettlementId(conn, scopedId, "GUILD_TREASURY", guildId, 0, ts)) {
        long currentBalance = GuildTreasuryLedger.balance(conn, guildId);
        return new CombatSettlementReceipt(
            true, true, settlementId, "GUILD_TREASURY", guildId, 0, currentBalance, "DUPLICATE");
      }
      long nextBalance = GuildTreasuryLedger.change(conn, guildId, amount, ts);
      return new CombatSettlementReceipt(
          true, false, settlementId, "GUILD_TREASURY", guildId, 0, nextBalance, "DEPOSITED");
    });
  }
}
