/* 【模块职责】L062 个人仓至共享仓逆向交换持有上限模糊测试与隔离 SQLite 基线对照套件。
 * 【上游入口与下游输出】直接覆盖 L062_BankReverseSwapPossessionGuard 五类场景及 BankService.moveItem 正逆向对照。
 * 【线程模型与不变量】单线程隔离临时 SQLite 库运行，结束时自动清理临时目录；校验无溢出、无误拦截、零越限。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建后通过 java -cp "server-source/build/classes:app/lib/*" 运行本类。
 */
package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.Properties;
import java.util.Random;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.BankService;
import org.jfzr.redteam.guards.L062_BankReverseSwapPossessionGuard;

public final class L062_BankReverseSwapFuzzTest {
  private static int assertions = 0;

  private L062_BankReverseSwapFuzzTest() {}

  public static void main(String[] args) throws Exception {
    testReverseSwapExceedingLimitRejected();
    testReversePartialSwapRejected();
    testSameItemReverseSwapAndEmptySlotAllowed();
    testIntegerMaxValueOverflowBoundaryRejected();
    testIsolatedSqliteControlVsBypassBaseline();
    testRandomizedCrossCategoryFuzzMatrix();
    System.out.println("PASS L062_BankReverseSwapFuzzTest assertions=" + assertions);
  }

  private static void testReverseSwapExceedingLimitRejected() {
    expectIllegalArgument(
        () -> L062_BankReverseSwapPossessionGuard.validateCrossCategoryMove(
            0, 1, 1, 1, true, 1, 1, 1, false),
        "Bank move exceeds max possession limit",
        "0->1 different-item swap exceeding UniqueCrest limit=1 must reject");
    expectIllegalArgument(
        () -> L062_BankReverseSwapPossessionGuard.validateCrossCategoryMove(
            0, 1, 1, 1, true, 2, 1, 2, false),
        "Bank move exceeds max possession limit",
        "0->1 different-item swap pushing 1+2=3 > 2 must reject");
    expectIllegalArgument(
        () -> L062_BankReverseSwapPossessionGuard.validateCrossCategoryMove(
            0, 1, 1, 1, true, 3, 2, 3, true),
        "Bank move exceeds max possession limit",
        "0->1 same-item increasing swap 2-1+3=4 > 3 must reject");
    expectIllegalArgument(
        () -> L062_BankReverseSwapPossessionGuard.validateCrossCategoryMove(
            1, 0, 1, 1, true, 1, 1, 1, false),
        "Bank move exceeds max possession limit",
        "1->0 symmetric forward swap exceeding limit=1 must reject");
  }

  private static void testReversePartialSwapRejected() {
    expectIllegalArgument(
        () -> L062_BankReverseSwapPossessionGuard.validateCrossCategoryMove(
            0, 1, 5, 2, true, 1, 0, 10, false),
        "Partial swap unsupported",
        "0->1 partial swap must reject even when within possession limit");
    expectIllegalArgument(
        () -> L062_BankReverseSwapPossessionGuard.validateCrossCategoryMove(
            0, 1, 5, 4, true, 1, 0, 0, false),
        "Partial swap unsupported",
        "0->1 partial swap must reject even for unlimited item");
    expectIllegalArgument(
        () -> L062_BankReverseSwapPossessionGuard.validateCrossCategoryMove(
            0, 1, 3, 1, true, 1, 3, 3, true),
        "Partial swap unsupported",
        "0->1 same-item partial swap must reject");
    expectIllegalArgument(
        () -> L062_BankReverseSwapPossessionGuard.validateCrossCategoryMove(
            1, 0, 4, 2, true, 1, 0, 10, false),
        "Partial swap unsupported",
        "1->0 forward partial swap must reject symmetrically");
  }

  private static void testSameItemReverseSwapAndEmptySlotAllowed() {
    // Same-item equal swap: 1 - 1 + 1 = 1 <= 1.
    L062_BankReverseSwapPossessionGuard.validateCrossCategoryMove(
        0, 1, 1, 1, true, 1, 1, 1, true);
    assertions++;

    // Same-item reducing swap: 3 - 2 + 1 = 2 <= 2.
    L062_BankReverseSwapPossessionGuard.validateCrossCategoryMove(
        0, 1, 2, 2, true, 1, 3, 2, true);
    assertions++;

    // Same-item net increase still within limit: 2 - 1 + 2 = 3 <= 3.
    L062_BankReverseSwapPossessionGuard.validateCrossCategoryMove(
        0, 1, 1, 1, true, 2, 2, 3, true);
    assertions++;

    // Moving personal -> empty shared slot (hasTarget == false) never increases personal count.
    L062_BankReverseSwapPossessionGuard.validateCrossCategoryMove(
        0, 1, 5, 2, false, 0, 5, 1, false);
    assertions++;

    // Unlimited target item (maxPossessionLimit == 0) full swap allowed.
    L062_BankReverseSwapPossessionGuard.validateCrossCategoryMove(
        0, 1, 5, 5, true, 10, 99, 0, false);
    assertions++;
  }

  private static void testIntegerMaxValueOverflowBoundaryRejected() {
    expectIllegalArgument(
        () -> L062_BankReverseSwapPossessionGuard.validateCrossCategoryMove(
            0, 1, 1, 1, true, 1, Integer.MAX_VALUE, Integer.MAX_VALUE, false),
        "Bank move exceeds max possession limit",
        "Integer.MAX_VALUE + 1 overflow on 0->1 swap must reject");
    expectIllegalArgument(
        () -> L062_BankReverseSwapPossessionGuard.validateCrossCategoryMove(
            0, 1, 1, 1, true, 100, Integer.MAX_VALUE - 50, Integer.MAX_VALUE, false),
        "Bank move exceeds max possession limit",
        "near Integer.MAX_VALUE overflow on 0->1 swap must reject");
    expectIllegalArgument(
        () -> L062_BankReverseSwapPossessionGuard.validateCrossCategoryMove(
            1, 0, 10, 10, false, 0, Integer.MAX_VALUE - 5, Integer.MAX_VALUE, false),
        "Bank move exceeds max possession limit",
        "near Integer.MAX_VALUE overflow on 1->0 move must reject");

    // Same-item swap at Integer.MAX_VALUE with net non-increase must not spuriously overflow.
    L062_BankReverseSwapPossessionGuard.validateCrossCategoryMove(
        0, 1, 10, 10, true, 5, Integer.MAX_VALUE, Integer.MAX_VALUE, true);
    assertions++;
  }

  private static void testIsolatedSqliteControlVsBypassBaseline() throws Exception {
    Path tmpDir = Files.createTempDirectory("l062-reverse-swap-");
    Path dbFile = tmpDir.resolve("reverse_swap_poc.sqlite");
    try (Database db = openDb(dbFile)) {
      seedSqliteFixture(db);
      var bank = new BankService(db);
      bank.initialize(101L, 0);
      bank.initialize(101L, 1);

      // Character 101 holds UniqueCrest(limit=1) in personal slot 0 and UnlimitedGem in personal slot 1;
      // shared bank holds UniqueCrest(limit=1) in slot 0.
      exec(
          db,
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count)"
              + " VALUES"
              + "(101,0,0,0,201,'UniqueCrest',1),"
              + "(101,0,0,1,203,'UnlimitedGem',1),"
              + "(1,1,0,0,201,'UniqueCrest',1)");

      // Control (1 -> 0): moving shared UniqueCrest into personal slot 1 (swap with UnlimitedGem) is rejected.
      boolean controlRejected = false;
      try {
        bank.moveItem(101L, 1, 0, 0, 1, 0, 0, 1);
      } catch (IllegalArgumentException ex) {
        controlRejected = "Bank move exceeds max possession limit".equals(ex.getMessage());
      }
      require(controlRejected, "Control 1->0 must be rejected by existing possession limit check");

      // Verify our guard capsule rejects the exact pre-swap 0 -> 1 reverse swap on the same DB state.
      var personalGem = new BankService.BankItem(2L, 0, 1, 203L, "UnlimitedGem", 1, 0, "RARE", 100.0, "");
      var sharedCrest = new BankService.BankItem(3L, 0, 0, 201L, "UniqueCrest", 1, 0, "EPIC", 100.0, "");
      try (Connection conn = db.open()) {
        expectIllegalArgument(
            () -> L062_BankReverseSwapPossessionGuard.requireReverseSwapWithinPossessionLimit(
                conn, 101L, personalGem, sharedCrest, 1),
            "Bank move exceeds max possession limit",
            "Guard DB check must block 0->1 reverse swap of UniqueCrest");

        // Guard must allow same-item 1-for-1 swap (UniqueCrest <-> UniqueCrest).
        var personalCrest = new BankService.BankItem(1L, 0, 0, 201L, "UniqueCrest", 1, 0, "EPIC", 100.0, "");
        L062_BankReverseSwapPossessionGuard.requireReverseSwapWithinPossessionLimit(
            conn, 101L, personalCrest, sharedCrest, 1);
        assertions++;
      }

      // Exploit baseline (0 -> 1 swap): unpatched BankService.moveItem allows swapping UnlimitedGem -> shared UniqueCrest.
      bank.moveItem(101L, 0, 0, 1, 1, 1, 0, 0);
      long personalUniqueCount =
          scalar(
              db,
              "SELECT COALESCE(SUM(stack_count),0) FROM p8_bank_item"
                  + " WHERE owner_id=101 AND category=0 AND item_id='UniqueCrest'");
      boolean exploitBypassed = personalUniqueCount == 2L;
      require(
          exploitBypassed,
          "Unpatched baseline 0->1 swap expected personal UniqueCrest count=2, got "
              + personalUniqueCount);
      System.out.println(
          "  [BASELINE] Control (1->0) rejected="
              + controlRejected
              + ", Exploit (0->1 swap) bypassed="
              + exploitBypassed
              + ", personalBank UniqueCrest count="
              + personalUniqueCount
              + " => CONFIRMED_BYPASS (blocked by L062_BankReverseSwapPossessionGuard)");
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(tmpDir);
    }
  }

  private static void testRandomizedCrossCategoryFuzzMatrix() {
    var rng = new Random(0x0620_2026L);
    for (int i = 0; i < 600; i++) {
      int fromCat = rng.nextBoolean() ? 0 : 1;
      int toCat = fromCat == 0 ? 1 : 0;
      int sourceStack = 1 + rng.nextInt(10);
      int moveCount = rng.nextBoolean() ? sourceStack : 1 + rng.nextInt(sourceStack);
      boolean hasTarget = rng.nextBoolean();
      int targetStack = hasTarget ? 1 + rng.nextInt(10) : 0;
      boolean sameItem = hasTarget && rng.nextBoolean();
      int minCurrent = 0;
      if (fromCat == 0 && sameItem) {
        minCurrent = sourceStack;
      } else if (fromCat == 1 && sameItem) {
        minCurrent = targetStack;
      }
      int current = minCurrent + rng.nextInt(12);
      int limit = rng.nextInt(15);

      boolean expectReject = expectedReject(
          fromCat, toCat, sourceStack, moveCount, hasTarget, targetStack, current, limit, sameItem);
      boolean rejected = false;
      try {
        L062_BankReverseSwapPossessionGuard.validateCrossCategoryMove(
            fromCat, toCat, sourceStack, moveCount, hasTarget, targetStack, current, limit, sameItem);
      } catch (IllegalArgumentException ex) {
        rejected = true;
      }
      require(
          rejected == expectReject,
          "fuzz mismatch at iter=" + i + " expectedReject=" + expectReject + " got=" + rejected);
    }
  }

  private static boolean expectedReject(
      int fromCat,
      int toCat,
      int sourceStack,
      int moveCount,
      boolean hasTarget,
      int targetStack,
      int current,
      int limit,
      boolean sameItem) {
    if (hasTarget && moveCount != sourceStack) {
      return true;
    }
    if (limit <= 0) {
      return false;
    }
    if (fromCat == 0 && toCat >= 1) {
      if (!hasTarget) {
        return false;
      }
      long projected = (long) current - (sameItem ? moveCount : 0L) + targetStack;
      return projected > limit;
    }
    if (fromCat >= 1 && toCat == 0) {
      long projected = (long) current - (hasTarget && sameItem ? targetStack : 0L) + moveCount;
      return projected > limit;
    }
    return false;
  }

  private static Database openDb(Path dbFile) {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "false");
    return new Database(dbFile.toString(), SoloBalance.from(props));
  }

  private static void seedSqliteFixture(Database db) throws Exception {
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
        "INSERT INTO account(id,login,password_hash) VALUES(1,'l062_tester','')",
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold)"
            + " VALUES(101,1,0,'HeroA',1,10,10000)",
        "INSERT INTO ItemInfo(row_id,Id,MaxStackCount,MaxPossessionLimit,Grade,InventoryTab,BindType,EquipInfo_MaxDurability)"
            + " VALUES"
            + "(201,'UniqueCrest',5,1,'EPIC','MATERIAL_TAB','NONE',100),"
            + "(203,'UnlimitedGem',99,0,'RARE','MATERIAL_TAB','NONE',100)");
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

  private static void expectIllegalArgument(
      ThrowingRunnable action, String expectedMessage, String context) {
    try {
      action.run();
    } catch (IllegalArgumentException ex) {
      require(
          expectedMessage.equals(ex.getMessage()),
          context + ": expected '" + expectedMessage + "', got '" + ex.getMessage() + "'");
      return;
    } catch (Exception other) {
      throw new AssertionError(context + ": unexpected exception " + other, other);
    }
    throw new AssertionError(context + ": expected IllegalArgumentException('" + expectedMessage + "')");
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    assertions++;
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }
}
