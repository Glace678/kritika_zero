// 【模块职责】验证 L080SellEquippedRefGuard 对穿戴引用失步、负堆叠超额扣减、极简库缺表与批量事务回滚的防御契约。
// 【上游入口与下游输出】可独立通过 main 运行，亦提供 verifyAll() 供 BuyBackSellConsumeRaceTest.java 集成调用。
// 【线程模型与不变量】每个用例使用独立临时 SQLite 库并在 BEGIN IMMEDIATE 事务内断言最终落盘状态与零悬挂引用。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L080SellEquippedRefGuard 或商店扣减 SQL 后必须重跑本套件确认全部断言通过。

package org.jfzr.redteam.race;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Comparator;
import java.util.stream.Stream;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.redteam.guards.L080SellEquippedRefGuard;

public final class L080SellEquippedRefGuardTest {
  private static final long CHAR_ID = 1001L;

  private L080SellEquippedRefGuardTest() {}

  public static void main(String[] args) throws Exception {
    verifyAll();
    System.out.println("L080SellEquippedRefGuardTest PASS");
  }

  public static void verifyAll() throws Exception {
    verifyScenarioFCharacterEquipmentDesyncBlocked();
    verifyScenarioFP3WornDesyncBlocked();
    verifyMinimalDbWithoutP3WornTable();
    verifyPartialStackOverflowAndUnderflowBlocked();
    verifyEquippedFlagOneBlocked();
    verifyNormalUnequippedFullAndPartialSell();
    verifyBatchSellAtomicRollbackOnEquippedRef();
  }

  private static void verifyScenarioFCharacterEquipmentDesyncBlocked() throws Exception {
    withTempDb(
        true,
        db -> {
          long itemId = seedInventoryItem(db, CHAR_ID, 0, "EQ_Desync_Sword", 1, 0);
          seedCharacterEquipmentRef(db, CHAR_ID, "WEAPON", itemId);
          expectIllegalArgument(
              () -> inTxVoid(db, c -> L080SellEquippedRefGuard.assertNotEquippedReferencedInTx(c, itemId)),
              "character_equipment desync must be blocked by assertNotEquippedReferencedInTx");
          expectIllegalArgument(
              () ->
                  inTxVoid(
                      db,
                      c -> L080SellEquippedRefGuard.deleteOrDecrementAtomicInTx(c, CHAR_ID, itemId, 1, 1)),
              "character_equipment desync must be blocked by deleteOrDecrementAtomicInTx");
          need(queryItemStack(db, itemId) == 1, "referenced item must remain in inventory");
          need(countDanglingEquipRefs(db) == 0, "danglingEquipRefs must stay 0");
        });
  }

  private static void verifyScenarioFP3WornDesyncBlocked() throws Exception {
    withTempDb(
        true,
        db -> {
          long avatarId = seedInventoryItem(db, CHAR_ID, 1, "AVATAR_Desync_Coat", 1, 0);
          seedP3WornRef(db, CHAR_ID, 1, 2, avatarId);
          expectIllegalArgument(
              () -> inTxVoid(db, c -> L080SellEquippedRefGuard.assertNotEquippedReferencedInTx(c, avatarId)),
              "p3_worn desync must be blocked by assertNotEquippedReferencedInTx");
          expectIllegalArgument(
              () ->
                  inTxVoid(
                      db,
                      c -> L080SellEquippedRefGuard.deleteOrDecrementAtomicInTx(c, CHAR_ID, avatarId, 1, 1)),
              "p3_worn desync must be blocked by deleteOrDecrementAtomicInTx");
          need(queryItemStack(db, avatarId) == 1, "p3_worn item must remain in inventory");
        });
  }

  private static void verifyMinimalDbWithoutP3WornTable() throws Exception {
    withTempDb(
        false,
        db -> {
          long freeItem = seedInventoryItem(db, CHAR_ID, 0, "EQ_Minimal_Free", 1, 0);
          long wornItem = seedInventoryItem(db, CHAR_ID, 1, "EQ_Minimal_Worn", 1, 0);
          seedCharacterEquipmentRef(db, CHAR_ID, "ARMOR", wornItem);
          inTxVoid(
              db,
              c -> L080SellEquippedRefGuard.deleteOrDecrementAtomicInTx(c, CHAR_ID, freeItem, 1, 1));
          need(queryItemStack(db, freeItem) == -1, "free item must be deleted without p3_worn table");
          expectIllegalArgument(
              () ->
                  inTxVoid(
                      db,
                      c -> L080SellEquippedRefGuard.deleteOrDecrementAtomicInTx(c, CHAR_ID, wornItem, 1, 1)),
              "character_equipment ref must still be blocked when p3_worn table is absent");
          need(queryItemStack(db, wornItem) == 1, "referenced item must remain intact");
        });
  }

  private static void verifyPartialStackOverflowAndUnderflowBlocked() throws Exception {
    withTempDb(
        true,
        db -> {
          long potionId = seedInventoryItem(db, CHAR_ID, 0, "Consume_Potion", 3, 0);
          expectIllegalArgument(
              () ->
                  inTxVoid(
                      db,
                      c -> L080SellEquippedRefGuard.deleteOrDecrementAtomicInTx(c, CHAR_ID, potionId, 3, 5)),
              "sellCount > currentStack must be rejected with IllegalArgumentException");
          need(queryItemStack(db, potionId) == 3, "stack_count must remain 3 after arg rejection");

          expectIllegalState(
              () ->
                  inTxVoid(
                      db,
                      c -> L080SellEquippedRefGuard.deleteOrDecrementAtomicInTx(c, CHAR_ID, potionId, 10, 5)),
              "stale currentStack exceeding DB stack_count must fail atomic stack_count >= ? guard");
          need(queryItemStack(db, potionId) == 3, "stack_count must stay positive (3) after guard");
        });
  }

  private static void verifyEquippedFlagOneBlocked() throws Exception {
    withTempDb(
        true,
        db -> {
          long equippedItem = seedInventoryItem(db, CHAR_ID, 0, "EQ_Flag_Equipped", 1, 1);
          expectIllegalState(
              () ->
                  inTxVoid(
                      db,
                      c ->
                          L080SellEquippedRefGuard.deleteOrDecrementAtomicInTx(
                              c, CHAR_ID, equippedItem, 1, 1)),
              "item with equipped=1 must be rejected by atomic DELETE");
          need(queryItemStack(db, equippedItem) == 1, "equipped=1 item must remain in inventory");
        });
  }

  private static void verifyNormalUnequippedFullAndPartialSell() throws Exception {
    withTempDb(
        true,
        db -> {
          long gearId = seedInventoryItem(db, CHAR_ID, 0, "EQ_Normal_Blade", 1, 0);
          long stackId = seedInventoryItem(db, CHAR_ID, 1, "Consume_Elixir", 10, 0);
          inTxVoid(
              db,
              c -> {
                L080SellEquippedRefGuard.deleteOrDecrementAtomicInTx(c, CHAR_ID, gearId, 1, 1);
                L080SellEquippedRefGuard.deleteOrDecrementAtomicInTx(c, CHAR_ID, stackId, 10, 4);
              });
          need(queryItemStack(db, gearId) == -1, "normal unequipped gear must be deleted");
          need(queryItemStack(db, stackId) == 6, "partial stack must decrement from 10 to 6");

          inTxVoid(
              db,
              c -> L080SellEquippedRefGuard.deleteOrDecrementAtomicInTx(c, CHAR_ID, stackId, 6, 6));
          need(queryItemStack(db, stackId) == -1, "remaining full stack must be deleted cleanly");
        });
  }

  private static void verifyBatchSellAtomicRollbackOnEquippedRef() throws Exception {
    withTempDb(
        true,
        db -> {
          long validItem = seedInventoryItem(db, CHAR_ID, 0, "EQ_Batch_Valid", 1, 0);
          long desyncItem = seedInventoryItem(db, CHAR_ID, 1, "EQ_Batch_Desync", 1, 0);
          seedCharacterEquipmentRef(db, CHAR_ID, "RING", desyncItem);
          long goldBefore = queryCharacterGold(db, CHAR_ID);

          expectIllegalArgument(
              () ->
                  inTxVoid(
                      db,
                      c -> {
                        L080SellEquippedRefGuard.deleteOrDecrementAtomicInTx(c, CHAR_ID, validItem, 1, 1);
                        creditGoldInTx(c, CHAR_ID, 500L);
                        L080SellEquippedRefGuard.deleteOrDecrementAtomicInTx(c, CHAR_ID, desyncItem, 1, 1);
                        creditGoldInTx(c, CHAR_ID, 800L);
                      }),
              "batch sell containing equipped-referenced item must reject and rollback");

          need(queryItemStack(db, validItem) == 1, "first valid item must be rolled back");
          need(queryItemStack(db, desyncItem) == 1, "desync item must remain in inventory");
          need(queryCharacterGold(db, CHAR_ID) == goldBefore, "gold must not be partially committed");
          need(countDanglingEquipRefs(db) == 0, "danglingEquipRefs must remain 0 after rollback");
        });
  }

  @FunctionalInterface
  private interface DbCase {
    void run(Database db) throws Exception;
  }

  @FunctionalInterface
  private interface TxWork<T> {
    T run(Connection connection) throws Exception;
  }

  @FunctionalInterface
  private interface VoidTxWork {
    void run(Connection connection) throws Exception;
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void inTxVoid(Database db, VoidTxWork work) throws Exception {
    inTx(
        db,
        c -> {
          work.run(c);
          return null;
        });
  }

  private static <T> T inTx(Database db, TxWork<T> work) throws Exception {
    try (Connection connection = db.open();
        Statement tx = connection.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        T result = work.run(connection);
        tx.execute("COMMIT");
        return result;
      } catch (Exception | Error original) {
        rollbackQuietly(tx, original);
        throw original;
      }
    }
  }

  private static void rollbackQuietly(Statement tx, Throwable original) {
    try {
      tx.execute("ROLLBACK");
    } catch (SQLException rollbackError) {
      original.addSuppressed(rollbackError);
    }
  }

  private static void withTempDb(boolean includeP3Worn, DbCase testCase) throws Exception {
    Path dir = Files.createTempDirectory("l080-sell-guard-");
    Path dbPath = dir.resolve("test.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      initSchema(db, includeP3Worn);
      testCase.run(db);
    } finally {
      deleteTree(dir);
    }
  }

  private static void initSchema(Database db, boolean includeP3Worn) throws Exception {
    inTxVoid(
        db,
        c -> {
          try (Statement st = c.createStatement()) {
            st.execute(
                "CREATE TABLE game_character("
                    + "id INTEGER PRIMARY KEY, gold INTEGER NOT NULL DEFAULT 0)");
            st.execute("INSERT INTO game_character(id, gold) VALUES(" + CHAR_ID + ", 1000)");
            st.execute(
                "CREATE TABLE character_inventory("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                    + "character_id INTEGER NOT NULL,"
                    + "slot_index INTEGER NOT NULL,"
                    + "item_id TEXT NOT NULL,"
                    + "stack_count INTEGER NOT NULL DEFAULT 1,"
                    + "equipped INTEGER NOT NULL DEFAULT 0)");
            st.execute(
                "CREATE TABLE character_equipment("
                    + "character_id INTEGER NOT NULL,"
                    + "slot TEXT NOT NULL,"
                    + "equip_id INTEGER NOT NULL,"
                    + "instance_id INTEGER,"
                    + "PRIMARY KEY(character_id, slot))");
            if (includeP3Worn) {
              st.execute(
                  "CREATE TABLE p3_worn("
                      + "character_id INTEGER NOT NULL,"
                      + "tab INTEGER NOT NULL,"
                      + "slot INTEGER NOT NULL,"
                      + "instance INTEGER NOT NULL UNIQUE,"
                      + "visible INTEGER NOT NULL DEFAULT 1,"
                      + "PRIMARY KEY(character_id, tab, slot))");
            }
          }
        });
  }

  private static long seedInventoryItem(
      Database db, long charId, int slotIndex, String itemId, int stackCount, int equipped)
      throws Exception {
    return inTx(
        db,
        c -> {
          String sql =
              "INSERT INTO character_inventory(character_id, slot_index, item_id, stack_count, equipped)"
                  + " VALUES(?, ?, ?, ?, ?)";
          try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, charId);
            ps.setInt(2, slotIndex);
            ps.setString(3, itemId);
            ps.setInt(4, stackCount);
            ps.setInt(5, equipped);
            ps.executeUpdate();
          }
          return lastInsertRowId(c);
        });
  }

  private static long lastInsertRowId(Connection c) throws SQLException {
    try (Statement st = c.createStatement();
        ResultSet rs = st.executeQuery("SELECT last_insert_rowid()")) {
      if (!rs.next()) {
        throw new IllegalStateException("Missing last_insert_rowid");
      }
      return rs.getLong(1);
    }
  }

  private static void seedCharacterEquipmentRef(
      Database db, long charId, String slot, long instanceId) throws Exception {
    inTxVoid(
        db,
        c -> {
          String sql =
              "INSERT INTO character_equipment(character_id, slot, equip_id, instance_id)"
                  + " VALUES(?, ?, 1, ?)";
          try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, charId);
            ps.setString(2, slot);
            ps.setLong(3, instanceId);
            ps.executeUpdate();
          }
        });
  }

  private static void seedP3WornRef(
      Database db, long charId, int tab, int slot, long instanceId) throws Exception {
    inTxVoid(
        db,
        c -> {
          String sql = "INSERT INTO p3_worn(character_id, tab, slot, instance) VALUES(?, ?, ?, ?)";
          try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, charId);
            ps.setInt(2, tab);
            ps.setInt(3, slot);
            ps.setLong(4, instanceId);
            ps.executeUpdate();
          }
        });
  }

  private static void creditGoldInTx(Connection c, long charId, long delta) throws SQLException {
    try (PreparedStatement ps =
        c.prepareStatement("UPDATE game_character SET gold = gold + ? WHERE id = ?")) {
      ps.setLong(1, delta);
      ps.setLong(2, charId);
      ps.executeUpdate();
    }
  }

  private static int queryItemStack(Database db, long instanceId) throws Exception {
    return inTx(
        db,
        c -> {
          try (PreparedStatement ps =
              c.prepareStatement("SELECT stack_count FROM character_inventory WHERE id = ?")) {
            ps.setLong(1, instanceId);
            try (ResultSet rs = ps.executeQuery()) {
              return rs.next() ? rs.getInt(1) : -1;
            }
          }
        });
  }

  private static long queryCharacterGold(Database db, long charId) throws Exception {
    return inTx(
        db,
        c -> {
          try (PreparedStatement ps =
              c.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
            ps.setLong(1, charId);
            try (ResultSet rs = ps.executeQuery()) {
              return rs.next() ? rs.getLong(1) : -1L;
            }
          }
        });
  }

  private static long countDanglingEquipRefs(Database db) throws Exception {
    return inTx(
        db,
        c -> {
          String sql =
              "SELECT COUNT(*) FROM character_equipment e"
                  + " WHERE e.instance_id IS NOT NULL"
                  + " AND NOT EXISTS (SELECT 1 FROM character_inventory i WHERE i.id = e.instance_id)";
          try (PreparedStatement ps = c.prepareStatement(sql);
              ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getLong(1) : 0L;
          }
        });
  }

  private static void expectIllegalArgument(ThrowingRunnable action, String message)
      throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError(message);
  }

  private static void expectIllegalState(ThrowingRunnable action, String message) throws Exception {
    try {
      action.run();
    } catch (IllegalStateException expected) {
      return;
    }
    throw new AssertionError(message);
  }

  private static void need(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteTree(Path dir) throws IOException {
    if (!Files.exists(dir)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(dir)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
