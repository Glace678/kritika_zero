// 【模块职责】提供平行迷宫零信任准入守卫、阶梯进度持久化及 RandomSector_Enable 豁免判定。
// 【上游入口与下游输出】供单人 DungeonEntry、组队 PartyRuntimeService 与 L025PartyMazeAtomicStarter 复用。
// 【线程模型与不变量】规则判定纯函数无状态；数据库表初始化在写事务外幂等执行，缺失迷宫目录时强制 fail-closed。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整阶梯上限或迷宫识别后须运行 L025ParallelMazeEntryGuardTest 与 build.py。

package org.jfzr.expansion.l025;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;
import org.jfzr.combat.ChaosTower;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.feature.SoloEndgamePolicy;
import org.jfzr.game.GameContext;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.TownCombatPowerSync;
import org.jfzr.session.Session;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageReferences;

public final class L025ParallelMazeEntryGuard {
  public static final String CODE_OK = "OK";
  public static final String CODE_NON_MAZE = "NON_MAZE";
  public static final String CODE_INVALID_STAGE_ID = "INVALID_STAGE_ID";
  public static final String CODE_NEGATIVE_STEP = "NEGATIVE_MAZE_STEP";
  public static final String CODE_NEGATIVE_POWER = "NEGATIVE_COMBAT_POWER";
  public static final String CODE_INVALID_PROGRESS = "INVALID_CLEAR_PROGRESS";
  public static final String CODE_MAZE_CATALOG_UNAVAILABLE = "MAZE_CATALOG_UNAVAILABLE";
  public static final String CODE_MAZE_STAGE_MISMATCH = "MAZE_STAGE_ID_MISMATCH";
  public static final String CODE_NON_MAZE_STAGE_WITH_STEP = "NON_MAZE_STAGE_WITH_STEP";
  public static final String CODE_UNCONFIGURED_STEP = "UNCONFIGURED_MAZE_STEP";
  public static final String CODE_STEP_LOCKED = "MAZE_STEP_LOCKED";
  public static final String CODE_INSUFFICIENT_POWER = "INSUFFICIENT_COMBAT_POWER";

  private static final String CREATE_PROGRESS_TABLE_SQL =
      "CREATE TABLE IF NOT EXISTS l025_character_maze_progress("
          + "character_id INTEGER PRIMARY KEY,"
          + "max_clear_step INTEGER NOT NULL DEFAULT 0,"
          + "max_unlocked_step INTEGER NOT NULL DEFAULT 0,"
          + "updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)";

  private static final String ADD_MAX_UNLOCKED_COLUMN_SQL =
      "ALTER TABLE l025_character_maze_progress "
          + "ADD COLUMN max_unlocked_step INTEGER NOT NULL DEFAULT 0";

  private L025ParallelMazeEntryGuard() {}

  public record StrictEntryDecision(
      boolean allowed,
      String code,
      String detail,
      ParallelMazeRules.Step step,
      int verifiedStep,
      int maxAllowedStep,
      long requiredDps) {
    public ParallelMazeRules.EntryCheck toLegacyEntryCheck() {
      return new ParallelMazeRules.EntryCheck(allowed, code, step, verifiedStep, 0, false);
    }
  }

  /**
   * 权威准入入口：基于持久化解锁上限、缺配置 fail-closed 与权威战力门禁校验平行迷宫准入。
   */
  public static StrictEntryDecision verifyEntryWithUnlockedStep(
      StageReferences.Maze maze,
      String stageId,
      int requestedStep,
      long authoritativePower,
      int persistedMaxUnlockedStep) {
    StrictEntryDecision envelope = validateEntryEnvelope(
        maze, stageId, requestedStep, authoritativePower, persistedMaxUnlockedStep, "persistedMaxUnlockedStep");
    if (envelope != null) {
      return envelope;
    }
    int maxAllowed = Math.max(initialUnlockedStep(maze), persistedMaxUnlockedStep);
    return verifyConfiguredMazeStep(
        maze, requestedStep, authoritativePower, maxAllowed, "unlocked=" + persistedMaxUnlockedStep);
  }

  /**
   * 零信任校验平行迷宫准入条件：缺配置 fail-closed、阶梯进度锁、权威战力门禁。
   *
   * @deprecated 请改用 {@link #verifyEntryWithUnlockedStep} 配合 {@link #readMaxUnlockedStep} 以区分超时与时限内通关。
   */
  @Deprecated
  public static StrictEntryDecision verifyEntryStrict(
      StageReferences.Maze maze,
      String stageId,
      int requestedStep,
      long authoritativePower,
      int persistedMaxClearStep) {
    StrictEntryDecision envelope = validateEntryEnvelope(
        maze, stageId, requestedStep, authoritativePower, persistedMaxClearStep, "persistedMaxClearStep");
    if (envelope != null) {
      return envelope;
    }
    int initial = initialUnlockedStep(maze);
    int maxAllowed = persistedMaxClearStep == 0
        ? initial
        : Math.max(initial, nextUnlockedStep(maze, persistedMaxClearStep, true));
    return verifyConfiguredMazeStep(
        maze, requestedStep, authoritativePower, maxAllowed, "cleared=" + persistedMaxClearStep);
  }

  private static StrictEntryDecision validateEntryEnvelope(
      StageReferences.Maze maze,
      String stageId,
      int requestedStep,
      long authoritativePower,
      int progressValue,
      String progressLabel) {
    if (stageId == null || stageId.isBlank()) {
      return deny(CODE_INVALID_STAGE_ID, "stageId must not be blank", 0, 0L);
    }
    if (requestedStep < 0) {
      return deny(CODE_NEGATIVE_STEP, "requestedStep=" + requestedStep, 0, 0L);
    }
    if (authoritativePower < 0L) {
      return deny(CODE_NEGATIVE_POWER, "authoritativePower=" + authoritativePower, 0, 0L);
    }
    if (progressValue < 0) {
      return deny(CODE_INVALID_PROGRESS, progressLabel + "=" + progressValue, 0, 0L);
    }
    if (maze == null) {
      return verifyWhenCatalogMissing(stageId, requestedStep);
    }
    boolean exactMazeStage = maze.id().equals(stageId);
    boolean namedMazeStage = isMazeStageIdentifier(stageId);
    if (!exactMazeStage && !namedMazeStage) {
      if (requestedStep != 0) {
        return deny(CODE_NON_MAZE_STAGE_WITH_STEP, "stage=" + stageId + " step=" + requestedStep, 0, 0L);
      }
      return new StrictEntryDecision(true, CODE_NON_MAZE, "non-maze stage", null, 0, 0, 0L);
    }
    if (!exactMazeStage) {
      return deny(CODE_MAZE_STAGE_MISMATCH, "expected=" + maze.id() + " actual=" + stageId, 0, 0L);
    }
    return null;
  }

  private static StrictEntryDecision verifyWhenCatalogMissing(String stageId, int requestedStep) {
    if (requestedStep != 0 || isMazeStageIdentifier(stageId)) {
      return deny(
          CODE_MAZE_CATALOG_UNAVAILABLE,
          "ParallelMazeInfo.xml unavailable for stage=" + stageId + " step=" + requestedStep,
          0,
          0L);
    }
    return new StrictEntryDecision(true, CODE_NON_MAZE, "non-maze stage", null, 0, 0, 0L);
  }

  private static StrictEntryDecision verifyConfiguredMazeStep(
      StageReferences.Maze maze,
      int requestedStep,
      long authoritativePower,
      int maxAllowed,
      String progressDetail) {
    if (requestedStep <= 0 || !maze.steps().contains(requestedStep)) {
      return deny(CODE_UNCONFIGURED_STEP, "step=" + requestedStep, 0, 0L);
    }
    ParallelMazeRules.Step stepRule = maze.rules().levels().get(requestedStep);
    if (stepRule == null) {
      return deny(CODE_UNCONFIGURED_STEP, "missing step rules for step=" + requestedStep, 0, 0L);
    }
    if (requestedStep > maxAllowed) {
      return deny(
          CODE_STEP_LOCKED,
          "requested=" + requestedStep + " maxAllowed=" + maxAllowed + " " + progressDetail,
          maxAllowed,
          stepRule.requiredDps());
    }
    if (authoritativePower < stepRule.requiredDps()) {
      return deny(
          CODE_INSUFFICIENT_POWER,
          "power=" + authoritativePower + " required=" + stepRule.requiredDps(),
          maxAllowed,
          stepRule.requiredDps());
    }
    return new StrictEntryDecision(
        true, CODE_OK, "authorized", stepRule, requestedStep, maxAllowed, stepRule.requiredDps());
  }

  /**
   * 基于有序配置层推导角色初始解锁层：baseClearStep <= 0 返回最小配置层，否则返回 <= baseClearStep 且不低于最小层的最大配置层。
   */
  public static int initialUnlockedStep(StageReferences.Maze maze) {
    List<Integer> sortedSteps = sortedSteps(maze);
    if (sortedSteps.isEmpty()) {
      return 0;
    }
    int minStep = sortedSteps.getFirst();
    int baseClearStep = maze.rules() == null ? 0 : maze.rules().baseClearStep();
    if (baseClearStep <= 0) {
      return minStep;
    }
    int best = minStep;
    for (int step : sortedSteps) {
      if (step > baseClearStep) {
        break;
      }
      best = step;
    }
    return best;
  }

  /**
   * 基于有序配置层索引推导通关后的下一解锁层，支持双段不连续层号跨越、超时惩罚与历史删层兜底。
   */
  public static int nextUnlockedStep(
      StageReferences.Maze maze, int clearedStep, boolean withinTimeLimit) {
    List<Integer> sortedSteps = sortedSteps(maze);
    if (sortedSteps.isEmpty()) {
      return 0;
    }
    if (clearedStep <= 0) {
      return initialUnlockedStep(maze);
    }
    int bonus = 0;
    if (withinTimeLimit && maze.rules() != null) {
      bonus = Math.max(0, maze.rules().bonusSteps());
    }
    int idx = Collections.binarySearch(sortedSteps, clearedStep);
    int baseIdx = idx >= 0 ? idx : -(idx + 1) - 1;
    long targetIdx = (long) baseIdx + 1L + bonus;
    int clampedIdx = targetIdx >= sortedSteps.size() ? sortedSteps.size() - 1 : (int) targetIdx;
    return sortedSteps.get(clampedIdx);
  }

  private static List<Integer> sortedSteps(StageReferences.Maze maze) {
    if (maze == null || maze.steps().isEmpty()) {
      return List.of();
    }
    List<Integer> sorted = new ArrayList<>(maze.steps());
    Collections.sort(sorted);
    return sorted;
  }

  /**
   * 依据原版 ParallelMazeRules 的 baseClearStep 与 bonusSteps 计算角色当前允许进入的最高阶梯。
   */
  public static int maxAllowedStep(ParallelMazeRules rules, int persistedMaxClearStep) {
    if (rules == null || persistedMaxClearStep < 0) {
      return 0;
    }
    int baseFloor = Math.max(1, rules.baseClearStep());
    if (persistedMaxClearStep == 0) {
      return baseFloor;
    }
    long increment = 1L + Math.max(0, rules.bonusSteps());
    long candidate = (long) persistedMaxClearStep + increment;
    int clamped = candidate > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) candidate;
    return Math.max(baseFloor, clamped);
  }

  /**
   * 识别属于平行迷宫域的关卡标识，防止缺少 ParallelMazeInfo.xml 时通过 stageId 或 step=0 绕过门禁。
   */
  public static boolean isMazeStageIdentifier(String stageId) {
    if (stageId == null || stageId.isBlank()) {
      return false;
    }
    if (SoloEndgamePolicy.modeForStage(stageId, null) == SoloEndgamePolicy.Mode.PARALLEL_MAZE) {
      return true;
    }
    String lower = stageId.toLowerCase(Locale.ROOT).trim();
    if (lower.contains("parallel_maze") || lower.contains("parallel-maze") || lower.contains("pmaze")) {
      return true;
    }
    return lower.equals("maze")
        || lower.startsWith("maze_")
        || lower.endsWith("_maze")
        || lower.contains("_maze_");
  }

  /**
   * 校验 RandomSector_Enable 豁免：仅对已加载原版配置的合法平行迷宫（或既有的无尽之塔）豁免 BLOCK_STAGE。
   */
  public static boolean isRandomSectorExempt(
      StageReferences.Maze maze, String stageId, int requestedStep) {
    if (stageId == null || stageId.isBlank()) {
      return false;
    }
    if (ChaosTower.ID.equals(stageId)) {
      return true;
    }
    return maze != null
        && maze.id().equals(stageId)
        && !maze.branches().isEmpty()
        && requestedStep > 0
        && maze.steps().contains(requestedStep);
  }

  /**
   * 判定带 RandomSector_Enable 的关卡是否应被拦截为 BLOCK_STAGE。
   */
  public static boolean shouldBlockRandomSectorStage(
      StageReferences.Maze maze, String stageId, int requestedStep, boolean hasRandomSectors) {
    if (!hasRandomSectors) {
      return false;
    }
    return !isRandomSectorExempt(maze, stageId, requestedStep);
  }

  /**
   * 幂等初始化平行迷宫进度表并补齐 max_unlocked_step 列，必须在写事务外部调用。
   */
  public static void ensureSchema(Database db) throws SQLException {
    if (db == null) {
      throw new IllegalArgumentException("Database must not be null");
    }
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(CREATE_PROGRESS_TABLE_SQL);
      if (!hasColumn(conn, "l025_character_maze_progress", "max_unlocked_step")) {
        st.execute(ADD_MAX_UNLOCKED_COLUMN_SQL);
      }
    }
  }

  private static boolean hasColumn(Connection conn, String tableName, String columnName)
      throws SQLException {
    String sql = "PRAGMA table_info(" + tableName + ")";
    try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      while (rs.next()) {
        if (columnName.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  public static int readMaxUnlockedStep(
      Database db, StageReferences.Maze maze, long characterId) throws SQLException {
    if (db == null || maze == null || characterId <= 0L) {
      return 0;
    }
    try (Connection conn = db.open()) {
      return readMaxUnlockedStep(conn, maze, characterId);
    }
  }

  public static int readMaxUnlockedStep(
      Connection conn, StageReferences.Maze maze, long characterId) throws SQLException {
    if (conn == null || maze == null || characterId <= 0L) {
      return 0;
    }
    int initial = initialUnlockedStep(maze);
    String sql =
        "SELECT max_clear_step, max_unlocked_step FROM l025_character_maze_progress WHERE character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return initial;
        }
        int maxClear = Math.max(0, rs.getInt(1));
        int maxUnlocked = Math.max(0, rs.getInt(2));
        if (maxUnlocked > 0) {
          return Math.max(initial, maxUnlocked);
        }
        if (maxClear > 0) {
          return Math.max(initial, nextUnlockedStep(maze, maxClear, false));
        }
        return initial;
      }
    }
  }

  public static int readMaxClearStep(Database db, long characterId) throws SQLException {
    if (db == null || characterId <= 0L) {
      return 0;
    }
    try (Connection conn = db.open()) {
      return readMaxClearStep(conn, characterId);
    }
  }

  public static int readMaxClearStep(Connection conn, long characterId) throws SQLException {
    if (conn == null || characterId <= 0L) {
      return 0;
    }
    String sql = "SELECT max_clear_step FROM l025_character_maze_progress WHERE character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return 0;
        }
        return Math.max(0, rs.getInt(1));
      }
    }
  }

  public static void recordClearStep(
      Connection conn,
      StageReferences.Maze maze,
      long characterId,
      int clearedStep,
      boolean withinTimeLimit) throws SQLException {
    if (conn == null || maze == null || characterId <= 0L || clearedStep < 0) {
      throw new IllegalArgumentException("Invalid maze clear step update");
    }
    int nextUnlocked = nextUnlockedStep(maze, clearedStep, withinTimeLimit);
    String sql =
        "INSERT INTO l025_character_maze_progress("
            + "character_id,max_clear_step,max_unlocked_step,updated_at) "
            + "VALUES(?,?,?,CURRENT_TIMESTAMP) "
            + "ON CONFLICT(character_id) DO UPDATE SET "
            + "max_clear_step=MAX(l025_character_maze_progress.max_clear_step, excluded.max_clear_step), "
            + "max_unlocked_step=MAX(l025_character_maze_progress.max_unlocked_step, excluded.max_unlocked_step), "
            + "updated_at=CURRENT_TIMESTAMP";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setInt(2, clearedStep);
      ps.setInt(3, nextUnlocked);
      ps.executeUpdate();
    }
  }

  public static void recordClearStep(Connection conn, long characterId, int clearedStep)
      throws SQLException {
    if (conn == null || characterId <= 0L || clearedStep < 0) {
      throw new IllegalArgumentException("Invalid maze clear step update");
    }
    String sql =
        "INSERT INTO l025_character_maze_progress(character_id,max_clear_step,updated_at) "
            + "VALUES(?,?,CURRENT_TIMESTAMP) "
            + "ON CONFLICT(character_id) DO UPDATE SET "
            + "max_clear_step=MAX(l025_character_maze_progress.max_clear_step, excluded.max_clear_step), "
            + "updated_at=CURRENT_TIMESTAMP";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setInt(2, clearedStep);
      ps.executeUpdate();
    }
  }

  /**
   * 构造替代 PartyRuntimeService.buildDefaultEligibility 的服务端权威资格提供器，消除 UNLIMITED_STEP 硬编码。
   */
  public static Function<Session, PartyRuntimeService.MemberMazeEligibility>
      createAuthoritativeEligibilityProvider(GameContext ctx, StageReferences.Maze maze) {
    if (ctx == null) {
      return session -> new PartyRuntimeService.MemberMazeEligibility(0L, 0);
    }
    return session -> resolveAuthoritativeEligibility(ctx, maze, session);
  }

  private static PartyRuntimeService.MemberMazeEligibility resolveAuthoritativeEligibility(
      GameContext ctx, StageReferences.Maze maze, Session session) {
    if (session == null || session.characterId() <= 0 || maze == null) {
      return new PartyRuntimeService.MemberMazeEligibility(0L, 0);
    }
    long power = resolveAuthoritativePower(ctx, session);
    try {
      int maxAllowed = readMaxUnlockedStep(ctx.database(), maze, session.characterId());
      return new PartyRuntimeService.MemberMazeEligibility(power, maxAllowed);
    } catch (SQLException failure) {
      return new PartyRuntimeService.MemberMazeEligibility(0L, 0);
    }
  }

  public static long resolveAuthoritativePower(GameContext ctx, Session session) {
    if (ctx == null || session == null || session.characterId() <= 0) {
      return 0L;
    }
    CharacterDao.Character character = ctx.characters().findById(session.characterId());
    if (character == null) {
      return 0L;
    }
    return TownCombatPowerSync.computeAuthoritativeCombatPower(ctx, session, character).orElse(0L);
  }

  private static StrictEntryDecision deny(
      String code, String detail, int maxAllowedStep, long requiredDps) {
    return new StrictEntryDecision(false, code, detail, null, 0, maxAllowedStep, requiredDps);
  }
}
