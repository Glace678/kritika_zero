// 【模块职责】L073 公会攻城守卫单测：验证战绩权威校验、跨公会踢人拦截、未入公会/非法 ID 边界与合法放行。
// 【上游入口与下游输出】独立 JDK 21 main 入口测试，直接调用 L073_PvpSiegeAuthGuard 并以断言输出结果。
// 【线程模型与不变量】单线程纯内存断言，不依赖外部数据库或网络，覆盖所有权限与边界矩阵。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L073_PvpSiegeAuthGuard 后必须运行本测试确保零回归。
package org.jfzr.redteam.guards;

public final class L073_PvpSiegeAuthGuardTest {
  private L073_PvpSiegeAuthGuardTest() {}

  public static void main(String[] args) {
    testScoreMutationAuthority();
    testCrossGuildAndPrivilegeDenials();
    testInvalidGuildAndCharacterEdgeCases();
    testLegitimateOfficerKickAndSelfExit();
    testJoinAndWatcherKickHelpers();
    testOfficerGradeParsing();
    System.out.println("PASS: L073_PvpSiegeAuthGuardTest (all 6 suites passed)");
  }

  private static void testScoreMutationAuthority() {
    check(
        !L073_PvpSiegeAuthGuard.allowClientSiegeScoreMutation(false),
        "client OP_REFRESH_SIEGE must be denied from mutating score/step/status");
    check(
        L073_PvpSiegeAuthGuard.allowClientSiegeScoreMutation(true),
        "server-authoritative siege settlement must be allowed to mutate score/step/status");
  }

  private static void testCrossGuildAndPrivilegeDenials() {
    check(
        !L073_PvpSiegeAuthGuard.canManageSiegeEntry(2002L, 2001L, true, 1002L, 1001L),
        "cross-guild officer must not manage or kick target guild entry");
    check(
        !L073_PvpSiegeAuthGuard.canManageSiegeEntry(2002L, 2001L, false, 1002L, 1002L),
        "actor cannot spoof another guildId even for self-targeted action");
    check(
        !L073_PvpSiegeAuthGuard.canManageSiegeEntry(2001L, 2001L, false, 1002L, 1001L),
        "same-guild regular member without officer privilege must not kick teammate");
  }

  private static void testInvalidGuildAndCharacterEdgeCases() {
    check(
        !L073_PvpSiegeAuthGuard.canManageSiegeEntry(0L, 2001L, true, 1002L, 1001L),
        "unguilded actor (actorGuildId=0) must be denied");
    check(
        !L073_PvpSiegeAuthGuard.canManageSiegeEntry(-5L, 2001L, true, 1002L, 1001L),
        "negative actorGuildId must be denied");
    check(
        !L073_PvpSiegeAuthGuard.canManageSiegeEntry(0L, 0L, true, 1001L, 1001L),
        "unguilded self-action with guildId=0 must be denied");
    check(
        !L073_PvpSiegeAuthGuard.canManageSiegeEntry(2001L, 0L, true, 1001L, 1002L),
        "client packet with targetGuildId=0 must be denied");
    check(
        !L073_PvpSiegeAuthGuard.canManageSiegeEntry(2001L, -2001L, true, 1001L, 1002L),
        "client packet with negative targetGuildId must be denied");
    check(
        !L073_PvpSiegeAuthGuard.canManageSiegeEntry(2001L, 2001L, true, 0L, 1002L),
        "invalid actorCharId=0 must be denied");
    check(
        !L073_PvpSiegeAuthGuard.canManageSiegeEntry(2001L, 2001L, true, 1001L, -1L),
        "invalid targetCharId<0 must be denied");
  }

  private static void testLegitimateOfficerKickAndSelfExit() {
    check(
        L073_PvpSiegeAuthGuard.canManageSiegeEntry(2001L, 2001L, true, 1000L, 1001L),
        "same-guild officer must be allowed to kick teammate");
    check(
        L073_PvpSiegeAuthGuard.canManageSiegeEntry(2001L, 2001L, false, 1001L, 1001L),
        "same-guild member must be allowed to voluntarily exit own siege queue");
    check(
        L073_PvpSiegeAuthGuard.canManageSiegeEntry(2001L, 2001L, true, 1000L, 1000L),
        "same-guild officer must be allowed to voluntarily exit own siege queue");
  }

  private static void testJoinAndWatcherKickHelpers() {
    check(
        !L073_PvpSiegeAuthGuard.canJoinSiegeEntry(2002L, 2001L, 1002L),
        "join with spoofed guildId must be denied");
    check(
        !L073_PvpSiegeAuthGuard.canJoinSiegeEntry(0L, 2001L, 1002L),
        "unguilded actor join must be denied");
    check(
        L073_PvpSiegeAuthGuard.canJoinSiegeEntry(2001L, 2001L, 1001L),
        "member joining own server-verified guild must be allowed");

    check(
        !L073_PvpSiegeAuthGuard.canKickSiegeEntry(2001L, 2001L, true, true, 1002L, 1001L),
        "watcher (is_watch=1) must never be allowed to kick combatants");
    check(
        !L073_PvpSiegeAuthGuard.canKickSiegeEntry(2001L, 2001L, true, false, 1001L, 1001L),
        "self-kick must be denied by canKickSiegeEntry");
    check(
        L073_PvpSiegeAuthGuard.canKickSiegeEntry(2001L, 2001L, true, false, 1000L, 1001L),
        "active same-guild officer combatant kick must be allowed");
  }

  private static void testOfficerGradeParsing() {
    check(L073_PvpSiegeAuthGuard.hasOfficerGrade("MASTER"), "MASTER has officer privilege");
    check(L073_PvpSiegeAuthGuard.hasOfficerGrade("MANAGER"), "MANAGER has officer privilege");
    check(L073_PvpSiegeAuthGuard.hasOfficerGrade(" master "), "trimmed lowercase master accepted");
    check(!L073_PvpSiegeAuthGuard.hasOfficerGrade("MEMBER"), "MEMBER has no officer privilege");
    check(!L073_PvpSiegeAuthGuard.hasOfficerGrade(""), "blank grade has no officer privilege");
    check(!L073_PvpSiegeAuthGuard.hasOfficerGrade(null), "null grade has no officer privilege");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L073_PvpSiegeAuthGuardTest failed: " + message);
    }
  }
}
