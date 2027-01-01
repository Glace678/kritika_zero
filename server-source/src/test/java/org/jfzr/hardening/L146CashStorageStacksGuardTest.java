// 【职责】验证 CashStorageStacks 的 UTC 购买时间过期比对、非正数堆叠防护与 64 位序列号高低位落库。
// 【上下游】隔离临时 SQLite 夹具 -> CashStorageStacks 内部方法；不触碰真实存档或外部依赖。
// 【不变量】purchased_at+expire_product 按 UTC 比对、expire_at 保持东八区口径、非正数量/上限 fail-closed、64 位序列号高低位无损往返。
// 【验证入口】构建 server.jar 后编译并运行 org.jfzr.hardening.L146CashStorageStacksGuardTest。
package org.jfzr.hardening;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.TimeZone;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.FeatureDb;

public final class L146CashStorageStacksGuardTest {
  private static final String TARGET_CLASS = "org.jfzr.feature.CashStorageStacks";

  private L146CashStorageStacksGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path root = args.length > 0
        ? Files.createDirectories(Path.of(args[0]))
        : Files.createTempDirectory("l146-cash-storage-guards-");
    verifyPurchasedAtUtcExpiryWindow(root.resolve("utc-expiry.sqlite"));
    verifyExplicitExpireAtUsesAsiaShanghai(root.resolve("shanghai-expire-at.sqlite"));
    verifyNonPositiveNumberAndCapGuards(root.resolve("non-positive-guards.sqlite"));
    verifyHigh64BitSerialRoundTrip(root.resolve("serial-64bit.sqlite"));
    verifyLegacySchemaWithoutSerialHi(root.resolve("legacy-no-serial-hi.sqlite"));
    System.out.println("PASS L146CashStorageStacksGuardTest");
  }

  private static void verifyPurchasedAtUtcExpiryWindow(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE cash_product(product_id TEXT PRIMARY KEY,category TEXT,expire_product INT)");
        st.execute("INSERT INTO cash_product VALUES('EV_1D','EVENT',1)");
        st.execute("""
            CREATE TABLE character_cash_storage(
              id INTEGER PRIMARY KEY,character_id INT,status TEXT,tab TEXT,
              expire_at TEXT,purchased_at TEXT,product_id TEXT)
            """);
        st.execute("""
            INSERT INTO character_cash_storage(id,character_id,status,tab,expire_at,purchased_at,product_id)
            VALUES
              (1,11,'STORED','EVENT','','2026-06-01 00:00:00','EV_1D'),
              (2,11,'STORED','EVENT','','2026-06-01T00:00:00Z','EV_1D'),
              (3,11,'STORED','EVENT','','2026-06-01T08:00:00+08:00','EV_1D'),
              (4,11,'STORED','EVENT','','not-a-valid-date','EV_1D')
            """);
      }
      Method deleteExpired = findMethod(
          "deleteExpiredEventProducts", P12WaveStateDao.class, int.class, long.class);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      long hour17 = Instant.parse("2026-06-01T17:00:00Z").toEpochMilli();
      int deletedAt17h = (Integer) deleteExpired.invoke(null, dao, 11, hour17);
      require(deletedAt17h == 0,
          "UTC 第 17 小时（东八区第 25 小时）不应误删，实际删除: " + deletedAt17h);
      require(storedIds(db, 11).equals(List.of(1L, 2L, 3L, 4L)),
          "第 17 小时所有活动道具均应保留");

      long after24h = Instant.parse("2026-06-02T00:00:01Z").toEpochMilli();
      int deletedAfter24h = (Integer) deleteExpired.invoke(null, dao, 11, after24h);
      require(deletedAfter24h == 3,
          "满 24 小时后应清理 3 条有效购买时间记录，实际删除: " + deletedAfter24h);
      require(storedIds(db, 11).equals(List.of(4L)),
          "畸形 purchased_at 记录不应被误删，剩余: " + storedIds(db, 11));
    }
  }

  private static void verifyExplicitExpireAtUsesAsiaShanghai(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("""
            CREATE TABLE character_cash_storage(
              id INTEGER PRIMARY KEY,character_id INT,status TEXT,tab TEXT,
              expire_at TEXT,purchased_at TEXT,product_id TEXT)
            """);
        st.execute("""
            INSERT INTO character_cash_storage(id,character_id,status,tab,expire_at,purchased_at,product_id)
            VALUES
              (10,12,'STORED','EVENT','2026-06-01 05:00:00','','ev_a'),
              (11,12,'STORED','EVENT','2026-06-01 09:00:00','','ev_b')
            """);
      }
      Method deleteExpired = findMethod(
          "deleteExpiredEventProducts", P12WaveStateDao.class, int.class, long.class);
      TimeZone previousTz = TimeZone.getDefault();
      try {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        long nowMillis = Instant.parse("2026-06-01T00:30:00Z").toEpochMilli();
        int deleted = (Integer) deleteExpired.invoke(null, new P12WaveStateDao(db), 12, nowMillis);
        require(deleted == 1, "显式 expire_at 应保持东八区口径并删除 1 条，实际: " + deleted);
        require(storedIds(db, 12).equals(List.of(11L)), "仅未过期的 id=11 应保留");
      } finally {
        TimeZone.setDefault(previousTz);
      }
    }
  }

  private static void verifyNonPositiveNumberAndCapGuards(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedInventorySchema(db, true);
      FeatureDb featureDb = new FeatureDb(db);
      Method transfer = findMethod(
          "transferStorageStacksWithSerials",
          FeatureDb.class, Connection.class, long.class, long.class, String.class, int.class);
      Method insertRemaining = findMethod(
          "insertRemainingCashStorage",
          Connection.class, long.class, int.class, long.class, String.class,
          int.class, int.class, int.class, List.class);
      try (Connection conn = db.open()) {
        Object zeroTransfer = transfer.invoke(null, featureDb, conn, 21L, 1L, "EventBox", 0);
        Object negTransfer = transfer.invoke(null, featureDb, conn, 21L, 1L, "EventBox", -3);
        require(zeroTransfer == null, "number == 0 时必须返回 null");
        require(negTransfer == null, "number < 0 时必须返回 null");

        List<Object> grants = new ArrayList<>();
        boolean capZero = (Boolean) insertRemaining.invoke(
            null, conn, 21L, 1, 1L, "EventBox", 8, 0, 5, grants);
        boolean capNeg = (Boolean) insertRemaining.invoke(
            null, conn, 21L, 1, 1L, "EventBox", 8, -2, 5, grants);
        boolean emptyRem = (Boolean) insertRemaining.invoke(
            null, conn, 21L, 1, 1L, "EventBox", 8, 0, 0, grants);
        require(!capZero, "cap == 0 且 remaining > 0 必须返回 false");
        require(!capNeg, "cap < 0 且 remaining > 0 必须返回 false");
        require(emptyRem, "remaining == 0 应早退返回 true");
        require(grants.isEmpty(), "被拒绝调用不得产生任何 grant");
        require(inventoryRowCount(conn, 21L) == 0, "异常参数拒绝后背包必须零写入");
      }
    }
  }

  private static void verifyHigh64BitSerialRoundTrip(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedInventorySchema(db, true);
      long serialA = (5L << 32) | 0x8000_0019L;
      long serialB = (7L << 32) | 0x0000_0042L;
      Method insertWithSerial = findMethod(
          "insertCashStorageStackWithSerial",
          Connection.class, long.class, int.class, long.class, String.class,
          int.class, int.class, long.class);
      Method backfill = findMethod(
          "backfillStackSerial",
          Connection.class, long.class, long.class, int.class, int.class, int.class, long.class);
      Method partialStacks = findMethod(
          "partialStacks",
          Connection.class, long.class, int.class, long.class, String.class, int.class, int.class);

      try (Connection conn = db.open()) {
        try (Statement st = conn.createStatement()) {
          st.execute("""
              INSERT INTO character_inventory(
                id,character_id,slot_key,slot_index,item_serial,item_serial_hi,
                item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice)
              VALUES
                (501,31,0,0,100,3,'OtherItem',2,'LOW',100,1,0,1,''),
                (502,31,1,1,0,0,'EventBox',1,'LOW',100,2,0,1,'')
              """);
        }
        long inserted = (Long) insertWithSerial.invoke(
            null, conn, 31L, 1, 1L, "EventBox", 2, 3, serialA);
        require(inserted == serialA, "insertCashStorageStackWithSerial 返回值应等于原 64 位序列号");
        backfill.invoke(null, conn, 502L, 31L, 1, 2, 3, serialB);

        assertSerialColumns(conn, 31L, 2, 0x8000_0019L, 5);
        assertSerialColumns(conn, 31L, 1, 0x0000_0042L, 7);

        List<?> stacks = (List<?>) partialStacks.invoke(
            null, conn, 31L, 1, 1L, "EventBox", 8, 10);
        require(stacks.size() == 2, "应读回 2 个未满堆叠，实际: " + stacks.size());
        require(extractStackSerial(stacks.get(0)) == serialB,
            "slot 1 backfill 64 位序列号应完整重组");
        require(extractStackSerial(stacks.get(1)) == serialA,
            "slot 2 insert 64 位序列号应完整重组");
      }
    }
  }

  private static void verifyLegacySchemaWithoutSerialHi(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedInventorySchema(db, false);
      Method insertWithSerial = findMethod(
          "insertCashStorageStackWithSerial",
          Connection.class, long.class, int.class, long.class, String.class,
          int.class, int.class, long.class);
      Method backfill = findMethod(
          "backfillStackSerial",
          Connection.class, long.class, long.class, int.class, int.class, int.class, long.class);
      Method partialStacks = findMethod(
          "partialStacks",
          Connection.class, long.class, int.class, long.class, String.class, int.class, int.class);
      try (Connection conn = db.open()) {
        try (Statement st = conn.createStatement()) {
          st.execute("""
              INSERT INTO character_inventory(
                id,character_id,slot_key,slot_index,item_serial,
                item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice)
              VALUES(601,41,0,0,0,'EventBox',1,'LOW',100,2,0,1,'')
              """);
        }
        long serial = (Long) insertWithSerial.invoke(null, conn, 41L, 1, 1L, "EventBox", 1, 3, 888L);
        backfill.invoke(null, conn, 601L, 41L, 1, 2, 2, 777L);
        List<?> stacks = (List<?>) partialStacks.invoke(
            null, conn, 41L, 1, 1L, "EventBox", 8, 10);
        require(stacks.size() == 2, "旧表无 item_serial_hi 时应正常读回 2 个堆叠");
        require(extractStackSerial(stacks.get(0)) == 777L, "旧表 backfill 低 32 位应一致");
        require(extractStackSerial(stacks.get(1)) == serial, "旧表 insert 低 32 位应一致");
      }
    }
  }

  private static void seedInventorySchema(Database db, boolean withSerialHi) throws SQLException {
    String serialHiCol = withSerialHi ? "item_serial_hi INT DEFAULT 0," : "";
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,MaxStackCount INT,"
          + "InventoryTab TEXT,Grade TEXT,EquipInfo_MaxDurability TEXT)");
      st.execute("INSERT INTO ItemInfo VALUES(1,'EventBox',10,'BAG','LOW','100')");
      st.execute("CREATE TABLE inventory_tab_map(code TEXT,tab_value INT,scope TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES('BAG',1,'ROLE')");
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,level INT)");
      st.execute("INSERT INTO game_character VALUES(21,2),(31,2),(41,2)");
      st.execute("CREATE TABLE character_inventory_expansion(character_id INTEGER PRIMARY KEY,paid_expand_level INT)");
      st.execute("CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INT,SlotSize INT,CashInventoryNumber INT,src_file TEXT)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,8,0,'GeneralInfo_CN.xml')");
      st.execute("CREATE TABLE character_inventory("
          + "id INTEGER PRIMARY KEY,character_id INT,slot_key INT,slot_index INT,"
          + "item_serial INT," + serialHiCol + "item_id TEXT,item_row_id INT,grade TEXT,"
          + "durability REAL,stack_count INT,equipped INT,tab INT,option_choice TEXT DEFAULT '',"
          + "UNIQUE(character_id,tab,slot_index))");
    }
  }

  private static void assertSerialColumns(
      Connection conn, long characterId, int slotIndex, long expectedLo, int expectedHi)
      throws SQLException {
    String sql = "SELECT item_serial, item_serial_hi FROM character_inventory"
        + " WHERE character_id=? AND slot_index=?";
    try (var ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setInt(2, slotIndex);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "缺少 slot=" + slotIndex + " 的背包行");
        long actualLo = rs.getLong(1);
        int actualHi = rs.getInt(2);
        require(actualLo == expectedLo && actualHi == expectedHi,
            "slot=" + slotIndex + " 序列号拆分不匹配: lo=" + actualLo + ", hi=" + actualHi);
      }
    }
  }

  private static long extractStackSerial(Object stack) throws Exception {
    Method serialMethod = stack.getClass().getDeclaredMethod("serial");
    serialMethod.setAccessible(true);
    return (Long) serialMethod.invoke(stack);
  }

  private static int inventoryRowCount(Connection conn, long characterId) throws SQLException {
    try (var ps = conn.prepareStatement("SELECT COUNT(*) FROM character_inventory WHERE character_id=?")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static List<Long> storedIds(Database db, int characterId) throws SQLException {
    List<Long> ids = new ArrayList<>();
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT id FROM character_cash_storage WHERE character_id=? ORDER BY id")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          ids.add(rs.getLong(1));
        }
      }
    }
    return ids;
  }

  private static Method findMethod(String name, Class<?>... params) throws Exception {
    Class<?> clazz = Class.forName(TARGET_CLASS);
    Method method = clazz.getDeclaredMethod(name, params);
    method.setAccessible(true);
    return method;
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
