// 【模块职责】编码 S2C 0xAA6D 通关点数推送并提供单人/小公会远征结算桥接。
// 【上游入口与下游输出】只读校验 game_guild/guild_member/guild_expedition_run，复用 GuildExpeditionService 完成结算并下发 0xAA6D。
// 【线程模型与不变量】无共享可变状态；严格衔接 2 级非新手公会准入与每周幂等锁，绝不修改 SoloGuildProgress 或 GuildHandler。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整点数公式或 0xAA6D 字段后运行 L005ExpeditionQueryAndPushTest。
package org.jfzr.expansion.l005;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import java.util.function.Consumer;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.session.Session;

public final class L005ExpeditionClearPush {
  /** p12_s2c_catalog.tsv:L376 登记的 GuildExpedtionClearPointResult 推送 opcode (43629)。 */
  public static final int OP_CLEAR_POINT_PUSH = 0xAA6D;
  /** opcodes.csv:L1320 中 hash16(md5(fullname)) 静态推导别名；实机推送以 0xAA6D 为准。 */
  public static final int OP_CLEAR_POINT_PUSH_CATALOG_ALIAS = 0xD24F;

  private static final long MAX_UINT32 = 0xFFFF_FFFFL;
  private static final long BASE_TIME_POINT = 3600L;
  private static final long MAX_TIME_PENALTY = 3500L;
  private static final long PENALTY_PER_SECOND = 10L;

  private L005ExpeditionClearPush() {}

  public record ClearPointPayload(int result, long clearTimePoint) {}

  public record SoloGuildEligibility(
      int resultCode, int guildId, String guildName, int guildLevel, String grade) {
    public boolean eligible() {
      return resultCode == GuildExpeditionService.RESULT_OK;
    }
  }

  public record ClearPushOutcome(
      int resultCode, long runId, long clearTimePoint, Packet pushPacket, String reason) {
    public boolean ok() {
      return resultCode == GuildExpeditionService.RESULT_OK;
    }
  }

  /**
   * 编码 S2C 0xAA6D (GuildExpedtionClearPointResult): {@code Result|i32} + {@code ClearTimePoint|u32}。
   */
  public static Packet encodeClearPointResult(int result, long clearTimePoint) {
    if (clearTimePoint < 0L || clearTimePoint > MAX_UINT32) {
      throw new IllegalArgumentException("ClearTimePoint out of u32 range: " + clearTimePoint);
    }
    byte[] body = new PacketWriter().u32(result & MAX_UINT32).u32(clearTimePoint).toByteArray();
    return new Packet(OP_CLEAR_POINT_PUSH, body);
  }

  public static ClearPointPayload decodeClearPointResult(byte[] body) {
    PacketReader reader = new PacketReader(body);
    int result = (int) reader.u32();
    long clearTimePoint = reader.u32();
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException("Unread bytes in 0xAA6D: " + reader.remaining());
    }
    return new ClearPointPayload(result, clearTimePoint);
  }

  public static long computeClearTimePoint(long clearTimeSec) {
    long safeSec = Math.max(1L, clearTimeSec);
    long penalty = Math.min(MAX_TIME_PENALTY, safeSec * PENALTY_PER_SECOND);
    return BASE_TIME_POINT - penalty;
  }

  /**
   * 只读检查角色所在公会是否满足 SoloGuildProgress 升级后的 2 级非新手远征准入条件。
   */
  public static SoloGuildEligibility evaluateSoloGuildEligibility(
      Database database, long characterId) {
    Objects.requireNonNull(database, "database");
    if (characterId <= 0L) {
      return new SoloGuildEligibility(GuildExpeditionService.RESULT_INVALID_STATE, 0, "", 0, "");
    }
    try (Connection conn = database.open()) {
      if (!L005ExpeditionQueryHandler.hasTable(conn, "game_guild")
          || !L005ExpeditionQueryHandler.hasTable(conn, "guild_member")) {
        return new SoloGuildEligibility(GuildExpeditionService.RESULT_NO_GUILD, 0, "", 0, "");
      }
      return readGuildEligibility(conn, characterId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to verify solo guild expedition eligibility", failure);
    }
  }

  /**
   * 只读读取已结算远征记录并构造 0xAA6D 推送包（不执行任何数据库写入）。
   */
  public static ClearPushOutcome buildPushForSettledRun(
      Database database, long characterId, long runId) {
    SoloGuildEligibility eligibility = evaluateSoloGuildEligibility(database, characterId);
    if (!eligibility.eligible()) {
      return rejected(eligibility.resultCode(), runId, "Guild not eligible for expedition");
    }
    if (runId <= 0L) {
      return rejected(GuildExpeditionService.RESULT_INVALID_STATE, runId, "Invalid runId");
    }
    long clearTimeSec = readSettledClearTimeSec(database, runId, eligibility.guildId());
    if (clearTimeSec < 0L) {
      return rejected(GuildExpeditionService.RESULT_INVALID_STATE, runId, "Run not settled for guild");
    }
    long point = computeClearTimePoint(clearTimeSec);
    return new ClearPushOutcome(
        GuildExpeditionService.RESULT_OK,
        runId,
        point,
        encodeClearPointResult(GuildExpeditionService.RESULT_OK, point),
        "CLEARED");
  }

  public static ClearPushOutcome settleSoloOrSmallGuildAndPush(
      GameContext context,
      Session session,
      int stageHash,
      long bossMaxHp,
      long damageDealt,
      long diamondPool) {
    Objects.requireNonNull(context, "context");
    Objects.requireNonNull(session, "session");
    long characterId = session.characterId();
    var actor = characterId > 0L ? context.characters().findById(characterId) : null;
    String playerName = actor == null ? "" : actor.name();
    return settleSoloOrSmallGuildAndPush(
        context.database(),
        characterId,
        playerName,
        stageHash,
        bossMaxHp,
        damageDealt,
        diamondPool,
        pkt -> context.sendPacket(session, pkt));
  }

  /**
   * 单人/小公会远征结算桥接：校验 2 级非新手准入 -> 复用 GuildExpeditionService 生命周期与周幂等锁 -> 下发 0xAA6D。
   */
  public static ClearPushOutcome settleSoloOrSmallGuildAndPush(
      Database database,
      long characterId,
      String playerName,
      int stageHash,
      long bossMaxHp,
      long damageDealt,
      long diamondPool,
      Consumer<Packet> sender) {
    Objects.requireNonNull(database, "database");
    Objects.requireNonNull(sender, "sender");
    SoloGuildEligibility eligibility = evaluateSoloGuildEligibility(database, characterId);
    if (!eligibility.eligible()) {
      return emitOutcome(rejected(eligibility.resultCode(), 0L, "Guild not eligible"), sender);
    }
    if (stageHash == 0 || bossMaxHp <= 0L || damageDealt < bossMaxHp || diamondPool < 0L) {
      return emitOutcome(
          rejected(GuildExpeditionService.RESULT_INVALID_STATE, 0L, "Invalid clear parameters"),
          sender);
    }
    return executeSettlementAndPush(
        database, Math.toIntExact(characterId), playerName, stageHash, bossMaxHp, damageDealt, diamondPool, sender);
  }

  private static ClearPushOutcome executeSettlementAndPush(
      Database database,
      int charId,
      String playerName,
      int stageHash,
      long bossMaxHp,
      long damageDealt,
      long diamondPool,
      Consumer<Packet> sender) {
    P12WaveStateDao p12Dao = new P12WaveStateDao(database);
    var entered = GuildExpeditionService.enterExpeditionStage(p12Dao, charId, stageHash, bossMaxHp);
    if (!entered.ok()) {
      return emitOutcome(rejected(entered.resultCode(), entered.runId(), entered.reason()), sender);
    }
    long runId = entered.runId();
    var damaged =
        GuildExpeditionService.reportExpeditionDamage(p12Dao, runId, charId, playerName, damageDealt);
    if (!damaged.ok() || damaged.remainingHp() != 0L) {
      return emitOutcome(rejected(damaged.resultCode(), runId, damaged.reason()), sender);
    }
    var settled =
        GuildExpeditionService.settleExpeditionByOfficer(p12Dao, runId, diamondPool, charId);
    if (!settled.ok()) {
      return emitOutcome(rejected(settled.resultCode(), runId, settled.reason()), sender);
    }
    ClearPushOutcome outcome = buildPushForSettledRun(database, charId, runId);
    return emitOutcome(outcome, sender);
  }

  private static SoloGuildEligibility readGuildEligibility(Connection conn, long characterId)
      throws SQLException {
    String sql = "SELECT g.id, g.guild_id, g.level, g.novice, m.grade "
        + "FROM guild_member m INNER JOIN game_guild g ON g.id = m.guild_id "
        + "WHERE m.character_id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new SoloGuildEligibility(GuildExpeditionService.RESULT_NO_GUILD, 0, "", 0, "");
        }
        int guildId = rs.getInt(1);
        String guildName = rs.getString(2);
        int level = rs.getInt(3);
        boolean novice = rs.getInt(4) != 0;
        String grade = rs.getString(5);
        int code = resolveEligibilityCode(novice, level);
        return new SoloGuildEligibility(
            code, guildId, guildName == null ? "" : guildName, level, grade == null ? "" : grade);
      }
    }
  }

  private static int resolveEligibilityCode(boolean novice, int level) {
    if (novice) {
      return GuildExpeditionService.RESULT_NOVICE_GUILD_FORBIDDEN;
    }
    if (level < GuildExpeditionService.MIN_EXPEDITION_GUILD_LEVEL) {
      return GuildExpeditionService.RESULT_GUILD_LEVEL_TOO_LOW;
    }
    return GuildExpeditionService.RESULT_OK;
  }

  private static long readSettledClearTimeSec(Database database, long runId, int guildId) {
    try (Connection conn = database.open()) {
      if (!L005ExpeditionQueryHandler.hasTable(conn, "guild_expedition_run")) {
        return -1L;
      }
      String sql = "SELECT clear_time_sec FROM guild_expedition_run "
          + "WHERE run_id = ? AND guild_id = ? AND settled = 1 AND state = 'CLEARED' LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, runId);
        ps.setInt(2, guildId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getLong(1) : -1L;
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read settled expedition clear_time_sec", failure);
    }
  }

  private static ClearPushOutcome rejected(int resultCode, long runId, String reason) {
    return new ClearPushOutcome(
        resultCode, runId, 0L, encodeClearPointResult(resultCode, 0L), reason);
  }

  private static ClearPushOutcome emitOutcome(ClearPushOutcome outcome, Consumer<Packet> sender) {
    sender.accept(outcome.pushPacket());
    return outcome;
  }
}
