/* 【模块职责】验证洗练骰子负槽/负页签边界拦截与装备槽解锁空会话 fail-closed 及离线兼容路径。
 * 【上游入口与下游输出】直接驱动 ReforgeDiceService、EquipSlotUnlockService 与 P12WaveRouter，校验 SQLite 与同步覆盖字段。
 * 【线程模型与不变量】每次运行独占临时目录与临时库并在 finally 清理；不依赖既有合批历史夹具。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 ReforgeDiceService 或 EquipSlotUnlockService 边界校验后以 java -ea 运行本回归。
 */

package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class ReforgeDiceAndEquipUnlockGuardRegression {
  private static final int OP_REFORGE_DICE = P12InventoryTransformService.OP_REFORGE_DICE;
  private static final int OP_UNLOCK_EQUIP_SLOT = P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT;
  private static final int CHAR_ID = 101;
  private static int assertions;

  private ReforgeDiceAndEquipUnlockGuardRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-dice-unlock-guards-");
    Path resourceDir = tempDir.resolve("Resource");
    String prevResourceProp = System.getProperty("jfzr.resourceRoot");
    try {
      writeDiceXmlFixtures(resourceDir);
      System.setProperty("jfzr.resourceRoot", resourceDir.toString());
      verifyReforgeDiceNegativeSlotAndTabGuards(tempDir.resolve("dice-guards.db"));
      verifyEquipUnlockNullSessionAndCompatGuards(tempDir.resolve("unlock-isolated.db"));
      System.out.println(
          "{\"reforgeDiceAndEquipUnlockGuardAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      if (prevResourceProp == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", prevResourceProp);
      }
      deleteRecursively(tempDir);
    }
  }

  private static void verifyReforgeDiceNegativeSlotAndTabGuards(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedDiceStockSchema(db);
        Session player = makeSession(CHAR_ID, 10001, "DiceGuardTester");
        P12WaveStateDao dao = new P12WaveStateDao(db);

        // Case 2: negative tabIndex with instanceId=0 rejected with Result=1 and zero mutations.
        Map<String, Object> negTabOverrides = new LinkedHashMap<>();
        byte[] negTabBody = new PacketWriter().u32(-1).u32(5).u64(0L).toByteArray();
        ReforgeDiceService.handleReforgeDice(
            dao, CHAR_ID, player, new Packet(OP_REFORGE_DICE, negTabBody), negTabOverrides);
        check(
            Integer.valueOf(1).equals(negTabOverrides.get("Result")),
            "tabIndex=-1, slotIndex=5, instanceId=0 returns Result=1");
        check(readGold(db, CHAR_ID) == 50000L, "negative tabIndex leaves gold unchanged");
        check(readRowStack(db, 2101L) == 1, "negative tabIndex leaves slot=-1 material unchanged");
        check(readRowStack(db, 2102L) == 3, "negative tabIndex leaves slot=2 material unchanged");
        check(countReforgeRows(db, CHAR_ID) == 0, "negative tabIndex writes 0 state rows");

        // Detached unequipped negative-slot dice referenced by instanceId > 0 rejected with Result=1.
        Map<String, Object> detachedOverrides = new LinkedHashMap<>();
        byte[] detachedBody = new PacketWriter().u32(0).u32(0).u64(1006L).toByteArray();
        ReforgeDiceService.handleReforgeDice(
            dao, CHAR_ID, player, new Packet(OP_REFORGE_DICE, detachedBody), detachedOverrides);
        check(
            Integer.valueOf(1).equals(detachedOverrides.get("Result")),
            "detached slot_index=-1 target dice rejected with Result=1");
        check(readGold(db, CHAR_ID) == 50000L, "detached dice leaves gold unchanged");
        check(countReforgeRows(db, CHAR_ID) == 0, "detached dice writes 0 state rows");

        // Case 1: coexisting slot_index=-1 (stack 1) and slot_index=2 (stack 3) on 0xC844 reforge.
        Map<String, Object> validOverrides = new LinkedHashMap<>();
        byte[] validBody = new PacketWriter().u32(0).u32(5).u64(1004L).toByteArray();
        ReforgeDiceService.handleReforgeDice(
            dao, CHAR_ID, player, new Packet(OP_REFORGE_DICE, validBody), validOverrides);
        check(
            Integer.valueOf(0).equals(validOverrides.get("Result")),
            "0xC844 reforge with coexisting slot=-1 and slot=2 succeeds with Result=0");
        check(readRowStack(db, 2101L) == 1, "slot_index=-1 material row is not deducted");
        check(readRowStack(db, 2102L) == 2, "slot_index=2 material row decrements 3 -> 2");
        check(
            List.of(new InventorySlotSync(1, 2, 0))
                .equals(validOverrides.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY)),
            "InventorySlotSync contains only slot=2");
        check(readGold(db, CHAR_ID) == 48000L, "valid reforge deducts 2000 gold");
        check(countReforgeRows(db, CHAR_ID) == 1, "valid reforge persists 1 option row");

        // Only slot_index=-1 material remaining must fail closed without touching it.
        try (Connection conn = db.open(); Statement st = conn.createStatement()) {
          st.execute("DELETE FROM character_inventory WHERE id = 2102");
        }
        Map<String, Object> negOnlyOverrides = new LinkedHashMap<>();
        ReforgeDiceService.handleReforgeDice(
            dao, CHAR_ID, player, new Packet(OP_REFORGE_DICE, validBody), negOnlyOverrides);
        check(
            Integer.valueOf(1).equals(negOnlyOverrides.get("Result")),
            "negative-slot-only material fails closed with Result=1");
        check(readRowStack(db, 2101L) == 1, "negative-slot-only material remains untouched");
        check(readGold(db, CHAR_ID) == 48000L, "negative-slot-only material leaves gold unchanged");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyEquipUnlockNullSessionAndCompatGuards(Path dbPath) throws Exception {
    try (Database isolatedDb = new Database(dbPath.toString());
        SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(isolatedDb, 5, 1)) {
      try {
        P12WaveStateDao dao = new P12WaveStateDao(isolatedDb, engine);
        byte[] body = encodeUnlockBody(0, 20);

        // Case 3: null clientSession on isolated DB fails closed and does not write p12_progression_state.
        Map<String, Object> nullOverrides = new LinkedHashMap<>();
        EquipSlotUnlockService.handleUnlockEquipSlot(
            dao, CHAR_ID, null, new Packet(OP_UNLOCK_EQUIP_SLOT, body), nullOverrides);
        check(
            Integer.valueOf(1).equals(nullOverrides.get("Result")),
            "null clientSession on isolated DB returns Result=1");
        check(
            countProgressionRows(isolatedDb, "unlocked_equip_slots") == 0,
            "null clientSession does not write unlocked_equip_slots");

        // Negative TabIndex / SlotIndex on isolated DB with non-null offline session also fails closed.
        Session offlineSession = makeSession(CHAR_ID, 10001, "OfflineCompatTester");
        Map<String, Object> negTabOverrides = new LinkedHashMap<>();
        EquipSlotUnlockService.handleUnlockEquipSlot(
            dao,
            CHAR_ID,
            offlineSession,
            new Packet(OP_UNLOCK_EQUIP_SLOT, encodeUnlockBody(-1, 20)),
            negTabOverrides);
        check(
            Integer.valueOf(1).equals(negTabOverrides.get("Result")),
            "isolated compat negative TabIndex returns Result=1");
        Map<String, Object> negSlotOverrides = new LinkedHashMap<>();
        EquipSlotUnlockService.handleUnlockEquipSlot(
            dao,
            CHAR_ID,
            offlineSession,
            new Packet(OP_UNLOCK_EQUIP_SLOT, encodeUnlockBody(0, -1)),
            negSlotOverrides);
        check(
            Integer.valueOf(1).equals(negSlotOverrides.get("Result")),
            "isolated compat negative SlotIndex returns Result=1");
        check(
            countProgressionRows(isolatedDb, "unlocked_equip_slots") == 0,
            "negative indices do not write unlocked_equip_slots");

        // P12AllWavesRegression compat: non-null offline session with valid (3, 7) & empty body still works.
        List<Packet> sink = new ArrayList<>();
        byte[] compatBody = encodeUnlockBody(3, 7);
        boolean handled =
            P12WaveRouter.dispatch(
                isolatedDb,
                engine,
                offlineSession,
                new Packet(OP_UNLOCK_EQUIP_SLOT, compatBody),
                sink::add);
        check(handled && sink.size() == 1, "P12AllWavesRegression offline 0x5722 dispatches");
        Map<String, Object> decoded =
            P12BinaryWireCodec.decodeReply(
                P12BinaryWireCodec.route(OP_UNLOCK_EQUIP_SLOT), sink.get(0).body());
        check(
            ((Number) decoded.get("TabIndex")).intValue() == 3
                && ((Number) decoded.get("SlotIndex")).intValue() == 7,
            "P12AllWavesRegression offline 0x5722 decodes TabIndex=3 and SlotIndex=7");

        sink.clear();
        boolean emptyHandled =
            P12WaveRouter.dispatch(
                isolatedDb,
                engine,
                offlineSession,
                new Packet(OP_UNLOCK_EQUIP_SLOT, new byte[0]),
                sink::add);
        check(emptyHandled && sink.size() == 1, "P12AllWavesRegression empty 0x5722 dispatches");
      } finally {
        P12WaveRouter.shutdownBatchEngine(isolatedDb);
      }
    }
  }

  private static byte[] encodeUnlockBody(int tab, int slot) {
    return new PacketWriter().u32(1).u16(2).u32(tab).u16(slot).toByteArray();
  }

  private static Session makeSession(int characterId, int serial, String accountName) {
    Session session = new Session("guard-test-" + characterId, null, null);
    session.characterId(characterId);
    session.playerSerial(serial);
    session.account(accountName);
    return session;
  }

  private static void seedDiceStockSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT NOT NULL UNIQUE)");
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, "
              + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, "
              + "updated_at TEXT)");
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, "
              + "tab INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, "
              + "item_id TEXT NOT NULL, stack_count INTEGER NOT NULL DEFAULT 1, "
              + "equipped INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO account VALUES (1, 'DiceGuardTester')");
      st.execute(
          "INSERT INTO game_character VALUES "
              + "(101, 1, 'DiceGuardTester', 50000, 0, datetime('now'))");
      st.execute(
          "INSERT INTO character_inventory VALUES "
              + "(1004, 101, 0, 5, 'Item_Dice_Single_01', 1, 0), "
              + "(1006, 101, 0, -1, 'Item_Dice_Single_01', 1, 0), "
              + "(2101, 101, 1, -1, 'Mat_Dice_Stone', 1, 0), "
              + "(2102, 101, 1, 2, 'Mat_Dice_Stone', 3, 0)");
    }
  }

  private static void writeDiceXmlFixtures(Path resourceDir) throws Exception {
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
    String diceInfoXml =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <DiceInfoList>
          <DiceInfo>
            <ItemId value="Item_Dice_Single_01"/>
            <MaterialItemId value="Mat_Dice_Stone"/>
            <MaterialCount value="1"/>
            <GoldCost value="2000"/>
            <OptionSlotCount value="1"/>
            <AllowLock value="false"/>
            <MaxLockCount value="0"/>
            <EventOptionPool>
              <Option EventOptionId="EVT_OPT_ATK_01" Weight="50"/>
              <Option EventOptionId="EVT_OPT_CRIT_02" Weight="50"/>
            </EventOptionPool>
          </DiceInfo>
        </DiceInfoList>
        """;
    Files.writeString(
        dbDir.resolve("EventOptionInfoList.xml"), eventOptionsXml, StandardCharsets.UTF_8);
    Files.writeString(itemDir.resolve("DiceInfo.xml"), diceInfoXml, StandardCharsets.UTF_8);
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

  private static int readRowStack(Database db, long rowId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT stack_count FROM character_inventory WHERE id = ?")) {
      ps.setLong(1, rowId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countReforgeRows(Database db, int characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement tableCheck =
            conn.prepareStatement(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name='p12_dice_reforge_state'")) {
      try (ResultSet rs = tableCheck.executeQuery()) {
        if (!rs.next()) {
          return 0;
        }
      }
      try (PreparedStatement ps =
          conn.prepareStatement(
              "SELECT COUNT(*) FROM p12_dice_reforge_state WHERE character_id = ?")) {
        ps.setInt(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getInt(1) : 0;
        }
      }
    }
  }

  private static int countProgressionRows(Database db, String featureKey) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement tableCheck =
            conn.prepareStatement(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name='p12_progression_state'")) {
      try (ResultSet rs = tableCheck.executeQuery()) {
        if (!rs.next()) {
          return 0;
        }
      }
      try (PreparedStatement ps =
          conn.prepareStatement(
              "SELECT COUNT(*) FROM p12_progression_state WHERE feature_key = ?")) {
        ps.setString(1, featureKey);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getInt(1) : 0;
        }
      }
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("ReforgeDiceAndEquipUnlockGuardRegression failed: " + label);
    }
  }
}
