// 【模块职责】发布当前运行所需的原帧和地图片段。
// 【上游入口与下游输出】游戏会话分派器调用本域；使用原有消息、服务和存储接口。
// 【线程模型与不变量】保持帧顺序和空帧策略，不修改原始档案。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改行为前用 ZenithDispatchRegression 与对应玩家场景核对。
package org.jfzr.handler;

import java.nio.file.Path;
import java.util.Objects;
import java.util.Set;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.game.DungeonEntry;
import org.jfzr.game.StageBusinessFrames;
import org.jfzr.game.StageSegmentSynthesizer;
import org.jfzr.protocol.GameBatch;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.ServerFrameCatalog;
import org.jfzr.protocol.StartStagePacket;
import org.jfzr.session.Session;
import static org.jfzr.handler.GameHandler.log;

final class StagePresentationFrames {
  static void sendCapturedPacket(GameHandler game, Session session, Packet packet) {
    int code = packet.opcode();
    if (code == 54262 || QuestCodec.ownsSnapshotOpcode(code) || code == 59898) {
      return;
    }
    if (code == 61962 && session.currentStage() != null) {
      byte[] body = RoleListBuilder.replaceAllWStrings(
          packet.body(), game.ctx.stageInfos().setting("capture_stage"), session.currentStage());
      packet = new Packet(code, body);
    }
    game.ctx.sendPacket(session, packet);
  }

  static void sendStageFrames(GameHandler game, Session clientSession, String segmentKind) {
    if ("data".equals(segmentKind)) {
      sendStageData(game, clientSession, null, null);
    } else {
      StageInfoDao.Segment segment =
          game.ctx.stageInfos().frameSegment(clientSession.currentStage(), segmentKind);
      if (segment != null) {
        sendConfiguredFrames(game, clientSession, segment);
      }
    }
  }

  static void sendStageData(GameHandler game,
      Session clientSession, StartStagePacket.Result inputResult, DungeonEntry.FrameInput accepted) {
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
    } else {
      StageInfoDao.Segment segment =
          game.ctx
              .stageInfos()
              .sectorSegment(
                  clientSession.currentStage(), clientSession.combatSector(), segmentKind);
      if (segment != null) {
        sendConfiguredFrames(game, clientSession, segment);
      }
    }
  }

  static void sendConfiguredFrames(GameHandler game, Session clientSession, StageInfoDao.Segment segment) {
    for (int index = segment.lo(); index <= segment.hi(); index++) {
      sendBusinessReference(game, clientSession, index);
    }
  }

  static void sendBusinessReference(GameHandler game, Session clientSession, int sendBusinessReferenceIndex) {
    GameBatch.Frame currentFrame =
        new ServerFrameCatalog(game.ctx).frame(clientSession, sendBusinessReferenceIndex);
    if (currentFrame != null) {
      sendCapturedPacket(game,
          clientSession, new Packet(currentFrame.opcode(), currentFrame.body()));
    }
  }

  static void sendConfiguredStageAuxiliary(GameHandler game, Session clientSession, String text) {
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

  static int[] synthesizedSegment(GameHandler game,
      Session clientSession, String stageId, String segmentKind) {
    if (clientSession == null || !Objects.equals(stageId, clientSession.currentStage())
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

  static StageInfoDao.Segment stageSeg(GameHandler game, Session clientSession, String segmentKind) {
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
