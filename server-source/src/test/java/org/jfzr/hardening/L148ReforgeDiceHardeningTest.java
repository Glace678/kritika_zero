/* 【模块职责】验证 ReforgeDiceService 与 ReforgeDiceCatalog 的目标归属、同槽消歧、装备类型与成本 fail-closed 门禁。
 * 【上游入口与下游输出】直接调用 ReforgeDiceService.handleReforgeDice 与 matchesReforgePayload，验证 SQLite 实态与回包 Result。
 * 【线程模型与不变量】每次运行使用独占临时目录与 SQLite 库，结束后恢复系统属性并清理临时文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动骰子洗练目标解析或目录成本校验后，以 java -ea org.jfzr.hardening.L148ReforgeDiceHardeningTest 复测。
 */

package org.jfzr.hardening;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.ReforgeDiceService;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class L148ReforgeDiceHardeningTest {
  private static final int CHAR_ID = 7101;
  private static final int OP_REFORGE_DICE = P12InventoryTransformService.OP_REFORGE_DICE;
  private static final String DICE_MAT = "Mat_Dice_Stone";
  private static int assertions;

  private L148ReforgeDiceHardeningTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l148-reforge-dice-");
    String prevResourceRoot = System.getProperty("jfzr.resourceRoot");
    try {
      verifyEquippedAndBagSameSlotNoCollision(tempDir.resolve("case1"));
      verifyNegativeAndInvalidTabRejected(tempDir.resolve("case2"));
      verifyAvatarPetAndStackedRejected(tempDir.resolve("case3"));
      verifyMissingAndZeroCostFailClosed(tempDir.resolve("case4"));
      System.out.println("{\"l148ReforgeDiceHardeningAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      restoreProperty("jfzr.resourceRoot", prevResourceRoot);
      deleteRecursively(tempDir);
    }
  }

  private static void verifyEquippedAndBagSameSlotNoCollision(Path dir) throws Exception {
    Path resDir = dir.resolve("Resource");
    writeXmlFixtures(resDir, standardDiceXml("ItemId", "Item_Dice_Mythic_01", "3", "5000", false));
    System.setProperty("jfzr.resourceRoot", resDir.toString());

    try (Database db = new Database(dir.resolve("same-slot.db").toString())) {
      seedBaseSchema(db, false);
      insertItem(db, 1001L, CHAR_ID, 0, 19, "Item_Dice_Mythic_01", 1, 1);
      insertItem(db, 1002L, CHAR_ID, 0, 19, "Item_Dice_Mythic_01", 1, 0);
      insertItem(db, 2001L, CHAR_ID, 1, 0, DICE_MAT, 20, 0);

      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session player = makeSession(CHAR_ID, "DiceHardening1");

      // 1. instanceId=0 targets bag item (equipped=0) without LIMIT 2 collision with equipped=1
      int bagRes = callReforge(dao, CHAR_ID, player, 0, 19, 0L);
      check(bagRes == 0, "same-slot bag reforge (instanceId=0) succeeds without LIMIT 2 collision");
      check(readGold(db, CHAR_ID) == 45_000L, "bag reforge deducted 5000 gold");
      check(readMaterialCount(db, CHAR_ID, DICE_MAT) == 17, "bag reforge deducted 3 stones");
      check(readReforgeCount(db, CHAR_ID, 1002L) == 1, "bag instance 1002 persisted reforge state");
      check(readReforgeCount(db, CHAR_ID, 1001L) == 0, "equipped instance 1001 untouched by bag reforge");

      // 2. instanceId=1001 targets equipped item cleanly
      int eqRes = callReforge(dao, CHAR_ID, player, 0, 19, 1001L);
      check(eqRes == 0, "same-slot equipped reforge (instanceId=1001) succeeds");
      check(readGold(db, CHAR_ID) == 40_000L, "equipped reforge deducted 5000 gold");
      check(readMaterialCount(db, CHAR_ID, DICE_MAT) == 14, "equipped reforge deducted 3 stones");
      check(readReforgeCount(db, CHAR_ID, 1001L) == 1, "equipped instance 1001 persisted reforge state");

      // 3. instanceId=1001 with mismatched slotIndex is rejected
      int mismatchRes = callReforge(dao, CHAR_ID, player, 0, 5, 1001L);
      check(mismatchRes == 1, "instanceId with mismatched slotIndex rejected");
      check(readGold(db, CHAR_ID) == 40_000L, "slot mismatch leaves gold unchanged");
      check(readMaterialCount(db, CHAR_ID, DICE_MAT) == 14, "slot mismatch leaves material unchanged");
      check(readReforgeCount(db, CHAR_ID, 1001L) == 1, "slot mismatch leaves reforge count unchanged");
    }
  }

  private static void verifyNegativeAndInvalidTabRejected(Path dir) throws Exception {
    Path resDir = dir.resolve("Resource");
    writeXmlFixtures(resDir, standardDiceXml("ItemId", "Item_Dice_Mythic_01", "3", "5000", false));
    System.setProperty("jfzr.resourceRoot", resDir.toString());

    try (Database db = new Database(dir.resolve("neg-tab.db").toString())) {
      seedBaseSchema(db, false);
      insertItem(db, 1001L, CHAR_ID, 0, 19, "Item_Dice_Mythic_01", 1, 0);
      insertItem(db, 1009L, CHAR_ID, 6, 4, "Item_Dice_Mythic_01", 1, 0);
      insertItem(db, 2001L, CHAR_ID, 1, 0, DICE_MAT, 10, 0);

      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session player = makeSession(CHAR_ID, "DiceHardening2");

      Packet negTabBySlot = makePacket(-1, 19, 0L);
      check(!ReforgeDiceService.matchesReforgePayload(player, negTabBySlot),
          "matchesReforgePayload rejects tabIndex=-1");
      check(callReforge(dao, CHAR_ID, player, -1, 19, 0L) == 1,
          "tabIndex=-1 with instanceId=0 rejected");
      check(callReforge(dao, CHAR_ID, player, -1, 19, 1001L) == 1,
          "tabIndex=-1 with instanceId=1001 rejected");
      check(callReforge(dao, CHAR_ID, player, 6, 4, 0L) == 1,
          "non-equipment tabIndex=6 with instanceId=0 rejected");
      check(callReforge(dao, CHAR_ID, player, 6, 4, 1009L) == 1,
          "non-equipment tabIndex=6 with instanceId=1009 rejected");
      check(callReforge(dao, CHAR_ID, player, 0, 4, 1009L) == 1,
          "instanceId in tab=6 rejected even when request claims tab=0");

      check(readGold(db, CHAR_ID) == 50_000L, "invalid tab rejections leave gold unchanged");
      check(readMaterialCount(db, CHAR_ID, DICE_MAT) == 10, "invalid tab rejections leave material unchanged");
      check(readReforgeCount(db, CHAR_ID, 1001L) == 0, "invalid tab rejections write 0 rows for 1001");
      check(readReforgeCount(db, CHAR_ID, 1009L) == 0, "invalid tab rejections write 0 rows for 1009");
    }
  }

  private static void verifyAvatarPetAndStackedRejected(Path dir) throws Exception {
    Path resDir = dir.resolve("Resource");
    writeXmlFixtures(resDir, standardDiceXml("ItemPrefix", "Item_Dice_", "3", "5000", false));
    System.setProperty("jfzr.resourceRoot", resDir.toString());

    try (Database db = new Database(dir.resolve("avatar-stack.db").toString())) {
      seedBaseSchema(db, true);
      insertItemInfo(db, 1, "Item_Dice_Valid_01", "EQUIPMENT_TAB", "DICE");
      insertItemInfo(db, 2, "Item_Dice_Avatar_Hat", "AVATAR_TAB", "HEAD");
      insertItemInfo(db, 3, "Item_Dice_Pet_01", "PET_TAB", "PET");
      insertItemInfo(db, 4, "Item_Dice_NoPart_01", "EQUIPMENT_TAB", "");

      insertItem(db, 1011L, CHAR_ID, 0, 1, "Item_Dice_Avatar_Hat", 1, 0);
      insertItem(db, 1012L, CHAR_ID, 0, 2, "Item_Dice_Pet_01", 1, 0);
      insertItem(db, 1013L, CHAR_ID, 0, 3, "Item_Dice_NoPart_01", 1, 0);
      insertItem(db, 1014L, CHAR_ID, 0, 4, "Item_Dice_Valid_01", 3, 0);
      insertItem(db, 1015L, CHAR_ID, 0, 5, "Item_Dice_Valid_01", 1, 0);
      insertItem(db, 2001L, CHAR_ID, 1, 0, DICE_MAT, 10, 0);

      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session player = makeSession(CHAR_ID, "DiceHardening3");

      check(callReforge(dao, CHAR_ID, player, 0, 1, 1011L) == 1, "avatar item by instanceId rejected");
      check(callReforge(dao, CHAR_ID, player, 0, 1, 0L) == 1, "avatar item by slot rejected");
      check(callReforge(dao, CHAR_ID, player, 0, 2, 1012L) == 1, "pet item by instanceId rejected");
      check(callReforge(dao, CHAR_ID, player, 0, 3, 1013L) == 1, "empty EquipPart item rejected");
      check(callReforge(dao, CHAR_ID, player, 0, 4, 1014L) == 1, "stacked (stack_count=3) by instanceId rejected");
      check(callReforge(dao, CHAR_ID, player, 0, 4, 0L) == 1, "stacked (stack_count=3) by slot rejected");

      check(readGold(db, CHAR_ID) == 50_000L, "avatar/pet/stack rejections leave gold unchanged");
      check(readMaterialCount(db, CHAR_ID, DICE_MAT) == 10, "avatar/pet/stack rejections leave material unchanged");

      // Positive control: valid EQUIPMENT_TAB single-stack dice matching prefix rule succeeds
      check(callReforge(dao, CHAR_ID, player, 0, 5, 1015L) == 0, "valid EQUIPMENT_TAB single-stack dice succeeds");
      check(readGold(db, CHAR_ID) == 45_000L, "valid dice deducted 5000 gold");
      check(readMaterialCount(db, CHAR_ID, DICE_MAT) == 7, "valid dice deducted 3 stones");
      check(readReforgeCount(db, CHAR_ID, 1015L) == 1, "valid dice persisted reforge state");
    }
  }

  private static void verifyMissingAndZeroCostFailClosed(Path dir) throws Exception {
    assertCostConfigRejected(dir.resolve("missing-both"),
        standardDiceXml("ItemId", "Item_Dice_Mythic_01", null, null, false),
        "missing both MaterialCount and GoldCost");
    assertCostConfigRejected(dir.resolve("missing-mat"),
        standardDiceXml("ItemId", "Item_Dice_Mythic_01", null, "5000", false),
        "missing MaterialCount");
    assertCostConfigRejected(dir.resolve("missing-gold"),
        standardDiceXml("ItemId", "Item_Dice_Mythic_01", "3", null, false),
        "missing GoldCost");
    assertCostConfigRejected(dir.resolve("zero-cost-unmarked"),
        standardDiceXml("ItemId", "Item_Dice_Mythic_01", "0", "0", false),
        "zero MaterialCount and GoldCost without AllowZeroCost");
    assertCostConfigRejected(dir.resolve("invalid-gold"),
        standardDiceXml("ItemId", "Item_Dice_Mythic_01", "3", "abc", false),
        "non-numeric GoldCost");

    // Positive control: explicit valid costs succeed
    Path okDir = dir.resolve("valid-cost");
    Path resDir = okDir.resolve("Resource");
    writeXmlFixtures(resDir, standardDiceXml("ItemId", "Item_Dice_Mythic_01", "3", "5000", false));
    System.setProperty("jfzr.resourceRoot", resDir.toString());
    try (Database db = new Database(okDir.resolve("ok.db").toString())) {
      seedBaseSchema(db, false);
      insertItem(db, 1001L, CHAR_ID, 0, 19, "Item_Dice_Mythic_01", 1, 1);
      insertItem(db, 2001L, CHAR_ID, 1, 0, DICE_MAT, 10, 0);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session player = makeSession(CHAR_ID, "DiceHardening4Ok");
      check(callReforge(dao, CHAR_ID, player, 0, 19, 1001L) == 0, "valid explicit cost config succeeds");
      check(readGold(db, CHAR_ID) == 45_000L, "valid config deducted 5000 gold");
      check(readMaterialCount(db, CHAR_ID, DICE_MAT) == 7, "valid config deducted 3 stones");
    }
  }

  private static void assertCostConfigRejected(Path dir, String diceXml, String label) throws Exception {
    Path resDir = dir.resolve("Resource");
    writeXmlFixtures(resDir, diceXml);
    System.setProperty("jfzr.resourceRoot", resDir.toString());
    try (Database db = new Database(dir.resolve("cost.db").toString())) {
      seedBaseSchema(db, false);
      insertItem(db, 1001L, CHAR_ID, 0, 19, "Item_Dice_Mythic_01", 1, 1);
      insertItem(db, 2001L, CHAR_ID, 1, 0, DICE_MAT, 10, 0);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session player = makeSession(CHAR_ID, "DiceCostGuard");
      int res = callReforge(dao, CHAR_ID, player, 0, 19, 1001L);
      check(res == 1, label + " rejected fail-closed with Result=1");
      check(readGold(db, CHAR_ID) == 50_000L, label + " leaves gold unchanged");
      check(readMaterialCount(db, CHAR_ID, DICE_MAT) == 10, label + " leaves material unchanged");
      check(readReforgeCount(db, CHAR_ID, 1001L) == 0, label + " writes 0 reforge rows");
    }
  }

  private static int callReforge(
      P12WaveStateDao dao, int characterId, Session session, int tab, int slot, long instanceId) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    ReforgeDiceService.handleReforgeDice(
        dao, characterId, session, makePacket(tab, slot, instanceId), overrides);
    Object result = overrides.get("Result");
    check(result instanceof Number, "Result override must be numeric");
    return ((Number) result).intValue();
  }

  private static Packet makePacket(int tab, int slot, long instanceId) {
    byte[] body = new PacketWriter().u32(tab).u32(slot).u64(instanceId).toByteArray();
    return new Packet(OP_REFORGE_DICE, body);
  }

  private static Session makeSession(int characterId, String account) {
    Session session = new Session("l148-dice-" + characterId, null, null);
    session.characterId(characterId);
    session.playerSerial(characterId + 10_000);
    session.account(account);
    return session;
  }

  private static void seedBaseSchema(Database db, boolean withItemInfo) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT NOT NULL UNIQUE)");
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, "
              + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, updated_at TEXT)");
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, "
              + "tab INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, "
              + "item_id TEXT NOT NULL, stack_count INTEGER NOT NULL DEFAULT 1, "
              + "equipped INTEGER NOT NULL DEFAULT 0)");
      if (withItemInfo) {
        st.execute(
            "CREATE TABLE ItemInfo("
                + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, "
                + "InventoryTab TEXT, EquipInfo_EquipPart TEXT)");
      }
      st.execute("INSERT INTO account VALUES (1, 'DiceHardening')");
      st.execute(
          "INSERT INTO game_character VALUES ("
              + CHAR_ID
              + ", 1, 'DiceHardening', 50000, 0, datetime('now'))");
    }
  }

  private static void insertItem(
      Database db, long id, int charId, int tab, int slot, String itemId, int stack, int equipped)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory VALUES (?, ?, ?, ?, ?, ?, ?)")) {
      ps.setLong(1, id);
      ps.setInt(2, charId);
      ps.setInt(3, tab);
      ps.setInt(4, slot);
      ps.setString(5, itemId);
      ps.setInt(6, stack);
      ps.setInt(7, equipped);
      ps.executeUpdate();
    }
  }

  private static void insertItemInfo(
      Database db, int rowId, String itemId, String inventoryTab, String equipPart)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("INSERT INTO ItemInfo VALUES (?, ?, ?, ?)")) {
      ps.setInt(1, rowId);
      ps.setString(2, itemId);
      ps.setString(3, inventoryTab);
      ps.setString(4, equipPart);
      ps.executeUpdate();
    }
  }

  private static String standardDiceXml(
      String keyTag, String keyValue, String materialCount, String goldCost, boolean allowZeroCost) {
    StringBuilder sb = new StringBuilder();
    sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
    sb.append("<DiceInfoList>\n  <DiceInfo>\n");
    sb.append("    <").append(keyTag).append(" value=\"").append(keyValue).append("\"/>\n");
    sb.append("    <MaterialItemId value=\"").append(DICE_MAT).append("\"/>\n");
    if (materialCount != null) {
      sb.append("    <MaterialCount value=\"").append(materialCount).append("\"/>\n");
    }
    if (goldCost != null) {
      sb.append("    <GoldCost value=\"").append(goldCost).append("\"/>\n");
    }
    if (allowZeroCost) {
      sb.append("    <AllowZeroCost value=\"true\"/>\n");
    }
    sb.append("    <OptionSlotCount value=\"2\"/>\n");
    sb.append("    <EventOptionPool>\n");
    sb.append("      <Option EventOptionId=\"EVT_OPT_ATK_01\" Weight=\"50\"/>\n");
    sb.append("      <Option EventOptionId=\"EVT_OPT_CRIT_02\" Weight=\"50\"/>\n");
    sb.append("    </EventOptionPool>\n");
    sb.append("  </DiceInfo>\n</DiceInfoList>\n");
    return sb.toString();
  }

  private static void writeXmlFixtures(Path resourceDir, String diceXml) throws Exception {
    Path dbDir = resourceDir.resolve("Common/Database");
    Path itemDir = dbDir.resolve("Item");
    Files.createDirectories(itemDir);
    String eventOptionsXml =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <EventOptionInfoList>
          <EventOptionInfo><EventOptionId value="EVT_OPT_ATK_01"/></EventOptionInfo>
          <EventOptionInfo><EventOptionId value="EVT_OPT_CRIT_02"/></EventOptionInfo>
        </EventOptionInfoList>
        """;
    Files.writeString(dbDir.resolve("EventOptionInfoList.xml"), eventOptionsXml, StandardCharsets.UTF_8);
    Files.writeString(itemDir.resolve("DiceInfo.xml"), diceXml, StandardCharsets.UTF_8);
  }

  private static long readGold(Database db, int characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static int readMaterialCount(Database db, int characterId, String itemId) throws Exception {
    String sql =
        "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
            + "WHERE character_id = ? AND item_id = ? AND equipped = 0";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int readReforgeCount(Database db, int characterId, long instanceId) throws Exception {
    try (Connection conn = db.open()) {
      if (!org.jfzr.economy.TradeModels.tableExists(conn, "p12_dice_reforge_state")) {
        return 0;
      }
      String sql =
          "SELECT COALESCE(MAX(reforge_count), 0) FROM p12_dice_reforge_state "
              + "WHERE character_id = ? AND instance_id = ?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        ps.setLong(2, instanceId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getInt(1) : 0;
        }
      }
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L148ReforgeDiceHardeningTest failed: " + label);
    }
  }

  private static void restoreProperty(String key, String prev) {
    if (prev == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, prev);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
