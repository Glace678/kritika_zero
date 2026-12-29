// 【职责】验证 FeatureDb.itemTab/maxStack 及背包换槽校验、归属行数防线、回滚与入口错误回包契约。
// 【上下游】隔离临时 SQLite 夹具 -> FeatureDb / InventoryBagStore / FeatureInventoryMoves；不触碰真实存档或网络。
// 【不变量】非法页签、空源槽、跨角色/错页签/已装备更新及触发器忽略必须拒绝并回滚，并发换槽资产守恒，入口失败必回非零结果码。
// 【复核】运行本地编译并执行本回归与 InventoryCreditRegression。
package org.jfzr.feature;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.jfzr.data.Database;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.util.SlotKey;

public final class InventoryBagStoreSqlErrorRegression {
  private static final long CHAR_A = 101L;
  private static final long CHAR_B = 102L;
  private static final int TAB_ROLE = 2;
  private static final int TAB_PENDING = 9;
  private static final String UPDATE_SLOT_SQL =
      "UPDATE character_inventory SET slot_index=?,slot_key=?"
          + " WHERE id=? AND character_id=? AND tab=? AND equipped=0";

  private InventoryBagStoreSqlErrorRegression() {}

  public static void main(String[] args) throws Exception {
    try (Database db = new Database(Path.of(args[0]).toString())) {
      seedCatalog(db);
      FeatureDb inventory = new FeatureDb(db);
      verifyNormalAndMissingRows(inventory);
      dropCatalog(db);
      verifySqlFailurePropagation(inventory);

      seedBagSchema(db);
      verifyValidSwapAndMoveToEmpty(db, inventory);
      verifyTabAndSlotRejections(inventory);
      verifyMoveToSlotOwnershipGuards(db);
      verifyIgnoreTriggerRollback(db, inventory);
      verifyConcurrentAndRepeatedSwaps(inventory);
      verifyOnMoveItemFailureReplies(db, inventory);
    }
    System.out.println(
        "PASS InventoryBagStoreSqlErrorRegression (itemTab/maxStack, swap guards, rollback, concurrency, onMoveItem)");
  }

  private static void seedCatalog(Database db) throws SQLException {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,InventoryTab TEXT,MaxStackCount TEXT)");
      sql.execute("""
          INSERT INTO ItemInfo(row_id,InventoryTab,MaxStackCount) VALUES
            (1,'BAG','25'),
            (2,'EQUIP',NULL),
            (3,'CONSUME','   '),
            (4,'MATERIAL','not-a-number'),
            (5,'QUEST','0'),
            (6,'ETC','-5'),
            (7,NULL,'10')
          """);
    }
  }

  private static void verifyNormalAndMissingRows(FeatureDb inventory) {
    require("BAG".equals(inventory.itemTab(1)), "expected BAG tab for row 1");
    require(inventory.itemTab(7) == null, "expected null tab for NULL InventoryTab");
    require(inventory.itemTab(9999) == null, "expected null tab for missing row_id");

    require(inventory.maxStack(1) == 25, "expected maxStack 25 for row 1");
    require(inventory.maxStack(2) == 1, "expected maxStack 1 for NULL MaxStackCount");
    require(inventory.maxStack(3) == 1, "expected maxStack 1 for blank MaxStackCount");
    require(inventory.maxStack(4) == 1, "expected maxStack 1 for non-numeric MaxStackCount");
    require(inventory.maxStack(5) == 1, "expected maxStack 1 for zero MaxStackCount");
    require(inventory.maxStack(6) == 1, "expected maxStack 1 for negative MaxStackCount");
    require(inventory.maxStack(7) == 10, "expected maxStack 10 for row 7");
    require(inventory.maxStack(9999) == 1, "expected maxStack 1 for missing row_id");
  }

  private static void dropCatalog(Database db) throws SQLException {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("DROP TABLE ItemInfo");
    }
  }

  private static void verifySqlFailurePropagation(FeatureDb inventory) {
    expectSqlIllegalState(42L, "itemTab", () -> inventory.itemTab(42L));
    expectSqlIllegalState(84L, "maxStack", () -> inventory.maxStack(84L));
  }

  private static void expectSqlIllegalState(long itemRowId, String label, Runnable call) {
    try {
      call.run();
      throw new AssertionError(label + " swallowed SQLException for row " + itemRowId);
    } catch (IllegalStateException failure) {
      require(failure.getMessage() != null && failure.getMessage().contains(String.valueOf(itemRowId)),
          label + " exception message missing itemRowId " + itemRowId + ": " + failure.getMessage());
      require(failure.getCause() instanceof SQLException,
          label + " exception cause is not SQLException: " + failure.getCause());
    }
  }

  private static void seedBagSchema(Database db) throws SQLException {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("CREATE TABLE inventory_tab_map(code TEXT,tab_value INT,scope TEXT)");
      sql.execute("INSERT INTO inventory_tab_map VALUES('BAG',2,'ROLE'),('PENDING',9,'ROLE')");
      sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,level INT)");
      sql.execute("INSERT INTO game_character VALUES(101,10),(102,10)");
      sql.execute("CREATE TABLE character_inventory_expansion(character_id INTEGER PRIMARY KEY,paid_expand_level INT)");
      sql.execute("CREATE TABLE InventoryExtendLevelInfo(ExpandLevel,SlotSize,CashInventoryNumber,src_file)");
      sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,'8',0,'GeneralInfo_CN.xml')");
      sql.execute("""
          CREATE TABLE character_inventory(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER NOT NULL,
            slot_key INTEGER NOT NULL,
            slot_index INTEGER NOT NULL,
            item_serial INTEGER NOT NULL,
            item_row_id INTEGER DEFAULT 1,
            item_id TEXT NOT NULL,
            tab INTEGER NOT NULL,
            equipped INTEGER NOT NULL DEFAULT 0,
            stack_count INTEGER NOT NULL DEFAULT 1,
            option_choice TEXT
          )
          """);
      sql.execute("""
          INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,tab,equipped,stack_count) VALUES
            (1,101,0,0,5001,'SwordA',2,0,1),
            (2,101,1,1,5002,'PotionB',2,0,5),
            (3,101,0,0,5003,'HelmEquipped',2,1,1),
            (4,102,0,0,5004,'OtherCharItem',2,0,1)
          """);
    }
  }

  private static void verifyValidSwapAndMoveToEmpty(Database db, FeatureDb inventory) throws Exception {
    var swapped = inventory.swapSlots(CHAR_A, TAB_ROLE, 0, 1);
    require("SwordA".equals(swapped.target().itemId()) && swapped.target().slot() == 1, "SwordA should move to slot 1");
    require("PotionB".equals(swapped.source().itemId()) && swapped.source().slot() == 0, "PotionB should move to slot 0");
    verifySlotKey(db, 1L, 1);
    verifySlotKey(db, 2L, 0);

    var moved = inventory.swapSlots(CHAR_A, TAB_ROLE, 1, 4);
    require(moved.source() == null, "old source slot 1 should become empty");
    require("SwordA".equals(moved.target().itemId()) && moved.target().slot() == 4, "SwordA should move to empty slot 4");
    verifySlotKey(db, 1L, 4);
    require(bagItems(inventory, CHAR_A).size() == 2, "bag item count must be conserved");
  }

  private static void verifyTabAndSlotRejections(FeatureDb inventory) {
    expectIllegalArg("unknown tab", () -> inventory.swapSlots(CHAR_A, 99, 0, 1));
    expectIllegalArg("negative tab", () -> inventory.swapSlots(CHAR_A, -1, 0, 1));
    expectIllegalArg("PENDING tab", () -> inventory.swapSlots(CHAR_A, TAB_PENDING, 0, 1));
    expectIllegalArg("negative source slot", () -> inventory.swapSlots(CHAR_A, TAB_ROLE, -1, 0));
    expectIllegalArg("out-of-bounds target slot", () -> inventory.swapSlots(CHAR_A, TAB_ROLE, 0, 8));
    expectIllegalArg("empty source slot", () -> inventory.swapSlots(CHAR_A, TAB_ROLE, 3, 2));
    expectIllegalArg("empty same-slot move", () -> inventory.swapSlots(CHAR_A, TAB_ROLE, 3, 3));
  }

  private static void verifyMoveToSlotOwnershipGuards(Database db) throws SQLException {
    try (var connection = db.open(); var move = connection.prepareStatement(UPDATE_SLOT_SQL)) {
      expectIllegalState("wrong character_id", () -> moveRow(move, 2, 4L, CHAR_A, TAB_ROLE));
      expectIllegalState("wrong tab", () -> moveRow(move, 2, 1L, CHAR_A, 5));
      expectIllegalState("equipped row", () -> moveRow(move, 2, 3L, CHAR_A, TAB_ROLE));
    }
  }

  private static void verifyIgnoreTriggerRollback(Database db, FeatureDb inventory) throws SQLException {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("""
          CREATE TRIGGER block_potion_slot_update BEFORE UPDATE ON character_inventory
          WHEN OLD.id = 2 BEGIN SELECT RAISE(IGNORE); END
          """);
    }
    try {
      expectIllegalState("RAISE(IGNORE) rollback", () -> inventory.swapSlots(CHAR_A, TAB_ROLE, 4, 0));
      var items = bagItems(inventory, CHAR_A);
      require(items.size() == 2, "rollback must conserve total bag items");
      require(slotOf(items, 1L) == 4 && slotOf(items, 2L) == 0,
          "failed two-item swap must roll back first update as well");
    } finally {
      try (var connection = db.open(); var sql = connection.createStatement()) {
        sql.execute("DROP TRIGGER IF EXISTS block_potion_slot_update");
      }
    }
  }

  private static void verifyConcurrentAndRepeatedSwaps(FeatureDb inventory) throws Exception {
    var ready = new CountDownLatch(2);
    var go = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var task1 = pool.submit(() -> runSwaps(inventory, ready, go, 0, 4));
      var task2 = pool.submit(() -> runSwaps(inventory, ready, go, 4, 0));
      require(ready.await(2, TimeUnit.SECONDS), "concurrent workers did not become ready");
      go.countDown();
      task1.get(5, TimeUnit.SECONDS);
      task2.get(5, TimeUnit.SECONDS);
    }
    var items = bagItems(inventory, CHAR_A);
    Set<Long> ids = items.stream().map(FeatureDb.InvRow::id).collect(Collectors.toSet());
    Set<Integer> slots = items.stream().map(FeatureDb.InvRow::slot).collect(Collectors.toSet());
    require(items.size() == 2 && ids.equals(Set.of(1L, 2L)) && slots.equals(Set.of(0, 4)),
        "concurrent swaps must preserve item identity and slot uniqueness");
  }

  private static void runSwaps(
      FeatureDb inventory, CountDownLatch ready, CountDownLatch go, int src, int dst) {
    ready.countDown();
    try {
      require(go.await(2, TimeUnit.SECONDS), "start latch timeout");
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted", interrupted);
    }
    for (int round = 0; round < 10; round++) {
      inventory.swapSlots(CHAR_A, TAB_ROLE, src, dst);
      inventory.swapSlots(CHAR_A, TAB_ROLE, dst, src);
    }
  }

  private static void verifyOnMoveItemFailureReplies(Database db, FeatureDb inventory) throws SQLException {
    var sent = new ArrayList<Packet>();
    var moves = new FeatureInventoryMoves(null, inventory, (session, packet) -> sent.add(packet));

    moves.onMoveItem(null, movePacket(TAB_ROLE, 0, 4));
    require(sent.isEmpty(), "null session must not emit packets");

    var unauthenticated = new Session("unauth", null, Stage.GAME);
    moves.onMoveItem(unauthenticated, movePacket(TAB_ROLE, 0, 4));
    assertFailurePacket(sent, 0, 0, 0, "unauthenticated session");

    var authed = new Session("authed", null, Stage.GAME);
    authed.characterId((int) CHAR_A);
    moves.onMoveItem(authed, new Packet(0, new byte[4]));
    assertFailurePacket(sent, 0, 0, 0, "short frame");

    moves.onMoveItem(authed, new Packet(0, null));
    assertFailurePacket(sent, 0, 0, 0, "null body");

    moves.onMoveItem(authed, movePacket(TAB_ROLE, 0, 0));
    assertFailurePacket(sent, TAB_ROLE, 0, 0, "same slot move");

    moves.onMoveItem(authed, movePacket(TAB_ROLE, 3, 2));
    assertFailurePacket(sent, TAB_ROLE, 3, 2, "empty source slot");

    moves.onMoveItem(authed, movePacket(TAB_PENDING, 0, 4));
    assertFailurePacket(sent, TAB_PENDING, 0, 4, "PENDING tab");

    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("DROP TABLE character_inventory");
    }
    moves.onMoveItem(authed, movePacket(TAB_ROLE, 0, 4));
    assertFailurePacket(sent, TAB_ROLE, 0, 4, "database exception");
  }

  private static void assertFailurePacket(
      List<Packet> sent, int expectedTab, int expectedSrc, int expectedDst, String label) {
    require(sent.size() == 1, label + " must emit exactly one failure packet, got " + sent.size());
    Packet reply = sent.remove(0);
    require(reply.opcode() != 60812, label + " must not emit 0xED8C slot change");
    if (FeatureConfig.REARRANGE_SEND) {
      require(reply.opcode() == 17233, label + " expected 0x4351 rearrange failure");
      byte[] body = reply.body();
      int tab = readLe32(body, 0);
      int srcOffset = FeatureConfig.REARRANGE_FLAT ? 16 : 12;
      int src = (body[srcOffset] & 0xFF) | ((body[srcOffset + 1] & 0xFF) << 8);
      int dst = (body[srcOffset + 2] & 0xFF) | ((body[srcOffset + 3] & 0xFF) << 8);
      int result = readLe32(body, srcOffset + 4);
      require(tab == expectedTab && src == expectedSrc && dst == expectedDst && result == 1,
          label + " unexpected rearrange failure payload");
    } else {
      require(reply.opcode() == 1645, label + " expected 0x066D move result failure");
      require(readLe32(reply.body(), 0) == 1, label + " expected non-zero MOVE_RESULT=1");
    }
  }

  private static Packet movePacket(int tab, int src, int dst) {
    byte[] body = new byte[10];
    body[0] = (byte) (tab & 0xFF);
    body[1] = (byte) ((tab >>> 8) & 0xFF);
    body[2] = (byte) ((tab >>> 16) & 0xFF);
    body[3] = (byte) ((tab >>> 24) & 0xFF);
    body[4] = (byte) (src & 0xFF);
    body[5] = (byte) ((src >>> 8) & 0xFF);
    body[8] = (byte) (dst & 0xFF);
    body[9] = (byte) ((dst >>> 8) & 0xFF);
    return new Packet(0, body);
  }

  private static int readLe32(byte[] body, int offset) {
    return (body[offset] & 0xFF)
        | ((body[offset + 1] & 0xFF) << 8)
        | ((body[offset + 2] & 0xFF) << 16)
        | ((body[offset + 3] & 0xFF) << 24);
  }

  private static List<FeatureDb.InvRow> bagItems(FeatureDb inventory, long character) {
    return inventory.inventory(character).stream().filter(row -> !row.equipped()).toList();
  }

  private static int slotOf(List<FeatureDb.InvRow> items, long id) {
    return items.stream().filter(row -> row.id() == id).findFirst().orElseThrow().slot();
  }

  private static void verifySlotKey(Database db, long id, int expectedSlot) throws SQLException {
    try (var connection = db.open();
        var query = connection.prepareStatement("SELECT slot_key FROM character_inventory WHERE id=?")) {
      query.setLong(1, id);
      try (var rows = query.executeQuery()) {
        require(rows.next() && rows.getInt(1) == SlotKey.of(expectedSlot),
            "slot_key mismatch for row " + id);
      }
    }
  }

  private static void moveRow(
      java.sql.PreparedStatement move, int slot, long id, long character, int tab) {
    try {
      InventoryBagStore.moveToSlot(move, slot, id, character, tab);
    } catch (SQLException failure) {
      throw new AssertionError("unexpected SQLException", failure);
    }
  }

  private static void expectIllegalArg(String label, Runnable call) {
    try {
      call.run();
      throw new AssertionError(label + " did not throw IllegalArgumentException");
    } catch (IllegalArgumentException expected) {
      require(expected.getMessage() != null && !expected.getMessage().isBlank(), label + " missing message");
    }
  }

  private static void expectIllegalState(String label, Runnable call) {
    try {
      call.run();
      throw new AssertionError(label + " did not throw IllegalStateException");
    } catch (IllegalStateException expected) {
      require(expected.getMessage() != null && !expected.getMessage().isBlank(), label + " missing message");
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
