// 【模块职责】管理公会远征进度、Boss 伤害贡献与参与成员钻石精确守恒分配。
// 【上游入口与下游输出】P12SocialService 按 6 个 GuildExpeditionSystem 及相关公会战 opcode 委派至此。
// 【线程模型与不变量】所有只读查询绝不写入或建表；分钻采用最大余数法保证总和严格守恒。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动分钻或结算规则后运行 PhaseEPvpRaidRegression。
package org.jfzr.pvp;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.SoloGuildProgress;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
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

  public static final int OP_LEARN_GUILD_SKILL = 0x3C2D;
  public static final int OP_EXTEND_GUILD_SKILL_EXPIRATION = 0x3D31;
  public static final int OP_EXPIRE_GUILD_SKILL = 0x5CBC;
  public static final int OP_RESET_GUILD_SKILL = 0x78E9;
  public static final int OP_CHANGE_GUILD_ID = 0xD288;

  public static final Set<Integer> SUPPORTED_OPCODES = Set.of(
      OP_MY_STAGE_RECORDS, OP_MY_RANK_LIST, OP_MY_RANK_INFO,
      OP_CLEAR_INFO, OP_STAGE_TOP_RECORDS, OP_TOP_RANK_LIST);

  public static final Set<Integer> ADVANCED_GUILD_OPCODES = Set.of(
      OP_LEARN_GUILD_SKILL, OP_EXTEND_GUILD_SKILL_EXPIRATION,
      OP_EXPIRE_GUILD_SKILL, OP_RESET_GUILD_SKILL, OP_CHANGE_GUILD_ID,
      OP_GUILD_DISTRIBUTE_DIA, OP_GUILD_UPDATE_AUTH);

  public static final int AUTH_MASK_MASTER = 1;
  public static final int AUTH_MASK_MANAGER = 2;
  public static final int AUTH_MASK_NORMAL = 4;

  public static final int AUTH_KEY_KICK = 1;
  public static final int AUTH_KEY_NOTICE = 2;
  public static final int AUTH_KEY_PROMOTION = 3;
  public static final int AUTH_KEY_RECRUIT = 4;
  public static final int AUTH_KEY_SIEGE = 5;
  public static final int AUTH_KEY_DISTRIBUTE_DIA = 6;
  public static final int AUTH_KEY_MEMO = 7;

  private static final int AUTH_MAP_FIELD_TAG = 53856;
  private static final int MAX_AUTH_ENTRIES = 64;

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
        + "ON guild_expedition_run(guild_id, stage_hash) WHERE settled = 0",
    "CREATE TABLE IF NOT EXISTS guild_treasury_dia ("
        + "guild_id INTEGER PRIMARY KEY, balance INTEGER NOT NULL DEFAULT 0 CHECK(balance >= 0), "
        + "updated_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS guild_dia_distribution ("
        + "dist_id INTEGER PRIMARY KEY AUTOINCREMENT, request_key TEXT NOT NULL UNIQUE, "
        + "guild_id INTEGER NOT NULL, actor_character_id INTEGER NOT NULL, "
        + "target_character_id INTEGER NOT NULL, amount INTEGER NOT NULL CHECK(amount > 0), "
        + "created_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS guild_management_authority ("
        + "guild_id INTEGER NOT NULL, authority_key TEXT NOT NULL, "
        + "granted_mask INTEGER NOT NULL, updated_at INTEGER NOT NULL, "
        + "PRIMARY KEY(guild_id, authority_key))"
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
    if (op == OP_GUILD_STAGE_CLEAR_RANK) {
      overrides.put("Result", "SUCCESS");
      return;
    }
    if (op == OP_GUILD_WITHDRAW_SIEGE) {
      overrides.put("Result", "UNSUPPORTED");
      return;
    }
    if (op == OP_GUILD_DISTRIBUTE_DIA) {
      handleDistributeDia(dao, characterId, packet.body(), overrides);
      return;
    }
    if (op == OP_GUILD_UPDATE_AUTH) {
      handleUpdateManagementAuthority(dao, characterId, packet.body(), overrides);
      return;
    }
    if (ADVANCED_GUILD_OPCODES.contains(op)) {
      handleAdvancedGuildPacket(dao, characterId, account, op, packet.body(), overrides);
    }
  }

  private static void handleAdvancedGuildPacket(
      P12WaveStateDao dao, int characterId, String account, int op, byte[] body,
      Map<String, Object> overrides) {
    if (characterId <= 0 || !hasGuildBaseTables(dao)) {
      fillAdvancedFailure(op, account, overrides);
      return;
    }
    long nowMs = System.currentTimeMillis();
    List<String> args = decodeWideArgs(body);
    if (body != null && body.length > 0 && args == null) {
      fillAdvancedFailure(op, account, overrides);
      return;
    }
    List<String> safeArgs = args == null ? List.of() : args;
    dao.runAtomic(true, conn -> {
      GuildDao.ensureLifecycleSchema(conn);
      return null;
    });
    if (op == OP_CHANGE_GUILD_ID) {
      String reqGuild = safeArgs.size() >= 2 ? safeArgs.get(0) : "";
      String newName = targetArg(safeArgs);
      var res = dao.runAtomic(true, conn -> GuildDao.renameGuild(conn, characterId, reqGuild, newName, nowMs));
      overrides.put("GuildId", res.guildId());
      overrides.put("BlockExpiration", SoloGuildProgress.toAppleMicros(res.blockExpirationMs()));
      overrides.put("Result", res.result());
      return;
    }
    var res = dao.runAtomic(true, conn -> dispatchSkillLifecycle(conn, characterId, op, safeArgs, nowMs));
    overrides.put("Result", res.result());
    if (op == OP_EXTEND_GUILD_SKILL_EXPIRATION) {
      overrides.put("GuildId", res.guildId());
      overrides.put("PlayerId", res.playerId().isBlank() ? account : res.playerId());
      overrides.put("ExpirationTime", SoloGuildProgress.toAppleMicros(res.expirationTimeMs()));
    }
  }

  private static String targetArg(List<String> args) {
    if (args.size() >= 2) {
      return args.get(1);
    }
    if (args.size() == 1) {
      return args.get(0);
    }
    return "";
  }

  private static GuildDao.SkillLifecycleResult dispatchSkillLifecycle(
      Connection conn, int characterId, int op, List<String> args, long nowMs) throws SQLException {
    String reqGuild = args.size() >= 2 ? args.get(0) : "";
    String skillArg = targetArg(args);
    if (op == OP_LEARN_GUILD_SKILL) {
      return SoloGuildProgress.learnSkill(conn, characterId, reqGuild, skillArg, nowMs);
    }
    if (op == OP_EXTEND_GUILD_SKILL_EXPIRATION) {
      return SoloGuildProgress.extendSkillExpiration(conn, characterId, reqGuild, skillArg, nowMs);
    }
    if (op == OP_EXPIRE_GUILD_SKILL) {
      return SoloGuildProgress.expireGuildSkills(conn, characterId, reqGuild, skillArg, nowMs);
    }
    String resetGuild = args.isEmpty() ? "" : args.get(0);
    return SoloGuildProgress.resetGuildSkills(conn, characterId, resetGuild, nowMs);
  }

  private static boolean hasGuildBaseTables(P12WaveStateDao dao) {
    try (Connection conn = dao.database().open()) {
      return GuildDao.hasTable(conn, "game_guild") && GuildDao.hasTable(conn, "guild_member");
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to inspect guild tables", failure);
    }
  }

  private static void fillAdvancedFailure(int op, String account, Map<String, Object> overrides) {
    overrides.put("Result", 1);
    if (op == OP_EXTEND_GUILD_SKILL_EXPIRATION) {
      overrides.put("GuildId", "");
      overrides.put("PlayerId", account);
      overrides.put("ExpirationTime", 0L);
    } else if (op == OP_CHANGE_GUILD_ID) {
      overrides.put("GuildId", "");
      overrides.put("BlockExpiration", 0L);
    }
  }

  private static List<String> decodeWideArgs(byte[] body) {
    if (body == null || body.length == 0) {
      return List.of();
    }
    List<String> out = new ArrayList<>(2);
    int pos = 0;
    while (pos < body.length && out.size() < 2) {
      if (pos + 4 > body.length) {
        return null;
      }
      int units = (body[pos] & 0xFF) | ((body[pos + 1] & 0xFF) << 8);
      int end = pos + 2 + units * 2;
      if (units < 1 || end > body.length || body[end - 2] != 0 || body[end - 1] != 0) {
        return null;
      }
      out.add(new String(body, pos + 2, (units - 1) * 2, StandardCharsets.UTF_16LE));
      pos = end;
    }
    return out;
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

  public static byte[] encodeDistributeDiaRequest(
      int targetCharacterId, long amount, String requestKey) {
    PacketWriter writer = new PacketWriter();
    writer.u32(Integer.toUnsignedLong(targetCharacterId));
    writer.u64(amount);
    if (requestKey != null && !requestKey.isBlank()) {
      writer.bytes(RoleListBuilder.wstr(requestKey));
    }
    return writer.toByteArray();
  }

  public static byte[] encodeUpdateAuthorityRequest(Map<Integer, Integer> authorities) {
    PacketWriter writer = new PacketWriter();
    writer.u16(AUTH_MAP_FIELD_TAG).u16(P12BinaryWireCodec.MAP_TYPE_TAG);
    if (authorities == null || authorities.isEmpty()) {
      writer.u32(0L);
      return writer.toByteArray();
    }
    TreeMap<Integer, Integer> ordered = new TreeMap<>(authorities);
    writer.u32(ordered.size());
    for (Map.Entry<Integer, Integer> entry : ordered.entrySet()) {
      writer.u32(Integer.toUnsignedLong(entry.getKey()));
      writer.u32(Integer.toUnsignedLong(entry.getValue()));
    }
    return writer.toByteArray();
  }

  public static long depositGuildTreasuryDia(P12WaveStateDao dao, int guildId, long amount) {
    if (dao == null || guildId <= 0 || amount <= 0L) {
      throw new BusinessRejectionException("Invalid treasury deposit");
    }
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      long now = System.currentTimeMillis();
      String sql = "INSERT INTO guild_treasury_dia(guild_id,balance,updated_at) VALUES(?,?,?) "
          + "ON CONFLICT(guild_id) DO UPDATE SET balance=balance+excluded.balance, "
          + "updated_at=excluded.updated_at";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, guildId);
        ps.setLong(2, amount);
        ps.setLong(3, now);
        ps.executeUpdate();
      }
      return readTreasuryBalance(conn, guildId);
    });
  }

  public static long readGuildTreasuryDia(Database db, long guildId) {
    if (db == null || guildId <= 0L) {
      return 0L;
    }
    try (Connection conn = db.open()) {
      if (!PvpMatchService.hasTable(conn, "guild_treasury_dia")) {
        return 0L;
      }
      return readTreasuryBalance(conn, guildId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read guild treasury dia", failure);
    }
  }

  public static long readMemberReceivedDia(Database db, long guildId, long characterId) {
    if (db == null || guildId <= 0L || characterId <= 0L) {
      return 0L;
    }
    try (Connection conn = db.open()) {
      if (!PvpMatchService.hasTable(conn, "guild_dia_distribution")) {
        return 0L;
      }
      String sql = "SELECT COALESCE(SUM(amount),0) FROM guild_dia_distribution "
          + "WHERE guild_id=? AND target_character_id=?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, guildId);
        ps.setLong(2, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getLong(1) : 0L;
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read member received dia", failure);
    }
  }

  public static List<Map<String, Object>> readGuildManagementAuthorityWire(
      Database db, long guildId) {
    if (db == null || guildId <= 0L) {
      return List.of();
    }
    try (Connection conn = db.open()) {
      if (!PvpMatchService.hasTable(conn, "guild_management_authority")) {
        return List.of();
      }
      Map<Integer, Integer> persisted = loadAuthorityMap(conn, guildId);
      List<Map<String, Object>> wire = new ArrayList<>(persisted.size());
      for (Map.Entry<Integer, Integer> entry : persisted.entrySet()) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("Key", (long) entry.getKey());
        item.put("Value", (long) entry.getValue());
        wire.add(item);
      }
      return wire;
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read guild management authority", failure);
    }
  }

  private record DistributeDiaRequest(int targetCharacterId, long amount, String requestKey) {}

  private record ActorGuild(int guildId, String grade) {}

  private static void handleDistributeDia(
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
      dao.runAtomic(true, conn -> {
        distributeDiaAtomic(conn, actorCharacterId, req);
        return null;
      });
      overrides.put("Result", "OK");
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", rejected.getMessage());
    }
  }

  private static void distributeDiaAtomic(
      Connection conn, int actorCharacterId, DistributeDiaRequest req) throws SQLException {
    ensureSchema(conn);
    ActorGuild actor = loadAuthorizedActor(conn, actorCharacterId, false);
    if (!canDistributeDia(conn, actor)) {
      throw new BusinessRejectionException("UNAUTHORIZED");
    }
    if (!isGuildMember(conn, actor.guildId(), req.targetCharacterId())) {
      throw new BusinessRejectionException("TARGET_NOT_IN_GUILD");
    }
    if (hasDistributionKey(conn, req.requestKey())) {
      throw new BusinessRejectionException("DUPLICATE_REQUEST");
    }
    long now = System.currentTimeMillis();
    deductTreasuryDia(conn, actor.guildId(), req.amount(), now);
    long treasuryAfter = readTreasuryBalance(conn, actor.guildId());
    long targetDiaAfter = creditCharacterDia(conn, req.targetCharacterId(), req.amount());
    recordDiaDistribution(conn, req.requestKey(), actor.guildId(), actorCharacterId,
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

  private static ActorGuild loadAuthorizedActor(
      Connection conn, int actorCharacterId, boolean masterOnly) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_member") || !hasGuildMemberGradeColumn(conn)) {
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
    if ("MASTER".equals(actor.grade())) {
      return true;
    }
    if (!"MANAGER".equals(actor.grade())) {
      return false;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT granted_mask FROM guild_management_authority WHERE guild_id=? AND authority_key=?")) {
      ps.setInt(1, actor.guildId());
      ps.setString(2, authorityKeyName(AUTH_KEY_DISTRIBUTE_DIA));
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && (rs.getInt(1) & AUTH_MASK_MANAGER) != 0;
      }
    }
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

  private static boolean hasDistributionKey(Connection conn, String requestKey) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT 1 FROM guild_dia_distribution WHERE request_key=?")) {
      ps.setString(1, requestKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void deductTreasuryDia(Connection conn, int guildId, long amount, long now)
      throws SQLException {
    String sql = "UPDATE guild_treasury_dia SET balance = balance - ?, updated_at = ? "
        + "WHERE guild_id = ? AND balance >= ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, amount);
      ps.setLong(2, now);
      ps.setInt(3, guildId);
      ps.setLong(4, amount);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("INSUFFICIENT_DIA");
      }
    }
  }

  private static long readTreasuryBalance(Connection conn, long guildId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT balance FROM guild_treasury_dia WHERE guild_id=?")) {
      ps.setLong(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long creditCharacterDia(Connection conn, int targetCharacterId, long amount)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "game_character")) {
      throw new BusinessRejectionException("TARGET_NOT_FOUND");
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE game_character SET dia = dia + ? WHERE id = ?")) {
      ps.setLong(1, amount);
      ps.setInt(2, targetCharacterId);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("TARGET_NOT_FOUND");
      }
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT dia FROM game_character WHERE id = ?")) {
      ps.setInt(1, targetCharacterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("TARGET_NOT_FOUND");
        }
        return rs.getLong(1);
      }
    }
  }

  private static void recordDiaDistribution(
      Connection conn, String requestKey, int guildId, int actorCharacterId,
      int targetCharacterId, long amount, long now) throws SQLException {
    String sql = "INSERT INTO guild_dia_distribution("
        + "request_key,guild_id,actor_character_id,target_character_id,amount,created_at) "
        + "VALUES(?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, requestKey);
      ps.setInt(2, guildId);
      ps.setInt(3, actorCharacterId);
      ps.setInt(4, targetCharacterId);
      ps.setLong(5, amount);
      ps.setLong(6, now);
      ps.executeUpdate();
    }
  }

  private static void handleUpdateManagementAuthority(
      P12WaveStateDao dao, int actorCharacterId, byte[] body, Map<String, Object> overrides) {
    Map<Integer, Integer> requested = parseUpdateAuthorityRequest(body);
    if (requested == null || requested.isEmpty() || actorCharacterId <= 0) {
      rejectAuthorityUpdate(overrides);
      return;
    }
    try {
      Map<Integer, Integer> persisted = dao.runAtomic(true, conn -> {
        ensureSchema(conn);
        ActorGuild actor = loadAuthorizedActor(conn, actorCharacterId, true);
        upsertAuthorityEntries(conn, actor.guildId(), requested, System.currentTimeMillis());
        return loadAuthorityMap(conn, actor.guildId());
      });
      overrides.put("Result", 0);
      overrides.put("ManagementAuthorityList", toAuthorityContainerPayload(persisted));
      overrides.remove("zenith.suppressUnresolvedReply");
    } catch (BusinessRejectionException rejected) {
      rejectAuthorityUpdate(overrides);
    }
  }

  private static void rejectAuthorityUpdate(Map<String, Object> overrides) {
    overrides.put("Result", 1);
    overrides.put("zenith.suppressUnresolvedReply", true);
  }

  private static Map<Integer, Integer> parseUpdateAuthorityRequest(byte[] body) {
    if (body == null || body.length < 8) {
      return null;
    }
    PacketReader reader = new PacketReader(body);
    int firstWord = reader.u16();
    int secondWord = reader.u16();
    long count;
    if (secondWord == P12BinaryWireCodec.MAP_TYPE_TAG && body.length >= 8) {
      count = reader.u32();
    } else {
      reader = new PacketReader(body);
      count = reader.u32();
    }
    if (count <= 0L || count > MAX_AUTH_ENTRIES || reader.remaining() != count * 8L) {
      return null;
    }
    TreeMap<Integer, Integer> result = new TreeMap<>();
    for (int i = 0; i < count; i++) {
      int keyId = (int) reader.u32();
      int mask = (int) reader.u32();
      if (keyId <= 0 || mask < 0) {
        return null;
      }
      result.put(keyId, mask);
    }
    return result;
  }

  private static void upsertAuthorityEntries(
      Connection conn, int guildId, Map<Integer, Integer> entries, long now) throws SQLException {
    String sql = "INSERT INTO guild_management_authority("
        + "guild_id,authority_key,granted_mask,updated_at) VALUES(?,?,?,?) "
        + "ON CONFLICT(guild_id,authority_key) DO UPDATE SET "
        + "granted_mask=excluded.granted_mask, updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (Map.Entry<Integer, Integer> entry : entries.entrySet()) {
        ps.setInt(1, guildId);
        ps.setString(2, authorityKeyName(entry.getKey()));
        ps.setInt(3, entry.getValue());
        ps.setLong(4, now);
        ps.executeUpdate();
      }
    }
  }

  private static Map<Integer, Integer> loadAuthorityMap(Connection conn, long guildId)
      throws SQLException {
    TreeMap<Integer, Integer> map = new TreeMap<>();
    String sql = "SELECT authority_key, granted_mask FROM guild_management_authority "
        + "WHERE guild_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          int keyId = authorityKeyId(rs.getString(1));
          if (keyId > 0) {
            map.put(keyId, rs.getInt(2));
          }
        }
      }
    }
    return map;
  }

  private static P12BinaryWireCodec.ContainerPayload toAuthorityContainerPayload(
      Map<Integer, Integer> persisted) {
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(persisted.size());
    for (Map.Entry<Integer, Integer> entry : persisted.entrySet()) {
      entries.add(new AbstractMap.SimpleImmutableEntry<>(
          int32Le(entry.getKey()), int32Le(entry.getValue())));
    }
    return P12BinaryWireCodec.ContainerPayload.mapOf(entries);
  }

  private static byte[] int32Le(int value) {
    return new byte[] {
      (byte) (value & 0xFF),
      (byte) ((value >>> 8) & 0xFF),
      (byte) ((value >>> 16) & 0xFF),
      (byte) ((value >>> 24) & 0xFF)
    };
  }

  public static String authorityKeyName(int keyId) {
    return switch (keyId) {
      case AUTH_KEY_KICK -> "KICK";
      case AUTH_KEY_NOTICE -> "NOTICE";
      case AUTH_KEY_PROMOTION -> "PROMOTION";
      case AUTH_KEY_RECRUIT -> "RECRUIT";
      case AUTH_KEY_SIEGE -> "SIEGE";
      case AUTH_KEY_DISTRIBUTE_DIA -> "DISTRIBUTE_DIA";
      case AUTH_KEY_MEMO -> "MEMO";
      default -> "AUTH_" + keyId;
    };
  }

  public static int authorityKeyId(String keyName) {
    if (keyName == null || keyName.isBlank()) {
      return 0;
    }
    return switch (keyName) {
      case "KICK" -> AUTH_KEY_KICK;
      case "NOTICE" -> AUTH_KEY_NOTICE;
      case "PROMOTION" -> AUTH_KEY_PROMOTION;
      case "RECRUIT" -> AUTH_KEY_RECRUIT;
      case "SIEGE" -> AUTH_KEY_SIEGE;
      case "DISTRIBUTE_DIA" -> AUTH_KEY_DISTRIBUTE_DIA;
      case "MEMO" -> AUTH_KEY_MEMO;
      default -> parseGenericAuthorityId(keyName);
    };
  }

  private static int parseGenericAuthorityId(String keyName) {
    if (!keyName.startsWith("AUTH_")) {
      return 0;
    }
    try {
      int parsed = Integer.parseInt(keyName.substring(5));
      return Math.max(0, parsed);
    } catch (NumberFormatException ignored) {
      return 0;
    }
  }
}