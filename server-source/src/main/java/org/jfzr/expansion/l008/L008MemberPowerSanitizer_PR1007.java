// 【模块职责】拦截 OP_UPDATE_MEMBER_INFO (0x57F0) 报文并以服务端权威角色等级与战力快照覆写载荷。
// 【上游入口与下游输出】在报文进入 RaidInstanceService 前调用，只读查询 CharacterDao 与榜单表后透传。
// 【线程模型与不变量】纯只读核验无写副作用；短于 16 字节的查询包原样透传，保留 isReady/inWaiting 尾部标志。
// 【安全修改指南（供人类与轻量 AI 阅读）】变动 0x57F0 字段布局后须同步 RaidInstanceService 并跑 L008 测试。
package org.jfzr.expansion.l008;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.session.Session;

/**
 * OP_UPDATE_MEMBER_INFO (0x57F0) 服务端权威战力核验网关，防止客户端伪造 level/villageDps/overPower 混团。
 */
public final class L008MemberPowerSanitizer_PR1007 {
  private static final int UPDATE_HEADER_BYTES = 16;

  public record AuthoritativePowerSnapshot(
      int characterId, int level, long villageDps, int overPower) {}

  public record SanitizeResult(
      byte[] sanitizedBody,
      AuthoritativePowerSnapshot authoritative,
      boolean modified,
      int reportedLevel,
      long reportedVillageDps,
      int reportedOverPower) {}

  private L008MemberPowerSanitizer_PR1007() {}

  public static AuthoritativePowerSnapshot loadAuthoritativeSnapshot(
      P12WaveStateDao dao, CharacterDao characterDao, int characterId) {
    if (dao == null || characterId <= 0) {
      return new AuthoritativePowerSnapshot(Math.max(0, characterId), 0, 0L, 0);
    }
    int level = resolveAuthoritativeLevel(dao, characterDao, characterId);
    return dao.runRead(
        conn -> {
          long dps = queryAuthoritativeDps(conn, characterId);
          int overPower = queryAuthoritativeOverPower(conn, characterId);
          return new AuthoritativePowerSnapshot(characterId, level, dps, overPower);
        });
  }

  public static SanitizeResult sanitizeUpdateMemberInfoBody(
      P12WaveStateDao dao, CharacterDao characterDao, int characterId, byte[] rawBody) {
    byte[] safeBody = rawBody == null ? new byte[0] : rawBody;
    AuthoritativePowerSnapshot snapshot = loadAuthoritativeSnapshot(dao, characterDao, characterId);
    if (safeBody.length < UPDATE_HEADER_BYTES || characterId <= 0) {
      return new SanitizeResult(safeBody, snapshot, false, -1, -1L, -1);
    }
    PacketReader reader = new PacketReader(safeBody);
    int reportedLevel = (int) reader.u32();
    long reportedDps = reader.u64();
    int reportedOverPower = (int) reader.u32();
    byte[] trailing = reader.rest();
    PacketWriter writer =
        new PacketWriter()
            .u32(Integer.toUnsignedLong(snapshot.level()))
            .u64(snapshot.villageDps())
            .u32(Integer.toUnsignedLong(snapshot.overPower()))
            .bytes(trailing);
    boolean modified =
        reportedLevel != snapshot.level()
            || reportedDps != snapshot.villageDps()
            || reportedOverPower != snapshot.overPower();
    return new SanitizeResult(
        writer.toByteArray(), snapshot, modified, reportedLevel, reportedDps, reportedOverPower);
  }

  public static Packet sanitizePacket(
      P12WaveStateDao dao, CharacterDao characterDao, Session session, Packet packet) {
    if (packet == null || packet.opcode() != RaidInstanceService.OP_UPDATE_MEMBER_INFO) {
      return packet;
    }
    int characterId = session == null ? 0 : session.characterId();
    return sanitizePacket(dao, characterDao, characterId, packet);
  }

  public static Packet sanitizePacket(
      P12WaveStateDao dao, CharacterDao characterDao, int characterId, Packet packet) {
    if (packet == null
        || packet.opcode() != RaidInstanceService.OP_UPDATE_MEMBER_INFO
        || characterId <= 0) {
      return packet;
    }
    SanitizeResult result =
        sanitizeUpdateMemberInfoBody(dao, characterDao, characterId, packet.body());
    return new Packet(packet.opcode(), result.sanitizedBody());
  }

  public static SanitizeResult handleSanitizedUpdateMemberInfo(
      P12WaveStateDao dao,
      CharacterDao characterDao,
      int characterId,
      Session session,
      Packet packet,
      Map<String, Object> overrides) {
    if (dao == null || packet == null || overrides == null) {
      return new SanitizeResult(
          new byte[0], new AuthoritativePowerSnapshot(0, 0, 0L, 0), false, -1, -1L, -1);
    }
    int resolvedId = characterId;
    if (resolvedId <= 0 && session != null) {
      resolvedId = session.characterId();
    }
    SanitizeResult result =
        sanitizeUpdateMemberInfoBody(dao, characterDao, resolvedId, packet.body());
    Packet sanitized = new Packet(packet.opcode(), result.sanitizedBody());
    RaidInstanceService.handlePacket(dao, resolvedId, session, sanitized, overrides);
    return result;
  }

  private static int resolveAuthoritativeLevel(
      P12WaveStateDao dao, CharacterDao characterDao, int characterId) {
    boolean fullSchema =
        dao.runRead(
            conn ->
                L008RaidContributionLedger_PR1007.tableExists(conn, "game_character")
                    && TradeModels.columnExists(conn, "game_character", "account_id")
                    && TradeModels.columnExists(conn, "game_character", "part_head"));
    if (fullSchema) {
      CharacterDao effectiveDao =
          characterDao != null ? characterDao : new CharacterDao(dao.database());
      CharacterDao.Character character = effectiveDao.findById(characterId);
      return character == null ? 0 : Math.max(1, character.level());
    }
    return dao.runRead(conn -> queryMinimalCharacterLevel(conn, characterId));
  }

  private static int queryMinimalCharacterLevel(Connection conn, int characterId)
      throws SQLException {
    if (!L008RaidContributionLedger_PR1007.tableExists(conn, "game_character")
        || !TradeModels.columnExists(conn, "game_character", "level")) {
      return 0;
    }
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT level FROM game_character WHERE id=? LIMIT 1")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Math.max(1, rs.getInt(1)) : 0;
      }
    }
  }

  private static long queryAuthoritativeDps(Connection conn, int characterId) throws SQLException {
    if (!L008RaidContributionLedger_PR1007.tableExists(conn, "rank_dps_record")
        || !TradeModels.columnExists(conn, "rank_dps_record", "dps")) {
      return 0L;
    }
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT COALESCE(MAX(dps), 0) FROM rank_dps_record WHERE character_id=?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Math.max(0L, rs.getLong(1)) : 0L;
      }
    }
  }

  private static int queryAuthoritativeOverPower(Connection conn, int characterId)
      throws SQLException {
    if (!L008RaidContributionLedger_PR1007.tableExists(conn, "rank_combat_power")
        || !TradeModels.columnExists(conn, "rank_combat_power", "combat_power")) {
      return 0;
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "SELECT combat_power FROM rank_combat_power WHERE character_id=? LIMIT 1")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return 0;
        }
        long power = Math.max(0L, rs.getLong(1));
        return power > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) power;
      }
    }
  }
}
