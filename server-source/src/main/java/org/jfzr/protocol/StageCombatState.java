// 【模块职责】对外保留单房间战斗 API、原有同步入口与对象身份。
// 【上游入口与下游输出】从 StageRoom 的房间对象接入，继续使用原有协议、公式表和结算器。
// 【线程模型与不变量】实时房间保留所有者事件循环；离线模式使用同一房间监视器，不以领域对象替代原锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更须核对房间所有权、重复帧与重置代次，不能预判玩家输入。
package org.jfzr.protocol;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.combat.NpcCombatStatsResolver;
import org.jfzr.data.Database;
import org.jfzr.session.Session;
import org.jfzr.session.StageWaveSerials;

public final class StageCombatState {
  final StageMonsterRoster roster = new StageMonsterRoster(this);
  final StageSectorProgress sectors = new StageSectorProgress(this);
  final StageTowerSession towerSession = new StageTowerSession(this);
  public static final int HIT_MAGIC = 960267203;
  static final StageCombatWire.Output OUTPUT = StageCombatWire.Output.configured();
  volatile int playerSerial;
  final StageMonsterHealth monsterHealth;
  final boolean detached;
  final StageSettlementState settlement;
  public static final int WARP_GATE_RESULT = Integer.getInteger("jfzr.warpGateResult", 0);
  final StageWaveReplies detachedWaveReplies;
  final StageWaveSerials waveSerials;
  final org.jfzr.combat.SkillCast casts = new org.jfzr.combat.SkillCast();
  final org.jfzr.combat.EncounterGeometry geometry =
      new org.jfzr.combat.EncounterGeometry();
  final org.jfzr.combat.CombatModifiers modifiers = new org.jfzr.combat.CombatModifiers();
  Database combatDb;
  org.jfzr.combat.SkillBlessings blessings;
  org.jfzr.physics.StagePreloadCache activePreload;
  Path combatResources;
  final org.jfzr.physics.ServerPhysicsWorld physics =
      org.jfzr.physics.ServerPhysicsWorld.configured();
  final org.jfzr.combat.ToughnessEngine toughness = new org.jfzr.combat.ToughnessEngine();
  NpcCombatStatsResolver formulas;
  DamageFormulaEngine damageEngine;
  static final boolean CHECK_DAMAGE =
      Boolean.parseBoolean(System.getProperty("jfzr.p9.checkDamage", "true"));
  final Map<Long, Long> skillCooldownReadyMs = new java.util.HashMap<>();
  final Map<Integer, Long> rejectedTamperCount = new java.util.HashMap<>();

  public static boolean checkDamageEnabled() {
    return CHECK_DAMAGE;
  }

  public synchronized boolean validateClientDamageClaim(
      Session clientSession,
      int targetSerial,
      int attackerSerial,
      double claimedDamage,
      boolean claimedKill,
      double authoritativeCeiling,
      BiConsumer<Integer, byte[]> sendPacket) {
    return StageProjectileContact.validateClientDamageClaim(
        this, clientSession, targetSerial, attackerSerial,
        claimedDamage, claimedKill, authoritativeCeiling, sendPacket);
  }

  public synchronized boolean verifySkillCooldown(
      int actorSerial, int skillHash, long nowMs, long cooldownMs) {
    return StageProjectileContact.verifySkillCooldown(this, actorSerial, skillHash, nowMs, cooldownMs);
  }

  public synchronized boolean verifyHitRange(
      org.jfzr.physics.Vec origin, org.jfzr.physics.Vec target, double maxRange, long latencyMs) {
    return StageProjectileContact.verifyHitRange(origin, target, maxRange, latencyMs);
  }

  public synchronized long rejectedTamperCount(int targetSerial) {
    return rejectedTamperCount.getOrDefault(targetSerial, 0L);
  }
  org.jfzr.feature.SoloRaidDirector.Rule soloRaid;
  long raidStarted;
  String boundRun, boundStage;
  int roleLevel, boundDifficulty;

  public long sectorEntryGeneration() {
    return this.sectors.entryGeneration;
  }

  public boolean hasTower() {
    return towerSession.hasTower();
  }

  public synchronized org.jfzr.combat.ChaosTower tower() {
    return towerSession.tower();
  }

  public synchronized void tower(org.jfzr.combat.ChaosTower chaosTower) {
    towerSession.tower(chaosTower);
  }

  public void configureEntryTower(Session owner, org.jfzr.combat.ChaosTower route) {
    towerSession.configureEntryTower(owner, route);
  }

  public synchronized void claimTowerBuff(byte[] body) {
    towerSession.claimTowerBuff(body);
  }

  public synchronized boolean towerMayAdvance() {
    return towerSession.towerMayAdvance();
  }

  public synchronized boolean towerWaveDue() {
    return towerSession.towerWaveDue();
  }

  public org.jfzr.physics.ServerPhysicsWorld physics() {
    return physics;
  }

  public org.jfzr.physics.Vec observeMotion(Session clientSession, Packet packet) {
    return StageCombatCoordinator.observeMotion(this, clientSession, packet);
  }

  public org.jfzr.combat.SkillCast.PaidPractice paidPractice(Session owner, org.jfzr.game.VerifiedPracticeEntry.Pose origin) {
    return StageCombatCoordinator.paidPractice(this, owner, origin);
  }

  public boolean useSkill(Session clientSession, byte[] body) {
    return StageCombatCoordinator.useSkill(this, clientSession, body);
  }

  public boolean useSkill(Session actor, byte[] body, org.jfzr.combat.NativeLaunchBook launches, org.jfzr.combat.SkillBlessingBook book, java.util.function.Consumer<Packet> changes) {
    return StageCombatCoordinator.useSkill(this, actor, body, launches, book, changes);
  }

  public Map<String, Double> panel(Session actor) {
    return StageCombatCoordinator.panel(this, actor);
  }

  public int reserveBlessingSerial(int ownerSerial) {
    return StageCombatCoordinator.reserveBlessingSerial(this, ownerSerial);
  }

  public synchronized void observeBlessing(Database db, Session actor, Packet packet) {
    StageCombatCoordinator.observeBlessing(this, db, actor, packet);
  }

  public boolean requestPracticeReset(Database db, Session actor) {
    return StageCombatCoordinator.requestPracticeReset(this, db, actor);
  }

  public synchronized void statusEffect(String source, Map<String, Double> deltas, long expires) {
    modifiers.put(source, deltas, expires);
  }

  public org.jfzr.combat.ToughnessEngine toughness() {
    return toughness;
  }

  public int baseSerial(int popIndex) {
    return roster.baseSerial(popIndex);
  }

  public void bindCombat(Database db, Path resources, Session clientSession, int stageLevel, int level, String difficulty) {
    StageCombatLoadout.bindCombat(this, db, resources, clientSession, stageLevel, level, difficulty);
  }

  public StageCombatState() {
    this(StageWaveSerials.offline(), null);
  }

  public static StageCombatState detached(StageWaveSerials waveSerials) {
    return new StageCombatState(waveSerials, null);
  }

  public static StageCombatState live(StageWaveSerials waveSerials, Runnable requireOwner) {
    return new StageCombatState(waveSerials, java.util.Objects.requireNonNull(requireOwner));
  }

  private StageCombatState(StageWaveSerials waveSerials, Runnable requireOwner) {
    this.waveSerials = waveSerials;
    detached = requireOwner == null;
    detachedWaveReplies = detached ? new StageWaveReplies() : null;
    Runnable battleWriter = StageCombatCoordinator.writerFor(this, requireOwner);
    monsterHealth = new StageMonsterHealth(battleWriter);
    settlement = new StageSettlementState(battleWriter);
  }

  public int playerSerial() {
    return StageActorObservation.playerSerial(this);
  }

  public Map<Integer, String> monsterSerials() {
    return roster.monsterSerials();
  }

  public void noteFrame(Session clientSession, int frameIndex, int opcode, byte[] frameBody) {
    StageActorObservation.noteFrame(this, clientSession, frameIndex, opcode, frameBody);
  }

  public int flushPendingAlive(Session clientSession) {
    return roster.flushPendingAlive(clientSession);
  }

  public record EntryActor(String npcId, NpcClassifier.Kind kind, boolean alive, boolean destroyed) {}

  public record EntryRoster(long generation, Map<Integer, EntryActor> actors) {
    public EntryRoster {
      actors = Map.copyOf(actors);
    }
  }

  public EntryRoster captureEntryRoster(Session session, long generation) {
    return roster.captureEntryRoster(session, generation);
  }

  public Map<String, Integer> sectorKindCount() {
    return sectors.sectorKindCount();
  }

  public int sectorClassified() {
    return sectors.sectorClassified();
  }

  public synchronized void observeStage(org.jfzr.world.stage.StageObservation.Row row) {
    StageActorObservation.observeStage(this, row);
  }

  public int sectorAliveCount() {
    return sectors.sectorAliveCount();
  }

  public boolean retireScriptedActor(Session owner, org.jfzr.world.stage.StageObjectPermit permit) {
    return roster.retireScriptedActor(owner, permit);
  }

  public boolean consumeScriptedRetirement(Session owner, org.jfzr.world.stage.StageObjectPermit permit) {
    return roster.consumeScriptedRetirement(owner, permit);
  }

  public Map<String, Integer> defeatedWaveNpcCounts(Session clientSession) {
    return roster.defeatedWaveNpcCounts(clientSession);
  }

  public int pendingAliveCount() {
    return roster.pendingAliveCount();
  }

  public static double[] npcHp(String inputNpcId) {
    return StageCombatWire.npcHp(inputNpcId);
  }

  public synchronized int onHitReport(Session clientSession, byte[] payload, BiConsumer<Integer, byte[]> sendPacket) {
    return StageProjectileContact.onHitReport(this, clientSession, payload, sendPacket);
  }

  public synchronized int onPlayerStatusDelta(Session clientSession, String reason, BiConsumer<Integer, byte[]> sendPacket) {
    return StageProjectileContact.onPlayerStatusDelta(this, clientSession, reason, sendPacket);
  }

  public double monsterHp(int serial) {
    return roster.monsterHp(serial);
  }

  public void monsterHp(int serial, double hp) {
    roster.monsterHp(serial, hp);
  }

  public void clearMonsterHp() {
    roster.clearMonsterHp();
  }

  public double monsterMaxHp(int serial) {
    return roster.monsterMaxHp(serial);
  }

  public static byte[] buildChangeHpResult(int actorSerial, double health, boolean updateFlag, boolean showUi, int sourceSerial) {
    return StageCombatWire.buildChangeHpResult(actorSerial, health, updateFlag, showUi, sourceSerial);
  }

  public static int readU32Static(byte[] payload, int offset) {
    return StageCombatWire.readU32Static(payload, offset);
  }

  public static int readI32(byte[] payload, int offset) {
    return StageCombatWire.readI32(payload, offset);
  }

  public static byte[] buildDestroyActorsFrame(int... actorSerials) {
    return StageCombatWire.buildDestroyActorsFrame(actorSerials);
  }

  public int[] aliveSerials() {
    return roster.aliveSerials();
  }

  public void markDestroyed(int[] actorSerials) {
    roster.markDestroyed(actorSerials);
  }

  public static byte[] buildDestroyActorsReply(byte[] payload) {
    return StageCombatWire.buildDestroyActorsReply(payload);
  }

  public static byte[] buildDestroyActorsReply(byte[] payload, int[] actorSerials) {
    return StageCombatWire.buildDestroyActorsReply(payload, actorSerials);
  }

  public synchronized void onNativeBossReplacement(int serial, String triggerNpcId) {
    roster.onNativeBossReplacement(serial, triggerNpcId);
  }

  public void setBossSerial(int serial) {
    StageSettlementCoordinator.setBossSerial(this, serial);
  }

  public int bossSerial() {
    return StageSettlementCoordinator.bossSerial(this);
  }

  public boolean settlementDone() {
    return StageSettlementCoordinator.settlementDone(this);
  }

  public long settlementEpoch() {
    return StageSettlementCoordinator.settlementEpoch(this);
  }

  public long reserveSettlement(long epoch) {
    return StageSettlementCoordinator.reserveSettlement(this, epoch);
  }

  public long reserveSettlement() {
    return StageSettlementCoordinator.reserveSettlement(this);
  }

  public void retrySettlement(long claim) {
    StageSettlementCoordinator.retrySettlement(this, claim);
  }

  public boolean takeSettlementRequested() {
    return StageSettlementCoordinator.takeSettlementRequested(this);
  }

  public void setCurrentSector(Session clientSession, String inputSector) {
    sectors.setCurrentSector(clientSession, inputSector);
  }

  public void enterSectorAfterGate(Session clientSession, String inputSector) {
    sectors.enterSectorAfterGate(clientSession, inputSector);
  }

  public synchronized void setCurrentSectorQuiet(Session clientSession, String inputSector) {
    sectors.setCurrentSectorQuiet(clientSession, inputSector);
  }

  public synchronized String currentSector() {
    return sectors.currentSector();
  }

  public synchronized boolean isBossSector() {
    return sectors.isBossSector(null);
  }

  public boolean isBossSector(Session clientSession) {
    if (!detached) {
      StageCombatCoordinator.requireLiveRoomOwner(this, clientSession);
      return sectors.isBossSector(clientSession);
    }
    synchronized (this) {
      return sectors.isBossSector(clientSession);
    }
  }

  public synchronized boolean onMonsterDeath(Session clientSession, int inputNpcSerial) {
    return sectors.onMonsterDeath(clientSession, inputNpcSerial);
  }

  public static int[] sectorTailWithoutSpawn(int spawnStart, int spawnEnd, int tailStart, int tailEnd) {
    return StageCombatWire.sectorTailWithoutSpawn(spawnStart, spawnEnd, tailStart, tailEnd);
  }

  public synchronized boolean onActorDestroyed(Session clientSession, int actorSerial) {
    return sectors.onActorDestroyed(clientSession, actorSerial);
  }

  public boolean sendSectorClearProbe(Session clientSession, String reason) {
    if (!detached) {
      StageCombatCoordinator.requireLiveRoomOwner(this, clientSession);
      return sectors.sendSectorClearProbe(clientSession, reason);
    }
    synchronized (this) {
      return sectors.sendSectorClearProbe(clientSession, reason);
    }
  }

  public void resetSectorClear() {
    sectors.resetSectorClear();
  }

  public static byte[] buildSectorClear(int actorSerial, String moviePath, boolean clearFlag) {
    return StageCombatWire.buildSectorClear(actorSerial, moviePath, clearFlag);
  }

  public static byte[] buildEnableWarpGate(int warpGateSerial) {
    return StageCombatWire.buildEnableWarpGate(warpGateSerial);
  }

  public static byte[] buildChangeSectorLoadEnd(int actorSerial, float positionX, float positionY, float positionZ) {
    return StageCombatWire.buildChangeSectorLoadEnd(actorSerial, positionX, positionY, positionZ);
  }

  public static byte[] buildChangeSectorLoadEnd(int actorSerial, float positionX, float positionY, float positionZ, float rotationX, float rotationY, float rotationZ) {
    return StageCombatWire.buildChangeSectorLoadEnd(actorSerial, positionX, positionY, positionZ, rotationX, rotationY, rotationZ);
  }

  public synchronized List<int[]> planAdditionalNpcPop(byte[] payload, List<SdbSectorReader.WaveGroup> candidates) {
    return StageWaveSession.planAdditionalNpcPop(this, payload, candidates);
  }

  public synchronized List<int[]> planAdditionalNpcPop(byte[] payload) {
    return StageWaveSession.planAdditionalNpcPop(this, payload);
  }

  public int nextWaveSerial() { return waveSerials.next(); }
  public void noteWaveSerial(int actorSerial) { waveSerials.emitted(actorSerial); }
  public int waveSpawnedCount() { return waveSerials.publishedCount(); }
  public void resetWaveSerials() { waveSerials.clearSector(); }
  public void registerSummonedNpc(int serial, String stageId) { roster.registerSummonedNpc(serial, stageId); }
  public boolean isSummonedNpc(int serial) { return roster.isSummonedNpc(serial); }
  public void noteSummonedDeath(int serial) { roster.recordSummonedDeath(serial); }
  public List<Integer> deadSummonedSerials() { return roster.deadSummonedSerials(); }
  public List<Integer> reviveDeadSummonedNpcs(String stageId) {
    return roster.reviveDeadSummonedNpcs(stageId, StageMonsterRoster.DEFAULT_MAX_SUMMON_REVIVES);
  }
  public List<Integer> reviveDeadSummonedNpcs(String stageId, int maxRevivesPerActor) {
    return roster.reviveDeadSummonedNpcs(stageId, maxRevivesPerActor);
  }
  public int registerIntrusionNpc(Session clientSession, String npcId) {
    return roster.registerIntrusionNpc(clientSession, npcId);
  }
  public Map<Integer, String> intrusionNpcs() { return roster.intrusionNpcs(); }
  public boolean applyMonsterTransform(
      int serial, String targetNpcId, double profileMaxHp, int profileLevel) {
    return roster.applyMonsterTransform(serial, targetNpcId, profileMaxHp, profileLevel);
  }
  public String transformedForm(int serial) { return roster.transformedForm(serial); }
  public List<String> takeSummonedDeaths() { return roster.takeSummonedDeaths(); }

  public synchronized Map<Integer, byte[]> takeWaveBodies() {
    return StageWaveSession.takeWaveBodies(this);
  }

  public synchronized byte[] takeF8ec() {
    return StageWaveSession.takeF8ec(this);
  }

  public synchronized void setWavePlayer(int actorSerial) {
    StageWaveSession.setWavePlayer(this, actorSerial);
  }

  public synchronized int wavePlayerSerial() {
    return StageWaveSession.wavePlayerSerial(this);
  }

  public synchronized boolean hasAnyKnownCombatEntity() {
    return !roster.opponents.isEmpty() || !roster.namesBySerial.isEmpty() || !sectors.alive.isEmpty();
  }

  public synchronized boolean hasKnownCombatEntity(int serial) {
    return serial > 0 && (roster.opponents.containsKey(serial) || roster.namesBySerial.containsKey(serial) || sectors.alive.containsKey(serial));
  }

  public static byte[] buildCreatePopInfoNpc(int spawnIndex, int actorSerial, int stageMasterSerial, long currentHealth, long maximumHealth) {
    return StageCombatWire.buildCreatePopInfoNpc(spawnIndex, actorSerial, stageMasterSerial, currentHealth, maximumHealth);
  }
}
