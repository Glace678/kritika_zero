/* 【模块职责】在切职写事务提交后顺序清空战斗态、更新本机职业与面板缓存并向同城镇 AOI 玩家广播新外观。
 * 【上游入口与下游输出】由切职事务 tx.commit() 后调用；向本机下发 0x2465/0xFE35/0x1AA5/0x187B/0xED8C/0x221A 并向邻近 peer 广播 0xF7C0/0x1DD9/0x0F20。
 * 【线程模型与不变量】仅在事务成功提交后调用；清理 StageCombatState 时持房间锁，单 peer 广播异常隔离捕获不影响主玩家。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更帧序列或清理项后运行 L003SafeZoneAndAoiTest，核对战斗态零残留与双客户端 AOI 帧序。
 */

package org.jfzr.expansion.l003;

import java.lang.reflect.Field;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.combat.CombatModifiers;
import org.jfzr.combat.SkillBlessings;
import org.jfzr.combat.SkillCast;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.feature.SpecialAttackStateService;
import org.jfzr.feature.WearSync;
import org.jfzr.game.GameContext;
import org.jfzr.net.aoi.SpatialAoiGrid;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.protocol.ActorClassCodec;
import org.jfzr.protocol.ActorEquipmentStatusSync;
import org.jfzr.protocol.ClassPromotionSync;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.ProgressionSync;
import org.jfzr.protocol.QuickSlotBuilder;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.StageLifecycleNativeCodec;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.jfzr.session.StageRoom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L003PostCommitSync {
  private static final Logger log = LoggerFactory.getLogger(L003PostCommitSync.class);

  public static final int OP_PLAYER_INFO = 0x2465;
  public static final int OP_SKILL_LEVEL = 0x1AA5;
  public static final int OP_SKILL_RESET = 0xFE35;
  public static final int OP_QUICK_SLOT = 0x187B;
  public static final int OP_INVENTORY_UPDATE = 0xED8C;
  public static final int OP_DESTROY_ACTORS = 0xF7C0;
  public static final int OP_POSITION_SYNC = 0x0F20;

  private static final Field FIELD_BLESSINGS = declaredCombatField("blessings");
  private static final Field FIELD_CASTS = declaredCombatField("casts");
  private static final Field FIELD_SKILL_COOLDOWN_READY =
      declaredCombatField("skillCooldownReadyMs");
  private static final Field FIELD_MODIFIERS = declaredCombatField("modifiers");

  public record SyncRequest(
      String oldClass,
      String newClass,
      int oldSp,
      int newSp,
      List<String> removedSkills,
      List<String> grantedSkills,
      Map<String, Integer> grantedSkillLevels,
      List<Integer> clearedQuickSlots,
      Map<Integer, String> newQuickSlots,
      int skillTabIndex,
      byte[] consumedItemFrame,
      boolean unequippedEquipment,
      byte[] actorPayload,
      BuffTickScheduler buffScheduler,
      SpatialAoiGrid.Scenes aoi,
      VillagePositionStream villagePositions,
      long nowMs) {
    public SyncRequest {
      Objects.requireNonNull(oldClass, "oldClass");
      Objects.requireNonNull(newClass, "newClass");
      removedSkills = removedSkills == null ? List.of() : List.copyOf(removedSkills);
      grantedSkills = grantedSkills == null ? List.of() : List.copyOf(grantedSkills);
      grantedSkillLevels = normalizeGrantedSkillLevels(grantedSkills, grantedSkillLevels);
      clearedQuickSlots = clearedQuickSlots == null ? List.of() : List.copyOf(clearedQuickSlots);
      newQuickSlots = newQuickSlots == null ? Map.of() : Map.copyOf(newQuickSlots);
      consumedItemFrame = consumedItemFrame == null ? null : consumedItemFrame.clone();
      actorPayload = actorPayload == null ? null : actorPayload.clone();
      nowMs = nowMs > 0L ? nowMs : System.currentTimeMillis();
    }

    public SyncRequest(
        String oldClass, String newClass, int oldSp, int newSp,
        List<String> removedSkills, List<String> grantedSkills,
        List<Integer> clearedQuickSlots, Map<Integer, String> newQuickSlots,
        int skillTabIndex, byte[] consumedItemFrame, boolean unequippedEquipment,
        byte[] actorPayload, BuffTickScheduler buffScheduler,
        SpatialAoiGrid.Scenes aoi, VillagePositionStream villagePositions, long nowMs) {
      this(
          oldClass, newClass, oldSp, newSp, removedSkills, grantedSkills, null,
          clearedQuickSlots, newQuickSlots, skillTabIndex, consumedItemFrame,
          unequippedEquipment, actorPayload, buffScheduler, aoi, villagePositions, nowMs);
    }
  }

  public record SyncResult(
      int detachedBuffs,
      int removedFloors,
      boolean specialAttackReset,
      byte[] promotedActorPayload,
      int aoiNotifiedPeers,
      int aoiFailedPeers) {}

  private record CombatCleanupSummary(
      int detachedBuffs, int removedFloors, boolean specialAttackReset) {}

  private record AoiBroadcastSummary(int notifiedPeers, int failedPeers) {}

  private L003PostCommitSync() {}

  public static SyncResult afterCommit(
      GameContext ctx, Session clientSession, SyncRequest request) {
    Objects.requireNonNull(ctx, "ctx");
    Objects.requireNonNull(clientSession, "clientSession");
    Objects.requireNonNull(request, "request");

    int cid = clientSession.characterId();
    if (cid <= 0) {
      throw new IllegalArgumentException("Session has no bound character");
    }

    CombatCleanupSummary cleanup =
        clearCombatState(ctx, clientSession, cid, request.buffScheduler(), request.nowMs());
    byte[] promotedPayload = updateActorPayload(request);
    publishSelfFrames(ctx, clientSession, cid, request);
    refreshSelfEquipmentAndStatus(ctx, clientSession, cid);
    AoiBroadcastSummary aoiSummary =
        broadcastTownAoi(ctx, clientSession, cid, request.aoi(), request.villagePositions());

    return new SyncResult(
        cleanup.detachedBuffs(),
        cleanup.removedFloors(),
        cleanup.specialAttackReset(),
        promotedPayload,
        aoiSummary.notifiedPeers(),
        aoiSummary.failedPeers());
  }

  private static CombatCleanupSummary clearCombatState(
      GameContext ctx,
      Session clientSession,
      int characterId,
      BuffTickScheduler buffScheduler,
      long nowMs) {
    StageRoom room = clientSession.stageRoom();
    if (room != null && room.combat() != null) {
      clearStageCombatState(room.combat());
    }

    int detachedBuffs = 0;
    int removedFloors = 0;
    int playerSerial = clientSession.playerSerial();
    if (buffScheduler != null && playerSerial > 0) {
      detachedBuffs = buffScheduler.detachAll(playerSerial, true, nowMs);
      removedFloors = clearOwnerFloors(buffScheduler, playerSerial, nowMs);
    }

    Phase8GameplayRouter.clearAwakeningState(characterId);
    P12WaveStateDao stateDao =
        new P12WaveStateDao(ctx.database(), P12WaveRouter.batchEngineFor(ctx.database()));
    boolean specialAttackReset =
        SpecialAttackStateService.resetActiveSession(stateDao, characterId, nowMs);
    return new CombatCleanupSummary(detachedBuffs, removedFloors, specialAttackReset);
  }

  static void clearStageCombatState(StageCombatState combat) {
    synchronized (combat) {
      try {
        SkillBlessings blessings = (SkillBlessings) FIELD_BLESSINGS.get(combat);
        if (blessings != null) {
          blessings.clear();
        }
        SkillCast casts = (SkillCast) FIELD_CASTS.get(combat);
        if (casts != null) {
          casts.reset();
        }
        Map<?, ?> cooldowns = (Map<?, ?>) FIELD_SKILL_COOLDOWN_READY.get(combat);
        if (cooldowns != null) {
          cooldowns.clear();
        }
        CombatModifiers modifiers = (CombatModifiers) FIELD_MODIFIERS.get(combat);
        if (modifiers != null) {
          modifiers.clear();
        }
      } catch (IllegalAccessException ex) {
        throw new IllegalStateException("清理 StageCombatState 战斗态失败", ex);
      }
    }
  }

  private static int clearOwnerFloors(
      BuffTickScheduler buffScheduler, int ownerSerial, long nowMs) {
    int removed = 0;
    for (BuffTickScheduler.FloorEffect floor : buffScheduler.activeFloors(nowMs)) {
      if (floor.ownerSerial() == ownerSerial) {
        buffScheduler.removeFloor(ownerSerial, floor.floorSerial());
        removed++;
      }
    }
    return removed;
  }

  private static byte[] updateActorPayload(SyncRequest request) {
    if (request.actorPayload() == null) {
      return null;
    }
    return ActorClassCodec.promotedClass(
        request.actorPayload(), request.oldClass(), request.newClass());
  }

  private static void publishSelfFrames(
      GameContext ctx, Session clientSession, int cid, SyncRequest request) {
    CharacterDao.Character character = ctx.characters().findById((long) cid);
    if (character == null) {
      return;
    }

    ctx.sendRaw(
        clientSession,
        new Packet(
            OP_PLAYER_INFO,
            ClassPromotionSync.classChanged(
                character.name(), request.oldClass(), request.newClass())));
    ctx.sendRaw(
        clientSession,
        new Packet(
            OP_PLAYER_INFO,
            ProgressionSync.playerInfo(
                character.name(), 2, request.newSp(), request.oldSp(), 0)));

    publishSkillAndQuickSlotFrames(ctx, clientSession, cid, request);

    if (request.consumedItemFrame() != null) {
      ctx.sendPacket(clientSession, new Packet(OP_INVENTORY_UPDATE, request.consumedItemFrame()));
    }
    if (request.unequippedEquipment()) {
      WearSync.publish(ctx, clientSession);
    }
  }

  private static void publishSkillAndQuickSlotFrames(
      GameContext ctx, Session clientSession, int cid, SyncRequest request) {
    int playerSerial = clientSession.playerSerial();
    if (playerSerial != 0) {
      ctx.sendPacket(
          clientSession,
          new Packet(
              OP_SKILL_RESET,
              new PacketWriter()
                  .u32(0)
                  .u32(0)
                  .u32(Integer.toUnsignedLong(playerSerial))
                  .toByteArray()));
      for (String removed : request.removedSkills()) {
        byte[] body =
            ClassPromotionSync.skillLevel(
                ctx.database(), cid, removed, 0, playerSerial, request.skillTabIndex());
        ctx.sendPacket(clientSession, new Packet(OP_SKILL_LEVEL, body));
      }
      for (Map.Entry<String, Integer> granted : request.grantedSkillLevels().entrySet()) {
        byte[] body =
            ClassPromotionSync.skillLevel(
                ctx.database(),
                cid,
                granted.getKey(),
                granted.getValue(),
                playerSerial,
                request.skillTabIndex());
        ctx.sendPacket(clientSession, new Packet(OP_SKILL_LEVEL, body));
      }
    }
    for (int slot : request.clearedQuickSlots()) {
      ctx.sendPacket(
          clientSession, new Packet(OP_QUICK_SLOT, QuickSlotBuilder.build(slot, "SKILL", null)));
    }
    for (Map.Entry<Integer, String> entry : request.newQuickSlots().entrySet()) {
      ctx.sendPacket(
          clientSession,
          new Packet(
              OP_QUICK_SLOT, QuickSlotBuilder.build(entry.getKey(), "SKILL", entry.getValue())));
    }
  }

  private static void refreshSelfEquipmentAndStatus(
      GameContext ctx, Session clientSession, int cid) {
    clientSession.equipmentSnapshot(ctx.equipment().snapshot(cid));
    clientSession.actorStatusPublishedRevision(null);
    ActorEquipmentStatusSync.publish(ctx, clientSession);
  }

  private static AoiBroadcastSummary broadcastTownAoi(
      GameContext ctx,
      Session clientSession,
      int cid,
      SpatialAoiGrid.Scenes aoi,
      VillagePositionStream villagePositions) {
    RoleBusinessFrames.Scene scene = clientSession.sceneIdentity();
    float[] position = clientSession.scenePosition();
    float[] direction = clientSession.sceneDirection();
    if (!clientSession.villageEntry()
        || scene == null
        || position == null
        || direction == null
        || scene.actorSerial() != clientSession.playerSerial()) {
      return new AoiBroadcastSummary(0, 0);
    }

    CharacterDao.Character character = ctx.characters().findById((long) cid);
    if (character == null) {
      return new AoiBroadcastSummary(0, 0);
    }

    RoleBusinessFrames.Scene currentScene = sceneAt(scene, position, direction);
    RoleBusinessFrames frames = new RoleBusinessFrames(ctx);
    RoleBusinessFrames.Snapshot snapshot =
        frames.snapshot(clientSession.account(), character, clientSession.villageEntry());
    Packet destroyPacket =
        new Packet(OP_DESTROY_ACTORS, StageCombatState.buildDestroyActorsFrame(scene.actorSerial()));
    Packet createPacket = frames.otherPlayer(snapshot, currentScene);
    Packet positionPacket =
        new Packet(
            OP_POSITION_SYNC,
            StageLifecycleNativeCodec.encode(
                OP_POSITION_SYNC,
                Map.of(
                    "Positions",
                    List.of(VillagePositionStream.entry(scene.actorSerial(), position, direction)))));

    return sendToCandidates(
        ctx,
        clientSession,
        aoi,
        villagePositions,
        currentScene,
        position,
        direction,
        destroyPacket,
        createPacket,
        positionPacket);
  }

  private static AoiBroadcastSummary sendToCandidates(
      GameContext ctx,
      Session actorSession,
      SpatialAoiGrid.Scenes aoi,
      VillagePositionStream villagePositions,
      RoleBusinessFrames.Scene currentScene,
      float[] position,
      float[] direction,
      Packet destroyPacket,
      Packet createPacket,
      Packet positionPacket) {
    SessionManager sessions = ctx.sessions();
    Collection<Session> candidates =
        aoi == null ? sessions.byStage(Stage.GAME) : aoi.candidates(actorSession, sessions);
    int notified = 0;
    int failed = 0;
    for (Session peer : candidates) {
      if (!isVisibleTownPeer(actorSession, peer)) {
        continue;
      }
      try {
        ctx.sendPacket(peer, destroyPacket);
        ctx.sendPacket(peer, createPacket);
        ctx.sendPacket(peer, positionPacket);
        if (villagePositions != null) {
          villagePositions.introduced(peer, actorSession, currentScene, position, direction);
        }
        notified++;
      } catch (RuntimeException ex) {
        failed++;
        log.warn(
            "[L003-AOI] 向邻近会话 peer={} 广播切职外观失败，已隔离忽略: {}",
            peer.id(),
            ex.getMessage());
      }
    }
    return new AoiBroadcastSummary(notified, failed);
  }

  private static boolean isVisibleTownPeer(Session actor, Session peer) {
    return peer != null
        && peer != actor
        && peer.channel() != null
        && peer.channel().isActive()
        && peer.stage() == Stage.GAME
        && peer.identityFrameSent()
        && peer.characterId() > 0
        && peer.villageEntry()
        && Objects.equals(peer.currentStage(), actor.currentStage())
        && Objects.equals(peer.combatSector(), actor.combatSector());
  }

  private static RoleBusinessFrames.Scene sceneAt(
      RoleBusinessFrames.Scene scene, float[] position, float[] direction) {
    return new RoleBusinessFrames.Scene(
        scene.actorSerial(),
        scene.objectType(),
        scene.collisionGroup(),
        scene.team(),
        position[0],
        position[1],
        position[2],
        direction[0],
        direction[1],
        direction[2],
        scene.sx(),
        scene.sy(),
        scene.sz(),
        scene.randomSeed(),
        scene.stageMaster(),
        scene.village());
  }

  private static Map<String, Integer> normalizeGrantedSkillLevels(
      List<String> grantedSkills, Map<String, Integer> explicitLevels) {
    var normalized = new LinkedHashMap<String, Integer>();
    if (explicitLevels != null) {
      for (Map.Entry<String, Integer> entry : explicitLevels.entrySet()) {
        String skillId = entry.getKey();
        Integer level = entry.getValue();
        if (skillId == null || skillId.isBlank() || level == null || level <= 0) {
          throw new IllegalArgumentException("Invalid granted skill level entry: " + skillId);
        }
        normalized.put(skillId, level);
      }
    }
    for (String skillId : grantedSkills) {
      if (skillId != null && !skillId.isBlank()) {
        normalized.putIfAbsent(skillId, 1);
      }
    }
    return Collections.unmodifiableMap(normalized);
  }

  private static Field declaredCombatField(String name) {
    try {
      Field field = StageCombatState.class.getDeclaredField(name);
      field.setAccessible(true);
      return field;
    } catch (NoSuchFieldException ex) {
      throw new ExceptionInInitializerError(ex);
    }
  }
}
