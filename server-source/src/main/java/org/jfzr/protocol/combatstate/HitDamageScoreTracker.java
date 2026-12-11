package org.jfzr.protocol.combatstate;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BiConsumer;
import org.jfzr.balance.SingleplayerBalanceProfile;
import org.jfzr.combat.ChaosTower;
import org.jfzr.combat.CombatModifiers;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.combat.EncounterGeometry;
import org.jfzr.combat.FormulaTables;
import org.jfzr.combat.NpcCombatStatsResolver;
import org.jfzr.combat.SkillCast;
import org.jfzr.combat.ToughnessEngine;
import org.jfzr.data.Database;
import org.jfzr.protocol.CombatHandler;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.ReviveCodec;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 房间级受击判定、权威伤害结算、连击统计、评分记录与韧性钩子追踪器。
 * <p>承载玩家技能施放窗口、敌我相对背击几何、状态增益修饰、伤害公式推演以及
 * {@link ToughnessEngine} 与阶段 2 {@link ToughnessHook} 扩展点联动。
 */
public final class HitDamageScoreTracker {
  private static final Logger log = LoggerFactory.getLogger(CombatHandler.class);
  public static final int HIT_MAGIC = 960267203;
  private static final int HIT_RECORD_BYTES = 109;
  private static final boolean COMBAT_ENABLED = !"false".equalsIgnoreCase(System.getProperty("jfzr.combat", "true"));
  private static final boolean SHOW_UI = !"false".equalsIgnoreCase(System.getProperty("jfzr.combatShowUi", "true"));

  private final SkillCast casts = new SkillCast();
  private final EncounterGeometry geometry = new EncounterGeometry();
  private final CombatModifiers modifiers = new CombatModifiers();
  private final ToughnessEngine toughness = new ToughnessEngine();
  private final List<ToughnessHook> toughnessHooks = new ArrayList<>();
  private final Map<Integer, NpcCombatStatsResolver.Stats> opponents = new HashMap<>();
  private final Map<Integer, Integer> bossPhaseMask = new HashMap<>();

  private Database combatDb;
  private Path combatResources;
  private NpcCombatStatsResolver formulas;
  private DamageFormulaEngine damageEngine;
  private String boundRun;
  private String boundStage;
  private int roleLevel;
  private int boundDifficulty;
  private int comboHits;
  private double totalDamageDealt;

  /** 返回当前房间的韧性引擎实例。 */
  public ToughnessEngine toughness() { return this.toughness; }

  /** 返回当前房间的战斗状态增益修饰器。 */
  public CombatModifiers modifiers() { return this.modifiers; }

  /** 返回当前房间的遭遇战空间几何追踪器。 */
  public EncounterGeometry geometry() { return this.geometry; }

  /** 返回已绑定的战斗数据库连接源。 */
  public Database combatDb() { return this.combatDb; }

  /** 判断当前房间是否已完成权威战斗公式表绑定。 */
  public boolean hasAuthoritativeFormulas() { return this.formulas != null; }

  /** 返回当前扇区累计有效命中连击次数。 */
  public int comboHits() { return this.comboHits; }

  /** 返回当前扇区玩家累计造成的权威结算总伤害。 */
  public double totalDamageDealt() { return this.totalDamageDealt; }

  /** 注册韧性扩展钩子（供阶段 2 对接 {@code S07}）。 */
  public void registerToughnessHook(ToughnessHook hook) {
    Objects.requireNonNull(hook, "hook");
    if (!this.toughnessHooks.contains(hook)) {
      this.toughnessHooks.add(hook);
    }
  }

  /** 清空已注册的所有自定义韧性扩展钩子。 */
  public void clearToughnessHooks() { this.toughnessHooks.clear(); }

  /** 返回当前已注册的韧性扩展钩子不可变列表。 */
  public List<ToughnessHook> toughnessHooks() { return List.copyOf(this.toughnessHooks); }

  /** 触发领主转阶段韧性恢复与霸体免疫窗口（联动所有已挂载 {@link ToughnessHook}）。 */
  public void triggerBossPhase(int bossSerial, long nowNanos) {
    if (this.toughnessHooks.isEmpty()) {
      this.toughness.phase(bossSerial, nowNanos);
      return;
    }
    for (ToughnessHook hook : this.toughnessHooks) {
      hook.onBossPhaseTransition(bossSerial, nowNanos, this.toughness);
    }
  }

  /** 采样玩家移动上报帧以更新实时空间朝向与坐标。 */
  public void observeMotion(Session session, Packet packet) {
    this.geometry.observe(session, packet, System.nanoTime());
  }

  /** 校验并登记玩家技能施放动作并扣减魔法值。 */
  public boolean useSkill(Session session, byte[] body) {
    return this.combatDb != null
        && this.casts.start(this.combatDb, this.combatResources, session, body, System.nanoTime());
  }

  /** 向当前房间玩家注入带过期时间的临时属性修饰。 */
  public void statusEffect(String source, Map<String, Double> deltas, long expiresNanos) {
    this.modifiers.put(source, deltas, expiresNanos);
  }

  /** 为新开副本局绑定数据库、公式表、单机平衡曲线与韧性策略。 */
  public void bindCombat(
      Database database,
      Path resources,
      Session session,
      int stageLevel,
      int characterLevel,
      String difficulty,
      ChaosTower tower) {
    this.roleLevel = Math.max(1, characterLevel);
    if (this.formulas != null
        && Objects.equals(this.boundRun, session.dungeonRunId())
        && Objects.equals(this.boundStage, session.currentStage())
        && this.boundDifficulty == session.dungeonDifficulty()) {
      return;
    }
    this.combatDb = database;
    this.combatResources = resources;
    this.casts.reset();
    this.modifiers.clear();
    this.geometry.reset();
    SingleplayerBalanceProfile balanceProfile = SingleplayerBalanceProfile.resolve(database.solo());
    String effectiveDifficulty = tower != null ? "NORMAL" : difficulty;
    this.toughness.configure(database, resources, effectiveDifficulty, balanceProfile);
    FormulaTables formulaTables = FormulaTables.load(resources);
    this.formulas = new NpcCombatStatsResolver(
        database, formulaTables, tower != null ? tower.level() : stageLevel, effectiveDifficulty, tower != null, balanceProfile);
    this.damageEngine = new DamageFormulaEngine(formulaTables, balanceProfile);
    this.boundRun = session.dungeonRunId();
    this.boundStage = session.currentStage();
    this.boundDifficulty = session.dungeonDifficulty();
    this.opponents.clear();
    this.bossPhaseMask.clear();
    this.comboHits = 0;
    this.totalDamageDealt = 0.0;
  }

  /** 在刷怪帧下发前绑定敌对怪物属性、注册韧性条并原地回写权威血量与等级。 */
  public void bindSpawn(
      Session session,
      int actorSerial,
      String npcId,
      byte[] scenePayload,
      int hpOffset,
      int maxHpOffset,
      int levelOffset,
      ChaosTower tower,
      WaveSpawnAdvanceTracker waveTracker) {
    CombatSpawnDamageApplier.bindSpawn(
        session, actorSerial, npcId, scenePayload, hpOffset, maxHpOffset, levelOffset,
        this.formulas, tower, this.opponents, this.toughness, this.toughnessHooks, waveTracker);
  }

  /** 解析并结算客户端 {@code RequestProjectileHit}（0xA6B8）命中上报批次。 */
  public int onHitReport(
      Session session,
      byte[] reportBody,
      BiConsumer<Integer, byte[]> downlinkEmitter,
      WaveSpawnAdvanceTracker waveTracker,
      StageClearSettlementSnapshot settlementSnapshot) {
    if (!COMBAT_ENABLED) {
      log.info("[combat] 0xA6B8 命中上报（战斗应答已关闭）len={}", reportBody == null ? 0 : reportBody.length);
      return 0;
    }
    if (reportBody == null || reportBody.length < 12) {
      log.info("[combat] 0xA6B8 len={} 过短，忽略", reportBody == null ? 0 : reportBody.length);
      return 0;
    }
    int magic = CombatWireCodec.readU32(reportBody, 0);
    if (magic != HIT_MAGIC) {
      log.info("[combat] 0xA6B8 魔数=0x{} ≠ 0x{} ⇒ 只记录", Integer.toHexString(magic), Integer.toHexString(HIT_MAGIC));
      return 0;
    }

    int declaredCount = CombatWireCodec.readU32(reportBody, 4);
    int availableRecords = (reportBody.length - 8 - 3) / HIT_RECORD_BYTES;
    int parseableCount = Math.min(declaredCount, Math.max(0, availableRecords));
    log.info("[combat] ★0xA6B8 RequestProjectileHit count={} 可解析={} len={}", declaredCount, parseableCount, reportBody.length);
    int acceptedHits = 0;

    for (int recordIdx = 0; recordIdx < parseableCount; recordIdx++) {
      int recordOffset = 8 + recordIdx * HIT_RECORD_BYTES;
      int targetSerial = CombatWireCodec.readU32(reportBody, recordOffset + 8);
      int attackerSerial = CombatWireCodec.readU32(reportBody, recordOffset + 12);
      if (session == null || session.villageEntry() || this.damageEngine == null || targetSerial == attackerSerial) {
        continue;
      }
      boolean fromPlayer = attackerSerial == session.playerSerial();
      boolean toPlayer = targetSerial == session.playerSerial();
      if (fromPlayer == toPlayer) {
        continue;
      }
      int npcSerial = fromPlayer ? targetSerial : attackerSerial;
      NpcCombatStatsResolver.Stats npcStats = this.opponents.get(npcSerial);
      if (npcStats == null
          || waveTracker.isDestroyed(npcSerial)
          || session.combatMonsterHp(npcSerial) == 0.0
          || session.combatPlayerHp() == 0.0) {
        continue;
      }
      if (!fromPlayer && npcStats.actor().stats().getOrDefault("AttackPower", 0.0) <= 0.0) {
        continue;
      }
      long nowNanos = System.nanoTime();
      Map<String, Double> activePlayerStats = this.modifiers.apply(session.actorStatusValues(), nowNanos);
      double playerAttackPower = activePlayerStats.getOrDefault("AttackPower", 0.0);
      if (!Double.isFinite(playerAttackPower) || playerAttackPower <= 0.0) {
        continue;
      }
      DamageFormulaEngine.Actor playerActor = new DamageFormulaEngine.Actor(this.roleLevel, true, "PLAYER", activePlayerStats);
      ThreadLocalRandom rng = ThreadLocalRandom.current();
      DamageFormulaEngine.Actor defendingActor = fromPlayer ? npcStats.actor() : playerActor;
      boolean canContact = this.damageEngine.canContact(
          defendingActor.stats().getOrDefault("Unhitable", 0.0) > 0.0 ? "UNHITABLE" : "",
          defendingActor.stats().getOrDefault("Airborne", 0.0) > 0.0 ? "AIR" : "STAND",
          "", "ALL", "");
      if (!canContact) {
        continue;
      }

      SkillCast.Contact skillContact = fromPlayer ? this.casts.take(nowNanos) : null;
      boolean isBackAttack = fromPlayer && this.geometry.behind(npcSerial, nowNanos);
      boolean isArmored = this.toughness.armored(
          npcSerial, nowNanos, npcStats.actor().stats().getOrDefault("SuperArmor", 0.0) > 0.0);
      for (ToughnessHook hook : this.toughnessHooks) {
        if (hook instanceof org.jfzr.combat.p5.MultiStageToughnessController ctrl) {
          var ms = ctrl.snapshot(npcSerial, nowNanos);
          if (ms != null) {
            isArmored = ms.armored();
          }
        }
      }
      DamageFormulaEngine.Attack attack = new DamageFormulaEngine.Attack(
          skillContact == null ? 1.0 : skillContact.rate(),
          isBackAttack,
          false,
          skillContact == null ? "" : skillContact.element(),
          skillContact == null ? "" : skillContact.physical(),
          isArmored,
          npcStats.actor().stats().getOrDefault("CounterWindow", 0.0) > 0.0,
          false);

      double calculatedDamage = this.damageEngine
          .roll(fromPlayer ? playerActor : npcStats.actor(), defendingActor, attack, rng.nextDouble(), rng.nextDouble())
          .amount();
      if (fromPlayer) {
        double toughnessMultiplier = this.toughness.multiplier(npcSerial, nowNanos);
        for (ToughnessHook hook : this.toughnessHooks) {
          toughnessMultiplier = hook.adjustToughnessMultiplier(
              npcSerial, toughnessMultiplier, skillContact, isBackAttack, nowNanos, this.toughness);
        }
        calculatedDamage *= toughnessMultiplier;
      }

      double playerHpBefore = session.combatPlayerHp();
      double remainingHp = CombatSpawnDamageApplier.applyDamageToTarget(
          session, targetSerial, attackerSerial, calculatedDamage, this.toughness, waveTracker, settlementSnapshot);
      if (!(remainingHp < 0.0)) {
        if (fromPlayer) {
          this.comboHits++;
          this.totalDamageDealt += calculatedDamage;
          this.toughness.accepted(npcSerial, skillContact, calculatedDamage, isBackAttack, nowNanos);
          boolean targetKilled = remainingHp == 0.0;
          for (ToughnessHook hook : this.toughnessHooks) {
            hook.onHitAccepted(npcSerial, skillContact, calculatedDamage, isBackAttack, targetKilled, nowNanos, this.toughness);
          }
          if (targetKilled) {
            this.toughness.remove(npcSerial);
            this.bossPhaseMask.remove(npcSerial);
          } else if ("BOSS".equals(npcStats.actor().rank()) && npcStats.maxHp() > 0L) {
            double hpRatio = remainingHp / (double) npcStats.maxHp();
            int prevMask = this.bossPhaseMask.getOrDefault(npcSerial, 0);
            if ((prevMask & 1) == 0 && hpRatio <= 0.66) {
              this.bossPhaseMask.put(npcSerial, prevMask | 1);
              this.triggerBossPhase(npcSerial, nowNanos);
            } else if ((prevMask & 2) == 0 && hpRatio <= 0.33) {
              this.bossPhaseMask.put(npcSerial, prevMask | 2);
              this.triggerBossPhase(npcSerial, nowNanos);
            }
          }
        } else {
          this.comboHits = 0;
        }
        byte[] hpResultBody = CombatWireCodec.buildChangeHpResult(targetSerial, remainingHp, true, SHOW_UI, attackerSerial);
        downlinkEmitter.accept(59254, hpResultBody);
        if (targetSerial == session.playerSerial() && playerHpBefore != 0.0 && remainingHp == 0.0) {
          downlinkEmitter.accept(ReviveCodec.PLAYER_DEAD, ReviveCodec.dead(targetSerial));
        }
        acceptedHits++;
      }
    }
    return acceptedHits;
  }

  /** 记录客户端非受击状态增量帧日志（不扣血、不回包）。 */
  public int onPlayerStatusDelta(String statusTag) {
    log.info("[combat] {} 上报（状态变化，非受击）⇒ 不扣血、不下发", statusTag);
    return 0;
  }

  /** 重置进入新扇区时的对手属性表、施法窗口、空间几何与连击计数，并通知韧性扩展钩子。 */
  public void resetForNewSector() {
    this.opponents.clear();
    this.bossPhaseMask.clear();
    this.casts.clearWindow();
    this.geometry.reset();
    this.comboHits = 0;
    this.totalDamageDealt = 0.0;
    for (ToughnessHook hook : this.toughnessHooks) {
      hook.onSectorReset(this.toughness);
    }
  }
}
