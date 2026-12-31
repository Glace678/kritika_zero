// 【模块职责】实弹并发复现 DEFECT-5 并验证 L085_RaidLootEscrowGuard 双模式结算与 32 线程幂等补领。
// 【上游入口与下游输出】独立 main 入口运行于临时 SQLite WAL 库；调用 RaidInstanceService 与 L085_RaidLootEscrowGuard。
// 【线程模型与不变量】使用 CyclicBarrier(32) 并发压测；验证零奖池蒸发、周 CD 精确扣减与补领严格单次成功。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿静默吞掉并发线程异常；新增用例后保持临时库在 finally 中清理。
package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.redteam.guards.L085_RaidLootEscrowGuard;
import org.jfzr.redteam.guards.L085_RaidLootEscrowGuard.ClaimOutcome;
import org.jfzr.redteam.guards.L085_RaidLootEscrowGuard.GuardedClearOutcome;
import org.jfzr.redteam.guards.L085_RaidLootEscrowGuard.PendingLootEntry;
import org.jfzr.redteam.guards.L085_RaidLootEscrowGuard.SettleMode;

public final class WorldBossRaidRewardRaceTest_PR1329 {
  private static final int[] MEMBERS = {501, 502, 503, 504};
  private static final int FULL_BAG_MEMBER = 504;
  private static final long GOLD_POOL = 4000L;
  private static final long DIA_POOL = 400L;
  private static final String BOSS_ITEM = "BossChest";
  private static final int BOSS_QTY = 2;
  private static final int RACE_THREADS = 32;
  private static final String WEEK_KEY =
      RaidInstanceService.weekKey(Instant.parse("2026-12-22T12:00:00Z"));

  private WorldBossRaidRewardRaceTest_PR1329() {}

  public static void main(String[] args) throws Exception {
    testDefect5BaselineAndEscrowGuard();
    testStrictAllOrNothingMode();
    testNegativeControlInv2ConcurrentSettle();
    System.out.println("PASS: WorldBossRaidRewardRaceTest all scenarios verified");
  }

  private static void testDefect5BaselineAndEscrowGuard() throws Exception {
    Path baselineDir = Files.createTempDirectory("l085-baseline-");
    Path guardedDir = Files.createTempDirectory("l085-escrow-");
    try {
      verifyBaselineDefect5(baselineDir.resolve("raid.db"));
      verifyEscrowGuardFix(guardedDir.resolve("raid.db"));
    } finally {
      deleteTree(baselineDir);
      deleteTree(guardedDir);
    }
  }

  private static void verifyBaselineDefect5(Path dbPath) throws Exception {
    P12WaveStateDao dao = newDao(dbPath);
    seedFixture(dao);
    fillConsumeTab(dao, FULL_BAG_MEMBER);
    int raidSerial = prepareFourMemberRaid(dao, "SKY_BASELINE");

    var baseline = RaidInstanceService.completeRaidClear(
        dao, raidSerial, WEEK_KEY, GOLD_POOL, DIA_POOL, BOSS_ITEM, BOSS_QTY);
    check("CLEARED".equals(queryRaidState(dao, raidSerial)), "baseline raid state CLEARED");
    check(baseline.grants().size() == 3, "baseline grants only 3 members");
    check(List.of(FULL_BAG_MEMBER).equals(baseline.inventoryFullMembers()),
        "baseline reports member 504 full");
    check(totalGold(dao) == 3000L && totalDia(dao) == 300L,
        "baseline evaporates 1/4 gold and dia pool");
    check(memberGold(dao, FULL_BAG_MEMBER) == 0L && memberDia(dao, FULL_BAG_MEMBER) == 0L
        && countItem(dao, FULL_BAG_MEMBER, BOSS_ITEM) == 0L,
        "baseline member 504 received 0 rewards");
    check(!RaidInstanceService.isLockedOut(dao, FULL_BAG_MEMBER, "SKY_BASELINE", WEEK_KEY),
        "baseline member 504 escaped weekly lockout");
    expectReject(() -> RaidInstanceService.completeRaidClear(
        dao, raidSerial, WEEK_KEY, GOLD_POOL, DIA_POOL, BOSS_ITEM, BOSS_QTY),
        "baseline retry clear blocked");
    System.out.println("  [OK] DEFECT-5 baseline reproduced: grants=3/4 gold=3000/4000 dia=300/400 "
        + "member504_lockedOut=false retryBlocked=true");
  }

  private static void verifyEscrowGuardFix(Path dbPath) throws Exception {
    P12WaveStateDao dao = newDao(dbPath);
    seedFixture(dao);
    fillConsumeTab(dao, FULL_BAG_MEMBER);
    int raidSerial = prepareFourMemberRaid(dao, "SKY_ESCROW");

    GuardedClearOutcome outcome = L085_RaidLootEscrowGuard.settleRaidClearGuarded(
        dao, raidSerial, WEEK_KEY, GOLD_POOL, DIA_POOL, BOSS_ITEM, BOSS_QTY,
        SettleMode.ESCROW_PENDING_LOOT);
    check("CLEARED".equals(queryRaidState(dao, raidSerial)), "escrow raid state CLEARED");
    check(outcome.grants().size() == 4, "escrow grants all 4 members");
    check(List.of(FULL_BAG_MEMBER).equals(outcome.escrowedMembers()),
        "escrow records member 504 in escrowedMembers");
    check(totalGold(dao) == GOLD_POOL && totalDia(dao) == DIA_POOL,
        "escrow conserves 100% goldPool=4000 and diaPool=400");
    check(countLockouts(dao, "SKY_ESCROW") == 4, "escrow locks all 4 members");
    check(RaidInstanceService.isLockedOut(dao, FULL_BAG_MEMBER, "SKY_ESCROW", WEEK_KEY),
        "escrow locks full-bag member 504");
    for (int id : new int[] {501, 502, 503}) {
      check(countItem(dao, id, BOSS_ITEM) == BOSS_QTY, "member " + id + " got boss item");
    }
    check(countItem(dao, FULL_BAG_MEMBER, BOSS_ITEM) == 0L, "member 504 bag still has 0 boss item");

    List<PendingLootEntry> pending = L085_RaidLootEscrowGuard.listPendingLoot(dao, FULL_BAG_MEMBER);
    check(pending.size() == 1 && "PENDING".equals(pending.get(0).status())
        && BOSS_ITEM.equals(pending.get(0).bossItemId()) && pending.get(0).bossItemQty() == BOSS_QTY,
        "member 504 has 1 PENDING escrow row");

    boolean stillFull = false;
    try {
      L085_RaidLootEscrowGuard.claimPendingLoot(dao, FULL_BAG_MEMBER, raidSerial);
    } catch (RewardInventory.Full expected) {
      stillFull = true;
    }
    check(stillFull, "claim while bag still full throws RewardInventory.Full");
    check(L085_RaidLootEscrowGuard.listPendingLoot(dao, FULL_BAG_MEMBER).size() == 1,
        "pending row stays PENDING after full-bag claim rollback");

    clearBag(dao, FULL_BAG_MEMBER);
    runConcurrentClaimRace(dao, FULL_BAG_MEMBER, raidSerial);
    check(L085_RaidLootEscrowGuard.listPendingLoot(dao, FULL_BAG_MEMBER).isEmpty(),
        "no PENDING rows remain after concurrent claim");
    check(countItem(dao, FULL_BAG_MEMBER, BOSS_ITEM) == BOSS_QTY,
        "member 504 holds exact bossItemQty after 32-thread claim race");
    System.out.println("  [OK] ESCROW_PENDING_LOOT verified: gold=4000/4000 dia=400/400 lockouts=4 "
        + "32-thread claim=1/32 exactItemQty=" + BOSS_QTY);
  }

  private static void runConcurrentClaimRace(P12WaveStateDao dao, int charId, int raidSerial)
      throws Exception {
    CyclicBarrier barrier = new CyclicBarrier(RACE_THREADS);
    AtomicInteger successCount = new AtomicInteger();
    AtomicInteger noopCount = new AtomicInteger();
    List<Throwable> errors = new CopyOnWriteArrayList<>();
    List<Thread> threads = new ArrayList<>();
    for (int i = 0; i < RACE_THREADS; i++) {
      Thread t = new Thread(() -> {
        try {
          barrier.await();
          ClaimOutcome claim = L085_RaidLootEscrowGuard.claimPendingLoot(dao, charId, raidSerial);
          if (claim.claimedCount() == 1 && claim.totalItemQty() == BOSS_QTY) {
            successCount.incrementAndGet();
          } else if (claim.claimedCount() == 0 && claim.totalItemQty() == 0) {
            noopCount.incrementAndGet();
          } else {
            errors.add(new AssertionError("Unexpected claim outcome: " + claim));
          }
        } catch (Throwable ex) {
          errors.add(ex);
        }
      });
      threads.add(t);
      t.start();
    }
    for (Thread t : threads) {
      t.join();
    }
    check(errors.isEmpty(), "claim race unexpected errors: " + errors);
    check(successCount.get() == 1, "claim race strictly 1 winner, got " + successCount.get());
    check(noopCount.get() == RACE_THREADS - 1,
        "claim race 31 idempotent no-ops, got " + noopCount.get());
  }

  private static void testStrictAllOrNothingMode() throws Exception {
    Path dir = Files.createTempDirectory("l085-strict-");
    try {
      P12WaveStateDao dao = newDao(dir.resolve("raid.db"));
      seedFixture(dao);
      fillConsumeTab(dao, FULL_BAG_MEMBER);
      int raidSerial = prepareFourMemberRaid(dao, "SKY_STRICT");

      expectRejectMessage(
          () -> L085_RaidLootEscrowGuard.settleRaidClearGuarded(
              dao, raidSerial, WEEK_KEY, GOLD_POOL, DIA_POOL, BOSS_ITEM, BOSS_QTY,
              SettleMode.STRICT_ALL_OR_NOTHING),
          "raid_inventory_full", "strict mode rejects on single full bag");
      check("IN_PROGRESS".equals(queryRaidState(dao, raidSerial)),
          "strict mode keeps raid IN_PROGRESS");
      check(totalGold(dao) == 0L && totalDia(dao) == 0L, "strict mode rolls back all currency");
      check(countLockouts(dao, "SKY_STRICT") == 0, "strict mode rolls back all lockouts");
      check(queryInt(dao, "SELECT COUNT(*) FROM raid_loot_log WHERE raid_serial=" + raidSerial) == 0,
          "strict mode rolls back all loot logs");

      clearBag(dao, FULL_BAG_MEMBER);
      GuardedClearOutcome retried = L085_RaidLootEscrowGuard.settleRaidClearGuarded(
          dao, raidSerial, WEEK_KEY, GOLD_POOL, DIA_POOL, BOSS_ITEM, BOSS_QTY,
          SettleMode.STRICT_ALL_OR_NOTHING);
      check("CLEARED".equals(queryRaidState(dao, raidSerial)), "strict retry clears raid");
      check(retried.grants().size() == 4 && retried.escrowedMembers().isEmpty(),
          "strict retry grants all 4 with 0 escrowed");
      check(totalGold(dao) == GOLD_POOL && totalDia(dao) == DIA_POOL,
          "strict retry pays full gold and dia pools");
      check(countLockouts(dao, "SKY_STRICT") == 4, "strict retry locks all 4 members");
      for (int id : MEMBERS) {
        check(countItem(dao, id, BOSS_ITEM) == BOSS_QTY, "strict retry item for " + id);
      }
      System.out.println("  [OK] STRICT_ALL_OR_NOTHING verified: rollback clean -> retry CLEARED 4/4");
    } finally {
      deleteTree(dir);
    }
  }

  private static void testNegativeControlInv2ConcurrentSettle() throws Exception {
    Path dir = Files.createTempDirectory("l085-inv2-");
    try {
      P12WaveStateDao dao = newDao(dir.resolve("raid.db"));
      seedFixture(dao);
      int raidSerial = prepareFourMemberRaid(dao, "SKY_INV2");

      CyclicBarrier barrier = new CyclicBarrier(RACE_THREADS);
      AtomicInteger settled = new AtomicInteger();
      AtomicInteger rejected = new AtomicInteger();
      List<Throwable> errors = new CopyOnWriteArrayList<>();
      List<Thread> threads = new ArrayList<>();
      for (int i = 0; i < RACE_THREADS; i++) {
        Thread t = new Thread(() -> {
          try {
            barrier.await();
            L085_RaidLootEscrowGuard.settleRaidClearGuarded(
                dao, raidSerial, WEEK_KEY, GOLD_POOL, DIA_POOL, BOSS_ITEM, BOSS_QTY,
                SettleMode.ESCROW_PENDING_LOOT);
            settled.incrementAndGet();
          } catch (BusinessRejectionException expected) {
            rejected.incrementAndGet();
          } catch (Throwable ex) {
            errors.add(ex);
          }
        });
        threads.add(t);
        t.start();
      }
      for (Thread t : threads) {
        t.join();
      }
      check(errors.isEmpty(), "INV-2 unexpected errors: " + errors);
      check(settled.get() == 1, "INV-2 strictly 1 settle winner, got " + settled.get());
      check(rejected.get() == RACE_THREADS - 1,
          "INV-2 strictly 31 rejections, got " + rejected.get());
      check("CLEARED".equals(queryRaidState(dao, raidSerial)), "INV-2 raid state CLEARED");
      check(totalGold(dao) == GOLD_POOL && totalDia(dao) == DIA_POOL,
          "INV-2 exact currency conservation");
      check(countLockouts(dao, "SKY_INV2") == 4, "INV-2 exact 4 lockouts");
      check(queryInt(dao, "SELECT COUNT(*) FROM raid_loot_log WHERE raid_serial=" + raidSerial) == 4,
          "INV-2 exact 4 loot log rows");
      for (int id : MEMBERS) {
        check(countItem(dao, id, BOSS_ITEM) == BOSS_QTY, "INV-2 exact item qty for " + id);
      }
      System.out.println("  [OK] INV-2 32-thread settle race verified: 1 winner, 31 rejected, 0 errors");
    } finally {
      deleteTree(dir);
    }
  }

  private static P12WaveStateDao newDao(Path dbPath) {
    return new P12WaveStateDao(new Database(dbPath.toString()));
  }

  private static void seedFixture(P12WaveStateDao dao) throws Exception {
    try (Connection conn = dao.database().open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character("
          + "id INTEGER PRIMARY KEY, level INTEGER NOT NULL DEFAULT 60,"
          + " gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT OR IGNORE INTO game_character(id, level, gold, dia) VALUES"
          + "(501,60,0,0),(502,60,0,0),(503,60,0,0),(504,60,0,0)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion("
          + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
          + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
      st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map("
          + "code TEXT, tab_value INTEGER, scope TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
      st.execute("CREATE TABLE IF NOT EXISTS ItemInfo("
          + "row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
          + " MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT,"
          + " EquipInfo_MaxDurability REAL)");
      st.execute("INSERT OR REPLACE INTO ItemInfo VALUES"
          + "(301,'BossChest','CONSUME_TAB',99,0,'HIGH',0),"
          + "(302,'FillerItem','CONSUME_TAB',1,0,'LOW',0)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
          + " item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL,"
          + " item_row_id INTEGER NOT NULL DEFAULT 0, grade TEXT DEFAULT 'LOW',"
          + " durability REAL NOT NULL DEFAULT 0, stack_count INTEGER DEFAULT 1,"
          + " equipped INTEGER DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0, option_choice TEXT)");
    }
  }

  private static int prepareFourMemberRaid(P12WaveStateDao dao, String region) {
    int raid = RaidInstanceService.createRaid(dao, 501, 501L, "P501", region, region, 2);
    check(raid > 0, "raid created for " + region);
    for (int id : new int[] {502, 503, 504}) {
      check(RaidInstanceService.joinRaid(dao, raid, id, id, "P" + id, 1, WEEK_KEY),
          "member " + id + " joined");
    }
    check(RaidInstanceService.startRaid(dao, raid, 501, WEEK_KEY), "raid started");
    check(RaidInstanceService.advancePhase(dao, raid, 100) == 2, "phase advanced to 2");
    for (int id : MEMBERS) {
      check(RaidInstanceService.recordMemberDamage(dao, raid, id, 1000L),
          "damage recorded for " + id);
    }
    return raid;
  }

  private static void fillConsumeTab(P12WaveStateDao dao, int characterId) {
    dao.runAtomic(true, conn -> {
      try {
        RewardInventory.give(conn, characterId, "FillerItem", 32);
      } catch (Exception ex) {
        throw new IllegalStateException("Failed to fill inventory", ex);
      }
      return null;
    });
  }

  private static void clearBag(P12WaveStateDao dao, int characterId) throws Exception {
    try (Connection conn = dao.database().open();
         PreparedStatement ps = conn.prepareStatement(
             "DELETE FROM character_inventory WHERE character_id=?")) {
      ps.setInt(1, characterId);
      ps.executeUpdate();
    }
  }

  private static String queryRaidState(P12WaveStateDao dao, int raidSerial) throws Exception {
    try (Connection conn = dao.database().open();
         PreparedStatement ps = conn.prepareStatement(
             "SELECT state FROM raid_instance WHERE raid_serial=?")) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static long totalGold(P12WaveStateDao dao) throws Exception {
    return queryLong(dao, "SELECT COALESCE(SUM(gold), 0) FROM game_character");
  }

  private static long totalDia(P12WaveStateDao dao) throws Exception {
    return queryLong(dao, "SELECT COALESCE(SUM(dia), 0) FROM game_character");
  }

  private static long memberGold(P12WaveStateDao dao, int id) throws Exception {
    return queryLong(dao, "SELECT gold FROM game_character WHERE id=" + id);
  }

  private static long memberDia(P12WaveStateDao dao, int id) throws Exception {
    return queryLong(dao, "SELECT dia FROM game_character WHERE id=" + id);
  }

  private static int countLockouts(P12WaveStateDao dao, String region) throws Exception {
    try (Connection conn = dao.database().open();
         PreparedStatement ps = conn.prepareStatement(
             "SELECT COUNT(*) FROM raid_weekly_lockout WHERE region_id=? AND week_key=?")) {
      ps.setString(1, region);
      ps.setString(2, WEEK_KEY);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static long countItem(P12WaveStateDao dao, int charId, String itemId) throws Exception {
    try (Connection conn = dao.database().open()) {
      return RewardInventory.count(conn, charId, itemId);
    }
  }

  private static int queryInt(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection conn = dao.database().open();
         Statement st = conn.createStatement();
         ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static long queryLong(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection conn = dao.database().open();
         Statement st = conn.createStatement();
         ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void expectReject(Runnable action, String label) {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      return;
    }
    throw new AssertionError("Expected BusinessRejectionException: " + label);
  }

  private static void expectRejectMessage(Runnable action, String message, String label) {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      if (message.equals(expected.getMessage())) {
        return;
      }
      throw new AssertionError(label + ": expected '" + message + "' got '" + expected.getMessage() + "'");
    }
    throw new AssertionError("Expected BusinessRejectionException(" + message + "): " + label);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }

  private static void deleteTree(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // Best-effort temp cleanup
        }
      });
    }
  }
}
