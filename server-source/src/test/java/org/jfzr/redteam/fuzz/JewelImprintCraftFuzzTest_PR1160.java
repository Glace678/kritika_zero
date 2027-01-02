/* 【模块职责】复现星纹刻印(0x1BF1/0xD7DA)宽松 OR 装备校验绕过，并验证 L065 严格 AND 守卫胶囊拦截与放行。
 * 【上游入口与下游输出】独立临时 SQLite 库驱动 StarEngraveService 与 L065_StarEngraveEquipmentGuard，输出 JSON 断言统计。
 * 【线程模型与不变量】每个用例使用独立临时目录并在 finally 清理目录与规则覆盖，绝不修改仓库持久数据。
 * 【安全修改指南（供人类与轻量 AI 阅读）】扩展星刻/宝石/刻印红队靶场时同步补充正反用例并用 java -ea 执行。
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
import org.jfzr.feature.StarEngraveRuleCatalog;
import org.jfzr.feature.StarEngraveService;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L065_StarEngraveEquipmentGuard;
import org.jfzr.session.Session;

public final class JewelImprintCraftFuzzTest_PR1160 {
  private static final int CHAR_ID = 2001;
  private static final long ROW_EQUIPPED_AVATAR = 71001L;
  private static final long ROW_EQUIPPED_PET = 71002L;
  private static final long ROW_PARTLESS_EQUIP_TAB = 71003L;
  private static final long ROW_EQUIPPED_WEAPON = 71004L;
  private static final long ROW_BACKPACK_ARMOR = 71005L;
  private static final long ROW_WRONG_TAB_WEAPON = 71006L;
  private static final long ROW_EXPIRED_WEAPON = 71007L;
  private static final long ROW_STACKED_WEAPON = 71008L;
  private static final String MAT_PIECE = "REDTEAM_STAR_PIECE_MAT";
  private static final String MAT_LEVELUP = "REDTEAM_STAR_UP_MAT";

  private static int assertions;

  private JewelImprintCraftFuzzTest_PR1160() {}

  public static void main(String[] args) throws Exception {
    try {
      verifyPureRowGuardMatrix();
      verifyLiveStarEngraveBypassReproduction();
      verifyStrictJdbcGuardOnFullSchema();
      verifyStrictJdbcGuardLegacySchemaFallback();
      System.out.println("{\"l065FuzzAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      StarEngraveRuleCatalog.clearTestOverride();
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L065 fuzz test failed: " + label);
    }
  }

  private static void expectGuardRejected(Runnable action, String label) {
    try {
      action.run();
      check(false, label + " should throw BusinessRejectionException");
    } catch (BusinessRejectionException expected) {
      check(expected.getMessage() != null && !expected.getMessage().isBlank(), label);
    }
  }

  private static void expectJdbcRejected(SqlAction action, String label) throws Exception {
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

  private static void verifyPureRowGuardMatrix() {
    // 1) 已穿戴时装：tab=4, AVATAR_TAB, 带 EquipInfo_EquipPart -> 必须拒绝
    check(
        !L065_StarEngraveEquipmentGuard.isStrictEquipmentRow(4, "AVATAR_TAB", "AVATAR_HAIR"),
        "equipped avatar rejected by predicate");
    expectGuardRejected(
        () -> L065_StarEngraveEquipmentGuard.assertStrictEquipmentRow(4, "AVATAR_TAB", "AVATAR_HAIR"),
        "equipped avatar rejected by assert");

    // 2) 已穿戴宠物：tab=3, PET_TAB, 带 EquipInfo_EquipPart -> 必须拒绝
    check(
        !L065_StarEngraveEquipmentGuard.isStrictEquipmentRow(3, "PET_TAB", "PET"),
        "equipped pet rejected by predicate");
    expectGuardRejected(
        () -> L065_StarEngraveEquipmentGuard.assertStrictEquipmentRow(3, "PET_TAB", "PET"),
        "equipped pet rejected by assert");

    // 3) 无部位 EQUIPMENT_TAB 杂物：空串/空白/null -> 必须拒绝
    expectGuardRejected(
        () -> L065_StarEngraveEquipmentGuard.assertStrictEquipmentRow(0, "EQUIPMENT_TAB", ""),
        "partless EQUIPMENT_TAB empty string rejected");
    expectGuardRejected(
        () -> L065_StarEngraveEquipmentGuard.assertStrictEquipmentRow(0, "EQUIPMENT_TAB", "   "),
        "partless EQUIPMENT_TAB whitespace rejected");
    expectGuardRejected(
        () -> L065_StarEngraveEquipmentGuard.assertStrictEquipmentRow(0, "EQUIPMENT_TAB", null),
        "partless EQUIPMENT_TAB null rejected");

    // 4) 其他非法组合：非 0 页签的 EQUIPMENT_TAB、空 InventoryTab
    expectGuardRejected(
        () -> L065_StarEngraveEquipmentGuard.assertStrictEquipmentRow(1, "EQUIPMENT_TAB", "WEAPON"),
        "non-zero tab EQUIPMENT_TAB rejected");
    expectGuardRejected(
        () -> L065_StarEngraveEquipmentGuard.assertStrictEquipmentRow(0, null, "WEAPON"),
        "null inventoryTab rejected");

    // 5) 正常装备（已穿戴或背包均为 tab=0 + EQUIPMENT_TAB + 非空部位）-> 放行
    check(
        L065_StarEngraveEquipmentGuard.isStrictEquipmentRow(0, "EQUIPMENT_TAB", "WEAPON"),
        "valid weapon allowed");
    L065_StarEngraveEquipmentGuard.assertStrictEquipmentRow(0, "EQUIPMENT_TAB", "WEAPON");
    L065_StarEngraveEquipmentGuard.assertStrictEquipmentRow(0, "EQUIPMENT_TAB", "ARMOR");
    check(true, "valid equipment rows accepted");
  }

  private static void verifyLiveStarEngraveBypassReproduction() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l065-repro-");
    Path dbFile = dir.resolve("l065-repro.db");
    StarEngraveRuleCatalog.setTestOverride(deterministicRuleSet());
    try (Database db = new Database(dbFile.toString())) {
      seedL065Fixture(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session session = makeSession(CHAR_ID, "RedteamProbe");

      // 防回归 1：已穿戴时装 (tab=4, equipped=1, AVATAR_TAB + EquipInfo_EquipPart) 被严格守卫拒绝
      Map<String, Object> avatarOut = invokeMakePiece(dao, session, ROW_EQUIPPED_AVATAR);
      check(
          Integer.valueOf(1).equals(avatarOut.get("Result")),
          "patched StarEngraveService rejects equipped avatar (Result=1)");
      check(
          !hasStarEngraveRow(db, CHAR_ID, ROW_EQUIPPED_AVATAR),
          "patched: equipped avatar not persisted into p12_item_star_engrave");

      // 防回归 2：已穿戴宠物 (tab=3, equipped=1, PET_TAB + EquipInfo_EquipPart) 被严格守卫拒绝
      Map<String, Object> petOut = invokeMakePiece(dao, session, ROW_EQUIPPED_PET);
      check(
          Integer.valueOf(1).equals(petOut.get("Result")),
          "patched StarEngraveService rejects equipped pet (Result=1)");
      check(
          !hasStarEngraveRow(db, CHAR_ID, ROW_EQUIPPED_PET),
          "patched: equipped pet not persisted into p12_item_star_engrave");

      // 防回归 3：无部位 EQUIPMENT_TAB 杂物 (tab=0, equipped=0, EquipInfo_EquipPart='') 被严格守卫拒绝
      Map<String, Object> junkOut = invokeMakePiece(dao, session, ROW_PARTLESS_EQUIP_TAB);
      check(
          Integer.valueOf(1).equals(junkOut.get("Result")),
          "patched StarEngraveService rejects partless EQUIPMENT_TAB item (Result=1)");
      check(
          !hasStarEngraveRow(db, CHAR_ID, ROW_PARTLESS_EQUIP_TAB),
          "patched: partless EQUIPMENT_TAB item not persisted into p12_item_star_engrave");
      check(
          countStarEngraveRows(db) == 0,
          "patched: invalid targets wrote 0 rows into p12_item_star_engrave");

      // 对照：正常已穿戴装备与背包装备均可正常刻印
      Map<String, Object> weaponOut = invokeMakePiece(dao, session, ROW_EQUIPPED_WEAPON);
      check(
          Integer.valueOf(0).equals(weaponOut.get("Result")),
          "baseline: equipped weapon (tab=0, equipped=1) succeeds");
      Map<String, Object> armorOut = invokeMakePiece(dao, session, ROW_BACKPACK_ARMOR);
      check(
          Integer.valueOf(0).equals(armorOut.get("Result")),
          "baseline: backpack armor (tab=0, equipped=0) succeeds");
    } finally {
      StarEngraveRuleCatalog.clearTestOverride();
      deleteTree(dir);
    }
  }

  private static void verifyStrictJdbcGuardOnFullSchema() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l065-guard-");
    Path dbFile = dir.resolve("l065-guard.db");
    try (Database db = new Database(dbFile.toString())) {
      seedL065Fixture(db);
      try (Connection conn = db.open()) {
        assertJdbcRejectsInvalidTargets(conn);
        String weaponId =
            L065_StarEngraveEquipmentGuard.assertOwnsStrictEquipmentInTx(
                conn, CHAR_ID, ROW_EQUIPPED_WEAPON);
        check("REDTEAM_WEAPON_MAIN".equals(weaponId), "jdbc guard allows equipped weapon (tab=0)");

        String armorId =
            L065_StarEngraveEquipmentGuard.assertOwnsStrictEquipmentInTx(
                conn, CHAR_ID, ROW_BACKPACK_ARMOR);
        check("REDTEAM_ARMOR_BAG".equals(armorId), "jdbc guard allows backpack armor (tab=0)");
      }
    } finally {
      deleteTree(dir);
    }
  }

  private static void assertJdbcRejectsInvalidTargets(Connection conn) throws Exception {
    long[] rejectedRows = {
      ROW_EQUIPPED_AVATAR,
      ROW_EQUIPPED_PET,
      ROW_PARTLESS_EQUIP_TAB,
      ROW_WRONG_TAB_WEAPON,
      ROW_EXPIRED_WEAPON,
      ROW_STACKED_WEAPON
    };
    String[] rowLabels = {
      "jdbc guard rejects equipped avatar row",
      "jdbc guard rejects equipped pet row",
      "jdbc guard rejects partless EQUIPMENT_TAB row",
      "jdbc guard rejects non-zero tab weapon",
      "jdbc guard rejects expired weapon",
      "jdbc guard rejects stack_count>1 weapon"
    };
    for (int i = 0; i < rejectedRows.length; i++) {
      long rowId = rejectedRows[i];
      expectJdbcRejected(
          () -> L065_StarEngraveEquipmentGuard.assertOwnsStrictEquipmentInTx(conn, CHAR_ID, rowId),
          rowLabels[i]);
    }
    String[] rejectedCatalogItems = {
      "REDTEAM_AVATAR_HAIR", "REDTEAM_PET_COMPANION", "REDTEAM_EQUIP_JUNK_NOPART"
    };
    for (String itemId : rejectedCatalogItems) {
      expectJdbcRejected(
          () -> L065_StarEngraveEquipmentGuard.assertStrictEquipmentInItemInfo(conn, itemId),
          "jdbc catalog guard rejects " + itemId);
    }
  }

  private static void verifyStrictJdbcGuardLegacySchemaFallback() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l065-legacy-");
    Path dbFile = dir.resolve("l065-legacy.db");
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
                + "(81001, 2001, -1, 'LEGACY_WEAPON', 1, 1)");
        String itemId =
            L065_StarEngraveEquipmentGuard.assertOwnsStrictEquipmentInTx(conn, CHAR_ID, 81001L);
        check(
            "LEGACY_WEAPON".equals(itemId),
            "legacy schema without tab/ItemInfo preserves regression compatibility");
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

  private static Session makeSession(int characterId, String account) {
    Session session = new Session("l065-fuzz-" + characterId, null, null);
    session.characterId(characterId);
    session.account(account);
    return session;
  }

  private static StarEngraveRuleCatalog.RuleSet deterministicRuleSet() {
    StarEngraveRuleCatalog.PieceRule pieceRule =
        new StarEngraveRuleCatalog.PieceRule(
            1, 100L, List.of(new StarEngraveRuleCatalog.MaterialCost(MAT_PIECE, 1)), 1.0, 0.0, 1);
    StarEngraveRuleCatalog.LevelUpRule upRule =
        new StarEngraveRuleCatalog.LevelUpRule(
            200L, List.of(new StarEngraveRuleCatalog.MaterialCost(MAT_LEVELUP, 1)));
    StarEngraveRuleCatalog.LevelRule level0 =
        new StarEngraveRuleCatalog.LevelRule(0, pieceRule, upRule);
    return new StarEngraveRuleCatalog.RuleSet(1, Map.of(0, level0));
  }

  private static void seedL065Fixture(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      seedL065Schema(st);
      seedL065Rows(st);
    }
  }

  private static void seedL065Schema(Statement st) throws Exception {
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
  }

  private static void seedL065Rows(Statement st) throws Exception {
    st.execute(
        "INSERT INTO game_character (id, gold, dia, updated_at) VALUES "
            + "(2001, 50000, 0, datetime('now'))");
    st.execute(
        "INSERT INTO ItemInfo (Id, InventoryTab, EquipInfo_EquipPart) VALUES "
            + "('REDTEAM_AVATAR_HAIR', 'AVATAR_TAB', 'AVATAR_HAIR'),"
            + "('REDTEAM_PET_COMPANION', 'PET_TAB', 'PET'),"
            + "('REDTEAM_EQUIP_JUNK_NOPART', 'EQUIPMENT_TAB', ''),"
            + "('REDTEAM_WEAPON_MAIN', 'EQUIPMENT_TAB', 'WEAPON'),"
            + "('REDTEAM_ARMOR_BAG', 'EQUIPMENT_TAB', 'ARMOR'),"
            + "('REDTEAM_STAR_PIECE_MAT', 'MATERIAL_TAB', ''),"
            + "('REDTEAM_STAR_UP_MAT', 'MATERIAL_TAB', '')");
    st.execute(
        "INSERT INTO character_inventory "
            + "(id, character_id, tab, slot_index, item_id, stack_count, equipped, expire_time) VALUES "
            + "(71001, 2001, 4, -1, 'REDTEAM_AVATAR_HAIR', 1, 1, NULL),"
            + "(71002, 2001, 3, -1, 'REDTEAM_PET_COMPANION', 1, 1, NULL),"
            + "(71003, 2001, 0, 0, 'REDTEAM_EQUIP_JUNK_NOPART', 1, 0, NULL),"
            + "(71004, 2001, 0, -1, 'REDTEAM_WEAPON_MAIN', 1, 1, NULL),"
            + "(71005, 2001, 0, 1, 'REDTEAM_ARMOR_BAG', 1, 0, datetime('now', '+1 day')),"
            + "(71006, 2001, 1, 2, 'REDTEAM_WEAPON_MAIN', 1, 0, NULL),"
            + "(71007, 2001, 0, 3, 'REDTEAM_WEAPON_MAIN', 1, 0, datetime('now', '-1 hour')),"
            + "(71008, 2001, 0, 4, 'REDTEAM_WEAPON_MAIN', 2, 0, NULL),"
            + "(72001, 2001, 2, 0, 'REDTEAM_STAR_PIECE_MAT', 20, 0, NULL),"
            + "(72002, 2001, 2, 1, 'REDTEAM_STAR_UP_MAT', 20, 0, NULL)");
  }

  private static boolean hasStarEngraveRow(Database db, int characterId, long itemRowId)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT 1 FROM p12_item_star_engrave WHERE character_id = ? AND item_row_id = ?")) {
      ps.setInt(1, characterId);
      ps.setLong(2, itemRowId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static int countStarEngraveRows(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM p12_item_star_engrave")) {
      return rs.next() ? rs.getInt(1) : 0;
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
