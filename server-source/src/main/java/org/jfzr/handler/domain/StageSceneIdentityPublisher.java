package org.jfzr.handler.domain;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import org.jfzr.combat.ChaosTower;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.feature.FeatureHandler;
import org.jfzr.game.GameContext;
import org.jfzr.game.StageBusinessFrames;
import org.jfzr.game.VillageReturnSync;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.GameBatch;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.QuestAuxiliarySync;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.ServerFrameCatalog;
import org.jfzr.protocol.SkillGrowthSync;
import org.jfzr.protocol.StartStagePacket;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/**
 * 关卡与城镇场景的角色身份帧（7641）、装备外观、同屏其他玩家及初始刷怪帧下发辅助器。
 */
public final class StageSceneIdentityPublisher {
  private final GameContext context;
  private final FeatureHandler features;

  /**
   * 构造场景身份与刷怪帧下发器。
   *
   * @param context 游戏全局上下文
   * @param features 商城与外围特性处理器
   */
  public StageSceneIdentityPublisher(GameContext context, FeatureHandler features) {
    this.context = Objects.requireNonNull(context, "context");
    this.features = Objects.requireNonNull(features, "features");
  }

  /**
   * 下发副本或混沌之塔开局关卡数据帧序列并绑定房间权威战斗上下文。
   *
   * @param session 客户端会话
   * @param startRequest 开局请求解析结果
   */
  public void sendStageData(Session session, StartStagePacket.Result startRequest) {
    StageBusinessFrames stageFrames = new StageBusinessFrames(this.context);
    ChaosTower tower = session.stageRoom().combat().tower();
    if (tower != null) {
      CharacterDao.Character character = DomainPacketSupport.findSelectedCharacter(this.context, session);
      session.stageRoom().combat().bindCombat(
          this.context.database(),
          Path.of(this.context.config().effectiveResourceRoot()),
          session,
          tower.level(),
          character.level(),
          this.context.stageLicenses().difficulty(session.dungeonDifficulty()));
      this.context.sendPacket(session, tower.start(session, startRequest));
      this.context.sendPacket(session, tower.geometry(session));
      this.context.sendPacket(session, stageFrames.miscs(session));
      this.context.sendPacket(session, stageFrames.clock());
      return;
    }
    for (Packet packet : stageFrames.entryData(session, startRequest)) {
      this.context.sendPacket(session, packet);
    }
  }

  /**
   * 计算角色进入当前场景时的初始三维坐标。
   *
   * @param character 当前选定角色
   * @param session 客户端会话
   * @return 长度为 3 的 {@code [x, y, z]} 坐标数组
   */
  public float[] stageStartPosition(CharacterDao.Character character, Session session) {
    if (session != null && !session.villageEntry() && session.stageRoom().combat().tower() != null) {
      return session.stageRoom().combat().tower().center();
    }
    try {
      if (character != null && session != null) {
        float[] returnCoords = VillageReturnSync.destination(session, character.id());
        if (returnCoords != null && returnCoords.length >= 3) {
          return returnCoords;
        }
        if (session.scenePosition() != null && session.scenePosition().length >= 3) {
          return session.scenePosition();
        }
        if (session.currentStage() != null) {
          return this.context.stageInfos().startingPosition(session.currentStage());
        }
      }
    } catch (RuntimeException ignored) {
    }
    return new float[]{0.0F, 0.0F, 0.0F};
  }

  /**
   * 构建并下发本机角色场景身份帧（7641 {@code CreatePlayer}），同步初始化生命/魔法值、技能成长与会员状态。
   *
   * @param session 客户端会话
   * @param character 当前选定角色
   */
  public void sendIdentityFrame(Session session, CharacterDao.Character character) {
    if (character == null) {
      return;
    }
    GameBatch.registerWardrobe(this.context, character.id());
    RoleBusinessFrames roleFrames = new RoleBusinessFrames(this.context);
    RoleBusinessFrames.Snapshot snapshot = roleFrames.snapshot(session.account(), character, session.villageEntry());
    float[] startPos = this.stageStartPosition(character, session);
    RoleBusinessFrames.Scene scene = roleFrames.scene(session, startPos);
    session.playerSerial(scene.actorSerial());
    session.sceneIdentity(scene);
    session.scenePosition(new float[]{scene.x(), scene.y(), scene.z()});
    session.sceneDirection(new float[]{scene.dx(), scene.dy(), scene.dz()});
    session.equipmentSnapshot(snapshot.equipment());
    session.actorStatusValues(snapshot.statuses());
    Double maxHp = snapshot.statuses().get("MaxHp");
    if (maxHp != null && maxHp > 0.0) {
      session.combatPlayerHp(maxHp);
    }
    Double maxMp = snapshot.statuses().get("MaxMp");
    if (maxMp != null && maxMp > 0.0) {
      session.combatPlayerMp(maxMp);
    }

    Packet createPlayer = roleFrames.scenePlayer(snapshot, scene);
    this.context.sendPacket(session, GameHandler.createStageActorPacket(createPlayer.body()));
    session.identityFrameSent(true);
    SkillGrowthSync.publish(this.context, session);
    QuestAuxiliarySync.publish(this.context, session);
    this.features.scheduleMembership(session);
  }

  /** 下发角色当前穿戴装备快照帧。 */
  public void sendSetEquipment(Session session, CharacterDao.Character character) {
    if (character == null) {
      return;
    }
    Packet equipmentPacket = new ServerFrameCatalog(this.context).equipment(session, character);
    if (equipmentPacket != null) {
      this.context.sendPacket(session, equipmentPacket);
    }
  }

  /** 向当前客户端同步同一城镇或同一房间扇区内的其他在线角色实体。 */
  public void sendActualOtherPlayers(Session session) {
    RoleBusinessFrames roleFrames = new RoleBusinessFrames(this.context);
    for (Session peerSession : this.context.sessions().byStage(Stage.GAME)) {
      if (peerSession != session
          && peerSession.channel().isActive()
          && peerSession.identityFrameSent()
          && peerSession.characterId() > 0
          && (peerSession.stageRoom() == session.stageRoom() || (peerSession.villageEntry() && session.villageEntry()))
          && Objects.equals(peerSession.currentStage(), session.currentStage())
          && Objects.equals(peerSession.combatSector(), session.combatSector())) {
        RoleBusinessFrames.Scene peerScene = peerSession.sceneIdentity();
        CharacterDao.Character peerCharacter = this.context.characters().findById((long) peerSession.characterId());
        if (peerScene != null && peerCharacter != null) {
          GameBatch.registerWardrobe(this.context, peerCharacter.id());
          RoleBusinessFrames.Snapshot snapshot = roleFrames.snapshot(peerSession.account(), peerCharacter, peerSession.villageEntry());
          this.context.sendPacket(session, roleFrames.otherPlayer(snapshot, peerScene));
        }
      }
    }
  }

  /** 下发当前扇区合成的基础怪物或混沌之塔怪物生成帧序列。 */
  public int sendSynthesizedSpawns(Session session) {
    int spawnedCount = 0;
    ChaosTower tower = session.stageRoom().combat().tower();
    List<Packet> spawnPackets = tower != null
        ? tower.spawn(session, false)
        : new StageBusinessFrames(this.context).baseNpcs(session);
    for (Packet spawnPacket : spawnPackets) {
      this.context.sendPacket(session, spawnPacket);
      spawnedCount++;
    }
    return spawnedCount;
  }
}
