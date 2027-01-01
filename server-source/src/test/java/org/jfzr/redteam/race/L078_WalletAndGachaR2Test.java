/* 【模块职责】L078 第 2 轮 32 线程对照靶场，验证底层钱包钳位、脱账扣款与扭蛋重置返点现状及 L078_CashWalletAtomicGuard 防护契约。
 * 【上游入口与下游输出】在隔离临时 SQLite 上驱动 AccountDao、FeatureDb、P12WaveRouter 与 L078_CashWalletAtomicGuard，核对账户、复式流水与返点账本。
 * 【线程模型与不变量】所有并发用例均经 CyclicBarrier 32 线程齐射；验证透支保留余额 100、原子扣款仅 1 路成功且写 >=2 条复式分录、扭蛋重置 200 点写 1 条 10 点返点。
 * 【安全修改指南（供人类与轻量 AI 阅读）】执行 python3 server-source/build.py 后以 java -ea 运行本类 main；严禁连接正式存档库。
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
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L078_CashWalletAtomicGuard;
import org.jfzr.redteam.guards.L078_CashWalletAtomicGuard.DebitResult;
import org.jfzr.redteam.guards.L078_CashWalletAtomicGuard.DebitStatus;
import org.jfzr.session.Session;

public final class L078_WalletAndGachaR2Test {
  private static final int THREADS = 32;
  private static final long GACHA_RESET_TIER_1_OID = 104100901L;
  private static final int GACHA_RESET_PRICE = 200;
  private static final long EXPECTED_GACHA_REBATE = 10L;

  @FunctionalInterface
  private interface IndexedTask {
    void run(int workerIndex) throws Exception;
  }

  @FunctionalInterface
  private interface TxWork<T> {
    T run(Connection conn) throws SQLException;
  }

  private L078_WalletAndGachaR2Test() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l078-wallet-gacha-r2-");
    try {
      probe7A1SilentClampVsAtomicOverdraft(workDir.resolve("probe7a1_clamp.db"));
      probe7A2OffLedgerDeductVsDoubleEntryGuard(workDir.resolve("probe7a2_deduct.db"));
      probe7BGachaResetMissingRebateVsGuard(workDir.resolve("probe7b_gacha.db"));
      System.out.println("PASS L078_WalletAndGachaR2Test (Probe 7A-1/7A-2/7B baseline vs guard)");
    } finally {
      deleteRecursively(workDir);
    }
  }

  private static void probe7A1SilentClampVsAtomicOverdraft(Path dbPath) throws Exception {
    try (Database db = openBaseFixture(dbPath)) {
      insertAccount(db, 110L, "l078_clamp_110", 100);
      insertAccount(db, 112L, "l078_guard_112", 100);
      AccountDao accountDao = new AccountDao(db);

      boolean adjustThrew = false;
      try {
        accountDao.adjustCashPoint(110L, -500);
      } catch (RuntimeException ignored) {
        adjustThrew = true;
      }
      int cash110 = accountDao.cashPoint(110L);
      long journal110 = countDoubleEntryRows(db, 110L);
      require(!adjustThrew, "Baseline AccountDao.adjustCashPoint expected adjustThrew=false");
      require(cash110 == 0, "Baseline AccountDao.adjustCashPoint expected silent clamp cash110=0, got " + cash110);
      require(journal110 == 0L, "Baseline AccountDao.adjustCashPoint expected journal110=0, got " + journal110);

      AtomicInteger guardOk = new AtomicInteger();
      AtomicInteger guardInsufficient = new AtomicInteger();
      runBarrier(
          idx -> {
            DebitResult res =
                runWriteTx(
                    db,
                    conn ->
                        L078_CashWalletAtomicGuard.debitCashAtomicInTx(
                            conn, 112L, 500, "r2_overdraft_guard", "r2-ov-" + idx));
            tallyDebitResult(res, guardOk, guardInsufficient);
            require(res.status() == DebitStatus.INSUFFICIENT_FUNDS, "Expected INSUFFICIENT_FUNDS status");
            require(res.balanceAfter() == 100, "Expected preserved balance 100, got " + res.balanceAfter());
          });

      int cash112 = accountDao.cashPoint(112L);
      long journal112 = countDoubleEntryRows(db, 112L);
      require(guardOk.get() == 0 && guardInsufficient.get() == THREADS,
          "Guard overdraft expected ok=0 insufficient=32, got ok=" + guardOk.get() + " ins=" + guardInsufficient.get());
      require(cash112 == 100, "Guard overdraft must preserve cash112=100, got " + cash112);
      require(journal112 == 0L, "Guard overdraft must write 0 journal rows, got " + journal112);
      System.out.printf(
          "[PROBE-7A-1] PASS baseline(adjustThrew=%s cash110=%d journal110=%d) vs guard(ok=%d ins=%d cash112=%d journal112=%d)%n",
          adjustThrew, cash110, journal110, guardOk.get(), guardInsufficient.get(), cash112, journal112);
    }
  }

  private static void probe7A2OffLedgerDeductVsDoubleEntryGuard(Path dbPath) throws Exception {
    try (Database db = openBaseFixture(dbPath)) {
      insertAccount(db, 111L, "l078_deduct_111", 100);
      insertAccount(db, 113L, "l078_guard_113", 100);
      FeatureDb featureDb = new FeatureDb(db);
      AccountDao accountDao = new AccountDao(db);

      AtomicInteger baseOk = new AtomicInteger();
      runBarrier(
          idx -> {
            if (featureDb.deductCash(111L, 100)) {
              baseOk.incrementAndGet();
            }
          });
      int cash111 = accountDao.cashPoint(111L);
      long journal111 = countDoubleEntryRows(db, 111L);
      require(baseOk.get() == 1, "Baseline deductCash expected deductOk=1, got " + baseOk.get());
      require(cash111 == 0, "Baseline deductCash expected cash111=0, got " + cash111);
      require(journal111 == 0L, "Baseline deductCash expected journal111=0, got " + journal111);

      AtomicInteger guardOk = new AtomicInteger();
      AtomicInteger guardInsufficient = new AtomicInteger();
      runBarrier(
          idx -> {
            DebitResult res =
                runWriteTx(
                    db,
                    conn ->
                        L078_CashWalletAtomicGuard.debitCashAtomicInTx(
                            conn, 113L, 100, "r2_wallet_deduct", "r2-wd-" + idx));
            tallyDebitResult(res, guardOk, guardInsufficient);
          });

      int cash113 = accountDao.cashPoint(113L);
      long journal113 = countDoubleEntryRows(db, 113L);
      long netSum = sumAllDoubleEntryDeltas(db);
      require(guardOk.get() == 1 && guardInsufficient.get() == THREADS - 1,
          "Guard deduct expected ok=1 insufficient=31, got ok=" + guardOk.get() + " ins=" + guardInsufficient.get());
      require(cash113 == 0, "Guard deduct expected cash113=0, got " + cash113);
      require(journal113 >= 2L, "Guard deduct expected >= 2 double-entry journal rows, got " + journal113);
      require(netSum == 0L, "Double-entry journal net delta must be 0, got " + netSum);
      System.out.printf(
          "[PROBE-7A-2] PASS baseline(deductOk=%d cash111=%d journal111=%d) vs guard(ok=%d ins=%d cash113=%d journal113=%d net=%d)%n",
          baseOk.get(), cash111, journal111, guardOk.get(), guardInsufficient.get(), cash113, journal113, netSum);
    }
  }

  private static void probe7BGachaResetMissingRebateVsGuard(Path dbPath) throws Exception {
    try (Database db = openGachaFixture(dbPath)) {
      insertAccount(db, 211L, "l078_gacha_base", GACHA_RESET_PRICE);
      insertCharacter(db, 21101, 211L, "GachaBaseHero");
      insertAccount(db, 212L, "l078_gacha_guard", GACHA_RESET_PRICE);
      AccountDao accountDao = new AccountDao(db);

      String baseSummary = runGachaResetBaseline(db, accountDao);
      String guardSummary = runGachaResetGuard(db, accountDao);
      System.out.println("[PROBE-7B] PASS " + baseSummary + " vs " + guardSummary);
    }
  }

  private static String runGachaResetBaseline(Database db, AccountDao accountDao) throws Exception {
    Session actor = makeSession(21101, 211L, "l078_gacha_base");
    byte[] resetPayload = new PacketWriter().u32(GACHA_RESET_TIER_1_OID).toByteArray();
    runBarrier(
        idx ->
            P12WaveRouter.dispatch(
                db, actor, new Packet(P12EconomyService.OP_CASHSHOP_RESET_GACHA_BOARD, resetPayload), pkt -> {}));

    int cashAfter = accountDao.cashPoint(211L);
    long resetCount = queryLong(db, "SELECT COALESCE(MAX(reset_count), 0) FROM p12_gacha_board WHERE character_id=21101");
    long journalRows = countDoubleEntryRows(db, 211L);
    long rebateRows = countRebateRows(db, 211L);
    require(resetCount == 1L, "Baseline gacha reset expected reset_count=1, got " + resetCount);
    require(cashAfter == 0, "Baseline gacha reset expected cashAfter=0, got " + cashAfter);
    require(journalRows == 2L, "Baseline gacha reset expected journalRows=2, got " + journalRows);
    require(rebateRows == 0L, "Baseline gacha reset expected rebateRows=0, got " + rebateRows);
    return String.format("baseline(ok=%d cash=%d journal=%d rebateRows=%d)", resetCount, cashAfter, journalRows, rebateRows);
  }

  private static String runGachaResetGuard(Database db, AccountDao accountDao) throws Exception {
    AtomicInteger ok = new AtomicInteger();
    AtomicInteger insufficient = new AtomicInteger();
    runBarrier(
        idx -> {
          DebitResult res =
              runWriteTx(
                  db,
                  conn ->
                      L078_CashWalletAtomicGuard.debitGachaResetInTx(
                          conn, 212L, GACHA_RESET_PRICE, "r2-gacha-reset-" + idx));
          tallyDebitResult(res, ok, insufficient);
          if (res.isOk()) {
            require(res.rebatePoints() == EXPECTED_GACHA_REBATE,
                "Guard gacha reset expected rebatePoints=10, got " + res.rebatePoints());
          }
        });

    int cashAfter = accountDao.cashPoint(212L);
    long journalRows = countDoubleEntryRows(db, 212L);
    long rebateRows = countRebateRows(db, 212L);
    long rebateSum = sumRebatePoints(db, 212L);
    long netSum = sumAllDoubleEntryDeltas(db);
    require(ok.get() == 1 && insufficient.get() == THREADS - 1,
        "Guard gacha reset expected ok=1 insufficient=31, got ok=" + ok.get() + " ins=" + insufficient.get());
    require(cashAfter == 0, "Guard gacha reset expected cashAfter=0, got " + cashAfter);
    require(journalRows == 2L, "Guard gacha reset expected journalRows=2, got " + journalRows);
    require(rebateRows == 1L, "Guard gacha reset expected rebateRows=1, got " + rebateRows);
    require(rebateSum == EXPECTED_GACHA_REBATE, "Guard gacha reset expected rebate_points=10, got " + rebateSum);
    require(netSum == 0L, "Gacha double-entry journal net delta must be 0, got " + netSum);
    return String.format(
        "guard(ok=%d ins=%d cash=%d journal=%d rebateRows=%d rebatePoints=%d)",
        ok.get(), insufficient.get(), cashAfter, journalRows, rebateRows, rebateSum);
  }

  private static void tallyDebitResult(DebitResult res, AtomicInteger ok, AtomicInteger insufficient) {
    if (res.isOk()) {
      ok.incrementAndGet();
      return;
    }
    if (res.isInsufficientFunds()) {
      insufficient.incrementAndGet();
      return;
    }
    throw new AssertionError("Unexpected debit status: " + res.status());
  }

  private static Database openBaseFixture(Path dbPath) throws SQLException {
    Database db = new Database(dbPath.toString());
    db.applySchema();
    ensureBoundCashColumn(db);
    return db;
  }

  private static Database openGachaFixture(Path dbPath) throws SQLException {
    Database db = openBaseFixture(dbPath);
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS cash_purchase_log("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, account_id INTEGER, character_id INTEGER,"
            + " product_id TEXT, price_point INTEGER, cash_point_after INTEGER,"
            + " result TEXT, at TEXT DEFAULT CURRENT_TIMESTAMP)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS p12_progression_state("
            + "character_id INTEGER NOT NULL, state_key TEXT NOT NULL,"
            + " state_value TEXT NOT NULL DEFAULT '', level_value INTEGER NOT NULL DEFAULT 0,"
            + " updated_at INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(character_id, state_key))");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS direct_purchase_product("
            + "oid_product INTEGER PRIMARY KEY, product_id TEXT NOT NULL, price INTEGER NOT NULL,"
            + " discount_price INTEGER NOT NULL DEFAULT 0, is_cash_usable INTEGER NOT NULL DEFAULT 1)");
    exec(
        db,
        "INSERT INTO direct_purchase_product(oid_product, product_id, price, discount_price, is_cash_usable)"
            + " VALUES(" + GACHA_RESET_TIER_1_OID + ", 'gacha_reset_tier1', " + GACHA_RESET_PRICE + ", 0, 1)");
    return db;
  }

  private static void ensureBoundCashColumn(Database db) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info(account)")) {
      while (rs.next()) {
        if ("bound_cash_point".equalsIgnoreCase(rs.getString("name"))) {
          return;
        }
      }
      st.execute("ALTER TABLE account ADD COLUMN bound_cash_point INTEGER NOT NULL DEFAULT 0");
    }
  }

  private static void insertAccount(Database db, long id, String login, int cashPoint) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO account(id, login, password_hash, cash_point, bound_cash_point) VALUES(?, ?, '', ?, 0)")) {
      ps.setLong(1, id);
      ps.setString(2, login);
      ps.setInt(3, cashPoint);
      ps.executeUpdate();
    }
  }

  private static void insertCharacter(Database db, int charId, long accountId, String name) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level) VALUES(?, ?, 0, ?, 1, 40)")) {
      ps.setInt(1, charId);
      ps.setLong(2, accountId);
      ps.setString(3, name);
      ps.executeUpdate();
    }
  }

  private static Session makeSession(int charId, long accountId, String login) {
    Session session = new Session("l078-r2-" + charId, null, null);
    session.characterId(charId);
    session.accountId(accountId);
    session.playerSerial(charId * 10);
    session.account(login);
    return session;
  }

  private static <T> T runWriteTx(Database db, TxWork<T> work) throws SQLException {
    try (Connection conn = db.open();
        Statement pragma = conn.createStatement()) {
      pragma.execute("PRAGMA busy_timeout=15000");
      try (WriteTxn tx = new WriteTxn(conn)) {
        T result = work.run(conn);
        tx.commit();
        return result;
      }
    }
  }

  private static void runBarrier(IndexedTask task) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    CyclicBarrier barrier = new CyclicBarrier(THREADS);
    List<Future<Void>> futures = new ArrayList<>(THREADS);
    try {
      for (int i = 0; i < THREADS; i++) {
        final int worker = i;
        futures.add(
            pool.submit(
                () -> {
                  barrier.await(15, TimeUnit.SECONDS);
                  task.run(worker);
                  return null;
                }));
      }
      for (Future<Void> future : futures) {
        future.get(60, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(10, TimeUnit.SECONDS);
    }
  }

  private static long countDoubleEntryRows(Database db, long accountId) throws SQLException {
    if (!tableExists(db, "economy_cash_double_entry_journal")) {
      return 0L;
    }
    return queryLong(
        db,
        "SELECT COUNT(*) FROM economy_cash_double_entry_journal WHERE source_account = 'account:" + accountId + "'");
  }

  private static long sumAllDoubleEntryDeltas(Database db) throws SQLException {
    if (!tableExists(db, "economy_cash_double_entry_journal")) {
      return 0L;
    }
    return queryLong(db, "SELECT COALESCE(SUM(delta_amount), 0) FROM economy_cash_double_entry_journal");
  }

  private static long countRebateRows(Database db, long accountId) throws SQLException {
    if (!tableExists(db, "p12_cashshop_point_ledger")) {
      return 0L;
    }
    return queryLong(db, "SELECT COUNT(*) FROM p12_cashshop_point_ledger WHERE account_id = " + accountId);
  }

  private static long sumRebatePoints(Database db, long accountId) throws SQLException {
    if (!tableExists(db, "p12_cashshop_point_ledger")) {
      return 0L;
    }
    return queryLong(
        db, "SELECT COALESCE(SUM(rebate_points), 0) FROM p12_cashshop_point_ledger WHERE account_id = " + accountId);
  }

  private static boolean tableExists(Database db, String tableName) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name=?")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getLong(1) > 0L;
      }
    }
  }

  private static void exec(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void deleteRecursively(Path dir) {
    try (var walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder())
          .forEach(L078_WalletAndGachaR2Test::deleteSilently);
    } catch (Exception ex) {
      System.err.println("Failed to clean temp dir " + dir + ": " + ex.getMessage());
    }
  }

  private static void deleteSilently(Path path) {
    try {
      Files.deleteIfExists(path);
    } catch (Exception ex) {
      System.err.println("Failed to delete temp path " + path + ": " + ex.getMessage());
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L078_WalletAndGachaR2Test failed: " + message);
    }
  }
}
