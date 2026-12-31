// 【模块职责】红队靶场矩阵测试：验证 L071 团本周锁、未开团强进、无门票、多小号活动本限次及常规本/迷宫阴性对照。
// 【上游入口与下游输出】独立 main 入口调用 L071_DungeonEntryLockoutGuard 与 StageEntryResourceTxn，读写隔离临时 SQLite 库。
// 【线程模型与不变量】并发场景使用 CountDownLatch 对齐 8 线程争抢 WriteTxn；结束后清理全部临时文件，零超卖与零负库存。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅使用临时目录与合成数据，保留全量正/阴性对照与并发断言。

package org.jfzr.redteam;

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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.VipEffectsDao;
import org.jfzr.feature.StageEventLimitStore;
import org.jfzr.feature.WriteTxn;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.redteam.guards.L071_DungeonEntryLockoutGuard;
import org.jfzr.redteam.guards.L071_DungeonEntryLockoutGuard.Decision;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageEntryResourceTxn;

public final class PartyRaidDungeonFuzzTest_PR1344 {
  private static final String REGION_RAID_A = "RgRd01";
  private static final String REGION_RAID_B = "RgRd02";
  private static final String STAGE_RAID_A = "Raid_RgRd01_Stage01";
  private static final String STAGE_EVENT_BOSS = "Event_Boss_L071";
  private static final String STAGE_EVENT_DISABLED = "Event_Disabled_L071";
  private static final String STAGE_NORMAL = "Normal_Dungeon_01";
  private static final String STAGE_MAZE = "ParallelMaze_L071";
  private static final int TICKET_ITEM_ID = 907101;
  private static final String MAZE_TICKET_ID = "Item_Maze_Ticket_L071";
  private static final ZoneId BIZ_ZONE = ZoneId.of("Asia/Shanghai");

  private PartyRaidDungeonFuzzTest_PR1344() {}

  public static void main(String[] args) throws Exception {
    Path tempRoot = Files.createTempDirectory("l071-party-raid-fuzz-");
    Path dbPath = tempRoot.resolve("l071-fixture.sqlite");
    try {
      Database db = new Database(dbPath.toString(), new SoloBalance(false, 0, 0, 0, 1, 1, 0));
      initSchema(db);
      testNormalMultiRaidEntryAndMultiSlotTicketDeduct(db);
      testMultiAndSoloWeeklyLockoutCrossModeRejection(db);
      testUnopenedOrNonMemberRaidRejectionMatrix(db);
      testMissingInsufficientAndEquippedTicketRejection(db);
      testSoloRaidAuthorizedAndLockedAfterClear(db);
      testEventStageAccountLimitAndMultiAltBypassMatrix(db);
      testNormalDungeonAndMazeNegativeControlWithTxnRollback(db);
      testConcurrentTicketAndEventLimitRace(db);
      System.out.println("L071_PARTY_RAID_DUNGEON_FUZZ_TEST OK");
    } finally {
      deleteRecursive(tempRoot);
    }
  }

  private static void testNormalMultiRaidEntryAndMultiSlotTicketDeduct(Database db)
      throws SQLException {
    String weekKey = RaidInstanceService.weekKey(Instant.now());
    int charId = 1001;
    long accountId = 5001L;
    seedRaidInstance(db, 101, REGION_RAID_A, charId, accountId, "IN_PROGRESS");
    seedInventory(db, charId, String.valueOf(TICKET_ITEM_ID), TICKET_ITEM_ID, 1, 0);
    seedInventory(db, charId, String.valueOf(TICKET_ITEM_ID), TICKET_ITEM_ID, 2, 0);

    Decision first = runRaidTxn(db, charId, accountId, STAGE_RAID_A, REGION_RAID_A, false,
        TICKET_ITEM_ID, 1, weekKey);
    check(first.allowed(), "正常多人团本第1次应放行: " + first.reason());
    check(first.consumedTickets() == 1, "第1次应精确扣减1张门票");
    check(countTickets(db, charId, TICKET_ITEM_ID) == 2, "第1次扣减后剩余门票应为2");

    Decision second = runRaidTxn(db, charId, accountId, STAGE_RAID_A, REGION_RAID_A, false,
        TICKET_ITEM_ID, 2, weekKey);
    check(second.allowed(), "正常多人团本第2次应放行: " + second.reason());
    check(second.consumedTickets() == 2, "第2次应精确扣减2张门票");
    check(countTickets(db, charId, TICKET_ITEM_ID) == 0, "第2次扣减后剩余门票应为0");
  }

  private static void testMultiAndSoloWeeklyLockoutCrossModeRejection(Database db)
      throws SQLException {
    String weekKey = RaidInstanceService.weekKey(Instant.now());
    int multiLockedChar = 1002;
    long multiLockedAcc = 5002L;
    seedRaidInstance(db, 102, REGION_RAID_A, multiLockedChar, multiLockedAcc, "IN_PROGRESS");
    seedInventory(db, multiLockedChar, String.valueOf(TICKET_ITEM_ID), TICKET_ITEM_ID, 3, 0);
    seedMultiWeeklyLock(db, multiLockedChar, REGION_RAID_A, weekKey, 1);

    Decision multiDenied = runRaidTxn(db, multiLockedChar, multiLockedAcc, STAGE_RAID_A,
        REGION_RAID_A, false, TICKET_ITEM_ID, 1, weekKey);
    check(!multiDenied.allowed(), "多人周锁角色直发多人团本必须拒绝");
    check(L071_DungeonEntryLockoutGuard.REASON_WEEKLY_LOCKED_MULTI.equals(multiDenied.reason()),
        "应返回多人周锁原因: " + multiDenied.reason());
    Decision crossSoloDenied = runRaidTxn(db, multiLockedChar, multiLockedAcc, STAGE_RAID_A,
        REGION_RAID_A, true, TICKET_ITEM_ID, 1, weekKey);
    check(!crossSoloDenied.allowed(), "多人周锁角色切单人模式跨模强进必须拒绝");
    check(countTickets(db, multiLockedChar, TICKET_ITEM_ID) == 3, "周锁拒绝后门票不得扣减");

    int soloLockedChar = 1003;
    long soloLockedAcc = 5003L;
    seedRaidInstance(db, 103, REGION_RAID_A, soloLockedChar, soloLockedAcc, "IN_PROGRESS");
    seedInventory(db, soloLockedChar, String.valueOf(TICKET_ITEM_ID), TICKET_ITEM_ID, 2, 0);
    seedSoloWeeklyLock(db, soloLockedChar, REGION_RAID_A, weekKey);

    Decision soloDenied = runRaidTxn(db, soloLockedChar, soloLockedAcc, STAGE_RAID_A,
        REGION_RAID_A, true, TICKET_ITEM_ID, 1, weekKey);
    check(!soloDenied.allowed(), "单人周锁角色直发单人团本必须拒绝");
    check(L071_DungeonEntryLockoutGuard.REASON_WEEKLY_LOCKED_SOLO.equals(soloDenied.reason()),
        "应返回单人周锁原因: " + soloDenied.reason());
    Decision crossMultiDenied = runRaidTxn(db, soloLockedChar, soloLockedAcc, STAGE_RAID_A,
        REGION_RAID_A, false, TICKET_ITEM_ID, 1, weekKey);
    check(!crossMultiDenied.allowed(), "单人周锁角色切多人模式跨模强进必须拒绝");
    check(countTickets(db, soloLockedChar, TICKET_ITEM_ID) == 2, "单人周锁拒绝后门票不得扣减");
  }

  private static void testUnopenedOrNonMemberRaidRejectionMatrix(Database db) throws SQLException {
    String weekKey = RaidInstanceService.weekKey(Instant.now());
    int noRaidChar = 1010;
    seedInventory(db, noRaidChar, String.valueOf(TICKET_ITEM_ID), TICKET_ITEM_ID, 2, 0);
    checkRaidRejected(db, noRaidChar, 5010L, REGION_RAID_A, weekKey,
        L071_DungeonEntryLockoutGuard.REASON_RAID_NOT_IN_PROGRESS, "完全未开团直发0xD20F");

    String[] nonActiveStates = {"RECRUITING", "FAILED", "CLEARED", "DISBANDED"};
    for (int i = 0; i < nonActiveStates.length; i++) {
      int charId = 1011 + i;
      long accId = 5011L + i;
      seedRaidInstance(db, 111 + i, REGION_RAID_A, charId, accId, nonActiveStates[i]);
      seedInventory(db, charId, String.valueOf(TICKET_ITEM_ID), TICKET_ITEM_ID, 2, 0);
      checkRaidRejected(db, charId, accId, REGION_RAID_A, weekKey,
          L071_DungeonEntryLockoutGuard.REASON_RAID_NOT_IN_PROGRESS,
          "非IN_PROGRESS状态(" + nonActiveStates[i] + ")强进");
      check(countTickets(db, charId, TICKET_ITEM_ID) == 2, "状态拒绝后门票应保持2");
    }

    int outsiderChar = 1020;
    seedInventory(db, outsiderChar, String.valueOf(TICKET_ITEM_ID), TICKET_ITEM_ID, 2, 0);
    checkRaidRejected(db, outsiderChar, 5020L, REGION_RAID_A, weekKey,
        L071_DungeonEntryLockoutGuard.REASON_RAID_NOT_IN_PROGRESS, "旁观者不在raid_member强进");

    int wrongRegionChar = 1021;
    long wrongRegionAcc = 5021L;
    seedRaidInstance(db, 121, REGION_RAID_B, wrongRegionChar, wrongRegionAcc, "IN_PROGRESS");
    seedInventory(db, wrongRegionChar, String.valueOf(TICKET_ITEM_ID), TICKET_ITEM_ID, 2, 0);
    checkRaidRejected(db, wrongRegionChar, wrongRegionAcc, REGION_RAID_A, weekKey,
        L071_DungeonEntryLockoutGuard.REASON_RAID_NOT_IN_PROGRESS, "跨region_id串团强进");
    check(countTickets(db, wrongRegionChar, TICKET_ITEM_ID) == 2, "跨区拒绝后门票应保持2");
  }

  private static void testMissingInsufficientAndEquippedTicketRejection(Database db)
      throws SQLException {
    String weekKey = RaidInstanceService.weekKey(Instant.now());
    int noTicketChar = 1030;
    long noTicketAcc = 5030L;
    seedRaidInstance(db, 130, REGION_RAID_A, noTicketChar, noTicketAcc, "IN_PROGRESS");
    checkRaidRejected(db, noTicketChar, noTicketAcc, REGION_RAID_A, weekKey,
        L071_DungeonEntryLockoutGuard.REASON_INSUFFICIENT_TICKET, "无门票强进");

    int shortTicketChar = 1031;
    long shortTicketAcc = 5031L;
    seedRaidInstance(db, 131, REGION_RAID_A, shortTicketChar, shortTicketAcc, "IN_PROGRESS");
    seedInventory(db, shortTicketChar, String.valueOf(TICKET_ITEM_ID), TICKET_ITEM_ID, 1, 0);
    Decision shortDenied = runRaidTxn(db, shortTicketChar, shortTicketAcc, STAGE_RAID_A,
        REGION_RAID_A, false, TICKET_ITEM_ID, 2, weekKey);
    check(!shortDenied.allowed(), "门票不足(1<2)必须拒绝");
    check(L071_DungeonEntryLockoutGuard.REASON_INSUFFICIENT_TICKET.equals(shortDenied.reason()),
        "门票不足原因不匹配: " + shortDenied.reason());
    check(countTickets(db, shortTicketChar, TICKET_ITEM_ID) == 1, "门票不足拒绝后不得扣减");

    int equippedChar = 1032;
    long equippedAcc = 5032L;
    seedRaidInstance(db, 132, REGION_RAID_A, equippedChar, equippedAcc, "IN_PROGRESS");
    seedInventory(db, equippedChar, String.valueOf(TICKET_ITEM_ID), TICKET_ITEM_ID, 5, 1);
    checkRaidRejected(db, equippedChar, equippedAcc, REGION_RAID_A, weekKey,
        L071_DungeonEntryLockoutGuard.REASON_INSUFFICIENT_TICKET, "仅已装备道具充当门票强进");
  }

  private static void testSoloRaidAuthorizedAndLockedAfterClear(Database db) throws SQLException {
    String weekKey = RaidInstanceService.weekKey(Instant.now());
    int soloChar = 1040;
    long soloAcc = 5040L;
    seedInventory(db, soloChar, "Item_Raid_Ticket_RowMatch", TICKET_ITEM_ID, 2, 0);

    Decision ok = runRaidTxn(db, soloChar, soloAcc, STAGE_RAID_A, REGION_RAID_A, true,
        TICKET_ITEM_ID, 1, weekKey);
    check(ok.allowed(), "单人团本合规入场应放行(兼容 item_row_id): " + ok.reason());
    check(countTickets(db, soloChar, TICKET_ITEM_ID) == 1, "单人团本应精确扣减1张门票");

    seedSoloWeeklyLock(db, soloChar, REGION_RAID_A, weekKey);
    Decision blocked = runRaidTxn(db, soloChar, soloAcc, STAGE_RAID_A, REGION_RAID_A, true,
        TICKET_ITEM_ID, 1, weekKey);
    check(!blocked.allowed(), "单人通关写锁后再次进本必须拒绝");
    check(countTickets(db, soloChar, TICKET_ITEM_ID) == 1, "锁定拒绝后剩余门票应仍为1");
  }

  private static void testEventStageAccountLimitAndMultiAltBypassMatrix(Database db)
      throws SQLException {
    seedEventRule(db, STAGE_EVENT_BOSS, 2, 3, true, 50);
    seedEventRule(db, STAGE_EVENT_DISABLED, 5, 10, false, 1);

    long accountA = 9001L;
    long accountB = 9002L;
    long thuDay1 = LocalDate.of(2026, 12, 24).atTime(10, 0).atZone(BIZ_ZONE).toInstant().toEpochMilli();
    long friDay2 = LocalDate.of(2026, 12, 25).atTime(10, 0).atZone(BIZ_ZONE).toInstant().toEpochMilli();
    long satDay3 = LocalDate.of(2026, 12, 26).atTime(10, 0).atZone(BIZ_ZONE).toInstant().toEpochMilli();

    Decision disabled = runEventTxn(db, accountA, 70, STAGE_EVENT_DISABLED, thuDay1);
    check(!disabled.allowed()
        && L071_DungeonEntryLockoutGuard.REASON_EVENT_RULE_DISABLED.equals(disabled.reason()),
        "禁用活动本规则必须拒绝");

    Decision lowLv = runEventTxn(db, accountA, 49, STAGE_EVENT_BOSS, thuDay1);
    check(!lowLv.allowed()
        && L071_DungeonEntryLockoutGuard.REASON_LEVEL_TOO_LOW.equals(lowLv.reason()),
        "低于活动本最低等级必须拒绝");

    Decision alt1 = runEventTxn(db, accountA, 60, STAGE_EVENT_BOSS, thuDay1);
    check(alt1.allowed() && alt1.dailyUsed() == 1 && alt1.weeklyUsed() == 1,
        "小号A第1次进活动本应通过");
    Decision alt2 = runEventTxn(db, accountA, 70, STAGE_EVENT_BOSS, thuDay1);
    check(alt2.allowed() && alt2.dailyUsed() == 2 && alt2.weeklyUsed() == 2,
        "同账号小号B第2次进活动本应通过");
    Decision alt3Blocked = runEventTxn(db, accountA, 70, STAGE_EVENT_BOSS, thuDay1);
    check(!alt3Blocked.allowed()
        && L071_DungeonEntryLockoutGuard.REASON_DAILY_LIMIT_REACHED.equals(alt3Blocked.reason()),
        "同账号小号C跳过0x81A0直发0xD20F超日限次必须100%拒绝");

    Decision nextDayAlt3 = runEventTxn(db, accountA, 70, STAGE_EVENT_BOSS, friDay2);
    check(nextDayAlt3.allowed() && nextDayAlt3.dailyUsed() == 1 && nextDayAlt3.weeklyUsed() == 3,
        "跨业务日同周内第3次应通过并打满周限次");
    Decision weeklyBlocked = runEventTxn(db, accountA, 70, STAGE_EVENT_BOSS, satDay3);
    check(!weeklyBlocked.allowed()
        && L071_DungeonEntryLockoutGuard.REASON_WEEKLY_LIMIT_REACHED.equals(weeklyBlocked.reason()),
        "同账号超周限次(3/3)切换小号直发必须100%拒绝");

    Decision otherAccount = runEventTxn(db, accountB, 70, STAGE_EVENT_BOSS, satDay3);
    check(otherAccount.allowed() && otherAccount.dailyUsed() == 1 && otherAccount.weeklyUsed() == 1,
        "不同账号应享有独立活动本配额");
  }

  private static void testNormalDungeonAndMazeNegativeControlWithTxnRollback(Database db)
      throws SQLException {
    long nowMs = System.currentTimeMillis();
    Decision normalNoRule = runEventTxn(db, 9001L, 70, STAGE_NORMAL, nowMs);
    check(normalNoRule.allowed()
        && L071_DungeonEntryLockoutGuard.REASON_NO_EVENT_RULE.equals(normalNoRule.reason()),
        "常规普通本无活动规则时必须放行");

    int charId = 2001;
    LocalDate day = LocalDate.of(2026, 12, 24);
    seedCharacterAndFatigue(db, charId, 1000L, 10, day);
    seedInventory(db, charId, MAZE_TICKET_ID, 0, 2, 0);

    ParallelMazeRules.Step mazeStep = new ParallelMazeRules.Step(
        70, 100, "Boss", 0L, 200L, Map.of(MAZE_TICKET_ID, 1), Map.of());
    ParallelMazeRules.EntryCheck mazeCheck =
        new ParallelMazeRules.EntryCheck(true, "ok", mazeStep, 1, 0, false);
    VipEffectsDao.Active noVip = new VipEffectsDao.Active(0, "NONE", false, Map.of());
    StageEntryResourceTxn.Request mazeReq = new StageEntryResourceTxn.Request(
        charId, STAGE_MAZE, "NORMAL", "Town01", null, day, 2, noVip, 2, null, "", null, mazeCheck);

    StageEntryResourceTxn.Outcome okOut = StageEntryResourceTxn.execute(db, null, mazeReq);
    check(okOut != null && MAZE_TICKET_ID.equals(okOut.ticketId()) && okOut.remainingDailyCount() == 1,
        "阴性对照：平行迷宫原有 StageEntryResourceTxn 扣票/金币/疲劳/日限次应100%保持不变");
    check(queryGold(db, charId) == 800L, "迷宫扣费后金币应为800");
    check(queryFatigueSpent(db, charId, day) == 2, "迷宫扣疲劳后已消耗应为2");
    check(countTicketsByStringId(db, charId, MAZE_TICKET_ID) == 1, "迷宫扣票后应剩余1张");

    // 模拟在 StageEntryResourceTxn.execute 的 BeforeCommitHook 中挂载 L071 守卫且被拒绝，验证整事务回滚
    String weekKey = RaidInstanceService.weekKey(Instant.now());
    seedMultiWeeklyLock(db, charId, REGION_RAID_A, weekKey, 1);
    boolean rejectedByHook = false;
    try {
      StageEntryResourceTxn.execute(db, null, mazeReq, (conn, entryRecorded) -> {
        Decision guard = L071_DungeonEntryLockoutGuard.authorizeRaidStageEntry(
            conn, charId, 7001L, STAGE_RAID_A, REGION_RAID_A, false, TICKET_ITEM_ID, 1, weekKey);
        if (!guard.allowed()) {
          throw new SQLException("L071_REJECT:" + guard.reason());
        }
      });
    } catch (SQLException expected) {
      rejectedByHook = expected.getMessage().contains("L071_REJECT:");
    }
    check(rejectedByHook, "BeforeCommitHook 挂载 L071 拒绝时应中止提交");
    check(queryGold(db, charId) == 800L, "事务回滚后金币必须保持800");
    check(queryFatigueSpent(db, charId, day) == 2, "事务回滚后已消耗疲劳必须保持2");
    check(countTicketsByStringId(db, charId, MAZE_TICKET_ID) == 1, "事务回滚后迷宫门票必须保持1");
  }

  private static void testConcurrentTicketAndEventLimitRace(Database db) throws Exception {
    String weekKey = RaidInstanceService.weekKey(Instant.now());
    int raidChar = 3001;
    long raidAcc = 8001L;
    seedRaidInstance(db, 301, REGION_RAID_A, raidChar, raidAcc, "IN_PROGRESS");
    seedInventory(db, raidChar, String.valueOf(TICKET_ITEM_ID), TICKET_ITEM_ID, 2, 0);

    int threads = 8;
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger raidAllowed = new AtomicInteger();
    AtomicInteger raidDenied = new AtomicInteger();
    var pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        futures.add(pool.submit(() -> {
          start.await();
          Decision d = runRaidTxn(db, raidChar, raidAcc, STAGE_RAID_A, REGION_RAID_A, false,
              TICKET_ITEM_ID, 1, weekKey);
          if (d.allowed()) {
            raidAllowed.incrementAndGet();
          } else {
            raidDenied.incrementAndGet();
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
    check(raidAllowed.get() == 2 && raidDenied.get() == 6,
        "8线程争抢2张团本门票应精确2过6拒，实际: ok=" + raidAllowed.get() + " deny=" + raidDenied.get());
    check(countTickets(db, raidChar, TICKET_ITEM_ID) == 0, "并发扣减后剩余门票应为0且无负库存");

    long raceAccount = 8002L;
    long nowMs = LocalDate.of(2026, 12, 24).atTime(12, 0).atZone(BIZ_ZONE).toInstant().toEpochMilli();
    CountDownLatch eventStart = new CountDownLatch(1);
    AtomicInteger eventAllowed = new AtomicInteger();
    var pool2 = Executors.newFixedThreadPool(threads);
    try {
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        futures.add(pool2.submit(() -> {
          eventStart.await();
          Decision d = runEventTxn(db, raceAccount, 70, STAGE_EVENT_BOSS, nowMs);
          if (d.allowed()) {
            eventAllowed.incrementAndGet();
          }
          return null;
        }));
      }
      eventStart.countDown();
      for (Future<?> f : futures) {
        f.get(15, TimeUnit.SECONDS);
      }
    } finally {
      pool2.shutdownNow();
    }
    check(eventAllowed.get() == 2, "8线程同账号多小号并发争抢日限次2应精确放行2次，实际: " + eventAllowed.get());
  }

  private static void checkRaidRejected(
      Database db, int charId, long accId, String regionId, String weekKey,
      String expectedReason, String label) throws SQLException {
    Decision d = runRaidTxn(db, charId, accId, STAGE_RAID_A, regionId, false,
        TICKET_ITEM_ID, 1, weekKey);
    check(!d.allowed(), label + "必须拒绝");
    check(expectedReason.equals(d.reason()),
        label + "原因不符: expected=" + expectedReason + " actual=" + d.reason());
  }

  private static Decision runRaidTxn(
      Database db, int charId, long accId, String stageId, String regionId, boolean soloMode,
      int ticketItemId, int ticketCount, String weekKey) throws SQLException {
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      Decision decision = L071_DungeonEntryLockoutGuard.authorizeRaidStageEntry(
          conn, charId, accId, stageId, regionId, soloMode, ticketItemId, ticketCount, weekKey);
      if (decision.allowed()) {
        tx.commit();
      }
      return decision;
    }
  }

  private static Decision runEventTxn(
      Database db, long accId, int level, String stageId, long nowMs) throws SQLException {
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      Decision decision = L071_DungeonEntryLockoutGuard.authorizeAndConsumeEventStageLimit(
          conn, accId, level, stageId, nowMs);
      if (decision.allowed()) {
        tx.commit();
      }
      return decision;
    }
  }

  private static void initSchema(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      StageEventLimitStore.ensureSchema(conn);
      st.execute(
          "CREATE TABLE IF NOT EXISTS raid_instance ("
              + "raid_serial INTEGER PRIMARY KEY, title TEXT NOT NULL, region_id TEXT NOT NULL, "
              + "leader_id INTEGER NOT NULL, leader_account_id INTEGER NOT NULL, "
              + "state TEXT NOT NULL, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS raid_member ("
              + "raid_serial INTEGER NOT NULL, character_id INTEGER NOT NULL, "
              + "account_id INTEGER NOT NULL, player_name TEXT NOT NULL, "
              + "class_type INTEGER NOT NULL, level INTEGER NOT NULL, "
              + "joined_at INTEGER NOT NULL, PRIMARY KEY (raid_serial, character_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS raid_weekly_lockout ("
              + "character_id INTEGER NOT NULL, region_id TEXT NOT NULL, week_key TEXT NOT NULL, "
              + "clear_count INTEGER NOT NULL DEFAULT 0, last_raid_serial INTEGER NOT NULL DEFAULT 0, "
              + "cleared_at INTEGER NOT NULL, PRIMARY KEY (character_id, region_id, week_key))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p9_solo_raid_weekly_lock ("
              + "character_id INTEGER NOT NULL, region_id TEXT NOT NULL, week_key TEXT NOT NULL, "
              + "cleared_at INTEGER NOT NULL, PRIMARY KEY (character_id, region_id, week_key))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL DEFAULT 0, "
              + "item_serial INTEGER NOT NULL DEFAULT 1, item_id TEXT NOT NULL, "
              + "item_row_id INTEGER DEFAULT 0, stack_count INTEGER DEFAULT 1, "
              + "equipped INTEGER DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_character ("
              + "id INTEGER PRIMARY KEY, gold INTEGER NOT NULL DEFAULT 0, "
              + "level INTEGER NOT NULL DEFAULT 70)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS fatigue_rule ("
              + "id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_fatigue ("
              + "character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, "
              + "base_spent INTEGER NOT NULL DEFAULT 0, "
              + "membership_spent INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_dungeon_entry ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, "
              + "origin_village TEXT, entered_at TEXT NOT NULL)");
    }
  }

  private static void seedRaidInstance(
      Database db, int serial, String regionId, int charId, long accId, String state)
      throws SQLException {
    long now = System.currentTimeMillis();
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO raid_instance(raid_serial,title,region_id,leader_id,leader_account_id,"
              + "state,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?)")) {
        ps.setInt(1, serial);
        ps.setString(2, "L071_Raid_" + serial);
        ps.setString(3, regionId);
        ps.setInt(4, charId);
        ps.setLong(5, accId);
        ps.setString(6, state);
        ps.setLong(7, now);
        ps.setLong(8, now);
        ps.executeUpdate();
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO raid_member(raid_serial,character_id,account_id,player_name,class_type,"
              + "level,joined_at) VALUES(?,?,?,?,?,?,?)")) {
        ps.setInt(1, serial);
        ps.setInt(2, charId);
        ps.setLong(3, accId);
        ps.setString(4, "Player_" + charId);
        ps.setInt(5, 1);
        ps.setInt(6, 70);
        ps.setLong(7, now);
        ps.executeUpdate();
      }
      tx.commit();
    }
  }

  private static void seedMultiWeeklyLock(
      Database db, int charId, String regionId, String weekKey, int clearCount)
      throws SQLException {
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn);
        PreparedStatement ps = conn.prepareStatement(
            "INSERT OR REPLACE INTO raid_weekly_lockout(character_id,region_id,week_key,"
                + "clear_count,last_raid_serial,cleared_at) VALUES(?,?,?,?,?,?)")) {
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
            "INSERT OR REPLACE INTO p9_solo_raid_weekly_lock(character_id,region_id,week_key,"
                + "cleared_at) VALUES(?,?,?,?)")) {
      ps.setInt(1, charId);
      ps.setString(2, regionId);
      ps.setString(3, weekKey);
      ps.setLong(4, System.currentTimeMillis() / 1000L);
      ps.executeUpdate();
      tx.commit();
    }
  }

  private static void seedInventory(
      Database db, int charId, String itemId, int itemRowId, int stackCount, int equipped)
      throws SQLException {
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn);
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO character_inventory(character_id,item_id,item_row_id,stack_count,equipped) "
                + "VALUES(?,?,?,?,?)")) {
      ps.setInt(1, charId);
      ps.setString(2, itemId);
      ps.setInt(3, itemRowId);
      ps.setInt(4, stackCount);
      ps.setInt(5, equipped);
      ps.executeUpdate();
      tx.commit();
    }
  }

  private static void seedEventRule(
      Database db, String stageKey, int dailyLimit, int weeklyLimit, boolean enabled, int minLevel)
      throws SQLException {
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn);
        PreparedStatement ps = conn.prepareStatement(
            "INSERT OR REPLACE INTO g12_account_stage_limit_rule"
                + "(stage_key,daily_limit,weekly_limit,enabled,min_level) VALUES(?,?,?,?,?)")) {
      ps.setString(1, stageKey);
      ps.setInt(2, dailyLimit);
      ps.setInt(3, weeklyLimit);
      ps.setInt(4, enabled ? 1 : 0);
      ps.setInt(5, minLevel);
      ps.executeUpdate();
      tx.commit();
    }
  }

  private static void seedCharacterAndFatigue(
      Database db, int charId, long gold, int baseMax, LocalDate day) throws SQLException {
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT OR REPLACE INTO game_character(id,gold,level) VALUES(?,?,70)")) {
        ps.setInt(1, charId);
        ps.setLong(2, gold);
        ps.executeUpdate();
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT OR REPLACE INTO fatigue_rule(id,base_max) VALUES(1,?)")) {
        ps.setInt(1, baseMax);
        ps.executeUpdate();
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT OR REPLACE INTO character_fatigue(character_id,business_day,base_spent,membership_spent) "
              + "VALUES(?,?,0,0)")) {
        ps.setInt(1, charId);
        ps.setString(2, day.toString());
        ps.executeUpdate();
      }
      tx.commit();
    }
  }

  private static long countTickets(Database db, int charId, int ticketItemId) throws SQLException {
    String sql =
        "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
            + "WHERE character_id=? AND (item_id=? OR item_row_id=?) AND equipped=0";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      ps.setString(2, String.valueOf(ticketItemId));
      ps.setInt(3, ticketItemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long countTicketsByStringId(Database db, int charId, String itemId)
      throws SQLException {
    String sql =
        "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
            + "WHERE character_id=? AND item_id=? AND equipped=0";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long queryGold(Database db, int charId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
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
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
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
          // 临时测试目录清理失败不影响断言结果
        }
      });
    } catch (Exception ignored) {
      // 忽略临时目录遍历清理异常
    }
  }
}
