// 【职责】办理公会成员分钻、库存余额与分配回执。
// 【上下游】GuildExpeditionService 保留原入口，本模块只管具体业务。
// 【不变量】角色、公会、事务和幂等键保持原边界。
// 【修改指南】先核对正常 SQLite 落盘与原 P12 报文，再改行为。
package org.jfzr.pvp;

import static org.jfzr.pvp.GuildExpeditionService.AUTH_KEY_DISTRIBUTE_DIA;
import static org.jfzr.pvp.GuildExpeditionService.OP_GUILD_DISTRIBUTE_DIA;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.game.GuildSync;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

final class GuildDiamondDistribution {
  private GuildDiamondDistribution() {}

  static byte[] encodeDistributeDiaRequest(
      int targetCharacterId, long amount, String requestKey) {
    PacketWriter writer = new PacketWriter();
    writer.u32(Integer.toUnsignedLong(targetCharacterId));
    writer.u64(amount);
    if (requestKey != null && !requestKey.isBlank()) {
      writer.bytes(RoleListBuilder.wstr(requestKey));
    }
    return writer.toByteArray();
  }

  static long depositGuildTreasuryDia(P12WaveStateDao dao, int guildId, long amount) {
    if (dao == null || guildId <= 0 || amount <= 0L) {
      throw new BusinessRejectionException("Invalid treasury deposit");
    }
    long now = System.currentTimeMillis();
    long balance = dao.runAtomic(true, conn -> {
      GuildExpeditionSchema.ensureSchema(conn);
      return GuildTreasuryLedger.change(conn, guildId, amount, now);
    });
    GuildSync.refreshGuild(dao.database(), guildId);
    return balance;
  }

  private record DistributeDiaRequest(int targetCharacterId, long amount, String requestKey) {}

  record ActorGuild(int guildId, String grade) {}

  static void handleDistributeDia(
      P12WaveStateDao dao, int actorCharacterId, byte[] body, Map<String, Object> overrides) {
    DistributeDiaRequest req = parseDistributeDiaRequest(body);
    if (req == null) {
      overrides.put("Result", "INVALID_PAYLOAD");
      return;
    }
    if (req.amount() <= 0L || req.amount() > Integer.MAX_VALUE) {
      overrides.put("Result", "INVALID_AMOUNT");
      return;
    }
    if (actorCharacterId <= 0) {
      overrides.put("Result", "UNAUTHORIZED");
      return;
    }
    try {
      int syncedGuildId = dao.runAtomic(true, conn -> distributeDiaAtomic(conn, actorCharacterId, req));
      overrides.put("Result", "OK");
      if (syncedGuildId > 0) {
        GuildSync.refreshGuild(dao.database(), syncedGuildId);
      }
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", rejected.getMessage());
    }
  }

  private static int distributeDiaAtomic(
      Connection conn, int actorCharacterId, DistributeDiaRequest req) throws SQLException {
    GuildExpeditionSchema.ensureSchema(conn);
    ActorGuild actor = loadAuthorizedActor(conn, actorCharacterId, false);
    if (!canDistributeDia(conn, actor)) {
      throw new BusinessRejectionException("UNAUTHORIZED");
    }
    if (!isGuildMember(conn, actor.guildId(), req.targetCharacterId())) {
      throw new BusinessRejectionException("TARGET_NOT_IN_GUILD");
    }
    if (GuildTreasuryLedger.hasDistributionKey(conn, req.requestKey())) {
      throw new BusinessRejectionException("DUPLICATE_REQUEST");
    }
    long now = System.currentTimeMillis();
    long treasuryAfter = GuildTreasuryLedger.change(conn, actor.guildId(), -req.amount(), now);
    long targetDiaAfter = GuildTreasuryLedger.creditCharacterDia(conn, req.targetCharacterId(), req.amount());
    GuildTreasuryLedger.recordDiaDistribution(conn, req.requestKey(), actor.guildId(), actorCharacterId,
        req.targetCharacterId(), req.amount(), now);
    var ledger = new UnifiedGameLedgerRepository(
        conn, OP_GUILD_DISTRIBUTE_DIA, "guild:dia:dist:" + req.requestKey());
    ledger.transfer(
        "guild:" + actor.guildId(),
        UnifiedGameLedgerRepository.player(req.targetCharacterId()),
        "DIA",
        0L,
        req.amount(),
        treasuryAfter,
        targetDiaAfter);
    return actor.guildId();
  }

  private static DistributeDiaRequest parseDistributeDiaRequest(byte[] body) {
    if (body == null || body.length < 12) {
      return null;
    }
    PacketReader reader = new PacketReader(body);
    int targetCharacterId = (int) reader.u32();
    long amount = reader.u64();
    if (targetCharacterId <= 0) {
      return null;
    }
    String requestKey;
    if (reader.remaining() == 0) {
      requestKey = "auto:" + targetCharacterId + ":" + amount + ":" + UUID.randomUUID();
    } else {
      requestKey = readStrictWideString(reader);
      if (requestKey == null || requestKey.isBlank() || reader.remaining() != 0) {
        return null;
      }
    }
    return new DistributeDiaRequest(targetCharacterId, amount, requestKey);
  }

  private static String readStrictWideString(PacketReader reader) {
    if (reader.remaining() < 2) {
      return null;
    }
    int codeUnits = reader.u16();
    if (codeUnits < 1 || codeUnits * 2 > reader.remaining()) {
      return null;
    }
    byte[] raw = reader.bytes(codeUnits * 2);
    if (raw[raw.length - 1] != 0 || raw[raw.length - 2] != 0) {
      return null;
    }
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  static ActorGuild loadAuthorizedActor(
      Connection conn, int actorCharacterId, boolean masterOnly) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_member") || !GuildExpeditionRuns.hasGuildMemberGradeColumn(conn)) {
      throw new BusinessRejectionException("UNAUTHORIZED");
    }
    int guildId = 0;
    String grade = "";
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT guild_id, grade FROM guild_member WHERE character_id=?")) {
      ps.setInt(1, actorCharacterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          guildId = rs.getInt(1);
          grade = rs.getString(2);
        }
      }
    }
    if (guildId <= 0 || isNoviceGuild(conn, guildId)) {
      throw new BusinessRejectionException("UNAUTHORIZED");
    }
    if (masterOnly && !"MASTER".equals(grade)) {
      throw new BusinessRejectionException("UNAUTHORIZED");
    }
    return new ActorGuild(guildId, grade == null ? "" : grade);
  }

  private static boolean isNoviceGuild(Connection conn, int guildId) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "game_guild")) {
      return false;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT novice FROM game_guild WHERE id=?")) {
      ps.setInt(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return !rs.next() || rs.getInt(1) != 0;
      }
    }
  }

  private static boolean canDistributeDia(Connection conn, ActorGuild actor) throws SQLException {
    return GuildManagementAuthority.hasAuthority(conn, actor.guildId(), actor.grade(), AUTH_KEY_DISTRIBUTE_DIA);
  }

  private static boolean isGuildMember(Connection conn, int guildId, int targetCharacterId)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT 1 FROM guild_member WHERE character_id=? AND guild_id=?")) {
      ps.setInt(1, targetCharacterId);
      ps.setInt(2, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }
}
