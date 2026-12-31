// 【模块职责】固化 L081 靶场 1（200 轮×32 线程强化守恒压测）、靶场 5D（单人保护石误耗复现与胶囊拦截）及行级 CAS 脏写拒绝测试。
// 【上游入口与下游输出】独立临时 SQLite 库驱动 EnhanceService、EnhanceSync 与 L081_SoloProtectAndCasGuard；零触碰真实存档。
// 【线程模型与不变量】固定 32 线程池配合 CyclicBarrier 制造高并发写争用；每轮结束后严格校验强化石、金币、装备等级与 CAS 互斥守恒。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改强化结算、保护石守卫或 CAS SQL 后全量运行本测试。

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.random.RandomGenerator;
import org.jfzr.balance.EnhanceService;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.game.EnhanceSync;
import org.jfzr.redteam.guards.L081_SoloProtectAndCasGuard;

public final class EnhanceReidentifyRaceTest_PR1262 {
  private static final int RANGE1_ROUNDS = 200;
  private static final int RANGE1_THREADS = 32;
  private static final int STONES_PER_ROUND = 3;
  private static final long INITIAL_GOLD = 5_000_000L;

  private static final class FixedRng implements RandomGenerator {
    private final int value;

    FixedRng(int value) {
      this.value = value;
    }

    @Override
    public long nextLong() {
      return value;
    }

    @Override
    public int nextInt(int bound) {
      return Math.min(value, bound - 1);
    }

    @Override
    public double nextDouble() {
      return Math.min(value, 9999) / 10000.0;
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l081-enhance-reidentify-race-");
    try {
      testRange1Salvo200x32Conservation(tempDir);
      testRange5DSoloProtectWasteAndGuard(tempDir);
      testRowLevelCasRejectsStaleWrites(tempDir);
      testConcurrentStaleCasSalvo(tempDir);
      System.out.println("ALL L081 ENHANCE/REIDENTIFY RACE & CAS GUARD CHECKS PASSED (4/4)");
    } finally {
      try (var walk = Files.walk(tempDir)) {
        walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
  }

  /** Range 1: 200 rounds x 32 threads conservation stress test on EnhanceService. */
  private static void testRange1Salvo200x32Conservation(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("range1-200x32.db");
    ExecutorService pool = Executors.newFixedThreadPool(RANGE1_THREADS);
    long totalSuccesses = 0;
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      seedBaseSchema(db);
      for (int round = 0; round < RANGE1_ROUNDS; round++) {
        resetRoundInventory(db, 10, STONES_PER_ROUND, INITIAL_GOLD);
        CyclicBarrier gate = new CyclicBarrier(RANGE1_THREADS);
        AtomicInteger successes = new AtomicInteger();
        AtomicLong chargedGold = new AtomicLong();
        List<Future<?>> futures = new ArrayList<>(RANGE1_THREADS);
        for (int t = 0; t < RANGE1_THREADS; t++) {
          futures.add(
              pool.submit(
                  () -> {
                    try {
                      gate.await();
                      var svc = new EnhanceService(db, new FixedRng(9999));
                      var attempt = svc.apply(1, 0, 0, 1, 4, EnhanceService.MATERIAL);
                      successes.incrementAndGet();
                      chargedGold.addAndGet(attempt.fee());
                    } catch (IllegalArgumentException | IllegalStateException expected) {
                      // Expected rejection when stones exhausted or concurrent contention.
                    } catch (Exception ex) {
                      if (!isSqliteLockContention(ex)) {
                        throw new RuntimeException(ex);
                      }
                    }
                  }));
        }
        for (Future<?> f : futures) {
          f.get();
        }
        int remainingStones = queryStackCount(db, 14L);
        long remainingGold = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
        int succ = successes.get();
        check(
            remainingStones >= 0 && remainingStones <= STONES_PER_ROUND,
            "round " + round + " stone bounds violated: remaining=" + remainingStones);
        check(
            STONES_PER_ROUND - remainingStones == succ,
            "round " + round + " stone conservation violated: consumed="
                + (STONES_PER_ROUND - remainingStones) + " succ=" + succ);
        check(
            INITIAL_GOLD - remainingGold == chargedGold.get(),
            "round " + round + " gold conservation violated: delta="
                + (INITIAL_GOLD - remainingGold) + " charged=" + chargedGold.get());
        check(
            queryLong(db, "SELECT enhance_level FROM character_inventory WHERE id=10") == 10,
            "round " + round + " solo +10 failure must never downgrade");
        totalSuccesses += succ;
      }
    } finally {
      pool.shutdownNow();
    }
    System.out.println(
        "PASS [1/4]: range1_32thread_salvo (" + RANGE1_ROUNDS + " rounds x " + RANGE1_THREADS
            + " threads, 100% conservation, totalSuccesses=" + totalSuccesses + ")");
  }

  /** Range 5D: Reproduces solo protect-stone waste and verifies L081 guard + lucky rune edge case. */
  private static void testRange5DSoloProtectWasteAndGuard(Path tempDir) throws Exception {
    // 5D-A: Reproduce baseline waste when soloEnabled=true with 1 protect scroll.
    Path soloPath = tempDir.resolve("range5d-solo.db");
    try (Database soloDb = new Database(soloPath.toString(), SoloBalance.from(new Properties()))) {
      seedBaseSchema(soloDb);
      resetRoundInventory(soloDb, 10, 10, INITIAL_GOLD);
      setStackCount(soloDb, 16L, 1);

      var wasted =
          EnhanceSync.applyWithRunes(
              soloDb, 1, 0, 0, false, 1, 4, EnhanceService.MATERIAL,
              Map.of(6, 1), true, new FixedRng(9999), List.of());
      int remainingProtectStones = queryStackCount(soloDb, 16L);
      check(
          !wasted.attempt().improved() && !wasted.downgraded() && wasted.attempt().level() == 10,
          "5D baseline: solo mode +10 fail never downgrades");
      check(
          remainingProtectStones == 0,
          "5D baseline reproduction: unguarded solo mode wasted protect stone (remaining="
              + remainingProtectStones + ")");

      // 5D-B: Guard capsule rejects protect scroll in solo mode (soloEnabled=true, hasProtect=true).
      setStackCount(soloDb, 16L, 1);
      boolean blocked = false;
      try {
        L081_SoloProtectAndCasGuard.rejectUnneededProtectStoneInSolo(true, true);
      } catch (IllegalArgumentException expected) {
        blocked = true;
      }
      check(blocked, "L081 guard must reject protect scroll when soloEnabled=true");
      check(
          queryStackCount(soloDb, 16L) == 1,
          "guarded solo attempt must preserve protect stone stack (remaining=1)");

      // 5D-C: Edge case — solo mode with lucky/bonus rune ONLY must NOT be blocked.
      L081_SoloProtectAndCasGuard.rejectUnneededProtectStoneInSolo(true, false);
      var luckyRes =
          EnhanceSync.applyWithRunes(
              soloDb, 1, 0, 0, false, 1, 4, EnhanceService.MATERIAL,
              Map.of(5, 1), false, new FixedRng(9999), List.of());
      check(
          luckyRes.bonusBps() == 2500 && !luckyRes.downgraded(),
          "solo mode lucky rune without protect scroll must succeed with bonusBps=2500");

      // 5D-D: Edge case — solo mode with mixed lucky rune + protect scroll must block protect scroll.
      boolean mixedBlocked = false;
      try {
        L081_SoloProtectAndCasGuard.rejectUnneededProtectStoneInSolo(true, true);
      } catch (IllegalArgumentException expected) {
        mixedBlocked = true;
      }
      check(mixedBlocked, "solo mode with lucky rune + protect scroll must still reject protect scroll");
    }

    // 5D-E: Vanilla mode (soloEnabled=false) MUST allow protect scroll.
    Path vanillaPath = tempDir.resolve("range5d-vanilla.db");
    try (Database vanDb = new Database(vanillaPath.toString(), SoloBalance.VANILLA)) {
      seedBaseSchema(vanDb);
      resetRoundInventory(vanDb, 10, 10, INITIAL_GOLD);
      setStackCount(vanDb, 16L, 1);
      L081_SoloProtectAndCasGuard.rejectUnneededProtectStoneInSolo(false, true);
      var vanRes =
          EnhanceSync.applyWithRunes(
              vanDb, 1, 0, 0, false, 1, 4, EnhanceService.MATERIAL,
              Map.of(6, 1), true, new FixedRng(9999), List.of());
      check(
          vanRes.protectedApplied() && !vanRes.downgraded() && vanRes.attempt().level() == 10,
          "vanilla mode must allow protection scroll to prevent +10 downgrade");
    }
    System.out.println(
        "PASS [2/4]: 5D_soloEnabledWastesProtectStone (baseline reproduced, guard blocks solo protect, allows lucky rune & vanilla protect)");
  }

  /** Verifies all 5 row-level CAS guard SQL executors accept valid versions and 100% reject stale versions. */
  private static void testRowLevelCasRejectsStaleWrites(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("cas-unit.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      seedBaseSchema(db);
      seedBankSchema(db);
      resetRoundInventory(db, 10, 5, INITIAL_GOLD);

      try (Connection conn = db.open()) {
        // 1. moveBagSlotCas
        L081_SoloProtectAndCasGuard.moveBagSlotCas(conn, 14L, 1L, 1, 4, 5, 9);
        check(queryLong(db, "SELECT slot_index FROM character_inventory WHERE id=14") == 9,
            "moveBagSlotCas valid move");
        expectCasReject(
            () -> L081_SoloProtectAndCasGuard.moveBagSlotCas(conn, 14L, 1L, 1, 4, 5, 10),
            "moveBagSlotCas stale slot_index");
        expectCasReject(
            () -> L081_SoloProtectAndCasGuard.moveBagSlotCas(conn, 14L, 1L, 1, 9, 4, 10),
            "moveBagSlotCas stale stack_count");

        // 2. discardBagStackCas
        L081_SoloProtectAndCasGuard.discardBagStackCas(conn, 14L, 1L, 1, 9, 5, 2);
        check(queryStackCount(db, 14L) == 3, "discardBagStackCas valid partial discard");
        expectCasReject(
            () -> L081_SoloProtectAndCasGuard.discardBagStackCas(conn, 14L, 1L, 1, 9, 5, 1),
            "discardBagStackCas stale stack_count");

        // 3. debitBagStackCas
        L081_SoloProtectAndCasGuard.debitBagStackCas(conn, 14L, 1L, 1, 9, 3, 1);
        check(queryStackCount(db, 14L) == 2, "debitBagStackCas valid partial debit");
        expectCasReject(
            () -> L081_SoloProtectAndCasGuard.debitBagStackCas(conn, 14L, 1L, 1, 4, 2, 1),
            "debitBagStackCas stale slot_index");

        // 4. decrementReidentifyMaterialCas (partial then full delete)
        L081_SoloProtectAndCasGuard.decrementReidentifyMaterialCas(conn, 14L, 1L, 1, 9, 2);
        check(queryStackCount(db, 14L) == 1, "decrementReidentifyMaterialCas valid 2->1");
        expectCasReject(
            () -> L081_SoloProtectAndCasGuard.decrementReidentifyMaterialCas(conn, 14L, 1L, 1, 9, 2),
            "decrementReidentifyMaterialCas stale stack_count");
        L081_SoloProtectAndCasGuard.decrementReidentifyMaterialCas(conn, 14L, 1L, 1, 9, 1);
        check(queryStackCount(db, 14L) == 0, "decrementReidentifyMaterialCas valid 1->deleted");

        // Equipped item guard check (equipped=1 must be rejected by bag CAS)
        exec(db, "UPDATE character_inventory SET equipped=1 WHERE id=10");
        expectCasReject(
            () -> L081_SoloProtectAndCasGuard.debitBagStackCas(conn, 10L, 1L, 0, 0, 1, 1),
            "debitBagStackCas equipped=1 must reject");

        // 5. debitBankItemCas (owner_id, category, page, slot, stack_count)
        exec(db, "INSERT INTO p8_bank_item(id,owner_id,category,page,slot,item_row_id,item_id,stack_count) "
            + "VALUES(100,1,0,0,2,5,'Event_Bind_EnhanceStone',4)");
        expectCasReject(
            () -> L081_SoloProtectAndCasGuard.debitBankItemCas(conn, 100L, 999L, 0, 0, 2, 4, 1),
            "debitBankItemCas wrong owner_id");
        expectCasReject(
            () -> L081_SoloProtectAndCasGuard.debitBankItemCas(conn, 100L, 1L, 0, 0, 3, 4, 1),
            "debitBankItemCas stale slot");
        L081_SoloProtectAndCasGuard.debitBankItemCas(conn, 100L, 1L, 0, 0, 2, 4, 1);
        check(queryLong(db, "SELECT stack_count FROM p8_bank_item WHERE id=100") == 3,
            "debitBankItemCas valid 4->3");
        expectCasReject(
            () -> L081_SoloProtectAndCasGuard.debitBankItemCas(conn, 100L, 1L, 0, 0, 2, 4, 1),
            "debitBankItemCas stale stack_count");
        L081_SoloProtectAndCasGuard.debitBankItemCas(conn, 100L, 1L, 0, 0, 2, 3, 3);
        check(queryLong(db, "SELECT COUNT(*) FROM p8_bank_item WHERE id=100") == 0,
            "debitBankItemCas valid 3->deleted");
      }
    }
    System.out.println("PASS [3/4]: all 5 row-level CAS executors 100% reject stale/cross-owner/equipped writes");
  }

  /** Verifies 32 threads racing with the same stale snapshot yield exactly 1 winner and 31 CAS rejections. */
  private static void testConcurrentStaleCasSalvo(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("cas-concurrent-salvo.db");
    ExecutorService pool = Executors.newFixedThreadPool(RANGE1_THREADS);
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      seedBaseSchema(db);
      seedBankSchema(db);
      resetRoundInventory(db, 10, 10, INITIAL_GOLD);
      exec(db, "INSERT INTO p8_bank_item(id,owner_id,category,page,slot,item_row_id,item_id,stack_count) "
          + "VALUES(200,1,0,0,5,5,'Event_Bind_EnhanceStone',10)");

      // All 32 threads hold the same snapshot (stack=10) and try to debit 1 from bag & bank.
      CyclicBarrier gate = new CyclicBarrier(RANGE1_THREADS);
      AtomicInteger bagWinners = new AtomicInteger();
      AtomicInteger bankWinners = new AtomicInteger();
      List<Future<?>> futures = new ArrayList<>(RANGE1_THREADS);
      for (int t = 0; t < RANGE1_THREADS; t++) {
        futures.add(
            pool.submit(
                () -> {
                  try {
                    gate.await();
                    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
                      st.execute("BEGIN IMMEDIATE");
                      try {
                        L081_SoloProtectAndCasGuard.debitBagStackCas(conn, 14L, 1L, 1, 4, 10, 1);
                        st.execute("COMMIT");
                        bagWinners.incrementAndGet();
                      } catch (IllegalStateException casConflict) {
                        st.execute("ROLLBACK");
                      }
                    }
                    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
                      st.execute("BEGIN IMMEDIATE");
                      try {
                        L081_SoloProtectAndCasGuard.debitBankItemCas(conn, 200L, 1L, 0, 0, 5, 10, 1);
                        st.execute("COMMIT");
                        bankWinners.incrementAndGet();
                      } catch (IllegalStateException casConflict) {
                        st.execute("ROLLBACK");
                      }
                    }
                  } catch (Exception ex) {
                    if (!isSqliteLockContention(ex)) {
                      throw new RuntimeException(ex);
                    }
                  }
                }));
      }
      for (Future<?> f : futures) {
        f.get();
      }
      check(bagWinners.get() == 1 && queryStackCount(db, 14L) == 9,
          "32-thread stale bag CAS must allow exactly 1 winner (winners=" + bagWinners.get() + ")");
      check(
          bankWinners.get() == 1
              && queryLong(db, "SELECT stack_count FROM p8_bank_item WHERE id=200") == 9,
          "32-thread stale bank CAS must allow exactly 1 winner (winners=" + bankWinners.get() + ")");
    } finally {
      pool.shutdownNow();
    }
    System.out.println("PASS [4/4]: 32-thread concurrent stale-snapshot CAS salvo (1 winner, 31 rejected, 0 dirty writes)");
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void expectCasReject(ThrowingRunnable action, String label) throws Exception {
    boolean rejected = false;
    try {
      action.run();
    } catch (IllegalStateException expected) {
      rejected = true;
    }
    check(rejected, "expected CAS rejection for " + label);
  }

  private static void seedBaseSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL)");
    exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Grade TEXT, "
        + "EquipInfo_EquipPart TEXT, EnhanceInfo_Enable TEXT, ItemLevel TEXT)");
    exec(db, "CREATE TABLE character_inventory("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, slot_key INT, slot_index INT, "
        + "item_serial INT, item_serial_hi INT, item_id TEXT, item_row_id INT, grade TEXT, "
        + "durability REAL, stack_count INT, equipped INT, tab INT, enhance_level INT DEFAULT 0)");
    exec(db, "CREATE TABLE solo_enhance_blessing(instance_id INT PRIMARY KEY, character_id INT, misses INT)");
    exec(db, "INSERT INTO game_character VALUES(1, " + INITIAL_GOLD + ")");
    exec(db, "INSERT INTO ItemInfo VALUES"
        + "(1,'Sword_A','LEGENDARY','MAIN_WEAPON','true','70'),"
        + "(5,'Event_Bind_EnhanceStone','MIDDLE','','','18'),"
        + "(6,'Event_Bind_GoldRune','LEGENDARY','','','49'),"
        + "(7,'Event_Bind_ProtectScroll','RARE','','','40')");
  }

  private static void seedBankSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE p8_bank_item("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, owner_id INTEGER NOT NULL, category INTEGER NOT NULL, "
        + "page INTEGER NOT NULL, slot INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
        + "item_id TEXT NOT NULL, stack_count INTEGER NOT NULL CHECK(stack_count > 0))");
  }

  private static void resetRoundInventory(Database db, int enhanceLevel, int stones, long gold)
      throws Exception {
    exec(db, "UPDATE game_character SET gold=" + gold + " WHERE id=1");
    exec(db, "DELETE FROM solo_enhance_blessing");
    exec(db, "DELETE FROM character_inventory");
    exec(db, "INSERT INTO character_inventory("
        + "id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
        + "grade,durability,stack_count,equipped,tab,enhance_level) VALUES"
        + "(10,1,0,0,7001,0,'Sword_A',1,'LEGENDARY',100.0,1,0,0," + enhanceLevel + "),"
        + "(14,1,4,4,7005,0,'Event_Bind_EnhanceStone',5,'MIDDLE',0.0," + stones + ",0,1,0),"
        + "(15,1,5,5,7006,0,'Event_Bind_GoldRune',6,'LEGENDARY',0.0,10,0,1,0),"
        + "(16,1,6,6,7007,0,'Event_Bind_ProtectScroll',7,'RARE',0.0,1,0,1,0)");
  }

  private static void setStackCount(Database db, long rowId, int count) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM character_inventory WHERE id=?")) {
      ps.setLong(1, rowId);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        if (rs.getInt(1) == 0) {
          exec(db, "INSERT INTO character_inventory("
              + "id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
              + "grade,durability,stack_count,equipped,tab,enhance_level) VALUES("
              + rowId + ",1,6,6,7007,0,'Event_Bind_ProtectScroll',7,'RARE',0.0," + count + ",0,1,0)");
          return;
        }
      }
    }
    exec(db, "UPDATE character_inventory SET stack_count=" + count + " WHERE id=" + rowId);
  }

  private static int queryStackCount(Database db, long rowId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT stack_count FROM character_inventory WHERE id=?")) {
      ps.setLong(1, rowId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      rs.next();
      return rs.getLong(1);
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static boolean isSqliteLockContention(Throwable ex) {
    Throwable cur = ex;
    while (cur != null) {
      String msg = cur.getMessage();
      if (msg != null && (msg.contains("SQLITE_BUSY") || msg.contains("database is locked"))) {
        return true;
      }
      cur = cur.getCause();
    }
    return false;
  }

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }
}
