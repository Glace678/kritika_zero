/* 【模块职责】验证 L073 自动对战双盲揭示门控、服务端熵种子不可预测性及账号级金币上限守卫。
 * 【上游入口与下游输出】独立 main 入口直接调用 L073_AutoBattleFairnessGuard 静态方法，无数据库或文件副作用。
 * 【线程模型与不变量】单 JVM 串行执行，所有断言覆盖单盲掩码、千次随机熵不碰撞、复现一致性与多小号刷金封顶。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 L073_AutoBattleFairnessGuard 后重新编译并运行本类 main。
 */

package org.jfzr.redteam.fuzz;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.redteam.guards.L073_AutoBattleFairnessGuard;

public final class L073_AutoBattleFairnessGuardTest {
  private L073_AutoBattleFairnessGuardTest() {}

  public static void main(String[] args) {
    verifyDoubleBlindRevealGate();
    verifyUnpredictableSeedEntropyAndReplay();
    verifyCappedRewardGoldBoundaries();
    verifyMultiAltAccountGoldFarmingCap();
    System.out.println("PASS: L073_AutoBattleFairnessGuardTest (4/4 passed)");
  }

  private static void verifyDoubleBlindRevealGate() {
    check(!L073_AutoBattleFairnessGuard.shouldRevealOpponentPositions(false, false),
        "neither positioned must hide opponent positions");
    check(!L073_AutoBattleFairnessGuard.shouldRevealOpponentPositions(true, false),
        "host-only positioned must hide opponent positions");
    check(!L073_AutoBattleFairnessGuard.shouldRevealOpponentPositions(false, true),
        "guest-only positioned must hide opponent positions");
    check(L073_AutoBattleFairnessGuard.shouldRevealOpponentPositions(true, true),
        "both positioned must reveal opponent positions");

    List<String> rivalCards = List.of("Card_Strong@0,0", "Card_Tank@1,0");
    check(L073_AutoBattleFairnessGuard.filterOpponentPositions(rivalCards, false, false).isEmpty(),
        "filter must mask when neither positioned");
    check(L073_AutoBattleFairnessGuard.filterOpponentPositions(rivalCards, true, false).isEmpty(),
        "filter must mask when only host positioned");
    check(L073_AutoBattleFairnessGuard.filterOpponentPositions(rivalCards, false, true).isEmpty(),
        "filter must mask when only guest positioned");
    check(L073_AutoBattleFairnessGuard.filterOpponentPositions(rivalCards, true, true).equals(rivalCards),
        "filter must reveal exact opponent cards when both positioned");
    check(L073_AutoBattleFairnessGuard.filterOpponentPositions(null, true, true).isEmpty(),
        "filter must safely return empty list on null input");
  }

  private static void verifyUnpredictableSeedEntropyAndReplay() {
    long baseHash = 0x5A3C_91E7_2F04_8B1DL;
    int trials = 1_000;
    Set<Long> uniqueSeeds = new HashSet<>(trials * 2);
    Set<String> uniqueHexSeeds = new HashSet<>(trials * 2);
    String layout = "101|Stage_Alpha|Card_A@0,0;|Card_B@1,0;";

    for (int i = 0; i < trials; i++) {
      long nonce = L073_AutoBattleFairnessGuard.nextServerNonce();
      long seed = L073_AutoBattleFairnessGuard.deriveUnpredictableSeed(baseHash, nonce);
      uniqueSeeds.add(seed);

      // Replay determinism: same (baseHash, nonce) must yield identical seed.
      long replayed = L073_AutoBattleFairnessGuard.deriveUnpredictableSeed(baseHash, nonce);
      check(seed == replayed, "same baseHash and serverNonce must be replay-deterministic");

      String hex = L073_AutoBattleFairnessGuard.deriveUnpredictableSeedHex(layout, nonce);
      check(hex.length() == 32 && hex.matches("[0-9a-f]{32}"), "hex seed must be 32 lowercase hex chars");
      check(hex.equals(L073_AutoBattleFairnessGuard.deriveUnpredictableSeedHex(layout, nonce)),
          "hex seed must be replay-deterministic");
      uniqueHexSeeds.add(hex);
    }

    check(uniqueSeeds.size() == trials,
        "1000 consecutive server nonces must yield 1000 distinct seeds for same baseHash");
    check(uniqueHexSeeds.size() == trials,
        "1000 consecutive server nonces must yield 1000 distinct hex seeds for same layout");

    long fixedNonce = 0x1122_3344_5566_7788L;
    long seedA = L073_AutoBattleFairnessGuard.deriveUnpredictableSeed(baseHash, fixedNonce);
    long seedB = L073_AutoBattleFairnessGuard.deriveUnpredictableSeed(baseHash ^ 1L, fixedNonce);
    long seedC = L073_AutoBattleFairnessGuard.deriveUnpredictableSeed(baseHash, fixedNonce ^ 1L);
    check(seedA != seedB, "1-bit change in baseHash must change derived seed");
    check(seedA != seedC, "1-bit change in serverNonce must change derived seed");
  }

  private static void verifyCappedRewardGoldBoundaries() {
    // Unrated matches must always yield 0 regardless of cap or request.
    check(L073_AutoBattleFairnessGuard.computeCappedRewardGold(false, 0L, 1_000L, 200L) == 0L,
        "unrated match with remaining cap must return 0");
    check(L073_AutoBattleFairnessGuard.computeCappedRewardGold(false, 0L, Long.MAX_VALUE, 1L) == 0L,
        "unrated match must always return 0");

    // Normal rated match within cap, partial cap, exact cap, and over cap.
    check(L073_AutoBattleFairnessGuard.computeCappedRewardGold(true, 0L, 1_000L, 200L) == 200L,
        "rated match within cap must return requestedGold");
    check(L073_AutoBattleFairnessGuard.computeCappedRewardGold(true, 850L, 1_000L, 200L) == 150L,
        "rated match near cap must truncate to remaining quota");
    check(L073_AutoBattleFairnessGuard.computeCappedRewardGold(true, 1_000L, 1_000L, 200L) == 0L,
        "rated match at exact daily cap must return 0");
    check(L073_AutoBattleFairnessGuard.computeCappedRewardGold(true, 1_500L, 1_000L, 200L) == 0L,
        "rated match over daily cap must return 0");

    // Adversarial zero, negative, and Long overflow boundary inputs.
    check(L073_AutoBattleFairnessGuard.computeCappedRewardGold(true, 0L, 0L, 200L) == 0L,
        "zero dailyCap must return 0");
    check(L073_AutoBattleFairnessGuard.computeCappedRewardGold(true, 0L, -100L, 200L) == 0L,
        "negative dailyCap must return 0");
    check(L073_AutoBattleFairnessGuard.computeCappedRewardGold(true, 0L, 1_000L, 0L) == 0L,
        "zero requestedGold must return 0");
    check(L073_AutoBattleFairnessGuard.computeCappedRewardGold(true, 0L, 1_000L, -50L) == 0L,
        "negative requestedGold must return 0");
    check(L073_AutoBattleFairnessGuard.computeCappedRewardGold(true, -1L, 1_000L, 200L) == 0L,
        "negative accountTodayGold must fail closed with 0");
    check(L073_AutoBattleFairnessGuard.computeCappedRewardGold(true, Long.MIN_VALUE, 1_000L, 200L) == 0L,
        "Long.MIN_VALUE accountTodayGold must fail closed without overflow");
    check(L073_AutoBattleFairnessGuard.computeCappedRewardGold(true, Long.MAX_VALUE, 1_000L, 200L) == 0L,
        "Long.MAX_VALUE accountTodayGold must return 0");
    check(L073_AutoBattleFairnessGuard.computeCappedRewardGold(true, 0L, Long.MAX_VALUE, Long.MAX_VALUE)
        == Long.MAX_VALUE,
        "Long.MAX_VALUE cap and request with 0 today gold must not overflow");
  }

  private static void verifyMultiAltAccountGoldFarmingCap() {
    long dailyCap = 1_000L;
    long accountTodayGold = 0L;
    long[] altRequests = {250L, 250L, 250L, 250L, 250L, 250L};
    boolean[] ratedFlags = {true, false, true, true, true, true};
    long[] expectedGrants = {250L, 0L, 250L, 250L, 250L, 0L};

    for (int i = 0; i < altRequests.length; i++) {
      long granted = L073_AutoBattleFairnessGuard.computeCappedRewardGold(
          ratedFlags[i], accountTodayGold, dailyCap, altRequests[i]);
      check(granted == expectedGrants[i],
          "alt match #" + i + " expected " + expectedGrants[i] + " gold, got " + granted);
      accountTodayGold += granted;
    }

    check(accountTodayGold == dailyCap,
        "total gold across all alts on same account must be capped at " + dailyCap);
    // Additional alt attempt after cap must strictly receive 0.
    check(L073_AutoBattleFairnessGuard.computeCappedRewardGold(true, accountTodayGold, dailyCap, 50L) == 0L,
        "subsequent alt character after account daily cap must receive 0 gold");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }
}
