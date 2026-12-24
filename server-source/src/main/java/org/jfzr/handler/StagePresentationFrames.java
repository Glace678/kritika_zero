// 【模块职责】发布当前运行所需的原帧和地图片段。
// 【上游入口与下游输出】游戏会话分派器调用本域；使用原有消息、服务和存储接口。
// 【线程模型与不变量】保持帧顺序和空帧策略，不修改原始档案。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改行为前用 ZenithDispatchRegression 与对应玩家场景核对。
package org.jfzr.handler;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.game.DungeonEntry;
import org.jfzr.game.StageBusinessFrames;
import org.jfzr.game.StageSegmentSynthesizer;
import org.jfzr.protocol.DyePointCodec;
import org.jfzr.protocol.GameBatch;
import org.jfzr.protocol.MiscProtocolCodec;
import org.jfzr.protocol.NativeScalarCodec;
import org.jfzr.protocol.NativeStructuredCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.ServerFrameCatalog;
import org.jfzr.protocol.ShopBusinessFrames;
import org.jfzr.protocol.StartStagePacket;
import org.jfzr.session.Session;
import static org.jfzr.handler.GameHandler.log;

final class StagePresentationFrames {
  static final String LEGACY_REPLAY_PROP = "jfzr.replay.legacyFallback";

  static boolean legacyReplayFallback() {
    return Boolean.parseBoolean(System.getProperty(LEGACY_REPLAY_PROP, "false"));
  }

  static void sendCapturedPacket(GameHandler game, Session session, Packet packet) {
    int code = packet.opcode();
    if (code == 54262 || QuestCodec.ownsSnapshotOpcode(code) || code == 59898) {
      return;
    }
    if (code == 61962 && session.currentStage() != null) {
      byte[] body =
          RoleListBuilder.replaceAllWStrings(
              packet.body(),
              game.ctx.stageInfos().setting("capture_stage"),
              session.currentStage());
      packet = new Packet(code, body);
    }
    game.ctx.sendPacket(session, packet);
  }

  static void sendStageFrames(GameHandler game, Session clientSession, String segmentKind) {
    if ("data".equals(segmentKind)) {
      sendStageData(game, clientSession, null, null);
      return;
    }
    if (!legacyReplayFallback()) {
      if ("entry_post".equals(segmentKind) || "entry_delayed".equals(segmentKind)) {
        game.ctx.sendPacket(clientSession, new StageBusinessFrames(game.ctx).clock());
      }
      return;
    }
    StageInfoDao.Segment segment =
        game.ctx.stageInfos().frameSegment(clientSession.currentStage(), segmentKind);
    if (segment != null) {
      sendConfiguredFrames(game, clientSession, segment);
    }
  }

  static void sendStageData(
      GameHandler game,
      Session clientSession,
      StartStagePacket.Result inputResult,
      DungeonEntry.FrameInput accepted) {
    StageBusinessFrames stageBusinessFrames = new StageBusinessFrames(game.ctx, accepted);
    var combat = clientSession.stageRoom().combat();
    var tower = combat.hasTower() ? combat.tower() : null;
    if (tower != null) {
      var ch = CombatActionRouter.charOf(game, clientSession);
      clientSession
          .stageRoom()
          .combat()
          .bindCombat(
              game.ctx.database(),
              java.nio.file.Path.of(game.ctx.config().effectiveResourceRoot()),
              clientSession,
              tower.level(),
              ch.level(),
              game.ctx.stageLicenses().difficulty(clientSession.dungeonDifficulty()));
      game.ctx.sendPacket(clientSession, tower.start(clientSession, inputResult));
      game.ctx.sendPacket(clientSession, tower.geometry(clientSession));
      game.ctx.sendPacket(clientSession, stageBusinessFrames.miscs(clientSession));
      game.ctx.sendPacket(clientSession, stageBusinessFrames.clock());
      return;
    }
    if (!legacyReplayFallback()) {
      for (Packet packet :
          inputResult == null
              ? stageBusinessFrames.entryData(clientSession)
              : stageBusinessFrames.entryData(clientSession, inputResult)) {
        game.ctx.sendPacket(clientSession, packet);
      }
      sendDynamicStageAuxiliary(game, clientSession);
      return;
    }
    StageInfoDao.Segment segment =
        game.ctx.stageInfos().frameSegment(clientSession.currentStage(), "data");
    if (segment != null) {
      for (int index = segment.lo(); index <= segment.hi(); index++) {
        int opcodeAt = ServerFrameCatalog.opcodeAt(index);
        if (opcodeAt == 36249) {
          game.ctx.sendPacket(
              clientSession,
              inputResult == null
                  ? stageBusinessFrames.start(clientSession)
                  : stageBusinessFrames.start(clientSession, inputResult));
        } else if (opcodeAt == 7263) {
          game.ctx.sendPacket(clientSession, stageBusinessFrames.miscs(clientSession));
        } else if (opcodeAt == 60229) {
          game.ctx.sendPacket(clientSession, stageBusinessFrames.clock());
        } else if (opcodeAt != 38903 && opcodeAt != 56143 && opcodeAt != 5389) {
          sendBusinessReference(game, clientSession, index);
        }
      }
    } else {
      for (Packet packet :
          inputResult == null
              ? stageBusinessFrames.entryData(clientSession)
              : stageBusinessFrames.entryData(clientSession, inputResult)) {
        game.ctx.sendPacket(clientSession, packet);
      }
    }
  }

  static void sendSectorFrames(GameHandler game, Session clientSession, String segmentKind) {
    if ("clock".equals(segmentKind)) {
      game.ctx.sendPacket(clientSession, new StageBusinessFrames(game.ctx).clock());
      return;
    }
    if (!legacyReplayFallback()) {
      if ("post".equals(segmentKind)) {
        game.ctx.sendPacket(clientSession, new StageBusinessFrames(game.ctx).clock());
      }
      return;
    }
    StageInfoDao.Segment segment =
        game.ctx
            .stageInfos()
            .sectorSegment(clientSession.currentStage(), clientSession.combatSector(), segmentKind);
    if (segment != null) {
      sendConfiguredFrames(game, clientSession, segment);
    }
  }

  static void sendConfiguredFrames(
      GameHandler game, Session clientSession, StageInfoDao.Segment segment) {
    if (!legacyReplayFallback()) {
      return;
    }
    for (int index = segment.lo(); index <= segment.hi(); index++) {
      sendBusinessReference(game, clientSession, index);
    }
  }

  static void sendBusinessReference(GameHandler game, Session clientSession, int index) {
    if (!legacyReplayFallback()) {
      sendDynamicReference(game, clientSession, index);
      return;
    }
    GameBatch.Frame currentFrame = new ServerFrameCatalog(game.ctx).frame(clientSession, index);
    if (currentFrame != null) {
      sendCapturedPacket(
          game, clientSession, new Packet(currentFrame.opcode(), currentFrame.body()));
    }
  }

  static void sendDynamicStageAuxiliary(GameHandler game, Session session) {
    game.ctx.sendPacket(session, dynamicStructured(20024));
    game.ctx.sendPacket(
        session,
        new Packet(
            30236,
            MiscProtocolCodec.encode(
                30236, Map.of("StartPopStageList", List.of(), "EndPopStageList", List.of()))));
    sendSpecialOfferIfAvailable(game, session);
    game.ctx.sendPacket(session, dynamicStructured(36220));
    game.ctx.sendPacket(session, NativeScalarCodec.encode(11186, Map.of("IsCancel", false)));
    game.ctx.sendPacket(session, NativeScalarCodec.encode(33899, Map.of()));
    game.ctx.sendPacket(session, dynamicStructured(36917));
  }

  private static void sendDynamicReference(GameHandler game, Session session, int index) {
    StageBusinessFrames frames = new StageBusinessFrames(game.ctx);
    switch (index) {
      case 147 -> game.ctx.sendPacket(session, dynamicStructured(56177));
      case 152 -> game.ctx.sendPacket(session, dynamicStructured(20024));
      case 153 ->
          game.ctx.sendPacket(
              session,
              new Packet(
                  30236,
                  MiscProtocolCodec.encode(
                      30236,
                      Map.of("StartPopStageList", List.of(), "EndPopStageList", List.of()))));
      case 154 -> sendSpecialOfferIfAvailable(game, session);
      case 155 -> game.ctx.sendPacket(session, dynamicStructured(36220));
      case 156 -> sendDyeAccountChange(game, session);
      case 157, 343 -> game.ctx.sendPacket(session, frames.start(session));
      case 158, 344 -> game.ctx.sendPacket(session, frames.miscs(session));
      case 160, 164, 345 -> game.ctx.sendPacket(session, frames.clock());
      case 161 ->
          game.ctx.sendPacket(session, NativeScalarCodec.encode(11186, Map.of("IsCancel", false)));
      case 162 -> game.ctx.sendPacket(session, NativeScalarCodec.encode(33899, Map.of()));
      case 163 -> game.ctx.sendPacket(session, dynamicStructured(36917));
      case 165, 346 -> sendQuestTailAt(game, session, frames, 0);
      case 166, 347 -> sendQuestTailAt(game, session, frames, 1);
      case 167, 348 -> sendQuestTailAt(game, session, frames, 2);
      default -> log.debug("[Game] dynamic mode skipped legacy frame ref #{}", index);
    }
  }

  private static void sendQuestTailAt(
      GameHandler game, Session session, StageBusinessFrames frames, int pos) {
    List<Packet> tail = frames.questTail(session);
    if (pos >= 0 && pos < tail.size()) {
      game.ctx.sendPacket(session, tail.get(pos));
    }
  }

  private static Packet dynamicStructured(int opcode) {
    return new Packet(
        opcode, NativeStructuredCodec.encode(opcode, NativeStructuredCodec.absentState(opcode)));
  }

  private static void sendSpecialOfferIfAvailable(GameHandler game, Session session) {
    try {
      game.ctx.sendPacket(session, new ShopBusinessFrames(game.ctx).specialOffer());
    } catch (RuntimeException ex) {
      log.debug("[Game] special-offer XML unavailable: {}", ex.getMessage());
    }
  }

  static long resolveDbAccountId(GameHandler game, Session session) {
    if (session == null || session.account() == null || session.account().isBlank()) {
      return -1L;
    }
    try (java.sql.Connection conn = game.ctx.database().open();
        java.sql.PreparedStatement ps =
            conn.prepareStatement("SELECT id FROM account WHERE login=? LIMIT 1")) {
      ps.setString(1, session.account());
      try (java.sql.ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    } catch (java.sql.SQLException ex) {
      log.warn("[Game] resolve db account id failed: {}", ex.getMessage());
      return -1L;
    }
  }

  private static void sendDyeAccountChange(GameHandler game, Session session) {
    long accountId = resolveDbAccountId(game, session);
    if (accountId <= 0L) {
      return;
    }
    int dye = new SessionValuesDao(game.ctx.database()).dyePoints(accountId);
    game.ctx.sendPacket(session, DyePointCodec.changed(session.account(), dye, null));
  }

  static void sendConfiguredStageAuxiliary(GameHandler game, Session clientSession, String text) {
    if (!legacyReplayFallback()) {
      sendDynamicStageAuxiliary(game, clientSession);
      return;
    }
    StageInfoDao.Segment segment =
        game.ctx.stageInfos().frameSegment(clientSession.currentStage(), text);
    if (segment != null) {
      for (int index = segment.lo(); index <= segment.hi(); index++) {
        int opcodeAt = ServerFrameCatalog.opcodeAt(index);
        if (!Set.of(36249, 60229, 7263, 38903, 56143, 5389, 19427, 63236, 27988, 40805)
            .contains(opcodeAt)) {
          sendBusinessReference(game, clientSession, index);
        }
      }
    }
  }

  static int sendSynthesizedSpawns(GameHandler game, Session clientSession) {
    int number = 0;

    var combat = clientSession.stageRoom().combat();
    var route = combat.hasTower() ? combat.tower() : null;
    for (Packet packet :
        route != null
            ? route.spawn(clientSession, false)
            : new StageBusinessFrames(game.ctx).baseNpcs(clientSession)) {
      game.ctx.sendPacket(clientSession, packet);
      number++;
    }

    return number;
  }

  static int[] stageSegment(GameHandler game, Session clientSession, String segmentKind) {
    if (!legacyReplayFallback()) {
      if ("data".equals(segmentKind)) {
        return StageSegmentSynthesizer.dataFrames();
      }
      if ("actor".equals(segmentKind)) {
        return StageSegmentSynthesizer.actorFrames();
      }
      return new int[0];
    }
    String stageId =
        clientSession != null
                && clientSession.currentStage() != null
                && !clientSession.currentStage().isBlank()
            ? clientSession.currentStage()
            : game.ctx.stageInfos().setting("capture_stage");

    try {
      StageInfoDao.Segment segment = game.ctx.stageInfos().frameSegment(stageId, segmentKind);
      if (segment != null) {
        log.info(
            "[Game]   \u2605\u5e27\u6bb5\u53d6\u81ea\u5e93: {} / {} = #{}-#{}",
            new Object[] {stageId, segmentKind, segment.lo(), segment.hi()});
        return seqRange(segment.lo(), segment.hi());
      }
    } catch (RuntimeException runtimeException) {
      log.warn(
          "[Game]   \u5e27\u6bb5\u5e93\u67e5\u8be2\u5931\u8d25: {}", runtimeException.getMessage());
    }

    int[] synthesizedFrames = synthesizedSegment(game, clientSession, stageId, segmentKind);
    if (synthesizedFrames != null) {
      log.info(
          "[Game]   ★帧段合成: {} / {} = {} 帧（公共帧 + 本关卡 PopInfo 内容）",
          new Object[] {stageId, segmentKind, synthesizedFrames.length});
      return synthesizedFrames;
    } else {
      throw new IllegalStateException(
          "No verified database frame binding: " + stageId + "/" + segmentKind);
    }
  }

  static int[] synthesizedSegment(
      GameHandler game, Session clientSession, String stageId, String segmentKind) {
    if (clientSession == null
        || !Objects.equals(stageId, clientSession.currentStage())
        || !hasSynthesizedScene(game, clientSession, stageId)) {
      return null;
    }
    if ("data".equals(segmentKind)) {
      return StageSegmentSynthesizer.dataFrames();
    }
    return "actor".equals(segmentKind) ? StageSegmentSynthesizer.actorFrames() : null;
  }

  static boolean hasSynthesizedScene(GameHandler game, Session owner, String stage) {
    return StageSegmentSynthesizer.businessScene(
            game.ctx.stageInfos().catalog(), stage, owner.combatSector())
        || org.jfzr.game.VerifiedPracticeEntry.currentPose(owner) != null;
  }

  static StageInfoDao.Segment stageSeg(
      GameHandler game, Session clientSession, String segmentKind) {
    String stageId =
        clientSession != null
                && clientSession.currentStage() != null
                && !clientSession.currentStage().isBlank()
            ? clientSession.currentStage()
            : game.ctx.stageInfos().setting("capture_stage");
    return game.ctx.stageInfos().frameSegment(stageId, segmentKind);
  }

  static int[] stageSegmentOrNull(GameHandler game, Session clientSession, String segmentKind) {
    StageInfoDao.Segment segment = stageSeg(game, clientSession, segmentKind);
    return segment == null ? null : seqRange(segment.lo(), segment.hi());
  }

  static int[] seqRange(int first, int last) {
    int[] frameIndices = new int[Math.max(0, last - first + 1)];

    for (int offset = 0; offset < frameIndices.length; offset++) {
      frameIndices[offset] = first + offset;
    }

    return frameIndices;
  }
}
