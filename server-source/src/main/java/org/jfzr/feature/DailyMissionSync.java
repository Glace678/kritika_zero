// 【模块职责】连接日常任务的副本事件与原生任务展示。
// 【上游入口与下游输出】战斗结算转入 stageCleared；使用 DailyMissionService 持久进度。
// 【线程模型与不变量】只把符合已解析条件的真实事件转为进度，不跳过未知规则。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增场景回执要验证事件归属与同日重放。

package org.jfzr.feature;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.DailyMissionWire;
import org.jfzr.protocol.NativeScalarCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.ProgressionSync;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Wire bridge for local to-dos. Unsupported real SDB conditions are never skipped to give a grant.
 */
public final class DailyMissionSync {
  private static final Logger LOG = LoggerFactory.getLogger(DailyMissionSync.class);
  private static final Map<Path, DailyMissionRules> CATALOGS = new HashMap<>();

  private DailyMissionSync() {}

  private static synchronized DailyMissionRules rules(Path path) throws IOException {
    var known = CATALOGS.get(path);
    if (known == null) {
      if (CATALOGS.size() > 8) {
        CATALOGS.clear();
      }

      known = DailyMissionRules.load(path);
      CATALOGS.put(path, known);
    }
    return known;
  }

  private static DailyMissionService service(GameContext gameContext) throws IOException {
    return service(gameContext, Clock.systemUTC());
  }

  private static DailyMissionService service(GameContext gameContext, Clock clock)
      throws IOException {
    return new DailyMissionService(
        gameContext.database(),
        rules(Path.of(gameContext.config().effectiveResourceRoot()).toAbsolutePath().normalize()),
        clock);
  }

  /** No optional catalog means no known daily rule. A later SQL write failure must not be hidden. */
  public static DailyMissionService forStageSettlement(GameContext context) {
    if (!context.database().solo().enabled()) {
      return null;
    }
    try {
      return service(context);
    } catch (IOException missingCatalog) {
      LOG.warn("Daily mission rules unavailable; no daily counter can be derived for this clear", missingCatalog);
      return null;
    }
  }

  private static void publishDailyClaim(
      GameContext gameContext, Session clientSession, DailyMissionService.Claimed grant) {
    for (var item : grant.items()) {
      gameContext.sendPacket(clientSession, new Packet(60812, BackpackSender.buildAcquired(item)));
    }

    GoldSender.send(gameContext, clientSession, grant.gold());
    if (grant.experience() != null && grant.experience().applied()) {
      ProgressionSync.publish(gameContext, clientSession, grant.experience(), 1);
    }
  }

  static void claimDailyMissions(
      GameContext gameContext,
      Session clientSession,
      DailyMissionService missions,
      long owner,
      int missionType,
      java.util.List<String> ids)
      throws Exception {
    var complete = new ArrayList<String>();
    for (String id : ids) {
      if (missionType == 1 && !missions.isOnce(id)) {
        continue;
      }

      DailyMissionService.Claimed grant;
      try {
        grant =
            missionType == 2 && missions.isDailyBox(id)
                ? missions.claimDailyBox(owner, id)
                : missions.claim(owner, id);
      } catch (IllegalArgumentException | RewardInventory.Full rejected) {
        LOG.debug("Daily claim was not committed ({})", rejected.getClass().getSimpleName());
        continue;
      }
      if (grant.granted()) {
        complete.add(id);
        publishDailyClaim(gameContext, clientSession, grant);
      }
    }
    gameContext.sendPacket(clientSession, DailyMissionWire.complete(complete, missions.now()));
    gameContext.sendPacket(clientSession, achievementPacket(missions.achievement(owner)));
    if (!complete.isEmpty()) {
      syncAndPushBattlePass(gameContext, clientSession, owner);
    }
  }

  private static void syncAndPushBattlePass(
      GameContext gameContext, Session clientSession, long owner) {
    if (gameContext == null
        || clientSession == null
        || gameContext.database() == null
        || !gameContext.database().solo().enabled()) {
      return;
    }
    try {
      P12WaveStateDao stateDao = new P12WaveStateDao(gameContext.database());
      Packet push =
          stateDao.runAtomic(
              true,
              conn -> {
                BattlePassRewardService.SeasonConfig active =
                    BattlePassRewardService.resolveActiveSeason(conn);
                BattlePassRewardService.DailySyncResult synced =
                    BattlePassRewardService.syncProgressFromDailyTodo(conn, owner, active);
                return BattlePassRewardService.buildSyncBattlePassPush(
                    conn, owner, active, synced.bpPoints());
              });
      if (push != null) {
        gameContext.sendPacket(clientSession, push);
      }
    } catch (Exception ex) {
      LOG.warn("Battle pass sync push after daily claim failed owner={}", owner, ex);
    }
  }

  static Packet achievementPacket(DailyMissionService.Achievement achievement) {
    return new Packet(
        0x0069,
        new org.jfzr.protocol.PacketWriter()
            .fieldTag("Achievement")
            .u16(30598)
            .u32(achievement.dayPoint())
            .u32(achievement.weekPoint())
            .u32(achievement.weekReward())
            .u32(achievement.userResetCount())
            .u8(achievement.weeklyRewardReceived() ? 1 : 0)
            .toByteArray());
  }

  static Packet resetPacket(boolean weeklyReset) {
    return NativeScalarCodec.encode(
        0xBB7E,
        Map.of(
            "ResetAccountMissionList", weeklyReset,
            "AccountResetType", weeklyReset ? 2L : 1L));
  }

  static void pushAchievement(GameContext gameContext, Session clientSession, long owner)
      throws IOException, SQLException {
    pushAchievement(gameContext, clientSession, owner, Clock.systemUTC());
  }

  static void pushAchievement(
      GameContext gameContext, Session clientSession, long owner, Clock clock)
      throws IOException, SQLException {
    if (!gameContext.database().solo().enabled()) {
      return;
    }
    var achievement = service(gameContext, clock).achievement(owner);
    gameContext.sendPacket(clientSession, achievementPacket(achievement));
  }

  static void pushBoundaryReset(
      GameContext gameContext, Session clientSession, long owner, boolean weeklyReset)
      throws IOException, SQLException {
    pushBoundaryReset(gameContext, clientSession, owner, weeklyReset, Clock.systemUTC());
  }

  static void pushBoundaryReset(
      GameContext gameContext,
      Session clientSession,
      long owner,
      boolean weeklyReset,
      Clock clock)
      throws IOException, SQLException {
    gameContext.sendPacket(clientSession, resetPacket(weeklyReset));
    pushAchievement(gameContext, clientSession, owner, clock);
  }

  private static void handleWeeklyReward(
      GameContext gameContext, Session clientSession, DailyMissionService missions, long owner)
      throws Exception {
    int resultCode = 1;
    try {
      var grant = missions.claimWeeklyReward(owner);
      if (grant.granted()) {
        publishDailyClaim(gameContext, clientSession, grant);
        resultCode = 0;
      }
    } catch (IllegalArgumentException | RewardInventory.Full rejected) {
      LOG.debug("Weekly daily-todo reward rejected ({})", rejected.getClass().getSimpleName());
    }
    gameContext.sendPacket(
        clientSession,
        new Packet(0x6A90, new org.jfzr.protocol.PacketWriter().u32(resultCode).toByteArray()));
    gameContext.sendPacket(clientSession, achievementPacket(missions.achievement(owner)));
  }

  private static void handleResetDailyTodo(
      GameContext gameContext, Session clientSession, DailyMissionService missions, long owner)
      throws Exception {
    int resultCode = 1;
    try {
      if (missions.resetDaily(owner)) {
        resultCode = 0;
      }
    } catch (IllegalArgumentException rejected) {
      LOG.debug("Daily todo reset rejected ({})", rejected.getMessage());
    }
    gameContext.sendPacket(
        clientSession,
        new Packet(0x8671, new org.jfzr.protocol.PacketWriter().u32(resultCode).toByteArray()));
    gameContext.sendPacket(clientSession, achievementPacket(missions.achievement(owner)));
  }

  static boolean tryHandle(GameContext gameContext, Session clientSession, Packet packet) {
    int op = packet.opcode();
    if (op != 0xff4c && op != 0xd3da && op != 0x1537 && op != 0x27e2) {
      return false;
    }

    if (!gameContext.database().solo().enabled()) {
      return false;
    }

    if (!WearSync.selected(gameContext, clientSession)) {
      return true;
    }

    try {
      var missions = service(gameContext);
      long owner = clientSession.characterId();
      if (op == 0x1537) {
        org.jfzr.protocol.NativeRequestEnvelope.payload(packet, 0, 0);
        handleWeeklyReward(gameContext, clientSession, missions, owner);
        return true;
      }
      if (op == 0x27e2) {
        org.jfzr.protocol.NativeRequestEnvelope.payload(packet, 0, 0);
        handleResetDailyTodo(gameContext, clientSession, missions, owner);
        return true;
      }
      var nativeCmd = DailyMissionWire.read(packet);
      if (op == 0xff4c) {
        var accepted = missions.acceptOnce(owner, nativeCmd.ids());
        gameContext.sendPacket(clientSession, DailyMissionWire.accepted(accepted));
      } else {
        // Binary-verified from JFZR.exe (0x0082d5d0 / 0x0238b4a0): DailyTodo::MissionType 1=ONCE,
        // 2=GROUP.
        if (nativeCmd.missionType() != 1 && nativeCmd.missionType() != 2) {
          throw new IllegalArgumentException(
              "Unverified daily claim lane: " + nativeCmd.missionType());
        }
        claimDailyMissions(
            gameContext, clientSession, missions, owner, nativeCmd.missionType(), nativeCmd.ids());
      }
    } catch (RuntimeException runtimeException) {
      throw runtimeException;
    } catch (Exception failure) {
      throw new IllegalStateException("Local daily mission operation failed", failure);
    }
    return true;
  }

  public static void stageCleared(
      GameContext gameContext, Session clientSession, String stage, String run) {
    if (!gameContext.database().solo().enabled()
        || clientSession.characterId() <= 0
        || run == null
        || stage == null) {
      return;
    }

    try {
      service(gameContext)
          .record(
              clientSession.characterId(),
              "clear:" + run,
              DailyMissionRules.Event.STAGE_CLEAR,
              stage);
    } catch (Exception ex) {
      LOG.warn("Local daily progress could not be saved; dungeon settlement remains valid", ex);
    }
  }
}
