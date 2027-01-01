/* 【模块职责】验证骰子洗练词条经 InventoryItemBusiness（批量与单件）到 NativeItemCodec 的 EventOptions 线缆往返契约。
 * 【上游入口与下游输出】驱动 ReforgeDiceService、InventoryItemBusiness、NativeItemCodec 与 P12ItemWireHelper，输出断言统计。
 * 【线程模型与不变量】每次运行使用独占临时目录与 SQLite 库并在 finally 清理，不污染正式存档或全局属性。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 EventOptions 字段布局或 P12Batch 加载路径后以 java -ea 运行本回归。
 */

package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.SkillInstanceDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NativeItemCodec;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12ItemWireHelper;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class DiceEventOptionsWireRegression {
  private static int assertions;

  private DiceEventOptionsWireRegression() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("DiceEventOptionsWireRegression failed: " + label);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-dice-event-wire-");
    String prevResourceProp = System.getProperty("jfzr.resourceRoot");
    try {
      verifyToWireEventOptionsContract();
      verifyOverloadCompatibility();
      verifyReforgeToWireRoundTrip(tempDir);
      verifyLegacyMissingTableFallback(tempDir);
      System.out.println("{\"diceEventOptionsWireAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      if (prevResourceProp == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", prevResourceProp);
      }
      deleteRecursively(tempDir);
    }
  }

  @SuppressWarnings("unchecked")
  private static void verifyToWireEventOptionsContract() {
    check(ReforgeDiceService.toWireEventOptions(null).isEmpty(), "null map yields empty list");
    check(ReforgeDiceService.toWireEventOptions(Map.of()).isEmpty(), "empty map yields empty list");

    Map<Integer, String> unsorted = new HashMap<>();
    unsorted.put(2, "EVT_OPT_HP_03");
    unsorted.put(0, "  EVT_OPT_ATK_01  ");
    unsorted.put(1, "EVT_OPT_CRIT_02");
    unsorted.put(3, "   ");
    unsorted.put(4, null);
    unsorted.put(null, "EVT_OPT_IGNORED");

    List<Map<String, Object>> wire = ReforgeDiceService.toWireEventOptions(unsorted);
    check(wire.size() == 3, "null/blank entries filtered leaving 3 options");

    List<String> expectedIds = List.of("EVT_OPT_ATK_01", "EVT_OPT_CRIT_02", "EVT_OPT_HP_03");
    for (int slot = 0; slot < expectedIds.size(); slot++) {
      Map<String, Object> wrapper = wire.get(slot);
      check(wrapper.size() == 1 && wrapper.containsKey("Value"), "slot " + slot + " wrapped in Value");
      Map<String, Object> fields = (Map<String, Object>) wrapper.get("Value");
      long expectedHash = Integer.toUnsignedLong(SkillInstanceDao.hash(expectedIds.get(slot)));
      check(Long.valueOf(expectedHash).equals(fields.get("Hash")), "slot " + slot + " SDBM hash matches");
      check(Long.valueOf(slot).equals(fields.get("Serial")), "slot " + slot + " serial matches ASC order");
      check("ITEM".equals(fields.get("ParentType")), "slot " + slot + " ParentType is ITEM");
      check("".equals(fields.get("SkillId")), "slot " + slot + " SkillId is empty");
      check(Long.valueOf(0L).equals(fields.get("SkillLevel")), "slot " + slot + " SkillLevel is 0");
      check(List.of().equals(fields.get("Params")), "slot " + slot + " Params is empty list");
      check(Long.valueOf(0L).equals(fields.get("UseInPvp")), "slot " + slot + " UseInPvp is 0");
      check("NONE".equals(fields.get("AbilityEffect")), "slot " + slot + " AbilityEffect is NONE");
      check(Float.valueOf(0.0F).equals(fields.get("AbilityIncreaseValue")), "slot " + slot + " increase is 0");
    }
  }

  private static void verifyOverloadCompatibility() {
    NativeItemCodec.ItemExtensions legacyExt =
        new NativeItemCodec.ItemExtensions("ROUND", "", "Jewel_1", "", null);
    check(legacyExt.eventOptions().isEmpty(), "5-arg ItemExtensions overload defaults eventOptions empty");
    InventoryItemBusiness.P12Batch legacyBatch =
        new InventoryItemBusiness.P12Batch(Map.of(), Map.of());
    check(legacyBatch.diceEventOptions().isEmpty(), "2-arg P12Batch overload defaults diceEventOptions empty");
  }

  private static void verifyReforgeToWireRoundTrip(Path tempDir) throws Exception {
    Path resourceDir = tempDir.resolve("Resource");
    writeXmlFixtures(resourceDir);
    System.setProperty("jfzr.resourceRoot", resourceDir.toString());

    Path dbPath = tempDir.resolve("wire-roundtrip.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedFullSchema(db);
        InventoryItemBusiness.bind(db, new EquipmentDao(db));

        Map<Integer, String> rolled = executeReforge(db, 101, 1001L);
        check(rolled.size() == 3, "reforge persisted 3 dice event option slots");

        // 1. Batch path: InventoryItemBusiness.loadBatch + equipped(...)
        EquipmentSnapshot.Item diceEquip = buildEquipSnapshot(1001L, "Item_Dice_Mythic_01", 91001L);
        InventoryItemBusiness.P12Batch batch = InventoryItemBusiness.loadBatch(101L);
        byte[] batchEncoded = NativeItemCodec.encode(InventoryItemBusiness.equipped(diceEquip, batch));
        assertDecodedEventOptions(batchEncoded, rolled, "batch equipped");

        // 2. Single-item equipped path (batch == null -> loadSingleExtensionsByRowId)
        byte[] singleEquipEncoded = NativeItemCodec.encode(InventoryItemBusiness.equipped(diceEquip));
        assertDecodedEventOptions(singleEquipEncoded, rolled, "single equipped");
        check(Arrays.equals(batchEncoded, singleEquipEncoded), "batch and single equipped bytes identical");

        // 3. Single-item inventory path: InventoryItemBusiness.inventory(invRow, 1)
        FeatureDb.InvRow diceInvRow =
            new FeatureDb.InvRow(1001L, 19, 0, 1L, "Item_Dice_Mythic_01", 1, true, null);
        byte[] invEncoded = NativeItemCodec.encode(InventoryItemBusiness.inventory(diceInvRow, 1));
        assertDecodedEventOptions(invEncoded, rolled, "single inventory");

        // 4. Plain item without dice records is byte-for-byte identical to baseline
        verifyPlainItemByteParity(batch);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyPlainItemByteParity(InventoryItemBusiness.P12Batch batch) {
    EquipmentSnapshot.Item plainEquip = buildEquipSnapshot(1002L, "Sword_Plain_01", 91002L);
    Map<String, Object> viaBusiness = InventoryItemBusiness.equipped(plainEquip, batch);
    Map<String, Object> viaBaseline =
        NativeItemCodec.basic(
            plainEquip.itemHash(),
            plainEquip.serial(),
            plainEquip.stackCount(),
            plainEquip.grade(),
            plainEquip.durability(),
            plainEquip.maxDurability(),
            plainEquip.status(),
            ((Number) viaBusiness.get("ItemLockExpirationTime")).longValue(),
            ((Number) viaBusiness.get("ExpirationTime")).longValue(),
            List.of());
    byte[] businessBytes = NativeItemCodec.encode(viaBusiness);
    byte[] baselineBytes = NativeItemCodec.encode(viaBaseline);
    check(Arrays.equals(businessBytes, baselineBytes), "plain equipped item byte-for-byte identical");

    FeatureDb.InvRow plainRow =
        new FeatureDb.InvRow(1002L, 1, 0, 2L, "Sword_Plain_01", 1, false, null);
    byte[] plainInvBytes = NativeItemCodec.encode(InventoryItemBusiness.inventory(plainRow, 1));
    NativeWireCodec.Decoded decodedPlainInv = NativeItemCodec.decode(plainInvBytes);
    check(((List<?>) decodedPlainInv.values().get("EventOptions")).isEmpty(),
        "plain inventory item has empty EventOptions");
  }

  private static void verifyLegacyMissingTableFallback(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("legacy-no-dice-table.db");
    try (Database db = new Database(dbPath.toString())) {
      seedFullSchema(db);
      InventoryItemBusiness.bind(db, new EquipmentDao(db));

      try (Connection conn = db.open()) {
        check(!TradeModels.tableExists(conn, "p12_dice_reforge_state"), "legacy db lacks dice table");
        check(ReforgeDiceService.loadDiceEventOptionsByRowId(conn, 1001L).isEmpty(),
            "single loader returns empty on missing table");
        InventoryItemBusiness.P12Batch batch = InventoryItemBusiness.loadBatch(conn, 101);
        check(batch.diceEventOptions().isEmpty(), "batch loader returns empty diceEventOptions on missing table");
        check(!TradeModels.tableExists(conn, "p12_dice_reforge_state"), "read-only loads do not create table");
      }

      EquipmentSnapshot.Item diceEquip = buildEquipSnapshot(1001L, "Item_Dice_Mythic_01", 91001L);
      byte[] encodedEquip = NativeItemCodec.encode(InventoryItemBusiness.equipped(diceEquip, InventoryItemBusiness.loadBatch(101L)));
      NativeWireCodec.Decoded decodedEquip = NativeItemCodec.decode(encodedEquip);
      check(((List<?>) decodedEquip.values().get("EventOptions")).isEmpty(),
          "legacy equipped item encodes empty EventOptions");

      FeatureDb.InvRow diceRow =
          new FeatureDb.InvRow(1001L, 19, 0, 1L, "Item_Dice_Mythic_01", 1, true, null);
      byte[] encodedInv = NativeItemCodec.encode(InventoryItemBusiness.inventory(diceRow, 1));
      NativeWireCodec.Decoded decodedInv = NativeItemCodec.decode(encodedInv);
      check(((List<?>) decodedInv.values().get("EventOptions")).isEmpty(),
          "legacy inventory item encodes empty EventOptions");
    }
  }

  @SuppressWarnings("unchecked")
  private static void assertDecodedEventOptions(
      byte[] encoded, Map<Integer, String> expectedBySlot, String label) {
    NativeWireCodec.Decoded nativeDecoded = NativeItemCodec.decode(encoded);
    List<Map<String, Object>> decodedOpts =
        (List<Map<String, Object>>) nativeDecoded.values().get("EventOptions");
    check(decodedOpts != null && decodedOpts.size() == expectedBySlot.size(),
        label + " NativeItemCodec.decode EventOptions count matches");

    P12ItemWireHelper.ItemData refDecoded = P12ItemWireHelper.readItemBody(new PacketReader(encoded));
    check(refDecoded.eventOptions().size() == expectedBySlot.size(),
        label + " P12ItemWireHelper EventOptions count matches");

    int idx = 0;
    for (Map.Entry<Integer, String> entry : expectedBySlot.entrySet()) {
      int expectedSlot = entry.getKey();
      int expectedHashInt = SkillInstanceDao.hash(entry.getValue());
      long expectedHashU32 = Integer.toUnsignedLong(expectedHashInt);

      Map<String, Object> wrapper = decodedOpts.get(idx);
      check(wrapper.containsKey("Value"), label + " slot " + expectedSlot + " has Value wrapper");
      Map<String, Object> fields = (Map<String, Object>) wrapper.get("Value");
      check(((Number) fields.get("Hash")).longValue() == expectedHashU32,
          label + " slot " + expectedSlot + " NativeItemCodec Hash matches SDBM");
      check(((Number) fields.get("Serial")).longValue() == Integer.toUnsignedLong(expectedSlot),
          label + " slot " + expectedSlot + " NativeItemCodec Serial matches ASC slot");
      check("ITEM".equals(fields.get("ParentType")), label + " slot " + expectedSlot + " ParentType is ITEM");

      P12ItemWireHelper.EventOption refOpt = refDecoded.eventOptions().get(idx);
      check(refOpt.hash() == expectedHashInt, label + " slot " + expectedSlot + " ref codec Hash matches");
      check(refOpt.serial() == expectedSlot, label + " slot " + expectedSlot + " ref codec Serial matches");
      check("ITEM".equals(refOpt.parentType()), label + " slot " + expectedSlot + " ref codec ParentType");
      idx++;
    }
  }

  @SuppressWarnings("unchecked")
  private static Map<Integer, String> executeReforge(Database db, int characterId, long instanceId) {
    Session session = new Session("dice-wire-" + characterId, null, null);
    session.characterId(characterId);
    session.playerSerial(10001);
    session.account("DiceWireTester");

    byte[] body = new PacketWriter().u32(0).u32(19).u64(instanceId).toByteArray();
    List<Packet> replies = new ArrayList<>();
    boolean handled =
        P12WaveRouter.dispatch(
            db, session, new Packet(P12InventoryTransformService.OP_REFORGE_DICE_WIRE, body), replies::add);
    check(handled && replies.size() == 1, "0xC843 reforge dispatched");
    Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(0x6768, replies.get(0).body());
    check(((Number) decoded.get("Result")).intValue() == 0, "0xC843 reforge Result == 0");
    return (Map<Integer, String>) decoded.get("ChangeEventOptionIds");
  }

  private static EquipmentSnapshot.Item buildEquipSnapshot(long inventoryId, String itemId, long serial) {
    return new EquipmentSnapshot.Item(
        "DICE", 1L, inventoryId, itemId, null, ItemHash.of(itemId), serial, 60,
        "MYTHIC", 100.0f, 1, Map.of("AttackPower", 100.0f), Map.of(), 100.0f, 0, Map.of());
  }

  private static void seedFullSchema(Database db) throws Exception {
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
              + "item_row_id INTEGER DEFAULT 0, item_id TEXT NOT NULL, "
              + "stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0, "
              + "grade TEXT DEFAULT 'MYTHIC', durability REAL DEFAULT 100.0, "
              + "enhance_level INTEGER NOT NULL DEFAULT 0, expire_time TEXT, option_choice TEXT)");
      st.execute(
          "CREATE TABLE ItemInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, Grade TEXT, ItemLevel INTEGER, "
              + "EquipInfo_EquipPart TEXT, src_file TEXT, EquipInfo_Status_key TEXT, "
              + "EquipInfo_Status_value TEXT, EquipInfo_MaxDurability TEXT)");
      st.execute("CREATE TABLE item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL)");
      st.execute(
          "CREATE TABLE equipment_instance_status("
              + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, "
              + "value REAL NOT NULL, source TEXT NOT NULL)");
      st.execute(
          "CREATE TABLE equipment_level_status("
              + "level INTEGER NOT NULL, status_key TEXT NOT NULL, factor REAL NOT NULL)");
      st.execute("INSERT INTO equipment_level_status VALUES (60, 'AttackPower', 1.0)");
      st.execute("INSERT INTO account VALUES (1, 'DiceWireTester')");
      st.execute("INSERT INTO game_character VALUES (101, 1, 'DiceWireTester', 50000, 0, datetime('now'))");
      st.execute(
          "INSERT INTO ItemInfo VALUES "
              + "(1, 'Item_Dice_Mythic_01', 'MYTHIC', 60, 'DICE', 'dice.xml', 'AttackPower', '100', '100'), "
              + "(2, 'Sword_Plain_01', 'RARE', 60, 'MAIN_WEAPON', 'sword.xml', 'AttackPower', '50', '100')");
      st.execute(
          "INSERT INTO character_inventory VALUES "
              + "(1001, 101, 0, 19, 1, 'Item_Dice_Mythic_01', 1, 1, 'MYTHIC', 100.0, 0, NULL, NULL), "
              + "(1002, 101, 0, 1, 2, 'Sword_Plain_01', 1, 0, 'RARE', 100.0, 0, NULL, NULL), "
              + "(2001, 101, 1, 0, 0, 'Mat_Dice_Stone', 20, 0, 'COMMON', 0.0, 0, NULL, NULL)");
    }
  }

  private static void writeXmlFixtures(Path resourceDir) throws Exception {
    Path dbDir = resourceDir.resolve("Common/Database");
    Path itemDir = dbDir.resolve("Item");
    Files.createDirectories(itemDir);
    String eventOptionsXml =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <EventOptionInfoList>
          <EventOptionInfo><EventOptionId value="EVT_OPT_ATK_01"/></EventOptionInfo>
          <EventOptionInfo><EventOptionId value="EVT_OPT_CRIT_02"/></EventOptionInfo>
          <EventOptionInfo><EventOptionId value="EVT_OPT_HP_03"/></EventOptionInfo>
        </EventOptionInfoList>
        """;
    String diceInfoXml =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <DiceInfoList>
          <DiceInfo>
            <ItemId value="Item_Dice_Mythic_01"/>
            <MaterialItemId value="Mat_Dice_Stone"/>
            <MaterialCount value="3"/>
            <GoldCost value="5000"/>
            <OptionSlotCount value="3"/>
            <AllowLock value="true"/>
            <MaxLockCount value="2"/>
            <EventOptionPool>
              <Option EventOptionId="EVT_OPT_ATK_01" Weight="40"/>
              <Option EventOptionId="EVT_OPT_CRIT_02" Weight="35"/>
              <Option EventOptionId="EVT_OPT_HP_03" Weight="25"/>
            </EventOptionPool>
          </DiceInfo>
        </DiceInfoList>
        """;
    Files.writeString(dbDir.resolve("EventOptionInfoList.xml"), eventOptionsXml, StandardCharsets.UTF_8);
    Files.writeString(itemDir.resolve("DiceInfo.xml"), diceInfoXml, StandardCharsets.UTF_8);
  }

  private static void deleteRecursively(Path dir) {
    try {
      if (Files.exists(dir)) {
        try (var stream = Files.walk(dir)) {
          stream.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
            try {
              Files.deleteIfExists(p);
            } catch (Exception ignored) {
              // best-effort temp cleanup
            }
          });
        }
      }
    } catch (Exception ignored) {
      // best-effort temp cleanup
    }
  }
}
