/* 【模块职责】验证 L073_EventRewardLedgerGuard 的驻留时长核算、一次性完赛凭证与双分录账本拦截不变量。
 * 【上游入口与下游输出】独立调用 L073_EventRewardLedgerGuard 并在隔离临时 SQLite 库验证 economy_double_entry_journal 落账。
 * 【线程模型与不变量】所有用例独占临时数据库并在退出前清理；每项拒绝路径必须显式抛出 BusinessRejectionException。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建后执行 java -ea org.jfzr.redteam.guards.L073_EventRewardLedgerGuardTest。
 */

package org.jfzr.redteam.guards;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12EventSessionService;

/** L073 活动/狩猎领奖守卫单元测试。 */
public final class L073_EventRewardLedgerGuardTest {
  private static int assertions;

  private L073_EventRewardLedgerGuardTest() {}

  public static void main(String[] args) throws Exception {
    verifyStayMinutesRejectionAndApproval();
    verifyClearTokenOneTimeConsumption();
    verifyLedgerRecordedEnforcement();
    verifyDoubleEntryLedgerIntegration();
    System.out.println(
        "{\"l073GuardAssertions\":" + assertions + ",\"status\":\"PASS\"}");
  }

  private static void verifyStayMinutesRejectionAndApproval() {
    long baseMs = 1_735_000_000_000L;

    expectRejected(
        () -> L073_EventRewardLedgerGuard.computeAuthoritativeStayMinutes(baseMs, baseMs, 1),
        "0 分钟驻留必须被拒");
    expectRejected(
        () -> L073_EventRewardLedgerGuard.computeAuthoritativeStayMinutes(
            baseMs, baseMs + 59_999L, 1),
        "不足 1 分钟（59999ms）必须被拒");
    expectRejected(
        () -> L073_EventRewardLedgerGuard.computeAuthoritativeStayMinutes(baseMs, baseMs, 0),
        "调用方传入 minRequiredMinutes=0 时仍强制最小 1 分钟");
    expectRejected(
        () -> L073_EventRewardLedgerGuard.computeAuthoritativeStayMinutes(baseMs, baseMs, -10),
        "调用方传入负 minRequiredMinutes 时仍强制最小 1 分钟");
    expectRejected(
        () -> L073_EventRewardLedgerGuard.computeAuthoritativeStayMinutes(
            baseMs, baseMs - 60_000L, 1),
        "时钟回拨负时长必须被拒");
    expectRejected(
        () -> L073_EventRewardLedgerGuard.computeAuthoritativeStayMinutes(0L, baseMs, 1),
        "入场时间戳为 0 必须被拒");
    expectRejected(
        () -> L073_EventRewardLedgerGuard.computeAuthoritativeStayMinutes(-1L, baseMs, 1),
        "负入场时间戳必须被拒");
    expectRejected(
        () -> L073_EventRewardLedgerGuard.computeAuthoritativeStayMinutes(
            baseMs, baseMs + 29L * 60_000L, 30),
        "29 分钟低于 30 分钟门槛必须被拒");

    int exactOne = L073_EventRewardLedgerGuard.computeAuthoritativeStayMinutes(
        baseMs, baseMs + 60_000L, 0);
    check(exactOne == 1, "满 1 分钟且 minRequiredMinutes<=1 时返回 1");

    int exactThirty = L073_EventRewardLedgerGuard.computeAuthoritativeStayMinutes(
        baseMs, baseMs + 30L * 60_000L, 30);
    check(exactThirty == 30, "满 30 分钟达标放行");

    int extraStay = L073_EventRewardLedgerGuard.computeAuthoritativeStayMinutes(
        baseMs, baseMs + 95L * 60_000L + 45_000L, 30);
    check(extraStay == 95, "95 分 45 秒按整分钟核算为 95");
  }

  private static void verifyClearTokenOneTimeConsumption() {
    Set<String> issuedTokens = ConcurrentHashMap.newKeySet();

    expectRejected(
        () -> L073_EventRewardLedgerGuard.consumeAuthoritativeClearToken(
            "sess-101", "npc_hunting:stage_01", issuedTokens),
        "未签发完赛凭证的狩猎领奖必须被拒");
    expectRejected(
        () -> L073_EventRewardLedgerGuard.consumeAuthoritativeClearToken(
            "sess-101", "minigame:generic", null),
        "null 凭证集合必须被拒");
    expectRejected(
        () -> L073_EventRewardLedgerGuard.consumeAuthoritativeClearToken(
            "", "minigame:generic", issuedTokens),
        "空白会话 ID 必须被拒");
    expectRejected(
        () -> L073_EventRewardLedgerGuard.consumeAuthoritativeClearToken(
            "sess-101", "   ", issuedTokens),
        "空白活动键必须被拒");
    expectRejected(
        () -> L073_EventRewardLedgerGuard.issueAuthoritativeClearToken(
            "sess::101", "minigame:generic", issuedTokens),
        "包含分隔符的会话 ID 必须被拒");

    String huntingToken = L073_EventRewardLedgerGuard.issueAuthoritativeClearToken(
        "sess-101", "npc_hunting:stage_01", issuedTokens);
    check(issuedTokens.contains(huntingToken), "签发后凭证已登记");

    expectRejected(
        () -> L073_EventRewardLedgerGuard.consumeAuthoritativeClearToken(
            "sess-999", "npc_hunting:stage_01", issuedTokens),
        "跨会话盗用完赛凭证必须被拒");
    expectRejected(
        () -> L073_EventRewardLedgerGuard.consumeAuthoritativeClearToken(
            "sess-101", "minigame:generic", issuedTokens),
        "跨活动冒用完赛凭证必须被拒");

    String consumed = L073_EventRewardLedgerGuard.consumeAuthoritativeClearToken(
        "sess-101", "npc_hunting:stage_01", issuedTokens);
    check(huntingToken.equals(consumed), "合法完赛凭证首次消费成功");
    check(!issuedTokens.contains(huntingToken), "消费后凭证已移除");

    expectRejected(
        () -> L073_EventRewardLedgerGuard.consumeAuthoritativeClearToken(
            "sess-101", "npc_hunting:stage_01", issuedTokens),
        "同一完赛凭证重放消费必须被拒");
  }

  private static void verifyLedgerRecordedEnforcement() {
    expectRejected(
        () -> L073_EventRewardLedgerGuard.requireLedgerRecorded(600L, false),
        "发放 +600 金币但未写账本必须被拒");
    expectRejected(
        () -> L073_EventRewardLedgerGuard.requireLedgerRecorded(1L, false),
        "发放 +1 金币但未写账本必须被拒");
    expectRejected(
        () -> L073_EventRewardLedgerGuard.requireLedgerRecorded(-100L, true),
        "负额金币奖励必须被拒");

    L073_EventRewardLedgerGuard.requireLedgerRecorded(0L, false);
    check(true, "0 金币变动允许不写账本");
    L073_EventRewardLedgerGuard.requireLedgerRecorded(600L, true);
    check(true, "正额金币且已写账本正常放行");
  }

  private static void verifyDoubleEntryLedgerIntegration() throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l073-guard-");
    Path dbPath = tempDir.resolve("l073-ledger.db");
    try (Database db = new Database(dbPath.toString());
        Connection conn = db.open()) {
      boolean committed = L073_EventRewardLedgerGuard.recordEventRewardGoldLedger(
          conn,
          9001,
          P12EventSessionService.OP_EVENT_PARKING_VILLAGE,
          "event_parking_village",
          "l073:parking:9001:2026-12-30",
          600L,
          1600L);
      check(committed, "双分录账本落账返回 true");
      check(countJournalRows(conn, "character:9001") == 2, "正额发奖产出 2 行借贷双分录");
      check(sumJournalDelta(conn, "character:9001") == 0L, "借贷双分录净额平衡为 0");

      expectRejected(
          () -> {
            try {
              L073_EventRewardLedgerGuard.recordEventRewardGoldLedger(
                  conn,
                  9001,
                  P12EventSessionService.OP_EVENT_PARKING_VILLAGE,
                  "event_parking_village",
                  "l073:parking:9001:2026-12-30",
                  600L,
                  2200L);
            } catch (Exception failure) {
              if (failure instanceof BusinessRejectionException rejected) {
                throw rejected;
              }
              throw new AssertionError("unexpected exception", failure);
            }
          },
          "重复 requestKey 幂等拦截");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }

  private static int countJournalRows(Connection conn, String sinkAccount) throws Exception {
    String sql = "SELECT COUNT(*) FROM economy_double_entry_journal WHERE sink_account = ?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, sinkAccount);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static long sumJournalDelta(Connection conn, String sinkAccount) throws Exception {
    String sql = "SELECT COALESCE(SUM(delta_amount), 0) FROM economy_double_entry_journal "
        + "WHERE sink_account = ?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, sinkAccount);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : -1L;
      }
    }
  }

  private static void expectRejected(Runnable action, String label) {
    assertions++;
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      return;
    }
    throw new AssertionError("预期抛出 BusinessRejectionException 但被放行: " + label);
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L073_EventRewardLedgerGuardTest 断言失败: " + label);
    }
  }
}
