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

  public static final int OP_GUILD_RECEIVE_SIEGE_REWARD = 0x021F;
  public static final int OP_GUILD_COMP_RECORD = 0x0DE3;
  public static final int OP_GUILD_WITHDRAW_SIEGE = 0x47C9;
  public static final int OP_GUILD_BID_SIEGE = 0x5069;
  public static final int OP_GUILD_GET_SIEGE_ENTRY = 0x5414;
  public static final int OP_GUILD_STAGE_CLEAR_RANK = 0x7C10;
  public static final int OP_GUILD_DONATE_SIEGE_POINT = 0xC7BD;
  public static final int OP_GUILD_UPDATE_AUTH = 0xCA1A;
  public static final int OP_GUILD_DISTRIBUTE_DIA = 0xDABA;
  public static final int OP_GUILD_BAN_SIEGE_SKILLS = 0xE0A1;

  public static final Set<Integer> SUPPORTED_OPCODES = Set.of(
      OP_MY_STAGE_RECORDS, OP_MY_RANK_LIST, OP_MY_RANK_INFO,
      OP_CLEAR_INFO, OP_STAGE_TOP_RECORDS, OP_TOP_RANK_LIST);

  public static final Set<Integer> ADVANCED_GUILD_OPCODES = Set.of(
      OP_GUILD_RECEIVE_SIEGE_REWARD, OP_GUILD_WITHDRAW_SIEGE, OP_GUILD_BID_SIEGE,
      OP_GUILD_GET_SIEGE_ENTRY, OP_GUILD_DONATE_SIEGE_POINT, OP_GUILD_BAN_SIEGE_SKILLS);

  public static final int MIN_SIEGE_GUILD_LEVEL = 3;
  public static final int SIEGE_REWARD_COINS = 10;
  public static final int SIEGE_RESULT_OK = 0;
  public static final int SIEGE_RESULT_INVALID_PAYLOAD = 1;
  public static final int SIEGE_RESULT_ALREADY_CLAIMED = 2;
  public static final int SIEGE_RESULT_UNAUTHORIZED = 3;
  public static final int SIEGE_RESULT_NOT_ATTENDED = 4;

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
    "CREATE TABLE IF NOT EXISTS guild_siege_zone ("
        + "zone_id INTEGER PRIMARY KEY, owner_guild_id INTEGER NOT NULL, "
        + "occupied_at INTEGER NOT NULL, state TEXT NOT NULL)",
    "CREATE TABLE IF NOT EXISTS guild_siege_bid ("
        + "cycle_key TEXT NOT NULL, zone_id INTEGER NOT NULL, "
        + "guild_id INTEGER NOT NULL, bid_point INTEGER NOT NULL, "
        + "updated_at INTEGER NOT NULL, PRIMARY KEY (cycle_key, zone_id, guild_id))",
    "CREATE TABLE IF NOT EXISTS guild_siege_stats ("
        + "guild_id INTEGER PRIMARY KEY, point INTEGER NOT NULL DEFAULT 0, "
        + "attack_win_count INTEGER NOT NULL DEFAULT 0, "
        + "defence_win_count INTEGER NOT NULL DEFAULT 0, "
        + "weekly_donate_war_point INTEGER NOT NULL DEFAULT 0, "
        + "weekly_donate_war_point_time INTEGER NOT NULL DEFAULT 0)",
    "CREATE TABLE IF NOT EXISTS guild_siege_member_progress ("
        + "guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
        + "siege_coin INTEGER NOT NULL DEFAULT 0, total_siege_point INTEGER NOT NULL DEFAULT 0, "
        + "weekly_siege_point INTEGER NOT NULL DEFAULT 0, "
        + "weekly_donate_coin INTEGER NOT NULL DEFAULT 0, "
        + "attended_zones TEXT NOT NULL DEFAULT '', PRIMARY KEY (guild_id, character_id))",
    "CREATE TABLE IF NOT EXISTS guild_siege_ban_skill ("
        + "guild_id INTEGER NOT NULL, cycle_key TEXT NOT NULL, "
        + "skill_list TEXT NOT NULL, updated_at INTEGER NOT NULL, "
        + "PRIMARY KEY (guild_id, cycle_key))",
    "CREATE TABLE IF NOT EXISTS guild_siege_reward_claim ("
        + "character_id INTEGER NOT NULL, cycle_key TEXT NOT NULL, "
        + "zone_id INTEGER NOT NULL, guild_id INTEGER NOT NULL, "
        + "claimed_at INTEGER NOT NULL, PRIMARY KEY (character_id, cycle_key, zone_id))"
  };

  private GuildExpeditionService() {}

  public record MemberShare(int characterId, String playerName, long damageDealt, long diamonds) {}

  public record DiamondSplitResult(
      long runId, long diamondPool, long totalDamage, List<MemberShare> shares) {}

  public record ExpeditionSummary(
      long runId, int guildId, String guildName, int stageHash,
      long bossMaxHp, long bossRemainingHp, String state, boolean settled) {}

  public record SiegeZoneTime(int zoneId, long timestampSec) {}

  public record GuildSiegeSnapshot(
      long point, long attackWinCount, long defenceWinCount,
      long weeklyDonateWarPoint, long weeklyDonateWarPointTime, List<String> occupiedZones) {
    public static final GuildSiegeSnapshot EMPTY =
        new GuildSiegeSnapshot(0L, 0L, 0L, 0L, 0L, List.of());
  }

  public record MemberSiegeSnapshot(
      long siegeCoin, long totalSiegePoint, long weeklySiegePoint, long weeklyDonateCoin,
      List<SiegeZoneTime> attendedZones, List<SiegeZoneTime> receivedRewards) {
    public static final MemberSiegeSnapshot EMPTY =
        new MemberSiegeSnapshot(0L, 0L, 0L, 0L, List.of(), List.of());
  }

  private record GuildMemberContext(
      int guildId, String guildName, String grade, int guildLevel, boolean novice) {}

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
    if (op == OP_GUILD_DISTRIBUTE_DIA) {
      overrides.put("Result", "UNSUPPORTED");
      return;
    }
    if (ADVANCED_GUILD_OPCODES.contains(op)) {
      handleSiegePacket(dao, characterId, packet, overrides);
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

  public static void occupySiegeZone(
      P12WaveStateDao dao, int zoneId, int guildId, long occupiedAtSec) {
    if (dao == null || zoneId <= 0 || guildId <= 0) {
      throw new BusinessRejectionException("Invalid siege zone occupation request");
    }
    long ts = occupiedAtSec > 0L ? occupiedAtSec : Instant.now().getEpochSecond();
    dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      String sql = "INSERT INTO guild_siege_zone(zone_id,owner_guild_id,occupied_at,state) "
          + "VALUES(?,?,?,'OCCUPIED') ON CONFLICT(zone_id) DO UPDATE SET "
          + "owner_guild_id=excluded.owner_guild_id, occupied_at=excluded.occupied_at, "
          + "state='OCCUPIED'";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, zoneId);
        ps.setInt(2, guildId);
        ps.setLong(3, ts);
        ps.executeUpdate();
      }
      return null;
    });
  }

  public static void recordSiegeAttendance(
      P12WaveStateDao dao, int guildId, int characterId, int zoneId, long attendedAtSec) {
    if (dao == null || guildId <= 0 || characterId <= 0 || zoneId <= 0) {
      throw new BusinessRejectionException("Invalid siege attendance request");
    }
    long ts = attendedAtSec > 0L ? attendedAtSec : Instant.now().getEpochSecond();
    dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      requireGuildMember(conn, guildId, characterId);
      String existing = readAttendedZonesRaw(conn, guildId, characterId);
      String updated = mergeAttendedZone(existing, zoneId, ts);
      String sql = "INSERT INTO guild_siege_member_progress("
          + "guild_id,character_id,attended_zones) VALUES(?,?,?) "
          + "ON CONFLICT(guild_id,character_id) DO UPDATE SET attended_zones=excluded.attended_zones";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, guildId);
        ps.setInt(2, characterId);
        ps.setString(3, updated);
        ps.executeUpdate();
      }
      return null;
    });
  }

  public static void recordSiegeBattleResult(
      P12WaveStateDao dao, int guildId, boolean isAttackWin, boolean isDefenceWin, int pointDelta) {
    if (dao == null || guildId <= 0) {
      throw new BusinessRejectionException("Invalid siege battle result request");
    }
    dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      String sql = "INSERT INTO guild_siege_stats("
          + "guild_id,point,attack_win_count,defence_win_count) VALUES(?,?,?,?) "
          + "ON CONFLICT(guild_id) DO UPDATE SET "
          + "point=MAX(0, point+excluded.point), "
          + "attack_win_count=attack_win_count+excluded.attack_win_count, "
          + "defence_win_count=defence_win_count+excluded.defence_win_count";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, guildId);
        ps.setInt(2, Math.max(0, pointDelta));
        ps.setInt(3, isAttackWin ? 1 : 0);
        ps.setInt(4, isDefenceWin ? 1 : 0);
        ps.executeUpdate();
      }
      return null;
    });
  }

  private static void handleSiegePacket(
      P12WaveStateDao dao, int characterId, Packet packet, Map<String, Object> overrides) {
    int op = packet.opcode();
    byte[] body = packet.body();
    if (op == OP_GUILD_WITHDRAW_SIEGE) {
      handleWithdrawSiegeZone(dao, characterId, body, overrides);
      return;
    }
    if (op == OP_GUILD_BID_SIEGE) {
      handleBidSiege(dao, characterId, body, overrides);
      return;
    }
    if (op == OP_GUILD_DONATE_SIEGE_POINT) {
      handleDonateSiegePoint(dao, characterId, body, overrides);
      return;
    }
    if (op == OP_GUILD_RECEIVE_SIEGE_REWARD) {
      handleReceiveSiegeReward(dao, characterId, body, overrides);
      return;
    }
    if (op == OP_GUILD_BAN_SIEGE_SKILLS) {
      handleBanSiegeSkills(dao, characterId, body, overrides);
      return;
    }
    if (op == OP_GUILD_GET_SIEGE_ENTRY) {
      handleGetSiegeEntry(dao, characterId, body, overrides);
    }
  }

  private static void handleWithdrawSiegeZone(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    int zoneId = parseZoneId(body);
    if (characterId <= 0 || zoneId <= 0) {
      overrides.put("Result", "INVALID_PAYLOAD");
      return;
    }
    String result = dao.runAtomic(true, conn -> {
      GuildMemberContext ctx = loadMemberContext(conn, characterId);
      if (!hasSiegeOfficerAuthority(conn, ctx)) {
        return "UNAUTHORIZED";
      }
      ensureSchema(conn);
      overrides.put("OidGuild", (long) ctx.guildId());
      String sql = "UPDATE guild_siege_zone SET state='WITHDRAWN', occupied_at=? "
          + "WHERE zone_id=? AND owner_guild_id=? AND state='OCCUPIED'";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, Instant.now().getEpochSecond());
        ps.setInt(2, zoneId);
        ps.setInt(3, ctx.guildId());
        return ps.executeUpdate() > 0 ? "OK" : "NOT_OWNER";
      }
    });
    overrides.put("Result", result);
  }

  private static void handleBidSiege(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    if (characterId <= 0 || body == null || body.length < 8) {
      overrides.put("Result", SIEGE_RESULT_INVALID_PAYLOAD);
      return;
    }
    int zoneId = readLittleEndianInt(body, 0);
    int bidPoint = readLittleEndianInt(body, 4);
    if (zoneId <= 0 || bidPoint <= 0) {
      overrides.put("Result", SIEGE_RESULT_INVALID_PAYLOAD);
      return;
    }
    int code = dao.runAtomic(true, conn -> {
      GuildMemberContext ctx = loadMemberContext(conn, characterId);
      if (!hasSiegeOfficerAuthority(conn, ctx)) {
        return SIEGE_RESULT_UNAUTHORIZED;
      }
      ensureSchema(conn);
      long nowMs = System.currentTimeMillis();
      String cycleKey = RaidInstanceService.weekKey(Instant.ofEpochMilli(nowMs));
      String sql = "INSERT INTO guild_siege_bid(cycle_key,zone_id,guild_id,bid_point,updated_at) "
          + "VALUES(?,?,?,?,?) ON CONFLICT(cycle_key,zone_id,guild_id) DO UPDATE SET "
          + "bid_point=excluded.bid_point, updated_at=excluded.updated_at";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, cycleKey);
        ps.setInt(2, zoneId);
        ps.setInt(3, ctx.guildId());
        ps.setInt(4, bidPoint);
        ps.setLong(5, nowMs / 1000L);
        ps.executeUpdate();
      }
      overrides.put("OidGuild", (long) ctx.guildId());
      return SIEGE_RESULT_OK;
    });
    overrides.put("Result", code);
  }

  private static void handleDonateSiegePoint(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    if (characterId <= 0 || body == null || body.length < 4) {
      overrides.put("Result", SIEGE_RESULT_INVALID_PAYLOAD);
      return;
    }
    int amount = readLittleEndianInt(body, 0);
    if (amount <= 0) {
      overrides.put("Result", SIEGE_RESULT_INVALID_PAYLOAD);
      return;
    }
    int code = dao.runAtomic(true, conn -> {
      GuildMemberContext ctx = loadMemberContext(conn, characterId);
      if (ctx == null || ctx.guildId() <= 0 || ctx.novice()) {
        return SIEGE_RESULT_UNAUTHORIZED;
      }
      ensureSchema(conn);
      long nowSec = Instant.now().getEpochSecond();
      upsertGuildDonateStats(conn, ctx.guildId(), amount, nowSec);
      upsertMemberDonateProgress(conn, ctx.guildId(), characterId, amount);
      overrides.put("OidGuild", (long) ctx.guildId());
      return SIEGE_RESULT_OK;
    });
    overrides.put("Result", code);
  }

  private static void upsertGuildDonateStats(
      Connection conn, int guildId, int amount, long nowSec) throws SQLException {
    String sql = "INSERT INTO guild_siege_stats("
        + "guild_id,point,weekly_donate_war_point,weekly_donate_war_point_time) VALUES(?,?,?,?) "
        + "ON CONFLICT(guild_id) DO UPDATE SET "
        + "point=point+excluded.point, "
        + "weekly_donate_war_point=weekly_donate_war_point+excluded.weekly_donate_war_point, "
        + "weekly_donate_war_point_time=excluded.weekly_donate_war_point_time";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, amount);
      ps.setInt(3, amount);
      ps.setLong(4, nowSec);
      ps.executeUpdate();
    }
  }

  private static void upsertMemberDonateProgress(
      Connection conn, int guildId, int characterId, int amount) throws SQLException {
    String sql = "INSERT INTO guild_siege_member_progress("
        + "guild_id,character_id,siege_coin,total_siege_point,weekly_siege_point,weekly_donate_coin) "
        + "VALUES(?,?,?,?,?,?) ON CONFLICT(guild_id,character_id) DO UPDATE SET "
        + "siege_coin=siege_coin+excluded.siege_coin, "
        + "total_siege_point=total_siege_point+excluded.total_siege_point, "
        + "weekly_siege_point=weekly_siege_point+excluded.weekly_siege_point, "
        + "weekly_donate_coin=weekly_donate_coin+excluded.weekly_donate_coin";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, characterId);
      ps.setInt(3, amount);
      ps.setInt(4, amount);
      ps.setInt(5, amount);
      ps.setInt(6, amount);
      ps.executeUpdate();
    }
  }

  private static void handleReceiveSiegeReward(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    int zoneId = parseZoneId(body);
    if (characterId <= 0 || zoneId <= 0) {
      overrides.put("Result", SIEGE_RESULT_INVALID_PAYLOAD);
      return;
    }
    int code = dao.runAtomic(true, conn -> {
      GuildMemberContext ctx = loadMemberContext(conn, characterId);
      if (ctx == null || ctx.guildId() <= 0 || ctx.novice()) {
        return SIEGE_RESULT_UNAUTHORIZED;
      }
      ensureSchema(conn);
      if (!hasAttendedZone(conn, ctx.guildId(), characterId, zoneId)) {
        return SIEGE_RESULT_NOT_ATTENDED;
      }
      long nowMs = System.currentTimeMillis();
      String cycleKey = RaidInstanceService.weekKey(Instant.ofEpochMilli(nowMs));
      String lockSql = "INSERT OR IGNORE INTO guild_siege_reward_claim("
          + "character_id,cycle_key,zone_id,guild_id,claimed_at) VALUES(?,?,?,?,?)";
      try (PreparedStatement lock = conn.prepareStatement(lockSql)) {
        lock.setInt(1, characterId);
        lock.setString(2, cycleKey);
        lock.setInt(3, zoneId);
        lock.setInt(4, ctx.guildId());
        lock.setLong(5, nowMs / 1000L);
        if (lock.executeUpdate() == 0) {
          return SIEGE_RESULT_ALREADY_CLAIMED;
        }
      }
      creditMemberSiegeCoin(conn, ctx.guildId(), characterId, SIEGE_REWARD_COINS);
      overrides.put("OidGuild", (long) ctx.guildId());
      return SIEGE_RESULT_OK;
    });
    overrides.put("Result", code);
  }

  private static void creditMemberSiegeCoin(
      Connection conn, int guildId, int characterId, int coins) throws SQLException {
    String sql = "INSERT INTO guild_siege_member_progress(guild_id,character_id,siege_coin) "
        + "VALUES(?,?,?) ON CONFLICT(guild_id,character_id) DO UPDATE SET "
        + "siege_coin=siege_coin+excluded.siege_coin";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, characterId);
      ps.setInt(3, coins);
      ps.executeUpdate();
    }
  }

  private static void handleBanSiegeSkills(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    String skillList = parseSkillList(body);
    if (characterId <= 0 || skillList.isEmpty()) {
      overrides.put("Result", SIEGE_RESULT_INVALID_PAYLOAD);
      return;
    }
    int code = dao.runAtomic(true, conn -> {
      GuildMemberContext ctx = loadMemberContext(conn, characterId);
      if (!hasSiegeOfficerAuthority(conn, ctx)) {
        return SIEGE_RESULT_UNAUTHORIZED;
      }
      ensureSchema(conn);
      long nowMs = System.currentTimeMillis();
      String cycleKey = RaidInstanceService.weekKey(Instant.ofEpochMilli(nowMs));
      String sql = "INSERT INTO guild_siege_ban_skill(guild_id,cycle_key,skill_list,updated_at) "
          + "VALUES(?,?,?,?) ON CONFLICT(guild_id,cycle_key) DO UPDATE SET "
          + "skill_list=excluded.skill_list, updated_at=excluded.updated_at";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, ctx.guildId());
        ps.setString(2, cycleKey);
        ps.setString(3, skillList);
        ps.setLong(4, nowMs / 1000L);
        ps.executeUpdate();
      }
      overrides.put("OidGuild", (long) ctx.guildId());
      return SIEGE_RESULT_OK;
    });
    overrides.put("Result", code);
  }

  private static void handleGetSiegeEntry(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    int zoneFilter = (body != null && body.length >= 4) ? readLittleEndianInt(body, 0) : 0;
    List<Map.Entry<byte[], byte[]>> red = new ArrayList<>();
    List<Map.Entry<byte[], byte[]>> blue = new ArrayList<>();
    List<Map.Entry<byte[], byte[]>> history = new ArrayList<>();
    float elapsed = 0.0F;
    try (Connection conn = dao.database().open()) {
      GuildMemberContext ctx = characterId > 0 ? loadMemberContext(conn, characterId) : null;
      overrides.put("OidGuild", ctx != null ? (long) ctx.guildId() : 0L);
      long earliestSec = Long.MAX_VALUE;
      if (PvpMatchService.hasTable(conn, "guild_siege_bid")) {
        earliestSec = populateBidTeamsReadOnly(conn, zoneFilter, red, blue, earliestSec);
      }
      if (PvpMatchService.hasTable(conn, "guild_siege_zone")) {
        earliestSec = populateZoneHistoryReadOnly(conn, zoneFilter, history, earliestSec);
      }
      if (earliestSec < Long.MAX_VALUE) {
        long diff = Math.max(0L, Instant.now().getEpochSecond() - earliestSec);
        elapsed = (float) diff;
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read siege entry", failure);
    }
    overrides.put("RedTeamList", P12BinaryWireCodec.ContainerPayload.mapOf(red));
    overrides.put("BlueTeamList", P12BinaryWireCodec.ContainerPayload.mapOf(blue));
    overrides.put("History", P12BinaryWireCodec.ContainerPayload.mapOf(history));
    overrides.put("ElapsedCurrentStepSeconds", elapsed);
  }

  private static long populateBidTeamsReadOnly(
      Connection conn, int zoneFilter, List<Map.Entry<byte[], byte[]>> red,
      List<Map.Entry<byte[], byte[]>> blue, long earliestSec) throws SQLException {
    String cycleKey = RaidInstanceService.weekKey(Instant.now());
    String sql = zoneFilter > 0
        ? "SELECT guild_id, bid_point, updated_at FROM guild_siege_bid "
            + "WHERE cycle_key=? AND zone_id=? ORDER BY bid_point DESC, updated_at ASC LIMIT 2"
        : "SELECT guild_id, bid_point, updated_at FROM guild_siege_bid "
            + "WHERE cycle_key=? ORDER BY bid_point DESC, updated_at ASC LIMIT 2";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, cycleKey);
      if (zoneFilter > 0) {
        ps.setInt(2, zoneFilter);
      }
      int idx = 0;
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          Map.Entry<byte[], byte[]> entry = Map.entry(
              encodeInt32(rs.getInt(1)), encodeInt32(rs.getInt(2)));
          if (idx == 0) {
            red.add(entry);
          } else {
            blue.add(entry);
          }
          long ts = rs.getLong(3);
          if (ts > 0L && ts < earliestSec) {
            earliestSec = ts;
          }
          idx++;
        }
      }
    }
    return earliestSec;
  }

  private static long populateZoneHistoryReadOnly(
      Connection conn, int zoneFilter, List<Map.Entry<byte[], byte[]>> history, long earliestSec)
      throws SQLException {
    String sql = zoneFilter > 0
        ? "SELECT zone_id, owner_guild_id, occupied_at FROM guild_siege_zone WHERE zone_id=?"
        : "SELECT zone_id, owner_guild_id, occupied_at FROM guild_siege_zone ORDER BY zone_id ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      if (zoneFilter > 0) {
        ps.setInt(1, zoneFilter);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          history.add(Map.entry(encodeInt32(rs.getInt(1)), encodeInt32(rs.getInt(2))));
          long ts = rs.getLong(3);
          if (ts > 0L && ts < earliestSec) {
            earliestSec = ts;
          }
        }
      }
    }
    return earliestSec;
  }

  public static GuildSiegeSnapshot readGuildSiegeSnapshot(Database database, long guildId) {
    if (database == null || guildId <= 0L) {
      return GuildSiegeSnapshot.EMPTY;
    }
    try (Connection conn = database.open()) {
      long point = 0L;
      long attackWins = 0L;
      long defenceWins = 0L;
      long weeklyDonate = 0L;
      long weeklyDonateTime = 0L;
      if (PvpMatchService.hasTable(conn, "guild_siege_stats")) {
        String sql = "SELECT point, attack_win_count, defence_win_count, "
            + "weekly_donate_war_point, weekly_donate_war_point_time "
            + "FROM guild_siege_stats WHERE guild_id=?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
          ps.setLong(1, guildId);
          try (ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
              point = rs.getLong(1);
              attackWins = rs.getLong(2);
              defenceWins = rs.getLong(3);
              weeklyDonate = rs.getLong(4);
              weeklyDonateTime = rs.getLong(5);
            }
          }
        }
      }
      List<String> zones = readOccupiedZonesReadOnly(conn, guildId);
      return new GuildSiegeSnapshot(
          point, attackWins, defenceWins, weeklyDonate, weeklyDonateTime, zones);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read guild siege snapshot", failure);
    }
  }

  private static List<String> readOccupiedZonesReadOnly(Connection conn, long guildId)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_siege_zone")) {
      return List.of();
    }
    List<String> zones = new ArrayList<>();
    String sql = "SELECT zone_id FROM guild_siege_zone "
        + "WHERE owner_guild_id=? AND state='OCCUPIED' ORDER BY zone_id ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          zones.add(String.valueOf(rs.getInt(1)));
        }
      }
    }
    return List.copyOf(zones);
  }

  public static MemberSiegeSnapshot readMemberSiegeSnapshot(
      Database database, long guildId, long characterId) {
    if (database == null || guildId <= 0L || characterId <= 0L) {
      return MemberSiegeSnapshot.EMPTY;
    }
    try (Connection conn = database.open()) {
      long siegeCoin = 0L;
      long totalPoint = 0L;
      long weeklyPoint = 0L;
      long weeklyDonate = 0L;
      List<SiegeZoneTime> attended = List.of();
      if (PvpMatchService.hasTable(conn, "guild_siege_member_progress")) {
        String sql = "SELECT siege_coin, total_siege_point, weekly_siege_point, "
            + "weekly_donate_coin, attended_zones FROM guild_siege_member_progress "
            + "WHERE guild_id=? AND character_id=?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
          ps.setLong(1, guildId);
          ps.setLong(2, characterId);
          try (ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
              siegeCoin = rs.getLong(1);
              totalPoint = rs.getLong(2);
              weeklyPoint = rs.getLong(3);
              weeklyDonate = rs.getLong(4);
              attended = parseAttendedZones(rs.getString(5));
            }
          }
        }
      }
      List<SiegeZoneTime> claimed = readRewardClaimsReadOnly(conn, guildId, characterId);
      return new MemberSiegeSnapshot(
          siegeCoin, totalPoint, weeklyPoint, weeklyDonate, attended, claimed);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read member siege snapshot", failure);
    }
  }

  private static List<SiegeZoneTime> readRewardClaimsReadOnly(
      Connection conn, long guildId, long characterId) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_siege_reward_claim")) {
      return List.of();
    }
    List<SiegeZoneTime> claims = new ArrayList<>();
    String sql = "SELECT zone_id, MAX(claimed_at) FROM guild_siege_reward_claim "
        + "WHERE guild_id=? AND character_id=? GROUP BY zone_id ORDER BY zone_id ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, guildId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          claims.add(new SiegeZoneTime(rs.getInt(1), rs.getLong(2)));
        }
      }
    }
    return List.copyOf(claims);
  }

  private static GuildMemberContext loadMemberContext(Connection conn, int characterId)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_member")
        || !PvpMatchService.hasTable(conn, "game_guild")) {
      return null;
    }
    String sql = "SELECT gm.guild_id, g.guild_id, gm.grade, g.level, g.novice "
        + "FROM guild_member gm INNER JOIN game_guild g ON g.id = gm.guild_id "
        + "WHERE gm.character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new GuildMemberContext(
            rs.getInt(1), rs.getString(2), rs.getString(3), rs.getInt(4), rs.getInt(5) != 0);
      }
    }
  }

  private static boolean hasSiegeOfficerAuthority(Connection conn, GuildMemberContext ctx)
      throws SQLException {
    if (ctx == null || ctx.guildId() <= 0 || ctx.novice()) {
      return false;
    }
    int minLevel = resolveMinSiegeGuildLevel(conn);
    if (ctx.guildLevel() < minLevel) {
      return false;
    }
    if ("MASTER".equalsIgnoreCase(ctx.grade())) {
      return true;
    }
    if (!"MANAGER".equalsIgnoreCase(ctx.grade())) {
      return false;
    }
    return hasManagerSiegeAuthorityBit(conn, ctx.guildId());
  }

  private static int resolveMinSiegeGuildLevel(Connection conn) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_rule")) {
      return MIN_SIEGE_GUILD_LEVEL;
    }
    String sql = "SELECT value FROM guild_rule WHERE key='SiegeMinGuildLevel'";
    try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
      if (rs.next()) {
        try {
          return Math.max(1, Integer.parseInt(rs.getString(1).trim()));
        } catch (NumberFormatException ignored) {
          return MIN_SIEGE_GUILD_LEVEL;
        }
      }
    }
    return MIN_SIEGE_GUILD_LEVEL;
  }

  private static boolean hasManagerSiegeAuthorityBit(Connection conn, int guildId)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_management_authority")) {
      return true;
    }
    String sql = "SELECT authority_mask FROM guild_management_authority WHERE guild_id=? AND grade='MANAGER'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return true;
        }
        return (rs.getInt(1) & 1) != 0;
      }
    }
  }

  private static String readAttendedZonesRaw(Connection conn, int guildId, int characterId)
      throws SQLException {
    String sql = "SELECT attended_zones FROM guild_siege_member_progress "
        + "WHERE guild_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getString(1) != null ? rs.getString(1) : "";
      }
    }
  }

  private static boolean hasAttendedZone(
      Connection conn, int guildId, int characterId, int zoneId) throws SQLException {
    List<SiegeZoneTime> attended = parseAttendedZones(readAttendedZonesRaw(conn, guildId, characterId));
    for (SiegeZoneTime entry : attended) {
      if (entry.zoneId() == zoneId) {
        return true;
      }
    }
    return false;
  }

  private static String mergeAttendedZone(String raw, int zoneId, long epochSec) {
    Map<Integer, Long> merged = new LinkedHashMap<>();
    for (SiegeZoneTime entry : parseAttendedZones(raw)) {
      merged.put(entry.zoneId(), entry.timestampSec());
    }
    merged.put(zoneId, epochSec);
    StringBuilder sb = new StringBuilder();
    for (Map.Entry<Integer, Long> e : merged.entrySet()) {
      if (!sb.isEmpty()) {
        sb.append(',');
      }
      sb.append(e.getKey()).append(':').append(e.getValue());
    }
    return sb.toString();
  }

  private static List<SiegeZoneTime> parseAttendedZones(String raw) {
    if (raw == null || raw.isBlank()) {
      return List.of();
    }
    List<SiegeZoneTime> result = new ArrayList<>();
    for (String token : raw.split(",")) {
      String trimmed = token.trim();
      if (trimmed.isEmpty()) {
        continue;
      }
      String[] parts = trimmed.split(":", 2);
      try {
        int zoneId = Integer.parseInt(parts[0].trim());
        long ts = parts.length == 2 ? Long.parseLong(parts[1].trim()) : 0L;
        if (zoneId > 0) {
          result.add(new SiegeZoneTime(zoneId, Math.max(0L, ts)));
        }
      } catch (NumberFormatException ignored) {
        // Skip malformed zone tokens
      }
    }
    return List.copyOf(result);
  }

  private static int parseZoneId(byte[] body) {
    if (body == null || body.length < 4) {
      return -1;
    }
    String wide = tryDecodeExactWideString(body);
    if (!wide.isEmpty()) {
      try {
        int parsed = Integer.parseInt(wide.trim());
        return parsed > 0 ? parsed : -1;
      } catch (NumberFormatException ignored) {
        return -1;
      }
    }
    int raw = readLittleEndianInt(body, 0);
    return raw > 0 ? raw : -1;
  }

  private static String parseSkillList(byte[] body) {
    if (body == null || body.length < 4) {
      return "";
    }
    String wide = tryDecodeExactWideString(body);
    if (!wide.isEmpty()) {
      return wide.trim();
    }
    if (body.length % 4 != 0) {
      return "";
    }
    StringBuilder sb = new StringBuilder();
    for (int offset = 0; offset < body.length; offset += 4) {
      int skillId = readLittleEndianInt(body, offset);
      if (skillId <= 0) {
        return "";
      }
      if (!sb.isEmpty()) {
        sb.append(',');
      }
      sb.append(skillId);
    }
    return sb.toString();
  }

  private static String tryDecodeExactWideString(byte[] body) {
    int codeUnits = (body[0] & 0xFF) | ((body[1] & 0xFF) << 8);
    if (codeUnits < 2 || 2 + codeUnits * 2 != body.length) {
      return "";
    }
    if (body[body.length - 1] != 0 || body[body.length - 2] != 0) {
      return "";
    }
    return new String(body, 2, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE);
  }

  private static int readLittleEndianInt(byte[] body, int offset) {
    return (body[offset] & 0xFF)
        | ((body[offset + 1] & 0xFF) << 8)
        | ((body[offset + 2] & 0xFF) << 16)
        | ((body[offset + 3] & 0xFF) << 24);
  }

  private static byte[] encodeInt32(int value) {
    return new PacketWriter().u32(Integer.toUnsignedLong(value)).toByteArray();
  }
}