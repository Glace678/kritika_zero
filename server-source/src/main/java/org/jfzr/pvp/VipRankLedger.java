// 【模块职责】记录 VIP 消费交易和读取角色 VIP 排名。
// 【上游入口与下游输出】充值业务写交易收据，排行请求读分页。
// 【线程模型与不变量】保持交易唯一号、积分上限和原榜序。
// 【安全修改指南（供人类与轻量 AI 阅读）】核对重复交易后账本不增、榜单不漂移。
package org.jfzr.pvp;

import static org.jfzr.pvp.RankScoreWrites.MAX_PLAYER_NAME_LEN;
import static org.jfzr.pvp.RankingPersistenceService.VIP_RANK_ELEM_TYPE16;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.RankingPersistenceService.VipRankEntry;

final class VipRankLedger {
  private VipRankLedger() {}

  private static final long MAX_VIP_CASH = 2_000_000_000L;
  private static final int MAX_TX_KEY_LEN = 128;

  static boolean recordVipCashUsage(
      P12WaveStateDao dao, int characterId, String playerName, long deltaCashAmount) {
    return recordVipCashUsage(dao, characterId, playerName, deltaCashAmount, null);
  }

  static boolean recordVipCashUsage(
      P12WaveStateDao dao, int characterId, String playerName, long deltaCashAmount, String txKey) {
    if (dao == null || characterId <= 0 || deltaCashAmount <= 0L || deltaCashAmount > MAX_VIP_CASH) {
      return false;
    }
    String safeName = playerName == null ? "" : playerName.trim();
    if (safeName.length() > MAX_PLAYER_NAME_LEN) {
      return false;
    }
    String safeTx = txKey == null ? "" : txKey.trim();
    if (safeTx.length() > MAX_TX_KEY_LEN) {
      return false;
    }
    long now = System.currentTimeMillis();
    return dao.runAtomic(true, conn -> {
      RankingPersistenceService.ensureSchema(conn);
      if (!safeTx.isEmpty() && !claimVipTxKey(conn, safeTx, characterId, deltaCashAmount, now)) {
        return false;
      }
      String resolvedName = safeName.isEmpty() ? RankScoreWrites.loadCharacterName(conn, characterId) : safeName;
      upsertVipCashRecord(conn, characterId, resolvedName, deltaCashAmount, now);
      return true;
    });
  }

  private static boolean claimVipTxKey(
      Connection conn, String txKey, int characterId, long deltaCashAmount, long now)
      throws SQLException {
    String sql = "INSERT OR IGNORE INTO rank_vip_cash_tx"
        + "(tx_key,character_id,delta_amount,created_at) VALUES(?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, txKey);
      ps.setInt(2, characterId);
      ps.setLong(3, deltaCashAmount);
      ps.setLong(4, now);
      return ps.executeUpdate() > 0;
    }
  }

  private static void upsertVipCashRecord(
      Connection conn, int characterId, String safeName, long deltaCashAmount, long now)
      throws SQLException {
    String sql = "INSERT INTO rank_vip_cash_record(character_id,player_name,use_cash_amount,updated_at) "
        + "VALUES(?,?,?,?) ON CONFLICT(character_id) DO UPDATE SET "
        + "player_name=CASE WHEN excluded.player_name<>'' THEN excluded.player_name "
        + "ELSE rank_vip_cash_record.player_name END, "
        + "use_cash_amount=MIN(?, rank_vip_cash_record.use_cash_amount + excluded.use_cash_amount), "
        + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, safeName);
      ps.setLong(3, deltaCashAmount);
      ps.setLong(4, now);
      ps.setLong(5, MAX_VIP_CASH);
      ps.executeUpdate();
    }
  }

  static List<VipRankEntry> vipCashLeaderboard(P12WaveStateDao dao, int limit) {
    if (dao == null || limit <= 0) {
      return List.of();
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "rank_vip_cash_record")) {
        return List.of();
      }
      return queryVipLeaderboard(conn, Math.min(100, limit));
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query VIP cash leaderboard", failure);
    }
  }

  private static List<VipRankEntry> queryVipLeaderboard(Connection conn, int limit)
      throws SQLException {
    String sql = "SELECT character_id,player_name,use_cash_amount,updated_at "
        + "FROM rank_vip_cash_record WHERE use_cash_amount>0 "
        + "ORDER BY use_cash_amount DESC, character_id ASC LIMIT ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, limit);
      return OrderedResults.read(ps, (row, rank) -> new VipRankEntry(
          rank, row.getInt(1), row.getString(2), row.getLong(3), row.getLong(4)));
    }
  }

  private static VipRankEntry querySelfVipRank(Connection conn, int characterId)
      throws SQLException {
    if (characterId <= 0) {
      return null;
    }
    String sql = "SELECT r.player_name,r.use_cash_amount,r.updated_at,"
        + "1+(SELECT COUNT(*) FROM rank_vip_cash_record o WHERE o.use_cash_amount>0 "
        + "AND (o.use_cash_amount>r.use_cash_amount "
        + "OR (o.use_cash_amount=r.use_cash_amount AND o.character_id<r.character_id))) "
        + "FROM rank_vip_cash_record r WHERE r.character_id=? AND r.use_cash_amount>0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new VipRankEntry(rs.getInt(4), characterId, rs.getString(1),
            rs.getLong(2), rs.getLong(3));
      }
    }
  }

  static void fillVipOverrides(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    List<VipRankEntry> topEntries = List.of();
    VipRankEntry mine = null;
    try (Connection conn = dao.database().open()) {
      if (PvpMatchService.hasTable(conn, "rank_vip_cash_record")) {
        topEntries = queryVipLeaderboard(conn, 100);
        mine = querySelfVipRank(conn, characterId);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query VIP rank overrides", failure);
    }
    List<byte[]> topItems = new ArrayList<>(topEntries.size());
    for (VipRankEntry entry : topEntries) {
      topItems.add(encodeVipRankEntry(entry));
    }
    long requestTime = RankingPersistenceService.toDateTimeTicks(System.currentTimeMillis());
    overrides.put("Result", 0);
    overrides.put("TopRanks", ContainerPayload.arrayOf(topItems, VIP_RANK_ELEM_TYPE16));
    overrides.put("RankNumber", mine == null ? 0L : (long) mine.rank());
    overrides.put("PlayerName", mine == null ? "" : mine.playerName());
    overrides.put("UseCashAmount", mine == null ? 0L : mine.useCashAmount());
    overrides.put("RequestTime", requestTime);
  }

  private static byte[] encodeVipRankEntry(VipRankEntry entry) {
    return new PacketWriter()
        .u32(entry.rank())
        .bytes(RoleListBuilder.wstr(entry.playerName()))
        .u32(entry.useCashAmount())
        .toByteArray();
  }
}
