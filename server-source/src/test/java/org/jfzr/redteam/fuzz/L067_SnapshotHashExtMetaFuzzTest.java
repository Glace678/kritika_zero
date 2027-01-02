// 【模块职责】L067 实弹靶场测试：复现染色与装备刻名快照哈希盲区，并验证 L067_ExtendedSnapshotHashGuard 100% 检出单字段篡改。
// 【上游入口与下游输出】独立运行于隔离临时 SQLite 库，通过反射调用 TradeEscrowBook.computeSnapshotHash 并接入 L067_ExtendedSnapshotHashGuard。
// 【线程模型与不变量】所有测试数据均落盘至临时目录并在 finally 清理，不触碰真实存档与存量业务代码。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后使用 javac --release 21 编译并以 java 运行本类 main 入口。

package org.jfzr.redteam.fuzz;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.stream.Stream;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.P12SocialService.TradeEscrowState;
import org.jfzr.feature.TradeEscrowBook;
import org.jfzr.redteam.guards.L067_ExtendedSnapshotHashGuard;

public final class L067_SnapshotHashExtMetaFuzzTest {
  private static final int OWNER_A = 1;
  private static final int OWNER_B = 2;
  private static final long ITEM_ROW_ID = 101L;
  private static final long ITEM_CANONICAL_UID = 9001L;
  private static final long ITEM_UID_64 = (2L << 32) | 0x0000_2329L;

  private static int checks;

  private L067_SnapshotHashExtMetaFuzzTest() {}

  public static void main(String[] args) throws Exception {
    verifyBaselineBlindSpotReproduced();
    verifyGuardSingleFieldTamperAndStability();
    verifyCanonicalUidVsRowIdAndOwnerIsolation();
    verifyMissingTablesGracefulSkip();
    verifyDyeOrderingDeterminism();
    verifyNullArgumentsRejected();
    verifyDeterministicFuzzMatrix();
    System.out.println("PASS L067_SnapshotHashExtMetaFuzzTest checks=" + checks);
  }

  private static void verifyBaselineBlindSpotReproduced() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-extmeta-base-");
    try (Database db = new Database(dir.resolve("base.db").toString(), SoloBalance.VANILLA);
        Connection conn = db.open()) {
      seedFullSchemaAndItem(conn, ITEM_ROW_ID, ITEM_CANONICAL_UID);
      TradeEscrowState state = buildTradeState("trade-l067-base", ITEM_CANONICAL_UID);
      Map<Long, Integer> quantities = Map.of(ITEM_CANONICAL_UID, 1);

      String before = invokeBaselineSnapshotHash(conn, state, quantities);
      execUpdate(conn, "UPDATE p3_dye SET color = ? WHERE instance = ? AND channel = ?",
          0xFF00AA, ITEM_ROW_ID, 0);
      String afterDye = invokeBaselineSnapshotHash(conn, state, quantities);
      check(before.equals(afterDye),
          "基线缺陷复现：篡改 p3_dye.color 后 TradeEscrowBook.computeSnapshotHash 不变");

      execUpdate(conn,
          "UPDATE p12_equipment_given_name SET given_name = ? "
              + "WHERE character_id = ? AND item_serial = ?",
          "TamperedBlade", OWNER_A, ITEM_CANONICAL_UID);
      String afterName = invokeBaselineSnapshotHash(conn, state, quantities);
      check(before.equals(afterName),
          "基线缺陷复现：篡改 p12_equipment_given_name.given_name 后基线哈希不变");
    } finally {
      deleteRecursive(dir);
    }
  }

  private static void verifyGuardSingleFieldTamperAndStability() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-extmeta-guard-");
    try (Database db = new Database(dir.resolve("guard.db").toString(), SoloBalance.VANILLA);
        Connection conn = db.open()) {
      seedFullSchemaAndItem(conn, ITEM_ROW_ID, ITEM_CANONICAL_UID);
      TradeEscrowState state = buildTradeState("trade-l067-guard", ITEM_CANONICAL_UID);
      Map<Long, Integer> quantities = Map.of(ITEM_CANONICAL_UID, 1);

      String h1 = computeGuardedSnapshotHash(conn, state, quantities, ITEM_ROW_ID,
          ITEM_CANONICAL_UID);
      String h2 = computeGuardedSnapshotHash(conn, state, quantities, ITEM_ROW_ID,
          ITEM_CANONICAL_UID);
      check(h1.equals(h2), "未篡改时接入守卫后的 SHA-256 必须严格稳定一致");

      execUpdate(conn, "UPDATE p3_dye SET color = ? WHERE instance = ? AND channel = ?",
          0x223344, ITEM_ROW_ID, 0);
      String afterDyeColor = computeGuardedSnapshotHash(conn, state, quantities, ITEM_ROW_ID,
          ITEM_CANONICAL_UID);
      check(!h1.equals(afterDyeColor), "篡改 p3_dye.color 必须触发 SHA-256 变化");

      execUpdate(conn, "INSERT INTO p3_dye(instance, channel, color) VALUES(?, ?, ?)",
          ITEM_ROW_ID, 2, 0x556677);
      String afterDyeInsert = computeGuardedSnapshotHash(conn, state, quantities, ITEM_ROW_ID,
          ITEM_CANONICAL_UID);
      check(!afterDyeColor.equals(afterDyeInsert), "新增 p3_dye 频道行必须触发 SHA-256 变化");
      assertGivenNameTamperChangesHash(conn, state, quantities, afterDyeInsert);
    } finally {
      deleteRecursive(dir);
    }
  }

  private static void assertGivenNameTamperChangesHash(
      Connection conn, TradeEscrowState state, Map<Long, Integer> quantities, String prevHash)
      throws Exception {
    execUpdate(conn,
        "UPDATE p12_equipment_given_name SET given_name = ? "
            + "WHERE character_id = ? AND item_serial = ?",
        "破灭之刃+15", OWNER_A, ITEM_CANONICAL_UID);
    String afterGivenName = computeGuardedSnapshotHash(conn, state, quantities, ITEM_ROW_ID,
        ITEM_CANONICAL_UID);
    check(!prevHash.equals(afterGivenName), "篡改 given_name 必须触发 SHA-256 变化");

    execUpdate(conn,
        "UPDATE p12_equipment_given_name SET updated_at = ? "
            + "WHERE character_id = ? AND item_serial = ?",
        2_000_000_000L, OWNER_A, ITEM_CANONICAL_UID);
    String afterUpdatedAt = computeGuardedSnapshotHash(conn, state, quantities, ITEM_ROW_ID,
        ITEM_CANONICAL_UID);
    check(!afterGivenName.equals(afterUpdatedAt), "篡改 updated_at 必须触发 SHA-256 变化");

    execUpdate(conn,
        "DELETE FROM p12_equipment_given_name WHERE character_id = ? AND item_serial = ?",
        OWNER_A, ITEM_CANONICAL_UID);
    String afterNameDelete = computeGuardedSnapshotHash(conn, state, quantities, ITEM_ROW_ID,
        ITEM_CANONICAL_UID);
    check(!afterUpdatedAt.equals(afterNameDelete), "删除刻名行必须触发 SHA-256 变化");
  }

  private static void verifyCanonicalUidVsRowIdAndOwnerIsolation() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-extmeta-key-");
    try (Database db = new Database(dir.resolve("key.db").toString(), SoloBalance.VANILLA);
        Connection conn = db.open()) {
      seedFullSchemaAndItem(conn, ITEM_ROW_ID, ITEM_UID_64);
      String baseHash = computeGuardOnlyHash(conn, OWNER_A, ITEM_ROW_ID, ITEM_UID_64);

      execUpdate(conn,
          "INSERT INTO p12_equipment_given_name(character_id, item_serial, given_name, updated_at) "
              + "VALUES(?, ?, ?, ?)",
          OWNER_A, ITEM_ROW_ID, "DecoyByRowId", 100L);
      String afterRowIdDecoy = computeGuardOnlyHash(conn, OWNER_A, ITEM_ROW_ID, ITEM_UID_64);
      check(baseHash.equals(afterRowIdDecoy),
          "p12_equipment_given_name 必须按 canonicalUid 查询，rowId 诱饵行不得污染哈希");

      execUpdate(conn,
          "INSERT INTO p12_equipment_given_name(character_id, item_serial, given_name, updated_at) "
              + "VALUES(?, ?, ?, ?)",
          OWNER_B, ITEM_UID_64, "OtherOwnerName", 200L);
      String afterOtherOwner = computeGuardOnlyHash(conn, OWNER_A, ITEM_ROW_ID, ITEM_UID_64);
      check(baseHash.equals(afterOtherOwner), "其他角色同 item_serial 刻名行不得污染当前角色哈希");

      execUpdate(conn,
          "UPDATE p12_equipment_given_name SET given_name = ? "
              + "WHERE character_id = ? AND item_serial = ?",
          "RealCanonicalUidName", OWNER_A, ITEM_UID_64);
      String afterRealUid = computeGuardOnlyHash(conn, OWNER_A, ITEM_ROW_ID, ITEM_UID_64);
      check(!baseHash.equals(afterRealUid), "修改 64 位 canonicalUid 对应刻名必须立即改变哈希");
    } finally {
      deleteRecursive(dir);
    }
  }

  private static void verifyMissingTablesGracefulSkip() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-extmeta-notbl-");
    try (Database db = new Database(dir.resolve("notbl.db").toString(), SoloBalance.VANILLA);
        Connection conn = db.open()) {
      seedCoreTables(conn, ITEM_ROW_ID, ITEM_CANONICAL_UID);
      String hNone1 = computeGuardOnlyHash(conn, OWNER_A, ITEM_ROW_ID, ITEM_CANONICAL_UID);
      String hNone2 = computeGuardOnlyHash(conn, OWNER_A, ITEM_ROW_ID, ITEM_CANONICAL_UID);
      check(hNone1.equals(hNone2), "缺双表时守卫安全跳过且哈希确定");

      createDyeTable(conn);
      execUpdate(conn, "INSERT INTO p3_dye(instance, channel, color) VALUES(?, ?, ?)",
          ITEM_ROW_ID, 1, 0xABCDEF);
      String hDyeOnly = computeGuardOnlyHash(conn, OWNER_A, ITEM_ROW_ID, ITEM_CANONICAL_UID);
      check(!hNone1.equals(hDyeOnly), "仅存在 p3_dye 表时仍应正常覆盖染色哈希");

      execUpdate(conn, "DROP TABLE p3_dye");
      createGivenNameTable(conn);
      execUpdate(conn,
          "INSERT INTO p12_equipment_given_name(character_id, item_serial, given_name, updated_at) "
              + "VALUES(?, ?, ?, ?)",
          OWNER_A, ITEM_CANONICAL_UID, "OnlyName", 777L);
      String hNameOnly = computeGuardOnlyHash(conn, OWNER_A, ITEM_ROW_ID, ITEM_CANONICAL_UID);
      check(!hNone1.equals(hNameOnly), "仅存在 p12_equipment_given_name 表时仍应正常覆盖刻名哈希");
    } finally {
      deleteRecursive(dir);
    }
  }

  private static void verifyDyeOrderingDeterminism() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-extmeta-order-");
    try (Database db1 = new Database(dir.resolve("ord1.db").toString(), SoloBalance.VANILLA);
        Database db2 = new Database(dir.resolve("ord2.db").toString(), SoloBalance.VANILLA);
        Connection c1 = db1.open();
        Connection c2 = db2.open()) {
      seedCoreTables(c1, ITEM_ROW_ID, ITEM_CANONICAL_UID);
      seedCoreTables(c2, ITEM_ROW_ID, ITEM_CANONICAL_UID);
      createDyeTable(c1);
      createDyeTable(c2);

      execUpdate(c1, "INSERT INTO p3_dye(instance, channel, color) VALUES(?, ?, ?)",
          ITEM_ROW_ID, 3, 0x333333);
      execUpdate(c1, "INSERT INTO p3_dye(instance, channel, color) VALUES(?, ?, ?)",
          ITEM_ROW_ID, 0, 0x111111);
      execUpdate(c1, "INSERT INTO p3_dye(instance, channel, color) VALUES(?, ?, ?)",
          ITEM_ROW_ID, 1, 0x222222);

      execUpdate(c2, "INSERT INTO p3_dye(instance, channel, color) VALUES(?, ?, ?)",
          ITEM_ROW_ID, 0, 0x111111);
      execUpdate(c2, "INSERT INTO p3_dye(instance, channel, color) VALUES(?, ?, ?)",
          ITEM_ROW_ID, 1, 0x222222);
      execUpdate(c2, "INSERT INTO p3_dye(instance, channel, color) VALUES(?, ?, ?)",
          ITEM_ROW_ID, 3, 0x333333);

      String h1 = computeGuardOnlyHash(c1, OWNER_A, ITEM_ROW_ID, ITEM_CANONICAL_UID);
      String h2 = computeGuardOnlyHash(c2, OWNER_A, ITEM_ROW_ID, ITEM_CANONICAL_UID);
      check(h1.equals(h2), "p3_dye 不同写入顺序经 ORDER BY channel, color 必须产出完全一致的哈希");
    } finally {
      deleteRecursive(dir);
    }
  }

  private static void verifyNullArgumentsRejected() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-extmeta-null-");
    try (Database db = new Database(dir.resolve("null.db").toString(), SoloBalance.VANILLA);
        Connection conn = db.open()) {
      boolean caughtNullMd = false;
      try {
        L067_ExtendedSnapshotHashGuard.appendMissingExtendedMeta(null, conn, 1, 1L, 1L);
      } catch (NullPointerException expected) {
        caughtNullMd = true;
      }
      check(caughtNullMd, "MessageDigest 为 null 时必须抛出 NullPointerException");

      boolean caughtNullConn = false;
      try {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        L067_ExtendedSnapshotHashGuard.appendMissingExtendedMeta(md, null, 1, 1L, 1L);
      } catch (NullPointerException expected) {
        caughtNullConn = true;
      }
      check(caughtNullConn, "Connection 为 null 时必须抛出 NullPointerException");
    } finally {
      deleteRecursive(dir);
    }
  }

  private static void verifyDeterministicFuzzMatrix() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-extmeta-fuzz-");
    Random rng = new Random(0x067C_AFE0_0001L);
    try (Database db = new Database(dir.resolve("fuzz.db").toString(), SoloBalance.VANILLA);
        Connection conn = db.open()) {
      seedFullSchemaAndItem(conn, ITEM_ROW_ID, ITEM_CANONICAL_UID);
      for (int round = 0; round < 100; round++) {
        runSingleFuzzRound(conn, rng, round);
      }
    } finally {
      deleteRecursive(dir);
    }
  }

  private static void runSingleFuzzRound(Connection conn, Random rng, int round) throws Exception {
    int ch = round % 4;
    int color = rng.nextInt(0x0100_0000);
    int mutatedColor = color ^ (1 + rng.nextInt(0x00FF_FFFF));
    String name = "Blade_" + round + "_" + rng.nextInt(100_000);
    String mutatedName = name + "_X";
    long updatedAt = 1_700_000_000_000L + round * 1000L;

    execUpdate(conn, "DELETE FROM p3_dye");
    execUpdate(conn, "DELETE FROM p12_equipment_given_name");
    execUpdate(conn, "INSERT INTO p3_dye(instance, channel, color) VALUES(?, ?, ?)",
        ITEM_ROW_ID, ch, color);
    execUpdate(conn,
        "INSERT INTO p12_equipment_given_name(character_id, item_serial, given_name, updated_at) "
            + "VALUES(?, ?, ?, ?)",
        OWNER_A, ITEM_CANONICAL_UID, name, updatedAt);

    String stable1 = computeGuardOnlyHash(conn, OWNER_A, ITEM_ROW_ID, ITEM_CANONICAL_UID);
    String stable2 = computeGuardOnlyHash(conn, OWNER_A, ITEM_ROW_ID, ITEM_CANONICAL_UID);
    check(stable1.equals(stable2), "fuzz round=" + round + " 未篡改必须稳定");

    execUpdate(conn, "UPDATE p3_dye SET color = ? WHERE instance = ? AND channel = ?",
        mutatedColor, ITEM_ROW_ID, ch);
    String afterDye = computeGuardOnlyHash(conn, OWNER_A, ITEM_ROW_ID, ITEM_CANONICAL_UID);
    check(!stable1.equals(afterDye), "fuzz round=" + round + " 篡改颜色必须变更哈希");

    execUpdate(conn, "UPDATE p3_dye SET color = ? WHERE instance = ? AND channel = ?",
        color, ITEM_ROW_ID, ch);
    execUpdate(conn,
        "UPDATE p12_equipment_given_name SET given_name = ? "
            + "WHERE character_id = ? AND item_serial = ?",
        mutatedName, OWNER_A, ITEM_CANONICAL_UID);
    String afterName = computeGuardOnlyHash(conn, OWNER_A, ITEM_ROW_ID, ITEM_CANONICAL_UID);
    check(!stable1.equals(afterName), "fuzz round=" + round + " 篡改刻名必须变更哈希");
  }

  private static TradeEscrowState buildTradeState(String tradeId, long canonicalUid) {
    return new TradeEscrowState(
        tradeId, OWNER_A, OWNER_B, "Bob", 100L, 0L, 200L, 0L,
        Set.of(canonicalUid), Set.of(), "LOCKED");
  }

  private static String invokeBaselineSnapshotHash(
      Connection conn, TradeEscrowState state, Map<Long, Integer> quantities) throws Exception {
    Method m = TradeEscrowBook.class.getDeclaredMethod(
        "computeSnapshotHash", Connection.class, TradeEscrowState.class, Map.class);
    m.setAccessible(true);
    return (String) m.invoke(null, conn, state, quantities);
  }

  private static String computeGuardedSnapshotHash(
      Connection conn, TradeEscrowState state, Map<Long, Integer> quantities,
      long rowId, long canonicalUid) throws Exception {
    String baseline = invokeBaselineSnapshotHash(conn, state, quantities);
    MessageDigest md = MessageDigest.getInstance("SHA-256");
    md.update(baseline.getBytes(StandardCharsets.UTF_8));
    L067_ExtendedSnapshotHashGuard.appendMissingExtendedMeta(
        md, conn, OWNER_A, rowId, canonicalUid);
    return HexFormat.of().formatHex(md.digest());
  }

  private static String computeGuardOnlyHash(
      Connection conn, int ownerId, long rowId, long canonicalUid) throws Exception {
    MessageDigest md = MessageDigest.getInstance("SHA-256");
    L067_ExtendedSnapshotHashGuard.appendMissingExtendedMeta(
        md, conn, ownerId, rowId, canonicalUid);
    return HexFormat.of().formatHex(md.digest());
  }

  private static void seedFullSchemaAndItem(Connection conn, long rowId, long canonicalUid)
      throws SQLException {
    seedCoreTables(conn, rowId, canonicalUid);
    createDyeTable(conn);
    createGivenNameTable(conn);
    execUpdate(conn, "INSERT INTO p3_dye(instance, channel, color) VALUES(?, ?, ?)",
        rowId, 0, 0x112233);
    execUpdate(conn,
        "INSERT INTO p12_equipment_given_name(character_id, item_serial, given_name, updated_at) "
            + "VALUES(?, ?, ?, ?)",
        OWNER_A, canonicalUid, "OriginalBlade", 1_700_000_000L);
  }

  private static void seedCoreTables(Connection conn, long rowId, long canonicalUid)
      throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character ("
          + "id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, delete_at INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory ("
          + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, "
          + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
          + "item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0, "
          + "grade TEXT NOT NULL DEFAULT '', stack_count INTEGER NOT NULL DEFAULT 1, "
          + "enhance_level INTEGER NOT NULL DEFAULT 0, option_choice TEXT NOT NULL DEFAULT '', "
          + "durability REAL, is_bound INTEGER NOT NULL DEFAULT 0, "
          + "expire_time TEXT NOT NULL DEFAULT '', equipped INTEGER NOT NULL DEFAULT 0)");
    }
    execUpdate(conn, "INSERT INTO game_character(id, account_id, name, delete_at) VALUES(?, ?, ?, ?)",
        OWNER_A, 10, "Alice", null);
    execUpdate(conn, "INSERT INTO game_character(id, account_id, name, delete_at) VALUES(?, ?, ?, ?)",
        OWNER_B, 20, "Bob", null);
    int serialLo = (int) (canonicalUid & 0xFFFF_FFFFL);
    int serialHi = (int) (canonicalUid >>> 32);
    execUpdate(conn,
        "INSERT INTO character_inventory(id, character_id, item_serial, item_serial_hi, item_id) "
            + "VALUES(?, ?, ?, ?, ?)",
        rowId, OWNER_A, serialLo, serialHi, "Weapon_Sword_01");
  }

  private static void createDyeTable(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS p3_dye("
          + "instance INTEGER NOT NULL, channel INTEGER NOT NULL, color INTEGER NOT NULL, "
          + "PRIMARY KEY(instance, channel))");
    }
  }

  private static void createGivenNameTable(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS p12_equipment_given_name("
          + "character_id INTEGER NOT NULL, item_serial INTEGER NOT NULL, "
          + "given_name TEXT NOT NULL, updated_at INTEGER NOT NULL, "
          + "PRIMARY KEY(character_id, item_serial))");
    }
  }

  private static void execUpdate(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    checks++;
  }

  private static void deleteRecursive(Path root) throws IOException {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(root)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
