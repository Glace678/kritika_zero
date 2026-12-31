/* 【模块职责】实弹复现 E1a（分解保留）、E1b（恢复仓还原）与 E1c（商店全额出售/恢复仓双写入）的 7 表托管冲突并验收 L065 守卫胶囊。
 * 【上游入口与下游输出】独立 main() 驱动内存 SQLite 库、真实账本类（DisassemblyJournal/TownStackSaleJournal/StockIdentity）与 L065_StockCustodyTransitionGuard。
 * 【线程模型与不变量】每组用例独立内存库无外部依赖；稳定复现现网 StockIdentity.verify 拒绝，并验证守卫后销毁净计 0、转移净计 1、双表冲突必拒与恢复先删后写。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅作 L065 独占测试文件，不修改存量 src/main 或 src/test；更新守卫原语后须全量运行本套件。
 */

package org.jfzr.redteam.fuzz;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.DisassemblyJournal;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.TownStackSaleJournal;
import org.jfzr.redteam.guards.L065_StockCustodyTransitionGuard;
import org.jfzr.redteam.guards.L065_StockCustodyTransitionGuard.CustodyOutcome;

public final class L065_StockCustodyTransitionFuzzTest {
  private static final long OWNER = 1001L;
  private static final String SWORD = "EQ_BlueSpring_75_01_Sword_00";
  private static final String POTION = "Potion_HP_01";
  private static final String VENDOR = "Npc_Town_Merchant_01";
  private static final long UID_E1A = 0x00000002_10000011L;
  private static final long UID_E1B = 0x00000002_10000022L;
  private static final long UID_E1C = 0x00000002_10000033L;
  private static final long UID_DUAL = 0x00000002_10000044L;
  private static int checks;

  private L065_StockCustodyTransitionFuzzTest() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.zenith.ledger", "true");
    testE1aDisassembleVaultBaselineRollbackAndGuardPass();
    testE1aPermanentDisassembleDestroyZeroCustody();
    testE1bSalvageRestoreBaselineConflictsAndOrchestratedPass();
    testE1bMerchantRestoreOrchestratedPassAndOrderRejection();
    testE1cShopFullSaleBaselineRollbackAndGuardPass();
    testE1cShopPartialSaleRetainInBag();
    testE1cMerchantVaultDualWriteConflictRejected();
    testBoundaryAndCrossTableAntiDoubleSpend();
    testRandomized64BitSerialCustodyTransitions();
    System.out.println("PASS L065_StockCustodyTransitionFuzzTest checks=" + checks);
  }

  /** E1a：复现分解保留先写 p14_salvage_recovery 后 DisassemblyJournal.settle 校验净零回滚，并验证守卫放行。 */
  private static void testE1aDisassembleVaultBaselineRollbackAndGuardPass() throws Exception {
    try (Connection conn = openMemoryDb()) {
      initEconomySchema(conn);
      insertBagRow(conn, 10L, OWNER, UID_E1A, SWORD, 1, 0, 5);

      var journal = new DisassemblyJournal(conn, OWNER);
      journal.capture(10L, SWORD);
      insertSalvageRecovery(conn, 1L, OWNER, 10L, UID_E1A, SWORD);
      deleteBagRow(conn, 10L);

      check(StockIdentity.countActiveCustody(conn, UID_E1A) == 1L,
          "E1a 移入恢复仓后 7 表活跃托管总数应为 1");
      expectCustodyRejected(
          () -> journal.settle(0, 100_000L, Map.of(), List.of()),
          "E1a 基线 DisassemblyJournal.settle 应因 1!=0 在 StockIdentity.verify 抛出回滚");

      L065_StockCustodyTransitionGuard.assertStackWithCustody(conn, OWNER, UID_E1A, SWORD, 0, true);
      L065_StockCustodyTransitionGuard.verifyTransferredToSingleCustody(
          conn, UID_E1A, "p14_salvage_recovery");
      checks += 2;
      expectCustodyRejected(
          () -> L065_StockCustodyTransitionGuard.assertStackWithCustody(
              conn, OWNER, UID_E1A, SWORD, 0, false),
          "E1a 存在恢复仓托管时按永久销毁(0)校验必须拒绝");
    }
  }

  /** E1a 对照：未开恢复仓的永久分解后净计 0，销毁校验通过而转移校验拒绝。 */
  private static void testE1aPermanentDisassembleDestroyZeroCustody() throws Exception {
    try (Connection conn = openMemoryDb()) {
      initEconomySchema(conn);
      insertBagRow(conn, 11L, OWNER, UID_E1A, SWORD, 1, 0, 6);

      L065_StockCustodyTransitionGuard.verifyBeforeTransition(conn, OWNER, UID_E1A, SWORD, 1);
      deleteBagRow(conn, 11L);

      check(StockIdentity.countActiveCustody(conn, UID_E1A) == 0L,
          "永久分解销毁后 7 表活跃托管总数应为 0");
      L065_StockCustodyTransitionGuard.assertStackWithCustody(conn, OWNER, UID_E1A, SWORD, 0, false);
      checks += 2;
      expectCustodyRejected(
          () -> L065_StockCustodyTransitionGuard.assertStackWithCustody(
              conn, OWNER, UID_E1A, SWORD, 0, true),
          "永久销毁后托管为 0，若误按转移(1)校验必须拒绝");
    }
  }

  /** E1b：复现恢复仓未先删票据导致 checkDestination(1!=0) 与 restore 后 assertStack(2!=1) 双重回滚，并验收先删后写编排。 */
  private static void testE1bSalvageRestoreBaselineConflictsAndOrchestratedPass() throws Exception {
    try (Connection conn = openMemoryDb()) {
      initEconomySchema(conn);
      insertSalvageRecovery(conn, 21L, OWNER, 20L, UID_E1B, SWORD);

      // 基线冲突 1：SalvageVaultSnapshot.checkDestination:305 在票据未删时 verify(uid, 0) -> 1!=0
      expectCustodyRejected(
          () -> StockIdentity.verify(conn, UID_E1B, 0),
          "E1b 基线未删票据前 checkDestination verify(0) 必须因 1!=0 失败");

      // 基线冲突 2：若跳过 checkDestination 直接写回背包再删票据，SalvageVaultSnapshot.restore:337 -> 2!=1
      insertBagRow(conn, 20L, OWNER, UID_E1B, SWORD, 1, 0, 7);
      check(StockIdentity.countActiveCustody(conn, UID_E1B) == 2L,
          "未删票据即写回背包时双表活跃托管数应为 2");
      expectCustodyRejected(
          () -> StockIdentity.assertStack(conn, OWNER, UID_E1B, SWORD, 1),
          "E1b 基线未删票据先写回背包时 assertStack(1) 必须因 2!=1 失败");
      deleteBagRow(conn, 20L);

      // 胶囊正向编排：先删 p14_salvage_recovery -> 校验 0 -> checkDestination -> 写回背包 -> 校验 1
      L065_StockCustodyTransitionGuard.orchestrateRestore(
          conn,
          OWNER,
          UID_E1B,
          SWORD,
          1,
          () -> deleteSalvageRecovery(conn, 21L, OWNER),
          () -> StockIdentity.verify(conn, UID_E1B, 0),
          () -> insertBagRow(conn, 20L, OWNER, UID_E1B, SWORD, 1, 0, 7));

      check(StockIdentity.countActiveCustody(conn, UID_E1B) == 1L,
          "E1b 编排恢复后 7 表活跃托管应净计 1");
      check(StockIdentity.owned(conn, OWNER, 20L) == UID_E1B,
          "E1b 编排恢复后背包应恢复原 64 位序列号");
    }
  }

  /** E1b 商人恢复仓路径与乱序/残留票据拒绝测试。 */
  private static void testE1bMerchantRestoreOrchestratedPassAndOrderRejection() throws Exception {
    try (Connection conn = openMemoryDb()) {
      initEconomySchema(conn);
      insertSalvageRecovery(conn, 31L, OWNER, 30L, UID_E1B, SWORD);
      insertMerchantSale(conn, 91L, OWNER, VENDOR, 30L, UID_E1B, SWORD, 1, 1, 500L);

      // 双表同时存在(count=2)时，未清理投影直接进入 orchestrateRestore 必须在前置检查被拒
      expectCustodyRejected(
          () -> L065_StockCustodyTransitionGuard.orchestrateRestore(
              conn, OWNER, UID_E1B, SWORD, 1,
              () -> deleteSalvageRecovery(conn, 31L, OWNER),
              () -> StockIdentity.verify(conn, UID_E1B, 0),
              () -> insertBagRow(conn, 30L, OWNER, UID_E1B, SWORD, 1, 0, 8)),
          "双表托管同时存在(count=2)时 orchestrateRestore 必须拒绝");

      // 先删 track2_merchant_sale 投影后，custody 降至 1；若 deleteTicket 未真正删除则必须在删后校验被拒
      exec(conn, "DELETE FROM track2_merchant_sale WHERE id=91");
      expectCustodyRejected(
          () -> L065_StockCustodyTransitionGuard.orchestrateRestore(
              conn, OWNER, UID_E1B, SWORD, 1,
              () -> 1, // 假删除：声称删了 1 行但实际未删 p14_salvage_recovery
              () -> StockIdentity.verify(conn, UID_E1B, 0),
              () -> insertBagRow(conn, 30L, OWNER, UID_E1B, SWORD, 1, 0, 8)),
          "假删除票据导致托管未归 0 时必须在删后校验拒绝");

      // 若 deleteTicket 返回 0 行也必须拒绝
      expectCustodyRejected(
          () -> L065_StockCustodyTransitionGuard.orchestrateRestore(
              conn, OWNER, UID_E1B, SWORD, 1,
              () -> 0,
              () -> StockIdentity.verify(conn, UID_E1B, 0),
              () -> insertBagRow(conn, 30L, OWNER, UID_E1B, SWORD, 1, 0, 8)),
          "票据未原子删除(deleted=0)时必须拒绝");

      // 正确顺序：删完投影后，编排删除 p14_salvage_recovery -> 校验 0 -> 写回背包 -> 校验 1
      L065_StockCustodyTransitionGuard.orchestrateRestore(
          conn,
          OWNER,
          UID_E1B,
          SWORD,
          1,
          () -> deleteSalvageRecovery(conn, 31L, OWNER),
          () -> StockIdentity.verify(conn, UID_E1B, 0),
          () -> insertBagRow(conn, 30L, OWNER, UID_E1B, SWORD, 1, 0, 8));
      check(StockIdentity.countActiveCustody(conn, UID_E1B) == 1L,
          "商人恢复仓编排恢复后 7 表活跃托管应净计 1");
    }
  }

  /** E1c：复现商店全额出售写入 track2_merchant_sale(was_full=1) 后 TownStackSaleJournal.record 回滚，并验证守卫放行。 */
  private static void testE1cShopFullSaleBaselineRollbackAndGuardPass() throws Exception {
    try (Connection conn = openMemoryDb()) {
      initEconomySchema(conn);
      insertBagRow(conn, 40L, OWNER, UID_E1C, POTION, 5, 1, 2);

      TownStackSaleJournal.Sale sale =
          TownStackSaleJournal.capture(conn, null, OWNER, 40L, 5, 5, 100L);
      check(sale != null, "TownStackSaleJournal.capture 应返回有效 Sale");

      insertMerchantSale(conn, 401L, OWNER, VENDOR, 40L, UID_E1C, POTION, 1, 5, 500L);
      deleteBagRow(conn, 40L);
      exec(conn, "UPDATE game_character SET gold = 100500 WHERE id = " + OWNER);

      check(StockIdentity.countActiveCustody(conn, UID_E1C) == 1L,
          "E1c 全额出售写入 track2_merchant_sale(was_full=1) 后 7 表活跃托管应为 1");
      expectCustodyRejected(
          () -> sale.record(conn, 401L, VENDOR, 100_000L, 100_500L, 0L),
          "E1c 基线 TownStackSaleJournal.record 应因 1!=0 在 StockIdentity.verify 抛出回滚");

      L065_StockCustodyTransitionGuard.assertStackWithCustody(conn, OWNER, UID_E1C, POTION, 0, true);
      L065_StockCustodyTransitionGuard.verifyTransferredToSingleCustody(
          conn, UID_E1C, "track2_merchant_sale");
      checks += 2;
    }
  }

  /** E1c 对照：商店部分出售(was_full=0, remaining>0) 保持背包内单点托管(1)。 */
  private static void testE1cShopPartialSaleRetainInBag() throws Exception {
    try (Connection conn = openMemoryDb()) {
      initEconomySchema(conn);
      insertBagRow(conn, 41L, OWNER, UID_E1C, POTION, 5, 1, 3);

      L065_StockCustodyTransitionGuard.verifyBeforeTransition(conn, OWNER, UID_E1C, POTION, 5);
      insertMerchantSale(conn, 402L, OWNER, VENDOR, 41L, UID_E1C, POTION, 0, 3, 300L);
      exec(conn, "UPDATE character_inventory SET stack_count = 2 WHERE id = 41");

      check(StockIdentity.countActiveCustody(conn, UID_E1C) == 1L,
          "部分出售(was_full=0) 不计入外部托管，总活跃托管应仍为 1");
      L065_StockCustodyTransitionGuard.assertStackWithCustody(conn, OWNER, UID_E1C, POTION, 2, false);
      checks += 2;
    }
  }

  /** E1c 单件商人恢复仓双写入：同时写 p14_salvage_recovery 与 track2_merchant_sale(was_full=1) 产生 count=2 必须被拒绝。 */
  private static void testE1cMerchantVaultDualWriteConflictRejected() throws Exception {
    try (Connection conn = openMemoryDb()) {
      initEconomySchema(conn);
      insertBagRow(conn, 50L, OWNER, UID_DUAL, SWORD, 1, 0, 9);

      L065_StockCustodyTransitionGuard.verifyBeforeTransition(conn, OWNER, UID_DUAL, SWORD, 1);
      // 模拟 TownShopSync.sellInventorySlot 同时写入 p14_salvage_recovery 与 track2_merchant_sale(was_full=1)
      insertSalvageRecovery(conn, 51L, OWNER, 50L, UID_DUAL, SWORD);
      insertMerchantSale(conn, 501L, OWNER, VENDOR, 50L, UID_DUAL, SWORD, 1, 1, 800L);
      deleteBagRow(conn, 50L);

      check(StockIdentity.countActiveCustody(conn, UID_DUAL) == 2L,
          "双写入 p14_salvage_recovery 与 track2_merchant_sale(was_full=1) 时活跃托管数应为 2");
      expectCustodyRejected(
          () -> L065_StockCustodyTransitionGuard.verifyAfterTransition(
              conn, OWNER, UID_DUAL, SWORD, 0, CustodyOutcome.TRANSFER_TO_CUSTODY),
          "双表托管冲突(count=2)必须被 TRANSFER_TO_CUSTODY 拒绝");
      expectCustodyRejected(
          () -> L065_StockCustodyTransitionGuard.verifyTransferredToSingleCustody(
              conn, UID_DUAL, "p14_salvage_recovery"),
          "双表托管冲突(count=2)必须被 verifyTransferredToSingleCustody 拒绝");

      // 将原生回购投影降级为非托管展示(was_full=0) 后，仅 p14_salvage_recovery 持有唯一托管(1)，守卫放行
      exec(conn, "UPDATE track2_merchant_sale SET was_full = 0 WHERE id = 501");
      check(StockIdentity.countActiveCustody(conn, UID_DUAL) == 1L,
          "投影去托管化后仅 p14_salvage_recovery 持有唯一托管(1)");
      L065_StockCustodyTransitionGuard.verifyTransferredToSingleCustody(
          conn, UID_DUAL, "p14_salvage_recovery");
      checks += 2;
    }
  }

  /** 跨表反双花与边界防御：UID=0、残留背包行、错表托管、与其他 4 张托管表冲突均须拒绝。 */
  private static void testBoundaryAndCrossTableAntiDoubleSpend() throws Exception {
    try (Connection conn = openMemoryDb()) {
      initEconomySchema(conn);
      long uid = 0x00000009_0000BEEFL;

      expectCustodyRejected(
          () -> L065_StockCustodyTransitionGuard.verifyAfterTransition(
              conn, OWNER, 0L, SWORD, 0, CustodyOutcome.PERMANENT_DESTROY),
          "UID=0 必须拒绝");

      // 物品仍在背包时，不能宣称 TRANSFER_TO_CUSTODY 或 PERMANENT_DESTROY
      insertBagRow(conn, 60L, OWNER, uid, SWORD, 1, 0, 1);
      expectCustodyRejected(
          () -> L065_StockCustodyTransitionGuard.verifyAfterTransition(
              conn, OWNER, uid, SWORD, 0, CustodyOutcome.TRANSFER_TO_CUSTODY),
          "背包行尚未删除时 TRANSFER_TO_CUSTODY 必须拒绝");
      expectCustodyRejected(
          () -> L065_StockCustodyTransitionGuard.verifyPreRestoreCustody(conn, uid),
          "物品已在背包时 verifyPreRestoreCustody 必须拒绝");
      deleteBagRow(conn, 60L);

      // 托管实际在 mail_attachments(HELD)，校验目标为 p14_salvage_recovery 必须拒绝
      exec(conn, "INSERT INTO mail_attachments(attach_id, state, item_uid) VALUES(1, 'HELD', " + uid + ")");
      expectCustodyRejected(
          () -> L065_StockCustodyTransitionGuard.verifyTransferredToSingleCustody(
              conn, uid, "p14_salvage_recovery"),
          "错表托管(mail_attachments)不得冒充 p14_salvage_recovery");

      // 同时存在 p14_salvage_recovery + mail_attachments(HELD) -> count=2 必须拒绝
      insertSalvageRecovery(conn, 61L, OWNER, 60L, uid, SWORD);
      expectCustodyRejected(
          () -> L065_StockCustodyTransitionGuard.verifyTransferredToSingleCustody(
              conn, uid, "p14_salvage_recovery"),
          "跨邮件+恢复仓双托管(count=2)必须拒绝");
    }
  }

  /** 随机 64 位高低位序列号打靶：覆盖销毁(0)、转移(1)、双表冲突拒绝(2)与恢复(1->0->1)。 */
  private static void testRandomized64BitSerialCustodyTransitions() throws Exception {
    var rng = new SplittableRandom(0x652026L);
    try (Connection conn = openMemoryDb()) {
      initEconomySchema(conn);
      for (int i = 0; i < 64; i++) {
        long hi = rng.nextLong(1, 0x0000FFFFL);
        long lo = rng.nextLong(1, 0xFFFFFFFFL);
        long uid = (hi << 32) | lo;
        long rowId = 1000L + i;
        long ticketId = 2000L + i;
        int slot = i % 32;

        insertBagRow(conn, rowId, OWNER, uid, SWORD, 1, 0, slot);
        L065_StockCustodyTransitionGuard.verifyBeforeTransition(conn, OWNER, uid, SWORD, 1);

        if ((i & 1) == 0) {
          insertSalvageRecovery(conn, ticketId, OWNER, rowId, uid, SWORD);
          deleteBagRow(conn, rowId);
          L065_StockCustodyTransitionGuard.assertStackWithCustody(conn, OWNER, uid, SWORD, 0, true);
          L065_StockCustodyTransitionGuard.orchestrateRestore(
              conn, OWNER, uid, SWORD, 1,
              () -> deleteSalvageRecovery(conn, ticketId, OWNER),
              () -> StockIdentity.verify(conn, uid, 0),
              () -> insertBagRow(conn, rowId, OWNER, uid, SWORD, 1, 0, slot));
          deleteBagRow(conn, rowId);
          L065_StockCustodyTransitionGuard.assertStackWithCustody(conn, OWNER, uid, SWORD, 0, false);
        } else {
          insertMerchantSale(conn, ticketId, OWNER, VENDOR, rowId, uid, SWORD, 1, 1, 100L);
          deleteBagRow(conn, rowId);
          L065_StockCustodyTransitionGuard.verifyTransferredToSingleCustody(
              conn, uid, "track2_merchant_sale");
          exec(conn, "DELETE FROM track2_merchant_sale WHERE id = " + ticketId);
          L065_StockCustodyTransitionGuard.verifyAfterTransition(
              conn, OWNER, uid, SWORD, 0, CustodyOutcome.PERMANENT_DESTROY);
        }
        checks++;
      }
    }
  }

  private static Connection openMemoryDb() throws SQLException {
    Connection conn = DriverManager.getConnection("jdbc:sqlite::memory:");
    exec(conn, "PRAGMA foreign_keys = ON");
    return conn;
  }

  private static void initEconomySchema(Connection conn) throws SQLException {
    exec(conn, """
        CREATE TABLE game_character (
          id INTEGER PRIMARY KEY,
          gold INTEGER NOT NULL,
          dia INTEGER NOT NULL DEFAULT 0
        )
        """);
    exec(conn, "INSERT INTO game_character(id, gold, dia) VALUES(" + OWNER + ", 100000, 0)");
    exec(conn, """
        CREATE TABLE ItemInfo (
          row_id INTEGER PRIMARY KEY,
          Id TEXT NOT NULL
        )
        """);
    exec(conn, "INSERT INTO ItemInfo(row_id, Id) VALUES(1, '" + SWORD + "'), (2, '" + POTION + "')");
    exec(conn, """
        CREATE TABLE character_inventory (
          id INTEGER PRIMARY KEY,
          character_id INTEGER NOT NULL,
          slot_key INTEGER NOT NULL DEFAULT 0,
          slot_index INTEGER NOT NULL DEFAULT 0,
          item_serial INTEGER NOT NULL,
          item_serial_hi INTEGER NOT NULL DEFAULT 0,
          item_id TEXT NOT NULL,
          item_row_id INTEGER NOT NULL DEFAULT 1,
          stack_count INTEGER NOT NULL,
          equipped INTEGER NOT NULL DEFAULT 0,
          tab INTEGER NOT NULL DEFAULT 0
        )
        """);
    exec(conn, """
        CREATE TABLE p14_salvage_recovery (
          ticket INTEGER PRIMARY KEY,
          character_id INTEGER NOT NULL,
          id INTEGER NOT NULL,
          item_serial INTEGER NOT NULL,
          item_serial_hi INTEGER NOT NULL DEFAULT 0,
          item_id TEXT NOT NULL
        )
        """);
    exec(conn, """
        CREATE TABLE track2_merchant_sale (
          id INTEGER PRIMARY KEY,
          owner INTEGER NOT NULL,
          vendor TEXT NOT NULL,
          original_instance INTEGER NOT NULL,
          was_full INTEGER NOT NULL,
          serial_lo INTEGER NOT NULL,
          serial_hi INTEGER NOT NULL DEFAULT 0,
          item_id TEXT NOT NULL,
          amount INTEGER NOT NULL,
          sold_for INTEGER NOT NULL
        )
        """);
    exec(conn, "CREATE TABLE economy_auction_escrow(oid INTEGER PRIMARY KEY, item_uid INTEGER NOT NULL)");
    exec(conn, "CREATE TABLE auction_listings(listing_id INTEGER PRIMARY KEY, status TEXT NOT NULL, item_uid INTEGER NOT NULL)");
    exec(conn, "CREATE TABLE mail_attachments(attach_id INTEGER PRIMARY KEY, state TEXT NOT NULL, item_uid INTEGER NOT NULL)");
    exec(conn, "CREATE TABLE trade_escrow_items(escrow_id INTEGER PRIMARY KEY, state TEXT NOT NULL, item_uid INTEGER NOT NULL)");
  }

  private static void insertBagRow(
      Connection conn, long id, long owner, long uid, String itemId, int stack, int tab, int slot)
      throws SQLException {
    long itemRowId = SWORD.equals(itemId) ? 1L : 2L;
    try (PreparedStatement ps = conn.prepareStatement("""
        INSERT INTO character_inventory(
          id, character_id, slot_key, slot_index, item_serial, item_serial_hi,
          item_id, item_row_id, stack_count, equipped, tab)
        VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?)
        """)) {
      ps.setLong(1, id);
      ps.setLong(2, owner);
      ps.setInt(3, slot);
      ps.setInt(4, slot);
      ps.setLong(5, uid & 0xFFFFFFFFL);
      ps.setLong(6, uid >>> 32);
      ps.setString(7, itemId);
      ps.setLong(8, itemRowId);
      ps.setInt(9, stack);
      ps.setInt(10, tab);
      ps.executeUpdate();
    }
  }

  private static void deleteBagRow(Connection conn, long id) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("DELETE FROM character_inventory WHERE id=?")) {
      ps.setLong(1, id);
      ps.executeUpdate();
    }
  }

  private static void insertSalvageRecovery(
      Connection conn, long ticket, long owner, long rowId, long uid, String itemId)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("""
        INSERT INTO p14_salvage_recovery(ticket, character_id, id, item_serial, item_serial_hi, item_id)
        VALUES(?, ?, ?, ?, ?, ?)
        """)) {
      ps.setLong(1, ticket);
      ps.setLong(2, owner);
      ps.setLong(3, rowId);
      ps.setLong(4, uid & 0xFFFFFFFFL);
      ps.setLong(5, uid >>> 32);
      ps.setString(6, itemId);
      ps.executeUpdate();
    }
  }

  private static int deleteSalvageRecovery(Connection conn, long ticket, long owner)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "DELETE FROM p14_salvage_recovery WHERE ticket=? AND character_id=?")) {
      ps.setLong(1, ticket);
      ps.setLong(2, owner);
      return ps.executeUpdate();
    }
  }

  private static void insertMerchantSale(
      Connection conn,
      long id,
      long owner,
      String vendor,
      long originalInstance,
      long uid,
      String itemId,
      int wasFull,
      int amount,
      long soldFor)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("""
        INSERT INTO track2_merchant_sale(
          id, owner, vendor, original_instance, was_full, serial_lo, serial_hi, item_id, amount, sold_for)
        VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """)) {
      ps.setLong(1, id);
      ps.setLong(2, owner);
      ps.setString(3, vendor);
      ps.setLong(4, originalInstance);
      ps.setInt(5, wasFull);
      ps.setLong(6, uid & 0xFFFFFFFFL);
      ps.setLong(7, uid >>> 32);
      ps.setString(8, itemId);
      ps.setInt(9, amount);
      ps.setLong(10, soldFor);
      ps.executeUpdate();
    }
  }

  private static void exec(Connection conn, String sql) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void expectCustodyRejected(TestAction action, String message) throws Exception {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      checks++;
      return;
    }
    throw new AssertionError(message);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    checks++;
  }

  @FunctionalInterface
  private interface TestAction {
    void run() throws Exception;
  }
}
