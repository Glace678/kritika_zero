// 【模块职责】频道切换、角色列表、确认与会话关闭。
// 【上游入口与下游输出】游戏会话分派器调用本域；使用原有消息、服务和存储接口。
// 【线程模型与不变量】频道移交必须保留连接归属及一次性状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改行为前用 ZenithDispatchRegression 与对应玩家场景核对。
package org.jfzr.handler;

import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.game.SessionSelectionSync;
import org.jfzr.game.StageBusinessFrames;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.protocol.GameBatch;
import org.jfzr.protocol.LoginTailFrames;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PlayerManagement;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.ServerFrameCatalog;
import org.jfzr.session.Session;
import org.jfzr.util.Hex;
import static org.jfzr.handler.GameHandler.log;
import static org.jfzr.handler.OpcodeCatalog.*;

final class SessionGatewayRouter {
  static void bindSessions(UnifiedOpcodeDispatcher.Builder<GameHandler> index) {
    index.positioned("gateway.switch", SessionGatewayRouter::requestChannel, OP_REQUEST_SWITCH_CHANNEL);
    index.positioned("gateway.selection", (h, s, p) -> SessionSelectionSync.onPacket(h.ctx, s, p),
        OP_GATEWAY_SELECTION_D102, OP_GATEWAY_SELECTION_F707);
    index.game("gateway.enter", SessionGatewayRouter::onSwitchChannel, OP_SWITCH_CHANNEL);
    index.game("gateway.list", SessionGatewayRouter::onListPlayers, OP_LIST_PLAYERS);
    index.game("gateway.create", CharacterLifecycle::onCreatePlayer, OP_CREATE_PLAYER);
    index.game("gateway.select", RoleSelection::onSelectPlayer, OP_SELECT_PLAYER);
    index.game("gateway.restore", CharacterLifecycle::onRestorePlayer, OP_RESTORE_PLAYER);
    index.game("gateway.delete", CharacterLifecycle::onDeletePlayer, OP_DELETE_PLAYER);
    index.game("gateway.clock", SessionGatewayRouter::onRequestServerTime, OP_REQUEST_SERVER_TIME);
    index.game("gateway.confirm", SessionGatewayRouter::onSecondPassword, OP_SECOND_PASSWORD);
    index.game("gateway.command", (h, s, p) -> h.ctx.loginFrames().clearInputCommandReset(s, p), OP_GATEWAY_COMMAND);
  }

  static void requestChannel(GameHandler game, Session session, Packet packet) throws Exception {
    if (!SessionSelectionSync.onPacket(game.ctx, session, packet)) {
      SessionPreparation.prepareSession(game, session, packet);
      onRequestSwitchChannel(game, session, packet);
    }
  }

  static void onSwitchChannel(GameHandler game, Session clientSession, Packet packet) {
    log.info("[Game] Accepted channel handoff");

    for (int index = 1; index <= 5; index++) {
      GameBatch.Frame currentFrame = new ServerFrameCatalog(game.ctx).frame(clientSession, index);
      if (currentFrame == null) {
        log.warn("[Game]   \u5f15\u5bfc\u5e27 #{} \u7f3a\u5931", index);
      } else {
        StagePresentationFrames.sendCapturedPacket(game,
            clientSession, new Packet(currentFrame.opcode(), currentFrame.body()));
      }
    }

    log.info(
        "[Game] \u5f15\u5bfc\u5e27\u5df2\u4e0b\u53d1\uff08\u542b 0xBF8A SwitchChannel"
            + " \u786e\u8ba4\uff09");
    FeatureCommandRouter.registerAvailableQuests(game, clientSession, false);
  }

  static void onRequestSwitchChannel(GameHandler game, Session clientSession, Packet packet) {
    String leadingWString = PlayerManagement.readLeadingWString(packet.body());
    log.info(
        "[Game] ★RequestSwitchChannel(开始游戏) channelId='{}' body={} → 回 0xBF8A 切频道确认",
        leadingWString,
        Hex.toHex(packet.body(), 0, Math.min(packet.bodyLength(), 60)));
    GameBatch.Frame currentFrame = new ServerFrameCatalog(game.ctx).frame(clientSession, 4);
    if (currentFrame == null) {
      log.warn(
          "[Game]   \u5f15\u5bfc\u5e27 #4 (0xBF8A) \u7f3a\u5931\uff0c\u65e0\u6cd5\u5e94\u7b54");
    } else {
      StagePresentationFrames.sendCapturedPacket(game,
          clientSession, new Packet(currentFrame.opcode(), currentFrame.body()));
      log.info(
          "[Game]   已回 0xBF8A SwitchChannel ({}B) —— 客户端应解除 Lock 并进入频道",
          currentFrame.body().length);
      if (clientSession.enter151Pending()) {
        log.info("[Game]   ★检测到 SDB 就绪（0x1299）⇒ 放行挂账的 #151 JoinVillage");
        RoleIdentityFrames.sendEnter151IfPending(game, clientSession);
      }
    }
  }

  static void onSecondPassword(GameHandler game, Session clientSession, Packet packet) {
    log.info("[Game] RequestSecondPasswordState \u2192 \u56de #6 0xEF98");
    GameBatch.Frame currentFrame = new ServerFrameCatalog(game.ctx).frame(clientSession, 6);
    if (currentFrame != null) {
      StagePresentationFrames.sendCapturedPacket(game,
          clientSession, new Packet(currentFrame.opcode(), currentFrame.body()));
    }
  }

  static void onListPlayers(GameHandler game, Session clientSession, Packet packet) {
    clientSession.characterId(-1);
    clientSession.equipmentSnapshot(null);
    clientSession.equipmentPublishedRevision(null);
    clientSession.actorStatusPublishedRevision(null);
    clientSession.actorStatusValues(Map.of());
    clientSession.identityFrameSent(false);
    String currentAccount = clientSession.account();
    log.info(
        "[Game] ★ListPlayers 收到 account='{}' body={} → 本地构造角色列表",
        currentAccount,
        Hex.toHex(packet.body(), 0, Math.min(packet.bodyLength(), 40)));
    pushRoleList(game, clientSession, currentAccount);
  }

  static void pushRoleList(GameHandler game, Session clientSession, String loginId) {
    clientSession.equipmentListRevisions().clear();
    List<CharacterDao.Character> characterList =
        loginId.isEmpty() ? List.of() : game.ctx.characters().listByLogin(loginId);
    List<CharacterDao.Character> visibleCharacters =
        characterList.stream()
            .filter(
                inputCharacter ->
                    !game.ctx.characters().isDeleteExpired(loginId, inputCharacter.name()))
            .toList();
    log.info(
        "[Game] \u5e93\u4e2d\u89d2\u8272 {} \u4e2a: {}",
        visibleCharacters.size(),
        visibleCharacters.stream().map(CharacterDao.Character::name).toList());
    int roleListLimit = Integer.getInteger("jfzr.roleListMax", 0);
    if (roleListLimit > 0 && visibleCharacters.size() > roleListLimit) {
      log.info(
          "[Game]   ★角色列表按 jfzr.roleListMax={} 截断：{} → {}（其余视为副角色，不发给客户端 UI）",
          new Object[] {roleListLimit, visibleCharacters.size(), roleListLimit});
      visibleCharacters = visibleCharacters.stream().limit((long) roleListLimit).toList();
    }

    for (int index = 8; index <= 12; index++) {
      GameBatch.Frame currentFrame = new ServerFrameCatalog(game.ctx).frame(clientSession, index);
      if (currentFrame != null) {
        StagePresentationFrames.sendCapturedPacket(game,
            clientSession, new Packet(currentFrame.opcode(), currentFrame.body()));
      }
    }

    GameBatch.Frame loginFrame = new ServerFrameCatalog(game.ctx).frame(clientSession, 13);
    if (loginFrame != null) {
      byte[] loginPayload = RoleListBuilder.wstr(loginId);
      StagePresentationFrames.sendCapturedPacket(game, clientSession, new Packet(loginFrame.opcode(), loginPayload));
    }

    RoleBusinessFrames roleBusinessFrames = new RoleBusinessFrames(game.ctx);

    for (CharacterDao.Character currentCharacter :
        (java.lang.Iterable<CharacterDao.Character>)
            (java.lang.Iterable<?>) (visibleCharacters)) {
      RoleBusinessFrames.Snapshot currentSnapshot =
          roleBusinessFrames.listSnapshot(loginId, currentCharacter, true);
      clientSession.equipmentSnapshot(currentSnapshot.equipment());
      List<Packet> packetList = roleBusinessFrames.listFive(currentSnapshot);

      for (int opcode : new int[] {15240, 15724, 56648, 16326, 48117}) {
        Packet packet =
            packetList.stream()
                .filter(inputPacket -> inputPacket.opcode() == opcode)
                .findFirst()
                .orElseThrow();
        game.ctx.sendPacket(clientSession, packet);
      }

      clientSession
          .equipmentListRevisions()
          .put(currentCharacter.id(), currentSnapshot.equipment().revision());
    }

    for (int currentIndex = 29; currentIndex <= 30; currentIndex++) {
      GameBatch.Frame frame2 = new ServerFrameCatalog(game.ctx).frame(clientSession, currentIndex);
      if (frame2 != null) {
        StagePresentationFrames.sendCapturedPacket(game, clientSession, new Packet(frame2.opcode(), frame2.body()));
      }
    }

    log.info(
        "[Game] \u89d2\u8272\u5217\u8868\u672c\u5730\u6784\u9020\u5b8c\u6210\uff08\u89d2\u8272 {}"
            + " \u4e2a\uff09",
        visibleCharacters.size());
    finishRoleList(game, clientSession);
  }

  static void finishRoleList(GameHandler game, Session clientSession) {
    var entries = LoginTailFrames.build(game.ctx, clientSession);

    for (LoginTailFrames.Item item : entries) {
      StagePresentationFrames.sendCapturedPacket(game, clientSession, new Packet(item.opcode(), item.body()));
    }

    log.info("[Game] business login tail sent: {}", entries.size());
    CharacterDao.Character localCharacter = CombatActionRouter.charOf(game, clientSession);
    clientSession.equipmentSnapshot(
        localCharacter == null ? null : game.ctx.equipment().snapshot(localCharacter.id()));
    RoleEquipmentFrames.startEquipmentWatch(game, clientSession);
  }

  static void onRequestServerTime(GameHandler game, Session clientSession, Packet packet) {
    game.ctx.sendPacket(clientSession, new StageBusinessFrames(game.ctx).clock());
  }

  static void onDisconnect(GameHandler game, Session clientSession) {
    if (game.villagePositions != null && clientSession != null) {
      game.villagePositions.forget(clientSession);
    }
    if (game.aoi != null && clientSession != null) {
      game.aoi.forget(clientSession);
    }

    if (clientSession != null) {
      clientSession.leaveStageRoom();
    }

    log.info("[Game] \u65ad\u5f00 {}", clientSession);
    if (clientSession != null && clientSession.characterId() > 0) {
      try {
        game.ctx
            .progress()
            .touchVillageOnExit(
                (long) clientSession.characterId(),
                clientSession.currentStage(),
                clientSession.villageEntry());
        log.info(
            "[Game]   \u9000\u51fa\u5df2\u56fa\u5316\u57ce\u9547\uff1achar={} \u5f53\u524d={}"
                + " inVillage={}",
            new Object[] {
              clientSession.characterId(),
              clientSession.currentStage(),
              clientSession.villageEntry()
            });
      } catch (RuntimeException runtimeException) {
        log.warn(
            "[Game]   \u9000\u51fa\u5199\u57ce\u9547\u5931\u8d25: {}",
            runtimeException.getMessage());
      }
    }
  }
}
