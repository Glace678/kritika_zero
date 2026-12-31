/* 【模块职责】装配世界领主 6 条 RankSystem 路由与 0x1ABF 刷新推送的线协议字段。
 * 【上游入口与下游输出】由 WorldBossQueries 委派，读写 WorldBossService 与 WorldBossRewards 真值并填充 P12 overrides。
 * 【线程模型与不变量】无实例时只读零建表；0x7C2B 严格经 WorldBossService.claimReward 原子发奖，绝不返回假成功。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改字段映射或错误码后运行 WorldBossP12RouteRegression 与 PhaseEPvpRaidRegression。
 */

package org.jfzr.world.zenithboss;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class WorldBossRankRoutes {
  static final int OP_INDIV_RANK = 0x0547;
  static final int OP_GUILD_RANK = 0x0806;
  static final int OP_INDIV_MY_RANK = 0x1032;
  static final int OP_DAMAGE_REWARD = 0x7C2B;
  static final int OP_CONTRIBUTION = 0x8C25;
  static final int OP_RESULT = 0xB010;

  static final Set<Integer> RANK_SYSTEM_OPCODES = Set.of(
      OP_INDIV_RANK, OP_GUILD_RANK, OP_INDIV_MY_RANK, OP_DAMAGE_REWARD, OP_CONTRIBUTION, OP_RESULT);

  private static final Logger log = LoggerFactory.getLogger(WorldBossRankRoutes.class);
  private static final long PAGE_SIZE = 10L;
  private static final Object CATALOG_LOCK = new Object();
  private static volatile CatalogSnapshot cachedCatalog;

  private record CatalogSnapshot(Path root, Optional<WorldBossCatalog> catalog) {}

  private record GuildRankSummary(int rank, long totalGuilds, long contribution) {}

  private WorldBossRankRoutes() {}

  static boolean supportsRankSystemOpcode(int opcode) {
    return RANK_SYSTEM_OPCODES.contains(opcode);
  }

  static void handleRefreshWorldBoss(
      P12WaveStateDao dao, int characterId, Session session, Map<String, Object> overrides) {
    if (dao == null || dao.database() == null || overrides == null) {
      return;
    }
    Instant now = Instant.now();
    long cid = Math.max(0L, characterId);
    Packet info = WorldBossQueries.infoPacket(dao.database(), cid, now);
    Packet reward = WorldBossQueries.rewardPacket(dao.database(), cid, now);
    overrides.put("Result", 0);
    overrides.put(WorldBossQueries.PUSH_PACKETS_KEY, List.of(info, reward));
  }

  static void handleRankSystemPacket(
      P12WaveStateDao dao, int characterId, Session session, Packet packet,
      Map<String, Object> overrides) {
    if (dao == null || dao.database() == null || packet == null || overrides == null) {
      return;
    }
    int op = packet.opcode();
    Instant now = Instant.now();
    if (op == OP_DAMAGE_REWARD) {
      handleDamageReward(dao.database(), characterId, now, overrides);
      return;
    }
    if (op == OP_RESULT) {
      handleResult(dao.database(), characterId, now, overrides);
      return;
    }
    if (op == OP_CONTRIBUTION) {
      handleContribution(dao.database(), packet, now, overrides);
      return;
    }
    handleRankPageQuery(dao.database(), characterId, op, packet, now, overrides);
  }

  private static void handleRankPageQuery(
      Database db, int characterId, int op, Packet packet, Instant now,
      Map<String, Object> overrides) {
    try (Connection conn = db.open()) {
      Optional<WorldBossService.BossInstance> opt = WorldBossService.latestInstance(conn, now);
      if (opt.isEmpty()) {
        fillEmptyPage(overrides);
        return;
      }
      long instanceId = opt.get().instanceId();
      long total = op == OP_GUILD_RANK
          ? countContributingGuilds(conn, instanceId)
          : countContributors(conn, instanceId);
      long pageCount = total == 0L ? 0L : (total + PAGE_SIZE - 1L) / PAGE_SIZE;
      long pageIndex = resolvePageIndex(conn, instanceId, characterId, op, packet, total, pageCount);
      overrides.put("Result", 0);
      overrides.put("PageIndex", pageIndex);
      overrides.put("PageCount", pageCount);
      overrides.put("TotalCount", total);
    } catch (SQLException failure) {
      log.warn("WorldBoss rank query failed op=0x{}", Integer.toHexString(op), failure);
      fillEmptyPage(overrides);
      overrides.put("Result", 1);
    }
  }

  private static long resolvePageIndex(
      Connection conn, long instanceId, int characterId, int op, Packet packet,
      long total, long pageCount) throws SQLException {
    if (total == 0L || pageCount == 0L) {
      return 0L;
    }
    if (op == OP_INDIV_MY_RANK) {
      int myRank = WorldBossRewards.contributionRank(conn, instanceId, Math.max(0L, characterId));
      return myRank > 0 ? ((myRank - 1L) / PAGE_SIZE) + 1L : 1L;
    }
    long requested = readLeadingU32(packet);
    if (requested < 1L) {
      return 1L;
    }
    return Math.min(requested, pageCount);
  }

  private static void handleDamageReward(
      Database db, int characterId, Instant now, Map<String, Object> overrides) {
    if (characterId <= 0) {
      overrides.put("Result", 1);
      overrides.put("Hp", 0L);
      return;
    }
    Optional<WorldBossService.BossInstance> opt;
    try (Connection conn = db.open()) {
      opt = WorldBossService.latestInstance(conn, now);
    } catch (SQLException failure) {
      log.warn("WorldBoss reward instance lookup failed char={}", characterId, failure);
      overrides.put("Result", 6);
      overrides.put("Hp", 0L);
      return;
    }
    if (opt.isEmpty()) {
      overrides.put("Result", 1);
      overrides.put("Hp", 0L);
      return;
    }
    WorldBossService.BossInstance inst = opt.get();
    long clampedHp = Math.min(inst.currentHp(), 0xFFFF_FFFFL);
    overrides.put("Hp", clampedHp);
    WorldBossCatalog catalog = loadConfiguredCatalog().orElse(null);
    if (catalog == null || !catalog.enabled()) {
      overrides.put("Result", WorldBossQueries.ERR_CATALOG_UNAVAILABLE);
      return;
    }
    try {
      WorldBossService.RewardClaimResult res =
          WorldBossService.claimReward(db, inst.instanceId(), characterId, catalog, now);
      overrides.put("Result", mapClaimResultCode(res));
    } catch (SQLException | IllegalArgumentException failure) {
      log.warn("WorldBoss reward claim failed char={} inst={}", characterId, inst.instanceId(), failure);
      overrides.put("Result", 6);
    }
  }

  private static int mapClaimResultCode(WorldBossService.RewardClaimResult res) {
    if (res.claimed()) {
      return 0;
    }
    if (res.alreadyClaimed() || "already_claimed".equals(res.reason())) {
      return 2;
    }
    if ("not_finished".equals(res.reason())) {
      return 3;
    }
    if ("no_contribution".equals(res.reason())) {
      return 4;
    }
    if ("inventory_full".equals(res.reason())) {
      return 5;
    }
    if ("catalog_unavailable".equals(res.reason())) {
      return WorldBossQueries.ERR_CATALOG_UNAVAILABLE;
    }
    return 1;
  }

  private static void handleContribution(
      Database db, Packet packet, Instant now, Map<String, Object> overrides) {
    int type = (int) readLeadingU32(packet);
    overrides.put("Type", type);
    try (Connection conn = db.open()) {
      WorldBossService.latestInstance(conn, now);
    } catch (SQLException failure) {
      log.warn("WorldBoss contribution query failed", failure);
    }
  }

  private static void handleResult(
      Database db, int characterId, Instant now, Map<String, Object> overrides) {
    fillEmptyResult(overrides);
    try (Connection conn = db.open()) {
      Optional<WorldBossService.BossInstance> opt = WorldBossService.latestInstance(conn, now);
      if (opt.isEmpty()) {
        return;
      }
      WorldBossService.BossInstance inst = opt.get();
      long hpPercent = inst.maxHp() > 0L
          ? Math.min(100L, Math.max(0L, (inst.currentHp() * 100L) / inst.maxHp()))
          : 0L;
      long updateEpoch = inst.killedAtEpoch() > 0L ? inst.killedAtEpoch() : inst.windowEndEpoch();
      overrides.put("Index", (long) inst.bossIndex());
      overrides.put("Level", (long) inst.bossLevel());
      overrides.put("HpPercent", hpPercent);
      overrides.put("PlayerName", inst.finishPlayerName() == null ? "" : inst.finishPlayerName());
      overrides.put("ClassType", inst.finishClassType());
      overrides.put("IsOvercome", "KILLED".equals(inst.status()));
      overrides.put("UpdateTime", WorldBossQueries.toDotNetTicks(updateEpoch));
      populateResultRankings(conn, inst.instanceId(), Math.max(0L, characterId), overrides);
    } catch (SQLException failure) {
      log.warn("WorldBoss result query failed char={}", characterId, failure);
    }
  }

  private static void populateResultRankings(
      Connection conn, long instanceId, long characterId, Map<String, Object> overrides)
      throws SQLException {
    int indivRank = WorldBossRewards.contributionRank(conn, instanceId, characterId);
    long indivTotal = countContributors(conn, instanceId);
    long indivDamage = WorldBossService.playerDamage(conn, instanceId, characterId);
    overrides.put("Rank_10", (long) indivRank);
    overrides.put("TotalRank_11", indivTotal);
    overrides.put("Contribute_12", indivDamage);

    GuildRankSummary guild = queryGuildRankSummary(conn, instanceId, characterId);
    overrides.put("Rank_14", (long) guild.rank());
    overrides.put("TotalRank_15", guild.totalGuilds());
    overrides.put("Contribute_16", guild.contribution());
  }

  private static GuildRankSummary queryGuildRankSummary(
      Connection conn, long instanceId, long characterId) throws SQLException {
    long totalGuilds = countContributingGuilds(conn, instanceId);
    if (totalGuilds == 0L || characterId <= 0L) {
      return new GuildRankSummary(0, totalGuilds, 0L);
    }
    long guildId = resolvePlayerGuildId(conn, instanceId, characterId);
    if (guildId <= 0L) {
      return new GuildRankSummary(0, totalGuilds, 0L);
    }
    String sql = "SELECT guild_id, SUM(total_damage) AS guild_dmg "
        + "FROM wb_damage_log WHERE instance_id=? AND guild_id>0 AND total_damage>0 "
        + "GROUP BY guild_id ORDER BY guild_dmg DESC, MIN(updated_at) ASC, guild_id ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        int rank = 1;
        while (rs.next()) {
          if (rs.getLong(1) == guildId) {
            return new GuildRankSummary(rank, totalGuilds, rs.getLong(2));
          }
          rank++;
        }
      }
    }
    return new GuildRankSummary(0, totalGuilds, 0L);
  }

  private static long resolvePlayerGuildId(Connection conn, long instanceId, long characterId)
      throws SQLException {
    String sql = "SELECT guild_id FROM wb_damage_log WHERE instance_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next() && rs.getLong(1) > 0L) {
          return rs.getLong(1);
        }
      }
    }
    if (!hasTable(conn, "guild_member")) {
      return 0L;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT guild_id FROM guild_member WHERE character_id=? LIMIT 1")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Math.max(0L, rs.getLong(1)) : 0L;
      }
    }
  }

  private static long countContributors(Connection conn, long instanceId) throws SQLException {
    String sql = "SELECT COUNT(*) FROM wb_damage_log WHERE instance_id=? AND total_damage>0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long countContributingGuilds(Connection conn, long instanceId)
      throws SQLException {
    String sql = "SELECT COUNT(DISTINCT guild_id) FROM wb_damage_log "
        + "WHERE instance_id=? AND guild_id>0 AND total_damage>0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static boolean hasTable(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) > 0;
      }
    }
  }

  public static Optional<WorldBossCatalog> loadConfiguredCatalog() {
    Optional<Path> rootOpt = resolveResourceRoot();
    if (rootOpt.isEmpty()) {
      log.warn("WorldBoss catalog unavailable: resource root is not configured");
      return Optional.empty();
    }
    Path normalized = rootOpt.get();
    Optional<WorldBossCatalog> cached = cachedCatalog;
    if (normalized.equals(cachedCatalogRoot) && cached.isPresent()) {
      return cached;
    }
    synchronized (CATALOG_LOCK) {
      if (normalized.equals(cachedCatalogRoot) && cachedCatalog.isPresent()) {
        return cachedCatalog;
      }
      Optional<WorldBossCatalog> loaded = loadCatalogFromRoot(normalized);
      if (loaded.isPresent() && loaded.get().enabled()) {
        cachedCatalogRoot = normalized;
        cachedCatalog = loaded;
      } else if (normalized.equals(cachedCatalogRoot)) {
        cachedCatalogRoot = null;
        cachedCatalog = Optional.empty();
      }
      return loaded;
    }
  }

  private static Optional<Path> resolveResourceRoot() {
    String raw = System.getProperty("jfzr.resourceRoot");
    if (raw == null || raw.isBlank()) {
      raw = System.getProperty("jfzr.resource.root");
    }
    if (raw == null || raw.isBlank()) {
      try {
        raw = ServerConfig.load().effectiveResourceRoot();
      } catch (RuntimeException failure) {
        log.warn("WorldBoss resource root resolution failed: {}", failure.getMessage());
        return Optional.empty();
      }
    }
    if (raw == null || raw.isBlank()) {
      return Optional.empty();
    }
    try {
      return Optional.of(Path.of(raw).toAbsolutePath().normalize());
    } catch (InvalidPathException failure) {
      log.warn("WorldBoss resource root path invalid ({}): {}", raw, failure.getMessage());
      return Optional.empty();
    }
  }

  private static Optional<WorldBossCatalog> loadCatalogFromRoot(Path normalized) {
    try {
      Optional<WorldBossCatalog> loaded = WorldBossCatalog.load(normalized);
      if (loaded.isEmpty()) {
        log.warn("WorldBoss catalog missing at {}", normalized);
      }
      return loaded;
    } catch (IllegalArgumentException invalid) {
      log.warn("WorldBoss catalog unavailable at {}: {}", normalized, invalid.getMessage());
      return Optional.empty();
    }
  }

  private static long readLeadingU32(Packet packet) {
    byte[] body = packet == null ? null : packet.body();
    if (body == null || body.length < 4) {
      return 0L;
    }
    return Integer.toUnsignedLong(ByteBuffer.wrap(body, 0, 4).order(ByteOrder.LITTLE_ENDIAN).getInt());
  }

  private static void fillEmptyPage(Map<String, Object> overrides) {
    overrides.put("Result", 0);
    overrides.put("PageIndex", 0L);
    overrides.put("PageCount", 0L);
    overrides.put("TotalCount", 0L);
  }

  private static void fillEmptyResult(Map<String, Object> overrides) {
    overrides.put("Index", 0L);
    overrides.put("Level", 0L);
    overrides.put("HpPercent", 0L);
    overrides.put("PlayerName", "");
    overrides.put("ClassType", 0);
    overrides.put("IsOvercome", false);
    overrides.put("UpdateTime", 0L);
    overrides.put("Rank_10", 0L);
    overrides.put("TotalRank_11", 0L);
    overrides.put("Contribute_12", 0L);
    overrides.put("Rank_14", 0L);
    overrides.put("TotalRank_15", 0L);
    overrides.put("Contribute_16", 0L);
  }
}
