/* 【模块职责】验证 P12InventoryTransformService 全部 8 条遗漏写路由的主城存活门禁、在线主城放行与离线单测兼容。
 * 【上游入口与下游输出】直接调用 P12InventoryTransformService.handle，覆盖 0x3028/0x3161/0xEF6B/0x5722/0xC82A/0xE1A6/0x1926/0x5018。
 * 【线程模型与不变量】每个用例独占临时 SQLite 库与临时资源目录，结束后清理系统属性、通道与批处理引擎。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整主城存活门禁后运行 java -ea org.jfzr.feature.P12InventoryTransformTownAliveGateRegression。
 */

package org.jfzr.feature;

import io.netty.channel.embedded.EmbeddedChannel;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class P12InventoryTransformTownAliveGateRegression {
  private static final int CHAR_ID = 9101;
  private static final int RECIPIENT_ID = 9102;
  private static final String BELT_TICKET = "Item_Belt_Unlock_Ticket";
  private static int assertions;

  private P12InventoryTransformTownAliveGateRegression() {}

  public static void main(String[] args) throws Exception {
    String prevResourceDir = System.getProperty(P12TownConvenienceService.RESOURCE_DIR_PROP);
    String prevResourceRoot = System.getProperty("jfzr.resourceRoot");
    Path tempDir = Files.createTempDirectory("p12-inv-town-alive-gate-");
    try {
      Path resourceRoot = tempDir.resolve("Resource");
      writeFixtures(resourceRoot);
      System.setProperty(P12TownConvenienceService.RESOURCE_DIR_PROP, resourceRoot.toString());
      System.setProperty("jfzr.resourceRoot", resourceRoot.toString());

      verifyRejectedSessionsBlockedAll8Routes(tempDir.resolve("rejected.db"));
      verifyOnlineTownAliveAllowedAll8Routes(tempDir.resolve("online-alive.db"));
      verifyOfflineCompatAllowedAll8Routes(
          tempDir.resolve("offline-isolated.db"), tempDir.resolve("offline-stock.db"));

      System.out.println(
          "{\"p12InventoryTransformTownAliveGateAssertions\":"
              + assertions
              + ",\"status\":\"PASS\"}");
    } finally {
      restoreProperty(P12TownConvenienceService.RESOURCE_DIR_PROP, prevResourceDir);
      restoreProperty("jfzr.resourceRoot", prevResourceRoot);
      deleteRecursively(tempDir);
    }
  }

  private static void verifyRejectedSessionsBlockedAll8Routes(Path dbPath) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedFullStockSchema(db);
        P12WaveStateDao dao = new P12WaveStateDao(db);
        P12TownConvenienceService.ensureSchema(dao);
        try (Connection conn = db.open()) {
          P12TownConvenienceService.recordExpSupportProgressInTx(conn, CHAR_ID, 500L, 2, 1000L);
        }

        Session dungeonDead = makeOnlineSession(channel, CHAR_ID, "hero_acc", false, 0.0);
        Session dungeonAlive = makeOnlineSession(channel, CHAR_ID, "hero_acc", false, 100.0);
        Session townDead = makeOnlineSession(channel, CHAR_ID, "hero_acc", true, 0.0);
        Session unboundChar = makeOnlineSession(channel, 0, "hero_acc", true, 100.0);

        Session[] blockedSessions = {dungeonDead, dungeonAlive, townDead, unboundChar, null};
        String[] labels = {
          "online-dungeon-dead",
          "online-dungeon-alive",
          "online-town-dead",
          "online-unbound-char",
          "null-session"
        };

        Packet[] packets = buildValidPacketsForAll8Routes();
        long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID);
        long parcelStackBefore = queryStack(db, CHAR_ID, 1, 2);
        long summonStackBefore = queryStack(db, CHAR_ID, 1, 4);

        for (int s = 0; s < blockedSessions.length; s++) {
          Session session = blockedSessions[s];
          String label = labels[s];
          for (Packet packet : packets) {
            Map<String, Object> overrides = new LinkedHashMap<>();
            boolean handled =
                P12InventoryTransformService.handle(
                    dao, CHAR_ID, session, "InventorySystem", packet, overrides);
            String opHex = "0x" + Integer.toHexString(packet.opcode());
            check(handled, label + " " + opHex + " must be handled");
            check(
                Integer.valueOf(1).equals(overrides.get("Result")),
                label + " " + opHex + " must return Result=1, got " + overrides);
            check(
                overrides.size() == 1,
                label + " " + opHex + " must short-circuit before downstream overrides, got " + overrides);
          }
        }

        check(
            queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID) == goldBefore,
            "blocked sessions must not deduct gold");
        check(
            queryStack(db, CHAR_ID, 1, 2) == parcelStackBefore,
            "blocked sessions must not deduct parcel item");
        check(
            queryStack(db, CHAR_ID, 1, 4) == summonStackBefore,
            "blocked sessions must not deduct summon item");
        check(
            queryLong(db, "SELECT COUNT(*) FROM character_inventory WHERE character_id = " + RECIPIENT_ID)
                == 0L,
            "blocked sessions must not deliver parcel to recipient");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyOnlineTownAliveAllowedAll8Routes(Path dbPath) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedFullStockSchema(db);
        P12WaveStateDao dao = new P12WaveStateDao(db);
        P12TownConvenienceService.ensureSchema(dao);
        try (Connection conn = db.open()) {
          P12TownConvenienceService.recordExpSupportProgressInTx(conn, CHAR_ID, 500L, 2, 1000L);
        }

        Session townAlive = makeOnlineSession(channel, CHAR_ID, "hero_acc", true, 100.0);

        Map<String, Object> inc = dispatchDirect(
            dao, townAlive,
            signedBody(P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 0)),
            P12InventoryTransformService.OP_INCREASE_BASE_STATUS);
        check(Integer.valueOf(0).equals(inc.get("Result")), "online town alive 0x3028 succeeds: " + inc);

        Map<String, Object> ovr = dispatchDirect(
            dao, townAlive,
            signedBody(P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, overrideSlotBody(0, 0, 1, 10)),
            P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS);
        check(Integer.valueOf(0).equals(ovr.get("Result")), "online town alive 0x3161 succeeds: " + ovr);

        Map<String, Object> chg = dispatchDirect(
            dao, townAlive,
            signedBody(P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(0, 0, "AGI")),
            P12InventoryTransformService.OP_CHANGE_BASE_STATUS);
        check(Integer.valueOf(0).equals(chg.get("Result")), "online town alive 0xEF6B succeeds: " + chg);

        Map<String, Object> unlock = dispatchDirect(
            dao, townAlive,
            signedBody(P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT, unlockBody(0, 20)),
            P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT);
        check(Integer.valueOf(0).equals(unlock.get("Result")), "online town alive 0x5722 succeeds: " + unlock);

        Map<String, Object> parcel = dispatchDirect(dao, townAlive, parcelBody("FriendBeta", 1, 2),
            P12InventoryTransformService.OP_SEND_PARCEL_BOX);
        check(Integer.valueOf(0).equals(parcel.get("Result")), "online town alive 0xC82A succeeds: " + parcel);

        Map<String, Object> exp = dispatchDirect(dao, townAlive, new byte[0],
            P12InventoryTransformService.OP_EXP_SUPPORT_ITEM);
        check(Integer.valueOf(0).equals(exp.get("Result")), "online town alive 0xE1A6 succeeds: " + exp);

        Map<String, Object> prep = dispatchDirect(dao, townAlive, slotBody8(1, 4),
            P12InventoryTransformService.OP_SUMMON_NPC_PREPARE);
        check(Integer.valueOf(0).equals(prep.get("Result")), "online town alive 0x1926 succeeds: " + prep);

        Map<String, Object> summon = dispatchDirect(dao, townAlive, slotBody8(1, 4),
            P12InventoryTransformService.OP_SUMMON_NPC_BY_ITEM);
        check(Integer.valueOf(0).equals(summon.get("Result")), "online town alive 0x5018 succeeds: " + summon);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyOfflineCompatAllowedAll8Routes(Path isolatedDbPath, Path stockDbPath)
      throws Exception {
    Session offline = new Session("offline-unit-test", null, null);
    offline.characterId(CHAR_ID);
    offline.account("hero_acc");
    offline.villageEntry(false);
    offline.combatPlayerHp(0.0);

    // 1. Offline session on isolated compat DB (no stock tables): parcel/exp/summon/unlock/change pass gate.
    try (Database isolatedDb = new Database(isolatedDbPath.toString())) {
      try {
        P12WaveStateDao dao = new P12WaveStateDao(isolatedDb);
        Map<String, Object> parcel = dispatchDirect(dao, offline, parcelBody("FriendBeta", 1, 2),
            P12InventoryTransformService.OP_SEND_PARCEL_BOX);
        check(Integer.valueOf(0).equals(parcel.get("Result")), "offline isolated 0xC82A passes gate");

        Map<String, Object> exp = dispatchDirect(dao, offline, new byte[0],
            P12InventoryTransformService.OP_EXP_SUPPORT_ITEM);
        check(Integer.valueOf(0).equals(exp.get("Result")), "offline isolated 0xE1A6 passes gate");

        Map<String, Object> prep = dispatchDirect(dao, offline, slotBody8(1, 4),
            P12InventoryTransformService.OP_SUMMON_NPC_PREPARE);
        check(Integer.valueOf(0).equals(prep.get("Result")), "offline isolated 0x1926 passes gate");

        Map<String, Object> summon = dispatchDirect(dao, offline, slotBody8(1, 4),
            P12InventoryTransformService.OP_SUMMON_NPC_BY_ITEM);
        check(Integer.valueOf(0).equals(summon.get("Result")), "offline isolated 0x5018 passes gate");

        Map<String, Object> unlock = dispatchDirect(dao, offline, unlockBody(0, 20),
            P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT);
        check(Integer.valueOf(20).equals(unlock.get("SlotIndex")), "offline isolated 0x5722 passes gate");

        Map<String, Object> chg = dispatchDirect(dao, offline, changeBody(0, 0, "AGI"),
            P12InventoryTransformService.OP_CHANGE_BASE_STATUS);
        check("AGI".equals(chg.get("ChangedBaseStatusId")), "offline isolated 0xEF6B passes gate");
      } finally {
        P12WaveRouter.shutdownBatchEngine(isolatedDb);
      }
    }

    // 2. Offline session on stock DB: all 8 routes pass gate and execute cleanly.
    try (Database stockDb = new Database(stockDbPath.toString())) {
      try {
        seedFullStockSchema(stockDb);
        P12WaveStateDao dao = new P12WaveStateDao(stockDb);
        P12TownConvenienceService.ensureSchema(dao);
        try (Connection conn = stockDb.open()) {
          P12TownConvenienceService.recordExpSupportProgressInTx(conn, CHAR_ID, 500L, 2, 1000L);
        }

        Map<String, Object> inc = dispatchDirect(dao, offline, increaseBody(0, 0),
            P12InventoryTransformService.OP_INCREASE_BASE_STATUS);
        check(Integer.valueOf(0).equals(inc.get("Result")), "offline stock 0x3028 succeeds");

        Map<String, Object> ovr = dispatchDirect(dao, offline, overrideSlotBody(0, 0, 1, 10),
            P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS);
        check(Integer.valueOf(0).equals(ovr.get("Result")), "offline stock 0x3161 succeeds");

        Map<String, Object> chg = dispatchDirect(dao, offline, changeBody(0, 0, "AGI"),
            P12InventoryTransformService.OP_CHANGE_BASE_STATUS);
        check(Integer.valueOf(0).equals(chg.get("Result")), "offline stock 0xEF6B succeeds");

        Map<String, Object> unlock = dispatchDirect(dao, offline, unlockBody(0, 20),
            P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT);
        check(Integer.valueOf(0).equals(unlock.get("Result")), "offline stock 0x5722 succeeds");
      } finally {
        P12WaveRouter.shutdownBatchEngine(stockDb);
      }
    }
  }

  private static Map<String, Object> dispatchDirect(
      P12WaveStateDao dao, Session session, byte[] body, int opcode) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    boolean handled =
        P12InventoryTransformService.handle(
            dao, CHAR_ID, session, "InventorySystem", new Packet(opcode, body), overrides);
    check(handled, "opcode 0x" + Integer.toHexString(opcode) + " must be handled");
    return overrides;
  }

  private static Packet[] buildValidPacketsForAll8Routes() {
    return new Packet[] {
      new Packet(
          P12InventoryTransformService.OP_INCREASE_BASE_STATUS,
          signedBody(P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 0))),
      new Packet(
          P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS,
          signedBody(
              P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, overrideSlotBody(0, 0, 1, 10))),
      new Packet(
          P12InventoryTransformService.OP_CHANGE_BASE_STATUS,
          signedBody(
              P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(0, 0, "AGI"))),
      new Packet(
          P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT,
          signedBody(P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT, unlockBody(0, 20))),
      new Packet(P12InventoryTransformService.OP_SEND_PARCEL_BOX, parcelBody("FriendBeta", 1, 2)),
      new Packet(P12InventoryTransformService.OP_EXP_SUPPORT_ITEM, new byte[0]),
      new Packet(P12InventoryTransformService.OP_SUMMON_NPC_PREPARE, slotBody8(1, 4)),
      new Packet(P12InventoryTransformService.OP_SUMMON_NPC_BY_ITEM, slotBody8(1, 4))
    };
  }

  private static byte[] signedBody(int opcode, byte[] payload) {
    byte[] wire = Arrays.copyOf(payload, payload.length + 3);
    byte[] frame =
        new PacketWriter()
            .u16(FrameCodec.HEADER_LEN + wire.length)
            .u16(FrameCodec.HASH_NETSTREAM)
            .u16(opcode)
            .bytes(payload)
            .u8(0)
            .toByteArray();
    int crc = 0;
    for (byte part : frame) {
      crc ^= (part & 0xFF) << 8;
      for (int i = 0; i < 8; i++) {
        int poly = (crc & 0x8000) != 0 ? 0x8005 : 0;
        crc = ((crc << 1) ^ poly) & 0xFFFF;
      }
    }
    wire[wire.length - 2] = (byte) (crc >>> 8);
    wire[wire.length - 1] = (byte) crc;
    return wire;
  }

  private static Session makeOnlineSession(
      EmbeddedChannel channel, int characterId, String account, boolean inTown, double hp) {
    Session session = new Session("gate-online-" + characterId, channel, null);
    session.characterId(characterId);
    session.account(account);
    session.villageEntry(inTown);
    session.combatPlayerHp(hp);
    return session;
  }

  private static byte[] increaseBody(int tab, int slot) {
    return new PacketWriter().u32(0).u16(1).u32(tab).u16(slot).toByteArray();
  }

  private static byte[] overrideSlotBody(int targetTab, int targetSlot, int stoneTab, int stoneSlot) {
    return new PacketWriter()
        .u32(0)
        .u16(1)
        .u32(targetTab)
        .u16(targetSlot)
        .u32(stoneTab)
        .u16(stoneSlot)
        .toByteArray();
  }

  private static byte[] changeBody(int tab, int slot, String statusId) {
    return new PacketWriter()
        .u32(0)
        .u16(1)
        .u32(tab)
        .u16(slot)
        .bytes(RoleListBuilder.wstr(statusId))
        .toByteArray();
  }

  private static byte[] unlockBody(int tab, int slot) {
    return new PacketWriter().u32(0).u16(1).u32(tab).u16(slot).toByteArray();
  }

  private static byte[] parcelBody(String targetPlayer, int tabIndex, int slotIndex) {
    PacketWriter w = new PacketWriter();
    w.u16(targetPlayer.length() + 1);
    w.bytes(targetPlayer.getBytes(StandardCharsets.UTF_16LE));
    w.u16(0);
    w.u32(tabIndex);
    w.u16(slotIndex);
    return w.toByteArray();
  }

  private static byte[] slotBody8(int tabIndex, int slotIndex) {
    return new PacketWriter().u32(tabIndex).u32(slotIndex).toByteArray();
  }

  private static void writeFixtures(Path resourceRoot) throws IOException {
    Path dbDir = resourceRoot.resolve("Common/Database");
    Path itemDir = dbDir.resolve("Item");
    Files.createDirectories(itemDir);

    Files.writeString(
        resourceRoot.resolve(P12TownConvenienceService.PARCEL_BOX_TABLE_FILE),
        "item_id\tconsume_count\nITEM_PARCEL_GIFT\t1\n",
        StandardCharsets.UTF_8);
    Files.writeString(
        resourceRoot.resolve(P12TownConvenienceService.EXP_SUPPORT_TABLE_FILE),
        "step_index\treward_item_id\treward_count\ttarget_tab\n1\tITEM_EXP_POTION_01\t2\t1\n",
        StandardCharsets.UTF_8);
    Files.writeString(
        resourceRoot.resolve(P12TownConvenienceService.SUMMON_NPC_TABLE_FILE),
        "item_id\tnpc_id\tmax_challenge_count\trevive_limit_count\nITEM_SUMMON_BOSS_01\tNPC_BOSS_LIVE\t3\t2\n",
        StandardCharsets.UTF_8);
    Files.writeString(
        resourceRoot.resolve(EquipSlotUnlockService.COST_TABLE_FILE),
        "required_unlock\trequired_level\tticket_item_id\tticket_count\tgold_cost\n"
            + "BELT\t40\t"
            + BELT_TICKET
            + "\t2\t50000\n",
        StandardCharsets.UTF_8);

    Files.writeString(
        itemDir.resolve("BaseStatusOptionInfo.xml"),
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <allm>
          <item type="Apple::Sdb::BaseStatusOptionDetail">
            <Id value="TIER_TEST"/>
            <Statuses>
              <item><Id value="STR"/><ValueRange value="(10,50)"/></item>
              <item><Id value="AGI"/><ValueRange value="(12,60)"/></item>
            </Statuses>
            <IncreaseStep value="5"/>
            <MaxValue value="50"/>
            <MaxSteps value="2"/>
            <IncreaseGoldCost value="1000"/>
            <IncreaseMaterialItemId value="MAT_INC"/>
            <IncreaseMaterialCount value="1"/>
            <ChangeGoldCost value="2000"/>
            <ChangeMaterialItemId value="MAT_CHG"/>
            <ChangeMaterialCount value="1"/>
            <CooldownSeconds value="60"/>
          </item>
        </allm>
        """,
        StandardCharsets.UTF_8);

    Path itemLower = dbDir.resolve("item");
    Files.createDirectories(itemLower);
    Files.writeString(
        itemLower.resolve("OverrideItemBaseStatusInfo.xml"),
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <allm>
          <item type="Apple::Sdb::OverrideItemBaseStatusInfo">
            <ItemId value="STONE_OVR"/>
            <StatusId value="STR"/>
            <ValueRange value="(10,50)"/>
            <Value value="25"/>
          </item>
        </allm>
        """,
        StandardCharsets.UTF_8);
  }

  private static void seedFullStockSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_character ("
              + "id INTEGER PRIMARY KEY, account TEXT NOT NULL, name TEXT NOT NULL, "
              + "level INTEGER NOT NULL DEFAULT 60, gold INTEGER NOT NULL DEFAULT 500000, "
              + "dia INTEGER NOT NULL DEFAULT 0, exp INTEGER NOT NULL DEFAULT 0, "
              + "updated_at TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
              + "item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0, "
              + "grade TEXT NOT NULL DEFAULT 'NORMAL', durability REAL NOT NULL DEFAULT 100.0, "
              + "stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0, "
              + "tab INTEGER NOT NULL DEFAULT 0, expire_time TEXT DEFAULT '')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS equipment_instance_status ("
              + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, "
              + "value REAL NOT NULL, source TEXT NOT NULL, "
              + "PRIMARY KEY (instance_id, kind, status_key))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT, "
              + "EquipInfo_EquipPart TEXT, EquipInfo_BaseStatusId TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS equipment_slot_map ("
              + "tab_index INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
              + "enabled INTEGER NOT NULL DEFAULT 1, required_unlock TEXT, "
              + "PRIMARY KEY (tab_index, slot_index))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_equip_unlock ("
              + "character_id INTEGER NOT NULL, equip_part TEXT NOT NULL, "
              + "source_quest TEXT NOT NULL, "
              + "PRIMARY KEY (character_id, equip_part))");
      st.execute(
          "INSERT OR REPLACE INTO equipment_slot_map (tab_index, slot_index, enabled, required_unlock) "
              + "VALUES (0, 20, 1, 'BELT')");
      st.execute(
          "INSERT OR REPLACE INTO game_character (id, account, name, level, gold, dia, exp) "
              + "VALUES (" + CHAR_ID + ", 'hero_acc', 'HeroAlpha', 65, 500000, 100, 0)");
      st.execute(
          "INSERT OR REPLACE INTO game_character (id, account, name, level, gold, dia, exp) "
              + "VALUES (" + RECIPIENT_ID + ", 'friend_acc', 'FriendBeta', 65, 10000, 0, 0)");
      st.execute(
          "INSERT OR REPLACE INTO ItemInfo (row_id, Id, InventoryTab, EquipInfo_EquipPart, EquipInfo_BaseStatusId) "
              + "VALUES (1, 'WEAPON_TIER_TEST', 'EQUIPMENT_TAB', 'MAIN_WEAPON', 'TIER_TEST')");
    }
    // BaseStatus weapon + materials + override stone
    insertInventory(db, CHAR_ID, 0, 0, 50001L, "WEAPON_TIER_TEST", 1);
    insertInventory(db, CHAR_ID, 1, 8, 50002L, "MAT_INC", 10);
    insertInventory(db, CHAR_ID, 1, 9, 50003L, "MAT_CHG", 10);
    insertInventory(db, CHAR_ID, 1, 10, 50004L, "STONE_OVR", 5);
    // Equip slot unlock ticket
    insertInventory(db, CHAR_ID, 0, 11, 50005L, BELT_TICKET, 5);
    // Parcel gift & summon item
    insertInventory(db, CHAR_ID, 1, 2, 50006L, "ITEM_PARCEL_GIFT", 5);
    insertInventory(db, CHAR_ID, 1, 4, 50007L, "ITEM_SUMMON_BOSS_01", 5);
  }

  private static void insertInventory(
      Database db, int charId, int tab, int slot, long serial, String itemId, int stack)
      throws Exception {
    String sql =
        "INSERT INTO character_inventory "
            + "(character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, "
            + "item_row_id, grade, durability, stack_count, equipped, tab, expire_time) "
            + "VALUES (?, ?, ?, ?, 0, ?, 1, 'NORMAL', 100.0, ?, 0, ?, '')";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      ps.setInt(2, InventoryDao.SLOT_KEY_BASE + slot);
      ps.setInt(3, slot);
      ps.setLong(4, serial);
      ps.setString(5, itemId);
      ps.setInt(6, stack);
      ps.setInt(7, tab);
      ps.executeUpdate();
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static long queryStack(Database db, int charId, int tab, int slot) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
                    + "WHERE character_id = ? AND tab = ? AND slot_index = ?")) {
      ps.setInt(1, charId);
      ps.setInt(2, tab);
      ps.setInt(3, slot);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("P12InventoryTransformTownAliveGateRegression failed: " + message);
    }
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (IOException ignored) {
          // Best-effort temp cleanup.
        }
      });
    }
  }
}
