/* 【模块职责】维护特殊攻击状态机、觉醒能量冷却与持续时间过期、以及房间战斗目标校验。
 * 【上游入口与下游输出】由 P12ProgressionMiscService 委派进入，读写 p12_special_attack_session 并镜像 special_attacks，回填 Serial/TargetSerial。
 * 【线程模型与不变量】建表 DDL 按库在独立预提交事务中幂等完成；状态流转在单次 runAtomic 内执行，业务拒绝抛 BusinessRejectionException。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改状态流转、冷却或目标校验后，运行 SpecialAttackStateMachineRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AwakeningProgressionDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;
import org.jfzr.session.StageRoom;
import org.jfzr.social.community.SocialBody;

/**
 * Authoritative Wave 4 server-side state machine for SpecialAttackSystem
 * ({@code 0x6AB1} Activate, {@code 0x1B23} Start, {@code 0x421F} Inactivate).
 */
public final class SpecialAttackStateService {
  public static final int REQUIRED_GAUGE = 100;
  public static final int MAX_GAUGE = 1000;
  public static final long ACTIVE_DURATION_MS = 15_000L;
  public static final long COOLDOWN_MS = 30_000L;
  public static final String AWAKENING_STATE_KEY = "awakening_unlocked";
  public static final String OVERCOME_STATE_KEY = "overcome_unlocked";
  public static final String AWAKENING_POINTS_STATE_KEY = "awakening_points";
  public static final String SPECIAL_ATTACKS_STATE_KEY = "special_attacks";

  private static final String CREATE_TABLE_DDL =
      "CREATE TABLE IF NOT EXISTS p12_special_attack_session ("
          + "character_id INTEGER PRIMARY KEY,"
          + "state TEXT NOT NULL DEFAULT 'IDLE',"
          + "target_serial INTEGER NOT NULL DEFAULT 0,"
          + "gauge_value INTEGER NOT NULL DEFAULT 0,"
          + "activated_at_ms INTEGER NOT NULL DEFAULT 0,"
          + "expires_at_ms INTEGER NOT NULL DEFAULT 0,"
          + "cooldown_until_ms INTEGER NOT NULL DEFAULT 0,"
          + "trigger_count INTEGER NOT NULL DEFAULT 0,"
          + "updated_at INTEGER NOT NULL DEFAULT 0,"
          + "sector_generation INTEGER NOT NULL DEFAULT 0,"
          + "bound_run_id TEXT NOT NULL DEFAULT '')";

  private static final WeakHashMap<Database, Boolean> SCHEMA_READY = new WeakHashMap<>();
  private static final int CHARACTER_LOCK_STRIPES = 256;
  private static final Object[] CHARACTER_LOCKS = createCharacterLocks();

  public enum State {
    IDLE,
    ACTIVATED,
    STARTED;

    static State fromDb(String raw) {
      if ("ACTIVATED".equals(raw)) {
        return ACTIVATED;
      }
      if ("STARTED".equals(raw)) {
        return STARTED;
      }
      return IDLE;
    }
  }

  public record SessionSnapshot(
      int characterId, State state, int targetSerial, int gaugeValue,
      long activatedAtMs, long expiresAtMs, long cooldownUntilMs, int triggerCount, long updatedAt,
      long sectorGeneration, String boundRunId) {}

  private record TransitionOutcome(
      boolean accepted, String rejectReason, int resolvedTargetSerial) {
    static TransitionOutcome accept(int targetSerial) {
      return new TransitionOutcome(true, "", targetSerial);
    }

    static TransitionOutcome reject(String reason) {
      return new TransitionOutcome(false, reason, 0);
    }
  }

  private static Object[] createCharacterLocks() {
    Object[] locks = new Object[CHARACTER_LOCK_STRIPES];
    for (int i = 0; i < locks.length; i++) {
      locks[i] = new Object();
    }
    return locks;
  }

  private static Object characterLock(int characterId) {
    return CHARACTER_LOCKS[Math.floorMod(characterId, CHARACTER_LOCK_STRIPES)];
  }

  private SpecialAttackStateService() {}

  public static void handle(
      P12WaveStateDao stateDao, int characterId, Session clientSession,
      Packet packet, Map<String, Object> overrides) {
    handle(stateDao, characterId, clientSession, packet, overrides, System.currentTimeMillis());
  }

  public static void handle(
      P12WaveStateDao stateDao, int characterId, Session clientSession,
      Packet packet, Map<String, Object> overrides, long nowMs) {
    SocialBody.require(stateDao != null, "missing state dao");
    SocialBody.require(characterId > 0, "invalid character id");
    Packet business = SocialBody.businessPacket(clientSession, packet);
    SocialBody.require(clientSession.characterId() == characterId, "character mismatch");

    String currentRunId = normalizeRunId(clientSession.dungeonRunId());
    boolean inVillage = clientSession.villageEntry();
    if (inVillage) {
      ensureSchemaPreCommitted(stateDao);
      synchronized (characterLock(characterId)) {
        stateDao.runAtomic(
            true,
            conn -> {
              resetStaleSessionOnSceneChange(conn, characterId, currentRunId, true, nowMs);
              return null;
            });
      }
      throw new BusinessRejectionException("special attack unavailable in village");
    }

    int playerSerial = clientSession.playerSerial();
    StageCombatState combat = requireBoundCombat(clientSession, playerSerial);
    int opcode = business.opcode();
    int requestedTarget = parseTargetSerial(opcode, business.body(), playerSerial);
    if (opcode == P12ProgressionMiscService.OP_SPECIAL_ATTACK_INACTIVATE) {
      SocialBody.require(requestedTarget >= 0, "negative inactivate target");
    }

    ensureSchemaPreCommitted(stateDao);
    TransitionOutcome outcome;
    synchronized (characterLock(characterId)) {
      outcome =
          executeTransition(
              stateDao, characterId, opcode, requestedTarget, combat, currentRunId, nowMs);
    }
    if (!outcome.accepted()) {
      throw new BusinessRejectionException(outcome.rejectReason());
    }
    if (opcode == P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE
        || opcode == P12ProgressionMiscService.OP_SPECIAL_ATTACK_INACTIVATE) {
      overrides.put("Serial", playerSerial);
      overrides.put("TargetSerial", outcome.resolvedTargetSerial());
    }
  }

  private static TransitionOutcome executeTransition(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      int requestedTarget,
      StageCombatState combat,
      String currentRunId,
      long nowMs) {
    boolean[] runtimeConsumed = {false};
    try {
      return stateDao.runAtomic(
          true,
          conn ->
              applyTransition(
                  conn,
                  characterId,
                  opcode,
                  requestedTarget,
                  combat,
                  currentRunId,
                  nowMs,
                  runtimeConsumed));
    } catch (RuntimeException | Error failure) {
      if (runtimeConsumed[0]) {
        Phase8GameplayRouter.chargeServerAwakeningGauge(characterId, REQUIRED_GAUGE);
      }
      throw failure;
    }
  }

  public static void setAwakened(P12WaveStateDao stateDao, int characterId, boolean awakened) {
    SocialBody.require(stateDao != null && characterId > 0, "invalid awakening target");
    stateDao.upsertProgressionState(
        characterId, AWAKENING_STATE_KEY, awakened ? "AWAKENED" : "LOCKED", awakened ? 1 : 0);
  }

  public static void setAwakened(Connection conn, int characterId, boolean awakened)
      throws SQLException {
    SocialBody.require(conn != null && characterId > 0, "invalid awakening target");
    AwakeningProgressionDao.setAwakened(conn, characterId, awakened);
  }

  public static void setOvercome(Connection conn, int characterId, boolean overcome)
      throws SQLException {
    SocialBody.require(conn != null && characterId > 0, "invalid overcome target");
    AwakeningProgressionDao.setOvercome(conn, characterId, overcome);
  }

  public static void addAwakeningPoints(Connection conn, int characterId, int delta)
      throws SQLException {
    SocialBody.require(conn != null && characterId > 0, "invalid awakening points target");
    AwakeningProgressionDao.addAwakeningPoints(conn, characterId, delta);
  }

  /**
   * Authoritative server-side bridge for awakening unlock state.
   *
   * <p>Pending verification: exact business mapping between stock character level / job awakening
   * skill tables and {@code p12_progression_state["awakening_unlocked"]} must be confirmed against
   * character/skill tables; until then, only authoritative server entrypoints may update this flag.
   */
  public static void syncAwakeningUnlock(
      P12WaveStateDao stateDao, int characterId, boolean unlocked) {
    setAwakened(stateDao, characterId, unlocked);
  }
  public static void chargeGauge(
      P12WaveStateDao stateDao, int characterId, int gaugeValue, long nowMs) {
    SocialBody.require(stateDao != null && characterId > 0, "invalid gauge target");
    int clamped = Math.max(0, Math.min(MAX_GAUGE, gaugeValue));
    ensureSchemaPreCommitted(stateDao);
    stateDao.runAtomic(true, conn -> {
      ensureRowExists(conn, characterId, nowMs);
      String sql = "UPDATE p12_special_attack_session SET gauge_value=?, updated_at=? WHERE character_id=?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, clamped);
        ps.setLong(2, nowMs);
        ps.setInt(3, characterId);
        ps.executeUpdate();
      }
      return null;
    });
  }

  public static int chargeGaugeDelta(
      P12WaveStateDao stateDao, int characterId, int delta, long nowMs) {
    SocialBody.require(stateDao != null && characterId > 0, "invalid gauge target");
    ensureSchemaPreCommitted(stateDao);
    return stateDao.runAtomic(true, conn -> {
      ensureRowExists(conn, characterId, nowMs);
      SessionSnapshot current = readRow(conn, characterId);
      if (delta <= 0) {
        return current.gaugeValue();
      }
      long sum = (long) current.gaugeValue() + delta;
      int nextGauge = (int) Math.min(MAX_GAUGE, sum);
      String sql = "UPDATE p12_special_attack_session SET gauge_value=?, updated_at=? WHERE character_id=?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, nextGauge);
        ps.setLong(2, nowMs);
        ps.setInt(3, characterId);
        ps.executeUpdate();
      }
      return nextGauge;
    });
  }

  public static boolean resetActiveSession(
      P12WaveStateDao stateDao, int characterId, long nowMs) {
    SocialBody.require(stateDao != null && characterId > 0, "invalid reset target");
    ensureSchemaPreCommitted(stateDao);
    synchronized (characterLock(characterId)) {
      return stateDao.runAtomic(true, conn -> {
        SessionSnapshot current = readRow(conn, characterId);
        if (current.state() != State.ACTIVATED && current.state() != State.STARTED) {
          return false;
        }
        expireToIdle(conn, current, nowMs);
        return true;
      });
    }
  }

  public static SessionSnapshot loadSnapshot(P12WaveStateDao stateDao, int characterId) {
    return loadSnapshot(stateDao, characterId, System.currentTimeMillis());
  }

  public static SessionSnapshot loadSnapshot(
      P12WaveStateDao stateDao, int characterId, long nowMs) {
    SocialBody.require(stateDao != null && characterId > 0, "invalid snapshot target");
    ensureSchemaPreCommitted(stateDao);
    synchronized (characterLock(characterId)) {
      return stateDao.runAtomic(true, conn -> {
        SessionSnapshot current = readRow(conn, characterId);
        if (current.expiresAtMs() > 0L && nowMs >= current.expiresAtMs()) {
          return expireToIdle(conn, current, nowMs);
        }
        return current;
      });
    }
  }

  private static StageCombatState requireBoundCombat(Session clientSession, int playerSerial) {
    SocialBody.require(playerSerial > 0, "no player in scene");
    SocialBody.require(!clientSession.villageEntry(), "special attack forbidden in village");
    SocialBody.require(isLivingHp(clientSession.combatPlayerHp()), "player is dead");
    StageRoom room = clientSession.stageRoom();
    SocialBody.require(room != null, "no bound stage room");
    StageCombatState combat = room.combat();
    SocialBody.require(combat != null && combat.playerSerial() == playerSerial, "outside bound combat room");
    return combat;
  }

  private static boolean isLivingHp(double hp) {
    return Double.isFinite(hp) && (hp > 0.0 || hp == -1.0);
  }

  private static boolean hasLivingMonster(StageCombatState combat, Map<Integer, String> monsters) {
    for (int serial : monsters.keySet()) {
      if (isLivingHp(combat.monsterHp(serial))) {
        return true;
      }
    }
    return false;
  }

  private static boolean isLivingTarget(
      StageCombatState combat, Map<Integer, String> monsters, int targetSerial) {
    return targetSerial > 0
        && monsters.containsKey(targetSerial)
        && isLivingHp(combat.monsterHp(targetSerial));
  }

  private static int parseTargetSerial(int opcode, byte[] body, int playerSerial) {
    boolean supported = opcode == P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE
        || opcode == P12ProgressionMiscService.OP_SPECIAL_ATTACK_START
        || opcode == P12ProgressionMiscService.OP_SPECIAL_ATTACK_INACTIVATE;
    SocialBody.require(supported, "unsupported special attack opcode");
    SocialBody.require(body.length == 4 || body.length == 8, "invalid special attack payload");
    PacketReader reader = new PacketReader(body);
    if (body.length == 8) {
      int claimedSerial = (int) reader.u32();
      SocialBody.require(claimedSerial == playerSerial, "mismatched attacker serial");
    }
    return (int) reader.u32();
  }

  private static void ensureSchemaPreCommitted(P12WaveStateDao stateDao) {
    Database database = stateDao.database();
    synchronized (SCHEMA_READY) {
      if (Boolean.TRUE.equals(SCHEMA_READY.get(database))) {
        return;
      }
    }
    stateDao.runAtomic(true, conn -> {
      try (Statement st = conn.createStatement()) {
        st.execute(CREATE_TABLE_DDL);
        boolean hasBoundRunId = false;
        try (ResultSet rs = st.executeQuery("PRAGMA table_info(p12_special_attack_session)")) {
          while (rs.next()) {
            if ("bound_run_id".equalsIgnoreCase(rs.getString("name"))) {
              hasBoundRunId = true;
              break;
            }
          }
        }
        if (!hasBoundRunId) {
          st.execute(
              "ALTER TABLE p12_special_attack_session "
                  + "ADD COLUMN bound_run_id TEXT NOT NULL DEFAULT ''");
        }
      }
      ensureSectorGenerationColumn(conn);
      return null;
    });
    synchronized (SCHEMA_READY) {
      SCHEMA_READY.put(database, Boolean.TRUE);
    }
  }

  private static void ensureSectorGenerationColumn(Connection conn) throws SQLException {
    boolean present = false;
    try (PreparedStatement ps = conn.prepareStatement("PRAGMA table_info(p12_special_attack_session)");
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        if ("sector_generation".equalsIgnoreCase(rs.getString("name"))) {
          present = true;
          break;
        }
      }
    }
    if (!present) {
      try (Statement st = conn.createStatement()) {
        st.execute(
            "ALTER TABLE p12_special_attack_session "
                + "ADD COLUMN sector_generation INTEGER NOT NULL DEFAULT 0");
      }
    }
  }

  private static String normalizeRunId(String runId) {
    return runId == null ? "" : runId;
  }

  private static boolean isSceneChanged(
      SessionSnapshot current, String currentRunId, boolean inVillage) {
    if (current.state() != State.ACTIVATED && current.state() != State.STARTED) {
      return false;
    }
    if (inVillage) {
      return true;
    }
    return !normalizeRunId(current.boundRunId()).equals(normalizeRunId(currentRunId));
  }

  private static SessionSnapshot resetStaleSessionOnSceneChange(
      Connection conn, int characterId, String currentRunId, boolean inVillage, long nowMs)
      throws SQLException {
    SessionSnapshot current = readRow(conn, characterId);
    if (!isSceneChanged(current, currentRunId, inVillage)) {
      return current;
    }
    return expireToIdle(conn, current, nowMs);
  }

  private static TransitionOutcome applyTransition(
      Connection conn, int characterId, int opcode, int requestedTarget,
      StageCombatState combat, String currentRunId, long nowMs, boolean[] runtimeConsumed)
      throws SQLException {
    ensureRowExists(conn, characterId, nowMs);
    SessionSnapshot current = readRow(conn, characterId);
    if (isSceneChanged(current, currentRunId, false)) {
      current = expireToIdle(conn, current, nowMs);
    }
    State previousState = current.state();
    int previousTargetSerial = current.targetSerial();
    boolean expired = current.expiresAtMs() > 0L && nowMs >= current.expiresAtMs();
    if (expired) {
      current = expireToIdle(conn, current, nowMs);
    }
    long sectorGeneration = combat.sectorEntryGeneration();
    boolean sectorChanged =
        current.state() != State.IDLE && current.sectorGeneration() != sectorGeneration;
    if (sectorChanged) {
      current = expireToIdle(conn, current, nowMs);
    }
    if (opcode == P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE) {
      return handleActivate(conn, current, requestedTarget, combat, sectorGeneration, currentRunId, nowMs);
    }
    if (opcode == P12ProgressionMiscService.OP_SPECIAL_ATTACK_START) {
      return handleStart(
          conn, current, requestedTarget, combat, sectorGeneration, nowMs,
          expired, sectorChanged, runtimeConsumed);
    }
    return handleInactivate(
        conn, current, requestedTarget, nowMs, expired, sectorChanged, previousState,
        previousTargetSerial);
  }

  private static TransitionOutcome handleActivate(
      Connection conn, SessionSnapshot current, int requestedTarget,
      StageCombatState combat, long sectorGeneration, String currentRunId, long nowMs)
      throws SQLException {
    Map<Integer, String> monsters = combat.monsterSerials();
    if (requestedTarget < 0) {
      return TransitionOutcome.reject("negative special attack target");
    }
    if (!hasLivingMonster(combat, monsters)) {
      return TransitionOutcome.reject("no living target in combat room");
    }
    if (requestedTarget > 0 && !isLivingTarget(combat, monsters, requestedTarget)) {
      return TransitionOutcome.reject("target not in combat room");
    }
    if (current.state() != State.IDLE) {
      return TransitionOutcome.reject("special attack already active");
    }
    if (!isAwakened(conn, current.characterId())) {
      return TransitionOutcome.reject("awakening precondition not met");
    }
    if (nowMs < current.cooldownUntilMs()) {
      return TransitionOutcome.reject("special attack on cooldown");
    }
    long runtimeGauge = Phase8GameplayRouter.serverAwakeningGauge(current.characterId());
    int effectiveGauge = Math.max(current.gaugeValue(), clampGauge(runtimeGauge));
    if (effectiveGauge < REQUIRED_GAUGE) {
      return TransitionOutcome.reject("insufficient special attack gauge");
    }
    updateSession(
        conn, current.characterId(), State.ACTIVATED, requestedTarget, current.gaugeValue(),
        nowMs, nowMs + ACTIVE_DURATION_MS, current.cooldownUntilMs(), current.triggerCount(),
        nowMs, sectorGeneration, normalizeRunId(currentRunId));
    return TransitionOutcome.accept(requestedTarget);
  }

  private static TransitionOutcome handleStart(
      Connection conn, SessionSnapshot current, int requestedTarget,
      StageCombatState combat, long sectorGeneration, long nowMs,
      boolean expired, boolean sectorChanged, boolean[] runtimeConsumed) throws SQLException {
    if (expired) {
      return TransitionOutcome.reject("special attack expired");
    }
    if (sectorChanged) {
      return TransitionOutcome.reject("special attack sector changed");
    }
    if (current.state() != State.ACTIVATED) {
      return TransitionOutcome.reject("special attack not activated");
    }
    if (!isLivingTarget(combat, combat.monsterSerials(), requestedTarget)) {
      return TransitionOutcome.reject("invalid special attack target");
    }
    if (current.targetSerial() > 0 && requestedTarget != current.targetSerial()) {
      return TransitionOutcome.reject("mismatched special attack target");
    }
    int characterId = current.characterId();
    long runtimeBefore = Phase8GameplayRouter.serverAwakeningGauge(characterId);
    boolean useRuntime = clampGauge(runtimeBefore) >= REQUIRED_GAUGE;
    if (!useRuntime && current.gaugeValue() < REQUIRED_GAUGE) {
      return TransitionOutcome.reject("insufficient special attack gauge");
    }
    if (useRuntime) {
      String rejectReason = tryConsumeRuntimeGauge(characterId, runtimeBefore, nowMs);
      if (rejectReason != null) {
        return TransitionOutcome.reject(rejectReason);
      }
      runtimeConsumed[0] = true;
    }
    int nextGauge = useRuntime ? current.gaugeValue() : current.gaugeValue() - REQUIRED_GAUGE;
    long clampedExpiresAtMs =
        current.expiresAtMs() > 0L
            ? Math.min(current.expiresAtMs(), nowMs + ACTIVE_DURATION_MS)
            : nowMs + ACTIVE_DURATION_MS;
    int nextTriggers = current.triggerCount() + 1;
    updateSession(
        conn, characterId, State.STARTED, requestedTarget, nextGauge,
        current.activatedAtMs(), clampedExpiresAtMs, nowMs + COOLDOWN_MS, nextTriggers,
        nowMs, sectorGeneration, normalizeRunId(current.boundRunId()));
    mirrorProgressionState(conn, characterId, State.STARTED.name(), nextTriggers, nowMs);
    return TransitionOutcome.accept(requestedTarget);
  }

  private static String tryConsumeRuntimeGauge(int characterId, long runtimeBefore, long nowMs) {
    if (Phase8GameplayRouter.isAwakeningModeActive(characterId, nowMs)) {
      return "awakening mode active";
    }
    long runtimeAfter =
        Phase8GameplayRouter.consumeServerAwakeningGauge(characterId, REQUIRED_GAUGE);
    boolean awakeningActiveAfter = Phase8GameplayRouter.isAwakeningModeActive(characterId, nowMs);
    if (awakeningActiveAfter) {
      return "awakening mode active";
    }
    if (runtimeAfter > runtimeBefore - REQUIRED_GAUGE) {
      long actualDeducted = Math.max(0L, runtimeBefore - runtimeAfter);
      if (actualDeducted > 0L) {
        Phase8GameplayRouter.chargeServerAwakeningGauge(characterId, actualDeducted);
      }
      return "insufficient special attack gauge";
    }
    return null;
  }

  private static int clampGauge(long value) {
    if (value <= 0L) {
      return 0;
    }
    return (int) Math.min(MAX_GAUGE, value);
  }

  private static TransitionOutcome handleInactivate(
      Connection conn, SessionSnapshot current, int requestedTarget, long nowMs,
      boolean expired, boolean sectorChanged, State previousState, int previousTargetSerial)
      throws SQLException {
    if (expired && (previousState == State.ACTIVATED || previousState == State.STARTED)) {
      int replyTarget = previousTargetSerial > 0 ? previousTargetSerial : requestedTarget;
      return TransitionOutcome.accept(replyTarget);
    }
    if (sectorChanged) {
      return TransitionOutcome.reject("special attack sector changed");
    }
    if (current.state() == State.IDLE) {
      return TransitionOutcome.reject("special attack not active");
    }
    if (requestedTarget > 0 && current.targetSerial() > 0 && requestedTarget != current.targetSerial()) {
      return TransitionOutcome.reject("mismatched inactivate target");
    }
    int replyTarget = current.targetSerial() > 0 ? current.targetSerial() : requestedTarget;
    long nextCooldown =
        current.state() == State.ACTIVATED || current.cooldownUntilMs() <= nowMs
            ? Math.max(current.cooldownUntilMs(), nowMs + COOLDOWN_MS)
            : current.cooldownUntilMs();
    updateSession(
        conn, current.characterId(), State.IDLE, 0, current.gaugeValue(),
        0L, 0L, nextCooldown, current.triggerCount(), nowMs, 0L, "");
    mirrorProgressionState(
        conn, current.characterId(), State.IDLE.name(), current.triggerCount(), nowMs);
    return TransitionOutcome.accept(replyTarget);
  }

  private static long resolveIdleCooldownUntilMs(SessionSnapshot current, long nowMs) {
    if (current.state() != State.ACTIVATED) {
      return current.cooldownUntilMs();
    }
    boolean naturalExpiry = current.expiresAtMs() > 0L && nowMs >= current.expiresAtMs();
    long cooldownBase = naturalExpiry ? current.expiresAtMs() : nowMs;
    return Math.max(current.cooldownUntilMs(), cooldownBase + COOLDOWN_MS);
  }

  private static SessionSnapshot expireToIdle(
      Connection conn, SessionSnapshot current, long nowMs) throws SQLException {
    long nextCooldown = resolveIdleCooldownUntilMs(current, nowMs);
    updateSession(
        conn, current.characterId(), State.IDLE, 0, current.gaugeValue(),
        0L, 0L, nextCooldown, current.triggerCount(), nowMs, 0L, "");
    mirrorProgressionState(
        conn, current.characterId(), State.IDLE.name(), current.triggerCount(), nowMs);
    return new SessionSnapshot(
        current.characterId(), State.IDLE, 0, current.gaugeValue(),
        0L, 0L, nextCooldown, current.triggerCount(), nowMs, 0L, "");
  }

  private static boolean isAwakened(Connection conn, int characterId) throws SQLException {
    String sql =
        "SELECT level_value FROM p12_progression_state "
            + "WHERE character_id=? AND state_key=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, AWAKENING_STATE_KEY);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) > 0;
      }
    }
  }

  private static void ensureRowExists(Connection conn, int characterId, long nowMs)
      throws SQLException {
    String sql =
        "INSERT OR IGNORE INTO p12_special_attack_session "
            + "(character_id, state, target_serial, gauge_value, activated_at_ms, "
            + "expires_at_ms, cooldown_until_ms, trigger_count, updated_at, sector_generation) "
            + "VALUES (?, 'IDLE', 0, 0, 0, 0, 0, 0, ?, 0)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setLong(2, nowMs);
      ps.executeUpdate();
    }
  }

  private static SessionSnapshot readRow(Connection conn, int characterId) throws SQLException {
    String sql =
        "SELECT state, target_serial, gauge_value, activated_at_ms, expires_at_ms, "
            + "cooldown_until_ms, trigger_count, updated_at, sector_generation, bound_run_id "
            + "FROM p12_special_attack_session WHERE character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new SessionSnapshot(characterId, State.IDLE, 0, 0, 0L, 0L, 0L, 0, 0L, 0L, "");
        }
        return new SessionSnapshot(
            characterId, State.fromDb(rs.getString(1)), rs.getInt(2), rs.getInt(3),
            rs.getLong(4), rs.getLong(5), rs.getLong(6), rs.getInt(7), rs.getLong(8),
            rs.getLong(9), normalizeRunId(rs.getString(10)));
      }
    }
  }

  private static void updateSession(
      Connection conn, int characterId, State state, int targetSerial, int gaugeValue,
      long activatedAtMs, long expiresAtMs, long cooldownUntilMs, int triggerCount,
      long updatedAt, long sectorGeneration, String boundRunId) throws SQLException {
    String sql =
        "UPDATE p12_special_attack_session "
            + "SET state=?, target_serial=?, gauge_value=?, activated_at_ms=?, "
            + "expires_at_ms=?, cooldown_until_ms=?, trigger_count=?, updated_at=?, "
            + "sector_generation=?, bound_run_id=? WHERE character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, state.name());
      ps.setInt(2, targetSerial);
      ps.setInt(3, gaugeValue);
      ps.setLong(4, activatedAtMs);
      ps.setLong(5, expiresAtMs);
      ps.setLong(6, cooldownUntilMs);
      ps.setInt(7, triggerCount);
      ps.setLong(8, updatedAt);
      ps.setLong(9, sectorGeneration);
      ps.setString(10, normalizeRunId(boundRunId));
      ps.setInt(11, characterId);
      ps.executeUpdate();
    }
  }

  private static void mirrorProgressionState(
      Connection conn, int characterId, String stateValue, int triggerCount, long nowMs)
      throws SQLException {
    String sql =
        "INSERT INTO p12_progression_state "
            + "(character_id, state_key, state_value, level_value, updated_at) "
            + "VALUES (?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id, state_key) DO UPDATE SET "
            + "state_value=excluded.state_value, level_value=excluded.level_value, "
            + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, SPECIAL_ATTACKS_STATE_KEY);
      ps.setString(3, stateValue);
      ps.setInt(4, triggerCount);
      ps.setLong(5, nowMs);
      ps.executeUpdate();
    }
  }
}
