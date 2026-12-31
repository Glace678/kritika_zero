// 【模块职责】确定性验证 L006 备战态持久化状态机、资格核验、互斥守卫、幂等免广播、频控与断线解锁。
// 【上游入口与下游输出】独立使用临时 SQLite 库验证 L006PvpAwaitingService 与 L006AwaitingMutexGuard 全链路。
// 【线程模型与不变量】单 JVM 固定时钟串行断言 6 类核心场景，零外部网络或静态资源依赖。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整状态机、错误码或限流阈值后必须运行本测试。
package org.jfzr.expansion.l006;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l006.L006AwaitingMutexGuard.MutexDecision;
import org.jfzr.expansion.l006.L006PvpAwaitingService.AwaitingReleaseResult;
import org.jfzr.expansion.l006.L006PvpAwaitingService.AwaitingStateSnapshot;
import org.jfzr.expansion.l006.L006PvpAwaitingService.AwaitingToggleResult;
import org.jfzr.pvp.PvpMatchService;

public final class L006PvpAwaitingTest {
  private static final long BASE_TIME_MS = 1_700_000_000_000L;

  private L006PvpAwaitingTest() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l006-pvp-awaiting-test-");
    Path dbPath = dir.resolve("l006.db");
    try {
      testLegalToggleAndPersistence(dbPath);
      testIneligibleAndForgedScheduleRejections(dbPath);
      testMutexGuardBlocksDungeonTradeAndAutoBattle(dbPath);
      testIdempotentReplaySkipsBroadcast(dbPath);
      testCooldownAndWindowRateLimit(dbPath);
      testAutoReleaseOnDisconnectAndFinalsEntry(dbPath);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS: L006PvpAwaitingTest (all 6 deterministic suites passed)");
  }

  private static void resetDb(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }

  private static void seedTournamentSchemaAndPlayers(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      PvpMatchService.ensureSchema(conn);
      st.execute(
          "INSERT OR REPLACE INTO pvp_season_state(season_id, is_ended, ended_at, is_active, started_at) "
              + "VALUES (1, 0, 0, 1, 1000)");
      st.execute(
          "INSERT OR REPLACE INTO pvp_tournament_schedule(season_id, phase, updated_at) "
              + "VALUES (1, 'FINALS', 1000)");
      st.execute(
          "INSERT OR REPLACE INTO pvp_tournament_entry("
              + "season_id, character_id, player_name, state, updated_at) VALUES "
              + "(1, 1001, 'Alpha', 'REGISTERED', 1000),"
              + "(1, 1002, 'Beta', 'QUALIFIED_FINALS', 1000),"
              + "(1, 1003, 'Gamma', 'CANCELLED', 1000),"
              + "(1, 1004, 'Delta', 'ELIMINATED', 1000),"
              + "(1, 1005, 'Champ', 'WINNER', 1000)");
      st.execute(
          "INSERT OR REPLACE INTO pvp_tournament_match("
              + "match_id, season_id, round_number, slot_index, red_character_id, red_player_name, "
              + "blue_character_id, blue_player_name, state, updated_at) VALUES "
              + "(77, 1, 1, 0, 1002, 'Beta', 1001, 'Alpha', 'SCHEDULED', 1000)");
    }
  }

  // 用例 1：合法开启/关闭（REGISTERED 与 QUALIFIED_FINALS）及重启持久化一致
  private static void testLegalToggleAndPersistence(Path dbPath) throws Exception {
    resetDb(dbPath);
    try (Database db = new Database(dbPath.toString())) {
      seedTournamentSchemaAndPlayers(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      AwaitingToggleResult regOn =
          L006PvpAwaitingService.setAwaiting(dao, 1001, 1, 0L, true, BASE_TIME_MS);
      check(regOn.accepted() && regOn.resultCode() == 0, "REGISTERED player can enable awaiting");
      check(regOn.awaiting() && regOn.changed() && regOn.broadcastRequired(), "enable triggers sync");
      Map<String, Object> reply = regOn.toReplyOverrides();
      check(Integer.valueOf(0).equals(reply.get("Result")), "reply Result=0");
      check(Boolean.TRUE.equals(reply.get("IsPvpAwaiting")), "reply IsPvpAwaiting=true");
      check(Boolean.TRUE.equals(regOn.toDynamicSyncPayload().get("IsPvpAwaiting")), "sync payload true");

      AwaitingToggleResult qualOn =
          L006PvpAwaitingService.setAwaiting(dao, 1002, 1, 77L, true, BASE_TIME_MS);
      check(qualOn.accepted() && qualOn.resultCode() == 0, "QUALIFIED_FINALS with valid matchId accepted");
      check(L006PvpAwaitingService.isPvpAwaiting(dao, 1002), "Beta isPvpAwaiting=true");
    }

    // 模拟服务端重启：重新打开 SQLite 库验证状态持久化一致，并可合法关闭
    try (Database reopened = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(reopened);
      check(L006PvpAwaitingService.isPvpAwaiting(dao, 1001), "Alpha persisted awaiting=true after reopen");
      check(L006PvpAwaitingService.isPvpAwaiting(dao, 1002), "Beta persisted awaiting=true after reopen");

      AwaitingToggleResult regOff =
          L006PvpAwaitingService.setAwaiting(dao, 1001, 1, 0L, false, BASE_TIME_MS + 2000L);
      check(regOff.accepted() && regOff.resultCode() == 0, "Alpha disable after cooldown accepted");
      check(!regOff.awaiting() && regOff.changed() && regOff.broadcastRequired(), "disable broadcasts");
      check(!L006PvpAwaitingService.isPvpAwaiting(dao, 1001), "Alpha isPvpAwaiting=false after disable");
    }
  }

  // 用例 2：非参赛、已取消、已淘汰、伪造赛季/赛程 ID 100% 拒绝 + 空库只读零写盘
  private static void testIneligibleAndForgedScheduleRejections(Path dbPath) throws Exception {
    resetDb(dbPath);
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      check(!L006PvpAwaitingService.isPvpAwaiting(dao, 1099), "empty db read-only returns false");
      check(L006AwaitingMutexGuard.canEnterDungeon(dao, 1099), "empty db allows dungeon");
      check(L006AwaitingMutexGuard.canInitiateTrade(dao, 1099), "empty db allows trade");
      check(L006AwaitingMutexGuard.canEnterAutoBattle(dao, 1099), "empty db allows autobattle");
      try (Connection conn = db.open()) {
        check(
            !L006PvpAwaitingStore.hasTable(conn, L006PvpAwaitingStore.TABLE_AWAITING),
            "read-only queries must not create l006_pvp_awaiting_state");
      }

      seedTournamentSchemaAndPlayers(db);
      // 未报名角色 1099
      AwaitingToggleResult unreg =
          L006PvpAwaitingService.setAwaiting(dao, 1099, 1, 0L, true, BASE_TIME_MS);
      check(!unreg.accepted() && unreg.resultCode() == L006PvpAwaitingService.ERR_NOT_ELIGIBLE,
          "unregistered rejected");
      check(!unreg.broadcastRequired(), "rejected emits no broadcast");

      // 已取消 1003、已淘汰 1004、已夺冠 1005
      check(
          L006PvpAwaitingService.setAwaiting(dao, 1003, 1, 0L, true, BASE_TIME_MS).resultCode()
              == L006PvpAwaitingService.ERR_NOT_ELIGIBLE,
          "cancelled rejected");
      check(
          L006PvpAwaitingService.setAwaiting(dao, 1004, 1, 0L, true, BASE_TIME_MS).resultCode()
              == L006PvpAwaitingService.ERR_NOT_ELIGIBLE,
          "eliminated rejected");
      check(
          L006PvpAwaitingService.setAwaiting(dao, 1005, 1, 0L, true, BASE_TIME_MS).resultCode()
              == L006PvpAwaitingService.ERR_NOT_ELIGIBLE,
          "winner rejected");

      // 篡改赛季 ID（当前活跃为 1，伪造 99 或 0）
      check(
          L006PvpAwaitingService.setAwaiting(dao, 1002, 99, 0L, true, BASE_TIME_MS).resultCode()
              == L006PvpAwaitingService.ERR_SEASON_MISMATCH,
          "forged seasonId=99 rejected");
      check(
          L006PvpAwaitingService.setAwaiting(dao, 1002, 0, 0L, true, BASE_TIME_MS).resultCode()
              == L006PvpAwaitingService.ERR_SEASON_MISMATCH,
          "invalid seasonId=0 rejected");

      // 篡改赛程 match_id（伪造不存在的 999 或负数）
      check(
          L006PvpAwaitingService.setAwaiting(dao, 1002, 1, 999L, true, BASE_TIME_MS).resultCode()
              == L006PvpAwaitingService.ERR_INVALID_SCHEDULE,
          "forged matchId=999 rejected");
      check(
          L006PvpAwaitingService.setAwaiting(dao, 1002, 1, -5L, true, BASE_TIME_MS).resultCode()
              == L006PvpAwaitingService.ERR_INVALID_SCHEDULE,
          "negative matchId rejected");

      // 赛程已结束（ENDED）拒绝开启
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute("UPDATE pvp_tournament_schedule SET phase='ENDED' WHERE season_id=1");
      }
      check(
          L006PvpAwaitingService.setAwaiting(dao, 1002, 1, 0L, true, BASE_TIME_MS).resultCode()
              == L006PvpAwaitingService.ERR_INVALID_SCHEDULE,
          "ENDED schedule rejects awaiting");
    }
  }

  // 用例 3：开启态拦截副本、交易、自动战斗，关闭后自动放行
  private static void testMutexGuardBlocksDungeonTradeAndAutoBattle(Path dbPath) throws Exception {
    resetDb(dbPath);
    try (Database db = new Database(dbPath.toString())) {
      seedTournamentSchemaAndPlayers(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      check(L006AwaitingMutexGuard.canEnterDungeon(dao, 1002), "unlocked allows dungeon");
      check(L006AwaitingMutexGuard.canInitiateTrade(dao, 1002, 1001), "unlocked allows trade");
      check(L006AwaitingMutexGuard.canEnterAutoBattle(dao, 1002), "unlocked allows autobattle");

      AwaitingToggleResult on =
          L006PvpAwaitingService.setAwaiting(dao, 1002, 1, 0L, true, BASE_TIME_MS);
      check(on.accepted(), "Beta enables awaiting");

      MutexDecision dungeon = L006AwaitingMutexGuard.checkDungeonEntry(dao, 1002);
      MutexDecision trade = L006AwaitingMutexGuard.checkTradeInitiation(dao, 1002);
      MutexDecision autoBattle = L006AwaitingMutexGuard.checkAutoBattleEntry(dao, 1002);
      check(!dungeon.allowed() && dungeon.errorCode() != 0, "locked blocks dungeon");
      check(!trade.allowed() && trade.errorCode() != 0, "locked blocks trade");
      check(!autoBattle.allowed() && autoBattle.errorCode() != 0, "locked blocks autobattle");
      check(!L006AwaitingMutexGuard.canEnterDungeon(dao, 1002), "canEnterDungeon=false");
      check(!L006AwaitingMutexGuard.canInitiateTrade(dao, 1002), "canInitiateTrade(self)=false");
      check(!L006AwaitingMutexGuard.canInitiateTrade(dao, 1001, 1002), "canInitiateTrade(target)=false");
      check(!L006AwaitingMutexGuard.canEnterAutoBattle(dao, 1002), "canEnterAutoBattle=false");
      check(L006AwaitingMutexGuard.canEnterDungeon(dao, 1001), "other player unaffected");

      AwaitingToggleResult off =
          L006PvpAwaitingService.setAwaiting(dao, 1002, 1, 0L, false, BASE_TIME_MS + 2000L);
      check(off.accepted(), "Beta disables awaiting");
      check(L006AwaitingMutexGuard.canEnterDungeon(dao, 1002), "unlocked restores dungeon");
      check(L006AwaitingMutexGuard.canInitiateTrade(dao, 1001, 1002), "unlocked restores trade");
      check(L006AwaitingMutexGuard.canEnterAutoBattle(dao, 1002), "unlocked restores autobattle");
    }
  }

  // 用例 4：同态重放 100% 幂等免广播且不消耗限流配额
  private static void testIdempotentReplaySkipsBroadcast(Path dbPath) throws Exception {
    resetDb(dbPath);
    try (Database db = new Database(dbPath.toString())) {
      seedTournamentSchemaAndPlayers(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      AwaitingToggleResult initialOff =
          L006PvpAwaitingService.setAwaiting(dao, 1001, 1, 0L, false, BASE_TIME_MS);
      check(initialOff.accepted() && initialOff.resultCode() == 0, "false->false accepted");
      check(!initialOff.changed() && !initialOff.broadcastRequired(), "false->false no broadcast");

      AwaitingToggleResult firstOn =
          L006PvpAwaitingService.setAwaiting(dao, 1001, 1, 0L, true, BASE_TIME_MS + 100L);
      check(firstOn.accepted() && firstOn.changed() && firstOn.broadcastRequired(), "first true broadcasts");

      // 冷却期内连续重放 true -> true 10 次，必须全部幂等返回 Result=0、零广播、不增加 toggle_count
      for (int i = 1; i <= 10; i++) {
        AwaitingToggleResult replay =
            L006PvpAwaitingService.setAwaiting(dao, 1001, 1, 0L, true, BASE_TIME_MS + 100L + i * 50L);
        check(replay.accepted() && replay.resultCode() == 0, "replay returns Result=0");
        check(replay.awaiting(), "replay preserves awaiting=true");
        check(!replay.changed() && !replay.broadcastRequired(), "replay suppresses broadcast");
      }
      AwaitingStateSnapshot snap = L006PvpAwaitingService.loadState(dao, 1001);
      check(snap != null && snap.toggleCount() == 1, "replays do not increment toggle_count");
    }
  }

  // 用例 5：1500ms 冷却期高频刷包拦截 + 60 秒窗口最多 6 次切换限流及窗口重置
  private static void testCooldownAndWindowRateLimit(Path dbPath) throws Exception {
    resetDb(dbPath);
    try (Database db = new Database(dbPath.toString())) {
      seedTournamentSchemaAndPlayers(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      long now = BASE_TIME_MS;
      AwaitingToggleResult t1 = L006PvpAwaitingService.setAwaiting(dao, 1002, 1, 0L, true, now);
      check(t1.accepted() && t1.broadcastRequired(), "toggle #1 accepted");

      // 500ms 与 1499ms 内切换必须被 1500ms 冷却拦截
      AwaitingToggleResult fast1 =
          L006PvpAwaitingService.setAwaiting(dao, 1002, 1, 0L, false, now + 500L);
      check(!fast1.accepted() && fast1.resultCode() == L006PvpAwaitingService.ERR_COOLDOWN_ACTIVE,
          "500ms toggle blocked by cooldown");
      check(!fast1.broadcastRequired() && fast1.retryAfterMs() == 1000L, "retryAfterMs=1000");

      AwaitingToggleResult fast2 =
          L006PvpAwaitingService.setAwaiting(dao, 1002, 1, 0L, false, now + 1499L);
      check(!fast2.accepted() && fast2.resultCode() == L006PvpAwaitingService.ERR_COOLDOWN_ACTIVE,
          "1499ms toggle blocked by cooldown");
      check(!fast2.broadcastRequired() && fast2.retryAfterMs() == 1L, "retryAfterMs=1");

      // 完成同一 60 秒窗口内的第 2~6 次合法切换（每次间隔 2000ms）
      boolean nextState = false;
      for (int count = 2; count <= 6; count++) {
        now += 2000L;
        AwaitingToggleResult step =
            L006PvpAwaitingService.setAwaiting(dao, 1002, 1, 0L, nextState, now);
        check(step.accepted() && step.resultCode() == 0 && step.broadcastRequired(),
            "toggle #" + count + " accepted");
        nextState = !nextState;
      }

      // 60 秒窗口内第 7 次切换（即便已过 1500ms 冷却）必须触发窗口限流
      now += 2000L;
      AwaitingToggleResult seventh =
          L006PvpAwaitingService.setAwaiting(dao, 1002, 1, 0L, nextState, now);
      check(!seventh.accepted() && seventh.resultCode() == L006PvpAwaitingService.ERR_RATE_LIMITED,
          "7th toggle in 60s window rejected");
      check(!seventh.broadcastRequired() && seventh.retryAfterMs() > 0L, "rate-limited no broadcast");

      // 跨越 60 秒窗口后恢复允许切换
      long afterWindow = BASE_TIME_MS + L006PvpAwaitingService.TOGGLE_WINDOW_MS;
      AwaitingToggleResult recovered =
          L006PvpAwaitingService.setAwaiting(dao, 1002, 1, 0L, nextState, afterWindow);
      check(recovered.accepted() && recovered.resultCode() == 0 && recovered.broadcastRequired(),
          "toggle after 60s window reset succeeds");
    }
  }

  // 用例 6：断线与进入决赛房间自动解锁（绕过冷却与窗口限流，立即解除互斥锁）
  private static void testAutoReleaseOnDisconnectAndFinalsEntry(Path dbPath) throws Exception {
    resetDb(dbPath);
    try (Database db = new Database(dbPath.toString())) {
      seedTournamentSchemaAndPlayers(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      // Alpha 开启备战态后立即断线（仍在 1500ms 冷却期内）
      check(L006PvpAwaitingService.setAwaiting(dao, 1001, 1, 0L, true, BASE_TIME_MS).accepted(),
          "Alpha locked");
      check(!L006AwaitingMutexGuard.canEnterDungeon(dao, 1001), "Alpha blocked before disconnect");
      AwaitingReleaseResult dc = L006AwaitingMutexGuard.onDisconnect(dao, 1001);
      check(dc.released() && dc.previousSeasonId() == 1 && "DISCONNECT".equals(dc.reason()),
          "onDisconnect releases awaiting lock");
      check(!L006PvpAwaitingService.isPvpAwaiting(dao, 1001), "Alpha awaiting=false after disconnect");
      check(L006AwaitingMutexGuard.canEnterDungeon(dao, 1001), "Alpha dungeon restored after disconnect");
      check(!L006AwaitingMutexGuard.onDisconnect(dao, 1001).released(), "second onDisconnect is no-op");

      // Beta 开启备战态后进入决赛房间自动解锁
      check(L006PvpAwaitingService.setAwaiting(dao, 1002, 1, 77L, true, BASE_TIME_MS).accepted(),
          "Beta locked");
      check(!L006AwaitingMutexGuard.canInitiateTrade(dao, 1002), "Beta trade blocked before finals");
      AwaitingReleaseResult finals = L006AwaitingMutexGuard.onFinalsRoomEntered(dao, 1002);
      check(finals.released() && "FINALS_ROOM_ENTERED".equals(finals.reason()),
          "onFinalsRoomEntered releases awaiting lock");
      check(!L006PvpAwaitingService.isPvpAwaiting(dao, 1002), "Beta awaiting=false after finals entry");
      check(L006AwaitingMutexGuard.canInitiateTrade(dao, 1002), "Beta trade restored after finals entry");
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L006PvpAwaitingTest failed: " + message);
    }
  }
}
