package org.jfzr.handler.domain;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.FeatureConfig;
import org.jfzr.feature.GoldSender;
import org.jfzr.game.GameContext;
import org.jfzr.game.StageBusinessFrames;
import org.jfzr.game.VillageReturnSync;
import org.jfzr.protocol.NativeScalarCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.StageLifecycleNativeCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 场景玩家身份帧（{@code 0x1DD9 / 7641}）、进村/进关放行、金币与复活石登录发放及同屏玩家同步发布器。
 */
public final class StageSceneIdentityPublisher {
  private static final Logger log = LoggerFactory.getLogger(StageSceneIdentityPublisher.class);
  private static final int F_CREATE_PLAYER_ACTOR = 7641;
  private static final int F_OTHER_PLAYER_POSITIONS = 3872;
  private static final int DEFAULT_PLAYER_SERIAL = 494673;

  private final GameContext ctx;
  private final DomainPacketSupport support;

  public StageSceneIdentityPublisher(DomainPacketSupport support) {
    this.support = Objects.requireNonNull(support, "support");
    this.ctx = support.context();
  }

  /** 放行挂起的 #151 {@code JoinVillage} 帧并在成功发送后清理挂起标记与恢复背包。 */
  public void sendEnter151IfPending(Session session) {
    if (!session.enter151Pending()) {
      return;
    }
    CharacterDao.Character character =
        session.characterId() > 0 ? this.ctx.characters().findById((long) session.characterId()) : null;
    DomainPacketSupport.EntryRoute route = this.support.resolveEntryRoute(character);
    String stageId = route.stage();
    String sectorId = route.sector();
    session.villageEntry(route.village());
    if (character != null && route.village() && stageId != null && !stageId.isBlank()) {
      try {
        this.ctx.progress().recordVillageEnter(character.id(), stageId);
        log.info("[Game]   登录已确认所在城镇：char={} village={}", character.id(), stageId);
      } catch (RuntimeException ex) {
        log.warn("[Game]   登录写城镇失败: {}", ex.getMessage());
      }
    }
    Packet joinPacket =
        new StageBusinessFrames(this.ctx).joinVillage(session, stageId, sectorId, !route.village(), false, false);
    this.ctx.sendPacket(session, joinPacket);
    // Only clear enter151Pending AFTER sendPacket succeeds (main PR #10 fix 1584f32).
    session.enter151Pending(false);
    log.info("[Game] released business JoinVillage stage={} sector={} firstPlay={}", stageId, sectorId, !route.village());
    this.support.restoreInventoryAfterEntry(session);
  }

  /** 解析当前角色或房间起始出生坐标。 */
  public float[] stageStartPosition(CharacterDao.Character character, Session session) {
    if (session != null && !session.villageEntry() && session.stageRoom().combat().tower() != null) {
      return session.stageRoom().combat().tower().center();
    }
    try {
      if (character != null && session != null) {
        float[] returnPos = VillageReturnSync.destination(session, character.id());
        if (returnPos != null) {
          return returnPos;
        }
      }
      String stageId =
          session != null && session.currentStage() != null && !session.currentStage().isBlank()
              ? session.currentStage()
              : this.support.resolveEntryRoute(character).stage();
      return stageId != null && !stageId.isEmpty() ? this.ctx.stageInfos().startingPosition(stageId) : null;
    } catch (Exception ex) {
      log.warn("[Game]   读取阶段起始坐标失败: {}", ex.getMessage());
      return null;
    }
  }

  /** 构建场景自身玩家实体帧负载并更新会话场景身份/位置/朝向。 */
  public byte[] buildIdentityBody(Session session, CharacterDao.Character character, float[] position) {
    if (character == null) {
      return null;
    }
    RoleBusinessFrames roleFrames = new RoleBusinessFrames(this.ctx);
    RoleBusinessFrames.Scene scene = roleFrames.scene(session, position);
    session.sceneIdentity(scene);
    session.scenePosition(new float[] {scene.x(), scene.y(), scene.z()});
    session.sceneDirection(new float[] {scene.dx(), scene.dy(), scene.dz()});
    return roleFrames.scenePlayer(roleFrames.snapshot(session.account(), character, session.villageEntry()), scene).body();
  }

  /** 在换区切图时按指定坐标重建并下发身份帧（0x1DD9）。 */
  public void sendIdentityFrameAt(Session session, CharacterDao.Character character, float x, float y, float z) {
    byte[] body = this.buildIdentityBody(session, character, new float[] {x, y, z});
    if (body == null) {
      return;
    }
    int serial = body.length >= 8 ? DomainPacketSupport.readU32(body, 4) : DEFAULT_PLAYER_SERIAL;
    session.playerSerial(serial);
    this.ctx.sendPacket(session, new Packet(F_CREATE_PLAYER_ACTOR, body));
    log.info("[Game]   ★切图重建身份帧 0x1DD9 ({}B) PlayerSerial={} pos=({},{},{})", body.length, serial, x, y, z);
  }

  /** 首次进图/进城下发身份帧（0x1DD9）及完整金币、每日福利与复活石同步。 */
  public void sendIdentityFrame(Session session, CharacterDao.Character character) {
    if (session.identityFrameSent()) {
      log.info("[Game]   身份帧(0x1DD9)已发过，跳过");
      return;
    }
    session.identityFrameSent(true);
    float[] startPos = this.stageStartPosition(character, session);
    byte[] body = this.buildIdentityBody(session, character, startPos);
    if (body == null) {
      return;
    }
    int serial = body.length >= 8 ? DomainPacketSupport.readU32(body, 4) : DEFAULT_PLAYER_SERIAL;
    session.playerSerial(serial);

    if (FeatureConfig.GOLD_EARLY && session.characterId() > 0) {
      long gold = this.support.features().db().gold((long) session.characterId());
      GoldSender.send(this.ctx, session, gold);
      log.info("[gold] ★提前下发（身份帧之前）gold={}", gold);
    }

    this.ctx.sendPacket(session, new Packet(7641, body));
    if (session.villageEntry()) {
      session.pendingVillageReturn(null);
    }
    if (startPos != null) {
      log.info("[Game]   身份帧坐标改写 → X={} Y={} Z={}", startPos[0], startPos[1], startPos[2]);
    }
    log.info("[Game]   ★身份帧 0x1DD9 CreatePlayer 已前置下发 ({}B) PlayerSerial={}", body.length, serial);

    this.publishCurrencyAndRevives(session);
    if (FeatureConfig.INV_F5D7_INGAME) {
      log.info("[inventory] Legacy captured reward probe disabled; settlement emits only committed run rewards");
    }
  }

  private void publishCurrencyAndRevives(Session session) {
    if (FeatureConfig.PIC_SCAN) {
      for (int fieldType = 5; fieldType <= 9; fieldType++) {
        try {
          Thread.sleep(300L);
        } catch (InterruptedException ignored) {
          Thread.currentThread().interrupt();
        }
        GoldSender.sendField(this.ctx, session, fieldType, (long) fieldType * 1000L + 5L);
        log.info("[pic] ★扫描类型 {}", fieldType);
      }
    }
    if (FeatureConfig.PIC_TYPE >= 0) {
      GoldSender.sendField(this.ctx, session, FeatureConfig.PIC_TYPE, FeatureConfig.PIC_VALUE);
    }
    if (FeatureConfig.PIC_TRUNC > 0) {
      CharacterDao.Character ch = this.ctx.characters().findById((long) session.characterId());
      Packet encoded =
          ch == null
              ? null
              : NativeScalarCodec.encode(
                  9317,
                  Map.of(
                      "PlayerId", ch.name(),
                      "Type", 3,
                      "Value", Long.toString(ch.gold()),
                      "OldValue", Long.toString(ch.gold()),
                      "CauseEnum", 0));
      if (encoded != null) {
        byte[] truncated = Arrays.copyOf(encoded.body(), Math.min(FeatureConfig.PIC_TRUNC, encoded.body().length));
        this.ctx.sendPacket(session, new Packet(encoded.opcode(), truncated));
        log.info("[pic] ★截断探针 0x2465 {}B", truncated.length);
      }
    }

    if (FeatureConfig.GOLD_PROBE >= 0) {
      GoldSender.send(this.ctx, session, (long) FeatureConfig.GOLD_PROBE);
    } else if (FeatureConfig.GOLD_PROBE == -2) {
      GoldSender.sendVerbatim(this.ctx, session);
    } else if (FeatureConfig.REVIVE_SCAN) {
      for (int idx = 0; idx < 10; idx++) {
        GoldSender.sendField(this.ctx, session, idx, 1000L + idx);
      }
    } else if (FeatureConfig.REVIVE_DB && session.characterId() > 0) {
      long dailyRevive =
          DailyGrants.onLogin(
              this.ctx,
              session,
              this.support.features().service(),
              this.support.features().db(),
              session.accountId(),
              (long) session.characterId());
      long normalRevive = this.support.features().db().reviveStone((long) session.characterId());
      GoldSender.sendField(this.ctx, session, 7, normalRevive);
      GoldSender.sendField(this.ctx, session, 6, dailyRevive);
      log.info("[revive] ★已下发 普通={} 每日={}", normalRevive, dailyRevive);
      long gold = this.support.features().db().gold((long) session.characterId());
      if (FeatureConfig.GOLD_SEND) {
        GoldSender.send(this.ctx, session, gold);
      }
    } else if (FeatureConfig.GOLD_DB && session.characterId() > 0) {
      long gold = this.support.features().db().gold((long) session.characterId());
      if (FeatureConfig.GOLD_SEND) {
        GoldSender.send(this.ctx, session, gold);
      }
    }
  }

  /** 向当前会话同步同城镇/同房间其他活跃玩家实体及 3872 实时坐标表。 */
  public void sendActualOtherPlayers(Session session) {
    RoleBusinessFrames roleFrames = new RoleBusinessFrames(this.ctx);
    List<Map<String, Object>> peerPositions = new ArrayList<>();
    for (Session peer : this.ctx.sessions().byStage(Stage.GAME)) {
      if (peer == session
          || !peer.channel().isActive()
          || !peer.identityFrameSent()
          || peer.characterId() <= 0
          || !(peer.stageRoom() == session.stageRoom() || (peer.villageEntry() && session.villageEntry()))
          || !Objects.equals(peer.currentStage(), session.currentStage())
          || !Objects.equals(peer.combatSector(), session.combatSector())) {
        continue;
      }
      RoleBusinessFrames.Scene scene = peer.sceneIdentity();
      float[] pos = peer.scenePosition();
      float[] dir = peer.sceneDirection();
      if (scene == null || pos == null || dir == null || scene.actorSerial() != peer.playerSerial()) {
        continue;
      }
      CharacterDao.Character peerChar = this.ctx.characters().findById((long) peer.characterId());
      if (peerChar == null) {
        continue;
      }
      RoleBusinessFrames.Scene liveScene =
          new RoleBusinessFrames.Scene(
              scene.actorSerial(), scene.objectType(), scene.collisionGroup(), scene.team(),
              pos[0], pos[1], pos[2], dir[0], dir[1], dir[2],
              scene.sx(), scene.sy(), scene.sz(), scene.randomSeed(), scene.stageMaster(), scene.village());
      this.ctx.sendPacket(
          session, roleFrames.otherPlayer(roleFrames.snapshot(peer.account(), peerChar, peer.villageEntry()), liveScene));
      peerPositions.add(
          Map.of(
              "Value",
              Map.of(
                  "Serial", Integer.toUnsignedLong(peer.playerSerial()),
                  "Direction", Map.<String, Float>of("X", dir[0], "Z", dir[2]),
                  "Position", Map.<String, Float>of("X", pos[0], "Y", pos[1], "Z", pos[2]))));
    }
    if (!peerPositions.isEmpty()) {
      this.ctx.sendPacket(
          session,
          new Packet(F_OTHER_PLAYER_POSITIONS, StageLifecycleNativeCodec.encode(F_OTHER_PLAYER_POSITIONS, Map.of("Positions", peerPositions))));
    }
  }
}
