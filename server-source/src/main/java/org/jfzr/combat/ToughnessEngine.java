/* 【模块职责】维护单房间目标的韧性、破防、免疫和验证状态；不把计时器或角色属性放进静态表缓存。
 * 【上游入口与下游输出】StageCombatState 按房间绑定数据库与资源，向战斗反馈提供只读快照。
 * 【线程模型与不变量】实例锁保护目标和调度代次；换库、停用或配置失败均不得沿用先前目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整绑定时跑 StageGaugeRegression、ToughnessRegression 和关卡回归。
 */

package org.jfzr.combat;

import java.nio.file.Path;
import java.util.*;
import org.jfzr.data.Database;
import org.jfzr.balance.SingleplayerBalanceProfile;
import org.jfzr.balance.SingleplayerBalanceProfile.FeedbackTuning;

/**
 * Room-owned monotonic state machine. Opt-in solo-mode feedback, with an explicit off switch for
 * original-mode verification.
 */
public final class ToughnessEngine {
  public static final long BASIC_MIN_INTERVAL_NANOS = HitFeedbackValidator.BASIC_MIN_INTERVAL_NANOS;

  public enum HitType {
    BASIC,
    SKILL,
    CRASH,
    GRAB,
    EX
  }

  public record Policy(
      boolean enabled,
      double vulnerableMultiplier,
      double normalHpShare,
      double namedHpShare,
      double bossHpShare,
      long fallbackBreakNanos,
      long immunityNanos,
      FeedbackTuning feedback) {
    public Policy(
        boolean enabled,
        double vulnerable,
        double normal,
        double named,
        double boss,
        long reset,
        long immunity) {
      this(enabled, vulnerable, normal, named, boss, reset, immunity, FeedbackTuning.DEFAULT);
    }

    public Policy {
      Objects.requireNonNull(feedback);
      if (!Double.isFinite(vulnerableMultiplier + normalHpShare + namedHpShare + bossHpShare)
          || vulnerableMultiplier < 1
          || vulnerableMultiplier > 2
          || normalHpShare <= 0
          || normalHpShare > 1
          || namedHpShare <= 0
          || namedHpShare > 1
          || bossHpShare <= 0
          || bossHpShare > 1
          || fallbackBreakNanos < 1
          || immunityNanos < 0) {
        throw new IllegalArgumentException("Invalid toughness policy");
      }
    }

    public static Policy configured() {
      return fromProfile(null);
    }

    public static Policy fromProfile(org.jfzr.balance.SingleplayerBalanceProfile profile) {
      var selected =
          profile == null
              ? SingleplayerBalanceProfile.fromProperties(
                  System.getProperties(), SingleplayerBalanceProfile.DEFAULT_PHASE4)
              : profile;
      var feedbackTuning = selected.feedback();
      boolean enabled =
          selected.active()
              && feedbackTuning.enabled()
              && Boolean.parseBoolean(System.getProperty("jfzr.toughness.enabled", "true"));
      return new Policy(
          enabled,
          selected.toughnessVulnerableMultiplier(),
          selected.toughnessNormalHpShare(),
          selected.toughnessNamedHpShare(),
          selected.toughnessBossHpShare(),
          feedbackTuning.resetMs() * 1_000_000L,
          feedbackTuning.immunityMs() * 1_000_000L,
          feedbackTuning);
    }
  }

  public record Snapshot(
      int serial,
      double maximum,
      double current,
      boolean armored,
      boolean broken,
      long breakUntilNanos,
      long immuneUntilNanos,
      double damageMultiplier,
      boolean nativeGauge) {}

  public record Hit(
      long castId,
      int segment,
      double skillRate,
      double appliedDamage,
      String element,
      String physical,
      HitType type,
      boolean serverBackAttack) {}

  private static final class Target {
    int serial;
    double maximum, current;
    boolean nativeGauge, broken, hasImmuneUntil;
    long breakUntil, immuneUntil, resetNanos, immunity;
    Map<String, String> values;
  }

  private final Map<Integer, Target> targets = new LinkedHashMap<>();
  private final LinkedHashMap<Integer, Snapshot> dirty = new LinkedHashMap<>();
  private final HitFeedbackValidator validator = new HitFeedbackValidator();
  private ToughnessCatalog catalog;
  private Database database;
  private Policy policy = Policy.configured();
  private long generation;
  private boolean scheduled;
  private String difficulty = "NORMAL";

  public synchronized void configure(Database db, Path resources, String difficulty) {
    configure(
        db, resources, difficulty, org.jfzr.balance.SingleplayerBalanceProfile.resolve(db.solo()));
  }

  public synchronized void configure(
      Database db,
      Path resources,
      String difficulty,
      org.jfzr.balance.SingleplayerBalanceProfile profile) {
    reset();
    catalog = null;
    database = null;
    policy = Policy.fromProfile(profile);
    this.difficulty = Objects.requireNonNull(difficulty);
    if (policy.enabled() && db.solo().enabled()) {
      catalog = new ToughnessCatalog(db, resources);
      database = db;
    }
  }

  public synchronized void reset() {
    targets.clear();
    dirty.clear();
    validator.reset();
    generation++;
    scheduled = false;
  }

  public synchronized int publishMillis() {
    return policy.feedback().publishMs();
  }

  public synchronized boolean enabled() {
    return catalog != null;
  }

  public synchronized long beginSchedule() {
    if (catalog == null || scheduled) {
      return -1;
    }

    scheduled = true;
    return generation;
  }

  public synchronized boolean sameGeneration(long expected) {
    return generation == expected;
  }

  public synchronized void scheduleStopped(long expected) {
    if (generation == expected) {
      scheduled = false;
    }
  }

  public synchronized void register(int serial, String npc, NpcCombatStatsResolver.Stats stats) {
    if (catalog == null || serial <= 0 || targets.containsKey(serial)) {
      return;
    }

    Map<String, String> values = catalog.npc(database, npc);
    boolean nativeGauge = "true".equalsIgnoreCase(values.get("UseThoughnessGauge"));
    if ("false".equalsIgnoreCase(values.get("UseThoughnessGauge"))) {
      return;
    }

    double maximum = ToughnessCatalog.number(values, "MaxToughnessGauge", 0);
    // Require the exact SDB level row. No invented level fallback.
    if (!catalog.hasUnit(stats.actor().level())) {
      return;
    }

    String rank = stats.actor().rank();
    double share = policy.namedHpShare();
    if ("BOSS".equals(rank)) {
      share = policy.bossHpShare();
    } else if ("NORMAL".equals(rank)) {
      share = policy.normalHpShare();
    }

    if (!nativeGauge || maximum <= 0) {
      maximum = stats.maxHp() * share;
      nativeGauge = false;
    }
    if (!Double.isFinite(maximum) || maximum <= 0) {
      return;
    }

    double factor =
        ToughnessCatalog.number(values, "Difficult_" + difficulty + "_Tg_MaxGaugeRate", 1);
    double scaledMaximum = maximum * factor;
    if (factor <= 0 || !Double.isFinite(scaledMaximum) || scaledMaximum <= 0) {
      return;
    }

    add(serial, scaledMaximum, nativeGauge, sanitizeDurations(values), System.nanoTime());
  }

  private Map<String, String> sanitizeDurations(Map<String, String> values) {
    var adjusted = new HashMap<>(values);
    double fallbackReset = policy.fallbackBreakNanos() / 1e9;
    double reset = ToughnessCatalog.number(values, "TG_Off_ResetTime", fallbackReset);
    reset *= ToughnessCatalog.number(values, "Difficult_" + difficulty + "_TgOff_ResetTimeRate", 1);
    if (!Double.isFinite(reset) || reset <= 0 || reset > 120 || (long) (reset * 1e9) < 1L) {
      reset = fallbackReset;
    }
    adjusted.put("TG_Off_ResetTime", Double.toString(reset));

    double fallbackImmunity = policy.immunityNanos() / 1e9;
    double immunity = ToughnessCatalog.number(values, "TG_UnhitableTime", fallbackImmunity);
    if (!Double.isFinite(immunity) || immunity < 0 || immunity > 120) {
      immunity = fallbackImmunity;
    }
    adjusted.put("TG_UnhitableTime", Double.toString(immunity));
    return Map.copyOf(adjusted);
  }

  void add(int serial, double maximum, boolean nativeGauge, Map<String, String> values, long now) {
    if (serial <= 0 || !Double.isFinite(maximum) || maximum <= 0) {
      throw new IllegalArgumentException("Invalid target gauge");
    }

    Target currentTarget = new Target();
    currentTarget.serial = serial;
    currentTarget.maximum = maximum;
    currentTarget.current = maximum;
    currentTarget.nativeGauge = nativeGauge;
    currentTarget.values = values;
    double seconds =
        ToughnessCatalog.number(values, "TG_Off_ResetTime", policy.fallbackBreakNanos() / 1e9);
    double immunity =
        ToughnessCatalog.number(values, "TG_UnhitableTime", policy.immunityNanos() / 1e9);
    long resetNanos = (long) (seconds * 1e9);
    long immunityNanos = (long) (immunity * 1e9);
    if (!Double.isFinite(seconds)
        || seconds <= 0
        || seconds > 120
        || resetNanos < 1L
        || !Double.isFinite(immunity)
        || immunity < 0
        || immunity > 120
        || immunityNanos < 0L) {
      throw new IllegalArgumentException("Invalid native TG duration");
    }

    currentTarget.resetNanos = resetNanos;
    currentTarget.immunity = immunityNanos;
    targets.put(serial, currentTarget);
    mark(currentTarget);
  }

  /** Explicit fixture API avoids writing the real database or requiring game assets. */
  public static ToughnessEngine fixture(
      Policy policy, int serial, double max, boolean nativeGauge, Map<String, String> fields) {
    if (serial <= 0 || !Double.isFinite(max) || max <= 0) {
      throw new IllegalArgumentException("Invalid fixture");
    }

    ToughnessEngine toughnessEngine = new ToughnessEngine();
    toughnessEngine.policy = policy;
    toughnessEngine.add(serial, max, nativeGauge, Map.copyOf(fields), 0);
    return toughnessEngine;
  }

  public synchronized double observedGauge(int serial) {
    Target current = targets.get(serial);
    return current == null ? Double.NaN : current.current;
  }

  public synchronized Snapshot snapshot(int serial, long now) {
    advance(now);
    Target currentTarget = targets.get(serial);
    return currentTarget == null ? null : sample(currentTarget);
  }

  public synchronized double multiplier(int serial, long now) {
    Snapshot currentSnapshot = snapshot(serial, now);
    return currentSnapshot == null ? 1 : currentSnapshot.damageMultiplier();
  }

  public synchronized boolean armored(int serial, long now, boolean fallback) {
    Snapshot currentSnapshot = snapshot(serial, now);
    return currentSnapshot == null ? fallback : currentSnapshot.armored();
  }

  public synchronized void accepted(
      int serial, SkillCast.Contact contact, double damage, boolean back, long now) {
    boolean basic = contact == null;
    long cast = basic ? 0L : contact.castId();
    int segment = basic ? 0 : contact.segment();
    HitType type = basic ? HitType.BASIC : trustedType(contact.skillId());
    hit(
        serial,
        new Hit(
            cast,
            segment,
            basic ? 1 : contact.rate(),
            damage,
            basic ? "" : contact.element(),
            basic ? "" : contact.physical(),
            type,
            back),
        now,
        basic);
  }

  private static HitType trustedType(String skill) {
    // Overrides are operator-controlled verified skill IDs, not client flags or name heuristics.
    String value =
        System.getProperty("jfzr.toughness.skillType." + skill, P6SkillTags.forSkill(skill));
    try {
      return HitType.valueOf(value);
    } catch (IllegalArgumentException invalid) {
      return HitType.SKILL;
    }
  }

  public synchronized boolean hit(int serial, Hit hit, long now) {
    return hit(serial, hit, now, false);
  }

  private boolean hit(int serial, Hit hit, long now, boolean issuedAsBasic) {
    advance(now);
    Target currentTarget = targets.get(serial);
    if (currentTarget == null
        || currentTarget.broken
        || (currentTarget.hasImmuneUntil && now - currentTarget.immuneUntil < 0L)
        || hit == null
        || hit.type() == null
        || !Double.isFinite(hit.appliedDamage() + hit.skillRate())
        || hit.appliedDamage() <= 0
        || hit.skillRate() <= 0) {
      return false;
    }

    boolean unregisteredBasic =
        issuedAsBasic || (hit.type() == HitType.BASIC && hit.castId() <= 0L);
    boolean claimed =
        unregisteredBasic
            ? validator.claimBasic(serial, now, BASIC_MIN_INTERVAL_NANOS)
            : validator.claim(hit.castId(), hit.segment(), serial, now, false);
    if (!claimed) {
      return false;
    }

    if (hit.serverBackAttack()
        && "true".equalsIgnoreCase(currentTarget.values.get("TG_IgnoreBackAtkDmg"))) {
      return false;
    }

    double amount =
        currentTarget.nativeGauge
            ? ToughnessDamageFormula.nativeLoss(currentTarget.values, hit)
            : hit.appliedDamage() * ToughnessDamageFormula.typeFactor(policy.feedback(), hit.type());
    if (!Double.isFinite(amount) || amount <= 0) {
      return false;
    }

    currentTarget.current = Math.max(0, currentTarget.current - amount);
    if (currentTarget.current == 0) {
      currentTarget.broken = true;
      currentTarget.breakUntil = now + currentTarget.resetNanos;
    }
    mark(currentTarget);
    return true;
  }

  public synchronized void advance(long now) {
    for (Target currentTarget : targets.values()) {
      if (currentTarget.broken && now - currentTarget.breakUntil >= 0L) {
        restore(currentTarget, currentTarget.breakUntil);
      }
      if (currentTarget.hasImmuneUntil && now - currentTarget.immuneUntil >= 0L) {
        currentTarget.hasImmuneUntil = false;
      }
    }
  }

  public synchronized void phase(int serial, long now) {
    Target currentTarget = targets.get(serial);
    if (currentTarget == null) {
      return;
    }

    restore(currentTarget, now);
  }

  public synchronized void remove(int serial) {
    targets.remove(serial);
    dirty.remove(serial);
  }

  public synchronized List<Snapshot> drain(long now) {
    advance(now);
    List<Snapshot> result = List.copyOf(dirty.values());
    dirty.clear();
    return result;
  }

  private Snapshot sample(Target inputTarget) {
    return new Snapshot(
        inputTarget.serial,
        inputTarget.maximum,
        inputTarget.current,
        !inputTarget.broken,
        inputTarget.broken,
        inputTarget.breakUntil,
        inputTarget.immuneUntil,
        inputTarget.broken ? policy.vulnerableMultiplier() : 1,
        inputTarget.nativeGauge);
  }

  private void restore(Target target, long immunityBase) {
    target.current = target.maximum;
    target.broken = false;
    target.breakUntil = 0;
    target.immuneUntil = immunityBase + target.immunity;
    target.hasImmuneUntil = target.immunity > 0;
    mark(target);
  }

  private void mark(Target inputTarget) {
    dirty.put(inputTarget.serial, sample(inputTarget));
  }
}
