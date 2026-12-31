// 【模块职责】在 OP_UPDATE_MEMBER_INFO (0x57F0) 进入团本服务前以服务端权威角色等级与战力快照覆写载荷。
// 【上游入口与下游输出】PartyAndRankActivity/团本路由前置调用；输出清洗后 Packet 并透传至 RaidInstanceService。
// 【线程模型与不变量】无状态只读校验，绝不信任客户端自报的 level/villageDps/overPower，保留就绪与候场标记。
// 【安全修改指南（供人类与轻量 AI 阅读）】变动 0x57F0 字段布局后需同步 L008ContributionAndPendingLootTest。
package org.jfzr.expansion.l008;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import java.util.OptionalLong;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.TownCombatPowerSync;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.session.Session;

public final class L008MemberPowerSanitizer {
  public static final int OP_UPDATE_MEMBER_INFO = RaidInstanceService.OP_UPDATE_MEMBER_INFO;
  private static final int UPDATE_HEADER_BYTES = 16;

  private L008MemberPowerSanitizer() {}

  public record PowerSnapshot(int level, long villageDps, int overPower) {}

  @FunctionalInterface
  public interface PowerSnapshotProvider {
    PowerSnapshot resolve(Database database, Session session, CharacterDao.Character character);
  }

  public record SanitizeResult(
      boolean accepted,
      boolean modified,
      Packet sanitizedPacket,
      PowerSnapshot authoritative,
      PowerSnapshot claimed,
      String reason) {}

  public static SanitizeResult sanitizeUpdateMemberInfo(
      Database database, CharacterDao characterDao, int characterId, Session session, Packet packet) {
    return sanitizeUpdateMemberInfo(
        database, characterDao, characterId, session, packet, L008MemberPowerSanitizer::defaultPowerSnapshot);
  }

  public static SanitizeResult sanitizeUpdateMemberInfo(
      Database database,
      CharacterDao characterDao,
      int characterId,
      Session session,
      Packet packet,
      PowerSnapshotProvider snapshotProvider) {
    if (packet == null) {
      return new SanitizeResult(false, false, null, null, null, "MISSING_PACKET");
    }
    if (packet.opcode() != OP_UPDATE_MEMBER_INFO) {
      return new SanitizeResult(true, false, packet, null, null, "PASSTHROUGH_NON_57F0");
    }
    int resolvedCharId = resolveCharacterId(characterId, session);
    if (database == null || characterDao == null || resolvedCharId <= 0) {
      return new SanitizeResult(false, false, null, null, null, "INVALID_CHARACTER");
    }
    CharacterDao.Character character = characterDao.findById((long) resolvedCharId);
    if (character == null) {
      return new SanitizeResult(false, false, null, null, null, "CHARACTER_NOT_FOUND");
    }
    byte[] body = packet.body() == null ? new byte[0] : packet.body();
    if (body.length < UPDATE_HEADER_BYTES) {
      return new SanitizeResult(true, false, packet, null, null, "READ_ONLY_QUERY");
    }
    PowerSnapshotProvider provider =
        snapshotProvider == null ? L008MemberPowerSanitizer::defaultPowerSnapshot : snapshotProvider;
    PowerSnapshot authoritative = sanitizeSnapshot(provider.resolve(database, session, character), character);
    return rewritePayload(body, authoritative);
  }

  public static SanitizeResult sanitizeAndDispatch(
      P12WaveStateDao dao,
      CharacterDao characterDao,
      int characterId,
      Session session,
      Packet packet,
      Map<String, Object> overrides) {
    return sanitizeAndDispatch(
        dao,
        characterDao,
        characterId,
        session,
        packet,
        overrides,
        L008MemberPowerSanitizer::defaultPowerSnapshot);
  }

  public static SanitizeResult sanitizeAndDispatch(
      P12WaveStateDao dao,
      CharacterDao characterDao,
      int characterId,
      Session session,
      Packet packet,
      Map<String, Object> overrides,
      PowerSnapshotProvider snapshotProvider) {
    Database database = dao == null ? null : dao.database();
    SanitizeResult result =
        sanitizeUpdateMemberInfo(
            database, characterDao, characterId, session, packet, snapshotProvider);
    if (!result.accepted()) {
      if (overrides != null) {
        overrides.put("Result", 1);
        overrides.put("MemberCount", 0);
      }
      return result;
    }
    int resolvedCharId = resolveCharacterId(characterId, session);
    RaidInstanceService.handlePacket(
        dao, resolvedCharId, session, result.sanitizedPacket(), overrides);
    return result;
  }

  public static PowerSnapshot defaultPowerSnapshot(
      Database database, Session session, CharacterDao.Character character) {
    int level = Math.max(1, character.level());
    long villageDps = queryAuthoritativeVillageDps(database, (int) character.id());
    int overPower = queryAuthoritativeOverPower(database, session, (int) character.id());
    return new PowerSnapshot(level, villageDps, overPower);
  }

  private static SanitizeResult rewritePayload(byte[] body, PowerSnapshot authoritative) {
    PacketReader reader = new PacketReader(body);
    int claimedLevel = (int) reader.u32();
    long claimedDps = reader.u64();
    int claimedOverPower = (int) reader.u32();
    byte[] trailing = reader.rest();
    PowerSnapshot claimed = new PowerSnapshot(claimedLevel, claimedDps, claimedOverPower);
    boolean modified =
        claimedLevel != authoritative.level()
            || claimedDps != authoritative.villageDps()
            || claimedOverPower != authoritative.overPower();
    byte[] rewrittenBody =
        new PacketWriter()
            .u32(authoritative.level())
            .u64(authoritative.villageDps())
            .u32(authoritative.overPower())
            .bytes(trailing)
            .toByteArray();
    Packet sanitizedPacket = new Packet(OP_UPDATE_MEMBER_INFO, rewrittenBody);
    String reason = modified ? "OVERWRITTEN_WITH_AUTHORITATIVE_POWER" : "MATCHED_AUTHORITATIVE_POWER";
    return new SanitizeResult(true, modified, sanitizedPacket, authoritative, claimed, reason);
  }

  private static PowerSnapshot sanitizeSnapshot(
      PowerSnapshot raw, CharacterDao.Character character) {
    int authLevel = Math.max(1, character.level());
    if (raw == null) {
      return new PowerSnapshot(authLevel, 0L, 0);
    }
    long authDps = Math.max(0L, raw.villageDps());
    int authOverPower = Math.max(0, raw.overPower());
    return new PowerSnapshot(authLevel, authDps, authOverPower);
  }

  private static int resolveCharacterId(int characterId, Session session) {
    if (characterId > 0) {
      return characterId;
    }
    return session == null ? 0 : session.characterId();
  }

  private static long queryAuthoritativeVillageDps(Database database, int characterId) {
    if (database == null || characterId <= 0) {
      return 0L;
    }
    try (Connection conn = database.open()) {
      if (!L008RaidContributionLedger.tableExists(conn, "rank_dps_record")
          || !TradeModels.columnExists(conn, "rank_dps_record", "dps")) {
        return 0L;
      }
      String sql = "SELECT COALESCE(MAX(dps), 0) FROM rank_dps_record WHERE character_id = ?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? Math.max(0L, rs.getLong(1)) : 0L;
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query authoritative villageDps", failure);
    }
  }

  private static int queryAuthoritativeOverPower(
      Database database, Session session, int characterId) {
    if (database == null || characterId <= 0) {
      return 0;
    }
    OptionalLong combatPower =
        TownCombatPowerSync.computeAuthoritativeCombatPower(database, session, characterId);
    if (combatPower.isPresent()) {
      return clampOverPower(combatPower.getAsLong());
    }
    try (Connection conn = database.open()) {
      OptionalLong rankPower = queryRankCombatPower(conn, characterId);
      if (rankPower.isPresent()) {
        return clampOverPower(rankPower.getAsLong());
      }
      return queryQuestPermanentOverPower(conn, characterId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query authoritative overPower", failure);
    }
  }

  private static OptionalLong queryRankCombatPower(Connection conn, int characterId)
      throws SQLException {
    if (!L008RaidContributionLedger.tableExists(conn, "rank_combat_power")
        || !TradeModels.columnExists(conn, "rank_combat_power", "combat_power")) {
      return OptionalLong.empty();
    }
    String sql = "SELECT combat_power FROM rank_combat_power WHERE character_id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? OptionalLong.of(rs.getLong(1)) : OptionalLong.empty();
      }
    }
  }

  private static int queryQuestPermanentOverPower(Connection conn, int characterId)
      throws SQLException {
    if (!L008RaidContributionLedger.tableExists(conn, "character_quest_permanent_stat")) {
      return 0;
    }
    String sql =
        "SELECT COALESCE(SUM(value), 0) FROM character_quest_permanent_stat "
            + "WHERE character_id = ? AND stat_name = 'OverPower'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? clampOverPower(Math.round(rs.getDouble(1))) : 0;
      }
    }
  }

  private static int clampOverPower(long raw) {
    return (int) Math.min(Integer.MAX_VALUE, Math.max(0L, raw));
  }
}
