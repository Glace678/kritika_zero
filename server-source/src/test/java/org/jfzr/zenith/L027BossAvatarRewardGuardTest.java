/* 【模块职责】验证 BossAvatarEncounterService 领奖前置权威会话终态与参与者白名单防线（L027 对抗回归）。
 * 【上游入口与下游输出】独立 main 入口构造临时 RoleCombatInfo.xml 与临时 SQLite 库，校验内存/DB/跨重启对抗场景。
 * 【线程模型与不变量】仅使用临时目录隔离文件与数据库，测试结束后清理全部临时资源，不触碰线上数据。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改领奖鉴权或参与者登记逻辑后须重跑本测试与 LoopG13ZenithEndgameRegression。
 */

package org.jfzr.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.zenith.BossAvatarEncounterService;
import org.jfzr.feature.zenith.BossAvatarEncounterService.AvatarSession;
import org.jfzr.feature.zenith.BossAvatarEncounterService.BossPhase;
import org.jfzr.feature.zenith.BossAvatarEncounterService.EncounterReward;
import org.jfzr.feature.zenith.BossAvatarEncounterService.PhaseMechanic;

public final class L027BossAvatarRewardGuardTest {
  private static final String TEST_XML =
      """
      <?xml version="1.0" encoding="UTF-8"?>
      <RoleCombatInfo>
        <item>
          <Id value="Boss_Test"/>
          <Role>
            <item>
              <key value="ROLE_ATTACKER_NEAR"/>
              <value value="BossSlash"/>
            </item>
          </Role>
        </item>
      </RoleCombatInfo>
      """;

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void checkRejected(EncounterReward reward, String msg) {
    check(!reward.claimed() && !reward.alreadyClaimed() && reward.gold() == 0 && reward.tokens() == 0,
        msg + " (got=" + reward + ")");
  }

  private static BossAvatarEncounterService newService(Path resourceRoot) throws Exception {
    return BossAvatarEncounterService.loadFromResourceRoot(resourceRoot);
  }

  private static Path prepareTempResourceRoot() throws Exception {
    Path root = Files.createTempDirectory("l027_boss_avatar_res_");
    Path xml = root.resolve("Common").resolve("Database").resolve("RoleCombatInfo.xml");
    Files.createDirectories(xml.getParent());
    Files.writeString(xml, TEST_XML);
    return root;
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      var paths = stream.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }

  public static void main(String[] args) throws Exception {
    Path resRoot = prepareTempResourceRoot();
    Path tempDb = Files.createTempFile("l027_boss_avatar_guard_", ".db");
    try {
      testForgedSessionRejectedInMemoryAndDb(resRoot, tempDb);
      testSoloStrangerBlockedBeforeRealHost(resRoot, tempDb);
      testPartyWhitelistAndCapacity(resRoot, tempDb);
      testTamperedSessionFieldsIgnored(resRoot, tempDb);
      testRestartDedupAndRejectUnclaimedForged(resRoot, tempDb);
      System.out.println("ALL L027 BOSS AVATAR REWARD GUARD TESTS PASSED (5/5)!");
    } finally {
      Files.deleteIfExists(tempDb);
      deleteRecursively(resRoot);
    }
  }

  private static void testForgedSessionRejectedInMemoryAndDb(Path resRoot, Path dbPath)
      throws Exception {
    var svc = newService(resRoot);
    var forged = new AvatarSession(
        "forged-probe-3", "Boss_Test", 7777L, 4,
        1000.0, 0.0, 0.0, true, false, Map.of(),
        BossPhase.DEFEATED, PhaseMechanic.TERMINATED);

    checkRejected(svc.claimEncounterReward(forged, 7777L),
        "内存模式必须拒绝外部直接构造的伪造 DEFEATED 会话");

    try (Database db = new Database(dbPath.toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      checkRejected(svc.claimEncounterReward(db, forged, 7777L),
          "DB 模式必须拒绝外部直接构造的伪造 DEFEATED 会话");
      checkRejected(svc.claimEncounterReward(db, forged, 7777L),
          "伪造会话被拒后不得落库产生 alreadyClaimed");
    }
  }

  private static void testSoloStrangerBlockedBeforeRealHost(Path resRoot, Path dbPath)
      throws Exception {
    var svc = newService(resRoot);
    var memSession = svc.startEncounter("solo-mem-1003", "Boss_Test", 1003L, 1, 1000.0);
    check(!svc.registerChallenger("solo-mem-1003", 7777L),
        "单人局不得允许额外登记陌生人 7777");
    var defeatedMem = svc.applyDamage(memSession, 1200.0, 300.0);

    checkRejected(svc.claimEncounterReward(defeatedMem, 7777L),
        "内存单人局陌生人 7777 抢先领奖必须被拒绝");
    var hostMem = svc.claimEncounterReward(defeatedMem, 1003L);
    check(hostMem.claimed() && !hostMem.alreadyClaimed() && hostMem.gold() == 500 && hostMem.tokens() == 2,
        "内存单人局陌生人被拒后房主 1003 须正常领奖");

    try (Database db = new Database(dbPath.toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      var dbSession = svc.startTrackedEncounter(
          db, "solo-db-1003", "Boss_Test", 1003L, 1, 1000.0, "2026-12-30");
      var defeatedDb = svc.applyDamage(dbSession, 1200.0, 300.0);

      checkRejected(svc.claimEncounterReward(db, defeatedDb, 7777L),
          "DB 单人局陌生人 7777 抢先领奖必须被拒绝且不占用名额");
      var hostDb = svc.claimEncounterReward(db, defeatedDb, 1003L);
      check(hostDb.claimed() && !hostDb.alreadyClaimed() && hostDb.gold() == 500 && hostDb.tokens() == 2,
          "DB 单人局房主 1003 须在陌生人被拒后正常领奖");
    }
  }

  private static void testPartyWhitelistAndCapacity(Path resRoot, Path dbPath) throws Exception {
    var svc = newService(resRoot);
    var party = svc.startEncounter("party-3", "Boss_Test", 2001L, 3, 1000.0);
    check(svc.registerChallenger("party-3", 2001L), "房主重复登记须幂等返回 true");
    check(svc.registerChallenger("party-3", 2002L), "登记第 2 名合法挑战者 2002 须成功");
    check(!svc.registerChallenger("unknown-session", 2003L), "不存在的会话登记挑战者须失败");

    var defeated = svc.applyDamage(party, 3000.0, 1000.0);
    check(!svc.registerChallenger("party-3", 7777L), "击败后不得补登记陌生人 7777");
    checkRejected(svc.claimEncounterReward(defeated, 7777L),
        "组队局中未登记陌生人 7777 即使有剩余名额也必须被拒");

    var r1 = svc.claimEncounterReward(defeated, 2001L);
    var r2 = svc.claimEncounterReward(defeated, 2002L);
    check(r1.claimed() && r1.gold() == 650 && r1.tokens() == 5, "组队房主 2001 领奖须成功");
    check(r2.claimed() && r2.gold() == 650 && r2.tokens() == 5, "已登记队友 2002 领奖须成功");

    // 验证 challengerCount 上限约束
    var party2 = svc.startEncounter("party-cap-2", "Boss_Test", 3001L, 2, 1000.0);
    check(svc.registerChallenger("party-cap-2", 3002L), "2 人局登记第 2 名挑战者须成功");
    check(!svc.registerChallenger("party-cap-2", 3003L), "2 人局超上限登记第 3 人须被拒");
    try (Database db = new Database(dbPath.toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      var defeated2 = svc.applyDamage(party2, 2500.0, 800.0);
      checkRejected(svc.claimEncounterReward(db, defeated2, 3003L),
          "DB 组队局未登记玩家 3003 须被拒");
      var p1 = svc.claimEncounterReward(db, defeated2, 3001L);
      var p2 = svc.claimEncounterReward(db, defeated2, 3002L);
      check(p1.claimed() && p2.claimed(), "DB 组队局已登记成员 3001/3002 均须正常领奖");
    }
  }

  private static void testTamperedSessionFieldsIgnored(Path resRoot, Path dbPath) throws Exception {
    var svc = newService(resRoot);
    var active = svc.startEncounter("tamper-1", "Boss_Test", 4001L, 1, 1000.0);

    // 1. 战斗尚未击败时篡改 phase=DEFEATED / active=false / challengerCount=4
    var fakeDefeated = new AvatarSession(
        "tamper-1", "Boss_Test", 4001L, 4,
        1000.0, 0.0, 0.0, true, false, Map.of(),
        BossPhase.DEFEATED, PhaseMechanic.TERMINATED);
    checkRejected(svc.claimEncounterReward(fakeDefeated, 4001L),
        "真实会话尚未击败时，篡改入参 phase=DEFEATED 必须被拒");

    // 2. 尝试篡改 currentHp=1.0 后调用 applyDamage 速杀
    var fakeLowHp = new AvatarSession(
        "tamper-1", "Boss_Test", 4001L, 1,
        1000.0, 1.0, 0.0, false, true, Map.of(),
        BossPhase.PHASE_1_NORMAL, PhaseMechanic.STANDARD_ASSAULT);
    var afterTinyHit = svc.applyDamage(fakeLowHp, 2.0, 0.0);
    check(afterTinyHit.active() && afterTinyHit.phase() == BossPhase.PHASE_1_NORMAL,
        "篡改 currentHp=1.0 调用 applyDamage 不得绕过权威血量");

    // 3. 真实击败后，传入篡改 challengerCount=4 的会话快照，奖励必须仍按权威单人计算
    var realDefeated = svc.applyDamage(active, 1200.0, 300.0);
    check(!realDefeated.active() && realDefeated.phase() == BossPhase.DEFEATED, "真实击败完成");
    try (Database db = new Database(dbPath.toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      var reward = svc.claimEncounterReward(db, fakeDefeated, 4001L);
      check(reward.claimed() && reward.gold() == 500 && reward.tokens() == 2,
          "即使入参篡改 challengerCount=4，服务端仍须按权威单人发放 gold=500, tokens=2");
    }
  }

  private static void testRestartDedupAndRejectUnclaimedForged(Path resRoot, Path dbPath)
      throws Exception {
    var svc1 = newService(resRoot);
    AvatarSession defeated;
    try (Database db1 = new Database(dbPath.toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      var s = svc1.startTrackedEncounter(
          db1, "restart-solo-5001", "Boss_Test", 5001L, 1, 1000.0, "2026-12-30");
      defeated = svc1.applyDamage(s, 1200.0, 300.0);
      var first = svc1.claimEncounterReward(db1, defeated, 5001L);
      check(first.claimed() && first.gold() == 500 && first.tokens() == 2,
          "重启前房主 5001 首次领奖须成功");
    }

    // 重启新实例 svc2：无内存权威会话
    var svc2 = newService(resRoot);
    try (Database db2 = new Database(dbPath.toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      var dup = svc2.claimEncounterReward(db2, defeated, 5001L);
      check(!dup.claimed() && dup.alreadyClaimed() && dup.gold() == 0 && dup.tokens() == 0,
          "重启后 svc2 对已领玩家 5001 须返回 alreadyClaimed=true");

      checkRejected(svc2.claimEncounterReward(db2, defeated, 7777L),
          "重启后 svc2 对未领陌生人 7777 须拒绝");

      var forgedAfterRestart = new AvatarSession(
          "forged-after-restart", "Boss_Test", 7777L, 4,
          1000.0, 0.0, 0.0, true, false, Map.of(),
          BossPhase.DEFEATED, PhaseMechanic.TERMINATED);
      checkRejected(svc2.claimEncounterReward(db2, forgedAfterRestart, 7777L),
          "重启后 svc2 对未领伪造会话须拒绝");
    }
  }
}
