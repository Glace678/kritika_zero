// 【模块职责】加载已有角色、选角与出生路径。
// 【上游入口与下游输出】游戏会话分派器调用本域；使用原有消息、服务和存储接口。
// 【线程模型与不变量】原版存档是进度来源，出生位置不可跨角色借用。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改行为前用 ZenithDispatchRegression 与对应玩家场景核对。
package org.jfzr.handler;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.CharacterProgressDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.FeatureConfig;
import org.jfzr.feature.GoldSender;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.GameBatch;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.ServerFrameCatalog;
import org.jfzr.session.Session;
import org.jfzr.util.Hex;
import static org.jfzr.handler.GameHandler.log;

final class RoleSelection {
  static void sendLoginBenefits(GameHandler game, Session clientSession) {
    long onLogin =
        DailyGrants.onLogin(
            game.ctx,
            clientSession,
            game.features.service(),
            game.features.db(),
            clientSession.accountId(),
            (long) clientSession.characterId());
    long reviveStone = game.features.db().reviveStone((long) clientSession.characterId());
    GoldSender.sendField(game.ctx, clientSession, 7, reviveStone);
    GoldSender.sendField(game.ctx, clientSession, 6, onLogin);
    log.info(
        "[revive] \u2605\u5df2\u4e0b\u53d1 \u666e\u901a={} \u6bcf\u65e5={}", reviveStone, onLogin);
    long localGold = game.features.db().gold((long) clientSession.characterId());
    if (FeatureConfig.GOLD_SEND) {
      GoldSender.send(game.ctx, clientSession, localGold);
    }
  }

  static int readU16(byte[] payload, int offset) {
    return payload[offset] & 0xFF | (payload[offset + 1] & 0xFF) << 8;
  }

  static int readU32(byte[] payload, int offset) {
    return payload[offset] & 0xFF
        | (payload[offset + 1] & 0xFF) << 8
        | (payload[offset + 2] & 0xFF) << 16
        | (payload[offset + 3] & 0xFF) << 24;
  }

  static String currentName(GameHandler game, Session clientSession) {
    CharacterDao.Character currentCharacter =
        clientSession.characterId() > 0
            ? game.ctx.characters().findById((long) clientSession.characterId())
            : null;
    return currentCharacter != null ? currentCharacter.name() : null;
  }

  static GameHandler.EntryRoute resolveEntryRoute(
      GameHandler game, CharacterDao.Character inputCharacter) {
    String setting = game.ctx.stageInfos().setting("default_village");
    CharacterProgressDao.Progress progress =
        inputCharacter != null ? game.ctx.progress().find(inputCharacter.id()) : null;
    if (progress != null
        && progress.currentVillage() != null
        && !progress.currentVillage().isBlank()) {
      setting = progress.currentVillage();
    }

    String property = System.getProperty("jfzr.entryRoute", "tutorial");
    boolean forceStage = "stage".equalsIgnoreCase(property);
    if ("village".equalsIgnoreCase(property)) {
      log.info("[Game]   \u8fdb\u573a\u8def\u7ebf=village\uff08\u5f3a\u5236\uff09\u2192 {}", setting);
      return new GameHandler.EntryRoute(
          setting, game.ctx.stageInfos().startingSector(setting), true);
    }

    if (!forceStage && progress != null && progress.tutorialDone()) {
      log.info(
          "[Game]   进场路线=tutorial（教程已完成）→ 城镇 {}（角色 '{}'）",
          setting,
          inputCharacter == null ? "?" : inputCharacter.name());
      return new GameHandler.EntryRoute(
          setting, game.ctx.stageInfos().startingSector(setting), true);
    }

    String text = resolveDefaultStage(game, inputCharacter, progress);
    if (text == null || text.isBlank()) {
      throw new IllegalStateException("ClassInfo has no valid default stage");
    }

    if (forceStage) {
      log.info("[Game]   \u8fdb\u573a\u8def\u7ebf=stage\uff08\u5f3a\u5236\uff09\u2192 {}", text);
      return new GameHandler.EntryRoute(text, game.ctx.stageInfos().startingSector(text), false);
    }

    log.info(
        "[Game]   进场路线=tutorial（教程未完成）→ 关卡 {}（角色 '{}' classId={} tutorial_stage={}）",
        new Object[] {
          text,
          inputCharacter == null ? "?" : inputCharacter.name(),
          inputCharacter == null ? -1 : inputCharacter.classId(),
          progress == null ? "NULL" : progress.tutorialStage()
        });
    return new GameHandler.EntryRoute(text, game.ctx.stageInfos().startingSector(text), false);
  }

  private static String resolveDefaultStage(
      GameHandler game,
      CharacterDao.Character inputCharacter,
      CharacterProgressDao.Progress progress) {
    if (progress != null
        && progress.tutorialStage() != null
        && !progress.tutorialStage().isBlank()) {
      return progress.tutorialStage();
    }
    return inputCharacter != null ? game.ctx.defaultStageOf(inputCharacter.classId()) : null;
  }

  static void onSelectPlayer(GameHandler game, Session clientSession, Packet packet) {
    if (GameHandler.rejectIfSecondPasswordRequired(
        game, clientSession, OpcodeCatalog.OP_SELECT_PLAYER, packet)) {
      return;
    }
    String currentFirstWString = firstWString(packet.body());
    log.info(
        "[Game] \u2605SelectPlayer \u6536\u5230 len={} \u89d2\u8272\u540d='{}' body={}",
        new Object[] {
          packet.bodyLength(),
          currentFirstWString,
          Hex.toHex(packet.body(), 0, Math.min(packet.bodyLength(), 80))
        });
    if (currentFirstWString.isEmpty() || clientSession.account().isEmpty()) {
      return;
    }

    CharacterDao.Character currentCharacter =
        game.ctx.characters().findByLoginAndName(clientSession.account(), currentFirstWString);
    if (currentCharacter == null) {
      log.warn(
          "[Game] ⚠ 身份未闭环：库中没有角色 name='{}'（账号={}） —— 客户端可能因身份不一致而重置连接。可用 --seed-characters 补角色。",
          currentFirstWString,
          clientSession.account());
      return;
    }
    if (rejectSuspendedCharacter(game, clientSession, currentCharacter)
        || rejectStaleOwner(game, clientSession)
        || rejectDeletedCharacter(game, clientSession, currentCharacter)) {
      return;
    }
    if (clientSession.characterId() > 0) {
      SessionGatewayRouter.unbindActiveCharacter(game, clientSession);
    }

    long observedOwner = bindSelectedCharacter(game, clientSession, currentCharacter);
    sendSelectedRoleBurst(game, clientSession, observedOwner);
  }

  private static long bindSelectedCharacter(
      GameHandler game, Session clientSession, CharacterDao.Character currentCharacter) {
    clientSession.selectCharacter(currentCharacter);
    long observedOwner = currentCharacter.accountId();
    game.ctx
        .classSkills()
        .ensureInitialSkills(
            currentCharacter.id(), game.ctx.classCodeOf(currentCharacter.classId()));
    clientSession.equipmentSnapshot(game.ctx.equipment().snapshot(currentCharacter.id()));
    clientSession.equipmentPublishedRevision(null);
    clientSession.actorStatusPublishedRevision(null);
    clientSession.actorStatusValues(Map.of());
    RoleEquipmentFrames.startEquipmentWatch(game, clientSession);
    org.jfzr.fairplay.FairPlayReportBridge.auditInventorySnapshot(
        game.ctx.database(), clientSession);
    log.info(
        "[Game] ✓ 身份闭环：库中角色 id={} name='{}' classId={} level={}",
        new Object[] {
          currentCharacter.id(),
          currentCharacter.name(),
          currentCharacter.classId(),
          currentCharacter.level()
        });
    return observedOwner;
  }

  private static boolean rejectSuspendedCharacter(
      GameHandler game, Session clientSession, CharacterDao.Character currentCharacter) {
    String remoteIp = extractRemoteIp(clientSession);
    Map<String, Object> activeBan =
        FairPlayBanStore.activeBan(
            game.ctx.database(), clientSession.account(), currentCharacter.id(), remoteIp);
    if (activeBan == null) {
      return false;
    }
    log.warn(
        "[FairPlay] rejected suspended character selection account={} characterId={} banId={} reason={}",
        clientSession.account(),
        currentCharacter.id(),
        activeBan.get("id"),
        activeBan.get("reason"));
    clientSession.revoke();
    if (clientSession.channel() != null) {
      clientSession.channel().close();
    }
    return true;
  }

  private static boolean rejectStaleOwner(GameHandler game, Session clientSession) {
    if (!clientSession.isRevoked() && game.ctx.sessions().isActiveAccountOwner(clientSession)) {
      return false;
    }
    log.warn(
        "[Game] 忽略非活跃所有权会话选角 account={} session={} revoked={}",
        clientSession.account(),
        clientSession.id(),
        clientSession.isRevoked());
    if (clientSession.channel() != null) {
      clientSession.channel().close();
    }
    return true;
  }


  private static boolean rejectDeletedCharacter(
      GameHandler game, Session clientSession, CharacterDao.Character currentCharacter) {
    long characterId = currentCharacter.id();
    boolean pending = game.ctx.characters().isDeletePendingById(characterId);
    boolean expired = !pending && game.ctx.characters().isDeleteExpiredById(characterId);
    if (!pending && !expired) {
      return false;
    }
    log.warn(
        "[Game] 拒绝选角：角色 '{}'（账号={}，id={}）处于{}",
        currentCharacter.name(),
        clientSession.account(),
        characterId,
        expired ? "已到期删除状态" : "删除冷静期");
    return true;
  }

  private static String extractRemoteIp(Session clientSession) {
    if (clientSession == null || clientSession.channel() == null) {
      return "";
    }
    if (clientSession.channel().remoteAddress() instanceof InetSocketAddress isa
        && isa.getAddress() != null) {
      return isa.getAddress().getHostAddress();
    }
    return "";
  }

  private static void sendSelectedRoleBurst(
      GameHandler game, Session clientSession, long observedOwner) {
    ServerFrameCatalog serverFrameCatalog =
        new ServerFrameCatalog(game.ctx).readOnlyBurst(clientSession);

    for (int index = 59; index <= 147; index++) {
      if (index == 146) {
        continue;
      }
      if (index == 62) {
        RoleEquipmentFrames.sendInventoryCapacities(game, clientSession);
      }

      GameBatch.Frame currentFrame = serverFrameCatalog.frame(clientSession, index);
      if (currentFrame != null) {
        StagePresentationFrames.sendCapturedPacket(
            game, clientSession, new Packet(currentFrame.opcode(), currentFrame.body()));
      }
    }

    sendSessionPreferenceRestoration(game, clientSession);
    SocialRuntimeBridge.onCharacterOnline(game, clientSession);

    clientSession.pendingInventoryRestore(clientSession.characterId());
    game.ctx.observeReturneeSelection(clientSession, observedOwner);
    if (clientSession.equipmentSnapshot() != null) {
      clientSession.equipmentPublishedRevision(clientSession.equipmentSnapshot().revision());
    }
  }

  private static void sendSessionPreferenceRestoration(GameHandler game, Session clientSession) {
    if (clientSession == null || clientSession.characterId() <= 0) {
      return;
    }
    P12WaveStateDao prefDao =
        new P12WaveStateDao(
            game.ctx.database(), P12WaveRouter.batchEngineFor(game.ctx.database()));
    String playerName = currentName(game, clientSession);
    for (Packet prefPacket :
        P12EventSessionService.buildEntryPreferencePackets(
            prefDao, clientSession.characterId(), playerName)) {
      StagePresentationFrames.sendCapturedPacket(game, clientSession, prefPacket);
    }
  }

  private static void notifySocialCharacterOnline(GameHandler game, Session clientSession) {
    if (clientSession == null || clientSession.characterId() <= 0) {
      return;
    }
    try {
      P12WaveStateDao socialDao =
          new P12WaveStateDao(
              game.ctx.database(), P12WaveRouter.batchEngineFor(game.ctx.database()));
      P12SocialService.onCharacterOnline(socialDao, clientSession);
    } catch (RuntimeException failure) {
      log.warn(
          "[Game] social online notification failed char={}: {}",
          clientSession.characterId(),
          failure.getMessage());
    }
  }

  static String firstWString(byte[] payload) {
    if (payload == null || payload.length < 4) {
      return "";
    }
    try {
      int number = payload[0] & 255 | (payload[1] & 255) << 8;
      return number > 0 && 2 + number * 2 <= payload.length
          ? new String(payload, 2, number * 2, StandardCharsets.UTF_16LE).replace("\u0000", "")
          : "";
    } catch (RuntimeException runtimeException) {
      return "";
    }
  }
}
