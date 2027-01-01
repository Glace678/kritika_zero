// 【模块职责】确定性验证 L006 备战态持久化状态机、资格核验、互斥守卫、幂等免广播、频控与断线解锁。
// 【上游入口与下游输出】独立使用临时 SQLite 库验证 L006PvpAwaitingService 与 L006AwaitingMutexGuard 全链路。
// 【线程模型与不变量】单 JVM 固定时钟串行断言 6 类核心场景，零外部网络或静态资源依赖。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整状态机、错误码或限流阈值后必须运行本测试。
package org.jfzr.expansion.l006;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l006.L006AwaitingMutexGuard.MutexDecision;
import org.jfzr.expansion.l006.L006PvpAwaitingService.AwaitingReleaseResult;
import org.jfzr.expansion.l006.L006PvpAwaitingService.AwaitingStateSnapshot;
import org.jfzr.expansion.l006.L006PvpAwaitingService.AwaitingToggleResult;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.protocol.RoleDynamicNativeCodec;
import org.jfzr.protocol.RoleProtocolDefaults;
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
      testGhostLockAutoInvalidationAndTournamentGuardRelease(dbPath);
      testReverseMutexBlocksEnableWhenInConflictingActivity(dbPath);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS: L006PvpAwaitingTest (all 8 deterministic suites passed)");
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
      check(Long.valueOf(1L).equals(reply.get("IsPvpAwaiting")), "reply IsPvpAwaiting=1L");
      check(Long.valueOf(1L).equals(regOn.toDynamicSyncPayload().get("IsPvpAwaiting")), "sync payload 1L");
      verifyRoleDynamicNativeCodecRoundTrip(regOn.toDynamicSyncPayload(), 1L);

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
      check(Long.valueOf(0L).equals(regOff.toReplyOverrides().get("IsPvpAwaiting")), "reply IsPvpAwaiting=0L");
      check(Long.valueOf(0L).equals(regOff.toDynamicSyncPayload().get("IsPvpAwaiting")), "sync payload 0L");
      verifyRoleDynamicNativeCodecRoundTrip(regOff.toDynamicSyncPayload(), 0L);
      check(!L006PvpAwaitingService.isPvpAwaiting(dao, 1001), "Alpha isPvpAwaiting=false after disable");
    }
  }

  @SuppressWarnings("unchecked")
  private static void verifyRoleDynamicNativeCodecRoundTrip(
      Map<String, Object> syncPayload, long expectedBit) {
    Map<String, Object> dynamicInfo = RoleProtocolDefaults.dynamic();
    dynamicInfo.putAll(syncPayload);
    Map<String, Object> packetValues = new LinkedHashMap<>();
    packetValues.put("AccountId", "acc_l006");
    packetValues.put("PlayerId", "Alpha");
    packetValues.put("DynamicInfo", dynamicInfo);
    byte[] encoded = RoleDynamicNativeCodec.encode(packetValues);
    NativeWireCodec.Decoded decoded = RoleDynamicNativeCodec.decode(encoded);
    Map<String, Object> decodedDynamic = (Map<String, Object>) decoded.values().get("DynamicInfo");
    check(
        Long.valueOf(expectedBit).equals(decodedDynamic.get("IsPvpAwaiting")),
        "RoleDynamicNativeCodec round-trip IsPvpAwaiting=" + expectedBit);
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

  // 用例 5：主动解锁免冷却免限频，开启态受 1500ms 冷却与 60 秒 6 次窗口限流约束
  private static void testCooldownAndWindowRateLimit(Path dbPath) throws Exception {
    resetDb(dbPath);
    try (Database db = new Database(dbPath.toString())) {
      seedTournamentSchemaAndPlayers(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      long now = BASE_TIME_MS;
      AwaitingToggleResult t1 = L006PvpAwaitingService.setAwaiting(dao, 1002, 1, 0L, true, now);
      check(t1.accepted() && t1.broadcastRequired(), "enable #1 accepted");

      // 冷却期内主动解锁（true -> false）豁免 1500ms 冷却立即放行
      now += 500L;
      AwaitingToggleResult fastUnlock =
          L006PvpAwaitingService.setAwaiting(dao, 1002, 1, 0L, false, now);
      check(fastUnlock.accepted() && !fastUnlock.awaiting() && fastUnlock.broadcastRequired(),
          "active unlock inside 1500ms cooldown succeeds");

      // 重复发送 false -> false 保持幂等零广播
      AwaitingToggleResult repeatOff =
          L006PvpAwaitingService.setAwaiting(dao, 1002, 1, 0L, false, now + 100L);
      check(repeatOff.accepted() && !repeatOff.changed() && !repeatOff.broadcastRequired(),
          "repeated false->false is idempotent no-op");

      // 重新开启（false -> true）在 500ms 与 1499ms 内仍受 1500ms 冷却拦截
      AwaitingToggleResult fast1 =
          L006PvpAwaitingService.setAwaiting(dao, 1002, 1, 0L, true, now + 500L);
      check(!fast1.accepted() && fast1.resultCode() == L006PvpAwaitingService.ERR_COOLDOWN_ACTIVE,
          "500ms re-enable blocked by cooldown");
      check(!fast1.broadcastRequired() && fast1.retryAfterMs() == 1000L, "retryAfterMs=1000");

      AwaitingToggleResult fast2 =
          L006PvpAwaitingService.setAwaiting(dao, 1002, 1, 0L, true, now + 1499L);
      check(!fast2.accepted() && fast2.resultCode() == L006PvpAwaitingService.ERR_COOLDOWN_ACTIVE,
          "1499ms re-enable blocked by cooldown");
      check(!fast2.broadcastRequired() && fast2.retryAfterMs() == 1L, "retryAfterMs=1");

      // 完成同一 60 秒窗口内的第 2~6 次开启（每次开启后主动解锁，触顶 6 次限频且处于 awaiting=true）
      for (int count = 2; count <= 6; count++) {
        now += 2000L;
        AwaitingToggleResult enable =
            L006PvpAwaitingService.setAwaiting(dao, 1002, 1, 0L, true, now);
        check(enable.accepted() && enable.awaiting() && enable.broadcastRequired(),
            "enable #" + count + " accepted");
        if (count < 6) {
          now += 200L;
          AwaitingToggleResult disable =
              L006PvpAwaitingService.setAwaiting(dao, 1002, 1, 0L, false, now);
          check(disable.accepted() && !disable.awaiting(), "unlock #" + count + " accepted");
        }
      }

      // 触顶 6次/60s 频控且仍在冷却期内，主动解锁必须成功
      now += 100L;
      AwaitingToggleResult unlockAtCap =
          L006PvpAwaitingService.setAwaiting(dao, 1002, 1, 0L, false, now);
      check(unlockAtCap.accepted() && !unlockAtCap.awaiting() && unlockAtCap.broadcastRequired(),
          "active unlock succeeds even at 6/60s rate limit cap");

      // 60 秒窗口内第 7 次开启（即便已过 1500ms 冷却）必须触发窗口限流
      now += 2000L;
      AwaitingToggleResult seventh =
          L006PvpAwaitingService.setAwaiting(dao, 1002, 1, 0L, true, now);
      check(!seventh.accepted() && seventh.resultCode() == L006PvpAwaitingService.ERR_RATE_LIMITED,
          "7th enable in 60s window rejected");
      check(!seventh.broadcastRequired() && seventh.retryAfterMs() > 0L, "rate-limited no broadcast");

      // 跨越 60 秒窗口后恢复允许开启
      long afterWindow = BASE_TIME_MS + L006PvpAwaitingService.TOGGLE_WINDOW_MS;
      AwaitingToggleResult recovered =
          L006PvpAwaitingService.setAwaiting(dao, 1002, 1, 0L, true, afterWindow);
      check(recovered.accepted() && recovered.resultCode() == 0 && recovered.broadcastRequired(),
          "enable after 60s window reset succeeds");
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

  // 用例 7：退赛/淘汰/结赛幽灵锁自动失效 + 无表环境安全降级 + TournamentGuardService 同步释放
  private static void testGhostLockAutoInvalidationAndTournamentGuardRelease(Path dbPath)
      throws Exception {
    resetDb(dbPath);
    try (Database db = new Database(dbPath.toString())) {
      seedTournamentSchemaAndPlayers(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      check(L006PvpAwaitingService.setAwaiting(dao, 1001, 1, 0L, true, BASE_TIME_MS).accepted(),
          "Alpha locked");
      check(L006PvpAwaitingService.setAwaiting(dao, 1002, 1, 0L, true, BASE_TIME_MS).accepted(),
          "Beta locked");

      // 模拟直接退赛/淘汰后未清理备战行：只读路径必须自动判为失效锁
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute("UPDATE pvp_tournament_entry SET state='CANCELLED' WHERE season_id=1 AND character_id=1001");
        st.execute("UPDATE pvp_tournament_entry SET state='ELIMINATED' WHERE season_id=1 AND character_id=1002");
      }
      check(!L006PvpAwaitingService.isPvpAwaiting(dao, 1001), "CANCELLED entry invalidates ghost lock");
      check(L006AwaitingMutexGuard.canEnterDungeon(dao, 1001), "CANCELLED unblocks dungeon");
      check(!L006PvpAwaitingService.isPvpAwaiting(dao, 1002), "ELIMINATED entry invalidates ghost lock");
      check(L006AwaitingMutexGuard.canEnterAutoBattle(dao, 1002), "ELIMINATED unblocks autobattle");

      // 恢复报名态并将赛程置为 ENDED：结赛必须自动失效幽灵锁
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute("UPDATE pvp_tournament_entry SET state='REGISTERED' WHERE season_id=1 AND character_id=1001");
        st.execute("UPDATE pvp_tournament_schedule SET phase='ENDED' WHERE season_id=1");
      }
      check(!L006PvpAwaitingService.isPvpAwaiting(dao, 1001), "ENDED phase invalidates ghost lock");

      // 验证 L006TournamentGuardService 退赛与加冕同步落盘释放锁
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute("UPDATE pvp_tournament_schedule SET phase='REGISTRATION' WHERE season_id=1");
        st.execute("DELETE FROM pvp_tournament_match");
        st.execute("UPDATE pvp_tournament_entry SET state='REGISTERED', room_serial=0 WHERE season_id=1 AND character_id=1001");
        st.execute("UPDATE pvp_tournament_entry SET state='QUALIFIED_FINALS', room_serial=0 WHERE season_id=1 AND character_id=1002");
      }
      check(L006PvpAwaitingService.isPvpAwaiting(dao, 1001), "Alpha active again before cancel");
      var cancelRes = L006TournamentGuardService.handleUpdateCancel(dao, 1, 1001, BASE_TIME_MS + 100L);
      check(cancelRes.cancelled(), "handleUpdateCancel succeeds");
      AwaitingStateSnapshot afterCancel = L006PvpAwaitingService.loadState(dao, 1001);
      check(afterCancel != null && !afterCancel.awaiting(), "handleUpdateCancel synchronously clears lock");

      check(L006PvpAwaitingService.isPvpAwaiting(dao, 1002), "Beta active before crown");
      var crownRes = L006TournamentGuardService.crownWinnerAtomic(dao, 1, 1, 1002, "Beta", BASE_TIME_MS + 200L);
      check(crownRes.crowned(), "crownWinnerAtomic succeeds");
      AwaitingStateSnapshot afterCrown = L006PvpAwaitingService.loadState(dao, 1002);
      check(afterCrown != null && !afterCrown.awaiting(), "crownWinnerAtomic synchronously clears lock");
    }

    // 缺表降级：仅存在 l006_pvp_awaiting_state 无锦标赛表时不抛异常
    resetDb(dbPath);
    try (Database db = new Database(dbPath.toString())) {
      try (Connection conn = db.open()) {
        L006PvpAwaitingStore.ensureSchema(conn);
        L006PvpAwaitingStore.upsertAwaitingRow(
            conn, new L006PvpAwaitingStore.AwaitingRow(1001, 1, true, BASE_TIME_MS, BASE_TIME_MS, BASE_TIME_MS, 1));
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      check(L006PvpAwaitingService.isPvpAwaiting(dao, 1001), "missing tournament tables safely degrade");
      check(L006AwaitingMutexGuard.onSeasonEnded(dao, 1) == 1, "onSeasonEnded releases 1 row");
      check(!L006PvpAwaitingService.isPvpAwaiting(dao, 1001), "season ended cleared awaiting");
    }
  }

  // 用例 8：双向互斥反向校验——自动对战占座、活跃 PvP 房或副本/交易回调态禁止开启备战
  private static void testReverseMutexBlocksEnableWhenInConflictingActivity(Path dbPath)
      throws Exception {
    resetDb(dbPath);
    try (Database db = new Database(dbPath.toString())) {
      seedTournamentSchemaAndPlayers(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS p14_auto_seat("
                + "character_id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, "
                + "room_id INTEGER NOT NULL, seat INTEGER NOT NULL, state TEXT NOT NULL)");
        st.execute("INSERT INTO p14_auto_seat(character_id, account_id, room_id, seat, state) VALUES (1001, 9001, 10, 0, 'WAITING')");
        st.execute(
            "INSERT INTO pvp_room(room_serial, room_name, host_id, mode, battle_type, map_id, "
                + "max_players, fight_end_score, is_ranked, is_playing, state, updated_at) "
                + "VALUES (501, 'Arena', 1002, 'FREE', '1V1', 'M1', 2, 3, 0, 0, 'WAITING', 1000)");
        st.execute(
            "INSERT INTO pvp_room_member(room_serial, character_id, player_name, team, slot_index) "
                + "VALUES (501, 1002, 'Beta', 0, 0)");
      }

      // 先占座 p14_auto_seat 后发 0x6DB9(true) 被拒且不置位
      AwaitingToggleResult seatBlocked =
          L006PvpAwaitingService.setAwaiting(dao, 1001, 1, 0L, true, BASE_TIME_MS);
      check(!seatBlocked.accepted()
              && seatBlocked.resultCode() == L006PvpAwaitingService.ERR_CONFLICTING_ACTIVITY
              && "CONFLICT_AUTO_BATTLE_SEAT".equals(seatBlocked.reason()),
          "p14_auto_seat blocks enabling pvp awaiting");
      check(!L006PvpAwaitingService.isPvpAwaiting(dao, 1001), "seat-blocked player stays awaiting=false");
      check(!L006AwaitingMutexGuard.checkPvpAwaitingEntry(dao, 1001).allowed(),
          "checkPvpAwaitingEntry detects auto battle seat");

      // 先入活跃 PvP 房后发 0x6DB9(true) 被拒且不置位
      AwaitingToggleResult roomBlocked =
          L006PvpAwaitingService.setAwaiting(dao, 1002, 1, 0L, true, BASE_TIME_MS);
      check(!roomBlocked.accepted()
              && roomBlocked.resultCode() == L006PvpAwaitingService.ERR_CONFLICTING_ACTIVITY
              && "CONFLICT_ACTIVE_PVP_ROOM".equals(roomBlocked.reason()),
          "active pvp room blocks enabling pvp awaiting");
      check(!L006PvpAwaitingService.isPvpAwaiting(dao, 1002), "room-blocked player stays awaiting=false");

      // 离座与房间结算后，若外部回调报告副本/交易中仍被拒，清空冲突后允许置位
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute("DELETE FROM p14_auto_seat WHERE character_id=1001");
        st.execute("UPDATE pvp_room SET state='SETTLED' WHERE room_serial=501");
      }
      AwaitingToggleResult dungeonBlocked =
          L006PvpAwaitingService.setAwaiting(
              dao, 1001, 1, 0L, true, BASE_TIME_MS, id -> id == 1001 ? "IN_DUNGEON" : null);
      check(!dungeonBlocked.accepted()
              && dungeonBlocked.resultCode() == L006PvpAwaitingService.ERR_CONFLICTING_ACTIVITY
              && "IN_DUNGEON".equals(dungeonBlocked.reason()),
          "callback conflict blocks enabling pvp awaiting");

      AwaitingToggleResult alphaOk =
          L006PvpAwaitingService.setAwaiting(dao, 1001, 1, 0L, true, BASE_TIME_MS, id -> null);
      check(alphaOk.accepted() && alphaOk.awaiting(), "Alpha enabled after seat and dungeon cleared");
      AwaitingToggleResult betaOk =
          L006PvpAwaitingService.setAwaiting(dao, 1002, 1, 0L, true, BASE_TIME_MS);
      check(betaOk.accepted() && betaOk.awaiting(), "Beta enabled after pvp room settled");
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L006PvpAwaitingTest failed: " + message);
    }
  }
}
