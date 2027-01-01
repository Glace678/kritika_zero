// 【职责】读取远征个人名次、全榜前 20 及指定关卡前 20；这里不结算、不写表。
// 【上下游】GuildExpeditionService 分派三种排行请求，本类直接填充原有协议字段。
// 【不变量】时间按每次已结算远征算一次，参与人数按角色去重；自身名次不截断。
// 【修改指南】同测有/无周索引、当前/历史周、多贡献者、非前 20 和没有贡献的公会。
package org.jfzr.pvp;

import static org.jfzr.pvp.GuildExpeditionService.OP_MY_RANK_INFO;
import static org.jfzr.pvp.GuildExpeditionService.OP_STAGE_TOP_RECORDS;
import static org.jfzr.pvp.GuildExpeditionService.RANK_INFO_TYPE16;
import static org.jfzr.pvp.GuildExpeditionService.hasColumn;
import static org.jfzr.pvp.GuildExpeditionService.resolveCharacterGuildId;
import static org.jfzr.pvp.GuildExpeditionService.toAppleMicros;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

final class GuildExpeditionRankRead {
  private static final int TOP = 20;
  private static final GuildRankRow UNRANKED = new GuildRankRow(0, 0, "", 0, 0, "", 0, 0, 0, 0);

  private GuildExpeditionRankRead() {}

  private record GuildRankRow(
      long rankNumber, long oidGuild, String guildId, long guildLevel,
      long masterOid, String masterPlayerId, long joinMemberCount,
      long clearPoint, long clearTimeSec, long updatedAtMs) {}

  static void fill(P12WaveStateDao dao, int character, Packet request, Map<String, Object> out) {
    int opcode = request.opcode();
    try (var conn = dao.database().open()) {
      if (opcode == OP_STAGE_TOP_RECORDS) {
        fillStage(conn, readStageHash(request), out);
        return;
      }
      boolean detail = opcode == OP_MY_RANK_INFO;
      if (detail) {
        putDetails(out, UNRANKED);
      } else {
        putZeroRankListOverrides(out);
      }
      if (!hasScores(conn)) {
        return;
      }
      int guild = resolveCharacterGuildId(conn, character);
      if (guild <= 0) {
        return;
      }
      List<GuildRankRow> board = readBoard(conn, null);
      for (var row : board) {
        if (row.oidGuild() == guild) {
          if (detail) {
            putDetails(out, row);
          } else {
            putRankScalars(out, row);
            out.put("MyRankList", encodeTop(board));
          }
          return;
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read guild expedition rank, opcode " + opcode, failure);
    }
  }

  private static boolean hasScores(Connection conn) throws SQLException {
    return PvpMatchService.hasTable(conn, "guild_expedition_run")
        && PvpMatchService.hasTable(conn, "guild_expedition_contrib");
  }

  private static void putDetails(Map<String, Object> out, GuildRankRow row) {
    out.put("OidGuild", row.oidGuild());
    out.put("RankNumber", row.rankNumber());
    out.put("JoinMemberCount", row.joinMemberCount());
    out.put("TotalPoint", row.clearPoint());
    out.put("TotalClearSecond", row.clearTimeSec());
  }

  private static void fillStage(Connection conn, int stage, Map<String, Object> out)
      throws SQLException {
    List<GuildRankRow> rows = hasScores(conn) ? readBoard(conn, stage) : List.of();
    out.put("StageHash", stage);
    out.put("TopRecordList", encodeTop(rows));
    long latest = 0;
    for (var row : rows) {
      latest = Math.max(latest, row.updatedAtMs());
    }
    out.put("UpdatedTime", toAppleMicros(latest));
  }

  private static ContainerPayload encodeTop(List<GuildRankRow> board) {
    int count = Math.min(TOP, board.size());
    List<byte[]> items = new ArrayList<>(count);
    for (var row : board.subList(0, count)) {
      items.add(encodeRankInfo(row));
    }
    return ContainerPayload.arrayOf(items, RANK_INFO_TYPE16);
  }

  private static void putZeroRankListOverrides(Map<String, Object> overrides) {
    overrides.put("RankNumber", 0L);
    overrides.put("OidGuild", 0L);
    overrides.put("GuildId", "");
    overrides.put("GuildLevel", 0L);
    overrides.put("GuildMasterOidPlayer", 0L);
    overrides.put("GuildMasterPlayerId", "");
    overrides.put("JoinMemberCount", 0L);
    overrides.put("ClearPoint", 0L);
    overrides.put("ClearTime", 0L);
    overrides.put("MyRankList", ContainerPayload.arrayOf(List.of(), RANK_INFO_TYPE16));
  }

  private static void putRankScalars(Map<String, Object> overrides, GuildRankRow row) {
    overrides.put("RankNumber", row.rankNumber());
    overrides.put("OidGuild", row.oidGuild());
    overrides.put("GuildId", row.guildId());
    overrides.put("GuildLevel", row.guildLevel());
    overrides.put("GuildMasterOidPlayer", row.masterOid());
    overrides.put("GuildMasterPlayerId", row.masterPlayerId());
    overrides.put("JoinMemberCount", row.joinMemberCount());
    overrides.put("ClearPoint", row.clearPoint());
    overrides.put("ClearTime", row.clearTimeSec());
  }

  private static byte[] encodeRankInfo(GuildRankRow row) {
    return new PacketWriter()
        .u32(row.rankNumber())
        .u64(row.oidGuild())
        .bytes(RoleListBuilder.wstr(row.guildId()))
        .u32(row.guildLevel())
        .u64(row.masterOid())
        .bytes(RoleListBuilder.wstr(row.masterPlayerId()))
        .u32(row.joinMemberCount())
        .u32(row.clearPoint())
        .u32(row.clearTimeSec())
        .toByteArray();
  }

  private static int readStageHash(Packet packet) {
    byte[] body = packet.body();
    if (body == null || body.length < 4) {
      return 0;
    }
    return (body[0] & 0xFF)
        | ((body[1] & 0xFF) << 8)
        | ((body[2] & 0xFF) << 16)
        | ((body[3] & 0xFF) << 24);
  }

  private static List<GuildRankRow> readBoard(Connection conn, Integer stage) throws SQLException {
    boolean guild = PvpMatchService.hasTable(conn, "game_guild")
        && hasColumn(conn, "game_guild", "master_character_id");
    boolean master = guild && PvpMatchService.hasTable(conn, "game_character")
        && hasColumn(conn, "game_character", "name");
    boolean weekly = hasColumn(conn, "guild_expedition_run", "week_key");
    String sql = boardSql(guild, master, weekly, stage != null);
    List<GuildRankRow> rows = new ArrayList<>();
    try (var query = conn.prepareStatement(sql)) {
      int parameter = 1;
      if (weekly) {
        query.setString(parameter++, RaidInstanceService.weekKey(Instant.now()));
      }
      if (stage != null) {
        query.setInt(parameter, stage);
      }
      try (var row = query.executeQuery()) {
        while (row.next()) {
          rows.add(new GuildRankRow(rows.size() + 1L, row.getLong(1), row.getString(2),
              row.getLong(3), row.getLong(4), row.getString(5), row.getLong(6),
              row.getLong(7), row.getLong(8), row.getLong(9)));
        }
      }
    }
    return rows;
  }

  private static String boardSql(boolean guild, boolean master, boolean weekly, boolean stage) {
    // Runs and contributors have different cardinalities. Aggregate them separately before the join.
    String filterWeek = weekly ? " AND week_key=?" : "";
    String filterStage = stage ? " AND stage_hash=?" : "";
    String identity = guild ? "COALESCE(g.guild_id,t.name,''),COALESCE(g.level,0),"
        + "COALESCE(g.master_character_id,0)" : "COALESCE(t.name,''),0,0";
    String masterName = master ? "COALESCE(ch.name,'')" : "''";
    String joinGuild = guild ? " LEFT JOIN game_guild g ON g.id=t.guild_id" : "";
    String joinMaster = master ? " LEFT JOIN game_character ch ON ch.id=g.master_character_id" : "";
    String limit = stage ? " LIMIT " + TOP : "";
    return "WITH eligible AS (SELECT run_id,guild_id,guild_name,clear_time_sec,"
        + " CASE WHEN completed_at>0 THEN completed_at ELSE started_at END AS stamp"
        + " FROM guild_expedition_run WHERE settled=1" + filterWeek + filterStage + "),"
        + " totals AS (SELECT guild_id,MAX(guild_name) AS name,COALESCE(SUM(clear_time_sec),0) AS seconds,"
        + " MAX(stamp) AS latest FROM eligible GROUP BY guild_id),"
        + " scores AS (SELECT e.guild_id,COUNT(DISTINCT c.character_id) AS members,"
        + " SUM(c.clear_points) AS points FROM eligible e JOIN guild_expedition_contrib c"
        + " ON c.run_id=e.run_id GROUP BY e.guild_id)"
        + " SELECT t.guild_id," + identity + "," + masterName + ",COALESCE(s.members,0),"
        + " COALESCE(s.points,0) AS points,t.seconds,t.latest FROM totals t"
        + " LEFT JOIN scores s ON s.guild_id=t.guild_id" + joinGuild + joinMaster
        + " ORDER BY points DESC, CASE WHEN t.seconds>0 THEN t.seconds ELSE 2147483647 END ASC,"
        + " t.guild_id ASC" + limit;
  }
}
