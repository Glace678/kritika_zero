// 【模块职责】提供混沌之塔选档（0x2438）与入塔（0xD20F）双轨统一硬校验及会话难度同步。
// 【上游入口与下游输出】供 StageLobbyStateStore 与 StageLifecycleRouter 委派，读写只查 p12_progression_state 并调用 5 参 ChaosTower.create。
// 【线程模型与不变量】无共享可变状态、全静态只读校验；缺 XML 时选档回退原版白名单 {4, 109, 1009}，入塔严格 fail-closed。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 build.py、L025ChaosTowerDifficultyGateTest 与 ChaosTowerDifficultyBuffSyncRegression。

package org.jfzr.expansion.l025;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collections;
import java.util.List;
import java.util.NavigableSet;
import java.util.TreeSet;
import java.util.random.RandomGenerator;
import org.jfzr.combat.ChaosTower;
import org.jfzr.combat.ChaosTowerPlanFiles;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Authoritative difficulty gate unifying Chaos Tower selection (0x2438) and dungeon entry (0xD20F).
 *
 * <p>Prevents persisted-selection bypasses, enforces {@code p12_progression_state.chaos_tower_max_difficulty},
 * uses the stock Kritika tier whitelist {@code {4, 109, 1009}} when {@code ChaosTowerInfo_CN.xml}
 * is absent, and fails closed on any unconfigured, negative, zero, oversized, or locked tier.
 */
public final class L025ChaosTowerDifficultyGate {
  private static final Logger log = LoggerFactory.getLogger(L025ChaosTowerDifficultyGate.class);

  public static final String STATE_KEY_SELECTED = "chaos_tower_difficulty";
  public static final String STATE_KEY_MAX_UNLOCKED = "chaos_tower_max_difficulty";

  public static final NavigableSet<Integer> STOCK_DIFFICULTIES =
      Collections.unmodifiableNavigableSet(new TreeSet<>(List.of(4, 109, 1009)));

  private static final String TABLE_PROGRESSION = "p12_progression_state";
  private static final String SQL_LOAD_LEVEL =
      "SELECT level_value FROM p12_progression_state "
          + "WHERE character_id = ? AND state_key = ? LIMIT 1";

  private L025ChaosTowerDifficultyGate() {}

  /** Read-only verdict returned for 0x2438 selection validation. */
  public record SelectionVerdict(
      boolean allowed, int difficulty, int maxUnlockedDifficulty, String reason) {}

  /**
   * Returns configured Chaos Tower difficulties from {@link ChaosTowerPlanFiles#validDifficulties()},
   * falling back to the stock whitelist {@code {4, 109, 1009}} (never {@code [1..10]}) when XML is
   * unavailable.
   */
  public static NavigableSet<Integer> validDifficulties() {
    NavigableSet<Integer> configured = ChaosTowerPlanFiles.validDifficulties();
    if (!configured.isEmpty()) {
      return configured;
    }
    log.warn(
        "[l025-chaos-gate] ChaosTowerInfo_CN.xml unavailable; falling back to stock whitelist {}",
        STOCK_DIFFICULTIES);
    return STOCK_DIFFICULTIES;
  }

  /**
   * Returns configured Chaos Tower difficulties for {@code resourceRoot}, falling back to
   * {@link #STOCK_DIFFICULTIES} when XML is unavailable.
   */
  public static NavigableSet<Integer> validDifficulties(Path resourceRoot) {
    if (resourceRoot == null) {
      return validDifficulties();
    }
    NavigableSet<Integer> configured = ChaosTowerPlanFiles.validDifficulties(resourceRoot);
    if (!configured.isEmpty()) {
      return configured;
    }
    log.warn(
        "[l025-chaos-gate] ChaosTowerInfo_CN.xml unavailable under {}; falling back to stock whitelist {}",
        resourceRoot,
        STOCK_DIFFICULTIES);
    return STOCK_DIFFICULTIES;
  }

  /**
   * Validates a 0x2438 difficulty selection request without writing to the database.
   * Rejects non-positive values, unconfigured/non-stock enums, oversized values, and locked tiers.
   */
  public static SelectionVerdict validateSelection(
      Database db, int characterId, int requestedDifficulty) {
    return validateSelection(db, null, characterId, requestedDifficulty);
  }

  /**
   * Validates a 0x2438 difficulty selection request against {@code resourceRoot} (or default config
   * when null) without writing to the database.
   */
  public static SelectionVerdict validateSelection(
      Database db, Path resourceRoot, int characterId, int requestedDifficulty) {
    if (db == null || characterId <= 0) {
      log.warn("[l025-chaos-gate] Rejecting selection: invalid db or characterId={}", characterId);
      return new SelectionVerdict(false, requestedDifficulty, 0, "invalid database or characterId");
    }
    if (requestedDifficulty <= 0) {
      log.warn(
          "[l025-chaos-gate] Rejecting selection char={} difficulty={}: non-positive",
          characterId,
          requestedDifficulty);
      return new SelectionVerdict(false, requestedDifficulty, 0, "non-positive difficulty");
    }
    NavigableSet<Integer> allowedTiers = validDifficulties(resourceRoot);
    if (!allowedTiers.contains(requestedDifficulty)) {
      log.warn(
          "[l025-chaos-gate] Rejecting selection char={} difficulty={}: not in whitelist {}",
          characterId,
          requestedDifficulty,
          allowedTiers);
      return new SelectionVerdict(
          false, requestedDifficulty, 0, "difficulty not in whitelist " + allowedTiers);
    }
    int maxUnlocked;
    try {
      maxUnlocked = loadMaxUnlockedDifficulty(db, characterId, allowedTiers);
    } catch (IllegalStateException failure) {
      log.warn(
          "[l025-chaos-gate] Rejecting selection char={} difficulty={}: {}",
          characterId,
          requestedDifficulty,
          failure.getMessage());
      return new SelectionVerdict(false, requestedDifficulty, 0, "progression state unavailable");
    }
    if (requestedDifficulty > maxUnlocked) {
      log.warn(
          "[l025-chaos-gate] Rejecting selection char={} difficulty={} > maxUnlocked={}",
          characterId,
          requestedDifficulty,
          maxUnlocked);
      return new SelectionVerdict(
          false, requestedDifficulty, maxUnlocked, "difficulty locked (max=" + maxUnlocked + ")");
    }
    return new SelectionVerdict(true, requestedDifficulty, maxUnlocked, "ok");
  }

  /**
   * Resolves and authorizes a Chaos Tower entry (0xD20F), enforcing both XML tier configuration
   * (strict fail-closed when XML is missing) and {@code chaos_tower_max_difficulty}, then creates
   * the tower via the 5-argument {@link ChaosTower#create(Database, Path, int, int, RandomGenerator)}.
   */
  public static ChaosTower resolveAndAuthorizeEntry(
      Database db,
      Path resourceRoot,
      int characterId,
      int requestedDifficulty,
      RandomGenerator rng) {
    validateEntryArguments(db, resourceRoot, characterId, requestedDifficulty, rng);
    NavigableSet<Integer> configured = ChaosTowerPlanFiles.validDifficulties(resourceRoot);
    if (configured.isEmpty()) {
      log.warn(
          "[l025-chaos-gate] Refusing entry char={} requested={}: ChaosTowerInfo_CN.xml unavailable under {}",
          characterId,
          requestedDifficulty,
          resourceRoot);
      throw new IllegalStateException(
          "ChaosTowerInfo_CN.xml is unavailable; refusing unconfigured chaos tower entry");
    }

    int maxUnlocked = loadMaxUnlockedDifficulty(db, characterId, configured);
    int persisted = loadProgressionLevel(db, characterId, STATE_KEY_SELECTED);
    int resolved = resolveTargetDifficulty(requestedDifficulty, persisted, configured, maxUnlocked);
    authorizeResolvedTier(characterId, requestedDifficulty, persisted, resolved, configured, maxUnlocked);

    ChaosTower tower = ChaosTower.create(db, resourceRoot, characterId, resolved, rng);
    if (tower.difficulty() != resolved) {
      throw new IllegalStateException(
          "ChaosTower resolved difficulty mismatch: expected=" + resolved + ", actual=" + tower.difficulty());
    }
    return tower;
  }

  /**
   * Synchronizes {@code clientSession.dungeonDifficulty} with the authoritative resolved difficulty
   * of {@code preparedTower} so start packets, sync snapshots, and settlement use one value.
   */
  public static int syncSessionDifficulty(Session clientSession, ChaosTower preparedTower) {
    if (clientSession == null || preparedTower == null) {
      throw new IllegalArgumentException("clientSession and preparedTower are required");
    }
    int resolved = preparedTower.difficulty();
    if (resolved <= 0) {
      throw new IllegalStateException("prepared ChaosTower has non-positive difficulty: " + resolved);
    }
    clientSession.dungeonDifficulty(resolved);
    return resolved;
  }

  private static void validateEntryArguments(
      Database db,
      Path resourceRoot,
      int characterId,
      int requestedDifficulty,
      RandomGenerator rng) {
    if (db == null) {
      throw new IllegalArgumentException("database is required");
    }
    if (resourceRoot == null) {
      throw new IllegalArgumentException("resourceRoot is required");
    }
    if (characterId <= 0) {
      throw new IllegalArgumentException("characterId must be positive: " + characterId);
    }
    if (rng == null) {
      throw new IllegalArgumentException("rng is required");
    }
    if (requestedDifficulty < 0) {
      log.warn(
          "[l025-chaos-gate] Refusing entry char={} requested={}: negative difficulty",
          characterId,
          requestedDifficulty);
      throw new IllegalArgumentException("negative chaos tower difficulty: " + requestedDifficulty);
    }
  }

  private static int resolveTargetDifficulty(
      int requestedDifficulty,
      int persistedSelection,
      NavigableSet<Integer> configured,
      int maxUnlocked) {
    boolean defaultRequest = requestedDifficulty == 0 || requestedDifficulty == 1;
    if (!defaultRequest) {
      return requestedDifficulty;
    }
    if (persistedSelection > 0
        && configured.contains(persistedSelection)
        && persistedSelection <= maxUnlocked) {
      return persistedSelection;
    }
    return configured.first();
  }

  private static void authorizeResolvedTier(
      int characterId,
      int requestedDifficulty,
      int persistedSelection,
      int resolvedDifficulty,
      NavigableSet<Integer> configured,
      int maxUnlocked) {
    if (resolvedDifficulty <= 0 || !configured.contains(resolvedDifficulty)) {
      log.warn(
          "[l025-chaos-gate] Refusing entry char={} requested={} persisted={} resolved={}: not in configured tiers {}",
          characterId,
          requestedDifficulty,
          persistedSelection,
          resolvedDifficulty,
          configured);
      throw new IllegalArgumentException(
          "chaos tower difficulty not configured: " + resolvedDifficulty);
    }
    if (resolvedDifficulty > maxUnlocked) {
      log.warn(
          "[l025-chaos-gate] Refusing entry char={} requested={} persisted={} resolved={} > maxUnlocked={}",
          characterId,
          requestedDifficulty,
          persistedSelection,
          resolvedDifficulty,
          maxUnlocked);
      throw new IllegalArgumentException(
          "chaos tower difficulty locked: requested=" + resolvedDifficulty + ", maxUnlocked=" + maxUnlocked);
    }
  }

  private static int loadMaxUnlockedDifficulty(
      Database db, int characterId, NavigableSet<Integer> allowedTiers) {
    int minTier = allowedTiers.first();
    int maxTier = allowedTiers.last();
    int stored = loadProgressionLevel(db, characterId, STATE_KEY_MAX_UNLOCKED);
    int effective = stored <= 0 ? minTier : stored;
    return Math.clamp(effective, minTier, maxTier);
  }

  private static int loadProgressionLevel(Database db, int characterId, String stateKey) {
    try (Connection conn = db.open()) {
      if (!TradeModels.tableExists(conn, TABLE_PROGRESSION)) {
        return 0;
      }
      try (PreparedStatement ps = conn.prepareStatement(SQL_LOAD_LEVEL)) {
        ps.setInt(1, characterId);
        ps.setString(2, stateKey);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getInt(1) : 0;
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException(
          "Failed to read " + stateKey + " for character " + characterId, failure);
    }
  }
}
