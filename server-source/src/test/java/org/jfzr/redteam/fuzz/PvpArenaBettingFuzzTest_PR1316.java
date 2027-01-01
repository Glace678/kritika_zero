/* 【模块职责】复现 P7_EVENT_PARKING_ZERO_MINUTES_NO_LEDGER 实弹缺陷并对 L073 守卫执行边界模糊测试。
 * 【上游入口与下游输出】在隔离临时 SQLite 库中驱动 P12WaveHandlers 与 L073_EventRewardLedgerGuard，校验无账本发钱复现及守卫阻断率。
 * 【线程模型与不变量】采用固定种子确保可重复执行，独占临时库并在退出前关闭批引擎与清理文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建后执行 java -ea org.jfzr.redteam.fuzz.PvpArenaBettingFuzzTest。
 */

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12EventConfigStore;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12SocialActivityEventService;
import org.jfzr.feature.P12WaveHandlers;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L073_EventRewardLedgerGuard;
import org.jfzr.session.Session;

/** P7 实弹复现与 L073 活动/狩猎领奖守卫模糊测试。 */
public final class PvpArenaBettingFuzzTest_PR1316 {
  private static final int CHAR_PROBE = 9701;
  private static final long INITIAL_GOLD = 1_000L;
  private static int assertions;

  private PvpArenaBettingFuzzTest_PR1316() {}

  public static void main(String[] args) throws Exception {
    reproduceP7ZeroMinutesNoLedgerAndVerifyGuard();
    fuzzStayMinutesBoundaryCases();
    fuzzClearTokenAndLedgerCases();
    System.out.println(
        "{\"pvpArenaBettingFuzzAssertions\":" + assertions + ",\"status\":\"PASS\"}");
  }

  private static void reproduceP7ZeroMinutesNoLedgerAndVerifyGuard() throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-p7-l073-");
    Path dbPath = tempDir.resolve("p7-probe.db");
    try (Database database = new Database(dbPath.toString())) {
      try {
        seedProbeWorld(database);
        P12WaveStateDao dao = new P12WaveStateDao(database);
        P12EventConfigStore.configureWindow(
            dao, P12SocialActivityEventService.EVENT_KEY_PARKING_VILLAGE, true, 0L, 0L);

        Session probeSession = new Session("p7-probe-" + CHAR_PROBE, null, null);
        probeSession.characterId(CHAR_PROBE);
        probeSession.accountId(7001L);
        probeSession.account("ProbeAcc");
        probeSession.playerSerial(70_000 + CHAR_PROBE);

        long goldBefore = readGold(database, CHAR_PROBE);
        check(goldBefore == INITIAL_GOLD, "探针初始金币为 1000");

        // 1) 验证 P7 修复：0x1B0B 现网路径已接入在村状态与服务端驻留时长校验，拒绝 0 分钟领奖且零发金
        Map<String, Object> rejectedOutsideVillage = P12WaveHandlers.applyBusinessLogic(
            dao,
            probeSession,
            P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_PARKING_VILLAGE),
            new Packet(
                P12EventSessionService.OP_EVENT_PARKING_VILLAGE,
                new PacketWriter().u32(0).toByteArray()));
        check(asInt(rejectedOutsideVillage, "Result") == 1, "P7 修复：非村庄状态拒绝 0x1B0B 领奖");
        probeSession.villageEntry(true);
        probeSession.villageEnteredAtMillis(System.currentTimeMillis());
        Map<String, Object> rejectedZeroStay = P12WaveHandlers.applyBusinessLogic(
            dao,
            probeSession,
            P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_PARKING_VILLAGE),
            new Packet(
                P12EventSessionService.OP_EVENT_PARKING_VILLAGE,
                new PacketWriter().u32(0).toByteArray()));
        long goldAfterGuarded = readGold(database, CHAR_PROBE);
        int ledgerRowsGuarded = countJournalRowsSafe(database);
        check(asInt(rejectedZeroStay, "Result") == 1, "P7 修复：在村 0 分钟拒绝 0x1B0B 领奖");
        check(goldAfterGuarded == INITIAL_GOLD, "P7 修复：0 分钟请求零发金 (保持 1000)");
        check(ledgerRowsGuarded == 0, "P7 修复：拒绝路径不写入双分录账本 (0 行)");

        // 2) 验证 L073 守卫 100% 阻断同类 0 分钟请求与无账本提交
        long enteredAtMs = 1_735_500_000_000L;
        expectRejected(
            () -> L073_EventRewardLedgerGuard.computeAuthoritativeStayMinutes(
                enteredAtMs, enteredAtMs, 1),
            "L073 守卫阻断 stayMinutes=0 领奖");
        expectRejected(
            () -> L073_EventRewardLedgerGuard.requireLedgerRecorded(
                P12SocialActivityEventService.PARKING_VILLAGE_GOLD_REWARD, false),
            "L073 守卫阻断无账本正额发金");

        // 3) 验证合法驻留 + 双分录落账闭环（ledgerRows > 0 且余额对齐）
        int authoritativeStay = L073_EventRewardLedgerGuard.computeAuthoritativeStayMinutes(
            enteredAtMs, enteredAtMs + 30L * 60_000L, 30);
        check(authoritativeStay == 30, "合法驻留 30 分钟核算通过");
        try (Connection conn = database.open()) {
          boolean committed = L073_EventRewardLedgerGuard.recordEventRewardGoldLedger(
              conn,
              CHAR_PROBE,
              P12EventSessionService.OP_EVENT_PARKING_VILLAGE,
              "event_parking_village",
              "p7-guarded:parking:" + CHAR_PROBE + ":2026-12-30",
              P12SocialActivityEventService.PARKING_VILLAGE_GOLD_REWARD,
              goldAfterGuarded + P12SocialActivityEventService.PARKING_VILLAGE_GOLD_REWARD);
          check(committed, "L073 守卫双分录落账成功");
        }
        check(countJournalRowsSafe(database) == 2, "合法发奖产出双分录记录 (ledgerRows=2 > 0)");
      } finally {
        P12WaveRouter.shutdownBatchEngine(database);
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }

  private static void fuzzStayMinutesBoundaryCases() {
    Random random = new Random(0x0073_0001L);
    long baseMs = 1_735_600_000_000L;
    for (int i = 0; i < 120; i++) {
      int minReq = random.nextInt(65) - 5; // 覆盖 [-5, 59]
      int effectiveMin = Math.max(1, minReq);
      long skewMs = -1L - random.nextInt(300_000);
      expectRejected(
          () -> L073_EventRewardLedgerGuard.computeAuthoritativeStayMinutes(
              baseMs, baseMs + skewMs, minReq),
          "模糊测试负时长拒绝 #" + i);

      long shortMs = (effectiveMin - 1L) * 60_000L + random.nextInt(60_000);
      expectRejected(
          () -> L073_EventRewardLedgerGuard.computeAuthoritativeStayMinutes(
              baseMs, baseMs + shortMs, minReq),
          "模糊测试未达门槛拒绝 #" + i);

      int extraMinutes = random.nextInt(240);
      long validMs = (long) (effectiveMin + extraMinutes) * 60_000L + random.nextInt(60_000);
      int actual = L073_EventRewardLedgerGuard.computeAuthoritativeStayMinutes(
          baseMs, baseMs + validMs, minReq);
      check(actual == effectiveMin + extraMinutes, "模糊测试达标时长精确核算 #" + i);
    }
  }

  private static void fuzzClearTokenAndLedgerCases() {
    Random random = new Random(0x073B_E771L);
    Set<String> tokens = ConcurrentHashMap.newKeySet();
    String[] activities = {"npc_hunting:0xEB76", "minigame_reward:0x3458", "parking:0x1B0B"};

    for (int i = 0; i < 100; i++) {
      String sessionId = "sess-" + i + "-" + random.nextInt(10_000);
      String activity = activities[i % activities.length];

      // 伪造未签发凭证必须拒绝
      expectRejected(
          () -> L073_EventRewardLedgerGuard.consumeAuthoritativeClearToken(
              sessionId, activity, tokens),
          "模糊测试伪造凭证拒绝 #" + i);

      // 合法签发 -> 首次消费通过 -> 二次重放拒绝
      L073_EventRewardLedgerGuard.issueAuthoritativeClearToken(sessionId, activity, tokens);
      String consumed = L073_EventRewardLedgerGuard.consumeAuthoritativeClearToken(
          sessionId, activity, tokens);
      check(consumed.contains(sessionId), "模糊测试合法凭证首次消费通过 #" + i);
      expectRejected(
          () -> L073_EventRewardLedgerGuard.consumeAuthoritativeClearToken(
              sessionId, activity, tokens),
          "模糊测试凭证重放拒绝 #" + i);

      long deltaGold = 1L + random.nextInt(50_000);
      expectRejected(
          () -> L073_EventRewardLedgerGuard.requireLedgerRecorded(deltaGold, false),
          "模糊测试无账本发金拒绝 #" + i);
      L073_EventRewardLedgerGuard.requireLedgerRecorded(deltaGold, true);
      check(true, "模糊测试已入账本发金放行 #" + i);
    }
  }

  private static void seedProbeWorld(Database database) throws Exception {
    database.applySchema();
    try (Connection conn = database.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id, login) VALUES (7001, 'ProbeAcc')");
      st.execute(
          "INSERT INTO game_character(id, account_id, slot_index, name, level, exp, gold) "
              + "VALUES (" + CHAR_PROBE + ", 7001, 0, 'P7ProbeHero', 50, 1000, "
              + INITIAL_GOLD + ")");
    }
  }

  private static long readGold(Database database, int characterId) throws Exception {
    try (Connection conn = database.open();
        PreparedStatement stmt =
            conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : -1L;
      }
    }
  }

  private static int countJournalRowsSafe(Database database) throws Exception {
    try (Connection conn = database.open();
        PreparedStatement checkTable = conn.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name='economy_double_entry_journal'");
        ResultSet tableRows = checkTable.executeQuery()) {
      if (!tableRows.next()) {
        return 0;
      }
      try (PreparedStatement countStmt =
              conn.prepareStatement("SELECT COUNT(*) FROM economy_double_entry_journal");
          ResultSet countRows = countStmt.executeQuery()) {
        return countRows.next() ? countRows.getInt(1) : 0;
      }
    }
  }

  private static int asInt(Map<String, Object> map, String key) {
    Object val = map.get(key);
    return val instanceof Number num ? num.intValue() : -1;
  }

  private static void expectRejected(Runnable action, String label) {
    assertions++;
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      return;
    }
    throw new AssertionError("预期拒绝但被放行: " + label);
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("PvpArenaBettingFuzzTest 断言失败: " + label);
    }
  }
}
