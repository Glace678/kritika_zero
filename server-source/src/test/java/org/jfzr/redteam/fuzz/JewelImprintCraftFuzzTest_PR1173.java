/* 【模块职责】L065 红队实弹靶场与守卫单测：复现 Probe 4a 零成本重摇与 Probe 4c 64 格锁死，并验证守卫胶囊及外挂目录套利扫描器。
 * 【上游入口与下游输出】独立 main 在隔离临时 SQLite 库与 resource-minimal 公式上运行；可选挂载外部原版目录执行 RecipeCodex<->SalvageFormulas 闭环扫描。
 * 【线程模型与不变量】单进程独占临时库；不修改存量生产代码与玩家存档；外部完整原版目录未挂载时明确跳过并提示参数，绝不虚报结果。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 L065_SalvageVaultGuard_PR1173 或分解回购逻辑后必须执行本靶场确保全绿。
 */
package org.jfzr.redteam.fuzz;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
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
import org.jfzr.economy.SalvageFormulas;
import org.jfzr.economy.SalvageRecoveryVault;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.redteam.guards.L065_SalvageVaultGuard_PR1173;

public final class JewelImprintCraftFuzzTest_PR1173 {
  private static final long OWNER = 1L;
  private static final long START_GOLD = 2_000_000L;
  private static final String ARTIFACT_GEAR = "ARTIFACT_L065_Rare_Sword_01";
  private static final String NORMAL_KEY = "Break_RARE_Artifact_01";
  private static final String JACKPOT_KEY = "Break_RARE_Artifact_01_Jackpot";
  private static final String SHARD = "material_Lapisium_Shard";
  private static final String STONE = "Event_Bind_EnhanceStone";
  private static final byte[] SERVER_SECRET =
      "l065-salvage-vault-hmac-secret-v1".getBytes(StandardCharsets.UTF_8);

  private JewelImprintCraftFuzzTest_PR1173() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.p14.salvageRecoveryVault", "true");
    Path resource = resolveResourceRoot(args);
    Path tempDir = Files.createTempDirectory("jfzr-l065-redteam-");
    runGuardUnitTests(tempDir.resolve("guard-unit.db"));
    runProbe4aZeroCostRerollAndDeterministicGuard(tempDir.resolve("probe4a.db"), resource);
    runProbe4cCapacityLockoutAndPoolPurge(tempDir.resolve("probe4c.db"), resource);
    runExternalCatalogArbitrageScanner(resource);
    System.out.println("PASS JewelImprintCraftFuzzTest_PR1173 probe4a=true probe4c=true guardUnit=true");
  }

  private static Path resolveResourceRoot(String[] args) {
    String configured = args.length > 0 ? args[0] : System.getProperty("jfzr.test.resources");
    Path path = configured != null && !configured.isBlank()
        ? Path.of(configured)
        : Path.of("resource-minimal");
    return path.toAbsolutePath().normalize();
  }

  private static void runGuardUnitTests(Path dbFile) throws Exception {
    expectThrows(IllegalArgumentException.class,
        () -> L065_SalvageVaultGuard_PR1173.deterministicSalvageRng(null, 1001L));
    expectThrows(IllegalArgumentException.class,
        () -> L065_SalvageVaultGuard_PR1173.deterministicSalvageRng(new byte[0], 1001L));
    expectThrows(IllegalArgumentException.class,
        () -> L065_SalvageVaultGuard_PR1173.deterministicSalvageRng(SERVER_SECRET, 0L));

    SplittableRandom first = L065_SalvageVaultGuard_PR1173.deterministicSalvageRng(SERVER_SECRET, 999_001L);
    SplittableRandom replay = L065_SalvageVaultGuard_PR1173.deterministicSalvageRng(SERVER_SECRET, 999_001L);
    SplittableRandom otherSecret = L065_SalvageVaultGuard_PR1173.deterministicSalvageRng(
        "other-secret-key".getBytes(StandardCharsets.UTF_8), 999_001L);
    for (int i = 0; i < 8; i++) {
      require(first.nextLong() == replay.nextLong(), "Deterministic RNG diverged for same UID");
    }
    require(L065_SalvageVaultGuard_PR1173.deterministicSalvageRng(SERVER_SECRET, 999_001L).nextLong()
        != otherSecret.nextLong(), "Different secrets must derive distinct seeds");

    try (Database db = openEmptyDb(dbFile); Connection conn = db.open()) {
      require(L065_SalvageVaultGuard_PR1173.countPoolTickets(conn, OWNER, false) == 0L, "Empty DB salvage count");
      require(L065_SalvageVaultGuard_PR1173.countPoolTickets(conn, OWNER, true) == 0L, "Empty DB merchant count");
      require(L065_SalvageVaultGuard_PR1173.purgeExpiredOrDismissTickets(conn, OWNER, Long.MAX_VALUE) == 0,
          "Empty DB purge count");
      expectThrows(IllegalArgumentException.class,
          () -> L065_SalvageVaultGuard_PR1173.countPoolTickets(conn, 0L, false));
      expectThrows(IllegalArgumentException.class,
          () -> L065_SalvageVaultGuard_PR1173.purgeExpiredOrDismissTickets(conn, OWNER, -1L));
      try (Statement st = conn.createStatement()) {
        st.execute("PRAGMA foreign_keys = OFF");
      }
      expectThrows(SQLException.class,
          () -> L065_SalvageVaultGuard_PR1173.purgeExpiredOrDismissTickets(conn, OWNER, Long.MAX_VALUE));
    }
  }

  private static void runProbe4aZeroCostRerollAndDeterministicGuard(Path dbFile, Path resource)
      throws Exception {
    try (Database db = openSeededDb(dbFile, resource)) {
      var formulas = new SalvageFormulas(resource);
      var vault = new SalvageRecoveryVault(db);
      seedEquipment(db, 0, 100_001L, "2026-01-01 00:00:00");

      // 1) Probe 4a 基线复现：ThreadLocalRandom + 100% 退费可零金币成本重摇出不同产物数量
      Set<Integer> baselineShardCounts = new HashSet<>();
      long goldStart = queryLong(db, "SELECT gold FROM game_character WHERE id=?", OWNER);
      for (int round = 0; round < 32 && baselineShardCounts.size() < 2; round++) {
        var nonDetService = new DisassembleService(db, formulas, ThreadLocalRandom.current());
        var res = nonDetService.execute(OWNER, List.of(new DisassembleService.Slot(0, 0)));
        baselineShardCounts.add(grantedQty(res, SHARD));
        long ticket = vault.offers(OWNER).getFirst().ticket();
        vault.restore(OWNER, ticket);
      }
      long goldAfterBaseline = queryLong(db, "SELECT gold FROM game_character WHERE id=?", OWNER);
      require(goldAfterBaseline == goldStart, "Probe 4a baseline should refund 100% fee");
      require(baselineShardCounts.size() >= 2,
          "Probe 4a baseline should observe rerolled yields via ThreadLocalRandom");

      // 2) 守卫验证：同一装备 UID 经“分解 -> 恢复 -> 再分解”10 轮产出 outputKey 与材料数量 100% 恒定
      long uid = 100_001L;
      String expectedKey = formulas.quote(
          ARTIFACT_GEAR, 75, "RARE", "EQUIPMENT_TAB", "MAIN_WEAPON",
          L065_SalvageVaultGuard_PR1173.deterministicSalvageRng(SERVER_SECRET, uid)).outputKey();
      int expectedShards = -1;
      for (int round = 0; round < 10; round++) {
        var keyRng = L065_SalvageVaultGuard_PR1173.deterministicSalvageRng(SERVER_SECRET, uid);
        String roundKey = formulas.quote(
            ARTIFACT_GEAR, 75, "RARE", "EQUIPMENT_TAB", "MAIN_WEAPON", keyRng).outputKey();
        require(expectedKey.equals(roundKey), "Deterministic outputKey changed on round " + round);

        var serviceRng = L065_SalvageVaultGuard_PR1173.deterministicSalvageRng(SERVER_SECRET, uid);
        var detService = new DisassembleService(db, formulas, serviceRng);
        var res = detService.execute(OWNER, List.of(new DisassembleService.Slot(0, 0)));
        int shards = grantedQty(res, SHARD);
        if (expectedShards < 0) {
          expectedShards = shards;
        } else {
          require(shards == expectedShards, "Deterministic shard yield changed on round " + round);
        }
        long ticket = vault.offers(OWNER).getFirst().ticket();
        vault.restore(OWNER, ticket);
      }

      // 3) 分布验证：256 个不同 UID 的 _Jackpot 触发率应落在合理区间（理论 35%）
      int jackpots = 0;
      for (long sampleUid = 1L; sampleUid <= 256L; sampleUid++) {
        var rng = L065_SalvageVaultGuard_PR1173.deterministicSalvageRng(SERVER_SECRET, sampleUid);
        String key = formulas.quote(
            ARTIFACT_GEAR, 75, "RARE", "EQUIPMENT_TAB", "MAIN_WEAPON", rng).outputKey();
        if (JACKPOT_KEY.equals(key)) {
          jackpots++;
        }
      }
      require(jackpots >= 40 && jackpots <= 150,
          "Unexpected jackpot distribution across 256 distinct UIDs: " + jackpots);
      System.out.printf("PASS Probe4a baselineRerollVariants=%d deterministic10Rounds=100%% "
          + "uid256Jackpots=%d%n", baselineShardCounts.size(), jackpots);
    }
  }

  private static void runProbe4cCapacityLockoutAndPoolPurge(Path dbFile, Path resource)
      throws Exception {
    try (Database db = openSeededDb(dbFile, resource)) {
      var formulas = new SalvageFormulas(resource);
      var service = new DisassembleService(db, formulas, new SplittableRandom(7));

      // 连续分解 64 件旧装备（2 批 x 32 件）占满硬上限
      for (int batch = 0; batch < 2; batch++) {
        var slots = new java.util.ArrayList<DisassembleService.Slot>();
        for (int slot = 0; slot < 32; slot++) {
          long serial = 200_000L + batch * 32L + slot;
          seedEquipment(db, slot, serial, "2025-01-01 00:00:00");
          slots.add(new DisassembleService.Slot(0, slot));
        }
        service.execute(OWNER, slots);
      }

      // 复现 Probe 4c：第 65 件装备被 64 格硬上限永久锁死
      seedEquipment(db, 0, 300_001L, "2026-12-30 12:00:00");
      expectRejectedMessage(
          () -> service.execute(OWNER, List.of(new DisassembleService.Slot(0, 0))),
          "Full salvage recovery vault");

      // 将前 4 条票据关联至 p14_merchant_recovery 模拟商人回购共池场景，验证分池隔离与清理保护
      try (Connection conn = db.open()) {
        attachMerchantSidecar(conn, 4);
        long salvageCount = L065_SalvageVaultGuard_PR1173.countPoolTickets(conn, OWNER, false);
        long merchantCount = L065_SalvageVaultGuard_PR1173.countPoolTickets(conn, OWNER, true);
        require(salvageCount == 60L && merchantCount == 4L,
            "Pool split mismatch: salvage=" + salvageCount + " merchant=" + merchantCount);
        L065_SalvageVaultGuard_PR1173.ensurePoolCapacity(
            conn, OWNER, 4, false, L065_SalvageVaultGuard_PR1173.DEFAULT_POOL_CAPACITY);
        L065_SalvageVaultGuard_PR1173.ensurePoolCapacity(
            conn, OWNER, 60, true, L065_SalvageVaultGuard_PR1173.DEFAULT_POOL_CAPACITY);

        // 截止时间早于 2025-01-01 时不得误删任何凭据
        long beforeCutoff = java.time.Instant.parse("2024-12-31T00:00:00Z").toEpochMilli();
        require(L065_SalvageVaultGuard_PR1173.purgeExpiredOrDismissTickets(conn, OWNER, beforeCutoff) == 0,
            "Future-only tickets must not be purged before cutoff");

        // 显式注销商人池凭据必须被拒绝（0 行受影响），显式注销分解池单条凭据应成功
        long merchantTicket = queryLong(conn, "SELECT MIN(ticket) FROM p14_merchant_recovery");
        require(L065_SalvageVaultGuard_PR1173.dismissTicket(conn, OWNER, merchantTicket) == 0,
            "Merchant ticket must not be dismissed by salvage guard");
        long salvageTicket = queryLong(conn, """
            SELECT MIN(v.ticket) FROM p14_salvage_recovery v
            WHERE v.character_id=?
              AND NOT EXISTS(SELECT 1 FROM p14_merchant_recovery m WHERE m.ticket=v.ticket)
            """, OWNER);
        require(L065_SalvageVaultGuard_PR1173.dismissTicket(conn, OWNER, salvageTicket) == 1,
            "Single salvage ticket dismiss failed");

        // 按 TTL 清理剩余超期分解凭据（保留商人回购池 4 条不动）
        long ttlCutoff = java.time.Instant.parse("2026-01-01T00:00:00Z").toEpochMilli();
        int purged = L065_SalvageVaultGuard_PR1173.purgeExpiredOrDismissTickets(conn, OWNER, ttlCutoff);
        require(purged == 59, "Expected 59 expired salvage tickets purged, got " + purged);
        require(L065_SalvageVaultGuard_PR1173.countPoolTickets(conn, OWNER, false) == 0L,
            "Salvage pool should be empty after TTL purge");
        require(L065_SalvageVaultGuard_PR1173.countPoolTickets(conn, OWNER, true) == 4L,
            "Merchant pool tickets must remain intact after salvage purge");
      }

      // 清理后第 65 次分解成功放行
      var result65 = service.execute(OWNER, List.of(new DisassembleService.Slot(0, 0)));
      require(result65.removed().size() == 1, "65th disassembly should succeed after purge");
      try (Connection conn = db.open()) {
        require(L065_SalvageVaultGuard_PR1173.countPoolTickets(conn, OWNER, false) == 1L,
            "65th salvage ticket should be recorded in salvage pool");
      }
      System.out.println("PASS Probe4c lockoutReproduced=true poolIsolated=true purgeCleared=60 "
          + "salvage65thAllowed=true");
    }
  }

  private static void runExternalCatalogArbitrageScanner(Path fallbackResource) throws Exception {
    String catalogProp = System.getProperty("jfzr.l065.catalogResource");
    String staticDbProp = System.getProperty("jfzr.l065.staticDb");
    if (catalogProp == null || catalogProp.isBlank()) {
      System.out.println("SKIP RecipeCodex<->SalvageFormulas full-catalog arbitrage scan: "
          + "external catalog not mounted (missing ShopInfoList.xml / ItemInfo*.xml / "
          + "ItemDisassemblyInfo_CN.xml). Mount with -Djfzr.l065.catalogResource=<ResourceDir> "
          + "and optional -Djfzr.l065.staticDb=<jfzr.db>");
      return;
    }
    Path catalogRoot = Path.of(catalogProp).toAbsolutePath().normalize();
    Path dbDir = catalogRoot.resolve("Common/Database");
    boolean hasShop = Files.isRegularFile(dbDir.resolve("ShopInfoList.xml"));
    boolean hasDisassembly = Files.isRegularFile(dbDir.resolve("ItemDisassemblyInfo_CN.xml"));
    if (!hasShop || !hasDisassembly) {
      System.out.println("SKIP RecipeCodex<->SalvageFormulas full-catalog arbitrage scan: "
          + "incomplete external catalog at " + catalogRoot
          + " (ShopInfoList.xml=" + hasShop + ", ItemDisassemblyInfo_CN.xml=" + hasDisassembly + ")");
      return;
    }
    scanMountedCatalog(catalogRoot, staticDbProp, fallbackResource);
  }

  private static void scanMountedCatalog(Path catalogRoot, String staticDbProp, Path fallback)
      throws Exception {
    var formulas = new SalvageFormulas(
        Files.isDirectory(catalogRoot.resolve("Common/Script/Formula")) ? catalogRoot : fallback);
    if (staticDbProp == null || staticDbProp.isBlank() || !Files.isRegularFile(Path.of(staticDbProp))) {
      System.out.println("SKIP RecipeCodex<->SalvageFormulas arbitrage valuation: "
          + "static DB not mounted (-Djfzr.l065.staticDb=<jfzr.db>)");
      return;
    }
    String uri = Path.of(staticDbProp).toAbsolutePath().normalize().toUri().toASCIIString()
        + "?mode=ro&immutable=1";
    int scannedEquipments = 0;
    int positiveLoops = 0;
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + uri);
        var ps = conn.prepareStatement("""
            SELECT Id, ItemLevel, Grade, InventoryTab, EquipInfo_EquipPart
            FROM ItemInfo
            WHERE InventoryTab='EQUIPMENT_TAB' AND lower(COALESCE(Disassemblable,''))='true'
              AND COALESCE(EquipInfo_EquipPart,'')<>'' LIMIT 5000
            """);
        var rs = ps.executeQuery()) {
      while (rs.next()) {
        String id = rs.getString(1);
        int level = rs.getInt(2);
        String grade = rs.getString(3);
        String part = rs.getString(5);
        double sellPrice = formulas.equipmentPrice(level, grade);
        var quote = formulas.quote(id, level, grade, "EQUIPMENT_TAB", part, new SplittableRandom(1));
        scannedEquipments++;
        if (sellPrice > 0 && quote.fee() < 0) {
          positiveLoops++;
        }
      }
    }
    System.out.printf("PASS ExternalCatalogScan scannedEquipments=%d positiveLoops=%d%n",
        scannedEquipments, positiveLoops);
  }

  private static void attachMerchantSidecar(Connection conn, int count) throws SQLException {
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
        INSERT INTO p14_merchant_recovery(ticket, legacy_sale, vendor, price)
        SELECT ticket, ticket, 'VendorL065', 5000 FROM p14_salvage_recovery
        WHERE character_id=? ORDER BY ticket ASC LIMIT ?
        """)) {
      ps.setLong(1, OWNER);
      ps.setInt(2, count);
      require(ps.executeUpdate() == count, "Failed to attach merchant sidecar tickets");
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
      sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'l065-test','')");
      sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
          + "VALUES(1,1,0,'L065Tester',0,75," + START_GOLD + ")");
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
      sql.execute("UPDATE item_serial_seq SET next_serial=500000 WHERE id=1");
    }
    return db;
  }

  private static void seedEquipment(Database db, int slot, long serial, String createdAt)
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
    }
  }

  private static int grantedQty(DisassembleService.Result result, String itemId) {
    Map<String, Integer> totals = new HashMap<>();
    for (var grant : result.grants()) {
      totals.merge(grant.item().itemId(), grant.added(), Math::addExact);
    }
    return totals.getOrDefault(itemId, 0);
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
