/* 【模块职责】验证 L064_P12InventoryTownExpiryGuard 的 8 条背包路由主城存活门禁矩阵与 character_inventory 过期槽位 SQL 过滤契约。
 * 【上游入口与下游输出】使用独立临时目录与 SQLite 库驱动守卫胶囊，输出 JSON 断言统计并清理全部临时产物。
 * 【线程模型与不变量】单线程顺序执行，每次运行隔离临时库并在 finally 彻底清理，不触碰任何存量业务代码与库文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更守卫规则后以 java -ea org.jfzr.redteam.fuzz.L064_P12InventoryTownExpiryTest 执行回归。
 */

package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.redteam.guards.L064_P12InventoryTownExpiryGuard;
import org.jfzr.redteam.guards.L064_P12InventoryTownExpiryGuard.SlotSnapshot;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L064_P12InventoryTownExpiryTest {
  private static final int TEST_CHAR_ID = 6408;

  private static final int[] GATED_OPCODES = {
    P12InventoryTransformService.OP_INCREASE_BASE_STATUS,
    P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS,
    P12InventoryTransformService.OP_CHANGE_BASE_STATUS,
    P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT,
    P12InventoryTransformService.OP_SEND_PARCEL_BOX,
    P12InventoryTransformService.OP_EXP_SUPPORT_ITEM,
    P12InventoryTransformService.OP_SUMMON_NPC_PREPARE,
    P12InventoryTransformService.OP_SUMMON_NPC_BY_ITEM
  };

  private static final int[] NON_GATED_OPCODES = {
    P12InventoryTransformService.OP_AVATAR_QUICKSLOT_LIST,
    P12InventoryTransformService.OP_OTHER_PLAYER_DETAIL,
    P12InventoryTransformService.OP_SET_AUTO_PET_FOOD
  };

  private static int assertions;

  private L064_P12InventoryTownExpiryTest() {}

  public static void main(String[] args) throws Exception {
    verifyEightOpcodeGateMatrix();
    verifyNonGatedOpcodesNotBlocked();
    verifyUnexpiredSlotMatrixWithExpireColumn();
    verifyLegacySchemaWithoutExpireColumn();
    System.out.println(
        "{\"l064InventoryTownExpiryAssertions\":" + assertions + ",\"status\":\"PASS\"}");
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L064_P12InventoryTownExpiryTest failed: " + label);
    }
  }

  private static void verifyEightOpcodeGateMatrix() {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session townAlive = makeOnlineSession(TEST_CHAR_ID, channel, true, 120.0);
      Session dungeonAlive = makeOnlineSession(TEST_CHAR_ID, channel, false, 120.0);
      Session townDeadZero = makeOnlineSession(TEST_CHAR_ID, channel, true, 0.0);
      Session townDeadNeg = makeOnlineSession(TEST_CHAR_ID, channel, true, -5.0);
      Session townNanHp = makeOnlineSession(TEST_CHAR_ID, channel, true, Double.NaN);
      Session townInfHp = makeOnlineSession(TEST_CHAR_ID, channel, true, Double.POSITIVE_INFINITY);
      Session invalidCharOnline = makeOnlineSession(0, channel, true, 120.0);
      Session offlineCompat = makeOfflineSession(TEST_CHAR_ID);

      for (int op : GATED_OPCODES) {
        String hex = "0x" + Integer.toHexString(op);
        check(
            L064_P12InventoryTownExpiryGuard.requiresTownAliveGate(op),
            hex + " must be in town-alive gate");
        assertAllowed(townAlive, op, hex + " allowed for online town alive");
        assertRejected(dungeonAlive, op, hex + " rejected in dungeon");
        assertRejected(townDeadZero, op, hex + " rejected when HP=0");
        assertRejected(townDeadNeg, op, hex + " rejected when HP<0");
        assertRejected(townNanHp, op, hex + " rejected when HP=NaN");
        assertRejected(townInfHp, op, hex + " rejected when HP=+Inf");
        assertRejected(invalidCharOnline, op, hex + " rejected when online characterId<=0");
        assertRejected(null, op, hex + " rejected when session is null");
        assertAllowed(offlineCompat, op, hex + " allowed for offline unit-test session");
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyNonGatedOpcodesNotBlocked() {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session dungeonDead = makeOnlineSession(TEST_CHAR_ID, channel, false, 0.0);
      for (int op : NON_GATED_OPCODES) {
        String hex = "0x" + Integer.toHexString(op);
        check(
            !L064_P12InventoryTownExpiryGuard.requiresTownAliveGate(op),
            hex + " must not be gated");
        assertAllowed(dungeonDead, op, hex + " remains allowed in dungeon/dead state");
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyUnexpiredSlotMatrixWithExpireColumn() throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l064-inv-expiry-");
    Path dbPath = tempDir.resolve("expiry-matrix.db");
    try (Database db = new Database(dbPath.toString());
        Connection conn = db.open()) {
      createInventoryTableWithExpire(conn);
      String clause = L064_P12InventoryTownExpiryGuard.unexpiredSqlClause(conn);
      check(
          clause.contains("COALESCE(trim(expire_time), '') = ''")
              && clause.contains("julianday(expire_time) > julianday('now')"),
          "unexpiredSqlClause includes trim and julianday check");

      insertInventoryRow(conn, 101L, TEST_CHAR_ID, 1, 0, "PERM_NULL_ITEM", 3, 0, null);
      insertInventoryRow(conn, 102L, TEST_CHAR_ID, 1, 1, "PERM_EMPTY_ITEM", 5, 0, "");
      insertInventoryRow(conn, 103L, TEST_CHAR_ID, 1, 2, "PERM_BLANK_ITEM", 2, 0, "   ");
      insertInventoryRow(
          conn, 104L, TEST_CHAR_ID, 1, 3, "FUTURE_ITEM", 7, 0, "2099-01-01 00:00:00");
      insertInventoryRow(
          conn, 105L, TEST_CHAR_ID, 1, 4, "EXPIRED_ITEM", 4, 0, "2020-01-01 00:00:00");
      insertInventoryRow(
          conn, 106L, TEST_CHAR_ID, 1, 5, "EQUIPPED_ITEM", 1, 1, "2099-01-01 00:00:00");
      insertInventoryRow(
          conn, 107L, TEST_CHAR_ID, 1, 6, "MALFORMED_EXP_ITEM", 1, 0, "not-a-date");
      insertInventoryRow(conn, 108L, TEST_CHAR_ID, 1, 7, "ZERO_STACK_ITEM", 0, 0, null);
      insertInventoryRow(conn, 109L, TEST_CHAR_ID, 1, 8, "DUP_SLOT_A", 1, 0, null);
      insertInventoryRow(conn, 110L, TEST_CHAR_ID, 1, 8, "DUP_SLOT_B", 1, 0, null);

      assertSlotMatch(conn, 1, 0, 101L, "PERM_NULL_ITEM", 3, "null expire_time allowed");
      assertSlotMatch(conn, 1, 1, 102L, "PERM_EMPTY_ITEM", 5, "empty expire_time allowed");
      assertSlotMatch(conn, 1, 2, 103L, "PERM_BLANK_ITEM", 2, "blank expire_time allowed");
      assertSlotMatch(conn, 1, 3, 104L, "FUTURE_ITEM", 7, "future expire_time allowed");

      assertSlotRejected(conn, 1, 4, "expired item rejected");
      assertSlotRejected(conn, 1, 5, "equipped unexpired item rejected");
      assertSlotRejected(conn, 1, 6, "malformed expire_time fails closed");
      assertSlotRejected(conn, 1, 7, "zero stack count rejected");
      assertSlotRejected(conn, 1, 8, "ambiguous duplicate slot rejected");
      assertSlotRejected(conn, 1, 99, "missing slot rejected");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyLegacySchemaWithoutExpireColumn() throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l064-inv-legacy-");
    Path dbPath = tempDir.resolve("legacy-schema.db");
    try (Database db = new Database(dbPath.toString());
        Connection conn = db.open()) {
      try (Statement st = conn.createStatement()) {
        st.execute("DROP TABLE IF EXISTS character_inventory");
        st.execute(
            "CREATE TABLE character_inventory ("
                + "id INTEGER PRIMARY KEY, "
                + "character_id INTEGER NOT NULL, "
                + "slot_index INTEGER NOT NULL, "
                + "item_id TEXT NOT NULL, "
                + "stack_count INTEGER NOT NULL, "
                + "equipped INTEGER NOT NULL)");
        st.execute(
            "INSERT INTO character_inventory (id, character_id, slot_index, item_id, stack_count, equipped) "
                + "VALUES (201, " + TEST_CHAR_ID + ", 0, 'LEGACY_OK', 6, 0)");
        st.execute(
            "INSERT INTO character_inventory (id, character_id, slot_index, item_id, stack_count, equipped) "
                + "VALUES (202, " + TEST_CHAR_ID + ", 1, 'LEGACY_EQ', 1, 1)");
      }

      String clause = L064_P12InventoryTownExpiryGuard.unexpiredSqlClause(conn);
      check(clause.isEmpty(), "legacy schema without expire_time returns empty SQL clause");

      SlotSnapshot snap =
          L064_P12InventoryTownExpiryGuard.requireUnexpiredInventorySlot(conn, TEST_CHAR_ID, 3, 0);
      check(
          snap.rowId() == 201L
              && "LEGACY_OK".equals(snap.itemId())
              && snap.stackCount() == 6
              && snap.tab() == 0,
          "legacy schema returns valid SlotSnapshot with tab=0");
      assertSlotRejected(conn, 3, 1, "legacy schema still rejects equipped=1");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void assertAllowed(Session session, int opcode, String label) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    boolean rejected =
        L064_P12InventoryTownExpiryGuard.rejectIfNotOnlineTownAlive(session, opcode, overrides);
    check(!rejected && overrides.isEmpty(), label);
  }

  private static void assertRejected(Session session, int opcode, String label) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    boolean rejected =
        L064_P12InventoryTownExpiryGuard.rejectIfNotOnlineTownAlive(session, opcode, overrides);
    check(rejected && Integer.valueOf(1).equals(overrides.get("Result")), label);
  }

  private static void assertSlotMatch(
      Connection conn,
      int tab,
      int slot,
      long expectedRowId,
      String expectedItemId,
      int expectedStack,
      String label)
      throws Exception {
    SlotSnapshot snap =
        L064_P12InventoryTownExpiryGuard.requireUnexpiredInventorySlot(
            conn, TEST_CHAR_ID, tab, slot);
    check(
        snap.rowId() == expectedRowId
            && expectedItemId.equals(snap.itemId())
            && snap.stackCount() == expectedStack
            && snap.tab() == tab,
        label);
  }

  private static void assertSlotRejected(Connection conn, int tab, int slot, String label)
      throws Exception {
    boolean threw = false;
    try {
      L064_P12InventoryTownExpiryGuard.requireUnexpiredInventorySlot(
          conn, TEST_CHAR_ID, tab, slot);
    } catch (BusinessRejectionException expected) {
      threw = true;
    }
    check(threw, label);
  }

  private static void createInventoryTableWithExpire(Connection conn) throws Exception {
    try (Statement st = conn.createStatement()) {
      st.execute("DROP TABLE IF EXISTS character_inventory");
      st.execute(
          "CREATE TABLE character_inventory ("
              + "id INTEGER PRIMARY KEY, "
              + "character_id INTEGER NOT NULL, "
              + "tab INTEGER NOT NULL, "
              + "slot_index INTEGER NOT NULL, "
              + "item_id TEXT NOT NULL, "
              + "stack_count INTEGER NOT NULL, "
              + "equipped INTEGER NOT NULL, "
              + "expire_time TEXT)");
    }
  }

  private static void insertInventoryRow(
      Connection conn,
      long id,
      int characterId,
      int tab,
      int slotIndex,
      String itemId,
      int stackCount,
      int equipped,
      String expireTime)
      throws Exception {
    String sql =
        "INSERT INTO character_inventory "
            + "(id, character_id, tab, slot_index, item_id, stack_count, equipped, expire_time) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, id);
      ps.setInt(2, characterId);
      ps.setInt(3, tab);
      ps.setInt(4, slotIndex);
      ps.setString(5, itemId);
      ps.setInt(6, stackCount);
      ps.setInt(7, equipped);
      ps.setString(8, expireTime);
      ps.executeUpdate();
    }
  }

  private static Session makeOnlineSession(
      int charId, EmbeddedChannel channel, boolean inTown, double hp) {
    Session session = new Session("l064-inv-online-" + charId, channel, Stage.GAME);
    session.characterId(charId);
    session.account("L064InvProbe");
    session.villageEntry(inTown);
    session.combatPlayerHp(hp);
    return session;
  }

  private static Session makeOfflineSession(int charId) {
    Session session = new Session("l064-inv-offline-" + charId, null, null);
    session.characterId(charId);
    session.account("L064InvOffline");
    return session;
  }

  private static void deleteRecursively(Path dir) throws IOException {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (IOException ignored) {
                  path.toFile().deleteOnExit();
                }
              });
    }
  }
}
