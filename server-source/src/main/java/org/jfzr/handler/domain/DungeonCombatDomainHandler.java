package org.jfzr.handler.domain;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.combat.ChaosTower;
import org.jfzr.combat.CombatFeedbackSync;
import org.jfzr.game.GameContext;
import org.jfzr.game.MonsterExperienceSync;
import org.jfzr.game.MonsterLootSync;
import org.jfzr.game.QuestSync;
import org.jfzr.game.ReviveSync;
import org.jfzr.game.StageServiceNpcSync;
import org.jfzr.game.StarterQuestSync;
import org.jfzr.handler.OpcodeDispatcher;
import org.jfzr.protocol.CombatHandler;
import org.jfzr.protocol.FcaaProbe;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.PromotionTrialSync;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;

/**
 * 副本实时战斗、动态波次刷怪、投射物命中、掉落拾取与角色复活领域处理器。
 */
public final class DungeonCombatDomainHandler {
  private static final boolean OFFICIAL_ONLY = Boolean.parseBoolean(System.getProperty("jfzr.officialOnly", "false"));
  private static final boolean FCAA_PROBE = Boolean.parseBoolean(System.getProperty("jfzr.fcaaProbe", "false"));
  private static final long FCAA_PROBE_INTERVAL_MS = Long.getLong("jfzr.fcaaProbeIntervalMs", 5000L);

  private static final int OP_STAGE_SERVICE_NPC = 50784;
  private static final int OP_CLAIM_TOWER_BUFF = 33474;
  private static final int OP_REQUEST_PROJECTILE_HIT = 42680;
  private static final int OP_DESTROY_ACTORS = 35926;
  private static final int OP_ADDITIONAL_NPC_POP = 22987;
  private static final int OP_LOOT_PICKUP = 33371;
  private static final int OP_PROMOTION_TRIAL_NPC = 15289;
  private static final int OP_REVIVE = 48993;
  private static final int OP_DIAGNOSTIC_HEARTBEAT = 4985;
  private static final int OP_CREATE_NPC = 27988;

  private static final int[] COMBAT_RECORD_ONLY_OPCODES = {
    241, 2522, 5785, 7810, 11466, 16108, 26332, 29041, 45832, 49002
  };

  private final GameContext context;
  private final QuestSync questSync;
  private final StageDungeonDomainHandler stageDungeonHandler;

  /** 构造副本实时战斗领域处理器。 */
  public DungeonCombatDomainHandler(
      GameContext context,
      QuestSync questSync,
      StageDungeonDomainHandler stageDungeonHandler) {
    this.context = Objects.requireNonNull(context, "context");
    this.questSync = Objects.requireNonNull(questSync, "questSync");
    this.stageDungeonHandler = Objects.requireNonNull(stageDungeonHandler, "stageDungeonHandler");
  }

  /** 将战斗命中、波次刷怪、Actor 销毁、掉落、转职试炼与复活操作码注册至声明式分发器。 */
  public void register(OpcodeDispatcher.Builder builder) {
    builder
        .route(OP_STAGE_SERVICE_NPC, this::onStageServiceNpc)
        .route(OP_CLAIM_TOWER_BUFF, (session, packet) -> session.stageRoom().combat().claimTowerBuff(packet.body()))
        .route(OP_REQUEST_PROJECTILE_HIT, this::onProjectileHit)
        .route(OP_DESTROY_ACTORS, this::onDestroyActors)
        .route(OP_ADDITIONAL_NPC_POP, this::onRequestAdditionalNpcPop)
        .route(OP_LOOT_PICKUP, (session, packet) -> MonsterLootSync.pickup(this.context, session, packet.body()))
        .route(OP_PROMOTION_TRIAL_NPC, (session, packet) -> PromotionTrialSync.createNpc(this.context, session, packet.body()))
        .route(OP_REVIVE, (session, packet) -> ReviveSync.handle(this.context, session, packet.body()))
        .route(OP_DIAGNOSTIC_HEARTBEAT, this::onDiagnosticHeartbeat)
        .routes(this::onCombatRecordOnly, COMBAT_RECORD_ONLY_OPCODES);
  }

  private void onStageServiceNpc(Session session, Packet packet) {
    if (packet.bodyLength() == 0 || packet.bodyLength() == 3) {
      ChaosTower tower = session.stageRoom().combat().tower();
      if (tower == null) {
        StageServiceNpcSync.publish(this.context, session);
      } else {
        tower.publishService(this.context, session);
      }
    }
  }

  private void onDiagnosticHeartbeat(Session session, Packet packet) {
    if (FCAA_PROBE) {
      long nowMillis = System.currentTimeMillis();
      if (nowMillis - session.diagnosticProbeMillis() >= FCAA_PROBE_INTERVAL_MS) {
        session.diagnosticProbeMillis(nowMillis);
        this.context.sendRaw(session, FcaaProbe.build());
      }
    }
    this.onCombatRecordOnly(session, packet);
  }

  private void onRequestAdditionalNpcPop(Session session, Packet packet) {
    if (!session.villageEntry() && session.stageRoom().combat().tower() != null) {
      return;
    }
    byte[] body = packet.body();
    int waveGroupIndex = body != null && body.length >= 4 ? CombatHandler.readU32Static(body, 0) : -1;
    if (waveGroupIndex < 0 || session.currentStage() == null || session.combatSector() == null) {
      return;
    }

    WaveSpawner.WaveGroup waveGroup = this.context.stageInfos().waveGroup(session.currentStage(), session.combatSector(), waveGroupIndex);
    if (waveGroup != null) {
      int ackCount = session.waveAckCount(waveGroupIndex);
      if (waveGroup.repeatCount > 0 && ackCount >= waveGroup.repeatCount) {
        return;
      }
      session.waveAckCount(waveGroupIndex, ackCount + 1);
      List<WaveSpawner.WaveNpc> spawnedPool = waveGroup.pools.isEmpty() ? List.of() : pickWavePool(waveGroup);
      int serial = session.stageRoom().combat().nextWaveSerial();
      for (WaveSpawner.WaveNpc npc : spawnedPool) {
        byte[] createPayload = WaveSpawner.buildCreateNpc(npc, serial, session.playerSerial());
        this.context.sendPacket(session, new Packet(OP_CREATE_NPC, createPayload));
        session.stageRoom().combat().noteWaveSerial(serial);
        serial = session.stageRoom().combat().nextWaveSerial();
      }
    }
    this.context.sendPacket(session, new Packet(63724, new PacketWriter().u32(waveGroupIndex).u32(0L).toByteArray()));
  }

  private static List<WaveSpawner.WaveNpc> pickWavePool(WaveSpawner.WaveGroup waveGroup) {
    if (waveGroup.pools.size() == 1) {
      return waveGroup.pools.get(0);
    }
    double totalWeight = 0.0;
    for (List<WaveSpawner.WaveNpc> pool : waveGroup.pools) {
      totalWeight += pool.isEmpty() ? 1.0 : Math.max(0.0, pool.get(0).rate);
    }
    if (totalWeight <= 0.0) {
      return waveGroup.pools.get(0);
    }
    double randomDraw = ThreadLocalRandom.current().nextDouble() * totalWeight;
    double cumulative = 0.0;
    for (List<WaveSpawner.WaveNpc> pool : waveGroup.pools) {
      cumulative += pool.isEmpty() ? 1.0 : Math.max(0.0, pool.get(0).rate);
      if (randomDraw <= cumulative) {
        return pool;
      }
    }
    return waveGroup.pools.get(waveGroup.pools.size() - 1);
  }

  private void onDestroyActors(Session session, Packet packet) {
    var combat = session.stageRoom().combat();
    int[] extraAliveSerials = combat.isBossSector(session) && combat.settlementDone() ? combat.aliveSerials() : new int[0];
    byte[] replyBody = CombatHandler.buildDestroyActorsReply(packet.body(), extraAliveSerials);
    if (extraAliveSerials.length > 0) {
      combat.markDestroyed(extraAliveSerials);
    }
    this.context.sendPacket(session, new Packet(63424, replyBody));

    boolean sectorClearedByDestroy = false;
    byte[] body = packet.body();
    int declaredCount = body != null && body.length >= 8 ? CombatHandler.readU32Static(body, 4) : 0;
    int availableSlots = body != null ? Math.max(0, (body.length - 8) / 4) : 0;
    int countToProcess = Math.min(declaredCount, availableSlots);
    for (int idx = 0; idx < countToProcess; idx++) {
      if (combat.onActorDestroyed(session, CombatHandler.readU32Static(body, 8 + idx * 4))) {
        sectorClearedByDestroy = true;
      }
    }
    this.questSync.drainDeaths(session);
    MonsterLootSync.drain(this.context, session);
    MonsterExperienceSync.drain(this.context, session);

    if (sectorClearedByDestroy && !combat.isBossSector(session) && !OFFICIAL_ONLY) {
      this.stageDungeonHandler.sendWarpGateOpen(session);
    }
    if (combat.takeSettlementRequested()) {
      this.stageDungeonHandler.sendStageClearSettlement(session);
    }
  }

  private void onProjectileHit(Session session, Packet packet) {
    CombatFeedbackSync.start(this.context, session);
    int acceptedHits = session.stageRoom().combat().onHitReport(
        session,
        packet.body(),
        (opcode, body) -> this.context.sendPacket(session, new Packet(opcode, body)));
    CombatFeedbackSync.flush(this.context, session);
    this.questSync.drainDeaths(session);
    MonsterLootSync.drain(this.context, session);
    MonsterExperienceSync.drain(this.context, session);
    if (StarterQuestSync.eligibleTransition(this.context, session)) {
      this.questSync.restore(session);
    }
    if (acceptedHits > 0
        && session.stageRoom().combat().sectorAliveCount() == 0
        && !session.stageRoom().combat().isBossSector(session)
        && !OFFICIAL_ONLY) {
      this.stageDungeonHandler.sendWarpGateOpen(session);
    }
    if (session.stageRoom().combat().towerWaveDue()) {
      for (Packet mobPacket : session.stageRoom().combat().tower().spawn(session, true)) {
        this.context.sendPacket(session, mobPacket);
      }
    }
    if (session.stageRoom().combat().takeSettlementRequested()) {
      this.stageDungeonHandler.sendStageClearSettlement(session);
    }
  }

  private void onCombatRecordOnly(Session ignoredSession, Packet ignoredPacket) {
  }
}
