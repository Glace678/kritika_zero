// 【模块职责】管理公会远征进度、Boss 伤害贡献与参与成员钻石精确守恒分配。
// 【上游入口与下游输出】P12SocialService 按 6 个 GuildExpeditionSystem 及相关公会战 opcode 委派至此。
// 【线程模型与不变量】所有只读查询绝不写入或建表；分钻采用最大余数法保证总和严格守恒。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动分钻或结算规则后运行 PhaseEPvpRaidRegression。
package org.jfzr.pvp;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.LoginProtocolCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class GuildExpeditionService {
  public static final int OP_MY_STAGE_RECORDS = 0x1E19;
  public static final int OP_MY_RANK_LIST = 0x2773;
  public static final int OP_MY_RANK_INFO = 0x6E65;
  public static final int OP_CLEAR_INFO = 0x7C2A;
  public static final int OP_STAGE_TOP_RECORDS = 0xD65A;
  public static final int OP_TOP_RANK_LIST = 0xD84B;

  public static final int OP_GUILD_COMP_RECORD = 0x0DE3;
  public static final int OP_GUILD_WITHDRAW_SIEGE = 0x47C9;
  public static final int OP_GUILD_STAGE_CLEAR_RANK = 0x7C10;
  public static final int OP_GUILD_UPDATE_AUTH = 0xCA1A;
  public static final int OP_GUILD_DISTRIBUTE_DIA = 0xDABA;

  public static final Set<Integer> SUPPORTED_OPCODES = Set.of(
      OP_MY_STAGE_RECORDS, OP_MY_RANK_LIST, OP_MY_RANK_INFO,
      OP_CLEAR_INFO, OP_STAGE_TOP_RECORDS, OP_TOP_RANK_LIST);

  public static final Set<Integer> ADVANCED_GUILD_OPCODES = Set.of();

  public static final int MIN_EXPEDITION_GUILD_LEVEL = 2;
  public static final int RANK_INFO_TYPE16 =
      OpcodeHash.hash16("Apple::GuildExpeditionRankInfo");
  public static final int STAGE_RECORD_TYPE16 =
      OpcodeHash.hash16("Apple::GuildExpeditionStageRecord");

  public static final int RESULT_OK = 0;
  public static final int RESULT_NO_GUILD = 1;
  public static final int RESULT_NOVICE_GUILD_FORBIDDEN = 2;
  public static final int RESULT_GUILD_LEVEL_TOO_LOW = 3;
  public static final int RESULT_ALREADY_ACTIVE = 4;
  public static final int RESULT_PERMISSION_DENIED = 5;
  public static final int RESULT_INVALID_STATE = 6;

  private static final int MAX_RANK_LIST_ROWS = 20;

  private static final String[] SCHEMA_DDL = {
    "CREATE TABLE IF NOT EXISTS guild_expedition_run ("
        + "run_id INTEGER PRIMARY KEY AUTOINCREMENT, guild_id INTEGER NOT NULL, "
        + "guild_name TEXT NOT NULL, stage_hash INTEGER NOT NULL, "
        + "boss_max_hp INTEGER NOT NULL, boss_remaining_hp INTEGER NOT NULL, "
        + "state TEXT NOT NULL, clear_time_sec INTEGER NOT NULL DEFAULT 0, "
        + "diamond_pool INTEGER NOT NULL DEFAULT 0, settled INTEGER NOT NULL DEFAULT 0, "
        + "started_at INTEGER NOT NULL, completed_at INTEGER NOT NULL DEFAULT 0)",
    "CREATE TABLE IF NOT EXISTS guild_expedition_contrib ("
        + "run_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
        + "player_name TEXT NOT NULL, damage_dealt INTEGER NOT NULL DEFAULT 0, "
        + "clear_points INTEGER NOT NULL DEFAULT 0, diamonds_awarded INTEGER NOT NULL DEFAULT 0, "
        + "updated_at INTEGER NOT NULL, PRIMARY KEY (run_id, character_id))",
    "CREATE TABLE IF NOT EXISTS guild_expedition_wallet ("
        + "character_id INTEGER PRIMARY KEY, diamonds INTEGER NOT NULL DEFAULT 0, "
        + "updated_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS guild_expedition_claim_lock ("
        + "character_id INTEGER NOT NULL, stage_hash INTEGER NOT NULL, "
        + "week_key TEXT NOT NULL, run_id INTEGER NOT NULL, "
        + "guild_id INTEGER NOT NULL, claimed_at INTEGER NOT NULL, "
        + "PRIMARY KEY (character_id, stage_hash, week_key))",
    "CREATE UNIQUE INDEX IF NOT EXISTS ux_guild_expedition_active_stage "
        + "ON guild_expedition_run(guild_id, stage_hash) WHERE settled = 0"
  };

  private GuildExpeditionService() {}

  public record MemberShare(int characterId, String playerName, long damageDealt, long diamonds) {}

  public record DiamondSplitResult(
      long runId, long diamondPool, long totalDamage, List<MemberShare> shares) {}

  public record ExpeditionSummary(
      long runId, int guildId, String guildName, int stageHash,
      long bossMaxHp, long bossRemainingHp, String state, boolean settled) {}

  public record ExpeditionActionResult(
      int resultCode, long runId, long remainingHp, DiamondSplitResult split, String reason) {
    public boolean ok() {
      return resultCode == RESULT_OK;
    }
  }

  private record GuildRankRow(
      long rankNumber, long oidGuild, String guildId, long guildLevel,
      long masterOid, String masterPlayerId, long joinMemberCount,
      long clearPoint, long clearTimeSec, long updatedAtMs) {}

  public static boolean supports(int opcode) {
    return SUPPORTED_OPCODES.contains(opcode) || ADVANCED_GUILD_OPCODES.contains(opcode);
  }

  public static void ensureSchema(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      for (String ddl : SCHEMA_DDL) {
        stmt.execute(ddl);
      }
    }
  }

  public static long startExpedition(
      P12WaveStateDao dao, int guildId, String guildName, int stageHash, long bossMaxHp) {
    if (dao == null || guildId <= 0 || bossMaxHp <= 0L) {
      return 0L;
    }
    String safeName = guildName == null ? "" : guildName;
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      validateGuildEligibilityIfPresent(conn, guildId);
      if (hasActiveExpedition(conn, guildId, stageHash)) {
        return 0L;
      }
      String sql = "INSERT INTO guild_expedition_run(guild_id,guild_name,stage_hash,boss_max_hp,"
          + "boss_remaining_hp,state,started_at) VALUES(?,?,?,?,?,'ACTIVE',?)";
      try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
        ps.setInt(1, guildId);
        ps.setString(2, safeName);
        ps.setInt(3, stageHash);
        ps.setLong(4, bossMaxHp);
        ps.setLong(5, bossMaxHp);
        ps.setLong(6, System.currentTimeMillis());
        ps.executeUpdate();
        try (ResultSet keys = ps.getGeneratedKeys()) {
          return keys.next() ? keys.getLong(1) : 0L;
        }
      }
    });
  }

  private static boolean hasActiveExpedition(Connection conn, int guildId, int stageHash)
      throws SQLException {
    String sql = "SELECT 1 FROM guild_expedition_run WHERE guild_id=? AND stage_hash=? AND settled=0 LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, stageHash);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  public static long recordBossDamage(
      P12WaveStateDao dao, long runId, int characterId, String playerName, long damage) {
    if (dao == null || runId <= 0L || characterId <= 0 || damage <= 0L) {
      throw new BusinessRejectionException("Invalid expedition damage report");
    }
    return dao.runAtomic(true, conn -> recordDamageAtomic(conn, runId, characterId, playerName, damage));
  }

  private static void validateGuildEligibilityIfPresent(Connection conn, int guildId)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "game_guild")
        || !hasColumn(conn, "game_guild", "level")
        || !hasColumn(conn, "game_guild", "novice")) {
      return;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT level, novice FROM game_guild WHERE id=?")) {
      ps.setInt(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return;
        }
        int level = rs.getInt(1);
        boolean novice = rs.getInt(2) != 0;
        if (novice) {
          throw new BusinessRejectionException("Novice guild cannot start expedition: " + guildId);
        }
        if (level < MIN_EXPEDITION_GUILD_LEVEL) {
          throw new BusinessRejectionException(
              "Guild level " + level + " below expedition unlock level " + MIN_EXPEDITION_GUILD_LEVEL);
        }
      }
    }
  }

  public static ExpeditionActionResult enterExpeditionStage(
      P12WaveStateDao dao, int characterId, int stageHash, long bossMaxHp) {
    if (dao == null || characterId <= 0 || stageHash == 0 || bossMaxHp <= 0L) {
      return new ExpeditionActionResult(
          RESULT_INVALID_STATE, 0L, 0L, null, "Invalid expedition start parameters");
    }
    int guildId;
    String guildName;
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "guild_member")
          || !PvpMatchService.hasTable(conn, "game_guild")) {
        return new ExpeditionActionResult(
            RESULT_NO_GUILD, 0L, 0L, null, "Guild tables unavailable");
      }
      String sql = "SELECT g.id, g.guild_id, g.level, g.novice "
          + "FROM guild_member m INNER JOIN game_guild g ON g.id = m.guild_id "
          + "WHERE m.character_id = ? LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          if (!rs.next()) {
            return new ExpeditionActionResult(
                RESULT_NO_GUILD, 0L, 0L, null, "Character is not in a guild");
          }
          guildId = rs.getInt(1);
          guildName = rs.getString(2);
          int level = rs.getInt(3);
          if (rs.getInt(4) != 0) {
            return new ExpeditionActionResult(
                RESULT_NOVICE_GUILD_FORBIDDEN, 0L, 0L, null, "Novice guild forbidden");
          }
          if (level < MIN_EXPEDITION_GUILD_LEVEL) {
            return new ExpeditionActionResult(
                RESULT_GUILD_LEVEL_TOO_LOW, 0L, 0L, null, "Guild level below unlock threshold");
          }
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to verify guild expedition eligibility", failure);
    }
    long runId = startExpedition(dao, guildId, guildName, stageHash, bossMaxHp);
    if (runId <= 0L) {
      return new ExpeditionActionResult(
          RESULT_ALREADY_ACTIVE, 0L, 0L, null, "Active expedition already exists for stage");
    }
    return new ExpeditionActionResult(RESULT_OK, runId, bossMaxHp, null, "STARTED");
  }

  public static ExpeditionActionResult reportExpeditionDamage(
      P12WaveStateDao dao, long runId, int characterId, String playerName, long damage) {
    try {
      long remaining = recordBossDamage(dao, runId, characterId, playerName, damage);
      return new ExpeditionActionResult(
          RESULT_OK, runId, remaining, null, remaining == 0L ? "BOSS_DEFEATED" : "ACTIVE");
    } catch (BusinessRejectionException rejection) {
      String msg = rejection.getMessage() == null ? "Rejected" : rejection.getMessage();
      int code = msg.contains("not a member") ? RESULT_PERMISSION_DENIED : RESULT_INVALID_STATE;
      return new ExpeditionActionResult(code, runId, -1L, null, msg);
    }
  }

  public static ExpeditionActionResult settleExpeditionByOfficer(
      P12WaveStateDao dao, long runId, long diamondPool, int actorCharacterId) {
    try {
      DiamondSplitResult split =
          settleAndDistributeDiamonds(dao, runId, diamondPool, actorCharacterId);
      return new ExpeditionActionResult(RESULT_OK, runId, 0L, split, "CLEARED");
    } catch (BusinessRejectionException rejection) {
      String msg = rejection.getMessage() == null ? "Rejected" : rejection.getMessage();
      int code = msg.contains("officer authority") ? RESULT_PERMISSION_DENIED : RESULT_INVALID_STATE;
      return new ExpeditionActionResult(code, runId, -1L, null, msg);
    }
  }

  private static long recordDamageAtomic(
      Connection conn, long runId, int characterId, String playerName, long damage)
      throws SQLException {
    ensureSchema(conn);
    int guildId = 0;
    long remaining = 0L;
    String state = "";
    int settled = 1;
    long startedAt = 0L;
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT guild_id, boss_remaining_hp, state, settled, started_at "
            + "FROM guild_expedition_run WHERE run_id=?")) {
      ps.setLong(1, runId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("Expedition not found: " + runId);
        }
        guildId = rs.getInt(1);
        remaining = rs.getLong(2);
        state = rs.getString(3);
        settled = rs.getInt(4);
        startedAt = rs.getLong(5);
      }
    }
    if (settled != 0 || !"ACTIVE".equals(state) || remaining <= 0L) {
      throw new BusinessRejectionException("Expedition not active for damage: " + runId);
    }
    requireGuildMember(conn, guildId, characterId);
    long effective = Math.min(damage, remaining);
    long nextHp = remaining - effective;
    long now = System.currentTimeMillis();
    upsertContribution(conn, runId, characterId, playerName, effective, now);
    updateRunAfterDamage(conn, runId, nextHp, startedAt, now);
    return nextHp;
  }

  private static void upsertContribution(
      Connection conn, long runId, int characterId, String playerName, long effective, long now)
      throws SQLException {
    String upsert = "INSERT INTO guild_expedition_contrib(run_id,character_id,player_name,"
        + "damage_dealt,clear_points,diamonds_awarded,updated_at) VALUES(?,?,?,?,?,0,?) "
        + "ON CONFLICT(run_id,character_id) DO UPDATE SET "
        + "damage_dealt=damage_dealt+excluded.damage_dealt, "
        + "clear_points=clear_points+excluded.clear_points, updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(upsert)) {
      ps.setLong(1, runId);
      ps.setInt(2, characterId);
      ps.setString(3, playerName == null ? "" : playerName);
      ps.setLong(4, effective);
      ps.setLong(5, Math.max(1L, effective / 100L));
      ps.setLong(6, now);
      ps.executeUpdate();
    }
  }

  private static void updateRunAfterDamage(
      Connection conn, long runId, long nextHp, long startedAt, long now) throws SQLException {
    if (nextHp == 0L) {
      long elapsedSec = startedAt > 0L ? (now - startedAt) / 1000L : 1L;
      long clearTimeSec = Math.max(1L, elapsedSec);
      try (PreparedStatement up = conn.prepareStatement(
          "UPDATE guild_expedition_run SET boss_remaining_hp=0, state='BOSS_DEFEATED', "
              + "clear_time_sec=? WHERE run_id=?")) {
        up.setLong(1, clearTimeSec);
        up.setLong(2, runId);
        up.executeUpdate();
      }
      return;
    }
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE guild_expedition_run SET boss_remaining_hp=?, state='ACTIVE' WHERE run_id=?")) {
      up.setLong(1, nextHp);
      up.setLong(2, runId);
      up.executeUpdate();
    }
  }

  private static void requireGuildMember(Connection conn, int guildId, int characterId)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_member")) {
      throw new BusinessRejectionException("Guild membership table unavailable");
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT 1 FROM guild_member WHERE character_id=? AND guild_id=?")) {
      ps.setInt(1, characterId);
      ps.setInt(2, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException(
              "Character " + characterId + " is not a member of guild " + guildId);
        }
      }
    }
  }

  // 仅供受信任服务端内部定时结算与既有回归夹具调用；协议入口必须调用带 actorCharacterId 的 4 参数重载。
  public static DiamondSplitResult settleAndDistributeDiamonds(
      P12WaveStateDao dao, long runId, long diamondPool) {
    if (dao == null || runId <= 0L || diamondPool < 0L) {
      throw new BusinessRejectionException("Invalid diamond split request");
    }
    return dao.runAtomic(true, conn -> settleAtomic(conn, runId, diamondPool, null));
  }

  public static DiamondSplitResult settleAndDistributeDiamonds(
      P12WaveStateDao dao, long runId, long diamondPool, int actorCharacterId) {
    if (dao == null || runId <= 0L || diamondPool < 0L || actorCharacterId <= 0) {
      throw new BusinessRejectionException("Invalid diamond split request");
    }
    return dao.runAtomic(true, conn -> settleAtomic(conn, runId, diamondPool, actorCharacterId));
  }

  private static DiamondSplitResult settleAtomic(
      Connection conn, long runId, long diamondPool, Integer actorCharacterId) throws SQLException {
    ensureSchema(conn);
    int guildId;
    int stageHash;
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT guild_id, stage_hash, state, boss_remaining_hp, settled "
            + "FROM guild_expedition_run WHERE run_id=?")) {
      ps.setLong(1, runId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("Expedition not found: " + runId);
        }
        guildId = rs.getInt(1);
        stageHash = rs.getInt(2);
        String state = rs.getString(3);
        long bossRemainingHp = rs.getLong(4);
        int settled = rs.getInt(5);
        if (settled != 0 || !"BOSS_DEFEATED".equals(state) || bossRemainingHp != 0L) {
          throw new BusinessRejectionException(
              "Expedition not eligible for settlement: " + runId);
        }
      }
    }
    if (actorCharacterId != null) {
      requireGuildOfficer(conn, guildId, actorCharacterId);
    }
    long now = System.currentTimeMillis();
    String weekKey = RaidInstanceService.weekKey(Instant.ofEpochMilli(now));
    List<MemberShare> raw = loadRawContributions(conn, runId, guildId, stageHash, weekKey);
    long totalDamage = raw.stream().mapToLong(MemberShare::damageDealt).sum();
    if (raw.isEmpty() || totalDamage <= 0L) {
      throw new BusinessRejectionException("No damage contributors to split diamonds");
    }
    List<MemberShare> shares = computeHamiltonSplit(raw, totalDamage, diamondPool);
    for (MemberShare share : shares) {
      awardMemberShare(conn, runId, guildId, stageHash, weekKey, share, now);
    }
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE guild_expedition_run SET state='CLEARED', diamond_pool=?, settled=1, completed_at=? WHERE run_id=?")) {
      up.setLong(1, diamondPool);
      up.setLong(2, now);
      up.setLong(3, runId);
      up.executeUpdate();
    }
    return new DiamondSplitResult(runId, diamondPool, totalDamage, shares);
  }

  private static void requireGuildOfficer(Connection conn, int guildId, int actorCharacterId)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_member") || !hasGuildMemberGradeColumn(conn)) {
      throw new BusinessRejectionException("Guild officer authority metadata unavailable");
    }
    String sql = "SELECT 1 FROM guild_member "
        + "WHERE character_id=? AND guild_id=? AND grade IN ('MASTER', 'MANAGER')";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, actorCharacterId);
      ps.setInt(2, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException(
              "Character " + actorCharacterId + " lacks officer authority for guild " + guildId);
        }
      }
    }
  }

  private static boolean hasGuildMemberGradeColumn(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(guild_member)")) {
      while (rs.next()) {
        if ("grade".equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }

  private static void awardMemberShare(
      Connection conn, long runId, int guildId, int stageHash, String weekKey,
      MemberShare share, long now) throws SQLException {
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE guild_expedition_contrib SET diamonds_awarded=?, updated_at=? WHERE run_id=? AND character_id=?")) {
      up.setLong(1, share.diamonds());
      up.setLong(2, now);
      up.setLong(3, runId);
      up.setInt(4, share.characterId());
      up.executeUpdate();
    }
    if (share.diamonds() > 0L) {
      String lockSql = "INSERT INTO guild_expedition_claim_lock("
          + "character_id,stage_hash,week_key,run_id,guild_id,claimed_at) VALUES(?,?,?,?,?,?)";
      try (PreparedStatement lock = conn.prepareStatement(lockSql)) {
        lock.setInt(1, share.characterId());
        lock.setInt(2, stageHash);
        lock.setString(3, weekKey);
        lock.setLong(4, runId);
        lock.setInt(5, guildId);
        lock.setLong(6, now);
        lock.executeUpdate();
      }
      creditExpeditionWallet(conn, share.characterId(), share.diamonds(), now);
    }
  }

  private static List<MemberShare> computeHamiltonSplit(
      List<MemberShare> raw, long totalDamage, long diamondPool) {
    record Remainder(int index, long rem, long dmg, int charId) {}
    long[] floors = new long[raw.size()];
    long allocated = 0L;
    List<Remainder> rems = new ArrayList<>(raw.size());
    for (int i = 0; i < raw.size(); i++) {
      MemberShare m = raw.get(i);
      BigInteger prod = BigInteger.valueOf(diamondPool).multiply(BigInteger.valueOf(m.damageDealt()));
      BigInteger[] qr = prod.divideAndRemainder(BigInteger.valueOf(totalDamage));
      floors[i] = qr[0].longValueExact();
      allocated += floors[i];
      rems.add(new Remainder(i, qr[1].longValueExact(), m.damageDealt(), m.characterId()));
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

  public static long walletDiamonds(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return 0L;
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "guild_expedition_wallet")) {
        return 0L;
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "SELECT diamonds FROM guild_expedition_wallet WHERE character_id=?")) {
        ps.setInt(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getLong(1) : 0L;
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read expedition diamonds", failure);
    }
  }

  public static void handlePacket(
      P12WaveStateDao dao, int characterId, Session session, Packet packet,
      Map<String, Object> overrides) {
    if (dao == null || packet == null || overrides == null) {
      return;
    }
    int op = packet.opcode();
    String account = session != null && session.account() != null ? session.account() : "";
    overrides.put("Result", 0);
    overrides.put("PlayerId", account);
    if (op == OP_MY_STAGE_RECORDS) {
      fillMyStageRecordList(dao, characterId, overrides);
      return;
    }
    if (op == OP_MY_RANK_LIST) {
      fillMyRankList(dao, characterId, overrides);
      return;
    }
    if (op == OP_MY_RANK_INFO) {
      fillMyRankInfo(dao, characterId, overrides);
      return;
    }
    if (op == OP_STAGE_TOP_RECORDS) {
      fillStageTopRecordList(dao, packet, overrides);
      return;
    }
    if (op == OP_CLEAR_INFO || op == OP_TOP_RANK_LIST) {
      fillReadOnlyExpedition(dao, characterId, overrides);
      return;
    }
    if (op == OP_GUILD_STAGE_CLEAR_RANK) {
      overrides.put("Result", "SUCCESS");
      return;
    }
    if (op == OP_GUILD_WITHDRAW_SIEGE || op == OP_GUILD_DISTRIBUTE_DIA) {
      overrides.put("Result", "UNSUPPORTED");
      return;
    }
    if (op == OP_GUILD_UPDATE_AUTH) {
      overrides.put("Result", 1);
      overrides.put("zenith.suppressUnresolvedReply", true);
    }
  }

  private static void fillMyStageRecordList(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    fillReadOnlyExpedition(dao, characterId, overrides);
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "guild_expedition_run")
          || !PvpMatchService.hasTable(conn, "guild_expedition_contrib")) {
        overrides.put("StageRecordList", ContainerPayload.mapOf(List.of(), 0, STAGE_RECORD_TYPE16));
        return;
      }
      int guildId = resolveCharacterGuildId(conn, characterId);
      if (guildId <= 0) {
        overrides.put("StageRecordList", ContainerPayload.mapOf(List.of(), 0, STAGE_RECORD_TYPE16));
        return;
      }
      List<Map.Entry<byte[], byte[]>> entries = loadGuildStageRecordEntries(conn, guildId);
      overrides.put("StageRecordList", ContainerPayload.mapOf(entries, 0, STAGE_RECORD_TYPE16));
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read guild stage records", failure);
    }
  }

  private static List<Map.Entry<byte[], byte[]>> loadGuildStageRecordEntries(
      Connection conn, int guildId) throws SQLException {
    String sql = "SELECT r.stage_hash, "
        + "COALESCE(SUM(c.run_points), 0) AS pts, "
        + "COALESCE(SUM(r.clear_time_sec), 0) AS clear_sec, "
        + "(SELECT COUNT(DISTINCT c2.character_id) FROM guild_expedition_run r2 "
        + "  JOIN guild_expedition_contrib c2 ON c2.run_id = r2.run_id "
        + "  WHERE r2.guild_id = r.guild_id AND r2.stage_hash = r.stage_hash) AS members, "
        + "MAX(CASE WHEN r.completed_at > 0 THEN r.completed_at ELSE r.started_at END) AS ts "
        + "FROM guild_expedition_run r "
        + "LEFT JOIN (SELECT run_id, COALESCE(SUM(clear_points), 0) AS run_points "
        + "  FROM guild_expedition_contrib GROUP BY run_id) c ON c.run_id = r.run_id "
        + "WHERE r.guild_id = ? GROUP BY r.stage_hash ORDER BY r.stage_hash ASC";
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          int stageHash = rs.getInt(1);
          byte[] keyBytes = new PacketWriter().u32(stageHash).toByteArray();
          byte[] valBytes = new PacketWriter()
              .u32(stageHash)
              .u32(rs.getLong(2))
              .u32(rs.getLong(3))
              .u32(rs.getLong(4))
              .u64(toAppleMicros(rs.getLong(5)))
              .toByteArray();
          entries.add(Map.entry(keyBytes, valBytes));
        }
      }
    }
    return entries;
  }

  private static void fillMyRankList(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    putZeroRankListOverrides(overrides);
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "guild_expedition_run")
          || !PvpMatchService.hasTable(conn, "guild_expedition_contrib")) {
        return;
      }
      int myGuildId = resolveCharacterGuildId(conn, characterId);
      if (myGuildId <= 0) {
        return;
      }
      List<GuildRankRow> allRanks = loadGuildRankBoard(conn);
      GuildRankRow mine = null;
      for (GuildRankRow row : allRanks) {
        if (row.oidGuild() == myGuildId) {
          mine = row;
          break;
        }
      }
      if (mine == null) {
        return;
      }
      putRankScalars(overrides, mine);
      List<byte[]> items = new ArrayList<>(Math.min(allRanks.size(), MAX_RANK_LIST_ROWS));
      for (int i = 0; i < allRanks.size() && i < MAX_RANK_LIST_ROWS; i++) {
        items.add(encodeRankInfo(allRanks.get(i)));
      }
      overrides.put("MyRankList", ContainerPayload.arrayOf(items, RANK_INFO_TYPE16));
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read guild expedition rank list", failure);
    }
  }

  private static void fillMyRankInfo(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    overrides.put("OidGuild", 0L);
    overrides.put("RankNumber", 0L);
    overrides.put("JoinMemberCount", 0L);
    overrides.put("TotalPoint", 0L);
    overrides.put("TotalClearSecond", 0L);
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "guild_expedition_run")
          || !PvpMatchService.hasTable(conn, "guild_expedition_contrib")) {
        return;
      }
      int myGuildId = resolveCharacterGuildId(conn, characterId);
      if (myGuildId <= 0) {
        return;
      }
      for (GuildRankRow row : loadGuildRankBoard(conn)) {
        if (row.oidGuild() == myGuildId) {
          overrides.put("OidGuild", row.oidGuild());
          overrides.put("RankNumber", row.rankNumber());
          overrides.put("JoinMemberCount", row.joinMemberCount());
          overrides.put("TotalPoint", row.clearPoint());
          overrides.put("TotalClearSecond", row.clearTimeSec());
          return;
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read guild expedition rank info", failure);
    }
  }

  private static void fillStageTopRecordList(
      P12WaveStateDao dao, Packet packet, Map<String, Object> overrides) {
    int stageHash = readStageHash(packet);
    overrides.put("StageHash", stageHash);
    overrides.put("TopRecordList", ContainerPayload.arrayOf(List.of(), RANK_INFO_TYPE16));
    overrides.put("UpdatedTime", 0L);
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "guild_expedition_run")
          || !PvpMatchService.hasTable(conn, "guild_expedition_contrib")) {
        return;
      }
      List<GuildRankRow> topRows = loadStageTopBoard(conn, stageHash);
      if (topRows.isEmpty()) {
        return;
      }
      List<byte[]> items = new ArrayList<>(topRows.size());
      long latestMs = 0L;
      for (GuildRankRow row : topRows) {
        items.add(encodeRankInfo(row));
        if (row.updatedAtMs() > latestMs) {
          latestMs = row.updatedAtMs();
        }
      }
      overrides.put("TopRecordList", ContainerPayload.arrayOf(items, RANK_INFO_TYPE16));
      overrides.put("UpdatedTime", toAppleMicros(latestMs));
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read stage top expedition records", failure);
    }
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

  private static List<GuildRankRow> loadGuildRankBoard(Connection conn) throws SQLException {
    boolean hasGuild = PvpMatchService.hasTable(conn, "game_guild")
        && hasColumn(conn, "game_guild", "master_character_id");
    boolean hasCharName = PvpMatchService.hasTable(conn, "game_character")
        && hasColumn(conn, "game_character", "name");
    String sql = buildRankBoardSql(hasGuild, hasCharName, false);
    return executeRankQuery(conn, sql, null);
  }

  private static List<GuildRankRow> loadStageTopBoard(Connection conn, int stageHash)
      throws SQLException {
    boolean hasGuild = PvpMatchService.hasTable(conn, "game_guild")
        && hasColumn(conn, "game_guild", "master_character_id");
    boolean hasCharName = PvpMatchService.hasTable(conn, "game_character")
        && hasColumn(conn, "game_character", "name");
    String sql = buildRankBoardSql(hasGuild, hasCharName, true);
    return executeRankQuery(conn, sql, stageHash);
  }

  private static String buildRankBoardSql(
      boolean hasGuild, boolean hasCharName, boolean filterStage) {
    String guildNameExpr = hasGuild ? "COALESCE(g.guild_id, agg.guild_name)" : "agg.guild_name";
    String guildLevelExpr = hasGuild ? "COALESCE(g.level, 0)" : "0";
    String masterOidExpr = hasGuild ? "COALESCE(g.master_character_id, 0)" : "0";
    String masterNameExpr = (hasGuild && hasCharName) ? "COALESCE(ch.name, '')" : "''";
    String andStage2 = filterStage ? " AND r2.stage_hash = ? " : "";
    String whereStage = filterStage ? "WHERE r.stage_hash = ? " : "";
    String joinGuild = hasGuild ? "LEFT JOIN game_guild g ON g.id = agg.guild_id " : "";
    String joinChar = (hasGuild && hasCharName)
        ? "LEFT JOIN game_character ch ON ch.id = g.master_character_id " : "";
    return "SELECT agg.guild_id, " + guildNameExpr + ", " + guildLevelExpr + ", "
        + masterOidExpr + ", " + masterNameExpr + ", "
        + "agg.join_members, agg.total_points, agg.total_clear_sec, agg.latest_ts "
        + "FROM ("
        + "  SELECT r.guild_id, MAX(r.guild_name) AS guild_name, "
        + "    (SELECT COUNT(DISTINCT c2.character_id) FROM guild_expedition_run r2 "
        + "      JOIN guild_expedition_contrib c2 ON c2.run_id = r2.run_id "
        + "      WHERE r2.guild_id = r.guild_id" + andStage2 + ") AS join_members, "
        + "    COALESCE(SUM(c.run_points), 0) AS total_points, "
        + "    COALESCE(SUM(r.clear_time_sec), 0) AS total_clear_sec, "
        + "    MAX(CASE WHEN r.completed_at > 0 THEN r.completed_at ELSE r.started_at END) AS latest_ts "
        + "  FROM guild_expedition_run r "
        + "  LEFT JOIN (SELECT run_id, COALESCE(SUM(clear_points), 0) AS run_points "
        + "    FROM guild_expedition_contrib GROUP BY run_id) c ON c.run_id = r.run_id "
        + "  " + whereStage
        + "  GROUP BY r.guild_id"
        + ") agg "
        + joinGuild + joinChar
        + "ORDER BY agg.total_points DESC, "
        + "CASE WHEN agg.total_clear_sec > 0 THEN agg.total_clear_sec ELSE 2147483647 END ASC, "
        + "agg.guild_id ASC";
  }

  private static List<GuildRankRow> executeRankQuery(
      Connection conn, String sql, Integer stageHash) throws SQLException {
    List<GuildRankRow> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      if (stageHash != null) {
        ps.setInt(1, stageHash);
        ps.setInt(2, stageHash);
      }
      try (ResultSet rs = ps.executeQuery()) {
        long rank = 1L;
        while (rs.next()) {
          rows.add(new GuildRankRow(
              rank++,
              rs.getLong(1),
              rs.getString(2) == null ? "" : rs.getString(2),
              rs.getLong(3),
              rs.getLong(4),
              rs.getString(5) == null ? "" : rs.getString(5),
              rs.getLong(6),
              rs.getLong(7),
              rs.getLong(8),
              rs.getLong(9)));
          if (stageHash != null && rows.size() >= MAX_RANK_LIST_ROWS) {
            break;
          }
        }
      }
    }
    return rows;
  }

  private static int resolveCharacterGuildId(Connection conn, int characterId) throws SQLException {
    if (characterId <= 0) {
      return 0;
    }
    if (PvpMatchService.hasTable(conn, "guild_member")) {
      try (PreparedStatement ps = conn.prepareStatement(
          "SELECT guild_id FROM guild_member WHERE character_id=? LIMIT 1")) {
        ps.setInt(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            return rs.getInt(1);
          }
        }
      }
    }
    String fallback = "SELECT r.guild_id FROM guild_expedition_run r "
        + "INNER JOIN guild_expedition_contrib c ON c.run_id = r.run_id "
        + "WHERE c.character_id = ? ORDER BY r.run_id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(fallback)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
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

  private static long toAppleMicros(long epochMillis) {
    if (epochMillis <= 0L) {
      return 0L;
    }
    return LoginProtocolCodec.appleMicroseconds(
        LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), ZoneOffset.UTC));
  }

  private static boolean hasColumn(Connection conn, String table, String column)
      throws SQLException {
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rs.next()) {
        if (column.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }

  private static void fillReadOnlyExpedition(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "guild_expedition_run")) {
        overrides.put("GuildName", "");
        overrides.put("GuildId", "");
        overrides.put("OidGuild", 0L);
        overrides.put("GuildLevel", 0L);
        overrides.put("RankNumber", 0L);
        overrides.put("JoinMemberCount", 0L);
        overrides.put("TotalPoint", 0L);
        overrides.put("RatingPoint", 0);
        return;
      }
      String sql = "SELECT r.guild_id, r.guild_name, COUNT(c.character_id), COALESCE(SUM(c.clear_points),0) "
          + "FROM guild_expedition_run r LEFT JOIN guild_expedition_contrib c ON c.run_id=r.run_id "
          + "WHERE EXISTS (SELECT 1 FROM guild_expedition_contrib me WHERE me.run_id=r.run_id AND me.character_id=?) "
          + "GROUP BY r.run_id ORDER BY r.run_id DESC LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            long pts = rs.getLong(4);
            overrides.put("OidGuild", rs.getLong(1));
            overrides.put("GuildId", rs.getString(2));
            overrides.put("GuildName", rs.getString(2));
            overrides.put("JoinMemberCount", rs.getLong(3));
            overrides.put("TotalPoint", pts);
            overrides.put("RatingPoint", (int) pts);
            overrides.put("RankNumber", computeGuildExpeditionRank(conn, pts));
            return;
          }
        }
      }
      overrides.put("GuildName", "");
      overrides.put("GuildId", "");
      overrides.put("OidGuild", 0L);
      overrides.put("JoinMemberCount", 0L);
      overrides.put("TotalPoint", 0L);
      overrides.put("RatingPoint", 0);
      overrides.put("RankNumber", 0L);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read expedition stats", failure);
    }
  }

  private static List<MemberShare> loadRawContributions(
      Connection conn, long runId, int guildId, int stageHash, String weekKey)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_member")) {
      throw new BusinessRejectionException("Guild membership table unavailable");
    }
    List<MemberShare> list = new ArrayList<>();
    String sql = "SELECT c.character_id, c.player_name, c.damage_dealt "
        + "FROM guild_expedition_contrib c "
        + "INNER JOIN guild_member gm ON gm.character_id = c.character_id AND gm.guild_id = ? "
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

  private static void creditExpeditionWallet(
      Connection conn, int characterId, long diamonds, long now) throws SQLException {
    if (diamonds <= 0L) {
      return;
    }
    String sql = "INSERT INTO guild_expedition_wallet(character_id,diamonds,updated_at) "
        + "VALUES(?,?,?) ON CONFLICT(character_id) DO UPDATE SET "
        + "diamonds=diamonds+excluded.diamonds, updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setLong(2, diamonds);
      ps.setLong(3, now);
      ps.executeUpdate();
    }
    PvpMatchStore.creditWalletIfPresent(conn, characterId, 0L, diamonds);
  }

  private static long computeGuildExpeditionRank(Connection conn, long myPoints)
      throws SQLException {
    String sql = "SELECT COUNT(*) + 1 FROM ("
        + "SELECT r.run_id, COALESCE(SUM(c.clear_points),0) AS pts "
        + "FROM guild_expedition_run r LEFT JOIN guild_expedition_contrib c ON c.run_id=r.run_id "
        + "GROUP BY r.run_id HAVING pts > ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, myPoints);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 1L;
      }
    }
  }
}