/* 【模块职责】复现靶场 4 Compat 交易锁单调包基线，并验证 L081_TradeLockRevisionGuard 全字段拦截与并发互斥。
 * 【上游入口与下游输出】独立 main 入口；在 /tmp 临时 SQLite 库中运行 P12StockSaveBridge 与 L081 防线断言。
 * 【线程模型与不变量】每组测试使用独立临时库并在 finally 清理；基线必稳定复现调包，接入胶囊后篡改必 100% 拒绝且金币守恒。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行前先构建 server.jar，再用 javac/java 执行本类并核对全部 5 组用例日志。
 */
package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.EnchantService;
import org.jfzr.feature.P12SocialService.TradeEscrowState;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.redteam.guards.L081_TradeLockRevisionGuard;
import org.jfzr.redteam.guards.L081_TradeLockRevisionGuard.GearFingerprint;

/** Range 4 Compat trade bait-and-switch reproduction and L081 guard verification suite. */
public final class EnhanceReidentifyRaceTest_PR1258 {
  private static final int SELLER_ID = 1001;
  private static final int BUYER_ID = 1002;
  private static final long SELLER_INIT_GOLD = 1_000L;
  private static final long BUYER_INIT_GOLD = 500_000L;
  private static final long TRADE_PRICE_GOLD = 500_000L;
  private static final long WEAPON_SERIAL_LO = 900_081L;
  private static final long WEAPON_SERIAL_HI = 7L;
  private static final long WEAPON_UID = (WEAPON_SERIAL_HI << 32) | (WEAPON_SERIAL_LO & 0xffffffffL);

  private EnhanceReidentifyRaceTest_PR1258() {}

  public static void main(String[] args) throws Exception {
    verifyRange4BaselineBaitAndSwitchReproduced();
    verifyGuardRejectsEveryMutatedField();
    verifyGuardAllowsUnmodifiedTrade();
    verifyMutationEntrypointMutualExclusion();
    verifyConcurrentLockAndTamperStress();
    System.out.println("[PASS] EnhanceReidentifyRaceTest: all 5 verification suites passed.");
  }

  /** 靶场 4 基线复现：卖家在 LOCKED 后降级 +14 -> +13 并剥离附魔，基线结算仍返回 COMMITTED。 */
  private static void verifyRange4BaselineBaitAndSwitchReproduced() throws Exception {
    Path dbPath = Files.createTempFile("l081-range4-baseline-", ".db");
    try {
      Database db = new Database(dbPath.toString());
      seedRange4Fixture(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      String tradeId = "tr-range4-baseline";
      persistLockedEscrow(dao, tradeId, WEAPON_UID);

      executeUpdate(db, "UPDATE character_inventory SET enhance_level = 13 WHERE character_id = " + SELLER_ID);
      executeUpdate(db, "DELETE FROM character_item_enchants WHERE character_id = " + SELLER_ID);

      P12StockSaveBridge.Outcome outcome = commitUnprotectedTrade(dao, tradeId, WEAPON_UID);
      check(outcome == P12StockSaveBridge.Outcome.COMMITTED,
          "Range 4 baseline must reproduce bait-and-switch COMMITTED, got: " + outcome);
      check(queryGold(db, BUYER_ID) == 0L, "Baseline buyer gold should be debited");
      check(queryGold(db, SELLER_ID) == SELLER_INIT_GOLD + TRADE_PRICE_GOLD,
          "Baseline seller should receive gold");
      check(queryWeaponOwner(db) == BUYER_ID, "Baseline buyer received tampered weapon");
      check(queryWeaponEnhance(db) == 13, "Baseline delivered downgraded +13 weapon");
      check(queryEnchantCount(db) == 0, "Baseline delivered stripped enchants");
      System.out.println(
          "[OK] Case 1 (Range 4 Baseline): baitAndSwitchReproduced=true (COMMITTED +13, 0 enchants)");
    } finally {
      cleanupSqliteFiles(dbPath);
    }
  }

  /** 胶囊结算前指纹防线：锁单后任意字段（强化、附魔、词条、耐久）发生变更时 100% 拒绝结算。 */
  private static void verifyGuardRejectsEveryMutatedField() throws Exception {
    runTamperRejectionCase("enhance_downgrade",
        "UPDATE character_inventory SET enhance_level = 13 WHERE character_id = " + SELLER_ID);
    runTamperRejectionCase("enchant_strip",
        "DELETE FROM character_item_enchants WHERE character_id = " + SELLER_ID);
    runTamperRejectionCase("enchant_value_modify",
        "UPDATE character_item_enchants SET stat_value = 1.0 WHERE character_id = " + SELLER_ID);
    runTamperRejectionCase("reidentify_status_modify",
        "UPDATE equipment_instance_status SET value = 5.0 WHERE status_key = 'CRITICAL_DAMAGE'");
    runTamperRejectionCase("option_choice_modify",
        "UPDATE character_inventory SET option_choice = 'REROLLED_LOW' WHERE character_id = " + SELLER_ID);
    runTamperRejectionCase("durability_drop",
        "UPDATE character_inventory SET durability = 42.5 WHERE character_id = " + SELLER_ID);
    System.out.println("[OK] Case 2 (Guard Fingerprint Defense): all 6 field tamper vectors 100% rejected.");
  }

  private static void runTamperRejectionCase(String vectorName, String tamperSql) throws Exception {
    Path dbPath = Files.createTempFile("l081-tamper-" + vectorName + "-", ".db");
    L081_TradeLockRevisionGuard guard = new L081_TradeLockRevisionGuard();
    String tradeId = "tr-guard-" + vectorName;
    try {
      Database db = new Database(dbPath.toString());
      seedRange4Fixture(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      persistLockedEscrow(dao, tradeId, WEAPON_UID);
      try (Connection conn = db.open()) {
        guard.lockBilateral(conn, tradeId, SELLER_ID, Set.of(WEAPON_UID), BUYER_ID, Set.of());
      }
      executeUpdate(db, tamperSql);

      P12StockSaveBridge.Outcome outcome = guardedAtomicCommit(dao, guard, tradeId, WEAPON_UID);
      check(outcome == P12StockSaveBridge.Outcome.REJECTED,
          "Tamper vector [" + vectorName + "] must be REJECTED, got: " + outcome);
      check(queryGold(db, BUYER_ID) == BUYER_INIT_GOLD, "Buyer gold preserved on rollback: " + vectorName);
      check(queryGold(db, SELLER_ID) == SELLER_INIT_GOLD, "Seller gold preserved on rollback: " + vectorName);
      check(queryWeaponOwner(db) == SELLER_ID, "Weapon remains with seller: " + vectorName);
    } finally {
      guard.releaseTrade(tradeId);
      cleanupSqliteFiles(dbPath);
    }
  }

  /** 未篡改的正常锁单交易在接入胶囊后 100% 正常成交并释放锁。 */
  private static void verifyGuardAllowsUnmodifiedTrade() throws Exception {
    Path dbPath = Files.createTempFile("l081-clean-trade-", ".db");
    L081_TradeLockRevisionGuard guard = new L081_TradeLockRevisionGuard();
    String tradeId = "tr-clean-001";
    try {
      Database db = new Database(dbPath.toString());
      seedRange4Fixture(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      persistLockedEscrow(dao, tradeId, WEAPON_UID);

      GearFingerprint fp;
      try (Connection conn = db.open()) {
        fp = guard.lockBilateral(conn, tradeId, SELLER_ID, Set.of(WEAPON_UID), BUYER_ID, Set.of())
            .get(WEAPON_UID);
      }
      check(fp != null && fp.enhanceLevel() == 14 && fp.enchantCount() == 1 && fp.statusCount() == 2,
          "Captured fingerprint metadata mismatch: " + fp);

      P12StockSaveBridge.Outcome outcome = guardedAtomicCommit(dao, guard, tradeId, WEAPON_UID);
      check(outcome == P12StockSaveBridge.Outcome.COMMITTED,
          "Unmodified trade must COMMIT, got: " + outcome);
      check(queryGold(db, BUYER_ID) == 0L, "Buyer gold transferred on clean commit");
      check(queryWeaponOwner(db) == BUYER_ID, "Buyer owns weapon after clean commit");
      check(queryWeaponEnhance(db) == 14 && queryEnchantCount(db) == 1,
          "Clean commit preserves +14 weapon and enchant");

      guard.releaseTrade(tradeId);
      check(!guard.isTradeLocked(WEAPON_UID) && !guard.isRowTradeLocked(fp.rowId()),
          "Locks must be released after trade completion");
      System.out.println("[OK] Case 3 (Clean Trade): unmodified trade COMMITTED and lock released.");
    } finally {
      guard.releaseTrade(tradeId);
      cleanupSqliteFiles(dbPath);
    }
  }

  /** 验证强化/附魔/重鉴定入口互斥检查及跨交易重复加锁拦截。 */
  private static void verifyMutationEntrypointMutualExclusion() throws Exception {
    Path dbPath = Files.createTempFile("l081-mutex-", ".db");
    L081_TradeLockRevisionGuard guard = new L081_TradeLockRevisionGuard();
    try {
      Database db = new Database(dbPath.toString());
      seedRange4Fixture(db);
      GearFingerprint fp;
      try (Connection conn = db.open()) {
        fp = guard.lockItems(conn, "tr-mutex-A", SELLER_ID, Set.of(WEAPON_UID)).get(WEAPON_UID);
      }
      expectRejection(() -> guard.checkNotLockedByUid(WEAPON_UID), "UID lock must reject mutation");
      expectRejection(() -> guard.checkNotLockedByRowId(fp.rowId()), "RowId lock must reject mutation");
      expectRejection(() -> {
        try (Connection conn = db.open()) {
          guard.lockItems(conn, "tr-mutex-B", SELLER_ID, Set.of(WEAPON_UID));
        }
      }, "Second concurrent trade must not lock already locked UID");
      check("tr-mutex-A".equals(guard.activeLockTradeId(WEAPON_UID)),
          "First trade lock must remain intact");

      try (Connection conn = db.open()) {
        guard.lockItems(conn, "tr-mutex-A", SELLER_ID, Set.of(WEAPON_UID));
      }
      guard.releaseTrade("tr-mutex-A");
      guard.checkNotLockedByUid(WEAPON_UID);
      guard.checkNotLockedByRowId(fp.rowId());
      System.out.println("[OK] Case 4 (Entrypoint Mutex): UID/RowId lock & cross-trade exclusion verified.");
    } finally {
      guard.clearAll();
      cleanupSqliteFiles(dbPath);
    }
  }

  /** 多线程并发压测：16 线程并发争抢锁单、篡改校验与释放，验证零误放行与零锁泄漏。 */
  private static void verifyConcurrentLockAndTamperStress() throws Exception {
    Path dbPath = Files.createTempFile("l081-concurrent-", ".db");
    L081_TradeLockRevisionGuard guard = new L081_TradeLockRevisionGuard();
    ExecutorService pool = Executors.newFixedThreadPool(16);
    try {
      Database db = new Database(dbPath.toString());
      seedRange4Fixture(db);
      int rounds = 20;
      AtomicInteger lockWins = new AtomicInteger();
      AtomicInteger lockRejections = new AtomicInteger();
      AtomicInteger tamperRejections = new AtomicInteger();

      for (int r = 0; r < rounds; r++) {
        runConcurrentRound(db, guard, pool, r, lockWins, lockRejections, tamperRejections);
      }
      check(lockWins.get() >= rounds, "Expected >= " + rounds + " winners, got " + lockWins.get());
      check(tamperRejections.get() == lockWins.get(), "Every winner must reject forged fingerprint");
      check(guard.activeLockCount() == 0, "Zero leaked locks expected, got " + guard.activeLockCount());
      System.out.println("[OK] Case 5 (Concurrency Stress): wins=" + lockWins.get()
          + ", contentionRejections=" + lockRejections.get()
          + ", tamperRejections=" + tamperRejections.get() + ", leakedLocks=0");
    } finally {
      pool.shutdownNow();
      guard.clearAll();
      cleanupSqliteFiles(dbPath);
    }
  }

  private static void runConcurrentRound(
      Database db, L081_TradeLockRevisionGuard guard, ExecutorService pool, int round,
      AtomicInteger lockWins, AtomicInteger lockRejections, AtomicInteger tamperRejections)
      throws Exception {
    CountDownLatch start = new CountDownLatch(1);
    List<Future<?>> futures = new ArrayList<>();
    for (int t = 0; t < 8; t++) {
      String tradeId = "tr-race-" + round + "-" + t;
      futures.add(pool.submit(() -> {
        start.await();
        try (Connection conn = db.open()) {
          try {
            GearFingerprint fp =
                guard.lockItems(conn, tradeId, SELLER_ID, Set.of(WEAPON_UID)).get(WEAPON_UID);
            lockWins.incrementAndGet();
            GearFingerprint forged = new GearFingerprint(
                fp.ownerId(), fp.itemUid(), fp.rowId(), fp.itemId(), fp.grade(), 13,
                fp.durability(), fp.stackCount(), fp.equipped(), fp.optionChoice(), 0,
                fp.statusCount(), "0".repeat(64));
            expectRejection(() -> guard.verifyFingerprint(conn, SELLER_ID, WEAPON_UID, forged),
                "Forged fingerprint must reject");
            tamperRejections.incrementAndGet();
          } catch (BusinessRejectionException expected) {
            lockRejections.incrementAndGet();
          } finally {
            guard.releaseTrade(tradeId);
          }
        }
        return null;
      }));
    }
    start.countDown();
    for (Future<?> f : futures) {
      f.get(15, TimeUnit.SECONDS);
    }
  }

  private static void persistLockedEscrow(P12WaveStateDao dao, String tradeId, long itemUid) {
    dao.upsertTradeEscrow(
        tradeId, SELLER_ID, BUYER_ID, 0L, TRADE_PRICE_GOLD, 0L, 0L,
        String.valueOf(itemUid), "", "LOCKED");
  }

  private static P12StockSaveBridge.Outcome commitUnprotectedTrade(
      P12WaveStateDao dao, String tradeId, long itemUid) {
    TradeEscrowState beforeCommit = new TradeEscrowState(
        tradeId, SELLER_ID, BUYER_ID, "Buyer", 0L, 0L, TRADE_PRICE_GOLD, 0L,
        Set.of(itemUid), Set.of(), "LOCKED");
    TradeEscrowState afterCommit = new TradeEscrowState(
        tradeId, SELLER_ID, BUYER_ID, "Buyer", TRADE_PRICE_GOLD, 0L, 0L, 0L,
        Set.of(), Set.of(itemUid), "COMMITTED");
    return P12StockSaveBridge.commitBilateralTradeAtomic(
        dao, beforeCommit, afterCommit, "", String.valueOf(itemUid));
  }

  private static P12StockSaveBridge.Outcome guardedAtomicCommit(
      P12WaveStateDao dao, L081_TradeLockRevisionGuard guard, String tradeId, long itemUid) {
    try {
      dao.runAtomic(true, conn -> {
        guard.verifyTradeFingerprints(conn, tradeId);
        return null;
      });
    } catch (BusinessRejectionException rejected) {
      return P12StockSaveBridge.Outcome.REJECTED;
    }
    return commitUnprotectedTrade(dao, tradeId, itemUid);
  }

  private static void seedRange4Fixture(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character ("
          + "id INTEGER PRIMARY KEY, name TEXT NOT NULL, gold INTEGER NOT NULL DEFAULT 0, "
          + "dia INTEGER NOT NULL DEFAULT 0, updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory ("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
          + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
          + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0, "
          + "item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, grade TEXT DEFAULT 'RARE', "
          + "durability REAL DEFAULT 100.0, stack_count INTEGER DEFAULT 1, "
          + "equipped INTEGER DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0, "
          + "option_choice TEXT DEFAULT '', expire_time TEXT DEFAULT '', tab INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status ("
          + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, "
          + "value REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(instance_id, kind, status_key))");
      st.execute("CREATE TABLE IF NOT EXISTS economy_auction_escrow ("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, item_uid INTEGER NOT NULL)");
      EnchantService.ensureSchema(conn);
      st.execute("INSERT INTO game_character(id, name, gold, dia) VALUES "
          + "(" + SELLER_ID + ", 'Seller', " + SELLER_INIT_GOLD + ", 0), "
          + "(" + BUYER_ID + ", 'Buyer', " + BUYER_INIT_GOLD + ", 0)");
      st.execute("INSERT INTO character_inventory("
          + "id, character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, "
          + "grade, durability, stack_count, equipped, enhance_level, option_choice, tab) VALUES ("
          + "101, " + SELLER_ID + ", 1, 0, " + WEAPON_SERIAL_LO + ", " + WEAPON_SERIAL_HI + ", "
          + "'WP_MYTHIC_BLADE_70', 'MYTH', 100.0, 1, 0, 14, 'NATIVE_ROLL', 0)");
      st.execute("INSERT INTO character_item_enchants("
          + "character_id, inventory_id, slot_index, enchant_id, scroll_item_id, grade, "
          + "stat_key, increase_type, stat_value, relative_rate, applied_at) VALUES ("
          + SELLER_ID + ", 101, 0, 'ENCH_ATK_LEGEND', 'SCROLL_ATK_70', 'MYTH', "
          + "'ATTACK_POWER', 'PLUS', 385.0, 0.0, 1735560000)");
      st.execute("INSERT INTO equipment_instance_status(instance_id, kind, status_key, value, source) VALUES "
          + "(101, 'STATUS', 'CRITICAL_DAMAGE', 45.0, 'NATIVE_ROLL'), "
          + "(101, 'STATUS', 'BOSS_DAMAGE', 18.5, 'NATIVE_ROLL')");
    }
  }

  private static void executeUpdate(Database db, String sql) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.executeUpdate(sql);
    }
  }

  private static long queryGold(Database db, int charId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static int queryWeaponOwner(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT character_id FROM character_inventory WHERE id = 101")) {
      return rs.next() ? rs.getInt(1) : -1;
    }
  }

  private static int queryWeaponEnhance(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT enhance_level FROM character_inventory WHERE id = 101")) {
      return rs.next() ? rs.getInt(1) : -1;
    }
  }

  private static int queryEnchantCount(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM character_item_enchants WHERE inventory_id = 101")) {
      return rs.next() ? rs.getInt(1) : -1;
    }
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private static void expectRejection(ThrowingAction action, String message) {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      return;
    } catch (Exception other) {
      throw new AssertionError(message + " (unexpected exception: " + other + ")", other);
    }
    throw new AssertionError("Expected BusinessRejectionException: " + message);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void cleanupSqliteFiles(Path dbPath) {
    if (dbPath == null) {
      return;
    }
    for (String suffix : List.of("", "-wal", "-shm", "-journal")) {
      try {
        Files.deleteIfExists(Path.of(dbPath.toString() + suffix));
      } catch (Exception ignored) {
        // Best-effort temp file cleanup
      }
    }
  }
}
