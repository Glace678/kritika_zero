package org.jfzr.handler.domain;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import org.jfzr.combat.ChaosTower;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.game.GameContext;
import org.jfzr.game.MonsterLootSync;
import org.jfzr.game.StageBusinessFrames;
import org.jfzr.handler.OpcodeDispatcher;
import org.jfzr.protocol.EquipmentBuilder;
import org.jfzr.protocol.GameBatch;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.ServerFrameCatalog;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 场景加载进度（0x0B0C）、演员与 NPC 装配（0xFE97）及全量加载完成（0x8D5C/0x9033）领域处理器。
 */
public final class StageLoadingDomainHandler {
  private static final Logger log = LoggerFactory.getLogger(StageLoadingDomainHandler.class);
  private static final int OP_SYNC_PROGRESS = 2828;
  private static final int OP_STAGE_LOAD_REQUEST = 65175;
  private static final int OP_STAGE_LOAD_REPORT = 36188;
  private static final int OP_ACTORS_LOADED = 36915;
  private static final int F_SYNC_PROGRESS = 4456;
  private static final int F_ALL_LOAD_END = 5623;
  private static final int F_VILLAGE_LOAD_END = 12378;
  private static final long ALL_LOAD_END_DELAY_MS = 50L;

  private final GameContext ctx;
  private final DomainPacketSupport support;
  private final StageSceneIdentityPublisher identityPublisher;
  private final StageSectorReturnHandler sectorReturnHandler;

  public StageLoadingDomainHandler(
      DomainPacketSupport support,
      StageSceneIdentityPublisher identityPublisher,
      StageSectorReturnHandler sectorReturnHandler) {
    this.support = Objects.requireNonNull(support, "support");
    this.ctx = support.context();
    this.identityPublisher = Objects.requireNonNull(identityPublisher, "identityPublisher");
    this.sectorReturnHandler = Objects.requireNonNull(sectorReturnHandler, "sectorReturnHandler");
  }

  /** 注册加载同步与场景完成阶段操作码。 */
  public void registerRoutes(OpcodeDispatcher.Builder builder) {
    builder
        .route(OP_SYNC_PROGRESS, this::onSyncProgress)
        .route(OP_STAGE_LOAD_REQUEST, this::onStageLoadRequest)
        .routes(this::onStageLoaded, OP_STAGE_LOAD_REPORT, OP_ACTORS_LOADED);
  }

  private boolean sendTutorialASegment(Session session) {
    if (session.tutorialASent()) {
      return false;
    }
    session.tutorialASent(true);
    CharacterDao.Character character = this.support.charOf(session);
    this.identityPublisher.sendIdentityFrame(session, character);
    StageBusinessFrames businessFrames = new StageBusinessFrames(this.ctx);
    ChaosTower tower = session.stageRoom().combat().tower();
    if (tower != null) {
      for (Packet npc : tower.spawn(session, false)) {
        this.ctx.sendPacket(session, npc);
      }
      this.ctx.sendPacket(session, businessFrames.loadEnd(session));
      this.support.sendSetEquipment(session, character, "tower equipment");
      return true;
    }

    boolean baseSent = false;
    boolean fixedSent = false;
    boolean questSent = false;
    boolean loadEndSent = false;
    int npcCount = 0;

    for (int frameIndex : this.support.stageSegment(session, "actor")) {
      int opcode = ServerFrameCatalog.opcodeAt(frameIndex);
      if (opcode == 38903 || opcode == 56143 || opcode == 5389) {
        if (!questSent && !session.combatBossSector()) {
          for (Packet q : businessFrames.questTail(session)) {
            this.ctx.sendPacket(session, q);
          }
        }
        questSent = true;
      } else if (opcode == 27988) {
        if (!fixedSent) {
          for (Packet fixed : businessFrames.fixedNpcs(session)) {
            this.ctx.sendPacket(session, fixed);
            npcCount++;
          }
          fixedSent = true;
        }
      } else if (opcode == 63236) {
        if (!baseSent) {
          for (Packet base : businessFrames.baseNpcs(session)) {
            this.ctx.sendPacket(session, base);
            npcCount++;
          }
          baseSent = true;
        }
      } else if (opcode == 40805) {
        if (!fixedSent) {
          for (Packet fixed : businessFrames.fixedNpcs(session)) {
            this.ctx.sendPacket(session, fixed);
            npcCount++;
          }
          fixedSent = true;
        }
        if (!baseSent) {
          for (Packet base : businessFrames.baseNpcs(session)) {
            this.ctx.sendPacket(session, base);
            npcCount++;
          }
          baseSent = true;
        }
        this.ctx.sendPacket(session, businessFrames.loadEnd(session));
        loadEndSent = true;
      } else {
        this.support.sendBusinessReference(session, frameIndex);
      }
    }

    if (!questSent && !session.combatBossSector()) {
      for (Packet q : businessFrames.questTail(session)) {
        this.ctx.sendPacket(session, q);
      }
    }
    if (!fixedSent) {
      for (Packet fixed : businessFrames.fixedNpcs(session)) {
        this.ctx.sendPacket(session, fixed);
        npcCount++;
      }
    }
    if (!baseSent) {
      for (Packet base : businessFrames.baseNpcs(session)) {
        this.ctx.sendPacket(session, base);
        npcCount++;
      }
    }
    if (!loadEndSent) {
      this.ctx.sendPacket(session, businessFrames.loadEnd(session));
    }

    this.support.sendSetEquipment(session, character, "stage actor equipment");
    log.info("[Game] stage actor business packets: stage={} sector={} NPCs={}",
        session.currentStage(), session.combatSector(), npcCount);
    return true;
  }

  private void onStageLoadRequest(Session session, Packet packet) {
    log.info("[Game] ★StageLoadRequest(0xFE97) 收到 → 回进图加载段");
    session.gate().close(session, (s, op, body) -> this.ctx.sendRaw(s, new Packet(op, body)), "0xFE97 LoadEnd");
    boolean sentSectorTail = false;
    int[] tail = session.pendingSectorTail();
    if (tail != null && tail.length >= 6) {
      session.pendingSectorTail(null);
      int count = 0;
      if (tail[4] == 1) {
        count += this.sendSynthesizedSpawns(session);
      }
      StageBusinessFrames businessFrames = new StageBusinessFrames(this.ctx);
      List<Packet> fixedList =
          session.stageRoom().combat().tower() == null ? businessFrames.fixedNpcs(session) : List.of();
      for (Packet fixed : fixedList) {
        this.ctx.sendPacket(session, fixed);
        count++;
      }
      if (session.stageRoom().combat().tower() == null && !session.combatBossSector()) {
        for (Packet q : businessFrames.questTail(session)) {
          this.ctx.sendPacket(session, q);
          count++;
        }
      }
      log.info("[Game]   ★换区尾帧 #{}-#{} + #{}-#{} 已发 {} 帧", tail[0], tail[1], tail[2], tail[3], count);
      sentSectorTail = true;
      String reopenGate = session.pendingReopenGate();
      if (reopenGate != null && !reopenGate.isBlank() && reopenGate.equals(session.combatSector())) {
        session.pendingReopenGate(null);
        this.sectorReturnHandler.sendWarpGateOpen(session, "返回已清扇区 " + reopenGate);
      }
    }

    byte[] loadEndBody = session.pendingLoadEndBody();
    if (loadEndBody != null) {
      session.pendingLoadEndBody(null);
      long delayMs = Long.getLong("jfzr.changeSectorLoadEndDelayMs", 35L);
      session
          .channel()
          .eventLoop()
          .schedule(
              () -> {
                if (session.channel().isActive()) {
                  this.ctx.sendPacket(session, new Packet(31622, loadEndBody));
                  log.info("[Game]   ★已下发 0x7B86 ChangeSectorLoadEnd（延迟 {}ms）len={}", delayMs, loadEndBody.length);
                  session.changeSectorLoadEndSent(true);
                }
              },
              delayMs,
              TimeUnit.MILLISECONDS);
    }

    CharacterDao.Character character =
        session.characterId() > 0 ? this.ctx.characters().findById((long) session.characterId()) : null;
    if (session.villageEntry()) {
      if (!session.villageASent()) {
        session.villageASent(true);
        StageBusinessFrames businessFrames = new StageBusinessFrames(this.ctx);
        this.ctx.sendPacket(session, businessFrames.clock());
        for (Packet q : businessFrames.questTail(session)) {
          this.ctx.sendPacket(session, q);
        }
        this.identityPublisher.sendIdentityFrame(session, character);
        this.support.sendSetEquipment(session, character, "village actor equipment");
        if (character != null) {
          session.equipmentSnapshot(this.ctx.equipment().snapshot(character.id()));
          this.ctx.sendPacket(
              session, new Packet(56648, EquipmentBuilder.build(session.account(), character.name(), session.equipmentSnapshot())));
        }
        this.identityPublisher.sendActualOtherPlayers(session);
        log.info("[Game] village actor business state created");
      }
    } else {
      int round = session.nextLoadRound();
      if (round == 1) {
        boolean sent = this.sendTutorialASegment(session);
        log.info("[Game]   ★轮1（首个 0xFE97=92%）⇒ 教程关进图段下发={}", sent);
      } else if (round == 2) {
        if (sentSectorTail) {
          log.info("[Game]   ★轮{}（ChangeSector 重爬）⇒ 尾帧已由 pendingSectorTail 发过，跳过", round);
        } else {
          log.info("[Game] repeated LoadEnd without a pending target does not resurrect an earlier sector (round={})", round);
        }
      } else {
        log.warn("[Game]   ★轮{}：客户端重复 0xFE97，本端不再下发任何段", round);
      }
    }
  }

  private void onStageLoaded(Session session, Packet packet) {
    if (session.combatSector() == null) {
      session.stageRoom().combat().setCurrentSector(session, this.ctx.stageInfos().startingSector(session.currentStage()));
    }
    log.info("[Game] ★StageLoaded(0x{}) 收到 → 回后续段", Integer.toHexString(packet.opcode()).toUpperCase());
    if (!session.availableAllScanned()) {
      session.availableAllScanned(true);
      this.support.registerAvailableQuests(session, true);
      this.support.acceptFirstMainQuestIfNeeded(session);
    } else {
      this.support.registerAvailableQuests(session, false);
    }

    session.gate().close(session, (s, op, body) -> this.ctx.sendRaw(s, new Packet(op, body)), "0x9033 ActorsLoaded");
    boolean hadPendingSector = session.pendingSectorName() != null;
    if (hadPendingSector) {
      this.support.sendSectorFrames(session, "post");
      session.pendingSectorName(null);
    }

    byte[] loadEndBody = session.pendingLoadEndBody();
    if (loadEndBody != null) {
      session.pendingLoadEndBody(null);
      if (!session.changeSectorLoadEndSent()) {
        long delayMs = Long.getLong("jfzr.changeSectorLoadEndDelayMs", 35L);
        session
            .channel()
            .eventLoop()
            .schedule(
                () -> {
                  if (session.channel().isActive()) {
                    this.ctx.sendPacket(session, new Packet(31622, loadEndBody));
                    session.changeSectorLoadEndSent(true);
                  }
                },
                delayMs,
                TimeUnit.MILLISECONDS);
      }
    }

    if (session.villageEntry()) {
      if (!session.villageCSent()) {
        session.villageCSent(true);
        int npcCount = 0;
        try (var batch = this.ctx.writeBatch(session)) {
          for (Packet fixed : new StageBusinessFrames(this.ctx).fixedNpcs(session)) {
            this.ctx.sendPacket(session, fixed);
            npcCount++;
          }
          this.ctx.sendPacket(session, new Packet(F_VILLAGE_LOAD_END, new byte[0]));
          ServerFrameCatalog villageCatalog = new ServerFrameCatalog(this.ctx);
          for (int idx = 653; idx <= 738; idx++) {
            int op = ServerFrameCatalog.opcodeAt(idx);
            if (op != 27988 && op != 24299 && op != 3872) {
              GameBatch.Frame refFrame = villageCatalog.frame(session, idx);
              if (refFrame != null) {
                this.support.sendCapturedPacket(session, new Packet(refFrame.opcode(), refFrame.body()));
              }
            }
          }
        }
        log.info("[Game]   已回【村庄 C 段】{} 帧", npcCount);
      }
    } else {
      if (!session.round1TailSent() && !hadPendingSector) {
        session.round1TailSent(true);
        this.support.questSync().recordEntry(session);
        this.support.sendStageFrames(session, "entry_post");
      }
      session
          .channel()
          .eventLoop()
          .schedule(
              () -> {
                if (session.channel().isActive()) {
                  byte[] allLoadEnd = buildAllLoadEndBody();
                  this.ctx.sendPacket(session, new Packet(F_ALL_LOAD_END, allLoadEnd));
                  MonsterLootSync.restore(this.ctx, session);
                }
              },
              ALL_LOAD_END_DELAY_MS,
              TimeUnit.MILLISECONDS);
      if (!session.postEnterSent()) {
        session.postEnterSent(true);
        String expectedStage = session.currentStage();
        String expectedSector = session.combatSector();
        session
            .channel()
            .eventLoop()
            .schedule(
                () -> {
                  if (session.channel().isActive()
                      && Objects.equals(expectedStage, session.currentStage())
                      && Objects.equals(expectedSector, session.combatSector())) {
                    this.support.sendStageFrames(session, "entry_delayed");
                  }
                },
                2000L,
                TimeUnit.MILLISECONDS);
      }
    }
    this.support.questSync().restore(session);
  }

  private void onSyncProgress(Session session, Packet packet) {
    byte[] body = packet.body();
    int reported = body != null && body.length >= 4 ? DomainPacketSupport.readU32(body, 0) : 0;
    int progress = reported >= 92 ? 100 : reported;
    String playerName = this.support.currentName(session);
    if (playerName == null || playerName.isEmpty()) {
      playerName = session.account();
    }
    byte[] reply = RoleListBuilder.buildSyncProgress(playerName, progress);
    this.ctx.sendPacket(session, new Packet(F_SYNC_PROGRESS, reply));
    log.info("[Game] ★SyncProgress(0x0B0C) 上报={} → 回 0x1168 value={} PlayerId='{}'", reported, progress, playerName);
  }

  private int sendSynthesizedSpawns(Session session) {
    int count = 0;
    ChaosTower tower = session.stageRoom().combat().tower();
    List<Packet> spawns =
        tower != null ? tower.spawn(session, false) : new StageBusinessFrames(this.ctx).baseNpcs(session);
    for (Packet pkt : spawns) {
      this.ctx.sendPacket(session, pkt);
      count++;
    }
    return count;
  }

  private static byte[] buildAllLoadEndBody() {
    byte[] body = new byte[14];
    int ts = (int) (System.currentTimeMillis() & 0xFFFFFFFFL);
    body[0] = (byte) (ts & 0xFF);
    body[1] = (byte) ((ts >>> 8) & 0xFF);
    body[2] = (byte) ((ts >>> 16) & 0xFF);
    body[3] = (byte) ((ts >>> 24) & 0xFF);
    return body;
  }
}
