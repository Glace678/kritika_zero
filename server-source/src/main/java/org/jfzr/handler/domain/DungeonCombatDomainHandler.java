package org.jfzr.handler.domain;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.combat.CombatFeedbackSync;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.game.GameContext;
import org.jfzr.game.MonsterExperienceSync;
import org.jfzr.game.MonsterLootSync;
import org.jfzr.handler.OpcodeDispatcher;
import org.jfzr.protocol.CombatHandler;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.PromotionTrialSync;
import org.jfzr.protocol.StatusBundleCodec;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 副本实时战斗、投射物命中、怪物销毁、附加波次刷新、技能耗蓝、拾取与爬塔增益领域处理器。
 */
public final class DungeonCombatDomainHandler {
  private static final Logger log = LoggerFactory.getLogger(DungeonCombatDomainHandler.class);
  private static final int OP_CHANGE_STATUS = 2522;
  private static final int OP_COMBAT_MISC_5827 = 5827;
  private static final int OP_PROMOTION_TRIAL_NPC = 15289;
  private static final int OP_SKILL_ACTION_SYNC = 16108;
  private static final int OP_REQUEST_ADDITIONAL_NPC_POP = 22987;
  private static final int OP_START_STATUS_DELTA = 29041;
  private static final int OP_PICKUP_LOOT = 33371;
  private static final int OP_TOWER_RANDOM_BUFF = 33474;
  private static final int OP_DESTROY_ACTORS = 35926;
  private static final int OP_REQUEST_PROJECTILE_HIT = 42680;
  private static final int OP_USE_SKILL = 43422;
  private static final int OP_PRESENTATION_49002 = 49002;
  private static final int F_STATUS_BUNDLE = 8730;
  private static final int F_CREATE_NPC = 27988;
  private static final int F_DESTROY_ACTORS_ACK = 63424;
  private static final int F_ADDITIONAL_POP_ACK = 63724;
  private static final boolean OFFICIAL_ONLY =
      Boolean.parseBoolean(System.getProperty("jfzr.officialOnly", "false"));

  private final GameContext ctx;
  private final DomainPacketSupport support;
  private final StageSectorReturnHandler sectorReturnHandler;

  public DungeonCombatDomainHandler(
      DomainPacketSupport support, StageSectorReturnHandler sectorReturnHandler) {
    this.support = Objects.requireNonNull(support, "support");
    this.ctx = support.context();
    this.sectorReturnHandler = Objects.requireNonNull(sectorReturnHandler, "sectorReturnHandler");
  }

  /** 注册副本战斗与波次相关操作码。 */
  public void registerRoutes(OpcodeDispatcher.Builder builder) {
    builder
        .route(OP_REQUEST_PROJECTILE_HIT, this::onProjectileHit)
        .route(OP_DESTROY_ACTORS, this::onDestroyActors)
        .route(OP_REQUEST_ADDITIONAL_NPC_POP, this::onRequestAdditionalNpcPop)
        .route(OP_USE_SKILL, this::onUseSkill)
        .route(OP_TOWER_RANDOM_BUFF, (session, packet) -> session.stageRoom().combat().claimTowerBuff(packet.body()))
        .route(OP_PICKUP_LOOT, (session, packet) -> MonsterLootSync.pickup(this.ctx, session, packet.body()))
        .route(OP_PROMOTION_TRIAL_NPC, (session, packet) -> PromotionTrialSync.createNpc(this.ctx, session, packet.body()))
        .route(OP_COMBAT_MISC_5827, this::onCombatOrFeature5827)
        .routes(this::onCombatRecordOnly, OP_CHANGE_STATUS, OP_START_STATUS_DELTA, OP_SKILL_ACTION_SYNC, OP_PRESENTATION_49002);
  }

  private void onUseSkill(Session session, Packet packet) {
    if (session.stageRoom().combat().useSkill(session, packet.body())) {
      this.ctx.sendPacket(
          session,
          new Packet(F_STATUS_BUNDLE, StatusBundleCodec.build(session.playerSerial(), Map.of("Mp", session.combatPlayerMp()))));
    }
  }

  private void onCombatOrFeature5827(Session session, Packet packet) {
    if (!this.support.features().onUplink(session, packet)) {
      this.onCombatRecordOnly(session, packet);
    }
  }

  private void onCombatRecordOnly(Session session, Packet packet) {
    log.info("[combat] 0x{} 上报 len={}（仅记录）", Integer.toHexString(packet.opcode()).toUpperCase(), packet.bodyLength());
  }

  private void onProjectileHit(Session session, Packet packet) {
    CombatFeedbackSync.start(this.ctx, session);
    int hitCount =
        session
            .stageRoom()
            .combat()
            .onHitReport(session, packet.body(), (op, body) -> this.ctx.sendPacket(session, new Packet(op, body)));
    CombatFeedbackSync.flush(this.ctx, session);
    this.support.questSync().drainDeaths(session);
    MonsterLootSync.drain(this.ctx, session);
    MonsterExperienceSync.drain(this.ctx, session);
    session.combatHits(session.combatHits() + hitCount);
    log.info("[combat] 0xA6B8 命中上报 len={} → 下发 0xE776 {} 次（累计 {}）",
        packet.bodyLength(), hitCount, session.combatHits());
    if (session.monsterDeathOpenedDoor()) {
      session.monsterDeathOpenedDoor(false);
      this.sectorReturnHandler.sendWarpGateOpen(session, "0xE776 HP归零");
    }
    if (session.stageRoom().combat().towerWaveDue()) {
      for (Packet mob : session.stageRoom().combat().tower().spawn(session, true)) {
        this.ctx.sendPacket(session, mob);
      }
    }
    this.sectorReturnHandler.sendStageClearSettlement(session);
  }

  private void onDestroyActors(Session session, Packet packet) {
    int[] extraAlive =
        session.stageRoom().combat().isBossSector(session) && session.stageRoom().combat().settlementDone()
            ? session.stageRoom().combat().aliveSerials()
            : new int[0];
    byte[] replyBody = CombatHandler.buildDestroyActorsReply(packet.body(), extraAlive);
    if (extraAlive.length > 0) {
      session.stageRoom().combat().markDestroyed(extraAlive);
      log.info("[Game]   ★领主区剩余小怪 {} 只已并入 BOSS 销毁应答：{}", extraAlive.length, Arrays.toString(extraAlive));
    }
    if (OFFICIAL_ONLY) {
      if (replyBody != null) {
        log.info("[combat] （Phase 1：跳过自加帧 0xF7C0 DestroyActors 应答 {}B）", replyBody.length);
      }
    } else if (replyBody != null) {
      this.ctx.sendPacket(session, new Packet(F_DESTROY_ACTORS_ACK, replyBody));
    }

    boolean openedDoor = false;
    byte[] body = packet.body();
    int declared = body != null && body.length >= 12 ? CombatHandler.readU32Static(body, 4) : 0;
    int maxSlots = body != null ? Math.max(0, (body.length - 8 - 8 - 3) / 4) : 0;
    for (int i = 0; i < Math.min(declared, maxSlots); i++) {
      if (session.stageRoom().combat().onActorDestroyed(session, CombatHandler.readU32Static(body, 8 + i * 4))) {
        openedDoor = true;
      }
    }

    this.support.questSync().drainDeaths(session);
    MonsterLootSync.drain(this.ctx, session);
    MonsterExperienceSync.drain(this.ctx, session);
    if (session.monsterDeathOpenedDoor()) {
      session.monsterDeathOpenedDoor(false);
      openedDoor = true;
    }

    if (openedDoor) {
      if (session.stageRoom().combat().isBossSector(session)) {
        log.info("[combat] ★领主区清场 ⇒ 不发送回退门；下发结算（0xBA2A）");
      } else if (OFFICIAL_ONLY) {
        log.info("[combat] （Phase 1：跳过自加帧 0x3D5E SectorClear + 0x43D1 EnableWarpGate）");
      } else {
        this.sectorReturnHandler.sendWarpGateOpen(session, "0x8C56");
      }
    }
    this.sectorReturnHandler.sendStageClearSettlement(session);
  }

  private void onRequestAdditionalNpcPop(Session session, Packet packet) {
    if (!session.villageEntry() && session.stageRoom().combat().tower() != null) {
      return;
    }
    byte[] body = packet.body();
    int groupIndex = body != null && body.length >= 4 ? CombatHandler.readU32Static(body, 0) : -1;
    int infoIndex = body != null && body.length >= 8 ? CombatHandler.readU32Static(body, 4) : -1;
    log.info("[Game] ★RequestAdditionalNpcPop(0x59CB) 组={} InfoIndex={} len={}", groupIndex, infoIndex, packet.bodyLength());
    String stageId = session.currentStage();
    if (stageId == null || stageId.isBlank()) {
      CharacterDao.Character ch = this.support.charOf(session);
      stageId = ch == null ? null : this.ctx.defaultStageOf(ch.classId());
    }
    if (stageId == null || stageId.isBlank()) {
      throw new IllegalStateException("Missing current stage");
    }
    String sectorId = session.combatSector();
    if (sectorId == null || sectorId.isBlank()) {
      sectorId = this.ctx.stageInfos().startingSector(stageId);
    }

    WaveSpawner.WaveGroup group = this.ctx.stageInfos().waveGroup(stageId, sectorId, groupIndex);
    if (group == null) {
      log.warn("[Game]   波次组{} 在 {} / {} 的 XML 中不存在，仅回执", groupIndex, stageId, sectorId);
    } else {
      List<WaveSpawner.WaveNpc> selectedPool;
      if (!group.hasWeights()) {
        selectedPool = group.pools.get(0);
      } else {
        double roll = ThreadLocalRandom.current().nextDouble();
        double cumulative = 0.0;
        int picked = group.pools.size() - 1;
        for (int i = 0; i < group.pools.size(); i++) {
          cumulative += group.pools.get(i).get(0).rate;
          if (roll < cumulative) {
            picked = i;
            break;
          }
        }
        selectedPool = group.pools.get(picked);
      }
      int serial = session.stageRoom().combat().nextWaveSerial();
      int spawned = 0;
      for (WaveSpawner.WaveNpc npc : selectedPool) {
        byte[] npcBody = WaveSpawner.buildCreateNpc(npc, serial, session.stageRoom().combat().playerSerial());
        this.ctx.sendPacket(session, new Packet(F_CREATE_NPC, npcBody));
        session.stageRoom().combat().noteWaveSerial(serial);
        serial = session.stageRoom().combat().nextWaveSerial();
        spawned++;
      }
      log.info("[Game]   组{} 已下发 {} 个 0x6D54 CreateNpc", groupIndex, spawned);
    }

    boolean isFinalRound = true;
    if (group != null && group.repeatCount > 1) {
      int ackCount = session.waveAckCount(groupIndex) + 1;
      session.waveAckCount(groupIndex, ackCount);
      if (ackCount < group.repeatCount) {
        isFinalRound = false;
      }
    }
    PacketWriter ack = new PacketWriter();
    ack.u32((long) groupIndex & 0xFFFFFFFFL);
    ack.u32(isFinalRound ? 1L : 0L);
    this.ctx.sendPacket(session, new Packet(F_ADDITIONAL_POP_ACK, ack.toByteArray()));
  }
}
