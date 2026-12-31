/* 【模块职责】维护按 (characterId, runId) 隔离的服务端权威华丽度实时状态机与战斗事件适配器。
 * 【上游入口与下游输出】接收 0xA99E 技能、StageProjectileContact 命中/浮空/破霸/受击事件；向结算桥输出巅峰评级快照。
 * 【线程模型与不变量】并发按 RunKey 细粒度加锁，只读复用 StyleDirectorEngine 常量与衰减规则，单调时钟不可倒退。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 L023StyleDirectorLifecycleTest 与 build.py；禁止修改存量共享类。
 */

package org.jfzr.expansion.l023;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.jfzr.combat.SkillCast;
import org.jfzr.feature.zenith.StyleDirectorEngine;
import org.jfzr.feature.zenith.StyleDirectorEngine.StyleRank;
import org.jfzr.session.Session;

public final class L023AuthoritativeStyleTracker {
  public static final String ENABLED_PROPERTY = "jfzr.expansion.l023.enabled";
  public static final long COMBO_WINDOW_NANOS = 4_000_000_000L;
  public static final int RECENT_SKILL_WINDOW = 16;
  public static final double DEFAULT_DAMAGE_PENALTY = 30.0;
  public static final double AIRBORNE_BONUS = 6.0;
  public static final double EX_SKILL_BONUS = 12.0;
  public static final double COUNTER_BONUS = 5.0;
  public static final double BACK_ATTACK_BONUS = 3.0;
  public static final double PENALTY_RECOVERY_PER_HIT = 6.0;
  public static final int BASIC_ATTACK_SKILL_CODE = 1;
  private static final int MAX_TRACKED_RUNS = 4096;

  private static final L023AuthoritativeStyleTracker SHARED = new L023AuthoritativeStyleTracker();

  public enum StyleEventType {
    BASIC_ATTACK,
    SKILL_HIT,
    AIRBORNE_FOLLOWUP,
    TOUGHNESS_BREAK,
    PERFECT_EVADE,
    PERFECT_PARRY,
    EX_SKILL,
    PLAYER_DAMAGED
  }

  public record RunKey(long characterId, String runId) {
    public RunKey {
      Objects.requireNonNull(runId, "runId");
    }
  }

  public record CombatHitSignal(
      long characterId,
      String runId,
      boolean villageEntry,
      int skillCode,
      double authoritativeDamage,
      boolean airborne,
      boolean toughnessBroken,
      boolean counter,
      boolean back,
      boolean exSkill,
      long nowNanos) {}

  public record StyleSnapshot(
      boolean validRun,
      double currentScore,
      StyleRank currentRank,
      double peakScore,
      StyleRank peakRank,
      int comboCount,
      int peakCombo,
      int validHits,
      int distinctSkills,
      double shannonEntropyBits,
      boolean noHitIntact,
      long lastValidHitNanos) {
    public static StyleSnapshot empty() {
      return new StyleSnapshot(
          false,
          StyleDirectorEngine.MIN_SCORE,
          StyleRank.D,
          StyleDirectorEngine.MIN_SCORE,
          StyleRank.D,
          0,
          0,
          0,
          0,
          0.0,
          false,
          0L);
    }
  }

  private final StyleDirectorEngine engine;
  private final Map<RunKey, L023StyleRunState> states = new LinkedHashMap<>(64, 0.75f, true);
  private final Map<Long, String> activeRunByCharacter = new LinkedHashMap<>();

  public L023AuthoritativeStyleTracker() {
    this(new StyleDirectorEngine());
  }

  public L023AuthoritativeStyleTracker(StyleDirectorEngine engine) {
    this.engine = Objects.requireNonNull(engine, "engine");
  }

  public static L023AuthoritativeStyleTracker shared() {
    return SHARED;
  }

  public static boolean isEnabled() {
    String flag = System.getProperty(ENABLED_PROPERTY);
    if (flag == null || flag.isBlank()) {
      return true;
    }
    return Boolean.parseBoolean(flag.trim());
  }

  public StyleSnapshot recordSessionHit(
      Session session,
      SkillCast.Contact skill,
      double authoritativeDamage,
      boolean airborne,
      boolean toughnessBroken,
      boolean counter,
      boolean back,
      boolean exSkill,
      long nowNanos) {
    if (session == null) {
      return StyleSnapshot.empty();
    }
    int skillCode = resolveSkillCode(skill);
    CombatHitSignal signal =
        new CombatHitSignal(
            session.characterId(),
            session.dungeonRunId(),
            session.villageEntry(),
            skillCode,
            authoritativeDamage,
            airborne,
            toughnessBroken,
            counter,
            back,
            exSkill,
            nowNanos);
    return recordAuthoritativeHit(signal);
  }

  public StyleSnapshot recordSessionDamaged(Session session, double damageTaken, long nowNanos) {
    if (session == null) {
      return StyleSnapshot.empty();
    }
    return recordPlayerDamaged(
        session.characterId(), session.dungeonRunId(), session.villageEntry(), damageTaken, nowNanos);
  }

  public StyleSnapshot recordAuthoritativeHit(CombatHitSignal signal) {
    if (!isEnabled() || signal == null) {
      return StyleSnapshot.empty();
    }
    if (!isValidRun(signal.characterId(), signal.runId(), signal.villageEntry())) {
      return StyleSnapshot.empty();
    }
    if (!Double.isFinite(signal.authoritativeDamage()) || signal.authoritativeDamage() <= 0.0) {
      return snapshot(signal.characterId(), signal.runId(), signal.villageEntry(), signal.nowNanos());
    }
    L023StyleRunState state = getOrCreateState(signal.characterId(), signal.runId());
    synchronized (state) {
      return state.recordHit(engine, signal);
    }
  }

  public StyleSnapshot recordEvent(
      long characterId,
      String runId,
      boolean villageEntry,
      StyleEventType type,
      int skillCode,
      long nowNanos) {
    if (!isEnabled() || type == null || !isValidRun(characterId, runId, villageEntry)) {
      return StyleSnapshot.empty();
    }
    if (type == StyleEventType.PLAYER_DAMAGED) {
      return recordPlayerDamaged(characterId, runId, false, DEFAULT_DAMAGE_PENALTY, nowNanos);
    }
    L023StyleRunState state = getOrCreateState(characterId, runId);
    synchronized (state) {
      return state.recordSingleEvent(engine, type, skillCode, nowNanos);
    }
  }

  public StyleSnapshot recordPlayerDamaged(
      long characterId, String runId, boolean villageEntry, double damageTaken, long nowNanos) {
    if (!isEnabled() || !isValidRun(characterId, runId, villageEntry)) {
      return StyleSnapshot.empty();
    }
    L023StyleRunState state = getOrCreateState(characterId, runId);
    synchronized (state) {
      return state.recordDamaged(engine, damageTaken, nowNanos);
    }
  }

  public StyleSnapshot snapshot(long characterId, String runId, boolean villageEntry, long nowNanos) {
    if (!isEnabled() || !isValidRun(characterId, runId, villageEntry)) {
      return StyleSnapshot.empty();
    }
    L023StyleRunState state = findState(characterId, runId);
    if (state == null) {
      return StyleSnapshot.empty();
    }
    synchronized (state) {
      return state.snapshot(engine, nowNanos);
    }
  }

  public StyleSnapshot snapshot(Session session, long nowNanos) {
    if (session == null) {
      return StyleSnapshot.empty();
    }
    return snapshot(session.characterId(), session.dungeonRunId(), session.villageEntry(), nowNanos);
  }

  public void resetRun(long characterId, String runId) {
    if (characterId <= 0 || runId == null || runId.isBlank()) {
      return;
    }
    RunKey key = new RunKey(characterId, runId.trim());
    synchronized (states) {
      states.remove(key);
      String active = activeRunByCharacter.get(characterId);
      if (key.runId().equals(active)) {
        activeRunByCharacter.remove(characterId);
      }
    }
  }

  public void clearCharacter(long characterId) {
    if (characterId <= 0) {
      return;
    }
    synchronized (states) {
      String active = activeRunByCharacter.remove(characterId);
      if (active != null) {
        states.remove(new RunKey(characterId, active));
      }
      states.keySet().removeIf(k -> k.characterId() == characterId);
    }
  }

  public void resetSession(Session session) {
    if (session == null) {
      return;
    }
    clearCharacter(session.characterId());
  }

  public int trackedRunCount() {
    synchronized (states) {
      return states.size();
    }
  }

  public static int resolveSkillCode(SkillCast.Contact skill) {
    if (skill == null || skill.skillId() == null || skill.skillId().isBlank()) {
      return BASIC_ATTACK_SKILL_CODE;
    }
    int hash = skill.skillId().trim().hashCode() & 0x7FFFFFFF;
    return hash <= BASIC_ATTACK_SKILL_CODE ? hash + 100 : hash;
  }

  public static StyleRank rankForScore(double score) {
    double clamped =
        Double.isFinite(score)
            ? Math.clamp(score, StyleDirectorEngine.MIN_SCORE, StyleDirectorEngine.MAX_SCORE)
            : StyleDirectorEngine.MIN_SCORE;
    if (clamped >= 92.0) {
      return StyleRank.SSS;
    }
    if (clamped >= 80.0) {
      return StyleRank.SS;
    }
    if (clamped >= 68.0) {
      return StyleRank.S;
    }
    if (clamped >= 54.0) {
      return StyleRank.A;
    }
    if (clamped >= 38.0) {
      return StyleRank.B;
    }
    if (clamped >= 20.0) {
      return StyleRank.C;
    }
    return StyleRank.D;
  }

  private static boolean isValidRun(long characterId, String runId, boolean villageEntry) {
    return characterId > 0L && !villageEntry && runId != null && !runId.isBlank();
  }

  private L023StyleRunState getOrCreateState(long characterId, String rawRunId) {
    String runId = rawRunId.trim();
    RunKey key = new RunKey(characterId, runId);
    synchronized (states) {
      String previousRun = activeRunByCharacter.put(characterId, runId);
      if (previousRun != null && !previousRun.equals(runId)) {
        states.remove(new RunKey(characterId, previousRun));
      }
      L023StyleRunState state = states.get(key);
      if (state == null) {
        evictIfOverCapacity();
        state = new L023StyleRunState();
        states.put(key, state);
      }
      return state;
    }
  }

  private L023StyleRunState findState(long characterId, String rawRunId) {
    RunKey key = new RunKey(characterId, rawRunId.trim());
    synchronized (states) {
      return states.get(key);
    }
  }

  private void evictIfOverCapacity() {
    while (states.size() >= MAX_TRACKED_RUNS) {
      var oldest = states.keySet().iterator().next();
      states.remove(oldest);
      String active = activeRunByCharacter.get(oldest.characterId());
      if (oldest.runId().equals(active)) {
        activeRunByCharacter.remove(oldest.characterId());
      }
    }
  }
}
