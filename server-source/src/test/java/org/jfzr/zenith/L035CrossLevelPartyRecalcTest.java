/* 【模块职责】L035 跨级平衡引擎队伍动态重算与退队增益即时撤回专项回归测试。
 * 【上游入口与下游输出】独立 main() 入口，基于临时 XML 构造引擎并校验退队/断线撤回、锚点单调下降、幂等性、非法输入与并发安全。
 * 【线程模型与不变量】隔离临时目录运行，运行后自动清理；绝不修改原版资源文件或持久化数据库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅覆盖 CrossLevelBalanceEngine 队伍级公开契约，修改引擎后须复跑本套件与 LoopG13ZenithEndgameRegression。
 */

package org.jfzr.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.feature.zenith.CrossLevelBalanceEngine;
import org.jfzr.feature.zenith.CrossLevelBalanceEngine.PartyBalanceSnapshot;
import org.jfzr.feature.zenith.CrossLevelBalanceEngine.PartyMemberInput;
import org.jfzr.feature.zenith.CrossLevelBalanceEngine.ScaledCombatStats;

public final class L035CrossLevelPartyRecalcTest {
  private static final List<String> CURVE_FIELDS =
      List.of(
          "AttackPower",
          "Armor",
          "MaxHp",
          "MaxMp",
          "CriticalRating",
          "CriticalDamageRatePlusToMonster",
          "CriticalDamageRate",
          "DamagePlus",
          "DamagePlusRate",
          "HitRating",
          "EvadeRating",
          "AttackSpeed",
          "MoveSpeed");

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void checkNear(double actual, double expected, String msg) {
    if (Math.abs(actual - expected) > 1e-9) {
      throw new AssertionError("FAIL: " + msg + " (actual=" + actual + ", expected=" + expected + ")");
    }
  }

  private static void checkThrowsIae(Runnable action, String msg) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("FAIL: " + msg);
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l035-cross-level-");
    try {
      Path xmlPath =
          tmpDir.resolve("Common").resolve("Database").resolve("StageCorrectSettingInfo.xml");
      Files.createDirectories(xmlPath.getParent());
      writeCrossLevelXml(xmlPath);
      CrossLevelBalanceEngine engine = CrossLevelBalanceEngine.loadFromResourceRoot(tmpDir);

      testCarryDepartureAndDisconnectRevokesBuff(engine);
      testMultiMemberGradientDepartureAndGapThreshold(engine);
      testDuplicateDepartureIdempotencyAndImmutability(engine);
      testInvalidInputsRejected(engine);
      testExtremeBaseStatsClampedAfterDepartureAndDisconnect(engine);
      testConcurrentRecalculationNoDataRace(engine);

      System.out.println(
          "PASS L035CrossLevelPartyRecalcTest: revoke=OK gradient=OK idempotent=OK"
              + " validation=OK extremeClamp=OK concurrency=OK");
    } finally {
      try (var stream = Files.walk(tmpDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static PartyMemberInput member(long id, int level) {
    return new PartyMemberInput(id, level, 100.0, 50.0, 1000.0, 400.0, 20.0, 1.0, 1.0);
  }

  private static void assertUnscaled(ScaledCombatStats stats, PartyMemberInput input, int expectedAnchor) {
    check(stats != null, "Expected stats for character " + input.characterId());
    check(stats.anchorLevel() == expectedAnchor, "Unscaled anchor should match member effective level");
    checkNear(stats.attackPower(), input.baseAtk(), "AttackPower should revert to 1.0x");
    checkNear(stats.armor(), input.baseArmor(), "Armor should revert to 1.0x");
    checkNear(stats.maxHp(), input.baseHp(), "MaxHp should revert to 1.0x");
    checkNear(stats.maxMp(), input.baseMp(), "MaxMp should revert to 1.0x");
    checkNear(stats.criticalRating(), input.baseCrit(), "CriticalRating should revert to 1.0x");
    checkNear(stats.attackSpeed(), input.baseAtkSpd(), "AttackSpeed should revert to 1.0x");
    checkNear(stats.moveSpeed(), input.baseMoveSpd(), "MoveSpeed should revert to 1.0x");
    checkNear(stats.contributionWeight(), 1.0, "ContributionWeight should revert to 1.0");
    check(!stats.dropProtected(), "dropProtected must be false after buff revocation");
  }

  private static void testCarryDepartureAndDisconnectRevokesBuff(CrossLevelBalanceEngine engine) {
    PartyMemberInput carry = member(1001L, 75);
    PartyMemberInput lowbie = member(1002L, 15);
    PartyBalanceSnapshot initial = engine.evaluateParty(List.of(carry, lowbie));
    check(initial.revision() == 1L, "Initial snapshot revision must be 1");
    check(initial.anchorLevel() == 75 && initial.crossLevelActive(), "Lv75+Lv15 activates Lv75 anchor");
    ScaledCombatStats boosted = initial.statsFor(1002L);
    check(boosted.anchorLevel() == 75 && boosted.dropProtected(), "Lv15 lowbie boosted and dropProtected");
    check(boosted.attackPower() > lowbie.baseAtk() * 2.0, "Lv15 lowbie receives scaled attack buff");

    PartyBalanceSnapshot afterLeave = engine.removeMember(initial, 1001L);
    check(afterLeave.revision() == 2L, "Departure must monotonically increment revision");
    check(afterLeave.anchorLevel() == 15 && !afterLeave.crossLevelActive(), "Anchor drops back to Lv15");
    check(afterLeave.memberCount() == 1 && afterLeave.statsFor(1001L) == null, "Carry removed cleanly");
    assertUnscaled(afterLeave.statsFor(1002L), lowbie, 15);

    PartyBalanceSnapshot afterDisconnect = engine.onMemberDisconnected(initial, 1001L);
    check(afterDisconnect.revision() == 2L && !afterDisconnect.crossLevelActive(),
        "Disconnect immediately revokes cross-level scaling");
    assertUnscaled(afterDisconnect.statsFor(1002L), lowbie, 15);

    // Original immutable snapshot remains untouched
    check(initial.memberCount() == 2 && initial.statsFor(1002L).dropProtected(),
        "Previous snapshot must remain immutable");
  }

  private static void testMultiMemberGradientDepartureAndGapThreshold(CrossLevelBalanceEngine engine) {
    PartyMemberInput m75 = member(2001L, 75);
    PartyMemberInput m60 = member(2002L, 60);
    PartyMemberInput m40 = member(2003L, 40);
    PartyMemberInput m15 = member(2004L, 15);

    PartyBalanceSnapshot s1 = engine.evaluateParty(List.of(m75, m60, m40, m15));
    check(s1.anchorLevel() == 75 && s1.crossLevelActive(), "4-member anchor starts at 75");

    PartyBalanceSnapshot s2 = engine.recalculateAfterDeparture(s1, 2001L);
    check(s2.revision() == 2L && s2.anchorLevel() == 60 && s2.crossLevelActive(),
        "Anchor drops strictly 75 -> 60 after Lv75 departs");
    check(s2.statsFor(2004L).attackPower() < s1.statsFor(2004L).attackPower(),
        "Lv15 scaled attack decreases when anchor drops 75 -> 60");

    PartyBalanceSnapshot s3 = engine.recalculateAfterDeparture(s2, 2002L);
    check(s3.revision() == 3L && s3.anchorLevel() == 40 && s3.crossLevelActive(),
        "Anchor drops strictly 60 -> 40 after Lv60 departs");
    check(s3.statsFor(2004L).attackPower() < s2.statsFor(2004L).attackPower(),
        "Lv15 scaled attack decreases when anchor drops 60 -> 40");

    PartyBalanceSnapshot s4 = engine.recalculateAfterDeparture(s3, 2003L);
    check(s4.revision() == 4L && s4.anchorLevel() == 15 && !s4.crossLevelActive(),
        "Anchor drops strictly 40 -> 15 and disables cross-level when solo");
    assertUnscaled(s4.statsFor(2004L), m15, 15);

    PartyBalanceSnapshot s5 = engine.recalculateAfterDeparture(s4, 2004L);
    check(s5.revision() == 5L && s5.anchorLevel() == 0 && s5.isEmpty() && !s5.crossLevelActive(),
        "Empty party resets anchor to 0");

    // Level gap < 5 after carry leaves revokes cross-level scaling even with >= 2 survivors
    PartyMemberInput m74 = member(3001L, 74);
    PartyMemberInput m70 = member(3002L, 70);
    PartyBalanceSnapshot closeBefore = engine.evaluateParty(List.of(m75, m74, m70));
    check(closeBefore.crossLevelActive() && closeBefore.statsFor(3002L).dropProtected(),
        "Lv75+Lv74+Lv70 activates cross-level with Lv70 dropProtected");
    PartyBalanceSnapshot closeAfter = engine.recalculateAfterDeparture(closeBefore, 2001L);
    check(closeAfter.anchorLevel() == 74 && !closeAfter.crossLevelActive(),
        "Lv74+Lv70 level gap (4 < 5) immediately revokes cross-level scaling");
    assertUnscaled(closeAfter.statsFor(3001L), m74, 74);
    assertUnscaled(closeAfter.statsFor(3002L), m70, 70);
  }

  private static void testDuplicateDepartureIdempotencyAndImmutability(CrossLevelBalanceEngine engine) {
    PartyMemberInput m75 = member(4001L, 75);
    PartyMemberInput m15 = member(4002L, 15);
    PartyBalanceSnapshot s1 = engine.evaluateParty(List.of(m75, m15));
    PartyBalanceSnapshot s2 = engine.recalculateAfterDeparture(s1, 4001L);
    PartyBalanceSnapshot s3 = engine.recalculateAfterDeparture(s2, 4001L);
    PartyBalanceSnapshot sUnknown = engine.recalculateAfterDeparture(s2, 9999L);

    check(s3.equals(s2) && s3.revision() == s2.revision(),
        "Duplicate departure must be strictly idempotent");
    check(sUnknown.equals(s2) && sUnknown.revision() == s2.revision(),
        "Departing non-existent member must be idempotent");

    boolean activeMapImmutable = false;
    try {
      s2.activeMembers().put(999L, m75);
    } catch (UnsupportedOperationException expected) {
      activeMapImmutable = true;
    }
    check(activeMapImmutable, "activeMembers map in snapshot must be unmodifiable");

    boolean statsMapImmutable = false;
    try {
      s2.scaledStats().clear();
    } catch (UnsupportedOperationException expected) {
      statsMapImmutable = true;
    }
    check(statsMapImmutable, "scaledStats map in snapshot must be unmodifiable");
  }

  private static void testInvalidInputsRejected(CrossLevelBalanceEngine engine) {
    checkThrowsIae(() -> member(5001L, 0), "originalLevel == 0 must throw IAE");
    checkThrowsIae(() -> member(5001L, -1), "originalLevel == -1 must throw IAE");
    checkThrowsIae(() -> member(5001L, Integer.MIN_VALUE), "Integer.MIN_VALUE level must throw IAE");
    checkThrowsIae(() -> member(0L, 15), "characterId == 0 must throw IAE");
    checkThrowsIae(() -> member(-7L, 15), "negative characterId must throw IAE");
    checkThrowsIae(
        () -> new PartyMemberInput(5001L, 15, 0.0, 50.0, 1000.0, 400.0, 20.0, 1.0, 1.0),
        "zero baseAtk must throw IAE");
    checkThrowsIae(
        () -> new PartyMemberInput(5001L, 15, 100.0, -5.0, 1000.0, 400.0, 20.0, 1.0, 1.0),
        "negative baseArmor must throw IAE");
    checkThrowsIae(
        () -> new PartyMemberInput(5001L, 15, 100.0, 50.0, Double.NaN, 400.0, 20.0, 1.0, 1.0),
        "NaN baseHp must throw IAE");
    checkThrowsIae(
        () -> new PartyMemberInput(5001L, 15, 100.0, 50.0, 1000.0, Double.POSITIVE_INFINITY, 20.0, 1.0, 1.0),
        "Infinity baseMp must throw IAE");

    PartyMemberInput validA = member(5002L, 75);
    PartyMemberInput dupA = member(5002L, 15);
    checkThrowsIae(() -> engine.evaluateParty(null), "null collection must throw IAE");
    checkThrowsIae(() -> engine.evaluateParty(Arrays.asList(validA, null)), "null element must throw IAE");
    checkThrowsIae(() -> engine.evaluateParty(List.of(validA, dupA)), "duplicate characterId must throw IAE");

    PartyBalanceSnapshot snap = engine.evaluateParty(List.of(validA));
    checkThrowsIae(() -> engine.recalculateAfterDeparture(null, 5002L), "null snapshot must throw IAE");
    checkThrowsIae(() -> engine.recalculateAfterDeparture(snap, 0L), "zero departedCharacterId must throw IAE");
    checkThrowsIae(() -> engine.recalculateAfterDeparture(snap, -9L), "negative departedCharacterId must throw IAE");
  }

  private static void assertClampedExtreme(
      ScaledCombatStats actual, ScaledCombatStats before, int expectedAnchor, String label) {
    double statCap = CrossLevelBalanceEngine.MAX_SCALED_COMBAT_STAT;
    double speedCap = CrossLevelBalanceEngine.MAX_SCALED_SPEED;
    check(actual != null, label + ": stats must not be null");
    check(actual.anchorLevel() == expectedAnchor, label + ": anchorLevel mismatch");
    check(!actual.dropProtected(), label + ": dropProtected must be false");
    checkNear(actual.contributionWeight(), 1.0, label + ": contributionWeight must be 1.0");
    check(Double.isFinite(actual.attackPower())
        && actual.attackPower() <= statCap && actual.attackPower() <= before.attackPower(),
        label + ": attackPower must stay <= cap and never spike");
    check(Double.isFinite(actual.armor())
        && actual.armor() <= statCap && actual.armor() <= before.armor(),
        label + ": armor must stay <= cap and never spike");
    check(Double.isFinite(actual.maxHp())
        && actual.maxHp() <= statCap && actual.maxHp() <= before.maxHp(),
        label + ": maxHp must stay <= cap and never spike");
    check(Double.isFinite(actual.maxMp())
        && actual.maxMp() <= statCap && actual.maxMp() <= before.maxMp(),
        label + ": maxMp must stay <= cap and never spike");
    check(Double.isFinite(actual.criticalRating())
        && actual.criticalRating() <= statCap && actual.criticalRating() <= before.criticalRating(),
        label + ": criticalRating must stay <= cap and never spike");
    check(Double.isFinite(actual.attackSpeed())
        && actual.attackSpeed() <= speedCap && actual.attackSpeed() <= before.attackSpeed(),
        label + ": attackSpeed must stay <= cap and never spike");
    check(Double.isFinite(actual.moveSpeed())
        && actual.moveSpeed() <= speedCap && actual.moveSpeed() <= before.moveSpeed(),
        label + ": moveSpeed must stay <= cap and never spike");
  }

  private static void testExtremeBaseStatsClampedAfterDepartureAndDisconnect(
      CrossLevelBalanceEngine engine) {
    PartyMemberInput carry = member(6001L, 75);
    PartyMemberInput extremeLowbie =
        new PartyMemberInput(6002L, 15, 1e308, 1e308, 1e308, 1e308, 1e308, 1e308, 1e308);

    PartyBalanceSnapshot initial = engine.evaluateParty(List.of(carry, extremeLowbie));
    check(initial.crossLevelActive() && initial.anchorLevel() == 75,
        "Lv75+Lv15 extreme member activates cross-level");
    ScaledCombatStats boosted = initial.statsFor(6002L);
    check(boosted.attackPower() == CrossLevelBalanceEngine.MAX_SCALED_COMBAT_STAT,
        "Boosted extreme attackPower clamped to MAX_SCALED_COMBAT_STAT");
    check(boosted.attackSpeed() == CrossLevelBalanceEngine.MAX_SCALED_SPEED,
        "Boosted extreme attackSpeed clamped to MAX_SCALED_SPEED");

    PartyBalanceSnapshot afterDeparture = engine.recalculateAfterDeparture(initial, 6001L);
    check(!afterDeparture.crossLevelActive() && afterDeparture.anchorLevel() == 15,
        "Carry departure revokes cross-level for extreme member");
    assertClampedExtreme(afterDeparture.statsFor(6002L), boosted, 15, "recalculateAfterDeparture");

    PartyBalanceSnapshot afterDisconnect = engine.onMemberDisconnected(initial, 6001L);
    check(!afterDisconnect.crossLevelActive() && afterDisconnect.anchorLevel() == 15,
        "Carry disconnect revokes cross-level for extreme member");
    assertClampedExtreme(afterDisconnect.statsFor(6002L), boosted, 15, "onMemberDisconnected");

    PartyBalanceSnapshot solo = engine.evaluateParty(List.of(extremeLowbie));
    check(!solo.crossLevelActive() && solo.anchorLevel() == 15, "Solo extreme member unscaled");
    assertClampedExtreme(solo.statsFor(6002L), boosted, 15, "solo evaluateParty");
  }

  private static void testConcurrentRecalculationNoDataRace(CrossLevelBalanceEngine engine)
      throws Exception {
    int threads = 8;
    int iterations = 250;
    CountDownLatch startGate = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    List<Future<?>> futures = new ArrayList<>();
    try {
      for (int t = 0; t < threads; t++) {
        int workerId = t;
        futures.add(
            pool.submit(
                () -> {
                  try {
                    startGate.await();
                  } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(interrupted);
                  }
                  long baseId = 10_000L + workerId * 100L;
                  PartyMemberInput carry = member(baseId + 1, 75);
                  PartyMemberInput mid = member(baseId + 2, 50);
                  PartyMemberInput low = member(baseId + 3, 15);
                  for (int i = 0; i < iterations; i++) {
                    PartyBalanceSnapshot s1 = engine.evaluateParty(List.of(carry, mid, low));
                    check(s1.anchorLevel() == 75 && s1.crossLevelActive(), "Concurrent s1 anchor=75");
                    PartyBalanceSnapshot s2 = engine.recalculateAfterDeparture(s1, baseId + 1);
                    check(s2.revision() == 2L && s2.anchorLevel() == 50 && s2.crossLevelActive(),
                        "Concurrent s2 anchor=50");
                    PartyBalanceSnapshot s3 = engine.onMemberDisconnected(s2, baseId + 2);
                    check(s3.revision() == 3L && s3.anchorLevel() == 15 && !s3.crossLevelActive(),
                        "Concurrent s3 anchor=15");
                    assertUnscaled(s3.statsFor(baseId + 3), low, 15);
                  }
                }));
      }
      startGate.countDown();
      for (Future<?> future : futures) {
        future.get(15, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
    }
  }

  private static void writeCrossLevelXml(Path path) throws Exception {
    StringBuilder xml = new StringBuilder();
    xml.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
    xml.append("<Root><StageCorrectSettingList>\n");
    for (int level = CrossLevelBalanceEngine.MIN_LEVEL;
        level <= CrossLevelBalanceEngine.MAX_LEVEL;
        level++) {
      xml.append("<item><key value=\"").append(level).append("\"/><value>");
      for (String field : CURVE_FIELDS) {
        xml.append("<item><key value=\"")
            .append(field)
            .append("\"/><value value=\"")
            .append(level * 10.0)
            .append("\"/></item>");
      }
      xml.append("</value></item>\n");
    }
    xml.append("</StageCorrectSettingList></Root>\n");
    Files.writeString(path, xml.toString());
  }
}
