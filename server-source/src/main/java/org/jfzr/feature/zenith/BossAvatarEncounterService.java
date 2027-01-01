/* 【模块职责】基于原版 RoleCombatInfo.xml 实现“魔王降临”可操控领主化身战斗会话与职业职责映射。
 * 【上游入口与下游输出】读取 Common/Database/RoleCombatInfo.xml，提供开局、领主施法、受击狂暴与安全退场。
 * 【线程模型与不变量】目录加载后不可变；会话按房间隔离，退场时归零化身状态，绝不污染角色常驻面板。
 * 【安全修改指南（供人类与轻量 AI 阅读）】禁用 XML DTD，新增领主技能冷却须保持正数并复跑回归。
 */

package org.jfzr.feature.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

public final class BossAvatarEncounterService {
  public static final int MAX_DAILY_ATTEMPTS = 3;
  public static final double PHASE_2_THRESHOLD = 0.70;
  public static final double PHASE_3_ENRAGED_THRESHOLD = 0.40;
  public static final long MIN_AUTHORITATIVE_COOLDOWN_MS = 1500L;
  public static final long DEFAULT_AUTHORITATIVE_COOLDOWN_MS = 3000L;
  public static final long GLOBAL_CAST_LOCK_MS = 500L;
  public static final double MAX_CHARGE = 100.0;
  public static final double MAX_SINGLE_CHARGE_DELTA = 25.0;
  private static final String DEFAULT_UNTRACKED_CYCLE = "__DEFAULT__";
  public static final long DEFAULT_MAX_TRANSFORM_DURATION_MS = 180_000L;
  private static final long TERMINATED_RETENTION_MS = 3_600_000L;
  private static final int MAX_TRACKED_SESSIONS = 4096;
  private static final int PLAYER_LOCK_STRIPES = 64;

  public enum BossPhase {
    PHASE_1_NORMAL,
    PHASE_2_PRESSURE,
    PHASE_3_ENRAGED,
    DEFEATED,
    ABANDONED
  }

  public enum PhaseMechanic {
    STANDARD_ASSAULT,
    SHIELD_SURGE,
    BERSERK_BARRAGE,
    TERMINATED
  }

  public record ScalingProfile(
      int challengerCount,
      double hpMultiplier,
      double damageMultiplier,
      double superArmorRatio,
      boolean soloMode) {}

  public record EncounterReward(
      boolean claimed,
      boolean alreadyClaimed,
      String sessionId,
      long playerId,
      int gold,
      int tokens) {}

  public record RoleCombatDefinition(String id, Map<String, String> roleSkillMap) {}

  public record AvatarSession(
      String sessionId,
      String encounterId,
      long avatarPlayerId,
      int challengerCount,
      double maxHp,
      double currentHp,
      double superArmor,
      boolean enraged,
      boolean active,
      Map<String, Long> skillReadyAtMs,
      BossPhase phase,
      PhaseMechanic mechanic,
      long lastEventMs,
      long globalCastReadyAtMs) {
    public AvatarSession(
        String sessionId,
        String encounterId,
        long avatarPlayerId,
        int challengerCount,
        double maxHp,
        double currentHp,
        double superArmor,
        boolean enraged,
        boolean active,
        Map<String, Long> skillReadyAtMs,
        BossPhase phase,
        PhaseMechanic mechanic) {
      this(sessionId, encounterId, avatarPlayerId, challengerCount, maxHp, currentHp,
          superArmor, enraged, active, skillReadyAtMs, phase, mechanic, 0L, 0L);
    }
  }

  private static final class AuthoritativeSession {
    final String sessionId;
    final String encounterId;
    final long avatarPlayerId;
    final int challengerCount;
    final double maxHp;
    final Set<Long> participants;
    double currentHp;
    double superArmor;
    boolean enraged;
    boolean active;
    BossPhase phase;

    AuthoritativeSession(AvatarSession initial) {
      this.sessionId = initial.sessionId();
      this.encounterId = initial.encounterId();
      this.avatarPlayerId = initial.avatarPlayerId();
      this.challengerCount = initial.challengerCount();
      this.maxHp = initial.maxHp();
      this.participants = new HashSet<>();
      this.participants.add(initial.avatarPlayerId());
      this.currentHp = initial.currentHp();
      this.superArmor = initial.superArmor();
      this.enraged = initial.enraged();
      this.active = initial.active();
      this.phase = initial.phase();
    }
  }

  private record TrackedSession(
      AvatarSession session,
      long startedAtMs,
      long expiresAtMs,
      long version,
      long endedAtMs,
      long firstCastNowMs,
      long lastCastNowMs,
      String revocationReason) {
    TrackedSession withSession(AvatarSession next, long nextFirstCast, long nextLastCast) {
      return new TrackedSession(
          next, startedAtMs, expiresAtMs, version + 1L, 0L, nextFirstCast, nextLastCast, null);
    }

    TrackedSession terminated(BossPhase finalPhase, long endedMs, String reason) {
      AvatarSession closed = new AvatarSession(
          session.sessionId(), session.encounterId(), session.avatarPlayerId(),
          session.challengerCount(), session.maxHp(), 0.0, 0.0, false, false, Map.of(),
          finalPhase, PhaseMechanic.TERMINATED);
      return new TrackedSession(
          closed, startedAtMs, expiresAtMs, version + 1L, endedMs,
          firstCastNowMs, lastCastNowMs, reason);
    }
  }

  private final Map<String, RoleCombatDefinition> definitions;
  private final long clockOriginNanos = System.nanoTime();
  private final Map<String, Integer> attemptCounts = new ConcurrentHashMap<>();
  private final Map<String, Set<Long>> sessionRewardClaims = new ConcurrentHashMap<>();
  private final Map<String, AuthoritativeSession> authoritativeSessions = new ConcurrentHashMap<>();
  private final Set<String> allowedSceneIds;
  private final Map<String, Double> avatarCharges = new ConcurrentHashMap<>();
  private final Map<String, AvatarSession> activeSessions = new ConcurrentHashMap<>();
  private final Map<Long, Object> playerLocks = new ConcurrentHashMap<>();
  private final LongSupplier clockMs;
  private final long maxTransformDurationMs;
  private final ConcurrentHashMap<String, TrackedSession> sessionsById = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Long, String> activeSessionByPlayer = new ConcurrentHashMap<>();
  private final Object[] stripeLocks = initPlayerLocks();

  public static void ensureSchema(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS boss_avatar_attempts ("
          + "player_id INTEGER NOT NULL, encounter_id TEXT NOT NULL, cycle_key TEXT NOT NULL,"
          + "used_count INTEGER NOT NULL, updated_at INTEGER NOT NULL,"
          + "PRIMARY KEY(player_id, encounter_id, cycle_key))");
      st.execute("CREATE TABLE IF NOT EXISTS boss_avatar_reward_claims ("
          + "session_id TEXT NOT NULL, player_id INTEGER NOT NULL, gold INTEGER NOT NULL,"
          + "tokens INTEGER NOT NULL, claimed_at INTEGER NOT NULL,"
          + "PRIMARY KEY(session_id, player_id))");
    }
  }

  private BossAvatarEncounterService(
      Map<String, RoleCombatDefinition> definitions,
      Set<String> allowedSceneIds,
      LongSupplier clockMs,
      long maxTransformDurationMs) {
    if (clockMs == null || maxTransformDurationMs <= 0L) {
      throw new IllegalArgumentException("Clock and positive maxTransformDurationMs are required");
    }
    this.definitions = Collections.unmodifiableMap(definitions);
    this.allowedSceneIds = Collections.unmodifiableSet(new LinkedHashSet<>(allowedSceneIds));
    this.clockMs = clockMs;
    this.maxTransformDurationMs = maxTransformDurationMs;
  }

  public static BossAvatarEncounterService fromDefinitions(
      Map<String, RoleCombatDefinition> definitions) {
    return fromDefinitions(definitions, System::currentTimeMillis, DEFAULT_MAX_TRANSFORM_DURATION_MS);
  }

  public static BossAvatarEncounterService fromDefinitions(
      Map<String, RoleCombatDefinition> definitions,
      LongSupplier clockMs,
      long maxTransformDurationMs) {
    if (definitions == null || definitions.isEmpty()) {
      throw new IllegalArgumentException("RoleCombat definitions must not be empty");
    }
    return new BossAvatarEncounterService(new LinkedHashMap<>(definitions), definitions.keySet(), clockMs, maxTransformDurationMs);
  }

  public static BossAvatarEncounterService loadFromResourceRoot(Path resourceRoot) throws Exception {
    return loadFromResourceRoot(resourceRoot, null, System::currentTimeMillis, DEFAULT_MAX_TRANSFORM_DURATION_MS);
  }

  public static BossAvatarEncounterService loadFromResourceRoot(Path resourceRoot, Set<String> allowedSceneIds) throws Exception {
    return loadFromResourceRoot(resourceRoot, allowedSceneIds, System::currentTimeMillis, DEFAULT_MAX_TRANSFORM_DURATION_MS);
  }

  public static BossAvatarEncounterService loadFromResourceRoot(Path resourceRoot, LongSupplier clockMs, long maxTransformDurationMs) throws Exception {
    return loadFromResourceRoot(resourceRoot, null, clockMs, maxTransformDurationMs);
  }

  public static BossAvatarEncounterService loadFromResourceRoot(Path resourceRoot, Set<String> allowedSceneIds, LongSupplier clockMs, long maxTransformDurationMs) throws Exception {
    Path xmlPath = resourceRoot.resolve("Common").resolve("Database").resolve("RoleCombatInfo.xml");
    if (!Files.isRegularFile(xmlPath)) {
      throw new IllegalArgumentException("Missing RoleCombatInfo.xml: " + xmlPath);
    }
    var factory = DocumentBuilderFactory.newInstance();
    factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    var doc = factory.newDocumentBuilder().parse(xmlPath.toFile());
    var arr = (Element) doc.getElementsByTagName("RoleCombatInfo").item(0);
    Map<String, RoleCombatDefinition> defs = new LinkedHashMap<>();
    for (Node n = arr.getFirstChild(); n != null; n = n.getNextSibling()) {
      if (!(n instanceof Element item) || !"item".equals(item.getTagName())) {
        continue;
      }
      String id = childAttr(item, "Id", "value");
      Element roleNode = childElem(item, "Role");
      Map<String, String> roles = new LinkedHashMap<>();
      for (Node r = roleNode.getFirstChild(); r != null; r = r.getNextSibling()) {
        if (r instanceof Element pair && "item".equals(pair.getTagName())) {
          roles.put(childAttr(pair, "key", "value"), childAttr(pair, "value", "value"));
        }
      }
      defs.put(id, new RoleCombatDefinition(id, Collections.unmodifiableMap(roles)));
    }
    Set<String> whitelist = allowedSceneIds == null ? defs.keySet() : normalizeSceneWhitelist(allowedSceneIds);
    return new BossAvatarEncounterService(defs, whitelist, clockMs, maxTransformDurationMs);
  }

  public BossAvatarEncounterService withAllowedScenes(Set<String> sceneIds) {
    return new BossAvatarEncounterService(new LinkedHashMap<>(definitions), normalizeSceneWhitelist(sceneIds), clockMs, maxTransformDurationMs);
  }

  public Set<String> encounterIds() {
    return definitions.keySet();
  }

  public Set<String> allowedSceneIds() {
    return allowedSceneIds;
  }

  public boolean isAllowedScene(String sceneId) {
    return sceneId != null && !sceneId.isBlank() && allowedSceneIds.contains(sceneId);
  }

  public boolean isSessionActive(String sessionId) {
    return sessionId != null && activeSessions.containsKey(sessionId);
  }

  public double recordAvatarCharge(long playerId, String sceneId, double delta, String source) {
    if (playerId <= 0L || sceneId == null || sceneId.isBlank()
        || source == null || source.isBlank()
        || !Double.isFinite(delta) || delta <= 0.0 || delta > MAX_SINGLE_CHARGE_DELTA) {
      throw new IllegalArgumentException("Invalid boss avatar charge parameters");
    }
    if (!isAllowedScene(sceneId)) {
      throw new IllegalStateException("Scene is not allowed for boss avatar charge: " + sceneId);
    }
    synchronized (playerLock(playerId)) {
      String key = chargeKey(playerId, sceneId);
      double next = Math.min(MAX_CHARGE, avatarCharges.getOrDefault(key, 0.0) + delta);
      avatarCharges.put(key, next);
      return next;
    }
  }

  public double currentAvatarCharge(long playerId, String sceneId) {
    if (playerId <= 0L || sceneId == null || sceneId.isBlank()) {
      return 0.0;
    }
    return avatarCharges.getOrDefault(chargeKey(playerId, sceneId), 0.0);
  }

  public void resetAvatarCharge(long playerId, String sceneId) {
    if (playerId <= 0L || sceneId == null || sceneId.isBlank()) {
      throw new IllegalArgumentException("Player id and scene id are required");
    }
    synchronized (playerLock(playerId)) {
      avatarCharges.remove(chargeKey(playerId, sceneId));
    }
  }

  public void resetAvatarCharge(long playerId) {
    if (playerId <= 0L) {
      return;
    }
    String prefix = playerId + ":";
    synchronized (playerLock(playerId)) {
      avatarCharges.keySet().removeIf(key -> key.startsWith(prefix));
    }
  }

  public RoleCombatDefinition definition(String encounterId) {
    RoleCombatDefinition def = definitions.get(encounterId);
    if (def == null) {
      throw new IllegalArgumentException("Unknown RoleCombatInfo id: " + encounterId);
    }
    return def;
  }

  public static ScalingProfile scalingFor(int challengerCount) {
    if (challengerCount < 1 || challengerCount > 4) {
      throw new IllegalArgumentException("Challenger count must be in 1..4: " + challengerCount);
    }
    boolean solo = challengerCount == 1;
    double hpMul = solo ? 1.0 : 1.0 + 0.65 * (challengerCount - 1);
    double dmgMul = solo ? 1.0 : 1.0 + 0.15 * (challengerCount - 1);
    return new ScalingProfile(challengerCount, hpMul, dmgMul, 0.25, solo);
  }

  public AvatarSession startEncounter(
      String sessionId, String encounterId, long avatarPlayerId, int challengerCount, double baseBossHp) {
    AvatarSession session =
        createInitialSession(sessionId, encounterId, avatarPlayerId, challengerCount, baseBossHp);
    consumeAttemptInMemory(quotaKey(avatarPlayerId, encounterId, DEFAULT_UNTRACKED_CYCLE));
    registerAuthoritativeSession(session);
    activeSessions.put(sessionId, session);
    return session;
  }

  public boolean registerChallenger(String sessionId, long playerId) {
    if (sessionId == null || sessionId.isBlank() || playerId <= 0L) {
      return false;
    }
    AuthoritativeSession auth = authoritativeSessions.get(sessionId);
    if (auth == null) {
      return false;
    }
    synchronized (auth) {
      if (!auth.active) {
        return false;
      }
      if (auth.participants.contains(playerId)) {
        return true;
      }
      if (auth.participants.size() >= auth.challengerCount) {
        return false;
      }
      return auth.participants.add(playerId);
    }
  }

  public AvatarSession startTrackedEncounter(
      String sessionId, String encounterId, long avatarPlayerId,
      int challengerCount, double baseBossHp, String cycleKey) {
    return startTrackedEncounter(
        null, sessionId, encounterId, avatarPlayerId, challengerCount, baseBossHp, cycleKey);
  }

  public AvatarSession startTrackedEncounter(
      Database db, String sessionId, String encounterId, long avatarPlayerId,
      int challengerCount, double baseBossHp, String cycleKey) {
    if (cycleKey == null || cycleKey.isBlank()) {
      throw new IllegalArgumentException("Cycle key must not be blank");
    }
    AvatarSession session =
        createInitialSession(sessionId, encounterId, avatarPlayerId, challengerCount, baseBossHp);
    if (authoritativeSessions.containsKey(sessionId)) {
      throw new IllegalStateException("Duplicate boss avatar sessionId: " + sessionId);
    }
    String quotaKey = quotaKey(avatarPlayerId, encounterId, cycleKey);
    if (db != null) {
      int used = consumeAttemptDb(db, avatarPlayerId, encounterId, cycleKey);
      attemptCounts.put(quotaKey, used);
    } else {
      consumeAttemptInMemory(quotaKey);
    }
    registerAuthoritativeSession(session);
    activeSessions.put(sessionId, session);
    return session;
  }

  public AvatarSession startAuthorizedEncounter(
      String sessionId, String sceneId, String encounterId, long avatarPlayerId,
      int challengerCount, double baseBossHp, String cycleKey) {
    return startAuthorizedEncounter(
        null, sessionId, sceneId, encounterId, avatarPlayerId, challengerCount, baseBossHp, cycleKey);
  }

  public AvatarSession startAuthorizedEncounter(
      Database db, String sessionId, String sceneId, String encounterId, long avatarPlayerId,
      int challengerCount, double baseBossHp, String cycleKey) {
    if (sceneId == null || sceneId.isBlank() || cycleKey == null || cycleKey.isBlank()) {
      throw new IllegalArgumentException("Scene id and cycle key must not be blank");
    }
    AvatarSession session =
        createInitialSession(sessionId, encounterId, avatarPlayerId, challengerCount, baseBossHp);
    if (!isAllowedScene(sceneId)) {
      throw new IllegalStateException("Scene is not allowed for boss avatar encounter: " + sceneId);
    }
    synchronized (playerLock(avatarPlayerId)) {
      String cKey = chargeKey(avatarPlayerId, sceneId);
      double charge = avatarCharges.getOrDefault(cKey, 0.0);
      if (charge < MAX_CHARGE) {
        throw new IllegalStateException("Insufficient boss avatar charge: " + charge);
      }
      if (activeSessions.containsKey(sessionId)) {
        throw new IllegalStateException("Boss avatar session already active: " + sessionId);
      }
      consumeQuota(db, avatarPlayerId, encounterId, cycleKey);
      avatarCharges.remove(cKey);
      activeSessions.put(sessionId, session);
      registerAuthoritativeSession(session);
      return session;
    }
  }

  private AvatarSession createInitialSession(
      String sessionId, String encounterId, long avatarPlayerId, int challengerCount, double baseBossHp) {
    definition(encounterId);
    if (sessionId == null || sessionId.isBlank() || avatarPlayerId <= 0L
        || challengerCount < 1 || challengerCount > 4
        || !Double.isFinite(baseBossHp) || baseBossHp <= 0.0) {
      throw new IllegalArgumentException("Invalid boss avatar encounter parameters");
    }
    ScalingProfile scale = scalingFor(challengerCount);
    double scaledHp = baseBossHp * scale.hpMultiplier();
    double superArmor = scaledHp * scale.superArmorRatio();
    return new AvatarSession(
        sessionId, encounterId, avatarPlayerId, challengerCount,
        scaledHp, scaledHp, superArmor, false, true, Map.of(),
        BossPhase.PHASE_1_NORMAL, PhaseMechanic.STANDARD_ASSAULT);
  }

  private void registerAuthoritativeSession(AvatarSession session) {
    AuthoritativeSession prev =
        authoritativeSessions.putIfAbsent(session.sessionId(), new AuthoritativeSession(session));
    if (prev != null) {
      throw new IllegalStateException("Duplicate boss avatar sessionId: " + session.sessionId());
    }
  }

  public int remainingAttempts(long playerId, String encounterId, String cycleKey) {
    return remainingAttempts(null, playerId, encounterId, cycleKey);
  }

  public int remainingAttempts(Database db, long playerId, String encounterId, String cycleKey) {
    if (db == null) {
      int used = attemptCounts.getOrDefault(quotaKey(playerId, encounterId, cycleKey), 0);
      return Math.max(0, MAX_DAILY_ATTEMPTS - used);
    }
    if (encounterId == null || cycleKey == null) {
      return MAX_DAILY_ATTEMPTS;
    }
    String sql = "SELECT used_count FROM boss_avatar_attempts"
        + " WHERE player_id=? AND encounter_id=? AND cycle_key=?";
    try (Connection conn = db.open()) {
      ensureSchema(conn);
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, playerId);
        ps.setString(2, encounterId);
        ps.setString(3, cycleKey);
        try (ResultSet rs = ps.executeQuery()) {
          int used = rs.next() ? rs.getInt(1) : 0;
          attemptCounts.put(quotaKey(playerId, encounterId, cycleKey), used);
          return Math.max(0, MAX_DAILY_ATTEMPTS - used);
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Boss avatar attempts query failed", failure);
    }
  }

  public long currentMonotonicMs() {
    return Math.max(0L, (System.nanoTime() - clockOriginNanos) / 1_000_000L);
  }

  public AvatarSession castAvatarSkill(
      AvatarSession session, String roleKey, long nowMs, long cooldownMs) {
    return castAvatarSkillInternal(session, roleKey, null, false, nowMs, cooldownMs);
  }

  public AvatarSession castAvatarSkill(
      AvatarSession session, String roleKey, String expectedSkillId, long nowMs) {
    return castAvatarSkillInternal(
        session, roleKey, expectedSkillId, true, nowMs, DEFAULT_AUTHORITATIVE_COOLDOWN_MS);
  }

  public AvatarSession castAvatarSkill(
      AvatarSession session, String roleKey, String expectedSkillId) {
    return castAvatarSkill(session, roleKey, expectedSkillId, currentMonotonicMs());
  }

  private AvatarSession castAvatarSkillInternal(
      AvatarSession session,
      String roleKey,
      String expectedSkillId,
      boolean verifySkillId,
      long nowMs,
      long requestedCooldownMs) {
    if (session == null) {
      throw new IllegalArgumentException("Boss avatar session must not be null");
    }
    if (!session.active()) {
      throw new IllegalStateException("Boss avatar session is not active");
    }
    String skillName = resolveAuthorizedSkill(session, roleKey, expectedSkillId, verifySkillId);
    if (requestedCooldownMs <= 0L) {
      throw new IllegalArgumentException("Boss avatar cooldown must be positive: " + requestedCooldownMs);
    }
    validateMonotonicClock(session, nowMs);
    if (nowMs < session.globalCastReadyAtMs()) {
      throw new IllegalStateException(
          "Boss avatar global cast lock active until " + session.globalCastReadyAtMs());
    }
    long readyAt = session.skillReadyAtMs().getOrDefault(skillName, 0L);
    if (nowMs < readyAt) {
      throw new IllegalStateException("Boss avatar skill on cooldown: " + skillName);
    }
    double cdFactor = cooldownFactor(session.phase(), session.enraged());
    long scaledCd = (long) (requestedCooldownMs * cdFactor);
    long effectiveCd = Math.max(MIN_AUTHORITATIVE_COOLDOWN_MS, scaledCd);
    long nextReadyAt = checkedAddTimestamp(nowMs, effectiveCd);
    long nextGlobalCastReadyAt = checkedAddTimestamp(nowMs, GLOBAL_CAST_LOCK_MS);
    Map<String, Long> nextCd = new LinkedHashMap<>(session.skillReadyAtMs());
    nextCd.put(skillName, nextReadyAt);
    return new AvatarSession(
        session.sessionId(), session.encounterId(), session.avatarPlayerId(),
        session.challengerCount(), session.maxHp(), session.currentHp(),
        session.superArmor(), session.enraged(), true, Collections.unmodifiableMap(nextCd),
        session.phase(), session.mechanic(), nowMs, nextGlobalCastReadyAt);
  }

  private String resolveAuthorizedSkill(
      AvatarSession session, String roleKey, String expectedSkillId, boolean verifySkillId) {
    if (roleKey == null || roleKey.isBlank()) {
      throw new IllegalArgumentException("Boss avatar roleKey must not be blank");
    }
    RoleCombatDefinition def = definition(session.encounterId());
    String skillName = def.roleSkillMap().get(roleKey);
    if (skillName == null || skillName.isBlank()) {
      throw new IllegalArgumentException("Unsupported boss avatar role: " + roleKey);
    }
    if (verifySkillId) {
      if (expectedSkillId == null || expectedSkillId.isBlank() || !skillName.equals(expectedSkillId)) {
        throw new IllegalArgumentException(
            "Skill " + expectedSkillId + " is not authorized for encounter "
                + session.encounterId() + " role " + roleKey);
      }
    }
    return skillName;
  }

  private static void validateMonotonicClock(AvatarSession session, long nowMs) {
    if (nowMs < 0L) {
      throw new IllegalArgumentException("Boss avatar timestamp must be non-negative: " + nowMs);
    }
    if (nowMs < session.lastEventMs()) {
      throw new IllegalArgumentException(
          "Boss avatar clock rollback detected: nowMs=" + nowMs
              + " < lastEventMs=" + session.lastEventMs());
    }
  }

  private static long checkedAddTimestamp(long baseMs, long deltaMs) {
    if (baseMs > Long.MAX_VALUE - deltaMs) {
      throw new IllegalArgumentException(
          "Boss avatar timestamp overflow: baseMs=" + baseMs + ", deltaMs=" + deltaMs);
    }
    return baseMs + deltaMs;
  }

  public AvatarSession applyDamage(AvatarSession session, double damage, double armorBreak) {
    if (session == null || session.sessionId() == null || session.sessionId().isBlank()
        || !session.active() || !Double.isFinite(damage) || !Double.isFinite(armorBreak)
        || damage < 0.0 || armorBreak < 0.0) {
      throw new IllegalArgumentException("Invalid damage update");
    }
    String sessionId = session.sessionId();
    AuthoritativeSession auth = authoritativeSessions.get(sessionId);
    if (auth != null) {
      return applyAuthoritativeDamage(auth, session, damage, armorBreak);
    }
    AvatarSession activeSession = activeSessions.get(sessionId);
    if (activeSession != null) {
      verifySessionIdentity(activeSession.avatarPlayerId(), activeSession.encounterId(), session);
    }
    double nextArmor = Math.max(0.0, session.superArmor() - armorBreak);
    double multiplier = nextArmor <= 0.0 ? 1.25 : 1.0;
    double nextHp = Math.max(0.0, session.currentHp() - damage * multiplier);
    BossPhase nextPhase = resolvePhase(session.phase(), nextHp, session.maxHp());
    boolean enraged = session.enraged() || nextPhase == BossPhase.PHASE_3_ENRAGED;
    boolean active = nextHp > 0.0;
    PhaseMechanic nextMechanic = mechanicForPhase(session.phase(), nextPhase, session.mechanic());
    AvatarSession updated = new AvatarSession(
        sessionId, session.encounterId(), session.avatarPlayerId(),
        session.challengerCount(), session.maxHp(), nextHp, nextArmor,
        enraged, active, session.skillReadyAtMs(), nextPhase, nextMechanic,
        session.lastEventMs(), session.globalCastReadyAtMs());
    if (!active && activeSession != null) {
      activeSessions.remove(sessionId, activeSession);
      resetAvatarCharge(activeSession.avatarPlayerId());
    }
    return updated;
  }

  private AvatarSession applyAuthoritativeDamage(
      AuthoritativeSession auth, AvatarSession session, double damage, double armorBreak) {
    synchronized (auth) {
      verifySessionIdentity(auth.avatarPlayerId, auth.encounterId, session);
      if (!auth.active) {
        throw new IllegalArgumentException("Invalid damage update");
      }
      double nextArmor = Math.max(0.0, auth.superArmor - armorBreak);
      double multiplier = nextArmor <= 0.0 ? 1.25 : 1.0;
      double nextHp = Math.max(0.0, auth.currentHp - damage * multiplier);
      BossPhase nextPhase = resolvePhase(auth.phase, nextHp, auth.maxHp);
      boolean enraged = auth.enraged || nextPhase == BossPhase.PHASE_3_ENRAGED;
      boolean active = nextHp > 0.0;
      PhaseMechanic nextMechanic = mechanicForPhase(auth.phase, nextPhase, session.mechanic());
      auth.currentHp = nextHp;
      auth.superArmor = nextArmor;
      auth.enraged = enraged;
      auth.active = active;
      auth.phase = nextPhase;
      if (!active) { activeSessions.remove(auth.sessionId); resetAvatarCharge(auth.avatarPlayerId); }
      return new AvatarSession(
          auth.sessionId, auth.encounterId, auth.avatarPlayerId,
          auth.challengerCount, auth.maxHp, nextHp, nextArmor,
          enraged, active, session.skillReadyAtMs(), nextPhase, nextMechanic);
    }
  }

  public AvatarSession transitionMechanic(AvatarSession session, PhaseMechanic targetMechanic) {
    if (session == null || targetMechanic == null) {
      throw new IllegalArgumentException("Session and target mechanic are required");
    }
    if (sessionsById.containsKey(session.sessionId())) {
      synchronized (stripeLock(session.avatarPlayerId())) {
        TrackedSession auth = requireActiveAuthoritative(session, clockMs.getAsLong(), false);
        AvatarSession current = auth.session();
        if (!isMechanicAllowed(current.phase(), targetMechanic)) {
          throw new IllegalStateException(
              "Mechanic " + targetMechanic + " is invalid in phase " + current.phase());
        }
        AvatarSession next = new AvatarSession(
            current.sessionId(), current.encounterId(), current.avatarPlayerId(),
            current.challengerCount(), current.maxHp(), current.currentHp(),
            current.superArmor(), current.enraged(), true, current.skillReadyAtMs(),
            current.phase(), targetMechanic);
        sessionsById.put(
            next.sessionId(), auth.withSession(next, auth.firstCastNowMs(), auth.lastCastNowMs()));
        return next;
      }
    }
    if (!isMechanicAllowed(session.phase(), targetMechanic)) {
      throw new IllegalStateException(
          "Mechanic " + targetMechanic + " is invalid in phase " + session.phase());
    }
    return new AvatarSession(
        session.sessionId(), session.encounterId(), session.avatarPlayerId(),
        session.challengerCount(), session.maxHp(), session.currentHp(),
        session.superArmor(), session.enraged(), true, session.skillReadyAtMs(),
        session.phase(), targetMechanic, session.lastEventMs(), session.globalCastReadyAtMs());
  }

  public AvatarSession endEncounter(AvatarSession session) {
    if (session == null || session.sessionId() == null || session.sessionId().isBlank()) {
      throw new IllegalArgumentException("Boss avatar session and sessionId are required");
    }
    String sessionId = session.sessionId();
    AuthoritativeSession auth = authoritativeSessions.get(sessionId);
    if (auth != null) {
      return endAuthoritativeSession(auth, session);
    }
    TrackedSession tracked = sessionsById.get(sessionId);
    if (tracked != null) {
      AvatarSession closed = endTrackedSession(tracked, session);
      if (closed != null) {
        return closed;
      }
    }
    AvatarSession active = activeSessions.get(sessionId);
    if (active != null) {
      verifySessionIdentity(active.avatarPlayerId(), active.encounterId(), session);
      activeSessions.remove(sessionId, active);
      resetAvatarCharge(active.avatarPlayerId());
    }
    BossPhase finalPhase =
        session.phase() == BossPhase.DEFEATED ? BossPhase.DEFEATED : BossPhase.ABANDONED;
    return new AvatarSession(
        sessionId, session.encounterId(), session.avatarPlayerId(),
        session.challengerCount(), session.maxHp(), 0.0, 0.0, false, false, Map.of(),
        finalPhase, PhaseMechanic.TERMINATED);
  }

  private AvatarSession endAuthoritativeSession(AuthoritativeSession auth, AvatarSession incoming) {
    synchronized (auth) {
      verifySessionIdentity(auth.avatarPlayerId, auth.encounterId, incoming);
      BossPhase finalPhase =
          auth.phase == BossPhase.DEFEATED ? BossPhase.DEFEATED : BossPhase.ABANDONED;
      auth.phase = finalPhase;
      auth.active = false;
      auth.currentHp = 0.0;
      auth.superArmor = 0.0;
      activeSessions.remove(auth.sessionId);
      resetAvatarCharge(auth.avatarPlayerId);
      return new AvatarSession(
          auth.sessionId, auth.encounterId, auth.avatarPlayerId,
          auth.challengerCount, auth.maxHp, 0.0, 0.0, false, false, Map.of(),
          finalPhase, PhaseMechanic.TERMINATED);
    }
  }

  private AvatarSession endTrackedSession(TrackedSession tracked, AvatarSession incoming) {
    String sessionId = incoming.sessionId();
    long ownerId = tracked.session().avatarPlayerId();
    synchronized (stripeLock(ownerId)) {
      TrackedSession current = sessionsById.get(sessionId);
      if (current == null) {
        return null;
      }
      AvatarSession curSession = current.session();
      verifySessionIdentity(curSession.avatarPlayerId(), curSession.encounterId(), incoming);
      BossPhase finalPhase =
          curSession.phase() == BossPhase.DEFEATED ? BossPhase.DEFEATED : BossPhase.ABANDONED;
      TrackedSession closed = current.terminated(finalPhase, clockMs.getAsLong(), "ENDED");
      sessionsById.put(sessionId, closed);
      activeSessionByPlayer.remove(ownerId, sessionId);
      activeSessions.remove(sessionId);
      resetAvatarCharge(ownerId);
      return closed.session();
    }
  }

  private static void verifySessionIdentity(
      long expectedPlayerId, String expectedEncounterId, AvatarSession incoming) {
    if (expectedPlayerId != incoming.avatarPlayerId()
        || !Objects.equals(expectedEncounterId, incoming.encounterId())) {
      throw new IllegalStateException("Boss avatar session identity mismatch");
    }
  }

  public Optional<AvatarSession> revokeActiveAvatar(long playerId, String reason) {
    if (playerId <= 0L) {
      return Optional.empty();
    }
    String normalizedReason = (reason == null || reason.isBlank()) ? "REVOKED" : reason;
    synchronized (stripeLock(playerId)) {
      String activeId = activeSessionByPlayer.remove(playerId);
      if (activeId == null) {
        return Optional.empty();
      }
      TrackedSession auth = sessionsById.get(activeId);
      if (auth == null || !auth.session().active()) {
        return Optional.empty();
      }
      TrackedSession closed =
          auth.terminated(BossPhase.ABANDONED, clockMs.getAsLong(), normalizedReason);
      sessionsById.put(activeId, closed);
      return Optional.of(closed.session());
    }
  }

  public Optional<AvatarSession> activeSessionForPlayer(long playerId) {
    if (playerId <= 0L) {
      return Optional.empty();
    }
    synchronized (stripeLock(playerId)) {
      String activeId = activeSessionByPlayer.get(playerId);
      if (activeId == null) {
        return Optional.empty();
      }
      TrackedSession auth = sessionsById.get(activeId);
      if (auth == null || !auth.session().active()) {
        activeSessionByPlayer.remove(playerId, activeId);
        return Optional.empty();
      }
      long now = clockMs.getAsLong();
      if (now >= auth.expiresAtMs()) {
        expireSessionLocked(auth, now);
        return Optional.empty();
      }
      return Optional.of(auth.session());
    }
  }

  public int sweepExpiredSessions(long nowMs) {
    int expired = 0;
    for (TrackedSession candidate : sessionsById.values()) {
      if (sweepCandidate(candidate, nowMs)) {
        expired++;
      }
    }
    return expired;
  }

  private boolean sweepCandidate(TrackedSession candidate, long nowMs) {
    String sessionId = candidate.session().sessionId();
    long playerId = candidate.session().avatarPlayerId();
    if (candidate.session().active() && nowMs >= candidate.expiresAtMs()) {
      synchronized (stripeLock(playerId)) {
        TrackedSession current = sessionsById.get(sessionId);
        if (current != null && current.session().active() && nowMs >= current.expiresAtMs()) {
          expireSessionLocked(current, nowMs);
          return true;
        }
      }
      return false;
    }
    if (!candidate.session().active()
        && candidate.endedAtMs() > 0L
        && nowMs - candidate.endedAtMs() >= TERMINATED_RETENTION_MS) {
      synchronized (stripeLock(playerId)) {
        TrackedSession current = sessionsById.get(sessionId);
        if (current != null && !current.session().active()
            && current.endedAtMs() > 0L
            && nowMs - current.endedAtMs() >= TERMINATED_RETENTION_MS) {
          sessionsById.remove(sessionId, current);
        }
      }
    }
    return false;
  }

  public EncounterReward claimEncounterReward(AvatarSession session, long playerId) {
    return claimEncounterReward(null, session, playerId);
  }

  public EncounterReward claimEncounterReward(Database db, AvatarSession session, long playerId) {
    if (session == null || session.sessionId() == null || session.sessionId().isBlank()
        || playerId <= 0L || session.active() || session.phase() != BossPhase.DEFEATED) {
      String sid = session == null || session.sessionId() == null ? "" : session.sessionId();
      return new EncounterReward(false, false, sid, playerId, 0, 0);
    }
    TrackedSession auth = sessionsById.get(session.sessionId());
    if (auth != null
        && (auth.session().active() || auth.session().phase() != BossPhase.DEFEATED)) {
      return new EncounterReward(false, false, session.sessionId(), playerId, 0, 0);
    }
    return db == null
        ? claimRewardInMemory(session, playerId)
        : claimRewardDb(db, session, playerId);
  }

  private AvatarSession buildInitialSession(
      String sessionId, String encounterId, long avatarPlayerId, int challengerCount, double baseBossHp) {
    definition(encounterId);
    if (sessionId == null || sessionId.isBlank() || avatarPlayerId <= 0L
        || challengerCount < 1 || challengerCount > 4
        || !Double.isFinite(baseBossHp) || baseBossHp <= 0.0) {
      throw new IllegalArgumentException("Invalid boss avatar encounter parameters");
    }
    if (sessionsById.containsKey(sessionId)) {
      throw new IllegalArgumentException("Duplicate boss avatar sessionId: " + sessionId);
    }
    ScalingProfile scale = scalingFor(challengerCount);
    double scaledHp = baseBossHp * scale.hpMultiplier();
    double superArmor = scaledHp * scale.superArmorRatio();
    return new AvatarSession(
        sessionId, encounterId, avatarPlayerId, challengerCount,
        scaledHp, scaledHp, superArmor, false, true, Map.of(),
        BossPhase.PHASE_1_NORMAL, PhaseMechanic.STANDARD_ASSAULT);
  }

  private AvatarSession registerActiveSession(AvatarSession initial) {
    long playerId = initial.avatarPlayerId();
    long now = clockMs.getAsLong();
    long expiresAt = Math.addExact(now, maxTransformDurationMs);
    TrackedSession record =
        new TrackedSession(initial, now, expiresAt, 1L, 0L, -1L, -1L, null);
    synchronized (playerLock(playerId)) {
      if (sessionsById.putIfAbsent(initial.sessionId(), record) != null) {
        throw new IllegalArgumentException("Duplicate boss avatar sessionId: " + initial.sessionId());
      }
      String prevId = activeSessionByPlayer.put(playerId, initial.sessionId());
      if (prevId != null && !prevId.equals(initial.sessionId())) {
        TrackedSession prev = sessionsById.get(prevId);
        if (prev != null && prev.session().active()) {
          sessionsById.put(prevId, prev.terminated(BossPhase.ABANDONED, now, "SUPERSEDED"));
        }
      }
    }
    pruneIfOverCapacity();
    return initial;
  }

  private TrackedSession requireActiveAuthoritative(
      AvatarSession incoming, long actionNowMs, boolean checkCastClock) {
    TrackedSession auth = sessionsById.get(incoming.sessionId());
    if (auth == null) {
      throw new IllegalStateException("Unknown boss avatar session: " + incoming.sessionId());
    }
    AvatarSession current = auth.session();
    if (current.avatarPlayerId() != incoming.avatarPlayerId()
        || !current.encounterId().equals(incoming.encounterId())) {
      throw new IllegalStateException("Boss avatar session identity mismatch");
    }
    if (!current.active() || current.mechanic() == PhaseMechanic.TERMINATED) {
      throw new IllegalStateException("Boss avatar session is not active");
    }
    String activeId = activeSessionByPlayer.get(current.avatarPlayerId());
    if (!current.sessionId().equals(activeId)) {
      throw new IllegalStateException("Boss avatar session is no longer active for player");
    }
    long clockNow = clockMs.getAsLong();
    if (isExpired(auth, clockNow, actionNowMs, checkCastClock)) {
      expireSessionLocked(auth, Math.max(clockNow, actionNowMs));
      throw new IllegalStateException("Boss avatar session expired");
    }
    if (checkCastClock && auth.lastCastNowMs() >= 0L && actionNowMs < auth.lastCastNowMs()) {
      throw new IllegalStateException("Boss avatar cast timestamp rolled back");
    }
    if (!current.equals(incoming)) {
      throw new IllegalStateException("Stale or tampered boss avatar session snapshot");
    }
    return auth;
  }

  private boolean isExpired(
      TrackedSession auth, long clockNow, long actionNowMs, boolean checkCastClock) {
    if (clockNow >= auth.expiresAtMs()) {
      return true;
    }
    if (!checkCastClock) {
      return false;
    }
    if (actionNowMs >= auth.expiresAtMs()) {
      return true;
    }
    return auth.firstCastNowMs() >= 0L
        && actionNowMs - auth.firstCastNowMs() >= maxTransformDurationMs;
  }

  private void expireSessionLocked(TrackedSession auth, long endedMs) {
    String sessionId = auth.session().sessionId();
    sessionsById.put(sessionId, auth.terminated(BossPhase.ABANDONED, endedMs, "TTL_EXPIRED"));
    activeSessionByPlayer.remove(auth.session().avatarPlayerId(), sessionId);
  }

  private void pruneIfOverCapacity() {
    if (sessionsById.size() <= MAX_TRACKED_SESSIONS) {
      return;
    }
    List<TrackedSession> terminated = sessionsById.values().stream()
        .filter(s -> !s.session().active())
        .sorted(Comparator.comparingLong(TrackedSession::endedAtMs))
        .toList();
    int toRemove = sessionsById.size() - MAX_TRACKED_SESSIONS;
    for (int i = 0; i < Math.min(toRemove, terminated.size()); i++) {
      TrackedSession candidate = terminated.get(i);
      sessionsById.remove(candidate.session().sessionId(), candidate);
    }
  }

  private Object stripeLock(long playerId) {
    return stripeLocks[Math.floorMod(Long.hashCode(playerId), PLAYER_LOCK_STRIPES)];
  }

  private static Object[] initPlayerLocks() {
    Object[] locks = new Object[PLAYER_LOCK_STRIPES];
    for (int i = 0; i < locks.length; i++) {
      locks[i] = new Object();
    }
    return locks;
  }

  private static BossPhase resolvePhase(BossPhase current, double nextHp, double maxHp) {
    if (nextHp <= 0.0) {
      return BossPhase.DEFEATED;
    }
    double ratio = nextHp / maxHp;
    BossPhase computed = BossPhase.PHASE_1_NORMAL;
    if (ratio <= PHASE_3_ENRAGED_THRESHOLD) {
      computed = BossPhase.PHASE_3_ENRAGED;
    } else if (ratio <= PHASE_2_THRESHOLD) {
      computed = BossPhase.PHASE_2_PRESSURE;
    }
    return computed.ordinal() > current.ordinal() ? computed : current;
  }

  private static PhaseMechanic mechanicForPhase(
      BossPhase currentPhase, BossPhase nextPhase, PhaseMechanic currentMechanic) {
    if (nextPhase == currentPhase && isMechanicAllowed(nextPhase, currentMechanic)) {
      return currentMechanic;
    }
    return switch (nextPhase) {
      case PHASE_1_NORMAL -> PhaseMechanic.STANDARD_ASSAULT;
      case PHASE_2_PRESSURE -> PhaseMechanic.SHIELD_SURGE;
      case PHASE_3_ENRAGED -> PhaseMechanic.BERSERK_BARRAGE;
      case DEFEATED, ABANDONED -> PhaseMechanic.TERMINATED;
    };
  }

  private static boolean isMechanicAllowed(BossPhase phase, PhaseMechanic target) {
    return switch (phase) {
      case PHASE_1_NORMAL -> target == PhaseMechanic.STANDARD_ASSAULT;
      case PHASE_2_PRESSURE -> target == PhaseMechanic.STANDARD_ASSAULT
          || target == PhaseMechanic.SHIELD_SURGE;
      case PHASE_3_ENRAGED -> target == PhaseMechanic.SHIELD_SURGE
          || target == PhaseMechanic.BERSERK_BARRAGE;
      case DEFEATED, ABANDONED -> false;
    };
  }

  private static double cooldownFactor(BossPhase phase, boolean enraged) {
    if (enraged || phase == BossPhase.PHASE_3_ENRAGED) {
      return 0.80;
    }
    if (phase == BossPhase.PHASE_2_PRESSURE) {
      return 0.90;
    }
    return 1.0;
  }

  private AvatarSession createSession(
      String sessionId, String encounterId, long avatarPlayerId, int challengerCount, double baseBossHp) {
    definition(encounterId);
    if (sessionId == null || sessionId.isBlank() || avatarPlayerId <= 0L
        || challengerCount < 1 || challengerCount > 4
        || !Double.isFinite(baseBossHp) || baseBossHp <= 0.0) {
      throw new IllegalArgumentException("Invalid boss avatar encounter parameters");
    }
    ScalingProfile scale = scalingFor(challengerCount);
    double scaledHp = baseBossHp * scale.hpMultiplier();
    double superArmor = scaledHp * scale.superArmorRatio();
    return new AvatarSession(
        sessionId, encounterId, avatarPlayerId, challengerCount,
        scaledHp, scaledHp, superArmor, false, true, Map.of(),
        BossPhase.PHASE_1_NORMAL, PhaseMechanic.STANDARD_ASSAULT);
  }

  private void consumeQuota(Database db, long avatarPlayerId, String encounterId, String cycleKey) {
    String quotaKey = quotaKey(avatarPlayerId, encounterId, cycleKey);
    if (db != null) {
      int used = consumeAttemptDb(db, avatarPlayerId, encounterId, cycleKey);
      attemptCounts.put(quotaKey, used);
      return;
    }
    consumeAttemptInMemory(quotaKey);
  }

  private Object playerLock(long playerId) {
    return playerLocks.computeIfAbsent(playerId, k -> new Object());
  }

  private static Set<String> normalizeSceneWhitelist(Set<String> sceneIds) {
    if (sceneIds == null || sceneIds.isEmpty()) {
      throw new IllegalArgumentException("Allowed scene whitelist must not be empty");
    }
    Set<String> normalized = new LinkedHashSet<>();
    for (String id : sceneIds) {
      if (id == null || id.isBlank()) {
        throw new IllegalArgumentException("Allowed scene id must not be blank");
      }
      normalized.add(id);
    }
    return normalized;
  }

  private static String chargeKey(long playerId, String sceneId) {
    return playerId + ":" + sceneId;
  }

  private static String quotaKey(long playerId, String encounterId, String cycleKey) {
    return playerId + ":" + encounterId + ":" + cycleKey;
  }

  private void consumeAttemptInMemory(String quotaKey) {
    boolean[] consumed = new boolean[1];
    attemptCounts.compute(quotaKey, (k, cur) -> {
      int count = cur == null ? 0 : cur;
      if (count >= MAX_DAILY_ATTEMPTS) {
        return count;
      }
      consumed[0] = true;
      return count + 1;
    });
    if (!consumed[0]) {
      throw new IllegalStateException("Daily boss avatar challenge limit reached");
    }
  }

  private AuthoritativeSession authorizedSessionForClaim(String sessionId, long playerId) {
    AuthoritativeSession auth = authoritativeSessions.get(sessionId);
    if (auth == null) {
      return null;
    }
    synchronized (auth) {
      if (auth.active || auth.phase != BossPhase.DEFEATED) {
        return null;
      }
      boolean allowed = auth.challengerCount == 1
          ? playerId == auth.avatarPlayerId
          : auth.participants.contains(playerId);
      return allowed ? auth : null;
    }
  }

  private EncounterReward claimRewardInMemory(AvatarSession session, long playerId) {
    AuthoritativeSession auth = authorizedSessionForClaim(session.sessionId(), playerId);
    if (auth == null) {
      return new EncounterReward(false, false, session.sessionId(), playerId, 0, 0);
    }
    Set<Long> claimants =
        sessionRewardClaims.computeIfAbsent(auth.sessionId, k -> ConcurrentHashMap.newKeySet());
    synchronized (claimants) {
      if (claimants.contains(playerId)) {
        return new EncounterReward(false, true, auth.sessionId, playerId, 0, 0);
      }
      if (claimants.size() >= auth.challengerCount) {
        return new EncounterReward(false, false, auth.sessionId, playerId, 0, 0);
      }
      claimants.add(playerId);
    }
    return computeReward(auth.sessionId, auth.challengerCount, playerId);
  }

  private EncounterReward claimRewardDb(Database db, AvatarSession session, long playerId) {
    String sessionId = session.sessionId();
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      ensureSchema(conn);
      int[] stats = querySessionClaims(conn, sessionId, playerId);
      if (stats[1] > 0) {
        rememberClaim(sessionId, playerId);
        return new EncounterReward(false, true, sessionId, playerId, 0, 0);
      }
      AuthoritativeSession auth = authorizedSessionForClaim(sessionId, playerId);
      if (auth == null || stats[0] >= auth.challengerCount) {
        return new EncounterReward(false, false, sessionId, playerId, 0, 0);
      }
      EncounterReward reward = computeReward(auth.sessionId, auth.challengerCount, playerId);
      insertRewardClaim(conn, reward, System.currentTimeMillis());
      tx.commit();
      rememberClaim(sessionId, playerId);
      return reward;
    } catch (SQLException failure) {
      throw new IllegalStateException("Boss avatar reward claim failed", failure);
    }
  }

  private void rememberClaim(String sessionId, long playerId) {
    sessionRewardClaims.computeIfAbsent(sessionId, k -> ConcurrentHashMap.newKeySet()).add(playerId);
  }

  private static int[] querySessionClaims(Connection conn, String sessionId, long playerId)
      throws SQLException {
    String sql = "SELECT COUNT(*), COALESCE(SUM(CASE WHEN player_id=? THEN 1 ELSE 0 END), 0)"
        + " FROM boss_avatar_reward_claims WHERE session_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, playerId);
      ps.setString(2, sessionId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new int[] {rs.getInt(1), rs.getInt(2)} : new int[] {0, 0};
      }
    }
  }

  private static EncounterReward computeReward(
      String sessionId, int challengerCount, long playerId) {
    ScalingProfile scale = scalingFor(challengerCount);
    int gold = (int) Math.round(500.0 * scale.damageMultiplier());
    int tokens = scale.soloMode() ? 2 : 2 + challengerCount;
    return new EncounterReward(true, false, sessionId, playerId, gold, tokens);
  }

  private int consumeAttemptDb(Database db, long playerId, String encounterId, String cycleKey) {
    String sql = "INSERT INTO boss_avatar_attempts"
        + "(player_id, encounter_id, cycle_key, used_count, updated_at) VALUES(?,?,?,1,?)"
        + " ON CONFLICT(player_id, encounter_id, cycle_key) DO UPDATE SET"
        + " used_count = used_count + 1, updated_at = excluded.updated_at"
        + " WHERE boss_avatar_attempts.used_count < ? RETURNING used_count";
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      ensureSchema(conn);
      int used = 0;
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, playerId);
        ps.setString(2, encounterId);
        ps.setString(3, cycleKey);
        ps.setLong(4, System.currentTimeMillis());
        ps.setInt(5, MAX_DAILY_ATTEMPTS);
        try (ResultSet rs = ps.executeQuery()) {
          used = rs.next() ? rs.getInt(1) : 0;
        }
      }
      if (used <= 0) {
        attemptCounts.put(quotaKey(playerId, encounterId, cycleKey), MAX_DAILY_ATTEMPTS);
        throw new IllegalStateException("Daily boss avatar challenge limit reached");
      }
      tx.commit();
      return used;
    } catch (SQLException failure) {
      throw new IllegalStateException("Boss avatar attempt update failed", failure);
    }
  }

  private static void insertRewardClaim(Connection conn, EncounterReward reward, long nowMs)
      throws SQLException {
    String sql = "INSERT INTO boss_avatar_reward_claims"
        + "(session_id, player_id, gold, tokens, claimed_at) VALUES(?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, reward.sessionId());
      ps.setLong(2, reward.playerId());
      ps.setInt(3, reward.gold());
      ps.setInt(4, reward.tokens());
      ps.setLong(5, nowMs);
      ps.executeUpdate();
    }
  }

  private static Element childElem(Element parent, String tag) {
    for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
      if (n instanceof Element e && tag.equals(e.getTagName())) {
        return e;
      }
    }
    throw new IllegalArgumentException("Missing tag <" + tag + ">");
  }

  private static String childAttr(Element parent, String tag, String attr) {
    return childElem(parent, tag).getAttribute(attr);
  }
}
