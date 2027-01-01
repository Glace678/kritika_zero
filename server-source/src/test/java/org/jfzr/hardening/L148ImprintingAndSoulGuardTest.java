// 【模块职责】验证 ImprintingCoins 极值拦截、SoulInventorySlotSupport 活跃角色校验及超容分解/精华防溢出不变量。
// 【上游入口与下游输出】独立运行于临时 SQLite 测试库，覆盖 Phase8GameplayRouter.updateImprintingCoins 与 Phase9WireSoulInventory。
// 【线程模型与不变量】单线程隔离库执行；拒绝路径不得产生孤儿行、幽灵灵魂或部分扣减，超容角色可通过分解恢复至容量内。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 ImprintingCoins 或 SoulInventorySlotSupport 后运行本测试确认所有边界全部通过。

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.feature.Phase9WireSoulInventory;

public final class L148ImprintingAndSoulGuardTest {
  private static final long ACTIVE_CHAR_ID = 101L;
  private static final long DELETED_CHAR_ID = 102L;
  private static final long MISSING_CHAR_ID = 9999L;

  private L148ImprintingAndSoulGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l148-imprinting-soul-guard-");
    try {
      verifyImprintingMinValueRejected(tempDir.resolve("imprinting-min.db"));
      verifySoulOwnerGuard(tempDir.resolve("soul-owner.db"));
      verifyMinimalSchemaWithoutCharacterTable(tempDir.resolve("minimal-no-char.db"));
      verifyOverCapacityDisassembleUnblocks(tempDir.resolve("over-capacity.db"));
      verifyEssenceOverflowRollsBackAtomically(tempDir.resolve("essence-overflow.db"));
      System.out.println("PASS: L148ImprintingAndSoulGuardTest");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyImprintingMinValueRejected(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedCharacterSchema(db);
      require(
          Phase8GameplayRouter.updateImprintingCoins(db, ACTIVE_CHAR_ID, 50) == 50,
          "initial imprinting coin credit must succeed");

      expectIllegalArgument(
          () -> Phase8GameplayRouter.updateImprintingCoins(db, ACTIVE_CHAR_ID, Integer.MIN_VALUE),
          "Integer.MIN_VALUE delta must throw IllegalArgumentException rather than ArithmeticException");
      require(
          queryLong(
                  db,
                  "SELECT coin_count FROM p8_imprinting_wallet WHERE character_id="
                      + ACTIVE_CHAR_ID)
              == 50L,
          "Integer.MIN_VALUE delta must leave wallet balance unchanged");
    }
  }

  private static void verifySoulOwnerGuard(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedSoulSchemaWithCharacters(db);
      for (long badOwner : new long[] {MISSING_CHAR_ID, DELETED_CHAR_ID}) {
        expectIllegalArgument(
            () -> Phase9WireSoulInventory.storeSoulAtSlot(db, badOwner, "Soul_Fire", 0, true, 0),
            "storeSoulAtSlot must reject inactive/missing owner=" + badOwner);
        expectIllegalArgument(
            () -> Phase9WireSoulInventory.moveOrSwapSlot(db, badOwner, 0, 1),
            "moveOrSwapSlot must reject inactive/missing owner=" + badOwner);
        expectIllegalArgument(
            () -> Phase9WireSoulInventory.equipSoul(db, badOwner, 1L),
            "equipSoul must reject inactive/missing owner=" + badOwner);
        expectIllegalArgument(
            () -> Phase9WireSoulInventory.unequipSoul(db, badOwner, 1L),
            "unequipSoul must reject inactive/missing owner=" + badOwner);
        expectIllegalArgument(
            () -> Phase9WireSoulInventory.disassembleSouls(db, badOwner, List.of(1L)),
            "disassembleSouls must reject inactive/missing owner=" + badOwner);
      }
      require(
          queryLong(db, "SELECT count(*) FROM p9_souls") == 0L,
          "rejected owners must not create ghost souls");

      long oid =
          Phase9WireSoulInventory.storeSoulAtSlot(db, ACTIVE_CHAR_ID, "Soul_Fire", 0, true, 0);
      require(oid > 0L, "active owner storeSoulAtSlot must succeed");
      require(
          queryLong(db, "SELECT count(*) FROM p9_souls WHERE owner=" + ACTIVE_CHAR_ID) == 1L,
          "active owner soul must be persisted");
    }
  }

  private static void verifyMinimalSchemaWithoutCharacterTable(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedSoulTablesOnly(db);
      long oid =
          Phase9WireSoulInventory.storeSoulAtSlot(db, ACTIVE_CHAR_ID, "Soul_Fire", 0, true, 0);
      require(oid > 0L, "minimal DB without game_character table must still allow storeSoulAtSlot");
      require(
          Phase9WireSoulInventory.disassembleSouls(db, ACTIVE_CHAR_ID, List.of(oid)) == 1,
          "minimal DB without game_character table must allow disassembleSouls");
    }
  }

  private static void verifyOverCapacityDisassembleUnblocks(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedSoulSchemaWithCharacters(db);
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        for (int i = 0; i < 258; i++) {
          st.execute(
              "INSERT INTO p9_souls(owner,kind,identified,equipped,lvl) VALUES("
                  + ACTIVE_CHAR_ID
                  + ",'Soul_Fire',0,0,0)");
        }
      }
      long firstOid =
          queryLong(db, "SELECT min(oid) FROM p9_souls WHERE owner=" + ACTIVE_CHAR_ID);
      long secondOid =
          queryLong(
              db,
              "SELECT min(oid) FROM p9_souls WHERE owner="
                  + ACTIVE_CHAR_ID
                  + " AND oid>"
                  + firstOid);

      // 258 -> 257 (still over capacity, must succeed without deadlocking)
      require(
          Phase9WireSoulInventory.disassembleSouls(db, ACTIVE_CHAR_ID, List.of(firstOid)) == 1,
          "disassemble from 258 to 257 must succeed");
      require(
          queryLong(db, "SELECT count(*) FROM p9_souls WHERE owner=" + ACTIVE_CHAR_ID) == 257L,
          "257 souls must remain after first disassemble");
      require(
          queryLong(
                  db,
                  "SELECT n FROM p9_goods WHERE owner="
                      + ACTIVE_CHAR_ID
                      + " AND item='P9_Essence'")
              == 1L,
          "P9_Essence must increment to 1");

      // 257 -> 256 (reaches MAX_SOUL_CAPACITY, must succeed and sync all 256 slots)
      require(
          Phase9WireSoulInventory.disassembleSouls(db, ACTIVE_CHAR_ID, List.of(secondOid)) == 1,
          "disassemble from 257 to 256 must succeed");
      require(
          queryLong(db, "SELECT count(*) FROM p9_souls WHERE owner=" + ACTIVE_CHAR_ID) == 256L,
          "256 souls must remain after second disassemble");
      require(
          queryLong(
                  db,
                  "SELECT n FROM p9_goods WHERE owner="
                      + ACTIVE_CHAR_ID
                      + " AND item='P9_Essence'")
              == 2L,
          "P9_Essence must increment to 2");
      Map<Integer, Long> slots = Phase9WireSoulInventory.listSlots(db, ACTIVE_CHAR_ID);
      require(
          slots.size() == Phase9WireSoulInventory.MAX_SOUL_CAPACITY,
          "all 256 remaining souls must be tracked in p9_soul_slot after returning within capacity");
    }
  }

  private static void verifyEssenceOverflowRollsBackAtomically(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedSoulSchemaWithCharacters(db);
      long s0 =
          Phase9WireSoulInventory.storeSoulAtSlot(db, ACTIVE_CHAR_ID, "Soul_Fire", 0, true, 0);
      long s1 =
          Phase9WireSoulInventory.storeSoulAtSlot(db, ACTIVE_CHAR_ID, "Soul_Fire", 0, true, 1);
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "INSERT INTO p9_goods(owner,item,n) VALUES("
                + ACTIVE_CHAR_ID
                + ",'P9_Essence',"
                + (Integer.MAX_VALUE - 1)
                + ")");
      }

      expectIllegalArgument(
          () -> Phase9WireSoulInventory.disassembleSouls(db, ACTIVE_CHAR_ID, List.of(s0, s1)),
          "disassemble exceeding Integer.MAX_VALUE P9_Essence must throw IllegalArgumentException");
      require(
          queryLong(db, "SELECT count(*) FROM p9_souls WHERE owner=" + ACTIVE_CHAR_ID) == 2L,
          "overflow rollback must preserve all souls");
      require(
          Phase9WireSoulInventory.listSlots(db, ACTIVE_CHAR_ID).size() == 2,
          "overflow rollback must preserve all soul slots");
      require(
          queryLong(
                  db,
                  "SELECT n FROM p9_goods WHERE owner="
                      + ACTIVE_CHAR_ID
                      + " AND item='P9_Essence'")
              == (long) Integer.MAX_VALUE - 1L,
          "overflow rollback must leave P9_Essence unchanged");

      require(
          Phase9WireSoulInventory.disassembleSouls(db, ACTIVE_CHAR_ID, List.of(s0)) == 1,
          "exact Integer.MAX_VALUE P9_Essence disassemble must succeed");
      require(
          queryLong(
                  db,
                  "SELECT n FROM p9_goods WHERE owner="
                      + ACTIVE_CHAR_ID
                      + " AND item='P9_Essence'")
              == (long) Integer.MAX_VALUE,
          "P9_Essence must reach Integer.MAX_VALUE");

      expectIllegalArgument(
          () -> Phase9WireSoulInventory.disassembleSouls(db, ACTIVE_CHAR_ID, List.of(s1)),
          "disassemble past Integer.MAX_VALUE P9_Essence must throw IllegalArgumentException");
      require(
          queryLong(db, "SELECT count(*) FROM p9_souls WHERE owner=" + ACTIVE_CHAR_ID) == 1L,
          "remaining soul must stay intact on second overflow rejection");
    }
  }

  private static void seedCharacterSchema(Database db) throws Exception {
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
    }
  }

  private static void seedSoulSchemaWithCharacters(Database db) throws Exception {
    seedCharacterSchema(db);
    seedSoulTablesOnly(db);
  }

  private static void seedSoulTablesOnly(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE SoulInfo(Id TEXT PRIMARY KEY)");
      st.execute("INSERT INTO SoulInfo(Id) VALUES('Soul_Fire')");
      st.execute(
          "CREATE TABLE p9_souls("
              + "oid INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "owner INTEGER NOT NULL,"
              + "kind TEXT NOT NULL,"
              + "identified INTEGER NOT NULL DEFAULT 0,"
              + "equipped INTEGER NOT NULL DEFAULT 0,"
              + "lvl INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE p9_goods("
              + "owner INTEGER,"
              + "item TEXT,"
              + "n INTEGER CHECK(n>=0),"
              + "PRIMARY KEY(owner,item))");
    }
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
