// 【模块职责】联调胶囊模糊测试：覆盖 4 人团本单人周锁/缺票全队原子拒入，及满活动次数 OP_REQUEST_RECHALLENGE 强行再战拦截。
// 【上游入口与下游输出】独立 main 入口联调 RaidInstanceService、P12WaveRouter、StageEntryResourceTxn 与 L071/L084 防线胶囊。
// 【线程模型与不变量】隔离 /tmp SQLite 库运行；8 线程并发争抢用 CountDownLatch 对齐；任一拒入必全事务回滚且零半扣票/零疲劳泄漏。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅使用临时库与合成数据，修改后执行 build.py 与本类 main，严禁触碰 Astra 禁区文件。

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.VipEffectsDao;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.StageEventLimitStore;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.pvp.RaidInstanceService.RaidActionResult;
import org.jfzr.pvp.RaidInstanceService.StartRaidPolicy;
import org.jfzr.redteam.guards.L071_DungeonEntryLockoutGuard;
import org.jfzr.redteam.guards.L071_DungeonEntryLockoutGuard.Decision;
import org.jfzr.redteam.guards.L084_EventLimitTxnGuard;
import org.jfzr.redteam.guards.L084_EventLimitTxnGuard.EntryVerifyOutcome;
import org.jfzr.redteam.guards.L084_EventLimitTxnGuard.EntryVerifyStatus;
import org.jfzr.redteam.guards.L084_EventLimitTxnGuard.ReserveOutcome;
import org.jfzr.session.Session;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageEntryResourceTxn;

public final class L071_EntryLockoutIntegrationFuzzTest {
  private static final String REGION_RAID = "RgRd01";
  private static final String STAGE_RAID = "Raid_RgRd01_Stage01";
  private static final String STAGE_EVENT = "Event_L071_Rechallenge";
  private static final String STAGE_EVENT_SINGLE = "Event_L071_SingleDaily";
  private static final String STAGE_NORMAL = "Normal_L071_Control";
  private static final int TICKET_ITEM_ID = 907101;
  private static final ZoneId BIZ_ZONE = ZoneId.of("Asia/Shanghai");
  private static final LocalDate BASE_DAY = LocalDate.of(2026, 12, 24);
  private static int assertions;

  private record MemberSpec(int charId, long accountId) {}

  private record PartyGateOutcome(boolean allowed, String reason, int failedCharId) {}

  private L071_EntryLockoutIntegrationFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path tempRoot = Files.createTempDirectory("l071-entry-lockout-int-");
    Path dbPath = tempRoot.resolve("l071-integration.sqlite");
    Database db = new Database(dbPath.toString(), new SoloBalance(false, 0, 0, 0, 1, 1, 0));
    try {
      initSchema(db);
      testFourPlayerSingleLockedMemberRejectsWholeParty(db);
      testFourPlayerSingleMissingTicketRejectsWholeParty(db);
      testExhaustedEventQuotaRechallengeInterception(db);
      testConcurrentRechallengeAndDeterministicPartyFuzz(db);
      System.out.println(
          "L071_ENTRY_LOCKOUT_INTEGRATION_FUZZ_TEST OK (" + assertions + " assertions)");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      deleteRecursive(tempRoot);
    }
  }

  private static void testFourPlayerSingleLockedMemberRejectsWholeParty(Database db)
      throws SQLException {
    String weekKey = RaidInstanceService.weekKey(Instant.now());
    P12WaveStateDao dao = new P12WaveStateDao(db);
    for (int lockedIdx = 0; lockedIdx < 4; lockedIdx++) {
      int baseChar = 1100 + lockedIdx * 10;
      List<MemberSpec> squad = buildSquad(baseChar, 5100L + lockedIdx * 10L);
      int raidSerial = createReadyFourPlayerRaid(db, dao, squad, weekKey, 2);
      MemberSpec locked = squad.get(lockedIdx);
      seedMultiWeeklyLock(db, locked.charId(), REGION_RAID, weekKey, 1);

      RaidActionResult strictRes = RaidInstanceService.startRaidWithPolicy(
          dao, raidSerial, squad.get(0).charId(), weekKey, StartRaidPolicy.STRICT);
      check(!strictRes.success()
          && strictRes.conditionResult() == RaidInstanceService.COND_MEMBER_LOCKED_OUT,
          "4人队第" + lockedIdx + "位满多人周CD时 STRICT 开团必须全队拒绝");
      check("RECRUITING".equals(queryRaidState(db, raidSerial)),
          "周锁拒入后 raid_instance.state 必须保持 RECRUITING");

      PartyGateOutcome gate = attemptAtomicPartyStartAndEntry(
          db, raidSerial, squad, weekKey, 1);
      check(!gate.allowed()
          && L071_DungeonEntryLockoutGuard.REASON_WEEKLY_LOCKED_MULTI.equals(gate.reason())
          && gate.failedCharId() == locked.charId(),
          "联调原子入场门禁必须因单人多人周锁全队回滚: idx=" + lockedIdx);
      assertAllMembersTickets(db, squad, 2, "多人周锁全队拒入后其余3人零扣票");
    }

    for (int lockedIdx = 0; lockedIdx < 4; lockedIdx++) {
      int baseChar = 1200 + lockedIdx * 10;
      List<MemberSpec> squad = buildSquad(baseChar, 5200L + lockedIdx * 10L);
      int raidSerial = createReadyFourPlayerRaid(db, dao, squad, weekKey, 2);
      MemberSpec locked = squad.get(lockedIdx);
      seedSoloWeeklyLock(db, locked.charId(), REGION_RAID, weekKey);

      RaidActionResult strictRes = RaidInstanceService.startRaidWithPolicy(
          dao, raidSerial, squad.get(0).charId(), weekKey, StartRaidPolicy.STRICT);
      check(!strictRes.success()
          && strictRes.conditionResult() == RaidInstanceService.COND_MEMBER_LOCKED_OUT,
          "4人队第" + lockedIdx + "位满单人周CD时 STRICT 跨模开团必须全队拒绝");

      PartyGateOutcome gate = attemptAtomicPartyStartAndEntry(
          db, raidSerial, squad, weekKey, 1);
      check(!gate.allowed()
          && L071_DungeonEntryLockoutGuard.REASON_WEEKLY_LOCKED_SOLO.equals(gate.reason())
          && gate.failedCharId() == locked.charId(),
          "联调原子入场门禁必须因单人跨模周锁全队回滚: idx=" + lockedIdx);
      assertAllMembersTickets(db, squad, 2, "单人周锁全队拒入后其余3人零扣票");
    }

    List<MemberSpec> cleanSquad = buildSquad(1300, 5300L);
    int cleanRaid = createReadyFourPlayerRaid(db, dao, cleanSquad, weekKey, 2);
    PartyGateOutcome okGate = attemptAtomicPartyStartAndEntry(
        db, cleanRaid, cleanSquad, weekKey, 1);
    check(okGate.allowed(), "4人全员无周锁且有门票时联调入场必须放行");
    check("IN_PROGRESS".equals(queryRaidState(db, cleanRaid)), "放行后团本状态应为 IN_PROGRESS");
    assertAllMembersTickets(db, cleanSquad, 1, "放行后4人各精确扣1张门票");
  }

  private static void testFourPlayerSingleMissingTicketRejectsWholeParty(Database db)
      throws SQLException {
    String weekKey = RaidInstanceService.weekKey(Instant.now());
    P12WaveStateDao dao = new P12WaveStateDao(db);
    String[] faultModes = {"ZERO", "SHORT", "EQUIPPED_ONLY"};
    for (int m = 0; m < faultModes.length; m++) {
      String mode = faultModes[m];
      for (int badIdx = 0; badIdx < 4; badIdx++) {
        int baseChar = 2100 + m * 100 + badIdx * 10;
        List<MemberSpec> squad = buildSquad(baseChar, 6100L + m * 100L + badIdx * 10L);
        int raidSerial = createReadyFourPlayerRaid(db, dao, squad, weekKey, 2);
        MemberSpec bad = squad.get(badIdx);
        applyTicketFault(db, bad.charId(), mode);

        PartyGateOutcome gate = attemptAtomicPartyStartAndEntry(
            db, raidSerial, squad, weekKey, 2);
        check(!gate.allowed()
            && L071_DungeonEntryLockoutGuard.REASON_INSUFFICIENT_TICKET.equals(gate.reason())
            && gate.failedCharId() == bad.charId(),
            "4人队仅第" + badIdx + "位门票故障(" + mode + ")必须全队拒入");
        check("RECRUITING".equals(queryRaidState(db, raidSerial)),
            "门票不足拒入后 raid_instance.state 必须回滚保持 RECRUITING");
        for (int i = 0; i < squad.size(); i++) {
          if (i != badIdx) {
            check(countUnequippedTickets(db, squad.get(i).charId()) == 2,
                "全队拒入后无故障队员(" + i + ")门票必须保持2张零扣减");
          }
        }
      }
    }
  }

  private static void testExhaustedEventQuotaRechallengeInterception(Database db)
      throws SQLException {
    seedEventRule(db, STAGE_EVENT, 2, 3, true, 50);
    seedEventRule(db, STAGE_EVENT_SINGLE, 1, 2, true, 50);
    long day1Ms = BASE_DAY.atTime(10, 0).atZone(BIZ_ZONE).toInstant().toEpochMilli();
    long day2Ms = BASE_DAY.plusDays(1).atTime(10, 0).atZone(BIZ_ZONE).toInstant().toEpochMilli();
    long day3Ms = BASE_DAY.plusDays(2).atTime(10, 0).atZone(BIZ_ZONE).toInstant().toEpochMilli();

    long accountId = 7100L;
    int alt1 = 3101;
    int alt2 = 3102;
    int altBaseline = 3109;
    seedCharacterAndFatigue(db, alt1, accountId, 70, 20, BASE_DAY);
    seedCharacterAndFatigue(db, alt2, accountId, 70, 20, BASE_DAY);
    seedCharacterAndFatigue(db, altBaseline, accountId, 70, 20, BASE_DAY);

    Decision d1 = runEventGuardTxn(db, accountId, 70, STAGE_EVENT, day1Ms);
    Decision d2 = runEventGuardTxn(db, accountId, 70, STAGE_EVENT, day1Ms);
    check(d1.allowed() && d2.allowed() && d2.dailyUsed() == 2,
        "同账号双小号消耗日限次 2/2 应成功");

    // 1) 基线对照：未接线前直接派发 OP_REQUEST_RECHALLENGE (0xBDD4) 会绕过活动限次返回 Result=0
    int baselineResult = dispatchRawRechallenge(db, altBaseline, accountId, STAGE_EVENT);
    check(baselineResult == 0, "基线对照确认：未接线前 OP_REQUEST_RECHALLENGE 会绕过活动限次");

    // 2) 接线后：在 StageEntryResourceTxn BeforeCommitHook 挂载 L071 守卫，满日限次强行再战 100% 拒绝并回滚疲劳
    int fatigueBefore = queryFatigueSpent(db, alt2, BASE_DAY);
    Decision rechDailyBlocked = executeWiredRechallenge(
        db, alt2, accountId, 70, STAGE_EVENT, BASE_DAY, day1Ms, 2);
    check(!rechDailyBlocked.allowed()
        && L071_DungeonEntryLockoutGuard.REASON_DAILY_LIMIT_REACHED.equals(
            rechDailyBlocked.reason()),
        "满日限次(2/2)发 OP_REQUEST_RECHALLENGE 必须被拦截, actual=" + rechDailyBlocked.reason());
    check(queryFatigueSpent(db, alt2, BASE_DAY) == fatigueBefore,
        "再战被拒后疲劳扣减必须原子回滚");

    // 3) ACTIVE 票据防复用：通过 L084 预占 1/1 后留下 ACTIVE 会话，强行再战不得复用旧票据
    long singleAcc = 7101L;
    int singleChar = 3103;
    seedCharacterAndFatigue(db, singleChar, singleAcc, 70, 20, BASE_DAY);
    P12WaveStateDao dao = new P12WaveStateDao(db);
    ReserveOutcome reserved = L084_EventLimitTxnGuard.checkAndReserveEventQuota(
        dao, singleChar, makeDungeonSession(singleChar, singleAcc, STAGE_EVENT_SINGLE),
        STAGE_EVENT_SINGLE, Instant.ofEpochMilli(day1Ms));
    check(reserved.allowed() && reserved.dailyUsed() == 1, "L084 预占 1/1 应生成 ACTIVE 票据");
    Decision rechWithActive = executeWiredRechallenge(
        db, singleChar, singleAcc, 70, STAGE_EVENT_SINGLE, BASE_DAY, day1Ms, 2);
    check(!rechWithActive.allowed()
        && L071_DungeonEntryLockoutGuard.REASON_DAILY_LIMIT_REACHED.equals(
            rechWithActive.reason()),
        "持有旧局 ACTIVE 票据时发 OP_REQUEST_RECHALLENGE 必须拒绝而非复用");
    check(queryFatigueSpent(db, singleChar, BASE_DAY) == 0, "旧票据再战被拒后疲劳必须保持0");

    // 4) 跨日打满周限次(3/3)后第3日强行再战拦截
    Decision day2Ok = executeWiredRechallenge(
        db, alt1, accountId, 70, STAGE_EVENT, BASE_DAY.plusDays(1), day2Ms, 2);
    check(day2Ok.allowed() && day2Ok.weeklyUsed() == 3, "次日未满周限次再战应放行并推进至 3/3");
    int fatigueBeforeDay3 = queryFatigueSpent(db, alt1, BASE_DAY.plusDays(2));
    Decision day3Blocked = executeWiredRechallenge(
        db, alt1, accountId, 70, STAGE_EVENT, BASE_DAY.plusDays(2), day3Ms, 2);
    check(!day3Blocked.allowed()
        && L071_DungeonEntryLockoutGuard.REASON_WEEKLY_LIMIT_REACHED.equals(day3Blocked.reason()),
        "满周限次(3/3)跨日发 OP_REQUEST_RECHALLENGE 必须拦截");
    check(queryFatigueSpent(db, alt1, BASE_DAY.plusDays(2)) == fatigueBeforeDay3,
        "满周限次再战被拒后疲劳必须保持不变");

    // 5) 阴性对照：无活动规则的常规普通本必须双胶囊均放行
    Decision normalRech = executeWiredRechallenge(
        db, alt1, accountId, 70, STAGE_NORMAL, BASE_DAY.plusDays(2), day3Ms, 2);
    check(normalRech.allowed()
        && L071_DungeonEntryLockoutGuard.REASON_NO_EVENT_RULE.equals(normalRech.reason()),
        "常规普通本再战必须放行, actual=" + normalRech.reason());
    try (Connection conn = db.open()) {
      EntryVerifyOutcome l084Normal = L084_EventLimitTxnGuard.verifyEventQuotaInEntryTxn(
          conn, accountId, alt1, STAGE_NORMAL, Instant.ofEpochMilli(day3Ms));
      check(l084Normal.allowed() && l084Normal.status() == EntryVerifyStatus.BYPASS_NO_RULE,
          "L084 对常规普通本必须快速放行");
    }
  }

  private static void testConcurrentRechallengeAndDeterministicPartyFuzz(Database db)
      throws Exception {
    long raceAcc = 7200L;
    int raceChar = 3201;
    long day1Ms = BASE_DAY.atTime(14, 0).atZone(BIZ_ZONE).toInstant().toEpochMilli();
    seedCharacterAndFatigue(db, raceChar, raceAcc, 70, 40, BASE_DAY);

    int threads = 8;
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger okCount = new AtomicInteger();
    AtomicInteger denyCount = new AtomicInteger();
    var pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        futures.add(pool.submit(() -> {
          start.await();
          Decision d = executeWiredRechallenge(
              db, raceChar, raceAcc, 70, STAGE_EVENT_SINGLE, BASE_DAY, day1Ms, 2);
          if (d.allowed()) {
            okCount.incrementAndGet();
          } else {
            denyCount.incrementAndGet();
          }
          return null;
        }));
      }
      start.countDown();
      for (Future<?> f : futures) {
        f.get(15, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }
    check(okCount.get() == 1 && denyCount.get() == 7,
        "8线程并发 OP_REQUEST_RECHALLENGE 争抢1次活动额度应精确1过7拒: ok=" + okCount.get());
    check(queryFatigueSpent(db, raceChar, BASE_DAY) == 2,
        "并发再战仅允许1次提交，疲劳总消耗必须精确为2");

    // 确定性 32 轮模糊矩阵：随机挑 1 名队员注入多人周锁/单人周锁/缺票或全员健康
    Random rng = new Random(20260710L);
    String weekKey = RaidInstanceService.weekKey(Instant.now());
    P12WaveStateDao dao = new P12WaveStateDao(db);
    for (int round = 0; round < 32; round++) {
      int baseChar = 4000 + round * 10;
      List<MemberSpec> squad = buildSquad(baseChar, 8000L + round * 10L);
      int raidSerial = createReadyFourPlayerRaid(db, dao, squad, weekKey, 1);
      int mode = rng.nextInt(4);
      int targetIdx = rng.nextInt(4);
      if (mode == 1) {
        seedMultiWeeklyLock(db, squad.get(targetIdx).charId(), REGION_RAID, weekKey, 1);
      } else if (mode == 2) {
        seedSoloWeeklyLock(db, squad.get(targetIdx).charId(), REGION_RAID, weekKey);
      } else if (mode == 3) {
        applyTicketFault(db, squad.get(targetIdx).charId(), "ZERO");
      }
      PartyGateOutcome out = attemptAtomicPartyStartAndEntry(db, raidSerial, squad, weekKey, 1);
      boolean expectAllow = (mode == 0);
      check(out.allowed() == expectAllow, "确定性fuzz第" + round + "轮判定不符: mode=" + mode);
      int expectedTickets = expectAllow ? 0 : 1;
      for (int i = 0; i < squad.size(); i++) {
        if (mode == 3 && i == targetIdx) {
          continue;
        }
        check(countUnequippedTickets(db, squad.get(i).charId()) == expectedTickets,
            "fuzz第" + round + "轮队员" + i + "门票守恒断言失败");
      }
    }
  }

  private static PartyGateOutcome attemptAtomicPartyStartAndEntry(
      Database db, int raidSerial, List<MemberSpec> squad, String weekKey, int ticketCount)
      throws SQLException {
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      try (PreparedStatement up = conn.prepareStatement(
          "UPDATE raid_instance SET state='IN_PROGRESS' WHERE raid_serial=? AND state='RECRUITING'")) {
        up.setInt(1, raidSerial);
        if (up.executeUpdate() != 1) {
          return new PartyGateOutcome(false, "RAID_NOT_RECRUITING", 0);
        }
      }
      for (MemberSpec m : squad) {
        Decision d = L071_DungeonEntryLockoutGuard.authorizeRaidStageEntry(
            conn, m.charId(), m.accountId(), STAGE_RAID, REGION_RAID, false,
            TICKET_ITEM_ID, ticketCount, weekKey);
        if (!d.allowed()) {
          return new PartyGateOutcome(false, d.reason(), m.charId());
        }
      }
      tx.commit();
      return new PartyGateOutcome(true, L071_DungeonEntryLockoutGuard.REASON_ALLOWED, 0);
    }
  }

  private static Decision executeWiredRechallenge(
      Database db, int charId, long accountId, int level, String stageId,
      LocalDate day, long nowMs, int fatigueCost) {
    VipEffectsDao.Active noVip = new VipEffectsDao.Active(0, "NONE", false, Map.of());
    ParallelMazeRules.EntryCheck noMaze =
        new ParallelMazeRules.EntryCheck(true, "non-maze", null, 0, 0, false);
    StageEntryResourceTxn.Request req = new StageEntryResourceTxn.Request(
        charId, stageId, "NORMAL", "", null, day, fatigueCost, noVip, 0, null, "", null, noMaze);
    Decision[] out = new Decision[1];
    try {
      StageEntryResourceTxn.Outcome txnOut = StageEntryResourceTxn.execute(
          db, null, req, (conn, entryRecorded) -> {
            Decision d = L071_DungeonEntryLockoutGuard.authorizeAndConsumeEventStageLimit(
                conn, accountId, level, stageId, nowMs);
            out[0] = d;
            if (!d.allowed()) {
              throw new SQLException("L071_RECHALLENGE_REJECT:" + d.reason());
            }
          });
      if (txnOut == null && out[0] == null) {
        return Decision.reject("TXN_REJECTED");
      }
      return out[0];
    } catch (SQLException rejected) {
      return out[0] != null ? out[0] : Decision.reject(rejected.getMessage());
    }
  }

  private static int dispatchRawRechallenge(
      Database db, int charId, long accountId, String stageId) {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    dao.upsertProgressionState(charId, "stage_restart_ready", "READY", 1);
    Session session = makeDungeonSession(charId, accountId, stageId);
    List<Packet> replies = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(
        db, session, new Packet(P12CombatStageService.OP_REQUEST_RECHALLENGE, new byte[0]),
        replies::add);
    check(handled && !replies.isEmpty(), "基线 OP_REQUEST_RECHALLENGE 应被 P12WaveRouter 处理");
    Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(
        P12BinaryWireCodec.route(P12CombatStageService.OP_REQUEST_RECHALLENGE),
        replies.get(replies.size() - 1).body());
    Object res = decoded.get("Result");
    return res instanceof Number n ? n.intValue() : -1;
  }

  private static Session makeDungeonSession(int charId, long accountId, String stageId) {
    Session s = new Session("l071-sess-" + charId, null, null);
    s.account("l071_user_" + accountId);
    s.accountId(accountId);
    s.characterId(charId);
    s.villageEntry(false);
    s.currentStage(stageId);
    return s;
  }

  private static List<MemberSpec> buildSquad(int baseCharId, long baseAccountId) {
    List<MemberSpec> list = new ArrayList<>(4);
    for (int i = 0; i < 4; i++) {
      list.add(new MemberSpec(baseCharId + i, baseAccountId + i));
    }
    return list;
  }

  private static int createReadyFourPlayerRaid(
      Database db, P12WaveStateDao dao, List<MemberSpec> squad, String weekKey, int ticketsEach)
      throws SQLException {
    for (MemberSpec m : squad) {
      seedCharacterAndCombatPower(db, m.charId(), m.accountId(), 70, 50_000L);
      seedInventory(db, m.charId(), String.valueOf(TICKET_ITEM_ID), TICKET_ITEM_ID, ticketsEach, 0);
    }
    MemberSpec leader = squad.get(0);
    int serial = RaidInstanceService.createRaid(
        dao, leader.charId(), leader.accountId(), "P" + leader.charId(),
        "L071_Squad_" + leader.charId(), REGION_RAID, 3);
    check(serial > 0, "创建4人团本应成功");
    for (int i = 1; i < squad.size(); i++) {
      MemberSpec m = squad.get(i);
      boolean joined = RaidInstanceService.joinRaid(
          dao, serial, m.charId(), m.accountId(), "P" + m.charId(), 1, weekKey);
      check(joined, "队员加入4人团本应成功: char=" + m.charId());
    }
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn);
        PreparedStatement ps = conn.prepareStatement(
            "UPDATE raid_member SET is_ready=1, in_waiting_village=1 WHERE raid_serial=?")) {
      ps.setInt(1, serial);
      ps.executeUpdate();
      tx.commit();
    }
    return serial;
  }

  private static void applyTicketFault(Database db, int charId, String mode) throws SQLException {
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      try (PreparedStatement del = conn.prepareStatement(
          "DELETE FROM character_inventory WHERE character_id=?")) {
        del.setInt(1, charId);
        del.executeUpdate();
      }
      tx.commit();
    }
    if ("SHORT".equals(mode)) {
      seedInventory(db, charId, String.valueOf(TICKET_ITEM_ID), TICKET_ITEM_ID, 1, 0);
    } else if ("EQUIPPED_ONLY".equals(mode)) {
      seedInventory(db, charId, String.valueOf(TICKET_ITEM_ID), TICKET_ITEM_ID, 5, 1);
    }
  }

  private static void assertAllMembersTickets(
      Database db, List<MemberSpec> squad, int expected, String label) throws SQLException {
    for (MemberSpec m : squad) {
      check(countUnequippedTickets(db, m.charId()) == expected,
          label + " (char=" + m.charId() + ")");
    }
  }

  private static Decision runEventGuardTxn(
      Database db, long accountId, int level, String stageId, long nowMs) throws SQLException {
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      Decision d = L071_DungeonEntryLockoutGuard.authorizeAndConsumeEventStageLimit(
          conn, accountId, level, stageId, nowMs);
      if (d.allowed()) {
        tx.commit();
      }
      return d;
    }
  }

  private static void initSchema(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      StageEventLimitStore.ensureSchema(conn);
      st.execute("CREATE TABLE IF NOT EXISTS game_character ("
          + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL DEFAULT 1, "
          + "gold INTEGER NOT NULL DEFAULT 0, level INTEGER NOT NULL DEFAULT 70)");
      st.execute("CREATE TABLE IF NOT EXISTS rank_combat_power ("
          + "character_id INTEGER PRIMARY KEY, combat_power INTEGER NOT NULL DEFAULT 50000)");
      st.execute("CREATE TABLE IF NOT EXISTS p9_solo_raid_weekly_lock ("
          + "character_id INTEGER NOT NULL, region_id TEXT NOT NULL, week_key TEXT NOT NULL, "
          + "cleared_at INTEGER NOT NULL, PRIMARY KEY (character_id, region_id, week_key))");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory ("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
          + "slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL DEFAULT 0, "
          + "item_serial INTEGER NOT NULL DEFAULT 1, item_id TEXT NOT NULL, "
          + "item_row_id INTEGER DEFAULT 0, stack_count INTEGER DEFAULT 1, "
          + "equipped INTEGER DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS fatigue_rule ("
          + "id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL)");
      st.execute("INSERT OR REPLACE INTO fatigue_rule(id, base_max) VALUES(1, 100)");
      st.execute("CREATE TABLE IF NOT EXISTS character_fatigue ("
          + "character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, "
          + "base_spent INTEGER NOT NULL DEFAULT 0, "
          + "membership_spent INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS character_dungeon_entry ("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
          + "stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, "
          + "origin_village TEXT, entered_at TEXT NOT NULL)");
    }
  }

  private static void seedCharacterAndCombatPower(
      Database db, int charId, long accountId, int level, long combatPower) throws SQLException {
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT OR REPLACE INTO game_character(id, account_id, gold, level) VALUES(?,?,0,?)")) {
        ps.setInt(1, charId);
        ps.setLong(2, accountId);
        ps.setInt(3, level);
        ps.executeUpdate();
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT OR REPLACE INTO rank_combat_power(character_id, combat_power) VALUES(?,?)")) {
        ps.setInt(1, charId);
        ps.setLong(2, combatPower);
        ps.executeUpdate();
      }
      tx.commit();
    }
  }

  private static void seedCharacterAndFatigue(
      Database db, int charId, long accountId, int level, int maxFatigue, LocalDate day)
      throws SQLException {
    seedCharacterAndCombatPower(db, charId, accountId, level, 50_000L);
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT OR REPLACE INTO fatigue_rule(id, base_max) VALUES(1, ?)")) {
        ps.setInt(1, maxFatigue);
        ps.executeUpdate();
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT OR REPLACE INTO character_fatigue(character_id, business_day, base_spent, "
              + "membership_spent) VALUES(?,?,0,0)")) {
        ps.setInt(1, charId);
        ps.setString(2, day.toString());
        ps.executeUpdate();
      }
      tx.commit();
    }
  }

  private static void seedInventory(
      Database db, int charId, String itemId, int itemRowId, int stackCount, int equipped)
      throws SQLException {
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn);
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO character_inventory(character_id, item_id, item_row_id, stack_count, "
                + "equipped) VALUES(?,?,?,?,?)")) {
      ps.setInt(1, charId);
      ps.setString(2, itemId);
      ps.setInt(3, itemRowId);
      ps.setInt(4, stackCount);
      ps.setInt(5, equipped);
      ps.executeUpdate();
      tx.commit();
    }
  }

  private static void seedMultiWeeklyLock(
      Database db, int charId, String regionId, String weekKey, int clearCount)
      throws SQLException {
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn);
        PreparedStatement ps = conn.prepareStatement(
            "INSERT OR REPLACE INTO raid_weekly_lockout(character_id, region_id, week_key, "
                + "clear_count, last_raid_serial, cleared_at) VALUES(?,?,?,?,?,?)")) {
      ps.setInt(1, charId);
      ps.setString(2, regionId);
      ps.setString(3, weekKey);
      ps.setInt(4, clearCount);
      ps.setInt(5, 999);
      ps.setLong(6, System.currentTimeMillis());
      ps.executeUpdate();
      tx.commit();
    }
  }

  private static void seedSoloWeeklyLock(
      Database db, int charId, String regionId, String weekKey) throws SQLException {
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn);
        PreparedStatement ps = conn.prepareStatement(
            "INSERT OR REPLACE INTO p9_solo_raid_weekly_lock(character_id, region_id, week_key, "
                + "cleared_at) VALUES(?,?,?,?)")) {
      ps.setInt(1, charId);
      ps.setString(2, regionId);
      ps.setString(3, weekKey);
      ps.setLong(4, System.currentTimeMillis());
      ps.executeUpdate();
      tx.commit();
    }
  }

  private static void seedEventRule(
      Database db, String stageKey, int dailyLimit, int weeklyLimit, boolean enabled, int minLevel)
      throws SQLException {
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn);
        PreparedStatement ps = conn.prepareStatement(
            "INSERT OR REPLACE INTO g12_account_stage_limit_rule(stage_key, daily_limit, "
                + "weekly_limit, enabled, min_level) VALUES(?,?,?,?,?)")) {
      ps.setString(1, stageKey);
      ps.setInt(2, dailyLimit);
      ps.setInt(3, weeklyLimit);
      ps.setInt(4, enabled ? 1 : 0);
      ps.setInt(5, minLevel);
      ps.executeUpdate();
      tx.commit();
    }
  }

  private static String queryRaidState(Database db, int raidSerial) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT state FROM raid_instance WHERE raid_serial=?")) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static int countUnequippedTickets(Database db, int charId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
                + "WHERE character_id=? AND (item_id=? OR item_row_id=?) AND equipped=0")) {
      ps.setInt(1, charId);
      ps.setString(2, String.valueOf(TICKET_ITEM_ID));
      ps.setInt(3, TICKET_ITEM_ID);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int queryFatigueSpent(Database db, int charId, LocalDate day) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT base_spent FROM character_fatigue WHERE character_id=? AND business_day=?")) {
      ps.setInt(1, charId);
      ps.setString(2, day.toString());
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L071_EntryLockoutIntegrationFuzzTest failed: " + message);
    }
  }

  private static void deleteRecursive(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          System.err.println("cleanup skipped: " + path);
        }
      });
    } catch (Exception failure) {
      System.err.println("cleanup walk failed: " + failure.getMessage());
    }
  }
}
