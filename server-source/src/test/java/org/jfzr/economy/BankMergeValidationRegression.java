// 【模块职责】用隔离 SQLite 库验证银行存取合并的属性校验、堆叠上限与部分存入保底拦截。
// 【上游入口与下游输出】直接调用 BankService.putItem 与 takeItem，核对成功合并、非法拒绝与事务回滚快照。
// 【线程模型与不变量】每次运行使用独立临时库；任何非法合并或保底拒绝不得改变背包与仓库前后快照。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改银行合并或保底逻辑后，同时核对缺表 fail-closed、超上限与部分存入场景。

package org.jfzr.economy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;

public final class BankMergeValidationRegression {
  private static final long PLAYER = 71L;
  private static final int CATEGORY = 0;
  private static final int TAB = 3;

  private BankMergeValidationRegression() {}

  public static void main(String[] args) throws Exception {
    require(args.length == 1, "Supply a new isolated work directory");
    Path work = Files.createDirectories(Path.of(args[0]).toAbsolutePath().normalize());
    verifyMergeAndCapRules(work.resolve("bank-merge-validation.sqlite"));
    verifyFailClosedWithoutItemInfo(work.resolve("bank-merge-no-catalog.sqlite"));
    verifyPartialDepositPityGuard(work.resolve("bank-merge-pity.sqlite"));
    verifyWithdrawExpireTimeGuard(work.resolve("bank-merge-expire.sqlite"));
    verifyReverseCrossBankSwapPossessionGuard(work.resolve("bank-reverse-swap-limit.sqlite"));
    System.out.println(
        "BANK_MERGE_VALIDATION PASS enhanced_merge=rejected non_stackable=rejected "
            + "attr_mismatch=rejected stack_cap=enforced fail_closed=enforced partial_pity=rejected "
            + "timed_withdraw_merge=rejected reverse_swap_limit=enforced");
  }

  private static void verifyMergeAndCapRules(Path dbPath) throws Exception {
    require(Files.notExists(dbPath), "isolated database already exists");
    try (var db = new Database(dbPath.toString())) {
      seedBaseTables(db, true);
      var bank = new BankService(db);
      bank.initialize(PLAYER, CATEGORY);
      seedMergeFixtures(db);

      // 1. +0 plain weapon withdrawn onto +15 weapon in bag must be rejected
      expectRejectedUnchanged(
          db,
          "withdraw +0 onto +15 weapon",
          () -> bank.takeItem(PLAYER, CATEGORY, 0, 0, 1, TAB, 0));

      // 2. Non-stackable equipment (MaxStackCount=1) merge must be rejected on both deposit and withdraw
      expectRejectedUnchanged(
          db,
          "deposit merge non-stackable equipment",
          () -> bank.putItem(PLAYER, TAB, 1, 1, CATEGORY, 0, 0));
      expectRejectedUnchanged(
          db,
          "withdraw merge non-stackable equipment",
          () -> bank.takeItem(PLAYER, CATEGORY, 0, 0, 1, TAB, 1));

      // 3. Stackable item with differing option_choice / grade / durability / item_row_id must be rejected
      verifyAttributeMismatchRejections(db, bank);

      // 4. Stackable consumable (MaxStackCount=10) within cap succeeds; exceeding cap is rejected
      verifyConsumableStackCap(db, bank);

      // 5. Stackable item with item_row_id=0 resolves MaxStackCount via ItemInfo.Id fallback
      verifyZeroRowIdStackMerge(db, bank);
    }
  }

  private static void verifyAttributeMismatchRejections(Database db, BankService bank)
      throws Exception {
    // Bank slot 1: row_id=2001, 'Potion', stack=2, enh=0, grade='COMMON', dur=0.0, opt='optA'
    // Bag slot 2: different option_choice ('optB')
    expectRejectedUnchanged(
        db, "deposit option_choice mismatch", () -> bank.putItem(PLAYER, TAB, 2, 1, CATEGORY, 0, 1));
    expectRejectedUnchanged(
        db, "withdraw option_choice mismatch", () -> bank.takeItem(PLAYER, CATEGORY, 0, 1, 1, TAB, 2));

    // Bag slot 3: different grade ('RARE')
    expectRejectedUnchanged(
        db, "deposit grade mismatch", () -> bank.putItem(PLAYER, TAB, 3, 1, CATEGORY, 0, 1));
    expectRejectedUnchanged(
        db, "withdraw grade mismatch", () -> bank.takeItem(PLAYER, CATEGORY, 0, 1, 1, TAB, 3));

    // Bag slot 4: different durability (50.0 vs 0.0)
    expectRejectedUnchanged(
        db, "deposit durability mismatch", () -> bank.putItem(PLAYER, TAB, 4, 1, CATEGORY, 0, 1));
    expectRejectedUnchanged(
        db, "withdraw durability mismatch", () -> bank.takeItem(PLAYER, CATEGORY, 0, 1, 1, TAB, 4));

    // Bag slot 5: different item_row_id (2002 vs 2001) with same item_id
    expectRejectedUnchanged(
        db, "deposit item_row_id mismatch", () -> bank.putItem(PLAYER, TAB, 5, 1, CATEGORY, 0, 1));
    expectRejectedUnchanged(
        db, "withdraw item_row_id mismatch", () -> bank.takeItem(PLAYER, CATEGORY, 0, 1, 1, TAB, 5));
  }

  private static void verifyConsumableStackCap(Database db, BankService bank) throws Exception {
    // Bank slot 2: row_id=2001, 'Potion', stack=4, enh=0, grade='COMMON', dur=0.0, opt=''
    // Bag slot 6: row_id=2001, 'Potion', stack=8, enh=0, grade='COMMON', dur=0.0, opt=''
    // MaxStackCount = 10
    var depOk = bank.putItem(PLAYER, TAB, 6, 3, CATEGORY, 0, 2);
    require(depOk.bankAfter().stackCount() == 7 && depOk.bagAfter().count() == 5,
        "consumable deposit merge within cap failed");

    // 7 + 4 = 11 > 10 must be rejected
    expectRejectedUnchanged(
        db,
        "deposit exceeding MaxStackCount",
        () -> bank.putItem(PLAYER, TAB, 6, 4, CATEGORY, 0, 2));

    // Withdraw 5 onto bag slot 6 (5 + 5 = 10 <= 10) succeeds
    var wdOk = bank.takeItem(PLAYER, CATEGORY, 0, 2, 5, TAB, 6);
    require(wdOk.bagAfter().count() == 10 && wdOk.bankAfter().stackCount() == 2,
        "consumable withdraw merge within cap failed");

    // Withdraw 1 more onto full bag slot 6 (10 + 1 = 11 > 10) must be rejected
    expectRejectedUnchanged(
        db,
        "withdraw exceeding MaxStackCount",
        () -> bank.takeItem(PLAYER, CATEGORY, 0, 2, 1, TAB, 6));
  }

  private static void verifyZeroRowIdStackMerge(Database db, BankService bank) throws Exception {
    executeSql(
        db,
        """
        INSERT INTO character_inventory(id,character_id,item_row_id,item_id,tab,slot_index,stack_count,equipped,enhance_level,grade,durability,option_choice)
        VALUES(20,71,0,'Potion',3,7,8,0,0,'COMMON',0.0,'');
        INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,enhance_level,grade,durability,option_choice)
        VALUES(71,0,0,5,0,'Potion',4,0,'COMMON',0.0,'');
        """);
    // 4 + 3 = 7 <= 10 succeeds (proves MaxStackCount=10 resolved via Id fallback instead of 1)
    var depOk = bank.putItem(PLAYER, TAB, 7, 3, CATEGORY, 0, 5);
    require(
        depOk.bankAfter().stackCount() == 7 && depOk.bagAfter().count() == 5,
        "zero-row-id deposit merge within cap failed");
    // 7 + 4 = 11 > 10 must be rejected
    expectRejectedUnchanged(
        db,
        "zero-row-id deposit exceeding MaxStackCount",
        () -> bank.putItem(PLAYER, TAB, 7, 4, CATEGORY, 0, 5));
    // Withdraw 5 onto bag slot 7 (5 + 5 = 10 <= 10) succeeds
    var wdOk = bank.takeItem(PLAYER, CATEGORY, 0, 5, 5, TAB, 7);
    require(
        wdOk.bagAfter().count() == 10 && wdOk.bankAfter().stackCount() == 2,
        "zero-row-id withdraw merge within cap failed");
    // Withdraw 1 more (10 + 1 = 11 > 10) must be rejected
    expectRejectedUnchanged(
        db,
        "zero-row-id withdraw exceeding MaxStackCount",
        () -> bank.takeItem(PLAYER, CATEGORY, 0, 5, 1, TAB, 7));
  }

  private static void verifyFailClosedWithoutItemInfo(Path dbPath) throws Exception {
    require(Files.notExists(dbPath), "isolated no-catalog database already exists");
    try (var db = new Database(dbPath.toString())) {
      seedBaseTables(db, false);
      var bank = new BankService(db);
      bank.initialize(PLAYER, CATEGORY);
      executeSql(
          db,
          """
          INSERT INTO character_inventory(id,character_id,item_row_id,item_id,tab,slot_index,stack_count,equipped,enhance_level,grade,durability,option_choice)
          VALUES
            (1,71,2001,'Potion',3,0,3,0,0,'COMMON',0,''),
            (2,71,2001,'Potion',3,1,2,0,0,'COMMON',0,'')
          """);
      // Empty-slot deposit still works without ItemInfo
      var dep = bank.putItem(PLAYER, TAB, 0, 3, CATEGORY, 0, 0);
      require(dep.bankAfter().stackCount() == 3, "empty-slot deposit failed without ItemInfo");

      // Merging into occupied slot must fail-closed when ItemInfo table is absent
      expectRejectedUnchanged(
          db,
          "deposit merge without ItemInfo",
          () -> bank.putItem(PLAYER, TAB, 1, 2, CATEGORY, 0, 0));
      expectRejectedUnchanged(
          db,
          "withdraw merge without ItemInfo",
          () -> bank.takeItem(PLAYER, CATEGORY, 0, 0, 1, TAB, 1));

      // Empty-slot withdraw still works without ItemInfo
      var wd = bank.takeItem(PLAYER, CATEGORY, 0, 0, 3, TAB, 0);
      require(wd.bagAfter().count() == 3, "empty-slot withdraw failed without ItemInfo");
    }
  }

  private static void verifyPartialDepositPityGuard(Path dbPath) throws Exception {
    require(Files.notExists(dbPath), "isolated pity database already exists");
    var solo = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
    try (var db = new Database(dbPath.toString(), solo)) {
      seedBaseTables(db, true);
      executeSql(
          db,
          """
          CREATE TABLE solo_enhance_blessing(instance_id INTEGER PRIMARY KEY, misses INTEGER NOT NULL);
          CREATE TABLE economy_enhance_pity(instance_id INTEGER PRIMARY KEY, misses INTEGER NOT NULL);
          INSERT INTO character_inventory(id,character_id,item_row_id,item_id,tab,slot_index,stack_count,equipped,enhance_level,grade,durability,option_choice)
          VALUES
            (501,71,1001,'EQ_Sword',3,0,2,0,15,'LEGEND',100.0,'crit'),
            (502,71,1001,'EQ_Sword',3,1,2,0,15,'LEGEND',100.0,'crit'),
            (503,71,1001,'EQ_Sword',3,2,1,0,15,'LEGEND',100.0,'crit');
          INSERT INTO solo_enhance_blessing VALUES(501, 3);
          INSERT INTO economy_enhance_pity VALUES(502, 1);
          """);
      var bank = new BankService(db);
      bank.initialize(PLAYER, CATEGORY);

      // Partial deposit (count=1 < stack_count=2) must NOT bypass pity check
      expectRejectedUnchanged(
          db,
          "partial deposit with solo_enhance_blessing pity",
          () -> bank.putItem(PLAYER, TAB, 0, 1, CATEGORY, 0, 0));
      expectRejectedUnchanged(
          db,
          "partial deposit with economy_enhance_pity",
          () -> bank.putItem(PLAYER, TAB, 1, 1, CATEGORY, 0, 1));

      // Ordinary item without pity still deposits normally
      var ok = bank.putItem(PLAYER, TAB, 2, 1, CATEGORY, 0, 2);
      require(ok.bankAfter().enhanceLevel() == 15 && ok.bagAfter() == null,
          "ordinary non-pity equipment deposit failed");
    }
  }

  private static void verifyWithdrawExpireTimeGuard(Path dbPath) throws Exception {
    require(Files.notExists(dbPath), "isolated expire-time database already exists");
    try (var db = new Database(dbPath.toString())) {
      seedBaseTables(db, true);
      executeSql(db, "ALTER TABLE character_inventory ADD COLUMN expire_time TEXT");
      var bank = new BankService(db);
      bank.initialize(PLAYER, CATEGORY);
      seedExpireMergeFixtures(db);

      // Future and expired expire_time destination bag slots must reject merge and roll back
      expectRejectedUnchanged(
          db,
          "withdraw merge onto future expire_time bag slot",
          () -> bank.takeItem(PLAYER, CATEGORY, 0, 0, 2, TAB, 0));
      expectRejectedUnchanged(
          db,
          "withdraw merge onto expired expire_time bag slot",
          () -> bank.takeItem(PLAYER, CATEGORY, 0, 0, 2, TAB, 1));

      // Permanent destination bag slots (NULL, "", "   ") merge normally within MaxStackCount
      var mergeNull = bank.takeItem(PLAYER, CATEGORY, 0, 0, 2, TAB, 2);
      require(mergeNull.bagAfter().count() == 4 && mergeNull.bankAfter().stackCount() == 4,
          "withdraw merge onto NULL expire_time bag slot failed");
      var mergeEmpty = bank.takeItem(PLAYER, CATEGORY, 0, 0, 2, TAB, 3);
      require(mergeEmpty.bagAfter().count() == 4 && mergeEmpty.bankAfter().stackCount() == 2,
          "withdraw merge onto empty expire_time bag slot failed");
      var mergeBlank = bank.takeItem(PLAYER, CATEGORY, 0, 0, 1, TAB, 4);
      require(mergeBlank.bagAfter().count() == 3 && mergeBlank.bankAfter().stackCount() == 1,
          "withdraw merge onto blank expire_time bag slot failed");

      verifyConcurrentWithdrawConservation(db, bank);
    }
  }

  static void verifyReverseCrossBankSwapPossessionGuard(Path dbPath) throws Exception {
    require(Files.notExists(dbPath), "isolated reverse-swap database already exists");
    try (var db = new Database(dbPath.toString())) {
      seedReverseSwapFixtures(db);
      var bank = new BankService(db);
      bank.initialize(PLAYER, 0);
      bank.initialize(PLAYER, 1);

      // 1) At MaxPossessionLimit=2 (bag=1 + personal=1), reverse different-item swap 0->1 must reject.
      expectRejectedWithMessageUnchanged(
          db,
          "reverse different-item swap exceeding cap",
          "Bank move exceeds max possession limit",
          () -> bank.moveItem(PLAYER, 0, 0, 0, 2, 1, 0, 0));

      // Fallback item_row_id=0 in shared bank must also enforce MaxPossessionLimit=1.
      expectRejectedWithMessageUnchanged(
          db,
          "reverse different-item fallback swap exceeding cap",
          "Bank move exceeds max possession limit",
          () -> bank.moveItem(PLAYER, 0, 0, 2, 1, 1, 0, 2));

      // Same-item increasing reverse swap (2 - 1 + 2 = 3 > 2) must reject.
      expectRejectedWithMessageUnchanged(
          db,
          "reverse same-item increasing swap exceeding cap",
          "Bank move exceeds max possession limit",
          () -> bank.moveItem(PLAYER, 0, 0, 1, 1, 1, 0, 1));

      // 2) Partial reverse different-item swap (count=1 < stack_count=2) must reject.
      expectRejectedWithMessageUnchanged(
          db,
          "reverse partial different-item swap",
          "Partial swap unsupported",
          () -> bank.moveItem(PLAYER, 0, 0, 0, 1, 1, 0, 0));

      // 3) Same-item equal reverse swap (2 - 1 + 1 = 2 <= 2) & empty-slot partial move succeed and conserve totals.
      var equalSwap = bank.moveItem(PLAYER, 0, 0, 1, 1, 1, 0, 0);
      require(
          equalSwap.fromAfter().stackCount() == 1 && equalSwap.toAfter().stackCount() == 1,
          "reverse same-item equal swap failed");
      var emptyPartial = bank.moveItem(PLAYER, 0, 0, 0, 1, 1, 0, 5);
      require(
          emptyPartial.fromAfter().stackCount() == 1 && emptyPartial.toAfter().stackCount() == 1,
          "personal->shared empty-slot partial move failed");
      long relicPersonal =
          readBagSlotStack(db, PLAYER, TAB, 0) + readBankSlotStack(db, PLAYER, 0, 0, 1);
      long relicShared =
          readBankSlotStack(db, 9L, 1, 0, 0) + readBankSlotStack(db, 9L, 1, 0, 1);
      require(
          relicPersonal == 2 && relicShared == 3 && relicPersonal + relicShared == 5,
          "reverse swap/move violated item conservation");

      // 4) Concurrent double reverse-swap requests against UniqueCrest (MaxPossessionLimit=1).
      int concurrentOk =
          runConcurrentPair(
              () -> bank.moveItem(PLAYER, 0, 0, 10, 1, 1, 0, 10),
              () -> bank.moveItem(PLAYER, 0, 0, 11, 1, 1, 0, 11));
      require(concurrentOk == 1, "expected exactly 1 concurrent reverse swap to succeed");
      long personalCrest =
          readBankItemCount(db, PLAYER, 0, "UniqueCrest");
      long sharedCrest =
          readBankItemCount(db, 9L, 1, "UniqueCrest");
      require(
          personalCrest == 1 && sharedCrest == 1 && personalCrest + sharedCrest == 2,
          "concurrent reverse swap violated MaxPossessionLimit or conservation");
    }
  }

  private static void seedReverseSwapFixtures(Database db) throws Exception {
    executeSql(
        db,
        """
        CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER, gold INTEGER, delete_at);
        INSERT INTO game_character VALUES(71, 9, 50000, NULL);
        CREATE TABLE character_inventory (
          id INTEGER PRIMARY KEY AUTOINCREMENT,
          character_id INTEGER NOT NULL,
          item_row_id INTEGER NOT NULL,
          item_id TEXT NOT NULL,
          tab INTEGER NOT NULL,
          slot_index INTEGER NOT NULL,
          stack_count INTEGER NOT NULL,
          equipped INTEGER NOT NULL DEFAULT 0,
          enhance_level INTEGER NOT NULL DEFAULT 0,
          grade TEXT NOT NULL DEFAULT '',
          durability REAL NOT NULL DEFAULT 0,
          option_choice TEXT NOT NULL DEFAULT ''
        );
        CREATE TABLE ItemInfo(
          row_id INTEGER PRIMARY KEY,
          Id TEXT,
          MaxStackCount INTEGER,
          MaxPossessionLimit INTEGER,
          Grade TEXT,
          InventoryTab TEXT,
          BindType TEXT
        );
        INSERT INTO ItemInfo VALUES
          (200, 'LimitedRelic', 5, 2, 'EPIC', 'MATERIAL_TAB', 'NONE'),
          (201, 'UniqueCrest', 5, 1, 'EPIC', 'MATERIAL_TAB', 'NONE'),
          (202, 'FallbackUnique', 5, 1, 'EPIC', 'MATERIAL_TAB', 'NONE'),
          (203, 'UnlimitedGem', 99, 0, 'RARE', 'MATERIAL_TAB', 'NONE');
        INSERT INTO character_inventory(id,character_id,item_row_id,item_id,tab,slot_index,stack_count)
        VALUES
          (101, 71, 200, 'LimitedRelic', 3, 0, 1),
          (102, 71, 202, 'FallbackUnique', 3, 1, 1);
        """);
    new BankService(db).initialize(PLAYER, 0);
    new BankService(db).initialize(PLAYER, 1);
    executeSql(
        db,
        """
        INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,grade,durability,option_choice)
        VALUES
          (71, 0, 0, 0, 203, 'UnlimitedGem', 2, 'RARE', 100.0, ''),
          (71, 0, 0, 1, 200, 'LimitedRelic', 1, 'EPIC', 100.0, ''),
          (71, 0, 0, 2, 203, 'UnlimitedGem', 1, 'RARE', 100.0, ''),
          (71, 0, 0, 10, 203, 'UnlimitedGem', 1, 'RARE', 100.0, ''),
          (71, 0, 0, 11, 203, 'UnlimitedGem', 1, 'RARE', 100.0, ''),
          (9, 1, 0, 0, 200, 'LimitedRelic', 1, 'EPIC', 100.0, ''),
          (9, 1, 0, 1, 200, 'LimitedRelic', 2, 'EPIC', 100.0, ''),
          (9, 1, 0, 2, 0, 'FallbackUnique', 1, 'EPIC', 100.0, ''),
          (9, 1, 0, 10, 201, 'UniqueCrest', 1, 'EPIC', 100.0, ''),
          (9, 1, 0, 11, 201, 'UniqueCrest', 1, 'EPIC', 100.0, '');
        """);
  }

  private static long readBankItemCount(Database db, long owner, int category, String itemId)
      throws Exception {
    try (var conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT COALESCE(SUM(stack_count),0) FROM p8_bank_item WHERE owner_id=? AND category=? AND item_id=?")) {
      ps.setLong(1, owner);
      ps.setInt(2, category);
      ps.setString(3, itemId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void expectRejectedWithMessageUnchanged(
      Database db, String label, String expectedMsg, BankAction action) throws Exception {
    List<String> before = snapshot(db);
    try {
      action.run();
      throw new AssertionError("Expected IllegalArgumentException for: " + label);
    } catch (IllegalArgumentException expected) {
      require(
          expectedMsg.equals(expected.getMessage()),
          label + " unexpected message: " + expected.getMessage());
      require(before.equals(snapshot(db)), "Database mutated on rejected action: " + label);
    }
  }

  private static void seedExpireMergeFixtures(Database db) throws Exception {
    executeSql(
        db,
        """
        INSERT INTO character_inventory(id,character_id,item_row_id,item_id,tab,slot_index,stack_count,equipped,enhance_level,grade,durability,option_choice,expire_time)
        VALUES
          (20,71,2001,'Potion',3,0,2,0,0,'COMMON',0.0,'','2026-12-31 23:59:59'),
          (21,71,2001,'Potion',3,1,2,0,0,'COMMON',0.0,'','2020-01-01 00:00:00'),
          (22,71,2001,'Potion',3,2,2,0,0,'COMMON',0.0,'',NULL),
          (23,71,2001,'Potion',3,3,2,0,0,'COMMON',0.0,'',''),
          (24,71,2001,'Potion',3,4,2,0,0,'COMMON',0.0,'','   '),
          (25,71,2001,'Potion',3,5,5,0,0,'COMMON',0.0,'',NULL);
        INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,enhance_level,grade,durability,option_choice)
        VALUES
          (71,0,0,0,2001,'Potion',6,0,'COMMON',0.0,''),
          (71,0,0,1,2001,'Potion',4,0,'COMMON',0.0,'');
        """);
  }

  private static void verifyConcurrentWithdrawConservation(Database db, BankService bank)
      throws Exception {
    // Concurrent double requests + replay onto timed bag slot 0: all rejected, zero state change
    List<String> beforeTimed = snapshot(db);
    int timedSuccess =
        runConcurrentPair(
            () -> bank.takeItem(PLAYER, CATEGORY, 0, 0, 1, TAB, 0),
            () -> bank.takeItem(PLAYER, CATEGORY, 0, 0, 1, TAB, 0));
    require(timedSuccess == 0, "concurrent withdraw onto timed slot unexpectedly succeeded");
    expectRejectedUnchanged(
        db,
        "replayed withdraw onto timed bag slot",
        () -> bank.takeItem(PLAYER, CATEGORY, 0, 0, 1, TAB, 0));
    require(beforeTimed.equals(snapshot(db)), "timed concurrent/replay mutated database");

    // Concurrent double requests onto permanent bag slot 5 (bank=4, bag=5, each requests 4)
    long goldBefore = readGold(db, PLAYER);
    int permSuccess =
        runConcurrentPair(
            () -> bank.takeItem(PLAYER, CATEGORY, 0, 1, 4, TAB, 5),
            () -> bank.takeItem(PLAYER, CATEGORY, 0, 1, 4, TAB, 5));
    require(permSuccess == 1, "expected exactly 1 concurrent permanent withdraw to succeed");
    int bankLeft = readBankSlotStack(db, PLAYER, CATEGORY, 0, 1);
    int bagAfter = readBagSlotStack(db, PLAYER, TAB, 5);
    require(bankLeft == 0 && bagAfter == 9 && bankLeft + bagAfter == 9,
        "concurrent permanent withdraw violated item conservation");
    require(readGold(db, PLAYER) == goldBefore, "concurrent withdraw altered character gold");
  }

  private static int runConcurrentPair(BankAction first, BankAction second) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(2);
    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch start = new CountDownLatch(1);
    try {
      Future<Boolean> f1 = pool.submit(() -> runLatched(ready, start, first));
      Future<Boolean> f2 = pool.submit(() -> runLatched(ready, start, second));
      ready.await();
      start.countDown();
      return (f1.get() ? 1 : 0) + (f2.get() ? 1 : 0);
    } finally {
      pool.shutdownNow();
    }
  }

  private static boolean runLatched(CountDownLatch ready, CountDownLatch start, BankAction action)
      throws Exception {
    ready.countDown();
    start.await();
    try {
      action.run();
      return true;
    } catch (IllegalArgumentException expected) {
      return false;
    }
  }

  private static long readGold(Database db, long characterId) throws Exception {
    try (var conn = db.open();
        var ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setLong(1, characterId);
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "character row missing");
        return rs.getLong(1);
      }
    }
  }

  private static int readBankSlotStack(
      Database db, long owner, int category, int page, int slot) throws Exception {
    try (var conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT stack_count FROM p8_bank_item WHERE owner_id=? AND category=? AND page=? AND slot=?")) {
      ps.setLong(1, owner);
      ps.setInt(2, category);
      ps.setInt(3, page);
      ps.setInt(4, slot);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int readBagSlotStack(Database db, long characterId, int tab, int slot)
      throws Exception {
    try (var conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT stack_count FROM character_inventory WHERE character_id=? AND tab=? AND slot_index=?")) {
      ps.setLong(1, characterId);
      ps.setInt(2, tab);
      ps.setInt(3, slot);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void seedBaseTables(Database db, boolean withItemInfo) throws Exception {
    executeSql(
        db,
        """
        CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER, gold INTEGER, delete_at);
        INSERT INTO game_character VALUES(71, 9, 50000, NULL);
        CREATE TABLE character_inventory (
          id INTEGER PRIMARY KEY AUTOINCREMENT,
          character_id INTEGER NOT NULL,
          item_row_id INTEGER NOT NULL,
          item_id TEXT NOT NULL,
          tab INTEGER NOT NULL,
          slot_index INTEGER NOT NULL,
          stack_count INTEGER NOT NULL,
          equipped INTEGER NOT NULL DEFAULT 0,
          enhance_level INTEGER NOT NULL DEFAULT 0,
          grade TEXT NOT NULL DEFAULT '',
          durability REAL NOT NULL DEFAULT 0,
          option_choice TEXT NOT NULL DEFAULT ''
        );
        """);
    if (withItemInfo) {
      executeSql(
          db,
          """
          CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, MaxStackCount INTEGER);
          INSERT INTO ItemInfo VALUES
            (1001, 'EQ_Sword', 1),
            (2001, 'Potion', 10),
            (2002, 'Potion', 10);
          """);
    }
  }

  private static void seedMergeFixtures(Database db) throws Exception {
    executeSql(
        db,
        """
        INSERT INTO character_inventory(id,character_id,item_row_id,item_id,tab,slot_index,stack_count,equipped,enhance_level,grade,durability,option_choice)
        VALUES
          (10,71,1001,'EQ_Sword',3,0,1,0,15,'LEGEND',100.0,'crit'),
          (11,71,1001,'EQ_Sword',3,1,1,0,0,'COMMON',100.0,''),
          (12,71,2001,'Potion',3,2,2,0,0,'COMMON',0.0,'optB'),
          (13,71,2001,'Potion',3,3,2,0,0,'RARE',0.0,'optA'),
          (14,71,2001,'Potion',3,4,2,0,0,'COMMON',50.0,'optA'),
          (15,71,2002,'Potion',3,5,2,0,0,'COMMON',0.0,'optA'),
          (16,71,2001,'Potion',3,6,8,0,0,'COMMON',0.0,'');
        INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,enhance_level,grade,durability,option_choice)
        VALUES
          (71,0,0,0,1001,'EQ_Sword',1,0,'COMMON',100.0,''),
          (71,0,0,1,2001,'Potion',2,0,'COMMON',0.0,'optA'),
          (71,0,0,2,2001,'Potion',4,0,'COMMON',0.0,'');
        """);
  }

  @FunctionalInterface
  private interface BankAction {
    void run() throws Exception;
  }

  private static void expectRejectedUnchanged(Database db, String label, BankAction action)
      throws Exception {
    List<String> before = snapshot(db);
    try {
      action.run();
      throw new AssertionError("Expected IllegalArgumentException for: " + label);
    } catch (IllegalArgumentException expected) {
      List<String> after = snapshot(db);
      require(before.equals(after), "Database mutated on rejected action: " + label);
    }
  }

  private static List<String> snapshot(Database db) throws Exception {
    var rows = new ArrayList<String>();
    try (var connection = db.open();
        var statement = connection.createStatement()) {
      for (String table : List.of("character_inventory", "p8_bank_item", "game_character")) {
        rows.add("TABLE:" + table);
        try (var rs = statement.executeQuery("SELECT * FROM " + table + " ORDER BY id")) {
          int cols = rs.getMetaData().getColumnCount();
          while (rs.next()) {
            var line = new StringBuilder();
            for (int c = 1; c <= cols; c++) {
              if (c > 1) {
                line.append('|');
              }
              line.append(rs.getString(c));
            }
            rows.add(line.toString());
          }
        }
      }
    }
    return rows;
  }

  private static void executeSql(Database db, String sql) throws Exception {
    try (var connection = db.open();
        var statement = connection.createStatement()) {
      for (String part : sql.split(";")) {
        String trimmed = part.trim();
        if (!trimmed.isEmpty()) {
          statement.execute(trimmed);
        }
      }
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
