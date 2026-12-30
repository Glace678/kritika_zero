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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
      PhaseMechanic mechanic) {}

  private record AuthoritativeSession(
      AvatarSession session,
      long startedAtMs,
      long expiresAtMs,
      long version,
      long endedAtMs,
      long firstCastNowMs,
      long lastCastNowMs,
      String revocationReason) {
    AuthoritativeSession withSession(AvatarSession next, long nextFirstCast, long nextLastCast) {
      return new AuthoritativeSession(
          next, startedAtMs, expiresAtMs, version + 1L, 0L, nextFirstCast, nextLastCast, null);
    }

    AuthoritativeSession terminated(BossPhase finalPhase, long endedMs, String reason) {
      AvatarSession closed = new AvatarSession(
          session.sessionId(), session.encounterId(), session.avatarPlayerId(),
          session.challengerCount(), session.maxHp(), 0.0, 0.0, false, false, Map.of(),
          finalPhase, PhaseMechanic.TERMINATED);
      return new AuthoritativeSession(
          closed, startedAtMs, expiresAtMs, version + 1L, endedMs,
          firstCastNowMs, lastCastNowMs, reason);
    }
  }

  private final Map<String, RoleCombatDefinition> definitions;
  private final LongSupplier clockMs;
  private final long maxTransformDurationMs;
  private final Map<String, Integer> attemptCounts = new ConcurrentHashMap<>();
  private final Map<String, Set<Long>> sessionRewardClaims = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, AuthoritativeSession> sessionsById =
      new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Long, String> activeSessionByPlayer = new ConcurrentHashMap<>();
  private final Object[] playerLocks = initPlayerLocks();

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
      LongSupplier clockMs,
      long maxTransformDurationMs) {
    if (clockMs == null || maxTransformDurationMs <= 0L) {
      throw new IllegalArgumentException("Clock and positive maxTransformDurationMs are required");
    }
    this.definitions = Collections.unmodifiableMap(definitions);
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
    return new BossAvatarEncounterService(
        new LinkedHashMap<>(definitions), clockMs, maxTransformDurationMs);
  }

  public static BossAvatarEncounterService loadFromResourceRoot(Path resourceRoot) throws Exception {
    return loadFromResourceRoot(
        resourceRoot, System::currentTimeMillis, DEFAULT_MAX_TRANSFORM_DURATION_MS);
  }

  public static BossAvatarEncounterService loadFromResourceRoot(
      Path resourceRoot, LongSupplier clockMs, long maxTransformDurationMs) throws Exception {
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
    return new BossAvatarEncounterService(defs, clockMs, maxTransformDurationMs);
  }

  public Set<String> encounterIds() {
    return definitions.keySet();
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
    AvatarSession initial =
        buildInitialSession(sessionId, encounterId, avatarPlayerId, challengerCount, baseBossHp);
    return registerActiveSession(initial);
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
    AvatarSession initial =
        buildInitialSession(sessionId, encounterId, avatarPlayerId, challengerCount, baseBossHp);
    String quotaKey = quotaKey(avatarPlayerId, encounterId, cycleKey);
    if (db != null) {
      int used = consumeAttemptDb(db, avatarPlayerId, encounterId, cycleKey);
      attemptCounts.put(quotaKey, used);
      return registerActiveSession(initial);
    }
    consumeAttemptInMemory(quotaKey);
    return registerActiveSession(initial);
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

  public AvatarSession castAvatarSkill(
      AvatarSession session, String roleKey, long nowMs, long cooldownMs) {
    if (session == null || nowMs < 0L) {
      throw new IllegalArgumentException("Session and non-negative timestamp are required");
    }
    synchronized (playerLock(session.avatarPlayerId())) {
      AuthoritativeSession auth = requireActiveAuthoritative(session, nowMs, true);
      RoleCombatDefinition def = definition(auth.session().encounterId());
      String skillName = def.roleSkillMap().get(roleKey);
      if (skillName == null || cooldownMs <= 0L) {
        throw new IllegalArgumentException("Unsupported boss avatar role or cooldown: " + roleKey);
      }
      long readyAt = auth.session().skillReadyAtMs().getOrDefault(skillName, 0L);
      if (nowMs < readyAt) {
        throw new IllegalStateException("Boss avatar skill on cooldown: " + skillName);
      }
      Map<String, Long> nextCd = new LinkedHashMap<>(auth.session().skillReadyAtMs());
      double cdFactor = cooldownFactor(auth.session().phase(), auth.session().enraged());
      long effectiveCd = Math.max(500L, (long) (cooldownMs * cdFactor));
      nextCd.put(skillName, nowMs + effectiveCd);
      AvatarSession next = new AvatarSession(
          auth.session().sessionId(), auth.session().encounterId(), auth.session().avatarPlayerId(),
          auth.session().challengerCount(), auth.session().maxHp(), auth.session().currentHp(),
          auth.session().superArmor(), auth.session().enraged(), true,
          Collections.unmodifiableMap(nextCd), auth.session().phase(), auth.session().mechanic());
      long firstCast = auth.firstCastNowMs() < 0L ? nowMs : auth.firstCastNowMs();
      sessionsById.put(next.sessionId(), auth.withSession(next, firstCast, nowMs));
      return next;
    }
  }

  public AvatarSession applyDamage(AvatarSession session, double damage, double armorBreak) {
    if (session == null || !Double.isFinite(damage) || !Double.isFinite(armorBreak)
        || damage < 0.0 || armorBreak < 0.0) {
      throw new IllegalArgumentException("Invalid damage update");
    }
    synchronized (playerLock(session.avatarPlayerId())) {
      AuthoritativeSession auth = requireActiveAuthoritative(session, clockMs.getAsLong(), false);
      AvatarSession current = auth.session();
      double nextArmor = Math.max(0.0, current.superArmor() - armorBreak);
      double multiplier = nextArmor <= 0.0 ? 1.25 : 1.0;
      double nextHp = Math.max(0.0, current.currentHp() - damage * multiplier);
      BossPhase nextPhase = resolvePhase(current.phase(), nextHp, current.maxHp());
      boolean enraged = current.enraged() || nextPhase == BossPhase.PHASE_3_ENRAGED;
      boolean active = nextHp > 0.0;
      PhaseMechanic nextMechanic = mechanicForPhase(current.phase(), nextPhase, current.mechanic());
      AvatarSession next = new AvatarSession(
          current.sessionId(), current.encounterId(), current.avatarPlayerId(),
          current.challengerCount(), current.maxHp(), nextHp, nextArmor,
          enraged, active, active ? current.skillReadyAtMs() : Map.of(), nextPhase, nextMechanic);
      if (active) {
        sessionsById.put(
            next.sessionId(), auth.withSession(next, auth.firstCastNowMs(), auth.lastCastNowMs()));
      } else {
        sessionsById.put(
            next.sessionId(),
            new AuthoritativeSession(
                next, auth.startedAtMs(), auth.expiresAtMs(), auth.version() + 1L,
                clockMs.getAsLong(), auth.firstCastNowMs(), auth.lastCastNowMs(), "DEFEATED"));
        activeSessionByPlayer.remove(current.avatarPlayerId(), current.sessionId());
      }
      return next;
    }
  }

  public AvatarSession transitionMechanic(AvatarSession session, PhaseMechanic targetMechanic) {
    if (session == null || targetMechanic == null) {
      throw new IllegalArgumentException("Session and target mechanic are required");
    }
    synchronized (playerLock(session.avatarPlayerId())) {
      AuthoritativeSession auth = requireActiveAuthoritative(session, clockMs.getAsLong(), false);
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

  public AvatarSession endEncounter(AvatarSession session) {
    if (session == null) {
      throw new IllegalArgumentException("Session is required");
    }
    synchronized (playerLock(session.avatarPlayerId())) {
      AuthoritativeSession auth = sessionsById.get(session.sessionId());
      if (auth != null) {
        if (auth.session().avatarPlayerId() != session.avatarPlayerId()) {
          throw new IllegalStateException("Boss avatar session identity mismatch");
        }
        BossPhase finalPhase =
            auth.session().phase() == BossPhase.DEFEATED ? BossPhase.DEFEATED : BossPhase.ABANDONED;
        AuthoritativeSession closed = auth.terminated(finalPhase, clockMs.getAsLong(), "END_ENCOUNTER");
        sessionsById.put(session.sessionId(), closed);
        activeSessionByPlayer.remove(auth.session().avatarPlayerId(), session.sessionId());
        return closed.session();
      }
      BossPhase finalPhase =
          session.phase() == BossPhase.DEFEATED ? BossPhase.DEFEATED : BossPhase.ABANDONED;
      return new AvatarSession(
          session.sessionId(), session.encounterId(), session.avatarPlayerId(),
          session.challengerCount(), session.maxHp(), 0.0, 0.0, false, false, Map.of(),
          finalPhase, PhaseMechanic.TERMINATED);
    }
  }

  public Optional<AvatarSession> revokeActiveAvatar(long playerId, String reason) {
    if (playerId <= 0L) {
      return Optional.empty();
    }
    String normalizedReason = (reason == null || reason.isBlank()) ? "REVOKED" : reason;
    synchronized (playerLock(playerId)) {
      String activeId = activeSessionByPlayer.remove(playerId);
      if (activeId == null) {
        return Optional.empty();
      }
      AuthoritativeSession auth = sessionsById.get(activeId);
      if (auth == null || !auth.session().active()) {
        return Optional.empty();
      }
      AuthoritativeSession closed =
          auth.terminated(BossPhase.ABANDONED, clockMs.getAsLong(), normalizedReason);
      sessionsById.put(activeId, closed);
      return Optional.of(closed.session());
    }
  }

  public Optional<AvatarSession> activeSessionForPlayer(long playerId) {
    if (playerId <= 0L) {
      return Optional.empty();
    }
    synchronized (playerLock(playerId)) {
      String activeId = activeSessionByPlayer.get(playerId);
      if (activeId == null) {
        return Optional.empty();
      }
      AuthoritativeSession auth = sessionsById.get(activeId);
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
    for (AuthoritativeSession candidate : sessionsById.values()) {
      if (sweepCandidate(candidate, nowMs)) {
        expired++;
      }
    }
    return expired;
  }

  private boolean sweepCandidate(AuthoritativeSession candidate, long nowMs) {
    String sessionId = candidate.session().sessionId();
    long playerId = candidate.session().avatarPlayerId();
    if (candidate.session().active() && nowMs >= candidate.expiresAtMs()) {
      synchronized (playerLock(playerId)) {
        AuthoritativeSession current = sessionsById.get(sessionId);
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
      synchronized (playerLock(playerId)) {
        AuthoritativeSession current = sessionsById.get(sessionId);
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
    if (session == null || playerId <= 0L || session.active()
        || session.phase() != BossPhase.DEFEATED) {
      String sid = session == null ? "" : session.sessionId();
      return new EncounterReward(false, false, sid, playerId, 0, 0);
    }
    AuthoritativeSession auth = sessionsById.get(session.sessionId());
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
    AuthoritativeSession record =
        new AuthoritativeSession(initial, now, expiresAt, 1L, 0L, -1L, -1L, null);
    synchronized (playerLock(playerId)) {
      if (sessionsById.putIfAbsent(initial.sessionId(), record) != null) {
        throw new IllegalArgumentException("Duplicate boss avatar sessionId: " + initial.sessionId());
      }
      String prevId = activeSessionByPlayer.put(playerId, initial.sessionId());
      if (prevId != null && !prevId.equals(initial.sessionId())) {
        AuthoritativeSession prev = sessionsById.get(prevId);
        if (prev != null && prev.session().active()) {
          sessionsById.put(prevId, prev.terminated(BossPhase.ABANDONED, now, "SUPERSEDED"));
        }
      }
    }
    pruneIfOverCapacity();
    return initial;
  }

  private AuthoritativeSession requireActiveAuthoritative(
      AvatarSession incoming, long actionNowMs, boolean checkCastClock) {
    AuthoritativeSession auth = sessionsById.get(incoming.sessionId());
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
      AuthoritativeSession auth, long clockNow, long actionNowMs, boolean checkCastClock) {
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

  private void expireSessionLocked(AuthoritativeSession auth, long endedMs) {
    String sessionId = auth.session().sessionId();
    sessionsById.put(sessionId, auth.terminated(BossPhase.ABANDONED, endedMs, "TTL_EXPIRED"));
    activeSessionByPlayer.remove(auth.session().avatarPlayerId(), sessionId);
  }

  private void pruneIfOverCapacity() {
    if (sessionsById.size() <= MAX_TRACKED_SESSIONS) {
      return;
    }
    List<AuthoritativeSession> terminated = sessionsById.values().stream()
        .filter(s -> !s.session().active())
        .sorted(Comparator.comparingLong(AuthoritativeSession::endedAtMs))
        .toList();
    int toRemove = sessionsById.size() - MAX_TRACKED_SESSIONS;
    for (int i = 0; i < Math.min(toRemove, terminated.size()); i++) {
      AuthoritativeSession candidate = terminated.get(i);
      sessionsById.remove(candidate.session().sessionId(), candidate);
    }
  }

  private Object playerLock(long playerId) {
    return playerLocks[Math.floorMod(Long.hashCode(playerId), PLAYER_LOCK_STRIPES)];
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

  private EncounterReward claimRewardInMemory(AvatarSession session, long playerId) {
    Set<Long> claimants =
        sessionRewardClaims.computeIfAbsent(session.sessionId(), k -> ConcurrentHashMap.newKeySet());
    synchronized (claimants) {
      if (claimants.contains(playerId)) {
        return new EncounterReward(false, true, session.sessionId(), playerId, 0, 0);
      }
      if (claimants.size() >= session.challengerCount()) {
        return new EncounterReward(false, false, session.sessionId(), playerId, 0, 0);
      }
      claimants.add(playerId);
    }
    return computeReward(session, playerId);
  }

  private EncounterReward claimRewardDb(Database db, AvatarSession session, long playerId) {
    EncounterReward reward = computeReward(session, playerId);
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      ensureSchema(conn);
      int[] stats = querySessionClaims(conn, session.sessionId(), playerId);
      if (stats[1] > 0) {
        rememberClaim(session.sessionId(), playerId);
        return new EncounterReward(false, true, session.sessionId(), playerId, 0, 0);
      }
      if (stats[0] >= session.challengerCount()) {
        return new EncounterReward(false, false, session.sessionId(), playerId, 0, 0);
      }
      insertRewardClaim(conn, reward, System.currentTimeMillis());
      tx.commit();
      rememberClaim(session.sessionId(), playerId);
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

  private static EncounterReward computeReward(AvatarSession session, long playerId) {
    ScalingProfile scale = scalingFor(session.challengerCount());
    int gold = (int) Math.round(500.0 * scale.damageMultiplier());
    int tokens = scale.soloMode() ? 2 : 2 + session.challengerCount();
    return new EncounterReward(true, false, session.sessionId(), playerId, gold, tokens);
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
