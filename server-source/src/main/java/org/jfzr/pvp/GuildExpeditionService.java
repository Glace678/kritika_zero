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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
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

  public static final Set<Integer> ADVANCED_GUILD_OPCODES = Set.of(
      OP_GUILD_DISTRIBUTE_DIA, OP_GUILD_UPDATE_AUTH);

  public static final int AUTH_INVITE = 1 << 0;
  public static final int AUTH_EXPEL = 1 << 1;
  public static final int AUTH_NOTICE = 1 << 2;
  public static final int AUTH_PROMOTION = 1 << 3;
  public static final int AUTH_GRADE_EDIT = 1 << 4;
  public static final int AUTH_DISTRIBUTE_DIA = 1 << 5;
  public static final int AUTH_SIEGE = 1 << 6;
  public static final int AUTH_SKILL = 1 << 7;

  private static final int MAX_AUTH_ENTRIES = 32;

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
    "CREATE TABLE IF NOT EXISTS guild_treasury_wallet ("
        + "guild_id INTEGER PRIMARY KEY, "
        + "balance INTEGER NOT NULL DEFAULT 0 CHECK(balance >= 0), "
        + "updated_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS guild_dia_transfer_audit ("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, guild_id INTEGER NOT NULL, "
        + "actor_id INTEGER NOT NULL, target_id INTEGER NOT NULL, "
        + "amount INTEGER NOT NULL CHECK(amount > 0), created_at INTEGER NOT NULL)",
    "CREATE INDEX IF NOT EXISTS idx_guild_dia_transfer_target "
        + "ON guild_dia_transfer_audit(guild_id, target_id)",
    "CREATE TABLE IF NOT EXISTS guild_authority_mask ("
        + "guild_id INTEGER NOT NULL, grade TEXT NOT NULL, "
        + "bitmask INTEGER NOT NULL, updated_at INTEGER NOT NULL, "
        + "PRIMARY KEY(guild_id, grade))"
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
      handleDistributeDia(dao, characterId, packet, overrides);
      return;
    }
    if (op == OP_GUILD_UPDATE_AUTH) {
      handleUpdateAuthority(dao, characterId, packet, overrides);
    }
  }

  public static long depositTreasury(P12WaveStateDao dao, int guildId, long amount) {
    if (dao == null || guildId <= 0 || amount <= 0L) {
      throw new BusinessRejectionException("INVALID_DEPOSIT");
    }
    ensureSchemaCommitted(dao);
    long now = System.currentTimeMillis();
    return dao.runAtomic(true, conn -> {
      String sql = "INSERT INTO guild_treasury_wallet(guild_id,balance,updated_at) VALUES(?,?,?) "
          + "ON CONFLICT(guild_id) DO UPDATE SET balance=balance+excluded.balance, "
          + "updated_at=excluded.updated_at";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, guildId);
        ps.setLong(2, amount);
        ps.setLong(3, now);
        ps.executeUpdate();
      }
      return queryTreasuryBalance(conn, guildId);
    });
  }

  public static long distributeTreasuryDia(
      P12WaveStateDao dao, int actorCharacterId, int targetCharacterId, long amount) {
    if (dao == null || actorCharacterId <= 0 || targetCharacterId <= 0 || amount <= 0L) {
      throw new BusinessRejectionException("INVALID_PAYLOAD");
    }
    ensureSchemaCommitted(dao);
    return dao.runAtomic(true, conn ->
        distributeTreasuryAtomic(conn, actorCharacterId, targetCharacterId, null, amount));
  }

  public static Map<Integer, Integer> updateAuthorityMasks(
      P12WaveStateDao dao, int actorCharacterId, Map<Integer, Integer> gradeMasks) {
    if (dao == null || actorCharacterId <= 0 || gradeMasks == null || gradeMasks.isEmpty()) {
      throw new BusinessRejectionException("INVALID_PAYLOAD");
    }
    validateAuthorityEntries(gradeMasks);
    ensureSchemaCommitted(dao);
    return dao.runAtomic(true, conn -> updateAuthorityAtomic(conn, actorCharacterId, gradeMasks));
  }

  public static long readTreasuryBalance(Database db, long guildId) {
    if (db == null || guildId <= 0L) {
      return 0L;
    }
    try (Connection conn = db.open()) {
      if (!PvpMatchService.hasTable(conn, "guild_treasury_wallet")) {
        return 0L;
      }
      return queryTreasuryBalance(conn, guildId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read guild treasury balance", failure);
    }
  }

  public static long readMemberReceivedDia(Database db, long guildId, long characterId) {
    if (db == null || guildId <= 0L || characterId <= 0L) {
      return 0L;
    }
    try (Connection conn = db.open()) {
      if (!PvpMatchService.hasTable(conn, "guild_dia_transfer_audit")) {
        return 0L;
      }
      String sql = "SELECT COALESCE(SUM(amount), 0) FROM guild_dia_transfer_audit "
          + "WHERE guild_id=? AND target_id=?";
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

  public static List<Map<String, Object>> readAuthoritySnapshotList(Database db, long guildId) {
    if (db == null || guildId <= 0L) {
      return List.of();
    }
    try (Connection conn = db.open()) {
      if (!PvpMatchService.hasTable(conn, "guild_authority_mask")) {
        return List.of();
      }
      Map<Integer, Integer> masks = loadAuthorityMasks(conn, guildId);
      List<Map<String, Object>> list = new ArrayList<>(masks.size());
      for (Map.Entry<Integer, Integer> entry : masks.entrySet()) {
        Map<String, Object> item = new LinkedHashMap<>(4);
        item.put("Key", (long) entry.getKey());
        item.put("Value", (long) entry.getValue());
        list.add(item);
      }
      return list;
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read guild authority masks", failure);
    }
  }

  private static void ensureSchemaCommitted(P12WaveStateDao dao) {
    dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      return null;
    });
  }

  private static void handleDistributeDia(
      P12WaveStateDao dao, int characterId, Packet packet, Map<String, Object> overrides) {
    DiaRequest req = decodeDistributeDiaRequest(packet.body());
    if (req == null || characterId <= 0) {
      overrides.put("Result", "INVALID_PAYLOAD");
      return;
    }
    try {
      ensureSchemaCommitted(dao);
      dao.runAtomic(true, conn ->
          distributeTreasuryAtomic(conn, characterId, req.targetCharacterId(), req.targetName(), req.amount()));
      overrides.put("Result", "OK");
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", rejected.getMessage());
    }
  }

  private static void handleUpdateAuthority(
      P12WaveStateDao dao, int characterId, Packet packet, Map<String, Object> overrides) {
    Map<Integer, Integer> requested = decodeAuthorityRequest(packet.body());
    if (requested == null || requested.isEmpty() || characterId <= 0) {
      rejectAuthorityUpdate(overrides);
      return;
    }
    try {
      ensureSchemaCommitted(dao);
      Map<Integer, Integer> persisted =
          dao.runAtomic(true, conn -> updateAuthorityAtomic(conn, characterId, requested));
      overrides.put("Result", 0);
      overrides.remove("zenith.suppressUnresolvedReply");
      overrides.put("ManagementAuthorityList", encodeAuthorityWireMap(persisted));
    } catch (BusinessRejectionException rejected) {
      rejectAuthorityUpdate(overrides);
    }
  }

  private static void rejectAuthorityUpdate(Map<String, Object> overrides) {
    overrides.put("Result", 1);
    overrides.put("zenith.suppressUnresolvedReply", true);
  }

  private static long distributeTreasuryAtomic(
      Connection conn, int actorId, int targetId, String targetName, long amount)
      throws SQLException {
    ActorMembership actor = loadActorMembership(conn, actorId);
    if (actor == null || !hasDistributeDiaAuthority(conn, actor)) {
      throw new BusinessRejectionException("NO_AUTHORITY");
    }
    int resolvedTarget = resolveGuildTargetId(conn, actor.guildId(), targetId, targetName);
    if (resolvedTarget <= 0) {
      throw new BusinessRejectionException("TARGET_NOT_IN_GUILD");
    }
    long now = System.currentTimeMillis();
    deductTreasuryOrReject(conn, actor.guildId(), amount, now);
    creditCharacterDiaOrReject(conn, resolvedTarget, amount);
    recordDiaTransferAudit(conn, actor.guildId(), actorId, resolvedTarget, amount, now);
    return queryTreasuryBalance(conn, actor.guildId());
  }

  private static Map<Integer, Integer> updateAuthorityAtomic(
      Connection conn, int actorId, Map<Integer, Integer> gradeMasks) throws SQLException {
    ActorMembership actor = loadActorMembership(conn, actorId);
    if (actor == null || !"MASTER".equals(actor.grade())) {
      throw new BusinessRejectionException("NO_AUTHORITY");
    }
    long now = System.currentTimeMillis();
    String upsert = "INSERT INTO guild_authority_mask(guild_id,grade,bitmask,updated_at) "
        + "VALUES(?,?,?,?) ON CONFLICT(guild_id,grade) DO UPDATE SET "
        + "bitmask=excluded.bitmask, updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(upsert)) {
      for (Map.Entry<Integer, Integer> entry : gradeMasks.entrySet()) {
        ps.setInt(1, actor.guildId());
        ps.setString(2, gradeCodeToName(entry.getKey()));
        ps.setInt(3, entry.getValue());
        ps.setLong(4, now);
        ps.executeUpdate();
      }
    }
    return loadAuthorityMasks(conn, actor.guildId());
  }

  private static ActorMembership loadActorMembership(Connection conn, int characterId)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_member") || !hasGuildMemberGradeColumn(conn)) {
      return null;
    }
    String sql = "SELECT guild_id, grade FROM guild_member WHERE character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new ActorMembership(rs.getInt(1), rs.getString(2)) : null;
      }
    }
  }

  private static boolean hasDistributeDiaAuthority(Connection conn, ActorMembership actor)
      throws SQLException {
    if ("MASTER".equals(actor.grade())) {
      return true;
    }
    if (!"MANAGER".equals(actor.grade()) || !PvpMatchService.hasTable(conn, "guild_authority_mask")) {
      return false;
    }
    String sql = "SELECT bitmask FROM guild_authority_mask WHERE guild_id=? AND grade='MANAGER'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, actor.guildId());
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && (rs.getInt(1) & AUTH_DISTRIBUTE_DIA) != 0;
      }
    }
  }

  private static int resolveGuildTargetId(
      Connection conn, int guildId, int targetId, String targetName) throws SQLException {
    if (targetId > 0) {
      String sql = "SELECT 1 FROM guild_member WHERE character_id=? AND guild_id=?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, targetId);
        ps.setInt(2, guildId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? targetId : 0;
        }
      }
    }
    if (targetName == null || targetName.isBlank() || !PvpMatchService.hasTable(conn, "game_character")) {
      return 0;
    }
    String sql = "SELECT m.character_id FROM guild_member m "
        + "JOIN game_character c ON c.id=m.character_id WHERE m.guild_id=? AND c.name=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setString(2, targetName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void deductTreasuryOrReject(
      Connection conn, int guildId, long amount, long now) throws SQLException {
    String sql = "UPDATE guild_treasury_wallet SET balance=balance-?, updated_at=? "
        + "WHERE guild_id=? AND balance>=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, amount);
      ps.setLong(2, now);
      ps.setInt(3, guildId);
      ps.setLong(4, amount);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("INSUFFICIENT_TREASURY");
      }
    }
  }

  private static void creditCharacterDiaOrReject(Connection conn, int targetId, long amount)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "game_character")) {
      throw new BusinessRejectionException("CHARACTER_TABLE_UNAVAILABLE");
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE game_character SET dia=dia+? WHERE id=?")) {
      ps.setLong(1, amount);
      ps.setInt(2, targetId);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("TARGET_NOT_FOUND");
      }
    }
  }

  private static void recordDiaTransferAudit(
      Connection conn, int guildId, int actorId, int targetId, long amount, long now)
      throws SQLException {
    String sql = "INSERT INTO guild_dia_transfer_audit("
        + "guild_id,actor_id,target_id,amount,created_at) VALUES(?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, actorId);
      ps.setInt(3, targetId);
      ps.setLong(4, amount);
      ps.setLong(5, now);
      ps.executeUpdate();
    }
  }

  private static long queryTreasuryBalance(Connection conn, long guildId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT balance FROM guild_treasury_wallet WHERE guild_id=?")) {
      ps.setLong(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static Map<Integer, Integer> loadAuthorityMasks(Connection conn, long guildId)
      throws SQLException {
    Map<Integer, Integer> result = new LinkedHashMap<>();
    String sql = "SELECT grade, bitmask FROM guild_authority_mask WHERE guild_id=? "
        + "ORDER BY CASE grade WHEN 'MASTER' THEN 1 WHEN 'MANAGER' THEN 2 WHEN 'NORMAL' THEN 3 ELSE 99 END";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          int code = gradeNameToCode(rs.getString(1));
          if (code > 0) {
            result.put(code, rs.getInt(2));
          }
        }
      }
    }
    return result;
  }

  private static P12BinaryWireCodec.ContainerPayload encodeAuthorityWireMap(
      Map<Integer, Integer> masks) {
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(masks.size());
    for (Map.Entry<Integer, Integer> entry : masks.entrySet()) {
      byte[] key = new PacketWriter().u32(entry.getKey()).toByteArray();
      byte[] value = new PacketWriter().u32(entry.getValue()).toByteArray();
      entries.add(Map.entry(key, value));
    }
    return P12BinaryWireCodec.ContainerPayload.mapOf(entries);
  }

  private static DiaRequest decodeDistributeDiaRequest(byte[] body) {
    if (body == null || body.length < 8) {
      return null;
    }
    if (body.length == 8) {
      int targetId = readLeInt(body, 0);
      int amount = readLeInt(body, 4);
      return targetId > 0 && amount > 0 ? new DiaRequest(targetId, null, amount) : null;
    }
    if (body.length == 12) {
      long targetId = readLeLong(body, 0);
      int amount = readLeInt(body, 8);
      return targetId > 0L && targetId <= Integer.MAX_VALUE && amount > 0
          ? new DiaRequest((int) targetId, null, amount)
          : null;
    }
    return decodeWideStringDiaRequest(body);
  }

  private static DiaRequest decodeWideStringDiaRequest(byte[] body) {
    int next1 = nextWideStringOffset(body, 0);
    if (next1 < 0) {
      return null;
    }
    String first = readWideStringAt(body, 0);
    if (next1 + 4 == body.length || next1 + 7 == body.length) {
      int amount = readLeInt(body, next1);
      return !first.isBlank() && amount > 0 ? new DiaRequest(0, first, amount) : null;
    }
    int next2 = nextWideStringOffset(body, next1);
    if (next2 > 0 && (next2 + 4 == body.length || next2 + 7 == body.length)) {
      String second = readWideStringAt(body, next1);
      int amount = readLeInt(body, next2);
      return !second.isBlank() && amount > 0 ? new DiaRequest(0, second, amount) : null;
    }
    return null;
  }

  private static Map<Integer, Integer> decodeAuthorityRequest(byte[] body) {
    if (body == null || body.length < 12) {
      return null;
    }
    int offset = 0;
    if (body.length >= 16 && readLeU16(body, 2) == P12BinaryWireCodec.MAP_TYPE_TAG) {
      offset = 4;
    }
    int count = readLeInt(body, offset);
    int expected = offset + 4 + count * 8;
    if (count < 1 || count > MAX_AUTH_ENTRIES
        || (expected != body.length && expected + 3 != body.length)) {
      return null;
    }
    Map<Integer, Integer> parsed = new LinkedHashMap<>(count);
    int pos = offset + 4;
    for (int i = 0; i < count; i++) {
      int gradeCode = readLeInt(body, pos);
      int bitmask = readLeInt(body, pos + 4);
      if (gradeCodeToName(gradeCode) == null || bitmask < 0) {
        return null;
      }
      parsed.put(gradeCode, bitmask);
      pos += 8;
    }
    return parsed;
  }

  private static void validateAuthorityEntries(Map<Integer, Integer> gradeMasks) {
    if (gradeMasks.size() > MAX_AUTH_ENTRIES) {
      throw new BusinessRejectionException("INVALID_PAYLOAD");
    }
    for (Map.Entry<Integer, Integer> entry : gradeMasks.entrySet()) {
      if (entry.getKey() == null || entry.getValue() == null
          || gradeCodeToName(entry.getKey()) == null || entry.getValue() < 0) {
        throw new BusinessRejectionException("INVALID_PAYLOAD");
      }
    }
  }

  private static String gradeCodeToName(int code) {
    return switch (code) {
      case 1 -> "MASTER";
      case 2 -> "MANAGER";
      case 3 -> "NORMAL";
      default -> null;
    };
  }

  private static int gradeNameToCode(String grade) {
    if (grade == null) {
      return 0;
    }
    return switch (grade) {
      case "MASTER" -> 1;
      case "MANAGER" -> 2;
      case "NORMAL" -> 3;
      default -> 0;
    };
  }

  private static int readLeU16(byte[] body, int offset) {
    return (body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8);
  }

  private static int readLeInt(byte[] body, int offset) {
    return (body[offset] & 0xFF)
        | ((body[offset + 1] & 0xFF) << 8)
        | ((body[offset + 2] & 0xFF) << 16)
        | ((body[offset + 3] & 0xFF) << 24);
  }

  private static long readLeLong(byte[] body, int offset) {
    long lo = Integer.toUnsignedLong(readLeInt(body, offset));
    long hi = Integer.toUnsignedLong(readLeInt(body, offset + 4));
    return lo | (hi << 32);
  }

  private static int nextWideStringOffset(byte[] body, int offset) {
    if (offset < 0 || offset + 2 > body.length) {
      return -1;
    }
    int codeUnits = readLeU16(body, offset);
    int next = offset + 2 + codeUnits * 2;
    return codeUnits >= 1 && next <= body.length ? next : -1;
  }

  private static String readWideStringAt(byte[] body, int offset) {
    int codeUnits = readLeU16(body, offset);
    return new String(body, offset + 2, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE);
  }

  private record ActorMembership(int guildId, String grade) {}

  private record DiaRequest(int targetCharacterId, String targetName, long amount) {}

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