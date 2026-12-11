package org.jfzr.combat.p5;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.jfzr.combat.CombatFeedbackSync;
import org.jfzr.combat.HitFeedbackValidator;
import org.jfzr.combat.NpcCombatStatsResolver;
import org.jfzr.combat.SkillCast;
import org.jfzr.combat.ToughnessEngine;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.combatstate.ToughnessHook;

/**
 * Multi-Stage Toughness Decay & Vulnerability Window Controller implementing {@link ToughnessHook}.
 *
 * <p>Designed for zero-conflict Stage-2 wiring into {@code StageCombatState.registerToughnessHook(...)}
 * while also operating as a standalone or {@link ToughnessEngine}-decorating controller:
 * <ul>
 *   <li>Splits Elite/Named (2 stages) and Boss (3 stages) toughness bars into gated sub-bars so a
 *       single burst packet cannot skip intermediate armor break stages.</li>
 *   <li>Exposes escalating break vulnerability windows ({@code 1.18x -> 1.32x -> 1.55x} for Bosses)
 *       with brief inter-stage transition super-armor immunity.</li>
 *   <li>Pairs with {@link BossStunlockGuard} to enforce diminishing hitstun decay, anti-infinite-stunlock
 *       SuperArmor escape, and final-stage Berserk (Enrage) recovery.</li>
 *   <li>Projects multi-stage snapshots directly onto native opcodes {@code 8730} and {@code 27309}
 *       via {@link CombatFeedbackSync#frames(ToughnessEngine.Snapshot)}.</li>
 * </ul>
 */
public final class MultiStageToughnessController implements ToughnessHook {

  /** Semantic action categories matching {@code kritika123/tools/p5_action_semantics.py}. */
  public enum ActionArchetype {
    LIGHT_COMBO(1.00, 280.0),
    LAUNCHER_AERIAL(1.15, 420.0),
    HEAVY_BREAKER(1.85, 480.0),
    IFRAME_DODGE(0.00, 0.0),
    EX_ULTIMATE(2.40, 620.0);

    private final double fallbackBreakFactor;
    private final double defaultHitstunMillis;

    ActionArchetype(double fallbackBreakFactor, double defaultHitstunMillis) {
      this.fallbackBreakFactor = fallbackBreakFactor;
      this.defaultHitstunMillis = defaultHitstunMillis;
    }

    public double fallbackBreakFactor() {
      return fallbackBreakFactor;
    }

    public double defaultHitstunMillis() {
      return defaultHitstunMillis;
    }
  }

  /** Authoritative server-issued hit input for multi-stage toughness & stunlock evaluation. */
  public record P5Hit(
      long castId,
      int segment,
      double skillRate,
      double appliedDamage,
      String element,
      String physical,
      ToughnessEngine.HitType hitType,
      ActionArchetype archetype,
      boolean serverBackAttack,
      double requestedHitstunMillis) {

    public static P5Hit of(
        long castId,
        int segment,
        double skillRate,
        double appliedDamage,
        String element,
        String physical,
        ToughnessEngine.HitType hitType,
        ActionArchetype archetype,
        boolean serverBackAttack) {
      ActionArchetype arch = archetype == null ? ActionArchetype.LIGHT_COMBO : archetype;
      return new P5Hit(
          castId,
          segment,
          skillRate,
          appliedDamage,
          element == null ? "" : element,
          physical == null ? "" : physical,
          hitType == null ? ToughnessEngine.HitType.SKILL : hitType,
          arch,
          serverBackAttack,
          arch.defaultHitstunMillis());
    }
  }

  /** Rich multi-stage toughness + stunlock snapshot for telemetry and native status wire sync. */
  public record MultiStageSnapshot(
      int actorSerial,
      String npcId,
      String rank,
      int totalStages,
      int currentStageIndex,
      double stageMaxGauge,
      double stageCurrentGauge,
      double totalMaxGauge,
      double totalRemainingGauge,
      boolean armored,
      boolean stageBroken,
      boolean finalStageGroggy,
      long breakUntilNanos,
      long immuneUntilNanos,
      double vulnerabilityMultiplier,
      boolean nativeGauge,
      boolean stunlockImmune,
      boolean berserkActive,
      double effectiveToughnessLossScale) {

    /** Projects onto {@link ToughnessEngine.Snapshot} for {@link CombatFeedbackSync#frames}. */
    public ToughnessEngine.Snapshot toEngineSnapshot() {
      return new ToughnessEngine.Snapshot(
          actorSerial,
          totalMaxGauge,
          totalRemainingGauge,
          armored,
          stageBroken,
          breakUntilNanos,
          immuneUntilNanos,
          vulnerabilityMultiplier,
          nativeGauge);
    }
  }

  /** Outcome of a single hit against {@link MultiStageToughnessController}. */
  public record HitOutcome(
      boolean toughnessDepletedAccepted,
      double toughnessLossApplied,
      boolean triggeredStageBreak,
      int brokenStageIndex,
      MultiStageSnapshot toughnessSnapshot,
      BossStunlockGuard.StunVerdict stunVerdict) {}

  private static final class MultiTarget {
    final int serial;
    final String npcId;
    final String rank;
    final ToughnessTierPolicy policy;
    final boolean nativeGauge;
    final Map<String, String> nativeFields;
    final double totalMax;
    final double[] stageMaxes;
    int stageIdx; // 0-based index into stageMaxes [0 .. stageCount-1]
    double stageCurrent;
    boolean broken;
    long breakUntilNanos;
    long immuneUntilNanos;

    MultiTarget(
        int serial,
        String npcId,
        String rank,
        ToughnessTierPolicy policy,
        double totalMax,
        boolean nativeGauge,
        Map<String, String> nativeFields) {
      this.serial = serial;
      this.npcId = npcId;
      this.rank = rank;
      this.policy = policy;
      this.totalMax = totalMax;
      this.nativeGauge = nativeGauge;
      this.nativeFields = Map.copyOf(nativeFields);
      this.stageMaxes = new double[policy.stageCount()];
      for (int i = 0; i < policy.stageCount(); i++) {
        this.stageMaxes[i] = totalMax * policy.stageGaugeShares().get(i);
      }
      this.stageIdx = 0;
      this.stageCurrent = this.stageMaxes[0];
    }

    double remainingAcrossAllStages() {
      double rem = Math.max(0.0, stageCurrent);
      for (int i = stageIdx + 1; i < stageMaxes.length; i++) {
        rem += stageMaxes[i];
      }
      return rem;
    }
  }

  private final BossStunlockGuard stunlockGuard;
  private final HitFeedbackValidator contactValidator = new HitFeedbackValidator();
  private final Map<Integer, MultiTarget> targets = new LinkedHashMap<>();
  private final Map<Integer, MultiStageSnapshot> dirty = new LinkedHashMap<>();
  private long syntheticSequence = 2_000_000_000L;

  public MultiStageToughnessController() {
    this(new BossStunlockGuard());
  }

  public MultiStageToughnessController(BossStunlockGuard stunlockGuard) {
    this.stunlockGuard = Objects.requireNonNull(stunlockGuard, "stunlockGuard");
  }

  public BossStunlockGuard stunlockGuard() {
    return stunlockGuard;
  }

  /** Registers an enemy target with explicit native/fallback parameters and rank policy. */
  public synchronized MultiStageSnapshot registerTarget(
      int actorSerial,
      String npcId,
      String rank,
      double totalMaxGauge,
      boolean nativeGauge,
      Map<String, String> nativeFields,
      ToughnessTierPolicy customPolicy,
      long nowNanos) {
    if (actorSerial <= 0 || !Double.isFinite(totalMaxGauge) || totalMaxGauge <= 0.0) {
      throw new IllegalArgumentException("Invalid multi-stage target parameters");
    }
    String safeId = npcId == null ? ("npc_" + actorSerial) : npcId;
    String safeRank = rank == null ? "NORMAL" : rank.strip().toUpperCase(Locale.ROOT);
    ToughnessTierPolicy policy = customPolicy != null ? customPolicy : ToughnessTierPolicy.forRank(safeRank);
    MultiTarget target = new MultiTarget(
        actorSerial,
        safeId,
        safeRank,
        policy,
        totalMaxGauge,
        nativeGauge,
        nativeFields == null ? Map.of() : nativeFields);
    targets.put(actorSerial, target);
    stunlockGuard.register(actorSerial, policy);
    MultiStageSnapshot snap = sample(target, nowNanos);
    dirty.put(actorSerial, snap);
    return snap;
  }

  /** Registers an enemy from a read-only {@link P5ReadOnlySdbBridge.NpcToughnessSpec}. */
  public synchronized MultiStageSnapshot registerFromSpec(
      int actorSerial,
      P5ReadOnlySdbBridge.NpcToughnessSpec spec,
      double fallbackMaxHp,
      String difficulty,
      long nowNanos) {
    Objects.requireNonNull(spec, "spec");
    Map<String, String> kv = spec.defaultStatuses();
    if ("false".equalsIgnoreCase(kv.get("UseThoughnessGauge"))) {
      return null;
    }
    boolean hasNative = "true".equalsIgnoreCase(kv.get("UseThoughnessGauge"));
    double maxGauge = parseNumber(kv, "MaxToughnessGauge", 0.0);
    if (!hasNative || maxGauge <= 0.0) {
      double share = "BOSS".equalsIgnoreCase(spec.rank()) ? 0.25 : "NORMAL".equalsIgnoreCase(spec.rank()) ? 0.45 : 0.35;
      maxGauge = Math.max(1.0, fallbackMaxHp * share);
      hasNative = false;
    }
    String diff = difficulty == null ? "NORMAL" : difficulty.strip().toUpperCase(Locale.ROOT);
    double diffRate = parseNumber(kv, "Difficult_" + diff + "_Tg_MaxGaugeRate", 1.0);
    return registerTarget(actorSerial, spec.npcId(), spec.rank(), maxGauge * diffRate, hasNative, kv, null, nowNanos);
  }

  /** Advances timers for stage break windows, stage transitions, and final-stage Berserk recovery. */
  public synchronized void advance(long nowNanos) {
    for (MultiTarget t : targets.values()) {
      if (!t.broken || nowNanos < t.breakUntilNanos) {
        continue;
      }
      long restoredAt = t.breakUntilNanos;
      t.broken = false;
      t.breakUntilNanos = 0L;
      int lastStage = t.stageMaxes.length - 1;
      if (t.stageIdx < lastStage) {
        // Advance to next toughness stage with brief transition immunity
        t.stageIdx++;
        t.stageCurrent = t.stageMaxes[t.stageIdx];
        t.immuneUntilNanos = safeAdd(restoredAt, t.policy.stageTransitionImmunityNanos());
      } else {
        // Final stage recovery -> restore Stage 1..N full gauge & enter Berserk recovery!
        t.stageIdx = 0;
        t.stageCurrent = t.stageMaxes[0];
        long nativeImmunityNanos = (long) (parseNumber(t.nativeFields, "TG_UnhitableTime", 1.0) * 1e9);
        long grace = Math.max(t.policy.stageTransitionImmunityNanos(), Math.max(0L, nativeImmunityNanos));
        t.immuneUntilNanos = safeAdd(restoredAt, grace);
        stunlockGuard.triggerBerserkRecovery(t.serial, restoredAt, grace);
      }
      dirty.put(t.serial, sample(t, nowNanos));
    }
  }

  /** Processes an authoritative hit against multi-stage toughness and anti-stunlock guard. */
  public synchronized HitOutcome applyHit(int actorSerial, P5Hit hit, long nowNanos) {
    Objects.requireNonNull(hit, "hit");
    advance(nowNanos);
    MultiTarget t = targets.get(actorSerial);
    if (t == null) {
      var verdict = stunlockGuard.evaluateHitstun(actorSerial, hit.requestedHitstunMillis(), nowNanos);
      return new HitOutcome(false, 0.0, false, 0, null, verdict);
    }

    if (!Double.isFinite(hit.appliedDamage() + hit.skillRate())
        || hit.appliedDamage() <= 0.0
        || hit.skillRate() <= 0.0
        || hit.archetype() == ActionArchetype.IFRAME_DODGE) {
      return new HitOutcome(
          false, 0.0, false, 0, sample(t, nowNanos), stunlockGuard.snapshot(actorSerial, nowNanos));
    }

    if (!contactValidator.claim(hit.castId(), hit.segment(), actorSerial, nowNanos)) {
      return new HitOutcome(
          false, 0.0, false, 0, sample(t, nowNanos), stunlockGuard.snapshot(actorSerial, nowNanos));
    }

    // While armored (not broken) and not stunlock-broken, SuperArmor absorbs flinch unless broken;
    // once broken, BossStunlockGuard governs diminishing hitstun and anti-infinite-stunlock escape.
    boolean wasBroken = t.broken;
    double appliedLoss = 0.0;
    boolean brokeNow = false;
    int brokenStageOneBased = 0;

    if (!t.broken && nowNanos >= t.immuneUntilNanos) {
      boolean ignoreBack = hit.serverBackAttack()
          && "true".equalsIgnoreCase(t.nativeFields.get("TG_IgnoreBackAtkDmg"));
      if (!ignoreBack) {
        double rawLoss = t.nativeGauge ? computeNativeLoss(t, hit) : computeFallbackLoss(hit);
        double berserkScale = stunlockGuard.toughnessLossScale(actorSerial, nowNanos);
        appliedLoss = rawLoss * berserkScale;
        if (Double.isFinite(appliedLoss) && appliedLoss > 0.0) {
          // Gate at 0.0 of current stage so single hits cannot silently skip intermediate stage breaks
          t.stageCurrent = Math.max(0.0, t.stageCurrent - appliedLoss);
          if (t.stageCurrent == 0.0) {
            t.broken = true;
            brokeNow = true;
            brokenStageOneBased = t.stageIdx + 1;
            long stageDur = t.policy.stageBreakDurationsNanos().get(t.stageIdx);
            t.breakUntilNanos = safeAdd(nowNanos, stageDur);
          }
          dirty.put(t.serial, sample(t, nowNanos));
        } else {
          appliedLoss = 0.0;
        }
      }
    }

    // Evaluate hitstun through BossStunlockGuard whenever target is in broken vulnerability window
    BossStunlockGuard.StunVerdict stunVerdict;
    if (wasBroken || brokeNow) {
      stunVerdict = stunlockGuard.evaluateHitstun(actorSerial, hit.requestedHitstunMillis(), nowNanos);
    } else {
      // SuperArmor active -> 0ms flinch hitstun
      stunVerdict = stunlockGuard.evaluateHitstun(actorSerial, 0.0, nowNanos);
    }

    return new HitOutcome(
        appliedLoss > 0.0,
        appliedLoss,
        brokeNow,
        brokenStageOneBased,
        sample(t, nowNanos),
        stunVerdict);
  }

  public synchronized MultiStageSnapshot snapshot(int actorSerial, long nowNanos) {
    advance(nowNanos);
    MultiTarget t = targets.get(actorSerial);
    return t == null ? null : sample(t, nowNanos);
  }

  public synchronized double damageMultiplier(int actorSerial, long nowNanos) {
    MultiStageSnapshot s = snapshot(actorSerial, nowNanos);
    return s == null ? 1.0 : s.vulnerabilityMultiplier();
  }

  public synchronized void triggerPhaseTransition(int actorSerial, long nowNanos) {
    MultiTarget t = targets.get(actorSerial);
    if (t == null) {
      return;
    }
    t.stageIdx = 0;
    t.stageCurrent = t.stageMaxes[0];
    t.broken = false;
    t.breakUntilNanos = 0L;
    long nativeImmunityNanos = (long) (parseNumber(t.nativeFields, "TG_UnhitableTime", 1.0) * 1e9);
    long phaseImmunity = Math.max(1_000_000_000L, Math.max(0L, nativeImmunityNanos));
    t.immuneUntilNanos = safeAdd(nowNanos, phaseImmunity);
    stunlockGuard.onPhaseTransition(actorSerial, nowNanos, phaseImmunity);
    dirty.put(t.serial, sample(t, nowNanos));
  }

  public synchronized void remove(int actorSerial) {
    targets.remove(actorSerial);
    dirty.remove(actorSerial);
    stunlockGuard.remove(actorSerial);
  }

  public synchronized void reset() {
    targets.clear();
    dirty.clear();
    contactValidator.reset();
    stunlockGuard.reset();
  }

  public synchronized List<MultiStageSnapshot> drainDirty(long nowNanos) {
    advance(nowNanos);
    List<MultiStageSnapshot> out = List.copyOf(dirty.values());
    dirty.clear();
    return out;
  }

  /** Encodes a single multi-stage snapshot using native Kritika opcodes {@code 8730} and {@code 27309}. */
  public List<Packet> encodeWireFrames(MultiStageSnapshot snap) {
    if (snap == null) {
      return List.of();
    }
    if (!snap.berserkActive()) {
      return CombatFeedbackSync.frames(snap.toEngineSnapshot());
    }
    BossStunlockGuard.StunVerdict sv = stunlockGuard.snapshot(snap.actorSerial(), System.nanoTime());
    double speedMult = sv != null ? sv.actionSpeedMultiplier() : 1.22;
    return CombatFeedbackSync.framesWithBonuses(
        snap.toEngineSnapshot(),
        Map.of("AttackSpeed", speedMult, "MoveSpeed", 1.0 + (speedMult - 1.0) * 0.55));
  }

  /** Encodes dirty snapshots using native Kritika opcodes {@code 8730} and {@code 27309}. */
  public synchronized List<Packet> drainWireFrames(long nowNanos) {
    List<Packet> packets = new ArrayList<>();
    for (MultiStageSnapshot snap : drainDirty(nowNanos)) {
      packets.addAll(encodeWireFrames(snap));
    }
    return List.copyOf(packets);
  }

  // =========================================================================
  // Stage-2 Seamless ToughnessHook Integration
  // =========================================================================

  @Override
  public synchronized void onNpcRegistered(
      int npcSerial,
      String npcId,
      NpcCombatStatsResolver.Stats stats,
      ToughnessEngine engine) {
    if (npcSerial <= 0 || stats == null || engine == null || targets.containsKey(npcSerial)) {
      return;
    }
    long now = System.nanoTime();
    // Gate strictly on ToughnessEngine having actually registered this NPC (honors vanilla mode,
    // UseThoughnessGauge=false, and exact SDB level unit presence without injecting fake bars).
    ToughnessEngine.Snapshot baseSnap = engine.snapshot(npcSerial, now);
    if (baseSnap == null || baseSnap.maximum() <= 0.0) {
      return;
    }
    Map<String, String> nativeFields = engine.targetNativeValues(npcSerial);
    registerTarget(
        npcSerial,
        npcId,
        stats.actor().rank(),
        baseSnap.maximum(),
        baseSnap.nativeGauge(),
        nativeFields,
        null,
        now);
  }

  @Override
  public synchronized double adjustToughnessMultiplier(
      int npcSerial,
      double baseMultiplier,
      SkillCast.Contact contact,
      boolean backAttack,
      long nowNanos,
      ToughnessEngine engine) {
    MultiStageSnapshot snap = snapshot(npcSerial, nowNanos);
    if (snap == null) {
      return baseMultiplier;
    }
    return Math.max(baseMultiplier, snap.vulnerabilityMultiplier());
  }

  @Override
  public synchronized void onHitAccepted(
      int npcSerial,
      SkillCast.Contact contact,
      double appliedDamage,
      boolean backAttack,
      boolean targetKilled,
      long nowNanos,
      ToughnessEngine engine) {
    if (targetKilled) {
      remove(npcSerial);
      return;
    }
    if (!targets.containsKey(npcSerial)) {
      return;
    }
    long castId = contact == null ? ++syntheticSequence : contact.castId();
    int seg = contact == null ? 0 : contact.segment();
    double rate = contact == null ? 1.0 : contact.rate();
    String elem = contact == null ? "" : contact.element();
    String phys = contact == null ? "" : contact.physical();
    ActionArchetype arch = inferArchetypeFromContact(contact);
    ToughnessEngine.HitType htype = switch (arch) {
      case EX_ULTIMATE -> ToughnessEngine.HitType.EX;
      case HEAVY_BREAKER -> ToughnessEngine.HitType.CRASH;
      default -> contact == null ? ToughnessEngine.HitType.BASIC : ToughnessEngine.HitType.SKILL;
    };
    HitOutcome outcome = applyHit(
        npcSerial, P5Hit.of(castId, seg, rate, appliedDamage, elem, phys, htype, arch, backAttack), nowNanos);
    if (outcome.stunVerdict() != null
        && (outcome.stunVerdict().stunlockEscapeTriggered() || outcome.stunVerdict().berserkActive())
        && outcome.toughnessSnapshot() != null) {
      dirty.put(npcSerial, outcome.toughnessSnapshot());
    }
  }

  @Override
  public synchronized void onBossPhaseTransition(int bossSerial, long nowNanos, ToughnessEngine engine) {
    if (engine != null) {
      engine.phase(bossSerial, nowNanos);
    }
    triggerPhaseTransition(bossSerial, nowNanos);
  }

  @Override
  public synchronized void onSectorReset(ToughnessEngine engine) {
    reset();
  }

  // =========================================================================
  // Native SDB & Fallback Toughness Loss Formulas (1:1 parity with VerifyHit.lua)
  // =========================================================================

  public static double computeNativeLoss(Map<String, String> values, P5Hit hit) {
    if (values.containsKey("TG_ProjectileDamage")) {
      double fixed = parseNumber(values, "TG_ProjectileDamage", 0.0);
      double armor = parseNumber(values, "TG_SetArmor", 0.0);
      if (armor > 0.0) {
        fixed = Math.max(0.1, fixed - armor);
      }
      return fixed;
    }
    double amount = hit.skillRate() * 100.0;
    String elem = hit.element().toUpperCase(Locale.ROOT);
    if (!elem.isEmpty()) {
      amount *= parseNumber(values, "TG_ElementalDmgRate_" + elem, 1.0);
    }
    String phys = hit.physical().toUpperCase(Locale.ROOT);
    if (!phys.isEmpty()) {
      amount *= parseNumber(values, "TG_PhysicalDmgRate_" + phys, 1.0);
    }
    double armor = parseNumber(values, "TG_SetArmor", 0.0);
    if (armor > 0.0) {
      amount = Math.max(0.1, amount - armor);
    }
    double ignoreLess = parseNumber(values, "TG_SetIgnoreLessDmg", 0.0);
    if (ignoreLess > 0.0 && amount <= ignoreLess) {
      amount = 0.0;
    }
    double maxDmg = parseNumber(values, "TG_SetMaxDmg", 0.0);
    if (maxDmg > 0.0 && amount >= maxDmg) {
      amount = maxDmg;
    }
    if (hit.hitType() == ToughnessEngine.HitType.CRASH) {
      amount *= parseNumber(values, "TG_SuperArmorCrashRate", 1.0);
    }
    return amount;
  }

  private static double computeNativeLoss(MultiTarget t, P5Hit hit) {
    return computeNativeLoss(t.nativeFields, hit);
  }

  private static double computeFallbackLoss(P5Hit hit) {
    double typeFactor = switch (hit.hitType()) {
      case CRASH -> 2.0;
      case GRAB -> 1.4;
      case EX -> 2.5;
      default -> 1.0;
    };
    return hit.appliedDamage() * Math.max(typeFactor, hit.archetype().fallbackBreakFactor());
  }

  private static ActionArchetype inferArchetypeFromContact(SkillCast.Contact contact) {
    if (contact == null) {
      return ActionArchetype.LIGHT_COMBO;
    }
    if (contact.rate() >= 12.0) {
      return ActionArchetype.EX_ULTIMATE;
    }
    if ("SMASH".equalsIgnoreCase(contact.physical()) || contact.rate() >= 4.5) {
      return ActionArchetype.HEAVY_BREAKER;
    }
    return ActionArchetype.LIGHT_COMBO;
  }

  private MultiStageSnapshot sample(MultiTarget t, long nowNanos) {
    BossStunlockGuard.StunVerdict sv = stunlockGuard.snapshot(t.serial, nowNanos);
    boolean stunImmune = sv != null && sv.stunlockImmunityActive();
    boolean berserk = sv != null && sv.berserkActive();
    double tgScale = sv != null ? sv.toughnessLossScale() : 1.0;
    boolean finalGroggy = t.broken && (t.stageIdx == t.stageMaxes.length - 1);
    double vuln = t.broken ? t.policy.stageBreakMultipliers().get(t.stageIdx) : 1.0;
    boolean armored = !t.broken || stunImmune;
    return new MultiStageSnapshot(
        t.serial,
        t.npcId,
        t.rank,
        t.stageMaxes.length,
        t.stageIdx + 1,
        t.stageMaxes[t.stageIdx],
        t.stageCurrent,
        t.totalMax,
        t.remainingAcrossAllStages(),
        armored,
        t.broken,
        finalGroggy,
        t.broken ? t.breakUntilNanos : 0L,
        nowNanos < t.immuneUntilNanos ? t.immuneUntilNanos : 0L,
        vuln,
        t.nativeGauge,
        stunImmune,
        berserk,
        tgScale);
  }

  static double parseNumber(Map<String, String> values, String key, double fallback) {
    String raw = values.get(key);
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    double val = Double.parseDouble(raw);
    if (!Double.isFinite(val)) {
      throw new IllegalArgumentException("Non-finite SDB number for " + key);
    }
    return val;
  }

  private static long safeAdd(long base, long delta) {
    if (delta <= 0L) {
      return base;
    }
    long r = base + delta;
    return ((base ^ r) & (delta ^ r)) < 0L ? Long.MAX_VALUE : r;
  }
}
