/* 【模块职责】提供世界领主 0x7C2B 领奖的原子快照目录加载、配置门禁、可领奖实例优选与单事务权威发奖防御胶囊。
 * 【上游入口与下游输出】供 WorldBossRankRoutes.handleDamageReward 与并发回归测试调用，复用 WorldBossCatalog、WorldBossService、ServerConfig 契约并回写 P12 overrides。
 * 【线程模型与不变量】单一 volatile CatalogSnapshot 原子发布无 DCL 撕裂；空/禁用目录在写事务前返回 Result=6 零落库；实例选择与发奖在同一 WriteTxn 内执行，Hp 严格一致且空库零建表。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 python3 server-source/build.py 与 org.jfzr.redteam.race.WorldBossRaidRewardRaceTest，禁止引入外部依赖或修改既有表结构。
 */

package org.jfzr.redteam.guards;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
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
import org.jfzr.world.zenithboss.WorldBossService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L085_WorldBossClaimGuard {
  public static final String REASON_CATALOG_UNAVAILABLE = "catalog_unavailable";
  public static final String REASON_DB_ERROR = "db_error";

  private static final Logger log = LoggerFactory.getLogger(L085_WorldBossClaimGuard.class);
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

  private static final Object CATALOG_LOCK = new Object();
  private static final Method CLAIM_TX_METHOD = resolveClaimTxMethod();

  private static volatile CatalogSnapshot cachedSnapshot;
  private static volatile ServerConfig fallbackServerConfig;

  public record CatalogSnapshot(Path root, Optional<WorldBossCatalog> catalog) {}

  private L085_WorldBossClaimGuard() {}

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
      return Optional.of(Path.of(configured).toAbsolutePath().normalize());
    }
    String fromConfig = extractConfigRoot(config);
    if (fromConfig != null) {
      return Optional.of(Path.of(fromConfig).toAbsolutePath().normalize());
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
    Path normalized = rootOpt.get().toAbsolutePath().normalize();
    CatalogSnapshot snapshot = cachedSnapshot;
    if (snapshot != null && normalized.equals(snapshot.root())) {
      return snapshot.catalog();
    }
    synchronized (CATALOG_LOCK) {
      snapshot = cachedSnapshot;
      if (snapshot != null && normalized.equals(snapshot.root())) {
        return snapshot.catalog();
      }
      Optional<WorldBossCatalog> loaded = loadCatalogFromPath(normalized);
      cachedSnapshot = new CatalogSnapshot(normalized, loaded);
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
    if (conn == null || !hasInstancesTable(conn)) {
      return Optional.empty();
    }
    long nowSec = (now == null ? Instant.now() : now).getEpochSecond();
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

  public static void handleGuardedDamageReward(
      Database db, int characterId, Instant now, Map<String, Object> overrides) {
    if (overrides == null) {
      return;
    }
    if (db == null) {
      overrides.put("Result", 6);
      overrides.put("Hp", 0L);
      return;
    }
    if (characterId <= 0) {
      overrides.put("Result", 1);
      overrides.put("Hp", 0L);
      return;
    }
    WorldBossCatalog catalog = loadCatalogOrEmpty().orElse(null);
    Optional<WorldBossService.RewardClaimResult> rejected = requireEnabledCatalog(catalog);
    if (rejected.isPresent()) {
      overrides.put("Hp", 0L);
      overrides.put("Result", mapClaimResultCode(rejected.get()));
      return;
    }
    executeGuardedClaimTx(db, characterId, catalog, now == null ? Instant.now() : now, overrides);
  }

  public static int mapClaimResultCode(WorldBossService.RewardClaimResult res) {
    if (res == null) {
      return 6;
    }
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
    if (REASON_CATALOG_UNAVAILABLE.equals(res.reason()) || REASON_DB_ERROR.equals(res.reason())) {
      return 6;
    }
    return 1;
  }

  private static void executeGuardedClaimTx(
      Database db,
      int characterId,
      WorldBossCatalog catalog,
      Instant now,
      Map<String, Object> overrides) {
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      Optional<WorldBossService.BossInstance> opt = selectClaimableOrActiveInstance(conn, now);
      if (opt.isEmpty()) {
        overrides.put("Result", 1);
        overrides.put("Hp", 0L);
        return;
      }
      WorldBossService.BossInstance inst = opt.get();
      overrides.put("Hp", clampHp(inst.currentHp()));
      WorldBossService.RewardClaimResult res =
          invokeClaimTx(conn, inst.instanceId(), characterId, catalog, now);
      tx.commit();
      overrides.put("Result", mapClaimResultCode(res));
    } catch (RewardInventory.Full full) {
      overrides.put("Result", 5);
    } catch (SQLException | IllegalArgumentException failure) {
      log.warn("Guarded world boss reward claim failed char={}", characterId, failure);
      overrides.put("Result", 6);
    }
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
      } catch (IllegalStateException unavailable) {
        log.debug("Default ServerConfig unavailable while resolving resource root: {}",
            unavailable.getMessage());
        return null;
      }
    }
    String root = effective.effectiveResourceRoot();
    return root == null || root.isBlank() ? null : root.trim();
  }

  private static Optional<WorldBossCatalog> loadCatalogFromPath(Path normalized) {
    try {
      return WorldBossCatalog.load(normalized);
    } catch (IllegalArgumentException invalid) {
      log.warn("WorldBoss catalog unavailable at {}: {}", normalized, invalid.getMessage());
      return Optional.empty();
    }
  }

  private static boolean hasInstancesTable(Connection conn) throws SQLException {
    String sql = "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='wb_instances'";
    try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
      return rs.next() && rs.getInt(1) == 1;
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
