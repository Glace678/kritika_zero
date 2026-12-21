// 【模块职责】地图区域切换、传送门和连接收到确认。
// 【上游入口与下游输出】游戏会话分派器调用本域；使用原有消息、服务和存储接口。
// 【线程模型与不变量】区块和房间按当前跑本绑定；过期回调不得推进别人。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改行为前用 ZenithDispatchRegression 与对应玩家场景核对。
package org.jfzr.handler;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.game.MonsterExperienceSync;
import org.jfzr.game.StageBusinessFrames;
import org.jfzr.game.StageLicenseSync;
import org.jfzr.game.StageSegmentSynthesizer;
import org.jfzr.game.VillageReturnSync;
import org.jfzr.protocol.CombatHandler;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.util.Hex;
import static org.jfzr.handler.GameHandler.log;

final class StageSectorRouter {
  static void onEnterPopStageWarpGate(GameHandler game, Session clientSession, Packet packet) {
    CharacterDao.Character currentCharacter = CombatActionRouter.charOf(game, clientSession);
    String gateName = readGateName(packet.body());
    log.info(
        "[Game] ★EnterPopStageWarpGate(0x65D5) 踏入副本选择传送门 门名='{}' 角色={} len={} body={}",
        new Object[] {
          gateName,
          currentCharacter == null ? "?" : currentCharacter.name(),
          packet.bodyLength(),
          Hex.toHex(packet.body(), 0, Math.min(packet.bodyLength(), 40))
        });
    if (currentCharacter != null) {
      if (!gateName.isBlank()) {
        VillageReturnSync.enterGate(clientSession);
        log.info(
            "[dungeon-return] stage-list gate={} pre-gate report={}",
            gateName,
            clientSession.gateReturnPoint());
      }

      StageLicenseSync.publish(game.ctx, clientSession);
    }
  }

  static String readGateName(byte[] payload) {
    if (payload != null && payload.length >= 4) {
      for (int index = 0; index + 2 <= payload.length; index++) {
        int number = payload[index] & 255 | (payload[index + 1] & 255) << 8;
        int currentNumber = index + 2 + number;
        if (number > 1 && currentNumber <= payload.length) {
          String text = new String(payload, index + 2, number, StandardCharsets.US_ASCII);
          if (text.startsWith("StageStartWarpGate") || text.startsWith("Warp")) {
            return text.replace("\u0000", "");
          }
        }

        int localNumber = index + 2 + number * 2;
        if (number > 1 && localNumber <= payload.length) {
          String currentText =
              new String(payload, index + 2, number * 2 - 2, StandardCharsets.UTF_16LE);
          if (currentText.startsWith("StageStartWarpGate") || currentText.startsWith("Warp")) {
            return currentText;
          }
        }
      }

      return "";
    } else {
      return "";
    }
  }

  static void onStepInWarpGate(GameHandler game, Session clientSession, Packet packet) {
    byte[] currentBody = packet.body();
    String text = "";
    if (currentBody != null) {
      byte flag = 15;
      if (currentBody.length >= flag + 2) {
        int number = currentBody[flag] & 255 | (currentBody[flag + 1] & 255) << 8;
        if (number > 0 && flag + 2 + number * 2 <= currentBody.length) {
          text =
              new String(currentBody, flag + 2, number * 2, StandardCharsets.UTF_16LE)
                  .replace("\u0000", "");
        }
      }
    }

    if (GameHandler.WARP_UPLINK_LOG) {
      log.info(
          "[Game] \u2605StepInWarpGate(0x75AA) \u8e0f\u5165\u4f20\u9001\u95e8 \u95e8\u540d='{}'"
              + " len={} body={}",
          new Object[] {
            text, packet.bodyLength(), Hex.toHex(currentBody, 0, Math.min(packet.bodyLength(), 48))
          });
      log.info("[Game]   （正式端不单独应答 0x75AA；换区应答为随后的 0x9A08。本端切图开关={}）", GameHandler.SECTOR_SWITCH_ENABLED);
    }
  }

  static void onChangeSector(GameHandler game, Session session, Packet packet) {
    if (!GameHandler.SECTOR_SWITCH_ENABLED) {
      return;
    }
    String stage = session.currentStage();
    String sector = session.combatSector();
    String gate = org.jfzr.world.stage.StagePortals.requestedGate(packet);
    if (stage == null || sector == null || gate == null) {
      log.debug("[Game] Ignoring incomplete sector request: stage={}, sector={}, gate={}", stage, sector, gate);
      return;
    }
    var room = session.stageRoom().combat();
    var tower = room.hasTower() ? room.tower() : null;
    if (tower != null) {
      advanceTower(game, session, room, tower, gate);
      return;
    }
    var reason = session.stageRoom().waves().passage(session, room, stage, sector);
    if (reason != org.jfzr.world.stage.StageWaveRuntime.Passage.READY) {
      log.debug("[Game] Gate {} held at {}/{}: reason={}, alive={}, pending={}, entry={}",
          gate, stage, sector, reason, room.sectorAliveCount(), room.pendingAliveCount(), room.sectorEntryGeneration());
      return;
    }
    var previous = session.stageRoom().transfers().previous(session, gate);
    var destination = game.ctx.stageInfos().destination(stage, sector, gate, previous);
    if (destination == null || !stage.equals(destination.stageId())) {
      log.warn("[Game] No same-stage portal link: {}/{}/{}", stage, sector, gate);
      return;
    }
    useSectorLink(game, session, stage, sector, gate, destination);
  }

  private static void advanceTower(GameHandler game, Session clientSession,
      org.jfzr.protocol.StageCombatState room, org.jfzr.combat.ChaosTower tower, String gateName) {
    if (!room.towerMayAdvance() || !tower.advance(gateName)) {
      return;
    }

    room.enterSectorAfterGate(clientSession, tower.source().sector());
    clientSession.clearWaveAckCounts();
    clientSession.combatBossSector(tower.last());
    clientSession.monsterDeathOpenedDoor(false);
    clientSession.changeSectorLoadEndSent(false);
    clientSession.stageRoom().transfers().cancel();
    float[] pos = tower.center();
    clientSession.scenePosition(pos);
    clientSession.gate().open("Tower floor transition");
    game.ctx.sendPacket(clientSession, tower.geometry(clientSession));
    game.ctx.sendPacket(clientSession, new StageBusinessFrames(game.ctx).clock());
    clientSession.pendingSectorName(tower.source().sector());
    clientSession.pendingSectorTail(new int[] {1, 0, 1, 0, 1, -1});
    clientSession.pendingLoadEndBody(
        CombatHandler.buildChangeSectorLoadEnd(
            clientSession.playerSerial(), pos[0], pos[1], pos[2], 0, 0, 1));
  }

  static void useSectorLink(GameHandler game,
      Session clientSession,
      String currentStage,
      String combatSector,
      String gateName,
      StageInfoDao.Destination destination) {
    StageSegmentSynthesizer.TransferPlan transferPlan;
    try (Connection currentConnection = game.ctx.database().open()) {
      transferPlan =
          StageSegmentSynthesizer.sectorTransfer(
              currentConnection, game.ctx.stageInfos(), currentStage, destination.sectorId());
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read sector business content failed", sqlFailure);
    }

    if (transferPlan == null) {
      log.warn("[Game] Missing authored sector transfer plan for {}/{}", currentStage, destination.sectorId());
      return;
    }
    enterLinkedSector(game, clientSession, currentStage, combatSector, gateName, destination, transferPlan);
  }

  static void enterLinkedSector(GameHandler game,
      Session clientSession,
      String currentStage,
      String combatSector,
      String gateName,
      StageInfoDao.Destination destination,
      StageSegmentSynthesizer.TransferPlan transferPlan) {
    float[] spawn = game.ctx.stageInfos().spawn(destination);
    if (spawn == null || spawn.length < 5) {
      log.warn("[Game] Missing spawn geometry for {}/{}/{}", destination.stageId(), destination.sectorId(),
          destination.gateId());
      return;
    }
    boolean wasCleared =
        clientSession.clearedSectors().contains(currentStage + "/" + destination.sectorId());
    if (wasCleared) {
      clientSession.pendingReopenGate(destination.sectorId());
    }

    game.questSync.drainDeaths(clientSession);
    MonsterExperienceSync.drain(game.ctx, clientSession);
    clientSession.stageRoom().combat().enterSectorAfterGate(clientSession, destination.sectorId());
    clientSession.combatBossSector(transferPlan.boss());
    // A sector generation changes even when it has no initial spawn frames.
    clientSession.stageRoom().waves().bind(clientSession, game.ctx.stageInfos().catalog(), System.nanoTime());
    clientSession.baseNpcIds(game.ctx.stageInfos().baseNpcs(currentStage, destination.sectorId()));
    clientSession.clearWaveAckCounts();
    StagePresentationFrames.sendSectorFrames(game, clientSession, "pre");
    clientSession.changeSectorLoadEndSent(false);
    clientSession.gate().open("ChangeSector(0xD753)");
    if (GameHandler.EXTRA_SWITCH_FRAMES) {
      RoleIdentityFrames.sendIdentityFrameAt(game,
          clientSession, CombatActionRouter.charOf(game, clientSession), spawn[0], spawn[1], spawn[2]);
    }

    clientSession.scenePosition(new float[] {spawn[0], spawn[1], spawn[2]});
    clientSession.sceneDirection(new float[] {spawn[3], 0.0F, spawn[4]});
    RoleEquipmentFrames.sendSetEquipment(game, clientSession, CombatActionRouter.charOf(game, clientSession), "sector equipment");
    StageBusinessFrames stageBusinessFrames = new StageBusinessFrames(game.ctx);
    game.ctx.sendPacket(
        clientSession, stageBusinessFrames.changeSector(clientSession, destination));
    game.ctx.sendPacket(clientSession, stageBusinessFrames.clock());
    clientSession.pendingSectorName(destination.sectorId());
    clientSession.pendingSectorTail(transferPlan.pendingTail(wasCleared));
    clientSession.stageRoom().transfers().begin(clientSession, combatSector, gateName, destination);
    clientSession.pendingLoadEndBody(
        CombatHandler.buildChangeSectorLoadEnd(
            clientSession.playerSerial(), spawn[0], spawn[1], spawn[2], spawn[3], 0.0F, spawn[4]));
    logTransfer(currentStage, combatSector, gateName, destination, wasCleared);
  }

  static void logTransfer(
      String currentStage,
      String combatSector,
      String gateName,
      StageInfoDao.Destination destination,
      boolean wasCleared) {
    log.info(
        "[Game] business portal {}/{}/{} -> {}/{} cleared={}",
        new Object[] {
          currentStage, combatSector, gateName, currentStage, destination.sectorId(), wasCleared
        });
  }
}
