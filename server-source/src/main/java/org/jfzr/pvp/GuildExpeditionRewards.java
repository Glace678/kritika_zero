// 【职责】按真实贡献从原 SQL 选出远征成员，按原最大余数法分配并写入奖励。
// 【上下游】GuildExpeditionService 负责本次事务和结算状态，本类只计算份额和写账。
// 【不变量】先看余数，再看伤害，最后按角色编号升序；份额总和严格等于奖池。
// 【修改指南】普通乘法仅在不溢出时使用；超大合法奖池必须保留精确整数运算。
package org.jfzr.pvp;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.pvp.GuildExpeditionService.MemberShare;

final class GuildExpeditionRewards {
  private GuildExpeditionRewards() {}

  static List<MemberShare> loadRawContributions(
      Connection conn, long runId, int guildId, int stageHash, String weekKey)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_member")) {
      throw new BusinessRejectionException("Guild membership table unavailable");
    }
    String aliveJoin = GuildExpeditionService.hasAliveCharacterGuard(conn)
        ? "INNER JOIN game_character ch ON ch.id = c.character_id "
            + "AND (ch.delete_at IS NULL OR trim(ch.delete_at) = '') "
        : "";
    List<MemberShare> list = new ArrayList<>();
    String sql = "SELECT c.character_id, c.player_name, c.damage_dealt "
        + "FROM guild_expedition_contrib c "
        + "INNER JOIN guild_member gm ON gm.character_id = c.character_id AND gm.guild_id = ? "
        + aliveJoin
        + "WHERE c.run_id=? AND c.damage_dealt>0 "
        + "AND NOT EXISTS (SELECT 1 FROM guild_expedition_claim_lock l "
        + "WHERE l.character_id = c.character_id AND l.stage_hash = ? AND l.week_key = ?) "
        + "ORDER BY c.character_id ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setLong(2, runId);
      ps.setInt(3, stageHash);
      ps.setString(4, weekKey);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          list.add(new MemberShare(rs.getInt(1), rs.getString(2), rs.getLong(3), 0L));
        }
      }
    }
    return list;
  }

  static long loadHistoricalDamage(Connection conn, long runId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT COALESCE(SUM(damage_dealt),0) FROM guild_expedition_contrib WHERE run_id=?")) {
      ps.setLong(1, runId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  static void awardMemberShare(
      Connection conn, long runId, int guildId, int stageHash, String weekKey,
      MemberShare share, long now) throws SQLException {
    GuildExpeditionWrites.writeShare(conn, runId, share, now);
    if (share.diamonds() == 0L) {
      return;
    }
    GuildExpeditionWrites.recordClaim(conn, runId, guildId, stageHash, weekKey, share.characterId(), now);
    GuildExpeditionWrites.creditWallet(conn, share.characterId(), share.diamonds(), now);
  }

  static List<MemberShare> computeHamiltonSplit(
      List<MemberShare> raw, long totalDamage, long diamondPool) {
    record Remainder(int index, long rem, long dmg, int charId) {}
    long[] floors = new long[raw.size()];
    long allocated = 0L;
    long safeDamage = diamondPool == 0 ? Long.MAX_VALUE : Long.MAX_VALUE / diamondPool;
    List<Remainder> rems = new ArrayList<>(raw.size());
    for (int i = 0; i < raw.size(); i++) {
      MemberShare m = raw.get(i);
      long remainder;
      if (m.damageDealt() <= safeDamage) {
        long product = diamondPool * m.damageDealt();
        floors[i] = product / totalDamage;
        remainder = product % totalDamage;
      } else {
        BigInteger product = BigInteger.valueOf(diamondPool).multiply(BigInteger.valueOf(m.damageDealt()));
        BigInteger[] parts = product.divideAndRemainder(BigInteger.valueOf(totalDamage));
        floors[i] = parts[0].longValueExact();
        remainder = parts[1].longValueExact();
      }
      allocated += floors[i];
      rems.add(new Remainder(i, remainder, m.damageDealt(), m.characterId()));
    }
    long leftover = diamondPool - allocated;
    rems.sort(Comparator.comparingLong(Remainder::rem).reversed()
        .thenComparing(Comparator.comparingLong(Remainder::dmg).reversed())
        .thenComparingInt(Remainder::charId));
    for (int i = 0; i < leftover; i++) {
      floors[rems.get(i).index()]++;
    }
    List<MemberShare> result = new ArrayList<>(raw.size());
    for (int i = 0; i < raw.size(); i++) {
      MemberShare m = raw.get(i);
      result.add(new MemberShare(m.characterId(), m.playerName(), m.damageDealt(), floors[i]));
    }
    return result;
  }
}
