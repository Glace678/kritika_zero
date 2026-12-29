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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.Packet;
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
        + "updated_at INTEGER NOT NULL)"
  };

  private GuildExpeditionService() {}

  public record MemberShare(int characterId, String playerName, long damageDealt, long diamonds) {}

  public record DiamondSplitResult(
      long runId, long diamondPool, long totalDamage, List<MemberShare> shares) {}

  public record ExpeditionSummary(
      long runId, int guildId, String guildName, int stageHash,
      long bossMaxHp, long bossRemainingHp, String state, boolean settled) {}

  public static boolean supports(int opcode) {
    return SUPPORTED_OPCODES.contains(opcode);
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

  public static DiamondSplitResult settleAndDistributeDiamonds(
      P12WaveStateDao dao, long runId, long diamondPool) {
    if (dao == null || runId <= 0L || diamondPool < 0L) {
      throw new BusinessRejectionException("Invalid diamond split request");
    }
    return dao.runAtomic(true, conn -> settleAtomic(conn, runId, diamondPool));
  }

  private static DiamondSplitResult settleAtomic(Connection conn, long runId, long diamondPool)
      throws SQLException {
    ensureSchema(conn);
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT state, boss_remaining_hp, settled FROM guild_expedition_run WHERE run_id=?")) {
      ps.setLong(1, runId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("Expedition not found: " + runId);
        }
        String state = rs.getString(1);
        long bossRemainingHp = rs.getLong(2);
        int settled = rs.getInt(3);
        if (settled != 0 || !"BOSS_DEFEATED".equals(state) || bossRemainingHp != 0L) {
          throw new BusinessRejectionException(
              "Expedition not eligible for settlement: " + runId);
        }
      }
    }
    List<MemberShare> raw = loadRawContributions(conn, runId);
    long totalDamage = raw.stream().mapToLong(MemberShare::damageDealt).sum();
    if (raw.isEmpty() || totalDamage <= 0L) {
      throw new BusinessRejectionException("No damage contributors to split diamonds");
    }
    List<MemberShare> shares = computeHamiltonSplit(raw, totalDamage, diamondPool);
    long now = System.currentTimeMillis();
    for (MemberShare share : shares) {
      try (PreparedStatement up = conn.prepareStatement(
          "UPDATE guild_expedition_contrib SET diamonds_awarded=?, updated_at=? WHERE run_id=? AND character_id=?")) {
        up.setLong(1, share.diamonds());
        up.setLong(2, now);
        up.setLong(3, runId);
        up.setInt(4, share.characterId());
        up.executeUpdate();
      }
      creditExpeditionWallet(conn, share.characterId(), share.diamonds(), now);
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

  private static List<MemberShare> loadRawContributions(Connection conn, long runId)
      throws SQLException {
    List<MemberShare> list = new ArrayList<>();
    String sql = "SELECT character_id, player_name, damage_dealt FROM guild_expedition_contrib "
        + "WHERE run_id=? AND damage_dealt>0 ORDER BY character_id ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, runId);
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