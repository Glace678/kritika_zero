/* 【模块职责】验证 StarEngraveService 对装备标签(tab=0)与 ItemInfo(InventoryTab+EquipInfo_EquipPart)的双重校验。
 * 【上游入口与下游输出】独立单测通过临时 SQLite 驱动 StarEngraveService.makePiece/levelUp，输出结构化 JSON 断言结果。
 * 【线程模型与不变量】每个用例隔离临时库并在 finally 恢复规则覆盖、随机钩子与清理目录，拒绝路径保证零扣费零落库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 StarEngraveService 装备归属或目录判定时同步运行本测试与 L148StarEngravePrngTest。
 */

package org.jfzr.hardening;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.DoubleSupplier;
import java.util.stream.Stream;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.StarEngraveRuleCatalog;
import org.jfzr.feature.StarEngraveService;
import org.jfzr.protocol.P12ItemWireHelper;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class L148StarEngraveEquipmentGuardTest {
  private static final int CHAR_ID = 3001;
  private static final long INITIAL_GOLD = 20_000L;
  private static final String MAT_PIECE = "TEST_L148_PIECE_MAT";
  private static final String MAT_LEVELUP = "TEST_L148_UP_MAT";

  private static final long ROW_EQUIPPED_AVATAR = 80001L;
  private static final long ROW_EQUIPPED_PET = 80002L;
  private static final long ROW_EMPTY_PART_BAG = 80003L;
  private static final long ROW_BLANK_PART_BAG = 80004L;
  private static final long ROW_NULL_PART_BAG = 80005L;
  private static final long ROW_WRONG_TAB_WITH_PART = 80006L;
  private static final long ROW_BAG_WEAPON = 80010L;
  private static final long ROW_EQUIPPED_WEAPON = 80011L;

  private static int assertions;

  private L148StarEngraveEquipmentGuardTest() {}

  public static void main(String[] args) throws Exception {
    try {
      verifyEquippedAvatarAndPetRejected();
      verifyNonEquipmentCatalogItemsRejected();
      verifyLegitBagAndEquippedWeaponsSucceed();
      System.out.println("{\"l148StarEngraveEquipmentGuardAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      StarEngraveRuleCatalog.clearTestOverride();
      invokeResetSupplier();
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L148StarEngraveEquipmentGuardTest failed: " + label);
    }
  }

  private static void invokeSetSupplier(DoubleSupplier supplier) throws Exception {
    Method method =
        StarEngraveService.class.getDeclaredMethod(
            "setRandomRollSupplierForTest", DoubleSupplier.class);
    method.setAccessible(true);
    method.invoke(null, supplier);
  }

  private static void invokeResetSupplier() throws Exception {
    Method method = StarEngraveService.class.getDeclaredMethod("resetRandomRollSupplierForTest");
    method.setAccessible(true);
    method.invoke(null);
  }

  private static void verifyEquippedAvatarAndPetRejected() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l148-star-avatar-pet-");
    StarEngraveRuleCatalog.setTestOverride(sampleRuleSet());
    invokeSetSupplier(() -> 0.0);
    try (Database db = new Database(dir.resolve("guard.db").toString())) {
      seedGuardSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session session = makeSession(CHAR_ID);

      assertRejectedBothOps(dao, db, session, ROW_EQUIPPED_AVATAR, "equipped avatar (tab=4, equipped=1)");
      assertRejectedBothOps(dao, db, session, ROW_EQUIPPED_PET, "equipped pet (tab=3, equipped=1)");
    } finally {
      StarEngraveRuleCatalog.clearTestOverride();
      invokeResetSupplier();
      deleteTree(dir);
    }
  }

  private static void verifyNonEquipmentCatalogItemsRejected() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l148-star-catalog-");
    StarEngraveRuleCatalog.setTestOverride(sampleRuleSet());
    invokeSetSupplier(() -> 0.0);
    try (Database db = new Database(dir.resolve("guard.db").toString())) {
      seedGuardSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session session = makeSession(CHAR_ID);

      assertRejectedBothOps(dao, db, session, ROW_EMPTY_PART_BAG, "tab=0 empty EquipInfo_EquipPart");
      assertRejectedBothOps(dao, db, session, ROW_BLANK_PART_BAG, "tab=0 blank EquipInfo_EquipPart");
      assertRejectedBothOps(dao, db, session, ROW_NULL_PART_BAG, "tab=0 null EquipInfo_EquipPart");
      assertRejectedBothOps(dao, db, session, ROW_WRONG_TAB_WITH_PART, "tab=0 non-EQUIPMENT_TAB with EquipPart");
    } finally {
      StarEngraveRuleCatalog.clearTestOverride();
      invokeResetSupplier();
      deleteTree(dir);
    }
  }

  private static void verifyLegitBagAndEquippedWeaponsSucceed() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l148-star-legit-");
    StarEngraveRuleCatalog.setTestOverride(sampleRuleSet());
    invokeSetSupplier(() -> 0.0);
    try (Database db = new Database(dir.resolve("guard.db").toString())) {
      seedGuardSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session session = makeSession(CHAR_ID);

      verifyFullEngraveAndLevelUp(dao, db, session, ROW_BAG_WEAPON, "bag weapon (tab=0, equipped=0)");
      verifyFullEngraveAndLevelUp(dao, db, session, ROW_EQUIPPED_WEAPON, "equipped weapon (tab=0, equipped=1)");
    } finally {
      StarEngraveRuleCatalog.clearTestOverride();
      invokeResetSupplier();
      deleteTree(dir);
    }
  }

  private static void assertRejectedBothOps(
      P12WaveStateDao dao, Database db, Session session, long itemRowId, String label) throws Exception {
    long goldBefore = queryGold(db, CHAR_ID);
    int pieceMatBefore = queryMaterialCount(db, CHAR_ID, MAT_PIECE);
    int upMatBefore = queryMaterialCount(db, CHAR_ID, MAT_LEVELUP);

    Map<String, Object> pieceOut = callMakePiece(dao, session, itemRowId, 0);
    check(Integer.valueOf(1).equals(pieceOut.get("Result")), label + " makePiece Result=1");
    check(Boolean.FALSE.equals(pieceOut.get("IsMakeSuccess")), label + " makePiece IsMakeSuccess=false");
    check(!pieceOut.containsKey(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY), label + " makePiece no gold sync");
    check(!pieceOut.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY), label + " makePiece no inv sync");

    Map<String, Object> upOut = callLevelUp(dao, session, itemRowId);
    check(Integer.valueOf(1).equals(upOut.get("Result")), label + " levelUp Result=1");
    check(!upOut.containsKey(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY), label + " levelUp no gold sync");
    check(!upOut.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY), label + " levelUp no inv sync");

    check(queryGold(db, CHAR_ID) == goldBefore, label + " gold unchanged");
    check(queryMaterialCount(db, CHAR_ID, MAT_PIECE) == pieceMatBefore, label + " piece mat unchanged");
    check(queryMaterialCount(db, CHAR_ID, MAT_LEVELUP) == upMatBefore, label + " levelUp mat unchanged");
    try (Connection conn = db.open()) {
      check(countRows(conn, "p12_item_star_engrave") == 0, label + " zero p12_item_star_engrave rows");
      check(countRows(conn, "p12_item_star_engrave_pieces") == 0, label + " zero p12_item_star_engrave_pieces rows");
    }
  }

  private static void verifyFullEngraveAndLevelUp(
      P12WaveStateDao dao, Database db, Session session, long itemRowId, String label) throws Exception {
    long goldBefore = queryGold(db, CHAR_ID);
    int pieceMatBefore = queryMaterialCount(db, CHAR_ID, MAT_PIECE);
    int upMatBefore = queryMaterialCount(db, CHAR_ID, MAT_LEVELUP);

    for (int slot = 0; slot < 2; slot++) {
      Map<String, Object> pieceOut = callMakePiece(dao, session, itemRowId, slot);
      check(Integer.valueOf(0).equals(pieceOut.get("Result")), label + " makePiece slot " + slot + " Result=0");
      check(Boolean.TRUE.equals(pieceOut.get("IsMakeSuccess")), label + " makePiece slot " + slot + " succeeds");
    }
    P12ItemWireHelper.StarEngraveData beforeUp = StarEngraveService.loadStarEngraveData(dao, CHAR_ID, itemRowId);
    check(beforeUp.level() == 0, label + " starLevel=0 before levelUp");
    check(beforeUp.pieces().size() == 2, label + " 2 pieces persisted before levelUp");

    Map<String, Object> upOut = callLevelUp(dao, session, itemRowId);
    check(Integer.valueOf(0).equals(upOut.get("Result")), label + " levelUp Result=0");

    P12ItemWireHelper.StarEngraveData afterUp = StarEngraveService.loadStarEngraveData(dao, CHAR_ID, itemRowId);
    check(afterUp.level() == 1, label + " starLevel=1 persisted after levelUp");
    check(afterUp.pieces().isEmpty(), label + " pieces reset after levelUp");
    check(queryGold(db, CHAR_ID) == goldBefore - 2500L, label + " gold deducted cleanly");
    check(queryMaterialCount(db, CHAR_ID, MAT_PIECE) == pieceMatBefore - 2, label + " piece mat deducted by 2");
    check(queryMaterialCount(db, CHAR_ID, MAT_LEVELUP) == upMatBefore - 1, label + " levelUp mat deducted by 1");
  }

  private static Map<String, Object> callMakePiece(
      P12WaveStateDao dao, Session session, long itemRowId, int pieceSlot) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    Packet pkt =
        new Packet(
            P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
            StarEngraveService.encodeMakePieceRequest(itemRowId, pieceSlot));
    StarEngraveService.makePiece(dao, CHAR_ID, session, pkt, overrides);
    return overrides;
  }

  private static Map<String, Object> callLevelUp(
      P12WaveStateDao dao, Session session, long itemRowId) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    Packet pkt =
        new Packet(
            P12InventoryTransformService.OP_STAR_ENGRAVE_LEVELUP,
            StarEngraveService.encodeLevelUpRequest(itemRowId));
    StarEngraveService.levelUp(dao, CHAR_ID, session, pkt, overrides);
    return overrides;
  }

  private static StarEngraveRuleCatalog.RuleSet sampleRuleSet() {
    StarEngraveRuleCatalog.PieceRule piece =
        new StarEngraveRuleCatalog.PieceRule(
            2,
            500L,
            List.of(new StarEngraveRuleCatalog.MaterialCost(MAT_PIECE, 1)),
            0.5,
            0.25,
            3);
    StarEngraveRuleCatalog.LevelUpRule levelUp =
        new StarEngraveRuleCatalog.LevelUpRule(
            1500L, List.of(new StarEngraveRuleCatalog.MaterialCost(MAT_LEVELUP, 1)));
    StarEngraveRuleCatalog.LevelRule level0 =
        new StarEngraveRuleCatalog.LevelRule(0, piece, levelUp);
    return new StarEngraveRuleCatalog.RuleSet(1, Map.of(0, level0));
  }

  private static Session makeSession(int characterId) {
    Session session = new Session("l148-equip-guard-" + characterId, null, null);
    session.characterId(characterId);
    session.account("L148GuardTester");
    return session;
  }

  private static void seedGuardSchema(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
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
          "INSERT INTO game_character (id, gold, dia, updated_at) VALUES "
              + "(3001, " + INITIAL_GOLD + ", 0, datetime('now'))");
      seedCatalogAndInventory(st);
    }
  }

  private static void seedCatalogAndInventory(Statement st) throws Exception {
    st.execute(
        "INSERT INTO ItemInfo (Id, InventoryTab, EquipInfo_EquipPart) VALUES "
            + "('TEST_AVATAR_TOP', 'AVATAR_TAB', 'AVATAR_TOP'),"
            + "('TEST_PET_DRAGON', 'PET_TAB', 'PET'),"
            + "('TEST_NO_PART_ITEM', 'EQUIPMENT_TAB', ''),"
            + "('TEST_BLANK_PART_ITEM', 'EQUIPMENT_TAB', '   '),"
            + "('TEST_NULL_PART_ITEM', 'EQUIPMENT_TAB', NULL),"
            + "('TEST_WRONG_TAB_PART', 'CONSUMABLE_TAB', 'WEAPON'),"
            + "('TEST_REAL_WEAPON', 'EQUIPMENT_TAB', 'WEAPON'),"
            + "('" + MAT_PIECE + "', 'MATERIAL_TAB', ''),"
            + "('" + MAT_LEVELUP + "', 'MATERIAL_TAB', '')");
    st.execute(
        "INSERT INTO character_inventory "
            + "(id, character_id, tab, slot_index, item_id, stack_count, equipped, expire_time) VALUES "
            + "(" + ROW_EQUIPPED_AVATAR + ", 3001, 4, -1, 'TEST_AVATAR_TOP', 1, 1, NULL),"
            + "(" + ROW_EQUIPPED_PET + ", 3001, 3, -1, 'TEST_PET_DRAGON', 1, 1, NULL),"
            + "(" + ROW_EMPTY_PART_BAG + ", 3001, 0, 0, 'TEST_NO_PART_ITEM', 1, 0, NULL),"
            + "(" + ROW_BLANK_PART_BAG + ", 3001, 0, 1, 'TEST_BLANK_PART_ITEM', 1, 0, NULL),"
            + "(" + ROW_NULL_PART_BAG + ", 3001, 0, 2, 'TEST_NULL_PART_ITEM', 1, 0, NULL),"
            + "(" + ROW_WRONG_TAB_WITH_PART + ", 3001, 0, 3, 'TEST_WRONG_TAB_PART', 1, 0, NULL),"
            + "(" + ROW_BAG_WEAPON + ", 3001, 0, 4, 'TEST_REAL_WEAPON', 1, 0, NULL),"
            + "(" + ROW_EQUIPPED_WEAPON + ", 3001, 0, -1, 'TEST_REAL_WEAPON', 1, 1, NULL),"
            + "(80100, 3001, 2, 0, '" + MAT_PIECE + "', 20, 0, NULL),"
            + "(80101, 3001, 2, 1, '" + MAT_LEVELUP + "', 10, 0, NULL)");
  }

  private static long queryGold(Database db, int characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static int queryMaterialCount(Database db, int characterId, String itemId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
                    + "WHERE character_id = ? AND item_id = ?")) {
      ps.setInt(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countRows(Connection conn, String tableName) throws Exception {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + tableName)) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(root)) {
      List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }
}
