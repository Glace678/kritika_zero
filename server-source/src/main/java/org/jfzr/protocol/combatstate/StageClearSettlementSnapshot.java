package org.jfzr.protocol.combatstate;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.combat.ChaosTower;
import org.jfzr.combat.CombatModifiers;
import org.jfzr.combat.ToughnessEngine;
import org.jfzr.config.ServerConfig;
import org.jfzr.protocol.CombatHandler;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 扇区清场判定、传送门解锁、混沌之塔推进与领主通关结算快照器。
 * <p>集中维护当前扇区标识、领主存活状态、扇区剩余门槛比对及单次通关结算防重触发标记。
 */
public final class StageClearSettlementSnapshot {
  private static final Logger log = LoggerFactory.getLogger(CombatHandler.class);

  private final AtomicReference<String> fallbackSector = new AtomicReference<>("Sector01");
  private volatile boolean sectorCleared;
  private volatile int bossSerial;
  private volatile boolean bossDead;
  private volatile boolean settleSent;
  private volatile boolean settlementRequested;
  private long settlementVersion;
  private ChaosTower tower;

  /** 返回当前房间绑定的混沌之塔实例（非爬塔关卡为 {@code null}）。 */
  public ChaosTower tower() { return this.tower; }

  /** 绑定或清除当前房间的混沌之塔实例。 */
  public void tower(ChaosTower activeTower) { this.tower = activeTower; }

  /** 判断当前混沌之塔楼层是否已清场且允许进入下一层或领取祭坛增益。 */
  public boolean towerMayAdvance(WaveSpawnAdvanceTracker waveTracker) {
    return this.tower != null
        && this.sectorCleared
        && waveTracker.isSectorAliveEmpty()
        && !this.settleSent;
  }

  /** 判断当前混沌之塔楼层是否满足刷出下一波怪物的条件。 */
  public boolean towerWaveDue(WaveSpawnAdvanceTracker waveTracker) {
    return this.tower != null
        && this.tower.hasWave()
        && waveTracker.sectorClassified() > 0
        && waveTracker.isSectorAliveEmpty()
        && !this.sectorCleared;
  }

  /** 在楼层清场后领取混沌之塔祭坛增益效果。 */
  public void claimTowerBuff(byte[] body, CombatModifiers modifiers, WaveSpawnAdvanceTracker waveTracker) {
    if (this.towerMayAdvance(waveTracker) && body != null && (body.length == 0 || body.length == 3)) {
      this.tower.claim(modifiers, System.nanoTime());
    }
  }

  /** 解析会话当前所处扇区标识（无会话离线探针时返回回退扇区）。 */
  public String sectorOf(Session session) {
    if (session == null) {
      return this.fallbackSector.get();
    }
    String sessionSector = session.combatSector();
    return sessionSector != null && !sessionSector.isBlank() ? sessionSector : "Sector01";
  }

  /** 返回无会话探针模式下的当前扇区名。 */
  public String currentSector() { return this.fallbackSector.get(); }

  /** 设置当前领主区的终结 BOSS 序列号。 */
  public void setBossSerial(int serial) { this.bossSerial = serial; }

  /** 返回当前领主区的终结 BOSS 序列号。 */
  public int bossSerial() { return this.bossSerial; }

  /** 判断本局通关结算是否已触发。 */
  public boolean settlementDone() { return this.settleSent; }

  /** 判断当前是否存在待消费的通关结算请求。 */
  public boolean hasPendingSettlement() { return this.settlementRequested; }

  /** 清空待消费的通关结算请求标记（由门面统一接管预占版本号）。 */
  public void clearPendingSettlement() { this.settlementRequested = false; }

  /** 预占一次通关结算触发权并返回单调版本号（无待结算请求时返回 -1）。 */
  public long reserveSettlement() {
    if (!this.settlementRequested) {
      return -1L;
    }
    this.settlementRequested = false;
    return ++this.settlementVersion;
  }

  /** 若预占后的结算下发失败，按原版本号归还结算请求标记以便重试。 */
  public void retrySettlement(long claim) {
    if (claim == this.settlementVersion && this.settleSent) {
      this.settlementRequested = true;
    }
  }

  /** 原子消费并返回通关结算请求标记（确保结算序列仅下发一次）。 */
  public boolean takeSettlementRequested() {
    return reserveSettlement() >= 0L;
  }

  /** 切换当前扇区并在扇区变更时触发重置与基础怪预加载分类统计。 */
  public void setCurrentSector(
      Session session,
      String sectorId,
      Runnable resetSectorCallback,
      Runnable flushPendingCallback) {
    String previousSector = session == null ? this.fallbackSector.get() : session.combatSector();
    if (sectorId != null && !sectorId.isBlank() && !sectorId.equals(previousSector)) {
      resetSectorCallback.run();
      log.info("[combat] 当前扇区 {} → {}（门槛 {}）", previousSector, sectorId, ServerConfig.sectorClearRemain(sectorId));
    }
    if (session == null) {
      this.fallbackSector.set(sectorId);
    } else {
      session.combatSector(sectorId);
    }
    if (sectorId != null && !sectorId.isBlank()) {
      List<String> baseNpcs = session == null ? NpcClassifier.basePopInfos(sectorId) : session.baseNpcIds();
      int hostileCount = 0;
      for (String npcId : baseNpcs) {
        if (NpcClassifier.kindOf(npcId) == NpcClassifier.Kind.HOSTILE) {
          hostileCount++;
        }
      }
      log.info("[combat] 已预加载基础 PopInfos：{} 共 {} 条（敌对怪 {} 只）", sectorId, baseNpcs.size(), hostileCount);
      flushPendingCallback.run();
    }
  }

  /** 静默更新当前扇区名（不清空既有的存活与领主状态）。 */
  public void setCurrentSectorQuiet(Session session, String sectorId) {
    if (session == null) {
      this.fallbackSector.set(sectorId);
    } else {
      session.combatSector(sectorId);
      if (sectorId != null && !sectorId.isBlank()) {
        log.info("[combat] 已切换扇区 {}（静默：不重置清图状态）", sectorId);
      }
    }
  }

  /** 判断当前扇区是否为领主决战扇区。 */
  public boolean isBossSector(Session session) {
    if (session != null) {
      return session.combatBossSector();
    }
    String activeSector = this.sectorOf(null);
    return activeSector != null && activeSector.startsWith("Sector03");
  }

  /** 处理权威怪物死亡事件：清理韧性目标、记录任务击杀、标记销毁并评估清场或领主结算。 */
  public boolean onMonsterDeath(
      Session session,
      int monsterSerial,
      WaveSpawnAdvanceTracker waveTracker,
      ToughnessEngine toughnessEngine) {
    toughnessEngine.remove(monsterSerial);
    if (session != null) {
      session.noteQuestDeath(monsterSerial);
    }
    waveTracker.markSingleDestroyed(monsterSerial);
    this.noteBossDeath(monsterSerial);
    return this.sendSectorClearProbe(session, "HP归零", waveTracker);
  }

  /** 处理客户端 {@code DestroyActors}（0x8C56）确认事件。 */
  public boolean onActorDestroyed(
      Session session,
      int actorSerial,
      boolean authoritativeCombatBound,
      WaveSpawnAdvanceTracker waveTracker) {
    if (session != null && authoritativeCombatBound) {
      return false;
    }
    if (session != null) {
      session.noteQuestDeath(actorSerial);
    }
    waveTracker.markSingleDestroyed(actorSerial);
    this.noteBossDeath(actorSerial);
    return this.sendSectorClearProbe(session, "0x8C56", waveTracker);
  }

  /** 评估当前扇区或领主区是否达到清场/通关结算条件。 */
  public boolean sendSectorClearProbe(
      Session session,
      String triggerSource,
      WaveSpawnAdvanceTracker waveTracker) {
    int aliveCount = waveTracker.sectorAliveCount();
    int knownCount = waveTracker.knownMonsterCount();
    String activeSector = this.sectorOf(session);
    int clearThreshold = this.tower != null ? 0 : ServerConfig.sectorClearRemain(activeSector);
    int classifiedCount = waveTracker.sectorClassified();
    log.info(
        "[combat] 清图进度[{}]：存活={} ≤ 门槛={}（已知NPC={}）{}",
        triggerSource, aliveCount, clearThreshold, knownCount, aliveCount <= clearThreshold ? " ⇒ 判定已清完" : "");

    if (this.tower != null) {
      if (aliveCount != 0
          || !waveTracker.isPendingAliveEmpty()
          || classifiedCount <= 0
          || this.tower.hasWave()
          || this.sectorCleared
          || this.settleSent) {
        return false;
      }
      this.sectorCleared = true;
      if (this.tower.last()) {
        this.settleSent = true;
        this.settlementRequested = true;
      }
      if (session != null) {
        session.clearedSectors().add(ChaosTower.ID + "/Floor" + this.tower.number());
      }
      return true;
    }

    if (this.isBossSector(session)) {
      if (!this.bossDead) {
        log.info("[combat] ★★★【领主区】等待终结 BOSS 死亡后结算（小怪剩余={} 不参与领主区判定）", aliveCount);
        return false;
      }
      if (this.settleSent) {
        log.info("[combat] ★★★领主区终结 BOSS 已死亡 ⇒ 结算已下发过（防重）");
        return false;
      }
      this.settleSent = true;
      this.settlementRequested = true;
      log.info(
          "[combat] ★★★领主区终结 BOSS serial={} 已死亡（小怪剩余={}，不参与判定） ⇒ 【结算流程】下发官方结算序列",
          this.bossSerial, aliveCount);
      return true;
    }

    if (this.sectorCleared || knownCount <= 0) {
      return false;
    }
    if (classifiedCount <= 0) {
      log.info("[combat] 清图进度[{}]：已知NPC={} 但尚未分类任何怪（分类表未就绪）⇒ 暂不判清", triggerSource, knownCount);
      return false;
    }
    if (aliveCount > clearThreshold) {
      return false;
    }
    if (session != null && session.combatSector() != null) {
      String stageSectorKey = (session.currentStage() == null ? "" : session.currentStage()) + "/" + session.combatSector();
      session.clearedSectors().add(stageSectorKey);
      log.info("[combat] ★记录已清扇区：{}（本局已清 {} 个）", session.combatSector(), session.clearedSectors().size());
    }
    this.sectorCleared = true;
    log.info(
        "[combat] ★★★区域清空{}：存活={} ≤ 门槛={} ⇒ 下发 0x3D5E SectorClear + 0x43D1 EnableWarpGate（开门）",
        activeSector == null ? "" : " " + activeSector, aliveCount, clearThreshold);
    return true;
  }

  /** 重置进入新扇区时的领主与清场结算标记。 */
  public void resetSectorState() {
    this.bossSerial = 0;
    this.bossDead = false;
    this.settleSent = false;
    this.settlementRequested = false;
    this.sectorCleared = false;
  }

  private void noteBossDeath(int actorSerial) {
    if (this.bossSerial != 0 && actorSerial == this.bossSerial) {
      this.bossDead = true;
      log.info("[combat] ★★★领主区真 boss serial={} 已死亡 ⇒ 满足结算前置条件", actorSerial);
    }
  }
}
