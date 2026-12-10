package org.jfzr.protocol;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import org.jfzr.combat.ChaosTower;
import org.jfzr.combat.ToughnessEngine;
import org.jfzr.data.Database;
import org.jfzr.protocol.combatstate.CombatWireCodec;
import org.jfzr.protocol.combatstate.HitDamageScoreTracker;
import org.jfzr.protocol.combatstate.StageClearSettlementSnapshot;
import org.jfzr.protocol.combatstate.ToughnessHook;
import org.jfzr.protocol.combatstate.WaveSpawnAdvanceTracker;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 单个副本房间（{@link org.jfzr.session.StageRoom}）的可变战斗状态统一门面（Facade）。
 * <p>内部将波次/刷怪推进（{@link WaveSpawnAdvanceTracker}）、受击/伤害/连击/评分（{@link HitDamageScoreTracker}）、
 * 扇区清场/通关结算快照（{@link StageClearSettlementSnapshot}）与战斗帧编解码（{@link CombatWireCodec}）解耦，
 * 在保持既有外部公开 API 与房间级同步语义 100% 一致的同时，提供 {@link ToughnessHook} 扩展点供阶段 2 对接 {@code S07}。
 */
public final class StageCombatState {
  private static final Logger log = LoggerFactory.getLogger(CombatHandler.class);

  /** 客户端 {@code 0xA6B8 RequestProjectileHit} 协议校验魔数。 */
  public static final int HIT_MAGIC = HitDamageScoreTracker.HIT_MAGIC;

  /** 扇区传送门开启结果默认码。 */
  public static final int WARP_GATE_RESULT = Integer.getInteger("jfzr.warpGateResult", 0);

  private final WaveSpawnAdvanceTracker waveTracker = new WaveSpawnAdvanceTracker();
  private final HitDamageScoreTracker hitTracker = new HitDamageScoreTracker();
  private final StageClearSettlementSnapshot settlementSnapshot = new StageClearSettlementSnapshot();
  private volatile boolean settleSent;
  private volatile boolean settlementRequested;
  private long settlementVersion;
  /** 构造独立房间的战斗状态门面实例。 */
  public StageCombatState() {
    this.registerToughnessHook(new org.jfzr.combat.p5.MultiStageToughnessController());
  }

  /** 返回房间波次与刷怪推进子模块。 */
  public WaveSpawnAdvanceTracker waveTracker() { return this.waveTracker; }

  /** 返回房间受击、伤害、连击与评分追踪子模块。 */
  public HitDamageScoreTracker hitTracker() { return this.hitTracker; }

  /** 返回房间清场与通关结算快照子模块。 */
  public StageClearSettlementSnapshot settlementSnapshot() { return this.settlementSnapshot; }

  /** 注册房间级韧性生命周期扩展钩子（供阶段 2 对接 {@code S07}）。 */
  public synchronized void registerToughnessHook(ToughnessHook hook) { this.hitTracker.registerToughnessHook(hook); }

  /** 清空已挂载的自定义韧性扩展钩子。 */
  public synchronized void clearToughnessHooks() { this.hitTracker.clearToughnessHooks(); }

  /** 返回当前房间已挂载的韧性扩展钩子不可变快照。 */
  public synchronized List<ToughnessHook> toughnessHooks() { return this.hitTracker.toughnessHooks(); }

  /** 触发指定领主的转阶段韧性重置与短暂霸体保护。 */
  public synchronized void triggerBossPhase(int bossSerial, long nowNanos) { this.hitTracker.triggerBossPhase(bossSerial, nowNanos); }

  /** 返回当前房间关联的混沌之塔实例。 */
  public synchronized ChaosTower tower() { return this.settlementSnapshot.tower(); }

  /** 设置或清除当前房间的混沌之塔实例。 */
  public synchronized void tower(ChaosTower activeTower) { this.settlementSnapshot.tower(activeTower); }

  /** 领取混沌之塔清层后的祭坛增益效果。 */
  public synchronized void claimTowerBuff(byte[] body) {
    this.settlementSnapshot.claimTowerBuff(body, this.hitTracker.modifiers(), this.waveTracker);
  }

  /** 判断混沌之塔当前层是否已清场且可推进至下一层。 */
  public synchronized boolean towerMayAdvance() { return this.settlementSnapshot.towerMayAdvance(this.waveTracker); }

  /** 判断混沌之塔当前层是否应继续刷出下一波怪物。 */
  public synchronized boolean towerWaveDue() { return this.settlementSnapshot.towerWaveDue(this.waveTracker); }

  /** 采样玩家位移协议帧以更新遭遇战空间几何状态。 */
  public synchronized void observeMotion(Session session, Packet packet) { this.hitTracker.observeMotion(session, packet); }

  /** 校验并记录玩家主动技能施放动作。 */
  public synchronized boolean useSkill(Session session, byte[] body) { return this.hitTracker.useSkill(session, body); }

  /** 注入带到期时间的战斗属性修饰效果。 */
  public synchronized void statusEffect(String source, Map<String, Double> deltas, long expiresNanos) {
    this.hitTracker.statusEffect(source, deltas, expiresNanos);
  }

  /** 返回房间绑定的怪物韧性引擎。 */
  public ToughnessEngine toughness() { return this.hitTracker.toughness(); }

  /** 为扇区基础刷怪点分配房间内唯一序列号。 */
  public synchronized int baseSerial(int popIndex) { return this.waveTracker.baseSerial(popIndex); }

  /** 绑定本局副本的权威伤害公式、怪物属性解析器与韧性配置。 */
  public synchronized void bindCombat(
      Database database, Path resources, Session session, int stageLevel, int characterLevel, String difficulty) {
    this.hitTracker.bindCombat(database, resources, session, stageLevel, characterLevel, difficulty, this.settlementSnapshot.tower());
  }

  /** 返回当前采集到的玩家序列号。 */
  public synchronized int playerSerial() { return this.waveTracker.playerSerial(); }

  /** 返回当前扇区已采集的怪物序列号快照。 */
  public synchronized Map<Integer, String> monsterSerials() { return this.waveTracker.monsterSerials(); }

  /** 监听下行角色或怪物创建帧以同步登记序列号、几何位姿与血量。 */
  public synchronized void noteFrame(Session session, int frameIndex, int opcode, byte[] body) {
    this.waveTracker.noteFrame(
        session, frameIndex, opcode, body, this.settlementSnapshot.sectorOf(session), this.hitTracker, this.settlementSnapshot);
  }

  /** 回填待判定的怪物敌友分类。 */
  public synchronized int flushPendingAlive(Session session) {
    return this.waveTracker.flushPendingAlive(session, this.settlementSnapshot.sectorOf(session));
  }

  /** 返回当前扇区各分类 NPC 数量快照。 */
  public synchronized Map<String, Integer> sectorKindCount() { return this.waveTracker.sectorKindCount(); }

  /** 返回当前扇区已完成分类的 NPC 数量。 */
  public synchronized int sectorClassified() { return this.waveTracker.sectorClassified(); }

  /** 返回当前扇区存活敌对怪数量。 */
  public synchronized int sectorAliveCount() { return this.waveTracker.sectorAliveCount(); }

  /** 返回当前扇区待分类 NPC 数量。 */
  public synchronized int pendingAliveCount() { return this.waveTracker.pendingAliveCount(); }

  /** 读取离线探针用的 NPC 默认血量二元组。 */
  public static double[] npcHp(String npcId) { return CombatWireCodec.npcHp(npcId); }

  /** 解析并权威结算客户端投射物命中上报。 */
  public synchronized int onHitReport(Session session, byte[] body, BiConsumer<Integer, byte[]> downlinkEmitter) {
    return this.hitTracker.onHitReport(session, body, downlinkEmitter, this.waveTracker, this.settlementSnapshot);
  }

  /** 记录客户端非受击状态变化上报。 */
  public synchronized int onPlayerStatusDelta(Session ignoredSession, String statusLabel, BiConsumer<Integer, byte[]> ignoredEmitter) {
    return this.hitTracker.onPlayerStatusDelta(statusLabel);
  }

  /** 查询指定怪物序列号的最大血量。 */
  public synchronized double monsterMaxHp(int actorSerial) { return this.waveTracker.monsterMaxHp(actorSerial); }

  /** 构造血量变更结果帧（0xE776）。 */
  public static byte[] buildChangeHpResult(int targetSerial, double remainingHp, boolean isHit, boolean showUi, int attackerSerial) {
    return CombatWireCodec.buildChangeHpResult(targetSerial, remainingHp, isHit, showUi, attackerSerial);
  }

  /** 小端读取 32 位无符号整型位模式。 */
  public static int readU32Static(byte[] buffer, int offset) { return CombatWireCodec.readU32(buffer, offset); }

  /** 小端读取 32 位有符号整型。 */
  public static int readI32(byte[] buffer, int offset) { return CombatWireCodec.readI32(buffer, offset); }

  /** 构造销毁 Actor 上行测试帧。 */
  public static byte[] buildDestroyActorsFrame(int... actorSerials) { return CombatWireCodec.buildDestroyActorsFrame(actorSerials); }

  /** 返回当前扇区所有存活敌对怪序列号数组。 */
  public synchronized int[] aliveSerials() { return this.waveTracker.aliveSerials(); }

  /** 批量标记怪物序列号已销毁。 */
  public synchronized void markDestroyed(int[] actorSerials) { this.waveTracker.markDestroyed(actorSerials); }

  /** 构造销毁 Actor 确认应答帧（0xF7C0）。 */
  public static byte[] buildDestroyActorsReply(byte[] requestBody) { return CombatWireCodec.buildDestroyActorsReply(requestBody); }

  /** 构造并入额外存活小怪序列号的销毁确认应答帧。 */
  public static byte[] buildDestroyActorsReply(byte[] requestBody, int[] extraSerials) {
    return CombatWireCodec.buildDestroyActorsReply(requestBody, extraSerials);
  }

  /** 设置领主序列号。 */
  public synchronized void setBossSerial(int bossSerial) { this.settlementSnapshot.setBossSerial(bossSerial); }

  /** 返回领主序列号。 */
  public synchronized int bossSerial() { return this.settlementSnapshot.bossSerial(); }

  /** 判断通关结算是否已触发。 */
  public synchronized boolean settlementDone() {
    syncSettlementFlags();
    return this.settleSent;
  }

  /** 预占一次通关结算触发权并返回单调版本号（无待结算请求时返回 -1）。 */
  public synchronized long reserveSettlement() {
    syncSettlementFlags();
    if (!this.settlementRequested) {
      return -1L;
    }
    this.settlementRequested = false;
    return ++this.settlementVersion;
  }

  /** 若预占后的结算下发失败，按原版本号归还结算请求标记以便重试。 */
  public synchronized void retrySettlement(long claim) {
    syncSettlementFlags();
    if (claim == this.settlementVersion && this.settleSent) {
      this.settlementRequested = true;
    }
  }

  /** 原子消费并返回通关结算请求标记。 */
  public synchronized boolean takeSettlementRequested() { return this.reserveSettlement() >= 0L; }

  private void syncSettlementFlags() {
    if (this.settlementSnapshot.settlementDone()) {
      this.settleSent = true;
    }
    if (this.settlementSnapshot.hasPendingSettlement()) {
      this.settlementRequested = true;
      this.settlementSnapshot.clearPendingSettlement();
    }
  }

  /** 切换当前扇区并同步刷新预加载分类状态。 */
  public synchronized void setCurrentSector(Session session, String sectorId) {
    this.settlementSnapshot.setCurrentSector(session, sectorId, this::resetSectorClear, () -> this.flushPendingAlive(session));
  }

  /** 静默切换当前扇区（不重置清场状态）。 */
  public synchronized void setCurrentSectorQuiet(Session session, String sectorId) {
    this.settlementSnapshot.setCurrentSectorQuiet(session, sectorId);
  }

  /** 返回无会话离线模式下的当前扇区名。 */
  public synchronized String currentSector() { return this.settlementSnapshot.currentSector(); }

  /** 判断离线模式下当前扇区是否为领主区。 */
  public synchronized boolean isBossSector() { return this.isBossSector(null); }

  /** 判断指定会话当前所处扇区是否为领主区。 */
  public synchronized boolean isBossSector(Session session) { return this.settlementSnapshot.isBossSector(session); }

  /** 处理权威怪物死亡并触发清场或结算判定。 */
  public synchronized boolean onMonsterDeath(Session session, int monsterSerial) {
    boolean changed = this.settlementSnapshot.onMonsterDeath(session, monsterSerial, this.waveTracker, this.hitTracker.toughness());
    syncSettlementFlags();
    return changed;
  }

  /** 计算已清扇区重入时剔除基础刷怪帧后的帧区间。 */
  public static int[] sectorTailWithoutSpawn(int spawnStart, int spawnEnd, int tailStart, int tailEnd) {
    return CombatWireCodec.sectorTailWithoutSpawn(spawnStart, spawnEnd, tailStart, tailEnd);
  }

  /** 处理客户端销毁 Actor 确认事件。 */
  public synchronized boolean onActorDestroyed(Session session, int actorSerial) {
    boolean changed = this.settlementSnapshot.onActorDestroyed(
        session, actorSerial, this.hitTracker.hasAuthoritativeFormulas(), this.waveTracker);
    syncSettlementFlags();
    return changed;
  }

  /** 执行扇区清场门槛与领主结算检测。 */
  public synchronized boolean sendSectorClearProbe(Session session, String triggerSource) {
    boolean changed = this.settlementSnapshot.sendSectorClearProbe(session, triggerSource, this.waveTracker);
    syncSettlementFlags();
    return changed;
  }

  /** 重置进入新扇区时的全部怪物存活、伤害窗口与结算标记。 */
  public synchronized void resetSectorClear() {
    this.settleSent = false;
    this.settlementRequested = false;
    this.settlementSnapshot.resetSectorState();
    this.waveTracker.resetForNewSector();
    this.hitTracker.resetForNewSector();
    log.info("[combat] 已重置清图/怪物 Serial 状态（进入新区域，存活登记已清空）");
  }

  /** 构造扇区清场通知帧（0x3D5E）。 */
  public static byte[] buildSectorClear(int playerSerial, String sectorId, boolean playMovie) {
    return CombatWireCodec.buildSectorClear(playerSerial, sectorId, playMovie);
  }

  /** 构造开启传送门帧（0x43D1）。 */
  public static byte[] buildEnableWarpGate(int gateState) { return CombatWireCodec.buildEnableWarpGate(gateState); }

  /** 构造零朝向切图加载完成帧（0x7B86）。 */
  public static byte[] buildChangeSectorLoadEnd(int playerSerial, float posX, float posY, float posZ) {
    return CombatWireCodec.buildChangeSectorLoadEnd(playerSerial, posX, posY, posZ);
  }

  /** 构造带朝向向量的切图加载完成帧（0x7B86）。 */
  public static byte[] buildChangeSectorLoadEnd(
      int playerSerial, float posX, float posY, float posZ, float dirX, float dirY, float dirZ) {
    return CombatWireCodec.buildChangeSectorLoadEnd(playerSerial, posX, posY, posZ, dirX, dirY, dirZ);
  }

  /** 依据 SDB 波次组定义规划增援刷怪。 */
  public synchronized List<int[]> planAdditionalNpcPop(byte[] requestBody, List<SdbSectorReader.WaveGroup> waveGroups) {
    return this.waveTracker.planAdditionalNpcPop(requestBody, waveGroups);
  }

  /** 按内置回退表规划增援刷怪。 */
  public synchronized List<int[]> planAdditionalNpcPop(byte[] requestBody) {
    return this.waveTracker.planAdditionalNpcPop(requestBody);
  }

  /** 生成下一个动态波次序列号。 */
  public synchronized int nextWaveSerial() { return this.waveTracker.nextWaveSerial(); }

  /** 记录已下发的波次怪物序列号。 */
  public synchronized void noteWaveSerial(int serial) { this.waveTracker.noteWaveSerial(serial); }

  /** 返回当前扇区已刷出的波次怪数量。 */
  public synchronized int waveSpawnedCount() { return this.waveTracker.waveSpawnedCount(); }

  /** 清空当前扇区波次已刷怪集合。 */
  public synchronized void resetWaveSerials() { this.waveTracker.resetWaveSerials(); }

  /** 取出并清空最近一次规划生成的波次刷怪帧表。 */
  public synchronized Map<Integer, byte[]> takeWaveBodies() { return this.waveTracker.takeWaveBodies(); }

  /** 取出并清空最近一次规划生成的 {@code 0xF8EC} 确认帧。 */
  public synchronized byte[] takeF8ec() { return this.waveTracker.takeF8ec(); }

  /** 设置波次关联玩家序列号。 */
  public synchronized void setWavePlayer(int playerSerial) { this.waveTracker.setWavePlayer(playerSerial); }

  /** 返回波次关联玩家序列号。 */
  public synchronized int wavePlayerSerial() { return this.waveTracker.wavePlayerSerial(); }

  /** 构造基础刷怪点怪物生成帧（0xF704）。 */
  public static byte[] buildCreatePopInfoNpc(
      int registryIndex, int actorSerial, int stageMasterSerial, long currentHp, long maxHp) {
    return CombatWireCodec.buildCreatePopInfoNpc(registryIndex, actorSerial, stageMasterSerial, currentHp, maxHp);
  }
}
