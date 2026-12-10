package org.jfzr.handler.domain;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.game.GameContext;
import org.jfzr.game.QuestSync;
import org.jfzr.game.StageBusinessFrames;
import org.jfzr.game.StageLicenseSync;
import org.jfzr.game.TutorialProgressSync;
import org.jfzr.game.VillageReturnSync;
import org.jfzr.handler.OpcodeDispatcher;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.util.Hex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 城镇副本传送门、副本通行证刷新、输入重置清除、任务全生命周期、教程上报与服务器时钟领域处理器。
 */
public final class TownSocialDomainHandler {
  private static final Logger log = LoggerFactory.getLogger(TownSocialDomainHandler.class);
  private static final int OP_QUEST_GIVE_UP = 141;
  private static final int OP_QUEST_COMPLETE = 312;
  private static final int OP_QUEST_ACCEPT = 1202;
  private static final int OP_QUEST_COMPLETED_LIST = 13090;
  private static final int OP_ENTER_POP_STAGE_WARP_GATE = 26069;
  private static final int OP_STAGE_LICENSE_QUERY_1 = 26550;
  private static final int OP_STEP_IN_WARP_GATE = 30122;
  private static final int OP_CLEAR_INPUT_COMMAND_RESET = 38875;
  private static final int OP_STAGE_LICENSE_QUERY_2 = 43086;
  private static final int OP_REQUEST_SERVER_TIME = 43611;
  private static final int OP_QUEST_COMPLETED_FOR_NPC = 48017;
  private static final int OP_QUEST_COMPLETE_BATCH = 51026;
  private static final int OP_GUIDE_REPORT = 53327;
  private static final int OP_LOCATION_CONDITION = 54906;
  private static final int OP_QUEST_UPDATE_NOTICE = 61406;
  private static final int F_SET_TUTORIAL = 62966;
  private static final boolean SECTOR_SWITCH_ENABLED =
      Boolean.parseBoolean(System.getProperty("jfzr.sectorSwitch", "true"));
  private static final boolean WARP_UPLINK_LOG =
      Boolean.parseBoolean(System.getProperty("jfzr.warpUplinkLog", "true"));

  private final GameContext ctx;
  private final DomainPacketSupport support;
  private final QuestSync questSync;

  public TownSocialDomainHandler(DomainPacketSupport support) {
    this.support = Objects.requireNonNull(support, "support");
    this.ctx = support.context();
    this.questSync = support.questSync();
  }

  /** 注册城镇传送门、通行证、任务、教程与时钟操作码。 */
  public void registerRoutes(OpcodeDispatcher.Builder builder) {
    builder
        .route(OP_QUEST_GIVE_UP, (session, packet) -> this.questSync.giveUp(session, packet.body()))
        .route(OP_QUEST_COMPLETE, this::onQuestComplete)
        .route(OP_QUEST_ACCEPT, this::onQuestAccept)
        .route(OP_QUEST_COMPLETED_LIST, (session, packet) -> this.questSync.completedList(session))
        .route(OP_QUEST_COMPLETED_FOR_NPC, (session, packet) -> this.questSync.completedForNpc(session, packet.body()))
        .route(OP_QUEST_COMPLETE_BATCH, (session, packet) -> this.questSync.completeBatch(session, packet.body()))
        .route(OP_QUEST_UPDATE_NOTICE, (session, packet) -> this.questSync.updateNotice(session, packet.body()))
        .route(OP_ENTER_POP_STAGE_WARP_GATE, this::onEnterPopStageWarpGate)
        .route(OP_STEP_IN_WARP_GATE, this::onStepInWarpGate)
        .routes((session, packet) -> StageLicenseSync.publish(this.ctx, session), OP_STAGE_LICENSE_QUERY_1, OP_STAGE_LICENSE_QUERY_2)
        .route(OP_CLEAR_INPUT_COMMAND_RESET, (session, packet) -> this.ctx.loginFrames().clearInputCommandReset(session, packet))
        .route(OP_REQUEST_SERVER_TIME, this::onRequestServerTime)
        .route(OP_GUIDE_REPORT, this::onGuideReport)
        .route(OP_LOCATION_CONDITION, this::onLocationConditionAchieve);
  }

  private void onQuestComplete(Session session, Packet packet) {
    this.questSync.complete(session, packet.body());
    StageLicenseSync.publish(this.ctx, session);
  }

  private void onQuestAccept(Session session, Packet packet) {
    this.questSync.accept(session, packet.body());
    StageLicenseSync.publish(this.ctx, session);
  }

  private void onEnterPopStageWarpGate(Session session, Packet packet) {
    CharacterDao.Character character = this.support.charOf(session);
    String gateName = DomainPacketSupport.readGateName(packet.body());
    log.info(
        "[Game] ★EnterPopStageWarpGate(0x65D5) 踏入副本选择传送门 门名='{}' 角色={} len={} body={}",
        gateName,
        character == null ? "?" : character.name(),
        packet.bodyLength(),
        Hex.toHex(packet.body(), 0, Math.min(packet.bodyLength(), 40)));
    if (character != null) {
      if (!gateName.isBlank()) {
        VillageReturnSync.enterGate(session);
        log.info("[dungeon-return] stage-list gate={} pre-gate report={}", gateName, session.gateReturnPoint());
      }
      StageLicenseSync.publish(this.ctx, session);
    }
  }

  private void onStepInWarpGate(Session session, Packet packet) {
    byte[] body = packet.body();
    String gateName = "";
    if (body != null) {
      int offset = 15;
      if (body.length >= offset + 2) {
        int chars = (body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8);
        if (chars > 0 && offset + 2 + chars * 2 <= body.length) {
          gateName = new String(body, offset + 2, chars * 2, StandardCharsets.UTF_16LE).replace("\u0000", "");
        }
      }
    }
    if (WARP_UPLINK_LOG) {
      log.info("[Game] ★StepInWarpGate(0x75AA) 踏入传送门 门名='{}' len={} body={}",
          gateName, packet.bodyLength(), Hex.toHex(body, 0, Math.min(packet.bodyLength(), 48)));
      log.info("[Game]   （正式端不单独应答 0x75AA；换区应答为随后的 0x9A08。本端切图开关={}）", SECTOR_SWITCH_ENABLED);
    }
  }

  private void onGuideReport(Session session, Packet packet) {
    TutorialProgressSync.Report report = TutorialProgressSync.parseReport(packet.body());
    if (report == null) {
      log.warn("[tutorial-state] rejected malformed 0xD04F report len={}", packet.bodyLength());
      return;
    }
    String playerId = report.playerId();
    String tutorialId = report.tutorialId();
    log.info("[Game] ★GuideReport(0xD04F) 角色='{}' 引导键='{}'", playerId, tutorialId);
    CharacterDao.Character character = this.support.charOf(session);
    if (character == null || !character.name().equals(playerId) || tutorialId.isBlank() || tutorialId.length() > 1023) {
      log.warn("[tutorial-state] rejected report for unmatched character or invalid marker");
      return;
    }
    this.ctx.tutorials().report(character.id(), tutorialId);
    if ("TutorialStage".equals(tutorialId)) {
      if (session.villageEntry()) {
        for (Packet q : new StageBusinessFrames(this.ctx).questTail(session)) {
          this.ctx.sendPacket(session, q);
        }
        log.info("[Game] TutorialStage village route restored persisted quest state");
      } else {
        log.info("[Game]   TutorialStage → 身份帧+A 段改为等 0xFE97(轮1) 下发");
      }
    } else {
      this.ctx.sendPacket(session, new Packet(F_SET_TUTORIAL, TutorialProgressSync.reportBody(playerId, tutorialId)));
      log.info("[tutorial-state] char={} old={} reported marker={} persisted and acknowledged",
          character.id(), this.support.isOldCharacter(session), tutorialId);
    }
  }

  private void onLocationConditionAchieve(Session session, Packet packet) {
    log.info("[Game] LocationConditionAchieve(0xD67A) 位置条件达成上报 len={}（无需应答，仅记录）", packet.bodyLength());
  }

  private void onRequestServerTime(Session session, Packet packet) {
    this.ctx.sendPacket(session, new StageBusinessFrames(this.ctx).clock());
  }
}
