// 【模块职责】活动、任务与命令入口。
// 【上游入口与下游输出】游戏会话分派器调用本域；使用原有消息、服务和存储接口。
// 【线程模型与不变量】先按原有开关和身份决定是否接收，不用请求伪造进度。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改行为前用 ZenithDispatchRegression 与对应玩家场景核对。
package org.jfzr.handler;

import org.jfzr.data.dao.CharacterDao;
import org.jfzr.economy.EconomyPacketRouter;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.P4FeatureRouter;
import org.jfzr.feature.Phase9GameplayRouter;
import org.jfzr.game.StageBusinessFrames;
import org.jfzr.game.StageLicenseSync;
import org.jfzr.game.StageServiceNpcSync;
import org.jfzr.game.TownTravelSync;
import org.jfzr.game.TutorialProgressSync;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Preparation;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Scope;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.protocol.ClientUplinkTable;
import org.jfzr.protocol.GuildCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.protocol.PromotionTrialSync;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.TutorialNoticeCodec;
import org.jfzr.session.Session;
import org.jfzr.util.Hex;
import static org.jfzr.handler.GameHandler.log;
import static org.jfzr.handler.OpcodeCatalog.*;

final class FeatureCommandRouter {
  static void bindFeatures(UnifiedOpcodeDispatcher.Builder<GameHandler> index) {
    P4FeatureRouter.register((name, scope, request, codes) ->
        index.register(scope, name, Preparation.IMMEDIATE,
            (h, s, p) -> requireDispatch(h, s, request.handle(h.ctx, s, p), p), codes));
    EconomyPacketRouter.register((name, scope, request, codes) ->
        index.register(scope, name, Preparation.POSITION,
            (h, s, p) -> requireDispatch(h, s, request.handle(h.ctx, s, p), p), codes));
    for (var shape : Phase9Wire.shapes()) {
      index.register(Scope.ENDGAME, "endgame." + shape.system(), Preparation.IMMEDIATE,
          FeatureCommandRouter::endgameRequest, shape.opcode());
    }
    index.positioned("town.travel", (h, s, p) -> TownTravelSync.onPacket(h.ctx, s, p),
        OP_TOWN_TRAVEL_EE28, OP_TOWN_TRAVEL_E760);
    index.positioned("town.service", FeatureCommandRouter::serviceRequest, OP_TOWN_SERVICE);
    index.positioned("social.guild", (h, s, p) -> h.guild.handle(s, p.opcode(), p.body()),
        GuildCodec.REQUESTS.stream().mapToInt(Integer::intValue).toArray());
    index.game("feature.request", (h, s, p) -> h.features.onUplink(s, p),
        OP_FEATURE_REQUEST_3F91, OP_FEATURE_REQUEST_5BE6, OP_FEATURE_REQUEST_6309,
        OP_FEATURE_REQUEST_7D77, OP_FEATURE_REQUEST_9587, OP_FEATURE_REQUEST_9BE5,
        OP_FEATURE_REQUEST_B9DC, OP_FEATURE_REQUEST_C1A1, OP_FEATURE_REQUEST_C30D,
        OP_FEATURE_REQUEST_44AF, OP_FEATURE_REQUEST_ECB5);
    index.game("feature.observe", FeatureCommandRouter::recordIfUnhandled, OP_FEATURE_OBSERVE);
  }

  static void bindProgression(UnifiedOpcodeDispatcher.Builder<GameHandler> index) {
    index.game("quest.abandon", (h, s, p) -> h.questSync.giveUp(s, p.body()), OP_QUEST_ABANDON);
    index.game("quest.complete", FeatureCommandRouter::completeAndPublishLicenses, OP_QUEST_COMPLETE);
    index.game("quest.accept", FeatureCommandRouter::acceptAndPublishLicenses, OP_QUEST_ACCEPT);
    index.game("quest.progress", FeatureCommandRouter::onSyncProgress, OP_SYNC_PROGRESS);
    index.game("quest.completed", (h, s, p) -> h.questSync.completedList(s), OP_QUEST_COMPLETED);
    index.game("quest.npc", (h, s, p) -> h.questSync.completedForNpc(s, p.body()), OP_QUEST_NPC);
    index.game("quest.batch", (h, s, p) -> h.questSync.completeBatch(s, p.body()), OP_QUEST_BATCH);
    index.game("quest.notice", (h, s, p) -> h.questSync.updateNotice(s, p.body()), OP_QUEST_UPDATE_NOTICE_C2S);
    index.game("quest.place", FeatureCommandRouter::onLocationConditionAchieve, OP_LOCATION_CONDITION);
    index.game("quest.guide", FeatureCommandRouter::onGuideReport, OP_GUIDE_REPORT);
    index.game("quest.promotion", (h, s, p) -> PromotionTrialSync.createNpc(h.ctx, s, p.body()),
        OP_QUEST_PROMOTION);
  }

  static void serviceRequest(GameHandler game, Session session, Packet packet) {
    if (session.characterId() <= 0) {
      return;
    }
    if (packet.bodyLength() != 0 && packet.bodyLength() != 3) {
      return;
    }
    var tower = session.stageRoom().combat().tower();
    if (tower == null) {
      StageServiceNpcSync.publish(game.ctx, session);
    } else {
      tower.publishService(game.ctx, session);
    }
  }

  static void endgameRequest(GameHandler game, Session session, Packet packet) throws Exception {
    requireDispatch(game, session, Phase9GameplayRouter.handle(game.ctx, session, packet, game.endgameLane), packet);
  }

  static void binaryRequest(GameHandler game, Session session, Packet packet) throws Exception {
    if (session == null || packet == null) {
      return;
    }
    boolean allowPreCharacterBinary =
        (OpcodeCatalog.isPreCharacterBinaryAllowed(packet.opcode()) && session.accountId() > 0L)
            || (packet.opcode() == org.jfzr.feature.P12EventSessionService.OP_VALIDATE_CAPTCHA
                && (session.accountId() > 0L
                    || (session.account() != null && !session.account().isBlank())));
    if (session.characterId() <= 0 && !allowPreCharacterBinary) {
      return;
    }
    if (isTradeAdvanceBlocked(session, packet.opcode())) {
      return;
    }
    requireDispatch(game, session, P12WaveRouter.tryHandle(game.ctx, session, packet), packet);
  }

  private static boolean isTradeAdvanceBlocked(Session session, int opcode) {
    if (!isTradeAdvanceOpcode(opcode)) {
      return false;
    }
    String reason = tradeBlockReason(session);
    if (reason == null) {
      return false;
    }
    log.warn(
        "[trade] blocked op=0x{} char={} stage={} village={} hp={} reason={}",
        Integer.toHexString(opcode).toUpperCase(),
        session.characterId(),
        session.currentStage(),
        session.villageEntry(),
        session.combatPlayerHp(),
        reason);
    return true;
  }

  private static boolean isTradeAdvanceOpcode(int opcode) {
    return switch (opcode) {
      case P12SocialService.OP_TRADE_BEGIN,
          P12SocialService.OP_TRADE_ANSWER,
          P12SocialService.OP_TRADE_PUT_ITEM,
          P12SocialService.OP_TRADE_PUT_GOLD,
          P12SocialService.OP_TRADE_FIRST_CONFIRM,
          P12SocialService.OP_TRADE_SECOND_CONFIRM -> true;
      default -> false;
    };
  }

  private static String tradeBlockReason(Session session) {
    if (!session.villageEntry()) {
      return "not-in-village";
    }
    if (session.combatPlayerHp() == 0.0) {
      return "character-dead";
    }
    if (session.gate() != null && session.gate().isOpen()) {
      return "loading-gate-open";
    }
    if (StageLifecycleRouter.isEntryInProgress(session)) {
      return "entry-in-progress";
    }
    return null;
  }

  static void requireDispatch(GameHandler game, Session session, boolean handled, Packet packet)
      throws Exception {
    if (!handled) {
      noteUnroutedInput(game, session, packet);
    }
  }

  static void completeAndPublishLicenses(GameHandler game, Session clientSession, Packet packet) throws Exception {
    game.questSync.complete(clientSession, packet.body());
    StageLicenseSync.publish(game.ctx, clientSession);
  }

  static void acceptAndPublishLicenses(GameHandler game, Session clientSession, Packet packet) throws Exception {
    game.questSync.accept(clientSession, packet.body());
    StageLicenseSync.publish(game.ctx, clientSession);
  }

  static void recordIfUnhandled(GameHandler game, Session clientSession, Packet packet) throws Exception {
    if (!game.features.onUplink(clientSession, packet)) {
      CombatActionRouter.onCombatRecordOnly(game, clientSession, packet);
    }
  }

  static void noteUnroutedInput(GameHandler game, Packet packet) throws Exception {
    noteUnroutedInput(game, null, packet);
  }

  static void noteUnroutedInput(GameHandler game, Session session, Packet packet) throws Exception {
    if (session != null && session.characterId() <= 0) {
      return;
    }
    int opcode = packet.opcode();
    if (ClientUplinkTable.known(opcode)) {
      if (!game.shouldLogUnroutedDetail(opcode)) {
        return;
      }
      int disposition = ClientUplinkTable.disposition(opcode);
      log.info(
          "[Game] \u5df2\u767b\u8bb0\u4e0a\u884c op=0x{} [{}] \u5904\u7f6e={} len={} body={}",
          new Object[] {
            Integer.toHexString(opcode).toUpperCase(),
            ClientUplinkTable.name(opcode),
            disposition == 1 ? "\u9700\u5e94\u7b54" : "\u53ea\u8bb0\u5f55",
            packet.bodyLength(),
            Hex.toHex(packet.body(), 0, Math.min(packet.bodyLength(), 48))
          });
      log.debug("[Game]   \u5907\u6ce8: {}", ClientUplinkTable.note(opcode));
      return;
    }
    game.ctx.recordUnhandledOpcode(opcode);
    if (!game.shouldLogUnroutedDetail(opcode)) {
      return;
    }
    log.info(
        "[Game] \u672a\u5b9e\u73b0 op=0x{} session={} account={} len={} body={}",
        new Object[] {
          Integer.toHexString(opcode).toUpperCase(),
          session == null ? "?" : session.id(),
          session == null ? "" : session.account(),
          packet.bodyLength(),
          Hex.toHex(packet.body(), 0, Math.min(packet.bodyLength(), 80))
        });
  }

  static void onGuideReport(GameHandler game, Session clientSession, Packet packet) {
    TutorialProgressSync.Report report = TutorialProgressSync.parseReport(packet.body());
    if (report == null) {
      log.warn("[tutorial-state] rejected malformed 0xD04F report len={}", packet.bodyLength());
      return;
    }
    String playerId = report.playerId();
    String tutorialId = report.tutorialId();
    log.info(
        "[Game] \u2605GuideReport(0xD04F) \u89d2\u8272='{}' \u5f15\u5bfc\u952e='{}'",
        playerId,
        tutorialId);
    CharacterDao.Character currentCharacter = CombatActionRouter.charOf(game, clientSession);
    if (currentCharacter == null || !currentCharacter.name().equals(playerId)
        || !TutorialNoticeCodec.isValidTutorialId(tutorialId)) {
      log.warn("[tutorial-state] rejected report for unmatched character or invalid marker");
      return;
    }
    if (!game.ctx.tutorials().report(currentCharacter.id(), tutorialId)) {
      log.warn("[tutorial-state] char={} rejected marker={} due to marker limit",
          currentCharacter.id(), tutorialId);
      return;
    }
    if (!"TutorialStage".equals(tutorialId)) {
      game.ctx.sendPacket(clientSession,
          new Packet(62966, TutorialProgressSync.reportBody(playerId, tutorialId)));
      boolean oldCharacter = RoleEquipmentFrames.isOldCharacter(game, clientSession);
      log.info("[tutorial-state] char={} old={} reported marker={} persisted and acknowledged",
          currentCharacter.id(), oldCharacter, tutorialId);
      return;
    }
    if (!clientSession.villageEntry()) {
      log.info("[Game]   TutorialStage → 身份帧+A 段改为等 0xFE97(轮1) 下发（无兜底）");
      return;
    }
    for (Packet frame : new StageBusinessFrames(game.ctx).questTail(clientSession)) {
      game.ctx.sendPacket(clientSession, frame);
    }
    log.info("[Game] TutorialStage village route restored persisted quest state");
  }

  static void onLocationConditionAchieve(GameHandler game, Session clientSession, Packet packet) {
    int confirmed = clientSession.stageRoom().waves().confirmedLocationCount(clientSession);
    log.debug("[Game] 0xD67A 客户端提示 len={}，本区服务端已证实的位置事件数={}",
        packet.bodyLength(), confirmed);
  }

  static void onSyncProgress(GameHandler game, Session clientSession, Packet packet) {
    if (clientSession.characterId() <= 0) {
      return;
    }
    byte[] currentBody = packet.body();
    int number = currentBody != null && currentBody.length >= 4 ? RoleSelection.readU32(currentBody, 0) : 0;
    int currentNumber = number >= 92 ? 100 : number;
    String currentCurrentName = RoleSelection.currentName(game, clientSession);
    if (currentCurrentName == null || currentCurrentName.isEmpty()) {
      currentCurrentName = clientSession.account();
    }

    byte[] syncProgress = RoleListBuilder.buildSyncProgress(currentCurrentName, currentNumber);
    game.ctx.sendPacket(clientSession, new Packet(4456, syncProgress));
    log.info(
        "[Game] \u2605SyncProgress(0x0B0C) \u4e0a\u62a5={} \u2192 \u56de 0x1168 value={}"
            + " PlayerId='{}'",
        new Object[] {number, currentNumber, currentCurrentName});
  }

  static void registerAvailableQuests(GameHandler game, Session clientSession, boolean enabled) {
    game.questSync.registerStageAvailable(clientSession, enabled);
  }

  static void acceptFirstMainQuestIfNeeded(GameHandler game, Session session) {
    if (org.jfzr.game.StarterQuestSync.eligibleTransition(game.ctx, session)) {
      game.questSync.restore(session);
    }
  }
}
