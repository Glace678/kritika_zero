/* 【模块职责】提供世界领主 0x7C2B 领奖的非永久负缓存目录加载、单 WriteTxn 原子快照发奖、全量错误码对齐与统一榜单窗口优选防御胶囊。
 * 【上游入口与下游输出】供 WorldBossRankRoutes、RankingPersistenceService 维护窗口 1 行委派及 32 线程回归套件调用，复用 WorldBossCatalog/WorldBossService/WorldBossQueries 契约。
 * 【线程模型与不变量】仅对有效且启用目录写入 volatile CatalogSnapshot 长缓存，缺失/禁用零负缓存可热恢复；实例选择、超期判定、发奖与权威 Hp 回读在同一 WriteTxn 内完成；空库只读零建表。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py 与 org.jfzr.redteam.race.L085_WorldBossClaimToctouAndNegCacheTest，禁止引入外部依赖或变更表结构。
 */

package org.jfzr.redteam.guards;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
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
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.WriteTxn;
import org.jfzr.world.zenithboss.WorldBossCatalog;
import org.jfzr.world.zenithboss.WorldBossQueries;
import org.jfzr.world.zenithboss.WorldBossService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L085_WorldBossClaimV2Guard {
  public static final String REASON_CATALOG_UNAVAILABLE = "catalog_unavailable";
  public static final String REASON_DB_ERROR = "db_error";

  private static final Logger log = LoggerFactory.getLogger(L085_WorldBossClaimV2Guard.class);
  private static final long MAX_UINT32 = 0xFFFF_FFFFL;
  private static final String SELECT_INSTANCE_COLUMNS =
      "SELECT instance_id,boss_index,boss_level,stage_id,npc_id,max_hp,current_hp,status,"
          + "window_start,window_end,finish_character_id,finish_player_name,finish_guild_id,"
          + "finish_class_type,killed_at FROM wb_instances ";
  private static final String SELECT_CLAIMABLE_OR_ACTIVE_SQL =
      SELECT_INSTANCE_COLUMNS
          + "ORDER BY CASE"
          + " WHEN status='ACTIVE' AND window_start <= ? AND window_end > ? THEN 0"
          + " WHEN status IN ('KILLED','EXPIRED') OR (status='ACTIVE' AND window_end <= ?) THEN 1"
          + " WHEN status='ACTIVE' AND window_start > ? THEN 2"
          + " ELSE 3 END,"
          + " instance_id DESC LIMIT 1";
  private static final String HAS_SUPERSEDED_UNCLAIMED_SQL =
      "SELECT 1 FROM wb_damage_log d"
          + " JOIN wb_instances i ON i.instance_id=d.instance_id"
          + " LEFT JOIN wb_reward_claims c"
          + " ON c.instance_id=d.instance_id AND c.character_id=d.character_id"
          + " WHERE d.character_id=? AND d.total_damage>0 AND d.instance_id<?"
          + " AND c.character_id IS NULL"
          + " AND (i.status IN ('KILLED','EXPIRED') OR i.window_end<=?) LIMIT 1";

  private static final Object CATALOG_LOCK = new Object();
  private static final Method CLAIM_TX_METHOD = resolveClaimTxMethod();

  private static volatile CatalogSnapshot cachedSnapshot;
  private static volatile ServerConfig fallbackServerConfig;

  public record CatalogSnapshot(Path root, WorldBossCatalog catalog) {}

  private L085_WorldBossClaimV2Guard() {}

  public static void clearCatalogCache() {
    synchronized (CATALOG_LOCK) {
      cachedSnapshot = null;
    }
  }

  public static void setFallbackServerConfig(ServerConfig config) {
    fallbackServerConfig = config;
  }

  public static Optional<Path> resolveResourceRoot() {
    return resolveResourceRoot(fallbackServerConfig);
  }

  public static Optional<Path> resolveResourceRoot(ServerConfig config) {
    String configured = firstNonBlankProperty(
        "jfzr.resourceRoot", "jfzr.resource.root", "resource.root");
    if (configured != null) {
      return toNormalizedPath(configured);
    }
    String fromConfig = extractConfigRoot(config);
    if (fromConfig != null) {
      return toNormalizedPath(fromConfig);
    }
    return Optional.empty();
  }

  public static Optional<WorldBossCatalog> loadCatalogOrEmpty() {
    return loadCatalogOrEmpty(fallbackServerConfig);
  }

  public static Optional<WorldBossCatalog> loadCatalogOrEmpty(ServerConfig config) {
    Optional<Path> rootOpt = resolveResourceRoot(config);
    if (rootOpt.isEmpty()) {
      return Optional.empty();
    }
    Path normalized = rootOpt.get();
    CatalogSnapshot snapshot = cachedSnapshot;
    if (snapshot != null && normalized.equals(snapshot.root())) {
      return Optional.of(snapshot.catalog());
    }
    synchronized (CATALOG_LOCK) {
      snapshot = cachedSnapshot;
      if (snapshot != null && normalized.equals(snapshot.root())) {
        return Optional.of(snapshot.catalog());
      }
      Optional<WorldBossCatalog> loaded = loadCatalogFromPath(normalized);
      if (loaded.isPresent() && loaded.get().enabled()) {
        cachedSnapshot = new CatalogSnapshot(normalized, loaded.get());
      }
      return loaded;
    }
  }

  public static Optional<WorldBossService.RewardClaimResult> requireEnabledCatalog(
      WorldBossCatalog catalog) {
    if (catalog == null || !catalog.enabled()) {
      return Optional.of(new WorldBossService.RewardClaimResult(
          false, false, REASON_CATALOG_UNAVAILABLE, 0, 0, 0, List.of()));
    }
    return Optional.empty();
  }

  public static Optional<WorldBossService.BossInstance> selectClaimableOrActiveInstance(
      Connection conn, Instant now) throws SQLException {
    if (conn == null || !hasTable(conn, "wb_instances")) {
      return Optional.empty();
    }
    return queryPrioritizedInstance(conn, now);
  }

  public static Optional<WorldBossService.BossInstance> selectRankingWbInstance(
      Connection conn, Instant now) throws SQLException {
    if (conn == null
        || !hasTable(conn, "wb_instances")
        || !hasTable(conn, "wb_damage_log")) {
      return Optional.empty();
    }
    return queryPrioritizedInstance(conn, now);
  }

  public static boolean hasSupersededUnclaimedContribution(
      Connection conn, long latestInstanceId, long characterId, Instant now) throws SQLException {
    if (conn == null
        || latestInstanceId <= 0L
        || characterId <= 0L
        || !hasTable(conn, "wb_instances")
        || !hasTable(conn, "wb_damage_log")
        || !hasTable(conn, "wb_reward_claims")) {
      return false;
    }
    long nowSec = resolveEpochSecond(now);
    try (PreparedStatement ps = conn.prepareStatement(HAS_SUPERSEDED_UNCLAIMED_SQL)) {
      ps.setLong(1, characterId);
      ps.setLong(2, latestInstanceId);
      ps.setLong(3, nowSec);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  public static void handleGuardedDamageReward(
      Database db, int characterId, Instant now, Map<String, Object> overrides) {
    handleGuardedDamageReward(db, characterId, null, now, overrides);
  }

  public static void handleGuardedDamageReward(
      Database db,
      int characterId,
      WorldBossCatalog catalog,
      Instant now,
      Map<String, Object> overrides) {
    if (overrides == null) {
      return;
    }
    if (db == null) {
      putClaimResult(overrides, WorldBossQueries.ERR_INTERNAL, 0L);
      return;
    }
    if (characterId <= 0) {
      putClaimResult(overrides, WorldBossQueries.ERR_INVALID_CHARACTER, 0L);
      return;
    }
    WorldBossCatalog activeCatalog =
        catalog != null ? catalog : loadCatalogOrEmpty().orElse(null);
    Optional<WorldBossService.RewardClaimResult> rejected = requireEnabledCatalog(activeCatalog);
    if (rejected.isPresent()) {
      putClaimResult(overrides, mapClaimResultCode(rejected.get()), 0L);
      return;
    }
    Instant clock = now == null ? Instant.now() : now;
    executeGuardedClaimTx(db, characterId, activeCatalog, clock, overrides);
  }

  public static int mapClaimResultCode(WorldBossService.RewardClaimResult res) {
    if (res == null) {
      return WorldBossQueries.ERR_INTERNAL;
    }
    if (res.claimed()) {
      return WorldBossQueries.RESULT_OK;
    }
    if (res.alreadyClaimed()) {
      return WorldBossQueries.ERR_ALREADY_CLAIMED;
    }
    return mapClaimErrorCode(res.reason());
  }

  public static int mapClaimErrorCode(String reason) {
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
      case REASON_CATALOG_UNAVAILABLE -> WorldBossQueries.ERR_CATALOG_UNAVAILABLE;
      case REASON_DB_ERROR -> WorldBossQueries.ERR_INTERNAL;
      default -> WorldBossQueries.ERR_INTERNAL;
    };
  }

  private static void executeGuardedClaimTx(
      Database db,
      int characterId,
      WorldBossCatalog catalog,
      Instant now,
      Map<String, Object> overrides) {
    long lastKnownHp = 0L;
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      Optional<WorldBossService.BossInstance> opt = selectClaimableOrActiveInstance(conn, now);
      if (opt.isEmpty()) {
        putClaimResult(overrides, WorldBossQueries.ERR_NOT_FOUND, 0L);
        return;
      }
      WorldBossService.BossInstance inst = opt.get();
      lastKnownHp = clampHp(inst.currentHp());
      boolean hasLatestDamage = queryPlayerDamage(conn, inst.instanceId(), characterId) > 0L;
      boolean superseded =
          hasSupersededUnclaimedContribution(conn, inst.instanceId(), characterId, now);
      WorldBossService.RewardClaimResult res =
          invokeClaimTx(conn, inst.instanceId(), characterId, catalog, now);
      long authoritativeHp = readAuthoritativeHp(conn, inst.instanceId(), inst.currentHp());
      tx.commit();
      int code = resolveClaimCode(res, superseded, hasLatestDamage);
      putClaimResult(overrides, code, clampHp(authoritativeHp));
    } catch (RewardInventory.Full full) {
      putClaimResult(overrides, WorldBossQueries.ERR_INVENTORY_FULL, lastKnownHp);
    } catch (SQLException | IllegalArgumentException failure) {
      log.warn("Guarded V2 world boss reward claim failed char={}", characterId, failure);
      putClaimResult(overrides, WorldBossQueries.ERR_INTERNAL, lastKnownHp);
    }
  }

  private static int resolveClaimCode(
      WorldBossService.RewardClaimResult res, boolean superseded, boolean hasLatestDamage) {
    if (res != null && res.claimed()) {
      return WorldBossQueries.RESULT_OK;
    }
    if (superseded && res != null && isSupersededEligibleReason(res.reason(), hasLatestDamage)) {
      return WorldBossQueries.ERR_WINDOW_SUPERSEDED;
    }
    return mapClaimResultCode(res);
  }

  private static boolean isSupersededEligibleReason(String reason, boolean hasLatestDamage) {
    if ("no_contribution".equals(reason)) {
      return true;
    }
    return "not_finished".equals(reason) && !hasLatestDamage;
  }

  private static Optional<WorldBossService.BossInstance> queryPrioritizedInstance(
      Connection conn, Instant now) throws SQLException {
    long nowSec = resolveEpochSecond(now);
    try (PreparedStatement ps = conn.prepareStatement(SELECT_CLAIMABLE_OR_ACTIVE_SQL)) {
      ps.setLong(1, nowSec);
      ps.setLong(2, nowSec);
      ps.setLong(3, nowSec);
      ps.setLong(4, nowSec);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Optional.of(mapInstance(rs)) : Optional.empty();
      }
    }
  }

  private static long readAuthoritativeHp(
      Connection conn, long instanceId, long fallbackHp) throws SQLException {
    String sql = "SELECT current_hp FROM wb_instances WHERE instance_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : fallbackHp;
      }
    }
  }

  private static long queryPlayerDamage(
      Connection conn, long instanceId, long characterId) throws SQLException {
    if (!hasTable(conn, "wb_damage_log") || characterId <= 0L) {
      return 0L;
    }
    String sql = "SELECT total_damage FROM wb_damage_log WHERE instance_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void putClaimResult(Map<String, Object> overrides, int result, long hp) {
    overrides.put("Result", result);
    overrides.put("Hp", hp);
  }

  private static long resolveEpochSecond(Instant now) {
    return (now == null ? Instant.now() : now).getEpochSecond();
  }

  private static String firstNonBlankProperty(String... keys) {
    for (String key : keys) {
      String value = System.getProperty(key);
      if (value != null && !value.isBlank()) {
        return value.trim();
      }
    }
    return null;
  }

  private static String extractConfigRoot(ServerConfig config) {
    ServerConfig effective = config;
    if (effective == null) {
      try {
        effective = ServerConfig.load();
      } catch (RuntimeException unavailable) {
        log.debug("Default ServerConfig unavailable while resolving resource root: {}",
            unavailable.getMessage());
        return null;
      }
    }
    String root = effective.effectiveResourceRoot();
    return root == null || root.isBlank() ? null : root.trim();
  }

  private static Optional<Path> toNormalizedPath(String raw) {
    try {
      return Optional.of(Path.of(raw).toAbsolutePath().normalize());
    } catch (InvalidPathException failure) {
      log.warn("WorldBoss resource root path invalid ({}): {}", raw, failure.getMessage());
      return Optional.empty();
    }
  }

  private static Optional<WorldBossCatalog> loadCatalogFromPath(Path normalized) {
    try {
      return WorldBossCatalog.load(normalized);
    } catch (IllegalArgumentException invalid) {
      log.warn("WorldBoss catalog unavailable at {}: {}", normalized, invalid.getMessage());
      return Optional.empty();
    }
  }

  private static boolean hasTable(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT count(*) FROM sqlite_master WHERE type='table' AND name=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) == 1;
      }
    }
  }

  private static WorldBossService.BossInstance mapInstance(ResultSet rs) throws SQLException {
    return new WorldBossService.BossInstance(
        rs.getLong(1), rs.getInt(2), rs.getInt(3), rs.getString(4), rs.getString(5),
        rs.getLong(6), rs.getLong(7), rs.getString(8), rs.getLong(9), rs.getLong(10),
        rs.getLong(11), rs.getString(12), rs.getLong(13), rs.getInt(14), rs.getLong(15));
  }

  private static long clampHp(long hp) {
    return Math.min(Math.max(0L, hp), MAX_UINT32);
  }

  private static Method resolveClaimTxMethod() {
    try {
      Class<?> rewardsClass = Class.forName("org.jfzr.world.zenithboss.WorldBossRewards");
      Method method = rewardsClass.getDeclaredMethod(
          "claimTx",
          Connection.class,
          long.class,
          long.class,
          WorldBossCatalog.class,
          Instant.class);
      method.setAccessible(true);
      return method;
    } catch (ReflectiveOperationException failure) {
      throw new ExceptionInInitializerError(failure);
    }
  }

  private static WorldBossService.RewardClaimResult invokeClaimTx(
      Connection conn, long instanceId, long characterId, WorldBossCatalog catalog, Instant now)
      throws SQLException, RewardInventory.Full {
    try {
      return (WorldBossService.RewardClaimResult)
          CLAIM_TX_METHOD.invoke(null, conn, instanceId, characterId, catalog, now);
    } catch (InvocationTargetException wrapped) {
      Throwable cause = wrapped.getCause();
      if (cause instanceof RewardInventory.Full full) {
        throw full;
      }
      if (cause instanceof SQLException sql) {
        throw sql;
      }
      if (cause instanceof RuntimeException runtime) {
        throw runtime;
      }
      throw new SQLException("WorldBossRewards.claimTx invocation failed", cause);
    } catch (IllegalAccessException failure) {
      throw new SQLException("Unable to access WorldBossRewards.claimTx", failure);
    }
  }
}
