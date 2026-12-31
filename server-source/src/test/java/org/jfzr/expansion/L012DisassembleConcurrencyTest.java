// 【模块职责】验证 L012 单卡分解保底守卫（INV-06）、边界拒单、批量分解与 50 轮多线程并发升星/分解互斥。
// 【上下游】独立临时 SQLite 回归测试，覆盖 L012CardProtocolRouter 与 L012CardDisassembleGuard；不触碰生产库。
// 【线程模型与不变量】并发压测使用双线程屏障同时冲入 WriteTxn(BEGIN IMMEDIATE)；断言零双花、零负数、绝不删底卡。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前先执行 python3 server-source/build.py；新增分支须同步补充正反例。
package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.expansion.l012.L012CardDeckPresetService;
import org.jfzr.expansion.l012.L012CardDisassembleGuard;
import org.jfzr.expansion.l012.L012CardProtocolRouter;
import org.jfzr.expansion.l012.L012CardSynergyCalculator;
import org.jfzr.feature.CollectionPassiveService;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9WireCardCollection;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.Phase9Wire;

public final class L012DisassembleConcurrencyTest {
  @FunctionalInterface
  private interface Action {
    void run() throws Exception;
  }

  private static int assertions;

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l012-disassemble-guard-");
    try {
      Path resRoot = prepareStaticResources(tmpDir.resolve("res"));
      String dbPath = tmpDir.resolve("l012.db").toString();
      try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        seedSchema(db);
        testInv06PreservesUpgradedUnequippedBaseCard(db, resRoot.toString());
        testDisassembleExcessAndEquippedGuard(db, resRoot.toString());
        testInvalidInputsAndBatchDisassemble(db, resRoot.toString());
        testAtomicRollbackOnPointsFailure(db, resRoot.toString());
        testFiftyRoundsConcurrentUpgradeVsDisassemble(db, resRoot.toString());
        testUpgradeAndDisassemblePreserveSynergyAndInvalidateCache(db, tmpDir);
      }
      System.out.println("PASS L012DisassembleConcurrencyTest assertions=" + assertions);
    } finally {
      deleteRecursive(tmpDir);
    }
  }

  private static void testInv06PreservesUpgradedUnequippedBaseCard(Database db, String root)
      throws Exception {
    execSql(
        db,
        "INSERT OR REPLACE INTO account_login_card"
            + "(account_id,card_id,count,level,win_count,draw_count,lose_count)"
            + " VALUES(1,'Card_Inv06',1,3,12,2,1)");
    long pointsBefore = readPoints(db, 101L);

    rejects(
        () ->
            L012CardProtocolRouter.dispatch(
                db, 101L, wireRequest(0x9510, "Card_Inv06", 1), root),
        "INV-06 unequipped upgraded base card must reject 0x9510(n=1)");

    check(
        scalar(db, "SELECT count(*) FROM account_login_card WHERE account_id=1 AND card_id='Card_Inv06'")
            == 1,
        "INV-06 row must remain intact");
    check(
        scalar(db, "SELECT count FROM account_login_card WHERE account_id=1 AND card_id='Card_Inv06'")
            == 1,
        "INV-06 count must remain 1");
    check(
        scalar(db, "SELECT level FROM account_login_card WHERE account_id=1 AND card_id='Card_Inv06'")
            == 3,
        "INV-06 star level must remain 3");
    check(
        scalar(db, "SELECT win_count FROM account_login_card WHERE account_id=1 AND card_id='Card_Inv06'")
            == 12,
        "INV-06 win_count must remain 12");
    check(readPoints(db, 101L) == pointsBefore, "INV-06 rejection must not grant points");
  }

  private static void testDisassembleExcessAndEquippedGuard(Database db, String root)
      throws Exception {
    execSql(
        db,
        "INSERT OR REPLACE INTO account_login_card"
            + "(account_id,card_id,count,level,win_count,draw_count,lose_count)"
            + " VALUES(1,'Card_Excess',3,2,4,0,0)");
    long pointsBefore = readPoints(db, 101L);

    int spent =
        L012CardProtocolRouter.dispatch(db, 101L, wireRequest(0x9510, "Card_Excess", 2), root);
    check(spent == 2, "0x9510 disassembles 2 of 3 copies");
    check(
        scalar(db, "SELECT count FROM account_login_card WHERE account_id=1 AND card_id='Card_Excess'")
            == 1,
        "0x9510 retains base card count=1");
    check(
        scalar(db, "SELECT level FROM account_login_card WHERE account_id=1 AND card_id='Card_Excess'")
            == 2,
        "0x9510 preserves star level");
    check(readPoints(db, 101L) == pointsBefore + 2, "0x9510 grants 2 points");

    rejects(
        () ->
            L012CardProtocolRouter.dispatch(db, 101L, wireRequest(0x9510, "Card_Excess", 1), root),
        "0x9510 must reject disassembling last remaining copy");
    check(readPoints(db, 101L) == pointsBefore + 2, "rejected 0x9510 grants zero points");

    Phase9WireCardCollection.equipDeckSlot(db, 1L, 0, "Card_Excess", root, 1000L);
    rejects(
        () ->
            L012CardProtocolRouter.dispatch(db, 101L, wireRequest(0x9510, "Card_Excess", 1), root),
        "equipped base card must reject 0x9510(n=1)");
    check(
        scalar(db, "SELECT count(*) FROM p9_card_deck_slot WHERE account_id=1 AND card_id='Card_Excess'")
            == 1,
        "equipped deck slot preserved");
  }

  private static void testInvalidInputsAndBatchDisassemble(Database db, String root)
      throws Exception {
    long pointsBefore = readPoints(db, 101L);

    rejects(
        () -> L012CardProtocolRouter.dispatch(db, 101L, wireRequest(0x9510, "Card_Excess", 0), root),
        "reject requestedCount=0");
    rejects(
        () ->
            L012CardProtocolRouter.dispatch(db, 101L, wireRequest(0x9510, "Card_Excess", -3), root),
        "reject negative requestedCount");
    rejects(
        () ->
            L012CardProtocolRouter.dispatch(
                db, 101L, wireRequest(0x9510, "Card_Not_Exists", 1), root),
        "reject nonexistent card_id");
    rejects(
        () -> L012CardProtocolRouter.dispatch(db, 101L, wireRequest(0x9510, "   ", 1), root),
        "reject blank card_id");
    rejects(
        () -> L012CardProtocolRouter.dispatch(db, 101L, wireRequest(0xF3B8, -1), root),
        "reject negative gradeIndex");
    rejects(
        () -> L012CardProtocolRouter.dispatch(db, 101L, wireRequest(0xF3B8, 6), root),
        "reject out-of-bounds gradeIndex");
    check(readPoints(db, 101L) == pointsBefore, "invalid inputs must not change points");

    execSql(
        db,
        "INSERT OR REPLACE INTO account_login_card(account_id,card_id,count,level,win_count)"
            + " VALUES(1,'Card_Batch_A',4,1,7),(1,'Card_Batch_B',1,2,9)");
    int batchSpent = L012CardProtocolRouter.dispatch(db, 101L, wireRequest(0xF3B8, 3), root);
    check(batchSpent == 3, "0xF3B8 disassembles only excess copies (4-1=3)");
    check(
        scalar(db, "SELECT count FROM account_login_card WHERE account_id=1 AND card_id='Card_Batch_A'")
            == 1,
        "0xF3B8 keeps count=1 for Card_Batch_A");
    check(
        scalar(db, "SELECT count FROM account_login_card WHERE account_id=1 AND card_id='Card_Batch_B'")
            == 1,
        "0xF3B8 keeps count=1 for Card_Batch_B");
    check(readPoints(db, 101L) == pointsBefore + 3, "0xF3B8 grants 3 points");

    rejects(
        () -> L012CardProtocolRouter.dispatch(db, 101L, wireRequest(0xF3B8, 3), root),
        "0xF3B8 rejects when no excess copies remain");
  }

  private static void testAtomicRollbackOnPointsFailure(Database db, String root) throws Exception {
    execSql(
        db,
        "INSERT OR REPLACE INTO account_login_card(account_id,card_id,count,level)"
            + " VALUES(1,'Card_Rollback',3,0)");
    execSql(
        db,
        "CREATE TRIGGER abort_l012_points BEFORE UPDATE ON p9_traits"
            + " BEGIN SELECT RAISE(ABORT,'simulated points failure'); END");
    try {
      rejects(
          () ->
              L012CardDisassembleGuard.disassembleCard(db, 101L, 1L, "Card_Rollback", 1, root),
          "points failure must roll back card deduction");
    } finally {
      execSql(db, "DROP TRIGGER IF EXISTS abort_l012_points");
    }
    check(
        scalar(db, "SELECT count FROM account_login_card WHERE account_id=1 AND card_id='Card_Rollback'")
            == 3,
        "rolled-back 0x9510 restores card count to 3");
  }

  private static void testFiftyRoundsConcurrentUpgradeVsDisassemble(Database db, String root)
      throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      runConcurrentScenario(db, root, pool, "Card_Race_Lv0", 2, 0, 1, 1, 50);
      runConcurrentScenario(db, root, pool, "Card_Race_Lv1", 3, 1, 2, 2, 50);
    } finally {
      pool.shutdownNow();
    }
  }

  private static void runConcurrentScenario(
      Database db,
      String root,
      ExecutorService pool,
      String cardId,
      int initialCount,
      int initialLevel,
      int upgradeConsume,
      int disassembleCount,
      int rounds)
      throws Exception {
    int upgradeWins = 0;
    int disassembleWins = 0;
    for (int round = 0; round < rounds; round++) {
      execSql(
          db,
          "INSERT OR REPLACE INTO account_login_card"
              + "(account_id,card_id,count,level,win_count,draw_count,lose_count)"
              + " VALUES(1,'"
              + cardId
              + "',"
              + initialCount
              + ","
              + initialLevel
              + ",5,1,0)");
      long pointsBefore = readPoints(db, 101L);
      CyclicBarrier barrier = new CyclicBarrier(2);

      Callable<Boolean> upgradeTask =
          () -> {
            barrier.await();
            try {
              L012CardProtocolRouter.dispatch(
                  db, 101L, wireRequest(0x544F, cardId, upgradeConsume), root);
              return true;
            } catch (IllegalArgumentException rejected) {
              return false;
            }
          };
      Callable<Boolean> disassembleTask =
          () -> {
            barrier.await();
            try {
              L012CardProtocolRouter.dispatch(
                  db, 101L, wireRequest(0x9510, cardId, disassembleCount), root);
              return true;
            } catch (IllegalArgumentException rejected) {
              return false;
            }
          };

      Future<Boolean> upgradeFuture = pool.submit(upgradeTask);
      Future<Boolean> disassembleFuture = pool.submit(disassembleTask);
      boolean upgradeOk = upgradeFuture.get();
      boolean disassembleOk = disassembleFuture.get();

      check(
          !(upgradeOk && disassembleOk),
          "round " + round + " must never allow both 0x544F and 0x9510 to succeed");
      check(
          upgradeOk ^ disassembleOk,
          "round " + round + " must have exactly one winner");
      check(
          scalar(
                  db,
                  "SELECT count(*) FROM account_login_card WHERE account_id=1 AND card_id='"
                      + cardId
                      + "'")
              == 1,
          "round " + round + " must never delete base card row");

      long finalCount =
          scalar(
              db,
              "SELECT count FROM account_login_card WHERE account_id=1 AND card_id='"
                  + cardId
                  + "'");
      long finalLevel =
          scalar(
              db,
              "SELECT level FROM account_login_card WHERE account_id=1 AND card_id='"
                  + cardId
                  + "'");
      long finalWins =
          scalar(
              db,
              "SELECT win_count FROM account_login_card WHERE account_id=1 AND card_id='"
                  + cardId
                  + "'");
      long pointsDelta = readPoints(db, 101L) - pointsBefore;

      check(finalCount == 1, "round " + round + " count must equal 1 with zero negative/overspend");
      check(finalWins == 5, "round " + round + " win_count must remain intact");
      if (upgradeOk) {
        upgradeWins++;
        check(
            finalLevel == initialLevel + 1 && pointsDelta == 0,
            "round " + round + " upgrade winner must increment level with zero points granted");
      } else {
        disassembleWins++;
        check(
            finalLevel == initialLevel && pointsDelta == disassembleCount,
            "round " + round + " disassemble winner must keep level and grant exact points");
      }
    }
    check(
        upgradeWins + disassembleWins == rounds,
        "all " + rounds + " concurrent rounds accounted for");
  }

  private static void testUpgradeAndDisassemblePreserveSynergyAndInvalidateCache(
      Database db, Path tmpDir) throws Exception {
    L012CardSynergyCalculator.clearCache();
    CollectionPassiveService.invalidateAll();
    Path synRes = tmpDir.resolve("syn-res");
    Path appleDir = Files.createDirectories(synRes.resolve("AppleMain"));
    Files.createDirectories(synRes.resolve("Common/Database"));
    Files.writeString(
        appleDir.resolve("Cards.xml"),
        """
        <allm>
          <Cards>
            <item><Id value="Card_Syn_1"/><Series value="Crimson"/><StarScale value="0.1"/>
              <RewardStatus><item><key value="AttackPower"/><value value="100.0"/></item></RewardStatus>
            </item>
            <item><Id value="Card_Syn_2"/><Series value="Crimson"/><StarScale value="0.1"/>
              <RewardStatus><item><key value="AttackPower"/><value value="120.0"/></item></RewardStatus>
            </item>
            <item><Id value="Card_Syn_3"/><Series value="Crimson"/><StarScale value="0.1"/>
              <RewardStatus><item><key value="CritRate"/><value value="5.0"/></item></RewardStatus>
            </item>
          </Cards>
          <Synergies>
            <item><Id value="Crimson_3Set"/><Series value="Crimson"/><RequiredCount value="3"/>
              <RewardStatus>
                <item><key value="AttackPower"/><value value="250.0"/></item>
                <item><key value="CritDamage"/><value value="15.0"/></item>
              </RewardStatus>
            </item>
            <item><Id value="Crimson_3Set_Star2"/><Series value="Crimson"/><RequiredCount value="3"/>
              <MinStarLevel value="2"/>
              <RewardStatus><item><key value="AttackPower"/><value value="100.0"/></item></RewardStatus>
            </item>
          </Synergies>
        </allm>
        """);
    execSql(
        db,
        "INSERT OR REPLACE INTO RandomCardInfo VALUES"
            + " ('Card_Syn_1','LEGENDARY'),('Card_Syn_2','LEGENDARY'),('Card_Syn_3','LEGENDARY')");
    execSql(
        db,
        "INSERT OR REPLACE INTO account_login_card(account_id,card_id,count,level) VALUES"
            + " (1,'Card_Syn_1',10,1),(1,'Card_Syn_2',6,2),(1,'Card_Syn_3',4,2)");

    String synRoot = synRes.toString();
    L012CardDeckPresetService.equipSlot(db, 1L, 0, 0, "Card_Syn_1", synRoot, 500L);
    L012CardDeckPresetService.equipSlot(db, 1L, 0, 1, "Card_Syn_2", synRoot, 501L);
    L012CardDeckPresetService.equipSlot(db, 1L, 0, 2, "Card_Syn_3", synRoot, 502L);

    // Prime CollectionPassiveService cache: 100*1.1 + 120*1.2 + 250 = 504.0, CritDamage = 15.0
    Map<String, Double> beforeBonuses = CollectionPassiveService.bonuses(db, synRoot, 101L);
    checkClose(beforeBonuses.getOrDefault("AttackPower", 0.0), 504.0, "initial cached AttackPower");
    checkClose(beforeBonuses.getOrDefault("CritDamage", 0.0), 15.0, "initial cached CritDamage");

    // 1) upgradeCardStarInTxn: Card_Syn_1 level 1 -> 2 activates Crimson_3Set_Star2 (+100)
    // Expected: 100*1.2 + 120*1.2 + 250 + 100 = 614.0, CritDamage = 15.0
    try (Connection conn = db.open();
        WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      L012CardDisassembleGuard.upgradeCardStarInTxn(conn, 1L, "Card_Syn_1", 2, synRoot);
      tx.commit();
    }
    checkClose(
        scalarDouble(
            db,
            "SELECT stat_value FROM p9_card_deck_summary"
                + " WHERE account_id=1 AND stat_key='AttackPower'"),
        614.0,
        "upgradeCardStarInTxn preserves synergy + updates star scaling");
    checkClose(
        scalarDouble(
            db,
            "SELECT stat_value FROM p9_card_deck_summary"
                + " WHERE account_id=1 AND stat_key='CritDamage'"),
        15.0,
        "upgradeCardStarInTxn preserves CritDamage synergy row");

    // 2) upgradeCardStar (DB entry): Card_Syn_1 level 2 -> 3 & auto-invalidates passive cache
    // Expected: 100*1.3 + 120*1.2 + 250 + 100 = 624.0
    L012CardDisassembleGuard.upgradeCardStar(db, 1L, "Card_Syn_1", 3, synRoot);
    Map<String, Double> afterUpgradeBonuses = CollectionPassiveService.bonuses(db, synRoot, 101L);
    checkClose(
        afterUpgradeBonuses.getOrDefault("AttackPower", 0.0),
        624.0,
        "upgradeCardStar invalidates CollectionPassiveService cache immediately");
    checkClose(
        afterUpgradeBonuses.getOrDefault("CritDamage", 0.0),
        15.0,
        "upgradeCardStar preserves CritDamage in passive cache");

    // 3) disassembleCard (0x9510) & disassembleAllByGrade (0xF3B8) preserve synergy & star scaling
    L012CardDisassembleGuard.disassembleCard(db, 101L, 1L, "Card_Syn_2", 1, synRoot);
    L012CardProtocolRouter.dispatch(db, 101L, wireRequest(0xF3B8, 4), synRoot);
    Map<String, Double> afterDisassembleBonuses =
        CollectionPassiveService.bonuses(db, synRoot, 101L);
    checkClose(
        afterDisassembleBonuses.getOrDefault("AttackPower", 0.0),
        624.0,
        "disassemble paths preserve star scaling and synergy AttackPower");
    checkClose(
        afterDisassembleBonuses.getOrDefault("CritDamage", 0.0),
        15.0,
        "disassemble paths preserve CritDamage synergy row");
  }

  private static double scalarDouble(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      check(rs.next(), "missing double row for " + sql);
      return rs.getDouble(1);
    }
  }

  private static void checkClose(double actual, double expected, String msg) {
    if (Math.abs(actual - expected) > 1e-6) {
      throw new AssertionError("FAIL: " + msg + " expected=" + expected + " actual=" + actual);
    }
    assertions++;
  }

  private static Phase9Wire.Request wireRequest(int opcode, Object... fields) {
    Phase9Wire.Shape shape =
        Phase9Wire.shapes().stream()
            .filter(s -> s.opcode() == opcode)
            .findFirst()
            .orElseThrow();
    return new Phase9Wire.Request(shape, List.of(fields));
  }

  private static Path prepareStaticResources(Path root) throws Exception {
    Path dbDir = Files.createDirectories(root.resolve("Common/Database"));
    Files.writeString(
        dbDir.resolve("CardCollectionInfo_CN.xml"),
        """
        <allm><Collections>
          <item><Id value="Card_Excess"/>
            <RewardStatus><item><key value="AttackPower"/><value value="12.0"/></item></RewardStatus>
          </item>
        </Collections></allm>
        """);
    return root;
  }

  private static void seedSchema(Database db) throws Exception {
    execSql(db, "CREATE TABLE account (id INTEGER PRIMARY KEY, login TEXT UNIQUE NOT NULL)");
    execSql(
        db,
        "CREATE TABLE game_character (id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
            + " name TEXT UNIQUE NOT NULL, level INTEGER NOT NULL DEFAULT 60,"
            + " gold INTEGER NOT NULL DEFAULT 50000)");
    execSql(
        db,
        "CREATE TABLE account_login_card (account_id INTEGER NOT NULL, card_id TEXT NOT NULL,"
            + " count INTEGER NOT NULL DEFAULT 0, level INTEGER NOT NULL DEFAULT 0,"
            + " win_count INTEGER NOT NULL DEFAULT 0, draw_count INTEGER NOT NULL DEFAULT 0,"
            + " lose_count INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(account_id,card_id))");
    execSql(db, "CREATE TABLE RandomCardInfo (Id TEXT, Grade TEXT)");
    Phase9Endgame.install(db);
    execSql(db, "INSERT INTO account VALUES (1,'alice')");
    execSql(db, "INSERT INTO game_character VALUES (101,1,'HeroA',60,50000)");
    execSql(
        db,
        "INSERT INTO RandomCardInfo VALUES"
            + " ('Card_Inv06','HIGH'),"
            + " ('Card_Excess','LOW'),"
            + " ('Card_Batch_A','RARE'),"
            + " ('Card_Batch_B','RARE'),"
            + " ('Card_Rollback','LOW'),"
            + " ('Card_Race_Lv0','LOW'),"
            + " ('Card_Race_Lv1','HIGH')");
  }

  private static long readPoints(Database db, long ownerCharacterId) throws Exception {
    return scalar(
        db,
        "SELECT coalesce(sum(v),0) FROM p9_traits WHERE owner="
            + ownerCharacterId
            + " AND k='points'");
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      check(rs.next(), "missing row for " + sql);
      return rs.getLong(1);
    }
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }

  private static void rejects(Action action, String msg) {
    try {
      action.run();
    } catch (IllegalArgumentException | IllegalStateException | java.sql.SQLException expected) {
      assertions++;
      return;
    } catch (Exception unexpected) {
      throw new AssertionError("Unexpected exception for " + msg + ": " + unexpected, unexpected);
    }
    throw new AssertionError("Should reject: " + msg);
  }

  private static void deleteRecursive(Path root) throws Exception {
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    }
  }
}
