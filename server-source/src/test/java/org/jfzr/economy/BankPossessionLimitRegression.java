// 【模块职责】隔离验证个人仓库计入发奖持有上限及仓库取出 MaxPossessionLimit 拦截。
// 【上游入口与下游输出】独立临时 SQLite 库调用 RewardInventory 与 BankService，核对限持、回滚与并发守恒。
// 【线程模型与不变量】每组用例独立建库；并发写入串行化于 SQLite 写锁，拒绝时背包、仓库与金币零变更。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更限持统计或取出校验时，同步核对个人仓、共享仓、已装备与并发双请求。

package org.jfzr.economy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.WriteTxn;

public final class BankPossessionLimitRegression {
  private BankPossessionLimitRegression() {}

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("bank-possession-limit-");
    try {
      verifyDepositCountsTowardRewardLimit(tmpDir.resolve("case1_reward_limit.sqlite"));
      verifyWithdrawPossessionLimitAndFallback(tmpDir.resolve("case2_withdraw_limit.sqlite"));
      verifyConcurrentGiveAndPutConservation(tmpDir.resolve("case3_concurrent_give.sqlite"));
      verifyConcurrentTakeAndReplayConservation(tmpDir.resolve("case4_concurrent_take.sqlite"));
      verifySharedBankMoveToEmptySlot(tmpDir.resolve("case5_shared_move_empty.sqlite"));
      verifySharedBankSwapWithPersonalBank(tmpDir.resolve("case6_shared_swap.sqlite"));
      verifySharedBankTakeCountsPersonalBank(tmpDir.resolve("case7_shared_take.sqlite"));
      verifyConcurrentSharedMoveAndMove(tmpDir.resolve("case8a_concurrent_move_move.sqlite"));
      verifyConcurrentSharedMoveAndTake(tmpDir.resolve("case8b_concurrent_move_take.sqlite"));
      verifyConcurrentSharedMoveAndGive(tmpDir.resolve("case8c_concurrent_move_give.sqlite"));
      verifyReversePersonalToSharedSwap(tmpDir.resolve("case9_reverse_swap.sqlite"));
      verifyConcurrentReverseSwapConservation(tmpDir.resolve("case10_concurrent_reverse_swap.sqlite"));
      System.out.println("PASS BankPossessionLimitRegression all checks passed");
    } finally {
      deleteRecursively(tmpDir);
    }
  }

  private static void verifyDepositCountsTowardRewardLimit(Path dbFile) throws Exception {
    try (Database db = openDb(dbFile)) {
      seedBase(db);
      var bank = new BankService(db);
      bank.initialize(101, 0);
      bank.initialize(101, 1);
      bank.initialize(102, 0);

      giveInTxn(db, 101, "LimitedRelic", 1);
      bank.putItem(101, 3, 0, 1, 0, 0, 0);
      // Shared bank and another character's personal bank must not pollute character 101's totalCount.
      exec(
          db,
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count)"
              + " VALUES(1,1,0,0,200,'LimitedRelic',5),(102,0,0,0,200,'LimitedRelic',5)");

      List<String> beforeFull = snapshot(db);
      expectFull(() -> giveInTxn(db, 101, "LimitedRelic", 2), "give(2) with 1 in personal bank");
      require(snapshot(db).equals(beforeFull), "failed give(2) must roll back cleanly");

      giveInTxn(db, 101, "LimitedRelic", 1);
      List<String> atCap = snapshot(db);
      expectFull(() -> giveInTxn(db, 101, "LimitedRelic", 1), "give(1) at cap=2 must throw Full");
      require(snapshot(db).equals(atCap), "failed give(1) at cap must roll back cleanly");

      try (Connection conn = db.open()) {
        long unequippedBag = RewardInventory.count(conn, 101, "LimitedRelic");
        long total = RewardInventory.totalCount(conn, 101, "LimitedRelic");
        require(unequippedBag == 1L, "RewardInventory.count must stay bag-only=1, got " + unequippedBag);
        require(total == 2L, "RewardInventory.totalCount must equal bag+personalBank=2, got " + total);
      }
      System.out.println("  [OK] Case 1: personal bank counts in totalCount while count stays bag-only");
    }
  }

  private static void verifyWithdrawPossessionLimitAndFallback(Path dbFile) throws Exception {
    try (Database db = openDb(dbFile)) {
      seedBase(db);
      var bank = new BankService(db);
      bank.initialize(101, 0);
      bank.initialize(101, 1);

      exec(
          db,
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count)"
              + " VALUES"
              + "(101,0,0,0,201,'UniqueCrest',2),"
              + "(1,1,0,0,201,'UniqueCrest',2),"
              + "(101,0,0,1,0,'FallbackUnique',2),"
              + "(101,0,0,2,203,'UnlimitedGem',5)");

      List<String> beforeBulk = snapshot(db);
      expectIllegalArgument(
          () -> bank.takeItem(101, 0, 0, 0, 2, 3, 0),
          "Withdrawal exceeds max possession limit",
          "direct count=2 withdrawal for limit=1 must be rejected");
      require(snapshot(db).equals(beforeBulk), "rejected bulk withdrawal must not mutate state");

      var firstTake = bank.takeItem(101, 0, 0, 0, 1, 3, 0);
      require(firstTake.bagAfter().count() == 1 && firstTake.bankAfter().stackCount() == 1,
          "first withdrawal within limit=1 must succeed");

      List<String> beforeSecond = snapshot(db);
      expectIllegalArgument(
          () -> bank.takeItem(101, 0, 0, 0, 1, 3, 1),
          "Withdrawal exceeds max possession limit",
          "second personal bank withdrawal exceeding limit=1 must be rejected");
      expectIllegalArgument(
          () -> bank.takeItem(101, 1, 0, 0, 1, 3, 1),
          "Withdrawal exceeds max possession limit",
          "shared bank withdrawal exceeding limit=1 must be rejected");
      require(snapshot(db).equals(beforeSecond), "rejected second withdrawals must not mutate state");

      // Mark existing bag row as equipped and confirm equipped items still count toward withdrawal cap.
      exec(db, "UPDATE character_inventory SET equipped=1 WHERE character_id=101 AND item_id='UniqueCrest'");
      List<String> beforeEquipped = snapshot(db);
      expectIllegalArgument(
          () -> bank.takeItem(101, 0, 0, 0, 1, 3, 2),
          "Withdrawal exceeds max possession limit",
          "equipped item must count toward MaxPossessionLimit on withdrawal");
      require(snapshot(db).equals(beforeEquipped), "rejected equipped-cap withdrawal must not mutate state");

      // Test fallback lookup by Id when item_row_id <= 0 (with inventory_tab_map dropped to bypass row_id tab join).
      exec(db, "DROP TABLE inventory_tab_map");
      List<String> beforeFallback = snapshot(db);
      expectIllegalArgument(
          () -> bank.takeItem(101, 0, 0, 1, 2, 3, 4),
          "Withdrawal exceeds max possession limit",
          "itemRowId<=0 fallback lookup by Id must enforce MaxPossessionLimit");
      require(snapshot(db).equals(beforeFallback), "rejected fallback withdrawal must not mutate state");

      // Unlimited item (MaxPossessionLimit = 0) withdraws freely.
      var unlimited = bank.takeItem(101, 0, 0, 2, 5, 3, 5);
      require(unlimited.bagAfter().count() == 5 && unlimited.bankAfter() == null,
          "unlimited item withdrawal must succeed");
      System.out.println("  [OK] Case 2: personal/shared/equipped/fallback withdrawal limits & unlimited pass");
    }
  }

  private static void verifyConcurrentGiveAndPutConservation(Path dbFile) throws Exception {
    try (Database db = openDb(dbFile)) {
      seedBase(db);
      var bank = new BankService(db);
      bank.initialize(101, 0);
      long goldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=101");

      // Part A: two concurrent RewardInventory.give calls for MaxPossessionLimit=1.
      ExecutorService pool = Executors.newFixedThreadPool(2);
      try {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        Future<String> f1 = pool.submit(() -> runConcurrentGive(db, 101, "UniqueCrest", ready, go));
        Future<String> f2 = pool.submit(() -> runConcurrentGive(db, 101, "UniqueCrest", ready, go));
        ready.await();
        go.countDown();
        List<String> outcomes = List.of(f1.get(), f2.get());
        long okCount = outcomes.stream().filter("OK"::equals).count();
        long fullCount = outcomes.stream().filter("FULL"::equals).count();
        require(okCount == 1 && fullCount == 1, "expected 1 OK + 1 FULL, got " + outcomes);

        long totalAfterGive = totalHeld(db, 101, "UniqueCrest");
        require(totalAfterGive == 1L, "expected total held == 1 after concurrent give, got " + totalAfterGive);

        // Part B: one thread deposits into personal bank while another concurrently calls give.
        CountDownLatch ready2 = new CountDownLatch(2);
        CountDownLatch go2 = new CountDownLatch(1);
        Future<String> putFuture =
            pool.submit(
                () -> {
                  ready2.countDown();
                  go2.await();
                  bank.putItem(101, 3, 0, 1, 0, 0, 0);
                  return "PUT_OK";
                });
        Future<String> giveFuture =
            pool.submit(() -> runConcurrentGive(db, 101, "UniqueCrest", ready2, go2));
        ready2.await();
        go2.countDown();
        require("PUT_OK".equals(putFuture.get()), "deposit thread must succeed");
        require("FULL".equals(giveFuture.get()), "concurrent give during deposit must throw Full");
        long totalAfterPut = totalHeld(db, 101, "UniqueCrest");
        require(totalAfterPut == 1L, "total held must stay <= 1 across put+give, got " + totalAfterPut);
        require(scalar(db, "SELECT gold FROM game_character WHERE id=101") == goldBefore,
            "gold must remain unchanged");
      } finally {
        pool.shutdownNow();
      }
      System.out.println("  [OK] Case 3: concurrent give/give and put/give conserve MaxPossessionLimit <= 1");
    }
  }

  private static void verifyConcurrentTakeAndReplayConservation(Path dbFile) throws Exception {
    try (Database db = openDb(dbFile)) {
      seedBase(db);
      var bank = new BankService(db);
      bank.initialize(101, 0);
      exec(
          db,
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count)"
              + " VALUES(101,0,0,0,201,'UniqueCrest',2)");
      long goldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=101");

      ExecutorService pool = Executors.newFixedThreadPool(2);
      try {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        Future<String> t1 = pool.submit(() -> runConcurrentTake(bank, 101, 0, ready, go));
        Future<String> t2 = pool.submit(() -> runConcurrentTake(bank, 101, 1, ready, go));
        ready.await();
        go.countDown();
        List<String> outcomes = List.of(t1.get(), t2.get());
        long okCount = outcomes.stream().filter("OK"::equals).count();
        long limitCount = outcomes.stream().filter("LIMIT"::equals).count();
        require(okCount == 1 && limitCount == 1, "expected 1 OK + 1 LIMIT, got " + outcomes);
      } finally {
        pool.shutdownNow();
      }

      long bagHeld = scalar(db,
          "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=101 AND item_id='UniqueCrest'");
      long bankHeld = scalar(db,
          "SELECT COALESCE(SUM(stack_count),0) FROM p8_bank_item WHERE owner_id=101 AND category=0 AND item_id='UniqueCrest'");
      require(bagHeld == 1L && bankHeld == 1L && bagHeld + bankHeld == 2L,
          "conservation failed: bag=" + bagHeld + ", bank=" + bankHeld);

      // Replay both the rejected slot and the already-succeeded slot: both must stably reject without mutating state.
      List<String> stableState = snapshot(db);
      expectIllegalArgument(
          () -> bank.takeItem(101, 0, 0, 0, 1, 3, 0),
          "Withdrawal exceeds max possession limit",
          "replayed withdrawal into slot 0 must reject");
      expectIllegalArgument(
          () -> bank.takeItem(101, 0, 0, 0, 1, 3, 1),
          "Withdrawal exceeds max possession limit",
          "replayed withdrawal into slot 1 must reject");
      require(snapshot(db).equals(stableState), "replayed withdrawals must not mutate bag/bank/gold");
      require(scalar(db, "SELECT gold FROM game_character WHERE id=101") == goldBefore,
          "gold must remain unchanged after concurrent take and replays");
      System.out.println("  [OK] Case 4: concurrent takeItem & replay conserve total=2 and bag<=1");
    }
  }

  private static void verifySharedBankMoveToEmptySlot(Path dbFile) throws Exception {
    try (Database db = openDb(dbFile)) {
      seedBase(db);
      var bank = new BankService(db);
      bank.initialize(101, 0);
      bank.initialize(101, 1);
      bank.initialize(102, 0);

      giveInTxn(db, 101, "LimitedRelic", 1);
      exec(
          db,
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count)"
              + " VALUES"
              + "(1,1,0,0,200,'LimitedRelic',2),"
              + "(1,1,0,1,0,'FallbackUnique',2),"
              + "(1,1,0,2,203,'UnlimitedGem',5)");

      List<String> beforeFullMove = snapshot(db);
      expectIllegalArgument(
          () -> bank.moveItem(101, 1, 0, 0, 2, 0, 0, 0),
          "Bank move exceeds max possession limit",
          "full shared->personal move exceeding bag+personal limit=2 must reject");
      require(snapshot(db).equals(beforeFullMove), "rejected full shared move must not mutate");

      var partialOk = bank.moveItem(101, 1, 0, 0, 1, 0, 0, 0);
      require(partialOk.fromAfter().stackCount() == 1 && partialOk.toAfter().stackCount() == 1,
          "partial shared->personal move within limit=2 must succeed");

      List<String> atCap = snapshot(db);
      expectIllegalArgument(
          () -> bank.moveItem(101, 1, 0, 0, 1, 0, 0, 1),
          "Bank move exceeds max possession limit",
          "shared->personal move at bag+personal cap=2 must reject");
      require(snapshot(db).equals(atCap), "rejected move at cap must not mutate");

      // Fallback lookup by Id when item_row_id <= 0.
      List<String> beforeFallback = snapshot(db);
      expectIllegalArgument(
          () -> bank.moveItem(101, 1, 0, 1, 2, 0, 0, 2),
          "Bank move exceeds max possession limit",
          "itemRowId<=0 fallback move exceeding limit=1 must reject");
      require(snapshot(db).equals(beforeFallback), "rejected fallback move must not mutate");
      var fbOk = bank.moveItem(101, 1, 0, 1, 1, 0, 0, 2);
      require(fbOk.toAfter().stackCount() == 1, "fallback partial move=1 must succeed");
      expectIllegalArgument(
          () -> bank.moveItem(101, 1, 0, 1, 1, 0, 0, 3),
          "Bank move exceeds max possession limit",
          "second fallback move exceeding limit=1 must reject");

      var unlimited = bank.moveItem(101, 1, 0, 2, 5, 0, 0, 4);
      require(unlimited.toAfter().stackCount() == 5, "unlimited shared move must succeed");
      var altMove = bank.moveItem(102, 1, 0, 0, 1, 0, 0, 0);
      require(altMove.toAfter().stackCount() == 1, "alt character shared move must succeed");
      System.out.println("  [OK] Case 5: shared->personal empty slot move, fallback & alt flow pass");
    }
  }

  private static void verifySharedBankSwapWithPersonalBank(Path dbFile) throws Exception {
    try (Database db = openDb(dbFile)) {
      seedBase(db);
      var bank = new BankService(db);
      bank.initialize(101, 0);
      bank.initialize(101, 1);
      bank.initialize(102, 0);

      giveInTxn(db, 101, "LimitedRelic", 1);
      exec(
          db,
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,"
              + "enhance_level,grade,durability,option_choice) VALUES"
              + "(101,0,0,0,200,'LimitedRelic',1,0,'EPIC',100,''),"
              + "(101,0,0,1,203,'UnlimitedGem',1,0,'RARE',100,''),"
              + "(101,0,0,2,201,'UniqueCrest',1,3,'LEGEND',80,'OPT_A'),"
              + "(102,0,0,0,200,'LimitedRelic',2,0,'EPIC',100,''),"
              + "(1,1,0,0,200,'LimitedRelic',1,0,'EPIC',100,''),"
              + "(1,1,0,1,201,'UniqueCrest',1,5,'MYTHIC',95,'OPT_B'),"
              + "(1,1,0,2,201,'UniqueCrest',2,0,'EPIC',100,'')");

      // Different-item swap at cap=2 must reject.
      List<String> beforeDiffSwap = snapshot(db);
      expectIllegalArgument(
          () -> bank.moveItem(101, 1, 0, 0, 1, 0, 0, 1),
          "Bank move exceeds max possession limit",
          "different-item swap exceeding cap=2 must reject");
      require(snapshot(db).equals(beforeDiffSwap), "rejected different-item swap must not mutate");

      // Same-item equal swap (1 - 1 + 1 <= 1) must succeed and preserve attributes.
      var equalSwap = bank.moveItem(101, 1, 0, 1, 1, 0, 0, 2);
      require(equalSwap.toAfter().enhanceLevel() == 5
              && "MYTHIC".equals(equalSwap.toAfter().grade())
              && "OPT_B".equals(equalSwap.toAfter().optionChoice()),
          "equal swap must preserve incoming attributes in personal bank");
      require(equalSwap.fromAfter().enhanceLevel() == 3
              && "LEGEND".equals(equalSwap.fromAfter().grade())
              && "OPT_A".equals(equalSwap.fromAfter().optionChoice()),
          "equal swap must preserve outgoing attributes in shared bank");

      // Same-item reducing swap (2 - 2 + 1 = 1 <= 2) must succeed.
      var reduceSwap = bank.moveItem(102, 1, 0, 0, 1, 0, 0, 0);
      require(reduceSwap.toAfter().stackCount() == 1 && reduceSwap.fromAfter().stackCount() == 2,
          "reducing same-item swap must succeed");

      // Same-item increasing swap (1 - 1 + 2 = 2 > 1) and partial swap must reject.
      List<String> beforeBadSwaps = snapshot(db);
      expectIllegalArgument(
          () -> bank.moveItem(101, 1, 0, 2, 2, 0, 0, 2),
          "Bank move exceeds max possession limit",
          "increasing same-item swap exceeding limit=1 must reject");
      expectIllegalArgument(
          () -> bank.moveItem(101, 1, 0, 2, 1, 0, 0, 2),
          "Partial swap unsupported",
          "partial swap must reject before possession deduction");
      require(snapshot(db).equals(beforeBadSwaps), "rejected swaps must not mutate state");
      System.out.println("  [OK] Case 6: shared<->personal swaps (diff/equal/reduce/increase/partial) pass");
    }
  }

  private static void verifySharedBankTakeCountsPersonalBank(Path dbFile) throws Exception {
    try (Database db = openDb(dbFile)) {
      seedBase(db);
      var bank = new BankService(db);
      bank.initialize(101, 0);
      bank.initialize(101, 1);
      bank.initialize(102, 0);

      exec(
          db,
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count)"
              + " VALUES"
              + "(101,0,0,0,200,'LimitedRelic',2),"
              + "(101,0,0,1,201,'UniqueCrest',1),"
              + "(102,0,0,0,200,'LimitedRelic',1),"
              + "(1,1,0,0,200,'LimitedRelic',2),"
              + "(1,1,0,1,201,'UniqueCrest',1)");

      // Character 101 has empty bag but personal bank is full (2/2): shared take must reject.
      List<String> beforeFullTake = snapshot(db);
      expectIllegalArgument(
          () -> bank.takeItem(101, 1, 0, 0, 1, 3, 0),
          "Withdrawal exceeds max possession limit",
          "shared bank take must count personal bank even when bag is empty");
      require(snapshot(db).equals(beforeFullTake), "rejected shared take must not mutate");

      // Personal bank retrieval to empty bag still succeeds (does not increase bag + personal).
      var personalTake = bank.takeItem(101, 0, 0, 1, 1, 3, 0);
      require(personalTake.bagAfter().count() == 1 && personalTake.bankAfter() == null,
          "personal bank retrieval to bag must remain allowed");

      // Character 102 has 1/2 in personal bank: partial shared take(1) succeeds, second rejects.
      var altPartial = bank.takeItem(102, 1, 0, 0, 1, 3, 0);
      require(altPartial.bagAfter().count() == 1, "shared take bringing total to 2/2 must succeed");
      List<String> altAtCap = snapshot(db);
      expectIllegalArgument(
          () -> bank.takeItem(102, 1, 0, 0, 1, 3, 1),
          "Withdrawal exceeds max possession limit",
          "second shared take exceeding bag(1)+personal(1) limit=2 must reject");
      require(snapshot(db).equals(altAtCap), "rejected second shared take must not mutate");

      // Character 102 has 0 UniqueCrest: shared take succeeds.
      var altCrest = bank.takeItem(102, 1, 0, 1, 1, 3, 2);
      require(altCrest.bagAfter().count() == 1, "alt take of UniqueCrest from shared bank must succeed");
      System.out.println("  [OK] Case 7: shared bank takeItem counts personal bank & keeps personal retrieval");
    }
  }

  private static void verifyConcurrentSharedMoveAndMove(Path dbFile) throws Exception {
    try (Database db = openDb(dbFile)) {
      seedBase(db);
      var bank = new BankService(db);
      bank.initialize(101, 0);
      bank.initialize(101, 1);
      exec(
          db,
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count)"
              + " VALUES(1,1,0,0,201,'UniqueCrest',1),(1,1,0,1,201,'UniqueCrest',1)");

      List<String> outcomes =
          runTwoConcurrent(
              (ready, go) -> runConcurrentSharedMove(bank, 101, 0, 0, ready, go),
              (ready, go) -> runConcurrentSharedMove(bank, 101, 1, 1, ready, go));
      require(countOutcome(outcomes, "OK") == 1 && countOutcome(outcomes, "LIMIT") == 1,
          "expected 1 OK + 1 LIMIT for move+move, got " + outcomes);
      require(totalHeld(db, 101, "UniqueCrest") == 1L, "move+move must conserve totalHeld == 1");

      List<String> stable = snapshot(db);
      int remainingSlot = scalar(db,
          "SELECT slot FROM p8_bank_item WHERE owner_id=1 AND category=1 AND item_id='UniqueCrest'")
          == 0L ? 0 : 1;
      expectIllegalArgument(
          () -> bank.moveItem(101, 1, 0, remainingSlot, 1, 0, 0, 2),
          "Bank move exceeds max possession limit",
          "replayed shared move must reject");
      require(snapshot(db).equals(stable), "replayed shared move must not mutate state");
      System.out.println("  [OK] Case 8a: concurrent shared moveItem + moveItem conserves limit <= 1");
    }
  }

  private static void verifyConcurrentSharedMoveAndTake(Path dbFile) throws Exception {
    try (Database db = openDb(dbFile)) {
      seedBase(db);
      var bank = new BankService(db);
      bank.initialize(101, 0);
      bank.initialize(101, 1);
      exec(
          db,
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count)"
              + " VALUES(1,1,0,0,201,'UniqueCrest',1),(1,1,0,1,201,'UniqueCrest',1)");

      List<String> outcomes =
          runTwoConcurrent(
              (ready, go) -> runConcurrentSharedMove(bank, 101, 0, 0, ready, go),
              (ready, go) -> runConcurrentSharedTake(bank, 101, 1, 0, ready, go));
      require(countOutcome(outcomes, "OK") == 1 && countOutcome(outcomes, "LIMIT") == 1,
          "expected 1 OK + 1 LIMIT for move+take, got " + outcomes);
      require(totalHeld(db, 101, "UniqueCrest") == 1L, "move+take must conserve totalHeld == 1");

      List<String> stable = snapshot(db);
      int remainingSlot = (int) scalar(db,
          "SELECT slot FROM p8_bank_item WHERE owner_id=1 AND category=1 AND item_id='UniqueCrest'");
      expectIllegalArgument(
          () -> bank.takeItem(101, 1, 0, remainingSlot, 1, 3, 1),
          "Withdrawal exceeds max possession limit",
          "replayed shared take after move+take must reject");
      require(snapshot(db).equals(stable), "replayed shared take must not mutate state");
      System.out.println("  [OK] Case 8b: concurrent shared moveItem + takeItem conserves limit <= 1");
    }
  }

  private static void verifyConcurrentSharedMoveAndGive(Path dbFile) throws Exception {
    try (Database db = openDb(dbFile)) {
      seedBase(db);
      var bank = new BankService(db);
      bank.initialize(101, 0);
      bank.initialize(101, 1);
      long goldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=101");
      exec(
          db,
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count)"
              + " VALUES(1,1,0,0,201,'UniqueCrest',1)");

      List<String> outcomes =
          runTwoConcurrent(
              (ready, go) -> runConcurrentSharedMove(bank, 101, 0, 0, ready, go),
              (ready, go) -> runConcurrentGive(db, 101, "UniqueCrest", ready, go));
      long ok = countOutcome(outcomes, "OK");
      long rejected = countOutcome(outcomes, "LIMIT") + countOutcome(outcomes, "FULL");
      require(ok == 1 && rejected == 1, "expected 1 OK + 1 rejected for move+give, got " + outcomes);
      require(totalHeld(db, 101, "UniqueCrest") == 1L, "move+give must conserve totalHeld == 1");
      require(scalar(db, "SELECT gold FROM game_character WHERE id=101") == goldBefore,
          "gold must remain unchanged after concurrent move+give");
      System.out.println("  [OK] Case 8c: concurrent shared moveItem + RewardInventory.give conserves limit <= 1");
    }
  }

  static void verifyReversePersonalToSharedSwap(Path dbFile) throws Exception {
    try (Database db = openDb(dbFile)) {
      seedBase(db);
      var bank = new BankService(db);
      bank.initialize(101, 0);
      bank.initialize(101, 1);
      bank.initialize(102, 0);

      giveInTxn(db, 101, "LimitedRelic", 1);
      exec(
          db,
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,"
              + "enhance_level,grade,durability,option_choice) VALUES"
              + "(101,0,0,0,200,'LimitedRelic',1,0,'EPIC',100,''),"
              + "(101,0,0,1,203,'UnlimitedGem',2,0,'RARE',100,''),"
              + "(101,0,0,2,201,'UniqueCrest',1,3,'LEGEND',80,'OPT_A'),"
              + "(102,0,0,0,200,'LimitedRelic',2,0,'EPIC',100,''),"
              + "(1,1,0,0,200,'LimitedRelic',1,0,'EPIC',100,''),"
              + "(1,1,0,1,201,'UniqueCrest',1,5,'MYTHIC',95,'OPT_B'),"
              + "(1,1,0,2,201,'UniqueCrest',2,0,'EPIC',100,'')");

      // Reverse different-item swap (0->1) at cap=2 must reject cleanly.
      List<String> beforeDiff = snapshot(db);
      expectIllegalArgument(
          () -> bank.moveItem(101, 0, 0, 1, 2, 1, 0, 0),
          "Bank move exceeds max possession limit",
          "reverse different-item swap exceeding cap=2 must reject");
      // Reverse partial swap (0->1) must reject before possession deduction.
      expectIllegalArgument(
          () -> bank.moveItem(101, 0, 0, 1, 1, 1, 0, 0),
          "Partial swap unsupported",
          "reverse partial swap must reject");
      require(snapshot(db).equals(beforeDiff), "rejected reverse swaps must not mutate state");

      // Reverse same-item equal swap (1 - 1 + 1 <= 1) must succeed and preserve attributes.
      var equalSwap = bank.moveItem(101, 0, 0, 2, 1, 1, 0, 1);
      require(
          equalSwap.fromAfter().enhanceLevel() == 5
              && "MYTHIC".equals(equalSwap.fromAfter().grade())
              && "OPT_B".equals(equalSwap.fromAfter().optionChoice()),
          "reverse equal swap must preserve incoming attributes in personal bank");
      require(
          equalSwap.toAfter().enhanceLevel() == 3
              && "LEGEND".equals(equalSwap.toAfter().grade())
              && "OPT_A".equals(equalSwap.toAfter().optionChoice()),
          "reverse equal swap must preserve outgoing attributes in shared bank");

      // Reverse same-item reducing swap (2 - 2 + 1 = 1 <= 2) must succeed.
      var reduceSwap = bank.moveItem(102, 0, 0, 0, 2, 1, 0, 0);
      require(
          reduceSwap.fromAfter().stackCount() == 1 && reduceSwap.toAfter().stackCount() == 2,
          "reverse reducing same-item swap must succeed");

      // Reverse same-item increasing swap (1 - 1 + 2 = 2 > 1) must reject.
      List<String> beforeInc = snapshot(db);
      expectIllegalArgument(
          () -> bank.moveItem(101, 0, 0, 2, 1, 1, 0, 2),
          "Bank move exceeds max possession limit",
          "reverse increasing same-item swap exceeding limit=1 must reject");
      require(snapshot(db).equals(beforeInc), "rejected reverse increasing swap must not mutate");
      System.out.println("  [OK] Case 9: reverse personal->shared swaps (diff/partial/equal/reduce/increase) pass");
    }
  }

  static void verifyConcurrentReverseSwapConservation(Path dbFile) throws Exception {
    try (Database db = openDb(dbFile)) {
      seedBase(db);
      var bank = new BankService(db);
      bank.initialize(101, 0);
      bank.initialize(101, 1);
      exec(
          db,
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count)"
              + " VALUES"
              + "(101,0,0,0,203,'UnlimitedGem',1),(101,0,0,1,203,'UnlimitedGem',1),"
              + "(1,1,0,0,201,'UniqueCrest',1),(1,1,0,1,201,'UniqueCrest',1)");

      List<String> outcomes =
          runTwoConcurrent(
              (ready, go) -> runConcurrentReverseSwap(bank, 101, 0, 0, ready, go),
              (ready, go) -> runConcurrentReverseSwap(bank, 101, 1, 1, ready, go));
      require(
          countOutcome(outcomes, "OK") == 1 && countOutcome(outcomes, "LIMIT") == 1,
          "expected 1 OK + 1 LIMIT for concurrent reverse swap, got " + outcomes);
      require(
          totalHeld(db, 101, "UniqueCrest") == 1L,
          "concurrent reverse swap must conserve totalHeld == 1");
      long sharedCrest = scalar(db,
          "SELECT COALESCE(SUM(stack_count),0) FROM p8_bank_item WHERE owner_id=1 AND category=1 AND item_id='UniqueCrest'");
      require(sharedCrest == 1L, "concurrent reverse swap must leave 1 UniqueCrest in shared bank");
      System.out.println("  [OK] Case 10: concurrent reverse personal->shared swap conserves limit <= 1");
    }
  }

  private static String runConcurrentReverseSwap(
      BankService bank, long charId, int fromSlot, int toSlot,
      CountDownLatch ready, CountDownLatch go) throws Exception {
    ready.countDown();
    go.await();
    try {
      bank.moveItem(charId, 0, 0, fromSlot, 1, 1, 0, toSlot);
      return "OK";
    } catch (IllegalArgumentException ex) {
      if ("Bank move exceeds max possession limit".equals(ex.getMessage())) {
        return "LIMIT";
      }
      throw ex;
    }
  }

  @FunctionalInterface
  private interface ConcurrentTask {
    String run(CountDownLatch ready, CountDownLatch go) throws Exception;
  }

  private static List<String> runTwoConcurrent(ConcurrentTask task1, ConcurrentTask task2)
      throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      CountDownLatch ready = new CountDownLatch(2);
      CountDownLatch go = new CountDownLatch(1);
      Future<String> f1 = pool.submit(() -> task1.run(ready, go));
      Future<String> f2 = pool.submit(() -> task2.run(ready, go));
      ready.await();
      go.countDown();
      return List.of(f1.get(), f2.get());
    } finally {
      pool.shutdownNow();
    }
  }

  private static long countOutcome(List<String> outcomes, String target) {
    return outcomes.stream().filter(target::equals).count();
  }

  private static String runConcurrentSharedMove(
      BankService bank, long charId, int fromSlot, int toSlot,
      CountDownLatch ready, CountDownLatch go) throws Exception {
    ready.countDown();
    go.await();
    try {
      bank.moveItem(charId, 1, 0, fromSlot, 1, 0, 0, toSlot);
      return "OK";
    } catch (IllegalArgumentException ex) {
      if ("Bank move exceeds max possession limit".equals(ex.getMessage())) {
        return "LIMIT";
      }
      throw ex;
    }
  }

  private static String runConcurrentSharedTake(
      BankService bank, long charId, int fromSlot, int toSlot,
      CountDownLatch ready, CountDownLatch go) throws Exception {
    ready.countDown();
    go.await();
    try {
      bank.takeItem(charId, 1, 0, fromSlot, 1, 3, toSlot);
      return "OK";
    } catch (IllegalArgumentException ex) {
      if ("Withdrawal exceeds max possession limit".equals(ex.getMessage())) {
        return "LIMIT";
      }
      throw ex;
    }
  }

  private static String runConcurrentGive(
      Database db, long charId, String itemId, CountDownLatch ready, CountDownLatch go)
      throws Exception {
    ready.countDown();
    go.await();
    try {
      giveInTxn(db, charId, itemId, 1);
      return "OK";
    } catch (RewardInventory.Full full) {
      return "FULL";
    }
  }

  private static String runConcurrentTake(
      BankService bank, long charId, int toSlot, CountDownLatch ready, CountDownLatch go)
      throws Exception {
    ready.countDown();
    go.await();
    try {
      bank.takeItem(charId, 0, 0, 0, 1, 3, toSlot);
      return "OK";
    } catch (IllegalArgumentException ex) {
      if ("Withdrawal exceeds max possession limit".equals(ex.getMessage())) {
        return "LIMIT";
      }
      throw ex;
    }
  }

  private static void giveInTxn(Database db, long charId, String itemId, int quantity)
      throws Exception {
    try (Connection conn = db.open();
        var tx = WriteTxn.withFiveSecondWait(conn)) {
      RewardInventory.give(conn, charId, itemId, quantity);
      tx.commit();
    }
  }

  private static Database openDb(Path dbFile) {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "false");
    return new Database(dbFile.toString(), SoloBalance.from(props));
  }

  private static void seedBase(Database db) throws Exception {
    db.applySchema();
    exec(
        db,
        """
        CREATE TABLE IF NOT EXISTS character_inventory(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER NOT NULL,
            slot_key INTEGER NOT NULL DEFAULT 0,
            slot_index INTEGER NOT NULL DEFAULT 0,
            item_serial INTEGER NOT NULL DEFAULT 0,
            item_serial_hi INTEGER NOT NULL DEFAULT 0,
            item_row_id INTEGER NOT NULL,
            item_id TEXT NOT NULL,
            tab INTEGER NOT NULL DEFAULT 0,
            stack_count INTEGER NOT NULL DEFAULT 1,
            equipped INTEGER NOT NULL DEFAULT 0,
            enhance_level INTEGER NOT NULL DEFAULT 0,
            grade TEXT NOT NULL DEFAULT '',
            durability REAL NOT NULL DEFAULT 0,
            option_choice TEXT NOT NULL DEFAULT ''
        )
        """,
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,MaxStackCount INTEGER,"
            + "MaxPossessionLimit INTEGER,Grade TEXT,InventoryTab TEXT,BindType TEXT,"
            + "EquipInfo_MaxDurability REAL)",
        "CREATE TABLE inventory_tab_map(tab_value INTEGER PRIMARY KEY,scope TEXT NOT NULL,code TEXT NOT NULL)",
        "CREATE TABLE character_inventory_expansion("
            + "character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE InventoryExtendLevelInfo("
            + "ExpandLevel INTEGER,SlotSize INTEGER,CashInventoryNumber INTEGER,src_file TEXT)",
        "INSERT INTO InventoryExtendLevelInfo(ExpandLevel,SlotSize,CashInventoryNumber,src_file)"
            + " VALUES(1,24,0,'GeneralInfo_CN.xml')",
        "INSERT INTO account(id,login,password_hash) VALUES(1,'limit_tester','')",
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES"
            + "(101,1,0,'HeroA',1,10,12345),"
            + "(102,1,1,'HeroB',1,10,5000)",
        "INSERT INTO inventory_tab_map(tab_value,scope,code) VALUES(3,'ROLE','MATERIAL_TAB')",
        "INSERT INTO ItemInfo(row_id,Id,MaxStackCount,MaxPossessionLimit,Grade,InventoryTab,BindType,EquipInfo_MaxDurability) VALUES"
            + "(200,'LimitedRelic',5,2,'EPIC','MATERIAL_TAB','NONE',100),"
            + "(201,'UniqueCrest',5,1,'EPIC','MATERIAL_TAB','NONE',100),"
            + "(202,'FallbackUnique',5,1,'EPIC','MATERIAL_TAB','NONE',100),"
            + "(203,'UnlimitedGem',99,0,'RARE','MATERIAL_TAB','NONE',100)");
  }

  private static long totalHeld(Database db, long charId, String itemId) throws Exception {
    long bag = scalar(db,
        "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=" + charId
            + " AND item_id='" + itemId + "'");
    long bank = scalar(db,
        "SELECT COALESCE(SUM(stack_count),0) FROM p8_bank_item WHERE owner_id=" + charId
            + " AND category=0 AND item_id='" + itemId + "'");
    return Math.addExact(bag, bank);
  }

  private static void exec(Database db, String... statements) throws Exception {
    try (Connection conn = db.open();
        var st = conn.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        var st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      require(rs.next(), "missing scalar row for: " + sql);
      return rs.getLong(1);
    }
  }

  private static List<String> snapshot(Database db) throws Exception {
    var rowsOut = new ArrayList<String>();
    try (Connection conn = db.open();
        var st = conn.createStatement()) {
      for (String table : List.of("p8_bank_item", "character_inventory", "game_character")) {
        try (var rs = st.executeQuery("SELECT * FROM " + table + " ORDER BY rowid")) {
          int cols = rs.getMetaData().getColumnCount();
          while (rs.next()) {
            var line = new StringBuilder(table).append(':');
            for (int i = 1; i <= cols; i++) {
              line.append(rs.getString(i)).append('|');
            }
            rowsOut.add(line.toString());
          }
        }
      }
    }
    return rowsOut;
  }

  @FunctionalInterface
  private interface ThrowingCall {
    void run() throws Exception;
  }

  private static void expectFull(ThrowingCall call, String reason) throws Exception {
    try {
      call.run();
      throw new AssertionError("Expected RewardInventory.Full: " + reason);
    } catch (RewardInventory.Full expected) {
      // Expected rejection.
    }
  }

  private static void expectIllegalArgument(ThrowingCall call, String expectedMsg, String reason)
      throws Exception {
    try {
      call.run();
      throw new AssertionError("Expected IllegalArgumentException: " + reason);
    } catch (IllegalArgumentException ex) {
      require(
          expectedMsg.equals(ex.getMessage()),
          reason + " (unexpected message: " + ex.getMessage() + ")");
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
        }
      });
    }
  }
}
