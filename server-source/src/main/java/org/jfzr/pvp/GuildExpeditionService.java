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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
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

  public static final int OP_SUMMON_GUILD_BOSS = 0x12CB;
  public static final int OP_START_BOSS_STAGE = 0x1F32;
  public static final int OP_REWARD_GUILD_BOSS = 0x8C54;
  public static final int OP_GET_GUILD_BOSS_INFOS = 0x9186;
  public static final int OP_IS_BOSS_STAGE_STARTABLE = 0x99F7;
  public static final int OP_GET_GUILD_BOSS_REWARD_INFO = 0xF67E;

  public static final Set<Integer> SUPPORTED_OPCODES = Set.of(
      OP_MY_STAGE_RECORDS, OP_MY_RANK_LIST, OP_MY_RANK_INFO,
      OP_CLEAR_INFO, OP_STAGE_TOP_RECORDS, OP_TOP_RANK_LIST);

  public static final Set<Integer> ADVANCED_GUILD_OPCODES = Set.of(
      OP_SUMMON_GUILD_BOSS, OP_START_BOSS_STAGE, OP_REWARD_GUILD_BOSS,
      OP_GET_GUILD_BOSS_INFOS, OP_IS_BOSS_STAGE_STARTABLE, OP_GET_GUILD_BOSS_REWARD_INFO);

  public static final int SPAWN_INFO_TYPE16 = OpcodeHash.hash16("Apple::Guild::BossSpawnInfo");
  public static final long DEFAULT_BOSS_LOCK_LEASE_MS = 10L * 60L * 1000L;

  public record BossStageSpec(
      int stageLevel, int minGuildLevel, long summonGoldCost,
      String bossId, long maxHp, long clearBossPoint, long rewardGold) {}

  private static final List<BossStageSpec> BOSS_STAGES = List.of(
      new BossStageSpec(1, 2, 100_000L, "GuildBoss_Stage01", 1_000_000L, 100L, 20_000L),
      new BossStageSpec(2, 4, 200_000L, "GuildBoss_Stage02", 2_500_000L, 200L, 40_000L),
      new BossStageSpec(3, 6, 350_000L, "GuildBoss_Stage03", 5_000_000L, 350L, 70_000L),
      new BossStageSpec(4, 8, 500_000L, "GuildBoss_Stage04", 8_000_000L, 500L, 100_000L),
      new BossStageSpec(5, 10, 800_000L, "GuildBoss_Stage05", 12_000_000L, 750L, 150_000L));

  private static final String[] GUILD_BOSS_SCHEMA_DDL = {
    "CREATE TABLE IF NOT EXISTS guild_boss_spawn ("
        + "guild_id INTEGER PRIMARY KEY, stage_level INTEGER NOT NULL DEFAULT 1, "
        + "boss_id TEXT NOT NULL DEFAULT '', boss_max_hp INTEGER NOT NULL DEFAULT 0, "
        + "boss_remaining_hp INTEGER NOT NULL DEFAULT 0, state TEXT NOT NULL DEFAULT 'IDLE', "
        + "playing_character_id INTEGER NOT NULL DEFAULT 0, "
        + "playing_player_id TEXT NOT NULL DEFAULT '', "
        + "lock_expires_at INTEGER NOT NULL DEFAULT 0, spawned_at INTEGER NOT NULL DEFAULT 0)",
    "CREATE TABLE IF NOT EXISTS guild_boss_member_progress ("
        + "guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
        + "boss_point INTEGER NOT NULL DEFAULT 0, rewarded_level INTEGER NOT NULL DEFAULT 0, "
        + "highest_cleared_stage_level INTEGER NOT NULL DEFAULT 0, "
        + "last_reward_reacquisitionable INTEGER NOT NULL DEFAULT 0, "
        + "updated_at INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (guild_id, character_id))"
  };

  private record GuildActor(
      int guildId, int guildLevel, boolean novice, String grade, String playerName) {}

  private record BossSpawnRow(
      int guildId, int stageLevel, String bossId, long maxHp, long remainingHp,
      String state, int playingCharacterId, String playingPlayerId,
      long lockExpiresAt, long spawnedAt) {}

  public record BossBattleOutcome(
      int guildId, int stageLevel, long remainingHp, boolean defeated, long bossPointDelta) {}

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

  public static boolean supports(int opcode) {
    return SUPPORTED_OPCODES.contains(opcode) || ADVANCED_GUILD_OPCODES.contains(opcode);
  }

  public static BossStageSpec bossStageSpec(int stageLevel) {
    if (stageLevel < 1 || stageLevel > BOSS_STAGES.size()) {
      return null;
    }
    return BOSS_STAGES.get(stageLevel - 1);
  }

  public static void ensureGuildBossSchema(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      for (String ddl : GUILD_BOSS_SCHEMA_DDL) {
        stmt.execute(ddl);
      }
    }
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

  private static long recordDamageAtomic(
      Connection conn, long runId, int characterId, String playerName, long damage)
      throws SQLException {
    ensureSchema(conn);
    int guildId = 0;
    long remaining = 0L;
    String state = "";
    int settled = 1;
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT guild_id, boss_remaining_hp, state, settled FROM guild_expedition_run WHERE run_id=?")) {
      ps.setLong(1, runId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("Expedition not found: " + runId);
        }
        guildId = rs.getInt(1);
        remaining = rs.getLong(2);
        state = rs.getString(3);
        settled = rs.getInt(4);
      }
    }
    if (settled != 0 || !"ACTIVE".equals(state) || remaining <= 0L) {
      throw new BusinessRejectionException("Expedition not active for damage: " + runId);
    }
    requireGuildMember(conn, guildId, characterId);
    long effective = Math.min(damage, remaining);
    long nextHp = remaining - effective;
    long now = System.currentTimeMillis();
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
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE guild_expedition_run SET boss_remaining_hp=?, state=? WHERE run_id=?")) {
      up.setLong(1, nextHp);
      up.setString(2, nextHp == 0L ? "BOSS_DEFEATED" : "ACTIVE");
      up.setLong(3, runId);
      up.executeUpdate();
    }
    return nextHp;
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
    if (op == OP_MY_STAGE_RECORDS || op == OP_MY_RANK_LIST || op == OP_MY_RANK_INFO
        || op == OP_CLEAR_INFO || op == OP_STAGE_TOP_RECORDS || op == OP_TOP_RANK_LIST) {
      fillReadOnlyExpedition(dao, characterId, overrides);
      return;
    }
    if (ADVANCED_GUILD_OPCODES.contains(op)) {
      handleGuildBossPacket(dao, characterId, session, packet, overrides);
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

  public static long bossPoint(P12WaveStateDao dao, long guildId, long characterId) {
    if (dao == null || guildId <= 0L || characterId <= 0L) {
      return 0L;
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "guild_boss_member_progress")) {
        return 0L;
      }
      String sql = "SELECT boss_point FROM guild_boss_member_progress WHERE guild_id=? AND character_id=?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, guildId);
        ps.setLong(2, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? Math.max(0L, rs.getLong(1)) : 0L;
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read guild boss point", failure);
    }
  }

  public static BossBattleOutcome recordGuildBossBattleResult(
      P12WaveStateDao dao, int guildId, int characterId, long damage, long nowMs) {
    if (dao == null || guildId <= 0 || characterId <= 0 || damage < 0L) {
      throw new BusinessRejectionException("Invalid guild boss battle result");
    }
    return dao.runAtomic(true, conn -> settleBossBattleAtomic(conn, guildId, characterId, damage, nowMs));
  }

  public static boolean releaseGuildBossLock(
      P12WaveStateDao dao, int guildId, int characterId, long nowMs) {
    if (dao == null || guildId <= 0) {
      return false;
    }
    return dao.runAtomic(true, conn -> {
      if (!PvpMatchService.hasTable(conn, "guild_boss_spawn")) {
        return false;
      }
      String sql = "UPDATE guild_boss_spawn SET playing_character_id=0, playing_player_id='', "
          + "lock_expires_at=0 WHERE guild_id=? AND playing_character_id>0 "
          + "AND (playing_character_id=? OR (lock_expires_at>0 AND lock_expires_at<=?))";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, guildId);
        ps.setInt(2, characterId);
        ps.setLong(3, nowMs);
        return ps.executeUpdate() > 0;
      }
    });
  }

  private static BossBattleOutcome settleBossBattleAtomic(
      Connection conn, int guildId, int characterId, long damage, long nowMs) throws SQLException {
    ensureGuildBossSchema(conn);
    requireGuildMember(conn, guildId, characterId);
    BossSpawnRow spawn = loadBossSpawn(conn, guildId);
    if (spawn == null || !"ACTIVE".equals(spawn.state()) || spawn.remainingHp() <= 0L) {
      throw new BusinessRejectionException("No active guild boss for guild " + guildId);
    }
    boolean heldByOther = spawn.playingCharacterId() > 0
        && spawn.playingCharacterId() != characterId
        && spawn.lockExpiresAt() > nowMs;
    if (heldByOther) {
      throw new BusinessRejectionException("Guild boss stage is locked by another member");
    }
    long effective = Math.min(damage, spawn.remainingHp());
    long nextHp = spawn.remainingHp() - effective;
    boolean defeated = nextHp == 0L;
    BossStageSpec spec = bossStageSpec(spawn.stageLevel());
    long damagePts = effective > 0L ? Math.max(1L, effective / 10_000L) : 0L;
    long clearPts = defeated && spec != null ? spec.clearBossPoint() : 0L;
    long deltaPts = damagePts + clearPts;
    updateBossAfterBattle(conn, guildId, nextHp, defeated);
    creditBossProgress(conn, guildId, characterId, deltaPts, defeated ? spawn.stageLevel() : 0, nowMs);
    if (defeated) {
      propagateGuildClearLevel(conn, guildId, spawn.stageLevel(), nowMs);
    }
    return new BossBattleOutcome(guildId, spawn.stageLevel(), nextHp, defeated, deltaPts);
  }

  private static void updateBossAfterBattle(
      Connection conn, int guildId, long nextHp, boolean defeated) throws SQLException {
    String sql = "UPDATE guild_boss_spawn SET boss_remaining_hp=?, state=?, "
        + "playing_character_id=0, playing_player_id='', lock_expires_at=0 WHERE guild_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, nextHp);
      ps.setString(2, defeated ? "CLEARED" : "ACTIVE");
      ps.setInt(3, guildId);
      ps.executeUpdate();
    }
  }

  private static void creditBossProgress(
      Connection conn, int guildId, int characterId, long deltaPts, int clearedStage, long nowMs)
      throws SQLException {
    String sql = "INSERT INTO guild_boss_member_progress("
        + "guild_id,character_id,boss_point,rewarded_level,highest_cleared_stage_level,"
        + "last_reward_reacquisitionable,updated_at) VALUES(?,?,?,0,?,0,?) "
        + "ON CONFLICT(guild_id,character_id) DO UPDATE SET "
        + "boss_point=boss_point+excluded.boss_point, "
        + "highest_cleared_stage_level=MAX(highest_cleared_stage_level,excluded.highest_cleared_stage_level), "
        + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, characterId);
      ps.setLong(3, deltaPts);
      ps.setInt(4, clearedStage);
      ps.setLong(5, nowMs);
      ps.executeUpdate();
    }
  }

  private static void propagateGuildClearLevel(
      Connection conn, int guildId, int clearedStage, long nowMs) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_member")) {
      return;
    }
    String sql = "INSERT INTO guild_boss_member_progress("
        + "guild_id,character_id,boss_point,rewarded_level,highest_cleared_stage_level,"
        + "last_reward_reacquisitionable,updated_at) "
        + "SELECT guild_id, character_id, 0, 0, ?, 0, ? FROM guild_member WHERE guild_id=? "
        + "ON CONFLICT(guild_id,character_id) DO UPDATE SET "
        + "highest_cleared_stage_level=MAX(highest_cleared_stage_level,excluded.highest_cleared_stage_level), "
        + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, clearedStage);
      ps.setLong(2, nowMs);
      ps.setInt(3, guildId);
      ps.executeUpdate();
    }
  }

  private static void handleGuildBossPacket(
      P12WaveStateDao dao, int characterId, Session session, Packet packet,
      Map<String, Object> overrides) {
    long nowMs = System.currentTimeMillis();
    switch (packet.opcode()) {
      case OP_SUMMON_GUILD_BOSS ->
          handleSummonGuildBoss(dao, characterId, packet.body(), nowMs, overrides);
      case OP_GET_GUILD_BOSS_INFOS ->
          handleGetGuildBossInfos(dao, characterId, nowMs, overrides);
      case OP_IS_BOSS_STAGE_STARTABLE ->
          handleIsBossStageStartable(dao, characterId, nowMs, overrides);
      case OP_START_BOSS_STAGE ->
          handleStartBossStage(dao, characterId, session, nowMs, DEFAULT_BOSS_LOCK_LEASE_MS, overrides);
      case OP_GET_GUILD_BOSS_REWARD_INFO ->
          handleGetGuildBossRewardInfo(dao, characterId, overrides);
      case OP_REWARD_GUILD_BOSS ->
          handleRewardGuildBoss(dao, characterId, packet.body(), nowMs, overrides);
      default -> overrides.put("Result", 1);
    }
  }

  private static void handleSummonGuildBoss(
      P12WaveStateDao dao, int characterId, byte[] body, long nowMs, Map<String, Object> overrides) {
    int requestedStage = readOptionalU32(body);
    int result = dao.runAtomic(true, conn -> {
      GuildActor actor = loadGuildActor(conn, characterId, "");
      overrides.put("OidGuild", actor == null ? 0L : (long) actor.guildId());
      if (actor == null) {
        return 1;
      }
      if (actor.novice()) {
        return 2;
      }
      if (!"MASTER".equals(actor.grade()) && !"MANAGER".equals(actor.grade())) {
        return 5;
      }
      ensureGuildBossSchema(conn);
      BossSpawnRow existing = loadBossSpawn(conn, actor.guildId());
      if (existing != null && "ACTIVE".equals(existing.state()) && existing.remainingHp() > 0L) {
        return 6;
      }
      int stageLevel = resolveSummonStage(requestedStage, existing, actor.guildLevel());
      BossStageSpec spec = bossStageSpec(stageLevel);
      if (spec == null) {
        return 1;
      }
      if (actor.guildLevel() < spec.minGuildLevel()) {
        return 3;
      }
      if (!debitCharacterGold(conn, characterId, spec.summonGoldCost())) {
        return 4;
      }
      upsertActiveBossSpawn(conn, actor.guildId(), spec, nowMs);
      return 0;
    });
    overrides.put("Result", result);
  }

  private static int resolveSummonStage(
      int requestedStage, BossSpawnRow existing, int guildLevel) {
    if (requestedStage > 0) {
      return requestedStage;
    }
    if (existing != null && "CLEARED".equals(existing.state())) {
      int next = existing.stageLevel() + 1;
      BossStageSpec nextSpec = bossStageSpec(next);
      if (nextSpec != null && guildLevel >= nextSpec.minGuildLevel()) {
        return next;
      }
    }
    return 1;
  }

  private static boolean debitCharacterGold(Connection conn, int characterId, long cost)
      throws SQLException {
    if (cost <= 0L) {
      return true;
    }
    if (!PvpMatchService.hasTable(conn, "game_character")) {
      return false;
    }
    String sql = "UPDATE game_character SET gold=gold-? WHERE id=? AND gold>=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, cost);
      ps.setInt(2, characterId);
      ps.setLong(3, cost);
      return ps.executeUpdate() == 1;
    }
  }

  private static void upsertActiveBossSpawn(
      Connection conn, int guildId, BossStageSpec spec, long nowMs) throws SQLException {
    String sql = "INSERT INTO guild_boss_spawn("
        + "guild_id,stage_level,boss_id,boss_max_hp,boss_remaining_hp,state,"
        + "playing_character_id,playing_player_id,lock_expires_at,spawned_at) "
        + "VALUES(?,?,?,?,?,'ACTIVE',0,'',0,?) "
        + "ON CONFLICT(guild_id) DO UPDATE SET "
        + "stage_level=excluded.stage_level, boss_id=excluded.boss_id, "
        + "boss_max_hp=excluded.boss_max_hp, boss_remaining_hp=excluded.boss_remaining_hp, "
        + "state='ACTIVE', playing_character_id=0, playing_player_id='', "
        + "lock_expires_at=0, spawned_at=excluded.spawned_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, spec.stageLevel());
      ps.setString(3, spec.bossId());
      ps.setLong(4, spec.maxHp());
      ps.setLong(5, spec.maxHp());
      ps.setLong(6, nowMs);
      ps.executeUpdate();
    }
  }

  private static void handleGetGuildBossInfos(
      P12WaveStateDao dao, int characterId, long nowMs, Map<String, Object> overrides) {
    GuildActor actor;
    BossSpawnRow spawn;
    try (Connection conn = dao.database().open()) {
      actor = loadGuildActor(conn, characterId, "");
      spawn = actor != null && !actor.novice() && PvpMatchService.hasTable(conn, "guild_boss_spawn")
          ? loadBossSpawn(conn, actor.guildId())
          : null;
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query guild boss info", failure);
    }
    overrides.put("OidGuild", actor == null ? 0L : (long) actor.guildId());
    overrides.put("Result", 0);
    if (spawn == null || !"ACTIVE".equals(spawn.state()) || spawn.remainingHp() <= 0L) {
      overrides.put("PlayingPlayerId", "");
      overrides.put("SpawnInfos", ContainerPayload.arrayOf(List.of(), SPAWN_INFO_TYPE16));
      return;
    }
    String playingId = spawn.playingPlayerId();
    if (spawn.playingCharacterId() > 0 && spawn.lockExpiresAt() > 0L && spawn.lockExpiresAt() <= nowMs) {
      releaseGuildBossLock(dao, actor.guildId(), 0, nowMs);
      playingId = "";
    }
    overrides.put("PlayingPlayerId", playingId);
    overrides.put("SpawnInfos", ContainerPayload.arrayOf(List.of(encodeSpawnInfo(spawn)), SPAWN_INFO_TYPE16));
  }

  private static byte[] encodeSpawnInfo(BossSpawnRow spawn) {
    PacketWriter writer = new PacketWriter();
    writer.u32(spawn.stageLevel());
    writer.bytes(RoleListBuilder.wstr(spawn.bossId()));
    writer.u64(spawn.maxHp());
    writer.u64(spawn.remainingHp());
    writer.u64(spawn.spawnedAt());
    return writer.toByteArray();
  }

  private static void handleIsBossStageStartable(
      P12WaveStateDao dao, int characterId, long nowMs, Map<String, Object> overrides) {
    try (Connection conn = dao.database().open()) {
      GuildActor actor = loadGuildActor(conn, characterId, "");
      overrides.put("OidGuild", actor == null ? 0L : (long) actor.guildId());
      if (actor == null || actor.novice() || !PvpMatchService.hasTable(conn, "guild_boss_spawn")) {
        overrides.put("Startable", false);
        return;
      }
      BossSpawnRow spawn = loadBossSpawn(conn, actor.guildId());
      boolean active = spawn != null && "ACTIVE".equals(spawn.state()) && spawn.remainingHp() > 0L;
      boolean unlocked = spawn != null && (spawn.playingCharacterId() == 0
          || spawn.playingCharacterId() == characterId
          || spawn.lockExpiresAt() <= nowMs);
      overrides.put("Startable", active && unlocked);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to check guild boss startable state", failure);
    }
  }

  public static boolean startBossStage(
      P12WaveStateDao dao, int characterId, String fallbackName, long nowMs, long leaseMs) {
    Map<String, Object> ignored = new java.util.LinkedHashMap<>();
    Session synthetic = new Session("boss-start-" + characterId, null, null);
    synthetic.account(fallbackName == null ? "" : fallbackName);
    handleStartBossStage(dao, characterId, synthetic, nowMs, leaseMs, ignored);
    return Integer.valueOf(0).equals(ignored.get("Result"));
  }

  private static void handleStartBossStage(
      P12WaveStateDao dao, int characterId, Session session, long nowMs, long leaseMs,
      Map<String, Object> overrides) {
    String fallbackName = session != null && session.account() != null ? session.account() : "";
    long safeLease = Math.max(1_000L, leaseMs);
    boolean acquired = dao.runAtomic(true, conn -> {
      GuildActor actor = loadGuildActor(conn, characterId, fallbackName);
      overrides.put("OidGuild", actor == null ? 0L : (long) actor.guildId());
      if (actor == null || actor.novice() || !PvpMatchService.hasTable(conn, "guild_boss_spawn")) {
        return false;
      }
      String sql = "UPDATE guild_boss_spawn "
          + "SET playing_character_id=?, playing_player_id=?, lock_expires_at=? "
          + "WHERE guild_id=? AND state='ACTIVE' AND boss_remaining_hp>0 "
          + "AND (playing_character_id=0 OR playing_character_id=? OR lock_expires_at<=?)";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        ps.setString(2, actor.playerName());
        ps.setLong(3, nowMs + safeLease);
        ps.setInt(4, actor.guildId());
        ps.setInt(5, characterId);
        ps.setLong(6, nowMs);
        if (ps.executeUpdate() == 1) {
          overrides.put("PlayingPlayerId", actor.playerName());
          return true;
        }
      }
      return false;
    });
    if (acquired) {
      overrides.put("Result", 0);
      return;
    }
    overrides.put("Result", 1);
    overrides.put("zenith.suppressUnresolvedReply", true);
  }

  private static void handleGetGuildBossRewardInfo(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    overrides.put("RewardedLevel", 0L);
    overrides.put("BossPoint", 0L);
    overrides.put("HighestClearedStageLevel", 0L);
    overrides.put("LastRewardReacquisitionable", false);
    try (Connection conn = dao.database().open()) {
      GuildActor actor = loadGuildActor(conn, characterId, "");
      overrides.put("OidGuild", actor == null ? 0L : (long) actor.guildId());
      if (actor == null || actor.novice()
          || !PvpMatchService.hasTable(conn, "guild_boss_member_progress")) {
        return;
      }
      String sql = "SELECT rewarded_level, boss_point, highest_cleared_stage_level, "
          + "last_reward_reacquisitionable FROM guild_boss_member_progress "
          + "WHERE guild_id=? AND character_id=?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, actor.guildId());
        ps.setInt(2, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            overrides.put("RewardedLevel", Math.max(0L, rs.getLong(1)));
            overrides.put("BossPoint", Math.max(0L, rs.getLong(2)));
            overrides.put("HighestClearedStageLevel", Math.max(0L, rs.getLong(3)));
            overrides.put("LastRewardReacquisitionable", rs.getInt(4) != 0);
          }
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read guild boss reward info", failure);
    }
  }

  private static void handleRewardGuildBoss(
      P12WaveStateDao dao, int characterId, byte[] body, long nowMs, Map<String, Object> overrides) {
    int requestedLevel = readOptionalU32(body);
    boolean claimed = dao.runAtomic(true, conn -> {
      GuildActor actor = loadGuildActor(conn, characterId, "");
      overrides.put("OidGuild", actor == null ? 0L : (long) actor.guildId());
      if (actor == null || actor.novice()) {
        return false;
      }
      ensureGuildBossSchema(conn);
      int[] progress = loadMemberRewardLevels(conn, actor.guildId(), characterId);
      int rewarded = progress[0];
      int highestCleared = progress[1];
      int nextLevel = rewarded + 1;
      if (requestedLevel > 0 && requestedLevel != nextLevel) {
        return false;
      }
      BossStageSpec spec = bossStageSpec(nextLevel);
      if (spec == null || nextLevel > highestCleared) {
        return false;
      }
      String sql = "UPDATE guild_boss_member_progress "
          + "SET rewarded_level=?, last_reward_reacquisitionable=0, updated_at=? "
          + "WHERE guild_id=? AND character_id=? AND rewarded_level=? "
          + "AND highest_cleared_stage_level>=?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, nextLevel);
        ps.setLong(2, nowMs);
        ps.setInt(3, actor.guildId());
        ps.setInt(4, characterId);
        ps.setInt(5, rewarded);
        ps.setInt(6, nextLevel);
        if (ps.executeUpdate() != 1) {
          return false;
        }
      }
      PvpMatchStore.creditWalletIfPresent(conn, characterId, spec.rewardGold(), 0L);
      overrides.put("RewardedLevel", (long) nextLevel);
      return true;
    });
    if (claimed) {
      overrides.put("Result", 0);
      return;
    }
    overrides.put("Result", 1);
    overrides.put("zenith.suppressUnresolvedReply", true);
  }

  private static int[] loadMemberRewardLevels(Connection conn, int guildId, int characterId)
      throws SQLException {
    String sql = "SELECT rewarded_level, highest_cleared_stage_level "
        + "FROM guild_boss_member_progress WHERE guild_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new int[] {rs.getInt(1), rs.getInt(2)} : new int[] {0, 0};
      }
    }
  }

  private static GuildActor loadGuildActor(Connection conn, int characterId, String fallbackName)
      throws SQLException {
    if (characterId <= 0 || !PvpMatchService.hasTable(conn, "guild_member")
        || !PvpMatchService.hasTable(conn, "game_guild")) {
      return null;
    }
    String sql = "SELECT g.id, g.level, g.novice, m.grade FROM guild_member m "
        + "JOIN game_guild g ON g.id = m.guild_id WHERE m.character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        String name = resolveCharacterName(conn, characterId, fallbackName);
        return new GuildActor(
            rs.getInt(1), rs.getInt(2), rs.getInt(3) != 0, rs.getString(4), name);
      }
    }
  }

  private static String resolveCharacterName(Connection conn, int characterId, String fallbackName)
      throws SQLException {
    if (PvpMatchService.hasTable(conn, "game_character") && hasColumn(conn, "game_character", "name")) {
      try (PreparedStatement ps = conn.prepareStatement("SELECT name FROM game_character WHERE id=?")) {
        ps.setInt(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next() && rs.getString(1) != null && !rs.getString(1).isBlank()) {
            return rs.getString(1);
          }
        }
      }
    }
    return fallbackName == null ? "" : fallbackName;
  }

  private static boolean hasColumn(Connection conn, String tableName, String columnName)
      throws SQLException {
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + tableName + ")")) {
      while (rs.next()) {
        if (columnName.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }

  private static BossSpawnRow loadBossSpawn(Connection conn, int guildId) throws SQLException {
    String sql = "SELECT guild_id, stage_level, boss_id, boss_max_hp, boss_remaining_hp, state, "
        + "playing_character_id, playing_player_id, lock_expires_at, spawned_at "
        + "FROM guild_boss_spawn WHERE guild_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new BossSpawnRow(
            rs.getInt(1), rs.getInt(2), rs.getString(3), rs.getLong(4), rs.getLong(5),
            rs.getString(6), rs.getInt(7), rs.getString(8), rs.getLong(9), rs.getLong(10));
      }
    }
  }

  private static int readOptionalU32(byte[] body) {
    if (body == null || body.length < 4) {
      return 0;
    }
    int raw = (body[0] & 0xFF)
        | ((body[1] & 0xFF) << 8)
        | ((body[2] & 0xFF) << 16)
        | ((body[3] & 0xFF) << 24);
    return Math.max(0, raw);
  }
}