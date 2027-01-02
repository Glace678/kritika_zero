// 【模块职责】实弹单测验证 L079_DynamicInventorySerialGuard 的真实 item_serial 保真、金库取出移槽守恒、13 页容量帧及边界异常契约。
// 【上游入口与下游输出】在隔离临时 SQLite 库上执行 Database.applySchema + EquipmentMigration.apply，驱动 BankService、FeatureDb 与 L079_DynamicInventorySerialGuard。
// 【线程模型与不变量】每个用例独占临时目录与数据库；验证 0xF624 线缆序列号严格匹配 DB item_serial（绝不等于行主键 id），不触碰真实存档或网络。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行 server-source/build.py 后编译并执行本类，确认退出码为 0 且 4 组用例全部 PASS。
package org.jfzr.redteam.race;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.economy.BankService;
import org.jfzr.feature.FeatureConfig;
import org.jfzr.feature.FeatureDb;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L079_DynamicInventorySerialGuard;
import org.jfzr.util.SlotKey;

public final class L079_DynamicInventorySerialGuardTest {
  private static final long ACCOUNT_ID = 79L;
  private static final long CHAR_ID = 7901L;
  private static final String ACCOUNT = "l079_acct";
  private static final String CHAR_NAME = "L079SerialHero";
  private static final long PROBE_ROW_ID = 7L;
  private static final long PROBE_SERIAL = 90001234L;
  private static final int ROLE_CAP = 32;

  private record DecodedTable(
      int tab, String account, String characterName, int slotCount, Map<Integer, Long> slotSerials) {}

  private L079_DynamicInventorySerialGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l079-dynamic-serial-guard-");
    try {
      verifyNonEqualPrimaryKeyAndSerialMove(work.resolve("case1-serial.db"));
      verifyBankWithdrawAndSlotMoveConservation(work.resolve("case2-bank-move.db"));
      verifyEmptyBagAndMultiTabThirteenPages(work.resolve("case3-empty-multitab.db"));
      verifyBoundaryU32DirtySerialAndSqlFailure(work.resolve("case4-boundaries.db"));
      System.out.println(
          "PASS: L079_DynamicInventorySerialGuardTest"
              + " (slot1Serial=90001234, total63012=13, dbRowId!=wireSerial, all 4 suites verified)");
    } finally {
      deleteTree(work);
    }
  }

  private static void verifyNonEqualPrimaryKeyAndSerialMove(Path dbPath) throws Exception {
    try (Database db = openMigratedDb(dbPath)) {
      insertInventoryRow(
          db, PROBE_ROW_ID, CHAR_ID, 0, 0, PROBE_SERIAL, 11L, "EQ_EPIC_BLADE", 1001L, "EPIC", 85.0, 1, 0);

      Map<Integer, List<InventoryDao.Item>> beforeByTab =
          L079_DynamicInventorySerialGuard.loadDynamicInventoryByTab(db, CHAR_ID);
      List<InventoryDao.Item> tab0Items = beforeByTab.get(0);
      require(tab0Items != null && tab0Items.size() == 1, "tab 0 should have 1 item");
      InventoryDao.Item loaded = tab0Items.get(0);
      require(loaded.id() == PROBE_ROW_ID, "dbRowId must be 7");
      require(loaded.serial() == PROBE_SERIAL, "loaded serial must be 90001234");
      require(loaded.serialHi() == 11L, "loaded serialHi must be preserved");
      require("EPIC".equals(loaded.grade()), "loaded grade must be EPIC");
      require(Double.compare(loaded.durability(), 85.0) == 0, "loaded durability must be 85.0");

      FeatureDb featureDb = new FeatureDb(db);
      featureDb.swapSlots(CHAR_ID, 0, 0, 1);

      List<Packet> packets =
          L079_DynamicInventorySerialGuard.buildDynamicInventoryPackets(
              db, ACCOUNT, CHAR_NAME, CHAR_ID);
      require(packets.size() == 13, "total63012 must be 13, got " + packets.size());
      for (Packet packet : packets) {
        require(packet.opcode() == 63012, "all packets must have opcode 63012");
      }

      DecodedTable page0 = decode0xF624(packets.get(0).body());
      long slot0Serial = page0.slotSerials().getOrDefault(0, -1L);
      long slot1Serial = page0.slotSerials().getOrDefault(1, -1L);
      require(slot0Serial == 0L, "moved source slot 0 must now be empty (0)");
      require(slot1Serial == PROBE_SERIAL, "slot1Serial must equal 90001234, got " + slot1Serial);
      require(PROBE_ROW_ID != slot1Serial, "dbRowId must not equal wireSerial");
      L079_DynamicInventorySerialGuard.assertWireSerialMatchesDb(PROBE_SERIAL, slot1Serial);
      expectIllegalState(
          () -> L079_DynamicInventorySerialGuard.assertWireSerialMatchesDb(PROBE_SERIAL, PROBE_ROW_ID),
          "row id masquerading as wire serial must fail");

      System.out.printf(
          "PASS [1/4]: id=%d dbSerial=%d slot1Serial=%d total63012=%d dbRowId!=wireSerial%n",
          PROBE_ROW_ID, PROBE_SERIAL, slot1Serial, packets.size());
    }
  }

  private static void verifyBankWithdrawAndSlotMoveConservation(Path dbPath) throws Exception {
    try (Database db = openMigratedDb(dbPath)) {
      InventoryItemBusiness.bind(db, new EquipmentDao(db, null));
      insertInventoryRow(
          db, 5L, CHAR_ID, 0, 5, 90005000L, 0L, "EQ_EPIC_BLADE", 1001L, "EPIC", 100.0, 1, 0);
      BankService bank = new BankService(db);
      bank.initialize(CHAR_ID, 0);
      try (Connection conn = db.open();
          PreparedStatement ps =
              conn.prepareStatement(
                  "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,"
                      + "stack_count,enhance_level,grade,durability,option_choice)"
                      + " VALUES(?,?,?,?,?,?,1,0,'LEGEND',92.5,'')")) {
        ps.setLong(1, CHAR_ID);
        ps.setInt(2, 0);
        ps.setInt(3, 0);
        ps.setInt(4, 0);
        ps.setLong(5, 2001L);
        ps.setString(6, "EQ_BANK_RELIC");
        ps.executeUpdate();
      }

      BankService.WithdrawResult withdraw = bank.takeItem(CHAR_ID, 0, 0, 0, 1, 0, 0);
      require(withdraw.bagAfter() != null, "bank withdraw must credit bag slot 0");
      long dbRowId = withdraw.bagAfter().id();
      long dbSerialBeforeMove = queryItemSerialById(db, dbRowId);
      require(dbSerialBeforeMove > 0L, "withdrawn item must have positive item_serial");
      require(dbRowId != dbSerialBeforeMove, "withdrawn item must have dbRowId != item_serial");

      List<Packet> afterWithdraw =
          L079_DynamicInventorySerialGuard.buildDynamicInventoryPackets(
              db, ACCOUNT, CHAR_NAME, CHAR_ID);
      long wireAfterWithdraw = decode0xF624(afterWithdraw.get(0).body()).slotSerials().get(0);
      L079_DynamicInventorySerialGuard.assertWireSerialMatchesDb(dbSerialBeforeMove, wireAfterWithdraw);

      FeatureDb featureDb = new FeatureDb(db);
      featureDb.swapSlots(CHAR_ID, 0, 0, 2);
      long dbSerialAfterMove = queryItemSerialById(db, dbRowId);
      require(dbSerialAfterMove == dbSerialBeforeMove, "DB item_serial must be conserved after move");

      List<Packet> afterMove =
          L079_DynamicInventorySerialGuard.buildDynamicInventoryPackets(
              db, ACCOUNT, CHAR_NAME, CHAR_ID);
      DecodedTable page0AfterMove = decode0xF624(afterMove.get(0).body());
      long wireSlot0 = page0AfterMove.slotSerials().get(0);
      long wireSlot2 = page0AfterMove.slotSerials().get(2);
      require(wireSlot0 == 0L, "slot 0 must be empty after moving to slot 2");
      L079_DynamicInventorySerialGuard.assertWireSerialMatchesDb(dbSerialAfterMove, wireSlot2);

      System.out.printf(
          "PASS [2/4]: bank withdraw + move conserved serial=%d (rowId=%d, wireSlot2=%d)%n",
          dbSerialAfterMove, dbRowId, wireSlot2);
    }
  }

  private static void verifyEmptyBagAndMultiTabThirteenPages(Path dbPath) throws Exception {
    try (Database db = openMigratedDb(dbPath)) {
      List<Packet> emptyPackets =
          L079_DynamicInventorySerialGuard.buildDynamicInventoryPackets(
              db, ACCOUNT, CHAR_NAME, CHAR_ID);
      require(emptyPackets.size() == 13, "empty bag must still emit 13 pages");
      for (int tab = 0; tab < 13; tab++) {
        DecodedTable page = decode0xF624(emptyPackets.get(tab).body());
        require(page.tab() == tab, "empty page tab index mismatch");
        int expectedCap = tab == 0 ? ROLE_CAP : FeatureConfig.INVENTORY_CAP;
        require(page.slotCount() == expectedCap, "unexpected capacity for tab " + tab);
        for (long serial : page.slotSerials().values()) {
          require(serial == 0L, "empty bag must encode 0 in every slot");
        }
      }

      insertInventoryRow(db, 10L, CHAR_ID, 0, 3, 91000001L, 0L, "ITEM_TAB0", 1001L, "RARE", 100.0, 1, 0);
      insertInventoryRow(db, 11L, CHAR_ID, 5, 1, 91000005L, 0L, "ITEM_TAB5", 1001L, "EPIC", 90.0, 2, 0);
      insertInventoryRow(db, 12L, CHAR_ID, 12, 4, 91000012L, 0L, "ITEM_TAB12", 1001L, "MYTH", 77.0, 1, 0);
      insertInventoryRow(db, 13L, CHAR_ID, 0, 4, 91000099L, 0L, "ITEM_EQUIPPED", 1001L, "EPIC", 100.0, 1, 1);

      List<Packet> multiPackets =
          L079_DynamicInventorySerialGuard.buildDynamicInventoryPackets(
              db, ACCOUNT, CHAR_NAME, CHAR_ID);
      require(multiPackets.size() == 13, "multi-tab bag must emit 13 pages");
      DecodedTable tab0 = decode0xF624(multiPackets.get(0).body());
      DecodedTable tab5 = decode0xF624(multiPackets.get(5).body());
      DecodedTable tab12 = decode0xF624(multiPackets.get(12).body());
      L079_DynamicInventorySerialGuard.assertWireSerialMatchesDb(91000001L, tab0.slotSerials().get(3));
      require(tab0.slotSerials().get(4) == 0L, "equipped row must be excluded from dynamic bag frame");
      L079_DynamicInventorySerialGuard.assertWireSerialMatchesDb(91000005L, tab5.slotSerials().get(1));
      L079_DynamicInventorySerialGuard.assertWireSerialMatchesDb(91000012L, tab12.slotSerials().get(4));

      System.out.println("PASS [3/4]: empty bag + multi-tab (0..12) layout and equipped filter verified");
    }
  }

  private static void verifyBoundaryU32DirtySerialAndSqlFailure(Path dbPath) throws Exception {
    try (Database db = openMigratedDb(dbPath)) {
      long highBitSerial = 0x0000_0001_9000_5678L;
      long expectedLowU32 = 0x9000_5678L;
      insertInventoryRow(
          db, 20L, CHAR_ID, 0, 0, highBitSerial, 42L, "ITEM_U32_BOUNDARY", 1001L, "EPIC", 64.5, 1, 0);

      InventoryDao.Item loaded =
          L079_DynamicInventorySerialGuard.loadDynamicInventoryByTab(db, CHAR_ID).get(0).get(0);
      require(loaded.serial() == highBitSerial, "64-bit item_serial must be preserved in Item");
      require(loaded.serialHi() == 42L, "item_serial_hi must be preserved in Item");

      List<Packet> packets =
          L079_DynamicInventorySerialGuard.buildDynamicInventoryPackets(
              db, ACCOUNT, CHAR_NAME, CHAR_ID);
      long wireU32 = decode0xF624(packets.get(0).body()).slotSerials().get(0);
      require(wireU32 == expectedLowU32, "wire u32 must preserve unsigned 32-bit value > INT_MAX");
      L079_DynamicInventorySerialGuard.assertWireSerialMatchesDb(highBitSerial, wireU32);

      // Dirty historical row with item_serial <= 0 must throw IllegalStateException, never fall back to id.
      insertInventoryRow(db, 21L, CHAR_ID, 0, 1, 0L, 0L, "ITEM_DIRTY_ZERO", 1001L, "LOW", 100.0, 1, 0);
      expectIllegalState(
          () -> L079_DynamicInventorySerialGuard.loadDynamicInventoryByTab(db, CHAR_ID),
          "dirty item_serial=0 must throw IllegalStateException");
      expectIllegalState(
          () -> L079_DynamicInventorySerialGuard.buildDynamicInventoryPackets(
              db, ACCOUNT, CHAR_NAME, CHAR_ID),
          "buildDynamicInventoryPackets must reject dirty item_serial=0");
      expectIllegalState(
          () -> L079_DynamicInventorySerialGuard.assertWireSerialMatchesDb(0L, 21L),
          "assertWireSerialMatchesDb must reject dbItemSerial <= 0");

      // Missing character_inventory table must throw IllegalStateException (never swallow SQL error).
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("PRAGMA foreign_keys=OFF");
        st.execute("DROP TABLE character_inventory");
      }
      expectIllegalState(
          () -> L079_DynamicInventorySerialGuard.loadDynamicInventoryByTab(db, CHAR_ID),
          "dropped character_inventory table must throw IllegalStateException");

      System.out.println(
          "PASS [4/4]: u32 truncation boundary, dirty item_serial<=0 rejection, and SQL failure contract verified");
    }
  }

  private static Database openMigratedDb(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString());
    db.applySchema();
    EquipmentMigration.apply(db);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
      st.execute("INSERT INTO inventory_tab_map(code, tab_value, scope) VALUES('EQUIP', 0, 'ROLE')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
              + "ExpandLevel INTEGER, SlotSize TEXT, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute(
          "INSERT INTO InventoryExtendLevelInfo VALUES(1, '"
              + ROLE_CAP
              + "', 0, 'GeneralInfo_CN.xml')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INTEGER,"
              + " PossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100.0,"
              + " ItemLevel INTEGER DEFAULT 1, EquipInfo_EquipPart TEXT DEFAULT '',"
              + " src_file TEXT DEFAULT '', EquipInfo_Status_key TEXT DEFAULT '',"
              + " EquipInfo_Status_value TEXT DEFAULT '')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS item_detail("
              + "equip_id INTEGER PRIMARY KEY, attack_power INTEGER DEFAULT 0)");
      st.execute(
          "INSERT INTO ItemInfo(row_id, Id, InventoryTab, MaxStackCount) VALUES(1001, 'EQ_EPIC_BLADE', 'EQUIP', 1)");
      st.execute(
          "INSERT INTO ItemInfo(row_id, Id, InventoryTab, MaxStackCount) VALUES(2001, 'EQ_BANK_RELIC', 'EQUIP', 1)");
      st.execute(
          "INSERT INTO account(id, login, password_hash) VALUES("
              + ACCOUNT_ID
              + ", '"
              + ACCOUNT
              + "', 'hash')");
      st.execute(
          "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold)"
              + " VALUES("
              + CHAR_ID
              + ", "
              + ACCOUNT_ID
              + ", 0, '"
              + CHAR_NAME
              + "', 1, 60, 100000)");
    }
    return db;
  }

  private static void insertInventoryRow(
      Database db,
      long id,
      long characterId,
      int tab,
      int slotIndex,
      long itemSerial,
      long itemSerialHi,
      String itemId,
      long itemRowId,
      String grade,
      double durability,
      int stackCount,
      int equipped)
      throws Exception {
    String sql =
        "INSERT INTO character_inventory("
            + "id, character_id, slot_key, slot_index, tab, item_serial, item_serial_hi,"
            + " item_id, item_row_id, grade, durability, stack_count, equipped)"
            + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, id);
      ps.setLong(2, characterId);
      ps.setInt(3, SlotKey.of(slotIndex));
      ps.setInt(4, slotIndex);
      ps.setInt(5, tab);
      ps.setLong(6, itemSerial);
      ps.setLong(7, itemSerialHi);
      ps.setString(8, itemId);
      ps.setLong(9, itemRowId);
      ps.setString(10, grade);
      ps.setDouble(11, durability);
      ps.setInt(12, stackCount);
      ps.setInt(13, equipped);
      ps.executeUpdate();
    }
  }

  private static long queryItemSerialById(Database db, long rowId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT item_serial FROM character_inventory WHERE id = ?")) {
      ps.setLong(1, rowId);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "character_inventory row not found: " + rowId);
        return rs.getLong(1);
      }
    }
  }

  private static DecodedTable decode0xF624(byte[] payload) {
    ByteBuffer buf = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
    int tab = buf.getInt();
    String account = readWStr(buf);
    String characterName = readWStr(buf);
    require(ACCOUNT.equals(account), "decoded account mismatch: " + account);
    require(CHAR_NAME.equals(characterName), "decoded characterName mismatch: " + characterName);
    require((buf.getShort() & 0xFFFF) == 38396, "TAG_INVENTORIES mismatch");
    require((buf.getShort() & 0xFFFF) == 14652, "TAG_ARRAY mismatch");
    int slotCount = buf.getShort() & 0xFFFF;
    Map<Integer, Long> serials = new HashMap<>();
    for (int slot = 0; slot < slotCount; slot++) {
      require((buf.getShort() & 0xFFFF) == 0, "slot prefix must be 0");
      int slotKey = buf.getShort() & 0xFFFF;
      require(slotKey == SlotKey.of(slot), "SlotKey mismatch at slot " + slot);
      require((buf.getShort() & 0xFFFF) == 24720, "TAG_APPLE_ITEM mismatch");
      long wireU32 = buf.getInt() & 0xFFFFFFFFL;
      serials.put(slot, wireU32);
    }
    require((buf.getShort() & 0xFFFF) == 0, "trailer u16 must be 0");
    require(!buf.hasRemaining(), "unexpected trailing bytes in 0xF624 payload");
    return new DecodedTable(tab, account, characterName, slotCount, serials);
  }

  private static String readWStr(ByteBuffer buf) {
    int charCount = buf.getShort() & 0xFFFF;
    byte[] bytes = new byte[charCount * 2];
    buf.get(bytes);
    String raw = new String(bytes, StandardCharsets.UTF_16LE);
    require(raw.endsWith("\u0000"), "WStr must be NUL-terminated");
    return raw.substring(0, raw.length() - 1);
  }

  private static void expectIllegalState(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalStateException expected) {
      return;
    }
    throw new AssertionError(label + ": expected IllegalStateException");
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort temp cleanup.
        }
      });
    }
  }
}
