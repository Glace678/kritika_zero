/* 【模块职责】统一 L024 特殊竞速与探索 Buff 权威闸门：事务内 SQLite 持久化 + 双路战斗引擎（CombatModifiers / BuffTickScheduler）互斥槽与跨组全局封顶。
 * 【上游入口与下游输出】L024SpecialTimeAttackService 领奖事务调用 applyAwardsInTx；房间战斗调用 applyDual / hydrateActiveBuffs / evictScope；读写独占表 l024_exploration_buff_state。
 * 【线程模型与不变量】持久化使用调用方事务连接，违例抛出异常触发整事务回滚；内存态按 actorSerial 分段加锁（锁序固定 ActorBuffState -> CombatModifiers / BuffTickScheduler），evictScope 同步清理双路并回收内存索引。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 L024ExplorationBuffGuardTest 与 L024SpecialTimeAttackTest 全量回归。
 */

package org.jfzr.expansion.l024;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.combat.CombatModifiers;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.world.stage.SpecialTimeAttackCatalog.Award;
import org.jfzr.world.stage.SpecialTimeAttackCatalog.Rule;

/**
 * Unified server-authoritative guardrail for L024 exploration and special time-attack buffs,
 * bridging SQLite persistence ({@code l024_exploration_buff_state}) with dual-path combat
 * synchronization ({@link CombatModifiers} and {@link BuffTickScheduler}).
 */
public final class L024ExplorationBuffGate {
  public static final int DEFAULT_MAX_ACTIVE_PER_GROUP = 1;
  public static final int DEFAULT_MAX_TOTAL_ACTIVE = 4;
  public static final long DEFAULT_BUFF_DURATION_MS = TimeUnit.HOURS.toMillis(1);
  private static final double DELTA_EPS = 1e-12;

  private static final String SCHEMA_DDL = """
      CREATE TABLE IF NOT EXISTS l024_exploration_buff_state (
        character_id INTEGER NOT NULL,
        buff_id TEXT NOT NULL,
        mutex_group TEXT NOT NULL,
        buff_level INTEGER NOT NULL,
        source_rule_id TEXT NOT NULL,
        applied_time_ms INTEGER NOT NULL,
        expire_time_ms INTEGER NOT NULL,
        PRIMARY KEY (character_id, buff_id))
      """;

  private static final String COUNT_ACTIVE_IN_GROUP_SQL = """
      SELECT COUNT(*) FROM l024_exploration_buff_state
      WHERE character_id = ? AND mutex_group = ? AND buff_id <> ? AND expire_time_ms > ?
      """;

  private static final String COUNT_ACTIVE_TOTAL_SQL = """
      SELECT COUNT(*) FROM l024_exploration_buff_state
      WHERE character_id = ? AND buff_id <> ? AND expire_time_ms > ?
      """;

  private static final String UPSERT_BUFF_SQL = """
      INSERT INTO l024_exploration_buff_state (
        character_id, buff_id, mutex_group, buff_level, source_rule_id, applied_time_ms, expire_time_ms)
      VALUES (?, ?, ?, ?, ?, ?, ?)
      ON CONFLICT(character_id, buff_id) DO UPDATE SET
        mutex_group = excluded.mutex_group,
        buff_level = excluded.buff_level,
        source_rule_id = excluded.source_rule_id,
        applied_time_ms = excluded.applied_time_ms,
        expire_time_ms = excluded.expire_time_ms
      """;

  private static final String SELECT_ACTIVE_SQL = """
      SELECT buff_id, mutex_group, buff_level, source_rule_id, applied_time_ms, expire_time_ms
      FROM l024_exploration_buff_state
      WHERE character_id = ? AND expire_time_ms > ?
      ORDER BY applied_time_ms ASC, buff_id ASC
      """;

  /** Whitelisted persistence buff policy entry defining mutex group, max level, and duration. */
  public record BuffPolicy(String buffId, String mutexGroup, int maxLevel, long durationMs) {
    public BuffPolicy {
      if (buffId == null || buffId.isBlank()) {
        throw new IllegalArgumentException("buffId is required");
      }
      if (mutexGroup == null || mutexGroup.isBlank()) {
        throw new IllegalArgumentException("mutexGroup is required");
      }
      if (maxLevel < 1 || durationMs <= 0L) {
        throw new IllegalArgumentException("maxLevel must be >= 1 and durationMs > 0");
      }
      buffId = buffId.strip();
      mutexGroup = mutexGroup.strip();
    }
  }

  /** Persisted active hidden-affix buff snapshot for a character. */
  public record AppliedBuff(
      int characterId,
      String buffId,
      String mutexGroup,
      int buffLevel,
      String sourceRuleId,
      long appliedTimeMs,
      long expireTimeMs) {}

  public enum RejectReason {
    NONE,
    INVALID_REQUEST,
    BOSS_ONLY_EFFECT,
    NOT_WHITELISTED,
    EXPLORATION_LOCKED
  }

  public record ActivationRequest(
      String scopeKey,
      long characterId,
      int actorSerial,
      int casterSerial,
      String effectId,
      long nowMs) {}

  public record ActiveSlot(
      String effectId,
      String mutexGroup,
      String canonicalSourceKey,
      int stacks,
      long endTimeMs,
      Map<String, Double> appliedDeltas,
      Map<String, Double> installedPerStackDeltas) {
    public ActiveSlot {
      appliedDeltas = appliedDeltas == null ? Map.of() : Map.copyOf(appliedDeltas);
      installedPerStackDeltas =
          installedPerStackDeltas == null ? Map.of() : Map.copyOf(installedPerStackDeltas);
    }
  }

  public record GateDecision(
      boolean allowed,
      RejectReason rejectReason,
      String effectId,
      String mutexGroup,
      String canonicalSourceKey,
      String evictedEffectId,
      int appliedStacks,
      long endTimeMs,
      Map<String, Double> clampedDeltas,
      BuffTickScheduler.BuffSnapshot buffSnapshot) {
    static GateDecision rejected(RejectReason reason, String effectId) {
      return new GateDecision(
          false, reason, effectId == null ? "" : effectId, "", "", "", 0, 0L, Map.of(), null);
    }
  }

  private record SlotTransition(
      ActiveSlot previousSlot,
      ActiveSlot nextSlot,
      String evictedEffectId,
      long effectiveRemainingMs,
      Map<String, Double> clampedDeltas,
      Map<String, Double> installedPerStackDeltas) {}

  private static final class ActorBuffState {
    String scopeKey;
    final Map<String, ActiveSlot> activeByGroup = new HashMap<>();
    boolean evicted;
  }

  private final Map<String, BuffPolicy> whitelist;
  private final int maxActivePerGroup;
  private final int maxTotalActive;
  private final L024ExplorationBuffPolicy policy;
  private final L024ExplorationEffectGuard_PR1064 unlockGuard;
  private final ConcurrentHashMap<Integer, ActorBuffState> actorStates = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Set<Integer>> scopeActors = new ConcurrentHashMap<>();

  /**
   * Backward-compatible persistence-only constructor used by SQLite reward claim callers and
   * existing tests. Derives a matching dual-path policy from {@code whitelist}.
   */
  public L024ExplorationBuffGate(
      Map<String, BuffPolicy> whitelist, int maxActivePerGroup, int maxTotalActive) {
    this(
        derivePolicyFromWhitelist(whitelist),
        new L024ExplorationEffectGuard_PR1064(),
        whitelist,
        maxActivePerGroup,
        maxTotalActive);
  }

  /**
   * Unified dual-path constructor deriving persistence whitelist entries from {@code policy} with
   * default persistence group/total caps.
   */
  public L024ExplorationBuffGate(
      L024ExplorationBuffPolicy policy, L024ExplorationEffectGuard_PR1064 unlockGuard) {
    this(
        policy,
        unlockGuard,
        deriveWhitelistFromPolicy(policy),
        DEFAULT_MAX_ACTIVE_PER_GROUP,
        DEFAULT_MAX_TOTAL_ACTIVE);
  }

  /** Unified constructor with explicit dual-path policy, unlock guard, and persistence caps. */
  public L024ExplorationBuffGate(
      L024ExplorationBuffPolicy policy,
      L024ExplorationEffectGuard_PR1064 unlockGuard,
      int maxActivePerGroup,
      int maxTotalActive) {
    this(
        policy,
        unlockGuard,
        deriveWhitelistFromPolicy(policy),
        maxActivePerGroup,
        maxTotalActive);
  }

  /** Full unified constructor with explicit dual-path policy, unlock guard, and persistence map. */
  public L024ExplorationBuffGate(
      L024ExplorationBuffPolicy policy,
      L024ExplorationEffectGuard_PR1064 unlockGuard,
      Map<String, BuffPolicy> whitelist,
      int maxActivePerGroup,
      int maxTotalActive) {
    if (policy == null || unlockGuard == null) {
      throw new IllegalArgumentException("policy and unlockGuard must not be null");
    }
    if (whitelist == null) {
      throw new IllegalArgumentException("whitelist is required");
    }
    if (maxActivePerGroup < 1 || maxTotalActive < maxActivePerGroup) {
      throw new IllegalArgumentException("invalid mutex-group or total buff cap");
    }
    this.policy = policy;
    this.unlockGuard = unlockGuard;
    this.whitelist = Collections.unmodifiableMap(new LinkedHashMap<>(whitelist));
    this.maxActivePerGroup = maxActivePerGroup;
    this.maxTotalActive = maxTotalActive;
  }

  /** Builds a unified gate from authoritative catalog rules using rule groups as mutex groups. */
  public static L024ExplorationBuffGate fromRules(Map<String, Rule> rules) {
    return fromRules(rules, DEFAULT_MAX_ACTIVE_PER_GROUP, DEFAULT_MAX_TOTAL_ACTIVE);
  }

  /** Builds a unified gate from authoritative catalog rules with explicit group and total caps. */
  public static L024ExplorationBuffGate fromRules(
      Map<String, Rule> rules, int maxActivePerGroup, int maxTotalActive) {
    Map<String, BuffPolicy> policies = new LinkedHashMap<>();
    if (rules != null) {
      for (Rule rule : rules.values()) {
        String group = rule.group().isBlank() ? "default_time_attack" : rule.group().strip();
        long durationMs = TimeUnit.HOURS.toMillis(rule.condition().hours());
        for (Award buff : rule.buffs()) {
          BuffPolicy existing = policies.get(buff.id());
          int maxLevel = existing == null ? buff.count() : Math.max(existing.maxLevel(), buff.count());
          long dur = existing == null ? durationMs : Math.max(existing.durationMs(), durationMs);
          policies.put(buff.id(), new BuffPolicy(buff.id(), group, maxLevel, dur));
        }
      }
    }
    L024ExplorationBuffPolicy combatPolicy =
        L024ExplorationBuffPolicy.fromSpecialTimeAttackRules(
            rules, Map.of(), L024ExplorationBuffPolicy.DEFAULT_GLOBAL_STAT_CAPS);
    return new L024ExplorationBuffGate(
        combatPolicy,
        new L024ExplorationEffectGuard_PR1064(),
        policies,
        maxActivePerGroup,
        maxTotalActive);
  }

  public static void ensureSchema(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(SCHEMA_DDL);
    }
  }

  public boolean isWhitelisted(String buffId) {
    return buffId != null && whitelist.containsKey(buffId.strip());
  }

  public int maxActivePerGroup() {
    return maxActivePerGroup;
  }

  public int maxTotalActive() {
    return maxTotalActive;
  }

  public L024ExplorationBuffPolicy policy() {
    return policy;
  }

  /** Diagnostic count of currently tracked actors in memory (0 after eviction/expiry). */
  public int trackedActorCount() {
    return actorStates.size();
  }

  /** Diagnostic count of currently tracked scopes in memory (0 after eviction/expiry). */
  public int trackedScopeCount() {
    return scopeActors.size();
  }

  // ---- SQLite persistence methods ----

  /**
   * Validates and applies all reward buffs inside the caller's SQLite transaction.
   * Rejects any non-whitelisted buff, over-level buff, or mutex-group/total cap breach.
   */
  public List<AppliedBuff> applyAwardsInTx(
      Connection connection, int characterId, String sourceRuleId, List<Award> awards, long nowMs)
      throws SQLException {
    if (awards == null || awards.isEmpty()) {
      return List.of();
    }
    List<AppliedBuff> applied = new ArrayList<>(awards.size());
    for (Award award : awards) {
      BuffPolicy buffPolicy = requireValidPolicy(award);
      enforceCapsInTx(connection, characterId, buffPolicy, nowMs);
      long expireMs = Math.addExact(nowMs, buffPolicy.durationMs());
      upsertBuffInTx(connection, characterId, buffPolicy, award.count(), sourceRuleId, nowMs, expireMs);
      applied.add(
          new AppliedBuff(
              characterId,
              buffPolicy.buffId(),
              buffPolicy.mutexGroup(),
              award.count(),
              sourceRuleId,
              nowMs,
              expireMs));
    }
    return List.copyOf(applied);
  }

  /** Queries currently active (non-expired) exploration buffs for a character. */
  public List<AppliedBuff> listActiveBuffs(Connection connection, int characterId, long nowMs)
      throws SQLException {
    List<AppliedBuff> active = new ArrayList<>();
    try (PreparedStatement statement = connection.prepareStatement(SELECT_ACTIVE_SQL)) {
      statement.setInt(1, characterId);
      statement.setLong(2, nowMs);
      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          active.add(
              new AppliedBuff(
                  characterId,
                  rows.getString(1),
                  rows.getString(2),
                  rows.getInt(3),
                  rows.getString(4),
                  rows.getLong(5),
                  rows.getLong(6)));
        }
      }
    }
    return List.copyOf(active);
  }

  // ---- Persistence-to-dual-path combat hydration & sync ----

  /**
   * Reads non-expired persisted buffs from {@code l024_exploration_buff_state} and replays them
   * into {@link CombatModifiers} and/or {@link BuffTickScheduler} using remaining duration and
   * cross-mutex-group global stat capping.
   */
  public List<GateDecision> hydrateActiveBuffs(
      Connection connection,
      int characterId,
      String scopeKey,
      int actorSerial,
      CombatModifiers modifiers,
      BuffTickScheduler scheduler,
      long nowMs,
      long modifierNow,
      TimeUnit modifierClockUnit)
      throws SQLException {
    if (connection == null) {
      throw new IllegalArgumentException("connection must not be null");
    }
    List<AppliedBuff> active = listActiveBuffs(connection, characterId, nowMs);
    return syncAppliedBuffs(
        active, scopeKey, actorSerial, modifiers, scheduler, nowMs, modifierNow, modifierClockUnit);
  }

  /**
   * Synchronizes already-committed {@link AppliedBuff} records into the dual-path combat engines.
   * Must only be called AFTER the SQLite transaction has committed.
   */
  public List<GateDecision> syncAppliedBuffs(
      List<AppliedBuff> appliedBuffs,
      String scopeKey,
      int actorSerial,
      CombatModifiers modifiers,
      BuffTickScheduler scheduler,
      long nowMs,
      long modifierNow,
      TimeUnit modifierClockUnit) {
    if (appliedBuffs == null || appliedBuffs.isEmpty()) {
      return List.of();
    }
    if (scopeKey == null || scopeKey.isBlank() || nowMs < 0L) {
      return List.of(GateDecision.rejected(RejectReason.INVALID_REQUEST, ""));
    }
    if (modifiers != null && modifierClockUnit == null) {
      return List.of(GateDecision.rejected(RejectReason.INVALID_REQUEST, ""));
    }
    if (modifiers == null && scheduler == null) {
      return List.of(GateDecision.rejected(RejectReason.INVALID_REQUEST, ""));
    }
    List<GateDecision> decisions = new ArrayList<>(appliedBuffs.size());
    for (AppliedBuff buff : appliedBuffs) {
      if (buff == null || buff.buffId() == null || buff.buffId().isBlank()) {
        continue;
      }
      long remainingMs = buff.expireTimeMs() - nowMs;
      if (remainingMs <= 0L) {
        continue;
      }
      ActivationRequest req =
          new ActivationRequest(
              scopeKey, buff.characterId(), actorSerial, actorSerial, buff.buffId(), nowMs);
      GateDecision decision =
          executeGated(
              req,
              modifiers,
              scheduler,
              modifierNow,
              modifierClockUnit == null ? TimeUnit.NANOSECONDS : modifierClockUnit,
              Math.max(1, buff.buffLevel()),
              remainingMs);
      decisions.add(decision);
    }
    return List.copyOf(decisions);
  }

  // ---- Dual-path combat gate methods (explicit clock required for CombatModifiers) ----

  /**
   * Explicitly ignores client-supplied source, stat deltas, and duration; uses server policy only.
   * Requires explicit {@code modifierNow} and {@code modifierClockUnit} (use
   * {@code System.nanoTime(), TimeUnit.NANOSECONDS} for live rooms).
   */
  public GateDecision applyToCombatModifiers(
      ActivationRequest request,
      String untrustedSource,
      Map<String, Double> untrustedDeltas,
      long untrustedDurationMs,
      CombatModifiers modifiers,
      long modifierNow,
      TimeUnit modifierClockUnit) {
    return applyToCombatModifiers(request, modifiers, modifierNow, modifierClockUnit);
  }

  public GateDecision applyToCombatModifiers(
      ActivationRequest request,
      CombatModifiers modifiers,
      long modifierNow,
      TimeUnit modifierClockUnit) {
    if (modifiers == null || modifierClockUnit == null) {
      return GateDecision.rejected(RejectReason.INVALID_REQUEST, safeEffectId(request));
    }
    return executeGated(request, modifiers, null, modifierNow, modifierClockUnit, 0, 0L);
  }

  public GateDecision applyToBuffScheduler(
      ActivationRequest request, BuffTickScheduler scheduler) {
    if (scheduler == null) {
      return GateDecision.rejected(RejectReason.INVALID_REQUEST, safeEffectId(request));
    }
    return executeGated(request, null, scheduler, 0L, TimeUnit.NANOSECONDS, 0, 0L);
  }

  /** Explicitly ignores client-supplied BuffSpec fields; uses server policy only. */
  public GateDecision applyToBuffScheduler(
      ActivationRequest request,
      BuffTickScheduler.BuffSpec untrustedSpec,
      BuffTickScheduler scheduler) {
    return applyToBuffScheduler(request, scheduler);
  }

  public GateDecision applyDual(
      ActivationRequest request,
      CombatModifiers modifiers,
      BuffTickScheduler scheduler,
      long modifierNow,
      TimeUnit modifierClockUnit) {
    if (modifiers == null || scheduler == null || modifierClockUnit == null) {
      return GateDecision.rejected(RejectReason.INVALID_REQUEST, safeEffectId(request));
    }
    return executeGated(request, modifiers, scheduler, modifierNow, modifierClockUnit, 0, 0L);
  }

  // ---- Active slot queries & eviction ----

  public Optional<ActiveSlot> activeSlot(String scopeKey, String mutexGroup, long nowMs) {
    if (scopeKey == null || scopeKey.isBlank() || mutexGroup == null || mutexGroup.isBlank()) {
      return Optional.empty();
    }
    String normalizedScope = scopeKey.strip();
    String normalizedGroup = mutexGroup.strip();
    Set<Integer> actors = scopeActors.get(normalizedScope);
    if (actors == null || actors.isEmpty()) {
      return Optional.empty();
    }
    for (Integer actorSerial : List.copyOf(actors)) {
      ActorBuffState state = actorStates.get(actorSerial);
      if (state == null) {
        unlinkScopeActor(normalizedScope, actorSerial);
        continue;
      }
      synchronized (state) {
        if (state.evicted) {
          continue;
        }
        pruneExpiredSlotsLocked(state, nowMs);
        retireIfEmptyLocked(actorSerial, state);
        if (state.evicted || !normalizedScope.equals(state.scopeKey)) {
          continue;
        }
        ActiveSlot slot = state.activeByGroup.get(normalizedGroup);
        if (slot != null) {
          return Optional.of(slot);
        }
      }
    }
    return Optional.empty();
  }

  public Optional<ActiveSlot> activeSlot(int actorSerial, String mutexGroup, long nowMs) {
    if (mutexGroup == null || mutexGroup.isBlank()) {
      return Optional.empty();
    }
    ActorBuffState state = actorStates.get(actorSerial);
    if (state == null) {
      return Optional.empty();
    }
    synchronized (state) {
      if (state.evicted) {
        return Optional.empty();
      }
      pruneExpiredSlotsLocked(state, nowMs);
      retireIfEmptyLocked(actorSerial, state);
      if (state.evicted) {
        return Optional.empty();
      }
      return Optional.ofNullable(state.activeByGroup.get(mutexGroup.strip()));
    }
  }

  public int activeSlotCount(String scopeKey, long nowMs) {
    if (scopeKey == null || scopeKey.isBlank()) {
      return 0;
    }
    String normalizedScope = scopeKey.strip();
    Set<Integer> actors = scopeActors.get(normalizedScope);
    if (actors == null || actors.isEmpty()) {
      return 0;
    }
    int total = 0;
    for (Integer actorSerial : List.copyOf(actors)) {
      ActorBuffState state = actorStates.get(actorSerial);
      if (state == null) {
        unlinkScopeActor(normalizedScope, actorSerial);
        continue;
      }
      synchronized (state) {
        if (state.evicted) {
          continue;
        }
        pruneExpiredSlotsLocked(state, nowMs);
        retireIfEmptyLocked(actorSerial, state);
        if (!state.evicted && normalizedScope.equals(state.scopeKey)) {
          total += state.activeByGroup.size();
        }
      }
    }
    return total;
  }

  public int activeSlotCount(int actorSerial, long nowMs) {
    ActorBuffState state = actorStates.get(actorSerial);
    if (state == null) {
      return 0;
    }
    synchronized (state) {
      if (state.evicted) {
        return 0;
      }
      pruneExpiredSlotsLocked(state, nowMs);
      retireIfEmptyLocked(actorSerial, state);
      return state.evicted ? 0 : state.activeByGroup.size();
    }
  }

  /**
   * Evicts all L024 slots for {@code actorSerial}, detaching them from {@link BuffTickScheduler},
   * overwriting them with immediately-expired empty deltas in {@link CombatModifiers} (without
   * touching non-L024 sources), and reclaiming all in-memory actor/scope indices.
   */
  public int evictScope(
      String scopeKey,
      int actorSerial,
      CombatModifiers modifiers,
      BuffTickScheduler scheduler,
      long nowMs,
      long modifierNow,
      TimeUnit modifierClockUnit) {
    if (scopeKey == null || scopeKey.isBlank()) {
      return 0;
    }
    String normalizedScope = scopeKey.strip();
    ActorBuffState state = actorStates.get(actorSerial);
    if (state == null) {
      unlinkScopeActor(normalizedScope, actorSerial);
      return 0;
    }
    int evicted = 0;
    synchronized (state) {
      if (state.evicted) {
        unlinkScopeActor(normalizedScope, actorSerial);
        return 0;
      }
      evicted = clearAllSlotsLocked(actorSerial, state, modifiers, scheduler, nowMs, modifierNow);
      retireIfEmptyLocked(actorSerial, state);
      unlinkScopeActor(normalizedScope, actorSerial);
    }
    return evicted;
  }

  /**
   * Evicts all L024 slots for {@code actorSerial} from {@link BuffTickScheduler} and in-memory
   * indices. Does NOT clean {@link CombatModifiers}; callers with room modifiers must use the
   * 7-argument {@link #evictScope(String, int, CombatModifiers, BuffTickScheduler, long, long, TimeUnit)}
   * overload.
   */
  public int evictScope(
      String scopeKey, int actorSerial, BuffTickScheduler scheduler, long nowMs) {
    return evictScope(scopeKey, actorSerial, null, scheduler, nowMs, 0L, TimeUnit.NANOSECONDS);
  }

  // ---- Internal dual-path execution ----

  private GateDecision executeGated(
      ActivationRequest request,
      CombatModifiers modifiers,
      BuffTickScheduler scheduler,
      long modifierNow,
      TimeUnit modifierClockUnit,
      int overrideStacks,
      long overrideDurationMs) {
    RejectReason basicError = validateRequest(request);
    if (basicError != RejectReason.NONE) {
      return GateDecision.rejected(basicError, safeEffectId(request));
    }
    L024ExplorationBuffPolicy.BuffRule rule = policy.findRule(request.effectId()).orElse(null);
    if (rule == null) {
      return GateDecision.rejected(RejectReason.NOT_WHITELISTED, request.effectId().strip());
    }
    if (rule.explorationEffect() && !isExplorationUnlocked(request, rule)) {
      return GateDecision.rejected(RejectReason.EXPLORATION_LOCKED, rule.effectId());
    }

    String normalizedScope = request.scopeKey().strip();
    int actorSerial = request.actorSerial();
    while (true) {
      ActorBuffState state =
          actorStates.computeIfAbsent(actorSerial, ignored -> new ActorBuffState());
      synchronized (state) {
        if (state.evicted) {
          continue;
        }
        if (state.scopeKey != null && !state.scopeKey.equals(normalizedScope)) {
          String oldScope = state.scopeKey;
          clearAllSlotsLocked(actorSerial, state, modifiers, scheduler, request.nowMs(), modifierNow);
          unlinkScopeActor(oldScope, actorSerial);
        }
        state.scopeKey = normalizedScope;
        linkScopeActor(normalizedScope, actorSerial);

        SlotTransition transition =
            computeTransitionLocked(state, rule, request.nowMs(), overrideStacks, overrideDurationMs);
        BuffTickScheduler.BuffSnapshot snapshot = null;
        if (scheduler != null) {
          snapshot =
              applySchedulerLocked(
                  request, rule, transition, scheduler, overrideStacks > 0 || overrideDurationMs > 0L);
        }
        if (modifiers != null) {
          applyModifiersLocked(transition, modifiers, modifierNow, modifierClockUnit);
        }
        ActiveSlot slot = transition.nextSlot();
        state.activeByGroup.put(rule.mutexGroup(), slot);
        return new GateDecision(
            true,
            RejectReason.NONE,
            slot.effectId(),
            slot.mutexGroup(),
            slot.canonicalSourceKey(),
            transition.evictedEffectId(),
            slot.stacks(),
            slot.endTimeMs(),
            transition.clampedDeltas(),
            snapshot);
      }
    }
  }

  private boolean isExplorationUnlocked(
      ActivationRequest request, L024ExplorationBuffPolicy.BuffRule rule) {
    if (unlockGuard.isUnlocked(request.characterId(), rule.unlockEntryKey())) {
      return true;
    }
    if (rule.unlockEntryKey().equalsIgnoreCase(rule.effectId())) {
      String raw = request.effectId().strip();
      String normalized = raw.replace('\\', '/');
      if (unlockGuard.isUnlocked(request.characterId(), raw)
          || unlockGuard.isUnlocked(request.characterId(), normalized)
          || unlockGuard.isUnlocked(request.characterId(), normalized.toLowerCase(Locale.ROOT))) {
        return true;
      }
    }
    return false;
  }

  private RejectReason validateRequest(ActivationRequest request) {
    if (request == null || request.scopeKey() == null || request.scopeKey().isBlank()
        || request.effectId() == null || request.effectId().isBlank() || request.nowMs() < 0L) {
      return RejectReason.INVALID_REQUEST;
    }
    if (policy.isBossOnly(request.effectId())) {
      return RejectReason.BOSS_ONLY_EFFECT;
    }
    return RejectReason.NONE;
  }

  private SlotTransition computeTransitionLocked(
      ActorBuffState state,
      L024ExplorationBuffPolicy.BuffRule rule,
      long nowMs,
      int overrideStacks,
      long overrideDurationMs) {
    pruneExpiredSlotsLocked(state, nowMs);

    ActiveSlot existing = state.activeByGroup.get(rule.mutexGroup());
    String evicted = "";
    int nextStacks;
    long effectiveDurationMs =
        overrideDurationMs > 0L ? Math.min(overrideDurationMs, rule.maxDurationMs()) : rule.maxDurationMs();
    long nextEndTimeMs = saturatingAdd(nowMs, effectiveDurationMs);

    if (overrideStacks > 0) {
      nextStacks = Math.clamp(overrideStacks, 1, rule.maxStacks());
      if (existing != null && !existing.effectId().equals(rule.effectId())) {
        evicted = existing.effectId();
      }
    } else if (existing != null && existing.effectId().equals(rule.effectId())) {
      nextStacks = Math.min(rule.maxStacks(), existing.stacks() + 1);
      if (!rule.refreshOnStack()) {
        nextEndTimeMs = existing.endTimeMs();
      }
    } else {
      nextStacks = 1;
      if (existing != null) {
        evicted = existing.effectId();
      }
    }

    Map<String, Double> otherPositive = new LinkedHashMap<>();
    Map<String, Double> otherNegative = new LinkedHashMap<>();
    for (ActiveSlot slot : state.activeByGroup.values()) {
      if (slot.mutexGroup().equals(rule.mutexGroup())) {
        continue;
      }
      for (Map.Entry<String, Double> delta : slot.appliedDeltas().entrySet()) {
        double val = delta.getValue();
        if (val > 0.0) {
          otherPositive.merge(delta.getKey(), val, Double::sum);
        } else if (val < 0.0) {
          otherNegative.merge(delta.getKey(), -val, Double::sum);
        }
      }
    }

    long remainingMs = Math.max(1L, nextEndTimeMs - nowMs);
    String sourceKey = L024ExplorationBuffPolicy.canonicalSourceKey(rule.mutexGroup());
    Map<String, Double> clamped =
        policy.clampWithGlobalBudget(rule, nextStacks, otherPositive, otherNegative);
    Map<String, Double> effectivePerStack = computePerStackDeltas(clamped, nextStacks);
    ActiveSlot nextSlot =
        new ActiveSlot(
            rule.effectId(),
            rule.mutexGroup(),
            sourceKey,
            nextStacks,
            nextEndTimeMs,
            clamped,
            effectivePerStack);
    return new SlotTransition(existing, nextSlot, evicted, remainingMs, clamped, effectivePerStack);
  }

  private BuffTickScheduler.BuffSnapshot applySchedulerLocked(
      ActivationRequest request,
      L024ExplorationBuffPolicy.BuffRule rule,
      SlotTransition transition,
      BuffTickScheduler scheduler,
      boolean forceReinstall) {
    if (!transition.evictedEffectId().isEmpty()) {
      scheduler.detachById(
          request.actorSerial(), transition.evictedEffectId(), Integer.MAX_VALUE, request.nowMs());
    }
    detachStaleMutexBuffs(request.actorSerial(), rule, scheduler, request.nowMs());

    ActiveSlot previous = transition.previousSlot();
    ActiveSlot next = transition.nextSlot();
    boolean sameEffect = previous != null && previous.effectId().equals(rule.effectId());
    boolean perStackChanged =
        !sameEffect
            || !mapsApproxEqual(previous.installedPerStackDeltas(), transition.installedPerStackDeltas());

    BuffTickScheduler.BuffSpec authoritativeSpec =
        new BuffTickScheduler.BuffSpec(
            rule.effectId(),
            rule.category(),
            1,
            rule.maxStacks(),
            transition.effectiveRemainingMs(),
            0L,
            0.0,
            0.0,
            transition.installedPerStackDeltas(),
            rule.refreshOnStack(),
            false);

    if (forceReinstall || perStackChanged || !sameEffect) {
      scheduler.detachById(request.actorSerial(), rule.effectId(), Integer.MAX_VALUE, request.nowMs());
      BuffTickScheduler.BuffSnapshot snapshot = null;
      for (int i = 0; i < next.stacks(); i++) {
        snapshot =
            scheduler.applyBuff(
                request.actorSerial(), request.casterSerial(), authoritativeSpec, request.nowMs());
      }
      return snapshot;
    }

    int currentSchedulerStacks = findSchedulerStacks(scheduler, request.actorSerial(), rule.effectId(), request.nowMs());
    if (currentSchedulerStacks != previous.stacks()) {
      scheduler.detachById(request.actorSerial(), rule.effectId(), Integer.MAX_VALUE, request.nowMs());
      BuffTickScheduler.BuffSnapshot snapshot = null;
      for (int i = 0; i < next.stacks(); i++) {
        snapshot =
            scheduler.applyBuff(
                request.actorSerial(), request.casterSerial(), authoritativeSpec, request.nowMs());
      }
      return snapshot;
    }

    return scheduler.applyBuff(
        request.actorSerial(), request.casterSerial(), authoritativeSpec, request.nowMs());
  }

  private static int findSchedulerStacks(
      BuffTickScheduler scheduler, int actorSerial, String buffId, long nowMs) {
    for (BuffTickScheduler.BuffSnapshot snap : scheduler.activeBuffs(actorSerial, nowMs)) {
      if (snap.buffId().equals(buffId)) {
        return snap.stacks();
      }
    }
    return 0;
  }

  private void detachStaleMutexBuffs(
      int actorSerial,
      L024ExplorationBuffPolicy.BuffRule incomingRule,
      BuffTickScheduler scheduler,
      long nowMs) {
    List<BuffTickScheduler.BuffSnapshot> active = scheduler.activeBuffs(actorSerial, nowMs);
    for (BuffTickScheduler.BuffSnapshot snap : active) {
      if (snap.buffId().equals(incomingRule.effectId())) {
        continue;
      }
      Optional<L024ExplorationBuffPolicy.BuffRule> existingRule = policy.findRule(snap.buffId());
      if (existingRule.isPresent()
          && existingRule.get().mutexGroup().equals(incomingRule.mutexGroup())) {
        scheduler.detachById(actorSerial, snap.buffId(), Integer.MAX_VALUE, nowMs);
      }
    }
  }

  private void applyModifiersLocked(
      SlotTransition transition,
      CombatModifiers modifiers,
      long modifierNow,
      TimeUnit modifierClockUnit) {
    long durationInUnit =
        modifierClockUnit.convert(transition.effectiveRemainingMs(), TimeUnit.MILLISECONDS);
    long until = saturatingAddNonPermanent(modifierNow, Math.max(1L, durationInUnit));
    modifiers.put(
        transition.nextSlot().canonicalSourceKey(),
        transition.clampedDeltas(),
        until,
        modifierNow);
  }

  private int clearAllSlotsLocked(
      int actorSerial,
      ActorBuffState state,
      CombatModifiers modifiers,
      BuffTickScheduler scheduler,
      long nowMs,
      long modifierNow) {
    int cleared = 0;
    for (ActiveSlot slot : state.activeByGroup.values()) {
      if (scheduler != null) {
        scheduler.detachById(actorSerial, slot.effectId(), Integer.MAX_VALUE, nowMs);
      }
      if (modifiers != null) {
        modifiers.put(slot.canonicalSourceKey(), Map.of(), modifierNow, modifierNow);
      }
      cleared++;
    }
    state.activeByGroup.clear();
    return cleared;
  }

  private void pruneExpiredSlotsLocked(ActorBuffState state, long nowMs) {
    state.activeByGroup.values().removeIf(slot -> nowMs >= slot.endTimeMs());
  }

  private void retireIfEmptyLocked(int actorSerial, ActorBuffState state) {
    if (state.activeByGroup.isEmpty()) {
      String oldScope = state.scopeKey;
      state.scopeKey = null;
      state.evicted = true;
      actorStates.remove(actorSerial, state);
      unlinkScopeActor(oldScope, actorSerial);
    }
  }

  private void linkScopeActor(String scopeKey, int actorSerial) {
    scopeActors.compute(
        scopeKey,
        (ignored, existing) -> {
          Set<Integer> set = existing == null ? ConcurrentHashMap.newKeySet() : existing;
          set.add(actorSerial);
          return set;
        });
  }

  private void unlinkScopeActor(String scopeKey, int actorSerial) {
    if (scopeKey == null || scopeKey.isBlank()) {
      return;
    }
    scopeActors.computeIfPresent(
        scopeKey,
        (ignored, existing) -> {
          existing.remove(actorSerial);
          return existing.isEmpty() ? null : existing;
        });
  }

  private static Map<String, Double> computePerStackDeltas(
      Map<String, Double> clampedTotals, int stacks) {
    if (clampedTotals.isEmpty()) {
      return Map.of();
    }
    Map<String, Double> perStack = new LinkedHashMap<>(clampedTotals.size());
    for (Map.Entry<String, Double> entry : clampedTotals.entrySet()) {
      perStack.put(entry.getKey(), entry.getValue() / stacks);
    }
    return Map.copyOf(perStack);
  }

  private static boolean mapsApproxEqual(Map<String, Double> a, Map<String, Double> b) {
    if (a.size() != b.size()) {
      return false;
    }
    for (Map.Entry<String, Double> entry : a.entrySet()) {
      Double other = b.get(entry.getKey());
      if (other == null || Math.abs(entry.getValue() - other) > DELTA_EPS) {
        return false;
      }
    }
    return true;
  }

  private static L024ExplorationBuffPolicy derivePolicyFromWhitelist(
      Map<String, BuffPolicy> whitelist) {
    if (whitelist == null) {
      throw new IllegalArgumentException("whitelist is required");
    }
    List<L024ExplorationBuffPolicy.BuffRule> rules = new ArrayList<>(whitelist.size());
    for (BuffPolicy bp : whitelist.values()) {
      if (bp == null) {
        continue;
      }
      if (!L024EffectPathPolicy.isPlayerAllowedEffect(bp.buffId().replace('\\', '/'))) {
        continue;
      }
      rules.add(
          new L024ExplorationBuffPolicy.BuffRule(
              bp.buffId(),
              bp.mutexGroup(),
              false,
              "",
              L024ExplorationBuffPolicy.CATEGORY_SPEEDRUN,
              bp.maxLevel(),
              bp.durationMs(),
              Map.of(),
              Map.of(),
              true));
    }
    return L024ExplorationBuffPolicy.of(
        rules,
        L024ExplorationBuffPolicy.DEFAULT_BOSS_ONLY_IDS,
        L024ExplorationBuffPolicy.DEFAULT_GLOBAL_STAT_CAPS);
  }

  private static Map<String, BuffPolicy> deriveWhitelistFromPolicy(
      L024ExplorationBuffPolicy policy) {
    if (policy == null) {
      throw new IllegalArgumentException("policy must not be null");
    }
    Map<String, BuffPolicy> derived = new LinkedHashMap<>();
    for (L024ExplorationBuffPolicy.BuffRule rule : policy.rules().values()) {
      derived.put(
          rule.effectId(),
          new BuffPolicy(
              rule.effectId(), rule.mutexGroup(), rule.maxStacks(), rule.maxDurationMs()));
    }
    return derived;
  }

  // ---- Internal SQLite helpers ----

  private BuffPolicy requireValidPolicy(Award award) {
    if (award == null || award.id() == null || award.id().isBlank()) {
      throw new BusinessRejectionException("invalid exploration buff award");
    }
    BuffPolicy buffPolicy = whitelist.get(award.id().strip());
    if (buffPolicy == null) {
      throw new BusinessRejectionException("exploration buff not whitelisted: " + award.id());
    }
    if (award.count() < 1 || award.count() > buffPolicy.maxLevel()) {
      throw new BusinessRejectionException(
          "exploration buff level exceeds cap: " + award.id() + " lv=" + award.count());
    }
    return buffPolicy;
  }

  private void enforceCapsInTx(
      Connection connection, int characterId, BuffPolicy buffPolicy, long nowMs) throws SQLException {
    int groupCount =
        countActive(
            connection,
            COUNT_ACTIVE_IN_GROUP_SQL,
            characterId,
            buffPolicy.mutexGroup(),
            buffPolicy.buffId(),
            nowMs);
    if (groupCount >= maxActivePerGroup) {
      throw new BusinessRejectionException(
          "exploration buff mutex group cap reached: " + buffPolicy.mutexGroup());
    }
    int totalCount = countActiveTotal(connection, characterId, buffPolicy.buffId(), nowMs);
    if (totalCount >= maxTotalActive) {
      throw new BusinessRejectionException("exploration buff total active cap reached");
    }
  }

  private static int countActive(
      Connection connection,
      String sql,
      int characterId,
      String mutexGroup,
      String buffId,
      long nowMs)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, mutexGroup);
      statement.setString(3, buffId);
      statement.setLong(4, nowMs);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static int countActiveTotal(
      Connection connection, int characterId, String buffId, long nowMs) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(COUNT_ACTIVE_TOTAL_SQL)) {
      statement.setInt(1, characterId);
      statement.setString(2, buffId);
      statement.setLong(3, nowMs);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static void upsertBuffInTx(
      Connection connection,
      int characterId,
      BuffPolicy buffPolicy,
      int buffLevel,
      String sourceRuleId,
      long nowMs,
      long expireMs)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(UPSERT_BUFF_SQL)) {
      statement.setInt(1, characterId);
      statement.setString(2, buffPolicy.buffId());
      statement.setString(3, buffPolicy.mutexGroup());
      statement.setInt(4, buffLevel);
      statement.setString(5, sourceRuleId == null ? "" : sourceRuleId);
      statement.setLong(6, nowMs);
      statement.setLong(7, expireMs);
      if (statement.executeUpdate() != 1) {
        throw new SQLException("Failed to upsert l024_exploration_buff_state");
      }
    }
  }

  private static String safeEffectId(ActivationRequest request) {
    if (request == null || request.effectId() == null) {
      return "";
    }
    return request.effectId().strip();
  }

  private static long saturatingAdd(long base, long delta) {
    long sum = base + delta;
    if (((base ^ sum) & (delta ^ sum)) < 0L) {
      return delta >= 0L ? Long.MAX_VALUE : Long.MIN_VALUE;
    }
    return sum;
  }

  private static long saturatingAddNonPermanent(long base, long delta) {
    long sum = saturatingAdd(base, delta);
    return sum == Long.MAX_VALUE ? Long.MAX_VALUE - 1L : sum;
  }
}
