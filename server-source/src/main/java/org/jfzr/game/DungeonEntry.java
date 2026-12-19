// 【模块职责】判断角色是否可进入申请的村庄或副本。
// 【上游入口与下游输出】GameHandler 提供原生入口结果和难度，使用角色、StageLicenseDao 与片段可合成性。
// 【线程模型与不变量】依赖当前会话身份和入口状态；拒绝返回空并发相应失败回执。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整等级区间须覆盖许可缺失、难度无效和村庄重复进入。

package org.jfzr.game;

import java.sql.Connection;
import java.util.List;
import java.util.function.Consumer;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.StageLicenseCodec;
import org.jfzr.protocol.StartStagePacket;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class DungeonEntry {
  private static final Logger log = LoggerFactory.getLogger(DungeonEntry.class);

  private DungeonEntry() {}

  public static StageLicenseDao.Stage authorize(
      GameContext gameContext, Session clientSession, StartStagePacket.Result inputResult) {
    return authorize(gameContext, clientSession, inputResult, null);
  }

  /**
   * A single synchronous entrance may use its own level and difficulty read, never an
   * earlier entrance's values. This overload retains the exact same eligibility checks.
   */
  public static StageLicenseDao.Stage authorize(
      GameContext gameContext,
      Session clientSession,
      StartStagePacket.Result inputResult,
      Consumer<FrameInput> accepted) {
    CharacterDao.Character character =
        clientSession.characterId() > 0
            ? gameContext.characters().findById((long) clientSession.characterId())
            : null;
    byte flag = 15;
    String text = "invalid request";
    if (character != null && inputResult != null) {
      StageLicenseDao.Stage currentStage =
          gameContext.stageLicenses().stageByHash(inputResult.handle());
      String currentDifficulty = gameContext.stageLicenses().difficulty(inputResult.difficulty());
      if (currentStage != null && currentDifficulty != null) {
        if ("VILLAGE".equals(currentStage.type()) && clientSession.villageEntry()) {
          if (!currentStage.id().equals(clientSession.currentStage())
              && !gameContext.stageLicenses().refresh(character.id()).stream()
                  .anyMatch(license -> license.stageId().equals(currentStage.id()))) {
            gameContext.sendPacket(
                clientSession,
                new Packet(
                    3695,
                    RoleListBuilder.wstr(
                        "\u5c1a\u672a\u89e3\u9501\u8be5\u57ce\u9547\uff0c\u6240\u9700\u7b49\u7ea7\uff1a"
                            + currentStage.minimumLevel())));
            gameContext.sendPacket(
                clientSession, new Packet(1293, StageLicenseCodec.failure(character.name(), 9)));
            return null;
          }

          return deliver(gameContext, clientSession, inputResult, accepted,
                character, currentStage, currentDifficulty, null);
        }

        if (!"STAGE".equals(currentStage.type())) {
          text = "not a playable dungeon";
        } else if (!gameContext
            .stageLicenses()
            .allowed(character.id(), currentStage.id(), currentDifficulty)) {
          flag = 9;
          text = "stage difficulty not unlocked";
        } else if (!inRange(currentStage.enterLevels(), character.level())) {
          text = "outside configured entry level range";
        } else {
          var pose = practiceEntry(gameContext, clientSession, inputResult, character,
              currentStage.id(), currentDifficulty);
          if (pose != null || hasEntry(gameContext, currentStage.id(), inputResult.difficulty())) {
            logAuthorization(character, inputResult, currentStage, currentDifficulty);
            return deliver(gameContext, clientSession, inputResult, accepted,
                character, currentStage, currentDifficulty, pose);
          }

          text = "no frame binding and content not synthesizable";
        }
      } else {
        text = "unknown stage hash or difficulty";
      }
    }

    gameContext.sendPacket(
        clientSession,
        new Packet(
            1293, StageLicenseCodec.failure(character == null ? "" : character.name(), flag)));
    log.warn(
        "[dungeon-entry] rejected char={} reason={} result={}",
        new Object[] {clientSession.characterId(), text, Integer.valueOf(flag)});
    return null;
  }

  private static VerifiedPracticeEntry.Pose practiceEntry(
      GameContext game, Session owner, StartStagePacket.Result request,
      CharacterDao.Character character, String stage, String difficulty) {
    boolean owned = owner.villageEntry() && owner.accountId() > 0 && owner.accountId() == character.accountId()
        && !owner.shutdownRequested() && !owner.switchChannelRequested();
    boolean ordinary = !request.restart() && !request.intrusionItem() && request.parallelMazeStep() == 0
        && request.affixLevel() == 0 && request.gateName().isBlank() && "NORMAL".equals(difficulty);
    if (!owned || !ordinary) {
      return null;
    }
    return VerifiedPracticeEntry.authorizedPose(game, stage, "Sector01");
  }

  private static StageLicenseDao.Stage deliver(
      GameContext context,
      Session session,
      StartStagePacket.Result request,
      Consumer<FrameInput> accepted,
      CharacterDao.Character character,
      StageLicenseDao.Stage stage,
      String difficulty,
      VerifiedPracticeEntry.Pose pose) {
    if (accepted == null) {
      return stage;
    }
    var frame = new FrameInput(context, session, request, character, stage, difficulty, pose);
    try {
      accepted.accept(frame);
    } finally {
      frame.active = false;
    }
    return stage;
  }

  /** Owned by this dispatch, never retained by the session, a global cache or a later request. */
  public static final class FrameInput {
    private final Thread worker = Thread.currentThread();
    private final GameContext context;
    private final Session owner;
    private final StartStagePacket.Result request;
    private final StageLicenseDao.Stage destination;
    private final long account;
    private final long role;
    private final int level;
    private final String difficulty;
    private final VerifiedPracticeEntry.Pose practicePose;
    private boolean active = true;

    private FrameInput(
        GameContext context, Session owner, StartStagePacket.Result request,
        CharacterDao.Character character, StageLicenseDao.Stage destination, String difficulty,
        VerifiedPracticeEntry.Pose pose) {
      this.context = context;
      this.owner = owner;
      this.request = request;
      this.destination = destination;
      // The gateway wire account is not the persistent role owner key.
      this.account = owner.accountId();
      this.role = character.id();
      this.level = character.level();
      this.difficulty = difficulty;
      this.practicePose = pose;
    }

    public void bindPractice(GameContext game, Session player, StartStagePacket.Result packet) {
      if (practicePose != null) {
        check(game, player, packet);
        VerifiedPracticeEntry.bind(player, practicePose);
      }
    }

    public StageLicenseDao.Stage stage() {
      return destination;
    }

    void check(GameContext game, Session player, StartStagePacket.Result packet) {
      if (Thread.currentThread() != worker || !active || game != context || player != owner || packet != request) {
        throw new IllegalStateException("Entry frame is not part of this dispatch");
      }
      if (role != player.characterId() || account != player.accountId()
          || !destination.id().equals(player.currentStage())
          || request.difficulty() != player.dungeonDifficulty()) {
        throw new IllegalStateException("Entry frame no longer matches the selected stage or role");
      }
    }

    int level() {
      return level;
    }

    String difficulty() {
      return difficulty;
    }
  }

  private static void logAuthorization(
      CharacterDao.Character character,
      StartStagePacket.Result request,
      StageLicenseDao.Stage stage,
      String difficulty) {
    log.info(
        "[dungeon-entry] authorized char={} hash={} stage={} difficulty={} gate={} restart={}",
        new Object[] {
          character.id(),
          request.handleHex(),
          stage.id(),
          difficulty,
          request.gateName(),
          request.restart()
        });
  }

  private static boolean hasEntry(GameContext gameContext, String stage, int difficulty) {
    if (!org.jfzr.combat.ChaosTower.ID.equals(stage)) {
      return hasUsableEntry(gameContext, stage);
    }
    var resources = java.nio.file.Path.of(gameContext.config().effectiveResourceRoot());
    return org.jfzr.combat.ChaosTower.plan(resources).floors().containsKey(difficulty);
  }

  private static boolean hasUsableEntry(GameContext gameContext, String hasUsableEntryKey) {
    try {
      boolean enabled;
      try (Connection connection = gameContext.database().open()) {
        List entries = gameContext.stageInfos().sectors(hasUsableEntryKey);
        if (entries.isEmpty()) {
          return false;
        }

        for (String text : (java.lang.Iterable<String>) (java.lang.Iterable<?>) (entries)) {
          if (!StageSegmentSynthesizer.canSynthesize(
              connection, gameContext.stageInfos(), hasUsableEntryKey, text)) {
            log.info(
                "[dungeon-entry] stage {} sector {} has no PopInfo content",
                hasUsableEntryKey,
                text);
            return false;
          }
        }

        log.info(
            "[dungeon-entry] stage {} will synthesize entry from its own PopInfo content",
            hasUsableEntryKey);
        enabled = true;
      }

      return enabled;
    } catch (Exception failure) {
      log.warn(
          "[dungeon-entry] synthesize check failed for {}: {}",
          hasUsableEntryKey,
          failure.getMessage());
      return false;
    }
  }

  private static boolean inRange(String inRangeKey, int inRangeIndex) {
    if (inRangeKey != null && !inRangeKey.isBlank()) {
      String text = inRangeKey.trim();
      if (text.startsWith("(") && text.endsWith(")")) {
        String[] parts = text.substring(1, text.length() - 1).split(",");

        try {
          return parts.length == 2
              && inRangeIndex >= Integer.parseInt(parts[0].trim())
              && inRangeIndex <= Integer.parseInt(parts[1].trim());
        } catch (NumberFormatException numberFormatException) {
          return false;
        }
      } else {
        return false;
      }
    } else {
      return true;
    }
  }
}
