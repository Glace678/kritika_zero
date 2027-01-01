/* 【模块职责】L064 附魔目录联合校验与市场托管异常分级防御胶囊的独立 SQLite 实弹回归测试。
 * 【上游入口与下游输出】直接通过 main 运行于临时 SQLite 库，验证 L064_EnchantJoinEscrowGuard 与 EconomyPacketRouter 异常分级契约及卷轴回滚。
 * 【线程模型与不变量】单线程隔离临时库并在 finally 全量清理；断言目录错配、软删槽位/角色、跨角色归属与 market_product_id!=0 均确定性抛 IllegalArgumentException。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 L064_EnchantJoinEscrowGuard 后重跑 server-source/build.py 并运行本测试类。
 */

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Comparator;
import java.util.Random;
import org.jfzr.data.Database;
import org.jfzr.economy.EnchantService;
import org.jfzr.redteam.guards.L064_EnchantJoinEscrowGuard;

/** Standalone live SQLite regression for {@link L064_EnchantJoinEscrowGuard}. */
public final class L064_EnchantJoinEscrowTest {
  private static final String ROUTE_REJECT = "REJECT";
  private static final String ROUTE_TRANSIENT_FAILURE = "TRANSIENT_FAILURE";

  @FunctionalInterface
  private interface SqlAction {
    void run() throws Exception;
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      rs.next();
      return rs.getLong(1);
    }
  }

  /** Mirrors EconomyPacketRouter.transaction (L97-L124) exception-to-reply classification. */
  private static String classifyLikeEconomyPacketRouter(Throwable thrown) {
    if (thrown instanceof IndexOutOfBoundsException
        || thrown instanceof IllegalArgumentException
        || thrown instanceof ArithmeticException) {
      return ROUTE_REJECT;
    }
    return ROUTE_TRANSIENT_FAILURE;
  }

  private static Throwable expectIllegalArgument(SqlAction action, String label) {
    try {
      action.run();
    } catch (Throwable t) {
      check(
          t instanceof IllegalArgumentException,
          label + ": expected IllegalArgumentException, got " + t.getClass().getName() + ": " + t);
      check(
          !(t instanceof IllegalStateException),
          label + ": must not be IllegalStateException");
      return t;
    }
    throw new AssertionError("FAIL: " + label + " did not throw IllegalArgumentException");
  }

  private static void seedSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, delete_at TEXT)");
    exec(
        db,
        "INSERT INTO game_character VALUES"
            + "(1, NULL), (2, '2026-01-01 00:00:00'), (3, NULL)");

    exec(
        db,
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
            + "MaxStackCount INT, Grade TEXT, EquipInfo_MaxDurability REAL, EquipInfo_EquipPart TEXT, "
            + "ItemLevel TEXT, UsableInfo_UseEffect TEXT, src_file TEXT, "
            + "EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, "
            + "UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT)");
    exec(
        db,
        "INSERT INTO ItemInfo(row_id,Id,InventoryTab,MaxStackCount,Grade,"
            + "EquipInfo_MaxDurability,EquipInfo_EquipPart,ItemLevel,UsableInfo_UseEffect,"
            + "EquipInfo_Status_key,EquipInfo_Status_value,UsableInfo_Params_key,UsableInfo_Params_value) VALUES"
            + "(1,'Sword_A','EQUIPMENT_TAB',1,'RARE',100.0,'MAIN_WEAPON','40','',NULL,NULL,NULL,NULL),"
            + "(2,'Enchant_Attack_Rare','CONSUME_TAB',10,'RARE',0.0,'','40','ENCHANT',"
            + "'AttackPower','120.0','TargetEquipPart|IncreaseType','MAIN_WEAPON|ADD')");

    exec(
        db,
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, "
            + "character_id INT, slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, "
            + "item_id TEXT, item_row_id INT, grade TEXT, durability REAL, stack_count INT, "
            + "equipped INT, tab INT, enhance_level INT DEFAULT 0, expire_time TEXT, "
            + "option_choice TEXT)");
    exec(
        db,
        "INSERT INTO character_inventory("
            + "id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
            + "grade,durability,stack_count,equipped,tab,enhance_level,expire_time) VALUES"
            + "(100,1,0,0,50,0,'Sword_A',1,'RARE',100.0,1,0,0,5,NULL),"
            + "(101,1,0,-1,50,1,'Sword_A',1,'RARE',100.0,1,1,0,7,NULL),"
            + "(200,1,1,1,6001,0,'Enchant_Attack_Rare',2,'RARE',0.0,10,0,1,0,NULL),"
            + "(300,1,2,2,7001,0,'Sword_A',1,'RARE',100.0,1,0,0,0,NULL),"
            + "(307,1,3,-1,7008,0,'Sword_A',1,'RARE',100.0,1,0,0,0,NULL),"
            + "(501,1,4,4,9001,0,'Spoofed_Sword',1,'RARE',100.0,1,0,0,0,NULL),"
            + "(502,1,5,5,9002,0,'Spoofed_Scroll',2,'RARE',0.0,3,0,1,0,NULL),"
            + "(50,2,0,0,999,0,'Sword_A',1,'RARE',100.0,1,0,0,0,NULL)");

    try (Connection conn = db.open()) {
      EnchantService.ensureSchema(conn);
    }
    exec(
        db,
        "INSERT INTO character_item_enchants("
            + "character_id,inventory_id,slot_index,enchant_id,scroll_item_id,grade,"
            + "stat_key,increase_type,stat_value,relative_rate,applied_at,market_product_id) VALUES"
            + "(1,100,0,'Enchant_Attack_Rare','Enchant_Attack_Rare','RARE','AttackPower','ADD',120.0,0.0,1,-88),"
            + "(1,101,0,'Enchant_Attack_Rare','Enchant_Attack_Rare','RARE','AttackPower','ADD',120.0,0.0,1,0)");
  }

  private static void testCatalogJoinMismatchAndValidBindings(Database db) throws Exception {
    try (Connection conn = db.open()) {
      // Mismatched target equipment (item_id='Spoofed_Sword' vs ItemInfo[row_id=1].Id='Sword_A')
      expectIllegalArgument(
          () -> L064_EnchantJoinEscrowGuard.verifyOwnedItemCatalogJoin(conn, 1L, 501L),
          "mismatched target item_row_id/item_id");

      // Mismatched enchant scroll (item_id='Spoofed_Scroll' vs ItemInfo[row_id=2].Id='Enchant_Attack_Rare')
      expectIllegalArgument(
          () -> L064_EnchantJoinEscrowGuard.verifyOwnedItemCatalogJoin(conn, 1L, 502L),
          "mismatched scroll item_row_id/item_id");

      // Legitimate bound rows (backpack target, equipped target with slot_index=-1, backpack scroll)
      L064_EnchantJoinEscrowGuard.verifyOwnedItemCatalogJoin(conn, 1L, 100L);
      L064_EnchantJoinEscrowGuard.verifyOwnedItemCatalogJoin(conn, 1L, 101L);
      L064_EnchantJoinEscrowGuard.verifyOwnedItemCatalogJoin(conn, 1L, 200L);
    }
    System.out.println("PASS target/scroll catalog join mismatch rejection + valid binding pass");
  }

  private static void testOwnershipSoftDeletedSlotAndCharacterBoundary(Database db)
      throws Exception {
    try (Connection conn = db.open()) {
      // Soft-deleted / unequipped negative slot (equipped=0, slot_index=-1)
      expectIllegalArgument(
          () -> L064_EnchantJoinEscrowGuard.verifyOwnedItemCatalogJoin(conn, 1L, 307L),
          "unequipped negative slot_index=-1");

      // Cross-character ownership attempt (active char 3 requesting char 1's item 100)
      expectIllegalArgument(
          () -> L064_EnchantJoinEscrowGuard.verifyOwnedItemCatalogJoin(conn, 3L, 100L),
          "non-owner characterId");

      // Soft-deleted character (char 2 has delete_at != NULL)
      expectIllegalArgument(
          () -> L064_EnchantJoinEscrowGuard.verifyOwnedItemCatalogJoin(conn, 2L, 50L),
          "soft-deleted character");

      // Missing inventory row and invalid parameters
      expectIllegalArgument(
          () -> L064_EnchantJoinEscrowGuard.verifyOwnedItemCatalogJoin(conn, 1L, 9999L),
          "missing inventory row");
      expectIllegalArgument(
          () -> L064_EnchantJoinEscrowGuard.verifyOwnedItemCatalogJoin(null, 1L, 100L),
          "null connection");
      expectIllegalArgument(
          () -> L064_EnchantJoinEscrowGuard.verifyOwnedItemCatalogJoin(conn, 0L, 100L),
          "non-positive characterId");
      expectIllegalArgument(
          () -> L064_EnchantJoinEscrowGuard.verifyOwnedItemCatalogJoin(conn, 1L, 0L),
          "non-positive inventoryId");
    }
    System.out.println("PASS soft-deleted slot + wrong owner + soft-deleted character rejection");
  }

  private static void testMarketEscrowRejectClassificationAndScrollRollback(Database db)
      throws Exception {
    long scrollBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=200");

    // 1. Confirm baseline EnchantService still throws IllegalStateException -> TRANSIENT_FAILURE.
    EnchantService baselineSvc = new EnchantService(db);
    Throwable baselineThrown = null;
    try {
      baselineSvc.replaceEnchant(1L, 100L, 200L, 0, new Random(66));
    } catch (Throwable t) {
      baselineThrown = t;
    }
    check(
        baselineThrown instanceof IllegalStateException,
        "baseline EnchantService.replaceEnchant should throw IllegalStateException before wiring, got: "
            + baselineThrown);
    check(
        ROUTE_TRANSIENT_FAILURE.equals(classifyLikeEconomyPacketRouter(baselineThrown)),
        "baseline IllegalStateException maps to TRANSIENT_FAILURE in EconomyPacketRouter");

    // 2. Verify guard capsule throws IllegalArgumentException (NOT IllegalStateException) -> REJECT.
    try (Connection conn = db.open()) {
      Throwable guardThrown =
          expectIllegalArgument(
              () -> L064_EnchantJoinEscrowGuard.ensureNotMarketEscrowedAsReject(conn, 100L),
              "market-escrowed inventoryId=100 (market_product_id=-88)");
      check(
          "Item is market-escrowed and read-only: 100".equals(guardThrown.getMessage()),
          "unexpected escrow rejection message: " + guardThrown.getMessage());
      check(
          ROUTE_REJECT.equals(classifyLikeEconomyPacketRouter(guardThrown)),
          "guard exception must classify as REJECT in EconomyPacketRouter");

      // Non-escrowed rows (market_product_id=0 and no enchant row) must pass.
      L064_EnchantJoinEscrowGuard.ensureNotMarketEscrowedAsReject(conn, 101L);
      L064_EnchantJoinEscrowGuard.ensureNotMarketEscrowedAsReject(conn, 300L);
    }

    // 3. Simulate WriteTxn enchant path guarded by capsule: rollback must preserve scroll stack.
    String routeOutcome = null;
    try (Connection conn = db.open();
        Statement tx = conn.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        L064_EnchantJoinEscrowGuard.verifyOwnedItemCatalogJoin(conn, 1L, 100L);
        L064_EnchantJoinEscrowGuard.verifyOwnedItemCatalogJoin(conn, 1L, 200L);
        L064_EnchantJoinEscrowGuard.ensureNotMarketEscrowedAsReject(conn, 100L);
        try (PreparedStatement dec =
            conn.prepareStatement(
                "UPDATE character_inventory SET stack_count=stack_count-1 WHERE id=?")) {
          dec.setLong(1, 200L);
          dec.executeUpdate();
        }
        tx.execute("COMMIT");
      } catch (Exception ex) {
        tx.execute("ROLLBACK");
        routeOutcome = classifyLikeEconomyPacketRouter(ex);
      }
    }
    check(
        ROUTE_REJECT.equals(routeOutcome),
        "guarded transactional enchant on market-escrowed item must classify as REJECT");
    long scrollAfter = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=200");
    check(
        scrollAfter == scrollBefore,
        "scroll stack_count must remain unchanged after escrow rejection rollback");
    long escrowCount =
        queryLong(
            db,
            "SELECT count(*) FROM character_item_enchants "
                + "WHERE inventory_id=100 AND market_product_id=-88");
    check(escrowCount == 1L, "market-escrowed enchant row must remain intact");
    System.out.println("PASS market escrow IllegalArgumentException + REJECT routing + scroll rollback");
  }

  private static void testZeroDdlWhenEnchantTableAbsent(Path dir) throws Exception {
    Path emptyPath = dir.resolve("no-enchant-table.db");
    try (Database emptyDb = new Database(emptyPath.toString())) {
      exec(emptyDb, "CREATE TABLE dummy(id INT)");
      try (Connection conn = emptyDb.open()) {
        L064_EnchantJoinEscrowGuard.ensureNotMarketEscrowedAsReject(conn, 100L);
      }
      long tableCount =
          queryLong(
              emptyDb,
              "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='character_item_enchants'");
      check(tableCount == 0L, "guard must not execute DDL when character_item_enchants is absent");
    } finally {
      Files.deleteIfExists(emptyPath);
    }
    System.out.println("PASS zero-DDL read-only check when character_item_enchants is absent");
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l064-enchant-join-escrow-");
    Path dbPath = dir.resolve("test.db");
    try {
      try (Database db = new Database(dbPath.toString())) {
        seedSchema(db);
        testCatalogJoinMismatchAndValidBindings(db);
        testOwnershipSoftDeletedSlotAndCharacterBoundary(db);
        testMarketEscrowRejectClassificationAndScrollRollback(db);
      }
      testZeroDdlWhenEnchantTableAbsent(dir);
      System.out.println("ALL L064 ENCHANT JOIN & ESCROW GUARD TESTS PASSED");
    } finally {
      try (var walk = Files.walk(dir)) {
        walk.sorted(Comparator.reverseOrder())
            .forEach(
                p -> {
                  try {
                    Files.deleteIfExists(p);
                  } catch (Exception ignored) {
                    // Best-effort temp directory cleanup.
                  }
                });
      }
    }
  }
}
