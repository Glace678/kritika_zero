// 【模块职责】编码 S2C 0xAA6D 通关点数推送并提供单人/小公会远征单事务原子结算桥接。
// 【上游入口与下游输出】前置校验参数/软删/AUTH_KEY_SIEGE 官员权限，单事务复用 L005ExpeditionAntiFarmGuard 记分与周锁并提交后下发 0xAA6D。
// 【线程模型与不变量】无共享可变状态；enter/damage/settle 全程收口单 WriteTxn，任一步骤失败回滚零残留，绝不修改存量核心类。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整准入、事务边界或 0xAA6D 字段后运行 L005ExpeditionQueryAndPushTest。
package org.jfzr.expansion.l005;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.Objects;
import java.util.function.Consumer;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.WriteTxn;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.session.Session;

public final class L005ExpeditionClearPush {
  /** p12_s2c_catalog.tsv:L376 登记的 GuildExpedtionClearPointResult 推送 opcode (43629)。 */
  public static final int OP_CLEAR_POINT_PUSH = 0xAA6D;
  /** opcodes.csv:L1320 中 hash16(md5(fullname)) 静态推导别名；实机推送以 0xAA6D 为准。 */
  public static final int OP_CLEAR_POINT_PUSH_CATALOG_ALIAS = 0xD24F;

  public static final long MAX_BOSS_HP = 1_000_000_000_000L;
  public static final long MAX_DAMAGE_DEALT = 1_000_000_000_000L;
  public static final long MAX_DIAMOND_POOL = 1_000_000_000L;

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

  private record TxSettlementResult(int resultCode, long runId, long clearTimeSec, String reason) {
    boolean ok() {
      return resultCode == GuildExpeditionService.RESULT_OK;
    }
  }

  private record ClearRequest(
      int charId, String playerName, int stageHash, long bossMaxHp, long damageDealt,
      long diamondPool) {}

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
   * 只读检查角色是否存活、具备 AUTH_KEY_SIEGE 官员权限且所在公会满足 2 级非新手远征准入条件。
   */
  public static SoloGuildEligibility evaluateSoloGuildEligibility(
      Database database, long characterId) {
    Objects.requireNonNull(database, "database");
    if (!isValidCharacterId(characterId)) {
      return new SoloGuildEligibility(GuildExpeditionService.RESULT_INVALID_STATE, 0, "", 0, "");
    }
    try (Connection conn = database.open()) {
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
    var actor = isValidCharacterId(characterId) ? context.characters().findById(characterId) : null;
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
   * 单人/小公会远征单事务结算桥接：前置参数与身份/权限校验 -> 单 WriteTxn 执行入场/去保底记伤/防刷结算 -> 提交后下发 0xAA6D。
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
    String paramError = validateSettlementParams(
        characterId, stageHash, bossMaxHp, damageDealt, diamondPool);
    if (paramError != null) {
      return emitOutcome(
          rejected(GuildExpeditionService.RESULT_INVALID_STATE, 0L, paramError), sender);
    }
    SoloGuildEligibility preCheck = evaluateSoloGuildEligibility(database, characterId);
    if (!preCheck.eligible()) {
      return emitOutcome(rejected(preCheck.resultCode(), 0L, "Guild not eligible"), sender);
    }
    ensureExpeditionSchema(database);
    ClearRequest request = new ClearRequest(
        (int) characterId, playerName, stageHash, bossMaxHp, damageDealt, diamondPool);
    TxSettlementResult txResult = executeSettlementAtomic(database, request);
    if (!txResult.ok()) {
      return emitOutcome(
          rejected(txResult.resultCode(), txResult.runId(), txResult.reason()), sender);
    }
    long point = computeClearTimePoint(txResult.clearTimeSec());
    ClearPushOutcome outcome = new ClearPushOutcome(
        GuildExpeditionService.RESULT_OK,
        txResult.runId(),
        point,
        encodeClearPointResult(GuildExpeditionService.RESULT_OK, point),
        "CLEARED");
    return emitOutcome(outcome, sender);
  }

  private static boolean isValidCharacterId(long characterId) {
    return characterId > 0L && characterId <= Integer.MAX_VALUE;
  }

  private static String validateSettlementParams(
      long characterId, int stageHash, long bossMaxHp, long damageDealt, long diamondPool) {
    if (!isValidCharacterId(characterId)) {
      return "Invalid characterId out of i32 positive range";
    }
    if (stageHash <= 0) {
      return "Invalid stageHash";
    }
    if (bossMaxHp <= 0L || bossMaxHp > MAX_BOSS_HP) {
      return "Invalid bossMaxHp";
    }
    if (damageDealt <= 0L || damageDealt < bossMaxHp || damageDealt > MAX_DAMAGE_DEALT) {
      return "Invalid damageDealt";
    }
    if (diamondPool < 0L || diamondPool > MAX_DIAMOND_POOL) {
      return "Invalid diamondPool";
    }
    return null;
  }

  private static void ensureExpeditionSchema(Database database) {
    try (Connection conn = database.open()) {
      L005ExpeditionAntiFarmGuard.ensureSchema(conn);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to initialize expedition schema", failure);
    }
  }

  private static TxSettlementResult executeSettlementAtomic(
      Database database, ClearRequest request) {
    try (Connection conn = database.open();
        WriteTxn tx = new WriteTxn(conn)) {
      TxSettlementResult result = runSettlementInTx(conn, request);
      if (result.ok()) {
        tx.commit();
      }
      return result;
    } catch (BusinessRejectionException rejection) {
      String msg = rejection.getMessage() == null ? "Rejected" : rejection.getMessage();
      return new TxSettlementResult(GuildExpeditionService.RESULT_INVALID_STATE, 0L, 0L, msg);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to settle guild expedition atomically", failure);
    }
  }

  private static TxSettlementResult runSettlementInTx(Connection conn, ClearRequest req)
      throws SQLException {
    SoloGuildEligibility eligibility = readGuildEligibility(conn, req.charId());
    if (!eligibility.eligible()) {
      return new TxSettlementResult(eligibility.resultCode(), 0L, 0L, "Guild not eligible");
    }
    long nowMs = System.currentTimeMillis();
    String weekKey = RaidInstanceService.weekKey(Instant.ofEpochMilli(nowMs));
    if (L005ExpeditionAntiFarmGuard.hasWeeklyStageLock(
        conn, req.charId(), req.stageHash(), weekKey, 0L)) {
      return new TxSettlementResult(
          GuildExpeditionService.RESULT_INVALID_STATE, 0L, 0L, "Weekly expedition lock active");
    }
    if (hasActiveStageRun(conn, eligibility.guildId(), req.stageHash())) {
      return new TxSettlementResult(
          GuildExpeditionService.RESULT_ALREADY_ACTIVE, 0L, 0L, "Active expedition already exists");
    }
    long runId = insertActiveRun(conn, eligibility, req, weekKey, nowMs);
    long effectiveDamage = Math.min(req.damageDealt(), req.bossMaxHp());
    L005ExpeditionAntiFarmGuard.upsertDamageOnly(
        conn, runId, req.charId(), req.playerName(), effectiveDamage, nowMs);
    long clearTimeSec = 1L;
    markBossDefeated(conn, runId, clearTimeSec);
    var score = L005ExpeditionAntiFarmGuard.finalizeSettledClearPoints(
        conn, runId, eligibility.guildId(), req.stageHash(), weekKey, nowMs);
    if (score.blockedByWeeklyLock() > 0) {
      return new TxSettlementResult(
          GuildExpeditionService.RESULT_INVALID_STATE, 0L, 0L, "Weekly expedition lock active");
    }
    awardSoloDiamonds(conn, runId, eligibility.guildId(), req, weekKey, nowMs);
    markRunCleared(conn, runId, req.diamondPool(), weekKey, nowMs);
    return new TxSettlementResult(GuildExpeditionService.RESULT_OK, runId, clearTimeSec, "CLEARED");
  }

  private static boolean hasActiveStageRun(Connection conn, int guildId, int stageHash)
      throws SQLException {
    String sql = "SELECT 1 FROM guild_expedition_run "
        + "WHERE guild_id = ? AND stage_hash = ? AND settled = 0 LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, stageHash);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static long insertActiveRun(
      Connection conn, SoloGuildEligibility eligibility, ClearRequest req, String weekKey,
      long nowMs) throws SQLException {
    String sql = "INSERT INTO guild_expedition_run("
        + "guild_id, guild_name, stage_hash, week_key, boss_max_hp, boss_remaining_hp, state, started_at) "
        + "VALUES(?, ?, ?, ?, ?, ?, 'ACTIVE', ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      ps.setInt(1, eligibility.guildId());
      ps.setString(2, eligibility.guildName());
      ps.setInt(3, req.stageHash());
      ps.setString(4, weekKey);
      ps.setLong(5, req.bossMaxHp());
      ps.setLong(6, req.bossMaxHp());
      ps.setLong(7, nowMs);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        if (!keys.next() || keys.getLong(1) <= 0L) {
          throw new SQLException("Failed to allocate expedition run_id");
        }
        return keys.getLong(1);
      }
    }
  }

  private static void markBossDefeated(Connection conn, long runId, long clearTimeSec)
      throws SQLException {
    String sql = "UPDATE guild_expedition_run "
        + "SET boss_remaining_hp = 0, state = 'BOSS_DEFEATED', clear_time_sec = ? WHERE run_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, clearTimeSec);
      ps.setLong(2, runId);
      ps.executeUpdate();
    }
  }

  private static void awardSoloDiamonds(
      Connection conn, long runId, int guildId, ClearRequest req, String weekKey, long nowMs)
      throws SQLException {
    if (req.diamondPool() <= 0L) {
      return;
    }
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE guild_expedition_contrib SET diamonds_awarded = ?, updated_at = ? "
            + "WHERE run_id = ? AND character_id = ?")) {
      up.setLong(1, req.diamondPool());
      up.setLong(2, nowMs);
      up.setLong(3, runId);
      up.setInt(4, req.charId());
      up.executeUpdate();
    }
    String lockSql = "INSERT INTO guild_expedition_claim_lock("
        + "character_id, stage_hash, week_key, run_id, guild_id, claimed_at) VALUES(?,?,?,?,?,?)";
    try (PreparedStatement lock = conn.prepareStatement(lockSql)) {
      lock.setInt(1, req.charId());
      lock.setInt(2, req.stageHash());
      lock.setString(3, weekKey);
      lock.setLong(4, runId);
      lock.setInt(5, guildId);
      lock.setLong(6, nowMs);
      lock.executeUpdate();
    }
    String walletSql = "INSERT INTO guild_expedition_wallet(character_id, diamonds, updated_at) "
        + "VALUES(?,?,?) ON CONFLICT(character_id) DO UPDATE SET "
        + "diamonds = diamonds + excluded.diamonds, updated_at = excluded.updated_at";
    try (PreparedStatement wallet = conn.prepareStatement(walletSql)) {
      wallet.setInt(1, req.charId());
      wallet.setLong(2, req.diamondPool());
      wallet.setLong(3, nowMs);
      wallet.executeUpdate();
    }
  }

  private static void markRunCleared(
      Connection conn, long runId, long diamondPool, String weekKey, long nowMs)
      throws SQLException {
    String sql = "UPDATE guild_expedition_run "
        + "SET state = 'CLEARED', diamond_pool = ?, settled = 1, completed_at = ?, week_key = ? "
        + "WHERE run_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, diamondPool);
      ps.setLong(2, nowMs);
      ps.setString(3, weekKey);
      ps.setLong(4, runId);
      ps.executeUpdate();
    }
  }

  private static SoloGuildEligibility readGuildEligibility(Connection conn, long characterId)
      throws SQLException {
    if (!L005ExpeditionQueryHandler.hasTable(conn, "game_guild")
        || !L005ExpeditionQueryHandler.hasTable(conn, "guild_member")) {
      return new SoloGuildEligibility(GuildExpeditionService.RESULT_NO_GUILD, 0, "", 0, "");
    }
    String sql = buildEligibilityQuery(conn);
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new SoloGuildEligibility(GuildExpeditionService.RESULT_NO_GUILD, 0, "", 0, "");
        }
        int guildId = rs.getInt(1);
        String guildName = rs.getString(2) == null ? "" : rs.getString(2);
        int level = rs.getInt(3);
        boolean novice = rs.getInt(4) != 0;
        String grade = rs.getString(5) == null ? "" : rs.getString(5);
        int code = resolveEligibilityCode(conn, guildId, novice, level, grade);
        return new SoloGuildEligibility(code, guildId, guildName, level, grade);
      }
    }
  }

  private static String buildEligibilityQuery(Connection conn) throws SQLException {
    boolean hasAliveGuard = L005ExpeditionQueryHandler.hasTable(conn, "game_character")
        && L005ExpeditionQueryHandler.hasColumn(conn, "game_character", "delete_at");
    if (!hasAliveGuard) {
      return "SELECT g.id, g.guild_id, g.level, g.novice, m.grade "
          + "FROM guild_member m INNER JOIN game_guild g ON g.id = m.guild_id "
          + "WHERE m.character_id = ? LIMIT 1";
    }
    return "SELECT g.id, g.guild_id, g.level, g.novice, m.grade "
        + "FROM guild_member m INNER JOIN game_guild g ON g.id = m.guild_id "
        + "LEFT JOIN game_character ch ON ch.id = m.character_id "
        + "WHERE m.character_id = ? "
        + "AND (ch.id IS NULL OR ch.delete_at IS NULL OR trim(ch.delete_at) = '') LIMIT 1";
  }

  private static int resolveEligibilityCode(
      Connection conn, int guildId, boolean novice, int level, String grade) throws SQLException {
    if (novice) {
      return GuildExpeditionService.RESULT_NOVICE_GUILD_FORBIDDEN;
    }
    if (level < GuildExpeditionService.MIN_EXPEDITION_GUILD_LEVEL) {
      return GuildExpeditionService.RESULT_GUILD_LEVEL_TOO_LOW;
    }
    if (!GuildExpeditionService.hasAuthority(
        conn, guildId, grade, GuildExpeditionService.AUTH_KEY_SIEGE)) {
      return GuildExpeditionService.RESULT_PERMISSION_DENIED;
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
