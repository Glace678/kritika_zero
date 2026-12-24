// 【模块职责】角色装备外观、技能栏与库存快照发布。
// 【上游入口与下游输出】游戏会话分派器调用本域；使用原有消息、服务和存储接口。
// 【线程模型与不变量】只发布当前角色的数据；不能把预览外观写成存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改行为前用 ZenithDispatchRegression 与对应玩家场景核对。
package org.jfzr.handler;

import io.netty.util.concurrent.ScheduledFuture;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.CharacterProgressDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.feature.BackpackSender;
import org.jfzr.feature.FeatureConfig;
import org.jfzr.feature.InventoryTemplateSender;
import org.jfzr.protocol.ActorEquipmentStatusSync;
import org.jfzr.protocol.ActorInventoryNativeCodec;
import org.jfzr.protocol.InventoryBuilder;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.ServerFrameCatalog;
import org.jfzr.session.Session;
import static org.jfzr.handler.GameHandler.log;

final class RoleEquipmentFrames {
  static boolean isOldCharacter(GameHandler game, Session clientSession) {
    CharacterDao.Character currentCharacter =
        clientSession.characterId() > 0
            ? game.ctx.characters().findById((long) clientSession.characterId())
            : null;
    if (currentCharacter == null) {
      return false;
    } else {
      CharacterProgressDao.Progress progress = game.ctx.progress().find(currentCharacter.id());
      return progress != null && progress.tutorialDone();
    }
  }

  static boolean sendSetEquipment(
      GameHandler game,
      Session clientSession,
      CharacterDao.Character character,
      String unusedReason) {
    if (character == null) {
      return false;
    } else {
      clientSession.equipmentSnapshot(game.ctx.equipment().snapshot(character.id()));
      StagePresentationFrames.sendCapturedPacket(
          game,
          clientSession,
          new ServerFrameCatalog(game.ctx).equipment(clientSession, character));
      return true;
    }
  }

  static void startEquipmentWatch(GameHandler game, Session clientSession) {
    if (!clientSession.equipmentWatchStarted()) {
      clientSession.equipmentWatchStarted(true);
      ScheduledFuture scheduledFuture =
          clientSession
              .channel()
              .eventLoop()
              .scheduleWithFixedDelay(
                  () -> checkEquipment(game, clientSession),
                  1L,
                  Boolean.getBoolean("jfzr.p9.eco") ? 3L : 1L,
                  TimeUnit.SECONDS);
      clientSession.channel().closeFuture().addListener(future -> scheduledFuture.cancel(false));
    }
  }

  static void checkEquipment(GameHandler game, Session clientSession) {
    if (clientSession.channel().isActive() && !clientSession.gate().isOpen()) {
      try {
        refreshCharacterEquipment(game, clientSession);
      } catch (RuntimeException currentRuntimeException) {
        log.error(
            "[Equipment] refresh failed for character {}: {}",
            clientSession.characterId(),
            currentRuntimeException.getMessage());
      }
    }
  }

  static void refreshCharacterEquipment(GameHandler game, Session clientSession) {
    if (clientSession.characterId() <= 0) {
      refreshListEquipment(game, clientSession);
      return;
    }

    CharacterDao.Character currentCharacter = CombatActionRouter.charOf(game, clientSession);
    if (currentCharacter == null) {
      return;
    }

    EquipmentSnapshot equipmentSnapshot = game.ctx.equipment().snapshot(currentCharacter.id());
    EquipmentSnapshot currentEquipmentSnapshot = clientSession.equipmentSnapshot();
    if (equipmentSnapshot.revision().equals(clientSession.equipmentPublishedRevision())) {
      if (clientSession.identityFrameSent()) {
        ActorEquipmentStatusSync.publish(game.ctx, clientSession);
      }

      return;
    }

    clientSession.equipmentSnapshot(equipmentSnapshot);

    try {
      RoleBusinessFrames roleBusinessFrames = new RoleBusinessFrames(game.ctx);
      RoleBusinessFrames.Snapshot currentSnapshot =
          roleBusinessFrames.snapshot(
              clientSession.account(), currentCharacter, clientSession.villageEntry());
      game.ctx.sendPacket(clientSession, roleBusinessFrames.byOpcode(currentSnapshot, 48117));
      game.ctx.sendPacket(clientSession, roleBusinessFrames.byOpcode(currentSnapshot, 56648));
      if (clientSession.identityFrameSent() && clientSession.playerSerial() != 0) {
        game.ctx.sendPacket(
            clientSession,
            new ServerFrameCatalog(game.ctx).equipment(clientSession, currentCharacter));
      }

      clientSession.equipmentPublishedRevision(equipmentSnapshot.revision());
      log.info(
          "[Equipment] refreshed character={} revision={}",
          currentCharacter.id(),
          equipmentSnapshot.revision());
    } catch (RuntimeException runtimeException) {
      clientSession.equipmentSnapshot(currentEquipmentSnapshot);
      throw runtimeException;
    }
  }

  static void refreshListEquipment(GameHandler game, Session clientSession) {
    for (CharacterDao.Character currentCharacter :
        game.ctx.characters().listByLogin(clientSession.account())) {
      refreshVisibleRole(game, clientSession, currentCharacter);
    }
  }

  static void refreshVisibleRole(
      GameHandler game, Session clientSession, CharacterDao.Character currentCharacter) {
    String knownRevision = clientSession.equipmentListRevisions().get(currentCharacter.id());
    if (knownRevision != null) {
      EquipmentSnapshot equipmentSnapshot = game.ctx.equipment().snapshot(currentCharacter.id());
      if (!knownRevision.equals(equipmentSnapshot.revision())) {
        clientSession.equipmentSnapshot(equipmentSnapshot);

        try {
          RoleBusinessFrames roleBusinessFrames = new RoleBusinessFrames(game.ctx);
          RoleBusinessFrames.Snapshot currentSnapshot =
              roleBusinessFrames.snapshot(clientSession.account(), currentCharacter, true);
          game.ctx.sendPacket(clientSession, roleBusinessFrames.byOpcode(currentSnapshot, 48117));
          game.ctx.sendPacket(clientSession, roleBusinessFrames.byOpcode(currentSnapshot, 56648));
          clientSession
              .equipmentListRevisions()
              .put(currentCharacter.id(), equipmentSnapshot.revision());
          log.info(
              "[Equipment] list refreshed character={} revision={}",
              currentCharacter.id(),
              equipmentSnapshot.revision());
        } finally {
          clientSession.equipmentSnapshot(null);
        }
      }
    }
  }

  static void sendSkillSlotFrame(
      GameHandler game, Session clientSession, long sendSkillSlotFrameId) {
    CharacterDao.Character currentCharacter = game.ctx.characters().findById(sendSkillSlotFrameId);
    if (currentCharacter != null) {
      RoleBusinessFrames roleBusinessFrames = new RoleBusinessFrames(game.ctx);
      game.ctx.sendPacket(
          clientSession,
          roleBusinessFrames.byOpcode(
              roleBusinessFrames.snapshot(
                  clientSession.account(), currentCharacter, clientSession.villageEntry()),
              58553));
    }
  }

  static void sendInventoryCapacities(GameHandler game, Session clientSession) {
    CharacterDao.Character localCharacter =
        game.ctx.characters().findById((long) clientSession.characterId());

    try (var connection = game.ctx.database().open()) {
      for (int currentIndex = 0; currentIndex < 13; currentIndex++) {
        int capacity = InventoryCapacityDao.capacity(connection, localCharacter.id(), currentIndex);
        game.ctx.sendPacket(
            clientSession,
            new Packet(
                63012,
                InventoryBuilder.build(
                    clientSession.account(),
                    localCharacter.name(),
                    currentIndex,
                    List.of(),
                    capacity)));
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Unable to snapshot inventory capacities", failure);
    }
  }

  static void restoreInventoryAfterEntry(GameHandler game, Session clientSession) {
    int pendingInventoryRestore = clientSession.pendingInventoryRestore();
    if (pendingInventoryRestore > 0) {
      clientSession.pendingInventoryRestore(0);
      if (pendingInventoryRestore == clientSession.characterId()) {
        InventoryTemplateSender.sendAll(
            game.ctx, game.features.db(), clientSession, (long) pendingInventoryRestore);
        if (FeatureConfig.INV_TABLE_LOGIN) {
          game.features.pushInventory(clientSession);
        }

        BackpackSender.sendAll(
            game.ctx, game.features.db(), clientSession, (long) pendingInventoryRestore);
      }
    }
  }

  static void sendTransferSkillLevels(
      GameHandler game, Session clientSession, CharacterDao.Character character, String classCode) {
    if (character != null && classCode != null) {
      List skillIds = game.ctx.classSkills().transferSkillIds(character.id(), classCode);
      if (skillIds.isEmpty()) {
        log.info(
            "[Game]   0x1AA5"
                + " \u65e0\u8f6c\u804c\u6280\u80fd\u9700\u8981\u901a\u77e5\uff08class={}\uff09",
            classCode);
      } else {
        int sentCount = 0;

        for (String skillId : (java.lang.Iterable<String>) (java.lang.Iterable<?>) (skillIds)) {
          byte[] skillLevel =
              ActorInventoryNativeCodec.skillLevel(
                  skillId, 1, clientSession.playerSerial(), 0, false);
          StagePresentationFrames.sendCapturedPacket(
              game, clientSession, new Packet(6821, skillLevel));
          sentCount++;
        }

        log.info(
            "[Game]   ★0x1AA5 转职技能等级通知 {} 条（class={}）：{}",
            new Object[] {sentCount, classCode, String.join("/", skillIds)});
      }
    }
  }
}
