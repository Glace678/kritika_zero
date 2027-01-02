// 【模块职责】重写并发布玩家引导标记与完成通知。
// 【上游入口与下游输出】GameContext 和 GameHandler 调用，使用角色引导状态，0xF5F6 发送完成标记。
// 【线程模型与不变量】通知与对应角色绑定；已完成的持久标记不是本次新事件。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更标记要对照 TutorialNoticeCodec，并复测初次进城和回登。

package org.jfzr.game;

import java.util.LinkedHashSet;
import java.util.Set;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.CharacterProgressDao;
import org.jfzr.data.dao.CharacterTutorialDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.TutorialNoticeCodec;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class TutorialProgressSync {
  private static final Logger log = LoggerFactory.getLogger(TutorialProgressSync.class);

  private TutorialProgressSync() {}

  public static Packet rewrite(GameContext gameContext, Session clientSession, Packet packet) {
    if (packet.opcode() == 16326 && !clientSession.account().isBlank()) {
      try {
        PacketReader packetReader = new PacketReader(packet.body());
        QuestCodec.readString(packetReader);
        String currentString = QuestCodec.readString(packetReader);
        CharacterDao.Character character =
            gameContext.characters().findByLoginAndName(clientSession.account(), currentString);
        if (character == null) {
          return packet;
        } else {
          CharacterTutorialDao.State currentState = gameContext.tutorials().state(character.id());
          Set<String> sanitizedMarkers =
              sanitizeMarkers(character.id(), currentState.markers());
          byte[] synchronize =
              TutorialNoticeCodec.synchronize(
                  packet.body(), currentState.managed(), sanitizedMarkers);
          log.info(
              "[tutorial-state] char={} name={} tutorialDone={} markers={} snapshot before"
                  + " selection/loading",
              new Object[] {
                character.id(), currentString, currentState.tutorialDone(), sanitizedMarkers
              });
          return new Packet(packet.opcode(), synchronize);
        }
      } catch (IndexOutOfBoundsException | IllegalArgumentException runtimeException) {
        log.warn(
            "[tutorial-state] unsupported snapshot preserved: {}", runtimeException.getMessage());
        return packet;
      }
    } else {
      return packet;
    }
  }

  public static void publishCompletion(
      GameContext gameContext, Session clientSession, String publishCompletionKey) {
    for (String currentText :
        gameContext.tutorials().derivedMarkers((long) clientSession.characterId())) {
      gameContext.sendPacket(
          clientSession, new Packet(62966, reportBody(publishCompletionKey, currentText)));
      log.info(
          "[tutorial-state] char={} completed marker={} synchronized on first village entry",
          clientSession.characterId(),
          currentText);
    }
  }

  public static byte[] reportBody(String reportBodyKey, String inputReportBodyKey) {
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(reportBodyKey))
        .bytes(RoleListBuilder.wstr(inputReportBodyKey))
        .toByteArray();
  }

  static Set<String> sanitizeMarkers(long characterId, Set<String> markers) {
    LinkedHashSet<String> sanitized = new LinkedHashSet<>();
    int invalidCount = 0;
    int overflowCount = 0;
    for (String marker : markers) {
      if (!TutorialNoticeCodec.isValidTutorialId(marker)) {
        invalidCount++;
      } else if (sanitized.size() >= CharacterTutorialDao.MAX_MARKERS_PER_CHARACTER) {
        overflowCount++;
      } else {
        sanitized.add(marker);
      }
    }
    if (invalidCount > 0 || overflowCount > 0) {
      log.warn(
          "[tutorial-state] char={} filtered {} invalid and {} overflow historical markers",
          characterId,
          invalidCount,
          overflowCount);
    }
    return Set.copyOf(sanitized);
  }

  public static Report parseReport(byte[] body) {
    if (body == null || body.length < 4) {
      return null;
    }
    try {
      PacketReader reader = new PacketReader(body);
      String playerId = readWideString(reader, TutorialNoticeCodec.MAX_TUTORIAL_ID_LENGTH + 1);
      String tutorialId = readWideString(reader, TutorialNoticeCodec.MAX_TUTORIAL_ID_LENGTH + 1);
      int trailing = reader.remaining();
      if (trailing != 0 && trailing != 3) {
        return null;
      }
      return new Report(playerId, tutorialId);
    } catch (IndexOutOfBoundsException | IllegalArgumentException ex) {
      return null;
    }
  }

  private static String readWideString(PacketReader reader, int maxUnits) {
    if (reader.remaining() < 2) {
      throw new IllegalArgumentException("Missing string length");
    }
    int units = reader.u16();
    if (units < 1 || units > maxUnits || units * 2 > reader.remaining()) {
      throw new IllegalArgumentException("Invalid string length: " + units);
    }
    byte[] raw = reader.bytes(units * 2);
    if (raw[raw.length - 2] != 0 || raw[raw.length - 1] != 0) {
      throw new IllegalArgumentException("Missing UTF-16LE terminator");
    }
    String text = new String(raw, 0, raw.length - 2, java.nio.charset.StandardCharsets.UTF_16LE);
    if (text.indexOf(0) >= 0) {
      throw new IllegalArgumentException("Embedded NUL terminator");
    }
    return text;
  }

  public static ReturnGate evaluateReturnVillage(
      GameContext ctx, Session session, CharacterDao.Character character) {
    if (character == null) {
      return new ReturnGate(true, false, "no-character");
    }
    CharacterProgressDao.Progress progress = ctx.progress().find(character.id());
    String tutorialStage = resolveTutorialStage(ctx, character, progress);
    return evaluateTutorialCompletion(ctx, session, character, progress, tutorialStage);
  }

  public static ReturnGate evaluateStageAccess(
      GameContext ctx,
      Session session,
      CharacterDao.Character character,
      String targetStageId,
      boolean toVillage) {
    if (character == null) {
      return new ReturnGate(false, false, "no-character");
    }
    CharacterProgressDao.Progress progress = ctx.progress().find(character.id());
    String tutorialStage = resolveTutorialStage(ctx, character, progress);
    if (!toVillage
        && targetStageId != null
        && !targetStageId.isBlank()
        && tutorialStage != null
        && targetStageId.equalsIgnoreCase(tutorialStage)) {
      return new ReturnGate(true, false, "tutorial-stage-self");
    }
    return evaluateTutorialCompletion(ctx, session, character, progress, tutorialStage);
  }

  private static ReturnGate evaluateTutorialCompletion(
      GameContext ctx,
      Session session,
      CharacterDao.Character character,
      CharacterProgressDao.Progress progress,
      String tutorialStage) {
    if (progress != null && progress.tutorialDone()) {
      return new ReturnGate(true, false, "already-done");
    }
    if ("village".equalsIgnoreCase(System.getProperty("jfzr.entryRoute", "tutorial"))) {
      return new ReturnGate(true, true, "village-override");
    }
    boolean inTutorialStage = isInTutorialStage(session, character, tutorialStage);
    boolean settledInSession =
        inTutorialStage && !session.villageEntry() && session.stageRoom().combat().settlementDone();
    boolean clearedInDb = hasTutorialClear(ctx, character.id(), tutorialStage);
    if (settledInSession || clearedInDb) {
      return new ReturnGate(true, true, "tutorial-cleared");
    }
    if (session.villageEntry()) {
      return new ReturnGate(true, false, "already-in-village");
    }
    if (progress != null
        && progress.enterCount() > 0
        && !inTutorialStage
        && character.level() > 1) {
      return new ReturnGate(true, false, "legacy-non-tutorial");
    }
    return new ReturnGate(false, false, "tutorial-incomplete");
  }

  private static String resolveTutorialStage(
      GameContext ctx, CharacterDao.Character character, CharacterProgressDao.Progress progress) {
    if (progress != null
        && progress.tutorialStage() != null
        && !progress.tutorialStage().isBlank()) {
      return progress.tutorialStage();
    }
    return ctx.defaultStageOf(character.classId());
  }

  private static boolean isInTutorialStage(
      Session session, CharacterDao.Character character, String tutorialStage) {
    if (session.villageEntry()) {
      return false;
    }
    String currentStage = session.currentStage();
    if (currentStage == null || currentStage.isBlank()) {
      return character.level() <= 1;
    }
    return tutorialStage != null && tutorialStage.equalsIgnoreCase(currentStage);
  }

  private static boolean hasTutorialClear(GameContext ctx, long characterId, String tutorialStage) {
    if (tutorialStage == null || tutorialStage.isBlank()) {
      return false;
    }
    try {
      return ctx.stageLicenses().hasStageClear(characterId, tutorialStage);
    } catch (RuntimeException failure) {
      log.warn(
          "[tutorial-state] char={} stage={} clear check failed: {}",
          characterId,
          tutorialStage,
          failure.getMessage());
      return false;
    }
  }

  public static record Report(String playerId, String tutorialId) {}

  public static record ReturnGate(boolean allowed, boolean completeTutorial, String reason) {}
}
