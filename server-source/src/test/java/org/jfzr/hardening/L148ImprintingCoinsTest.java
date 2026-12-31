// 【模块职责】验证 ImprintingCoins 触顶业务异常类型、满额分解原子回滚以及非法/非活跃角色钱包写入拦截。
// 【上游入口与下游输出】独立运行于临时 SQLite 测试库，覆盖 Phase8GameplayRouter 印记分解与印记币更新入口。
// 【线程模型与不变量】单线程隔离库执行；不修改真实存档，拒绝路径不得产生孤儿钱包行或扣减印记。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 ImprintingCoins.java 后运行本测试确认触顶与归属校验全部通过。

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import org.jfzr.data.Database;
import org.jfzr.feature.Phase8GameplayRouter;

public final class L148ImprintingCoinsTest {
  private static final long ACTIVE_CHAR_ID = 101L;
  private static final long DELETED_CHAR_ID = 102L;
  private static final long MISSING_CHAR_ID = 9999L;

  private L148ImprintingCoinsTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l148-imprinting-coins-");
    try {
      verifyOverflowThrowsIllegalArgumentAndRollsBack(tempDir.resolve("overflow.db"));
      verifyInvalidAndInactiveOwnersRejected(tempDir.resolve("owners.db"));
      verifyMinimalSchemaWithoutDeleteAt(tempDir.resolve("minimal-no-delete-at.db"));
      System.out.println("PASS: L148ImprintingCoinsTest");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyOverflowThrowsIllegalArgumentAndRollsBack(Path dbPath)
      throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedFullSchema(db);
      Phase8GameplayRouter.updateImprintingCoins(db, ACTIVE_CHAR_ID, 10);
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "UPDATE p8_imprinting_wallet SET coin_count="
                + (Integer.MAX_VALUE - 1)
                + " WHERE character_id="
                + ACTIVE_CHAR_ID);
      }

      expectIllegalArgument(
          () -> Phase8GameplayRouter.disassembleImprinting(db, ACTIVE_CHAR_ID, "Imp_L148", 0, 2),
          "disassembly exceeding Integer.MAX_VALUE must throw IllegalArgumentException");
      require(
          queryLong(
                  db,
                  "SELECT coin_count FROM p8_imprinting_wallet WHERE character_id="
                      + ACTIVE_CHAR_ID)
              == (long) Integer.MAX_VALUE - 1L,
          "overflowed disassembly must keep wallet balance unchanged");
      require(
          queryLong(
                  db,
                  "SELECT stack_count FROM character_inventory WHERE character_id="
                      + ACTIVE_CHAR_ID
                      + " AND item_id='Imp_L148' AND enhance_level=0")
              == 5L,
          "overflowed disassembly must not deduct imprinting items");

      int exactMax =
          Phase8GameplayRouter.disassembleImprinting(db, ACTIVE_CHAR_ID, "Imp_L148", 0, 1);
      require(exactMax == Integer.MAX_VALUE, "exact Integer.MAX_VALUE disassembly must succeed");

      expectIllegalArgument(
          () -> Phase8GameplayRouter.updateImprintingCoins(db, ACTIVE_CHAR_ID, 1),
          "direct credit past Integer.MAX_VALUE must throw IllegalArgumentException");
      require(
          queryLong(
                  db,
                  "SELECT coin_count FROM p8_imprinting_wallet WHERE character_id="
                      + ACTIVE_CHAR_ID)
              == (long) Integer.MAX_VALUE,
          "wallet must remain capped at Integer.MAX_VALUE");
    }
  }

  private static void verifyInvalidAndInactiveOwnersRejected(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedFullSchema(db);
      long[] rejectedOwners = {-99L, 0L, MISSING_CHAR_ID, DELETED_CHAR_ID};
      int[] deltas = {10, 0, -5};
      for (long owner : rejectedOwners) {
        for (int delta : deltas) {
          expectIllegalArgument(
              () -> Phase8GameplayRouter.updateImprintingCoins(db, owner, delta),
              "updateImprintingCoins must reject owner=" + owner + " delta=" + delta);
        }
      }
      require(
          walletRowCount(db) == 0L,
          "rejected owners must not create orphan rows in p8_imprinting_wallet");

      require(
          Phase8GameplayRouter.updateImprintingCoins(db, ACTIVE_CHAR_ID, 25) == 25,
          "active character credit must succeed");
      require(
          Phase8GameplayRouter.updateImprintingCoins(db, ACTIVE_CHAR_ID, -10) == 15,
          "active character deduct must succeed");
      require(
          Phase8GameplayRouter.updateImprintingCoins(db, ACTIVE_CHAR_ID, 0) == 15,
          "active character zero-delta read must succeed");

      for (long owner : rejectedOwners) {
        expectIllegalArgument(
            () -> Phase8GameplayRouter.updateImprintingCoins(db, owner, 5),
            "existing wallet table must still reject owner=" + owner);
      }
      require(
          walletRowCount(db) == 1L,
          "only active character row may exist in p8_imprinting_wallet");
    }
  }

  private static void verifyMinimalSchemaWithoutDeleteAt(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY)");
        st.execute("INSERT INTO game_character(id) VALUES(" + ACTIVE_CHAR_ID + ")");
      }
      expectIllegalArgument(
          () -> Phase8GameplayRouter.updateImprintingCoins(db, -99L, 10),
          "negative owner must be rejected on minimal schema");
      expectIllegalArgument(
          () -> Phase8GameplayRouter.updateImprintingCoins(db, MISSING_CHAR_ID, 10),
          "missing owner must be rejected on minimal schema without delete_at");
      require(
          walletRowCount(db) == 0L,
          "minimal schema rejections must not write orphan wallet rows");
      require(
          Phase8GameplayRouter.updateImprintingCoins(db, ACTIVE_CHAR_ID, 7) == 7,
          "existing owner must succeed on minimal schema without delete_at");
    }
  }

  private static void seedFullSchema(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, delete_at TEXT)");
      st.execute(
          "INSERT INTO game_character(id, delete_at) VALUES"
              + "("
              + ACTIVE_CHAR_ID
              + ", NULL),"
              + "("
              + DELETED_CHAR_ID
              + ", '2026-01-01T00:00:00')");
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
              + " item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0,"
              + " item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0,"
              + " grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100,"
              + " stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0,"
              + " enhance_level INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE ImprintingInfo(Id TEXT PRIMARY KEY, BigImprintingTag TEXT)");
      st.execute("INSERT INTO ImprintingInfo(Id, BigImprintingTag) VALUES('Imp_L148', '')");
      st.execute(
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,"
              + "enhance_level,tab) VALUES("
              + ACTIVE_CHAR_ID
              + ",0,0,1001,0,'Imp_L148',0,'LOW',100.0,5,0,0,3)");
    }
  }

  private static long walletRowCount(Database db) throws Exception {
    long tableCount =
        queryLong(
            db,
            "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p8_imprinting_wallet'");
    if (tableCount == 0L) {
      return 0L;
    }
    return queryLong(db, "SELECT COUNT(*) FROM p8_imprinting_wallet");
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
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

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteRecursively(Path dir) throws Exception {
    try (var walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
    }
  }
}
