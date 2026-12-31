/* 【模块职责】复现 F2 星纹刻印目标白名单与材料扫描/扣减双绕过，并验证 L065_StarEngraveMaterialAndTargetGuard 全矩阵防御。
 * 【上游入口与下游输出】独立临时 SQLite 库驱动 StarEngraveService 与 L065_StarEngraveMaterialAndTargetGuard，输出 JSON 断言统计。
 * 【线程模型与不变量】每个用例使用独立临时目录并在 finally 清理目录与规则覆盖，绝不修改仓库持久数据或存量业务代码。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更星刻目标或材料安全谓词后使用 java -ea 执行本靶场验证。
 */

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.StarEngraveRuleCatalog;
import org.jfzr.feature.StarEngraveService;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L065_StarEngraveMaterialAndTargetGuard;
import org.jfzr.redteam.guards.L065_StarEngraveMaterialAndTargetGuard.MaterialRow;
import org.jfzr.session.Session;

public final class L065_StarEngraveBypassFuzzTest {
  private static final int CHAR_ID = 26501;
  private static final int OTHER_CHAR_ID = 26502;

  private static final long ROW_EQUIPPED_AVATAR = 81001L;
  private static final long ROW_EQUIPPED_PET = 81002L;
  private static final long ROW_IMPRINTING_TARGET = 81003L;
  private static final long ROW_PARTLESS_EQUIP_TAB = 81004L;
  private static final long ROW_EQUIPPED_WEAPON = 81005L;
  private static final long ROW_BACKPACK_ARMOR = 81006L;
  private static final long ROW_WRONG_TAB_WEAPON = 81007L;
  private static final long ROW_EXPIRED_WEAPON = 81008L;
  private static final long ROW_STACKED_WEAPON = 81009L;
  private static final long ROW_OTHER_CHAR_WEAPON = 81010L;

  private static final long ROW_MAT_NEG_SLOT = 82001L;
  private static final long ROW_MAT_TIMED_FUTURE = 82002L;
  private static final long ROW_MAT_TIMED_EXPIRED = 82003L;
  private static final long ROW_MAT_EQUIPPED = 82004L;
  private static final long ROW_MAT_NEG_TAB = 82005L;
  private static final long ROW_MAT_IMPRINTING_BOUND = 82006L;
  private static final long ROW_MAT_PERM_A = 82007L;
  private static final long ROW_MAT_PERM_B = 82008L;
  private static final long ROW_UP_MAT_TIMED = 82009L;
  private static final long ROW_UP_MAT_PERM = 82010L;

  private static final String MAT_PIECE = "L065_STAR_PIECE_MAT";
  private static final String MAT_LEVELUP = "L065_STAR_UP_MAT";

  private static int assertions;

  private L065_StarEngraveBypassFuzzTest() {}

  public static void main(String[] args) throws Exception {
    try {
      verifyPurePredicateMatrix();
      verifyF2LiveDualBypassReproduction();
      verifyTargetWhitelistGuardMatrix();
      verifyMaterialGuardAndAtomicDeductionMatrix();
      verifyGuardedEndToEndAndLegacySchemaCompat();
      System.out.println("{\"l065StarEngraveFuzzAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      StarEngraveRuleCatalog.clearTestOverride();
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L065 StarEngrave fuzz test failed: " + label);
    }
  }

  private static void expectRejected(SqlAction action, String label) throws Exception {
    try {
      action.run();
      check(false, label + " should throw BusinessRejectionException");
    } catch (BusinessRejectionException expected) {
      check(expected.getMessage() != null && !expected.getMessage().isBlank(), label);
    }
  }

  @FunctionalInterface
  private interface SqlAction {
    void run() throws Exception;
  }

  private static void verifyPurePredicateMatrix() {
    check(
        !L065_StarEngraveMaterialAndTargetGuard.isStrictEquipmentRow(4, "AVATAR_TAB", "AVATAR_HAIR"),
        "pure target predicate rejects avatar");
    check(
        !L065_StarEngraveMaterialAndTargetGuard.isStrictEquipmentRow(3, "PET_TAB", "PET"),
        "pure target predicate rejects pet");
    check(
        !L065_StarEngraveMaterialAndTargetGuard.isStrictEquipmentRow(0, "EQUIPMENT_TAB", "  "),
        "pure target predicate rejects blank equipPart");
    check(
        L065_StarEngraveMaterialAndTargetGuard.isStrictEquipmentRow(0, "EQUIPMENT_TAB", "WEAPON"),
        "pure target predicate allows valid equipment");

    check(
        !L065_StarEngraveMaterialAndTargetGuard.isSafeMaterialRow(2, -1, 0, 5, null, false),
        "pure material predicate rejects slot_index=-1");
    check(
        !L065_StarEngraveMaterialAndTargetGuard.isSafeMaterialRow(
            2, 0, 0, 5, "2099-12-31 23:59:59", false),
        "pure material predicate rejects timed material");
    check(
        !L065_StarEngraveMaterialAndTargetGuard.isSafeMaterialRow(2, 0, 1, 5, null, false),
        "pure material predicate rejects equipped=1");
    check(
        !L065_StarEngraveMaterialAndTargetGuard.isSafeMaterialRow(-1, 0, 0, 5, null, false),
        "pure material predicate rejects negative tab");
    check(
        !L065_StarEngraveMaterialAndTargetGuard.isSafeMaterialRow(2, 0, 0, 5, null, true),
        "pure material predicate rejects imprinting-bound material");
    check(
        L065_StarEngraveMaterialAndTargetGuard.isSafeMaterialRow(2, 0, 0, 5, "", false),
        "pure material predicate allows permanent visible material");
  }

  private static void verifyF2LiveDualBypassReproduction() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l065-f2-repro-");
    Path dbFile = dir.resolve("f2-repro.db");
    StarEngraveRuleCatalog.setTestOverride(deterministicRuleSet(1, 1));
    try (Database db = new Database(dbFile.toString())) {
      seedFullFixture(db, false);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session session = makeSession(CHAR_ID, "F2Probe");

      // F2 绕过 1：主干未接线时，已穿戴时装(tab=4) + 仅负槽/限时材料仍返回 Result=0, IsMakeSuccess=true
      Map<String, Object> avatarOut = invokeMakePiece(dao, session, ROW_EQUIPPED_AVATAR);
      check(
          Integer.valueOf(0).equals(avatarOut.get("Result")),
          "F2 live repro: unpatched service allows equipped avatar (Result=0)");
      check(
          Boolean.TRUE.equals(avatarOut.get("IsMakeSuccess")),
          "F2 live repro: unpatched service returns IsMakeSuccess=true on avatar");
      check(
          queryRowStack(db, ROW_MAT_NEG_SLOT) == 2,
          "F2 live repro: unpatched service consumed slot_index=-1 hidden material");

      // F2 绕过 2：已穿戴宠物(tab=3) 同样被放行并继续消耗负槽材料，且 0xD7DA 消耗限时升级材料
      Map<String, Object> petOut = invokeMakePiece(dao, session, ROW_EQUIPPED_PET);
      check(
          Integer.valueOf(0).equals(petOut.get("Result")),
          "F2 live repro: unpatched service allows equipped pet (Result=0)");
      Map<String, Object> petUp = invokeLevelUp(dao, session, ROW_EQUIPPED_PET);
      check(
          Integer.valueOf(0).equals(petUp.get("Result")),
          "F2 live repro: unpatched levelUp succeeds using timed material");
      check(
          queryRowStack(db, ROW_UP_MAT_TIMED) == 2,
          "F2 live repro: unpatched levelUp consumed timed material");
    } finally {
      StarEngraveRuleCatalog.clearTestOverride();
      deleteTree(dir);
    }
  }

  private static void verifyTargetWhitelistGuardMatrix() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l065-target-guard-");
    Path dbFile = dir.resolve("target-guard.db");
    try (Database db = new Database(dbFile.toString())) {
      seedFullFixture(db, true);
      try (Connection conn = db.open()) {
        assertInvalidTargetsRejected(conn);
        String weaponId =
            L065_StarEngraveMaterialAndTargetGuard.assertOwnsStrictEquipmentInTx(
                conn, CHAR_ID, ROW_EQUIPPED_WEAPON);
        check("L065_WEAPON_MAIN".equals(weaponId), "guard allows equipped combat gear (tab=0, equipped=1)");

        String armorId =
            L065_StarEngraveMaterialAndTargetGuard.assertOwnsStrictEquipmentInTx(
                conn, CHAR_ID, ROW_BACKPACK_ARMOR);
        check("L065_ARMOR_BAG".equals(armorId), "guard allows backpack combat gear (tab=0, equipped=0)");
      }
    } finally {
      deleteTree(dir);
    }
  }

  private static void assertInvalidTargetsRejected(Connection conn) throws Exception {
    long[] invalidRows = {
      ROW_EQUIPPED_AVATAR,
      ROW_EQUIPPED_PET,
      ROW_IMPRINTING_TARGET,
      ROW_PARTLESS_EQUIP_TAB,
      ROW_WRONG_TAB_WEAPON,
      ROW_EXPIRED_WEAPON,
      ROW_STACKED_WEAPON,
      ROW_OTHER_CHAR_WEAPON
    };
    String[] labels = {
      "target guard rejects equipped avatar (tab=4)",
      "target guard rejects equipped pet (tab=3)",
      "target guard rejects p8_imprinting_slot bound item",
      "target guard rejects partless EQUIPMENT_TAB junk",
      "target guard rejects non-zero tab weapon",
      "target guard rejects expired weapon",
      "target guard rejects stack_count>1 weapon",
      "target guard rejects other character weapon"
    };
    for (int i = 0; i < invalidRows.length; i++) {
      long rowId = invalidRows[i];
      expectRejected(
          () ->
              L065_StarEngraveMaterialAndTargetGuard.assertOwnsStrictEquipmentInTx(
                  conn, CHAR_ID, rowId),
          labels[i]);
    }
  }

  private static void verifyMaterialGuardAndAtomicDeductionMatrix() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l065-mat-guard-");
    Path dbFile = dir.resolve("mat-guard.db");
    try (Database db = new Database(dbFile.toString())) {
      seedFullFixture(db, false);
      assertUnsafeMaterialsIgnoredAndBlocked(db);
      assertMixedInventoryConsumesOnlyPermanentVisible(db);
      assertInsufficientPermanentStockRollsBackAtomically(db);
    } finally {
      deleteTree(dir);
    }
  }

  private static void assertUnsafeMaterialsIgnoredAndBlocked(Database db) throws Exception {
    try (Connection conn = db.open()) {
      List<MaterialRow> scanned =
          L065_StarEngraveMaterialAndTargetGuard.findSafeMaterialRowsInTx(
              conn, CHAR_ID, ROW_EQUIPPED_WEAPON, MAT_PIECE);
      check(scanned.isEmpty(), "scan returns 0 rows when only unsafe materials exist");

      long[] unsafeRows = {
        ROW_MAT_NEG_SLOT,
        ROW_MAT_TIMED_FUTURE,
        ROW_MAT_TIMED_EXPIRED,
        ROW_MAT_EQUIPPED,
        ROW_MAT_NEG_TAB,
        ROW_MAT_IMPRINTING_BOUND
      };
      for (long rowId : unsafeRows) {
        int before = queryRowStack(db, rowId);
        expectRejected(
            () ->
                L065_StarEngraveMaterialAndTargetGuard.deductSafeMaterialRowInTx(
                    conn, CHAR_ID, rowId, before, 1),
            "direct deduct rejects unsafe material row " + rowId);
        check(queryRowStack(db, rowId) == before, "unsafe material row untouched: " + rowId);
      }
    }
  }

  private static void assertMixedInventoryConsumesOnlyPermanentVisible(Database db)
      throws Exception {
    insertPermanentMaterials(db);
    P12WaveStateDao dao = new P12WaveStateDao(db);
    List<P12StockSaveBridge.InventorySlotSync> synced =
        dao.runAtomic(
            true,
            conn ->
                L065_StarEngraveMaterialAndTargetGuard.consumeSafeMaterialsInTx(
                    conn,
                    CHAR_ID,
                    ROW_EQUIPPED_WEAPON,
                    List.of(new StarEngraveRuleCatalog.MaterialCost(MAT_PIECE, 4))));
    check(synced.size() == 2, "mixed consumption syncs 2 permanent visible slots");
    check(queryRowStack(db, ROW_MAT_PERM_A) == 0, "permanent slot A fully consumed and deleted");
    check(queryRowStack(db, ROW_MAT_PERM_B) == 1, "permanent slot B partially deducted (3->1)");
    check(queryRowStack(db, ROW_MAT_NEG_SLOT) == 3, "slot_index=-1 material untouched");
    check(queryRowStack(db, ROW_MAT_TIMED_FUTURE) == 3, "timed future material untouched");
    check(queryRowStack(db, ROW_MAT_IMPRINTING_BOUND) == 1, "imprinting-bound row untouched");
  }

  private static void assertInsufficientPermanentStockRollsBackAtomically(Database db)
      throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    expectRejected(
        () ->
            dao.runAtomic(
                true,
                conn ->
                    L065_StarEngraveMaterialAndTargetGuard.consumeSafeMaterialsInTx(
                        conn,
                        CHAR_ID,
                        ROW_EQUIPPED_WEAPON,
                        List.of(new StarEngraveRuleCatalog.MaterialCost(MAT_PIECE, 2)))),
        "insufficient permanent visible stock rejects even when hidden/timed stacks exist");
    check(queryRowStack(db, ROW_MAT_PERM_B) == 1, "atomic rollback preserves remaining permanent stack");
    check(queryRowStack(db, ROW_MAT_NEG_SLOT) == 3, "atomic rollback leaves hidden stack untouched");
    check(queryRowStack(db, ROW_MAT_TIMED_FUTURE) == 3, "atomic rollback leaves timed stack untouched");
  }

  private static void verifyGuardedEndToEndAndLegacySchemaCompat() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l065-e2e-legacy-");
    Path dbFile = dir.resolve("e2e-legacy.db");
    try (Database db = new Database(dbFile.toString())) {
      seedFullFixture(db, true);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      for (long validTarget : new long[] {ROW_EQUIPPED_WEAPON, ROW_BACKPACK_ARMOR}) {
        dao.runAtomic(
            true,
            conn -> {
              L065_StarEngraveMaterialAndTargetGuard.assertOwnsStrictEquipmentInTx(
                  conn, CHAR_ID, validTarget);
              L065_StarEngraveMaterialAndTargetGuard.consumeSafeMaterialsInTx(
                  conn,
                  CHAR_ID,
                  validTarget,
                  List.of(
                      new StarEngraveRuleCatalog.MaterialCost(MAT_PIECE, 1),
                      new StarEngraveRuleCatalog.MaterialCost(MAT_LEVELUP, 1)));
              return null;
            });
      }
      check(queryRowStack(db, ROW_MAT_PERM_A) == 0, "valid equipped+backpack e2e consumed perm piece mat");
      check(queryRowStack(db, ROW_UP_MAT_PERM) == 3, "valid equipped+backpack e2e consumed perm levelup mat");
      check(queryRowStack(db, ROW_UP_MAT_TIMED) == 3, "timed levelup mat untouched during e2e");
    } finally {
      deleteTree(dir);
    }
    verifyLegacyMinimalSchemaCompat();
  }

  private static void verifyLegacyMinimalSchemaCompat() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l065-minimal-");
    Path dbFile = dir.resolve("minimal.db");
    try (Database db = new Database(dbFile.toString())) {
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE character_inventory ("
                + "id INTEGER PRIMARY KEY,"
                + "character_id INTEGER NOT NULL,"
                + "slot_index INTEGER NOT NULL,"
                + "item_id TEXT NOT NULL,"
                + "stack_count INTEGER NOT NULL,"
                + "equipped INTEGER NOT NULL DEFAULT 0)");
        st.execute(
            "INSERT INTO character_inventory "
                + "(id, character_id, slot_index, item_id, stack_count, equipped) VALUES "
                + "(91001, 26501, -1, 'LEGACY_WEAPON', 1, 1),"
                + "(91002, 26501, -1, 'L065_STAR_PIECE_MAT', 5, 0),"
                + "(91003, 26501, 0, 'L065_STAR_PIECE_MAT', 2, 0)");
        String targetId =
            L065_StarEngraveMaterialAndTargetGuard.assertOwnsStrictEquipmentInTx(
                conn, CHAR_ID, 91001L);
        check("LEGACY_WEAPON".equals(targetId), "minimal schema allows legacy equipped weapon");
        List<MaterialRow> rows =
            L065_StarEngraveMaterialAndTargetGuard.findSafeMaterialRowsInTx(
                conn, CHAR_ID, 91001L, MAT_PIECE);
        check(
            rows.size() == 1 && rows.get(0).rowId() == 91003L,
            "minimal schema still filters out slot_index=-1 material");
      }
    } finally {
      deleteTree(dir);
    }
  }

  private static Map<String, Object> invokeMakePiece(
      P12WaveStateDao dao, Session session, long itemRowId) {
    Map<String, Object> out = new LinkedHashMap<>();
    Packet pkt =
        new Packet(
            P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
            StarEngraveService.encodeMakePieceRequest(itemRowId, 0));
    StarEngraveService.makePiece(dao, CHAR_ID, session, pkt, out);
    return out;
  }

  private static Map<String, Object> invokeLevelUp(
      P12WaveStateDao dao, Session session, long itemRowId) {
    Map<String, Object> out = new LinkedHashMap<>();
    Packet pkt =
        new Packet(
            P12InventoryTransformService.OP_STAR_ENGRAVE_LEVELUP,
            StarEngraveService.encodeLevelUpRequest(itemRowId));
    StarEngraveService.levelUp(dao, CHAR_ID, session, pkt, out);
    return out;
  }

  private static Session makeSession(int characterId, String account) {
    Session session = new Session("l065-star-fuzz-" + characterId, null, null);
    session.characterId(characterId);
    session.account(account);
    return session;
  }

  private static StarEngraveRuleCatalog.RuleSet deterministicRuleSet(int pieceCount, int upCount) {
    StarEngraveRuleCatalog.PieceRule pieceRule =
        new StarEngraveRuleCatalog.PieceRule(
            1, 100L, List.of(new StarEngraveRuleCatalog.MaterialCost(MAT_PIECE, pieceCount)), 1.0, 0.0, 1);
    StarEngraveRuleCatalog.LevelUpRule upRule =
        new StarEngraveRuleCatalog.LevelUpRule(
            200L, List.of(new StarEngraveRuleCatalog.MaterialCost(MAT_LEVELUP, upCount)));
    return new StarEngraveRuleCatalog.RuleSet(
        1, Map.of(0, new StarEngraveRuleCatalog.LevelRule(0, pieceRule, upRule)));
  }

  private static void seedFullFixture(Database db, boolean includePermanentMaterials)
      throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      seedSchema(st);
      seedCatalogAndTargets(st);
      seedUnsafeMaterials(st);
    }
    if (includePermanentMaterials) {
      insertPermanentMaterials(db);
    }
  }

  private static void seedSchema(Statement st) throws Exception {
    st.execute(
        "CREATE TABLE game_character ("
            + "id INTEGER PRIMARY KEY,"
            + "gold INTEGER NOT NULL DEFAULT 0,"
            + "dia INTEGER NOT NULL DEFAULT 0,"
            + "updated_at TEXT)");
    st.execute(
        "CREATE TABLE character_inventory ("
            + "id INTEGER PRIMARY KEY,"
            + "character_id INTEGER NOT NULL,"
            + "tab INTEGER NOT NULL DEFAULT 0,"
            + "slot_index INTEGER NOT NULL,"
            + "item_id TEXT NOT NULL,"
            + "stack_count INTEGER NOT NULL,"
            + "equipped INTEGER NOT NULL DEFAULT 0,"
            + "expire_time TEXT)");
    st.execute(
        "CREATE TABLE ItemInfo ("
            + "Id TEXT PRIMARY KEY,"
            + "InventoryTab TEXT,"
            + "EquipInfo_EquipPart TEXT)");
    st.execute(
        "CREATE TABLE p8_imprinting_slot ("
            + "character_id INTEGER NOT NULL,"
            + "slot_index INTEGER NOT NULL,"
            + "instance_id INTEGER)");
  }

  private static void seedCatalogAndTargets(Statement st) throws Exception {
    st.execute(
        "INSERT INTO game_character (id, gold, dia, updated_at) VALUES "
            + "(26501, 50000, 0, datetime('now')),"
            + "(26502, 50000, 0, datetime('now'))");
    st.execute(
        "INSERT INTO ItemInfo (Id, InventoryTab, EquipInfo_EquipPart) VALUES "
            + "('L065_AVATAR_HAIR', 'AVATAR_TAB', 'AVATAR_HAIR'),"
            + "('L065_PET_COMPANION', 'PET_TAB', 'PET'),"
            + "('L065_EQUIP_JUNK_NOPART', 'EQUIPMENT_TAB', ''),"
            + "('L065_WEAPON_MAIN', 'EQUIPMENT_TAB', 'WEAPON'),"
            + "('L065_ARMOR_BAG', 'EQUIPMENT_TAB', 'ARMOR'),"
            + "('L065_STAR_PIECE_MAT', 'MATERIAL_TAB', ''),"
            + "('L065_STAR_UP_MAT', 'MATERIAL_TAB', '')");
    st.execute(
        "INSERT INTO character_inventory "
            + "(id, character_id, tab, slot_index, item_id, stack_count, equipped, expire_time) VALUES "
            + "(81001, 26501, 4, -1, 'L065_AVATAR_HAIR', 1, 1, NULL),"
            + "(81002, 26501, 3, -1, 'L065_PET_COMPANION', 1, 1, NULL),"
            + "(81003, 26501, 0, -1, 'L065_WEAPON_MAIN', 1, 1, NULL),"
            + "(81004, 26501, 0, 0, 'L065_EQUIP_JUNK_NOPART', 1, 0, NULL),"
            + "(81005, 26501, 0, -1, 'L065_WEAPON_MAIN', 1, 1, NULL),"
            + "(81006, 26501, 0, 1, 'L065_ARMOR_BAG', 1, 0, NULL),"
            + "(81007, 26501, 1, 2, 'L065_WEAPON_MAIN', 1, 0, NULL),"
            + "(81008, 26501, 0, 3, 'L065_WEAPON_MAIN', 1, 0, datetime('now', '-1 hour')),"
            + "(81009, 26501, 0, 4, 'L065_WEAPON_MAIN', 2, 0, NULL),"
            + "(81010, 26502, 0, 0, 'L065_WEAPON_MAIN', 1, 0, NULL)");
    st.execute(
        "INSERT INTO p8_imprinting_slot (character_id, slot_index, instance_id) VALUES "
            + "(26501, 0, 81003),"
            + "(26501, 1, 82006),"
            + "(26501, 2, NULL)");
  }

  private static void seedUnsafeMaterials(Statement st) throws Exception {
    st.execute(
        "INSERT INTO character_inventory "
            + "(id, character_id, tab, slot_index, item_id, stack_count, equipped, expire_time) VALUES "
            + "(82001, 26501, 2, -1, 'L065_STAR_PIECE_MAT', 3, 0, NULL),"
            + "(82002, 26501, 2, 0, 'L065_STAR_PIECE_MAT', 3, 0, datetime('now', '+7 day')),"
            + "(82003, 26501, 2, 1, 'L065_STAR_PIECE_MAT', 3, 0, datetime('now', '-1 hour')),"
            + "(82004, 26501, 2, 2, 'L065_STAR_PIECE_MAT', 3, 1, NULL),"
            + "(82005, 26501, -1, 3, 'L065_STAR_PIECE_MAT', 3, 0, NULL),"
            + "(82006, 26501, 3, 4, 'L065_STAR_PIECE_MAT', 1, 0, NULL),"
            + "(82009, 26501, 2, 6, 'L065_STAR_UP_MAT', 3, 0, datetime('now', '+7 day'))");
  }

  private static void insertPermanentMaterials(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO character_inventory "
              + "(id, character_id, tab, slot_index, item_id, stack_count, equipped, expire_time) VALUES "
              + "(82007, 26501, 2, 7, 'L065_STAR_PIECE_MAT', 2, 0, NULL),"
              + "(82008, 26501, 2, 8, 'L065_STAR_PIECE_MAT', 3, 0, ''),"
              + "(82010, 26501, 2, 9, 'L065_STAR_UP_MAT', 5, 0, NULL)");
    }
  }

  private static int queryRowStack(Database db, long rowId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT stack_count FROM character_inventory WHERE id = ?")) {
      ps.setLong(1, rowId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void deleteTree(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      List<Path> paths = stream.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }
}
