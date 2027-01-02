// 【模块职责】频道切换、角色列表、确认与会话关闭。
// 【上游入口与下游输出】游戏会话分派器调用本域；使用原有消息、服务和存储接口。
// 【线程模型与不变量】频道移交必须保留连接归属及一次性状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改行为前用 ZenithDispatchRegression 与对应玩家场景核对。
package org.jfzr.handler;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.RejectedExecutionException;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.FeaturePackets;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.game.MonsterExperienceSync;
import org.jfzr.game.SessionSelectionSync;
import org.jfzr.game.StageBusinessFrames;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.protocol.GameBatch;
import org.jfzr.protocol.LoginProtocolCodec;
import org.jfzr.protocol.LoginTailFrames;
import org.jfzr.protocol.NativeScalarCodec;
import org.jfzr.protocol.NativeStructuredCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PlayerManagement;
import org.jfzr.protocol.QuestStateNativeCodec;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.ServerFrameCatalog;
import org.jfzr.session.Session;
import org.jfzr.util.Hex;
import static org.jfzr.handler.GameHandler.log;
import static org.jfzr.handler.OpcodeCatalog.*;

final class SessionGatewayRouter {
  private static final int[] ROLE_LIST_OPCODES = {15240, 15724, 56648, 16326, 48117};

  static void bindSessions(UnifiedOpcodeDispatcher.Builder<GameHandler> index) {
    index.positioned("gateway.switch", SessionGatewayRouter::requestChannel, OP_REQUEST_SWITCH_CHANNEL);
    index.positioned("gateway.selection",
        (h, s, p) -> {
          if (rejectIfBanned(h, s, "gateway.selection")) {
            return;
          }
          SessionSelectionSync.onPacket(h.ctx, s, p, () -> detachCharacterRuntime(h, s));
        },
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
    index.game("gateway.logoff", SessionGatewayRouter::onLogOff, OP_LOGOFF);
  }

  static void onLogOff(GameHandler game, Session clientSession, Packet packet) {
    if (clientSession == null || clientSession.shutdownRequested()) {
      return;
    }
    clientSession.shutdownRequested(true);
    clientSession.revoke();
    clientSession.secondPasswordAuthenticated(false);
    clientSession.switchPending(false);
    if (clientSession.account() != null && !clientSession.account().isEmpty()) {
      game.ctx.loginFrames().revokeSwitchTickets(clientSession.account());
    }
    P12WaveRouter.flushBatchEngine(game.ctx.database());
    Packet reply = P12BinaryWireCodec.encodeS2c(F_LOGOFF, Map.of("Result", 0));
    log.info(
        "[Game] LogOff (0x7B9C) received session={} account={} char={} -> sending 0xD925 and closing",
        clientSession.id(),
        clientSession.account(),
        clientSession.characterId());
    if (clientSession.channel() != null) {
      game.ctx.sendPacketAndClose(clientSession, reply);
      clientSession.revoke();
      return;
    }
    clientSession.revoke();
    game.onDisconnect(clientSession);
  }

  static void onGatewaySelection(GameHandler game, Session clientSession, Packet packet) {
    if (rejectIfBanned(game, clientSession, "gateway.selection")) {
      return;
    }
    if (packet.opcode() == OP_GATEWAY_SELECTION_D102
        && (packet.bodyLength() == 0 || packet.bodyLength() == 3)) {
      game.partyService.onCharacterUnbind(clientSession);
    }
    SessionSelectionSync.onPacket(game.ctx, clientSession, packet);
  }

  static boolean rejectIfBanned(GameHandler game, Session session, String entry) {
    if (session == null || game == null || game.ctx == null) {
      return true;
    }
    try {
      if (game.ctx.loginFrames().resolveActiveAccount(session) != null) {
        return false;
      }
    } catch (IllegalStateException failure) {
      if (!GameHandler.isBanCheckFailClosed()) {
        log.error(
            "[Game] dual ban check failed (fail-open) at {} account='{}' session={}",
            entry,
            session.account(),
            session.id(),
            failure);
        return false;
      }
      log.error(
          "[Game] dual ban check failed (fail-closed) at {} account='{}' session={}",
          entry,
          session.account(),
          session.id(),
          failure);
      detachCharacterRuntime(game, session, false);
      session.revoke();
      GameHandler.closeChannelQuietly(session);
      game.clearAccountBanRecheck(session);
      return true;
    }
    String account = session.account();
    log.warn(
        "[Game] rejected banned/revoked session at {} account='{}' session={}",
        entry,
        account,
        session.id());
    game.revokeBannedAccountSession(session, "dual_ban_guard", "entry=" + entry);
    return true;
  }

  static void requestChannel(GameHandler game, Session session, Packet packet) throws Exception {
    if (rejectIfBanned(game, session, "requestChannel")) {
      return;
    }
    if (!SessionSelectionSync.onPacket(game.ctx, session, packet)) {
      SessionPreparation.prepareSession(game, session, packet);
      onRequestSwitchChannel(game, session, packet);
    }
  }

  static void onSwitchChannel(GameHandler game, Session clientSession, Packet packet) {
    if (rejectIfBanned(game, clientSession, "onSwitchChannel")) {
      return;
    }
    log.info("[Game] Accepted channel handoff");
    syncSecondPasswordRequirement(game, clientSession);
    if (!StagePresentationFrames.legacyReplayFallback()) {
      sendDynamicChannelHandoff(game, clientSession);
      FeatureCommandRouter.registerAvailableQuests(game, clientSession, false);
      return;
    }
    for (int index = 1; index <= 5; index++) {
      GameBatch.Frame currentFrame = new ServerFrameCatalog(game.ctx).frame(clientSession, index);
      if (currentFrame == null) {
        log.warn("[Game] guide frame #{} missing", index);
      } else {
        StagePresentationFrames.sendCapturedPacket(game,
            clientSession, new Packet(currentFrame.opcode(), currentFrame.body()));
      }
    }
    FeatureCommandRouter.registerAvailableQuests(game, clientSession, false);
  }

  private static void sendDynamicChannelHandoff(GameHandler game, Session clientSession) {
    for (int idx = 1; idx <= 3; idx++) {
      game.ctx.sendPacket(clientSession, game.ctx.loginFrames().byIndex(clientSession, idx));
    }
    game.ctx.sendPacket(clientSession, game.ctx.loginFrames().switchChannelResult(clientSession));
    game.ctx.sendPacket(clientSession, new StageBusinessFrames(game.ctx).clock());
  }

  static void onRequestSwitchChannel(GameHandler game, Session clientSession, Packet packet) {
    if (clientSession == null || clientSession.isRevoked()) {
      return;
    }
    String leadingWString = PlayerManagement.readLeadingWString(packet.body());
    log.info(
        "[Game] RequestSwitchChannel channelId='{}' body={}",
        leadingWString,
        Hex.toHex(packet.body(), 0, Math.min(packet.bodyLength(), 60)));
    Packet reply = StagePresentationFrames.legacyReplayFallback()
        ? legacyFramePacket(game, clientSession, 4)
        : game.ctx.loginFrames().switchChannelResult(clientSession);
    if (reply == null) {
      log.warn("[Game] SwitchChannel (0xBF8A) missing");
      return;
    }
    StagePresentationFrames.sendCapturedPacket(game, clientSession, reply);
    if (clientSession.enter151Pending()) {
      RoleIdentityFrames.sendEnter151IfPending(game, clientSession);
    }
  }

  static void onSecondPassword(GameHandler game, Session clientSession, Packet packet) {
    if (rejectIfBanned(game, clientSession, "onSecondPassword")) {
      return;
    }
    if (StagePresentationFrames.legacyReplayFallback()) {
      Packet legacy = legacyFramePacket(game, clientSession, 6);
      if (legacy != null) {
        StagePresentationFrames.sendCapturedPacket(game, clientSession, legacy);
      }
      return;
    }
    long accountId = StagePresentationFrames.resolveDbAccountId(game, clientSession);
    int state = accountId > 0L ? new SessionValuesDao(game.ctx.database()).secondPasswordState(accountId) : 3;
    clientSession.secondPasswordRequired(state == SessionValuesDao.SECOND_PASSWORD_STATE_CONFIGURED);
    Packet reply = NativeScalarCodec.encode(61336, Map.of("SecondPasswordState", state));
    game.ctx.sendPacket(clientSession, reply);
  }

  static void syncSecondPasswordRequirement(GameHandler game, Session clientSession) {
    if (clientSession == null) {
      return;
    }
    long accountId = StagePresentationFrames.resolveDbAccountId(game, clientSession);
    boolean required =
        accountId > 0L
            && new SessionValuesDao(game.ctx.database()).secondPasswordState(accountId)
                == SessionValuesDao.SECOND_PASSWORD_STATE_CONFIGURED;
    clientSession.secondPasswordRequired(required);
  }

  private static Packet legacyFramePacket(GameHandler game, Session session, int frameIndex) {
    GameBatch.Frame frame = new ServerFrameCatalog(game.ctx).frame(session, frameIndex);
    return frame == null ? null : new Packet(frame.opcode(), frame.body());
  }

  static void onListPlayers(GameHandler game, Session clientSession, Packet packet) {
    if (rejectIfBanned(game, clientSession, "onListPlayers")) {
      return;
    }
    unbindActiveCharacter(game, clientSession);
    String currentAccount = clientSession.account();
    log.info(
        "[Game] ★ListPlayers 收到 account='{}' body={} → 本地构造角色列表",
        currentAccount,
        Hex.toHex(packet.body(), 0, Math.min(packet.bodyLength(), 40)));
    pushRoleList(game, clientSession, currentAccount);
  }

  static void pushRoleList(GameHandler game, Session clientSession, String loginId) {
    clientSession.equipmentListRevisions().clear();
    if (loginId != null && !loginId.isEmpty()) {
      game.ctx.characters().purgeExpiredByLogin(loginId);
    }
    List<CharacterDao.Character> characterList =
        loginId == null || loginId.isEmpty()
            ? List.of()
            : game.ctx.characters().listByLogin(loginId);
    List<CharacterDao.Character> visibleCharacters = new java.util.ArrayList<>();
    for (CharacterDao.Character inputCharacter : characterList) {
      if (game.ctx.characters().isDeleteExpiredById(inputCharacter.id())) {
        org.jfzr.game.MonsterLootSync.purgeCharacterSafely(game.ctx, inputCharacter.id());
      } else {
        visibleCharacters.add(inputCharacter);
      }
    }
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

    sendRoleListPreamble(game, clientSession, loginId);

    RoleBusinessFrames roleBusinessFrames = new RoleBusinessFrames(game.ctx);
    EquipmentSnapshot previousSnapshot = clientSession.equipmentSnapshot();
    boolean completed = false;
    try {
      for (CharacterDao.Character currentCharacter : visibleCharacters) {
        sendCharacterListFrames(
            game, clientSession, roleBusinessFrames, loginId, currentCharacter);
      }

      sendRoleListTail(game, clientSession, loginId, visibleCharacters.isEmpty());
      log.info("[Game] role list constructed dynamically ({} chars)", visibleCharacters.size());
      finishRoleList(game, clientSession);
      completed = true;
    } finally {
      if (!completed) {
        restoreEquipmentSnapshot(game, clientSession, previousSnapshot);
      }
    }
  }

  private static void restoreEquipmentSnapshot(
      GameHandler game, Session clientSession, EquipmentSnapshot previousSnapshot) {
    if (clientSession.characterId() <= 0) {
      clientSession.equipmentSnapshot(null);
      return;
    }
    try {
      CharacterDao.Character localCharacter = CombatActionRouter.charOf(game, clientSession);
      clientSession.equipmentSnapshot(
          localCharacter == null ? null : game.ctx.equipment().snapshot(localCharacter.id()));
    } catch (RuntimeException restoreFailure) {
      log.warn("[Game] pushRoleList 异常后回读当前角色装备快照失败: {}", restoreFailure.getMessage());
      boolean sameOwner =
          previousSnapshot != null && previousSnapshot.characterId() == clientSession.characterId();
      clientSession.equipmentSnapshot(sameOwner ? previousSnapshot : null);
    }
  }

  private static void sendRoleListPreamble(
      GameHandler game, Session clientSession, String loginId) {
    if (!StagePresentationFrames.legacyReplayFallback()) {
      sendDynamicRoleListPreamble(game, clientSession, loginId);
      return;
    }
    for (int index = 8; index <= 12; index++) {
      Packet legacy = legacyFramePacket(game, clientSession, index);
      if (legacy != null) {
        StagePresentationFrames.sendCapturedPacket(game, clientSession, legacy);
      }
    }
    Packet beginLegacy = legacyFramePacket(game, clientSession, 13);
    if (beginLegacy != null) {
      StagePresentationFrames.sendCapturedPacket(
          game,
          clientSession,
          NativeScalarCodec.encode(beginLegacy.opcode(), Map.of("AccountId", loginId)));
    }
  }

  private static void sendCharacterListFrames(
      GameHandler game,
      Session clientSession,
      RoleBusinessFrames roleBusinessFrames,
      String loginId,
      CharacterDao.Character currentCharacter) {
    RoleBusinessFrames.Snapshot currentSnapshot =
        roleBusinessFrames.listSnapshot(loginId, currentCharacter, true);
    clientSession.equipmentSnapshot(currentSnapshot.equipment());
    Map<Integer, Packet> packetsByOpcode = new HashMap<>();
    for (Packet packet : roleBusinessFrames.listFive(currentSnapshot)) {
      packetsByOpcode.putIfAbsent(packet.opcode(), packet);
    }
    for (int opcode : ROLE_LIST_OPCODES) {
      Packet packet = packetsByOpcode.get(opcode);
      if (packet == null) {
        throw new NoSuchElementException("No value present");
      }
      game.ctx.sendPacket(clientSession, packet);
    }
    clientSession
        .equipmentListRevisions()
        .put(currentCharacter.id(), currentSnapshot.equipment().revision());
  }

  private static void sendRoleListTail(
      GameHandler game, Session clientSession, String loginId, boolean isNewbie) {
    if (!StagePresentationFrames.legacyReplayFallback()) {
      sendDynamicRoleListTail(game, clientSession, loginId, isNewbie);
      return;
    }
    for (int currentIndex = 29; currentIndex <= 30; currentIndex++) {
      Packet legacy = legacyFramePacket(game, clientSession, currentIndex);
      if (legacy != null) {
        StagePresentationFrames.sendCapturedPacket(game, clientSession, legacy);
      }
    }
  }

  private static void sendDynamicRoleListPreamble(GameHandler game, Session session, String loginId) {
    long accountId = StagePresentationFrames.resolveDbAccountId(game, session);
    int cash = 0;
    int boundCash = 0;
    if (accountId > 0L) {
      FeatureDb db = new FeatureDb(game.ctx.database());
      cash = db.cashPoint(accountId);
      boundCash = db.boundCashPoint(accountId);
    }
    game.ctx.sendPacket(session, new Packet(61256, FeaturePackets.cashInfo(cash, boundCash)));
    game.ctx.sendPacket(session, new Packet(39954, NativeStructuredCodec.encode(39954, NativeStructuredCodec.absentState(39954))));
    game.ctx.sendPacket(session, new Packet(51473, NativeStructuredCodec.encode(51473, NativeStructuredCodec.absentState(51473))));
    game.ctx.sendPacket(
        session,
        NativeScalarCodec.encode(17682, Map.of("Dia", cash, "Quartz", boundCash, "DailyDiaUsage", 0, "DailyQuartzUsage", 0)));
    game.ctx.sendPacket(session, NativeScalarCodec.encode(36974, Map.of("AccountId", loginId)));
  }

  private static void sendDynamicRoleListTail(
      GameHandler game, Session session, String loginId, boolean isNewbie) {
    game.ctx.sendPacket(
        session,
        NativeScalarCodec.encode(
            56335,
            Map.of("AccountId", loginId, "SelectedPlayerId", "", "ConnectionSerial", 0L, "SendingType", 1L)));
    game.ctx.sendPacket(
        session,
        NativeScalarCodec.encode(62132, Map.of("IsNewbie", isNewbie, "NewbieExpiration", 0L)));
  }

  static void finishRoleList(GameHandler game, Session clientSession) {
    if (!StagePresentationFrames.legacyReplayFallback()) {
      sendDynamicLoginTail(game, clientSession);
    } else {
      var entries = LoginTailFrames.build(game.ctx, clientSession);
      for (LoginTailFrames.Item item : entries) {
        StagePresentationFrames.sendCapturedPacket(game, clientSession, new Packet(item.opcode(), item.body()));
      }
      log.info("[Game] legacy login tail sent: {}", entries.size());
    }
    CharacterDao.Character localCharacter = CombatActionRouter.charOf(game, clientSession);
    clientSession.equipmentSnapshot(
        localCharacter == null ? null : game.ctx.equipment().snapshot(localCharacter.id()));
    RoleEquipmentFrames.startEquipmentWatch(game, clientSession);
  }

  private static void sendDynamicLoginTail(GameHandler game, Session session) {
    long now = LoginProtocolCodec.appleMicroseconds(LocalDateTime.now(ZoneOffset.UTC));
    CharacterDao.Character ch = CombatActionRouter.charOf(game, session);
    String playerId = ch == null ? "" : ch.name();
    game.ctx.sendPacket(session, NativeScalarCodec.encode(50624, Map.of("ResetDailyTime", "06:00:00", "ServerTime", now)));
    game.ctx.sendPacket(
        session,
        new Packet(
            20597,
            QuestStateNativeCodec.encode(
                20597,
                Map.of(
                    "RandomQuestIdTable", List.of(),
                    "RandomPvpMissionIdTable", List.of(),
                    "PlayerSelected", ch == null ? 0L : 1L,
                    "ServerDateTime", now,
                    "ResetDaily", 0L))));
    game.ctx.sendPacket(session, NativeScalarCodec.encode(64614, Map.of("RewardablePackageCount", 0L)));
    game.ctx.sendPacket(session, NativeScalarCodec.encode(6623, Map.of("ServerTime", now)));
    game.ctx.sendPacket(session, new Packet(57904, NativeStructuredCodec.encode(57904, NativeStructuredCodec.absentState(57904))));
    game.ctx.sendPacket(session, NativeScalarCodec.encode(1043, Map.of()));
    game.ctx.sendPacket(session, NativeScalarCodec.encode(39455, Map.of("PlayerId", playerId)));
    game.ctx.sendPacket(session, new Packet(105, NativeStructuredCodec.encode(105, NativeStructuredCodec.absentState(105))));
    game.ctx.sendPacket(session, NativeScalarCodec.encode(47998, Map.of("ResetAccountMissionList", false, "AccountResetType", 0L)));
    game.ctx.sendPacket(session, NativeScalarCodec.encode(59621, Map.of()));
    game.ctx.sendPacket(session, NativeScalarCodec.encode(53314, Map.of()));
    game.ctx.sendPacket(session, NativeScalarCodec.encode(25570, Map.of()));
    log.info("[Game] dynamic login tail sent: 12 frames");
  }

  static void onRequestServerTime(GameHandler game, Session clientSession, Packet packet) {
    if (rejectIfBanned(game, clientSession, "onRequestServerTime")) {
      return;
    }
    game.ctx.sendPacket(clientSession, new StageBusinessFrames(game.ctx).clock());
  }

  static void detachCharacterRuntime(GameHandler game, Session session) {
    detachCharacterRuntime(game, session, true);
  }

  static void detachCharacterRuntime(
      GameHandler game, Session session, boolean persistSharedState) {
    if (session == null) {
      return;
    }
    synchronized (session.detachLock()) {
      if (persistSharedState && session.tryClaimCharacterDetach()) {
        runDetachStep("experience_drain", session, () -> MonsterExperienceSync.drain(game.ctx, session));
        runDetachStep("persist_village", session, () -> persistVillageOnExit(game, session));
        runDetachStep("party_disconnect", session, () -> game.partyService.onDisconnect(session));
        runDetachStep(
            "social_disconnect",
            session,
            () -> P12SocialService.onCharacterDisconnect(game.ctx.database(), session.characterId()));
        runDetachStep("online_modes", session, () -> game.cleanupOnlineModesOnDisconnect(session));
        runDetachStep(
            "loot_purge",
            session,
            () -> org.jfzr.game.MonsterLootSync.purgeRunIfChanged(
                game.ctx, session.characterId(), session.dungeonRunId(), null));
      } else if (!persistSharedState && session.characterId() > 0) {
        runDetachStep("party_disconnect", session, () -> game.partyService.onDisconnect(session));
      }
      runDetachStep("warp_presence", session, () -> StageWarpPresence.forget(session));
      if (game.villagePositions != null) {
        runDetachStep("village_positions", session, () -> game.villagePositions.forget(session));
      }
      if (game.aoi != null) {
        runDetachStep("aoi", session, () -> game.aoi.forget(session));
      }
      runDetachStep("leave_stage_room", session, session::leaveStageRoom);
      runDetachStep("combat_reports", session, () -> P12CombatReports.clearState(session));
      runDetachStep(
          "awakening_state",
          session,
          () -> Phase8GameplayRouter.clearAwakeningState(session.characterId()));
      runDetachStep(
          "stage_entry_state",
          session,
          () -> StageLifecycleRouter.clearSessionEntryState(session));
    }
  }

  private static void runDetachStep(String step, Session session, Runnable action) {
    try {
      action.run();
    } catch (RuntimeException failure) {
      log.warn(
          "[Game] detach step failed step={} session={} characterId={} error={}",
          step,
          session.id(),
          session.characterId(),
          failure.getMessage());
    }
  }

  static void unbindActiveCharacter(GameHandler game, Session session) {
    if (session == null) {
      return;
    }
    synchronized (session.detachLock()) {
      detachCharacterRuntime(game, session, true);
      session.characterId(-1);
      session.playerSelected(false);
    }
    resetSelectionViewOnEventLoop(session);
  }

  private static void resetSelectionViewOnEventLoop(Session session) {
    Runnable resetTask =
        () -> {
          synchronized (session.detachLock()) {
            SessionSelectionSync.reset(session);
          }
        };
    var channel = session.channel();
    if (channel == null || !channel.isRegistered() || channel.eventLoop() == null) {
      resetTask.run();
      return;
    }
    var loop = channel.eventLoop();
    if (loop.inEventLoop()) {
      resetTask.run();
      return;
    }
    try {
      loop.execute(resetTask);
    } catch (RejectedExecutionException rejected) {
      log.debug(
          "[Game] event loop rejected selection reset for session={}, running synchronously",
          session.id(),
          rejected);
      resetTask.run();
    }
  }

  private static void persistVillageOnExit(GameHandler game, Session session) {
    try {
      game.ctx
          .progress()
          .touchVillageOnExit(
              (long) session.characterId(),
              session.currentStage(),
              session.villageEntry());
      log.info(
          "[Game]   \u9000\u51fa\u5df2\u56fa\u5316\u57ce\u9547\uff1achar={} \u5f53\u524d={}"
              + " inVillage={}",
          new Object[] {
            session.characterId(),
            session.currentStage(),
            session.villageEntry()
          });
    } catch (RuntimeException runtimeException) {
      log.warn(
          "[Game]   \u9000\u51fa\u5199\u57ce\u9547\u5931\u8d25: {}",
          runtimeException.getMessage());
    }
  }

  static void onDisconnect(GameHandler game, Session clientSession) {
    onDisconnect(game, clientSession, true);
  }

  static void onDisconnect(
      GameHandler game, Session clientSession, boolean persistSharedState) {
    log.info("[Game] \u65ad\u5f00 {}", clientSession);
    detachCharacterRuntime(game, clientSession, persistSharedState);
  }
}
