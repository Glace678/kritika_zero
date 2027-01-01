// 【模块职责】封装重挑战平行迷宫 8 参解锁层硬校验、0xBDD4/0xD20F 统一入口互斥锁与活动本限次挂载辅助。
// 【上游入口与下游输出】供 StageLobbyStateStore（L622-L630、L740、L751-L765）与 StageLifecycleRouter 1 行接线调用；只读查询迷宫解锁进度表并复用 ParallelMazeRules 与 L084_EventLimitTxnGuard。
// 【线程模型与不变量】所有锁表读写在单监视器下原子完成，使用 WeakHashMap<Session> 防断线泄漏；重入即拒绝不死锁，未解锁层默认 fail-closed 拒绝且不改原版层数与消耗规则。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整解锁层读取或互斥锁逻辑后运行 org.jfzr.redteam.race.L084_RechallengeMazeLimitRaceTest 与 python3 server-source/build.py。

package org.jfzr.redteam.guards;

import java.lang.ref.WeakReference;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.TownCombatPowerSync;
import org.jfzr.session.Session;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageEntryResourceTxn;
import org.jfzr.world.stage.StageReferences;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L084_RechallengeMazeLimitGuard {
  private static final Logger log = LoggerFactory.getLogger(L084_RechallengeMazeLimitGuard.class);
  private static final Object LOCK = new Object();
  private static final AtomicLong NEXT_GENERATION = new AtomicLong(1L);
  private static final WeakHashMap<Session, UnifiedEntryLease> SESSION_LEASES = new WeakHashMap<>();
  private static final ConcurrentHashMap<Integer, UnifiedEntryLease> CHARACTER_LEASES =
      new ConcurrentHashMap<>();

  public enum EntryChannel {
    STAGE_ENTER_0XD20F,
    RECHALLENGE_0XBDD4
  }

  public static final class UnifiedEntryLease implements AutoCloseable {
    private final WeakReference<Session> sessionRef;
    private final int characterId;
    private final EntryChannel channel;
    private final long generation;
    private final AtomicBoolean active = new AtomicBoolean(true);

    private UnifiedEntryLease(
        Session session, int characterId, EntryChannel channel, long generation) {
      this.sessionRef = session == null ? null : new WeakReference<>(session);
      this.characterId = characterId;
      this.channel = channel;
      this.generation = generation;
    }

    public int characterId() {
      return characterId;
    }

    public EntryChannel channel() {
      return channel;
    }

    public long generation() {
      return generation;
    }

    public boolean isActive() {
      return active.get();
    }

    private void invalidate() {
      active.set(false);
    }

    @Override
    public void close() {
      if (!active.compareAndSet(true, false)) {
        return;
      }
      Session session = sessionRef == null ? null : sessionRef.get();
      synchronized (LOCK) {
        if (session != null && SESSION_LEASES.get(session) == this) {
          SESSION_LEASES.remove(session);
        }
        CHARACTER_LEASES.remove(characterId, this);
      }
    }
  }

  private L084_RechallengeMazeLimitGuard() {}

  /**
   * 对应 StageLobbyStateStore.verifyRechallengeMaze（L751-L765）的 1 行替换入口：
   * 读取角色权威已解锁最高迷宫层并调用 8 参 ParallelMazeRules.verifyEntry。
   */
  public static ParallelMazeRules.EntryCheck verifyRechallengeMaze(
      GameContext context,
      Session clientSession,
      int characterId,
      String stageContext,
      StageReferences.Maze maze) {
    if (maze == null || stageContext == null || !maze.id().equals(stageContext)) {
      return new ParallelMazeRules.EntryCheck(true, "non-maze", null, 0, 0, false);
    }
    int requestedStep = resolveRequestedMazeStep(clientSession, maze);
    Database db = context == null ? null : context.database();
    int maxUnlockedStep = resolveMaxUnlockedStep(db, characterId, maze);
    long combatPower = computeAuthoritativeCombatPower(context, clientSession, characterId);
    return ParallelMazeRules.verifyEntry(
        maze, stageContext, true, maxUnlockedStep, requestedStep, 0, false, combatPower);
  }

  /** 显式传入数据库、请求层数与权威战力的 8 参校验入口。 */
  public static ParallelMazeRules.EntryCheck verifyRechallengeMaze(
      Database db,
      StageReferences.Maze maze,
      String stageContext,
      int characterId,
      int requestedStep,
      long combatPower) {
    if (maze == null || stageContext == null || !maze.id().equals(stageContext)) {
      return new ParallelMazeRules.EntryCheck(true, "non-maze", null, 0, 0, false);
    }
    int maxUnlockedStep = resolveMaxUnlockedStep(db, characterId, maze);
    return ParallelMazeRules.verifyEntry(
        maze, stageContext, true, maxUnlockedStep, requestedStep, 0, false, combatPower);
  }

  /** 纯规则 8 参校验入口（显式传入权威 maxUnlockedStep）。 */
  public static ParallelMazeRules.EntryCheck verifyRechallengeMaze(
      StageReferences.Maze maze,
      String stageContext,
      int maxUnlockedStep,
      int requestedStep,
      long combatPower) {
    if (maze == null || stageContext == null || !maze.id().equals(stageContext)) {
      return new ParallelMazeRules.EntryCheck(true, "non-maze", null, 0, 0, false);
    }
    return ParallelMazeRules.verifyEntry(
        maze, stageContext, true, maxUnlockedStep, requestedStep, 0, false, combatPower);
  }

  /** 解析重挑战请求的迷宫阶层：高位篡改值原样透传给 8 参 verifyEntry 拒绝，未设置时取最小配置层。 */
  public static int resolveRequestedMazeStep(Session clientSession, StageReferences.Maze maze) {
    int diff = clientSession == null ? 0 : clientSession.dungeonDifficulty();
    if (diff > 0) {
      return diff;
    }
    return ParallelMazeRules.initialUnlockedStep(maze);
  }

  /**
   * 只读汇总角色权威已解锁最高平行迷宫阶层：
   * 综合 party_maze_progress、p12_progression_state、l025_character_maze_progress 与初始解锁层。
   */
  public static int resolveMaxUnlockedStep(
      Database db, int characterId, StageReferences.Maze maze) {
    if (maze == null || characterId <= 0) {
      return 0;
    }
    int baseline = ParallelMazeRules.initialUnlockedStep(maze);
    if (db == null) {
      return baseline;
    }
    try (Connection conn = db.open()) {
      int best = baseline;
      best = Math.max(best, readPartyMazeUnlockedStep(conn, characterId));
      best = Math.max(best, readProgressionUnlockedStep(conn, characterId, maze));
      best = Math.max(best, readL025UnlockedStep(conn, characterId, maze));
      return best;
    } catch (SQLException | RuntimeException failure) {
      log.warn(
          "[rechallenge-maze-guard] unlocked step lookup failed char={}: {}",
          characterId,
          failure.getMessage());
      return baseline;
    }
  }

  /**
   * 尝试获取 0xBDD4 与 0xD20F 共享的会话+角色双维度非阻塞互斥租约；任一维度占用即刻返回 empty。
   */
  public static Optional<UnifiedEntryLease> tryAcquireUnifiedEntry(
      Session session, int characterId, EntryChannel channel) {
    if (characterId <= 0 || channel == null) {
      return Optional.empty();
    }
    if (session != null && session.isRevoked()) {
      return Optional.empty();
    }
    synchronized (LOCK) {
      if (isConflictLocked(session, characterId)) {
        return Optional.empty();
      }
      long generation = NEXT_GENERATION.getAndIncrement();
      UnifiedEntryLease lease = new UnifiedEntryLease(session, characterId, channel, generation);
      if (session != null) {
        SESSION_LEASES.put(session, lease);
      }
      CHARACTER_LEASES.put(characterId, lease);
      return Optional.of(lease);
    }
  }

  /** 通用统一入口互斥执行辅助，供 0xD20F 与 0xBDD4 路径共用。 */
  public static boolean runWithUnifiedEntryLock(
      Session session, int characterId, EntryChannel channel, Runnable action) {
    if (action == null) {
      return false;
    }
    Optional<UnifiedEntryLease> acquired = tryAcquireUnifiedEntry(session, characterId, channel);
    if (acquired.isEmpty()) {
      return false;
    }
    try (UnifiedEntryLease ignored = acquired.get()) {
      action.run();
      return true;
    }
  }

  /**
   * 对应 StageLobbyStateStore.handleRequestRechallenge（L622-L630）的 1 行替换入口：
   * 统一复用跨 0xBDD4/0xD20F 互斥租约，冲突时置 Result=1 并立即返回 false。
   */
  public static boolean runRechallengeWithUnifiedLock(
      Session clientSession,
      int characterId,
      Map<String, Object> overrides,
      Runnable lockedAction) {
    boolean ran =
        runWithUnifiedEntryLock(
            clientSession, characterId, EntryChannel.RECHALLENGE_0XBDD4, lockedAction);
    if (!ran && overrides != null) {
      overrides.put("Result", 1);
    }
    return ran;
  }

  /** 对应 StageLobbyStateStore.executeUnifiedRechallengeTxn（L740）的 1 行活动本限次挂载辅助。 */
  public static StageEntryResourceTxn.BeforeCommitHook wrapEventLimitBeforeCommit(
      Session clientSession,
      int characterId,
      String stageContext,
      StageEntryResourceTxn.BeforeCommitHook delegate) {
    long accountId = clientSession == null ? 0L : clientSession.accountId();
    return L084_EventLimitTxnGuard.wrapBeforeCommit(accountId, characterId, stageContext, delegate);
  }

  /** 查询会话或角色当前是否被 0xBDD4/0xD20F 统一互斥锁占用。 */
  public static boolean isEntryLocked(Session session, int characterId) {
    synchronized (LOCK) {
      return isConflictLocked(session, characterId);
    }
  }

  /** 切角或断线重置时强制释放会话关联的统一入口租约，防止锁泄漏。 */
  public static void releaseOnSessionReset(Session session) {
    if (session == null) {
      return;
    }
    synchronized (LOCK) {
      UnifiedEntryLease removed = SESSION_LEASES.remove(session);
      if (removed != null) {
        removed.invalidate();
        CHARACTER_LEASES.remove(removed.characterId, removed);
      }
    }
  }

  private static boolean isConflictLocked(Session session, int characterId) {
    if (session != null) {
      UnifiedEntryLease existing = SESSION_LEASES.get(session);
      if (existing != null && existing.active.get()) {
        return true;
      }
    }
    if (characterId > 0) {
      UnifiedEntryLease existing = CHARACTER_LEASES.get(characterId);
      return existing != null && existing.active.get();
    }
    return false;
  }

  private static int readPartyMazeUnlockedStep(Connection conn, int characterId)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "party_maze_progress")) {
      return 0;
    }
    String sql = "SELECT max_unlocked_step FROM party_maze_progress WHERE character_id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Math.max(0, rs.getInt(1)) : 0;
      }
    }
  }

  private static int readProgressionUnlockedStep(
      Connection conn, int characterId, StageReferences.Maze maze) throws SQLException {
    if (!TradeModels.tableExists(conn, "p12_progression_state")) {
      return 0;
    }
    String sql =
        "SELECT state_key, level_value FROM p12_progression_state WHERE character_id = ? "
            + "AND state_key IN ('parallel_maze_unlocked_step','parallel_maze_max_step',"
            + "'parallel_maze_max_clear_step')";
    int best = 0;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          int unlocked = decodeProgressionRow(rs.getString(1), rs.getInt(2), maze);
          best = Math.max(best, unlocked);
        }
      }
    }
    return best;
  }

  private static int decodeProgressionRow(String key, int rawValue, StageReferences.Maze maze) {
    int val = Math.max(0, rawValue);
    if ("parallel_maze_max_clear_step".equals(key)) {
      return val > 0 ? ParallelMazeRules.nextUnlockedStep(maze, val, false) : 0;
    }
    return val;
  }

  private static int readL025UnlockedStep(
      Connection conn, int characterId, StageReferences.Maze maze) throws SQLException {
    if (!TradeModels.tableExists(conn, "l025_character_maze_progress")) {
      return 0;
    }
    String sql =
        "SELECT max_clear_step FROM l025_character_maze_progress WHERE character_id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return 0;
        }
        int cleared = Math.max(0, rs.getInt(1));
        return cleared > 0 ? ParallelMazeRules.nextUnlockedStep(maze, cleared, false) : 0;
      }
    }
  }

  private static long computeAuthoritativeCombatPower(
      GameContext context, Session clientSession, int characterId) {
    if (context == null || clientSession == null || characterId <= 0) {
      return 0L;
    }
    try {
      var character = context.characters().findById((long) characterId);
      if (character == null) {
        return 0L;
      }
      return TownCombatPowerSync.computeAuthoritativeCombatPower(
              context, clientSession, character)
          .orElse(0L);
    } catch (RuntimeException failure) {
      log.warn(
          "[rechallenge-maze-guard] combat power lookup failed char={}: {}",
          characterId,
          failure.getMessage());
      return 0L;
    }
  }
}
