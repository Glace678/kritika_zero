/* 【模块职责】验证 InventorySerialAllocator 七表跨表流转防撞、外部绕过写入水位跃迁、0xFFFFFFFFL 防溢出与单表 MAX+1 碰撞对比基线。
 * 【上游入口与下游输出】在隔离临时 SQLite 库中通过 Database 与 WriteTxn 驱动 InventorySerialAllocator 各公开契约方法。
 * 【线程模型与不变量】单进程独占临时数据库并在退出时清理；所有写操作均在 WriteTxn 写事务内完成，不修改真实存档或表结构。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 InventorySerialAllocator 或新增活跃物品托管表时同步扩展本契约测试并用 javac+java 运行。
 */

package org.jfzr.hardening;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventorySerialAllocator;
import org.jfzr.feature.WriteTxn;

public final class L131SerialAllocatorContractTest {
  private static final long MAX_LOW_SERIAL = InventorySerialAllocator.MAX_LOW_SERIAL;
  private static final long SPLIT_UID_BASE = 0x5000000000000001L;
  private static final List<String> EXTENDED_ESCROW_TABLES = List.of(
      "economy_escrow_enchants",
      "economy_escrow_pity",
      "economy_escrow_dye",
      "economy_escrow_instance_status",
      "economy_escrow_jewel_sockets",
      "economy_escrow_star_engrave",
      "economy_escrow_star_engrave_pieces",
      "economy_escrow_base_status",
      "economy_escrow_dice_reforge",
      "economy_escrow_given_name");
  private static final List<String> SIX_OFF_BAG_TABLES = List.of(
      "p14_salvage_recovery",
      "economy_auction_escrow",
      "mail_attachments",
      "trade_escrow_items",
      "auction_listings",
      "track2_merchant_sale");
  private static final List<String> FIVE_BYPASS_IGNORED_TABLES = List.of(
      "mail_attachments",
      "trade_escrow_items",
      "auction_listings",
      "p14_salvage_recovery",
      "track2_merchant_sale");
  private static final List<String> ALL_SEVEN_TABLES = List.of(
      "character_inventory",
      "p14_salvage_recovery",
      "economy_auction_escrow",
      "mail_attachments",
      "trade_escrow_items",
      "auction_listings",
      "track2_merchant_sale");

  private L131SerialAllocatorContractTest() {}

  public static void main(String[] args) throws Exception {
    int checks = 0;
    checks += verifySevenTableMigrationNoReuse();
    checks += verifyExternalBypassJumpAndAdvance();
    checks += verifyUpperBoundOverflowGuard();
    checks += verifySingleTableMaxPlusOneCollisionBaseline();
    checks += verifySplitUidIsolationAndGuardConstants();
    checks += verifyExtendedEscrowMetadataCoverage();
    System.out.printf("PASS L131SerialAllocatorContractTest checks=%d%n", checks);
  }

  private static int verifySevenTableMigrationNoReuse() throws Exception {
    int checks = 0;
    for (int i = 0; i < SIX_OFF_BAG_TABLES.size(); i++) {
      String targetTable = SIX_OFF_BAG_TABLES.get(i);
      long baseSerial = 10_000L + (i * 100L);
      checks += verifySingleTableMigration(targetTable, baseSerial, false);
      checks += verifySingleTableMigration(targetTable, baseSerial + 50L, true);
    }
    return checks;
  }

  private static int verifySingleTableMigration(
      String targetTable, long movedSerial, boolean dropSeqBeforeAllocate) throws Exception {
    try (TempDb fx = new TempDb("l131-migrate-")) {
      fx.seedInventoryRow(movedSerial - 1L, 0L);
      fx.seedInventoryRow(movedSerial, 0L);
      try (var tx = new WriteTxn(fx.conn)) {
        InventorySerialAllocator.ensureSchema(fx.conn);
        tx.commit();
      }
      fx.moveFromInventoryToTable(movedSerial, targetTable);
      if (dropSeqBeforeAllocate) {
        fx.exec("DROP TABLE item_serial_seq");
      }
      require(InventorySerialAllocator.isUidOccupied(fx.conn, 0L, movedSerial),
          "移入 " + targetTable + " 后 isUidOccupied 必须返回 true");
      long peeked = InventorySerialAllocator.peekNextLowSerial(fx.conn);
      require(peeked == movedSerial + 1L,
          "移入 " + targetTable + " 后 peekNextLowSerial 应为 " + (movedSerial + 1L) + "，实际=" + peeked);
      try (var tx = new WriteTxn(fx.conn)) {
        long next1 = InventorySerialAllocator.nextLowSerial(fx.conn);
        long next2 = InventorySerialAllocator.allocateUniqueLowSerial(fx.conn);
        require(next1 == movedSerial + 1L,
            "移入 " + targetTable + " 后 nextLowSerial 不得复用旧 UID: " + next1);
        require(next2 == movedSerial + 2L,
            "移入 " + targetTable + " 后 allocateUniqueLowSerial 应严格递增: " + next2);
        long persisted = fx.queryLong("SELECT next_serial FROM item_serial_seq WHERE id=1");
        require(persisted == movedSerial + 3L,
            "移入 " + targetTable + " 后 item_serial_seq 推进值错误: " + persisted);
        tx.commit();
      }
      return 5;
    }
  }

  private static int verifyExternalBypassJumpAndAdvance() throws Exception {
    try (TempDb fx = new TempDb("l131-bypass-")) {
      try (var tx = new WriteTxn(fx.conn)) {
        long first = InventorySerialAllocator.nextLowSerial(fx.conn);
        require(first == 1L, "初始分配应为 1，实际=" + first);
        tx.commit();
      }
      long seqBeforeBypass = fx.queryLong("SELECT next_serial FROM item_serial_seq WHERE id=1");
      require(seqBeforeBypass == 2L, "绕过写入前 item_serial_seq 应为 2，实际=" + seqBeforeBypass);

      // 模拟绕过路径直接写入高序列号到 character_inventory，未推进 item_serial_seq
      fx.seedInventoryRow(5_000L, 0L);
      require(fx.queryLong("SELECT next_serial FROM item_serial_seq WHERE id=1") == 2L,
          "模拟外部绕过写入不应预先修改 item_serial_seq");

      long peeked = InventorySerialAllocator.peekNextLowSerial(fx.conn);
      require(peeked == 5_001L, "只读探测应跃迁至 5001，实际=" + peeked);
      require(fx.queryLong("SELECT next_serial FROM item_serial_seq WHERE id=1") == 2L,
          "peekNextLowSerial 不得产生任何写操作");

      try (var tx = new WriteTxn(fx.conn)) {
        long jumped = InventorySerialAllocator.nextLowSerial(fx.conn);
        long unique = InventorySerialAllocator.allocateUniqueLowSerial(fx.conn);
        require(jumped == 5_001L, "绕过写入后 nextLowSerial 必须跃迁至 5001，实际=" + jumped);
        require(unique == 5_002L, "后续 allocateUniqueLowSerial 必须递增至 5002，实际=" + unique);
        long seqAfter = fx.queryLong("SELECT next_serial FROM item_serial_seq WHERE id=1");
        require(seqAfter == 5_003L, "跃迁后 item_serial_seq 必须推进至 5003，实际=" + seqAfter);
        tx.commit();
      }
      return 8;
    }
  }

  private static int verifyUpperBoundOverflowGuard() throws Exception {
    int checks = 0;
    checks += verifySequenceTableBoundaryOverflow();
    for (String table : ALL_SEVEN_TABLES) {
      checks += verifyPerTableUpperBoundRejection(table);
    }
    return checks;
  }

  private static int verifySequenceTableBoundaryOverflow() throws Exception {
    try (TempDb fx = new TempDb("l131-limit-seq-")) {
      try (var tx = new WriteTxn(fx.conn)) {
        InventorySerialAllocator.ensureSchema(fx.conn);
        fx.exec("UPDATE item_serial_seq SET next_serial=? WHERE id=1", MAX_LOW_SERIAL);
        long peeked = InventorySerialAllocator.peekNextLowSerial(fx.conn);
        require(peeked == MAX_LOW_SERIAL, "上界前 peek 应为 0xFFFFFFFFL");
        long last = InventorySerialAllocator.allocateUniqueLowSerial(fx.conn);
        require(last == MAX_LOW_SERIAL, "最后一次合法分配应返回 0xFFFFFFFFL，实际=" + last);
        long storedNext = fx.queryLong("SELECT next_serial FROM item_serial_seq WHERE id=1");
        require(storedNext == MAX_LOW_SERIAL + 1L,
            "分配 0xFFFFFFFFL 后 next_serial 必须落盘为 MAX_LOW_SERIAL+1L，实际=" + storedNext);
        assertSerialLimit(() -> InventorySerialAllocator.peekNextLowSerial(fx.conn), "peek 超上界");
        assertSerialLimit(() -> InventorySerialAllocator.nextLowSerial(fx.conn), "nextLowSerial 超上界");
        assertSerialLimit(
            () -> InventorySerialAllocator.allocateUniqueLowSerial(fx.conn), "allocateUnique 超上界");
        tx.commit();
      }
      return 6;
    }
  }

  private static int verifyPerTableUpperBoundRejection(String table) throws Exception {
    try (TempDb fx = new TempDb("l131-limit-tbl-")) {
      try (var tx = new WriteTxn(fx.conn)) {
        InventorySerialAllocator.ensureSchema(fx.conn);
        fx.exec("UPDATE item_serial_seq SET next_serial=10 WHERE id=1");
        tx.commit();
      }
      fx.insertActiveSerialIntoTable(table, MAX_LOW_SERIAL);
      assertSerialLimit(
          () -> InventorySerialAllocator.peekNextLowSerial(fx.conn), table + " 水位达上界 peek");
      try (var tx = new WriteTxn(fx.conn)) {
        assertSerialLimit(
            () -> InventorySerialAllocator.nextLowSerial(fx.conn), table + " 水位达上界 nextLowSerial");
        require(fx.queryLong("SELECT next_serial FROM item_serial_seq WHERE id=1") == 10L,
            table + " 拒绝溢出时不得篡改 item_serial_seq");
        tx.commit();
      }
      return 3;
    }
  }

  private static int verifySingleTableMaxPlusOneCollisionBaseline() throws Exception {
    int checks = 0;
    for (String ignoredTable : FIVE_BYPASS_IGNORED_TABLES) {
      try (TempDb fx = new TempDb("l131-baseline-")) {
        fx.seedInventoryRow(100L, 0L);
        fx.seedInventoryRow(101L, 0L);
        fx.moveFromInventoryToTable(101L, ignoredTable);

        // 对照基线：仅扫描 character_inventory 单表 MAX(item_serial)+1 会复现旧 UID 碰撞
        long naiveNext = fx.queryLong(
            "SELECT COALESCE(MAX(item_serial), 0) + 1 FROM character_inventory");
        require(naiveNext == 101L,
            "单表 MAX+1 对照组在移入 " + ignoredTable + " 后应复现回退值 101，实际=" + naiveNext);
        require(InventorySerialAllocator.isUidOccupied(fx.conn, 0L, naiveNext),
            "单表 MAX+1 返回的 101 已被 " + ignoredTable + " 占用，确认为 UID 碰撞");

        // 统一分配器：跨七表水位扫描不会碰撞
        try (var tx = new WriteTxn(fx.conn)) {
          long safeSerial = InventorySerialAllocator.allocateUniqueLowSerial(fx.conn);
          require(safeSerial == 102L,
              "统一分配器在移入 " + ignoredTable + " 后应分配 102，实际=" + safeSerial);
          require(!InventorySerialAllocator.isUidOccupied(fx.conn, 0L, safeSerial),
              "统一分配器返回序列号必须未被七表占用");
          tx.commit();
        }
        checks += 4;
      }
    }
    return checks;
  }

  private static int verifySplitUidIsolationAndGuardConstants() throws Exception {
    require(InventorySerialAllocator.MAX_LOW_SERIAL == 0xFFFFFFFFL, "MAX_LOW_SERIAL 常量错误");
    require(InventorySerialAllocator.SPLIT_UID_FLOOR_GUARD == 0x5000000000000000L,
        "SPLIT_UID_FLOOR_GUARD 常量错误");
    require(InventorySerialAllocator.SPLIT_UID_FLOOR_GUARD < SPLIT_UID_BASE,
        "SPLIT_UID_FLOOR_GUARD 必须严格小于 SPLIT_UID_BASE");
    try (TempDb fx = new TempDb("l131-split-")) {
      long splitLo = SPLIT_UID_BASE & MAX_LOW_SERIAL;
      long splitHi = (SPLIT_UID_BASE >>> 32) & MAX_LOW_SERIAL;
      fx.seedInventoryRow(splitLo, splitHi);
      require(InventorySerialAllocator.isUidOccupied(fx.conn, splitHi, splitLo),
          "拆分 UID 必须被 isUidOccupied 识别为已占用");
      require(!InventorySerialAllocator.isUidOccupied(fx.conn, 0L, splitLo),
          "高位拆分 UID 不得污染低 32 位占用判定");
      try (var tx = new WriteTxn(fx.conn)) {
        long s1 = InventorySerialAllocator.allocateUniqueLowSerial(fx.conn);
        long s2 = InventorySerialAllocator.allocateUniqueLowSerial(fx.conn);
        require(s1 == 1L && s2 == 2L, "存在拆分 UID 时低位分配仍须从 1 递增，实际=" + s1 + "," + s2);
        require(s2 < InventorySerialAllocator.SPLIT_UID_FLOOR_GUARD, "低位分配不得越界进入拆分号段");
        tx.commit();
      }
      return 7;
    }
  }

  private static int verifyExtendedEscrowMetadataCoverage() throws Exception {
    int checks = 0;
    for (int i = 0; i < EXTENDED_ESCROW_TABLES.size(); i++) {
      String table = EXTENDED_ESCROW_TABLES.get(i);
      long seededUid = 20_000L + (i * 10L);
      try (TempDb fx = new TempDb("l131-ext-")) {
        fx.exec("CREATE TABLE " + table + "(item_uid INTEGER NOT NULL)");
        fx.exec("INSERT INTO " + table + "(item_uid) VALUES(?)", seededUid);
        fx.exec("INSERT INTO " + table + "(item_uid) VALUES(?)", SPLIT_UID_BASE);
        require(InventorySerialAllocator.isUidOccupied(fx.conn, 0L, seededUid),
            table + " 中的低位 item_uid 必须被 isUidOccupied 识别");
        require(InventorySerialAllocator.peekNextLowSerial(fx.conn) == seededUid + 1L,
            table + " 必须抬升低位水位并忽略拆分高位 UID");
        try (var tx = new WriteTxn(fx.conn)) {
          long allocated = InventorySerialAllocator.allocateUniqueLowSerial(fx.conn);
          require(allocated == seededUid + 1L,
              table + " 分配结果应为 " + (seededUid + 1L) + "，实际=" + allocated);
          tx.commit();
        }
        checks += 3;
      }
    }
    return checks;
  }

  @FunctionalInterface
  private interface SqlLongSupplier {
    long get() throws SQLException;
  }

  private static void assertSerialLimit(SqlLongSupplier call, String label) throws SQLException {
    try {
      long value = call.get();
      throw new AssertionError(label + " 预期抛出 IllegalArgumentException，却返回 " + value);
    } catch (IllegalArgumentException expected) {
      require("Inventory serial limit".equals(expected.getMessage()),
          label + " 异常消息不匹配: " + expected.getMessage());
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static final class TempDb implements AutoCloseable {
    final Path dir;
    final Database db;
    final Connection conn;

    TempDb(String prefix) throws Exception {
      dir = Files.createTempDirectory(prefix);
      db = new Database(dir.resolve("contract.db").toString(), SoloBalance.from(new Properties()));
      conn = db.open();
      createSevenActiveTables();
    }

    private void createSevenActiveTables() throws SQLException {
      try (Statement st = conn.createStatement()) {
        createInventoryAndEscrowTables(st);
        createMailTradeAuctionAndSaleTables(st);
      }
    }

    private static void createInventoryAndEscrowTables(Statement st) throws SQLException {
      st.execute("""
          CREATE TABLE character_inventory(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            item_serial INTEGER NOT NULL,
            item_serial_hi INTEGER NOT NULL DEFAULT 0
          )
          """);
      st.execute("""
          CREATE TABLE p14_salvage_recovery(
            ticket INTEGER PRIMARY KEY AUTOINCREMENT,
            item_serial INTEGER NOT NULL,
            item_serial_hi INTEGER NOT NULL DEFAULT 0
          )
          """);
      st.execute("""
          CREATE TABLE economy_auction_escrow(
            oid INTEGER PRIMARY KEY AUTOINCREMENT,
            item_uid INTEGER NOT NULL UNIQUE
          )
          """);
    }

    private static void createMailTradeAuctionAndSaleTables(Statement st) throws SQLException {
      st.execute("""
          CREATE TABLE mail_attachments(
            attach_id INTEGER PRIMARY KEY AUTOINCREMENT,
            item_uid INTEGER NOT NULL,
            state TEXT NOT NULL
          )
          """);
      st.execute("""
          CREATE TABLE trade_escrow_items(
            escrow_id INTEGER PRIMARY KEY AUTOINCREMENT,
            item_uid INTEGER NOT NULL,
            state TEXT NOT NULL
          )
          """);
      st.execute("""
          CREATE TABLE auction_listings(
            listing_id INTEGER PRIMARY KEY AUTOINCREMENT,
            item_uid INTEGER NOT NULL,
            status TEXT NOT NULL
          )
          """);
      st.execute("""
          CREATE TABLE track2_merchant_sale(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            was_full INTEGER NOT NULL,
            serial_hi INTEGER NOT NULL DEFAULT 0,
            serial_lo INTEGER NOT NULL
          )
          """);
    }

    void seedInventoryRow(long serialLo, long serialHi) throws SQLException {
      exec("INSERT INTO character_inventory(item_serial, item_serial_hi) VALUES(?, ?)",
          serialLo, serialHi);
    }

    void moveFromInventoryToTable(long serialLo, String targetTable) throws SQLException {
      exec("DELETE FROM character_inventory WHERE item_serial=? AND item_serial_hi=0", serialLo);
      insertActiveSerialIntoTable(targetTable, serialLo);
    }

    void insertActiveSerialIntoTable(String table, long serialLo) throws SQLException {
      switch (table) {
        case "character_inventory" -> seedInventoryRow(serialLo, 0L);
        case "p14_salvage_recovery" ->
            exec("INSERT INTO p14_salvage_recovery(item_serial, item_serial_hi) VALUES(?, 0)", serialLo);
        case "economy_auction_escrow" ->
            exec("INSERT INTO economy_auction_escrow(item_uid) VALUES(?)", serialLo);
        case "mail_attachments" ->
            exec("INSERT INTO mail_attachments(item_uid, state) VALUES(?, 'HELD')", serialLo);
        case "trade_escrow_items" ->
            exec("INSERT INTO trade_escrow_items(item_uid, state) VALUES(?, 'HELD')", serialLo);
        case "auction_listings" ->
            exec("INSERT INTO auction_listings(item_uid, status) VALUES(?, 'ACTIVE')", serialLo);
        case "track2_merchant_sale" ->
            exec("INSERT INTO track2_merchant_sale(was_full, serial_hi, serial_lo) VALUES(1, 0, ?)", serialLo);
        default -> throw new IllegalArgumentException("Unsupported active table: " + table);
      }
    }

    void exec(String sql, Object... params) throws SQLException {
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        for (int i = 0; i < params.length; i++) {
          ps.setObject(i + 1, params[i]);
        }
        ps.executeUpdate();
      }
    }

    long queryLong(String sql) throws SQLException {
      try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
        require(rs.next(), "查询无结果: " + sql);
        return rs.getLong(1);
      }
    }

    @Override
    public void close() throws Exception {
      try {
        conn.close();
      } finally {
        try {
          db.close();
        } finally {
          deleteTree(dir);
        }
      }
    }

    private static void deleteTree(Path root) throws IOException {
      if (!Files.exists(root)) {
        return;
      }
      try (var stream = Files.walk(root)) {
        for (Path path : stream.sorted(Comparator.reverseOrder()).toList()) {
          Files.deleteIfExists(path);
        }
      }
    }
  }
}
