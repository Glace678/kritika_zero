// 【模块职责】验证 L007 加速格二次落点结算、1.5x 冲刺倍率唯一施加以及 modeType 白名单入口校验的确定性回归。
// 【上游入口与下游输出】独立 main 测试类，覆盖 L007MiniGameModeCatalog、L007MiniGameEasterEggSettler 与 L007PartySyncLifecycleGuard。
// 【线程模型与不变量】纯内存单 JVM 确定性验证，无外部数据库或网络依赖，任一断言失败即抛出 AssertionError。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L007 格事件、结算倍率或入场模式校验后运行 org.jfzr.expansion.L007BoostScoringAndModeGuardTest。
package org.jfzr.expansion;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.List;
import org.jfzr.expansion.l007.L007MiniGameEasterEggSettler;
import org.jfzr.expansion.l007.L007MiniGameEasterEggSettler.AntiFarmContext;
import org.jfzr.expansion.l007.L007MiniGameEasterEggSettler.MatchSettlement;
import org.jfzr.expansion.l007.L007MiniGameEasterEggSettler.PlayerRunRecord;
import org.jfzr.expansion.l007.L007MiniGameEasterEggSettler.PlayerSettlement;
import org.jfzr.expansion.l007.L007MiniGameModeCatalog;
import org.jfzr.expansion.l007.L007MiniGameModeCatalog.ModeConfig;
import org.jfzr.expansion.l007.L007MiniGameModeCatalog.ModeKind;
import org.jfzr.expansion.l007.L007MiniGameModeCatalog.TileEventKind;
import org.jfzr.expansion.l007.L007MiniGameModeCatalog.TileStepOutcome;
import org.jfzr.expansion.l007.L007PartySyncLifecycleGuard;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L007BoostScoringAndModeGuardTest {
  private static int assertions;

  private L007BoostScoringAndModeGuardTest() {}

  public static void main(String[] args) {
    testTimeAttackBoost22ToGoalAndSingleSprintMultiplier();
    testTimeAttackBoostSecondaryObstacleAndBonusTiles();
    testObstacleRaceBoost17To19CollisionAndPerfectFinish();
    testValidatePartyEntryModeTypeWhitelist();
    System.out.println(
        "PASS: L007BoostScoringAndModeGuardTest (" + assertions + " assertions passed)");
  }

  private static void testTimeAttackBoost22ToGoalAndSingleSprintMultiplier() {
    ModeConfig sprint = L007MiniGameModeCatalog.resolveByKind(ModeKind.TIME_ATTACK_SPRINT);

    // 1) Boost tile 22 -> 24 (GOAL) must add boost (50) + base goal (150) = 200
    TileStepOutcome boostToGoal = L007MiniGameModeCatalog.evaluateStep(sprint, 20, 2, false, 24_000L);
    check(boostToGoal.eventKind() == TileEventKind.BOOST, "Landing on tile 22 records BOOST event");
    check(boostToGoal.newPosition() == 24 && boostToGoal.reachedGoal(),
        "Tile 22 boost advances to goal tile 24 and marks reachedGoal");
    check(boostToGoal.scoreDelta() == 200,
        "Tile 22 boost to goal awards boost(50) + baseGoal(150) = 200, got " + boostToGoal.scoreDelta());
    check(!boostToGoal.obstacleHit(), "Tile 22 boost to goal has obstacleHit=false");

    // 2) Direct goal tile 24 under 30s returns base goal (150) without pre-multiplying 1.5x
    TileStepOutcome directFastGoal = L007MiniGameModeCatalog.evaluateStep(sprint, 22, 2, false, 24_000L);
    TileStepOutcome directSlowGoal = L007MiniGameModeCatalog.evaluateStep(sprint, 22, 2, false, 35_000L);
    check(directFastGoal.eventKind() == TileEventKind.GOAL && directFastGoal.reachedGoal(),
        "Direct landing on tile 24 records GOAL");
    check(directFastGoal.scoreDelta() == 150 && directSlowGoal.scoreDelta() == 150,
        "evaluateGoalTile returns unmultiplied base goal score 150 regardless of elapsed time");

    // 3) Settlement applies 1.5x exactly once (no 2.25x inflation for direct finish, no -175 deficit for boost finish)
    long nowMs = 1_781_500_000_000L;
    AntiFarmContext gate = new AntiFarmContext(25_000L, nowMs - 120_000L, 0, nowMs, false);
    int preFinishScore = 100;
    PlayerRunRecord boostRunner = new PlayerRunRecord(
        101, 1001, "Boost22", preFinishScore + boostToGoal.scoreDelta(), 0,
        24_000L, 6, 0, 0, boostToGoal.reachedGoal(), gate);
    PlayerRunRecord directRunner = new PlayerRunRecord(
        102, 1002, "Direct24", preFinishScore + directFastGoal.scoreDelta(), 0,
        24_000L, 6, 0, 0, directFastGoal.reachedGoal(), gate);

    MatchSettlement fastSettlement =
        L007MiniGameEasterEggSettler.settle(sprint, List.of(boostRunner, directRunner), nowMs);
    PlayerSettlement boostRes = fastSettlement.rankings().get(0);
    PlayerSettlement directRes = fastSettlement.rankings().get(1);

    // boost: (100 + 200) * 1.5 = 450; direct: (100 + 150) * 1.5 = 375 (NOT 100*1.5 + 150*2.25 = 488)
    check(boostRes.characterId() == 101 && boostRes.finalScore() == 450,
        "Boost22 under 30s settles at exact 1.5x (450), got " + boostRes.finalScore());
    check(directRes.characterId() == 102 && directRes.finalScore() == 375,
        "Direct24 under 30s settles at exact 1.5x (375, no 2.25x), got " + directRes.finalScore());
    check(boostRes.perfectFinish() && directRes.perfectFinish(),
        "Both clean sprint finishers qualify for perfect finish");

    // 4) Over 30s receives 1.0x multiplier
    PlayerRunRecord slowDirect = new PlayerRunRecord(
        103, 1003, "SlowDirect", preFinishScore + directSlowGoal.scoreDelta(), 0,
        35_000L, 6, 0, 0, directSlowGoal.reachedGoal(), gate);
    PlayerRunRecord slowBoost = new PlayerRunRecord(
        104, 1004, "SlowBoost", preFinishScore + boostToGoal.scoreDelta(), 0,
        35_000L, 6, 0, 0, boostToGoal.reachedGoal(), gate);
    MatchSettlement slowSettlement =
        L007MiniGameEasterEggSettler.settle(sprint, List.of(slowBoost, slowDirect), nowMs);
    check(slowSettlement.rankings().get(0).finalScore() == 300,
        "Boost22 over 30s settles at 1.0x (300)");
    check(slowSettlement.rankings().get(1).finalScore() == 250,
        "Direct24 over 30s settles at 1.0x (250)");
  }

  private static void testTimeAttackBoostSecondaryObstacleAndBonusTiles() {
    ModeConfig sprint = L007MiniGameModeCatalog.resolveByKind(ModeKind.TIME_ATTACK_SPRINT);

    // Tile 6 (BOOST) -> 8 (OBSTACLE): 50 - 40 = 10, obstacleHit=true
    TileStepOutcome boostToObs = L007MiniGameModeCatalog.evaluateStep(sprint, 4, 2, false, 10_000L);
    check(boostToObs.newPosition() == 8 && boostToObs.obstacleHit() && boostToObs.scoreDelta() == 10,
        "Sprint boost 6->8 triggers obstacle hit and net score 10");

    // Tile 10 (BOOST) -> 12 (BONUS_GOLD): 50 + 25 = 75, obstacleHit=false
    TileStepOutcome boostToBonus = L007MiniGameModeCatalog.evaluateStep(sprint, 8, 2, false, 10_000L);
    check(boostToBonus.newPosition() == 12 && !boostToBonus.obstacleHit() && boostToBonus.scoreDelta() == 75,
        "Sprint boost 10->12 triggers bonus gold tile for net score 75");

    // Tile 2 (BOOST) -> 4 (NORMAL): remains 50 with no normal-tile double count
    TileStepOutcome boostToNormal = L007MiniGameModeCatalog.evaluateStep(sprint, 0, 2, false, 10_000L);
    check(boostToNormal.newPosition() == 4 && !boostToNormal.obstacleHit() && boostToNormal.scoreDelta() == 50,
        "Sprint boost 2->4 to normal tile keeps boost score 50");
  }

  private static void testObstacleRaceBoost17To19CollisionAndPerfectFinish() {
    ModeConfig obstacle = L007MiniGameModeCatalog.resolveByKind(ModeKind.OBSTACLE_RACE);

    // Undodged boost on 17 -> 19 (OBSTACLE): push back 1 to 18, score 40 - 35 = 5, obstacleHit = true
    TileStepOutcome hit = L007MiniGameModeCatalog.evaluateStep(obstacle, 15, 2, false, 20_000L);
    check(hit.eventKind() == TileEventKind.BOOST, "Landing on tile 17 records BOOST");
    check(hit.obstacleHit(), "Boost 17->19 must record obstacleHit=true");
    check(hit.newPosition() == 18, "Obstacle hit on 19 pushes back 1 tile to 18, got " + hit.newPosition());
    check(hit.scoreDelta() == 5, "Boost(40) + obstacle penalty(-35) = 5, got " + hit.scoreDelta());
    check(!hit.reachedGoal(), "Boost 17->19 does not reach goal");

    // Dodged boost on 17 -> 19: stays at 19, score 40 + 30 = 70, obstacleHit = false
    TileStepOutcome dodged = L007MiniGameModeCatalog.evaluateStep(obstacle, 15, 2, true, 20_000L);
    check(!dodged.obstacleHit() && dodged.newPosition() == 19 && dodged.scoreDelta() == 70,
        "Dodged boost 17->19 avoids hit, stays on 19, and awards 70");

    // Propagated obstacleHitCount prevents perfect finish & easter-egg chest
    long nowMs = 1_781_500_000_000L;
    AntiFarmContext gate = new AntiFarmContext(30_000L, nowMs - 120_000L, 0, nowMs, false);
    PlayerRunRecord collidedRun = new PlayerRunRecord(
        201, 2001, "Hit17To19", 300, 0, 40_000L, 8, 0, hit.obstacleHit() ? 1 : 0, true, gate);
    PlayerRunRecord cleanRun = new PlayerRunRecord(
        202, 2002, "Clean", 300, 0, 40_000L, 8, 0, 0, true, gate);
    MatchSettlement settlement =
        L007MiniGameEasterEggSettler.settle(obstacle, List.of(collidedRun, cleanRun), nowMs);
    PlayerSettlement collidedRes = settlement.rankings().stream()
        .filter(r -> r.characterId() == 201)
        .findFirst()
        .orElseThrow();
    check(!collidedRes.perfectFinish() && collidedRes.easterEggChests().isEmpty(),
        "Obstacle hit from boost 17->19 disqualifies perfect finish and easter-egg chest");
  }

  private static void testValidatePartyEntryModeTypeWhitelist() {
    SessionManager sessions = new SessionManager();
    RoomInviteLobbyService rooms = new RoomInviteLobbyService();
    PartyRuntimeService partyService =
        new PartyRuntimeService(sessions, rooms, st -> true, (peer, pkt) -> {});

    Session leader = createSession(sessions, 501, "Leader501", 5010);
    Session member = createSession(sessions, 502, "Member502", 5020);
    partyService.createParty(leader, "ModeGuardParty", "TownA", 101, "S1", 1, 4, "", false);
    partyService.invite(leader, "Member502");
    partyService.respondInvite(member, 0);

    for (int validMode : new int[] {1, 2, 3}) {
      var res = L007PartySyncLifecycleGuard.validatePartyEntry(partyService, 501, validMode);
      check(res.allowed() && "OK".equals(res.reason()),
          "validatePartyEntry accepts registered modeType=" + validMode);
    }

    for (int invalidMode : new int[] {-1, 0, 4, 5, 500, 1000, 1001}) {
      var res = L007PartySyncLifecycleGuard.validatePartyEntry(partyService, 501, invalidMode);
      check(!res.allowed() && "INVALID_MODE_TYPE".equals(res.reason()),
          "validatePartyEntry rejects unregistered modeType=" + invalidMode);
    }
  }

  private static Session createSession(SessionManager manager, int charId, String name, int serial) {
    Session session = new Session("s-" + charId, new EmbeddedChannel(), Stage.GAME);
    session.account(name);
    session.characterId(charId);
    session.playerSerial(serial);
    manager.add(session);
    return session;
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }
}
