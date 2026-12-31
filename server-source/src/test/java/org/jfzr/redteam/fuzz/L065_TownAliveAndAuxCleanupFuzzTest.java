/* 【模块职责】复现 L065 F3 死亡城镇会话放行印记及 F4 0xFA1F 出售残留 P12 附表孤儿记录，并验证 L065_TownAliveAndAuxCleanupGuard 100% 拦截与清零。
 * 【上游入口与下游输出】独立 main 入口驱动 Netty EmbeddedChannel 会话与隔离临时 SQLite 库，输出探针复现与断言统计，失败抛出 AssertionError。
 * 【线程模型与不变量】单线程隔离执行，临时目录与 EmbeddedChannel 在 finally 显式清理，零仓库文件污染、零存量文件修改。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更守卫规则或完成次日接线后，用 javac --release 21 编译并以 java -ea 运行本套件。
 */

package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.redteam.guards.L065_TownAliveAndAuxCleanupGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L065_TownAliveAndAuxCleanupFuzzTest {
  private static final int[] IMPRINTING_OPCODES = {
    L065_TownAliveAndAuxCleanupGuard.OP_IMP_EQUIP_C2S,
    L065_TownAliveAndAuxCleanupGuard.OP_IMP_UNEQUIP_C2S,
    L065_TownAliveAndAuxCleanupGuard.OP_IMP_COMPOSE_C2S,
    L065_TownAliveAndAuxCleanupGuard.OP_IMP_DISASM_C2S
  };

  private static final int[] P12_STATUS_UNLOCK_OPCODES = {
    P12InventoryTransformService.OP_INCREASE_BASE_STATUS,
    P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS,
    P12InventoryTransformService.OP_CHANGE_BASE_STATUS,
    P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT
  };

  private static int assertions;

  private L065_TownAliveAndAuxCleanupFuzzTest() {}

  public static void main(String[] args) throws Exception {
    probeF3DeadTownSessionBypassesPhase8ImprintingSceneCheck();
    verifyGuardBlocksDeadNonTownCrossCharAndAllowsAliveTown();
    verifyOfflineTestSessionCompatibilityAndCrossCharBlock();
    verifyDeterministicF3FuzzMatrix();
    probeF4SellLeavesP12AuxOrphansAndGuardClearsToZero();
    verifyMinimalSqliteDbSkipsMissingP12AuxTables();
    verifyAuxCleanupValidationAndRollbackAtomicity();
    System.out.println(
        "PASS L065_TownAliveAndAuxCleanupFuzzTest assertions=" + assertions);
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L065_TownAliveAndAuxCleanupFuzzTest failed: " + message);
    }
  }

  private static Session makeOnlineSession(
      EmbeddedChannel channel, int characterId, boolean inVillage, double hp) {
    Session session = new Session("l065-online-" + characterId, channel, Stage.GAME);
    session.characterId(characterId);
    session.villageEntry(inVillage);
    session.combatPlayerHp(hp);
    return session;
  }

  private static Session makeOfflineSession(int characterId, boolean inVillage, double hp) {
    Session session = new Session("l065-offline-" + characterId, null, null);
    session.characterId(characterId);
    session.villageEntry(inVillage);
    session.combatPlayerHp(hp);
    return session;
  }

  /**
   * Live F3 reproduction: Phase8GameplayRouter.isSceneAllowed only checks villageEntry() and
   * permits dead online town sessions for 0x2D1E/0xD823/0xDE4F/0x1C9A.
   */
  private static void probeF3DeadTownSessionBypassesPhase8ImprintingSceneCheck() throws Exception {
    Method isSceneAllowed =
        Phase8GameplayRouter.class.getDeclaredMethod("isSceneAllowed", int.class, Session.class);
    isSceneAllowed.setAccessible(true);

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session deadTownSession = makeOnlineSession(channel, 1001, true, 0.0);
      for (int op : IMPRINTING_OPCODES) {
        boolean baselineAllowed = (boolean) isSceneAllowed.invoke(null, op, deadTownSession);
        check(
            baselineAllowed,
            "F3 baseline reproduction: dead town session currently bypasses isSceneAllowed for 0x"
                + Integer.toHexString(op).toUpperCase());
        check(
            !L065_TownAliveAndAuxCleanupGuard.isOnlineTownAliveForCharacter(
                deadTownSession, 1001L),
            "F3 guard must reject dead town session for 0x"
                + Integer.toHexString(op).toUpperCase());
        check(
            L065_TownAliveAndAuxCleanupGuard.requiresTownAliveGate(op),
            "Imprinting opcode must be covered by requiresTownAliveGate: 0x"
                + Integer.toHexString(op).toUpperCase());
      }
      for (int op : P12_STATUS_UNLOCK_OPCODES) {
        check(
            L065_TownAliveAndAuxCleanupGuard.isP12StatusOrSlotUnlockOpcode(op)
                && L065_TownAliveAndAuxCleanupGuard.requiresTownAliveGate(op),
            "P12 status/unlock opcode must be covered: 0x"
                + Integer.toHexString(op).toUpperCase());
      }
    } finally {
      channel.finishAndReleaseAll();
    }
    System.out.println("PASS [F3] Dead town session bypass reproduced & blocked by guard");
  }

  private static void verifyGuardBlocksDeadNonTownCrossCharAndAllowsAliveTown() {
    check(
        !L065_TownAliveAndAuxCleanupGuard.isOnlineTownAliveForCharacter(null, 1001L),
        "null session must be rejected");

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      double[] deadHps = {0.0, -0.01, -1.0, Double.NaN, Double.POSITIVE_INFINITY};
      for (double hp : deadHps) {
        Session dead = makeOnlineSession(channel, 1001, true, hp);
        check(
            !L065_TownAliveAndAuxCleanupGuard.isOnlineTownAliveForCharacter(dead, 1001L),
            "dead/non-finite hp=" + hp + " must be rejected");
      }

      Session dungeonAlive = makeOnlineSession(channel, 1001, false, 150.0);
      check(
          !L065_TownAliveAndAuxCleanupGuard.isOnlineTownAliveForCharacter(dungeonAlive, 1001L),
          "non-town online session must be rejected");

      Session aliveTown = makeOnlineSession(channel, 1001, true, 150.0);
      check(
          !L065_TownAliveAndAuxCleanupGuard.isOnlineTownAliveForCharacter(aliveTown, 2002L),
          "cross-character online request must be rejected");
      check(
          !L065_TownAliveAndAuxCleanupGuard.isOnlineTownAliveForCharacter(aliveTown, 0L),
          "non-positive expectedCharacterId must be rejected");
      check(
          L065_TownAliveAndAuxCleanupGuard.isOnlineTownAliveForCharacter(aliveTown, 1001L),
          "alive town matching character must be allowed");

      aliveTown.revoke();
      check(
          !L065_TownAliveAndAuxCleanupGuard.isOnlineTownAliveForCharacter(aliveTown, 1001L),
          "revoked online session must be rejected");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyOfflineTestSessionCompatibilityAndCrossCharBlock() {
    Session offlineUnbound = makeOfflineSession(-1, false, 0.0);
    check(
        L065_TownAliveAndAuxCleanupGuard.isOnlineTownAliveForCharacter(offlineUnbound, 1001L),
        "offline test session without bound charId must pass");

    Session offlineMatching = makeOfflineSession(1001, false, 0.0);
    check(
        L065_TownAliveAndAuxCleanupGuard.isOnlineTownAliveForCharacter(offlineMatching, 1001L),
        "offline test session with matching charId must pass even when villageEntry=false,hp=0");

    check(
        !L065_TownAliveAndAuxCleanupGuard.isOnlineTownAliveForCharacter(offlineMatching, 2002L),
        "offline session with explicit cross-character mismatch must be rejected");

    offlineMatching.revoke();
    check(
        !L065_TownAliveAndAuxCleanupGuard.isOnlineTownAliveForCharacter(offlineMatching, 1001L),
        "revoked offline session must be rejected");
  }

  private static void verifyDeterministicF3FuzzMatrix() {
    Random rng = new Random(0x0065_F3F4L);
    double[] hps = {-50.0, -1.0, 0.0, Double.NaN, Double.POSITIVE_INFINITY, 0.5, 250.0};
    int[] charIds = {-1, 0, 101, 202};
    long[] expectedIds = {-1L, 0L, 101L, 202L};

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      for (int i = 0; i < 256; i++) {
        boolean online = rng.nextBoolean();
        boolean inVillage = rng.nextBoolean();
        int boundChar = charIds[rng.nextInt(charIds.length)];
        long expectedChar = expectedIds[rng.nextInt(expectedIds.length)];
        double hp = hps[rng.nextInt(hps.length)];

        Session session =
            online
                ? makeOnlineSession(channel, boundChar, inVillage, hp)
                : makeOfflineSession(boundChar, inVillage, hp);
        boolean expectedAllow = computeExpectedAllow(online, inVillage, boundChar, expectedChar, hp);
        boolean actualAllow =
            L065_TownAliveAndAuxCleanupGuard.isOnlineTownAliveForCharacter(session, expectedChar);
        check(
            actualAllow == expectedAllow,
            "fuzz case #" + i + " expected=" + expectedAllow + " actual=" + actualAllow);
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static boolean computeExpectedAllow(
      boolean online, boolean inVillage, int boundChar, long expectedChar, double hp) {
    if (expectedChar <= 0L) {
      return false;
    }
    if (!online) {
      return boundChar <= 0 || (long) boundChar == expectedChar;
    }
    return inVillage
        && boundChar > 0
        && (long) boundChar == expectedChar
        && Double.isFinite(hp)
        && hp > 0.0;
  }

  /**
   * Live F4 reproduction: 0xFA1F batch sale via P12StockSaveBridge.sellInventoryItemsAtomic deletes
   * character_inventory, equipment_instance_status, and solo_enhance_blessing, but leaves orphan
   * rows in p12_item_jewel_sockets, p12_item_star_engrave, and p12_item_star_engrave_pieces.
   */
  private static void probeF4SellLeavesP12AuxOrphansAndGuardClearsToZero() throws Exception {
    Path tempDir = Files.createTempDirectory("l065-f4-sell-");
    try (Database db = new Database(tempDir.resolve("f4.db").toString())) {
      prepareSellFixture(db, 101, 7001L, 7002L, 202, 8001L);
      seedP12AndLegacyAuxRows(db, 101L, 7001L);
      seedP12AndLegacyAuxRows(db, 101L, 7002L);
      seedP12AndLegacyAuxRows(db, 202L, 8001L);

      P12WaveStateDao stateDao = new P12WaveStateDao(db);
      var sale =
          P12StockSaveBridge.sellInventoryItemsAtomic(
              stateDao, 101, List.of(new P12StockSaveBridge.SellItemRequest(0, 0, 1)));
      check(sale.applied(), "F4: 0xFA1F sale must commit");
      check(countWhere(db, "character_inventory", "id=7001") == 0, "F4: sold row deleted");
      check(
          countWhere(db, "equipment_instance_status", "instance_id=7001") == 0,
          "F4: legacy equipment_instance_status cleaned");
      check(
          countWhere(db, "solo_enhance_blessing", "instance_id=7001") == 0,
          "F4: legacy solo_enhance_blessing cleaned");

      // Baseline bug proof: all 3 P12 aux tables still hold orphan records after 0xFA1F sale.
      check(
          countWhere(db, "p12_item_jewel_sockets", "character_id=101 AND item_row_id=7001") == 1,
          "F4 reproduction: p12_item_jewel_sockets orphan remains");
      check(
          countWhere(db, "p12_item_star_engrave", "character_id=101 AND item_row_id=7001") == 1,
          "F4 reproduction: p12_item_star_engrave orphan remains");
      check(
          countWhere(db, "p12_item_star_engrave_pieces", "character_id=101 AND item_row_id=7001")
              == 2,
          "F4 reproduction: p12_item_star_engrave_pieces orphans remain");

      // Apply L065 guard inside a transaction and verify zero orphans + bystander isolation.
      int deleted;
      try (Connection conn = db.open()) {
        conn.setAutoCommit(false);
        deleted = L065_TownAliveAndAuxCleanupGuard.cleanupP12EquipmentAuxTablesInTx(conn, 101L, 7001L);
        conn.commit();
      }
      check(deleted == 4, "F4 guard must delete 1 socket + 1 star + 2 pieces = 4 rows");
      assertP12Counts(db, 101L, 7001L, 0, 0, 0, "sold item aux cleared to zero");
      assertP12Counts(db, 101L, 7002L, 1, 1, 2, "same-character unsold item untouched");
      assertP12Counts(db, 202L, 8001L, 1, 1, 2, "other-character item untouched");

      // Idempotency check.
      try (Connection conn = db.open()) {
        conn.setAutoCommit(false);
        int secondPass =
            L065_TownAliveAndAuxCleanupGuard.cleanupP12EquipmentAuxTablesInTx(conn, 101L, 7001L);
        conn.commit();
        check(secondPass == 0, "F4 guard second cleanup pass must be idempotent (0)");
      }
    } finally {
      deleteRecursive(tempDir);
    }
    System.out.println("PASS [F4] 0xFA1F P12 aux orphan leak reproduced & cleared to zero");
  }

  private static void verifyMinimalSqliteDbSkipsMissingP12AuxTables() throws Exception {
    Path tempDir = Files.createTempDirectory("l065-f4-minimal-");
    try (Database emptyDb = new Database(tempDir.resolve("empty.db").toString());
        Database partialDb = new Database(tempDir.resolve("partial.db").toString())) {
      try (Connection conn = emptyDb.open()) {
        conn.setAutoCommit(false);
        int removed =
            L065_TownAliveAndAuxCleanupGuard.cleanupP12EquipmentAuxTablesInTx(conn, 101L, 7001L);
        conn.commit();
        check(removed == 0, "minimal DB with 0 P12 tables must return 0 without SQL error");
      }

      exec(
          partialDb,
          "CREATE TABLE p12_item_star_engrave("
              + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
              + "star_level INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, "
              + "PRIMARY KEY(character_id,item_row_id))");
      exec(partialDb, "INSERT INTO p12_item_star_engrave VALUES(101, 7001, 3, 1000)");
      try (Connection conn = partialDb.open()) {
        conn.setAutoCommit(false);
        int removed =
            L065_TownAliveAndAuxCleanupGuard.cleanupP12EquipmentAuxTablesInTx(conn, 101L, 7001L);
        conn.commit();
        check(removed == 1, "partial DB must clean existing table and skip missing tables");
      }
      check(
          countWhere(partialDb, "p12_item_star_engrave", "character_id=101 AND item_row_id=7001")
              == 0,
          "partial DB existing table row deleted");
    } finally {
      deleteRecursive(tempDir);
    }
  }

  private static void verifyAuxCleanupValidationAndRollbackAtomicity() throws Exception {
    Path tempDir = Files.createTempDirectory("l065-f4-tx-");
    try (Database db = new Database(tempDir.resolve("tx.db").toString())) {
      createAuxTables(db);
      seedP12AndLegacyAuxRows(db, 101L, 7001L);
      try (Connection conn = db.open()) {
        expectIllegalArg(
            () -> L065_TownAliveAndAuxCleanupGuard.cleanupP12EquipmentAuxTablesInTx(null, 101L, 7001L),
            "null connection rejected");
        expectIllegalArg(
            () -> L065_TownAliveAndAuxCleanupGuard.cleanupP12EquipmentAuxTablesInTx(conn, 0L, 7001L),
            "non-positive characterId rejected");
        expectIllegalArg(
            () -> L065_TownAliveAndAuxCleanupGuard.cleanupP12EquipmentAuxTablesInTx(conn, 101L, -5L),
            "non-positive itemRowId rejected");

        conn.setAutoCommit(false);
        int deleted =
            L065_TownAliveAndAuxCleanupGuard.cleanupP12EquipmentAuxTablesInTx(conn, 101L, 7001L);
        check(deleted == 4, "pre-rollback cleanup deletes 4 rows");
        conn.rollback();
      }
      assertP12Counts(db, 101L, 7001L, 1, 1, 2, "rollback restores all 3 P12 aux tables");
    } finally {
      deleteRecursive(tempDir);
    }
  }

  private static void prepareSellFixture(
      Database db, int charA, long sellRowA, long keepRowA, int charB, long keepRowB)
      throws SQLException {
    db.applySchema();
    createAuxTables(db);
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS character_inventory("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
            + "slot_key INTEGER, slot_index INTEGER NOT NULL, item_serial INTEGER, "
            + "item_serial_hi INTEGER, item_id TEXT NOT NULL, item_row_id INTEGER, "
            + "grade TEXT, durability REAL, stack_count INTEGER NOT NULL, "
            + "equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0, "
            + "enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT)");
    exec(db, "CREATE TABLE IF NOT EXISTS economy_enhance_pity(instance_id INTEGER PRIMARY KEY)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS ItemInfo("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, Grade TEXT, "
            + "ItemLevel INTEGER DEFAULT 1, MaxStackCount INTEGER, SellPrice INTEGER, "
            + "CanSellTotheShop TEXT)");
    exec(db, "INSERT OR REPLACE INTO account(id, login) VALUES(1, 'l065-f4-a'), (2, 'l065-f4-b')");
    exec(
        db,
        "INSERT OR REPLACE INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia) "
            + "VALUES(" + charA + ",1,0,'L065A',1,60,10000,0), (" + charB + ",2,0,'L065B',1,60,10000,0)");
    exec(
        db,
        "INSERT INTO ItemInfo(row_id,Id,InventoryTab,Grade,MaxStackCount,SellPrice,CanSellTotheShop) "
            + "VALUES(1,'Sword_L065_F4','EQUIPMENT_TAB','RARE',1,250,'true')");
    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab) VALUES"
            + "(" + sellRowA + "," + charA + ",0,0,9101,0,'Sword_L065_F4',1,'RARE',100.0,1,0,0),"
            + "(" + keepRowA + "," + charA + ",1,1,9102,0,'Sword_L065_F4',1,'RARE',100.0,1,0,0),"
            + "(" + keepRowB + "," + charB + ",0,0,9103,0,'Sword_L065_F4',1,'RARE',100.0,1,0,0)");
  }

  private static void createAuxTables(Database db) throws SQLException {
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS equipment_instance_status("
            + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, "
            + "value REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(instance_id,kind,status_key))");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS solo_enhance_blessing("
            + "instance_id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, misses INTEGER NOT NULL)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS p12_item_jewel_sockets("
            + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
            + "socket_count INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, "
            + "PRIMARY KEY(character_id,item_row_id))");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS p12_item_star_engrave("
            + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
            + "star_level INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, "
            + "PRIMARY KEY(character_id,item_row_id))");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS p12_item_star_engrave_pieces("
            + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
            + "piece_slot INTEGER NOT NULL, active INTEGER NOT NULL DEFAULT 0, "
            + "attempt_count INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, "
            + "PRIMARY KEY(character_id,item_row_id,piece_slot))");
  }

  private static void seedP12AndLegacyAuxRows(Database db, long charId, long rowId)
      throws SQLException {
    exec(
        db,
        "INSERT INTO equipment_instance_status VALUES("
            + rowId + ",'STATUS','AttackPower',120.0,'BASE')");
    exec(db, "INSERT INTO solo_enhance_blessing VALUES(" + rowId + "," + charId + ",2)");
    exec(db, "INSERT INTO p12_item_jewel_sockets VALUES(" + charId + "," + rowId + ",2,1000)");
    exec(db, "INSERT INTO p12_item_star_engrave VALUES(" + charId + "," + rowId + ",4,1000)");
    exec(
        db,
        "INSERT INTO p12_item_star_engrave_pieces VALUES("
            + charId + "," + rowId + ",0,1,2,1000), (" + charId + "," + rowId + ",1,1,1,1000)");
  }

  private static void assertP12Counts(
      Database db, long charId, long rowId, int sock, int star, int pieces, String label)
      throws SQLException {
    String cond = "character_id=" + charId + " AND item_row_id=" + rowId;
    check(countWhere(db, "p12_item_jewel_sockets", cond) == sock, label + " sockets");
    check(countWhere(db, "p12_item_star_engrave", cond) == star, label + " star_engrave");
    check(countWhere(db, "p12_item_star_engrave_pieces", cond) == pieces, label + " star_pieces");
  }

  private static int countWhere(Database db, String table, String where) throws SQLException {
    try (Connection conn = db.open()) {
      if (!TradeModels.tableExists(conn, table)) {
        return 0;
      }
      try (PreparedStatement ps =
              conn.prepareStatement("SELECT COUNT(*) FROM " + table + " WHERE " + where);
          ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void exec(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  @FunctionalInterface
  private interface SqlAction {
    void run() throws Exception;
  }

  private static void expectIllegalArg(SqlAction action, String message) {
    try {
      action.run();
      check(false, message + " (no exception thrown)");
    } catch (IllegalArgumentException expected) {
      check(true, message);
    } catch (Exception other) {
      check(false, message + " (unexpected exception: " + other + ")");
    }
  }

  private static void deleteRecursive(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(root)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
