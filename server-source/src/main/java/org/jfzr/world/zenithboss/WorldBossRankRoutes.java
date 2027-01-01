/* 【模块职责】装配世界领主 6 条 RankSystem 协议的权威线协议字段、非空榜单容器与原子发奖错误码映射。
 * 【上游入口与下游输出】由 WorldBossQueries 统一委派；读写 WorldBossService 与 WorldBossRewards 真值并填充 P12 overrides。
 * 【线程模型与不变量】查询路径无状态只读且空库零建表；0x7C2B 严格经 WorldBossService.claimReward 原子发奖，绝不返回假成功。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改字段、容器布局或错误码后运行 WorldBossP12RouteRegression 与 WorldBossRefreshAndRankRegression。
 */

package org.jfzr.world.zenithboss;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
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
  static final int INDIV_RANK_ELEM_TYPE16 =
      OpcodeHash.hash16("Apple::WorldBossIndividualRankInfo");
  static final int GUILD_RANK_ELEM_TYPE16 =
      OpcodeHash.hash16("Apple::WorldBossGuildRankInfo");

  private static final Logger log = LoggerFactory.getLogger(WorldBossRankRoutes.class);
  private static final int DEFAULT_PAGE_SIZE = 10;
  private static final int MAX_PAGE_SIZE = 100;
  private static final Object CATALOG_LOCK = new Object();
  private static volatile CatalogSnapshot cachedCatalog;

  private record CatalogSnapshot(
      Path root, FileTime lastModified, long size, WorldBossCatalog catalog) {}
  private record GuildRankSummary(int rank, long totalGuilds, long contribution) {}

  private WorldBossRankRoutes() {}

  static void handleRankSystemPacket(
      P12WaveStateDao dao, int characterId, Session session, Packet packet,
      Map<String, Object> overrides, WorldBossCatalog catalog, Instant now,
      boolean requireCatalog) {
    if (dao == null || dao.database() == null || packet == null || overrides == null) {
      return;
    }
    Instant clock = now == null ? Instant.now() : now;
    int op = packet.opcode();
    if (op == WorldBossQueries.OP_WB_INDIV_RANK) {
      fillIndividualRankPage(dao.database(), packet, overrides, clock);
    } else if (op == WorldBossQueries.OP_WB_GUILD_RANK) {
      fillGuildRankPage(dao.database(), packet, overrides, clock);
    } else if (op == WorldBossQueries.OP_WB_INDIV_MY) {
      fillIndividualMyRank(dao.database(), characterId, packet, overrides, clock);
    } else if (op == WorldBossQueries.OP_WB_DMG_REWARD) {
      fillDamageRewardClaim(
          dao.database(), characterId, overrides, catalog, clock, requireCatalog);
    } else if (op == WorldBossQueries.OP_WB_CONTRIB) {
      fillContributionList(dao.database(), packet, overrides, clock);
    } else if (op == WorldBossQueries.OP_WB_RESULT) {
      fillWorldBossResult(dao.database(), characterId, overrides, clock);
    }
  }

  private static void fillIndividualRankPage(
      Database db, Packet packet, Map<String, Object> overrides, Instant now) {
    putEmptyPage(overrides);
    int reqPage = Math.max(1, parseU32(packet, 0, 1));
    int pageSize = clampPageSize(parseU32(packet, 4, DEFAULT_PAGE_SIZE));
    try (Connection conn = db.open()) {
      Optional<WorldBossService.BossInstance> opt = WorldBossService.latestInstance(conn, now);
      if (opt.isEmpty()) {
        return;
      }
      long instanceId = opt.get().instanceId();
      long total = WorldBossService.contributorCount(conn, instanceId);
      long pageCount = pageCountFor(total, pageSize);
      if (pageCount == 0L) {
        return;
      }
      int effectivePage = (int) Math.min(reqPage, pageCount);
      var page = WorldBossService.leaderboardPage(conn, instanceId, effectivePage, pageSize);
      putPageOverrides(overrides, effectivePage, pageCount, total,
          encodeIndividualRanks(page.items()));
    } catch (SQLException failure) {
      log.warn("WorldBoss individual rank failed", failure);
      overrides.put("Result", WorldBossQueries.ERR_INTERNAL);
    }
  }

  private static void fillGuildRankPage(
      Database db, Packet packet, Map<String, Object> overrides, Instant now) {
    putEmptyPage(overrides);
    int reqPage = Math.max(1, parseU32(packet, 0, 1));
    int pageSize = clampPageSize(parseU32(packet, 4, DEFAULT_PAGE_SIZE));
    try (Connection conn = db.open()) {
      Optional<WorldBossService.BossInstance> opt = WorldBossService.latestInstance(conn, now);
      if (opt.isEmpty()) {
        return;
      }
      long instanceId = opt.get().instanceId();
      long total = WorldBossService.guildCount(conn, instanceId);
      long pageCount = pageCountFor(total, pageSize);
      if (pageCount == 0L) {
        return;
      }
      int effectivePage = (int) Math.min(reqPage, pageCount);
      var page = WorldBossService.guildLeaderboardPage(conn, instanceId, effectivePage, pageSize);
      putPageOverrides(overrides, effectivePage, pageCount, total, encodeGuildRanks(page.items()));
    } catch (SQLException failure) {
      log.warn("WorldBoss guild rank failed", failure);
      overrides.put("Result", WorldBossQueries.ERR_INTERNAL);
    }
  }

  private static void fillIndividualMyRank(
      Database db, int characterId, Packet packet, Map<String, Object> overrides, Instant now) {
    putEmptyPage(overrides);
    int pageSize = clampPageSize(parseU32(packet, 4, DEFAULT_PAGE_SIZE));
    try (Connection conn = db.open()) {
      Optional<WorldBossService.BossInstance> opt = WorldBossService.latestInstance(conn, now);
      if (opt.isEmpty()) {
        return;
      }
      long instanceId = opt.get().instanceId();
      long total = WorldBossService.contributorCount(conn, instanceId);
      long pageCount = pageCountFor(total, pageSize);
      int myRank = WorldBossRewards.contributionRank(conn, instanceId, Math.max(0L, characterId));
      long pageIndex = (myRank <= 0 || pageCount == 0L) ? 0L : ((myRank - 1L) / pageSize) + 1L;
      ContainerPayload ranks = ContainerPayload.arrayOf(List.of(), 0);
      if (pageIndex > 0L) {
        var page = WorldBossService.leaderboardPage(conn, instanceId, (int) pageIndex, pageSize);
        ranks = encodeIndividualRanks(page.items());
      }
      putPageOverrides(overrides, pageIndex, pageCount, total, ranks);
    } catch (SQLException failure) {
      log.warn("WorldBoss my rank failed", failure);
      overrides.put("Result", WorldBossQueries.ERR_INTERNAL);
    }
  }

  private static void fillDamageRewardClaim(
      Database db, int characterId, Map<String, Object> overrides,
      WorldBossCatalog catalog, Instant now, boolean requireCatalog) {
    if (characterId <= 0) {
      putClaimResult(overrides, WorldBossQueries.ERR_INVALID_CHARACTER, 0L);
      return;
    }
    if (requireCatalog && (catalog == null || !catalog.enabled())) {
      putClaimResult(overrides, WorldBossQueries.ERR_CATALOG_UNAVAILABLE, 0L);
      return;
    }
    if (catalog != null && !catalog.enabled()) {
      putClaimResult(overrides, WorldBossQueries.ERR_CATALOG_UNAVAILABLE, 0L);
      return;
    }
    try {
      executeDamageRewardClaim(db, characterId, overrides, catalog, now);
    } catch (SQLException | IllegalArgumentException failure) {
      log.warn("WorldBoss reward claim failed char={}", characterId, failure);
      putClaimResult(overrides, WorldBossQueries.ERR_INTERNAL, 0L);
    }
  }

  private static void executeDamageRewardClaim(
      Database db, int characterId, Map<String, Object> overrides,
      WorldBossCatalog catalog, Instant now) throws SQLException {
    Optional<WorldBossService.BossInstance> opt;
    boolean superseded = false;
    boolean hasLatestDamage = false;
    try (Connection conn = db.open()) {
      opt = WorldBossService.latestInstance(conn, now);
      if (opt.isPresent()) {
        long id = opt.get().instanceId();
        hasLatestDamage = WorldBossService.playerDamage(conn, id, characterId) > 0L;
        superseded = WorldBossService.hasSupersededUnclaimedContribution(
            conn, id, characterId, now);
      }
    }
    if (opt.isEmpty()) {
      putClaimResult(overrides, WorldBossQueries.ERR_NOT_FOUND, 0L);
      return;
    }
    WorldBossService.BossInstance inst = opt.get();
    long clampedHp = Math.min(inst.currentHp(), 0xFFFF_FFFFL);
    overrides.put("Hp", clampedHp);
    WorldBossCatalog activeCatalog = catalog != null ? catalog : loadConfiguredCatalog().orElse(null);
    if (activeCatalog == null || !activeCatalog.enabled()) {
      overrides.put("Result", WorldBossQueries.ERR_CATALOG_UNAVAILABLE);
      return;
    }
    try {
      WorldBossService.RewardClaimResult res =
          WorldBossService.claimReward(db, inst.instanceId(), characterId, activeCatalog, now);
      if (res.claimed()) {
        putClaimResult(overrides, WorldBossQueries.RESULT_OK, clampedHp);
      } else if ("no_contribution".equals(res.reason()) && superseded) {
        putClaimResult(overrides, WorldBossQueries.ERR_WINDOW_SUPERSEDED, clampedHp);
      } else {
        putClaimResult(overrides, mapClaimResultCode(res), clampedHp);
      }
    } catch (SQLException | IllegalArgumentException failure) {
      log.warn("WorldBoss reward claim failed char={} inst={}", characterId, inst.instanceId(), failure);
      putClaimResult(overrides, WorldBossQueries.ERR_INTERNAL, clampedHp);
    }
  }

  private static int mapClaimResultCode(WorldBossService.RewardClaimResult res) {
    if (res.claimed()) {
      return WorldBossQueries.RESULT_OK;
    }
    return mapClaimErrorCode(res.reason());
  }

  private static void fillContributionList(
      Database db, Packet packet, Map<String, Object> overrides, Instant now) {
    int type = parseU32(packet, 0, 0);
    overrides.put("Type", type);
    overrides.put("PlayerRank", ContainerPayload.arrayOf(List.of(), 0));
    overrides.put("GuildRank", ContainerPayload.arrayOf(List.of(), 0));
    try (Connection conn = db.open()) {
      Optional<WorldBossService.BossInstance> opt = WorldBossService.latestInstance(conn, now);
      if (opt.isEmpty()) {
        return;
      }
      long instanceId = opt.get().instanceId();
      if (type != 2) {
        var players = WorldBossService.leaderboard(conn, instanceId, MAX_PAGE_SIZE);
        overrides.put("PlayerRank", encodeIndividualRanks(players));
      }
      if (type != 1) {
        var guilds = WorldBossService.guildLeaderboard(conn, instanceId, MAX_PAGE_SIZE);
        overrides.put("GuildRank", encodeGuildRanks(guilds));
      }
    } catch (SQLException failure) {
      log.warn("WorldBoss contribution query failed", failure);
    }
  }

  private static void fillWorldBossResult(
      Database db, int characterId, Map<String, Object> overrides, Instant now) {
    putEmptyResultOverrides(overrides);
    try (Connection conn = db.open()) {
      Optional<WorldBossService.BossInstance> opt = WorldBossService.latestInstance(conn, now);
      if (opt.isEmpty()) {
        return;
      }
      WorldBossService.BossInstance inst = opt.get();
      long instanceId = inst.instanceId();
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
      overrides.put("Rank_10", (long) WorldBossRewards.contributionRank(conn, instanceId, characterId));
      overrides.put("TotalRank_11", WorldBossService.contributorCount(conn, instanceId));
      overrides.put("Contribute_12", WorldBossService.playerDamage(conn, instanceId, characterId));
      long guildId = WorldBossService.playerGuildId(conn, instanceId, characterId);
      WorldBossService.GuildDamageEntry guildRank =
          WorldBossService.guildRankFor(conn, instanceId, guildId);
      overrides.put("Rank_14", guildRank == null ? 0L : (long) guildRank.rank());
      overrides.put("TotalRank_15", WorldBossService.guildCount(conn, instanceId));
      overrides.put("Contribute_16", guildRank == null ? 0L : guildRank.totalDamage());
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
    BasicFileAttributes attrs = readCatalogFileAttrs(normalized);
    CatalogSnapshot snapshot = cachedCatalog;
    if (attrs != null && matchesSnapshot(snapshot, normalized, attrs)) {
      return Optional.of(snapshot.catalog());
    }
    synchronized (CATALOG_LOCK) {
      BasicFileAttributes lockedAttrs = readCatalogFileAttrs(normalized);
      snapshot = cachedCatalog;
      if (lockedAttrs != null && matchesSnapshot(snapshot, normalized, lockedAttrs)) {
        return Optional.of(snapshot.catalog());
      }
      if (lockedAttrs == null) {
        cachedCatalog = null;
        return loadCatalogFromRoot(normalized);
      }
      Optional<WorldBossCatalog> loaded = loadCatalogFromRoot(normalized);
      BasicFileAttributes postAttrs = readCatalogFileAttrs(normalized);
      if (loaded.isPresent()
          && loaded.get().enabled()
          && postAttrs != null
          && postAttrs.lastModifiedTime().equals(lockedAttrs.lastModifiedTime())
          && postAttrs.size() == lockedAttrs.size()) {
        cachedCatalog = new CatalogSnapshot(
            normalized, postAttrs.lastModifiedTime(), postAttrs.size(), loaded.get());
      } else {
        cachedCatalog = null;
      }
      return loaded;
    }
  }

  private static BasicFileAttributes readCatalogFileAttrs(Path root) {
    Path source = root.resolve(WorldBossCatalog.FILE);
    try {
      BasicFileAttributes attrs = Files.readAttributes(
          source, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
      return attrs.isRegularFile() ? attrs : null;
    } catch (IOException failure) {
      return null;
    }
  }

  private static boolean matchesSnapshot(
      CatalogSnapshot snapshot, Path normalized, BasicFileAttributes attrs) {
    return snapshot != null
        && normalized.equals(snapshot.root())
        && attrs.lastModifiedTime().equals(snapshot.lastModified())
        && attrs.size() == snapshot.size();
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
    return Integer.toUnsignedLong(ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN).getInt(0));
  }

  static ContainerPayload encodeIndividualRanks(List<WorldBossService.DamageEntry> rows) {
    List<byte[]> items = new ArrayList<>(rows.size());
    for (WorldBossService.DamageEntry row : rows) {
      if (row.totalDamage() <= 0L) {
        continue;
      }
      String name = row.playerName() == null ? "" : row.playerName();
      items.add(new PacketWriter()
          .u32(row.rank())
          .u64(row.characterId())
          .bytes(RoleListBuilder.wstr(name))
          .u32(row.classType())
          .u64(row.totalDamage())
          .u64(row.guildId())
          .toByteArray());
    }
    return items.isEmpty()
        ? ContainerPayload.arrayOf(List.of(), 0)
        : ContainerPayload.arrayOf(items, INDIV_RANK_ELEM_TYPE16);
  }

  static ContainerPayload encodeGuildRanks(List<WorldBossService.GuildDamageEntry> rows) {
    List<byte[]> items = new ArrayList<>(rows.size());
    for (WorldBossService.GuildDamageEntry row : rows) {
      if (row.totalDamage() <= 0L || row.guildId() <= 0L) {
        continue;
      }
      items.add(new PacketWriter()
          .u32(row.rank())
          .u64(row.guildId())
          .bytes(RoleListBuilder.wstr(""))
          .u32(0)
          .u64(row.totalDamage())
          .u32(row.memberCount())
          .toByteArray());
    }
    return items.isEmpty()
        ? ContainerPayload.arrayOf(List.of(), 0)
        : ContainerPayload.arrayOf(items, GUILD_RANK_ELEM_TYPE16);
  }

  static int mapClaimErrorCode(String reason) {
    if (reason == null) {
      return WorldBossQueries.ERR_INTERNAL;
    }
    return switch (reason) {
      case "invalid_character" -> WorldBossQueries.ERR_INVALID_CHARACTER;
      case "not_found" -> WorldBossQueries.ERR_NOT_FOUND;
      case "not_finished" -> WorldBossQueries.ERR_NOT_FINISHED;
      case "no_contribution" -> WorldBossQueries.ERR_NO_CONTRIBUTION;
      case "already_claimed" -> WorldBossQueries.ERR_ALREADY_CLAIMED;
      case "inventory_full" -> WorldBossQueries.ERR_INVENTORY_FULL;
      case "window_superseded" -> WorldBossQueries.ERR_WINDOW_SUPERSEDED;
      default -> WorldBossQueries.ERR_INTERNAL;
    };
  }

  private static void putEmptyPage(Map<String, Object> overrides) {
    putPageOverrides(overrides, 0L, 0L, 0L, ContainerPayload.arrayOf(List.of(), 0));
  }

  private static void putPageOverrides(
      Map<String, Object> overrides, long pageIndex, long pageCount,
      long total, ContainerPayload ranks) {
    overrides.put("Result", WorldBossQueries.RESULT_OK);
    overrides.put("PageIndex", pageIndex);
    overrides.put("PageCount", pageCount);
    overrides.put("TotalCount", total);
    overrides.put("Ranks", ranks);
  }

  private static void putClaimResult(Map<String, Object> overrides, int result, long hp) {
    overrides.put("Result", result);
    overrides.put("Hp", hp);
  }

  private static void putEmptyResultOverrides(Map<String, Object> overrides) {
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

  private static int parseU32(Packet packet, int offset, int fallback) {
    byte[] body = packet == null ? null : packet.body();
    if (body == null || body.length < offset + 4) {
      return fallback;
    }
    PacketReader reader = new PacketReader(body);
    if (offset > 0) {
      reader.bytes(offset);
    }
    long raw = reader.u32();
    return raw > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) raw;
  }

  private static int clampPageSize(int requested) {
    if (requested <= 0) {
      return DEFAULT_PAGE_SIZE;
    }
    return Math.min(MAX_PAGE_SIZE, requested);
  }

  private static long pageCountFor(long total, int pageSize) {
    return total <= 0L ? 0L : (total + pageSize - 1L) / pageSize;
  }
}
