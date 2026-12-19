/*
 * 【模块职责】维护单房间目标的韧性、破防、免疫和验证状态；不把计时器或角色属性放进静态表缓存。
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
    boolean nativeGauge, broken;
    long breakUntil, immuneUntil, resetNanos, immunity;
    Map<String, String> values;
  }

  private final Map<Integer, Target> targets = new LinkedHashMap<>();
  private final LinkedHashMap<Integer, Snapshot> dirty = new LinkedHashMap<>();
  private final HitFeedbackValidator validator = new HitFeedbackValidator();
  private ToughnessCatalog catalog;
  private Database database;
  private Policy policy = Policy.configured();
  private long generation, basicSequence = 1_000_000_000L;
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
    if (!catalog.hasUnit(stats.actor().level())) {
      return;
    }

    double unit =
        catalog.unit(
            stats.actor().level()); // Require the exact SDB level row. No invented level fallback.
    String rank = stats.actor().rank();
    double share;
    if ("BOSS".equals(rank)) {
      share = policy.bossHpShare();
    } else {
      if ("NORMAL".equals(rank)) {
        share = policy.normalHpShare();
      } else {
        share = policy.namedHpShare();
      }
    }

    if (!nativeGauge || maximum <= 0) {
      maximum = stats.maxHp() * share;
      nativeGauge = false;
    }
    if (!Double.isFinite(maximum) || maximum <= 0 || unit <= 0) {
      return;
    }

    double factor =
        ToughnessCatalog.number(values, "Difficult_" + difficulty + "_Tg_MaxGaugeRate", 1);
    if (!Double.isFinite(factor) || factor <= 0) {
      return;
    }

    var adjusted = new HashMap<>(values);
    double reset =
        ToughnessCatalog.number(values, "TG_Off_ResetTime", policy.fallbackBreakNanos() / 1e9);
    reset *= ToughnessCatalog.number(values, "Difficult_" + difficulty + "_TgOff_ResetTimeRate", 1);
    adjusted.put("TG_Off_ResetTime", Double.toString(reset));
    add(serial, maximum * factor, nativeGauge, Map.copyOf(adjusted), System.nanoTime());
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
    if (seconds <= 0 || seconds > 120 || immunity < 0 || immunity > 120) {
      throw new IllegalArgumentException("Invalid native TG duration");
    }

    currentTarget.resetNanos = (long) (seconds * 1e9);
    currentTarget.immunity = (long) (immunity * 1e9);
    targets.put(serial, currentTarget);
    mark(currentTarget, now);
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
    long cast = contact == null ? ++basicSequence : contact.castId();
    int segment = contact == null ? 0 : contact.segment();
    HitType type = contact == null ? HitType.BASIC : trustedType(contact.skillId());
    hit(
        serial,
        new Hit(
            cast,
            segment,
            contact == null ? 1 : contact.rate(),
            damage,
            contact == null ? "" : contact.element(),
            contact == null ? "" : contact.physical(),
            type,
            back),
        now,
        contact == null);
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
        || now < currentTarget.immuneUntil
        || hit.type() == null
        || !Double.isFinite(hit.appliedDamage() + hit.skillRate())
        || hit.appliedDamage() <= 0
        || hit.skillRate() <= 0) {
      return false;
    }

    if (!validator.claim(hit.castId(), hit.segment(), serial, now, issuedAsBasic)) {
      return false;
    }

    if (hit.serverBackAttack()
        && "true".equalsIgnoreCase(currentTarget.values.get("TG_IgnoreBackAtkDmg"))) {
      return false;
    }

    double amount =
        currentTarget.nativeGauge
            ? nativeLoss(currentTarget, hit)
            : hit.appliedDamage() * typeFactor(hit.type());
    if (!Double.isFinite(amount) || amount <= 0) {
      return false;
    }

    currentTarget.current = Math.max(0, currentTarget.current - amount);
    if (currentTarget.current == 0) {
      currentTarget.broken = true;
      currentTarget.breakUntil = Math.addExact(now, currentTarget.resetNanos);
    }
    mark(currentTarget, now);
    return true;
  }

  private double typeFactor(HitType type) {
    var feedbackTuning = policy.feedback();
    return switch (type) {
      case CRASH -> feedbackTuning.crash();
      case GRAB -> feedbackTuning.grab();
      case EX -> feedbackTuning.ex();
      default -> 1;
    };
  }

  private static double nativeLoss(Target inputTarget, Hit hit) {
    double amount = hit.skillRate() * 100;
    amount *=
        ToughnessCatalog.number(
            inputTarget.values, "TG_ElementalDmgRate_" + hit.element().toUpperCase(Locale.ROOT), 1);
    amount *=
        ToughnessCatalog.number(
            inputTarget.values, "TG_PhysicalDmgRate_" + hit.physical().toUpperCase(Locale.ROOT), 1);
    double armor = ToughnessCatalog.number(inputTarget.values, "TG_SetArmor", 0);
    if (armor > 0) {
      amount = Math.max(.1, amount - armor);
    }

    double ignored = ToughnessCatalog.number(inputTarget.values, "TG_SetIgnoreLessDmg", 0);
    if (ignored > 0 && amount <= ignored) {
      amount = 0;
    }

    double max = ToughnessCatalog.number(inputTarget.values, "TG_SetMaxDmg", 0);
    if (max > 0) {
      amount = Math.min(amount, max);
    }

    if (hit.type() == HitType.CRASH) {
      amount *= ToughnessCatalog.number(inputTarget.values, "TG_SuperArmorCrashRate", 1);
    }

    return amount;
  }

  public synchronized void advance(long now) {
    for (Target currentTarget : targets.values()) {
      if (currentTarget.broken && now >= currentTarget.breakUntil) {
        long restoredAt = currentTarget.breakUntil;
        currentTarget.current = currentTarget.maximum;
        currentTarget.broken = false;
        currentTarget.breakUntil = 0;
        currentTarget.immuneUntil = Math.addExact(restoredAt, currentTarget.immunity);
        mark(currentTarget, now);
      }
    }
  }

  public synchronized void phase(int serial, long now) {
    Target currentTarget = targets.get(serial);
    if (currentTarget == null) {
      return;
    }

    currentTarget.current = currentTarget.maximum;
    currentTarget.broken = false;
    currentTarget.breakUntil = 0;
    currentTarget.immuneUntil = Math.addExact(now, currentTarget.immunity);
    mark(currentTarget, now);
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

  private void mark(Target inputTarget, long now) {
    dirty.put(inputTarget.serial, sample(inputTarget));
  }
}
