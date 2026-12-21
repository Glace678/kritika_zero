// 【模块职责】构造并发布当前角色的身份帧。
// 【上游入口与下游输出】游戏会话分派器调用本域；使用原有消息、服务和存储接口。
// 【线程模型与不变量】身份帧必须属于当前会话/角色/房间。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改行为前用 ZenithDispatchRegression 与对应玩家场景核对。
package org.jfzr.handler;

import java.util.Arrays;
import java.util.Map;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.feature.FeatureConfig;
import org.jfzr.feature.GoldSender;
import org.jfzr.game.StageBusinessFrames;
import org.jfzr.game.VillageReturnSync;
import org.jfzr.protocol.NativeScalarCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import static org.jfzr.handler.GameHandler.log;

final class RoleIdentityFrames {
  static void sendEnter151IfPending(GameHandler game, Session clientSession) {
    if (clientSession.enter151Pending()) {
      CharacterDao.Character currentCharacter =
          clientSession.characterId() > 0
              ? game.ctx.characters().findById((long) clientSession.characterId())
              : null;
      GameHandler.EntryRoute entryRoute = RoleSelection.resolveEntryRoute(game, currentCharacter);
      String currentStage = entryRoute.stage();
      String currentSector = entryRoute.sector();
      clientSession.villageEntry(entryRoute.village());
      if (currentCharacter != null
          && entryRoute.village()
          && currentStage != null
          && !currentStage.isBlank()) {
        try {
          game.ctx.progress().recordVillageEnter(currentCharacter.id(), currentStage);
          log.info(
              "[Game]   \u767b\u5f55\u5df2\u786e\u8ba4\u6240\u5728\u57ce\u9547\uff1achar={}"
                  + " village={}",
              currentCharacter.id(),
              currentStage);
        } catch (RuntimeException runtimeException) {
          log.warn(
              "[Game]   \u767b\u5f55\u5199\u57ce\u9547\u5931\u8d25: {}",
              runtimeException.getMessage());
        }
      }

      Packet packet =
          new StageBusinessFrames(game.ctx)
              .joinVillage(
                  clientSession, currentStage, currentSector, !entryRoute.village(), false, false);
      game.ctx.sendPacket(clientSession, packet);
      clientSession.enter151Pending(false);
      log.info(
          "[Game] released business JoinVillage stage={} sector={} firstPlay={}",
          new Object[] {currentStage, currentSector, !entryRoute.village()});
      RoleEquipmentFrames.restoreInventoryAfterEntry(game, clientSession);
    }
  }

  static float[] stageStartPosition(GameHandler game, CharacterDao.Character inputCharacter, Session clientSession) {
    if (clientSession != null
        && !clientSession.villageEntry()
        && clientSession.stageRoom().combat().hasTower()) {
      return clientSession.stageRoom().combat().tower().center();
    }

    try {
      if (inputCharacter != null && clientSession != null) {
        float[] floatArray = VillageReturnSync.destination(clientSession, inputCharacter.id());
        if (floatArray != null) {
          return floatArray;
        }
      }

      String text =
          clientSession != null
                  && clientSession.currentStage() != null
                  && !clientSession.currentStage().isBlank()
              ? clientSession.currentStage()
              : RoleSelection.resolveEntryRoute(game, inputCharacter).stage();
      return text != null && !text.isEmpty() ? game.ctx.stageInfos().startingPosition(text) : null;
    } catch (Exception failure) {
      log.warn(
          "[Game]   \u8bfb\u53d6\u9636\u6bb5\u8d77\u59cb\u5750\u6807\u5931\u8d25: {}",
          failure.getMessage());
      return null;
    }
  }

  static byte[] buildIdentityBody(GameHandler game,
      Session clientSession, CharacterDao.Character inputCharacter, float[] floatArray) {
    if (inputCharacter == null) {
      return null;
    } else {
      RoleBusinessFrames roleBusinessFrames = new RoleBusinessFrames(game.ctx);
      RoleBusinessFrames.Scene scene = roleBusinessFrames.scene(clientSession, floatArray);
      var practice = org.jfzr.game.VerifiedPracticeEntry.currentPose(clientSession);
      if (practice != null) {
        scene = TownServiceRouter.sceneAt(scene, practice.position(), practice.direction());
      }
      var snapshot =
          roleBusinessFrames.snapshot(
              clientSession.account(), inputCharacter, clientSession.villageEntry());
      byte[] body = roleBusinessFrames.scenePlayer(snapshot, scene, clientSession).body();
      if (!org.jfzr.gateway.SceneOwnership.matches(scene.actorSerial(), body)) {
        log.warn("[Game] 0x1DD9 refused: encoded serial does not match room owner");
        return null;
      }
      clientSession.sceneIdentity(scene);
      clientSession.scenePosition(new float[] {scene.x(), scene.y(), scene.z()});
      clientSession.sceneDirection(new float[] {scene.dx(), scene.dy(), scene.dz()});
      return body;
    }
  }

  static void sendIdentityFrameAt(GameHandler game,
      Session clientSession,
      CharacterDao.Character inputCharacter,
      float amount,
      float inputAmount,
      float localAmount) {
    byte[] identityBody =
        buildIdentityBody(game,
            clientSession, inputCharacter, new float[] {amount, inputAmount, localAmount});
    if (identityBody != null) {
      int number = RoleSelection.readU32(identityBody, 4);
      clientSession.playerSerial(number);
      game.ctx.sendPacket(clientSession, new Packet(OpcodeCatalog.F_CREATE_PLAYER_ACTOR, identityBody));
      log.info(
          "[Game]   \u2605\u5207\u56fe\u91cd\u5efa\u8eab\u4efd\u5e27 0x1DD9 ({}B) PlayerSerial={}"
              + " pos=({},{},{})",
          new Object[] {identityBody.length, number, amount, inputAmount, localAmount});
    }
  }

  static boolean publishFirstIdentity(GameHandler game,
      Session clientSession, CharacterDao.Character inputCharacter) {
    if (clientSession.identityFrameSent()) {
      log.info("[Game]   \u8eab\u4efd\u5e27(0x1DD9)\u5df2\u53d1\u8fc7\uff0c\u8df3\u8fc7");
      return false;
    }
    float[] stagePosition = stageStartPosition(game, inputCharacter, clientSession);
    byte[] identityBody = buildIdentityBody(game, clientSession, inputCharacter, stagePosition);
    if (identityBody == null) {
      return false;
    }
    publishIdentity(game, clientSession, identityBody, stagePosition);
    clientSession.identityFrameSent(true);
    return true;
  }

  static void sendIdentityFrame(GameHandler game, Session clientSession, CharacterDao.Character inputCharacter) {
    if (!publishFirstIdentity(game, clientSession, inputCharacter)) {
      return;
    }
    if (FeatureConfig.PIC_SCAN) {
      for (int index = 5; index <= 9; index++) {
        try {
          Thread.sleep(300L);
        } catch (InterruptedException interruptedException) {
          Thread.currentThread().interrupt();
          return;
        }

        GoldSender.sendField(game.ctx, clientSession, index, (long) index * 1000L + 5L);
        log.info("[pic] \u2605\u626b\u63cf\u7c7b\u578b {}", index);
      }
    }

    if (FeatureConfig.PIC_TYPE >= 0) {
      GoldSender.sendField(
          game.ctx, clientSession, FeatureConfig.PIC_TYPE, FeatureConfig.PIC_VALUE);
    }

    if (FeatureConfig.PIC_TRUNC > 0) {
      CharacterDao.Character currentCharacter =
          game.ctx.characters().findById((long) clientSession.characterId());
      Packet packet =
          currentCharacter == null
              ? null
              : NativeScalarCodec.encode(
                  9317,
                  Map.of(
                      "PlayerId",
                      currentCharacter.name(),
                      "Type",
                      3,
                      "Value",
                      Long.toString(currentCharacter.gold()),
                      "OldValue",
                      Long.toString(currentCharacter.gold()),
                      "CauseEnum",
                      0));
      if (packet != null) {
        byte[] payload =
            Arrays.copyOf(packet.body(), Math.min(FeatureConfig.PIC_TRUNC, packet.body().length));
        game.ctx.sendPacket(clientSession, new Packet(packet.opcode(), payload));
        log.info("[pic] \u2605\u622a\u65ad\u63a2\u9488 0x2465 {}B", payload.length);
      }
    }

    if (FeatureConfig.GOLD_PROBE >= 0) {
      GoldSender.send(game.ctx, clientSession, (long) FeatureConfig.GOLD_PROBE);
    } else if (FeatureConfig.GOLD_PROBE == -2) {
      GoldSender.sendVerbatim(game.ctx, clientSession);
    } else if (FeatureConfig.REVIVE_SCAN) {
      for (int currentIndex = 0; currentIndex < 10; currentIndex++) {
        GoldSender.sendField(game.ctx, clientSession, currentIndex, (long) (1000 + currentIndex));
      }
    } else if (FeatureConfig.REVIVE_DB && clientSession.characterId() > 0) {
      RoleSelection.sendLoginBenefits(game, clientSession);
    } else if (FeatureConfig.GOLD_DB && clientSession.characterId() > 0) {
      long gold2 = game.features.db().gold((long) clientSession.characterId());
      if (FeatureConfig.GOLD_SEND) {
        GoldSender.send(game.ctx, clientSession, gold2);
      }
    }

    if (FeatureConfig.INV_F5D7_INGAME) {
      log.info(
          "[inventory] Legacy captured reward probe disabled; settlement emits only committed"
              + " run rewards");
    }
  }

  static void publishIdentity(GameHandler game, Session clientSession, byte[] identityBody, float[] floatArray) {
    int number = RoleSelection.readU32(identityBody, 4);
    clientSession.playerSerial(number);
    if (FeatureConfig.GOLD_EARLY && clientSession.characterId() > 0) {
      long currentGold = game.features.db().gold((long) clientSession.characterId());
      GoldSender.send(game.ctx, clientSession, currentGold);
      log.info(
          "[gold]"
              + " \u2605\u63d0\u524d\u4e0b\u53d1\uff08\u8eab\u4efd\u5e27\u4e4b\u524d\uff09gold={}",
          currentGold);
    }

    game.ctx.sendPacket(clientSession, new Packet(OpcodeCatalog.F_CREATE_PLAYER_ACTOR, identityBody));
    if (clientSession.villageEntry()) {
      clientSession.pendingVillageReturn(null);
    }

    if (floatArray != null) {
      log.info(
          "[Game]   \u8eab\u4efd\u5e27\u5750\u6807\u6539\u5199 \u2192 X={} Y={} Z={}",
          new Object[] {floatArray[0], floatArray[1], floatArray[2]});
    }

    log.info(
        "[Game]   ★身份帧 0x1DD9 CreatePlayer 已前置下发 ({}B) PlayerSerial={}",
        new Object[] {identityBody.length, number});
  }
}
