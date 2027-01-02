// 【职责】处理攻城捐献、技能禁用及成员赛季奖励。
// 【上下游】GuildExpeditionService 保留原入口，本模块只管具体业务。
// 【不变量】保持原消耗、周期、领奖条件与客户端返回值。
// 【修改指南】先核对正常 SQLite 落盘与原 P12 报文，再改行为。
package org.jfzr.pvp;

import static org.jfzr.pvp.GuildExpeditionService.DEFAULT_DONATE_GOLD_PER_POINT;
import static org.jfzr.pvp.GuildExpeditionService.DEFAULT_MAX_WEEKLY_DONATE_POINT;
import static org.jfzr.pvp.GuildExpeditionService.SIEGE_REWARD_COINS;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.game.GuildSync;
import org.jfzr.pvp.GuildExpeditionService.GuildMemberContext;

final class GuildSiegeParticipation {
  private GuildSiegeParticipation() {}

  private static final int MAX_SINGLE_DONATE_POINT = DEFAULT_MAX_WEEKLY_DONATE_POINT;

  static final int MAX_BANNED_SKILLS = 10;

  static void handleDonateSiegePoint(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    if (characterId <= 0 || body == null || body.length < 4) {
      overrides.put("Result", 1);
      return;
    }
    int amount = GuildSiegePresence.readLeInt(body, 0);
    if (amount <= 0 || amount > MAX_SINGLE_DONATE_POINT) {
      overrides.put("Result", 1);
      return;
    }
    long now = System.currentTimeMillis();
    long nowSec = now / 1000L;
    String cycleKey = GuildExpeditionService.siegeCycleKey(now);
    try {
      long[] syncedGuildId = {0L};
      dao.runAtomic(true, conn -> {
        GuildMemberContext ctx = GuildSiegeEligibility.requireSiegeMember(conn, characterId);
        GuildExpeditionSchema.ensureSchema(conn);
        overrides.put("OidGuild", (long) ctx.guildId());
        int maxWeeklyDonate = GuildSiegeEligibility.readGuildRulePositiveInt(
            conn, DEFAULT_MAX_WEEKLY_DONATE_POINT, Integer.MAX_VALUE,
            "SiegeMaxWeeklyDonatePoint", "MaxWeeklyDonateSiegePoint");
        long currentWeekly = readMemberWeeklyDonate(conn, ctx.guildId(), characterId, cycleKey);
        if (currentWeekly + amount > maxWeeklyDonate) {
          throw new BusinessRejectionException("DONATE_LIMIT_EXCEEDED");
        }
        long goldPerPoint = GuildSiegeEligibility.readGuildRulePositiveLong(
            conn, DEFAULT_DONATE_GOLD_PER_POINT, Long.MAX_VALUE,
            "SiegeDonateGoldPerPoint", "DonateSiegeGoldPerPoint");
        long goldCost = computeGoldCost(amount, goldPerPoint);
        if (!GuildBossStages.debitCharacterGold(conn, characterId, goldCost)) {
          throw new BusinessRejectionException("INSUFFICIENT_GOLD");
        }
        creditGuildSiegeDonate(conn, ctx.guildId(), amount, nowSec, cycleKey);
        creditMemberSiegeDonate(conn, ctx.guildId(), characterId, amount, cycleKey);
        GuildRankStore.addMemberWeeklyWarPointAtomic(
            conn, GuildRankStore.currentWeekKey(), ctx.guildId(), characterId, amount, nowSec * 1000L);
        syncedGuildId[0] = ctx.guildId();
        return null;
      });
      overrides.put("Result", 0);
      if (syncedGuildId[0] > 0L) {
        GuildSync.refreshGuild(dao.database(), syncedGuildId[0]);
      }
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", mapDonateRejectionResult(rejected.getMessage()));
    }
  }

  private static int mapDonateRejectionResult(String reason) {
    if ("INVALID_PARAM".equals(reason)) {
      return 1;
    }
    if ("INSUFFICIENT_GOLD".equals(reason)) {
      return 4;
    }
    if ("DONATE_LIMIT_EXCEEDED".equals(reason)) {
      return 5;
    }
    return 2;
  }

  private static long computeGoldCost(int amount, long goldPerPoint) {
    try {
      return Math.multiplyExact((long) amount, goldPerPoint);
    } catch (ArithmeticException overflow) {
      throw new BusinessRejectionException("INVALID_PARAM");
    }
  }

  private static long readMemberWeeklyDonate(
      Connection conn, int guildId, int characterId, String cycleKey) throws SQLException {
    String sql = "SELECT weekly_donate_coin, weekly_cycle_key FROM guild_siege_member_progress "
        + "WHERE guild_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next() || !cycleKey.equals(rs.getString(2))) {
          return 0L;
        }
        return Math.max(0L, rs.getLong(1));
      }
    }
  }

  private static void creditGuildSiegeDonate(
      Connection conn, int guildId, int amount, long nowSec, String cycleKey) throws SQLException {
    boolean sameWeek = isGuildDonateSameCycle(conn, guildId, cycleKey);
    String weeklyExpr = sameWeek
        ? "weekly_donate_war_point+excluded.weekly_donate_war_point"
        : "excluded.weekly_donate_war_point";
    String statsSql = "INSERT INTO guild_siege_stats("
        + "guild_id,point,weekly_donate_war_point,weekly_donate_war_point_time) "
        + "VALUES(?,?,?,?) ON CONFLICT(guild_id) DO UPDATE SET "
        + "point=point+excluded.point, "
        + "weekly_donate_war_point=" + weeklyExpr + ", "
        + "weekly_donate_war_point_time=excluded.weekly_donate_war_point_time";
    try (PreparedStatement ps = conn.prepareStatement(statsSql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, amount);
      ps.setInt(3, amount);
      ps.setLong(4, nowSec);
      ps.executeUpdate();
    }
  }

  private static boolean isGuildDonateSameCycle(
      Connection conn, int guildId, String cycleKey) throws SQLException {
    String sql = "SELECT weekly_donate_war_point_time FROM guild_siege_stats WHERE guild_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return false;
        }
        long lastSec = rs.getLong(1);
        return lastSec > 0L && cycleKey.equals(GuildExpeditionService.siegeCycleKey(lastSec * 1000L));
      }
    }
  }

  private static void creditMemberSiegeDonate(
      Connection conn, int guildId, int characterId, int amount, String cycleKey)
      throws SQLException {
    String memberSql = "INSERT INTO guild_siege_member_progress("
        + "guild_id,character_id,total_siege_point,weekly_siege_point,"
        + "weekly_donate_coin,weekly_cycle_key) "
        + "VALUES(?,?,?,?,?,?) ON CONFLICT(guild_id,character_id) DO UPDATE SET "
        + "total_siege_point=total_siege_point+excluded.total_siege_point, "
        + "weekly_siege_point=CASE WHEN weekly_cycle_key=excluded.weekly_cycle_key "
        + "THEN weekly_siege_point+excluded.weekly_siege_point ELSE excluded.weekly_siege_point END, "
        + "weekly_donate_coin=CASE WHEN weekly_cycle_key=excluded.weekly_cycle_key "
        + "THEN weekly_donate_coin+excluded.weekly_donate_coin ELSE excluded.weekly_donate_coin END, "
        + "weekly_cycle_key=excluded.weekly_cycle_key";
    try (PreparedStatement ps = conn.prepareStatement(memberSql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, characterId);
      ps.setInt(3, amount);
      ps.setInt(4, amount);
      ps.setInt(5, amount);
      ps.setString(6, cycleKey);
      ps.executeUpdate();
    }
  }

  static void handleBanSiegeSkills(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    List<Integer> skills = GuildSiegePresence.parseSkillIds(body);
    if (characterId <= 0 || skills.isEmpty()) {
      overrides.put("Result", 1);
      return;
    }
    long now = System.currentTimeMillis();
    String cycleKey = GuildExpeditionService.siegeCycleKey(now);
    String csv = GuildSiegePresence.joinInts(skills);
    try {
      long[] syncedGuildId = {0L};
      dao.runAtomic(true, conn -> {
        GuildMemberContext ctx = GuildSiegeEligibility.requireSiegeOfficer(conn, characterId);
        GuildExpeditionSchema.ensureSchema(conn);
        overrides.put("OidGuild", (long) ctx.guildId());
        String sql = "INSERT INTO guild_siege_ban_skill(guild_id,cycle_key,skill_list,updated_at) "
            + "VALUES(?,?,?,?) ON CONFLICT(guild_id,cycle_key) DO UPDATE SET "
            + "skill_list=excluded.skill_list, updated_at=excluded.updated_at";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
          ps.setInt(1, ctx.guildId());
          ps.setString(2, cycleKey);
          ps.setString(3, csv);
          ps.setLong(4, now / 1000L);
          ps.executeUpdate();
        }
        syncedGuildId[0] = ctx.guildId();
        return null;
      });
      overrides.put("Result", 0);
      if (syncedGuildId[0] > 0L) {
        GuildSync.refreshGuild(dao.database(), syncedGuildId[0]);
      }
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", 2);
    }
  }

  static void handleReceiveSiegeReward(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    int zoneId = GuildSiegePresence.parseZoneId(body);
    if (characterId <= 0 || zoneId <= 0) {
      overrides.put("Result", 1);
      return;
    }
    long now = System.currentTimeMillis();
    long nowSec = now / 1000L;
    String cycleKey = GuildExpeditionService.siegeCycleKey(now);
    try {
      long[] syncedGuildId = {0L};
      dao.runAtomic(true, conn -> {
        GuildMemberContext ctx = GuildSiegeEligibility.requireSiegeMember(conn, characterId);
        GuildExpeditionSchema.ensureSchema(conn);
        overrides.put("OidGuild", (long) ctx.guildId());
        if (!GuildSiegePresence.isZoneOccupiedByGuild(conn, zoneId, ctx.guildId())) {
          throw new BusinessRejectionException("NOT_OCCUPIED");
        }
        String attended = GuildSiegePresence.loadAttendedZones(conn, ctx.guildId(), characterId);
        if (!GuildSiegePresence.hasAttendedZone(attended, zoneId, cycleKey)) {
          throw new BusinessRejectionException("NOT_ATTENDED");
        }
        String lockSql = "INSERT OR IGNORE INTO guild_siege_reward_claim("
            + "character_id,cycle_key,zone_id,guild_id,claimed_at) VALUES(?,?,?,?,?)";
        try (PreparedStatement ps = conn.prepareStatement(lockSql)) {
          ps.setInt(1, characterId);
          ps.setString(2, cycleKey);
          ps.setInt(3, zoneId);
          ps.setInt(4, ctx.guildId());
          ps.setLong(5, nowSec);
          if (ps.executeUpdate() == 0) {
            throw new BusinessRejectionException("ALREADY_CLAIMED");
          }
        }
        String creditSql = "UPDATE guild_siege_member_progress "
            + "SET siege_coin=siege_coin+? WHERE guild_id=? AND character_id=?";
        try (PreparedStatement ps = conn.prepareStatement(creditSql)) {
          ps.setLong(1, SIEGE_REWARD_COINS);
          ps.setInt(2, ctx.guildId());
          ps.setInt(3, characterId);
          if (ps.executeUpdate() != 1) {
            throw new BusinessRejectionException("NOT_ATTENDED");
          }
        }
        syncedGuildId[0] = ctx.guildId();
        return null;
      });
      overrides.put("Result", 0);
      if (syncedGuildId[0] > 0L) {
        GuildSync.refreshGuild(dao.database(), syncedGuildId[0]);
      }
    } catch (BusinessRejectionException rejected) {
      String reason = rejected.getMessage();
      if ("ALREADY_CLAIMED".equals(reason)) {
        overrides.put("Result", 4);
      } else if ("NOT_ATTENDED".equals(reason)) {
        overrides.put("Result", 3);
      } else if ("ZONE_NOT_OCCUPIED".equals(reason)) {
        overrides.put("Result", 5);
      } else {
        overrides.put("Result", 2);
      }
    }
  }
}
