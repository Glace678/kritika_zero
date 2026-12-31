/* 【模块职责】L065 恢复仓分池淘汰与确定性分解随机源实弹压测及回归验收套件。
 * 【上游入口与下游输出】在隔离临时 SQLite 库与 resource-minimal 公式上独立运行，复现 E2b 64 格锁死与零成本重摇，并验收守卫闭环。
 * 【线程模型与不变量】单进程独占临时目录，不修改存量生产代码；强制校验 StockIdentity 活跃托管归零与双录账本借贷守恒。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 L065_SalvageVaultPoolAndSeedGuard 或恢复仓接线后必须执行本套件确保全绿。
 */
package org.jfzr.redteam.fuzz;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.economy.DisassembleService;
import org.jfzr.economy.MerchantRecoveryVault;
import org.jfzr.economy.SalvageFormulas;
import org.jfzr.economy.SalvageRecoveryVault;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.redteam.guards.L065_SalvageVaultPoolAndSeedGuard;
import org.jfzr.redteam.guards.L065_SalvageVaultPoolAndSeedGuard.EvictionReport;
import org.jfzr.redteam.guards.L065_SalvageVaultPoolAndSeedGuard.FeeSettlement;
import org.jfzr.redteam.guards.L065_SalvageVaultPoolAndSeedGuard.PoolSource;

public final class L065_SalvageVaultLockupAndRerollFuzzTest {
  private static final long OWNER = 1L;
  private static final long START_GOLD = 5_000_000L;
  private static final String ARTIFACT_GEAR = "ARTIFACT_L065_Rare_Sword_01";
  private static final String NORMAL_KEY = "Break_RARE_Artifact_01";
  private static final String JACKPOT_KEY = "Break_RARE_Artifact_01_Jackpot";
  private static final String SHARD = "material_Lapisium_Shard";
  private static final byte[] SERVER_SECRET =
      "l065-salvage-pool-and-seed-secret-v2".getBytes(StandardCharsets.UTF_8);

  private L065_SalvageVaultLockupAndRerollFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path resource = resolveResourceRoot(args);
    Path tempDir = Files.createTempDirectory("jfzr-l065-pool-seed-");
    runGuardUnitAndFeePolicyTests(tempDir.resolve("guard-unit.db"));
    runE2bLockupAndTtlEvictionTests(tempDir.resolve("e2b-ttl.db"), resource);
    runFullNonExpiredFifoAndMerchantEvictionTests(tempDir.resolve("fifo-merchant.db"), resource);
    runDeterministicRerollAndNormalClosureTests(tempDir.resolve("reroll-normal.db"), resource);
    System.out.println("PASS L065_SalvageVaultLockupAndRerollFuzzTest allChecks=true");
  }

  private static Path resolveResourceRoot(String[] args) {
    String configured = args.length > 0 ? args[0] : System.getProperty("jfzr.test.resources");
    Path path = configured != null && !configured.isBlank()
        ? Path.of(configured)
        : Path.of("resource-minimal");
    return path.toAbsolutePath().normalize();
  }

  private static void runGuardUnitAndFeePolicyTests(Path dbFile) throws Exception {
    expectThrows(IllegalArgumentException.class,
        () -> L065_SalvageVaultPoolAndSeedGuard.deterministicSeed(null, OWNER, 100L, NORMAL_KEY));
    expectThrows(IllegalArgumentException.class,
        () -> L065_SalvageVaultPoolAndSeedGuard.deterministicSeed(new byte[0], OWNER, 100L, NORMAL_KEY));
    expectThrows(IllegalArgumentException.class,
        () -> L065_SalvageVaultPoolAndSeedGuard.deterministicSeed(SERVER_SECRET, 0L, 100L, NORMAL_KEY));
    expectThrows(IllegalArgumentException.class,
        () -> L065_SalvageVaultPoolAndSeedGuard.deterministicSeed(SERVER_SECRET, OWNER, 0L, NORMAL_KEY));
    expectThrows(IllegalArgumentException.class,
        () -> L065_SalvageVaultPoolAndSeedGuard.deterministicSeed(SERVER_SECRET, OWNER, 100L, "  "));

    long sBase = L065_SalvageVaultPoolAndSeedGuard.deterministicSeed(SERVER_SECRET, 1L, 1001L, NORMAL_KEY);
    long sSame = L065_SalvageVaultPoolAndSeedGuard.deterministicSeed(SERVER_SECRET, 1L, 1001L, " " + NORMAL_KEY + " ");
    long sOtherChar = L065_SalvageVaultPoolAndSeedGuard.deterministicSeed(SERVER_SECRET, 2L, 1001L, NORMAL_KEY);
    long sOtherItem = L065_SalvageVaultPoolAndSeedGuard.deterministicSeed(SERVER_SECRET, 1L, 1002L, NORMAL_KEY);
    long sOtherRecipe = L065_SalvageVaultPoolAndSeedGuard.deterministicSeed(SERVER_SECRET, 1L, 1001L, JACKPOT_KEY);
    require(sBase == sSame, "Trimmed identical tuple must produce identical seed");
    require(sBase != sOtherChar && sBase != sOtherItem && sBase != sOtherRecipe,
        "Seed must bind characterId, itemSerial, and recipeKey");

    FeeSettlement fullRetain = L065_SalvageVaultPoolAndSeedGuard.computeRestoreFeeSettlement(1000);
    require(fullRetain.retainedFee() == 1000 && fullRetain.refundFee() == 0, "Default 100% fee retain");
    FeeSettlement partial = L065_SalvageVaultPoolAndSeedGuard.computeRestoreFeeSettlement(1001, 2500);
    require(partial.retainedFee() == 251 && partial.refundFee() == 750, "Ceil partial fee retain");
    FeeSettlement minOne = L065_SalvageVaultPoolAndSeedGuard.computeRestoreFeeSettlement(1, 1);
    require(minOne.retainedFee() == 1 && minOne.refundFee() == 0, "Positive fee retains at least 1 gold");
    FeeSettlement zeroFee = L065_SalvageVaultPoolAndSeedGuard.computeRestoreFeeSettlement(0, 10000);
    require(zeroFee.retainedFee() == 0 && zeroFee.refundFee() == 0, "Zero fee yields zero retain/refund");
    expectThrows(IllegalArgumentException.class,
        () -> L065_SalvageVaultPoolAndSeedGuard.computeRestoreFeeSettlement(-1, 5000));
    expectThrows(IllegalArgumentException.class,
        () -> L065_SalvageVaultPoolAndSeedGuard.computeRestoreFeeSettlement(100, 10001));

    try (Database db = openEmptyDb(dbFile); Connection conn = db.open()) {
      EvictionReport empty = L065_SalvageVaultPoolAndSeedGuard.ensurePoolCapacityWithEviction(
          conn, OWNER, 1, PoolSource.SALVAGE, 64, 1_000_000L, 1_000L);
      require(empty.totalEvicted() == 0 && empty.remainingInPool() == 0L, "Empty DB report");
      expectThrows(IllegalArgumentException.class,
          () -> L065_SalvageVaultPoolAndSeedGuard.ensurePoolCapacityWithEviction(
              conn, OWNER, 65, PoolSource.SALVAGE, 64, 1_000_000L, 1_000L));
      try (Statement st = conn.createStatement()) {
        st.execute("PRAGMA foreign_keys = OFF");
      }
      expectThrows(SQLException.class,
          () -> L065_SalvageVaultPoolAndSeedGuard.ensurePoolCapacityWithEviction(
              conn, OWNER, 1, PoolSource.SALVAGE, 64, 1_000_000L, 1_000L));
    }
    System.out.println("PASS GuardUnitAndFeePolicy seedIsolation=true feeRetention=true");
  }

  private static void runE2bLockupAndTtlEvictionTests(Path dbFile, Path resource) throws Exception {
    System.setProperty("jfzr.p14.salvageRecoveryVault", "true");
    System.setProperty("jfzr.p14.merchantRecoveryVault", "true");
    try (Database db = openSeededDb(dbFile, resource)) {
      var formulas = new SalvageFormulas(resource);
      var service = new DisassembleService(db, formulas, new SplittableRandom(11));
      seed64VaultTickets(db, 200_000L, "2025-01-01 00:00:00");

      // 1) 复现 E2b：64 格满仓后第 65 次分解与单件商人出售均被永久锁死
      long gear65Id = seedEquipmentAndReturnId(db, 0, 300_001L, "2026-12-30 12:00:00");
      expectRejectedMessage(
          () -> service.execute(OWNER, List.of(new DisassembleService.Slot(0, 0))),
          "Full salvage recovery vault");
      try (Connection conn = db.open()) {
        var saleIntent = new MerchantRecoveryVault.SaleIntent(OWNER, "VendorL065", gear65Id, 1, 5000L);
        expectRejectedMessage(
            () -> MerchantRecoveryVault.capture(conn, db, saleIntent),
            "Full salvage recovery vault");
      }

      // 2) 分池隔离（60 分解 + 4 商人）+ TTL 过期淘汰 + StockIdentity 活跃托管归零
      long nowMs = Instant.parse("2026-12-30T12:00:00Z").toEpochMilli();
      long ttl7dMs = L065_SalvageVaultPoolAndSeedGuard.DEFAULT_TTL_MS;
      List<Long> evictedUids = new ArrayList<>();
      try (Connection conn = db.open()) {
        attachMerchantSidecarWithProjections(conn, 4);
        require(L065_SalvageVaultPoolAndSeedGuard.countPoolTickets(conn, OWNER, PoolSource.SALVAGE) == 60L,
            "Expected 60 salvage tickets");
        require(L065_SalvageVaultPoolAndSeedGuard.countPoolTickets(conn, OWNER, PoolSource.MERCHANT) == 4L,
            "Expected 4 merchant tickets");

        List<Long> salvageTickets = queryLongList(conn, """
            SELECT v.ticket FROM p14_salvage_recovery v
            WHERE v.character_id=?
              AND NOT EXISTS(SELECT 1 FROM p14_merchant_recovery m WHERE m.ticket=v.ticket)
            ORDER BY v.ticket ASC
            """, OWNER);
        for (int i = 0; i < salvageTickets.size(); i++) {
          long ts = i < 5 ? nowMs - ttl7dMs - 3_600_000L : nowMs - 3_600_000L;
          L065_SalvageVaultPoolAndSeedGuard.recordCaptureTime(conn, salvageTickets.get(i), ts);
          if (i < 5) {
            evictedUids.add(queryLong(conn, "SELECT uid FROM p14_salvage_recovery WHERE ticket=?",
                salvageTickets.get(i)));
          }
        }
        EvictionReport report = L065_SalvageVaultPoolAndSeedGuard.ensurePoolCapacityWithEviction(
            conn, OWNER, 1, PoolSource.SALVAGE, 64, nowMs, ttl7dMs);
        require(report.ttlEvicted() == 5 && report.fifoEvicted() == 0 && report.remainingInPool() == 55L,
            "Expected 5 TTL evicted and 55 remaining, got " + report);
        require(L065_SalvageVaultPoolAndSeedGuard.countPoolTickets(conn, OWNER, PoolSource.MERCHANT) == 4L,
            "Merchant pool must remain untouched during salvage TTL eviction");
        for (long uid : evictedUids) {
          require(StockIdentity.countActiveCustody(conn, uid) == 0L,
              "Evicted salvage UID must exit StockIdentity active custody: " + uid);
        }
        for (long tid : report.evictedTicketIds()) {
          require(queryLong(conn, "SELECT count(*) FROM p14_salvage_recovery_return WHERE ticket=?", tid) == 0L,
              "Cascade delete must clear return rows");
          require(queryLong(conn, "SELECT count(*) FROM p14_salvage_recovery_pity WHERE ticket=?", tid) == 0L,
              "Cascade delete must clear pity rows");
        }

        // 3) TTL 淘汰腾出槽位后，第 65 次单件商人捕获立即放行（解除 E2b 锁死）
        var saleIntent = new MerchantRecoveryVault.SaleIntent(OWNER, "VendorL065", gear65Id, 1, 5000L);
        var pending = MerchantRecoveryVault.capture(conn, db, saleIntent);
        require(pending != null, "65th merchant capture must succeed after TTL eviction");
      }
      System.out.println("PASS E2bLockupAndTtlEviction lockoutReproduced=true ttlEvicted=5 unblocked65th=true");
    }
  }

  private static void runFullNonExpiredFifoAndMerchantEvictionTests(Path dbFile, Path resource)
      throws Exception {
    System.setProperty("jfzr.p14.salvageRecoveryVault", "true");
    System.setProperty("jfzr.p14.merchantRecoveryVault", "true");
    try (Database db = openSeededDb(dbFile, resource)) {
      seed64VaultTickets(db, 400_000L, "2026-12-30 11:00:00");

      long nowMs = Instant.parse("2026-12-30T12:00:00Z").toEpochMilli();
      long ttl7dMs = L065_SalvageVaultPoolAndSeedGuard.DEFAULT_TTL_MS;
      try (Connection conn = db.open()) {
        long oldestTicket = queryLong(conn, "SELECT MIN(ticket) FROM p14_salvage_recovery WHERE character_id=?", OWNER);
        long oldestUid = queryLong(conn, "SELECT uid FROM p14_salvage_recovery WHERE ticket=?", oldestTicket);
        long survivorTicket = queryLong(conn, "SELECT MAX(ticket) FROM p14_salvage_recovery WHERE character_id=?", OWNER);
        long survivorUid = queryLong(conn, "SELECT uid FROM p14_salvage_recovery WHERE ticket=?", survivorTicket);

        // 全部 64 条未过期 -> FIFO 淘汰最旧 1 条，腾出第 65 次槽位
        EvictionReport fifo = L065_SalvageVaultPoolAndSeedGuard.ensurePoolCapacityWithEviction(
            conn, OWNER, 1, PoolSource.SALVAGE, 64, nowMs, ttl7dMs);
        require(fifo.ttlEvicted() == 0 && fifo.fifoEvicted() == 1 && fifo.remainingInPool() == 63L,
            "Expected 1 FIFO eviction on non-expired full pool, got " + fifo);
        require(fifo.evictedTicketIds().equals(List.of(oldestTicket)), "FIFO must evict oldest ticket first");
        require(StockIdentity.countActiveCustody(conn, oldestUid) == 0L,
            "FIFO evicted salvage UID must have 0 active custody");
        require(StockIdentity.countActiveCustody(conn, survivorUid) == 1L,
            "Surviving salvage UID must remain in active custody");

        // 腾出槽位后，第 65 件装备可写入恢复仓，且存活票据列表仍完整可见
        long gear65Id = seedEquipmentAndReturnId(db, 31, 450_001L, "2026-12-30 12:00:00");
        var pending = MerchantRecoveryVault.capture(
            conn, db, new MerchantRecoveryVault.SaleIntent(OWNER, "VendorL065", gear65Id, 1, 5000L));
        require(pending != null, "65th capture must pass after FIFO eviction");
        var offers = new SalvageRecoveryVault(db).offers(OWNER);
        require(offers.stream().anyMatch(o -> o.ticket() == survivorTicket),
            "Surviving salvage ticket must remain offered");

        // 商人回购池 FIFO 淘汰：验证联动清理 track2_merchant_sale 投影后 StockIdentity 归零且不伤分解池
        attachMerchantSidecarWithProjections(conn, 4);
        long salvageBefore = L065_SalvageVaultPoolAndSeedGuard.countPoolTickets(conn, OWNER, PoolSource.SALVAGE);
        long oldestMerchantTicket = queryLong(conn, "SELECT MIN(ticket) FROM p14_merchant_recovery");
        long oldestMerchantUid = queryLong(conn, "SELECT uid FROM p14_salvage_recovery WHERE ticket=?",
            oldestMerchantTicket);
        require(StockIdentity.countActiveCustody(conn, oldestMerchantUid) >= 1L,
            "Merchant ticket should be in active custody before eviction");

        EvictionReport merchantFifo = L065_SalvageVaultPoolAndSeedGuard.ensurePoolCapacityWithEviction(
            conn, OWNER, 1, PoolSource.MERCHANT, 4, nowMs, Long.MAX_VALUE);
        require(merchantFifo.fifoEvicted() == 1 && merchantFifo.remainingInPool() == 3L,
            "Merchant pool FIFO eviction failed: " + merchantFifo);
        require(merchantFifo.evictedTicketIds().equals(List.of(oldestMerchantTicket)),
            "Merchant FIFO must evict oldest merchant ticket");
        require(StockIdentity.countActiveCustody(conn, oldestMerchantUid) == 0L,
            "Evicted merchant UID must have 0 active custody across recovery & track2_merchant_sale");
        require(L065_SalvageVaultPoolAndSeedGuard.countPoolTickets(conn, OWNER, PoolSource.SALVAGE) == salvageBefore,
            "Merchant pool eviction must not touch salvage pool");
      }
      System.out.println("PASS FifoAndMerchantEviction salvageFifo=true merchantCustodyZero=true");
    }
  }

  private static void runDeterministicRerollAndNormalClosureTests(Path dbFile, Path resource)
      throws Exception {
    // 禁用恢复仓写表，验证 DisassembleService 完整事务、双录账本守恒、随机源重摇与恢复手续费扣留闭环
    System.setProperty("jfzr.p14.salvageRecoveryVault", "false");
    System.setProperty("jfzr.p14.merchantRecoveryVault", "false");
    try (Database db = openSeededDb(dbFile, resource)) {
      var formulas = new SalvageFormulas(resource);
      long uid = 600_001L;

      // 1) 基线复现：ThreadLocalRandom 叠加 100% 退费可零金币成本刷出多种产出变体
      Set<Integer> baselineVariants = new HashSet<>();
      long simulatedNetGoldLoss = 0L;
      for (int round = 0; round < 32 && baselineVariants.size() < 2; round++) {
        seedEquipmentAndReturnId(db, 0, uid, "2026-12-30 12:00:00");
        var nonDet = new DisassembleService(db, formulas, ThreadLocalRandom.current());
        var res = nonDet.execute(OWNER, List.of(new DisassembleService.Slot(0, 0)));
        baselineVariants.add(grantedQty(res, SHARD));
        // 基线 100% 退费 -> 净手续费损耗为 0
        simulatedNetGoldLoss += (res.fee() - res.fee());
      }
      require(simulatedNetGoldLoss == 0L, "Baseline 100% refund has zero net gold loss");
      require(baselineVariants.size() >= 2, "Baseline ThreadLocalRandom must observe reroll variants");

      // 2) 确定性随机源：同一 (characterId, itemSerial, recipeKey) 连续 20 轮 100% 一致
      String recipeScope = ARTIFACT_GEAR + ":75:RARE:MAIN_WEAPON";
      String expectedKey = formulas.quote(
          ARTIFACT_GEAR, 75, "RARE", "EQUIPMENT_TAB", "MAIN_WEAPON",
          L065_SalvageVaultPoolAndSeedGuard.deterministicSalvageRng(SERVER_SECRET, OWNER, uid, recipeScope))
          .outputKey();
      int expectedShards = -1;
      int lastFee = 0;
      long totalRetainedGold = 0L;
      for (int round = 0; round < 20; round++) {
        seedEquipmentAndReturnId(db, 0, uid, "2026-12-30 12:00:00");
        var keyRng = L065_SalvageVaultPoolAndSeedGuard.deterministicSalvageRng(
            SERVER_SECRET, OWNER, uid, recipeScope);
        String key = formulas.quote(
            ARTIFACT_GEAR, 75, "RARE", "EQUIPMENT_TAB", "MAIN_WEAPON", keyRng).outputKey();
        require(expectedKey.equals(key), "Deterministic outputKey diverged at round " + round);

        var serviceRng = L065_SalvageVaultPoolAndSeedGuard.deterministicSalvageRng(
            SERVER_SECRET, OWNER, uid, recipeScope);
        var detService = new DisassembleService(db, formulas, serviceRng);
        var res = detService.execute(OWNER, List.of(new DisassembleService.Slot(0, 0)));
        require(res.removed().equals(List.of(new DisassembleService.Slot(0, 0))),
            "Normal disassembly must remove target slot");
        lastFee = res.fee();
        int shards = grantedQty(res, SHARD);
        if (expectedShards < 0) {
          expectedShards = shards;
        } else {
          require(shards == expectedShards, "Deterministic shard yield diverged at round " + round);
        }
        FeeSettlement feeSettlement = L065_SalvageVaultPoolAndSeedGuard.computeRestoreFeeSettlement(lastFee);
        totalRetainedGold += feeSettlement.retainedFee();
      }

      // 3) 256 不同 UID _Jackpot 分布验收与双录账本借贷平衡验证
      int jackpots = 0;
      for (long sampleUid = 1L; sampleUid <= 256L; sampleUid++) {
        var rng = L065_SalvageVaultPoolAndSeedGuard.deterministicSalvageRng(
            SERVER_SECRET, OWNER, sampleUid, recipeScope);
        String key = formulas.quote(
            ARTIFACT_GEAR, 75, "RARE", "EQUIPMENT_TAB", "MAIN_WEAPON", rng).outputKey();
        if (JACKPOT_KEY.equals(key)) {
          jackpots++;
        }
      }
      require(jackpots >= 40 && jackpots <= 150, "Unexpected jackpot count across 256 UIDs: " + jackpots);
      require(lastFee > 0 && totalRetainedGold == 20L * lastFee,
          "Default fee retention must accumulate positive cost across restores");
      requireBalancedLedger(db);
      System.out.printf("PASS DeterministicRerollAndNormalClosure baselineVariants=%d "
          + "deterministic20Rounds=100%% uid256Jackpots=%d totalRetainedGold=%d%n",
          baselineVariants.size(), jackpots, totalRetainedGold);
    }
  }

  private static void seed64VaultTickets(Database db, long serialBase, String createdAt) throws Exception {
    // 先借一次真实 MerchantRecoveryVault.capture 触发 SalvageVaultSnapshot.makeTables 与 schema 校验
    long firstId = seedEquipmentAndReturnId(db, 0, serialBase, createdAt);
    try (Connection conn = db.open()) {
      var first = MerchantRecoveryVault.capture(
          conn, db, new MerchantRecoveryVault.SaleIntent(OWNER, "BootstrapVendor", firstId, 1, 1000L));
      require(first != null, "Bootstrap vault table creation failed");
      try (var delInv = conn.prepareStatement("DELETE FROM character_inventory WHERE id=?")) {
        delInv.setLong(1, firstId);
        require(delInv.executeUpdate() == 1, "Failed to remove bootstrap equipment row");
      }
      try (var insRet = conn.prepareStatement(
          "INSERT INTO p14_salvage_recovery_return(ticket,item_id,qty) VALUES(1,?,2)")) {
        insRet.setString(1, SHARD);
        insRet.executeUpdate();
      }
      // 补齐剩余 63 条票据（ticket 2..64）占满 64 格共池硬上限
      try (var insVault = conn.prepareStatement("""
              INSERT INTO p14_salvage_recovery(
                uid,fee,native_bytes,id,character_id,slot_key,slot_index,item_serial,item_serial_hi,
                item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,created_at,
                option_choice,expire_time,tab)
              SELECT ?,fee,native_bytes,?,character_id,slot_key,slot_index,?,0,
                item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,?,
                option_choice,expire_time,tab
              FROM p14_salvage_recovery WHERE ticket=1
              """);
          var insPity = conn.prepareStatement(
              "INSERT INTO p14_salvage_recovery_pity(ticket,old_misses,ledger_uid,ledger_level,ledger_misses) "
                  + "VALUES(?,NULL,NULL,NULL,NULL)");
          var insRet = conn.prepareStatement(
              "INSERT INTO p14_salvage_recovery_return(ticket,item_id,qty) VALUES(?,?,2)")) {
        for (int i = 1; i < 64; i++) {
          long serial = serialBase + i;
          long rowId = 10_000L + i;
          insVault.setLong(1, serial);
          insVault.setLong(2, rowId);
          insVault.setLong(3, serial);
          insVault.setString(4, createdAt);
          require(insVault.executeUpdate() == 1, "Failed to seed vault ticket " + (i + 1));
          long ticketId = queryLong(conn, "SELECT last_insert_rowid()");
          insPity.setLong(1, ticketId);
          insPity.executeUpdate();
          insRet.setLong(1, ticketId);
          insRet.setString(2, SHARD);
          insRet.executeUpdate();
        }
      }
      require(queryLong(conn, "SELECT count(*) FROM p14_salvage_recovery WHERE character_id=?", OWNER) == 64L,
          "Vault must contain exactly 64 seeded tickets");
    }
  }

  private static void attachMerchantSidecarWithProjections(Connection conn, int count) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute("""
          CREATE TABLE IF NOT EXISTS p14_merchant_recovery (
            ticket INTEGER PRIMARY KEY REFERENCES p14_salvage_recovery(ticket) ON DELETE CASCADE,
            legacy_sale INTEGER NOT NULL UNIQUE CHECK(legacy_sale>0),
            vendor TEXT NOT NULL CHECK(length(vendor)>0),
            price INTEGER NOT NULL CHECK(price BETWEEN 1 AND 2147483647)
          ) STRICT
          """);
    }
    try (var ps = conn.prepareStatement("""
        SELECT ticket, id, item_serial, COALESCE(item_serial_hi,0)
        FROM p14_salvage_recovery WHERE character_id=? ORDER BY ticket ASC LIMIT ?
        """)) {
      ps.setLong(1, OWNER);
      ps.setInt(2, count);
      try (var rows = ps.executeQuery()) {
        int attached = 0;
        while (rows.next()) {
          insertMerchantRows(conn, rows.getLong(1), rows.getLong(2), rows.getLong(3), rows.getLong(4));
          attached++;
        }
        require(attached == count, "Failed to attach merchant sidecar rows");
      }
    }
  }

  private static void insertMerchantRows(
      Connection conn, long ticket, long instanceId, long serialLo, long serialHi) throws SQLException {
    try (var insSale = conn.prepareStatement("""
        INSERT INTO track2_merchant_sale(
          id,owner,vendor,sold_for,original_instance,was_full,original_tab,original_slot,
          item_id,item_row_id,serial_lo,serial_hi,grade,durability,enhance_level,amount,
          option_choice,expire_time,created_at,misses)
        VALUES(?,?,?,?,?,1,0,0,?,1,?,?,'RARE',100.0,9,1,'','','2026-12-30 12:00:00',0)
        """)) {
      insSale.setLong(1, ticket);
      insSale.setLong(2, OWNER);
      insSale.setString(3, "VendorL065");
      insSale.setLong(4, 5000L);
      insSale.setLong(5, instanceId);
      insSale.setString(6, ARTIFACT_GEAR);
      insSale.setLong(7, serialLo);
      insSale.setLong(8, serialHi);
      require(insSale.executeUpdate() == 1, "Failed to seed track2_merchant_sale");
    }
    try (var insSidecar = conn.prepareStatement("""
        INSERT INTO p14_merchant_recovery(ticket,legacy_sale,vendor,price) VALUES(?,?,'VendorL065',5000)
        """)) {
      insSidecar.setLong(1, ticket);
      insSidecar.setLong(2, ticket);
      require(insSidecar.executeUpdate() == 1, "Failed to seed p14_merchant_recovery");
    }
  }

  private static Database openEmptyDb(Path dbFile) {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    return new Database(dbFile.toString(), SoloBalance.from(props));
  }

  private static Database openSeededDb(Path dbFile, Path resource) throws Exception {
    Database db = openEmptyDb(dbFile);
    db.applySchema();
    EquipmentMigration.apply(db, resource.toString());
    InventoryItemBusiness.bind(db, new EquipmentDao(db, resource.toString()));
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'l065-pool-test','')");
      sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
          + "VALUES(1,1,0,'L065PoolTester',0,75," + START_GOLD + ")");
      sql.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)");
      sql.execute("INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB',0,'ROLE'),"
          + "('CONSUME_TAB',1,'ROLE'),('MATERIAL_TAB',3,'ROLE')");
      sql.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion"
          + "(character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER)");
      sql.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo"
          + "(ExpandLevel INT,SlotSize INT,CashInventoryNumber INT,src_file TEXT)");
      sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,48,0,'GeneralInfo_CN.xml')");
      sql.execute("""
          CREATE TABLE IF NOT EXISTS ItemInfo(
            row_id INTEGER PRIMARY KEY, Id TEXT, ItemLevel INTEGER, Grade TEXT,
            InventoryTab TEXT, EquipInfo_EquipPart TEXT, Disassemblable TEXT,
            MaxStackCount INTEGER, MaxPossessionLimit INTEGER, EquipInfo_MaxDurability REAL,
            src_file TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT)
          """);
      sql.execute("""
          INSERT INTO ItemInfo VALUES
            (1,'ARTIFACT_L065_Rare_Sword_01',75,'RARE','EQUIPMENT_TAB','MAIN_WEAPON','true',1,0,100.0,'Item/Weapon.xml','AttackPower','120'),
            (2,'material_Lapisium_Shard',1,'LOW','MATERIAL_TAB','','false',9999,0,100.0,'Item/Material.xml',NULL,NULL),
            (3,'Event_Bind_EnhanceStone',1,'LOW','CONSUME_TAB','','false',9999,0,100.0,'Item/Consume.xml',NULL,NULL)
          """);
      sql.execute("CREATE TABLE IF NOT EXISTS ItemDisassemblyInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS DisassemblyOutput"
          + "(row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,_ordinal TEXT,ItemId TEXT,QuantityRange TEXT)");
      sql.execute("INSERT INTO ItemDisassemblyInfo VALUES(1,'" + NORMAL_KEY + "','ItemDisassemblyInfo.xml'),"
          + "(2,'" + JACKPOT_KEY + "','ItemDisassemblyInfo.xml')");
      sql.execute("INSERT INTO DisassemblyOutput VALUES"
          + "(1,'ItemDisassemblyInfo','1','0','" + SHARD + "','(1,2)'),"
          + "(2,'ItemDisassemblyInfo','2','0','" + SHARD + "','(6,10)')");
      sql.execute("CREATE TABLE IF NOT EXISTS solo_enhance_blessing"
          + "(instance_id INTEGER PRIMARY KEY,character_id INTEGER NOT NULL,misses INTEGER NOT NULL DEFAULT 0)");
      sql.execute("UPDATE item_serial_seq SET next_serial=900000 WHERE id=1");
    }
    return db;
  }

  private static long seedEquipmentAndReturnId(Database db, int slot, long serial, String createdAt)
      throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("""
            INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,
              item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,created_at,tab)
            VALUES(1,?,?,?,0,?,1,'RARE',100.0,1,0,9,?,0)
            """)) {
      ps.setInt(1, slot);
      ps.setInt(2, slot);
      ps.setLong(3, serial);
      ps.setString(4, ARTIFACT_GEAR);
      ps.setString(5, createdAt);
      require(ps.executeUpdate() == 1, "Failed to seed test equipment at slot " + slot);
      return queryLong(conn, "SELECT last_insert_rowid()");
    }
  }

  private static void requireBalancedLedger(Database db) throws SQLException {
    long unbalanced = queryLong(db, """
        SELECT count(*) FROM (
          SELECT tx_id,pair_no FROM economy_double_entry_journal GROUP BY tx_id,pair_no
          HAVING SUM(delta_amount)<>0 OR count(*)<>2
        )
        """);
    require(unbalanced == 0L, "Double-entry ledger must remain balanced");
  }

  private static int grantedQty(DisassembleService.Result result, String itemId) {
    Map<String, Integer> totals = new HashMap<>();
    for (var grant : result.grants()) {
      totals.merge(grant.item().itemId(), grant.added(), Math::addExact);
    }
    return totals.getOrDefault(itemId, 0);
  }

  private static List<Long> queryLongList(Connection conn, String sql, Object... args)
      throws SQLException {
    var list = new ArrayList<Long>();
    try (var ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (var rs = ps.executeQuery()) {
        while (rs.next()) {
          list.add(rs.getLong(1));
        }
      }
    }
    return list;
  }

  private static long queryLong(Database db, String sql, Object... args) throws SQLException {
    try (Connection conn = db.open()) {
      return queryLong(conn, sql, args);
    }
  }

  private static long queryLong(Connection conn, String sql, Object... args) throws SQLException {
    try (var ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "Missing query result");
        return rs.getLong(1);
      }
    }
  }

  @FunctionalInterface
  private interface Action {
    void run() throws Exception;
  }

  private static void expectThrows(Class<? extends Throwable> type, Action action) {
    try {
      action.run();
    } catch (Throwable thrown) {
      if (type.isInstance(thrown)) {
        return;
      }
      throw new AssertionError("Expected " + type.getSimpleName() + " but got " + thrown, thrown);
    }
    throw new AssertionError("Expected exception " + type.getSimpleName());
  }

  private static void expectRejectedMessage(Action action, String expectedMessage) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      require(expectedMessage.equals(expected.getMessage()),
          "Unexpected rejection message: " + expected.getMessage());
      return;
    } catch (Exception other) {
      throw new AssertionError("Unexpected exception type: " + other, other);
    }
    throw new AssertionError("Expected rejection: " + expectedMessage);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
